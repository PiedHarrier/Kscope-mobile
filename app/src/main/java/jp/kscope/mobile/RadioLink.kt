package jp.kscope.mobile

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.Executors

/** USB-C OTG serial link to the radio running KScope-PC.app. Callbacks arrive on the main thread. */
class RadioLink(
    private val ctx: Context,
    private val onFrame: (Int, ByteArray) -> Unit,
    private val onStatus: (String) -> Unit,
    onAudio: ((Int, ShortArray, Boolean, Int, Int) -> Unit)? = null, // called on the USB thread
    onLog: ((Int, ByteArray) -> Unit)? = null                         // the RF log's frames (viewer mode), on the USB thread
) {
    /** true: the radio talks its viewer protocol (RF log); no KScope frames are sent, and the bytes go to the log parser */
    @Volatile var viewerMode = false
    val isOpen: Boolean get() = port != null
    @Volatile var rxBytes = 0L   // everything that came in since the last open
    private val viewerParser = ViewerParser { t, p -> onLog?.invoke(t, p) }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val parser = Parser({ t, p -> main.post { onFrame(t, p) } }, onAudio)
    private var port: UsbSerialPort? = null
    private var mgr: SerialInputOutputManager? = null
    @Volatile private var lastAlive = 0L
    @Volatile private var running = false
    private val ACTION = "jp.kscope.mobile.USB_PERMISSION"

    fun connect() {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(um).firstOrNull()
        if (driver == null) { onStatus("USB機器が見つかりません（OTGケーブルを確認）"); return }
        if (um.hasPermission(driver.device)) { open(um, driver.device); return }
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                ctx.unregisterReceiver(this)
                if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) open(um, driver.device)
                else onStatus("USB権限が許可されませんでした")
            }
        }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ACTION).setPackage(ctx.packageName), flags)
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, IntentFilter(ACTION), Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(rx, IntentFilter(ACTION))
        um.requestPermission(driver.device, pi)
    }

    private fun open(um: UsbManager, dev: UsbDevice) {
        val driver = UsbSerialProber.getDefaultProber().probeDevice(dev) ?: return onStatus("非対応のUSB機器です")
        val conn = um.openDevice(dev) ?: return onStatus("USBを開けません")
        try {
            val p = driver.ports[0]
            p.open(conn)
            p.setParameters(38400, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            p.dtr = true; p.rts = true // not confirmed to be needed; harmless on CDC
            port = p
            mgr = SerialInputOutputManager(p, object : SerialInputOutputManager.Listener {
                override fun onNewData(data: ByteArray) {
                    rxBytes += data.size
                    if (viewerMode) { viewerParser.feed(data); return }
                    parser.push(data)
                    val now = System.currentTimeMillis()
                    if (now - lastAlive >= 1500) { lastAlive = now; write(Proto.alive()) } // answer the radio's frames
                }
                override fun onRunError(e: Exception) { main.post { onStatus("切断: ${e.message}") }; close() }
            }).also { it.start() }
            running = true
            rxBytes = 0
            if (!viewerMode) write(Proto.hello())
            Thread {
                while (running) { Thread.sleep(2000); if (running && !viewerMode) write(Proto.hello()) } // the page's 2 s HELLO
            }.start()
            main.post { onStatus("接続しました（本体でKScope-PCを起動しておく）") }
        } catch (e: Exception) { onStatus("接続失敗: ${e.message}") }
    }

    fun write(b: ByteArray) {
        val p = port ?: return
        io.execute { try { p.write(b, 1000) } catch (_: Exception) {} }
    }

    fun close() {
        running = false
        try { mgr?.stop() } catch (_: Exception) {}
        try { port?.close() } catch (_: Exception) {}
        mgr = null; port = null
    }
}
