/*
 *  Copyright 2024 LY Corporation
 *
 *  LY Corporation licenses this file to you under the Apache License,
 *  version 2.0 (the "License"); you may not use this file except in compliance
 *  with the License. You may obtain a copy of the License at:
 *
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *  WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *  License for the specific language governing permissions and limitations
 *  under the License.
 */

package com.linecorp.cse.reqshield.spring.webflux.aspect

import com.linecorp.cse.reqshield.reactor.ReqShield
import com.linecorp.cse.reqshield.reactor.config.ReqShieldConfiguration
import com.linecorp.cse.reqshield.spring.webflux.annotation.NullHandling
import com.linecorp.cse.reqshield.spring.webflux.annotation.ReqShieldCacheEvict
import com.linecorp.cse.reqshield.spring.webflux.annotation.ReqShieldCacheable
import com.linecorp.cse.reqshield.spring.webflux.cache.GlobalLockSupport
import com.linecorp.cse.reqshield.spring.webflux.cache.ReactiveReqShieldCache
import com.linecorp.cse.reqshield.spring.webflux.cache.StoreScopeSupport
import com.linecorp.cse.reqshield.support.key.CacheNamePrefix
import com.linecorp.cse.reqshield.support.utils.cacheKeyOfArguments
import com.linecorp.cse.reqshield.support.utils.cacheKeyOfValue
import com.linecorp.cse.reqshield.support.utils.requireOwnToString
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.aspectj.lang.reflect.MethodSignature
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.BeanFactoryAware
import org.springframework.cache.interceptor.KeyGenerator
import org.springframework.context.expression.MethodBasedEvaluationContext
import org.springframework.core.DefaultParameterNameDiscoverer
import org.springframework.core.MethodClassKey
import org.springframework.core.annotation.AnnotationUtils
import org.springframework.core.convert.TypeDescriptor
import org.springframework.expression.EvaluationContext
import org.springframework.expression.Expression
import org.springframework.expression.spel.standard.SpelExpressionParser
import org.springframework.util.StringUtils
import reactor.core.publisher.Mono
import reactor.core.scheduler.Scheduler
import reactor.core.scheduler.Schedulers
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

