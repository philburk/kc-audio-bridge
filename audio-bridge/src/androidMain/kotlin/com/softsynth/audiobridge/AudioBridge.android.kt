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

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import androidx.core.app.ActivityCompat
import android.app.Activity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import android.media.AudioManager
import android.media.AudioDeviceCallback
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

internal actual fun instantiateAudioOutputBridge(config: AudioConfig): AudioOutputBridge {
    return AudioTrackOutputBridge(config)
}

internal class AudioTrackOutputBridge(private val config: AudioConfig) : AudioOutputBridge {

    private var mSampleRate = config.sampleRate
    private var mChannelCount = config.channels
    private var mAudioTrack: AudioTrack? = null
    // This will wrap, but so does the playbackHeadPosition that it is compared with.
    private var mFramesWritten = 0

    override fun open(): AudioResult {
        mFramesWritten = 0
        val minBufferSize = AudioTrack.getMinBufferSize(
            mSampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBufferSize < 0) {
            return AudioResult.ERROR_INTERNAL
        }
        val requestedSize = config.bufferCapacityInFrames * mChannelCount * Float.SIZE_BYTES

        mAudioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(mSampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBufferSize, requestedSize))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        val preferred = findAndroidDevice(config.deviceId, isInput = false)
        if (preferred != null) {
            try {
                mAudioTrack?.setPreferredDevice(preferred)
            } catch (e: Exception) {
                println("Failed to set preferred output device: ${e.message}")
            }
        }

        return if (mAudioTrack?.state == AudioTrack.STATE_INITIALIZED) AudioResult.OK else
            AudioResult.ERROR_UNAVAILABLE
    }

    override fun start(): AudioResult {
        val track = mAudioTrack ?: return AudioResult.ERROR_INVALID_STATE
        track.play()
        return AudioResult.OK
    }

    override fun write(buffer: FloatArray,
                     offsetFrames: Int,
                     numFrames: Int): Int {
        val numFloatsOrError =  mAudioTrack?.write(buffer,
            offsetFrames * mChannelCount,
                numFrames * mChannelCount,
                AudioTrack.WRITE_BLOCKING
            ) ?: AudioTrack.ERROR_DEAD_OBJECT
        if (numFloatsOrError < 0) return numFloatsOrError
        val framesWritten = numFloatsOrError / mChannelCount
        mFramesWritten += framesWritten
        return framesWritten
    }

    override fun getBufferCapacityInFrames(): Int {
        // Use the size, not the capacity of the AudioTrack, because write() blocks at the size.
        return mAudioTrack?.bufferSizeInFrames ?: AudioBridge.UNKNOWN
    }

    override fun getBufferedFrames(): Int {
        val track = mAudioTrack ?: return AudioBridge.UNKNOWN
        return mFramesWritten - track.playbackHeadPosition
    }

    override fun getXRunCount(): Int {
        return mAudioTrack?.underrunCount ?: AudioBridge.UNKNOWN
    }

    override fun stop() {
        if (mAudioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) {
            mAudioTrack?.stop()
            mFramesWritten = 0 // because stop() resets the playbackHeadPosition
        }
    }

    override fun close() {
        stop()
        mAudioTrack?.release()
        mAudioTrack = null
    }

    override fun getSampleRate(): Int {
        return mSampleRate
    }

    override fun getChannelCount(): Int {
        return mChannelCount
    }

    override fun getFramesPerBurst(): Int {
        return config.framesPerBuffer
    }

    override fun getCurrentDeviceName(): String {
        val routed = mAudioTrack?.routedDevice
        return routed?.let {
            val baseName = it.productName.toString().takeIf { name -> name.isNotEmpty() } ?: "Device"
            val typeName = getDeviceTypeName(it.type)
            "$baseName ($typeName)"
        } ?: "Default Output"
    }
}

internal actual fun instantiateAudioInputBridge(config: AudioConfig): AudioInputBridge {
    return AudioRecordInputBridge(config)
}

internal actual fun isAudioInputSupported(): Boolean {
    return true
}

internal class AudioRecordInputBridge(private val config: AudioConfig) : AudioInputBridge {

    private var mSampleRate = config.sampleRate
    private var mChannelCount = config.channels
    private var mAudioRecord: AudioRecord? = null
    private val mTimestamp = AudioTimestamp()
    private var mFramesRead = 0L // since recording started
    private var mFramesLost = 0L // estimated, since recording started
    private var mXRunCount = 0

