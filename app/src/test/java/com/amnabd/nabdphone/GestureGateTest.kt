package com.amnabd.nabdphone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class GestureGateTest {

    @Test fun stopBeforeDispatchRefusesSend() {
        val epoch = ControlStopEpoch()
        val gate = GestureGate(epoch)
        val entry = epoch.current()
        epoch.bump()
        gate.cancelAll()
        var sent = false
        val wait = gate.dispatch(entry) { sent = true; true }
        assertNull(wait)
        assertFalse(sent)
    }

    @Test fun stopDuringSendCancelsWaiter() {
        val epoch = ControlStopEpoch()
        val gate = GestureGate(epoch)
        val entry = epoch.current()
        val sendStarted = CountDownLatch(1)
        val allowSendReturn = CountDownLatch(1)
        var wait: GestureGate.Wait? = null
        val t = thread {
            wait = gate.dispatch(entry) {
                sendStarted.countDown()
                allowSendReturn.await(5, TimeUnit.SECONDS)
                true
            }
        }
        assertTrue(sendStarted.await(5, TimeUnit.SECONDS))
        // Stop lands while send holds the gate lock: cancelAll must wait for
        // registration to finish, then still reach this waiter.
        val stopper = thread {
            epoch.bump()
            gate.cancelAll()
        }
        Thread.sleep(100)
        allowSendReturn.countDown()
        t.join(5_000)
        stopper.join(5_000)
        assertNotNull(wait)
        assertTrue(wait!!.cancelled)
        assertTrue(wait!!.latch.await(1, TimeUnit.SECONDS))
    }

    @Test fun stopCannotBumpBetweenEpochCheckAndSend() {
        // The precise window: dispatch has passed its epoch check and is about
        // to send when stop() is attempted. The bump must not land until the
        // send completes, and the waiter must end cancelled.
        val epoch = ControlStopEpoch()
        val gate = GestureGate(epoch)
        val entry = epoch.current()
        val inSend = CountDownLatch(1)
        val finishSend = CountDownLatch(1)
        var epochDuringSend = -1L
        var wait: GestureGate.Wait? = null
        val dispatcher = thread {
            wait = gate.dispatch(entry) {
                inSend.countDown()
                finishSend.await(5, TimeUnit.SECONDS)
                epochDuringSend = epoch.current()
                true
            }
        }
        assertTrue(inSend.await(5, TimeUnit.SECONDS))
        val stopper = thread { gate.stop() }
        Thread.sleep(150)
        assertTrue("bump landed between epoch check and send", epoch.current() == entry)
        finishSend.countDown()
        dispatcher.join(5_000)
        stopper.join(5_000)
        assertTrue(epochDuringSend == entry)
        assertNotNull(wait)
        assertTrue(wait!!.cancelled)
        // And a dispatch after the stop is refused without sending.
        var sent = false
        assertNull(gate.dispatch(entry) { sent = true; true })
        assertFalse(sent)
    }

    @Test fun concurrentStopNeverSendsAfterStop() {
        repeat(200) {
            val epoch = ControlStopEpoch()
            val gate = GestureGate(epoch)
            val entry = epoch.current()
            val stopReturned = AtomicBoolean(false)
            val sentAfterStop = AtomicBoolean(false)
            val start = CountDownLatch(1)
            val dispatcher = thread {
                start.await()
                gate.dispatch(entry) {
                    if (stopReturned.get()) sentAfterStop.set(true)
                    true
                }
            }
            val stopper = thread {
                start.await()
                gate.stop()
                stopReturned.set(true)
            }
            start.countDown()
            dispatcher.join(5_000)
            stopper.join(5_000)
            assertFalse(sentAfterStop.get())
        }
    }
}
