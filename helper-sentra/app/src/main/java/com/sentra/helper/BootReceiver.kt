package com.sentra.helper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Enforcer.isDeviceOwner(context)) {
            EnforcementJob.schedule(context)
            if (!Enforcer.isPinardinEnabled(context)) Enforcer.enforce(context)
        }
    }
}
