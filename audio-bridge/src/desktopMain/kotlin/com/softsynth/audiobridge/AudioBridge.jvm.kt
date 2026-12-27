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

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import javax.sound.sampled.Mixer
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlin.coroutines.resume

internal actual fun instantiateAudioOutputBridge(config: AudioConfig): AudioOutputBridge {
    return JavaSoundOutputBridge(config)
}

internal class JavaSoundOutputBridge(private val config: AudioConfig) : AudioOutputBridge {

    private var mLine: SourceDataLine? = null
    private var mSampleRate = config.sampleRate
    private val mChannelCount = config.channels
    private var mFormat: AudioFormat? = null
    private var mByteBuffer: ByteArray? = null
    private val mAudioFramesPerJavaBuffer = config.capacityOrDefault(1024)
    private var mDeviceName = "Default Output"
    private var mHasWritten = false
    private var mXRunCount = 0

    override fun open(): AudioResult {
        mHasWritten = false
        mXRunCount = 0
        val bytesPerFrame = mChannelCount * 2 // 16 bit
        val bufferSize = mAudioFramesPerJavaBuffer * bytesPerFrame
        mByteBuffer = ByteArray(bufferSize)
        val bitsPerSample = 16
        mFormat = AudioFormat(
            mSampleRate.toFloat(), bitsPerSample,
            mChannelCount, true, false
        )
        val info = DataLine.Info(SourceDataLine::class.java, mFormat)
        val mixer = getMixerForDevice(config.deviceId, SourceDataLine::class.java)
        return try {
            mLine = if (mixer != null) {
                mDeviceName = mixer.mixerInfo.name
                mixer.getLine(info) as SourceDataLine
            } else {
                val defaultMixer = try { javax.sound.sampled.AudioSystem.getMixer(null) } catch (e: Exception) { null }
                val fallbackName = defaultMixer?.mixerInfo?.name ?: "Default Output"
                mDeviceName = if (System.getProperty("os.name").lowercase().contains("mac")) {
                    getDefaultDeviceNameMac(isInput = false) ?: fallbackName
                } else {
                    fallbackName
                }
                AudioSystem.getLine(info) as SourceDataLine
            }
            mLine!!.open(mFormat, bufferSize)
            AudioResult.OK
        } catch (e: LineUnavailableException) {
            println("LineUnavailableException $e")
            AudioResult.ERROR_UNAVAILABLE
        }
    }

    override fun start(): AudioResult {
        val line = mLine ?: return AudioResult.ERROR_INVALID_STATE
        line.start()
        return AudioResult.OK
    }

    override fun write(buffer: FloatArray,
                     offsetFrames: Int,
                     numFrames: Int): Int {
        if (mLine == null || !mLine!!.isOpen) {
            return -1
        }
        var framesToWrite = numFrames

        // numFrames is the number of stereo frames. Each frame has 2 samples (left and right).
        // The input buffer contains interleaved samples: L0, R0, L1, R1, ...
        // So, the number of float samples to process is numFrames * 2.
        var numSamplesToProcess = numFrames * mChannelCount

        val byteBuffer = mByteBuffer ?: return -1
        if (numSamplesToProcess * 2 > byteBuffer.size) {
            numSamplesToProcess = byteBuffer.size / 2
            framesToWrite = numSamplesToProcess / mChannelCount
        }

        val startSample: Int = offsetFrames * mChannelCount
        val endSample: Int = (offsetFrames + framesToWrite) * mChannelCount
        var byteIndex = 0
        for (sampleIndex in startSample until endSample) {
            val sample = (buffer[sampleIndex] * 32768.0).toInt()
            val clippedSample = sample.coerceIn(-32768, 32767)
            byteBuffer[byteIndex++] = clippedSample.toByte()
            byteBuffer[byteIndex++] = (clippedSample shr 8).toByte()
        }
        // Java Sound does not report underruns so check whether the line has run out of data.
        if (mHasWritten && getBufferedFrames() == 0) {
            mXRunCount++
        }
        val bytesWritten = mLine!!.write(byteBuffer, 0, byteIndex)
        if (bytesWritten > 0) {
            mHasWritten = true
        }
        return bytesWritten / (mChannelCount * 2)
    }

