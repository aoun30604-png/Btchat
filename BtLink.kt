package com.aoun.btchat

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

val APP_UUID: UUID = UUID.fromString("8ce255c0-200a-11e0-ac64-0800200c9a66")

interface LinkEvents {
    fun onHello(id: String, name: String)
    fun onText(id: Long, text: String)
    fun onAck(id: Long, status: Int)
    fun onFileStart(id: Long, name: String, size: Long, kind: Int)
    fun onFileProgress(id: Long, percent: Int)
    fun onFileDone(id: Long, path: String)
    fun onCallState(st: Int)
    fun onNote(text: String)
    fun onClosed()
}

interface UiListener {
    fun onContactsChanged()
    fun onMessagesChanged(peerId: String)
    fun onCallStateChanged()
    fun onCallsChanged()
    fun onNote(text: String)
    fun isViewing(peerId: String): Boolean
}

/**
 * Frame: [type:1][len:4][payload]
 * 1 text, 2 audio, 3 call(1 ring,2 accept,0 end), 4 ack(id,status 1 delivered 2 seen),
 * 5 file start, 6 file chunk, 7 file end, 8 hello("id\nname")
 * call state: 0 idle, 1 calling, 2 ringing, 3 in call
 */
@SuppressLint("MissingPermission")
class BtLink(
    private val socket: BluetoothSocket,
    private val recvDir: File,
    val outgoing: Boolean,
    private val hello: ByteArray,
    private val ev: LinkEvents
) {
    private class Incoming(val file: File, val out: FileOutputStream, val size: Long) {
        var got = 0L
        var lastPct = -1
    }

    private val inp = DataInputStream(socket.inputStream)
    private val out = DataOutputStream(socket.outputStream)
    private val writer = Executors.newSingleThreadExecutor()
    private val incoming = HashMap<Long, Incoming>()
    private val rate = 16000
    @Volatile private var live = false
    @Volatile private var closed = false
    @Volatile var muted = false
    @Volatile var state = 0
        private set
    private var track: AudioTrack? = null
    private var rec: AudioRecord? = null

    val alive: Boolean get() = !closed

    fun address(): String = try {
        socket.remoteDevice.address
    } catch (e: Exception) {
        ""
    }

    fun start() {
        Thread {
            send(8, hello)
            readLoop()
        }.start()
    }

    fun sendHello(b: ByteArray) {
        writer.execute { send(8, b) }
    }

    private fun send(type: Int, data: ByteArray) {
        synchronized(out) {
            try {
                out.writeByte(type)
                out.writeInt(data.size)
                out.write(data)
                out.flush()
            } catch (e: IOException) {
                try { socket.close() } catch (_: IOException) { }
            }
        }
    }

    fun sendText(id: Long, t: String) {
        val b = t.toByteArray(Charsets.UTF_8)
        val frame = ByteBuffer.allocate(8 + b.size).putLong(id).put(b).array()
        writer.execute { send(1, frame) }
    }

    fun sendAck(id: Long, status: Int) {
        val frame = ByteBuffer.allocate(9).putLong(id).put(status.toByte()).array()
        writer.execute { send(4, frame) }
    }

    /** Call from a background thread. */
    fun sendFile(id: Long, name: String, size: Long, kind: Int, input: InputStream, onProgress: (Int) -> Unit) {
        try {
            val nb = name.toByteArray(Charsets.UTF_8)
            val head = ByteBuffer.allocate(8 + 8 + 1 + 2 + nb.size)
                .putLong(id).putLong(size).put(kind.toByte()).putShort(nb.size.toShort()).put(nb).array()
            send(5, head)
            val buf = ByteArray(16384)
            var sent = 0L
            var last = -1
            while (!closed) {
                val n = input.read(buf)
                if (n < 0) break
                val frame = ByteBuffer.allocate(8 + n).putLong(id).put(buf, 0, n).array()
                send(6, frame)
                sent += n
                val pct = if (size > 0) (sent * 100 / size).toInt().coerceAtMost(100) else 0
                if (pct - last >= 5) {
                    last = pct
                    onProgress(pct)
                }
            }
            input.close()
            if (!closed) {
                send(7, ByteBuffer.allocate(8).putLong(id).array())
                onProgress(100)
            }
        } catch (e: Exception) {
            ev.onNote("Send failed: ${e.message}")
        }
    }

    private fun setState(s: Int) {
        state = s
        ev.onCallState(s)
    }

    @Synchronized
    fun requestCall() {
        if (state == 0) {
            setState(1)
            send(3, byteArrayOf(1))
        }
    }

    @Synchronized
    fun accept() {
        if (state == 2) {
            send(3, byteArrayOf(2))
            setState(3)
            startAudio()
        }
    }

    @Synchronized
    fun endCall() {
        if (state != 0) {
            send(3, byteArrayOf(0))
            stopAudio()
            setState(0)
        }
    }

    @Synchronized
    private fun handleCall(c: Int) {
        when (c) {
            1 -> if (state == 0) setState(2) else send(3, byteArrayOf(0))
            2 -> if (state == 1) {
                setState(3)
                startAudio()
            }
            else -> {
                stopAudio()
                if (state != 0) setState(0)
            }
        }
    }

    private fun safeName(n: String): String {
        val s = n.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return if (s.isEmpty() || s.all { it == '.' }) "file" else s
    }

    private fun startIncoming(d: ByteArray) {
        try {
            val bb = ByteBuffer.wrap(d)
            val id = bb.getLong()
            val size = bb.getLong()
            val kind = bb.get().toInt()
            val nl = bb.getShort().toInt() and 0xFFFF
            val nb = ByteArray(nl)
            bb.get(nb)
            val name = safeName(String(nb, Charsets.UTF_8))
            recvDir.mkdirs()
            var f = File(recvDir, name)
            if (f.exists()) f = File(recvDir, id.toString() + "_" + name)
            incoming[id] = Incoming(f, FileOutputStream(f), size)
            ev.onFileStart(id, f.name, size, kind)
        } catch (e: Exception) {
            ev.onNote("File error: ${e.message}")
        }
    }

    private fun chunk(d: ByteArray) {
        if (d.size < 8) return
        val id = ByteBuffer.wrap(d).getLong()
        val inc = incoming[id] ?: return
        try {
            inc.out.write(d, 8, d.size - 8)
            inc.got += (d.size - 8).toLong()
            val pct = if (inc.size > 0) (inc.got * 100 / inc.size).toInt().coerceAtMost(100) else 0
            if (pct - inc.lastPct >= 5) {
                inc.lastPct = pct
                ev.onFileProgress(id, pct)
            }
        } catch (e: IOException) {
            ev.onNote("File write error: ${e.message}")
        }
    }

    private fun finishIncoming(d: ByteArray) {
        if (d.size < 8) return
        val id = ByteBuffer.wrap(d).getLong()
        val inc = incoming.remove(id) ?: return
        try { inc.out.close() } catch (_: IOException) { }
        ev.onFileDone(id, inc.file.absolutePath)
        sendAck(id, 1)
    }

    private fun readLoop() {
        try {
            while (true) {
                val t = inp.readUnsignedByte()
                val n = inp.readInt()
                if (n < 0 || n > 70000) break
                val d = ByteArray(n)
                inp.readFully(d)
                when (t) {
                    1 -> if (n >= 8) {
                        val id = ByteBuffer.wrap(d).getLong()
                        ev.onText(id, String(d, 8, n - 8, Charsets.UTF_8))
                        sendAck(id, 1)
                    }
                    2 -> if (live) track?.write(d, 0, n)
                    3 -> if (n > 0) handleCall(d[0].toInt())
                    4 -> if (n >= 9) {
                        val bb = ByteBuffer.wrap(d)
                        val id = bb.getLong()
                        ev.onAck(id, bb.get().toInt())
                    }
                    5 -> startIncoming(d)
                    6 -> chunk(d)
                    7 -> finishIncoming(d)
                    8 -> {
                        val s = String(d, Charsets.UTF_8)
                        val i = s.indexOf('\n')
                        if (i > 0) ev.onHello(s.substring(0, i), s.substring(i + 1))
                    }
                }
            }
        } catch (_: IOException) {
        }
        close()
    }

    @Synchronized
    private fun startAudio() {
        if (live) return
        try {
            val minOut = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minOut * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            t.play()
            track = t
            val minIn = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val r = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minIn * 2
            )
            r.startRecording()
            rec = r
            live = true
            Thread {
                val buf = ByteArray(1280)
                try {
                    while (live) {
                        val n = r.read(buf, 0, buf.size)
                        if (n > 0) {
                            if (!muted) send(2, buf.copyOf(n))
                        } else if (n < 0) {
                            break
                        }
                    }
                } catch (_: Exception) {
                }
            }.start()
        } catch (e: Exception) {
            ev.onNote("Microphone/audio error: ${e.message}")
            live = false
            releaseAudio()
            send(3, byteArrayOf(0))
            setState(0)
        }
    }

    @Synchronized
    private fun stopAudio() {
        live = false
        releaseAudio()
    }

    private fun releaseAudio() {
        try { rec?.stop() } catch (_: Exception) { }
        try { rec?.release() } catch (_: Exception) { }
        try { track?.stop() } catch (_: Exception) { }
        try { track?.release() } catch (_: Exception) { }
        rec = null
        track = null
    }

    fun close() {
        if (closed) return
        closed = true
        stopAudio()
        state = 0
        for (inc in incoming.values) {
            try { inc.out.close() } catch (_: IOException) { }
        }
        incoming.clear()
        writer.shutdown()
        try { socket.close() } catch (_: IOException) { }
        ev.onClosed()
    }
}

