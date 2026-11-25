package com.aoun.btchat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import java.io.IOException

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private lateinit var adapter: BluetoothAdapter
    private lateinit var spinner: Spinner
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var callBtn: Button
    private var devices: List<BluetoothDevice> = emptyList()
    private var link: BtLink? = null
    private var calling = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val a = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (a == null) { finish(); return }
        adapter = a
        buildUi()
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) p += Manifest.permission.BLUETOOTH_CONNECT
        requestPermissions(p.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        devices = adapter.bondedDevices.toList()
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            devices.map { it.name ?: it.address }
        )
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 48, 24, 24) }
        spinner = Spinner(this)
        val row = LinearLayout(this)
        val host = Button(this).apply { text = "Host (wait)"; setOnClickListener { host() } }
        val conn = Button(this).apply { text = "Connect"; setOnClickListener { connect() } }
        row.addView(host, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(conn, LinearLayout.LayoutParams(0, -2, 1f))
        log = TextView(this).apply { textSize = 16f }
        scroll = ScrollView(this).apply { addView(log) }
        input = EditText(this).apply { hint = "Message" }
        val send = Button(this).apply {
            text = "Send"
            setOnClickListener {
                val t = input.text.toString().trim()
                if (t.isNotEmpty() && link != null) { link?.sendText(t); say("Me: $t"); input.text.clear() }
            }
        }
        val msgRow = LinearLayout(this)
        msgRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        msgRow.addView(send)
        callBtn = Button(this).apply {
            text = "Call"
            setOnClickListener {
                val l = link ?: return@setOnClickListener
                if (calling) l.endCall() else l.startCall()
            }
        }
        root.addView(spinner); root.addView(row)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(msgRow); root.addView(callBtn)
        setContentView(root)
    }

    private fun host() = Thread {
        try {
            say("Waiting for connection...")
            val ss = adapter.listenUsingRfcommWithServiceRecord("BtChat", APP_UUID)
            val s = ss.accept(); ss.close(); attach(s)
        } catch (e: IOException) { say("Error: ${e.message}") }
    }.start()

    private fun connect() {
        if (devices.isEmpty()) { say("Pair a device in Bluetooth settings first"); return }
        val d = devices[spinner.selectedItemPosition]
        Thread {
            try {
                adapter.cancelDiscovery()
                val s = d.createRfcommSocketToServiceRecord(APP_UUID)
                s.connect(); attach(s)
            } catch (e: IOException) { say("Error: ${e.message}") }
        }.start()
    }

    private fun attach(s: BluetoothSocket) {
        link = BtLink(
            s,
            { say("Them: $it") },
            { on -> runOnUiThread { calling = on; callBtn.text = if (on) "End call" else "Call" } },
            { say("Disconnected"); link = null }
        ).also { it.start() }
        say("Connected")
    }

    private fun say(t: String) = runOnUiThread {
        log.append(t + "\n"); scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
}