    override fun getBufferCapacityInFrames(): Int {
        val line = mLine ?: return AudioBridge.UNKNOWN
        return line.bufferSize / (mChannelCount * 2)
    }

    override fun getBufferedFrames(): Int {
        val line = mLine ?: return AudioBridge.UNKNOWN
        return (line.bufferSize - line.available()) / (mChannelCount * 2)
    }

    override fun getXRunCount(): Int {
        return mXRunCount
    }

    override fun stop() {
        mLine?.drain()
        mLine?.stop()
        mHasWritten = false // The line is now empty but that is not an underrun.
    }

    override fun close() {
        stop()
        mLine?.close()
        mLine = null
        mByteBuffer = null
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
        return mDeviceName
    }
}

internal actual fun instantiateAudioInputBridge(config: AudioConfig): AudioInputBridge {
    return JavaSoundInputBridge(config)
}

internal actual fun isAudioInputSupported(): Boolean {
    return true
}

internal actual fun getAudioPermissionState(context: Any?): AudioPermissionState {
    return MacOSAudioPermissions.getPermissionState()
}

internal actual suspend fun requestAudioPermission(context: Any?): AudioPermissionState {
    return MacOSAudioPermissions.requestPermission()
}

internal object MacOSAudioPermissions {
    internal const val BLOCK_IS_GLOBAL: Int = 1 shl 28

    private val isMacOS: Boolean by lazy {
        System.getProperty("os.name").lowercase().contains("mac")
    }

    @com.sun.jna.Structure.FieldOrder("isa", "flags", "reserved", "invoke", "descriptor")
    class ObjCBlock : com.sun.jna.Structure() {
        @JvmField var isa: com.sun.jna.Pointer? = null
        @JvmField var flags: Int = BLOCK_IS_GLOBAL
        @JvmField var reserved: Int = 0
        @JvmField var invoke: com.sun.jna.Callback? = null
        @JvmField var descriptor: com.sun.jna.Pointer? = null
    }

    @com.sun.jna.Structure.FieldOrder("reserved", "size")
    class ObjCBlockDescriptor : com.sun.jna.Structure() {
        @JvmField var reserved: Long = 0L
        @JvmField var size: Long = 32L
    }

    private interface BlockCallback : com.sun.jna.Callback {
        fun callback(blockPtr: com.sun.jna.Pointer?, granted: Byte)
    }

    private class NativePermissionBlock(
        val descriptor: ObjCBlockDescriptor,
        val callback: BlockCallback,
        val block: ObjCBlock
    )

    private val pendingLock = Any()
    private val pendingContinuations = mutableListOf<kotlinx.coroutines.CancellableContinuation<AudioPermissionState>>()
    private var requestInFlight = false
    private var cachedBlock: NativePermissionBlock? = null

    private fun getOrCreateBlock(libObjC: com.sun.jna.NativeLibrary): NativePermissionBlock {
        synchronized(pendingLock) {
            cachedBlock?.let { return it }

            val block = ObjCBlock()
            val descriptor = ObjCBlockDescriptor()
            descriptor.reserved = 0L
            descriptor.size = block.size().toLong()
            descriptor.write()

            val callback = object : BlockCallback {
                override fun callback(blockPtr: com.sun.jna.Pointer?, granted: Byte) {
                    onPermissionResult(granted != 0.toByte())
                }
            }

            block.isa = libObjC.getGlobalVariableAddress("_NSConcreteGlobalBlock")
            block.flags = BLOCK_IS_GLOBAL
            block.reserved = 0
            block.descriptor = descriptor.pointer
            block.invoke = callback
            block.write()

            return NativePermissionBlock(descriptor, callback, block).also {
                cachedBlock = it
            }
        }
    }

    internal fun getOrCreatePermissionBlockPointer(): com.sun.jna.Pointer {
        val libObjC = com.sun.jna.NativeLibrary.getInstance("objc")
        return getOrCreateBlock(libObjC).block.pointer
    }

