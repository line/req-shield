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

package com.linecorp.cse.reqshield.spring4.webflux.kotlin.coroutine.example.cache

import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.cache.CoroutineReqShieldCache
import com.linecorp.cse.reqshield.spring.webflux.kotlin.coroutine.cache.GlobalLockSupport
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import kotlinx.coroutines.reactive.awaitFirstOrNull
import org.springframework.data.redis.core.*
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.stereotype.Service
import java.time.Duration

@Service
class CoroutineReqShieldCacheImpl<T>(
    private val redisOperations: ReactiveRedisOperations<String, ReqShieldData<T>>,
    private val redisOperationsForGlobalLock: ReactiveRedisOperations<String, String>,
) : CoroutineReqShieldCache<T>,
    GlobalLockSupport {
    override suspend fun get(
        cacheName: String,
        key: String,
    ): ReqShieldData<T>? = redisOperations.opsForValue().getAndAwait(redisKeyOf(cacheName, key))

    override suspend fun put(
        cacheName: String,
        key: String,
        value: ReqShieldData<T>,
        timeToLiveMillis: Long,
    ): Boolean = redisOperations.opsForValue().setAndAwait(redisKeyOf(cacheName, key), value, Duration.ofMillis(timeToLiveMillis))

    override suspend fun evict(
        cacheName: String,
        key: String,
    ): Boolean = redisOperations.opsForValue().deleteAndAwait(redisKeyOf(cacheName, key))

    /** `SET lockKey token NX PX ttl`: the stored token identifies the caller that owns the lock. */
    override suspend fun globalLock(
        lockKey: String,
        token: String,
        timeToLiveMillis: Long,
    ): Boolean =
        redisOperationsForGlobalLock
            .opsForValue()
            .setIfAbsentAndAwait(lockKey, token, Duration.ofMillis(timeToLiveMillis))

    /**
     * Compare-and-delete in a single atomic step, so an owner whose lock already expired can never
     * release the lock that the next owner has taken in the meantime.
     */
    override suspend fun globalUnLock(
        lockKey: String,
        token: String,
    ): Boolean =
        redisOperationsForGlobalLock
            .execute(UNLOCK_SCRIPT, listOf(lockKey), listOf(token))
            .awaitFirstOrNull() == 1L

    companion object {
        /**
         * The Redis key of an entry: `{cacheName}::{key}`, the layout of `RedisCacheManager`. Versions before 1.4.0 gave
         * the cache bean this key, so the entries that they wrote stay readable.
         */
        private fun redisKeyOf(
            cacheName: String,
            key: String,
        ) = "$cacheName::$key"

        /** Returns the number of keys deleted: 1 when this caller still owned the lock, 0 otherwise. */
        private val UNLOCK_SCRIPT: RedisScript<Long> =
            RedisScript.of(
                "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
                Long::class.java,
            )
    }
}