    override fun open(): AudioResult {
        mXRunCount = 0
        val channelMask = if (mChannelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minBufferSize = AudioRecord.getMinBufferSize(
            mSampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBufferSize < 0) {
            return AudioResult.ERROR_INTERNAL
        }
        val requestedSize = config.bufferCapacityInFrames * mChannelCount * Float.SIZE_BYTES

        try {
            mAudioRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(mSampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBufferSize * 2, requestedSize))
                .build()
        } catch (e: SecurityException) {
            return AudioResult.ERROR_UNAVAILABLE
        } catch (e: Exception) {
            return AudioResult.ERROR_INTERNAL
        }

        val preferred = findAndroidDevice(config.deviceId, isInput = true)
        if (preferred != null) {
            try {
                mAudioRecord?.setPreferredDevice(preferred)
            } catch (e: Exception) {
                println("Failed to set preferred input device: ${e.message}")
            }
        }

        return if (mAudioRecord?.state == AudioRecord.STATE_INITIALIZED) AudioResult.OK else
            AudioResult.ERROR_UNAVAILABLE
    }

    override fun start(): AudioResult {
        val record = mAudioRecord ?: return AudioResult.ERROR_INVALID_STATE
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            // The position in the timestamp also starts again from zero.
            mFramesRead = 0L
            mFramesLost = 0L
        }
        try {
            record.startRecording()
        } catch (e: IllegalStateException) {
            return AudioResult.ERROR_INVALID_STATE
        } catch (e: SecurityException) {
            return AudioResult.ERROR_UNAVAILABLE
        }
        return AudioResult.OK
    }

    override fun read(buffer: FloatArray, offsetFrames: Int, numFrames: Int): Int {
        val record = mAudioRecord ?: return -1
        checkForOverrun(record)
        val numSamplesToRead = numFrames * mChannelCount
        val readResult = record.read(
            buffer,
            offsetFrames * mChannelCount,
            numSamplesToRead,
            AudioRecord.READ_NON_BLOCKING
        )

        return if (readResult < 0) {
            -1
        } else {
            val framesRead = readResult / mChannelCount
            mFramesRead += framesRead
            framesRead
        }
    }

    /**
     * Android has no query for input overruns. But if more frames have been captured than will fit
     * in the buffer then some must have been lost. They will never be read,
     * so remember how many there were. Otherwise the buffer would look full from now on.
     */
    private fun checkForOverrun(record: AudioRecord) {
        val buffered = getBufferedFrames()
        val excess = buffered - record.bufferSizeInFrames
        if (buffered != AudioBridge.UNKNOWN && excess > 0) {
            mFramesLost += excess
            mXRunCount++
        }
    }

    override fun getBufferCapacityInFrames(): Int {
        return mAudioRecord?.bufferSizeInFrames ?: AudioBridge.UNKNOWN
    }

    override fun getBufferedFrames(): Int {
        val record = mAudioRecord ?: return AudioBridge.UNKNOWN
        // The timestamp is not available until recording has been running for a while.
        if (record.getTimestamp(mTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) {
            return AudioBridge.UNKNOWN
        }
        // The timestamp is slightly old so estimate the position now.
        val elapsedNanos = System.nanoTime() - mTimestamp.nanoTime
        val framesCaptured = mTimestamp.framePosition + (elapsedNanos * mSampleRate / 1_000_000_000L)
        return (framesCaptured - mFramesLost - mFramesRead).coerceAtLeast(0L).toInt()
    }

    override fun getXRunCount(): Int {
        return mXRunCount
    }

    override fun stop() {
        try {
            if (mAudioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                mAudioRecord?.stop()
            }
        } catch (e: Exception) {
            // Ignore state exceptions on stop
        }
    }

    override fun close() {
        stop()
        mAudioRecord?.release()
        mAudioRecord = null
    }

    override fun getSampleRate(): Int {
        return mSampleRate
    }

    override fun getChannelCount(): Int {
        return mChannelCount
    }

    override fun getFramesPerBurst(): Int {
        return config.framesPerBuffer
    }

    override fun getCurrentDeviceName(): String {
        val routed = mAudioRecord?.routedDevice
        return routed?.let {
            val baseName = it.productName.toString().takeIf { name -> name.isNotEmpty() } ?: "Device"
            val typeName = getDeviceTypeName(it.type)
            "$baseName ($typeName)"
        } ?: "Default Input"
    }
}

object AudioBridgeAndroid {
    var applicationContext: Context? = null
    private val pendingRequests = mutableMapOf<Int, CancellableContinuation<AudioPermissionState>>()
    private var nextRequestCode = 1000

    internal fun registerRequest(continuation: CancellableContinuation<AudioPermissionState>): Int {
        val code = nextRequestCode++
        pendingRequests[code] = continuation
        return code
    }

    /**
     * Call this from your Activity's onRequestPermissionsResult to forward the result to the coroutine.
     */
    fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val continuation = pendingRequests.remove(requestCode) ?: return
        val recordAudioIndex = permissions.indexOf(android.Manifest.permission.RECORD_AUDIO)
        if (recordAudioIndex != -1 && grantResults.getOrNull(recordAudioIndex) == PackageManager.PERMISSION_GRANTED) {
            continuation.resume(AudioPermissionState.GRANTED)
        } else {
            continuation.resume(AudioPermissionState.DENIED)
        }
    }
}

