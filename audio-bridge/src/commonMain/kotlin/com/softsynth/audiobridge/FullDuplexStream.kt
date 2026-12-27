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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * Reads from an input stream, processes the audio, and writes it to an output stream.
 *
 * The output is kept nearly full, to prevent glitches, and the input is kept nearly empty,
 * to reduce latency. Writing to the output sets the pace. Reading from the input never blocks.
 *
 * The output is more important than the input. So the output plays from the beginning, and keeps playing
 * if the input is late or fails. Any missing input is replaced by silence.
 *
 * The caller opens the bridges before calling [run], and closes them afterwards.
 *
 * @param inputBridge an open input, or null for output only
 * @param outputBridge an open output
 * @param framesPerBlock number of frames passed to the [Processor] in each call
 * @param trimExcessInput if true then discard input when a glitch, or clock drift, has added latency.
 *        Recovery from an output glitch needs [AudioBridge.getXRunCount] for the output.
 *        Correction for clock drift needs [AudioBridge.getBufferedFrames] for both bridges.
 */
class FullDuplexStream internal constructor(
    val inputBridge: AudioInputBridge?,
    val outputBridge: AudioOutputBridge,
    val framesPerBlock: Int,
    val trimExcessInput: Boolean,
    private val timeSource: TimeSource
) {
    constructor(
        inputBridge: AudioInputBridge?,
        outputBridge: AudioOutputBridge,
        framesPerBlock: Int = outputBridge.getFramesPerBurst(),
        trimExcessInput: Boolean = true
    ) : this(inputBridge, outputBridge, framesPerBlock, trimExcessInput, TimeSource.Monotonic)

    enum class State {
        /** Not running. */
        STOPPED,
        /** Filling the output and discarding input. The [Processor] is given silence. */
        PRIMING,
        /** Waiting for the input to arrive steadily. The [Processor] is given silence. */
        SETTLING,
        /** Passing the real input to the [Processor]. */
        RUNNING
    }

    fun interface Processor {
        /**
         * Called once for every block, starting with the first.
         *
         * The input is silent until the [state] is RUNNING. Check the state if you need real input.
         * After that, any missing input is replaced by silence.
         *
         * The buffers are interleaved and are reused for every call.
         *
         * @param input samples from the input, or an empty array if there is no input stream
         * @param output fill this with [numFrames] frames of audio
         */
        suspend fun process(input: FloatArray, output: FloatArray, numFrames: Int)
    }

    /** This may be read from any thread. */
    @Volatile
    var state: State = State.STOPPED
        private set

    /**
     * The latest measurements. This may be read from any thread.
     * The values are kept after the stream stops, until it is run again.
     */
    val statistics: Statistics
        get() = Statistics(
            framesRead = framesRead,
            framesWritten = framesWritten,
            inputBufferedFrames = inputBufferedFrames,
            outputBufferedFrames = outputBufferedFrames,
            inputXRuns = inputXRuns,
            outputXRuns = outputXRuns,
            inputFramesMissing = inputFramesMissing,
            inputFramesTrimmed = inputFramesTrimmed
        )

    // These are only written by the audio thread.
    @Volatile private var framesRead = 0L
    @Volatile private var framesWritten = 0L
    @Volatile private var inputBufferedFrames = 0
    @Volatile private var outputBufferedFrames = 0
    @Volatile private var inputXRuns = 0
    @Volatile private var outputXRuns = 0
    @Volatile private var inputFramesMissing = 0L
    @Volatile private var inputFramesTrimmed = 0L

    // Everything below is only used by the audio thread.
    private val inputChannels = inputBridge?.getChannelCount() ?: 0
    private val inputBuffer = FloatArray(framesPerBlock * inputChannels)
    private val outputBuffer = FloatArray(framesPerBlock * outputBridge.getChannelCount())
    private var sampleRate = 0
    private var outputCapacity = AudioBridge.UNKNOWN
    private var framesToFillOutput = 0L
    private var isOutputFilled = false
    private var hasInputArrived = false
    private var lastReadWasShort = false
    private var settlingFrames = 0
    private var steadyFrames = 0
    private var inputXRunBase = 0
    private var outputXRunBase = 0

    /**
     * What the input reports as its fullness when there is nothing left to read.
     * It is zero unless the platform includes frames that are still on their way from the microphone.
     */
    private var inputFloor = 0
    private var lowestExcess = Int.MAX_VALUE
    private var isExcessKnown = true
    private var windowFrames = 0
    private var framesToTrim = 0
    private var framesUntilDrain = 0L // positive after an output underflow

    init {
        require(framesPerBlock > 0) { "framesPerBlock must be positive, not $framesPerBlock" }
    }

    /**
     * Start both bridges and process audio until the coroutine is cancelled or there is an error.
     * The bridges are stopped at the end, but not closed.
     * It is OK if they were already started.
     *
     * Write errors end the stream. Read errors do not. The input is replaced by silence.
     *
     * On the web, a stopped input cannot be started again.
     * So close the bridges and open new ones before running again.
     *
     * @return the reason that the stream stopped
     */
    suspend fun run(processor: Processor): AudioResult {
        if (state != State.STOPPED) return AudioResult.ERROR_INVALID_STATE
        sampleRate = outputBridge.getSampleRate()
        if (sampleRate <= 0) return AudioResult.ERROR_INVALID_STATE
        if (inputBridge != null && inputBridge.getSampleRate() != sampleRate) {
            return AudioResult.ERROR_INVALID_FORMAT
        }

        reset()
        try {
            val inputResult = inputBridge?.start() ?: AudioResult.OK
            if (inputResult != AudioResult.OK) return inputResult
            val outputResult = outputBridge.start()
            if (outputResult != AudioResult.OK) return outputResult
            return runLoop(processor)
        } finally {
            try {
                inputBridge?.stop()
            } finally {
                outputBridge.stop()
                state = State.STOPPED
            }
        }
    }

    private fun reset() {
        framesRead = 0L
        framesWritten = 0L
        inputBufferedFrames = 0
        outputBufferedFrames = 0
        inputXRuns = 0
        outputXRuns = 0
        inputFramesMissing = 0L
        inputFramesTrimmed = 0L
        isOutputFilled = false
        hasInputArrived = false
        lastReadWasShort = false
        settlingFrames = 0
        steadyFrames = 0
        inputFloor = 0
        framesToTrim = 0
        framesUntilDrain = 0L
        startExcessWindow()
        outputCapacity = outputBridge.getBufferCapacityInFrames()
        // It is impossible to write twice the capacity without having filled the output.
        framesToFillOutput = if (outputCapacity > 0) 2L * outputCapacity
                else sampleRate.toLong() * DEFAULT_FILL_MSEC / 1000
        // If there is no input then there is nothing to wait for.
        state = if (inputBridge == null) State.RUNNING else State.PRIMING
    }

    private suspend fun runLoop(processor: Processor): AudioResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (state == State.RUNNING) {
                trimInput()
                readBlock()
            } else {
                if (state == State.PRIMING) discardInput() else readBlock()
                inputBuffer.fill(0.0f)
            }
            processor.process(inputBuffer, outputBuffer, framesPerBlock)
            val result = writeBlock()
            if (result != AudioResult.OK) return result
            updateState()
        }
    }

    private fun updateState() {
        if (!isOutputFilled && framesWritten >= framesToFillOutput) {
            isOutputFilled = true
            outputXRunBase = outputBridge.getXRunCount() // ignore underruns while starting
        }
        when (state) {
            State.PRIMING -> if (isOutputFilled) {
                if (hasInputArrived) {
                    state = State.SETTLING
                } else if (framesWritten >= sampleRate.toLong() * MAX_INPUT_WAIT_MSEC / 1000) {
                    startRunning() // Do not wait forever for a dead microphone.
                }
            }
            State.SETTLING -> {
                settlingFrames += framesPerBlock
                steadyFrames = if (lastReadWasShort) 0 else steadyFrames + framesPerBlock
                if (steadyFrames >= sampleRate * STEADY_MSEC / 1000
                    || settlingFrames >= sampleRate * MAX_SETTLING_MSEC / 1000) {
                    startRunning()
                }
            }
            State.RUNNING -> {
                if (isOutputFilled) {
                    val xruns = countXRuns(outputBridge, outputXRunBase)
                    if (xruns > outputXRuns) {
                        // Let the output fill again, using the input that piled up, and then drain the rest.
                        // Filling takes almost no time, so also wait for some hardware bursts.
                        framesUntilDrain = framesToFillOutput / 2 + sampleRate * BURST_WAIT_MSEC / 1000
                        startExcessWindow()
                    }
                    outputXRuns = xruns
                }
                if (inputBridge != null) {
                    inputXRuns = countXRuns(inputBridge, inputXRunBase)
                    checkExcessWindow()
                }
            }
            State.STOPPED -> {}
        }
    }

    private fun startRunning() {
        outputXRunBase = outputBridge.getXRunCount()
        inputXRunBase = inputBridge?.getXRunCount() ?: 0
        startExcessWindow()
        state = State.RUNNING
    }

    private fun countXRuns(bridge: AudioBridge, base: Int): Int {
        val count = bridge.getXRunCount()
        return if (count == AudioBridge.UNKNOWN || base == AudioBridge.UNKNOWN) AudioBridge.UNKNOWN
                else count - base
    }

    /** Empty the input. The limit is only needed for an input that never runs out of data. */
    private fun discardInput() {
        val input = inputBridge ?: return
        queryFullness()
        var framesLeft = sampleRate
        while (framesLeft > 0) {
            val numRead = input.read(inputBuffer, 0, framesPerBlock)
            if (numRead <= 0) break
            hasInputArrived = true
            framesRead += numRead
            framesLeft -= numRead
        }
    }

    /** Read one block without waiting. Replace any missing input with silence. */
    private fun readBlock() {
        queryFullness()
        val input = inputBridge ?: return
        var numRead = 0
        var isError = false
        while (numRead < framesPerBlock) {
            val result = input.read(inputBuffer, numRead, framesPerBlock - numRead)
            if (result <= 0) {
                isError = result < 0
                break
            }
            numRead += result
        }
        framesRead += numRead
        lastReadWasShort = numRead < framesPerBlock
        if (lastReadWasShort) {
            inputBuffer.fill(0.0f, numRead * inputChannels, inputBuffer.size)
            if (state == State.RUNNING) {
                inputFramesMissing += framesPerBlock - numRead
            }
        }
        measureExcess(numRead, isError)
    }

    /** These are measured together, just before reading, so that they can be added. */
    private fun queryFullness() {
        inputBufferedFrames = inputBridge?.getBufferedFrames() ?: 0
        outputBufferedFrames = outputBridge.getBufferedFrames()
    }

    /**
     * Measure how much more input is buffered than is needed.
     *
     * If this thread is preempted then the output drains by the same amount that the input fills.
     * So their sum does not change, and the loop will recover by itself. The sum only increases when the
     * output underflows, or if the clocks drift. That is latency that will not go away by itself.
     *
     * Note that the output fullness may be negative if the hardware kept playing. In that case the late
     * frames will be skipped so no latency was added.
     */
    private fun measureExcess(numRead: Int, isError: Boolean) {
        if (inputBufferedFrames == AudioBridge.UNKNOWN
            || outputBufferedFrames == AudioBridge.UNKNOWN
            || outputCapacity == AudioBridge.UNKNOWN) {
            isExcessKnown = false
            return
        }
        val inputRemaining = inputBufferedFrames - numRead
        if (lastReadWasShort && !isError) {
            inputFloor = maxOf(0, inputRemaining) // because there was nothing left to read
        }
        val excess = inputRemaining - inputFloor + outputBufferedFrames - outputCapacity
        lowestExcess = minOf(lowestExcess, excess)
    }

    private fun startExcessWindow() {
        lowestExcess = Int.MAX_VALUE
        isExcessKnown = true
        windowFrames = 0
    }

    /**
     * Decide whether to trim the input.
     *
     * Soon after an output underflow, remove all of the excess. There has just been a glitch
     * so it is better to recover quickly than to wait and cause another one. If that removes slightly too
     * much then the next short read will be padded with silence, just like when SETTLING.
     *
     * At other times the excess is from clock drift. Use the lowest value over a longer time because that
     * is not affected by the size of the hardware bursts.
     */
    private fun checkExcessWindow() {
        val minTrim = sampleRate * MIN_TRIM_MSEC / 1000
        if (framesUntilDrain > 0) {
            // If the hardware kept playing then the output cannot start to fill until we catch up.
            if (outputBufferedFrames < 0 && outputBufferedFrames != AudioBridge.UNKNOWN) return
            framesUntilDrain -= framesPerBlock
            if (framesUntilDrain > 0) return
            if (trimExcessInput) {
                if (!isExcessKnown) {
                    framesToTrim = Int.MAX_VALUE // everything that can be read
                } else if (lowestExcess > minTrim) {
                    framesToTrim = lowestExcess
                }
            }
            startExcessWindow()
            return
        }
        windowFrames += framesPerBlock
        if (windowFrames < sampleRate * TRIM_WINDOW_MSEC / 1000) return
        if (trimExcessInput && isExcessKnown && lowestExcess > maxOf(minTrim, framesPerBlock)) {
            framesToTrim = lowestExcess
        }
        startExcessWindow()
    }

    private fun trimInput() {
        val input = inputBridge ?: return
        while (framesToTrim > 0) {
            val numRead = input.read(inputBuffer, 0, minOf(framesToTrim, framesPerBlock))
            if (numRead <= 0) break
            framesToTrim -= numRead
            framesRead += numRead
            inputFramesTrimmed += numRead
        }
        framesToTrim = 0
    }

    /** Write one block. Wait if the output is full. */
    private suspend fun writeBlock(): AudioResult {
        // On most platforms this blocks until everything has been written.
        var offset = outputBridge.write(outputBuffer, 0, framesPerBlock)
        if (offset < 0) return AudioResult.ERROR_INTERNAL
        framesWritten += offset
        if (offset == framesPerBlock) return AudioResult.OK

        // Web audio starts asynchronously so allow extra time for the first frames to be played.
        val timeoutMillis = if (isOutputFilled) WRITE_TIMEOUT_MSEC else START_TIMEOUT_MSEC
        val pollMillis = maxOf(1L, 1000L * outputBridge.getFramesPerBurst() / sampleRate)
        val startTime = timeSource.markNow()
        while (offset < framesPerBlock) {
            if (startTime.elapsedNow().inWholeMilliseconds >= timeoutMillis) {
                return AudioResult.ERROR_TIMEOUT
            }
            delay(pollMillis)
            val numWritten = outputBridge.write(outputBuffer, offset, framesPerBlock - offset)
            if (numWritten < 0) return AudioResult.ERROR_INTERNAL
            offset += numWritten
            framesWritten += numWritten
        }
        return AudioResult.OK
    }

    private companion object {
        const val DEFAULT_FILL_MSEC = 200 // if the output capacity is not known
        const val MAX_INPUT_WAIT_MSEC = 1000
        const val STEADY_MSEC = 100
        const val MAX_SETTLING_MSEC = 1000
        const val TRIM_WINDOW_MSEC = 1000
        const val MIN_TRIM_MSEC = 5
        const val BURST_WAIT_MSEC = 20
        const val START_TIMEOUT_MSEC = 5000L
        const val WRITE_TIMEOUT_MSEC = 1000L
    }
}

/**
 * Measurements from a [FullDuplexStream].
 * Values that are not supported by the platform are [AudioBridge.UNKNOWN].
 */
data class Statistics(
    /** Total frames read, including any that were discarded. */
    val framesRead: Long,
    /** Total frames written, including those written before RUNNING. */
    val framesWritten: Long,
    /** See [AudioBridge.getBufferedFrames]. The sum of the two is the latency caused by buffering. */
    val inputBufferedFrames: Int,
    /** This may be negative. See [AudioBridge.getBufferedFrames]. */
    val outputBufferedFrames: Int,
    /** Number of times the input overflowed since RUNNING began. */
    val inputXRuns: Int,
    /** Number of times the output ran empty since RUNNING began. */
    val outputXRuns: Int,
    /** Input frames that were not available in time, since RUNNING began, and were replaced by silence. */
    val inputFramesMissing: Long,
    /** Input frames that were discarded to reduce latency. */
    val inputFramesTrimmed: Long
)
