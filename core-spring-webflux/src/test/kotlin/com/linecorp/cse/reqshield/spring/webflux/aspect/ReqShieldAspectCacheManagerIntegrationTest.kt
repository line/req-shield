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

import com.linecorp.cse.reqshield.spring.webflux.annotation.ReqShieldCacheEvict
import com.linecorp.cse.reqshield.spring.webflux.annotation.ReqShieldCacheable
import com.linecorp.cse.reqshield.spring.webflux.cache.ReactiveReqShieldCache
import com.linecorp.cse.reqshield.spring.webflux.config.LibAutoConfiguration
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.cache.concurrent.ConcurrentMapCacheManager
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the aspect through a real proxy.
 * The cache picks the Spring cache of the annotation's cache name, the way a cache backed by `CaffeineCacheManager` does.
 * The test uses `ConcurrentMapCacheManager`.
 */
class ReqShieldAspectCacheManagerIntegrationTest {
    private lateinit var context: AnnotationConfigApplicationContext
    private lateinit var service: NamedService
    private lateinit var cacheManager: CacheManager

    @BeforeEach
    fun setUp() {
        context = AnnotationConfigApplicationContext(LibAutoConfiguration::class.java, NamedConfig::class.java)
        service = context.getBean(NamedService::class.java)
        cacheManager = context.getBean(CacheManager::class.java)
    }

    @AfterEach
    fun tearDown() {
        context.close()
    }

    private fun entry(
        cacheName: String,
        key: String,
    ): Any? = cacheManager.getCache(cacheName)?.get(key)?.get()

    private fun awaitEntry(
        cacheName: String,
        key: String,
    ) = await().atMost(Duration.ofSeconds(5)).until { entry(cacheName, key) != null }

    @Test
    fun entryShouldBeStoredInTheCacheOfItsNameUnderTheKeyOfTheCall() {
        assertEquals("product-1", service.product("1").block())
        awaitEntry("product", "1")

        assertEquals(setOf("product"), cacheManager.cacheNames.toSet())
        assertEquals("product-1", service.product("1").block())
        assertEquals(1, service.productCalls())
    }

    @Test
    fun evictShouldRemoveTheEntryFromTheCacheOfItsName() {
        service.product("1").block()
        awaitEntry("product", "1")

        service.removeProduct("1").block()

        assertNull(entry("product", "1"))
        assertEquals("product-1", service.product("1").block())
        assertEquals(2, service.productCalls())
    }

    @Test
    fun sameKeyInTwoCachesShouldGiveTwoEntries() {
        assertEquals("product-1", service.product("1").block())
        assertEquals("order-1", service.order("1").block())
        awaitEntry("product", "1")
        awaitEntry("order", "1")

        assertEquals(setOf("product", "order"), cacheManager.cacheNames.toSet())
        assertEquals("product-1", service.product("1").block())
        assertEquals("order-1", service.order("1").block())
        assertEquals(1, service.productCalls())
        assertEquals(1, service.orderCalls())
    }

    @Test
    fun separatorInsideTheCacheNameAndTheKeyShouldReachTheCacheUnchanged() {
        assertEquals("colon-c::d", service.colon("c::d").block())
        awaitEntry("a::b", "c::d")

        assertEquals(setOf("a::b"), cacheManager.cacheNames.toSet())
        assertEquals("colon-c::d", service.colon("c::d").block())
        assertEquals(1, service.colonCalls())
    }

    @Test
    fun sameKeyInTwoCachesShouldNotShareALock() {
        val gate = context.getBean(Gate::class.java)
        try {
            val first = service.first("1").subscribeOn(Schedulers.boundedElastic()).toFuture()
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS), "first() was not reached")

            // a shared lock would make second() wait about 3 s for first()
            assertEquals("second-1", service.second("1").block(Duration.ofMillis(1000)))

            gate.release.countDown()
            assertEquals("first-1", first.get(5, TimeUnit.SECONDS))
        } finally {
            gate.release.countDown()
        }
    }

    /**
     * Stores the [ReqShieldData] itself, so the age of an entry survives like in any other implementation.
     * A Spring `Cache` has no TTL for each entry, so this class drops `timeToLiveMillis`.
     * A real one sets `expireAfterWrite` of the cache to the longest `timeToLiveMillis` of the annotations.
     * Or it treats an entry older than its `timeToLiveMillis` as absent in `get`.
     * An unknown cache name fails the call, so a wrong name cannot turn the cache off without an error.
     */
    class CacheManagerReqShieldCache(
        private val cacheManager: CacheManager,
    ) : ReactiveReqShieldCache<String> {
        @Suppress("UNCHECKED_CAST")
        override fun get(
            cacheName: String,
            key: String,
        ): Mono<ReqShieldData<String>?> =
            Mono.fromCallable { cacheOf(cacheName).get(key, ReqShieldData::class.java) as ReqShieldData<String>? }

        override fun put(
            cacheName: String,
            key: String,
            value: ReqShieldData<String>,
            timeToLiveMillis: Long,
        ): Mono<Boolean> =
            Mono.fromCallable {
                cacheOf(cacheName).put(key, value)
                true
            }

        override fun evict(
            cacheName: String,
            key: String,
        ): Mono<Boolean> = Mono.fromCallable { cacheOf(cacheName).evictIfPresent(key) }

        private fun cacheOf(cacheName: String): Cache = requireNotNull(cacheManager.getCache(cacheName)) { "No cache named '$cacheName'" }
    }

    @Configuration
    open class NamedConfig {
        @Bean
        open fun cacheManager(): CacheManager = ConcurrentMapCacheManager()

        @Bean
        open fun reqShieldCache(cacheManager: CacheManager): ReactiveReqShieldCache<String> = CacheManagerReqShieldCache(cacheManager)

        @Bean
        open fun gate(): Gate = Gate()

        @Bean
        open fun namedService(gate: Gate): NamedService = NamedService(gate)
    }

    /** Lets a test hold a service method inside its body. */
    class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    open class NamedService(
        private val gate: Gate,
    ) {
        private val productCounter = AtomicInteger(0)
        private val orderCounter = AtomicInteger(0)
        private val colonCounter = AtomicInteger(0)

        // read through methods: the bean is a CGLIB proxy whose own fields are never initialized
        open fun productCalls() = productCounter.get()

        open fun orderCalls() = orderCounter.get()

        open fun colonCalls() = colonCounter.get()

        @ReqShieldCacheable(cacheName = "product", key = "#id")
        open fun product(id: String): Mono<String> = Mono.fromCallable { productCounter.incrementAndGet().let { "product-$id" } }

        @ReqShieldCacheEvict(cacheName = "product", key = "#id")
        open fun removeProduct(id: String): Mono<Boolean> = Mono.just(true)

        @ReqShieldCacheable(cacheName = "first", key = "#id")
        open fun first(id: String): Mono<String> =
            Mono.fromCallable {
                gate.entered.countDown()
                gate.release.await(10, TimeUnit.SECONDS)
                "first-$id"
            }

        @ReqShieldCacheable(cacheName = "second", key = "#id")
        open fun second(id: String): Mono<String> = Mono.fromCallable { "second-$id" }

        @ReqShieldCacheable(cacheName = "order", key = "#id")
        open fun order(id: String): Mono<String> = Mono.fromCallable { orderCounter.incrementAndGet().let { "order-$id" } }

        @ReqShieldCacheable(cacheName = "a::b", key = "#key")
        open fun colon(key: String): Mono<String> = Mono.fromCallable { colonCounter.incrementAndGet().let { "colon-$key" } }
    }
}
