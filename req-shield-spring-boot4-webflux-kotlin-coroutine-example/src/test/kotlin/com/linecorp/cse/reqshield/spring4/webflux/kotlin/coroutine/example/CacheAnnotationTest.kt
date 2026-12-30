/*
 *  Copyright 2026 LY Corporation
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

package com.linecorp.cse.reqshield.spring4.webflux.kotlin.coroutine.example

import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.annotation.ReqShieldCacheEvict
import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.cache.CoroutineReqShieldCache
import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.cache.GlobalLockSupport
import com.linecorp.cse.reqshield.spring4.webflux.kotlin.coroutine.example.dto.Product
import com.linecorp.cse.reqshield.spring4.webflux.kotlin.coroutine.example.service.SampleService
import com.linecorp.cse.reqshield.support.constant.ConfigValues.LOCK_KEY_PREFIX
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import com.linecorp.cse.reqshield.support.redis.AbstractRedisTest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.data.redis.core.ReactiveRedisOperations
import org.springframework.data.redis.core.getAndAwait
import org.springframework.data.redis.core.hasKeyAndAwait
import org.springframework.data.redis.core.setAndAwait
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.time.Duration
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertFailsWith

@SpringBootTest(
    classes = [SpringWebfluxCoroutineApplication::class, EvictionTestConfiguration::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@ExtendWith(SpringExtension::class)
class CacheAnnotationTest : AbstractRedisTest() {
    @Autowired
    private lateinit var sampleService: SampleService

    @Autowired
    private lateinit var evictionTestService: EvictionTestService

    @Autowired
    lateinit var reqShieldCache: CoroutineReqShieldCache<Product>

    @Autowired
    @Qualifier("redisOperations")
    lateinit var redisOperations: ReactiveRedisOperations<String, ReqShieldData<Product>>

    @Autowired
    @Qualifier("redisOperationsForGlobalLock")
    lateinit var globalLockOperations: ReactiveRedisOperations<String, String>

    private val lockSupport: GlobalLockSupport get() = reqShieldCache as GlobalLockSupport

    /** The key of the call for [productId], without the cache name. */
    private fun keyOf(productId: String) = "product-$productId"

    /** The key that ReqShield and its locks get: the cache name in front of the key of the call. */
    private fun reqShieldKeyOf(productId: String) = "$PRODUCT_CACHE_NAME::${keyOf(productId)}"

    @BeforeEach
    fun `reset request count`() =
        runTest {
            sampleService.resetRequestCount()
        }

    @Test
    fun `requestToBackEndShouldBeOnlyOneTime_localLock`() =
        runBlocking {
            val testProductId: String = UUID.randomUUID().toString()

            List(20) {
                async {
                    sampleService.getProduct(testProductId)
                }
            }.awaitAll()

            delay(500)

            assertEquals(1, sampleService.getRequestCount())
            assertNotNull(reqShieldCache.get(PRODUCT_CACHE_NAME, keyOf(testProductId)))
        }

    @Test
    fun `ReqShieldCacheable test - request to 'sampleService' should be request count times(only update cache mode)`() =
        runBlocking {
            val testProductId: String = UUID.randomUUID().toString()

            List(20) {
                async {
                    sampleService.getProductOnlyUpdateCache(testProductId)
                }
            }.awaitAll()

            delay(500)

            Assertions.assertEquals(20, sampleService.getRequestCount())
        }

    @Test
    fun `requestToBackEndShouldBeOnlyOneTime_globalLock`() =
        runBlocking {
            val testProductId: String = UUID.randomUUID().toString()

            List(20) {
                async {
                    sampleService.getProductForGlobalLock(testProductId)
                }
            }.awaitAll()

            delay(500)

            assertEquals(1, sampleService.getRequestCount())
            assertNotNull(reqShieldCache.get(PRODUCT_CACHE_NAME, keyOf(testProductId)))
        }

    @Test
    fun `cacheShouldBeRemovedAfterEviction`() =
        runBlocking {
            // given
            val testProductId: String = UUID.randomUUID().toString()
            sampleService.getProduct(testProductId)

            val maxAttempts = 30

            var attempts = 0
            while (reqShieldCache.get(PRODUCT_CACHE_NAME, keyOf(testProductId)) == null) {
                if (attempts >= maxAttempts) {
                    break
                }
                attempts++
                delay(100)
            }

            assertNotNull(reqShieldCache.get(PRODUCT_CACHE_NAME, keyOf(testProductId)))

            // when
            sampleService.removeProduct(testProductId)

            var attemptsSecond = 0
            while (reqShieldCache.get(PRODUCT_CACHE_NAME, keyOf(testProductId)) != null) {
                if (attemptsSecond >= maxAttempts) {
                    break
                }
                attemptsSecond++
                delay(100)
            }

            assertNull(reqShieldCache.get(PRODUCT_CACHE_NAME, keyOf(testProductId)))
        }

    @Test
    fun cacheEvictionShouldWaitForSuccessfulSuspendMethod() =
        runBlocking {
            val key = UUID.randomUUID().toString()
            putEvictionTestEntry(key)

            val cacheWasPresentDuringMethod = evictionTestService.evictReturningValue(key)

            assertTrue(cacheWasPresentDuringMethod)
            assertNull(reqShieldCache.get(EVICTION_TEST_CACHE_NAME, key))
        }

    @Test
    fun cacheEvictionShouldPreserveTheCacheWhenSuspendMethodFails() =
        runBlocking {
            val key = UUID.randomUUID().toString()
            putEvictionTestEntry(key)

            val exception = assertFailsWith<IllegalStateException> { evictionTestService.evictFailing(key) }

            assertEquals("cacheWasPresent=true", exception.message)
            assertNotNull(reqShieldCache.get(EVICTION_TEST_CACHE_NAME, key))
        }

    @Test
    fun cacheEvictionShouldWaitForSuspendMethodReturningEmptyMono() =
        runBlocking {
            val key = UUID.randomUUID().toString()
            val cacheWasPresentDuringMethod = AtomicBoolean()
            putEvictionTestEntry(key)

            assertNull(evictionTestService.evictReturningNull(key, cacheWasPresentDuringMethod))

            assertTrue(cacheWasPresentDuringMethod.get())
            assertNull(reqShieldCache.get(EVICTION_TEST_CACHE_NAME, key))
        }

    @Test
    fun globalLockShouldBeReleasedAfterTheOwningRequestCompletes() =
        runBlocking {
            // given
            val testProductId: String = UUID.randomUUID().toString()
            val lockKey = "$LOCK_KEY_PREFIX${reqShieldKeyOf(testProductId)}_CREATE"

            // when the call runs (about 500 ms), the lock key must exist
            val call = async { sampleService.getProductForGlobalLock(testProductId) }
            var lockSeen = false
            var polls = 0
            while (!lockSeen && polls < 200) {
                lockSeen = globalLockOperations.opsForValue().getAndAwait(lockKey) != null
                polls++
                if (!lockSeen) delay(10)
            }
            assertTrue(lockSeen, "The global lock key $lockKey was never seen while the call ran")
            call.await()

            // then the background cache write releases the lock it owns
            var attempts = 0
            while (globalLockOperations.opsForValue().getAndAwait(lockKey) != null && attempts < 30) {
                attempts++
                delay(100)
            }
            assertNull(globalLockOperations.opsForValue().getAndAwait(lockKey))
        }

    @Test
    fun onlyTheOwningTokenShouldReleaseTheGlobalLock() =
        runBlocking {
            val lockKey = "lock-token-${UUID.randomUUID()}"

            assertTrue(lockSupport.globalLock(lockKey, "owner", 10_000))
            // The token is stored as a plain string, which is what the compare-and-delete script compares.
            assertEquals("owner", globalLockOperations.opsForValue().getAndAwait(lockKey))
            // SET NX: a second caller cannot take a held lock.
            assertFalse(lockSupport.globalLock(lockKey, "intruder", 10_000))
            // Compare-and-delete: a non-owner cannot release it either.
            assertFalse(lockSupport.globalUnLock(lockKey, "intruder"))
            assertTrue(lockSupport.globalUnLock(lockKey, "owner"))
            assertNull(globalLockOperations.opsForValue().getAndAwait(lockKey))
        }

    @Test
    fun `entry is stored under the raw Redis key cacheName and key joined by two colons`() =
        runBlocking {
            val testProductId: String = UUID.randomUUID().toString()

            sampleService.getProduct(testProductId)

            var attempts = 0
            while (!redisOperations.hasKeyAndAwait(reqShieldKeyOf(testProductId)) && attempts < 30) {
                attempts++
                delay(100)
            }
            assertTrue(redisOperations.hasKeyAndAwait(reqShieldKeyOf(testProductId)))
            assertFalse(redisOperations.hasKeyAndAwait(keyOf(testProductId)))
        }

    @Test
    fun `entry written under the raw key cacheName and key joined by two colons is read`() =
        runBlocking {
            val testProductId: String = UUID.randomUUID().toString()
            val legacyProduct = Product(testProductId, "legacy")
            assertTrue(
                redisOperations
                    .opsForValue()
                    .setAndAwait(reqShieldKeyOf(testProductId), ReqShieldData(legacyProduct, 60_000), Duration.ofMillis(60_000)),
            )

            val result = sampleService.getProduct(testProductId)

            assertEquals(legacyProduct, result)
            assertEquals(0, sampleService.getRequestCount())
        }

    private suspend fun putEvictionTestEntry(key: String) {
        val product = Product(key, "product_$key")
        assertTrue(reqShieldCache.put(EVICTION_TEST_CACHE_NAME, key, ReqShieldData(product, 10_000), 10_000))
    }
}