// ======================= data =======================

class Contact(val peerId: String, var name: String, var address: String, var lastSeen: Long)

class CallLog(val cid: Long, val peerId: String, val name: String, val dir: Int, val ts: Long, val dur: Long)

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "btchat.db", null, 1) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE contacts(peerId TEXT PRIMARY KEY, name TEXT, address TEXT, lastSeen INTEGER)")
        d.execSQL(
            "CREATE TABLE msgs(id INTEGER, mine INTEGER, peerId TEXT, body TEXT, status INTEGER, isFile INTEGER, " +
                "fileName TEXT, fileSize INTEGER, fileKind INTEGER, progress INTEGER, path TEXT, ts INTEGER, " +
                "unread INTEGER, PRIMARY KEY(id, mine))"
        )
        d.execSQL("CREATE TABLE calls(cid INTEGER PRIMARY KEY AUTOINCREMENT, peerId TEXT, name TEXT, dir INTEGER, ts INTEGER, dur INTEGER)")
    }

    override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}

    private val cols = "id, mine, peerId, body, status, isFile, fileName, fileSize, fileKind, progress, path, ts, unread"

    private fun readMsg(c: Cursor): Msg {
        val m = Msg(c.getLong(0), c.getInt(1) == 1, c.getString(3) ?: "")
        m.peerId = c.getString(2) ?: ""
        m.status = c.getInt(4)
        m.isFile = c.getInt(5) == 1
        m.fileName = c.getString(6) ?: ""
        m.fileSize = c.getLong(7)
        m.fileKind = c.getInt(8)
        m.progress = c.getInt(9)
        m.path = c.getString(10)
        m.ts = c.getLong(11)
        m.unread = c.getInt(12) == 1
        return m
    }

    fun saveMsg(m: Msg) {
        val v = ContentValues()
        v.put("id", m.id)
        v.put("mine", if (m.mine) 1 else 0)
        v.put("peerId", m.peerId)
        v.put("body", m.text)
        v.put("status", m.status)
        v.put("isFile", if (m.isFile) 1 else 0)
        v.put("fileName", m.fileName)
        v.put("fileSize", m.fileSize)
        v.put("fileKind", m.fileKind)
        v.put("progress", m.progress)
        v.put("path", m.path)
        v.put("ts", m.ts)
        v.put("unread", if (m.unread) 1 else 0)
        writableDatabase.insertWithOnConflict("msgs", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun msgs(peer: String): ArrayList<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE peerId=? ORDER BY ts, rowid", arrayOf(peer)).use { c ->
            while (c.moveToNext()) out.add(readMsg(c))
        }
        return out
    }

    fun lastMsg(peer: String): Msg? {
        var m: Msg? = null
        readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE peerId=? ORDER BY ts DESC, rowid DESC LIMIT 1", arrayOf(peer)).use { c ->
            if (c.moveToFirst()) m = readMsg(c)
        }
        return m
    }

    fun unreadCount(peer: String): Int {
        var n = 0
        readableDatabase.rawQuery("SELECT COUNT(*) FROM msgs WHERE peerId=? AND mine=0 AND unread=1", arrayOf(peer)).use { c ->
            if (c.moveToFirst()) n = c.getInt(0)
        }
        return n
    }

    fun markRead(peer: String): ArrayList<Long> {
        val ids = ArrayList<Long>()
        val cond = "peerId=? AND mine=0 AND unread=1 AND (isFile=0 OR progress=100)"
        readableDatabase.rawQuery("SELECT id FROM msgs WHERE $cond", arrayOf(peer)).use { c ->
            while (c.moveToNext()) ids.add(c.getLong(0))
        }
        if (ids.isNotEmpty()) writableDatabase.execSQL("UPDATE msgs SET unread=0 WHERE $cond", arrayOf<Any>(peer))
        return ids
    }

    fun pendingText(peer: String): ArrayList<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE peerId=? AND mine=1 AND status=0 AND isFile=0 ORDER BY ts", arrayOf(peer)).use { c ->
            while (c.moveToNext()) out.add(readMsg(c))
        }
        return out
    }

    fun setStatus(id: Long, mine: Int, st: Int) {
        writableDatabase.execSQL("UPDATE msgs SET status=? WHERE id=? AND mine=? AND status<?", arrayOf<Any>(st, id, mine, st))
    }

    fun setProgress(id: Long, mine: Int, pct: Int) {
        writableDatabase.execSQL("UPDATE msgs SET progress=? WHERE id=? AND mine=?", arrayOf<Any>(pct, id, mine))
    }

    fun finishFile(id: Long, mine: Int, path: String) {
        writableDatabase.execSQL("UPDATE msgs SET progress=100, path=? WHERE id=? AND mine=?", arrayOf<Any>(path, id, mine))
    }

    fun deleteMsg(id: Long, mine: Int) {
        writableDatabase.delete("msgs", "id=? AND mine=?", arrayOf(id.toString(), mine.toString()))
    }

    fun clearChat(peer: String) {
        writableDatabase.delete("msgs", "peerId=?", arrayOf(peer))
    }

    fun saveContact(c: Contact) {
        val v = ContentValues()
        v.put("peerId", c.peerId)
        v.put("name", c.name)
        v.put("address", c.address)
        v.put("lastSeen", c.lastSeen)
        writableDatabase.insertWithOnConflict("contacts", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun touchContact(id: String, ts: Long) {
        writableDatabase.execSQL("UPDATE contacts SET lastSeen=? WHERE peerId=?", arrayOf<Any>(ts, id))
    }

    fun deleteContact(id: String) {
        writableDatabase.delete("contacts", "peerId=?", arrayOf(id))
    }

    fun contacts(): ArrayList<Contact> {
        val out = ArrayList<Contact>()
        readableDatabase.rawQuery("SELECT peerId, name, address, lastSeen FROM contacts ORDER BY lastSeen DESC", null).use { c ->
            while (c.moveToNext()) out.add(Contact(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3)))
        }
        return out
    }

    fun contact(id: String): Contact? {
        var r: Contact? = null
        readableDatabase.rawQuery("SELECT peerId, name, address, lastSeen FROM contacts WHERE peerId=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) r = Contact(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3))
        }
        return r
    }

    fun addCall(peer: String, name: String, dir: Int, ts: Long, dur: Long) {
        val v = ContentValues()
        v.put("peerId", peer)
        v.put("name", name)
        v.put("dir", dir)
        v.put("ts", ts)
        v.put("dur", dur)
        writableDatabase.insert("calls", null, v)
    }

    fun calls(): ArrayList<CallLog> {
        val out = ArrayList<CallLog>()
        readableDatabase.rawQuery("SELECT cid, peerId, name, dir, ts, dur FROM calls ORDER BY ts DESC LIMIT 200", null).use { c ->
            while (c.moveToNext()) out.add(CallLog(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3), c.getLong(4), c.getLong(5)))
        }
        return out
    }

    fun deleteCall(cid: Long) {
        writableDatabase.delete("calls", "cid=?", arrayOf(cid.toString()))
    }

    fun clearCalls() {
        writableDatabase.delete("calls", null, null)
    }
}