internal actual fun getAudioPermissionState(context: Any?): AudioPermissionState {
    val ctx = context as? Context ?: return AudioPermissionState.UNDETERMINED
    val hasPermission = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    return if (hasPermission) {
        AudioPermissionState.GRANTED
    } else {
        val activity = ctx as? Activity
        if (activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, android.Manifest.permission.RECORD_AUDIO)) {
            AudioPermissionState.DENIED
        } else {
            AudioPermissionState.UNDETERMINED
        }
    }
}

internal actual suspend fun requestAudioPermission(context: Any?): AudioPermissionState {
    val activity = context as? Activity ?: return AudioPermissionState.DENIED
    if (getAudioPermissionState(activity) == AudioPermissionState.GRANTED) {
        return AudioPermissionState.GRANTED
    }

    return suspendCancellableCoroutine { continuation ->
        val requestCode = AudioBridgeAndroid.registerRequest(continuation)
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(android.Manifest.permission.RECORD_AUDIO),
            requestCode
        )
        continuation.invokeOnCancellation {
            // clean up
        }
    }
}

private fun findAndroidDevice(deviceId: Int, isInput: Boolean): android.media.AudioDeviceInfo? {
    if (deviceId == -1) return null
    val context = AudioBridgeAndroid.applicationContext ?: return null
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val flags = if (isInput) AudioManager.GET_DEVICES_INPUTS else AudioManager.GET_DEVICES_OUTPUTS
    val devices = audioManager.getDevices(flags)
    return devices.find { it.id == deviceId }
}

private fun getAndroidDevicesFlow(isInput: Boolean): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> = callbackFlow {
    val context = AudioBridgeAndroid.applicationContext
    if (context == null) {
        trySend(emptyList())
        close()
        return@callbackFlow
    }

    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val flags = if (isInput) AudioManager.GET_DEVICES_INPUTS else AudioManager.GET_DEVICES_OUTPUTS

    fun emitCurrentDevices() {
        val devices = audioManager.getDevices(flags)
        val list = devices.map { dev ->
            val maxCh = if (dev.channelCounts.isNotEmpty()) dev.channelCounts.maxOrNull() ?: 2 else 2
            val typeName = getDeviceTypeName(dev.type)
            val baseName = dev.productName.toString().takeIf { it.isNotEmpty() } ?: "Device"
            AudioDeviceInfo(
                id = dev.id,
                name = "$baseName ($typeName)",
                maxChannels = maxCh,
                isDefault = false
            )
        }
        trySend(list)
    }

    val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) {
            emitCurrentDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) {
            emitCurrentDevices()
        }
    }

    audioManager.registerAudioDeviceCallback(callback, null)
    emitCurrentDevices()

    awaitClose {
        audioManager.unregisterAudioDeviceCallback(callback)
    }
}

private fun getDeviceTypeName(type: Int): String {
    return when (type) {
        android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
        android.media.AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line Analog"
        android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line Digital"
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset"
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth Headphones"
        android.media.AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        android.media.AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
        android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Device"
        android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB Accessory"
        android.media.AudioDeviceInfo.TYPE_DOCK -> "Dock"
        android.media.AudioDeviceInfo.TYPE_FM -> "FM"
        android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Mic"
        android.media.AudioDeviceInfo.TYPE_FM_TUNER -> "FM Tuner"
        android.media.AudioDeviceInfo.TYPE_TV_TUNER -> "TV Tuner"
        android.media.AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony"
        android.media.AudioDeviceInfo.TYPE_AUX_LINE -> "Aux Line"
        android.media.AudioDeviceInfo.TYPE_IP -> "IP"
        android.media.AudioDeviceInfo.TYPE_BUS -> "Bus"
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
        android.media.AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing Aid"
        else -> "Unknown"
    }
}

internal actual fun getOutputDevicesFlow(): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> {
    return getAndroidDevicesFlow(isInput = false)
}

internal actual fun getInputDevicesFlow(): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> {
    return getAndroidDevicesFlow(isInput = true)
}

internal actual fun getOptimalFramesPerBufferPlatform(): Int {
    val context = AudioBridgeAndroid.applicationContext ?: return 256
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val frames = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
    val optimal = frames?.toIntOrNull() ?: 256
    return if (optimal >= 256) optimal else 256
}

internal actual fun getOptimalSampleRatePlatform(): Int {
    val context = AudioBridgeAndroid.applicationContext ?: return 48000
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val rate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
    return rate?.toIntOrNull() ?: 48000
}

