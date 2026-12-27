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

package com.softsynth.audiodemo

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.softsynth.audiobridge.AudioBridge
import com.softsynth.audiobridge.AudioDeviceManager
import com.softsynth.audiobridge.AudioInputBridge
import com.softsynth.audiobridge.AudioOutputBridge
import com.softsynth.audiobridge.AudioPermissionState
import com.softsynth.audiobridge.AudioResult
import com.softsynth.audiobridge.FullDuplexStream
import com.softsynth.audiobridge.Statistics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.math.abs

internal const val GLITCH_MSEC = 100
private const val POLL_MSEC = 100L

/** Copy a mono input to a stereo output. The fields are shared with the UI thread. */
private class LoopbackProcessor : FullDuplexStream.Processor {
    @Volatile var gain = 0.0f
    @Volatile var averageLevel = 0.0f
    @Volatile var isGlitchRequested = false

    override suspend fun process(input: FloatArray, output: FloatArray, numFrames: Int) {
        if (isGlitchRequested) {
            isGlitchRequested = false
            delay(GLITCH_MSEC.toLong()) // Pretend that the audio task was too slow.
        }
        val currentGain = gain
        var sum = 0.0f
        for (i in 0 until numFrames) {
            val sample = input[i]
            sum += abs(sample)
            output[i * 2] = sample * currentGain
            output[i * 2 + 1] = sample * currentGain
        }
        averageLevel = sum / numFrames
    }
}

private fun formatCount(count: Int): String =
    if (count == AudioBridge.UNKNOWN) "unknown" else count.toString()

