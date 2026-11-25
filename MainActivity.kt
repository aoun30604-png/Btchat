package com.aoun.btchat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.IOException

/** kind: 0 = them, 1 = me, 2 = system */
data class Msg(val text: String, val kind: Int)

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
    private var speakerOn = false
    private var ringDialog: AlertDialog? = null
    private var peer = ""

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, r: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val a = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (a == null) {
            Toast.makeText(this, "This phone has no Bluetooth", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        bt = a
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        window.statusBarColor = tealDark
        buildUi()
        addMsg(Msg("Welcome! 1) Pair both phones in Bluetooth settings. 2) On phone A tap Host. 3) On phone B choose phone A and tap Connect.", 2))
        askPermissions()
    }

    override fun onResume() {
        super.onResume()
        if (hasBtPerm() && bt.isEnabled) loadDevices()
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
            addMsg(Msg("Bluetooth permission is needed. Open phone Settings > Apps > BT Chat > Permissions and allow it.", 2))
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

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg)
        }

        // header
        val header = LinearLayout(this).apply {
            setBackgroundColor(teal)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(12), dp(12))
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(label("BT Chat", 20f, Color.WHITE).apply { setTypeface(null, Typeface.BOLD) })
        status = label("Not connected", 13f, tealLight)
        titleCol.addView(status)
        header.addView(titleCol, LinearLayout.LayoutParams(0, W, 1f))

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
        header.addView(speakerBtn, LinearLayout.LayoutParams(W, W).apply { rightMargin = dp(10) })

        callBtn = label("\uD83D\uDCDE", 22f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = circle(green)
            setOnClickListener { onCallTap() }
        }
        header.addView(callBtn, LinearLayout.LayoutParams(dp(46), dp(46)))
        root.addView(header, LinearLayout.LayoutParams(M, W))

        // connection card
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(label("Choose your paired phone", 14f, gray))
        spinner = Spinner(this)
        card.addView(spinner, LinearLayout.LayoutParams(M, W))
        val row = LinearLayout(this)
        hostBtn = btn("Host (wait)", tealLight, tealDark) { host() }
        connectBtn = btn("Connect", teal, Color.WHITE) { connect() }
        row.addView(hostBtn, LinearLayout.LayoutParams(0, W, 1f).apply { rightMargin = dp(6) })
        row.addView(connectBtn, LinearLayout.LayoutParams(0, W, 1f).apply { leftMargin = dp(6) })
        card.addView(row, LinearLayout.LayoutParams(M, W).apply { topMargin = dp(8) })
        val pair = label("Pair a new phone (opens Bluetooth settings)", 14f, teal).apply {
            setPadding(0, dp(12), 0, 0)
            setOnClickListener { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
        card.addView(pair)
        root.addView(card, LinearLayout.LayoutParams(M, W).apply { setMargins(dp(12), dp(12), dp(12), dp(4)) })

        // chat list
        listAdapter = object : BaseAdapter() {
            override fun getCount() = msgs.size
            override fun getItem(i: Int): Any = msgs[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val m = msgs[i]
                val rowView = LinearLayout(this@MainActivity).apply {
                    setPadding(dp(10), dp(3), dp(10), dp(3))
                    gravity = when (m.kind) {
                        1 -> Gravity.END
                        2 -> Gravity.CENTER_HORIZONTAL
                        else -> Gravity.START
                    }
                }
                val tv = TextView(this@MainActivity).apply {
                    text = m.text
                    maxWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
                    when (m.kind) {
                        1 -> {
                            textSize = 16f
                            setTextColor(Color.WHITE)
                            background = rounded(teal, 16)
                            setPadding(dp(14), dp(8), dp(14), dp(8))
                        }
                        0 -> {
                            textSize = 16f
                            setTextColor(ink)
                            background = rounded(Color.WHITE, 16)
                            setPadding(dp(14), dp(8), dp(14), dp(8))
                        }
                        else -> {
                            textSize = 12f
                            setTextColor(gray)
                            gravity = Gravity.CENTER
                            setPadding(dp(10), dp(4), dp(10), dp(4))
                        }
                    }
                }
                rowView.addView(tv)
                return rowView
            }
        }
        list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            transcriptMode = AbsListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
            adapter = listAdapter
        }
        root.addView(list, LinearLayout.LayoutParams(M, 0, 1f))

        // message bar
        val bar = LinearLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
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
        bar.addView(input, LinearLayout.LayoutParams(0, W, 1f))
        val send = label("\u27A4", 22f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = circle(teal)
            setOnClickListener { sendMsg() }
        }
        bar.addView(send, LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(8) })
        root.addView(bar, LinearLayout.LayoutParams(M, W))

        setContentView(root)
    }

    // ---------- messages ----------

    private fun addMsg(m: Msg) = runOnUiThread {
        msgs.add(m)
        listAdapter.notifyDataSetChanged()
    }

    private fun sys(t: String) = addMsg(Msg(t, 2))

    private fun sendMsg() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        val l = link
        if (l == null) {
            sys("Not connected yet.")
            return
        }
        l.sendText(t)
        addMsg(Msg(t, 1))
        input.text.clear()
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
        val l = BtLink(
            s,
            { t -> addMsg(Msg(t, 0)) },
            { st -> runOnUiThread { applyCallState(st) } },
            {
                runOnUiThread {
                    link = null
                    sys("Disconnected")
                    connected(false)
                }
            }
        )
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
