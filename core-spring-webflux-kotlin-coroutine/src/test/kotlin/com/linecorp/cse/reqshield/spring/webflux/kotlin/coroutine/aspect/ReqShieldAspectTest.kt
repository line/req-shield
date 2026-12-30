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

package com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.aspect

import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.annotation.ReqShieldCacheEvict
import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.annotation.ReqShieldCacheable
import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.cache.CoroutineReqShieldCache
import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.cache.GlobalLockSupport
import com.linecorp.cse.reqshield.support.BaseReqShieldModuleSupportTest
import com.linecorp.cse.reqshield.support.constant.ConfigValues.DEFAULT_LOCK_TIMEOUT_MILLIS
import com.linecorp.cse.reqshield.support.constant.ConfigValues.LOCK_KEY_PREFIX
import com.linecorp.cse.reqshield.support.model.Product
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.reflect.MethodSignature
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.BeanFactory
import org.springframework.cache.interceptor.KeyGenerator
import java.lang.reflect.Method
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.reflect.full.functions
import kotlin.reflect.jvm.javaMethod
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private val log = LoggerFactory.getLogger(ReqShieldAspectTest::class.java)

/** Differs from the default TTL, so a test sees whether the aspect passes the TTL of the annotation. */
private const val ANNOTATION_TTL_MILLIS = 12_345L

@OptIn(ExperimentalCoroutinesApi::class)
class ReqShieldAspectTest : BaseReqShieldModuleSupportTest {
    private val reqShieldCache: CoroutineReqShieldCache<Product> = InMemoryCoroutineReqShieldCache()
    private val joinPoint: ProceedingJoinPoint = mockk<ProceedingJoinPoint>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val reqShieldAspect: ReqShieldAspect<Product> = spyk(ReqShieldAspect(reqShieldCache))
    private val targetObject = spyk(TestBean())
    private val argument = mapOf("x" to "paramX", "y" to "paramY")
    private val mockContinuation = mockk<Continuation<Any?>>()

    private val cacheName = "TestCacheName"
    private val cacheKeyGenerator = "customGenerator"
    private val spelEvaluatedKey = "paramXparamY"
    private val keyGeneratorKey = "KeyGeneratedByGenerator"

    /** The key that ReqShield and its locks get. The cache gets [cacheName] and [spelEvaluatedKey] apart. */
    private val namespacedSpelKey = "$cacheName::$spelEvaluatedKey"

    private val beanFactory = mockk<BeanFactory>()

    private val methodReturn = Product("testProduct", "testCategory")

    @BeforeEach
    fun setUp() {
        every { mockContinuation.context } returns EmptyCoroutineContext
        every { joinPoint.args } returns arrayOf(argument, mockContinuation)
        every { joinPoint.target } returns targetObject
        // The aspect resolves the application's scope bean when the bean factory is set
        every { beanFactory.containsBean("reqShieldCoroutineScope") } returns true
        every { beanFactory.getBean("reqShieldCoroutineScope", CoroutineScope::class.java) } returns scope

        reqShieldAspect.setBeanFactory(beanFactory)
    }

    /** The single-parameter overload of [name] on [TestBean]; suspend and plain ones both report 2. */
    private fun methodOf(name: String): Method =
        TestBean::class
            .functions
            .find { it.name == name && it.parameters.size == 2 }
            ?.javaMethod!!

    private fun stubTargetMethod(
        name: String,
        aspect: ReqShieldAspect<Product> = reqShieldAspect,
    ): Method {
        val method = methodOf(name)
        every { aspect.getTargetMethod(joinPoint) } returns method
        // The aspect keeps what it resolved per signature method and target class
        val signature = mockk<MethodSignature>()
        every { signature.method } returns method
        every { joinPoint.signature } returns signature

        return method
    }

    @Test
    fun repeatedCallsShouldResolveTheMethodOnceAndReuseOneReqShield() =
        runTest {
            reqShieldCache.put(cacheName, spelEvaluatedKey, ReqShieldData(methodReturn, 1000), 1000)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.cacheableWithCustomKey(argument) }
            val method = stubTargetMethod(TestBean::cacheableWithCustomKey.name)

            reqShieldAspect.aroundReqShieldCacheable(joinPoint)
            val first = reqShieldAspect.reqShieldMap[method]
            repeat(3) { reqShieldAspect.aroundReqShieldCacheable(joinPoint) }