    private fun onPermissionResult(granted: Boolean) {
        val state = if (granted) AudioPermissionState.GRANTED else AudioPermissionState.DENIED
        val toResume = synchronized(pendingLock) {
            requestInFlight = false
            val snapshot = pendingContinuations.toList()
            pendingContinuations.clear()
            snapshot
        }
        for (continuation in toResume) {
            if (continuation.isActive) {
                continuation.resume(state)
            }
        }
    }

    internal suspend fun requestPermissionWithBlock(
        dispatchNativeRequest: (com.sun.jna.Pointer) -> Unit
    ): AudioPermissionState {
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val shouldInvokeNative = synchronized(pendingLock) {
                pendingContinuations.add(continuation)
                if (!requestInFlight) {
                    requestInFlight = true
                    true
                } else {
                    false
                }
            }
            continuation.invokeOnCancellation {
                synchronized(pendingLock) {
                    pendingContinuations.remove(continuation)
                }
            }
            if (!shouldInvokeNative) {
                return@suspendCancellableCoroutine
            }

            try {
                val libObjC = com.sun.jna.NativeLibrary.getInstance("objc")
                val nativeBlock = getOrCreateBlock(libObjC)
                dispatchNativeRequest(nativeBlock.block.pointer)
            } catch (e: Throwable) {
                println("MacOSAudioPermissions requestPermission exception: $e")
                onPermissionResult(granted = true)
            }
        }
    }

    fun getPermissionState(): AudioPermissionState {
        if (!isMacOS) return AudioPermissionState.GRANTED
        return try {
            val libObjC = com.sun.jna.NativeLibrary.getInstance("objc")
            val libAV = com.sun.jna.NativeLibrary.getInstance("AVFoundation")

            val getClass = libObjC.getFunction("objc_getClass")
            val selReg = libObjC.getFunction("sel_registerName")
            val msgSend = libObjC.getFunction("objc_msgSend")

            val avCaptureDeviceCls = getClass.invokePointer(arrayOf("AVCaptureDevice")) ?: return AudioPermissionState.GRANTED
            val selAuthStatus = selReg.invokePointer(arrayOf("authorizationStatusForMediaType:")) ?: return AudioPermissionState.GRANTED
            val mediaTypeVar = libAV.getGlobalVariableAddress("AVMediaTypeAudio")
            val mediaTypePtr = mediaTypeVar.getPointer(0)

            val status = msgSend.invokeLong(arrayOf(avCaptureDeviceCls, selAuthStatus, mediaTypePtr))
            when (status) {
                0L -> AudioPermissionState.UNDETERMINED
                1L, 2L -> AudioPermissionState.DENIED
                3L -> AudioPermissionState.GRANTED
                else -> AudioPermissionState.UNDETERMINED
            }
        } catch (e: Throwable) {
            println("MacOSAudioPermissions getPermissionState exception: $e")
            AudioPermissionState.GRANTED
        }
    }

    suspend fun requestPermission(): AudioPermissionState {
        if (!isMacOS) return AudioPermissionState.GRANTED
        val current = getPermissionState()
        if (current != AudioPermissionState.UNDETERMINED && current != AudioPermissionState.DENIED) {
            return current
        }

        return requestPermissionWithBlock { blockPointer ->
            val libObjC = com.sun.jna.NativeLibrary.getInstance("objc")
            val libAV = com.sun.jna.NativeLibrary.getInstance("AVFoundation")

            val getClass = libObjC.getFunction("objc_getClass")
            val selReg = libObjC.getFunction("sel_registerName")
            val msgSend = libObjC.getFunction("objc_msgSend")

            val avCaptureDeviceCls = getClass.invokePointer(arrayOf("AVCaptureDevice"))
            val selReqAccess = selReg.invokePointer(arrayOf("requestAccessForMediaType:completionHandler:"))
            val mediaTypeVar = libAV.getGlobalVariableAddress("AVMediaTypeAudio")
            val mediaTypePtr = mediaTypeVar.getPointer(0)

            if (avCaptureDeviceCls == null || selReqAccess == null || mediaTypePtr == null) {
                onPermissionResult(granted = true)
                return@requestPermissionWithBlock
            }

            msgSend.invokeVoid(arrayOf(avCaptureDeviceCls, selReqAccess, mediaTypePtr, blockPointer))
        }
    }
}

