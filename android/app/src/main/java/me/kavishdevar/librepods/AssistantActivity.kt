/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log

/**
 * Opens the user's default assistant. The Google app rejects ACTION_VOICE_COMMAND from third-party
 * apps, so ask the system to show the assistant instead. Only a visible activity may do that.
 *
 * Adapted from https://github.com/librepods-org/librepods/pull/1051
 */
class AssistantActivity : Activity() {
    private var requested = false

    // Focus can arrive before Android considers the activity visible to showAssist.
    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        if (requested || isFinishing) return
        requested = true
        requestAssistant(retry = true)
    }

    private fun requestAssistant(retry: Boolean) {
        if (isFinishing || isDestroyed) return
        try {
            val accepted = showAssist(Bundle().apply {
                putBoolean(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, false)
                putInt(Intent.EXTRA_ASSIST_INPUT_DEVICE_ID, -1)
                putInt("invocation_type", 2) // AOSP INVOCATION_TYPE_PHYSICAL_GESTURE
                putLong("invocation_time_ms", SystemClock.elapsedRealtime())
            })
            Log.d(TAG, "Assistant request accepted: $accepted")
            // A launcher transition can finish before the system marks us visible.
            if (!accepted && retry && window.decorView.postDelayed({
                if (hasWindowFocus()) requestAssistant(retry = false) else finish()
            }, 150L)) return
        } catch (e: SecurityException) {
            Log.w(TAG, "Assistant unavailable", e)
        }
        finish()
    }

    private companion object {
        const val TAG = "AssistantActivity"
    }
}
