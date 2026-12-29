package jp.kscope.mobile

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records what is heard into WAV files: a file starts when the sound opens (0.15 s of it, so a blip is not a file; that much
 * before is kept) and ends after 2 s of quiet. Android 10+: Music/KScope through MediaStore (no permission); before: the app's own Music folder.
 */
class WavRecorder(private val ctx: Context, private val rate: Int = 19200) {
    @Volatile var enabled = false
    @Volatile var label = ""        // e.g. "144.1200MHz", for the file's name
    @Volatile var recording = false
    @Volatile var lastName = ""
    private var ch: FileChannel? = null
    private var pfd: ParcelFileDescriptor? = null
    private var raf: RandomAccessFile? = null
    private var uri: Uri? = null
    private var bytes = 0L
    private var openRun = 0
    private var quietRun = 0
    private val pre = ArrayDeque<ShortArray>()
    private var preN = 0

    /** pcm: the sound as it is heard (zeros while closed); open: whether the squelch lets it through. */
    @Synchronized fun feed(pcm: ShortArray, open: Boolean) {
        if (!enabled) { if (ch != null) close(); return }
        val n = pcm.size
        if (open) { quietRun = 0; openRun += n } else { openRun = 0; quietRun += n }
        if (ch == null) {
            pre.addLast(pcm); preN += n
            while (pre.size > 1 && preN - pre.first().size >= rate * 15 / 100) preN -= pre.removeFirst().size
            if (openRun >= rate * 15 / 100) begin()
        } else {
            write(pcm)
            if (quietRun >= rate * 2 || bytes > 100L * 1024 * 1024) close()   // 2 s of quiet, or ~90 minutes: next file
        }
    }

    private fun begin() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "KScope_${stamp}_${label.ifEmpty { "rx" }}.wav"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/KScope")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val u = ctx.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v) ?: return
                val p = ctx.contentResolver.openFileDescriptor(u, "rw") ?: return
                uri = u; pfd = p; ch = FileOutputStream(p.fileDescriptor).channel
            } else {
                val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: return
                dir.mkdirs()
                val r = RandomAccessFile(File(dir, name), "rw")
                raf = r; ch = r.channel
            }
            ch?.write(ByteBuffer.wrap(header(0)))   // placeholder, written again at the end
            bytes = 0
            lastName = name; recording = true
            for (c in pre) write(c)
            pre.clear(); preN = 0
        } catch (e: Exception) { closeQuiet() }
    }

    private fun write(pcm: ShortArray) {
        val b = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) b.putShort(s)
        b.flip()
        try { ch?.write(b); bytes += pcm.size * 2L } catch (e: Exception) { closeQuiet() }
    }

    private fun header(dataBytes: Long): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((36 + dataBytes).toInt()); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(1)
        b.putInt(rate); b.putInt(rate * 2); b.putShort(2); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(dataBytes.toInt())
        return b.array()
    }

    @Synchronized fun close() {
        val c = ch
        if (c != null) {
            try { c.position(0); c.write(ByteBuffer.wrap(header(bytes))) } catch (_: Exception) {}
        }
        closeQuiet()
        uri?.let { u ->
            try {
                ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            } catch (_: Exception) {}
        }
        uri = null; openRun = 0; quietRun = 0
    }

    private fun closeQuiet() {
        try { ch?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        try { raf?.close() } catch (_: Exception) {}
        ch = null; pfd = null; raf = null; recording = false
    }
}
