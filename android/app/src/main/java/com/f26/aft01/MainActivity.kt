package com.f26.aft01

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var bridge: AudioBridge
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private val devCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = notifyDevices()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = notifyDevices()
    }

    private fun notifyDevices() {
        if (::web.isInitialized) web.evaluateJavascript("window.aftDevChanged&&window.aftDevChanged()", null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        if (android.os.Build.VERSION.SDK_INT >= 26) web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        bridge = AudioBridge(this)
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                return try {
                    startActivityForResult(Intent.createChooser(intent, "Elegir archivo"), 2)
                    true
                } catch (e: Exception) {
                    fileCb = null
                    false
                }
            }
        }
        web.addJavascriptInterface(bridge, "AFTNative")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        getSystemService(AudioManager::class.java).registerAudioDeviceCallback(devCb, Handler(Looper.getMainLooper()))
    }

    override fun onResume() {
        super.onResume()
        notifyDevices()
    }

    fun setKeepOn(on: Boolean) {
        runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 2) {
            fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCb = null
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        web.evaluateJavascript("window.aftPermResult&&window.aftPermResult($ok)", null)
    }

    override fun onDestroy() {
        try { getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(devCb) } catch (e: Exception) { }
        bridge.playStop()
        bridge.pinkStop()
        bridge.stop()
        web.destroy()
        super.onDestroy()
    }
}

class AudioBridge(private val act: MainActivity) {
    private val lock = Any()
    private val out = ByteArrayOutputStream()
    @Volatile private var running = false
    private var rec: AudioRecord? = null
    private var thread: Thread? = null
    private var rate = 48000
    private var chans = 2

    private fun am(): AudioManager = act.getSystemService(AudioManager::class.java)
    private fun isUsb(t: Int) = t == 11 || t == 12 || t == 22

    private fun typeName(t: Int): String = when (t) {
        11, 12, 22 -> "USB"
        15 -> "micrófono del teléfono"
        3 -> "auricular con cable"
        7 -> "Bluetooth"
        else -> "entrada $t"
    }

    private fun label(d: AudioDeviceInfo): String {
        val pn = d.productName?.toString() ?: ""
        return if (pn.isNotBlank()) "$pn (${typeName(d.type)})" else typeName(d.type)
    }

    @JavascriptInterface
    fun hasPermission(): Boolean =
        act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @JavascriptInterface
    fun requestPermission() {
        act.runOnUiThread { act.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }
    }

