[Home](/README.md)

# How to Use FullDuplexStream for Input and Output Together

`FullDuplexStream` reads from an input, calls your code to process the audio, and writes the result
to an output. It keeps the output nearly full, to prevent glitches, and the input nearly empty,
to reduce latency.

First, follow the instructions in [UsingAudioBridge](UsingAudioBridge.md)
and [UsingAudioInputBridge](UsingAudioInputBridge.md), including asking for permission to use the microphone.

## Running a Stream

You open the bridges before running the stream, and close them afterwards.
The input and output must use the same sample rate.

```kotlin
val job = scope.launch(Dispatchers.Default) {
    val rate = AudioDeviceManager.getOptimalSampleRate()
    val input = AudioInputBridge.create { sampleRate = rate; channels = 1 }
    val output = AudioOutputBridge.create { sampleRate = rate }
    if (input.open() != AudioResult.OK) return@launch
    if (output.open() != AudioResult.OK) {
        input.close()
        return@launch
    }
    try {
        val stream = FullDuplexStream(input, output)
        // This will not return until there is an error, or the coroutine is cancelled.
        val result = stream.run { inBuffer, outBuffer, numFrames ->
            for (i in 0 until numFrames) {
                outBuffer[i * 2] = inBuffer[i] // left
                outBuffer[i * 2 + 1] = inBuffer[i] // right
            }
        }
        println("Stream stopped by $result")
    } finally {
        input.close()
        output.close()
    }
}
```

To stop the stream, call `job.cancel()`.

The buffers are interleaved and are reused for every call. The optional `framesPerBlock` parameter
sets the number of frames in each call. The default is the burst size of the output.

If you pass `null` for the input then the stream will just play. The input buffer will be empty.

On the web, an input cannot be started again after it has been stopped.
So close the bridges and open new ones before running again.

If you set `bufferCapacityInFrames` for the output, then set it to twice that size for the input.
When your code is late, the input fills as fast as the output drains, so a small input buffer could overflow.
A large input buffer does not add latency because it is kept nearly empty.
See [Choosing the Buffer Capacity](UsingAudioBridge.md#choosing-the-buffer-capacity).

## States

| `stream.state` | Meaning |
|---|---|
| `PRIMING` | Filling the output and discarding old input. Your code is given silence |
| `SETTLING` | Waiting for the input to arrive steadily. Your code is given silence |
| `RUNNING` | Your code is given the real input |
| `STOPPED` | Not running |

Your code is called for every block, starting with the first, so your output plays right away.
If you need real input, for example to measure latency, then check that `stream.state` is `RUNNING`.

It usually takes about 0.2 seconds to reach `RUNNING`. If the microphone does not deliver any data then
the stream will stop waiting for it after about 1 second. If there is no input stream then there is no wait.

## Measuring Glitches and Latency

You can read `stream.statistics` from any thread.

| Value | Meaning |
|---|---|
| `inputBufferedFrames`, `outputBufferedFrames` | Fullness of the native buffers. Their sum is the latency caused by buffering |
| `inputXRuns`, `outputXRuns` | Number of times the input overflowed or the output ran empty |
| `inputFramesMissing` | Input that did not arrive in time and was replaced by silence |
| `inputFramesTrimmed` | Input that was discarded to reduce latency |

A value that is not supported on a platform will be `AudioBridge.UNKNOWN`. Compare with that constant instead of
checking for a negative number, because `outputBufferedFrames` can be negative on some hardware.

| Platform | Buffer fullness | XRuns |
|---|---|---|
| Web | exact | exact |
| Android output | exact | exact |
| Android input | estimated, includes frames still on their way from the microphone | estimated |
| Desktop | as reported by Java Sound | estimated |
| iOS | unknown | unknown |

If your code is too slow, and the output runs empty, then extra input may be left in the buffer.
That would add latency until the stream was restarted. So `FullDuplexStream` lets the output fill again and then
discards the excess input. This takes less than 0.1 seconds.

Extra input can also build up slowly if the input and output are different devices, because their clocks
do not run at exactly the same speed. That excess is discarded when it is more than one block and 5 msec.
This only works if the buffer fullness is known for both the input and the output.

To turn this off, pass `trimExcessInput = false`.
