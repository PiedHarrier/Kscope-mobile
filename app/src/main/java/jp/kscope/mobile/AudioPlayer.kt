package jp.kscope.mobile

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.tanh

/**
 * Plays the radio's USB sound (12-bit samples around 0) on the phone. The radio's own speaker stays shut (SQ 2);
 * the squelch is done here with [gateOpen], and the volume glides so nothing clicks.
 */
class AudioPlayer(private val rate: Int = 19200) {
    @Volatile var gateOpen = false
    @Volatile var volume = 1f   // 0 .. 2 (1 = x8: half of full scale of what the 12 bits could spread to, so there is headroom)
    @Volatile var drops = 0     // the queue ran over (the player was behind)
    @Volatile var clips = 0     // samples the limiter had to hold
    @Volatile var frames = 0    // audio frames received
    @Volatile var lost = 0      // samples missing by the radio's own sample counter (the USB or the ring lost them)
    @Volatile var over = 0      // frames in which the radio's ring ran over (fill 255)
    @Volatile var rail = 0      // samples at the ADC's ends: the signal is cut before it ever reaches the phone
    private var expected = -1
    @Volatile private var trk: AudioTrack? = null
    /** For the status line: underruns of the output, dropped bursts, limited samples. */
    fun stats(): String = "f$frames u${trk?.underrunCount ?: 0} d$drops L$lost O$over R$rail"
    @Volatile var rec: WavRecorder? = null   // gets what is heard, at a fixed level (not the volume slider's)
    private class Chunk(val s: ShortArray, val start: Boolean)
    private val q = LinkedBlockingQueue<Chunk>()
    @Volatile private var running = false
    private var th: Thread? = null

    fun start() {
        if (running) return
        running = true
        q.clear(); drops = 0; clips = 0; frames = 0; lost = 0; over = 0; rail = 0; expected = -1
        th = Thread { loop() }.also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        rec?.close()
        th?.interrupt(); th = null
        q.clear()
    }

    /** Called from the USB thread for each audio frame. */
    fun push(s: ShortArray, start: Boolean, index: Int, fill: Int) {
        if (!running) return
        frames++
        if (fill == 255) over++
        if (expected >= 0 && !start) { val gap = (index - expected) and 0xFFFF; if (gap in 1..30000) lost += gap }
        expected = (index + s.size) and 0xFFFF
        for (v in s) if (v >= 2040 || v <= -2040) rail++
        if (q.size > rate * 3 / 10 / 36) { q.clear(); drops++ }   // more than ~0.3 s waiting: the player is behind, start over
        q.offer(Chunk(s, start))
    }

    private fun loop() {
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(max(minBuf, rate / 5 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
        } catch (e: Exception) { running = false; return }
        trk = track
        var playing = false
        var g = 0f                    // the gain that is applied, glides to the target
        var gr = 0f                   // the same for the recording: 1 or 0, whatever the volume
        var xPrev = 0f; var yPrev = 0f // DC blocker
        val k = 1f - Math.exp(-1.0 / (0.010 * rate)).toFloat() // ~10 ms glide
        try {
            track.write(ShortArray(rate * 60 / 1000), 0, rate * 60 / 1000) // 60 ms of silence to start from
            while (running) {
                val c = q.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (c.start) g = 0f                       // the radio started its stream again: fade in, don't join
                val out = ShortArray(c.s.size)
                val recOut = if (rec?.enabled == true) ShortArray(c.s.size) else null
                val target = if (gateOpen) volume else 0f
                val rtarget = if (gateOpen) 1f else 0f
                for (i in c.s.indices) {
                    val x = c.s[i].toFloat()
                    val y = x - xPrev + 0.995f * yPrev
                    xPrev = x; yPrev = y
                    g += (target - g) * k
                    val v = y * 8f * g
                    var m = abs(v)
                    if (m > 32000f) clips++
                    if (m > 20000f) m = 20000f + 12767f * tanh((m - 20000f) / 12767f) // soft knee instead of a hard cut
                    out[i] = (if (v < 0f) -m else m).toInt().toShort()
                    if (recOut != null) {
                        gr += (rtarget - gr) * k
                        val rv = y * 8f * gr
                        var rm = abs(rv)
                        if (rm > 20000f) rm = 20000f + 12767f * tanh((rm - 20000f) / 12767f)
                        recOut[i] = (if (rv < 0f) -rm else rm).toInt().toShort()
                    }
                }
                track.write(out, 0, out.size)
                if (recOut != null) rec?.feed(recOut, gateOpen) else rec?.feed(ShortArray(0), false)
                if (!playing) { track.play(); playing = true }
            }
        } catch (_: Exception) {
        } finally {
            trk = null
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }
}
