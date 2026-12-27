# Web audio stops when the frame counters overflow

Status: not fixed. Found by reading the code on 2026-12-26. It has not been reproduced.

## Problem

The web FIFOs count frames in an `Int32Array` that is shared by Kotlin and the audio worklets.
The counters wrap to a negative number after 2^31 frames. That is about 12.4 hours at 48000 Hz.

Kotlin subtracts the counters as 32-bit integers, so the difference is still correct after they wrap.
JavaScript subtracts them as doubles, so the difference is wrong while only one of them has wrapped.

* `kcab-output-stream.js`: `framesWritten` wraps first. Then `framesWritten - framesRead` is a large
  negative number, which is changed to zero. So the worklet plays silence and never advances
  `framesRead`. It cannot recover. Kotlin sees a full FIFO, so writes time out.
* `kcab-input-stream.js`: the FIFO looks empty until `framesRead` also wraps. So an overflow
  in that short time would not be detected. It then recovers.

## Suggested fix

Force a 32-bit subtraction in both worklets.

    let framesAvailable = (framesWritten - framesRead) | 0; // output
    let usedFrames = (framesWritten - framesRead) | 0;      // input

## How to test

Run the worklets in Node with a stub for `AudioWorkletProcessor`. Start both counters just below 2^31
and check that the output keeps advancing `framesRead` past the wrap.
