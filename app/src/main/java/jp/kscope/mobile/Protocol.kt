package jp.kscope.mobile

/** KScope serial protocol (docs/PROTOCOL.md): AB CD type len payload sum. Frequencies in 10 Hz units. */
object Proto {
    const val HELLO = 1; const val RANGE = 2; const val LIST_ADD = 4; const val LIST_START = 5; const val CHANNELS = 6; const val PAUSE = 11; const val THR = 15; const val RULE = 7; const val LISTEN = 8
    const val RESUME = 9; const val SQ = 13; const val ALIVE = 14; const val STOP = 18; const val RX = 20; const val AUDIO = 23; const val FM = 21
    const val POINTS = 0x82; const val CHANNEL = 0x83; const val STATE = 0x84; const val END = 0x86; const val LISTNAME = 0x87

    fun frame(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        var s = (type + payload.size) and 255
        for (b in payload) s = (s + (b.toInt() and 255)) and 255
        return byteArrayOf(0xAB.toByte(), 0xCD.toByte(), type.toByte(), payload.size.toByte()) + payload + s.toByte()
    }
    private fun u32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun u16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

    fun hello() = frame(HELLO)
    /** Broadcast FM on the radio's FM chip (wide FM), beside the sweep: freq in 0.1 MHz (100 kHz steps), 0 = off */
    fun fm(tenthMHz: Int) = frame(FM, u16(tenthMHz))
    fun channels() = frame(CHANNELS)
    fun pause() = frame(PAUSE)
    /** each channel's own threshold by its place in the sweep, from u16 offset: dBm + 160, 0 = the common one, 255 = skipped */
    fun thr(offset: Int, bytes: ByteArray) = frame(THR, u16(offset) + bytes)
    /** the ticked memory channels: a bitmap, byte offset first (bit i and 7 of byte i shr 3 = channel i) */
    fun listSel(offset: Int, bytes: ByteArray) = frame(LIST_ADD, byteArrayOf(offset.toByte()) + bytes)
    fun listStart(wait: Int, count: Int, once: Boolean, name: String) =
        frame(LIST_START, byteArrayOf(wait.toByte()) + u16(count) + byteArrayOf(if (once) 1 else 0) +
            name.uppercase().take(12).map { (it.code and 127).toByte() }.toByteArray())
    fun alive() = frame(ALIVE)
    fun stop() = frame(STOP)
    fun resume() = frame(RESUME)
    /** first/step in 10 Hz units; wait 0 fast, 1 normal, 5 precise */
    fun range(first: Long, step: Int, count: Int, wait: Int) =
        frame(RANGE, u32(first) + u16(step) + u16(count) + byteArrayOf(wait.toByte()))
    /** action 2 = never stop on a signal (sweep only); thr in dBm */
    fun rule(thrDbm: Int, action: Int, holdTenthSec: Int, offsetDb: Int) =
        frame(RULE, byteArrayOf(thrDbm.coerceIn(-128, 127).toByte(), action.toByte(), holdTenthSec.toByte(), offsetDb.toByte()))
    fun listen(freq10Hz: Long, am: Boolean) = frame(LISTEN, u32(freq10Hz) + byteArrayOf(if (am) 1 else 0))
    /** The radio's sound over USB. rate 0 = 9.6, 1 = 19.2, 2 = 38.4 kHz; speaker = also on the radio's speaker (FM chip only) */
    fun audio(rate: Int, raw: Boolean, speaker: Boolean, on: Boolean) =
        frame(AUDIO, byteArrayOf(((rate and 3) or (if (raw) 0x10 else 0) or (if (speaker) 0x20 else 0) or (if (on) 0x40 else 0)).toByte()))
    /** mode 0 auto 1 FM 2 AM 3 USB; filter 0 VFO's 1 25k 2 12.5k 3 6.25k 4 AM 5 wide; gain 0 auto, 1-4 fixed (strongest first) */
    fun rx(mode: Int, filter: Int, gain: Int) = frame(RX, byteArrayOf(mode.toByte(), filter.toByte(), gain.toByte()))
    /** 0 auto, 1 open, 2 off */
    fun squelch(mode: Int) = frame(SQ, byteArrayOf(mode.toByte()))
}

class Points(val end: Boolean, val stride: Int, val first: Int, val levels: IntArray, val list: Boolean = false) // level dBm+160, 0 = not measured
class RadioState(val mode: Int, val paused: Boolean, val freq10Hz: Long, val levelDbm: Int?, val fm: Int = 0) // fm: the FM chip's station in 0.1 MHz, 0 = off

fun decodePoints(p: ByteArray): Points? {
    if (p.size < 4) return null
    val n = p[3].toInt() and 255
    if (p.size < 4 + n) return null
    val k = p[0].toInt()
    return Points(
        end = k and 0x40 != 0,
        stride = if (k and 0x20 != 0) 4 else 1,
        first = (p[1].toInt() and 255) or ((p[2].toInt() and 255) shl 8),
        levels = IntArray(n) { p[4 + it].toInt() and 255 },
        list = k and 1 != 0
    )
}

fun decodeState(p: ByteArray): RadioState? {
    if (p.size < 8) return null
    val f = (p[2].toLong() and 255) or ((p[3].toLong() and 255) shl 8) or
        ((p[4].toLong() and 255) shl 16) or ((p[5].toLong() and 255) shl 24)
    val lv = p[6].toInt() and 255
    val fm = if (p.size >= 17) (p[15].toInt() and 255) or ((p[16].toInt() and 255) shl 8) else 0
    return RadioState(p[0].toInt() and 255, p[1].toInt() != 0, f, if (lv == 0) null else lv - 160, fm)
}

