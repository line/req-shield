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

package com.linecorp.cse.reqshield.spring4.mvc.example.service

import com.linecorp.cse.reqshield.spring.cache.ReqShieldCache
import com.linecorp.cse.reqshield.support.model.Product
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import com.linecorp.cse.reqshield.support.redis.AbstractRedisTest
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.linecorp.cse.reqshield.spring4.mvc.example.dto.Product as ExampleProduct

@SpringBootTest
@ExtendWith(SpringExtension::class)
class CacheAnnotationTest : AbstractRedisTest() {
    @Autowired
    private lateinit var sampleService: SampleService

    @Autowired
    private lateinit var reqShieldCache: ReqShieldCache<Product>

    @Autowired
    private lateinit var redisTemplate: RedisTemplate<String, ReqShieldData<ExampleProduct>>

    @BeforeEach
    fun `reset request count`() {
        sampleService.resetRequestCount()
    }

    @Test
    fun `ReqShieldCacheable test - request to 'sampleService' should be only one times`() {
        val executorService = Executors.newFixedThreadPool(100)

        val testProductId: String = UUID.randomUUID().toString()

        for (i in 1..100) {
            executorService.submit {
                sampleService.getProduct(testProductId)
            }
        }

        executorService.shutdown()
        executorService.awaitTermination(3000, TimeUnit.SECONDS)

        await().atMost(5, TimeUnit.SECONDS).untilAsserted {
            assertEquals(1, sampleService.getRequestCount())
            assertNotNull(reqShieldCache.get("product", "product-$testProductId"))
        }
    }

    @Test
    fun `ReqShieldCacheable test - request to 'sampleService' should be request count times (only update cache mode)`() {
        val executorService = Executors.newFixedThreadPool(100)

        val testProductId: String = UUID.randomUUID().toString()

        for (i in 1..100) {
            executorService.submit {
                sampleService.getProductOnlyUpdateCache(testProductId)
            }
        }

        executorService.shutdown()
        executorService.awaitTermination(3000, TimeUnit.SECONDS)

        await().atMost(5, TimeUnit.SECONDS).untilAsserted {
            assertEquals(100, sampleService.getRequestCount())
            assertNotNull(reqShieldCache.get("productOnlyUpdateCache", "product-$testProductId"))
        }
    }

    @Test
    fun `ReqShieldCacheable test - request to 'sampleService' should be only one times for global lock`() {
        val executorService = Executors.newFixedThreadPool(100)

        val testProductId: String = UUID.randomUUID().toString()

        for (i in 1..100) {
            executorService.submit {
                sampleService.getProductForGlobalLock(testProductId)
            }
        }

        executorService.shutdown()
        executorService.awaitTermination(3000, TimeUnit.SECONDS)

        Thread.sleep(1000)

        await().atMost(5, TimeUnit.SECONDS).untilAsserted {
            assertEquals(1, sampleService.getRequestCount())
            assertNotNull(reqShieldCache.get("product", "product-$testProductId"))
        }
    }

    @Test
    fun `ReqShieldCacheEvict test - after eviction, cache should be removed`() {
        // given
        val testProductId: String = UUID.randomUUID().toString()
        sampleService.getProduct(testProductId)

        await().atMost(5, TimeUnit.SECONDS).until {
            runCatching { reqShieldCache.get("product", "product-$testProductId") != null }.getOrDefault(false)
        }

        assertNotNull(reqShieldCache.get("product", "product-$testProductId"))

        // when
        sampleService.removeProduct(testProductId)

        // then
        await().atMost(5, TimeUnit.SECONDS).until {
            runCatching { reqShieldCache.get("product", "product-$testProductId") == null }.getOrDefault(false)
        }

        assertNull(reqShieldCache.get("product", "product-$testProductId"))
    }

    @Test
    fun `ReqShieldCacheable test - entry is stored under the raw Redis key cacheName and key joined by two colons`() {
        val testProductId: String = UUID.randomUUID().toString()

        sampleService.getProduct(testProductId)

        await().atMost(5, TimeUnit.SECONDS).untilAsserted {
            assertTrue(redisTemplate.hasKey("product::product-$testProductId"))
        }
        assertFalse(redisTemplate.hasKey("product-$testProductId"))
    }

    @Test
    fun `ReqShieldCacheable test - entry written under the raw key cacheName and key joined by two colons is read`() {
        val testProductId: String = UUID.randomUUID().toString()
        val legacyProduct = ExampleProduct(testProductId, "legacy")
        redisTemplate.opsForValue().set(
            "product::product-$testProductId",
            ReqShieldData(legacyProduct, 60_000),
            Duration.ofMillis(60_000),
        )

        val result = sampleService.getProduct(testProductId)

        assertEquals(legacyProduct, result)
        assertEquals(0, sampleService.getRequestCount())
    }
}
