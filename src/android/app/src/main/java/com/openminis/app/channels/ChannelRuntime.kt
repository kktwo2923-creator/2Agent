package com.openminis.app.channels

import android.content.Context
import android.content.Intent
import android.os.Build

object ChannelRuntime {
    fun sync(context: Context) {
        val config = ChannelConfig.load(context)
        if (config.ready) start(context) else stop(context)
    }

    fun start(context: Context) {
        val intent = Intent(context, ChannelService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
    }

    fun stop(context: Context) {
        context.stopService(Intent(context, ChannelService::class.java))
    }
}
