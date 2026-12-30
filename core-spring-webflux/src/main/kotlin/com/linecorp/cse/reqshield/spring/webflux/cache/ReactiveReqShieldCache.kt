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

package com.linecorp.cse.reqshield.spring.webflux.cache

import com.linecorp.cse.reqshield.support.model.ReqShieldData
import reactor.core.publisher.Mono

/**
 * The cache behind `@ReqShieldCacheable` and `@ReqShieldCacheEvict`.
 *
 * Each call gets the `cacheName` of the annotation and the key of the call apart, so an implementation can pick the
 * cache of that name, for example with `CacheManager.getCache(cacheName)`. The key holds no cache name.
 *
 * `getCache` returns null for an unknown name if the manager has a fixed set of names. Throw an exception in that
 * case. If [get] returns no entry and [put] writes nothing instead, the cache is off and no error shows it.
 *
 * The implementation decides how a name and a key make an entry. Keep the entries of two cache names apart, also
 * when they use the same key. Versions before 1.4.0 gave the cache bean the key `"{cacheName}::{key}"`. Join the
 * two the same way to keep reading the entries that those versions wrote.
 *
 * An entry must expire in the store. `ReqShield` returns any entry that [get] finds, also an entry older than its
 * `timeToLiveMillis`; the age of an entry only starts a refresh in the background. A Spring `Cache` (for example of
 * a `CaffeineCacheManager`) has no TTL for each entry. For such a cache, set the expiry of the cache (for example
 * `expireAfterWrite`) to the longest `timeToLiveMillis` of the annotations that use it, and limit its size. A longer
 * expiry returns entries after their TTL. If the TTLs differ, use one cache name for each TTL, or treat an entry
 * older than its `timeToLiveMillis` as absent in [get].
 */
interface ReactiveReqShieldCache<T> {
    fun get(
        cacheName: String,
        key: String,
    ): Mono<ReqShieldData<T>?>

    fun put(
        cacheName: String,
        key: String,
        value: ReqShieldData<T>,
        timeToLiveMillis: Long,
    ): Mono<Boolean>

    fun evict(
        cacheName: String,
        key: String,
    ): Mono<Boolean>
}
