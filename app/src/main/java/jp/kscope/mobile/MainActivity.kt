package jp.kscope.mobile

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.graphics.Bitmap
import android.widget.ImageView
import kotlin.math.abs
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*

class MainActivity : Activity() {
    private lateinit var link: RadioLink
    private lateinit var view: SpectrumView
    private lateinit var from: EditText
    private lateinit var to: EditText
    private val steps = intArrayOf(250, 500, 625, 1000, 1250, 2500, 5000, 10000) // 10 Hz units: 2.5k .. 100k
    private var swept = false
    private lateinit var autoSw: Switch
    private lateinit var seek: SeekBar
    private lateinit var thrLabel: TextView
    private lateinit var holdSpin: Spinner
    private val holds = intArrayOf(10, 30, 50, 255) // 0.1 s units; 255 = wait for 再開
    private val player = AudioPlayer()
    @Volatile private var sstvDecoder: xdsopl.robot36.Robot36StreamDecoder? = null
    private var sstvImage: ImageView? = null
    private var sstvStatus: TextView? = null
    private var sstvDialog: android.app.AlertDialog? = null
    private var issTracker: IssTracker? = null
    private var issAutoEnabled = false
    private var issWasVisible = false
    private var lastSstvPaint = 0L
    private var lastIssTuneHz = 0.0
    // SSTV/ISS base frequency; editable while the ISS tracker is active.
    private var sstvBaseFrequencyHz = 437_550_000L
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            issTracker?.updateLocation(location)
            if (issAutoEnabled && issTracker == null) startIssTracking()
        }
        @Deprecated("Deprecated by Android") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }
    private lateinit var phoneSw: Switch
    private lateinit var volLabel: TextView
    private lateinit var recSw: Switch
    private lateinit var panel: LinearLayout
    private var trackMargin: Float? = null   // while set, the threshold follows the noise floor + this many dB
    private var lastTrack = 0L
    private val LOFF = 25                  // dB: what listening reads more than a Fast sweep (the page's measured value for a UV-K1)
    private val channels = mutableListOf<Channel>()        // the radio's memory channels (CHANNELS)
    private val listNames = HashMap<Int, String>()          // scan list number -> its 4-letter name
    private var pendingChannels = false
    private var chMode = false                              // a channel scan, not a range
    private var chScan: List<Channel> = emptyList()         // the scan's channels, in the radio's order
    private lateinit var rxLog: RxLog
    private lateinit var logPanel: LinearLayout
    private lateinit var logStatus: TextView
    private lateinit var logAdapter: ArrayAdapter<String>
    private var inLog = false
    private var logRestart = true
    @Volatile private var logSaw = false
    private var logUseFeatures = true
    private var logConnectedAt = 0L
    private var logShown = ""
    private var logReopened = false
    private var listenFreq = 0L           // the frequency of the listening (from STATE), to listen again after a mode change
    private lateinit var volSeek: SeekBar
    private lateinit var trackSw: Switch
    private var restoring = false           // the saved settings are being put back: the switches' listeners do nothing
    private var fmOn = false                // the FM chip plays a station (from STATE)
    private var curRangeFm = false          // the sweep is inside 76-108 MHz: broadcast FM, heard on the FM chip, not by the main receiver
    private var rxTouched = false           // the receiver is left to KScope until the user picks something other than the defaults
    private lateinit var modeSpin: Spinner
    private lateinit var filtSpin: Spinner
    private lateinit var gainSpin: Spinner
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var lastAudio = 0L
    private var lastAsk = 0L
    private var lastHit = 0L        // the last time the level was over the threshold
    private var curMode = 0
    private var tapListening = false // listening because of a tap: the sound is always open
    private val presets = listOf(
        Triple("FM放送 76–95", 76.0, 95.0),
        Triple("航空 118–137", 118.0, 137.0),
        Triple("144MHz帯", 144.0, 146.0),
        Triple("430MHz帯", 430.0, 440.0)
    )
    /** Spinner text small enough that the selected value is readable, not cut to "モ..". */
    private fun smallAdapter(items: List<String>): ArrayAdapter<String> {
        val a = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(pos: Int, cv: View?, parent: ViewGroup): View =
                (super.getView(pos, cv, parent) as TextView).apply {
                    textSize = 12f; setTextColor(Color.WHITE); maxLines = 1; setPadding(dp(4), 0, dp(2), 0)
                }
            override fun getDropDownView(pos: Int, cv: View?, parent: ViewGroup): View =
                (super.getDropDownView(pos, cv, parent) as TextView).apply { textSize = 14f }
        }
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return a
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun status(s: String) { view.info = s; view.invalidate() }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        player.rec = WavRecorder(applicationContext)
        rxLog = RxLog(java.io.File(filesDir, "rxlog.dat"))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun edit(v: String) = EditText(this).apply {
            setText(v); inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Color.WHITE); textSize = 14f; setSingleLine(); setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(dp(64), WRAP_CONTENT)
        }
        fun btn(t: String, a: () -> Unit) = Button(this).apply {
            text = t; textSize = 12f; isAllCaps = false; minWidth = 0; minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0); setOnClickListener { a() }
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(40))
        }
        fun label(t: String) = TextView(this).apply { text = t; setTextColor(Color.WHITE); setPadding(dp(2), 0, dp(2), 0) }
        from = edit("430.0"); to = edit("440.0")
        view = SpectrumView(this)

        val spinner = Spinner(this).apply {
            adapter = smallAdapter(listOf("範囲") + presets.map { it.first } + listOf("メモリーch", "受信ログ"))
            layoutParams = LinearLayout.LayoutParams(dp(150), dp(40))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pos == 0) return
                    if (pos == presets.size + 1) { loadChannels(); a?.setSelection(0); return }
                    if (pos == presets.size + 2) { enterLog(); a?.setSelection(0); return }
                    val (_, lo, hi) = presets[pos - 1]
                    from.setText(lo.toString()); to.setText(hi.toString()); start()
                }
                override fun onNothingSelected(a: AdapterView<*>?) {}
            }
        }
        bar.addView(btn("接続") { link.connect() })
        bar.addView(btn("SSTV / ISS") { showSstvDialog() })
        bar.addView(spinner)
        bar.addView(from); bar.addView(label("–")); bar.addView(to); bar.addView(label("MHz"))
        bar.addView(btn("Start") { start() })
        bar.addView(btn("再開") { link.write(Proto.fm(0)); link.write(Proto.resume()); view.marker10Hz = 0; tapListening = false; if (swept) applyRule() })
        bar.addView(btn("設定") { panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        bar.addView(btn("Stop") { link.write(Proto.stop()); swept = false; tapListening = false; player.gateOpen = false })

        view.onTap = { f -> // listen there (the radio's receiver; the protocol has no "set VFO")
          if (f in 7600000L..10799999L) {   // broadcast FM: the radio's FM chip (wide FM), the main receiver is too narrow and cracks
            if (curMode == 3) link.write(Proto.resume())
            view.marker10Hz = f; tapListening = true; player.gateOpen = true
            link.write(Proto.fm(Math.round(f / 10000.0).toInt()))
            if (phoneSw.isChecked) {
                ui.postDelayed({ if (phoneSw.isChecked) soundApply() }, 300)
                ui.postDelayed({ if (phoneSw.isChecked && SystemClock.elapsedRealtime() - lastAudio > 500) soundApply() }, 1000)
            }
          } else {
            view.marker10Hz = f; tapListening = true; player.gateOpen = true
            applyRx(); link.write(Proto.squelch(if (phoneSw.isChecked) 2 else 1)); link.write(Proto.listen(f, f in 10800000L..13700000L)) // AM in the airband
            if (phoneSw.isChecked) {
                // a new frequency stops the stream for a moment: ask for the sound again, as a restart does
                ui.postDelayed({ if (phoneSw.isChecked) soundApply() }, 200)
                ui.postDelayed({ if (phoneSw.isChecked && SystemClock.elapsedRealtime() - lastAudio > 500) soundApply() }, 900)
            }
          }
        }
        val bar2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        autoSw = Switch(this).apply {
            text = "自動受信"; setTextColor(Color.WHITE); textSize = 12f; setPadding(dp(8), 0, dp(8), 0)
            setOnCheckedChangeListener { _, _ -> refreshThr(); applyRuleLive() }
        }
        seek = SeekBar(this).apply {
            max = 80; progress = 15 // -140 .. -60 dBm, default -125
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, v: Int, user: Boolean) { refreshThr() }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {
                    if (trackMargin != null) trackMargin = maxOf(3f, thr() - view.noise)
                    applyRuleLive()
                }
            })
        }
        thrLabel = label("-125 dBm").apply { minWidth = dp(76) }
        holdSpin = Spinner(this).apply {
            adapter = smallAdapter(listOf("1秒で戻る", "3秒で戻る", "5秒で戻る", "手動で戻る"))
            setSelection(1)
            layoutParams = LinearLayout.LayoutParams(dp(130), dp(40))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) { applyRuleLive() }
                override fun onNothingSelected(a: AdapterView<*>?) {}
            }
        }
        bar2.addView(autoSw); bar2.addView(seek); bar2.addView(thrLabel)
        bar2.addView(btn("N+10") {
            val t = Math.round(view.noise + 10f).coerceIn(-140, -60)
            seek.progress = t + 140; refreshThr(); applyRuleLive()
        })
        trackSw = Switch(this).apply {
            text = "追従"; setTextColor(Color.WHITE); textSize = 12f; setPadding(dp(8), 0, dp(8), 0)
            setOnCheckedChangeListener { _, on ->
                if (!restoring) trackMargin = if (on) maxOf(3f, thr() - view.noise) else null
            }
        }
        bar2.addView(trackSw)
        bar2.addView(holdSpin)
        val bar3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        phoneSw = Switch(this).apply {
            text = "スマホ音声"; setTextColor(Color.WHITE); textSize = 12f; setPadding(dp(8), 0, dp(8), 0)
            setOnCheckedChangeListener { _, on ->
                if (on) player.start() else { player.stop(); player.gateOpen = false }
                soundApply()
            }
        }
        volLabel = label("音量").apply { minWidth = dp(76) }
        volSeek = SeekBar(this).apply {
            max = 100; progress = 50   // x0 .. x2
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, v: Int, user: Boolean) { player.volume = v / 50f }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {}
            })
        }
        fun spin(items: List<String>, w: Int, sel: Int = 0) = Spinner(this).apply {
            adapter = smallAdapter(items)
            setSelection(sel)
            layoutParams = LinearLayout.LayoutParams(dp(w), dp(40))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pos != 0) rxTouched = true
                    applyRxLive()
                    if (::modeSpin.isInitialized && a === modeSpin) relisten()
                }
                override fun onNothingSelected(a: AdapterView<*>?) {}
            }
        }
        modeSpin = spin(listOf("受信:自動", "受信:FM", "受信:AM", "受信:USB"), 110)
        filtSpin = spin(listOf("帯域:本体", "帯域:25k", "帯域:12.5k", "帯域:6.25k", "帯域:AM", "帯域:広"), 120)
        gainSpin = spin(listOf("ゲイン:自動", "ゲイン:1(強)", "ゲイン:2", "ゲイン:3", "ゲイン:4(弱)"), 110)
        recSw = Switch(this).apply {
            text = "録音"; setTextColor(Color.WHITE); textSize = 12f; setPadding(dp(8), 0, dp(8), 0)
            setOnCheckedChangeListener { _, on ->
                player.rec?.enabled = on
                if (on) {
                    if (!phoneSw.isChecked) phoneSw.isChecked = true   // the recording comes from the phone sound
                    Toast.makeText(this@MainActivity, "音楽/KScope に保存します", Toast.LENGTH_SHORT).show()
                } else player.rec?.close()
            }
        }
        bar3.addView(phoneSw); bar3.addView(recSw); bar3.addView(volLabel); bar3.addView(volSeek)
        bar3.addView(modeSpin); bar3.addView(filtSpin); bar3.addView(gainSpin)
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)))
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE } // 設定: auto listen, sound, receiver
        panel.addView(bar2, LinearLayout.LayoutParams(MATCH_PARENT, dp(40)))
        panel.addView(bar3, LinearLayout.LayoutParams(MATCH_PARENT, dp(40)))
        root.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        logPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        logStatus = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(8), dp(4), dp(8), dp(4)) }
        logAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, ArrayList()) {
            override fun getView(pos: Int, cv: View?, parent: ViewGroup): View =
                (super.getView(pos, cv, parent) as TextView).apply {
                    textSize = 13f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.MONOSPACE
                    setPadding(dp(8), dp(2), dp(8), dp(2)); minHeight = 0; minimumHeight = 0
                }
        }
        val logList = ListView(this).apply { adapter = logAdapter; setBackgroundColor(Color.rgb(8, 10, 14)) }
        val logBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        logBar.addView(btn("スペクトラムへ戻る") { exitLog() })
        logBar.addView(btn("再接続") { logReopened = true; ui.removeCallbacks(logKeepAlive); reopenLog() })
        logBar.addView(btn("CSV保存") { saveCsv() })
        logBar.addView(btn("消去") {
            android.app.AlertDialog.Builder(this).setTitle("アプリ内のログを消去").setMessage("本体のログは消えません。")
                .setPositiveButton("消去") { _, _ -> rxLog.clear(); refreshLog(true) }.setNegativeButton("やめる", null).show()
        })
        logPanel.addView(logBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(44)))
        logPanel.addView(logStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        logPanel.addView(logList, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(logPanel, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        link = RadioLink(this, ::onFrame, { status(it) },
            onAudio = { _, smp, start, index, fill ->
                lastAudio = SystemClock.elapsedRealtime(); player.push(smp, start, index, fill)
                val decoder = sstvDecoder
                if (decoder != null) {
                    val changed = try { decoder.push(smp) } catch (_: Exception) { false }
                    val now = SystemClock.elapsedRealtime()
                    if (changed && now - lastSstvPaint > 250) {
                        lastSstvPaint = now
                        val pixels = decoder.snapshot()
                        ui.post {
                            val image = sstvImage
                            if (image != null && pixels.size == 320 * 240) {
                                image.setImageBitmap(Bitmap.createBitmap(pixels, 320, 240, Bitmap.Config.ARGB_8888))
                                sstvStatus?.text = "Robot36 復号中  ${decoder.getLine()}/240 行"
                            }
                        }
                    }
                }
            },
            onLog = { type, payload ->
                logSaw = true   // any frame: the radio talks
                if (type == 5) rxLog.onLive(payload) else if (type == 6) rxLog.onHistory(payload)
                ui.post { refreshLog(false) }
            })
        // the radio's stream can be lost (the receiver moved, the app restarted): ask again, at most every 3 s
        ui.post(object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                if (phoneSw.isChecked && (curMode == 3 || fmOn) && now - lastAudio > 1000 && now - lastAsk > 1500) soundApply()
                trackMargin?.let { mg ->
                    if (swept && curMode == 1 && now - lastTrack > 3000) {
                        lastTrack = now
                        val t = Math.round(view.noise + mg).coerceIn(-140, -60)
                        if (Math.abs(t - thr()) >= 2) { seek.progress = t + 140; refreshThr(); applyRule() }
                    }
                }
                ui.postDelayed(this, 500)
            }
        })
        restoreSettings()
    }

    private fun showSstvDialog() {
        if (sstvDialog?.isShowing == true) return
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        val status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; text = "Robot36待機中" }
        sstvStatus = status
        val image = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        sstvImage = image
        val freqRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val freqInput = EditText(this).apply {
            setText("%.3f".format(java.util.Locale.US, sstvBaseFrequencyHz / 1_000_000.0))
            setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); textSize = 16f
            hint = "周波数 MHz"; setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSelectAllOnFocus(true)
        }
        freqRow.addView(freqInput, LinearLayout.LayoutParams(0, dp(48), 1f))
        freqRow.addView(Button(this).apply {
            text = "145.800"
            setOnClickListener { freqInput.setText("145.800"); applySstvFrequency(freqInput) }
        })
        freqRow.addView(Button(this).apply {
            text = "437.550"
            setOnClickListener { freqInput.setText("437.550"); applySstvFrequency(freqInput) }
        })
        val setFreq = Button(this).apply { text = "設定"; setOnClickListener { applySstvFrequency(freqInput) } }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val auto = Switch(this).apply { text = "ISS自動追尾"; setTextColor(Color.WHITE); textSize = 14f }
        row.addView(auto)
        val start = Button(this).apply {
            text = "受信開始"
            setOnClickListener {
                startSstvReception()
                status.text = "%.3f MHz / Robot36受信中".format(java.util.Locale.US, sstvBaseFrequencyHz / 1_000_000.0)
            }
        }
        val stop = Button(this).apply { text = "停止"; setOnClickListener { stopSstvReception(); status.text = "受信停止" } }
        row.addView(start); row.addView(stop)
        box.addView(status)
        box.addView(freqRow)
        box.addView(setFreq)
        box.addView(row)
        box.addView(image, LinearLayout.LayoutParams(MATCH_PARENT, dp(260)))
        val hint = TextView(this).apply {
            setTextColor(Color.LTGRAY); textSize = 11f
            text = "ISS自動追尾はGPS位置とCelesTrak軌道データを使用します。仰角8°以上で受信し、ドップラー補正します。アンテナ方向は手動です。"
        }
        box.addView(hint)
        auto.setOnCheckedChangeListener { _, checked ->
            if (checked) startIssTracking() else {
                issAutoEnabled = false; issWasVisible = false; issTracker?.stop(); issTracker = null
                try { (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(locationListener) } catch (_: Exception) {}
                stopSstvReception()
            }
        }
        sstvDialog = android.app.AlertDialog.Builder(this).setTitle("SSTV Robot36 / ISS").setView(box)
            .setNegativeButton("閉じる") { _, _ -> if (!auto.isChecked) stopSstvReception() }.create()
        sstvDialog?.show()
    }

    private fun applySstvFrequency(input: EditText) {
        val mhz = input.text.toString().trim().toDoubleOrNull()
        if (mhz == null || mhz < 18.0 || mhz > 620.0) {
            input.error = "18～620 MHzで入力してください"
            return
        }
        val newHz = (mhz * 1_000_000.0).toLong()
        sstvBaseFrequencyHz = newHz
        issTracker?.baseFrequencyHz = newHz.toDouble()
        lastIssTuneHz = 0.0
        val active = sstvDecoder != null
        if (active && (!issAutoEnabled || issWasVisible) && ::link.isInitialized && link.isOpen) {
            link.write(Proto.listen(newHz / 10L, false))
            link.write(Proto.audio(1, false, false, true))
        }
        sstvStatus?.text = "基準周波数 %.3f MHz".format(java.util.Locale.US, newHz / 1_000_000.0) +
            if (issAutoEnabled) "（ISS追尾に反映）" else "（手動受信）"
        Toast.makeText(this, "SSTV基準周波数を %.3f MHz に設定".format(java.util.Locale.US, newHz / 1_000_000.0), Toast.LENGTH_SHORT).show()
    }

    private fun startSstvReception() {
        if (!::link.isInitialized || !link.isOpen) {
            Toast.makeText(this, "先にKScopeを無線機へ接続してください", Toast.LENGTH_LONG).show(); return
        }
        sstvDecoder = xdsopl.robot36.Robot36StreamDecoder(19200)
        lastSstvPaint = 0L
        link.write(Proto.stop())
        link.write(Proto.rx(1, 5, 0)) // FM / wide filter / automatic gain
        link.write(Proto.squelch(2)) // keep the audio stream open even during quiet SSTV sync
        link.write(Proto.listen(sstvBaseFrequencyHz / 10L, false))
        link.write(Proto.audio(1, false, false, true)) // 19.2 kHz mono
        if (phoneSw.isChecked) player.start()
    }

    private fun stopSstvReception() {
        sstvDecoder = null
        if (::link.isInitialized && link.isOpen) {
            link.write(Proto.audio(1, false, false, false))
            link.write(Proto.squelch(1))
            link.write(Proto.resume())
        }
        if (!phoneSw.isChecked) player.stop()
    }

    private fun startIssTracking() {
        issAutoEnabled = true
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 741)
            sstvStatus?.text = "位置情報の許可が必要です"
            return
        }
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val loc = try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (_: SecurityException) { null }
        if (loc == null) {
            sstvStatus?.text = "GPS位置を取得できません。屋外で位置情報を有効にしてください"
            try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3000L, 10f, locationListener) } catch (_: Exception) {}
            return
        }
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3000L, 10f, locationListener) } catch (_: Exception) {}
        issTracker?.stop()
        issTracker = IssTracker { elevation, azimuth, range, hz, visible, message ->
            if (!issAutoEnabled) return@IssTracker
            sstvStatus?.text = String.format(java.util.Locale.US,
                "%s  仰角 %.1f° / 方位 %.1f° / 距離 %.0f km / %.3f MHz", message, elevation, azimuth, range, hz / 1e6)
            if (visible) {
                if (!issWasVisible) startSstvReception()
                issWasVisible = true
                if (abs(hz - lastIssTuneHz) > 80.0 && ::link.isInitialized && link.isOpen) {
                    lastIssTuneHz = hz
                    link.write(Proto.listen(Math.round(hz / 10.0), false))
                    link.write(Proto.audio(1, false, false, true))
                }
            } else if (issWasVisible) {
                issWasVisible = false
                stopSstvReception()
                sstvStatus?.text = "ISS通過終了。次の通過を待機中"
            }
        }
        issTracker?.baseFrequencyHz = sstvBaseFrequencyHz.toDouble()
        issTracker?.start(loc)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 741 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startIssTracking()
        else if (requestCode == 741) sstvStatus?.text = "位置情報が許可されませんでした"
    }

    private fun thr() = seek.progress - 140

    private fun refreshThr() {
        thrLabel.text = "${thr()} dBm"
        view.thresholdDb = if (autoSw.isChecked) thr().toFloat() else null
        view.invalidate()
    }

    /** Auto on: stop and listen above the threshold, carry on after the hold. Off: never stop on its own. */
    private fun applyRule() {
        if (autoSw.isChecked && !curRangeFm) {
            link.write(Proto.rule(thr(), 0, holds[holdSpin.selectedItemPosition], LOFF))
            link.write(Proto.squelch(if (phoneSw.isChecked) 2 else 0))   // 0: the radio's speaker opens on a signal over the threshold
        } else {
            link.write(Proto.rule(-100, 2, 10, LOFF))
            link.write(Proto.squelch(if (phoneSw.isChecked) 2 else 1))   // radio speaker only: open, or a tap stays silent
        }
    }

    /** The sound to the phone: the radio streams (19.2 kHz) and keeps its own speaker shut; this app does the squelch. */
    private fun soundApply() {
        lastAsk = SystemClock.elapsedRealtime()
        link.write(Proto.squelch(if (phoneSw.isChecked) 2 else if (autoSw.isChecked) 0 else 1)) // phone off: the radio's speaker again
        link.write(Proto.audio(1, false, false, phoneSw.isChecked))
    }

    /** The receiver while listening: mode, filter, gain (the radio puts them back at exit). */
    private fun applyRx() {
        if (!rxTouched) return   // untouched: send nothing, KScope's own receiver setup stays
        link.write(Proto.rx(modeSpin.selectedItemPosition, filtSpin.selectedItemPosition, gainSpin.selectedItemPosition))
    }
    /** The radio takes the mode (FM/AM/USB) only when a listening begins: after a change, listen again on the same frequency. */
    private fun relisten() {
        if (curMode != 3 || !tapListening || listenFreq == 0L) return   // a stop of the auto listen takes the new mode by itself the next time
        val f = listenFreq
        ui.postDelayed({
            link.write(Proto.listen(f, f in 10800000L..13700000L))
            if (phoneSw.isChecked) ui.postDelayed({ soundApply() }, 250)
        }, 80)
    }

    private fun applyRxLive() { if (::link.isInitialized && swept) applyRx() }

    private fun applyRuleLive() { if (swept) applyRule() }

    /** The radio's own RF log (the viewer protocol): KScope must be left on the radio (EXIT) first. */
    private val logKeepAlive = object : Runnable {
        override fun run() {
            if (!inLog) return
            if (!logSaw && !logReopened && System.currentTimeMillis() - logConnectedAt > 4000) { reopenLog(); return } // nothing at all: open the USB again, once
            if (logUseFeatures && !logSaw && System.currentTimeMillis() - logConnectedAt > 8000) logUseFeatures = false // a firmware without RF log: the plain keep-alive
            if (logUseFeatures) {
                link.write(Viewer.keepAlive(Viewer.F_LOG or Viewer.F_HISTORY or (if (logRestart) Viewer.F_RESTART else 0)))
                logRestart = false
            } else link.write(Viewer.KEEPALIVE)
            refreshLog(false)   // also shows 'no answer' after a few seconds
            ui.postDelayed(this, 300)
        }
    }

    private fun enterLog() {
        link.write(Proto.stop()); swept = false; tapListening = false; player.gateOpen = false
        inLog = true; logRestart = true; logSaw = false; logReopened = false; logUseFeatures = true; logConnectedAt = System.currentTimeMillis()
        rxLog.reset()
        link.viewerMode = true
        if (!link.isOpen) link.connect()   // the log needs the USB open: do it here, no need to press 接続 first
        view.visibility = View.GONE; logPanel.visibility = View.VISIBLE
        refreshLog(true)
        ui.post(logKeepAlive)
        Toast.makeText(this, "本体でKScopeをEXITで終了してください", Toast.LENGTH_LONG).show()
    }

    /** Close and open the USB again (the radio may have switched its USB when KScope was left), then keep-alive from the start. */
    private fun reopenLog() {
        logReopened = true
        link.close()
        link.connect()
        logRestart = true; logSaw = false; logUseFeatures = true; logConnectedAt = System.currentTimeMillis()
        ui.postDelayed(logKeepAlive, 600)
    }

    private fun exitLog() {
        inLog = false
        ui.removeCallbacks(logKeepAlive)
        link.viewerMode = false
        logPanel.visibility = View.GONE; view.visibility = View.VISIBLE
        status("本体でKScope(F→7)を起動し直して、Start")
    }

    private fun refreshLog(force: Boolean) {
        if (!inLog) return
        val t = StringBuilder()
        if (rxLog.disabled) t.append("本体のRF LOGが無効です(本体のメニューで有効に) ") else t.append("ログ ${rxLog.count()}件 ")
        if (!logSaw && System.currentTimeMillis() - logConnectedAt > 4000)
            t.append("— 応答なし(受信 ${link.rxBytes}バイト): 本体でKScopeをEXITしましたか? 「再接続」も試してください")
        else if (logSaw && rxLog.count() == 0 && !rxLog.disabled) t.append("(本体は応答中・ログ待ち) ")
        rxLog.live?.let { t.append(" ● %.5f MHz".format(it.mhz)) }
        val s = t.toString()
        if (!force && s == logShown) return
        logShown = s; logStatus.text = s
        logAdapter.clear(); logAdapter.addAll(rxLog.newestFirst().map { it.label() }); logAdapter.notifyDataSetChanged()
    }

    /** The log as a CSV: Download/KScope on Android 10+ (no permission), else the app's own folder. */
    private fun saveCsv() {
        if (rxLog.count() == 0) { Toast.makeText(this, "ログがありません", Toast.LENGTH_SHORT).show(); return }
        val name = "KScope_rflog_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".csv"
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val v = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/KScope")
                }
                val u = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                    ?: throw java.io.IOException("保存先を作れません")
                contentResolver.openOutputStream(u)?.use { it.write(rxLog.toCsv().toByteArray()) }
                Toast.makeText(this, "ダウンロード/KScope に保存しました", Toast.LENGTH_LONG).show()
            } else {
                val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: throw java.io.IOException("保存先がありません")
                dir.mkdirs()
                java.io.File(dir, name).writeText(rxLog.toCsv())
                Toast.makeText(this, "保存しました: ${dir.path}", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) { Toast.makeText(this, "保存失敗: ${e.message}", Toast.LENGTH_LONG).show() }
    }

    private fun prefs() = getSharedPreferences("kscope", MODE_PRIVATE)

    /** What is set is kept for the next start. Not kept: the recording (never starts by itself), the preset menu (picking one starts a sweep). */
    private fun saveSettings() {
        if (!::volSeek.isInitialized) return
        prefs().edit()
            .putString("from", from.text.toString()).putString("to", to.text.toString())
            .putBoolean("auto", autoSw.isChecked).putInt("thr", seek.progress).putInt("hold", holdSpin.selectedItemPosition)
            .putBoolean("track", trackMargin != null).putFloat("margin", trackMargin ?: 10f)
            .putBoolean("phone", phoneSw.isChecked).putInt("vol", volSeek.progress)
            .putInt("mode", modeSpin.selectedItemPosition).putInt("filt", filtSpin.selectedItemPosition).putInt("gain", gainSpin.selectedItemPosition)
            .putBoolean("panel", panel.visibility == View.VISIBLE)
            .apply()
    }

    private fun restoreSettings() {
        val p = prefs()
        if (!p.contains("from")) return          // the first start: the defaults stay
        restoring = true
        try {
            from.setText(p.getString("from", from.text.toString())); to.setText(p.getString("to", to.text.toString()))
            seek.progress = p.getInt("thr", seek.progress)
            holdSpin.setSelection(p.getInt("hold", 1).coerceIn(0, holds.size - 1))
            autoSw.isChecked = p.getBoolean("auto", false)
            refreshThr()
            modeSpin.setSelection(p.getInt("mode", 0)); filtSpin.setSelection(p.getInt("filt", 0)); gainSpin.setSelection(p.getInt("gain", 0))
            volSeek.progress = p.getInt("vol", 50)
            phoneSw.isChecked = p.getBoolean("phone", false)
            if (p.getBoolean("track", false)) { trackSw.isChecked = true; trackMargin = maxOf(3f, p.getFloat("margin", 10f)) }
            panel.visibility = if (p.getBoolean("panel", false)) View.VISIBLE else View.GONE
        } finally { restoring = false }
    }

    override fun onPause() { saveSettings(); super.onPause() }

    private fun inPath(f: Long) = f in 1800000L..130000000L && !(f in 63000000L until 84000000L)

    /** Ask the radio for its memory channels; the dialog comes when it has sent them all (END). */
    private fun loadChannels() {
        channels.clear(); listNames.clear(); pendingChannels = true
        link.write(Proto.channels())
        status("チャンネルを読み込み中…")
        ui.postDelayed({
            if (pendingChannels) {
                pendingChannels = false
                if (channels.isEmpty()) status("チャンネルを取得できません") else { status("読み込み完了 ${channels.size}件"); showChannelDialog() }
            }
        }, 5000)
    }

    private fun showChannelDialog() {
        val usable = channels.filter { inPath(it.freq) }
        if (usable.isEmpty()) { status("スキャンできるチャンネルがありません"); return }
        val labels = mutableListOf("全チャンネル (${usable.size})")
        val sel = mutableListOf(-1)
        for (l in 1..24) {
            val n = usable.count { it.list == l || it.list == 25 }
            if (n > 0) { labels.add("リスト$l ${listNames[l] ?: ""} ($n)"); sel.add(l) }
        }
        android.app.AlertDialog.Builder(this).setTitle("スキャンするチャンネル")
            .setItems(labels.toTypedArray()) { _, which -> startChannelScan(sel[which]) }.show()
    }

    /** The radio sweeps every picked channel in its own order: those on its VHF input (under 280 MHz) by number, then the UHF ones. */
    private fun startChannelScan(listSel: Int) {
        val ch = channels.filter { inPath(it.freq) && (listSel < 0 || it.list == listSel || it.list == 25) }
            .sortedWith(compareBy({ it.freq >= 28000000L }, { it.index }))
        if (ch.isEmpty()) { status("チャンネルがありません"); return }
        chMode = true; chScan = ch; swept = true; tapListening = false; curRangeFm = false
        view.setChannels(ch.map { it.name }.toTypedArray(), LongArray(ch.size) { ch[it].freq })
        view.marker10Hz = 0
        val n = ch.size
        val bits = ByteArray(128)
        for (c in ch) bits[c.index shr 3] = (bits[c.index shr 3].toInt() or (1 shl (c.index and 7))).toByte()
        val steps = mutableListOf<() -> Unit>()
        steps.add { link.write(Proto.pause()) }
        steps.add { applyRule() }
        steps.add { applyRx() }
        var o = 0
        while (o < n) { val off = o; steps.add { link.write(Proto.thr(off, ByteArray(minOf(64, n - off)))) }; o += 64 } // 0: the common threshold
        for (off in intArrayOf(0, 64)) steps.add { link.write(Proto.listSel(off, bits.copyOfRange(off, off + 64))) } // one frame at a time: the radio's ring is 256 bytes
        steps.add {
            link.write(Proto.listStart(0, n, true, if (listSel < 0) "ALL" else (listNames[listSel] ?: "L$listSel")))
            if (phoneSw.isChecked) soundApply()
            status("$n チャンネル")
        }
        runSteps(steps, 0)
    }

    private fun runSteps(steps: List<() -> Unit>, i: Int) {
        if (i >= steps.size) return
        steps[i]()
        ui.postDelayed({ runSteps(steps, i + 1) }, 60)
    }

    private fun start() {
        val a = from.text.toString().toDoubleOrNull(); val b = to.text.toString().toDoubleOrNull()
        if (a == null || b == null || b <= a) { status("範囲を確認"); return }
        val f0 = Math.round(a * 100000.0); val span = Math.round((b - a) * 100000.0)
        val step = steps.firstOrNull { span / it + 1 <= 1024 } ?: steps.last()
        val n = minOf(1024, (span / step + 1).toInt())
        chMode = false; chScan = emptyList()
        curRangeFm = f0 >= 7600000L && f0 + (n - 1).toLong() * step <= 10800000L
        if (curRangeFm && autoSw.isChecked) Toast.makeText(this, "放送FM帯では自動受信は使えません。聞きたい局をタップ(FMチップで受信)", Toast.LENGTH_LONG).show()
        link.write(Proto.fm(0))
        view.setRange(f0, step, n); view.marker10Hz = 0
        applyRule()                                    // before RANGE, as the page does
        applyRx()
        if (phoneSw.isChecked) soundApply()
        link.write(Proto.range(f0, step, n, 0))        // wait 0 = fast
        swept = true
        status("$n 点 / 刻み ${step / 100.0} kHz")
    }

    private fun onFrame(type: Int, p: ByteArray) {
        when (type) {
            Proto.POINTS -> if (swept) decodePoints(p)?.let { pt -> if (pt.list == chMode) view.onPoints(pt) }
            Proto.CHANNEL -> decodeChannel(p)?.let { c -> if (channels.none { it.index == c.index }) channels.add(c) }
            Proto.LISTNAME -> decodeListName(p)?.let { (l, nm) -> listNames[l] = nm }
            Proto.END -> if (pendingChannels) {
                pendingChannels = false
                status("読み込み完了 ${channels.size}件")
                showChannelDialog()
            }
            Proto.STATE -> decodeState(p)?.let { st ->
                curMode = st.mode
                fmOn = st.fm != 0
                if (st.mode == 3) {
                    listenFreq = st.freq10Hz
                    val now = SystemClock.elapsedRealtime()
                    val lv = st.levelDbm
                    if (lv == null || lv >= thr()) lastHit = now     // like the page: no level = open
                    player.gateOpen = tapListening || now - lastHit < 600
                } else player.gateOpen = fmOn   // the FM chip: always open
                if (st.mode == 3) {
                    player.rec?.label = "%.4fMHz".format(st.freq10Hz / 100000.0)
                    view.marker10Hz = st.freq10Hz   // the radio stopped here (auto listen or a tap)
                    val nm = chScan.firstOrNull { it.freq == st.freq10Hz }?.name.orEmpty()
                    status("受信中 %.5f MHz %s%s%s".format(st.freq10Hz / 100000.0, if (nm.isEmpty()) "" else "[$nm] ", st.levelDbm?.let { "$it dBm" } ?: "",
                        if (phoneSw.isChecked) "  音声[${player.stats()}]" + (if (player.rec?.recording == true) " ●REC" else "") else ""))
                } else if (st.mode == 1 || st.mode == 2) {
                    view.marker10Hz = 0
                    if (swept) status(if (st.mode == 2) "チャンネルスキャン中 ${chScan.size}件" else "スイープ中")
                }
                if (fmOn && st.mode != 3) {
                    view.marker10Hz = st.fm * 10000L
                    status("FM放送 %.1f MHz%s".format(st.fm / 10.0, if (phoneSw.isChecked) "  音声[${player.stats()}]" else ""))
                }
            }
        }
    }

    override fun onDestroy() {
        inLog = false
        issAutoEnabled = false
        issTracker?.stop(); issTracker = null
        try { (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(locationListener) } catch (_: Exception) {}
        sstvDecoder = null
        ui.removeCallbacksAndMessages(null); player.stop(); link.close(); super.onDestroy()
    }
}
