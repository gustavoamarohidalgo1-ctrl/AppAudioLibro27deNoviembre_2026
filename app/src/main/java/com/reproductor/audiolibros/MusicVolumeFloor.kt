package com.reproductor.audiolibros

import android.media.AudioManager
import android.util.Log

internal object MusicVolumeFloor {
    const val MINIMUM_INDEX = 4
    private const val STREAM = AudioManager.STREAM_MUSIC
    private const val TAG = "MusicVolumeFloor"

    private fun canAdjust(audio: AudioManager): Boolean =
        !audio.isVolumeFixed && audio.mode == AudioManager.MODE_NORMAL

    fun shouldBlockVolumeDown(audio: AudioManager): Boolean = try {
        audio.getStreamVolume(STREAM) in 0..MINIMUM_INDEX && canAdjust(audio)
    } catch (error: RuntimeException) {
        Log.w(TAG, "No se pudo consultar el volumen multimedia", error)
        false
    }

    /** Read the active output, correct a low level, and return the observed index for persistence. */
    fun enforce(audio: AudioManager, waitAtThree: () -> Boolean, onFloorWrite: () -> Unit): Int? {
        return try {
            val current = audio.getStreamVolume(STREAM)
            if (current < 0) return null
            if (current >= MINIMUM_INDEX || !canAdjust(audio)) return current
            val floor = minOf(MINIMUM_INDEX, audio.getStreamMaxVolume(STREAM))
            // The user may already have raised the volume since the event or changed outputs.
            val latest = audio.getStreamVolume(STREAM)
            if (latest !in 0 until floor) return latest.takeIf { it >= 0 }
            if (floor == MINIMUM_INDEX && latest == MINIMUM_INDEX - 1 && waitAtThree()) return latest
            audio.setStreamVolume(STREAM, floor, 0)
            if (floor == MINIMUM_INDEX) onFloorWrite()
            audio.getStreamVolume(STREAM).takeIf { it >= 0 }
        } catch (error: RuntimeException) {
            Log.w(TAG, "No se pudo aplicar el mínimo de volumen multimedia", error)
            null
        }
    }
}
