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
package com.linecorp.cse.reqshield.support.config

import com.linecorp.cse.reqshield.support.constant.ConfigValues.UNLIMITED_LOCK_ENTRIES
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.negativeLong
import io.kotest.property.arbitrary.positiveLong
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalLockLimitPropertyTest {
    /** Each rejected value logs a warning, so these checks run fewer times than the default of 1000. */
    private val loggedIterations = 100

    private val blanks = Arb.element("", " ", "\t", "\n", "  ")

    @AfterEach
    fun restoreDefault() {
        LocalLockLimit.maxEntries = UNLIMITED_LOCK_ENTRIES
    }

    @Test
    fun cappedMapShouldRefuseExactlyTheSizesFromItsCapOn() {
        runBlocking {
            checkAll(Arb.positiveLong(), Arb.long(0L..Long.MAX_VALUE)) { cap, size ->
                LocalLockLimit.maxEntries = cap

                assertEquals(size >= cap, LocalLockLimit.rejectsNewEntry(size))
                // Random sizes rarely fall next to the cap
                assertFalse(LocalLockLimit.rejectsNewEntry(cap - 1))
                assertTrue(LocalLockLimit.rejectsNewEntry(cap))
            }
        }
    }

    @Test
    fun everyNonNegativeNumberShouldBeReadWithBlanksAroundIt() {
        runBlocking {
            checkAll(Arb.long(0L..Long.MAX_VALUE), blanks, blanks) { cap, before, after ->
                assertEquals(cap, LocalLockLimit.parseMaxEntries("$before$cap$after"))
            }
        }
    }

    @Test
    fun negativeNumberShouldNotChangeTheCap() {
        runBlocking {
            checkAll(loggedIterations, Arb.positiveLong(), Arb.negativeLong()) { cap, negative ->
                LocalLockLimit.maxEntries = cap

                assertNull(LocalLockLimit.parseMaxEntries("$negative"))
                LocalLockLimit.applyConfiguredValue("$negative")
                assertEquals(cap, LocalLockLimit.maxEntries)
            }
        }
    }
}
