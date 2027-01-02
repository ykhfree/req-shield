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
package com.linecorp.cse.reqshield.reactor

import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** Runs random lock calls of several instances and compares each answer with a plain map of the lock holders. */
class KeyLocalLockPropertyTest {
    private sealed interface Call {
        val key: String
        val lockType: LockType
    }

    private data class TryLock(
        override val key: String,
        override val lockType: LockType,
        val instance: Int,
    ) : Call

    /** Uses the token number [token] of all tokens given out so far, which is often one of another or a past holder. */
    private data class UnLock(
        override val key: String,
        override val lockType: LockType,
        val instance: Int,
        val token: Int,
    ) : Call

    private class Holder(
        val token: String,
        val expired: Boolean,
    )

    // The lock type is a suffix of the lock key, so keys that end like one could meet the lock of another key
    private val keys = Arb.element("a", "a_CREATE", "a_UPDATE", "")
    private val lockTypes = Arb.enum<LockType>()
    private val instances = Arb.int(0..2)
    private val calls: Arb<List<Call>> =
        Arb.list(
            Arb.choice(
                Arb.bind(keys, lockTypes, instances, ::TryLock),
                Arb.bind(keys, lockTypes, instances, Arb.int(0..5), ::UnLock),
            ),
            0..40,
        )

    @Test
    fun onlyTheCurrentHolderShouldKeepOthersOutAndReleaseTheLock() {
        // All instances share one lock map. A lock of the last one is over as soon as it is taken.
        val locks = listOf(KeyLocalLock(60_000), KeyLocalLock(60_000), KeyLocalLock(-60_000))
        val expiringInstance = 2

        runBlocking {
            checkAll(calls) { calls ->
                // Keys of this run only: the lock map is shared with all other runs and tests of this JVM
                val run = UUID.randomUUID().toString()
                val holders = mutableMapOf<Pair<String, LockType>, Holder>()
                val tokens = mutableListOf<String>()

                calls.forEach { call ->
                    val lockKey = call.key to call.lockType
                    val holder = holders[lockKey]
                    when (call) {
                        is TryLock -> {
                            // An empty Mono (null here) means that the lock was not acquired
                            val token: String? = locks[call.instance].tryLock(run + call.key, call.lockType).block()

                            assertEquals(holder == null || holder.expired, token != null, "$call")
                            if (token != null) {
                                assertFalse(token in tokens, "a token was given out twice")
                                tokens += token
                                holders[lockKey] = Holder(token, call.instance == expiringInstance)
                            }
                        }
                        is UnLock -> {
                            val token = tokens.getOrNull(call.token) ?: "never given out"
                            val released = locks[call.instance].unLock(run + call.key, call.lockType, token).block()!!

                            if (holder?.token != token) {
                                assertFalse(released, "$call released a lock of another holder")
                            } else {
                                // The monitor may already have removed an expired lock
                                if (!holder.expired) assertTrue(released, "$call")
                                holders.remove(lockKey)
                            }
                        }
                    }
                }

                holders.forEach { (lockKey, holder) ->
                    val released = locks[0].unLock(run + lockKey.first, lockKey.second, holder.token).block()!!
                    if (!holder.expired) assertTrue(released, "the holder of $lockKey lost its lock")
                }
            }
        }
    }
}
