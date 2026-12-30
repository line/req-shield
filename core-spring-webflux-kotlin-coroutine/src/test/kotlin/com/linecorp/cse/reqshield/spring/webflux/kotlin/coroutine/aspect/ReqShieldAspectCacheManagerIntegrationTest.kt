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
import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.config.LibAutoConfiguration
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
    fun entryShouldBeStoredInTheCacheOfItsNameUnderTheKeyOfTheCall() =
        runBlocking {
            assertEquals("product-1", service.product("1"))
            awaitEntry("product", "1")

            assertEquals(setOf("product"), cacheManager.cacheNames.toSet())
            assertEquals("product-1", service.product("1"))
            assertEquals(1, service.productCalls())
        }

    @Test
    fun evictShouldRemoveTheEntryFromTheCacheOfItsName() =
        runBlocking {
            service.product("1")
            awaitEntry("product", "1")

            service.removeProduct("1")

            assertNull(entry("product", "1"))
            assertEquals("product-1", service.product("1"))
            assertEquals(2, service.productCalls())
        }

    @Test
    fun sameKeyInTwoCachesShouldGiveTwoEntries() =
        runBlocking {
            assertEquals("product-1", service.product("1"))
            assertEquals("order-1", service.order("1"))
            awaitEntry("product", "1")
            awaitEntry("order", "1")

            assertEquals(setOf("product", "order"), cacheManager.cacheNames.toSet())
            assertEquals("product-1", service.product("1"))
            assertEquals("order-1", service.order("1"))
            assertEquals(1, service.productCalls())
            assertEquals(1, service.orderCalls())
        }

    @Test
    fun separatorInsideTheCacheNameAndTheKeyShouldReachTheCacheUnchanged() =
        runBlocking {
            assertEquals("colon-c::d", service.colon("c::d"))
            awaitEntry("a::b", "c::d")

            assertEquals(setOf("a::b"), cacheManager.cacheNames.toSet())
            assertEquals("colon-c::d", service.colon("c::d"))
            assertEquals(1, service.colonCalls())
        }

    @Test
    fun sameKeyInTwoCachesShouldNotShareALock() =
        runBlocking {
            val gate = context.getBean(Gate::class.java)
            try {
                val first = async(Dispatchers.Default) { service.first("1") }
                assertTrue(withContext(Dispatchers.IO) { gate.entered.await(5, TimeUnit.SECONDS) }, "first() was not reached")

                // a shared lock would make second() wait about 3 s for first()
                assertEquals("second-1", withTimeout(1000) { service.second("1") })

                gate.release.countDown()
                assertEquals("first-1", first.await())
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
    class CacheManagerCoroutineReqShieldCache(
        private val cacheManager: CacheManager,
    ) : CoroutineReqShieldCache<String> {
        @Suppress("UNCHECKED_CAST")
        override suspend fun get(
            cacheName: String,
            key: String,
        ): ReqShieldData<String>? = cacheOf(cacheName).get(key, ReqShieldData::class.java) as ReqShieldData<String>?

        override suspend fun put(
            cacheName: String,
            key: String,
            value: ReqShieldData<String>,
            timeToLiveMillis: Long,
        ): Boolean {
            cacheOf(cacheName).put(key, value)
            return true
        }

        override suspend fun evict(
            cacheName: String,
            key: String,
        ): Boolean = cacheOf(cacheName).evictIfPresent(key)

        private fun cacheOf(cacheName: String): Cache = requireNotNull(cacheManager.getCache(cacheName)) { "No cache named '$cacheName'" }
    }

    @Configuration
    open class NamedConfig {
        @Bean
        open fun cacheManager(): CacheManager = ConcurrentMapCacheManager()

        @Bean
        open fun reqShieldCache(cacheManager: CacheManager): CoroutineReqShieldCache<String> =
            CacheManagerCoroutineReqShieldCache(cacheManager)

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
        open suspend fun product(id: String): String {
            productCounter.incrementAndGet()
            return "product-$id"
        }

        @ReqShieldCacheEvict(cacheName = "product", key = "#id")
        open suspend fun removeProduct(id: String): Boolean = true

        @ReqShieldCacheable(cacheName = "first", key = "#id")
        open suspend fun first(id: String): String {
            gate.entered.countDown()
            gate.release.await(10, TimeUnit.SECONDS)
            return "first-$id"
        }

        @ReqShieldCacheable(cacheName = "second", key = "#id")
        open suspend fun second(id: String): String = "second-$id"

        @ReqShieldCacheable(cacheName = "order", key = "#id")
        open suspend fun order(id: String): String {
            orderCounter.incrementAndGet()
            return "order-$id"
        }

        @ReqShieldCacheable(cacheName = "a::b", key = "#key")
        open suspend fun colon(key: String): String {
            colonCounter.incrementAndGet()
            return "colon-$key"
        }
    }
}