    @JavascriptInterface
    fun devices(): String {
        val arr = JSONArray()
        var micAdded = false
        for (d in am().getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            val t = d.type
            val useful = isUsb(t) || t == 3 || t == 7 || t == 26 || (t == 15 && !micAdded)
            if (!useful) continue
            if (t == 15) micAdded = true
            val o = JSONObject()
            o.put("id", d.id)
            o.put("name", label(d))
            o.put("usb", isUsb(d.type))
            arr.put(o)
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun start(id: Int, wantRate: Int): String {
        stop()
        val res = JSONObject()
        if (!hasPermission()) {
            res.put("ok", false); res.put("error", "sin permiso de micrófono"); return res.toString()
        }
        val dev = am().getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }
        val sources = mutableListOf<Pair<Int, String>>()
        if (am().getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") sources.add(9 to "UNPROCESSED")
        sources.add(1 to "MIC")
        sources.add(6 to "VOICE_RECOGNITION")

        var r: AudioRecord? = null
        var srcName = ""
        loop@ for (rt in listOf(wantRate, 48000, 44100).distinct()) {
            for ((s, n) in sources) {
                try {
                    val min = AudioRecord.getMinBufferSize(rt, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                    if (min <= 0) continue
                    val a = AudioRecord(s, rt, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rt / 5 * 4))
                    if (a.state == AudioRecord.STATE_INITIALIZED) {
                        r = a; rate = rt; srcName = n; break@loop
                    } else a.release()
                } catch (e: Exception) { }
            }
        }
        val a = r
        if (a == null) {
            res.put("ok", false); res.put("error", "no se pudo abrir la grabación"); return res.toString()
        }
        if (dev != null) a.setPreferredDevice(dev)
        try {
            a.startRecording()
        } catch (e: Exception) {
            a.release()
            res.put("ok", false); res.put("error", "no arrancó: ${e.message}"); return res.toString()
        }
        rec = a
        chans = a.channelCount
        running = true
        synchronized(lock) { out.reset() }
        val t = Thread {
            val tmp = ByteArray(rate / 50 * 2 * chans)
            while (running) {
                val n = a.read(tmp, 0, tmp.size)
                if (n > 0) synchronized(lock) {
                    if (out.size() > rate * 2 * chans * 3) out.reset()
                    out.write(tmp, 0, n)
                }
            }
        }
        t.priority = Thread.MAX_PRIORITY
        t.start()
        thread = t
        act.setKeepOn(true)
        res.put("ok", true)
        res.put("rate", rate)
        res.put("channels", chans)
        res.put("name", a.routedDevice?.let { label(it) } ?: dev?.let { label(it) } ?: "entrada")
        res.put("source", srcName)
        return res.toString()
    }

    @JavascriptInterface
    fun read(): String = synchronized(lock) {
        if (out.size() == 0) "" else {
            val b = out.toByteArray()
            out.reset()
            Base64.encodeToString(b, Base64.NO_WRAP)
        }
    }

    @JavascriptInterface
    fun stop() {
        running = false
        try { thread?.join(500) } catch (e: Exception) { }
        thread = null
        rec?.let {
            try { it.stop() } catch (e: Exception) { }
            it.release()
        }
        rec = null
        act.setKeepOn(false)
    }

    // ---------- Salida por USB ----------
    private fun makeTrack(sr: Int): AudioTrack {
        val usb = am().getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { isUsb(it.type) }
        val min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(min, sr))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (usb != null) t.setPreferredDevice(usb)
        return t
    }

    private fun outName(t: AudioTrack): String = t.routedDevice?.let { label(it) } ?: "salida del teléfono"

    // Reproduce una señal mono (PCM 16 bits, base64) por las dos salidas.
    private var playTrk: AudioTrack? = null
    private var playThread: Thread? = null
    @Volatile private var playOn = false

    @JavascriptInterface
    fun play(b64: String, sr: Int): String {
        playStop()
        val res = JSONObject()
        try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val n = bytes.size / 2
            val pad = sr / 2
            val st = ShortArray((n + pad) * 2)
            for (i in 0 until n) {
                val v = ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
                st[2 * i] = v; st[2 * i + 1] = v
            }
            val t = makeTrack(sr)
            t.play()
            playTrk = t
            playOn = true
            val th = Thread {
                var pos = 0
                val chunk = 4096
                while (playOn && pos < st.size) {
                    val w = t.write(st, pos, minOf(chunk, st.size - pos))
                    if (w <= 0) break
                    pos += w
                }
                try { t.stop() } catch (e: Exception) { }
                try { Thread.sleep(300) } catch (e: Exception) { }
                try { t.release() } catch (e: Exception) { }
            }
            th.priority = Thread.MAX_PRIORITY
            th.start()
            playThread = th
            res.put("ok", true)
            res.put("device", outName(t))
        } catch (e: Exception) {
            res.put("ok", false); res.put("error", e.message ?: "error")
        }
        return res.toString()
    }

    @JavascriptInterface
    fun playStop() {
        playOn = false
        try { playThread?.join(800) } catch (e: Exception) { }
        playThread = null
        playTrk = null
    }

    // ---------- Ruido rosa continuo (con filtro pasa-altos a 40 Hz) ----------
    private var trk: AudioTrack? = null
    private var pinkThread: Thread? = null
    @Volatile private var pinkOn = false
    @Volatile private var pinkGain = 0.1f
    private var pinkTable: FloatArray? = null

