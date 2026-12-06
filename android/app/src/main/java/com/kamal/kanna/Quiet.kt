package com.kamal.kanna

import android.app.NotificationManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.time.LocalTime

/**
 * Quiet mode: when others are around, Kanna shows instead of speaking.
 * It still speaks into earphones if they're connected.
 */
object QuietState {
    fun isQuiet(ctx: Context): Boolean {
        val p = Prefs(ctx)
        if (p.quietManual) return true
        if (p.quietOnSilent) {
            val am = ctx.sys<AudioManager>()
            val nm = ctx.sys<NotificationManager>()
            if (am.ringerMode == AudioManager.RINGER_MODE_SILENT) return true
            if (nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return true
        }
        if (p.quietHours) {
            val (sh, sm) = p.hm(p.quietStart, 22, 30)
            val (eh, em) = p.hm(p.quietEnd, 7, 0)
            val now = LocalTime.now()
            val start = LocalTime.of(sh, sm); val end = LocalTime.of(eh, em)
            val inside = if (start <= end) now >= start && now < end else now >= start || now < end
            if (inside) return true
        }
        return false
    }

    fun earphones(ctx: Context): Boolean {
        val types = mutableSetOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET)
        if (Build.VERSION.SDK_INT >= 31) types += AudioDeviceInfo.TYPE_BLE_HEADSET
        return ctx.sys<AudioManager>().getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
    }

    /** May Kanna make sound right now? */
    fun canSpeak(ctx: Context): Boolean = !isQuiet(ctx) || (Prefs(ctx).earphonesOnly && earphones(ctx))

    /** Slap clips are loud and personal: only when not quiet, or into earphones. */
    fun canSlap(ctx: Context): Boolean = canSpeak(ctx) && !inCall(ctx)

    fun inCall(ctx: Context): Boolean {
        val m = ctx.sys<AudioManager>().mode
        return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION
    }
}
