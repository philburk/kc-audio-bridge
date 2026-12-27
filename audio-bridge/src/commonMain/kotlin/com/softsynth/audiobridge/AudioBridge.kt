/*
 * Copyright 2025 Phil Burk, Mobileer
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
import kotlinx.coroutines.isActive
import kotlin.time.TimeSource

enum class AudioResult(val code: Int) {
    OK(0),
    ERROR_INVALID_FORMAT(-100),
    ERROR_UNAVAILABLE(-101),
    ERROR_INVALID_STATE(-102),
    ERROR_INTERNAL(-103),
    ERROR_TIMEOUT(-104),
}

enum class AudioPermissionState {
    GRANTED,
    DENIED,
    UNDETERMINED,
    NOT_SUPPORTED
}

data class AudioDeviceInfo(
    val id: Int,
    val name: String,
    val maxChannels: Int,
    val isDefault: Boolean
)

class AudioConfig internal constructor(
    val sampleRate: Int,
    val channels: Int,
    val framesPerBuffer: Int,
    val deviceId: Int,
    val bufferCapacityInFrames: Int
) {
    class Builder {
        var sampleRate: Int = 44100
        var channels: Int = 2
        var framesPerBuffer: Int = 256
        var deviceId: Int = -1

        /**
         * Requested size of the native buffer. Zero, or less, means use the default for the platform.
         *
         * A larger output buffer prevents glitches when the audio task is late, but it adds latency.
         * An input buffer should be at least as large as the output buffer. That does not add latency
         * if the input is read as soon as it arrives.
         *
         * The actual size may be different. On the web it is rounded up to a power of two.
         * On Android it will not be less than the default.
         * After calling open(), call [AudioBridge.getBufferCapacityInFrames] to get the actual size.
         */
        var bufferCapacityInFrames: Int = 0

        internal fun build(): AudioConfig {
            return AudioConfig(sampleRate, channels, framesPerBuffer, deviceId, bufferCapacityInFrames)
        }
    }

    /** The requested capacity, or [defaultFrames] if none was requested. */
    internal fun capacityOrDefault(defaultFrames: Int): Int =
        if (bufferCapacityInFrames > 0) bufferCapacityInFrames else defaultFrames
}

/** Both [min] and [max] must be powers of two. */
internal fun roundUpToPowerOfTwo(frames: Int, min: Int, max: Int): Int {
    var result = min
    while (result < frames && result < max) result *= 2
    return result
}

interface AudioBridge {
    /**
     * Open an audio stream using the configuration when created.
     * Allocate the audio resources.
     * @return AudioResult.OK if successful.
     */
    fun open(): AudioResult
    fun start(): AudioResult
    fun stop()
    fun close()

    /**
     * Get the number of samples in one frame.
     * This is valid after calling open().
     */
    fun getChannelCount(): Int

    /**
     * Get the internal size for one block of audio data that is typically
     * transferred at one time.
     * This is valid after calling open().
     */
    fun getFramesPerBurst(): Int

    /**
     * Get the number of frames transferred per second.
     * This may be different from the requested rate.
     * This is valid after calling open().
     */
    fun getSampleRate(): Int

    /**
     * Get the name of the device currently in use by this stream.
     * This is valid after calling open().
     */
    fun getCurrentDeviceName(): String

    /**
     * Get the actual size of the native buffer.
     * This may be different from the requested [AudioConfig.bufferCapacityInFrames].
     * This is valid after calling open().
     * @return size in frames, or UNKNOWN.
     */
    fun getBufferCapacityInFrames(): Int = UNKNOWN

    /**
     * Get the number of frames currently in the native buffer.
     *
     * For output, these are frames that were written but not yet played.
     * It may be negative if the hardware kept playing past the last frame written.
     * The size is then how many frames late the writer is.
     * So compare the result with UNKNOWN. Do not just check for a negative number.
     *
     * For input, these are frames that were captured but not yet read.
     *
     * This is exact on the web and is as reported by Java Sound on desktop.
     * For Android input it is an estimate based on timestamps. It includes frames that are still on
     * their way from the microphone, so it may be higher than the number that can be read now.
     *
     * Call this from the thread that reads or writes the stream.
     * @return number of frames, or UNKNOWN.
     */
    fun getBufferedFrames(): Int = UNKNOWN

    /**
     * Get the number of times that the output ran empty, or that the input overflowed.
     * The count never goes down while the stream is open.
     * To count the glitches in a period of time, subtract the count at the beginning of the period.
     *
     * This is exact on the web and for Android output. For desktop, and for Android input,
     * it is an estimate based on finding the buffer completely empty or full.
     * @return number of underruns or overruns, or UNKNOWN.
     */
    fun getXRunCount(): Int = UNKNOWN

    companion object {
        /**
         * Returned by queries that are not supported by a platform.
         * This is not -1 because that could be a real value for getBufferedFrames().
         */
        const val UNKNOWN: Int = Int.MIN_VALUE
    }
}

interface AudioOutputBridge : AudioBridge {
    /**
     * Write some audio data to the output stream.
     * @param buffer The audio data to write.
     * @param offsetFrames The frame offset in the buffer for valid data.
     * @param numFrames The number of frames to write.
     * @return The number of frames actually written or -1 if an error occurs.
     */
    fun write(buffer: FloatArray,
              offsetFrames: Int,
              numFrames: Int): Int

    companion object {
        /**
         * Public factory method to create a platform-specific AudioOutputBridge.
         * Uses a DSL for safe, backward-compatible configuration.
         */
        fun create(configure: AudioConfig.Builder.() -> Unit = {}): AudioOutputBridge {
            val builder = AudioConfig.Builder()
            builder.configure()
            return instantiateAudioOutputBridge(builder.build())
        }
    }
}

