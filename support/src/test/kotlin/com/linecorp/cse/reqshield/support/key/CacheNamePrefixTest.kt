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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class CacheNamePrefixTest {
    @Test
    fun addToShouldPutTheCacheNameAndTheSeparatorInFront() {
        assertEquals("product::1", CacheNamePrefix("product").addTo("1"))
    }

    @Test
    fun removeFromShouldGiveBackTheKeyOfAddTo() {
        val prefix = CacheNamePrefix("product")

        assertEquals("1", prefix.removeFrom(prefix.addTo("1")))
    }

    @Test
    fun separatorInsideTheCacheNameAndTheKeyShouldSurviveTheRoundTrip() {
        val prefix = CacheNamePrefix("a::b")

        assertEquals("c::d", prefix.removeFrom(prefix.addTo("c::d")))
    }

    @Test
    fun twoCacheNamesShouldGiveTwoKeysForTheSameKey() {
        assertNotEquals(CacheNamePrefix("product").addTo("1"), CacheNamePrefix("order").addTo("1"))
    }
}
