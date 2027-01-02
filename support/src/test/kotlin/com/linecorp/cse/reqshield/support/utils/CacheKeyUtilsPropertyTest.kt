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

import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The key must hold all the information of the arguments. These tests read the arguments back from the key with a
 * decoder of their own: if that works for every argument list, no two argument lists can share a key.
 */
class CacheKeyUtilsPropertyTest {
    /** Mostly texts of the characters that the encoder gives a meaning, since plain texts rarely reach its rules. */
    private val texts: Arb<String> =
        Arb.choice(
            Arb
                .list(Arb.element(",", " ", "[", "]", "{", "}", "=", "\\", "0", "e", "a", "null", "SimpleKey [", "\uD83D\uDE00"), 0..6)
                .map { it.joinToString("") },
            Arb.string(0..10),
        )

    /** A null, a text, a list or a map. Containers hold such values again, up to [depth] levels. */
    private fun values(depth: Int): Arb<Any?> {
        val leaves = Arb.choice(Arb.constant(null), texts)
        if (depth == 0) return leaves

        val inner = values(depth - 1)
        val entries = Arb.bind(inner, inner) { key, value -> key to value }
        return Arb.choice(leaves, Arb.list(inner, 0..3), Arb.list(entries, 0..3).map { it.toMap() })
    }

    @Test
    fun severalArgumentsShouldBeReadableFromTheirKey() {
        runBlocking {
            checkAll(Arb.list(values(depth = 3), 2..4)) { args ->
                val decoded = KeyDecoder(cacheKeyOfArguments(args.toTypedArray())).argumentList()

                // The text of the decoded values also shows the order of map entries, which equals() ignores
                assertEquals(args, decoded)
                assertEquals(args.toString(), decoded.toString())
            }
        }
    }

    @Test
    fun singleContainerShouldBeReadableFromItsKey() {
        runBlocking {
            checkAll(Arb.list(values(depth = 2), 0..4)) { list ->
                assertEquals(list, KeyDecoder(cacheKeyOfArguments(arrayOf(list))).singleValue())
            }
        }
    }

    @Test
    fun singleTextShouldOnlyGetItsBackslashesDoubled() {
        runBlocking {
            checkAll(texts) { text ->
                assertEquals(text.split("\\").joinToString("\\\\"), cacheKeyOfArguments(arrayOf(text)))
            }
        }
    }

    @Test
    fun arrayShouldGetTheKeyOfTheListWithTheSameElements() {
        runBlocking {
            checkAll(Arb.list(values(depth = 2), 0..4)) { list ->
                assertEquals(cacheKeyOfValue(list), cacheKeyOfValue(list.toTypedArray()))
            }
        }
    }

    private enum class Container { LIST, MAP_KEY, MAP_VALUE }

    @Test
    fun containersShouldBeAcceptedUpTo32Levels() {
        runBlocking {
            checkAll(Arb.list(Arb.enum<Container>(), 1..64)) { containers ->
                val value =
                    containers.fold("a" as Any) { inner, container ->
                        when (container) {
                            Container.LIST -> listOf(inner)
                            Container.MAP_KEY -> mapOf(inner to "v")
                            Container.MAP_VALUE -> mapOf("k" to inner)
                        }
                    }

                if (containers.size <= 32) {
                    assertEquals(value, KeyDecoder(cacheKeyOfValue(value)).singleValue())
                } else {
                    assertThrows<IllegalArgumentException> { cacheKeyOfValue(value) }
                }
            }
        }
    }

    /** Reads the key layout that [cacheKeyOfArguments] documents. Each text that is not in that layout fails. */
    private class KeyDecoder(
        private val key: String,
    ) {
        private var position = 0

        fun argumentList(): List<Any?> {
            expect("SimpleKey ")
            return singleValue() as List<*>
        }

        fun singleValue(): Any? = value().also { check(position == key.length) { "Text after the value at $position in '$key'" } }

        private fun value(): Any? =
            when (key[position]) {
                '[' -> parts('[', ']') { value() }
                '{' ->
                    parts('{', '}') {
                        val entryKey = value()
                        expect("=")
                        entryKey to value()
                    }.toMap()
                else -> nullOrText()
            }

        private fun <P> parts(
            open: Char,
            close: Char,
            part: () -> P,
        ): List<P> {
            expect(open.toString())
            val parts = mutableListOf<P>()
            while (key[position] != close) {
                if (parts.isNotEmpty()) expect(", ")
                parts += part()
            }
            expect(close.toString())
            return parts
        }

        private fun nullOrText(): String? {
            if (key.startsWith("\\0", position)) return null.also { position += 2 }
            if (key.startsWith("\\e", position)) return "".also { position += 2 }

            val text = StringBuilder()
            while (position < key.length && key[position] !in ",[]{}=") {
                if (key[position] == '\\') position++
                text.append(key[position++])
            }
            check(text.isNotEmpty()) { "No text at $position in '$key'" }
            return text.toString()
        }

        private fun expect(text: String) {
            check(key.startsWith(text, position)) { "No '$text' at $position in '$key'" }
            position += text.length
        }
    }
}