@TestConfiguration(proxyBeanMethods = false)
class EvictionTestConfiguration {
    @Bean
    fun evictionTestService(reqShieldCache: CoroutineReqShieldCache<Product>): EvictionTestService = EvictionTestService(reqShieldCache)
}

open class EvictionTestService(
    private val reqShieldCache: CoroutineReqShieldCache<Product>,
) {
    @ReqShieldCacheEvict(cacheName = EVICTION_TEST_CACHE_NAME, key = "#key")
    open suspend fun evictReturningValue(key: String): Boolean = reqShieldCache.get(EVICTION_TEST_CACHE_NAME, key) != null

    @ReqShieldCacheEvict(cacheName = EVICTION_TEST_CACHE_NAME, key = "#key")
    open suspend fun evictFailing(key: String): Boolean {
        val cacheWasPresent = reqShieldCache.get(EVICTION_TEST_CACHE_NAME, key) != null
        throw IllegalStateException("cacheWasPresent=$cacheWasPresent")
    }

    @ReqShieldCacheEvict(cacheName = EVICTION_TEST_CACHE_NAME, key = "#key")
    open suspend fun evictReturningNull(
        key: String,
        cacheWasPresent: AtomicBoolean,
    ): String? {
        cacheWasPresent.set(reqShieldCache.get(EVICTION_TEST_CACHE_NAME, key) != null)
        return null
    }
}

private const val EVICTION_TEST_CACHE_NAME = "eviction-order"

private const val PRODUCT_CACHE_NAME = "product"