    private fun makePink(n: Int, sr: Int): FloatArray {
        val d = FloatArray(n)
        val rnd = java.util.Random()
        var b0 = 0.0; var b1 = 0.0; var b2 = 0.0; var b3 = 0.0; var b4 = 0.0; var b5 = 0.0; var b6 = 0.0
        // Butterworth pasa-altos de 2.º orden a 40 Hz
        val w0 = 2 * Math.PI * 40.0 / sr
        val al = Math.sin(w0) / (2 * Math.sqrt(0.5))
        val cw = Math.cos(w0)
        val a0 = 1 + al
        val c0 = (1 + cw) / 2 / a0; val c1 = -(1 + cw) / a0; val c2 = (1 + cw) / 2 / a0
        val d1 = -2 * cw / a0; val d2 = (1 - al) / a0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        var ss = 0.0
        for (i in 0 until n) {
            val w = rnd.nextDouble() * 2.0 - 1.0
            b0 = 0.99886 * b0 + w * 0.0555179
            b1 = 0.99332 * b1 + w * 0.0750759
            b2 = 0.969 * b2 + w * 0.153852
            b3 = 0.8665 * b3 + w * 0.3104856
            b4 = 0.55 * b4 + w * 0.5329522
            b5 = -0.7616 * b5 - w * 0.016898
            val x = b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362
            b6 = w * 0.115926
            val y = c0 * x + c1 * x1 + c2 * x2 - d1 * y1 - d2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            d[i] = y.toFloat()
            ss += y * y
        }
        val k = (1.0 / Math.sqrt(ss / n)).toFloat()
        for (i in 0 until n) d[i] *= k
        return d
    }

    @JavascriptInterface
    fun pinkLevel(db: Double) {
        pinkGain = Math.pow(10.0, db / 20.0).toFloat()
    }

    @JavascriptInterface
    fun pinkStart(db: Double, sr: Int): String {
        pinkStop()
        val res = JSONObject()
        try {
            val t = makeTrack(sr)
            pinkLevel(db)
            val table = pinkTable?.takeIf { it.size == sr * 10 } ?: makePink(sr * 10, sr).also { pinkTable = it }
            t.play()
            trk = t
            pinkOn = true
            val th = Thread {
                val frames = 2048
                val chunk = ShortArray(frames * 2)
                var pos = 0
                while (pinkOn) {
                    val g = pinkGain * 32767f
                    for (i in 0 until frames) {
                        var v = table[pos] * g
                        if (v > 32767f) v = 32767f
                        if (v < -32768f) v = -32768f
                        val sv = v.toInt().toShort()
                        chunk[2 * i] = sv
                        chunk[2 * i + 1] = sv
                        pos++
                        if (pos >= table.size) pos = 0
                    }
                    t.write(chunk, 0, chunk.size)
                }
            }
            th.start()
            pinkThread = th
            res.put("ok", true)
            res.put("device", outName(t))
        } catch (e: Exception) {
            res.put("ok", false); res.put("error", e.message ?: "error")
        }
        return res.toString()
    }

    @JavascriptInterface
    fun pinkStop() {
        pinkOn = false
        try { pinkThread?.join(500) } catch (e: Exception) { }
        pinkThread = null
        trk?.let {
            try { it.stop() } catch (e: Exception) { }
            it.release()
        }
        trk = null
    }

    // ---------- Guardar archivos (CSV / respaldo) en Descargas ----------
    @JavascriptInterface
    fun saveText(name: String, text: String): String {
        return try {
            val data = text.toByteArray(Charsets.UTF_8)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AFT-01")
                }
                val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: return "error: no se pudo crear el archivo"
                act.contentResolver.openOutputStream(uri)?.use { it.write(data) }
                "Descargas/AFT-01/$name"
            } else {
                val dir = act.getExternalFilesDir(null) ?: act.filesDir
                val f = File(dir, name)
                f.writeBytes(data)
                f.absolutePath
            }
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }
}