internal actual fun getOutputDevicesFlow(): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> {
    return getJavaSoundDevicesFlow(isInput = false)
}

internal actual fun getInputDevicesFlow(): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> {
    return getJavaSoundDevicesFlow(isInput = true)
}

internal class JavaSoundInputBridge(private val config: AudioConfig) : AudioInputBridge {

    private var mLine: TargetDataLine? = null
    private var mSampleRate = config.sampleRate
    private val mChannelCount = config.channels
    private var mFormat: AudioFormat? = null
    private var mByteBuffer: ByteArray? = null
    // This is larger than the output because the input can arrive in bursts of 512 frames. A buffer of
    // only two bursts is often full just before a normal read, and then any delay would lose data.
    private val mAudioFramesPerJavaBuffer = config.capacityOrDefault(2048)
    private var mDeviceName = "Default Input"
    private var mXRunCount = 0

    override fun open(): AudioResult {
        mXRunCount = 0
        val bytesPerFrame = mChannelCount * 2 // 16 bit
        val bufferSize = mAudioFramesPerJavaBuffer * bytesPerFrame
        mByteBuffer = ByteArray(bufferSize)
        val bitsPerSample = 16
        mFormat = AudioFormat(
            mSampleRate.toFloat(), bitsPerSample,
            mChannelCount, true, false
        )
        val info = DataLine.Info(TargetDataLine::class.java, mFormat)
        val mixer = getMixerForDevice(config.deviceId, TargetDataLine::class.java)
        return try {
            mLine = if (mixer != null) {
                mDeviceName = mixer.mixerInfo.name
                mixer.getLine(info) as TargetDataLine
            } else {
                val defaultMixer = try { javax.sound.sampled.AudioSystem.getMixer(null) } catch (e: Exception) { null }
                val fallbackName = defaultMixer?.mixerInfo?.name ?: "Default Input"
                mDeviceName = if (System.getProperty("os.name").lowercase().contains("mac")) {
                    getDefaultDeviceNameMac(isInput = true) ?: fallbackName
                } else {
                    fallbackName
                }
                AudioSystem.getLine(info) as TargetDataLine
            }
            mLine!!.open(mFormat, bufferSize)
            AudioResult.OK
        } catch (e: LineUnavailableException) {
            println("LineUnavailableException $e")
            AudioResult.ERROR_UNAVAILABLE
        }
    }

    override fun start(): AudioResult {
        val line = mLine ?: return AudioResult.ERROR_INVALID_STATE
        line.start()
        return AudioResult.OK
    }

    override fun read(buffer: FloatArray,
                     offsetFrames: Int,
                     numFrames: Int): Int {
        val line = mLine ?: return -1
        if (!line.isOpen) {
            return -1
        }
        val bytesPerFrame = mChannelCount * 2
        val availableBytes = line.available()
        // Java Sound does not report overruns. If the line is full then it has probably lost data.
        if (availableBytes >= line.bufferSize) {
            mXRunCount++
        }
        val availableFrames = availableBytes / bytesPerFrame
        var framesToRead = minOf(numFrames, availableFrames)
        if (framesToRead <= 0) {
            return 0
        }
        var numSamplesToProcess = framesToRead * mChannelCount

        val byteBuffer = mByteBuffer ?: return -1
        if (numSamplesToProcess * 2 > byteBuffer.size) {
            numSamplesToProcess = byteBuffer.size / 2
            framesToRead = numSamplesToProcess / mChannelCount
        }

        val bytesRead = line.read(byteBuffer, 0, framesToRead * mChannelCount * 2)
        if (bytesRead < 0) {
            return -1
        }

        val samplesRead = bytesRead / 2
        val startSample = offsetFrames * mChannelCount
        var byteIndex = 0
        for (i in 0 until samplesRead) {
            val low = byteBuffer[byteIndex++].toInt() and 0xFF
            val high = byteBuffer[byteIndex++].toInt()
            val sampleVal = ((high shl 8) or low).toShort()
            buffer[startSample + i] = sampleVal / 32768.0f
        }

        return samplesRead / mChannelCount
    }

