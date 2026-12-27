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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FullDuplexStreamTest {
    private val block = 64

    private fun TestScope.newClock() = SimulatedClock(testScheduler)

    private fun TestScope.newStream(
        input: AudioInputBridge?,
        output: AudioOutputBridge,
        framesPerBlock: Int = block,
        trim: Boolean = true
    ) = FullDuplexStream(input, output, framesPerBlock, trim, testTimeSource)

    /**
     * Run until [seconds] of audio have been processed while RUNNING.
     * [onBlock] is not called for the blocks before that, and they are not counted.
     * Return null if cancelled as planned.
     */
    private suspend fun TestScope.runFor(
        stream: FullDuplexStream,
        seconds: Double,
        onBlock: suspend (startFrame: Long, input: FloatArray, output: FloatArray) -> Unit = { _, _, _ -> }
    ): AudioResult? {
        var result: AudioResult? = null
        var frames = 0L
        launch {
            result = stream.run { input, output, numFrames ->
                if (stream.state == FullDuplexStream.State.RUNNING) {
                    onBlock(frames, input, output)
                    frames += numFrames
                    if (frames >= seconds * TEST_RATE) currentCoroutineContext().cancel()
                }
            }
        }.join()
        return result
    }

    /** Detects input that was lost, or replaced by silence. */
    private class GapDetector {
        private var previous = -1.0f
        var gaps = 0
            private set

        fun check(input: FloatArray) {
            for (sample in input) {
                if (previous >= 0.0f && sample != previous + 1.0f) gaps++
                previous = sample
            }
        }
    }

    /** Finds the lowest latency between two times. The lowest is not affected by the bursts. */
    private class LatencyMeter(private val input: FakeInput, private val output: FakeOutput) {
        private var lowest = Int.MAX_VALUE

        fun measure() {
            lowest = minOf(lowest, input.framesAvailable + output.getBufferedFrames())
        }

        fun takeLowest(): Int = lowest.also { lowest = Int.MAX_VALUE }
    }

    @Test
    fun outputPlaysFromTheBeginningWithSilentInput() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        val statesSeen = mutableListOf<FullDuplexStream.State>()
        var framesProcessed = 0L
        launch {
            stream.run { samples, out, numFrames ->
                assertEquals(framesProcessed, output.framesWritten, "every block is processed")
                framesProcessed += numFrames
                if (statesSeen.lastOrNull() != stream.state) statesSeen.add(stream.state)
                if (stream.state == FullDuplexStream.State.RUNNING) {
                    assertTrue(samples.all { it > 0.0f }, "real input")
                    currentCoroutineContext().cancel()
                } else {
                    assertTrue(samples.all { it == 0.0f }, "silent input")
                }
                out.fill(0.5f)
            }
        }.join()
        assertEquals(
            listOf(
                FullDuplexStream.State.PRIMING,
                FullDuplexStream.State.SETTLING,
                FullDuplexStream.State.RUNNING
            ),
            statesSeen
        )
        assertEquals(0.5f, output.peak)
    }

    @Test
    fun outputPlaysWithSilentMicrophone() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock).apply { isSilent = true }
        var framesProcessed = 0L
        launch {
            newStream(input, output).run { _, _, numFrames ->
                assertEquals(framesProcessed, output.framesWritten)
                framesProcessed += numFrames
                if (framesProcessed >= 3L * TEST_RATE) currentCoroutineContext().cancel()
            }
        }.join()
        assertEquals(3L * TEST_RATE, framesProcessed)
        assertEquals(0, output.getXRunCount())
    }

    @Test
    fun waitsForOutputToFillAndInputToArrive() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val inputDelay = TEST_RATE * 3L / 10
        val input = FakeInput(clock, startDelay = inputDelay)
        val stream = newStream(input, output)
        var firstTime = -1L
        runFor(stream, 0.5) { _, samples, out ->
            if (firstTime < 0) {
                firstTime = clock.now
                assertEquals(FullDuplexStream.State.RUNNING, stream.state)
                assertEquals(1024L, output.highestFullness)
                assertTrue(input.framesCaptured > 0)
                assertTrue(samples.all { it > 0.0f }, "real input in the first block")
            }
            out.fill(0.5f)
        }
        assertTrue(firstTime > inputDelay)
        assertTrue(firstTime < inputDelay + TEST_RATE * 2 / 10, "took $firstTime frames")
        assertEquals(0.5f, output.peak)
        assertEquals(0L, stream.statistics.inputFramesMissing)
    }

    private suspend fun TestScope.checkSteady(input: FakeInput, output: FakeOutput, framesPerBlock: Int) {
        val stream = newStream(input, output, framesPerBlock)
        val detector = GapDetector()
        val lowestOutput = output.getBufferCapacityInFrames() - output.getFramesPerBurst() - framesPerBlock
        val highestInput = maxOf(input.getFramesPerBurst(), output.getFramesPerBurst()) * 2 + framesPerBlock
        assertNull(runFor(stream, 5.0) { _, samples, _ ->
            detector.check(samples)
            val stats = stream.statistics
            assertTrue(stats.outputBufferedFrames >= lowestOutput, "output is nearly full, $stats")
            assertTrue(stats.inputBufferedFrames <= highestInput, "input is nearly empty, $stats")
        })
        val stats = stream.statistics
        assertEquals(0, detector.gaps)
        assertEquals(0L, stats.inputFramesMissing)
        assertEquals(0L, stats.inputFramesTrimmed)
        assertEquals(0, stats.inputXRuns)
        assertEquals(0, stats.outputXRuns)
        assertEquals(output.framesWritten, stats.framesWritten)
    }

    @Test
    fun steadyWithLargeBurstsAndSmallBlocks() = runTest {
        val clock = newClock()
        checkSteady(FakeInput(clock, burst = 512), FakeOutput(clock, burst = 512), 64)
    }

    @Test
    fun steadyWithBlocksOfOneBurst() = runTest {
        val clock = newClock()
        checkSteady(FakeInput(clock, burst = 512), FakeOutput(clock, burst = 512), 512)
    }

    @Test
    fun steadyWithInputBurstsLargerThanOutputBursts() = runTest {
        val clock = newClock()
        checkSteady(
            FakeInput(clock, capacity = 3840, burst = 960),
            FakeOutput(clock, capacity = 1536, burst = 192),
            64
        )
    }

    /** The web does not block. It starts asynchronously, and later than the usual write timeout. */
    @Test
    fun steadyWhenPollingAndStartingLate() = runTest {
        val clock = newClock()
        checkSteady(
            FakeInput(clock, capacity = 2048, burst = 128, startDelay = 2L * TEST_RATE),
            FakeOutput(clock, capacity = 2048, burst = 128, startDelay = 2L * TEST_RATE, isBlocking = false),
            64
        )
    }

    @Test
    fun recoversFromShortPreemption() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock, capacity = 4096)
        val input = FakeInput(clock, capacity = 8192)
        val stream = newStream(input, output)
        val detector = GapDetector()
        val meter = LatencyMeter(input, output)
        val stallAt = 2L * TEST_RATE
        var before = 0
        var lowestOutput = Int.MAX_VALUE
        runFor(stream, 5.0) { startFrame, samples, _ ->
            detector.check(samples)
            if (startFrame == stallAt) {
                before = meter.takeLowest()
                clock.block(3500)
            }
            if (startFrame > stallAt) {
                lowestOutput = minOf(lowestOutput, stream.statistics.outputBufferedFrames)
            }
            if (startFrame == 3L * TEST_RATE) meter.takeLowest()
            meter.measure()
        }
        val stats = stream.statistics
        assertTrue(lowestOutput < 1500, "the output drained, lowest = $lowestOutput")
        assertEquals(0, detector.gaps)
        assertEquals(0, stats.outputXRuns)
        assertEquals(0, stats.inputXRuns)
        assertEquals(0L, stats.inputFramesTrimmed)
        assertEquals(before, meter.takeLowest())
    }

    /** The default sizes on the web should survive a busy main thread. The old size did not. */
    @Test
    fun largerWebBuffersSurviveBusyMainThread() = runTest {
        for ((outputCapacity, expectedXRuns) in listOf(2048 to 1, 4096 to 0)) {
            val clock = newClock()
            val output = FakeOutput(clock, outputCapacity, burst = 128, isBlocking = false)
            val input = FakeInput(clock, outputCapacity * 2, burst = 128)
            val stream = newStream(input, output)
            runFor(stream, 3.0) { startFrame, _, _ ->
                if (startFrame == 1L * TEST_RATE) clock.block(TEST_RATE * 75L / 1000)
            }
            val stats = stream.statistics
            assertEquals(expectedXRuns, stats.outputXRuns, "capacity = $outputCapacity, $stats")
            assertEquals(0, stats.inputXRuns, "capacity = $outputCapacity, $stats")
        }
    }

    /** Return the latency in frames that was added by an underflow, measured a few seconds later. */
    private suspend fun TestScope.measureLatencyAdded(
        pipelineFrames: Int,
        trim: Boolean,
        checkStatistics: (Statistics) -> Unit
    ): Int {
        val clock = newClock()
        val output = FakeOutput(clock, capacity = 4096)
        val input = FakeInput(clock, capacity = 16384, pipelineFrames = pipelineFrames)
        val stream = newStream(input, output, trim = trim)
        val meter = LatencyMeter(input, output)
        var before = 0
        runFor(stream, 8.0) { startFrame, _, _ ->
            if (startFrame == 2L * TEST_RATE) {
                before = meter.takeLowest()
                clock.block(10000)
            }
            if (startFrame == 6L * TEST_RATE) meter.takeLowest()
            meter.measure()
        }
        checkStatistics(stream.statistics)
        return meter.takeLowest() - before
    }

    @Test
    fun trimsLatencyAddedByUnderflow() = runTest {
        val added = measureLatencyAdded(pipelineFrames = 0, trim = true) { stats ->
            assertEquals(1, stats.outputXRuns)
            assertEquals(0, stats.inputXRuns)
            assertTrue(stats.inputFramesTrimmed in 5000..7000, "$stats")
            assertEquals(0L, stats.inputFramesMissing)
        }
        assertTrue(added < TEST_RATE * 5 / 1000, "added $added")
    }

    @Test
    fun trimmingCanBeTurnedOff() = runTest {
        val added = measureLatencyAdded(pipelineFrames = 0, trim = false) { stats ->
            assertEquals(1, stats.outputXRuns)
            assertEquals(0L, stats.inputFramesTrimmed)
        }
        assertTrue(added > 5000, "added $added")
    }

    @Test
    fun trimsWhenFullnessIncludesPipeline() = runTest {
        val added = measureLatencyAdded(pipelineFrames = 2000, trim = true) { stats ->
            assertTrue(stats.inputFramesTrimmed in 5000..7000, "$stats")
            assertEquals(0L, stats.inputFramesMissing)
        }
        assertTrue(added < TEST_RATE * 5 / 1000, "added $added")
    }

    /**
     * These are the sizes used by the demo on a Mac.
     * The input used to stay almost full after a glitch because the excess was less than two blocks.
     */
    @Test
    fun drainsInputSoonAfterGlitch() = runTest {
        for (blockSize in listOf(64, 512)) {
            for (stall in listOf(2000L, 2500L, 3000L, 4800L, 10000L)) {
                val clock = newClock()
                val output = FakeOutput(clock, capacity = 1024)
                val input = FakeInput(clock, capacity = 2048)
                val stream = newStream(input, output, framesPerBlock = blockSize)
                val label = "blockSize = $blockSize, stall = $stall"
                var glitchTime = -1L
                var highestBefore = 0
                var highestAfter = 0
                var xrunsAfterGlitch = -1
                runFor(stream, 4.0) { startFrame, _, _ ->
                    val buffered = stream.statistics.inputBufferedFrames
                    if (startFrame >= 2L * TEST_RATE && glitchTime < 0) {
                        clock.block(stall)
                        glitchTime = clock.now
                    } else if (glitchTime < 0) {
                        highestBefore = maxOf(highestBefore, buffered)
                    } else if (clock.now > glitchTime + TEST_RATE / 10) {
                        if (xrunsAfterGlitch < 0) xrunsAfterGlitch = stream.statistics.inputXRuns
                        highestAfter = maxOf(highestAfter, buffered)
                    }
                }
                val stats = stream.statistics
                assertEquals(1, stats.outputXRuns, "$label, $stats")
                assertEquals(xrunsAfterGlitch, stats.inputXRuns, "$label, $stats")
                assertTrue(highestAfter <= highestBefore + TEST_RATE * 5 / 1000,
                    "$label, input was $highestBefore, then $highestAfter, $stats")
                assertTrue(stats.inputFramesMissing <= 512 + blockSize, "$label, $stats")
            }
        }
    }

    /** Android can count output underruns but the input timestamp might not be available. */
    @Test
    fun drainsInputAfterGlitchWhenInputFullnessIsUnknown() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock, capacity = 1024)
        val fakeInput = FakeInput(clock, capacity = 8192)
        val input = object : AudioInputBridge by fakeInput {
            override fun getBufferedFrames() = AudioBridge.UNKNOWN
        }
        val stream = newStream(input, output)
        val meter = LatencyMeter(fakeInput, output)
        var before = 0
        runFor(stream, 4.0) { startFrame, _, _ ->
            if (startFrame == 2L * TEST_RATE) {
                before = meter.takeLowest()
                clock.block(4800)
            }
            if (startFrame == 3L * TEST_RATE) meter.takeLowest()
            meter.measure()
        }
        val stats = stream.statistics
        assertTrue(stats.inputFramesTrimmed > 0, "$stats")
        assertTrue(stats.inputFramesMissing <= 512 + block, "$stats")
        assertTrue(meter.takeLowest() - before < TEST_RATE * 5 / 1000, "$stats")
    }

    /** The input and output are often different devices. */
    @Test
    fun trimsWhenInputClockIsFaster() = runTest {
        for (blockSize in listOf(64, 512)) {
            val clock = newClock()
            val output = FakeOutput(clock, capacity = 1024)
            val input = FakeInput(clock, capacity = 2048, burst = 512, burstPeriod = 511)
            val stream = newStream(input, output, framesPerBlock = blockSize)
            var highestInput = 0
            runFor(stream, 60.0) { _, _, _ ->
                highestInput = maxOf(highestInput, stream.statistics.inputBufferedFrames)
            }
            val stats = stream.statistics
            // Desktop reports an overrun if the input is full before a read.
            assertTrue(highestInput < 2048, "blockSize = $blockSize, highest = $highestInput, $stats")
            assertEquals(0, stats.inputXRuns, "blockSize = $blockSize, $stats")
            assertEquals(0, stats.outputXRuns, "blockSize = $blockSize, $stats")
            assertTrue(stats.inputFramesTrimmed > 0, "blockSize = $blockSize, $stats")
        }
    }

    /** Android reports frames that cannot be read yet. They must not be mistaken for latency. */
    @Test
    fun doesNotTrimPipeline() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock, capacity = 1536, burst = 192)
        val input = FakeInput(clock, capacity = 3840, burst = 960, pipelineFrames = 2000)
        val stream = newStream(input, output)
        val detector = GapDetector()
        runFor(stream, 5.0) { _, samples, _ -> detector.check(samples) }
        assertEquals(0L, stream.statistics.inputFramesTrimmed)
        assertEquals(0, detector.gaps)
    }

    @Test
    fun reportsNegativeFullnessAndDoesNotTrim() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock, capacity = 4096, keepsPlaying = true)
        val input = FakeInput(clock, capacity = 16384)
        val stream = newStream(input, output)
        val detector = GapDetector()
        val meter = LatencyMeter(input, output)
        var before = 0
        var lowestOutput = Int.MAX_VALUE
        runFor(stream, 6.0) { startFrame, samples, _ ->
            detector.check(samples)
            if (startFrame == 2L * TEST_RATE) {
                before = meter.takeLowest()
                clock.block(10000)
            }
            if (startFrame == 4L * TEST_RATE) meter.takeLowest()
            lowestOutput = minOf(lowestOutput, stream.statistics.outputBufferedFrames)
            meter.measure()
        }
        assertTrue(lowestOutput < -5000, "lowest = $lowestOutput")
        assertEquals(1, stream.statistics.outputXRuns)
        assertEquals(0L, stream.statistics.inputFramesTrimmed)
        assertEquals(0, detector.gaps)
        assertEquals(before, meter.takeLowest())
    }

    @Test
    fun withoutInputThereIsNoWait() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val stream = newStream(null, output)
        var firstWritten = -1L
        runFor(stream, 1.0) { startFrame, samples, _ ->
            if (startFrame == 0L) firstWritten = output.framesWritten
            assertEquals(0, samples.size)
        }
        assertEquals(0L, firstWritten)
        assertEquals(0, stream.statistics.outputXRuns)
        assertEquals(0L, stream.statistics.inputFramesMissing)
        assertEquals(1, output.stopCount)
    }

    /** Like the web when there is no microphone. */
    @Test
    fun withoutInputTheOutputMayStartLate() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock, 2048, 128, startDelay = 3L * TEST_RATE, isBlocking = false)
        assertNull(runFor(newStream(null, output), 1.0))
    }

    @Test
    fun silentMicrophoneOnlyDelaysForOneSecond() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock).apply { isSilent = true }
        val stream = newStream(input, output)
        var firstWritten = -1L
        runFor(stream, 1.0) { startFrame, samples, _ ->
            if (startFrame == 0L) firstWritten = output.framesWritten
            assertTrue(samples.all { it == 0.0f })
        }
        assertTrue(firstWritten in TEST_RATE..(TEST_RATE * 11L / 10), "waited $firstWritten")
        assertTrue(stream.statistics.inputFramesMissing >= TEST_RATE)
    }

    @Test
    fun readErrorsBecomeSilence() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock, channels = 2)
        val stream = newStream(input, output)
        assertNull(runFor(stream, 2.0) { startFrame, samples, _ ->
            if (startFrame == TEST_RATE.toLong()) input.isBroken = true
            if (startFrame > TEST_RATE) assertTrue(samples.all { it == 0.0f })
        })
        val stats = stream.statistics
        assertTrue(stats.inputFramesMissing in (TEST_RATE - 2L * block)..TEST_RATE.toLong(), "$stats")
        assertEquals(0L, stats.inputFramesTrimmed)
        assertEquals(0, stats.outputXRuns)
    }

    @Test
    fun writeErrorEndsTheStream() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        val result = runFor(stream, 5.0) { startFrame, _, _ ->
            if (startFrame == TEST_RATE.toLong()) output.isBroken = true
        }
        assertEquals(AudioResult.ERROR_INTERNAL, result)
        checkStoppedNotClosed(stream, input, output)
    }

    @Test
    fun timesOutIfOutputNeverStarts() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock, isBlocking = false).apply { isStuck = true }
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        assertEquals(AudioResult.ERROR_TIMEOUT, runFor(stream, 5.0))
        assertTrue(testScheduler.currentTime in 5000L..5100L)
        checkStoppedNotClosed(stream, input, output)
    }

    @Test
    fun timesOutIfOutputGetsStuck() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock, isBlocking = false)
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        var stuckTime = 0L
        val result = runFor(stream, 5.0) { startFrame, _, _ ->
            if (startFrame == TEST_RATE.toLong()) {
                output.isStuck = true
                stuckTime = testScheduler.currentTime
            }
        }
        assertEquals(AudioResult.ERROR_TIMEOUT, result)
        assertTrue(testScheduler.currentTime - stuckTime in 1000L..1100L)
        checkStoppedNotClosed(stream, input, output)
    }

    @Test
    fun cancellationStopsTheBridges() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        assertNull(runFor(stream, 1.0))
        checkStoppedNotClosed(stream, input, output)
    }

    @Test
    fun exceptionInProcessorStopsTheBridges() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        assertFailsWith<IllegalArgumentException> {
            stream.run { _, _, _ -> throw IllegalArgumentException("test") }
        }
        checkStoppedNotClosed(stream, input, output)
    }

    private fun checkStoppedNotClosed(stream: FullDuplexStream, input: FakeInput, output: FakeOutput) {
        assertEquals(FullDuplexStream.State.STOPPED, stream.state)
        assertEquals(1, input.stopCount)
        assertEquals(1, output.stopCount)
        assertEquals(0, input.closeCount)
        assertEquals(0, output.closeCount)
    }

    @Test
    fun canRunAgain() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        runFor(stream, 2.0)
        val firstWritten = stream.statistics.framesWritten
        assertNull(runFor(stream, 1.0))
        assertTrue(stream.statistics.framesWritten < firstWritten, "statistics start again")
    }

    @Test
    fun startErrorIsReturned() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock).apply { startResult = AudioResult.ERROR_UNAVAILABLE }
        val input = FakeInput(clock)
        val stream = newStream(input, output)
        assertEquals(AudioResult.ERROR_UNAVAILABLE, runFor(stream, 1.0))
        assertEquals(1, input.stopCount)
        assertEquals(FullDuplexStream.State.STOPPED, stream.state)
    }

    @Test
    fun mismatchedSampleRatesAreRejected() = runTest {
        val clock = newClock()
        val output = FakeOutput(clock)
        val input = FakeInput(clock, rate = 44100)
        assertEquals(AudioResult.ERROR_INVALID_FORMAT, runFor(newStream(input, output), 1.0))
        assertEquals(0, input.startCount)
        assertEquals(0, output.startCount)
    }

    /** A bridge that does not support the queries should still work. */
    @Test
    fun worksWhenFullnessIsUnknown() = runTest {
        val clock = newClock()
        val fakeOutput = FakeOutput(clock)
        val fakeInput = FakeInput(clock)
        val output = object : AudioOutputBridge by fakeOutput {
            override fun getBufferCapacityInFrames() = AudioBridge.UNKNOWN
            override fun getBufferedFrames() = AudioBridge.UNKNOWN
            override fun getXRunCount() = AudioBridge.UNKNOWN
        }
        val input = object : AudioInputBridge by fakeInput {
            override fun getBufferCapacityInFrames() = AudioBridge.UNKNOWN
            override fun getBufferedFrames() = AudioBridge.UNKNOWN
            override fun getXRunCount() = AudioBridge.UNKNOWN
        }
        val stream = newStream(input, output)
        val detector = GapDetector()
        assertNull(runFor(stream, 3.0) { _, samples, _ -> detector.check(samples) })
        val stats = stream.statistics
        assertEquals(0, detector.gaps)
        assertEquals(AudioBridge.UNKNOWN, stats.outputXRuns)
        assertEquals(AudioBridge.UNKNOWN, stats.inputXRuns)
        assertEquals(AudioBridge.UNKNOWN, stats.outputBufferedFrames)
        assertEquals(0L, stats.inputFramesTrimmed)
    }
}
