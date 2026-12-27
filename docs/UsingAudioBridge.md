[Home](/README.md)

# How to Use AudioBridge for Output

See [the App.kt demo code](https://github.com/philburk/kc-audio-bridge/blob/main/composeApp/src/commonMain/kotlin/com/mobileer/audiodemo/App.kt)
for a complete example.

Import the AudioBridge classes.
```
import com.softsynth.audiobridge.AudioOutputBridge
import com.softsynth.audiobridge.AudioResult
import com.softsynth.audiobridge.writeSuspending
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
```

Create an AudioBridge and open the stream.
The default will be a stereo stream that uses float samples.
```kotlin
val audioOutputBridge = AudioOutputBridge.create()
val openResult = audioOutputBridge.open() // stereo, float
```

After opening the stream you should check to see what sampleRate you are using.
Then you can adjust your synthesizer to handle pitch properly.
```kotlin
val sampleRate = audioOutputBridge.getSampleRate() // usually 44100
```

Run your audio task in a coroutine.
Start the stream and then render and write the audio in a loop.
```kotlin
val job = GlobalScope.launch(Dispatchers.Default) {
    val startResult = audioOutputBridge.start()
    while(isActive) {
        renderAudio(stereoBuffer, numFrames) // your synth code goes here
        // Write your audio data to the output.
        val framesWritten = audioOutputBridge.writeSuspending(stereoBuffer,
                                           offsetFrames,
                                           numFrames,
                                           timeoutMillis = 1000L)
        
        if (framesWritten < 0) {
            cancel("AudioBridge write error") // Cancel the coroutine
            break
        } else if (framesWritten < bufferSizeFrames) {
            cancel("AudioBridge write timeout") // Cancel the coroutine
            break
        }
    }
}
```

## Choosing the Buffer Capacity

If your audio glitches when the app is busy then ask for a larger buffer.
This is most useful on the web, where the UI and the synthesizer often share one thread.
A larger buffer adds latency, so it is best for apps that just play, and not for live performance.

```kotlin
val audioOutputBridge = AudioOutputBridge.create {
    bufferCapacityInFrames = 8192 // 171 msec at 48000 Hz
}
audioOutputBridge.open()
val actualCapacity = audioOutputBridge.getBufferCapacityInFrames()
```

If you do not set `bufferCapacityInFrames`, or set it to zero, then you will get the default.

| Platform | Default output | Default input | If you request a size |
|---|---|---|---|
| Web | 4096 | 8192 | rounded up to a power of two between 256 and 65536 |
| Desktop | 1024 | 2048 | used by Java Sound, which may adjust it |
| Android | minimum for the device | twice the minimum | raised to the default if it is smaller |
| iOS | not implemented | not implemented | ignored |

Call `audioOutputBridge.getXRunCount()` to find out how many times the buffer ran empty.

## Cleaning Up

When you are done, cleanup.
```kotlin
audioOutputBridge.stop()
audioOutputBridge.close()
```

See [demo App.kt](composeApp/src/commonMain/kotlin/com/mobileer/audiodemo/App.kt)
for an example.
