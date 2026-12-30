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

package com.linecorp.cse.reqshield.support.key

/**
 * Puts the cache name of a Spring annotation in front of a key, and takes it off again.
 *
 * The Spring adapters give `ReqShield` the key with the cache name in front, so the locks and signals of two caches
 * that use the same key stay apart. The cache bean gets the cache name and the key apart.
 */
class CacheNamePrefix(
    cacheName: String,
) {
    private val prefix = "$cacheName::"

    /** The key that `ReqShield` and its locks get: the cache name, `::` and [key]. */
    fun addTo(key: String): String = prefix + key

    /**
     * The key of the call from a key of [addTo]. It cuts the prefix by its length, so a `::` inside the cache name or
     * the key cannot move the cut.
     */
    fun removeFrom(prefixedKey: String): String = prefixedKey.substring(prefix.length)
}
