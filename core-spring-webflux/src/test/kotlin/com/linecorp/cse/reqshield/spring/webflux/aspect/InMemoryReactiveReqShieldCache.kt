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

import com.linecorp.cse.reqshield.spring.webflux.cache.GlobalLockSupport
import com.linecorp.cse.reqshield.spring.webflux.cache.ReactiveReqShieldCache
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import reactor.core.publisher.Mono
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory stand-in for a distributed cache, with the same token semantics a Redis
 * implementation has: `SET NX PX` on lock and compare-and-delete on unlock.
 */
class InMemoryReactiveReqShieldCache<T> :
    ReactiveReqShieldCache<T>,
    GlobalLockSupport {
    private data class Entry<T>(val data: ReqShieldData<T>, val expiresAt: Long)

    private data class Lock(val token: String, val expiresAt: Long)

    private val store = ConcurrentHashMap<Pair<String, String>, Entry<T>>()
    private val locks = ConcurrentHashMap<String, Lock>()

    /** Name of the thread that ran the most recent write, to tell which scheduler performed it. */
    @Volatile
    var lastWriterThread: String? = null

    override fun get(
        cacheName: String,
        key: String,
    ): Mono<ReqShieldData<T>?> =
        Mono.fromCallable {
            val now = System.currentTimeMillis()
            store[cacheName to key]?.let { e -> if (now <= e.expiresAt) e.data else null }
        }

    override fun put(
        cacheName: String,
        key: String,
        value: ReqShieldData<T>,
        timeToLiveMillis: Long,
    ): Mono<Boolean> =
        Mono.fromCallable {
            lastWriterThread = Thread.currentThread().name
            val expiresAt = System.currentTimeMillis() + timeToLiveMillis
            store[cacheName to key] = Entry(value, expiresAt)
            true
        }

    override fun evict(
        cacheName: String,
        key: String,
    ): Mono<Boolean> = Mono.fromCallable { store.remove(cacheName to key) != null }

    override fun globalLock(
        lockKey: String,
        token: String,
        timeToLiveMillis: Long,
    ): Mono<Boolean> =
        Mono.fromCallable {
            val now = System.currentTimeMillis()
            // SET NX PX: only a key without a live lock can be taken, and the owner is remembered.
            val holder =
                locks.compute(lockKey) { _, current ->
                    if (current == null || now > current.expiresAt) {
                        Lock(token, now + timeToLiveMillis)
                    } else {
                        current
                    }
                }!!
            holder.token == token
        }

    override fun globalUnLock(
        lockKey: String,
        token: String,
    ): Mono<Boolean> =
        Mono.fromCallable {
            var released = false
            // Compare-and-delete: an owner whose lock already expired must not release the next owner's lock.
            locks.compute(lockKey) { _, current ->
                if (current != null && current.token == token) {
                    released = true
                    null
                } else {
                    current
                }
            }
            released
        }
}
