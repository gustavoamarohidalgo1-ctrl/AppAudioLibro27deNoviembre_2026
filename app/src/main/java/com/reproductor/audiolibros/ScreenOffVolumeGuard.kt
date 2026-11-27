package com.reproductor.audiolibros

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat

/** Checks media volume when the player's own window cannot handle volume keys. */
internal class ScreenOffVolumeGuard(
    private val context: Context,
    private val handler: Handler,
    private val audio: AudioManager,
    private val isPlaying: () -> Boolean
) {
    private var registered = false
    private var screenOff = false
    private var playerWindowFocused = false
    private val needsChecks get() = registered && (screenOff || !playerWindowFocused)
    private var nextCheckAt = 0L
    private var fastUntil = 0L

    private var lastExternalLevel: Int? = null
    private var panelLikelyUntil = 0L
    private var panelDeadline = 0L
    private var deferredThisRead = false
    private var requestedFloor = false
    private var unconfirmedRetries = 0
    private val onFloorWrite: () -> Unit = { requestedFloor = true }
    private val waitAtThree: () -> Boolean = {
        val now = SystemClock.uptimeMillis()
        if (REDMI_PANEL_WORKAROUND && needsChecks && !screenOff && lastExternalLevel == MusicVolumeFloor.MINIMUM_INDEX &&
            panelDeadline == 0L && now < panelLikelyUntil) {
            // HyperOS can leave the slider at 3 if its in-flight key animation is corrected too early.
            panelDeadline = now + PANEL_ANIMATION_MS
        }
        deferredThisRead = needsChecks && !screenOff && now < panelDeadline
        deferredThisRead
    }
    private val check = Runnable {
        nextCheckAt = 0L
        if (needsChecks && isPlaying()) enforce()
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val off = !context.getSystemService(PowerManager::class.java).isInteractive
            if (off != screenOff) stopChecks()
            screenOff = off
            updateChecks()
        }
    }

    fun setPlayerWindowFocused(focused: Boolean) {
        if (playerWindowFocused == focused) return
        playerWindowFocused = focused
        if (!screenOff) {
            if (focused && panelDeadline != 0L && isPlaying()) enforce() else updateChecks()
        }
    }

    private fun updateChecks() {
        if (needsChecks && isPlaying()) enforce() else stopChecks()
    }

    fun start() {
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) }
            ContextCompat.registerReceiver(context, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
            screenOff = !context.getSystemService(PowerManager::class.java).isInteractive
        } catch (error: RuntimeException) {
            // The player's volume callbacks and checkpoint heartbeat still protect playback.
            Log.w("ScreenOffVolumeGuard", "No se pudo observar el estado de la pantalla", error)
        }
    }

    fun onDeviceVolumeChanged(volume: Int, muted: Boolean) {
        if (!isPlaying()) return
        if (muted || volume < MusicVolumeFloor.MINIMUM_INDEX ||
            (needsChecks && (volume <= NEAR_FLOOR || nextCheckAt != 0L))) {
            enforce()
        }
    }

    /** Return the volume for the playback checkpoint and keep at most one check pending. */
    fun enforce(): Int? {
        requestedFloor = false
        deferredThisRead = false
        val level = MusicVolumeFloor.enforce(audio, waitAtThree, onFloorWrite)
        val now = SystemClock.uptimeMillis()
        if (deferredThisRead) {
            scheduleAt(minOf(panelDeadline, now + REPEAT_CHECK_MS))
            // The last confirmed level was 4. Do not persist the provisional 3 for boot recovery.
            return MusicVolumeFloor.MINIMUM_INDEX
        }
        panelDeadline = 0L
        if (REDMI_PANEL_WORKAROUND && needsChecks && !screenOff) {
            if (level == MusicVolumeFloor.MINIMUM_INDEX &&
                ((lastExternalLevel ?: 0) > MusicVolumeFloor.MINIMUM_INDEX ||
                    (requestedFloor && lastExternalLevel == MusicVolumeFloor.MINIMUM_INDEX))) {
                panelLikelyUntil = now + PANEL_LIFETIME_MS
            }
            lastExternalLevel = level
        }
        // A held key can win the race between writing 4 and checking the result.
        // Allow two short retries, but do not keep trying an ineffective write indefinitely.
        val retryLow = requestedFloor && level != null && level in 0 until MusicVolumeFloor.MINIMUM_INDEX &&
            unconfirmedRetries < MAX_UNCONFIRMED_RETRIES
        if (!needsChecks || level == null || (level < MusicVolumeFloor.MINIMUM_INDEX && !retryLow) ||
            (screenOff && level > NEAR_FLOOR)) {
            stopChecks()
        } else {
            unconfirmedRetries = if (retryLow) unconfirmedRetries + 1 else 0
            if (requestedFloor) fastUntil = now + BURST_DURATION_MS
            val delay = when {
                // Keep watching a descent from a higher starting level on Home or in another app.
                !screenOff && level > NEAR_FLOOR -> BACKGROUND_HIGH_CHECK_MS
                // Sample sooner while the Redmi volume panel is likely still open.
                !screenOff && level == MusicVolumeFloor.MINIMUM_INDEX && now < panelLikelyUntil -> REPEAT_CHECK_MS
                now < fastUntil -> REPEAT_CHECK_MS
                !screenOff && level == MusicVolumeFloor.MINIMUM_INDEX -> BACKGROUND_FLOOR_CHECK_MS
                !screenOff -> BACKGROUND_NEAR_CHECK_MS
                level == MusicVolumeFloor.MINIMUM_INDEX -> AT_FLOOR_CHECK_MS
                else -> IDLE_CHECK_MS
            }
            scheduleAt(now + delay)
        }
        return level
    }

    private fun scheduleAt(due: Long) {
        if (nextCheckAt == 0L || due < nextCheckAt) {
            if (nextCheckAt != 0L) handler.removeCallbacks(check)
            nextCheckAt = due
            handler.postAtTime(check, due)
        }
    }

    fun stopChecks() {
        lastExternalLevel = null
        panelLikelyUntil = 0L
        panelDeadline = 0L
        if (nextCheckAt != 0L) handler.removeCallbacks(check)
        nextCheckAt = 0L
        fastUntil = 0L
        unconfirmedRetries = 0
    }

    fun release() {
        stopChecks()
        if (registered) context.unregisterReceiver(screenReceiver)
    }

    private companion object {
        const val NEAR_FLOOR = MusicVolumeFloor.MINIMUM_INDEX + 1
        val REDMI_PANEL_WORKAROUND = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) &&
            Build.DEVICE.equals("tanzanite", ignoreCase = true)
        const val PANEL_ANIMATION_MS = 85L
        const val PANEL_LIFETIME_MS = 2_200L
        const val BACKGROUND_FLOOR_CHECK_MS = 32L
        const val BACKGROUND_NEAR_CHECK_MS = 110L
        const val BACKGROUND_HIGH_CHECK_MS = 240L
        const val IDLE_CHECK_MS = 240L
        const val AT_FLOOR_CHECK_MS = 110L
        const val MAX_UNCONFIRMED_RETRIES = 2
        const val REPEAT_CHECK_MS = 15L
        const val BURST_DURATION_MS = 1_000L
    }
}
