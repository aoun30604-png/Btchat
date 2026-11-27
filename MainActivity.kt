package com.aoun.btchat

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.webkit.MimeTypeMap
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One chat item (text, file or system note). */
class Msg(val id: Long, val mine: Boolean, val text: String, val system: Boolean = false) {
    var status = 1          // mine: 1 sent, 2 delivered, 3 seen
    var isFile = false
    var fileName = ""
    var fileSize = 0L
    var fileKind = 0        // 0 file, 1 image, 2 video, 3 audio
    var progress = 100
    var path: String? = null
    var uri: Uri? = null
    var thumb: Bitmap? = null
}

fun receivedDir(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "received")

fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
}

/** Lets other apps (gallery, PDF viewer, email...) read files received over Bluetooth. */
class FileShareProvider : ContentProvider() {
    override fun onCreate() = true

    private fun target(uri: Uri): File =
        File(receivedDir(context!!), File(uri.lastPathSegment ?: "x").name)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(target(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        val f = target(uri)
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf<Any>(f.name, f.length()))
        return c
    }

    override fun getType(uri: Uri): String? = mimeOf(target(uri).name)
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ) = 0
}

/** Opening animation: Bluetooth messages between two chats + a plane flying around the world. */
class SplashView(ctx: Context) : View(ctx) {
    private var t = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val plane = Path().apply {
        moveTo(1f, 0f); lineTo(0.3f, 0.15f); lineTo(-0.1f, 0.9f); lineTo(-0.3f, 0.9f)
        lineTo(-0.2f, 0.15f); lineTo(-0.7f, 0.1f); lineTo(-0.85f, 0.4f); lineTo(-1f, 0.4f)
        lineTo(-0.95f, 0f); lineTo(-1f, -0.4f); lineTo(-0.85f, -0.4f); lineTo(-0.7f, -0.1f)
        lineTo(-0.2f, -0.15f); lineTo(-0.3f, -0.9f); lineTo(-0.1f, -0.9f); lineTo(0.3f, -0.15f)
        close()
    }
    private var anim: ValueAnimator? = null

    init {
        isClickable = true
    }