// ======================= hub (lives as long as the app process) =======================

class LinkHandler : LinkEvents {
    lateinit var link: BtLink
    var peerId = ""

    override fun onHello(id: String, name: String) {
        Hub.onHello(this, id, name)
    }

    override fun onText(id: Long, text: String) {
        if (peerId.isNotEmpty()) Hub.onText(this, id, text)
    }

    override fun onAck(id: Long, status: Int) {
        if (peerId.isNotEmpty()) Hub.onAck(this, id, status)
    }

    override fun onFileStart(id: Long, name: String, size: Long, kind: Int) {
        if (peerId.isNotEmpty()) Hub.onFileStart(this, id, name, size, kind)
    }

    override fun onFileProgress(id: Long, percent: Int) {
        if (peerId.isNotEmpty()) Hub.onFileProgress(this, id, percent)
    }

    override fun onFileDone(id: Long, path: String) {
        if (peerId.isNotEmpty()) Hub.onFileDone(this, id, path)
    }

    override fun onCallState(st: Int) {
        if (peerId.isNotEmpty()) Hub.onCallState(this, st)
    }

    override fun onNote(text: String) {
        Hub.ui?.onNote(text)
    }

    override fun onClosed() {
        Hub.onClosed(this)
    }
}

@SuppressLint("MissingPermission")
object Hub {
    lateinit var app: Context
    lateinit var db: Db
    private lateinit var prefs: SharedPreferences
    var bt: BluetoothAdapter? = null
    var myId = ""
    var myName = ""
    @Volatile var ui: UiListener? = null
    private var inited = false
    @Volatile private var started = false
    private val lock = Any()
    private val dialLock = Any()
    val links = ConcurrentHashMap<String, BtLink>()
    private val idGen = AtomicLong(System.currentTimeMillis() * 1000L)

