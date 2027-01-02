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
package com.linecorp.cse.reqshield.kotlin.coroutine

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import com.linecorp.cse.reqshield.kotlin.coroutine.config.ReqShieldConfiguration
import com.linecorp.cse.reqshield.kotlin.coroutine.config.ReqShieldWorkMode
import com.linecorp.cse.reqshield.support.constant.ConfigValues.GLOBAL_CREATION_FRONT_KEY_PREFIX
import com.linecorp.cse.reqshield.support.exception.ClientException
import com.linecorp.cse.reqshield.support.exception.code.ErrorCode
import com.linecorp.cse.reqshield.support.key.RequestKey
import com.linecorp.cse.reqshield.support.model.ReqShieldData
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choose
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ReqShieldPropertyTest {
    private companion object {
        const val TIME_TO_LIVE_MILLIS = 600_000L

        // A request that hangs fails the test
        const val REQUEST_TIMEOUT_MILLIS = 10_000L
        const val OVERTAKING_VALUE = "overtaking"
    }

    private enum class Failure { NONE, READ, SUPPLIER, WRITE }

    private sealed interface Step {
        val key: String
    }

    /**
     * One request. [value] is the value of its supplier, and [failure] is the client function that throws.
     * With [overtaken], another request writes the entry [OVERTAKING_VALUE] during the supplier call.
     */
    private data class Request(
        override val key: String,
        val value: String?,
        val failure: Failure,
        val overtaken: Boolean,
    ) : Step

    private data class Evict(
        override val key: String,
    ) : Step

    /** Makes the entry old enough for a refresh. */
    private data class Age(
        override val key: String,
    ) : Step

    private data class Entry(
        val value: String?,
        val old: Boolean,
    )

    private val keys = Arb.element("a", "b")
    private val failures = Arb.choose(5 to Failure.NONE, 1 to Failure.READ, 1 to Failure.SUPPLIER, 1 to Failure.WRITE)
    private val requests: Arb<Step> = Arb.bind(keys, Arb.element("v1", "v2", "v3", null), failures, Arb.boolean(), ::Request)
    private val steps: Arb<List<Step>> = Arb.list(Arb.choose(4 to requests, 1 to keys.map(::Evict), 2 to keys.map(::Age)), 0..15)

    private val reqShieldLogger = LoggerFactory.getLogger(ReqShield::class.java) as Logger
    private val originalLevel: Level? = reqShieldLogger.level

    @BeforeEach
    fun muteExpectedFailures() {
        // Each generated failure of a background task logs a stack trace
        reqShieldLogger.level = Level.OFF
    }

    @AfterEach
    fun restoreLogLevel() {
        reqShieldLogger.level = originalLevel
    }

    /**
     * Runs random steps one after the other and compares the cache, the answers and the supplier calls with a plain
     * map. Background tasks run on the caller's thread, so their result is there when the request returns.
     */
    @Test
    fun requestsShouldAnswerLikeAPlainCacheAndLeaveNoLockBehind() {
        // The client functions never suspend, so an unconfined task ends before launch returns
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, _ -> })

        runBlocking {
            checkAll(
                Arb.boolean(),
                Arb.boolean(),
                Arb.enum<ReqShieldWorkMode>(),
                Arb.element(null, "tenant"),
                steps,
            ) { global, lockTimesOut, workMode, storeScope, steps ->
                val run = UUID.randomUUID().toString()
                val store = ProbeStore()
                var failure = Failure.NONE
                val config =
                    ReqShieldConfiguration<String>(
                        setCacheFunction = { key, data, _ ->
                            if (failure == Failure.WRITE) error("write")
                            store.cache[key] = data
                            true
                        },
                        getCacheFunction = { key -> if (failure == Failure.READ) error("read") else store.read(key) },
                        globalLockFunction = { key, token, ttl -> store.lock(key, token, ttl) },
                        globalUnLockFunction = { key, token -> store.unlock(key, token) },
                        isLocalLock = !global,
                        // With a negative timeout each lock is over as soon as it is taken, so each write is a late one
                        lockTimeoutMillis = if (lockTimesOut) -60_000 else 60_000,
                        scope = scope,
                        // A lock that was left behind then fails the test soon, not after 60 reads
                        maxAttemptGetCache = 2,
                        reqShieldWorkMode = workMode,
                        storeScopeFunction = storeScope?.let { scope -> { _ -> scope } },
                    )
                val shield = ReqShield(config)
                val refreshLock = if (workMode == ReqShieldWorkMode.ONLY_CREATE_CACHE) shield.localRefreshLock else config.keyLock
                val model = mutableMapOf<String, Entry>()
                val refreshedKeys = mutableSetOf<String>()

                steps.forEach { step ->
                    val key = run + step.key
                    // The configured lock guards a store, so it gets the cache key. The locks inside the JVM get the scoped key
                    val scopedKey = RequestKey.of(key, storeScope).scoped
                    val refreshLockKey = if (workMode == ReqShieldWorkMode.ONLY_CREATE_CACHE) scopedKey else key
                    val creationOfKey = RequestLock(config.keyLock, key, LockType.CREATE)
                    val refreshOfKey = RequestLock(refreshLock, refreshLockKey, LockType.UPDATE)
                    val frontOfKey = RequestLock(shield.creationFrontLock, GLOBAL_CREATION_FRONT_KEY_PREFIX + scopedKey, LockType.CREATE)
                    val entry = model[step.key]
                    when (step) {
                        is Evict -> {
                            store.cache.remove(key)
                            model.remove(step.key)
                        }
                        is Age -> {
                            store.cache.computeIfPresent(key) { _, data -> data.copy(createdAt = data.createdAt - TIME_TO_LIVE_MILLIS) }
                            if (entry != null) model[step.key] = entry.copy(old = true)
                        }
                        is Request -> {
                            failure = step.failure
                            var supplierCalls = 0
                            var locked = false
                            var frontLocked = false
                            val supplier: suspend () -> String? = {
                                supplierCalls++
                                if (!lockTimesOut) {
                                    locked = (if (entry == null) creationOfKey else refreshOfKey).isHeld()
                                    frontLocked = frontOfKey.isHeld()
                                }
                                if (step.overtaken) store.cache[key] = ReqShieldData(OVERTAKING_VALUE, TIME_TO_LIVE_MILLIS)
                                if (step.failure == Failure.SUPPLIER) error("supplier") else step.value
                            }
                            // Only a ClientException is an answer. A timeout or another exception fails the test
                            val answer =
                                try {
                                    withTimeout(REQUEST_TIMEOUT_MILLIS) {
                                        Result.success(shield.getAndSetReqShieldData(key, supplier, TIME_TO_LIVE_MILLIS).value)
                                    }
                                } catch (e: ClientException) {
                                    Result.failure(e)
                                }

                            val expectedError =
                                when {
                                    step.failure == Failure.READ -> ErrorCode.GET_CACHE_ERROR
                                    entry == null && step.failure == Failure.SUPPLIER -> ErrorCode.SUPPLIER_ERROR
                                    else -> null
                                }
                            if (expectedError != null) {
                                assertEquals(expectedError, (answer.exceptionOrNull() as? ClientException)?.errorCode, "$step")
                            } else {
                                assertEquals(if (entry != null) entry.value else step.value, answer.getOrThrow(), "$step")
                            }

                            val needsSupplier = step.failure != Failure.READ && (entry == null || entry.old)
                            // With a global lock, a JVM asks for the refresh lock of a key once in 50 ms, so a second
                            // refresh may be left out
                            val mayBeSkipped = entry != null && refreshLock is KeyGlobalLock && step.key in refreshedKeys
                            if (!(mayBeSkipped && supplierCalls == 0)) {
                                assertEquals(if (needsSupplier) 1 else 0, supplierCalls, "supplier calls of $step")
                            }
                            if (supplierCalls == 1) {
                                if (entry != null) refreshedKeys += step.key
                                if (step.overtaken) model[step.key] = Entry(OVERTAKING_VALUE, old = false)
                                val hasLock = entry != null || workMode != ReqShieldWorkMode.ONLY_UPDATE_CACHE
                                if (!lockTimesOut) {
                                    assertEquals(hasLock, locked, "lock during the supplier call of $step")
                                    assertEquals(hasLock && global && entry == null, frontLocked, "front lock during $step")
                                }
                                // A late write must not replace the entry of another request. Without a lock, no write is late
                                val superseded = step.overtaken && lockTimesOut && hasLock
                                if (step.failure == Failure.NONE && !superseded) model[step.key] = Entry(step.value, old = false)
                            }

                            if (!lockTimesOut) {
                                assertFalse(creationOfKey.isHeld(), "$step left the creation lock behind")
                                assertFalse(refreshOfKey.isHeld(), "$step left the refresh lock behind")
                                assertFalse(frontOfKey.isHeld(), "$step left the front lock behind")
                            }
                            assertNull(shield.creationSignals.find(if (global) scopedKey else key), "$step left its creation signal behind")
                            assertNull(shield.refreshSignals.find(scopedKey), "$step left its refresh signal behind")
                        }
                    }

                    assertEquals(
                        model.mapKeys { run + it.key }.mapValues { it.value.value },
                        store.cache.mapValues { it.value.value },
                        "cache after $step",
                    )
                }
            }
        }
    }

    /** One lock that a request may take. */
    private class RequestLock(
        private val lock: KeyLock,
        private val key: String,
        private val lockType: LockType,
    ) {
        suspend fun isHeld(): Boolean {
            val token = lock.tryLock(key, lockType) ?: return true
            assertTrue(lock.unLock(key, lockType, token), "the $lockType lock of $key was not released")
            return false
        }
    }

    @Test
    fun concurrentRequestsShouldCallTheSupplierOnceForEachKey() {
        runBlocking {
            checkAll(
                iterations = 50,
                Arb.boolean(),
                Arb.boolean(),
                Arb.list(Arb.int(0..2), 2..12),
                Arb.long(0L..10L),
            ) { global, onlyCreate, keyOfRequest, supplierMillis ->
                val run = UUID.randomUUID().toString()
                val shield = ProbeShields.instance(ProbeStore(), global, onlyCreate = onlyCreate)
                val supplierCalls = ConcurrentHashMap<Int, AtomicInteger>()

                val answers =
                    ProbeShields.burst(keyOfRequest.size) { request ->
                        val key = keyOfRequest[request]
                        val supplier: suspend () -> String? = {
                            val count = supplierCalls.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                            delay(supplierMillis)
                            "value $count of $key"
                        }
                        // Each request has its own thread of the burst, so the requests run in parallel
                        runBlocking {
                            withTimeout(REQUEST_TIMEOUT_MILLIS) {
                                shield.getAndSetReqShieldData("$run-$key", supplier, 10_000).value
                            }
                        }
                    }

                assertEquals(keyOfRequest.map { "value 1 of $it" }, answers.map { it.first })
                assertEquals(keyOfRequest.toSet(), supplierCalls.keys.toSet())
                assertTrue(supplierCalls.values.all { it.get() == 1 }, "supplier calls: $supplierCalls")
            }
        }
    }
}
