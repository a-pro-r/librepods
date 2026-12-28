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

package me.kavishdevar.librepods.utils

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import me.kavishdevar.librepods.AssistantActivity

/**
 * Starts the assistant and, with Google's, reopens the microphone after every spoken answer until
 * the user stays silent. The system only runs one question and answer per launch.
 *
 * State only changes on the main thread.
 */
class AssistantConversation(
    private val context: Context,
    private val canContinue: () -> Boolean,
    private val onActiveChanged: () -> Unit
) {
    private enum class State { IDLE, OPENING, LISTENING, WAITING_FOR_ANSWER, SPEAKING, CLOSING }

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val keyguardManager = context.getSystemService(KeyguardManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var state = State.IDLE
    private var speechStartedAt = 0L
    private var mediaPlaying = false

    private val timeout = Runnable { end("no response while $state") }
    private val reopen = Runnable {
        when {
            !canContinue() -> end("AirPods disconnected or in a call")
            // The answer started playback, for example "play some jazz".
            audioManager.isMusicActive -> end("media is playing")
            else -> openMicrophone()
        }
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val listening = configs.any {
                it.clientAudioSource == MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
            if (listening && state == State.OPENING) {
                moveTo(State.LISTENING, LISTENING_TIMEOUT_MS)
            } else if (!listening && state == State.LISTENING) {
                moveTo(State.WAITING_FOR_ANSWER, ANSWER_TIMEOUT_MS)
            }
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            // Only active players are reported to apps.
            val mediaWasPlaying = mediaPlaying
            mediaPlaying = hasMedia(configs)
            if (mediaPlaying && !mediaWasPlaying && isActive && state != State.SPEAKING) {
                // The answer started playback after the microphone reopened, which closes it.
                end("media started")
                return
            }
            val speaking = configs.any {
                it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANT &&
                    it.audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_SPEECH
            }
            if (speaking && state == State.CLOSING) {
                // The answer was already on its way when the user closed the assistant.
                sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            } else if (speaking && state == State.WAITING_FOR_ANSWER) {
                handler.removeCallbacks(reopen)
                speechStartedAt = SystemClock.uptimeMillis()
                moveTo(State.SPEAKING, timeoutMs = null)
            } else if (!speaking && state == State.SPEAKING) {
                // Playback also pauses briefly at the start while Bluetooth leaves call mode.
                val spokeFor = SystemClock.uptimeMillis() - speechStartedAt
                moveTo(State.WAITING_FOR_ANSWER, ANSWER_TIMEOUT_MS)
                handler.postDelayed(
                    reopen, if (spokeFor < MIN_SPEECH_MS) STARTUP_PAUSE_MS else DRAIN_MS
                )
            }
        }
    }

    val isActive: Boolean
        get() = state != State.IDLE && state != State.CLOSING

    /** Starts a conversation, or interrupts the assistant and listens again. */
    fun listen() {
        handler.post {
            if (state == State.OPENING) {
                return@post
            } else if (state != State.IDLE) {
                openMicrophone()
            } else if (isGoogleAssistant()) {
                // Media that is already playing is about to be paused by the assistant.
                mediaPlaying = hasMedia(audioManager.activePlaybackConfigurations)
                audioManager.registerAudioRecordingCallback(recordingCallback, handler)
                audioManager.registerAudioPlaybackCallback(playbackCallback, handler)
                openMicrophone()
            } else {
                // Needs the overlay permission when LibrePods is in the background.
                context.startActivity(
                    Intent(context, AssistantActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /** Interrupts a spoken answer. Call when the AirPods detect that the wearer is talking. */
    fun onWearerSpeaking() {
        handler.post {
            if (state == State.SPEAKING) {
                Log.d(TAG, "Interrupted by voice")
                openMicrophone()
            }
        }
    }

    /** Ends the conversation. On the lock screen, also puts the assistant away. */
    fun close() {
        handler.post {
            if (!isActive) return@post
            // The assistant plays its answers like a media app, so pausing silences it.
            if (state == State.SPEAKING) sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            handler.removeCallbacks(reopen)
            moveTo(State.CLOSING, CLOSING_TIMEOUT_MS)
            // Apps cannot close the assistant's window. Going home puts it away, but would also leave
            // the app in use, so only do that when locked. Needs the overlay permission.
            if (!keyguardManager.isKeyguardLocked) return@post
            context.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun stop() {
        handler.post { end("service stopped") }
    }

    /**
     * Holds a virtual headset button, which makes the system open Google's hands-free mode, also
     * on the lock screen. Google rejects ACTION_VOICE_COMMAND when it is sent by other apps.
     */
    private fun openMicrophone() {
        handler.removeCallbacks(reopen)
        moveTo(State.OPENING, OPENING_TIMEOUT_MS)
        val downTime = SystemClock.uptimeMillis()
        val longPressTime = downTime + 500
        val key = KeyEvent.KEYCODE_HEADSETHOOK
        val down = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, key, 0)
        audioManager.dispatchMediaKeyEvent(down)
        audioManager.dispatchMediaKeyEvent(
            KeyEvent.changeTimeRepeat(down, longPressTime, 1, KeyEvent.FLAG_LONG_PRESS)
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(downTime, longPressTime, KeyEvent.ACTION_UP, key, 0)
        )
    }

    private fun sendKey(keyCode: Int) {
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun changeState(newState: State) {
        val wasActive = isActive
        state = newState
        if (wasActive != isActive) onActiveChanged()
    }

    private fun moveTo(newState: State, timeoutMs: Long?) {
        Log.d(TAG, "$state -> $newState")
        changeState(newState)
        handler.removeCallbacks(timeout)
        if (timeoutMs != null) handler.postDelayed(timeout, timeoutMs)
    }

    private fun end(reason: String) {
        if (state == State.IDLE) return
        Log.d(TAG, "Conversation ended: $reason")
        changeState(State.IDLE)
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(reopen)
        audioManager.unregisterAudioRecordingCallback(recordingCallback)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
    }

    private fun hasMedia(configs: List<AudioPlaybackConfiguration>) =
        configs.any { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }

    private fun isGoogleAssistant(): Boolean {
        val assistant = try {
            Settings.Secure.getString(context.contentResolver, "assistant")
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot read the default assistant, assuming Google", e)
            null
        }
        return assistant.isNullOrEmpty() || assistant.startsWith("$GOOGLE_PACKAGE/")
    }

    private companion object {
        const val TAG = "AssistantConversation"
        const val GOOGLE_PACKAGE = "com.google.android.googlequicksearchbox"

        const val OPENING_TIMEOUT_MS = 5_000L
        const val LISTENING_TIMEOUT_MS = 60_000L
        const val ANSWER_TIMEOUT_MS = 12_000L
        const val CLOSING_TIMEOUT_MS = 8_000L

        // Playback is reported as stopped about half a second before the last words are heard.
        const val DRAIN_MS = 450L
        const val MIN_SPEECH_MS = 500L
        const val STARTUP_PAUSE_MS = 1_200L
    }
}
