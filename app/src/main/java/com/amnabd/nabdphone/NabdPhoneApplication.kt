package com.amnabd.nabdphone

import android.app.Application

/**
 * Process-level entrypoint: runs once per OS process before any Activity or Service, ensuring
 * remote control never remains enabled across a process kill, crash, or device reboot.
 */
class NabdPhoneApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        TimedControlGate.resetControlOnProcessStart(this)
    }
}