interface AudioInputBridge : AudioBridge {
    /**
     * Read some audio data from the input stream.
     * @param buffer The audio data buffer to read into.
     * @param offsetFrames The frame offset in the buffer for writing valid data.
     * @param numFrames The number of frames to read.
     * @return The number of frames actually read or -1 if an error occurs.
     */
    fun read(buffer: FloatArray,
             offsetFrames: Int,
             numFrames: Int): Int

    companion object {
        /**
         * Public factory method to create a platform-specific AudioInputBridge.
         * Uses a DSL for safe, backward-compatible configuration.
         */
        fun create(configure: AudioConfig.Builder.() -> Unit = {}): AudioInputBridge {
            val builder = AudioConfig.Builder()
            builder.configure()
            return instantiateAudioInputBridge(builder.build())
        }

        /**
         * Query whether audio input is supported on the current platform.
         */
        fun isSupported(): Boolean {
            return isAudioInputSupported()
        }

        /**
         * Check the current state of audio input permission.
         * This check is synchronous and non-blocking.
         */
        fun getPermissionState(context: Any? = null): AudioPermissionState {
            return getAudioPermissionState(context)
        }

        /**
         * Request audio input permission from the user.
         * This is a suspending function as prompting the user is asynchronous.
         */
        suspend fun requestPermission(context: Any? = null): AudioPermissionState {
            return requestAudioPermission(context)
        }
    }
}

internal expect fun instantiateAudioOutputBridge(config: AudioConfig): AudioOutputBridge
internal expect fun instantiateAudioInputBridge(config: AudioConfig): AudioInputBridge
internal expect fun isAudioInputSupported(): Boolean
internal expect fun getAudioPermissionState(context: Any?): AudioPermissionState
internal expect suspend fun requestAudioPermission(context: Any?): AudioPermissionState
internal expect fun getOutputDevicesFlow(): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>>
internal expect fun getInputDevicesFlow(): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>>
internal expect fun getOptimalFramesPerBufferPlatform(): Int
internal expect fun getOptimalSampleRatePlatform(): Int

object AudioDeviceManager {
    val outputDevices: kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> = getOutputDevicesFlow()
    val inputDevices: kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> = getInputDevicesFlow()

    fun getOptimalFramesPerBuffer(): Int = getOptimalFramesPerBufferPlatform()
    fun getOptimalSampleRate(): Int = getOptimalSampleRatePlatform()
}

/**
 * Suspending extension function for AudioOutputBridge.write().
 * This provides a coroutine-friendly way to perform blocking writes without tying up an OS thread.
 *
 * @param buffer The audio data to write.
 * @param offsetFrames The frame offset in the buffer.
 * @param numFrames The number of frames to write.
 * @param timeoutMillis The maximum time to wait for the write to complete. Default is 0 (non-blocking).
 * @return The number of frames actually written, or a negative error code.
 */
suspend fun AudioOutputBridge.writeSuspending(
    buffer: FloatArray,
    offsetFrames: Int,
    numFrames: Int,
    timeoutMillis: Long = 0L
): Int {
    if (timeoutMillis == 0L) {
        return write(buffer, offsetFrames, numFrames)
    }

    val startTime = TimeSource.Monotonic.markNow()
    var framesLeft = numFrames
    var offset = offsetFrames
    val sampleRate = getSampleRate()
    val burstDelayMs = maxOf(1L, 1000L * getFramesPerBurst() / sampleRate)

    while (framesLeft > 0 && currentCoroutineContext().isActive) {
        val written = write(buffer, offset, framesLeft)
        if (written < 0) return written

        offset += written
        framesLeft -= written

        if (framesLeft > 0) {
            if (startTime.elapsedNow().inWholeMilliseconds >= timeoutMillis) break
            delay(burstDelayMs)
        }
    }
    return numFrames - framesLeft
}

/**
 * Suspending extension function for AudioInputBridge.read().
 * This provides a coroutine-friendly way to perform blocking reads without tying up an OS thread.
 *
 * @param buffer The audio data buffer to read into.
 * @param offsetFrames The frame offset in the buffer.
 * @param numFrames The number of frames to read.
 * @param timeoutMillis The maximum time to wait for the read to complete. Default is 0 (non-blocking).
 * @return The number of frames actually read, or a negative error code.
 */
suspend fun AudioInputBridge.readSuspending(
    buffer: FloatArray,
    offsetFrames: Int,
    numFrames: Int,
    timeoutMillis: Long = 0L
): Int {
    if (timeoutMillis == 0L) {
        return read(buffer, offsetFrames, numFrames)
    }

    val startTime = TimeSource.Monotonic.markNow()
    var framesLeft = numFrames
    var offset = offsetFrames
    val sampleRate = getSampleRate()
    val burstDelayMs = maxOf(1L, 1000L * getFramesPerBurst() / sampleRate)

    while (framesLeft > 0 && currentCoroutineContext().isActive) {
        val read = read(buffer, offset, framesLeft)
        if (read < 0) return read

        offset += read
        framesLeft -= read

        if (framesLeft > 0) {
            if (startTime.elapsedNow().inWholeMilliseconds >= timeoutMillis) break
            delay(burstDelayMs)
        }
    }
    return numFrames - framesLeft
}

object AudioBridgeVersion {
    // Update these for every release.
    // The top level build.gradle.kts reads the MAJOR, MINOR and REVISION numbers from this file
    // and uses them for the version of the published libraries. So keep them as simple constants.
    private const val MAJOR = 0
    private const val MINOR = 5
    private const val REVISION = 0

    // These are built from the updated values.
    val CODE: Int = ((MAJOR shl 16) + (MINOR shl 8)
            + REVISION)

    override fun toString(): String = "$MAJOR.$MINOR.$REVISION"
}
