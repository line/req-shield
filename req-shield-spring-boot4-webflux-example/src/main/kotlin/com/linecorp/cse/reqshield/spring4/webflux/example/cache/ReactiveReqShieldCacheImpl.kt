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

package com.linecorp.cse.reqshield.spring4.webflux.example.cache

import com.linecorp.cse.reqshield.spring.webflux.cache.GlobalLockSupport
import com.linecorp.cse.reqshield.spring.webflux.cache.ReactiveReqShieldCache
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import org.springframework.data.redis.core.ReactiveRedisOperations
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.stereotype.Service
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * Compare-and-delete: the lock is only released when it still holds the caller's token, so an owner
 * whose lock already expired cannot release the lock of the next owner.
 */
private const val UNLOCK_SCRIPT = "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end"

/** Stores each entry under the Redis key `"{cacheName}::{key}"`. */
@Service
class ReactiveReqShieldCacheImpl<T>(
    private val redisOperations: ReactiveRedisOperations<String, ReqShieldData<T>>,
    private val redisOperationsForGlobalLock: ReactiveRedisOperations<String, String>,
) : ReactiveReqShieldCache<T>,
    GlobalLockSupport {
    override fun get(
        cacheName: String,
        key: String,
    ): Mono<ReqShieldData<T>?> = redisOperations.opsForValue()[redisKeyOf(cacheName, key)]

    override fun put(
        cacheName: String,
        key: String,
        value: ReqShieldData<T>,
        timeToLiveMillis: Long,
    ): Mono<Boolean> = redisOperations.opsForValue().set(redisKeyOf(cacheName, key), value, Duration.ofMillis(timeToLiveMillis))

    override fun evict(
        cacheName: String,
        key: String,
    ): Mono<Boolean> = redisOperations.opsForValue().delete(redisKeyOf(cacheName, key))

    override fun globalLock(
        lockKey: String,
        token: String,
        timeToLiveMillis: Long,
    ): Mono<Boolean> = redisOperationsForGlobalLock.opsForValue().setIfAbsent(lockKey, token, Duration.ofMillis(timeToLiveMillis))

    override fun globalUnLock(
        lockKey: String,
        token: String,
    ): Mono<Boolean> =
        redisOperationsForGlobalLock
            .execute(RedisScript.of(UNLOCK_SCRIPT, Long::class.java), listOf(lockKey), listOf(token))
            .next()
            .map { it == 1L }
            .defaultIfEmpty(false)

    companion object {
        /**
         * The Redis key of an entry: `{cacheName}::{key}`, the layout of `RedisCacheManager`. Versions before 1.4.0 gave
         * the cache bean this key, so the entries that they wrote stay readable.
         */
        private fun redisKeyOf(
            cacheName: String,
            key: String,
        ) = "$cacheName::$key"
    }
}