    fun start(onEnd: () -> Unit) {
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 4200
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            t = it.animatedValue as Float
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                onEnd()
            }
        })
        anim = a
        setOnClickListener { anim?.end() }
        a.start()
    }

    private fun lerp(a: Float, b: Float, u: Float) = a + (b - a) * u

    private fun drawPlane(c: Canvas, x: Float, y: Float, deg: Float, s: Float, alpha: Int) {
        p.style = Paint.Style.FILL
        p.color = Color.argb(alpha, 255, 255, 255)
        c.save()
        c.translate(x, y)
        c.rotate(deg)
        c.scale(s, s)
        c.drawPath(plane, p)
        c.restore()
    }

    private fun packet(c: Canvas, x: Float, y: Float, u: Float, d: Float) {
        val a = (sin(u * 3.1415927f) * 255f).toInt().coerceIn(0, 255)
        p.style = Paint.Style.FILL
        p.color = Color.argb(a, 255, 255, 255)
        c.drawRoundRect(RectF(x - 15f * d, y - 10f * d, x + 15f * d, y + 10f * d), 8f * d, 8f * d, p)
        p.color = Color.argb(a, 15, 118, 110)
        c.drawCircle(x - 6f * d, y, 2.2f * d, p)
        c.drawCircle(x, y, 2.2f * d, p)
        c.drawCircle(x + 6f * d, y, 2.2f * d, p)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = resources.displayMetrics.density
        val pi = 3.1415927f

        p.reset()
        p.isAntiAlias = true
        p.shader = LinearGradient(
            0f, 0f, 0f, h, Color.parseColor("#042F2E"), Color.parseColor("#0F766E"), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null

        // ----- globe and plane -----
        val cx = w / 2f
        val cy = h * 0.30f
        val r = min(w, h) * 0.17f
        val th = t * 2f * pi * 2f
        val rx = r * 1.9f
        val ry = r * 0.6f
        val tilt = -0.38f
        val ct = cos(tilt)
        val st = sin(tilt)
        fun ox(a: Float) = cx + rx * cos(a) * ct - ry * sin(a) * st
        fun oy(a: Float) = cy + rx * cos(a) * st + ry * sin(a) * ct

        path.reset()
        for (i in 0..60) {
            val a = i / 60f * 2f * pi
            if (i == 0) path.moveTo(ox(a), oy(a)) else path.lineTo(ox(a), oy(a))
        }
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.2f * d
        p.color = Color.argb(60, 255, 255, 255)
        c.drawPath(path, p)

        val heading = atan2(oy(th + 0.05f) - oy(th), ox(th + 0.05f) - ox(th)) * 57.29578f
        val front = sin(th) >= 0f
        if (!front) drawPlane(c, ox(th), oy(th), heading, r * 0.28f, 110)

        p.style = Paint.Style.FILL
        p.shader = RadialGradient(
            cx - r * 0.35f, cy - r * 0.35f, r * 1.5f,
            intArrayOf(Color.parseColor("#5EEAD4"), Color.parseColor("#0D9488"), Color.parseColor("#134E4A")),
            null, Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, r, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.2f * d
        p.color = Color.argb(110, 255, 255, 255)
        for (k in 0 until 4) {
            val a = th * 0.15f + k * pi / 4f
            val ww = abs(cos(a)) * r
            c.drawOval(RectF(cx - ww, cy - r, cx + ww, cy + r), p)
        }
        for (lat in floatArrayOf(-0.55f, 0f, 0.55f)) {
            val y = cy + r * lat
            val hw = r * sqrt(1f - lat * lat)
            c.drawLine(cx - hw, y, cx + hw, y, p)
        }
        p.strokeWidth = 2f * d
        p.color = Color.argb(200, 255, 255, 255)
        c.drawCircle(cx, cy, r, p)

        if (front) drawPlane(c, ox(th), oy(th), heading, r * 0.28f, 255)

        // ----- title -----
        val ta = ((t - 0.2f) / 0.2f).coerceIn(0f, 1f)
        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 34f * d
        p.color = Color.argb((255 * ta).toInt(), 255, 255, 255)
        c.drawText("BT Chat", cx, h * 0.57f, p)
        p.typeface = Typeface.DEFAULT
        p.textSize = 14f * d
        p.color = Color.argb((200 * ta).toInt(), 204, 251, 241)
        c.drawText("Bluetooth messages & calls", cx, h * 0.57f + 26f * d, p)

        // ----- two chats connected with Bluetooth -----
        val y0 = h * 0.77f
        val bw = w * 0.27f
        val bh = bw * 0.62f
        val lx = w * 0.06f
        val rxp = w - w * 0.06f - bw
        p.style = Paint.Style.FILL
        p.color = Color.argb(240, 255, 255, 255)
        c.drawRoundRect(RectF(lx, y0 - bh / 2f, lx + bw, y0 + bh / 2f), 16f * d, 16f * d, p)
        p.color = Color.parseColor("#99F6E4")
        c.drawRoundRect(RectF(rxp, y0 - bh / 2f, rxp + bw, y0 + bh / 2f), 16f * d, 16f * d, p)
        for (i in 0..2) {
            val top = y0 - bh / 2f + (14f + i * 14f) * d
            p.color = Color.parseColor("#94A3B8")
            c.drawRoundRect(RectF(lx + 12f * d, top, lx + bw - 12f * d - i * 18f * d, top + 6f * d), 3f * d, 3f * d, p)
            p.color = Color.parseColor("#0F766E")
            c.drawRoundRect(RectF(rxp + 12f * d, top, rxp + bw - 12f * d - i * 18f * d, top + 6f * d), 3f * d, 3f * d, p)
        }

        val mx = w / 2f
        val s = w * 0.06f
        p.color = Color.argb(150, 255, 255, 255)
        var dx = lx + bw + 6f * d
        while (dx < mx - s * 1.5f) {
            c.drawCircle(dx, y0, 2f * d, p)
            dx += 14f * d
        }
        dx = mx + s * 1.5f
        while (dx < rxp - 6f * d) {
            c.drawCircle(dx, y0, 2f * d, p)
            dx += 14f * d
        }

        for (i in 0..1) {
            val ph = (t * 4f + i * 0.5f) % 1f
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2f * d
            p.color = Color.argb(((1f - ph) * 170f).toInt(), 255, 255, 255)
            c.drawCircle(mx, y0, s * 1.4f + ph * s * 2.4f, p)
        }
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        c.drawCircle(mx, y0, s * 1.4f, p)
        val q = s * 0.9f
        path.reset()
        path.moveTo(mx - 0.6f * q, y0 - 0.5f * q)
        path.lineTo(mx + 0.6f * q, y0 + 0.5f * q)
        path.lineTo(mx, y0 + q)
        path.lineTo(mx, y0 - q)
        path.lineTo(mx + 0.6f * q, y0 - 0.5f * q)
        path.lineTo(mx - 0.6f * q, y0 + 0.5f * q)
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.22f
        p.strokeJoin = Paint.Join.ROUND
        p.strokeCap = Paint.Cap.ROUND
        p.color = Color.parseColor("#0F766E")
        c.drawPath(path, p)

        val u1 = (t * 5f) % 1f
        val u2 = (t * 5f + 0.5f) % 1f
        packet(c, lerp(lx + bw, rxp, u1), y0 - bh * 0.72f, u1, d)
        packet(c, lerp(rxp, lx + bw, u2), y0 + bh * 0.72f, u2, d)
    }
}

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private val teal = Color.parseColor("#0F766E")
    private val tealDark = Color.parseColor("#115E59")
    private val tealLight = Color.parseColor("#CCFBF1")
    private val pageBg = Color.parseColor("#F1F5F9")
    private val ink = Color.parseColor("#0F172A")
    private val gray = Color.parseColor("#64748B")
    private val green = Color.parseColor("#16A34A")
    private val red = Color.parseColor("#DC2626")
    private val M = ViewGroup.LayoutParams.MATCH_PARENT
    private val W = ViewGroup.LayoutParams.WRAP_CONTENT

    private lateinit var bt: BluetoothAdapter
    private lateinit var audio: AudioManager
    private lateinit var status: TextView
    private lateinit var spinner: Spinner
    private lateinit var card: LinearLayout
    private lateinit var hostBtn: Button
    private lateinit var connectBtn: Button
    private lateinit var callBtn: TextView
    private lateinit var speakerBtn: TextView
    private lateinit var input: EditText
    private lateinit var list: ListView
    private lateinit var listAdapter: BaseAdapter

    private val msgs = ArrayList<Msg>()
    private var devices: List<BluetoothDevice> = emptyList()
    @Volatile private var link: BtLink? = null
    @Volatile private var server: BluetoothServerSocket? = null
    @Volatile private var cancelled = false
    private var resumed = false
    private val pendingSeen = ArrayList<Long>()
    private val idGen = AtomicLong(System.currentTimeMillis() * 1000L)
    private var speakerOn = false
    private var ringDialog: AlertDialog? = null
    private var peer = ""

    private fun newId() = idGen.incrementAndGet()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    private fun rounded(color: Int, r: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    // ---------- events coming from the Bluetooth link ----------

    private val events = object : LinkEvents {
        override fun onText(id: Long, text: String) {
            runOnUiThread {
                msgs.add(Msg(id, false, text))
                refresh()
                seenOrQueue(id)
            }
        }

        override fun onAck(id: Long, status: Int) {
            runOnUiThread {
                val m = msgs.find { it.mine && it.id == id }
                if (m != null && status + 1 > m.status) {
                    m.status = status + 1
                    refresh()
                }
            }
        }

        override fun onFileStart(id: Long, name: String, size: Long, kind: Int) {
            runOnUiThread {
                val m = Msg(id, false, "")
                m.isFile = true
                m.fileName = name
                m.fileSize = size
                m.fileKind = kind
                m.progress = 0
                msgs.add(m)
                refresh()
            }
        }

        override fun onFileProgress(id: Long, percent: Int) {
            runOnUiThread {
                val m = msgs.find { !it.mine && it.isFile && it.id == id }
                if (m != null) {
                    m.progress = percent
                    refresh()
                }
            }
        }

        override fun onFileDone(id: Long, path: String) {
            runOnUiThread {
                val m = msgs.find { !it.mine && it.isFile && it.id == id }
                if (m != null) {
                    m.progress = 100
                    m.path = path
                    refresh()
                    seenOrQueue(id)
                    if (m.fileKind == 1) {
                        Thread {
                            m.thumb = thumbFrom { FileInputStream(path) }
                            runOnUiThread { refresh() }
                        }.start()
                    }
                }
            }
        }

        override fun onCallState(st: Int) {
            runOnUiThread { applyCallState(st) }
        }

        override fun onNote(text: String) {
            sys(text)
        }

        override fun onClosed() {
            runOnUiThread {
                link = null
                sys("Disconnected")
                connected(false)
            }
        }
    }

    private fun refresh() = listAdapter.notifyDataSetChanged()

    private fun seenOrQueue(id: Long) {
        if (resumed) link?.sendAck(id, 2) else pendingSeen.add(id)
    }

    // ---------- lifecycle ----------

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val a = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (a == null) {
            toast("This phone has no Bluetooth")
            finish()
            return
        }
        bt = a
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        window.statusBarColor = tealDark

        val content = buildUi()
        val frame = FrameLayout(this)
        frame.addView(content, ViewGroup.LayoutParams(M, M))
        val splash = SplashView(this)
        frame.addView(splash, ViewGroup.LayoutParams(M, M))
        setContentView(frame)
        addMsg(Msg(0L, false, "Welcome! 1) Pair both phones in Bluetooth settings. 2) On phone A tap Host. 3) On phone B choose phone A and tap Connect.", true))

        var done = false
        splash.start {
            if (!done) {
                done = true
                splash.animate().alpha(0f).setDuration(350).withEndAction {
                    frame.removeView(splash)
                    askPermissions()
                }.start()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (pendingSeen.isNotEmpty()) {
            for (id in pendingSeen) link?.sendAck(id, 2)
            pendingSeen.clear()
        }
        if (this::spinner.isInitialized && hasBtPerm() && bt.isEnabled) loadDevices()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
    }

    // ---------- permissions ----------

    private fun hasBtPerm() =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (!hasBtPerm()) need.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (need.isEmpty()) afterPermissions() else requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (!hasBtPerm()) {
            sys("Bluetooth permission is needed. Open phone Settings > Apps > BT Chat > Permissions and allow it.")
        } else {
            afterPermissions()
        }
    }

    private fun afterPermissions() {
        if (!bt.isEnabled) {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
        } else {
            loadDevices()
        }
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 10 && res == RESULT_OK) {
            val u = data?.data
            if (u != null) sendFileUri(u)
            return
        }
        if (hasBtPerm() && bt.isEnabled) loadDevices()
    }

    private fun ready(): Boolean {
        if (!hasBtPerm()) {
            sys("Please allow the Bluetooth permission first.")
            askPermissions()
            return false
        }
        if (!bt.isEnabled) {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
            return false
        }
        return true
    }

    private fun loadDevices() {
        devices = bt.bondedDevices.toList()
        val names = if (devices.isEmpty()) listOf("No paired phone yet")
        else devices.map { it.name ?: it.address }
        val old = spinner.selectedItemPosition
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        if (old >= 0 && old < names.size) spinner.setSelection(old)
    }

    // ---------- UI ----------

    private fun label(t: String, size: Float, color: Int) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
    }

    private fun btn(t: String, bg: Int, fg: Int, click: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        textSize = 15f
        setTextColor(fg)
        background = rounded(bg, 12)
        stateListAnimator = null
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { click() }
    }

    private fun fmtSize(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "%.1f MB".format(n / 1048576.0)
    }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg)
        }

        val header = LinearLayout(this).apply {
            setBackgroundColor(teal)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(12), dp(12))
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(label("BT Chat", 20f, Color.WHITE).apply { setTypeface(null, Typeface.BOLD) })
        status = label("Not connected", 13f, tealLight)
        titleCol.addView(status)
        header.addView(titleCol, lp(0, W, 1f))

        speakerBtn = label("Speaker: OFF", 12f, Color.WHITE).apply {
            background = rounded(tealDark, 16)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            setOnClickListener {
                speakerOn = !speakerOn
                audio.isSpeakerphoneOn = speakerOn
                text = if (speakerOn) "Speaker: ON" else "Speaker: OFF"
            }
        }
        header.addView(speakerBtn, lp(W, W).apply { rightMargin = dp(10) })

        callBtn = label("\uD83D\uDCDE", 22f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = circle(green)
            setOnClickListener { onCallTap() }
        }
        header.addView(callBtn, lp(dp(46), dp(46)))
        root.addView(header, lp(M, W))

        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(label("Choose your paired phone", 14f, gray))
        spinner = Spinner(this)
        card.addView(spinner, lp(M, W))
        val row = LinearLayout(this)
        hostBtn = btn("Host (wait)", tealLight, tealDark) { host() }
        connectBtn = btn("Connect", teal, Color.WHITE) { connect() }
        row.addView(hostBtn, lp(0, W, 1f).apply { rightMargin = dp(6) })
        row.addView(connectBtn, lp(0, W, 1f).apply { leftMargin = dp(6) })
        card.addView(row, lp(M, W).apply { topMargin = dp(8) })
        val pair = label("Pair a new phone (opens Bluetooth settings)", 14f, teal).apply {
            setPadding(0, dp(12), 0, 0)
            setOnClickListener { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
        card.addView(pair)
        root.addView(card, lp(M, W).apply { setMargins(dp(12), dp(12), dp(12), dp(4)) })

        listAdapter = object : BaseAdapter() {
            override fun getCount() = msgs.size
            override fun getItem(i: Int): Any = msgs[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val m = msgs[i]
                val row2 = LinearLayout(this@MainActivity).apply {
                    setPadding(dp(10), dp(3), dp(10), dp(3))
                    gravity = if (m.system) Gravity.CENTER_HORIZONTAL else if (m.mine) Gravity.END else Gravity.START
                }
                if (m.system) {
                    row2.addView(label(m.text, 12f, gray).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                    })
                    return row2
                }
                val fg = if (m.mine) Color.WHITE else ink
                val bubble = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(if (m.mine) teal else Color.WHITE, 16)
                    setPadding(dp(12), dp(8), dp(12), dp(6))
                }
                if (m.isFile) {
                    val th = m.thumb
                    if (th != null) {
                        val iv = ImageView(this@MainActivity)
                        iv.setImageBitmap(th)
                        iv.adjustViewBounds = true
                        iv.maxWidth = dp(220)
                        iv.maxHeight = dp(260)
                        iv.scaleType = ImageView.ScaleType.FIT_CENTER
                        bubble.addView(iv, lp(W, W))
                    }
                    val icon = when (m.fileKind) {
                        1 -> "\uD83D\uDDBC "
                        2 -> "\uD83C\uDFAC "
                        3 -> "\uD83C\uDFB5 "
                        else -> "\uD83D\uDCC4 "
                    }
                    bubble.addView(label(icon + m.fileName, 15f, fg).apply { maxWidth = dp(220) })
                    val sub = if (m.progress < 100) "${m.progress}%  " + fmtSize(m.fileSize)
                    else fmtSize(m.fileSize) + "  \u2022  tap to open"
                    bubble.addView(label(sub, 12f, if (m.mine) tealLight else gray))
                    if (m.progress < 100) {
                        val pb = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal)
                        pb.max = 100
                        pb.progress = m.progress
                        bubble.addView(pb, lp(dp(200), W))
                    }
                } else {
                    bubble.addView(label(m.text, 16f, fg).apply {
                        maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
                    })
                }
                if (m.mine) {
                    val tickColor = if (m.status >= 3) Color.parseColor("#7DD3FC") else tealLight
                    bubble.addView(
                        label(if (m.status >= 2) "\u2713\u2713" else "\u2713", 11f, tickColor).apply {
                            gravity = Gravity.END
                        }, lp(M, W)
                    )
                }
                row2.addView(bubble)
                return row2
            }
        }
        list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            transcriptMode = AbsListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
            adapter = listAdapter
            setOnItemClickListener { _, _, pos, _ -> openMsg(msgs[pos]) }
            setOnItemLongClickListener { _, _, pos, _ ->
                shareMsg(msgs[pos])
                true
            }
        }
        root.addView(list, lp(M, 0, 1f))

        val bar = LinearLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val attach = label("\uD83D\uDCCE", 22f, ink).apply {
            gravity = Gravity.CENTER
            background = circle(pageBg)
            setOnClickListener { showAttachMenu() }
        }
        bar.addView(attach, lp(dp(46), dp(46)).apply { rightMargin = dp(8) })
        input = EditText(this).apply {
            hint = "Type a message"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = rounded(pageBg, 22)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendMsg()
                    true
                } else {
                    false
                }
            }
        }
        bar.addView(input, lp(0, W, 1f))
        val send = label("\u27A4", 22f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = circle(teal)
            setOnClickListener { sendMsg() }
        }
        bar.addView(send, lp(dp(46), dp(46)).apply { leftMargin = dp(8) })
        root.addView(bar, lp(M, W))
        return root
    }

    // ---------- messages ----------

    private fun addMsg(m: Msg) = runOnUiThread {
        msgs.add(m)
        refresh()
    }

    private fun sys(t: String) = addMsg(Msg(0L, false, t, true))

    private fun sendMsg() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        val l = link
        if (l == null) {
            sys("Not connected yet.")
            return
        }
        val id = newId()
        l.sendText(id, t)
        addMsg(Msg(id, true, t))
        input.text.clear()
    }

    // ---------- photos, videos, files ----------

    private fun showAttachMenu() {
        AlertDialog.Builder(this)
            .setTitle("Send")
            .setItems(arrayOf("Photo", "Video", "File")) { _, which ->
                val mime = when (which) {
                    0 -> "image/*"
                    1 -> "video/*"
                    else -> "*/*"
                }
                val i = Intent(Intent.ACTION_GET_CONTENT)
                i.type = mime
                i.addCategory(Intent.CATEGORY_OPENABLE)
                startActivityForResult(Intent.createChooser(i, "Choose"), 10)
            }
            .show()
    }

    private fun queryNameSize(uri: Uri): Pair<String, Long> {
        var name = "file"
        var size = 0L
        try {
            val c = contentResolver.query(uri, null, null, null, null)
            if (c != null) {
                c.use {
                    if (it.moveToFirst()) {
                        val ni = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = it.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0) name = it.getString(ni) ?: name
                        if (si >= 0 && !it.isNull(si)) size = it.getLong(si)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return Pair(name, size)
    }

    private fun thumbFrom(open: () -> InputStream?): Bitmap? = try {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        open()?.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (o.outWidth / s > 600 || o.outHeight / s > 600) s *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = s
        open()?.use { BitmapFactory.decodeStream(it, null, o2) }
    } catch (e: Exception) {
        null
    }

    private fun sendFileUri(uri: Uri) {
        val l = link
        if (l == null) {
            sys("Connect to a phone first, then send files.")
            return
        }
        val ns = queryNameSize(uri)
        val name = ns.first
        val size = ns.second
        val mime = contentResolver.getType(uri) ?: ""
        val kind = when {
            mime.startsWith("image/") -> 1
            mime.startsWith("video/") -> 2
            mime.startsWith("audio/") -> 3
            else -> 0
        }
        val id = newId()
        val m = Msg(id, true, "")
        m.isFile = true
        m.fileName = name
        m.fileSize = size
        m.fileKind = kind
        m.progress = 0
        m.uri = uri
        addMsg(m)
        Thread {
            try {
                if (kind == 1) {
                    m.thumb = thumbFrom { contentResolver.openInputStream(uri) }
                    runOnUiThread { refresh() }
                }
                val ins = contentResolver.openInputStream(uri) ?: throw IOException("cannot open file")
                l.sendFile(id, name, size, kind, ins) { pct ->
                    runOnUiThread {
                        m.progress = pct
                        refresh()
                    }
                }
            } catch (e: Exception) {
                sys("Could not send: ${e.message}")
            }
        }.start()
    }

    private fun msgUri(m: Msg): Uri? {
        val p = m.path
        return if (p != null) Uri.parse("content://com.aoun.btchat.files/" + Uri.encode(File(p).name)) else m.uri
    }

    private fun msgMime(m: Msg, u: Uri): String {
        val p = m.path
        return if (p != null) mimeOf(p) else (contentResolver.getType(u) ?: "*/*")
    }

    private fun openMsg(m: Msg) {
        if (!m.isFile || m.progress < 100) return
        val u = msgUri(m) ?: return
        val i = Intent(Intent.ACTION_VIEW)
        i.setDataAndType(u, msgMime(m, u))
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (e: Exception) {
            toast("No app found to open this file")
        }
    }

    private fun shareMsg(m: Msg) {
        if (m.system) return
        val i = Intent(Intent.ACTION_SEND)
        if (m.isFile) {
            if (m.progress < 100) return
            val u = msgUri(m) ?: return
            i.type = msgMime(m, u)
            i.putExtra(Intent.EXTRA_STREAM, u)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_TEXT, m.text)
        }
        try {
            startActivity(Intent.createChooser(i, "Share / Email"))
        } catch (e: Exception) {
            toast("Nothing to share with")
        }
    }

    // ---------- connecting ----------

    private fun setBusy(busy: Boolean) {
        connectBtn.isEnabled = !busy
        hostBtn.isEnabled = !busy
        hostBtn.text = "Host (wait)"
    }

    private fun host() {
        if (!ready()) return
        if (server != null) {
            cancelled = true
            try { server?.close() } catch (_: IOException) { }
            return
        }
        cancelled = false
        Thread {
            try {
                val ss = bt.listenUsingInsecureRfcommWithServiceRecord("BtChat", APP_UUID)
                server = ss
                runOnUiThread {
                    hostBtn.text = "Stop waiting"
                    connectBtn.isEnabled = false
                }
                sys("Waiting for the other phone... now tap Connect on it.")
                val s = ss.accept()
                server = null
                try { ss.close() } catch (_: IOException) { }
                attach(s)
            } catch (e: IOException) {
                server = null
                if (!cancelled) sys("Host error: ${e.message}")
                runOnUiThread { setBusy(false) }
            }
        }.start()
    }

    private fun connect() {
        if (!ready()) return
        if (devices.isEmpty()) {
            sys("No paired phone yet. Tap 'Pair a new phone' first.")
            return
        }
        val d = devices[spinner.selectedItemPosition]
        setBusy(true)
        sys("Connecting to ${d.name ?: d.address}...")
        Thread {
            bt.cancelDiscovery()
            var s: BluetoothSocket? = null
            try {
                s = d.createInsecureRfcommSocketToServiceRecord(APP_UUID)
                s.connect()
            } catch (e: IOException) {
                try { s?.close() } catch (_: IOException) { }
                try {
                    val m = d.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    s = m.invoke(d, 1) as BluetoothSocket
                    s.connect()
                } catch (e2: Exception) {
                    sys("Could not connect. Make sure the other phone tapped 'Host' first, then try again.")
                    runOnUiThread { setBusy(false) }
                    return@Thread
                }
            }
            attach(s!!)
        }.start()
    }

    private fun attach(s: BluetoothSocket) {
        val l = BtLink(s, receivedDir(this), events)
        link = l
        peer = l.peerName()
        l.start()
        runOnUiThread {
            connected(true)
            sys("Connected to $peer")
        }
    }

    private fun connected(on: Boolean) {
        card.visibility = if (on) View.GONE else View.VISIBLE
        setBusy(false)
        applyCallState(0)
    }

    // ---------- calling ----------

    private fun onCallTap() {
        val l = link
        if (l == null) {
            sys("Connect to a phone first, then you can call.")
            return
        }
        if (l.state == 0) l.requestCall() else l.endCall()
    }

    private fun applyCallState(st: Int) {
        ringDialog?.dismiss()
        ringDialog = null
        when (st) {
            0 -> {
                callBtn.text = "\uD83D\uDCDE"
                callBtn.background = circle(green)
                speakerBtn.visibility = View.GONE
                audio.mode = AudioManager.MODE_NORMAL
                audio.isSpeakerphoneOn = false
                status.text = if (link != null) "Connected to $peer" else "Not connected"
            }
            1 -> {
                callBtn.text = "\u2716"
                callBtn.background = circle(red)
                status.text = "Calling $peer..."
            }
            2 -> {
                callBtn.text = "\u2716"
                callBtn.background = circle(red)
                status.text = "Incoming call..."
                ringDialog = AlertDialog.Builder(this)
                    .setTitle("Incoming call")
                    .setMessage("$peer is calling you")
                    .setCancelable(false)
                    .setPositiveButton("Accept") { _, _ -> link?.accept() }
                    .setNegativeButton("Decline") { _, _ -> link?.endCall() }
                    .show()
            }
            3 -> {
                callBtn.text = "\u2716"
                callBtn.background = circle(red)
                status.text = "In call with $peer"
                speakerBtn.visibility = View.VISIBLE
                speakerBtn.text = if (speakerOn) "Speaker: ON" else "Speaker: OFF"
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                audio.isSpeakerphoneOn = speakerOn
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        link?.endCall()
        try { server?.close() } catch (_: IOException) { }
    }
}
