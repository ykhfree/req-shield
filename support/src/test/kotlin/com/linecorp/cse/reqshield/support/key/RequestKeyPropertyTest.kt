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

import io.kotest.property.Arb
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RequestKeyPropertyTest {
    /** Digits and colons spell the separator of the scoped key, so they are the texts that could confuse it. */
    private val texts: Arb<String> =
        Arb.choice(Arb.list(Arb.element(":", "0", "1", "2", "a"), 0..8).map { it.joinToString("") }, Arb.string(0..20))

    @Test
    fun scopeAndKeyShouldBeReadableFromTheScopedKey() {
        runBlocking {
            checkAll(texts, texts) { key, storeScope ->
                val requestKey = RequestKey.of(key, storeScope)

                // If both parts can be read back, no other scope and key can give this text
                val rest = requestKey.scoped.substringAfter(':')
                val scopeLength = requestKey.scoped.substringBefore(':').toInt()
                assertEquals(storeScope, rest.take(scopeLength))
                assertEquals(":$key", rest.drop(scopeLength))
                assertEquals(key, requestKey.cache)
            }
        }
    }

    @Test
    fun keyWithoutAScopeShouldStayAsItIs() {
        runBlocking {
            checkAll(texts) { key ->
                val requestKey = RequestKey.of(key, null)

                assertEquals(key, requestKey.cache)
                assertEquals(key, requestKey.scoped)
            }
        }
    }
}