@Aspect
open class ReqShieldAspect<T>(
    private val reqShieldCache: ReactiveReqShieldCache<T>,
) : BeanFactoryAware {
    private lateinit var beanFactory: BeanFactory

    /**
     * Runs the asynchronous cache writes and the cache polling of every ReqShield this aspect creates: the
     * application's bean named `reqShieldScheduler` when there is one, otherwise Reactor's process-wide
     * [Schedulers.boundedElastic], which is shared and therefore never disposed here.
     *
     * The library registers no bean of its own, so an application bean of that name replaces the default instead of
     * clashing with it. Resolved in [setBeanFactory], at startup, so that a bean of that name which is not a
     * `Scheduler` fails the context refresh instead of being ignored.
     */
    private lateinit var scheduler: Scheduler

    private val spelParser = SpelExpressionParser()
    private val parameterNameDiscoverer = DefaultParameterNameDiscoverer()

    /** Global locking is only available when the cache implementation opts in to it. */
    private val lockSupport = reqShieldCache as? GlobalLockSupport

    /** A cache that chooses its store from the Reactor Context names that store, so requests of two stores do not wait for each other. */
    private val storeScopeSupport = reqShieldCache as? StoreScopeSupport

    /** What a call of one intercepted method needs that does not depend on its arguments. */
    private val cacheableMethods = ConcurrentHashMap<MethodClassKey, CacheableMethod<T>>()
    private val evictMethods = ConcurrentHashMap<MethodClassKey, KeySource>()

    /** A ReqShield is configured by the annotation alone, so one instance per annotated method is enough. */
    internal val reqShieldMap = ConcurrentHashMap<Method, ReqShield<T>>()

    @Around("@annotation(com.linecorp.cse.reqshield.spring.webflux.annotation.ReqShieldCacheable)")
    fun aroundTargetCacheable(joinPoint: ProceedingJoinPoint): Mono<Any?> {
        val cacheable = getCacheableMethod(joinPoint)
        val reqShieldKey = reqShieldKeyOf(cacheable.keySource, joinPoint)

        // Mono.map rejects a null result, so the null decision is taken on the wrapper instead of on the value.
        val reqShieldDataMono =
            cacheable.reqShield
                .getAndSetReqShieldData(
                    reqShieldKey,
                    {
                        joinPoint.proceed() as Mono<T?>
                    },
                    cacheable.timeToLiveMillis,
                )

        return when (cacheable.nullHandling) {
            NullHandling.EMIT_EMPTY ->
                reqShieldDataMono.flatMap { Mono.justOrEmpty(it.value) }
            NullHandling.ERROR ->
                reqShieldDataMono.flatMap { reqShieldData ->
                    val value = reqShieldData.value
                    if (value == null) {
                        Mono.error(IllegalStateException("ReqShieldCacheable returned null for key=$reqShieldKey"))
                    } else {
                        Mono.just(value)
                    }
                }
        }
    }

    @Around("@annotation(com.linecorp.cse.reqshield.spring.webflux.annotation.ReqShieldCacheEvict)")
    fun aroundReqShieldCacheEvict(joinPoint: ProceedingJoinPoint): Mono<Any?> {
        val keySource = getEvictMethod(joinPoint)
        val key = buildKey(keySource, joinPoint)

        // Same default as Spring's @CacheEvict: a method that fails leaves the cache untouched.
        // An empty completion (for example Mono<Void>) is a success too, so it evicts as well.
        return Mono
            .defer { joinPoint.proceed() as Mono<Any?> }
            // A Mono never emits null, so the non-null assertion below can never fail.
            .flatMap { result -> reqShieldCache.evict(keySource.cacheName, key).thenReturn(result!!) }
            .switchIfEmpty(Mono.defer { reqShieldCache.evict(keySource.cacheName, key).then(Mono.empty()) })
    }

    private fun getCacheableMethod(joinPoint: ProceedingJoinPoint): CacheableMethod<T> =
        cacheableMethods.getOrResolve(joinPoint) {
            val method = getTargetMethod(joinPoint)
            val annotation = cacheableAnnotationOf(method)
            val keySource = createKeySource(method, annotation.cacheName, annotation.key, annotation.keyGenerator)
            val reqShield = reqShieldMap.computeIfAbsent(method) { createReqShield(method, annotation, keySource) }

            CacheableMethod(keySource, reqShield, annotation.timeToLiveMillis, annotation.nullHandling)
        }

    private fun getEvictMethod(joinPoint: ProceedingJoinPoint): KeySource =
        evictMethods.getOrResolve(joinPoint) {
            val method = getTargetMethod(joinPoint)
            val annotation = evictAnnotationOf(method)

            createKeySource(method, annotation.cacheName, annotation.key, annotation.keyGenerator)
        }

    /**
     * Resolves the entry of the intercepted method once. A JDK dynamic proxy reports the interface method, and one
     * interface can have several implementations with other annotations, so the target class is part of the key.
     */
    private inline fun <V : Any> ConcurrentHashMap<MethodClassKey, V>.getOrResolve(
        joinPoint: ProceedingJoinPoint,
        crossinline resolve: () -> V,
    ): V {
        val key = MethodClassKey((joinPoint.signature as MethodSignature).method, joinPoint.target?.javaClass)

        return this[key] ?: computeIfAbsent(key) { resolve() }
    }

    private fun createReqShield(
        method: Method,
        annotation: ReqShieldCacheable,
        keySource: KeySource,
    ): ReqShield<T> {
        require(annotation.isLocalLock || lockSupport != null) {
            "isLocalLock = false on ${method.declaringClass.name}.${method.name} " +
                "requires the ReactiveReqShieldCache bean to implement GlobalLockSupport"
        }

        val reqShieldConfiguration =
            ReqShieldConfiguration(
                setCacheFunction = { reqShieldKey, reqShieldData, timeToLiveMillis ->
                    reqShieldCache.put(
                        keySource.cacheName,
                        keySource.cacheNamePrefix.removeFrom(reqShieldKey),
                        reqShieldData,
                        timeToLiveMillis,
                    )
                },
                getCacheFunction = { reqShieldKey ->
                    reqShieldCache.get(keySource.cacheName, keySource.cacheNamePrefix.removeFrom(reqShieldKey))
                },
                globalLockFunction =
                    lockSupport?.let { support ->
                        { lockKey, token, timeToLiveMillis -> support.globalLock(lockKey, token, timeToLiveMillis) }
                    },
                globalUnLockFunction =
                    lockSupport?.let { support ->
                        { lockKey, token -> support.globalUnLock(lockKey, token) }
                    },
                isLocalLock = annotation.isLocalLock,
                lockTimeoutMillis = annotation.lockTimeoutMillis,
                scheduler = scheduler,
                decisionForUpdate = annotation.decisionForUpdate,
                maxAttemptGetCache = annotation.maxAttemptGetCache,
                reqShieldWorkMode = annotation.reqShieldWorkMode,
                storeScopeFunction = storeScopeSupport?.let { support -> { context -> support.storeScope(context) } },
            )

        return ReqShield(reqShieldConfiguration)
    }

    /**
     * A JDK dynamic proxy reports the interface method, which carries none of the annotations, so the
     * implementation method is resolved from the target class instead.
     */
    internal open fun getTargetMethod(joinPoint: ProceedingJoinPoint): Method =
        AopUtils.getMostSpecificMethod((joinPoint.signature as MethodSignature).method, joinPoint.target?.javaClass)

    internal fun getCacheableAnnotation(joinPoint: ProceedingJoinPoint): ReqShieldCacheable =
        cacheableAnnotationOf(getTargetMethod(joinPoint))

    internal fun getCacheEvictAnnotation(joinPoint: ProceedingJoinPoint): ReqShieldCacheEvict =
        evictAnnotationOf(getTargetMethod(joinPoint))

    private fun cacheableAnnotationOf(method: Method): ReqShieldCacheable =
        AnnotationUtils.getAnnotation(method, ReqShieldCacheable::class.java)
            ?: throw IllegalArgumentException("ReqShieldCacheable annotation is required")

    private fun evictAnnotationOf(method: Method): ReqShieldCacheEvict =
        AnnotationUtils.getAnnotation(method, ReqShieldCacheEvict::class.java)
            ?: throw IllegalArgumentException("ReqShieldCacheEvict annotation is required")

    internal fun getCacheableReqShieldKey(joinPoint: ProceedingJoinPoint): String =
        reqShieldKeyOf(
            getCacheableMethod(joinPoint).keySource,
            joinPoint,
        )

    /** The key that the cache gets for an evict. It holds no cache name. */
    internal fun getCacheEvictKey(joinPoint: ProceedingJoinPoint): String = buildKey(getEvictMethod(joinPoint), joinPoint)

    /** The key that [ReqShield] and its locks get for the call: the cache name, `::` and the key of the call. */
    private fun reqShieldKeyOf(
        keySource: KeySource,
        joinPoint: ProceedingJoinPoint,
    ): String = keySource.cacheNamePrefix.addTo(buildKey(keySource, joinPoint))

    /** Checks the key attributes and parses or looks up what they name, once per intercepted method. */
    private fun createKeySource(
        method: Method,
        cacheName: String,
        annotationCacheKey: String,
        annotationCacheKeyGenerator: String,
    ): KeySource {
        validateCacheKey(annotationCacheKey, annotationCacheKeyGenerator)

        return KeySource(
            method = method,
            cacheName = cacheName,
            expression = if (StringUtils.hasText(annotationCacheKey)) spelParser.parseExpression(annotationCacheKey) else null,
            keyGenerator =
                if (StringUtils.hasText(annotationCacheKeyGenerator)) {
                    beanFactory.getBean(annotationCacheKeyGenerator, KeyGenerator::class.java)
                } else {
                    null
                },
        )
    }

    /** The key of the call, without the cache name: the cache gets the name apart. */
    private fun buildKey(
        keySource: KeySource,
        joinPoint: ProceedingJoinPoint,
    ): String {
        val method = keySource.method
        val args = joinPoint.args

        val key =
            if (keySource.expression != null) {
                evaluateKeyExpression(keySource.expression, createEvaluationContext(joinPoint, method, args))
            } else if (keySource.keyGenerator != null) {
                generateKey(keySource.keyGenerator, joinPoint, method, args)
            } else {
                cacheKeyOfArguments(args)
            }

        require(!key.isNullOrBlank()) {
            "Null/blank key for @ReqShieldCacheable method=${method.declaringClass.name}.${method.name} " +
                "args=${args.joinToString(prefix = "[", postfix = "]") {
                    it?.let {
                            arg ->
                        "${arg::class.simpleName}@${arg.hashCode().toString(16)}"
                    } ?: "null"
                }}"
        }

        return key
    }

    /** Only a SpEL key reads a context, so the default key and a key generator never build one. */
    internal fun createEvaluationContext(
        joinPoint: ProceedingJoinPoint,
        method: Method,
        args: Array<Any?>,
    ): EvaluationContext = MethodBasedEvaluationContext(joinPoint.target, method, args, parameterNameDiscoverer)

    private fun validateCacheKey(
        cacheKey: String,
        cacheKeyGenerator: String,
    ) {
        if (cacheKey.isNotBlank() && cacheKeyGenerator.isNotBlank()) {
            throw IllegalArgumentException(
                "The key and keyGenerator attributes are mutually exclusive: key='$cacheKey', keyGenerator='$cacheKeyGenerator'",
            )
        }
    }

    /**
     * Evaluates the SpEL key. A text is used as is, and an array, a collection or a map is written by content. Any
     * other result becomes text the way Spring converts it (an enum by its name), or by its `toString()` when Spring
     * has no converter for it. An object whose class does not override `toString()` is rejected first: its text would
     * be the class name and the hash code.
     */
    private fun evaluateKeyExpression(
        expression: Expression,
        context: EvaluationContext,
    ): String? {
        val value = expression.getValue(context) ?: return null
        if (value is String) return value
        // Spring would join the elements with a bare comma, so an element that holds one would shift into the next
        if (value.javaClass.isArray || value is Collection<*> || value is Map<*, *>) return cacheKeyOfValue(value)
        requireOwnToString(value)

        val valueType = TypeDescriptor.forObject(value)
        val textType = TypeDescriptor.valueOf(String::class.java)
        // Spring has no converter to String for a class without a String constructor or factory, a data class
        // for example. Such a value is its own toString(), which the check above has just required.
        if (!context.typeConverter.canConvert(valueType, textType)) return value.toString()

        return context.typeConverter.convertValue(value, valueType, textType) as String?
    }

    /** The named [KeyGenerator] bean decides the key; its result must describe itself, like any other key object. */
    private fun generateKey(
        keyGenerator: KeyGenerator,
        joinPoint: ProceedingJoinPoint,
        method: Method,
        args: Array<Any?>,
    ): String =
        keyGenerator
            .generate(joinPoint.target, method, *args)
            .also { requireOwnToString(it) }
            .toString()

    override fun setBeanFactory(beanFactory: BeanFactory) {
        this.beanFactory = beanFactory
        scheduler =
            if (beanFactory.containsBean(SCHEDULER_BEAN_NAME)) {
                // Throws BeanNotOfRequiredTypeException for a bean of another type
                beanFactory.getBean(SCHEDULER_BEAN_NAME, Scheduler::class.java)
            } else {
                Schedulers.boundedElastic()
            }
    }

    /** What a key needs that does not depend on the arguments: at most one of [expression] and [keyGenerator] is set. */
    private class KeySource(
        val method: Method,
        val cacheName: String,
        val expression: Expression?,
        val keyGenerator: KeyGenerator?,
    ) {
        /** Gives [ReqShield] the cache name in front of the key, and gives the cache the key alone. */
        val cacheNamePrefix = CacheNamePrefix(cacheName)
    }

    private class CacheableMethod<T>(
        val keySource: KeySource,
        val reqShield: ReqShield<T>,
        val timeToLiveMillis: Long,
        val nullHandling: NullHandling,
    )

    companion object {
        /** Name of the optional application bean that replaces the shared boundedElastic scheduler. */
        internal const val SCHEDULER_BEAN_NAME = "reqShieldScheduler"
    }
}
