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
package com.linecorp.cse.reqshield.support.signal

import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** Runs random calls and compares the registry with a plain map after each of them. */
class ReleaseSignalsPropertyTest {
    private class Signal {
        var completions = 0
    }

    private sealed interface Call {
        val key: String
    }

    private data class Register(
        override val key: String,
        val token: String,
    ) : Call

    private data class Find(
        override val key: String,
    ) : Call

    private data class Release(
        override val key: String,
        val token: String,
    ) : Call

    // Few keys and tokens, so that the calls often meet: a takeover, a late release, a second release
    private val keys = Arb.element("a", "b")
    private val tokens = Arb.element("t1", "t2", "t3")
    private val calls: Arb<List<Call>> =
        Arb.list(
            Arb.choice(Arb.bind(keys, tokens, ::Register), keys.map(::Find), Arb.bind(keys, tokens, ::Release)),
            0..30,
        )

    @Test
    fun signalShouldCompleteOnceAndOnlyWhenItLeavesTheRegistry() {
        runBlocking {
            // A time limit that does not end during the test must change nothing
            checkAll(Arb.element(null, 3_600_000L), calls) { validMillis, calls ->
                val signals = ReleaseSignals<Signal>(validMillis) { it.completions++ }
                val registered = mutableListOf<Signal>()
                val open = mutableMapOf<String, Pair<String, Signal>>()

                calls.forEach { call ->
                    when (call) {
                        is Register -> {
                            val signal = Signal().also { registered += it }
                            signals.register(call.key, call.token, signal)
                            open[call.key] = call.token to signal
                        }
                        is Find -> assertSame(open[call.key]?.second, signals.find(call.key))
                        is Release -> {
                            signals.release(call.key, call.token)
                            if (open[call.key]?.first == call.token) open.remove(call.key)
                        }
                    }

                    val openSignals = open.values.map { it.second }
                    registered.forEach { assertEquals(if (it in openSignals) 0 else 1, it.completions, "after $call") }
                }
            }
        }
    }

    @Test
    fun signalWhoseTimeIsOverShouldNeverBeFoundAndCompleteOnce() {
        runBlocking {
            checkAll(calls) { calls ->
                // No time at all: each signal is over as soon as it is registered
                val signals = ReleaseSignals<Signal>(validMillis = 0) { it.completions++ }
                val registered = mutableListOf<Signal>()

                calls.forEach { call ->
                    when (call) {
                        is Register -> signals.register(call.key, call.token, Signal().also { registered += it })
                        is Find -> assertNull(signals.find(call.key))
                        is Release -> signals.release(call.key, call.token)
                    }
                }
                calls.forEach { assertNull(signals.find(it.key)) }

                registered.forEach { assertEquals(1, it.completions) }
            }
        }
    }
}
