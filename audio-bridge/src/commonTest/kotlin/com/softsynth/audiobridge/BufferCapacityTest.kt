/*
 * Copyright 2026 Phil Burk, Mobileer
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.softsynth.audiobridge

import kotlin.test.Test
import kotlin.test.assertEquals

class BufferCapacityTest {

    @Test
    fun roundsUpToPowerOfTwo() {
        val expected = mapOf(
            Int.MIN_VALUE to 256,
            0 to 256,
            1 to 256,
            256 to 256,
            257 to 512,
            2028 to 2048,
            2048 to 2048,
            2049 to 4096,
            65535 to 65536,
            65536 to 65536,
            65537 to 65536,
            Int.MAX_VALUE to 65536
        )
        for ((frames, rounded) in expected) {
            assertEquals(rounded, roundUpToPowerOfTwo(frames, 256, 65536), "for $frames")
        }
    }

    @Test
    fun usesDefaultUnlessRequested() {
        fun capacityFor(request: Int) = AudioConfig.Builder()
            .apply { bufferCapacityInFrames = request }
            .build()
            .capacityOrDefault(1024)

        assertEquals(1024, AudioConfig.Builder().build().capacityOrDefault(1024))
        assertEquals(1024, capacityFor(0))
        assertEquals(1024, capacityFor(-1))
        assertEquals(3000, capacityFor(3000))
    }
}
