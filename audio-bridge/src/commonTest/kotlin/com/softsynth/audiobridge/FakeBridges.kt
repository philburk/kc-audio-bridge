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
import kotlinx.coroutines.test.TestCoroutineScheduler

internal const val TEST_RATE = 48000

/**
 * Time measured in audio frames.
 * It advances when a coroutine calls delay(), and when something pretends to block the thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SimulatedClock(private val scheduler: TestCoroutineScheduler) {
    private var blockedFrames = 0L

    val now: Long
        get() = scheduler.currentTime * TEST_RATE / 1000 + blockedFrames

    /** Pretend that the thread was blocked or preempted. */
    fun block(frames: Long) {
        blockedFrames += frames
    }
}

/** The parts that are the same for input and output. */
internal abstract class FakeBridge(
    protected val clock: SimulatedClock,
    private val capacity: Int,
    protected val burst: Int,
    private val channels: Int,
    private val rate: Int,
    private val startDelay: Long,
    private val burstPeriod: Int = burst
) : AudioBridge {
    var isStarted = false
        private set
    var startCount = 0
        private set
    var stopCount = 0
        private set
    var closeCount = 0
        private set
    protected var nextBurstTime = 0L
    protected var xruns = 0
    var startResult = AudioResult.OK

    /** Catch up with everything that the hardware has done since the last call. */
    protected fun update() {
        while (isStarted && nextBurstTime <= clock.now) {
            transferBurst()
            nextBurstTime += burstPeriod
        }
    }

    protected abstract fun transferBurst()

    override fun open() = AudioResult.OK

    override fun start(): AudioResult {
        startCount++
        if (startResult == AudioResult.OK && !isStarted) {
            isStarted = true
            nextBurstTime = clock.now + startDelay + burst
        }
        return startResult
    }

    override fun stop() {
        stopCount++
        isStarted = false
    }

    override fun close() {
        closeCount++
    }

    override fun getChannelCount() = channels
    override fun getFramesPerBurst() = burst
    override fun getSampleRate() = rate
    override fun getCurrentDeviceName() = "Fake"
    override fun getBufferCapacityInFrames() = capacity

    override fun getXRunCount(): Int {
        update()
        return xruns
    }
}

/**
 * @param isBlocking if true then write() blocks like Android and desktop, else it is like the web
 * @param keepsPlaying if true then the read position does not stop when the output underflows
 */
internal class FakeOutput(
    clock: SimulatedClock,
    private val capacity: Int = 1024,
    burst: Int = 512,
    rate: Int = TEST_RATE,
    startDelay: Long = 0,
    private val isBlocking: Boolean = true,
    private val keepsPlaying: Boolean = false
) : FakeBridge(clock, capacity, burst, 2, rate, startDelay), AudioOutputBridge {
    private var isUnderflowing = false
    var framesWritten = 0L
        private set
    private var framesPlayed = 0L
    var highestFullness = 0L
        private set
    var peak = 0.0f
        private set
    var isBroken = false
    var isStuck = false

    override fun transferBurst() {
        if (framesWritten == 0L || isStuck) return
        val available = framesWritten - framesPlayed
        if (available < burst) {
            if (!isUnderflowing) xruns++
            isUnderflowing = true
        } else {
            isUnderflowing = false
        }
        framesPlayed += if (keepsPlaying) burst.toLong() else minOf(available, burst.toLong())
    }

    override fun write(buffer: FloatArray, offsetFrames: Int, numFrames: Int): Int {
        if (isBroken) return -1
        var numWritten = 0
        while (true) {
            update()
            val room = capacity - (framesWritten - framesPlayed)
            val count = minOf(room, (numFrames - numWritten).toLong()).toInt()
            framesWritten += count
            numWritten += count
            highestFullness = maxOf(highestFullness, framesWritten - framesPlayed)
            if (numWritten == numFrames || !isBlocking) break
            clock.block(nextBurstTime - clock.now)
        }
        for (i in offsetFrames * 2 until (offsetFrames + numWritten) * 2) {
            peak = maxOf(peak, buffer[i])
        }
        return numWritten
    }

    override fun getBufferedFrames(): Int {
        update()
        return (framesWritten - framesPlayed).toInt()
    }
}

/**
 * Each sample is the number of the frame, starting at one, so that a gap can be detected.
 *
 * @param pipelineFrames if positive then report the fullness like Android does, estimated from
 *        the time and including this many frames that are not ready to be read
 * @param burstPeriod time between bursts. If this is not equal to the burst then the clock drifts.
 */
internal class FakeInput(
    clock: SimulatedClock,
    private val capacity: Int = 1024,
    burst: Int = 512,
    private val channels: Int = 1,
    rate: Int = TEST_RATE,
    startDelay: Long = 100,
    private val pipelineFrames: Int = 0,
    burstPeriod: Int = burst
) : FakeBridge(clock, capacity, burst, channels, rate, startDelay, burstPeriod), AudioInputBridge {
    private val fifo = ArrayDeque<Float>()
    private var isOverflowing = false
    var framesCaptured = 0L
        private set
    var isSilent = false
    var isBroken = false

    val framesAvailable: Int
        get() {
            update()
            return fifo.size
        }

    override fun transferBurst() {
        if (isSilent) return
        val overflowed = fifo.size + burst > capacity
        repeat(burst) {
            framesCaptured++
            if (fifo.size < capacity) fifo.addLast(framesCaptured.toFloat())
        }
        if (overflowed && !isOverflowing) xruns++
        isOverflowing = overflowed
    }

    override fun read(buffer: FloatArray, offsetFrames: Int, numFrames: Int): Int {
        if (isBroken) return -1
        update()
        val count = minOf(numFrames, fifo.size)
        for (i in 0 until count) {
            val sample = fifo.removeFirst()
            for (channel in 0 until channels) {
                buffer[(offsetFrames + i) * channels + channel] = sample
            }
        }
        return count
    }

    override fun getBufferedFrames(): Int {
        update()
        if (pipelineFrames == 0) return fifo.size
        val framesSinceBurst = clock.now - (nextBurstTime - burst)
        return fifo.size + framesSinceBurst.toInt() + pipelineFrames
    }
}
