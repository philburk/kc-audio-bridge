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

import com.sun.jna.Function
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MacOSAudioPermissionsTest {

    private fun isMacOS(): Boolean =
        System.getProperty("os.name").lowercase().contains("mac")

    private fun triggerGc() {
        repeat(3) {
            System.gc()
            Thread.sleep(100)
        }
    }

    @Test
    fun testGlobalBlockLayoutAndRuntimeCompatibility() {
        if (!isMacOS()) return

        val libObjC = NativeLibrary.getInstance("objc")
        val libSystem = NativeLibrary.getInstance("System")

        val blockPtr = MacOSAudioPermissions.getOrCreatePermissionBlockPointer()
        val expectedIsa = libObjC.getGlobalVariableAddress("_NSConcreteGlobalBlock")

        assertEquals(expectedIsa, blockPtr.getPointer(0))
        assertEquals(MacOSAudioPermissions.BLOCK_IS_GLOBAL, blockPtr.getInt(8))
        assertEquals(0, blockPtr.getInt(12))

        val invokePtr = blockPtr.getPointer(16)
        val descriptorPtr = blockPtr.getPointer(24)
        assertNotNull(invokePtr)
        assertNotNull(descriptorPtr)
        assertEquals(0L, descriptorPtr.getLong(0))
        assertEquals(32L, descriptorPtr.getLong(8))

        val blockCopy = libSystem.getFunction("_Block_copy")
        val blockRelease = libSystem.getFunction("_Block_release")
        val blockSignature = libSystem.getFunction("_Block_signature")

        val copiedPtr = blockCopy.invokePointer(arrayOf(blockPtr))
        assertEquals(blockPtr, copiedPtr)
        blockRelease.invokeVoid(arrayOf(copiedPtr))

        val signaturePtr = blockSignature.invokePointer(arrayOf(blockPtr))
        assertNull(signaturePtr)
    }

    @Test
    fun testCallbackSurvivesGcAndDeliversGrantedAndDenied() {
        if (!isMacOS()) return

        val libSystem = NativeLibrary.getInstance("System")
        val blockRelease = libSystem.getFunction("_Block_release")

        runBlocking {
            val grantedResult = MacOSAudioPermissions.requestPermissionWithBlock { blockPtr ->
                thread(start = true) {
                    triggerGc()
                    val invokePtr = blockPtr.getPointer(16)
                    Function.getFunction(invokePtr).invokeVoid(arrayOf(blockPtr, 1.toByte()))
                    blockRelease.invokeVoid(arrayOf(blockPtr))
                }
            }
            assertEquals(AudioPermissionState.GRANTED, grantedResult)

            val deniedResult = MacOSAudioPermissions.requestPermissionWithBlock { blockPtr ->
                thread(start = true) {
                    triggerGc()
                    val invokePtr = blockPtr.getPointer(16)
                    Function.getFunction(invokePtr).invokeVoid(arrayOf(blockPtr, 0.toByte()))
                    blockRelease.invokeVoid(arrayOf(blockPtr))
                }
            }
            assertEquals(AudioPermissionState.DENIED, deniedResult)

            // Also verify GCD executes the block cleanly on com.apple.root.default-qos after GC.
            val dispatchAsync = libSystem.getFunction("dispatch_async")
            val getGlobalQueue = libSystem.getFunction("dispatch_get_global_queue")
            val globalQueue = getGlobalQueue.invokePointer(arrayOf(0L, 0L))

            val gcdResult = MacOSAudioPermissions.requestPermissionWithBlock { blockPtr ->
                thread(start = true) {
                    triggerGc()
                    dispatchAsync.invokeVoid(arrayOf(globalQueue, blockPtr))
                }
            }
            assertTrue(gcdResult == AudioPermissionState.GRANTED || gcdResult == AudioPermissionState.DENIED)
        }
    }

    @Test
    fun testConcurrentRequestsShareSingleNativeDispatch() {
        if (!isMacOS()) return

        val dispatchCount = AtomicInteger(0)
        val firstDispatched = CountDownLatch(1)
        val capturedBlockPtr = AtomicReference<Pointer?>()

        runBlocking {
            val first = async(Dispatchers.Default) {
                MacOSAudioPermissions.requestPermissionWithBlock { blockPtr ->
                    dispatchCount.incrementAndGet()
                    capturedBlockPtr.set(blockPtr)
                    firstDispatched.countDown()
                }
            }
            assertTrue(firstDispatched.await(5, TimeUnit.SECONDS))

            val second = async(Dispatchers.Default) {
                MacOSAudioPermissions.requestPermissionWithBlock { _ ->
                    dispatchCount.incrementAndGet()
                }
            }

            // Wait briefly so the second coroutine enters suspendCancellableCoroutine and joins.
            delay(100)
            assertEquals(1, dispatchCount.get())

            val blockPtr = assertNotNull(capturedBlockPtr.get())
            thread(start = true) {
                triggerGc()
                val invokePtr = blockPtr.getPointer(16)
                Function.getFunction(invokePtr).invokeVoid(arrayOf(blockPtr, 1.toByte()))
            }

            assertEquals(AudioPermissionState.GRANTED, first.await())
            assertEquals(AudioPermissionState.GRANTED, second.await())
        }
    }
}