    override fun getBufferCapacityInFrames(): Int {
        val line = mLine ?: return AudioBridge.UNKNOWN
        return line.bufferSize / (mChannelCount * 2)
    }

    override fun getBufferedFrames(): Int {
        val line = mLine ?: return AudioBridge.UNKNOWN
        return line.available() / (mChannelCount * 2)
    }

    override fun getXRunCount(): Int {
        return mXRunCount
    }

    override fun stop() {
        mLine?.stop()
        mLine?.flush()
    }

    override fun close() {
        stop()
        mLine?.close()
        mLine = null
        mByteBuffer = null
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
        return mDeviceName
    }
}

private fun getMixerForDevice(deviceId: Int, lineClass: Class<*>): Mixer? {
    if (deviceId == -1) {
        return null
    }
    val mixers = AudioSystem.getMixerInfo()
    for (info in mixers) {
        val hash = (info.name + info.vendor + info.description).hashCode()
        if (hash == deviceId) {
            val mixer = AudioSystem.getMixer(info)
            if (mixer.isLineSupported(DataLine.Info(lineClass, null))) {
                return mixer
            }
        }
    }
    return null
}

private fun getJavaSoundDevices(isInput: Boolean): List<AudioDeviceInfo> {
    val mixers = AudioSystem.getMixerInfo()
    val lineClass = if (isInput) TargetDataLine::class.java else SourceDataLine::class.java
    val list = mutableListOf<AudioDeviceInfo>()

    val defaultMixer = try { javax.sound.sampled.AudioSystem.getMixer(null) } catch (e: Exception) { null }
    val defaultMixerName = defaultMixer?.mixerInfo?.name

    for (info in mixers) {
        if (info.name == "Default Audio Device" || info.name == "Port Default Audio Device") {
            continue
        }
        val mixer = try {
            AudioSystem.getMixer(info)
        } catch (e: Exception) {
            continue
        }
        val lineInfo = DataLine.Info(lineClass, null)
        if (mixer.isLineSupported(lineInfo)) {
            val hash = (info.name + info.vendor + info.description).hashCode()
            val isDefaultDevice = (info.name == defaultMixerName)
            list.add(
                AudioDeviceInfo(
                    id = hash,
                    name = info.name.takeIf { it.isNotEmpty() } ?: "Mixer ${hash}",
                    maxChannels = 2,
                    isDefault = isDefaultDevice
                )
            )
        }
    }
    return list
}

private fun getJavaSoundDevicesFlow(isInput: Boolean): kotlinx.coroutines.flow.Flow<List<AudioDeviceInfo>> = kotlinx.coroutines.flow.flow {
    var previous = emptyList<AudioDeviceInfo>()
    while (kotlinx.coroutines.currentCoroutineContext().isActive) {
        val current = getJavaSoundDevices(isInput)
        if (current != previous) {
            previous = current
            emit(current)
        }
        delay(2000)
    }
}

private fun getDefaultDeviceNameMac(isInput: Boolean): String? {
    return try {
        val process = ProcessBuilder("system_profiler", "SPAudioDataType").start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val lines = output.lines()
        var currentDevice: String? = null
        val targetKey = if (isInput) "Default Input Device: Yes" else "Default Output Device: Yes"
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.endsWith(":")) {
                val name = trimmed.removeSuffix(":").trim()
                if (name.isNotEmpty() && name != "Devices" && name != "Audio") {
                    currentDevice = name
                }
            } else if (trimmed == targetKey) {
                return currentDevice
            }
        }
        null
    } catch (e: Exception) {
        null
    }
}

internal actual fun getOptimalFramesPerBufferPlatform(): Int {
    return 512
}

internal actual fun getOptimalSampleRatePlatform(): Int {
    return 48000
}