    @Volatile var callPeer: String? = null
    @Volatile var callState = 0
    @Volatile var callConnectedAt = 0L
    @Volatile var callOutgoing = false

    fun newId(): Long = idGen.incrementAndGet()

    fun init(ctx: Context) {
        if (inited) return
        inited = true
        app = ctx.applicationContext
        db = Db(app)
        prefs = app.getSharedPreferences("profile", Context.MODE_PRIVATE)
        var id = prefs.getString("id", null)
        if (id == null) {
            id = (10000000 + java.util.Random().nextInt(90000000)).toString()
            prefs.edit().putString("id", id).apply()
        }
        myId = id
        myName = prefs.getString("name", null) ?: (Build.MODEL ?: "My phone")
        bt = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private fun helloBytes(): ByteArray = (myId + "\n" + myName).toByteArray(Charsets.UTF_8)

    fun setName(n: String) {
        myName = n
        prefs.edit().putString("name", n).apply()
        for (l in links.values) l.sendHello(helloBytes())
    }

    private fun btReady(): Boolean {
        val a = bt ?: return false
        if (Build.VERSION.SDK_INT >= 31 &&
            app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return false
        return a.isEnabled
    }

    fun bondedDevices(): List<BluetoothDevice> {
        if (!btReady()) return emptyList()
        return bt?.bondedDevices?.toList() ?: emptyList()
    }

    fun isOnline(peer: String): Boolean = links[peer]?.alive == true

    fun onlineCount(): Int = links.values.count { it.alive }

    fun start() {
        if (started) return
        started = true
        val t1 = Thread { acceptLoop() }
        t1.isDaemon = true
        t1.start()
        val t2 = Thread { dialLoop() }
        t2.isDaemon = true
        t2.start()
    }

    private fun acceptLoop() {
        while (true) {
            if (!btReady()) {
                Thread.sleep(3000)
                continue
            }
            var server: BluetoothServerSocket? = null
            try {
                val ss = bt!!.listenUsingInsecureRfcommWithServiceRecord("BtChat", APP_UUID)
                server = ss
                while (true) {
                    val s = ss.accept()
                    attachSocket(s, false)
                }
            } catch (e: Exception) {
                try { server?.close() } catch (_: Exception) { }
                Thread.sleep(3000)
            }
        }
    }

    private fun dialLoop() {
        while (true) {
            Thread.sleep(12000)
            if (!btReady()) continue
            val a = bt ?: continue
            for (c in db.contacts()) {
                if (links.containsKey(c.peerId)) continue
                if (myId >= c.peerId) continue
                if (c.address.isEmpty()) continue
                val d = try {
                    a.getRemoteDevice(c.address)
                } catch (e: Exception) {
                    continue
                }
                dial(d, false)
            }
        }
    }

    private fun isConnectedTo(address: String): Boolean =
        links.values.any { it.alive && it.address() == address }

    fun dial(d: BluetoothDevice, manual: Boolean): Boolean {
        val a = bt ?: return false
        synchronized(dialLock) {
            if (isConnectedTo(d.address)) return true
            if (tryConnect(a, d, false)) return true
            if (manual && tryConnect(a, d, true)) return true
            Unit
        }
        return false
    }

    private fun tryConnect(a: BluetoothAdapter, d: BluetoothDevice, legacy: Boolean): Boolean {
        try {
            a.cancelDiscovery()
            val s: BluetoothSocket = if (legacy) {
                val m = d.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(d, 1) as BluetoothSocket
            } else {
                d.createInsecureRfcommSocketToServiceRecord(APP_UUID)
            }
            try {
                s.connect()
            } catch (e: IOException) {
                try { s.close() } catch (_: IOException) { }
                throw e
            }
            attachSocket(s, true)
            return true
        } catch (e: Exception) {
            return false
        }
    }

    private fun attachSocket(s: BluetoothSocket, outgoing: Boolean) {
        val h = LinkHandler()
        val l = BtLink(s, receivedDir(app), outgoing, helloBytes(), h)
        h.link = l
        l.start()
    }

    private fun preferred(l: BtLink, peer: String): Boolean =
        if (l.outgoing) myId < peer else peer < myId

    fun onHello(h: LinkHandler, id: String, name: String) {
        if (id.isEmpty() || id == myId) {
            h.link.close()
            return
        }
        h.peerId = id
        var toClose: BtLink? = null
        var dropNew = false
        synchronized(lock) {
            val old = links[id]
            if (old != null && old !== h.link && old.alive) {
                val newPref = preferred(h.link, id)
                val oldPref = preferred(old, id)
                val keepNew = if (newPref == oldPref) true else newPref
                if (keepNew) {
                    links[id] = h.link
                    toClose = old
                } else {
                    dropNew = true
                }
            } else {
                links[id] = h.link
            }
            Unit
        }
        val oldLink = toClose
        if (oldLink != null) oldLink.close()
        if (dropNew) {
            h.link.close()
            return
        }
        val addr = h.link.address()
        db.saveContact(Contact(id, name, addr, System.currentTimeMillis()))
        for (m in db.pendingText(id)) {
            h.link.sendText(m.id, m.text)
            db.setStatus(m.id, 1, 1)
        }
        ui?.onContactsChanged()
        ui?.onMessagesChanged(id)
    }

    fun onClosed(h: LinkHandler) {
        val id = h.peerId
        if (id.isEmpty()) return
        var removed = false
        synchronized(lock) {
            if (links[id] === h.link) {
                links.remove(id)
                removed = true
            }
            Unit
        }
        if (removed) {
            db.touchContact(id, System.currentTimeMillis())
            if (callPeer == id) finishCall()
            ui?.onContactsChanged()
            ui?.onCallStateChanged()
        }
    }

    // ---- messages ----

    fun onText(h: LinkHandler, id: Long, text: String) {
        val m = Msg(id, false, text)
        m.peerId = h.peerId
        m.unread = true
        db.saveMsg(m)
        if (ui?.isViewing(h.peerId) == true) markRead(h.peerId)
        ui?.onMessagesChanged(h.peerId)
    }

    fun onAck(h: LinkHandler, id: Long, status: Int) {
        db.setStatus(id, 1, status + 1)
        ui?.onMessagesChanged(h.peerId)
    }

    fun onFileStart(h: LinkHandler, id: Long, name: String, size: Long, kind: Int) {
        val m = Msg(id, false, "")
        m.peerId = h.peerId
        m.isFile = true
        m.fileName = name
        m.fileSize = size
        m.fileKind = kind
        m.progress = 0
        m.unread = true
        db.saveMsg(m)
        ui?.onMessagesChanged(h.peerId)
    }

    fun onFileProgress(h: LinkHandler, id: Long, pct: Int) {
        db.setProgress(id, 0, pct)
        ui?.onMessagesChanged(h.peerId)
    }

    fun onFileDone(h: LinkHandler, id: Long, path: String) {
        db.finishFile(id, 0, path)
        if (ui?.isViewing(h.peerId) == true) markRead(h.peerId)
        ui?.onMessagesChanged(h.peerId)
    }

    fun markRead(peer: String) {
        val ids = db.markRead(peer)
        val l = links[peer]
        if (l != null) {
            for (i in ids) l.sendAck(i, 2)
        }
    }

    fun sendText(peer: String, text: String) {
        val m = Msg(newId(), true, text)
        m.peerId = peer
        m.status = 0
        db.saveMsg(m)
        val l = links[peer]
        if (l != null && l.alive) {
            l.sendText(m.id, text)
            db.setStatus(m.id, 1, 1)
        }
        ui?.onMessagesChanged(peer)
    }

    private fun deleteFileOf(m: Msg) {
        val p = m.path ?: return
        val f = File(p)
        if (f.parentFile?.absolutePath == receivedDir(app).absolutePath) f.delete()
    }

    fun deleteMessage(m: Msg) {
        deleteFileOf(m)
        db.deleteMsg(m.id, if (m.mine) 1 else 0)
        ui?.onMessagesChanged(m.peerId)
    }

    fun clearChat(peer: String) {
        for (m in db.msgs(peer)) deleteFileOf(m)
        db.clearChat(peer)
        ui?.onMessagesChanged(peer)
    }

    fun deleteContact(peer: String) {
        clearChat(peer)
        db.deleteContact(peer)
        links[peer]?.close()
        ui?.onContactsChanged()
    }

    fun sendFile(peer: String, uri: Uri) {
        val l = links[peer]
        if (l == null || !l.alive) {
            ui?.onNote("Contact is offline. Files can only be sent while connected.")
            return
        }
        Thread {
            try {
                val cr = app.contentResolver
                var name = "file"
                try {
                    val c = cr.query(uri, null, null, null, null)
                    if (c != null) {
                        c.use {
                            if (it.moveToFirst()) {
                                val ni = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (ni >= 0) name = it.getString(ni) ?: name
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                val mime = cr.getType(uri) ?: ""
                val kind = when {
                    mime.startsWith("image/") -> 1
                    mime.startsWith("video/") -> 2
                    mime.startsWith("audio/") -> 3
                    else -> 0
                }
                val id = newId()
                val dir = receivedDir(app)
                dir.mkdirs()
                val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val dest = File(dir, "sent_" + id + "_" + safe)
                val ins = cr.openInputStream(uri) ?: throw IOException("cannot open file")
                ins.use { i -> FileOutputStream(dest).use { o -> i.copyTo(o) } }
                val size = dest.length()
                val m = Msg(id, true, "")
                m.peerId = peer
                m.isFile = true
                m.fileName = name
                m.fileSize = size
                m.fileKind = kind
                m.progress = 0
                m.path = dest.absolutePath
                m.status = 1
                db.saveMsg(m)
                ui?.onMessagesChanged(peer)
                l.sendFile(id, name, size, kind, FileInputStream(dest)) { pct ->
                    db.setProgress(id, 1, pct)
                    ui?.onMessagesChanged(peer)
                }
            } catch (e: Exception) {
                ui?.onNote("Could not send: ${e.message}")
            }
        }.start()
    }

    // ---- calls ----

    fun call(peer: String): Boolean {
        if (callState != 0) return false
        val l = links[peer] ?: return false
        l.requestCall()
        return true
    }

    fun acceptCall() {
        val p = callPeer ?: return
        links[p]?.accept()
    }

    fun hangup() {
        val p = callPeer ?: return
        links[p]?.endCall()
    }

    fun toggleMute(): Boolean {
        val p = callPeer ?: return false
        val l = links[p] ?: return false
        l.muted = !l.muted
        return l.muted
    }

    fun onCallState(h: LinkHandler, st: Int) {
        var reject = false
        synchronized(lock) {
            if (st == 1) {
                callPeer = h.peerId
                callState = 1
                callOutgoing = true
                callConnectedAt = 0L
            } else if (st == 2) {
                val cp = callPeer
                if (cp != null && cp != h.peerId) {
                    reject = true
                } else {
                    callPeer = h.peerId
                    callState = 2
                    callOutgoing = false
                    callConnectedAt = 0L
                }
            } else if (st == 3) {
                callState = 3
                callConnectedAt = System.currentTimeMillis()
            } else {
                if (callPeer == h.peerId) finishCall()
            }
            Unit
        }
        if (reject) {
            h.link.endCall()
            return
        }
        ui?.onCallStateChanged()
    }

    private fun finishCall() {
        val p = callPeer ?: return
        val name = db.contact(p)?.name ?: "Unknown"
        val now = System.currentTimeMillis()
        if (callConnectedAt > 0) {
            db.addCall(p, name, if (callOutgoing) 1 else 0, now, (now - callConnectedAt) / 1000)
        } else {
            db.addCall(p, name, if (callOutgoing) 1 else 2, now, 0)
        }
        callPeer = null
        callState = 0
        callConnectedAt = 0L
        ui?.onCallsChanged()
    }
}
