package com.obakepet.companion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.EnumMap
import java.util.concurrent.Semaphore
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Lightweight zero-asset procedural soft clay & chime sound synthesizer.
 * Pre-renders all 5 cue buffers once and caps concurrent AudioTracks to 3.
 */
object ObakeSoundEngine {

    enum class Cue(val durationSec: Double) {
        PET(0.11),
        SPIN(0.18),
        BOUNCE(0.10),
        PEEKABOO(0.14),
        DOCK(0.08)
    }

    private const val SAMPLE_RATE = 22050
    private const val MAX_CONCURRENT_TRACKS = 3

    private val trackPermits = Semaphore(MAX_CONCURRENT_TRACKS)
    private val preRenderedBuffers: EnumMap<Cue, ShortArray> by lazy {
        EnumMap<Cue, ShortArray>(Cue::class.java).apply {
            Cue.values().forEach { cue ->
                put(cue, synthesizePcm(cue))
            }
        }
    }

    internal fun synthesizePcm(cue: Cue): ShortArray {
        val durationSec = cue.durationSec
        val numSamples = (SAMPLE_RATE * durationSec).toInt()
        val pcm = ShortArray(numSamples)

        for (i in 0 until numSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val env = exp(-t * 26.0) * (1.0 - exp(-t * 420.0))
            val freq = when (cue) {
                Cue.PET -> 520.0 + 180.0 * (t / durationSec)
                Cue.SPIN -> 440.0 + 360.0 * (t / durationSec)
                Cue.BOUNCE -> 310.0 + 220.0 * sin((t / durationSec) * PI)
                Cue.PEEKABOO -> 620.0 - 190.0 * (t / durationSec)
                Cue.DOCK -> 380.0
            }
            val wave = sin(2.0 * PI * freq * t) * 0.75 + sin(4.0 * PI * freq * t) * 0.25
            pcm[i] = (wave * env * 6800.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return pcm
    }

    fun play(context: Context, scope: CoroutineScope, cue: Cue) {
        val prefs = context.getSharedPreferences("obake_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("sound_fx", false)) return

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return

        if (!trackPermits.tryAcquire()) return

        scope.launch(Dispatchers.Default) {
            try {
                runCatching {
                    val pcm = preRenderedBuffers[cue] ?: return@runCatching
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(pcm.size * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()

                    try {
                        track.write(pcm, 0, pcm.size)
                        track.play()
                        delay((cue.durationSec * 1000).toLong() + 30L)
                    } finally {
                        runCatching { track.stop() }
                        runCatching { track.release() }
                    }
                }
            } finally {
                trackPermits.release()
            }
        }
    }
}
