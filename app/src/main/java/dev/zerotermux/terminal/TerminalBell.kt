package dev.zerotermux.terminal

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator

/**
 * The BEL of a Termux environment with `bell-character` set: a 50 ms vibration or beep, and a
 * BEL within [TermuxViewRules.BELL_MIN_INTERVAL_MS] of the last one that rang is dropped, as the
 * official `BellUtil` does. One per terminal page; [release] frees the tone generator.
 */
internal class TerminalBell(context: Context) {
    private val vibrator: Vibrator? = context.getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() }
    private var tone: ToneGenerator? = null
    private var lastRing: Long? = null

    fun ring(effect: TermuxViewRules.BellEffect) {
        val now = SystemClock.elapsedRealtime()
        if (!TermuxViewRules.bellRings(lastRing, now)) return
        lastRing = now
        when (effect) {
            TermuxViewRules.BellEffect.Vibrate ->
                vibrator?.vibrate(VibrationEffect.createOneShot(TermuxViewRules.BELL_VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE))
            TermuxViewRules.BellEffect.Beep -> beep()
            TermuxViewRules.BellEffect.Haptic, TermuxViewRules.BellEffect.None -> Unit
        }
    }

    private fun beep() {
        val generator = tone ?: try {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, TONE_VOLUME)
        } catch (_: RuntimeException) {
            // The audio service refuses a generator while the device is out of streams; a beep is then skipped.
            return
        }
        tone = generator
        generator.startTone(ToneGenerator.TONE_PROP_BEEP, TermuxViewRules.BELL_VIBRATE_MS.toInt())
    }

    fun release() {
        tone?.release()
        tone = null
    }
}

private const val TONE_VOLUME = 100
