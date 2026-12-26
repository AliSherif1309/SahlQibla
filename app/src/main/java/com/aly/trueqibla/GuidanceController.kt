package com.aly.trueqibla

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-Kotlin hysteresis state machine for Qibla alignment lock.
 * Enters aligned state at `|diff| <= LOCK_DEG` (2.5°) and stays aligned until `|diff| > UNLOCK_DEG` (4.5°),
 * eliminating rapid chatter / repeated buzzes around the boundary.
 */
class AlignmentHysteresis(
    val lockDeg: Double = DEFAULT_LOCK_DEG,
    val unlockDeg: Double = DEFAULT_UNLOCK_DEG
) {
    companion object {
        const val DEFAULT_LOCK_DEG = 2.5
        const val DEFAULT_UNLOCK_DEG = 4.5
    }

    var aligned: Boolean = false
        private set

    fun reset() {
        aligned = false
    }

    /** Returns `true` on the exact frame that transitions from unaligned -> aligned. */
    fun update(absDiffDeg: Double, trustworthy: Boolean): Boolean {
        if (!trustworthy || !absDiffDeg.isFinite()) {
            aligned = false
            return false
        }
        val was = aligned
        aligned = if (was) absDiffDeg <= unlockDeg else absDiffDeg <= lockDeg
        return aligned && !was
    }
}

/**
 * Manages haptic ticks, zero-latency SoundPool alignment chime (decoupled from TTS),
 * and optional spoken turning guidance with boundary hysteresis.
 */
class GuidanceController(
    private val context: Context,
    private val arabic: Boolean
) {
    private val handler = Handler(Looper.getMainLooper())
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private val hysteresis = AlignmentHysteresis()
    private var soundPool: SoundPool? = null
    private var chimeSoundId: Int = 0
    private var chimeLoaded: Boolean = false

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false

    private var lastPulseAt: Long = 0L
    private var lastSpokenAt: Long = 0L

    var vibOn: Boolean = true
    var chimeOn: Boolean = true
    var ttsOn: Boolean = false
        set(value) {
            field = value
            if (value) ensureTts() else tts?.stop()
        }

    val isAligned: Boolean get() = hysteresis.aligned

    init {
        initSoundPool()
    }

    private fun initSoundPool() {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val sp = SoundPool.Builder()
                .setMaxStreams(1)
                .setAudioAttributes(attrs)
                .build()
            sp.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0 && sampleId == chimeSoundId) chimeLoaded = true
            }
            chimeSoundId = sp.load(context, R.raw.sahl_chime, 1)
            soundPool = sp
        } catch (_: Exception) {
        }
    }

    fun ensureTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = if (arabic) Locale.forLanguageTag("ar") else Locale.US
                    ttsReady = true
                }
            }
        } catch (_: Exception) {
        }
    }

    fun resetAlignment() {
        hysteresis.reset()
    }

    fun pulse(ms: Long) {
        try {
            vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
    }

    fun playChime() {
        if (!chimeLoaded) return
        try {
            soundPool?.play(chimeSoundId, 0.38f, 0.38f, 1, 0, 1.0f)
        } catch (_: Exception) {
        }
    }

    fun speak(msg: String) {
        if (!ttsOn || !ttsReady) return
        try {
            tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "qibla_cue")
        } catch (_: Exception) {
        }
    }

    /**
     * Updates hysteresis and triggers haptic/chime/TTS cues when appropriate.
     * Returns whether the user is currently aligned (using hysteresis).
     */
    fun guide(diffDeg: Double, trustworthy: Boolean, suppressed: Boolean, nowMs: Long): Boolean {
        val absDiff = abs(diffDeg)
        val justLocked = hysteresis.update(absDiff, trustworthy)
        if (!trustworthy || suppressed) return false

        if (justLocked) {
            if (vibOn) {
                pulse(75)
                handler.postDelayed({ pulse(75) }, 155)
            }
            if (chimeOn) playChime()
            if (ttsOn) {
                speak(if (arabic) "أنت متجه إلى القبلة" else "Facing the Qibla")
                lastSpokenAt = nowMs
            }
            return true
        }

        if (!hysteresis.aligned && absDiff < 45.0) {
            if (vibOn) {
                val interval = (120 + (absDiff / 45.0) * 1100).toLong()
                if (nowMs - lastPulseAt > interval) {
                    pulse(15)
                    lastPulseAt = nowMs
                }
            }
            if (ttsOn && nowMs - lastSpokenAt > 2500L) {
                val deg = absDiff.toInt()
                val msg = if (diffDeg > 0) {
                    if (arabic) "استدر $deg درجة يمينًا" else "Turn $deg degrees right"
                } else {
                    if (arabic) "استدر $deg درجة يسارًا" else "Turn $deg degrees left"
                }
                speak(msg)
                lastSpokenAt = nowMs
            }
        }
        return hysteresis.aligned
    }

    fun stopActive() {
        handler.removeCallbacksAndMessages(null)
        vibrator?.cancel()
        tts?.stop()
    }

    fun release() {
        stopActive()
        try { soundPool?.release() } catch (_: Exception) {}
        soundPool = null
        chimeLoaded = false
        tts?.shutdown()
        tts = null
        ttsReady = false
    }
}