/** Bytes in, frames out. The sound's A5 5A frames go to onAudio, if given. */
class Parser(
    private val onFrame: (Int, ByteArray) -> Unit,
    private val onAudio: ((Int, ShortArray, Boolean, Int, Int) -> Unit)? = null // cfg, samples around 0 (full scale 2048), first frame of a stream, index, fill
) {
    private var b = ByteArray(0)
    private var n = 0
    fun push(data: ByteArray) {
        if (n + data.size > b.size) b = b.copyOf(maxOf(b.size * 2, n + data.size))
        System.arraycopy(data, 0, b, n, data.size); n += data.size
        var pos = 0
        loop@ while (true) {
            while (n - pos >= 2 && !(u(pos) == 0xAB && u(pos + 1) == 0xCD) && !(u(pos) == 0xA5 && u(pos + 1) == 0x5A)) pos++
            if (n - pos < 5) break
            if (u(pos) == 0xA5) {
                val cfg = u(pos + 2); val c = u(pos + 3)
                if (cfg and 0x80 != 0 || (cfg and 3) == 3 || cfg and 4 == 0 || c < 2 || c > 36 || c and 1 != 0) { pos++; continue@loop }
                val total = 8 + c / 2 * 3
                if (n - pos < total) break
                var s = 0
                for (i in 2 until total - 1) s = (s + u(pos + i)) and 255
                if (s == u(pos + total - 1)) {
                    onAudio?.let { cb ->
                        val smp = ShortArray(c)
                        var i = 0; var q = pos + 7
                        while (i < c) {
                            smp[i] = (((u(q) or ((u(q + 1) and 0x0f) shl 8))) - 2048).toShort()
                            smp[i + 1] = ((((u(q + 1) shr 4) or (u(q + 2) shl 4))) - 2048).toShort()
                            i += 2; q += 3
                        }
                        cb(cfg, smp, cfg and 8 != 0, u(pos + 4) or (u(pos + 5) shl 8), u(pos + 6))
                    }
                    pos += total
                } else pos++
                continue
            }
            val len = u(pos + 3)
            if (n - pos < 5 + len) break
            val type = u(pos + 2)
            var s = (type + len) and 255
            for (i in 0 until len) s = (s + u(pos + 4 + i)) and 255
            if (s == u(pos + 4 + len)) onFrame(type, b.copyOfRange(pos + 4, pos + 4 + len))
            pos += 5 + len
        }
        if (pos > 0) { System.arraycopy(b, pos, b, 0, n - pos); n -= pos }
    }
    private fun u(i: Int) = b[i].toInt() and 255
}

/** A memory channel as the radio sends it: index, scan list (0 none, 1-24, 25 every list), receive frequency (10 Hz), name. */
class Channel(val index: Int, val list: Int, val freq: Long, val name: String)

fun decodeChannel(p: ByteArray): Channel? {
    if (p.size < 19) return null
    fun u(i: Int) = p[i].toInt() and 255
    val f = u(4).toLong() or (u(5).toLong() shl 8) or (u(6).toLong() shl 16) or (u(7).toLong() shl 24)
    val sb = StringBuilder()
    for (i in 8 until 19) { if (u(i) == 0) break; sb.append(u(i).toChar()) }
    return Channel(u(0) or (u(1) shl 8), u(2), f, sb.toString().trim())
}

/** list number (1-24) and its 4-letter name */
fun decodeListName(p: ByteArray): Pair<Int, String>? {
    if (p.size < 5) return null
    val sb = StringBuilder()
    for (i in 1..4) { val c = p[i].toInt() and 255; if (c == 0) break; sb.append(c.toChar()) }
    return (p[0].toInt() and 255) to sb.toString().trim()
}

/** The radio's own viewer protocol (K5Viewer / UV-Remote), used by the RF log. KScope must not be running on the radio. */
object Viewer {
    const val F_LOG = 0x01
    const val F_HISTORY = 0x02
    const val F_RESTART = 0x80
    /** plain keep-alive: the viewer is here */
    val KEEPALIVE = byteArrayOf(0x55, 0xAA.toByte(), 0, 0)
    /** keep-alive with features: 55 AA 05 <flags>; the radio then streams the log, and its history page by page */
    fun keepAlive(flags: Int) = byteArrayOf(0x55, 0xAA.toByte(), 5, flags.toByte())
}

/** From the radio: AA 55 type lenHi lenLo payload 0A. 1 screen, 2 screen diff, 5 live RF log, 6 RF log history. Screen frames come with an empty payload. */
class ViewerParser(private val onLog: (Int, ByteArray) -> Unit) {
    private var buf = ByteArray(0)
    fun feed(data: ByteArray) {
        buf += data
        var p = 0
        while (buf.size - p >= 5) {
            if (buf[p] != 0xAA.toByte() || buf[p + 1] != 0x55.toByte()) { p++; continue }
            val type = buf[p + 2].toInt()
            val len = ((buf[p + 3].toInt() and 0xFF) shl 8) or (buf[p + 4].toInt() and 0xFF)
            val valid = (type == 1 && len == 1024) ||
                (type == 2 && len <= 1152 && len % 9 == 0) ||
                (type == 5 && (len == 4 || len == 4 + 65 * RxLog.ROW)) ||
                (type == 6 && len == 64 * RxLog.ROW)
            if (!valid) { p += 2; continue }
            if (buf.size - p < 5 + len) break
            onLog(type, if (type == 5 || type == 6) buf.copyOfRange(p + 5, p + 5 + len) else ByteArray(0))
            p += 5 + len
        }
        buf = buf.copyOfRange(p, buf.size)
    }
}