            // The target method, and with it the annotation, is resolved on the first call only
            verify(exactly = 1) { reqShieldAspect.getTargetMethod(joinPoint) }
            assertEquals(1, reqShieldAspect.reqShieldMap.size)
            assertNotNull(first)
            assertSame(first, reqShieldAspect.reqShieldMap[method])
        }

    @Test
    fun repeatedEvictionsShouldResolveTheMethodOnce() =
        runTest {
            stubTargetMethod(TestBean::evict.name)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.evict(argument) }

            repeat(3) { reqShieldAspect.aroundReqShieldCacheEvict(joinPoint) }

            verify(exactly = 1) { reqShieldAspect.getTargetMethod(joinPoint) }
        }

    @Test
    fun onlyASpelKeyShouldBuildAnEvaluationContext() =
        runTest {
            every { beanFactory.getBean(cacheKeyGenerator, KeyGenerator::class.java) } returns CustomGenerator()

            stubTargetMethod(TestBean::cacheableWithDefaultKeyGenerator.name)
            reqShieldAspect.getCacheableReqShieldKey(joinPoint)
            stubTargetMethod(TestBean::cacheableWithKeyGenerator.name)
            reqShieldAspect.getCacheableReqShieldKey(joinPoint)

            verify(exactly = 0) { reqShieldAspect.createEvaluationContext(any(), any(), any()) }

            stubTargetMethod(TestBean::cacheableWithCustomKey.name)
            reqShieldAspect.getCacheableReqShieldKey(joinPoint)
            reqShieldAspect.getCacheableReqShieldKey(joinPoint)

            verify(exactly = 2) { reqShieldAspect.createEvaluationContext(any(), any(), any()) }
        }

    @Test
    fun spelKeyShouldBeEvaluatedAgainForTheArgumentsOfEachCall() =
        runTest {
            stubTargetMethod(TestBean::cacheableWithCustomKey.name)

            val first = reqShieldAspect.getCacheableReqShieldKey(joinPoint)
            every { joinPoint.args } returns arrayOf(mapOf("x" to "otherX", "y" to "otherY"), mockContinuation)
            val second = reqShieldAspect.getCacheableReqShieldKey(joinPoint)

            assertEquals(namespacedSpelKey, first)
            assertEquals("$cacheName::otherXotherY", second)
        }

    /** Cache writes are fire-and-forget, so tests that assert on them must wait for the scope. */
    private suspend fun CoroutineScope.awaitBackgroundWrites() {
        coroutineContext[Job]?.children?.toList()?.forEach { it.join() }
    }

    @Test
    override fun verifyReqShieldCacheCreation() =
        runTest {
            val reqShieldData = ReqShieldData(methodReturn, 1000)
            reqShieldCache.put(cacheName, spelEvaluatedKey, reqShieldData, 1000)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.cacheableWithCustomKey(argument) }
            stubTargetMethod(TestBean::cacheableWithCustomKey.name)

            val result = reqShieldAspect.aroundReqShieldCacheable(joinPoint)

            assertEquals(reqShieldData.value, result)
            assertEquals(1, reqShieldAspect.reqShieldMap.size)
            assertNotNull(reqShieldAspect.reqShieldMap[reqShieldAspect.getTargetMethod(joinPoint)])
        }

    @Test
    override fun reqShieldObjectShouldBeCreatedOnce() =
        runTest {
            val reqShieldData = ReqShieldData(methodReturn, 1000)
            reqShieldCache.put(cacheName, spelEvaluatedKey, reqShieldData, 1000)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.cacheableWithCustomKey(argument) }
            stubTargetMethod(TestBean::cacheableWithCustomKey.name)

            List(20) { async { reqShieldAspect.aroundReqShieldCacheable(joinPoint) } }.awaitAll()

            assertEquals(1, reqShieldAspect.reqShieldMap.size)
            assertNotNull(reqShieldAspect.reqShieldMap[reqShieldAspect.getTargetMethod(joinPoint)])
        }

    @Test
    override fun verifyReqShieldCacheEviction() =
        runTest {
            val reqShieldData = ReqShieldData(methodReturn, 1000)
            stubTargetMethod(TestBean::cacheableWithCustomKey.name)
            reqShieldCache.put(cacheName, spelEvaluatedKey, reqShieldData, 1000)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.cacheableWithCustomKey(argument) }

            val result = reqShieldAspect.aroundReqShieldCacheable(joinPoint)

            assertEquals(reqShieldData.value, result)

            // The evict advice resolves its own key from @ReqShieldCacheEvict; it must hit the same entry.
            stubTargetMethod(TestBean::evict.name)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.evict(argument) }

            val evicted = reqShieldAspect.aroundReqShieldCacheEvict(joinPoint)

            assertTrue(evicted as Boolean)
            assertNull(reqShieldCache.get(cacheName, spelEvaluatedKey))
        }

    @Test
    fun cacheIsEvictedOnlyAfterTheMethodSucceeds() =
        runTest {
            val reqShieldData = ReqShieldData(methodReturn, 1000)
            stubTargetMethod(TestBean::evictFailing.name)
            val evictKey = reqShieldAspect.getCacheEvictKey(joinPoint)
            reqShieldCache.put(cacheName, evictKey, reqShieldData, 1000)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.evictFailing(argument) }

            assertFailsWith<IllegalStateException> { reqShieldAspect.aroundReqShieldCacheEvict(joinPoint) }

            assertNotNull(reqShieldCache.get(cacheName, evictKey))
        }

    @Test
    override fun verifyCacheKeyGenerationWithSpEL() =
        runTest {
            stubTargetMethod(TestBean::cacheableWithCustomKey.name)

            assertEquals(namespacedSpelKey, reqShieldAspect.getCacheableReqShieldKey(joinPoint))
        }

    @Test
    fun evictionKeyShouldBeTheKeyOfTheCallWithoutTheCacheName() =
        runTest {
            stubTargetMethod(TestBean::evict.name)

            assertEquals(spelEvaluatedKey, reqShieldAspect.getCacheEvictKey(joinPoint))
        }

    @Test
    override fun verifyCacheKeyGenerationWithKeyGenerator() =
        runTest {
            every { beanFactory.getBean(cacheKeyGenerator, KeyGenerator::class.java) } returns CustomGenerator()
            stubTargetMethod(TestBean::cacheableWithKeyGenerator.name)

            assertEquals("$cacheName::$keyGeneratorKey", reqShieldAspect.getCacheableReqShieldKey(joinPoint))
        }

    @Test
    override fun verifyCacheKeyGenerationWithDefaultGenerator() =
        runTest {
            stubTargetMethod(TestBean::cacheableWithDefaultKeyGenerator.name)

            assertEquals(
                // A single argument is the key itself; this one is a map, which is written by content, so the key is the argument itself
                "$cacheName::{x=paramX, y=paramY}",
                reqShieldAspect.getCacheableReqShieldKey(joinPoint),
            )
        }

    @Test
    fun cacheKeysOfTwoCacheNamesNeverCollide() =
        runTest {
            stubTargetMethod(TestBean::cacheableWithCustomKey.name)
            val first = reqShieldAspect.getCacheableReqShieldKey(joinPoint)

            stubTargetMethod(TestBean::cacheableWithOtherCacheName.name)
            val second = reqShieldAspect.getCacheableReqShieldKey(joinPoint)

            assertEquals(namespacedSpelKey, first)
            assertEquals("OtherCacheName::$spelEvaluatedKey", second)
        }

    @Test
    fun cacheableRejectsNonSuspendTarget() =
        runTest {
            // A non-suspend join point has no trailing Continuation argument.
            every { joinPoint.args } returns arrayOf(argument)
            stubTargetMethod(TestBean::cacheableWithKeyGenerator.name)

            val exception =
                assertFailsWith<IllegalArgumentException> {
                    reqShieldAspect.aroundReqShieldCacheable(joinPoint)
                }

            assertTrue(exception.message!!.contains(TestBean::cacheableWithKeyGenerator.name), exception.message)
        }

    @Test
    fun cacheEvictRejectsNonSuspendTarget() =
        runTest {
            every { joinPoint.args } returns arrayOf(argument)
            stubTargetMethod(TestBean::evictNonSuspend.name)

            val exception =
                assertFailsWith<IllegalArgumentException> {
                    reqShieldAspect.aroundReqShieldCacheEvict(joinPoint)
                }

            assertTrue(exception.message!!.contains(TestBean::evictNonSuspend.name), exception.message)
        }

    @Test
    fun keyAndKeyGeneratorAreMutuallyExclusive() =
        runTest {
            stubTargetMethod(TestBean::cacheableWithKeyAndGenerator.name)

            val exception =
                assertFailsWith<IllegalArgumentException> {
                    reqShieldAspect.getCacheableReqShieldKey(joinPoint)
                }

            assertTrue(exception.message!!.contains("mutually exclusive"), exception.message)
        }

    @Test
    fun aKeyThatResolvesToNothingIsRejected() =
        runTest {
            stubTargetMethod(TestBean::cacheableWithUnresolvableKey.name)

            val exception =
                assertFailsWith<IllegalArgumentException> {
                    reqShieldAspect.getCacheableReqShieldKey(joinPoint)
                }

            assertTrue(exception.message!!.contains(TestBean::cacheableWithUnresolvableKey.name), exception.message)
        }

    @Test
    fun globalLockRequiresTheCacheToImplementGlobalLockSupport() =
        runTest {
            val plainCache = mockk<CoroutineReqShieldCache<Product>>()
            val aspect = spyk(ReqShieldAspect(plainCache))
            aspect.setBeanFactory(beanFactory)
            stubTargetMethod(TestBean::cacheableWithGlobalLock.name, aspect)

            val exception =
                assertFailsWith<IllegalArgumentException> {
                    aspect.aroundReqShieldCacheable(joinPoint)
                }

            assertTrue(exception.message!!.contains("GlobalLockSupport"), exception.message)
            assertTrue(exception.message!!.contains(TestBean::cacheableWithGlobalLock.name), exception.message)
        }

    @Test
    fun globalLockIsAcquiredAndReleasedWithTheSameToken() =
        runTest {
            val lockableCache = mockk<LockableCoroutineReqShieldCache<Product>>()
            val tokenSlot = slot<String>()
            coEvery { lockableCache.get(any(), any()) } returns null
            coEvery { lockableCache.put(any(), any(), any(), any()) } returns true
            coEvery { lockableCache.globalLock(any(), capture(tokenSlot), any()) } returns true
            coEvery { lockableCache.globalUnLock(any(), any()) } returns true

            val aspect = spyk(ReqShieldAspect(lockableCache))
            aspect.setBeanFactory(beanFactory)
            stubTargetMethod(TestBean::cacheableWithGlobalLock.name, aspect)
            coEvery { joinPoint.proceed(any<Array<Any?>>()) } coAnswers { targetObject.cacheableWithGlobalLock(argument) }

            aspect.aroundReqShieldCacheable(joinPoint)
            scope.awaitBackgroundWrites()

            val expectedLockKey = "$LOCK_KEY_PREFIX${namespacedSpelKey}_CREATE"
            assertTrue(tokenSlot.isCaptured, "the aspect never called globalLock")
            coVerify(exactly = 1) {
                lockableCache.globalLock(expectedLockKey, tokenSlot.captured, DEFAULT_LOCK_TIMEOUT_MILLIS)
            }
            coVerify(exactly = 1) { lockableCache.globalUnLock(expectedLockKey, tokenSlot.captured) }
            // The lock key carries the cache name, but the cache gets the name and the key apart
            coVerify(exactly = 1) { lockableCache.put(cacheName, spelEvaluatedKey, any(), ANNOTATION_TTL_MILLIS) }
        }

    /** A cache that opts in to global locking, as production code is expected to do. */
    interface LockableCoroutineReqShieldCache<T> :
        CoroutineReqShieldCache<T>,
        GlobalLockSupport

    class TestBean {
        @ReqShieldCacheable(cacheName = "TestCacheName", key = "#paramMap['x'] + #paramMap['y']")
        suspend fun cacheableWithCustomKey(paramMap: Map<String, String>): String = "ReturnValue: $paramMap"

        @ReqShieldCacheable(cacheName = "OtherCacheName", key = "#paramMap['x'] + #paramMap['y']")
        suspend fun cacheableWithOtherCacheName(paramMap: Map<String, String>): String = "ReturnValue: $paramMap"

        @ReqShieldCacheable(
            cacheName = "TestCacheName",
            key = "#paramMap['x'] + #paramMap['y']",
            isLocalLock = false,
            timeToLiveMillis = ANNOTATION_TTL_MILLIS,
        )
        suspend fun cacheableWithGlobalLock(paramMap: Map<String, String>): String = "ReturnValue: $paramMap"

        @ReqShieldCacheable(cacheName = "TestCacheName", key = "#paramMap['missing']")
        suspend fun cacheableWithUnresolvableKey(paramMap: Map<String, String>): String = "ReturnValue: $paramMap"

        @ReqShieldCacheable(cacheName = "TestCacheName", key = "#paramMap['x']", keyGenerator = "customGenerator")
        suspend fun cacheableWithKeyAndGenerator(paramMap: Map<String, String>): String = "ReturnValue: $paramMap"

        @ReqShieldCacheable(cacheName = "TestCacheName")
        suspend fun cacheableWithDefaultKeyGenerator(paramMap: Map<String, String>): String = "ReturnValue: $paramMap"

        @ReqShieldCacheable(cacheName = "TestCacheName", keyGenerator = "customGenerator")
        fun cacheableWithKeyGenerator(paramMap: Map<String, String>): String = "ReturnValue: $paramMap"

        @ReqShieldCacheEvict(cacheName = "TestCacheName", key = "#paramMap['x'] + #paramMap['y']")
        suspend fun evict(paramMap: Map<String, String>): Boolean {
            log.debug("cache eviction")
            return true
        }

        @ReqShieldCacheEvict(cacheName = "TestCacheName", key = "#paramMap['x'] + #paramMap['y']")
        suspend fun evictFailing(paramMap: Map<String, String>): Boolean = throw IllegalStateException("eviction target failed: $paramMap")

        @ReqShieldCacheEvict(cacheName = "TestCacheName", key = "#paramMap['x'] + #paramMap['y']")
        fun evictNonSuspend(paramMap: Map<String, String>): Boolean = paramMap.isNotEmpty()
    }

    class CustomGenerator : KeyGenerator {
        override fun generate(
            target: Any,
            method: Method,
            vararg params: Any?,
        ): Any = "KeyGeneratedByGenerator"
    }
}
