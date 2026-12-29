package jp.kscope.mobile

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** RF Log の1行(25バイト, リトルエンディアン)。周波数は10Hz単位。 */
data class RxEntry(
    val seq: Long, val freq10Hz: Long, val durSec: Int, val channel: Int,
    val flags: Int, val meter: Int, val batt: Int, val name: String,
    val loggedAt: Long // 0 = 時刻不明(本体にRTCが無いため履歴は不明)
) {
    val isTx get() = flags and 1 != 0
    val isMonitor get() = flags and 4 != 0
    val isSession get() = flags and 8 != 0
    val bank get() = flags shr 5
    val mhz get() = freq10Hz / 100000.0
    val typeLabel get() = if (isSession) "起動" else if (isTx) "TX" else "RX"
    val meterText get() = if (meter == 0xFF) "" else meter.toString()

    private fun fmt(p: String) = if (loggedAt == 0L) "" else SimpleDateFormat(p, Locale.JAPAN).format(Date(loggedAt))

    fun label(): String {
        if (isSession) return "#$seq 電源ON"
        val t = fmt("MM/dd HH:mm:ss").ifEmpty { "--/-- --:--:--" }
        return "#$seq $t  $typeLabel %.5f MHz  %d秒  %s".format(mhz, durSec, name)
    }

    fun csv() = listOf(
        fmt("yyyy-MM-dd HH:mm:ss"), seq, typeLabel, "%.5f".format(mhz), durSec, channel, name,
        bank, meterText, batt, if (isMonitor) 1 else 0
    ).joinToString(",")

    fun store() = listOf(seq, freq10Hz, durSec, channel, flags, meter, batt, name, loggedAt).joinToString("|")
}

class RxLog(private val file: File) {
    companion object {
        const val ROW = 25
        const val CSV_HEADER = "logged_at,seq,type,freq_mhz,duration_s,channel,name,bank,meter,batt_raw,monitor"

        fun decode(b: ByteArray, o: Int, stamp: Long): RxEntry? {
            fun u8(i: Int) = b[o + i].toInt() and 0xFF
            fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
            fun u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
            val freq = u32(0)
            val seq = u32(4)
            if (freq == 0L && seq == 0L) return null // ゼロ埋め行
            val name = String(b, o + 15, 10, Charsets.ISO_8859_1).trimEnd('\u0000', ' ')
                .filter { it >= ' ' && it != ',' && it != '|' }
            return RxEntry(seq, freq, u16(8), u16(10), u8(12), u8(13), u8(14), name, stamp)
        }
    }

    private val map = LinkedHashMap<String, RxEntry>()
    @Volatile var live: RxEntry? = null; private set
    @Volatile var disabled = false; private set
    private var synced = false

    init {
        runCatching {
            file.forEachLine { l ->
                val f = l.split('|')
                if (f.size == 9) {
                    val e = RxEntry(f[0].toLong(), f[1].toLong(), f[2].toInt(), f[3].toInt(),
                        f[4].toInt(), f[5].toInt(), f[6].toInt(), f[7], f[8].toLong())
                    map[key(e)] = e
                }
            }
        }
    }

    private fun key(e: RxEntry) = "${e.seq}/${e.flags and 9}/${e.freq10Hz}"

    @Synchronized fun reset() { synced = false; live = null }

    /** type 5: 4byte状態 + ライブ行 + 64行 */
    @Synchronized fun onLive(p: ByteArray) {
        val st = p[1].toInt()
        disabled = st and 8 != 0
        if (disabled || p.size < 4 + 65 * ROW) { live = null; return }
        live = if (st and 1 != 0) decode(p, 4, 0) else null
        // 接続直後の最初のパケットは過去分なので時刻なし。以降に増えた行だけ現在時刻を付ける
        val stamp = if (synced) System.currentTimeMillis() else 0L
        var changed = false
        for (i in 1..64) decode(p, 4 + i * ROW, stamp)?.let { changed = add(it) || changed }
        synced = true
        if (changed) save()
    }

    /** type 6: 履歴64行 */
    @Synchronized fun onHistory(p: ByteArray) {
        var changed = false
        for (i in 0 until 64) decode(p, i * ROW, 0)?.let { changed = add(it) || changed }
        if (changed) save()
    }

    private fun add(e: RxEntry): Boolean {
        val k = key(e)
        val old = map[k]
        if (old == null) { map[k] = e; return true }
        if (e.durSec > old.durSec) { map[k] = e.copy(loggedAt = old.loggedAt); return true }
        return false
    }

    private fun save() { runCatching { file.writeText(map.values.joinToString("") { it.store() + "\n" }) } }

    @Synchronized fun count() = map.size
    @Synchronized fun newestFirst(): List<RxEntry> = map.values.sortedByDescending { it.seq }
    @Synchronized fun clear() { map.clear(); runCatching { file.delete() } }
    @Synchronized fun toCsv() =
        CSV_HEADER + "\n" + map.values.sortedBy { it.seq }.joinToString("") { it.csv() + "\n" }
}
