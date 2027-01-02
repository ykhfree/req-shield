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
package com.linecorp.cse.reqshield.support.utils

import com.linecorp.cse.reqshield.support.constant.ConfigValues.GET_CACHE_INTERVAL_MILLIS
import io.kotest.property.Arb
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.negativeInt
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CommonUtilsPropertyTest {
    private val timesToLive = Arb.long(0L..365L * 24 * 60 * 60 * 1000)
    private val percents = Arb.int(0..100)

    /** More than the test needs between two clock reads, so a slow machine does not change the answer. */
    private val clockMarginMillis = 60_000L

    @Test
    fun entryShouldBeRefreshedOnceTheShareOfItsTimeToLiveIsOver() {
        runBlocking {
            checkAll(timesToLive, percents, Arb.long(1L..1_000_000L)) { timeToLive, percent, distance ->
                // Whole numbers. The function rounds in floating point, so the exact millisecond is left out.
                val threshold = timeToLive * percent / 100
                val now = System.currentTimeMillis()

                assertTrue(decideToUpdateCache(now - threshold - distance, timeToLive, percent), "after the threshold")
                assertFalse(
                    decideToUpdateCache(now - threshold + clockMarginMillis + distance, timeToLive, percent),
                    "before the threshold",
                )
            }
        }
    }

    @Test
    fun entryThatIsDueShouldStayDueForASmallerShare() {
        runBlocking {
            checkAll(timesToLive, Arb.long(0L..365L * 24 * 60 * 60 * 1000), percents, percents) { timeToLive, age, one, other ->
                val createdAt = System.currentTimeMillis() - age

                // The larger share is asked first, so the clock only moves towards the smaller one
                if (decideToUpdateCache(createdAt, timeToLive, maxOf(one, other))) {
                    assertTrue(decideToUpdateCache(createdAt, timeToLive, minOf(one, other)))
                }
            }
        }
    }

    @Test
    fun pollWaitShouldGrowUpToThePollInterval() {
        runBlocking {
            // The wait grows only for the first indexes
            checkAll(Arb.choice(Arb.int(0..6), Arb.int(0 until Int.MAX_VALUE))) { waitIndex ->
                val wait = representativePollMillis(waitIndex)

                assertTrue(wait in 1..GET_CACHE_INTERVAL_MILLIS, "wait $wait")
                assertTrue(wait <= representativePollMillis(waitIndex + 1), "the next wait is shorter")
            }
        }
    }

    @Test
    fun negativeWaitIndexShouldBeRejected() {
        runBlocking {
            checkAll(Arb.negativeInt()) { waitIndex ->
                assertThrows<IllegalArgumentException> { representativePollMillis(waitIndex) }
            }
        }
    }
}