@Composable
fun FullDuplexDemo(
    selectedInputId: Int,
    selectedOutputId: Int,
    outputCapacity: Int,
    isEnabled: Boolean,
    onStateChanged: (isRunning: Boolean) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = getPlatformContext()
    val audioInputSupported = remember { AudioInputBridge.isSupported() }

    var loopGain by remember { mutableStateOf(0.1f) }
    val processor = remember { LoopbackProcessor().apply { gain = loopGain } }

    var duplexJob by remember { mutableStateOf<Job?>(null) }
    var stream by remember { mutableStateOf<FullDuplexStream?>(null) }
    var message by remember { mutableStateOf("") }

    // These are polled while the stream is running, and keep their last values after it stops.
    var streamState by remember { mutableStateOf(FullDuplexStream.State.STOPPED) }
    var statistics by remember { mutableStateOf<Statistics?>(null) }
    var averageInputLevel by remember { mutableStateOf(0.0f) }
    var activeInputDeviceName by remember { mutableStateOf("None") }
    var activeOutputDeviceName by remember { mutableStateOf("None") }
    var activeInputCapacity by remember { mutableStateOf(0) }
    var activeOutputCapacity by remember { mutableStateOf(0) }

    LaunchedEffect(stream) {
        val activeStream = stream
        if (activeStream == null) {
            streamState = FullDuplexStream.State.STOPPED
            return@LaunchedEffect
        }
        while (true) {
            val newState = activeStream.state
            if (newState == FullDuplexStream.State.RUNNING && streamState != newState) {
                // On some platforms the names are not known until the streams are running.
                activeInputDeviceName = activeStream.inputBridge?.getCurrentDeviceName() ?: "None"
                activeOutputDeviceName = activeStream.outputBridge.getCurrentDeviceName()
                activeInputCapacity = activeStream.inputBridge?.getBufferCapacityInFrames() ?: 0
                activeOutputCapacity = activeStream.outputBridge.getBufferCapacityInFrames()
            }
            streamState = newState
            statistics = activeStream.statistics
            averageInputLevel = processor.averageLevel
            delay(POLL_MSEC)
        }
    }

    suspend fun requestPermission(): Boolean {
        if (AudioInputBridge.getPermissionState(context) == AudioPermissionState.GRANTED) return true
        message = "Requesting permission..."
        val isGranted = AudioInputBridge.requestPermission(context) == AudioPermissionState.GRANTED
        message = if (isGranted) "" else "Permission denied."
        return isGranted
    }

    /** Open the bridges and run until there is an error or this is cancelled. */
    suspend fun runDuplex(): AudioResult {
        val optimalSampleRate = AudioDeviceManager.getOptimalSampleRate()
        val optimalFramesPerBuffer = AudioDeviceManager.getOptimalFramesPerBuffer()
        val inputBridge = AudioInputBridge.create {
            sampleRate = optimalSampleRate
            framesPerBuffer = optimalFramesPerBuffer
            channels = 1
            deviceId = selectedInputId
            // Allow extra room because the input fills while the output drains.
            bufferCapacityInFrames = outputCapacity * 2
        }
        val outputBridge = AudioOutputBridge.create {
            sampleRate = optimalSampleRate
            framesPerBuffer = optimalFramesPerBuffer
            deviceId = selectedOutputId
            bufferCapacityInFrames = outputCapacity
        }

        val inputResult = inputBridge.open()
        if (inputResult != AudioResult.OK) return inputResult
        try {
            val outputResult = outputBridge.open()
            if (outputResult != AudioResult.OK) return outputResult
            try {
                val newStream = FullDuplexStream(inputBridge, outputBridge)
                stream = newStream
                return newStream.run(processor)
            } finally {
                outputBridge.close()
            }
        } finally {
            inputBridge.close()
        }
    }

    fun startDuplex() {
        message = ""
        statistics = null
        processor.isGlitchRequested = false
        processor.averageLevel = 0.0f
        onStateChanged(true)
        duplexJob = scope.launch {
            try {
                if (requestPermission()) {
                    val result = withContext(Dispatchers.Default) { runDuplex() }
                    message = "Stopped by $result"
                }
            } finally {
                stream = null
                duplexJob = null
                averageInputLevel = 0.0f
                onStateChanged(false)
            }
        }
    }

    Column {
        Text(
            "Full Duplex Audio Demo",
            style = androidx.compose.ui.text.TextStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
        )

        if (!audioInputSupported) {
            Text("Full Duplex Audio is not supported on this platform.", color = androidx.compose.ui.graphics.Color.Red)
        } else {
            Row {
                Button(
                    onClick = { startDuplex() },
                    enabled = isEnabled && duplexJob == null
                ) {
                    Text("START DUPLEX")
                }

                Button(
                    onClick = { duplexJob?.cancel() },
                    enabled = duplexJob != null
                ) {
                    Text("STOP")
                }

                Button(
                    onClick = { processor.isGlitchRequested = true },
                    enabled = streamState == FullDuplexStream.State.RUNNING
                ) {
                    Text("GLITCH $GLITCH_MSEC msec")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            val status = if (duplexJob != null && stream == null) "OPENING" else streamState.toString()
            Text("Status: $status $message")
            if (streamState == FullDuplexStream.State.RUNNING) {
                Text("Active: $activeInputDeviceName => $activeOutputDeviceName")
                Text("Capacity: input = ${formatCount(activeInputCapacity)}" +
                        ", output = ${formatCount(activeOutputCapacity)}")
            }

            statistics?.let { stats ->
                Text("Frames: read = ${stats.framesRead}, written = ${stats.framesWritten}")
                Text("Buffered: input = ${formatCount(stats.inputBufferedFrames)}" +
                        ", output = ${formatCount(stats.outputBufferedFrames)}")
                Text("XRuns: input = ${formatCount(stats.inputXRuns)}" +
                        ", output = ${formatCount(stats.outputXRuns)}")
                Text("Input frames: missing = ${stats.inputFramesMissing}" +
                        ", trimmed = ${stats.inputFramesTrimmed}")
            }
            val roundedLevel = ((averageInputLevel * 1000).toInt() / 1000.0f)
            Text("Average Input Level: $roundedLevel")

            Spacer(modifier = Modifier.height(16.dp))

            // Loop Gain Slider
            Row(modifier = Modifier.width(350.dp)) {
                val roundedGain = ((loopGain * 100).toInt() / 100.0f)
                Text("Loop Gain: $roundedGain", modifier = Modifier.width(120.dp))
                Slider(
                    value = loopGain,
                    onValueChange = {
                        loopGain = it
                        processor.gain = it
                    },
                    valueRange = 0.0f..2.0f,
                    modifier = Modifier.weight(1.0f)
                )
            }
        }
    }
}
