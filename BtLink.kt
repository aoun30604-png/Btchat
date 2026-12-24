package com.aoun.btchat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.util.Base64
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
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.IBinder
import android.os.PowerManager
import android.os.Vibrator
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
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
    fun onHello(id: String, name: String, pub: ByteArray, salt: ByteArray)
    fun onMesh(bytes: ByteArray)
    fun onVideo(jpeg: ByteArray, rot: Int)
    fun onVideoState(on: Boolean)
    fun onAnnounce(bytes: ByteArray)
    fun onText(id: Long, text: String, replyId: Long, replyText: String)
    fun onTyping()
    fun onReact(id: Long, emoji: String)
    fun onPhoto(bytes: ByteArray)
    fun onStatus(id: Long, ts: Long, kind: Int, text: String)
    fun onAck(id: Long, status: Int)
    fun onFileStart(id: Long, name: String, size: Long, kind: Int)
    fun onFileProgress(id: Long, percent: Int)
    fun onFileDone(id: Long, path: String)
    fun onFileCancelled(id: Long)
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
    fun onTyping(peerId: String)
    fun onStatusChanged()
    fun onVideoFrame(jpeg: ByteArray, rot: Int)
    fun isViewing(peerId: String): Boolean
}

/**
 * Frame: [type:1][len:4][payload]
 * 1 text, 2 audio, 3 call(1 ring,2 accept,0 end), 4 ack(id,status 1 delivered 2 seen),
 * 5 file start, 6 file chunk, 7 file end, 8 hello("id\nname")
 * call state: 0 idle, 1 calling, 2 ringing, 3 in call
 */
/** One open connection to a friend: Bluetooth or the internet relay. */
interface Conn {
    val inputStream: java.io.InputStream
    val outputStream: java.io.OutputStream
    fun close()
    fun address(): String
    fun isBonded(): Boolean
}

@SuppressLint("MissingPermission")
class BtConn(private val s: BluetoothSocket) : Conn {
    override val inputStream: java.io.InputStream get() = s.inputStream
    override val outputStream: java.io.OutputStream get() = s.outputStream
    override fun close() {
        try { s.close() } catch (_: IOException) { }
    }
    override fun address(): String = try { s.remoteDevice.address } catch (e: Exception) { "" }
    override fun isBonded(): Boolean = try { s.remoteDevice.bondState == BluetoothDevice.BOND_BONDED } catch (e: Exception) { false }
}

@SuppressLint("MissingPermission")
class BtLink(
    private val conn: Conn,
    private val recvDir: File,
    val outgoing: Boolean,
    private val hello: ByteArray,
    val salt: ByteArray,
    private val ev: LinkEvents
) {
    private class Incoming(val file: File, val out: FileOutputStream, val size: Long) {
        var got = 0L
        var lastPct = -1
    }

    private val inp = DataInputStream(conn.inputStream)
    private val out = DataOutputStream(conn.outputStream)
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
    private val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    val alive: Boolean get() = !closed

    @Volatile private var encOn = false
    private var sendKey: ByteArray? = null
    private var recvKey: ByteArray? = null
    private var sendCtr = 0L
    private var recvCtr = 0L

    val secure: Boolean get() = encOn

    private fun nonce(ctr: Long): ByteArray {
        val b = ByteBuffer.allocate(12)
        b.putInt(0)
        b.putLong(ctr)
        return b.array()
    }

    fun enableCrypto(sk: ByteArray, rk: ByteArray) {
        synchronized(out) {
            sendKey = sk
            recvKey = rk
            sendCtr = 0L
            recvCtr = 0L
            encOn = true
            Unit
        }
    }

    @Volatile var videoCall = false
    private val vexec = Executors.newSingleThreadExecutor()
    private val videoBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Video frames are dropped when the link is still busy, so audio stays smooth. */
    fun sendVideoFrame(jpeg: ByteArray, rot: Int) {
        if (!videoBusy.compareAndSet(false, true)) return
        vexec.execute {
            try {
                val bb = ByteBuffer.allocate(3 + jpeg.size)
                bb.put(0.toByte())
                bb.putShort(rot.toShort())
                bb.put(jpeg)
                send(20, bb.array())
            } finally {
                videoBusy.set(false)
            }
        }
    }

    fun sendVideoState(on: Boolean) {
        writer.execute { send(3, byteArrayOf(if (on) 4 else 5)) }
    }

    fun sendMesh(b: ByteArray) {
        writer.execute { send(14, b) }
    }

    fun sendAnnounce(b: ByteArray) {
        writer.execute { send(15, b) }
    }

    fun isBonded(): Boolean = conn.isBonded()

    fun address(): String = conn.address()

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
                val sk = sendKey
                val payload = if (encOn && sk != null) {
                    val ct = Crypto.seal(sk, nonce(sendCtr), byteArrayOf(type.toByte()), data)
                    sendCtr++
                    ct
                } else {
                    data
                }
                out.writeByte(type)
                out.writeInt(payload.size)
                out.write(payload)
                out.flush()
            } catch (e: Exception) {
                conn.close()
            }
        }
    }

    fun sendText(id: Long, t: String) {
        val b = t.toByteArray(Charsets.UTF_8)
        val frame = ByteBuffer.allocate(8 + b.size).putLong(id).put(b).array()
        writer.execute { send(1, frame) }
    }

    fun sendTextReply(id: Long, t: String, replyId: Long, replyText: String) {
        val b = t.toByteArray(Charsets.UTF_8)
        val rb = replyText.toByteArray(Charsets.UTF_8)
        val rlen = if (rb.size > 400) 400 else rb.size
        val frame = ByteBuffer.allocate(8 + 8 + 2 + rlen + b.size)
            .putLong(id).putLong(replyId).putShort(rlen.toShort()).put(rb, 0, rlen).put(b).array()
        writer.execute { send(11, frame) }
    }

    fun sendTyping() {
        writer.execute { send(10, byteArrayOf(1)) }
    }

    fun sendReact(id: Long, emoji: String) {
        val eb = emoji.toByteArray(Charsets.UTF_8)
        val frame = ByteBuffer.allocate(8 + eb.size).putLong(id).put(eb).array()
        writer.execute { send(16, frame) }
    }

    fun sendPhoto(bytes: ByteArray) {
        writer.execute { send(12, bytes) }
    }

    fun sendStatus(id: Long, ts: Long, kind: Int, text: String) {
        val tb = text.toByteArray(Charsets.UTF_8)
        val frame = ByteBuffer.allocate(8 + 8 + 1 + tb.size).putLong(id).putLong(ts).put(kind.toByte()).put(tb).array()
        writer.execute { send(13, frame) }
    }

    private val audioFrames = java.util.concurrent.atomic.AtomicInteger(0)

    fun sampleAudioFrames(): Int = audioFrames.getAndSet(0)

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
                if (cancelled.remove(id)) {
                    send(9, ByteBuffer.allocate(8).putLong(id).array())
                    input.close()
                    return
                }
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
        if (s == 0) videoCall = false
        ev.onCallState(s)
    }

    @Synchronized
    fun requestCall(video: Boolean = false) {
        if (state == 0) {
            videoCall = video
            setState(1)
            send(3, byteArrayOf(if (video) 6 else 1))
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
            1 -> if (state == 0) {
                videoCall = false
                setState(2)
            } else {
                send(3, byteArrayOf(0))
            }
            6 -> if (state == 0) {
                videoCall = true
                setState(2)
            } else {
                send(3, byteArrayOf(0))
            }
            4 -> ev.onVideoState(true)
            5 -> ev.onVideoState(false)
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

    private fun parseHello(d: ByteArray) {
        try {
            val bb = ByteBuffer.wrap(d)
            if (bb.get().toInt() != 2) {
                close()
                return
            }
            val il = bb.get().toInt() and 0xFF
            val ib = ByteArray(il)
            bb.get(ib)
            val nl = bb.get().toInt() and 0xFF
            val nb = ByteArray(nl)
            bb.get(nb)
            val pl = bb.getShort().toInt() and 0xFFFF
            val pb = ByteArray(pl)
            bb.get(pb)
            val sb = ByteArray(16)
            bb.get(sb)
            ev.onHello(String(ib, Charsets.UTF_8), String(nb, Charsets.UTF_8), pb, sb)
        } catch (e: Exception) {
            close()
        }
    }

    fun cancelFile(id: Long) {
        cancelled.add(id)
    }

    private fun cancelIncoming(d: ByteArray) {
        if (d.size < 8) return
        val id = ByteBuffer.wrap(d).getLong()
        val inc = incoming.remove(id) ?: return
        try { inc.out.close() } catch (_: IOException) { }
        inc.file.delete()
        ev.onFileCancelled(id)
    }

    private fun readLoop() {
        try {
            while (true) {
                val t = inp.readUnsignedByte()
                val n0 = inp.readInt()
                if (n0 < 0 || n0 > 70000) break
                val raw = ByteArray(n0)
                inp.readFully(raw)
                val d: ByteArray
                if (encOn) {
                    val rk = recvKey ?: break
                    d = Crypto.open(rk, nonce(recvCtr), byteArrayOf(t.toByte()), raw) ?: break
                    recvCtr++
                } else {
                    if (t != 8) continue
                    d = raw
                }
                val n = d.size
                when (t) {
                    1 -> if (n >= 8) {
                        val id = ByteBuffer.wrap(d).getLong()
                        ev.onText(id, String(d, 8, n - 8, Charsets.UTF_8), 0L, "")
                        sendAck(id, 1)
                    }
                    2 -> {
                        audioFrames.incrementAndGet()
                        if (live) track?.write(d, 0, n)
                    }
                    10 -> ev.onTyping()
                    16 -> if (n >= 8) ev.onReact(ByteBuffer.wrap(d).getLong(), String(d, 8, n - 8, Charsets.UTF_8))
                    11 -> if (n >= 18) {
                        val bb = ByteBuffer.wrap(d)
                        val id = bb.getLong()
                        val rid = bb.getLong()
                        val rl = bb.getShort().toInt() and 0xFFFF
                        if (18 + rl <= n) {
                            val rt = String(d, 18, rl, Charsets.UTF_8)
                            val tx = String(d, 18 + rl, n - 18 - rl, Charsets.UTF_8)
                            ev.onText(id, tx, rid, rt)
                            sendAck(id, 1)
                        }
                    }
                    12 -> ev.onPhoto(d)
                    13 -> if (n >= 17) {
                        val bb = ByteBuffer.wrap(d)
                        val id = bb.getLong()
                        val ts = bb.getLong()
                        val k = bb.get().toInt()
                        ev.onStatus(id, ts, k, String(d, 17, n - 17, Charsets.UTF_8))
                    }
                    3 -> if (n > 0) handleCall(d[0].toInt())
                    4 -> if (n >= 9) {
                        val bb = ByteBuffer.wrap(d)
                        val id = bb.getLong()
                        ev.onAck(id, bb.get().toInt())
                    }
                    5 -> startIncoming(d)
                    6 -> chunk(d)
                    7 -> finishIncoming(d)
                    9 -> cancelIncoming(d)
                    8 -> parseHello(d)
                    14 -> ev.onMesh(d)
                    15 -> ev.onAnnounce(d)
                    20 -> if (n >= 4) ev.onVideo(d.copyOfRange(3, n), ((d[1].toInt() and 0xFF) shl 8) or (d[2].toInt() and 0xFF))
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
        vexec.shutdown()
        conn.close()
        ev.onClosed()
    }
}

// ======================= data =======================

object Crypto {
    private val rnd = java.security.SecureRandom()

    fun newKeyPair(): java.security.KeyPair {
        val g = java.security.KeyPairGenerator.getInstance("EC")
        g.initialize(java.security.spec.ECGenParameterSpec("secp256r1"), rnd)
        return g.generateKeyPair()
    }

    fun pubFrom(b: ByteArray): java.security.PublicKey =
        java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(b))

    fun privFrom(b: ByteArray): java.security.PrivateKey =
        java.security.KeyFactory.getInstance("EC").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(b))

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    /** Key shared by two phones (each uses its own private key and the other's public key). */
    fun sharedKey(priv: java.security.PrivateKey, pub: java.security.PublicKey): ByteArray {
        val ka = javax.crypto.KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        return sha256("btchat-v1".toByteArray(Charsets.UTF_8), ka.generateSecret())
    }

    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray?, plain: ByteArray): ByteArray {
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(plain)
    }

    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray?, data: ByteArray): ByteArray? {
        return try {
            val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, nonce))
            if (aad != null) c.updateAAD(aad)
            c.doFinal(data)
        } catch (e: Exception) {
            null
        }
    }
}

class MeshPeer(
    val id: String, var name: String, var pub: ByteArray, var heardAt: Long,
    var hops: Int, var via: String, var seq: Long
)

class Contact(
    val peerId: String, var name: String, var address: String, var lastSeen: Long,
    var blocked: Boolean = false, var muted: Boolean = false, var pinned: Boolean = false,
    var nick: String = "",
    var req: Boolean = false,
    var pub: String = ""
)

class Status(
    val id: Long, val peerId: String, val mine: Boolean, val kind: Int, val body: String,
    var path: String?, val ts: Long, var seen: Boolean
)

class CallLog(val cid: Long, val peerId: String, val name: String, val dir: Int, val ts: Long, val dur: Long)

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "btchat.db", null, 7) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL(
            "CREATE TABLE contacts(peerId TEXT PRIMARY KEY, name TEXT, address TEXT, lastSeen INTEGER, " +
                "blocked INTEGER DEFAULT 0, muted INTEGER DEFAULT 0, pinned INTEGER DEFAULT 0, nick TEXT, req INTEGER DEFAULT 0, pub TEXT)"
        )
        d.execSQL(
            "CREATE TABLE msgs(id INTEGER, mine INTEGER, peerId TEXT, body TEXT, status INTEGER, isFile INTEGER, " +
                "fileName TEXT, fileSize INTEGER, fileKind INTEGER, progress INTEGER, path TEXT, ts INTEGER, " +
                "unread INTEGER, replyId INTEGER DEFAULT 0, replyText TEXT, PRIMARY KEY(id, mine))"
        )
        d.execSQL("CREATE TABLE calls(cid INTEGER PRIMARY KEY AUTOINCREMENT, peerId TEXT, name TEXT, dir INTEGER, ts INTEGER, dur INTEGER)")
        createStatusTables(d)
        createKb(d)
        createReacts(d)
    }

    private fun createReacts(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE IF NOT EXISTS reacts(msgId INTEGER, peerId TEXT, who INTEGER, emoji TEXT, PRIMARY KEY(msgId, peerId, who))")
    }

    fun setReact(msgId: Long, peer: String, who: Int, emoji: String) {
        if (emoji.isEmpty()) {
            writableDatabase.delete("reacts", "msgId=? AND peerId=? AND who=?", arrayOf(msgId.toString(), peer, who.toString()))
        } else {
            val v = ContentValues()
            v.put("msgId", msgId)
            v.put("peerId", peer)
            v.put("who", who)
            v.put("emoji", emoji)
            writableDatabase.insertWithOnConflict("reacts", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun reactOf(msgId: Long, peer: String): String {
        val sb = StringBuilder()
        readableDatabase.rawQuery("SELECT emoji FROM reacts WHERE msgId=? AND peerId=? ORDER BY who", arrayOf(msgId.toString(), peer)).use { c ->
            while (c.moveToNext()) sb.append(c.getString(0))
        }
        return sb.toString()
    }

    fun myReact(msgId: Long, peer: String): String {
        var out = ""
        readableDatabase.rawQuery("SELECT emoji FROM reacts WHERE msgId=? AND peerId=? AND who=0", arrayOf(msgId.toString(), peer)).use { c ->
            if (c.moveToFirst()) out = c.getString(0) ?: ""
        }
        return out
    }

    private fun createKb(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE IF NOT EXISTS kb(id INTEGER PRIMARY KEY AUTOINCREMENT, q TEXT, a TEXT)")
    }

    private fun createStatusTables(d: SQLiteDatabase) {
        d.execSQL(
            "CREATE TABLE IF NOT EXISTS status(id INTEGER, mine INTEGER, peerId TEXT, kind INTEGER, body TEXT, " +
                "path TEXT, ts INTEGER, seen INTEGER, PRIMARY KEY(id, mine))"
        )
        d.execSQL("CREATE TABLE IF NOT EXISTS statusSent(id INTEGER, peerId TEXT, PRIMARY KEY(id, peerId))")
    }

    override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {
        if (o < 2) {
            d.execSQL("ALTER TABLE contacts ADD COLUMN blocked INTEGER DEFAULT 0")
            d.execSQL("ALTER TABLE contacts ADD COLUMN muted INTEGER DEFAULT 0")
            d.execSQL("ALTER TABLE contacts ADD COLUMN pinned INTEGER DEFAULT 0")
            d.execSQL("ALTER TABLE msgs ADD COLUMN replyId INTEGER DEFAULT 0")
            d.execSQL("ALTER TABLE msgs ADD COLUMN replyText TEXT")
            createStatusTables(d)
        }
        if (o < 3) {
            d.execSQL("ALTER TABLE contacts ADD COLUMN nick TEXT")
        }
        if (o < 4) {
            d.execSQL("ALTER TABLE contacts ADD COLUMN req INTEGER DEFAULT 0")
        }
        if (o < 5) {
            d.execSQL("ALTER TABLE contacts ADD COLUMN pub TEXT")
        }
        if (o < 6) {
            createKb(d)
        }
        if (o < 7) {
            createReacts(d)
        }
    }

    private val cols = "id, mine, peerId, body, status, isFile, fileName, fileSize, fileKind, progress, path, ts, unread, replyId, replyText"
    private val ccols = "peerId, name, address, lastSeen, blocked, muted, pinned, nick, req, pub"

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
        m.replyId = c.getLong(13)
        m.replyText = c.getString(14) ?: ""
        return m
    }

    private fun readContact(c: Cursor): Contact {
        val nick = c.getString(7) ?: ""
        val real = c.getString(1) ?: ""
        return Contact(
            c.getString(0), if (nick.isNotEmpty()) nick else real, c.getString(2) ?: "", c.getLong(3),
            c.getInt(4) == 1, c.getInt(5) == 1, c.getInt(6) == 1, nick, c.getInt(8) == 1, c.getString(9) ?: ""
        )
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
        v.put("replyId", m.replyId)
        v.put("replyText", m.replyText)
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
        val w = writableDatabase
        w.execSQL(
            "INSERT OR IGNORE INTO contacts(peerId, name, address, lastSeen, blocked, muted, pinned) VALUES(?,?,?,?,0,0,0)",
            arrayOf<Any>(c.peerId, c.name, c.address, c.lastSeen)
        )
        w.execSQL(
            "UPDATE contacts SET name=?, address=?, lastSeen=? WHERE peerId=?",
            arrayOf<Any>(c.name, c.address, c.lastSeen, c.peerId)
        )
    }

    fun setContactFlag(peer: String, col: String, v: Boolean) {
        if (col != "blocked" && col != "muted" && col != "pinned") return
        writableDatabase.execSQL("UPDATE contacts SET $col=? WHERE peerId=?", arrayOf<Any>(if (v) 1 else 0, peer))
    }

    fun touchContact(id: String, ts: Long) {
        writableDatabase.execSQL("UPDATE contacts SET lastSeen=? WHERE peerId=?", arrayOf<Any>(ts, id))
    }

    fun deleteContact(id: String) {
        writableDatabase.delete("contacts", "peerId=?", arrayOf(id))
    }

    fun contacts(): ArrayList<Contact> {
        val out = ArrayList<Contact>()
        readableDatabase.rawQuery("SELECT $ccols FROM contacts ORDER BY lastSeen DESC", null).use { c ->
            while (c.moveToNext()) out.add(readContact(c))
        }
        return out
    }

    fun contact(id: String): Contact? {
        var r: Contact? = null
        readableDatabase.rawQuery("SELECT $ccols FROM contacts WHERE peerId=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) r = readContact(c)
        }
        return r
    }

    fun setPub(peer: String, pub: String) {
        writableDatabase.execSQL("UPDATE contacts SET pub=? WHERE peerId=?", arrayOf<Any>(pub, peer))
    }

    fun setReq(peer: String, v: Boolean) {
        writableDatabase.execSQL("UPDATE contacts SET req=? WHERE peerId=?", arrayOf<Any>(if (v) 1 else 0, peer))
    }

    fun setNick(peer: String, nick: String) {
        writableDatabase.execSQL("UPDATE contacts SET nick=? WHERE peerId=?", arrayOf<Any>(nick, peer))
    }

    fun unreadMsgs(peer: String, limit: Int): ArrayList<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.rawQuery(
            "SELECT $cols FROM msgs WHERE peerId=? AND mine=0 AND unread=1 ORDER BY ts DESC LIMIT " + limit, arrayOf(peer)
        ).use { c ->
            while (c.moveToNext()) out.add(readMsg(c))
        }
        return out
    }

    fun kbAdd(q: String, a: String) {
        val v = ContentValues()
        v.put("q", q)
        v.put("a", a)
        writableDatabase.insert("kb", null, v)
    }

    fun kbCount(): Int {
        var n = 0
        readableDatabase.rawQuery("SELECT COUNT(*) FROM kb", null).use { c ->
            if (c.moveToFirst()) n = c.getInt(0)
        }
        return n
    }

    fun kbSearch(words: List<String>): ArrayList<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        if (words.isEmpty()) return out
        val cond = words.joinToString(" OR ") { "q LIKE ? OR a LIKE ?" }
        val args = ArrayList<String>()
        for (w in words) {
            args.add("%" + w + "%")
            args.add("%" + w + "%")
        }
        readableDatabase.rawQuery("SELECT q, a FROM kb WHERE " + cond + " LIMIT 300", args.toTypedArray()).use { c ->
            while (c.moveToNext()) out.add(Pair(c.getString(0) ?: "", c.getString(1) ?: ""))
        }
        return out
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

    // ---- status ----

    private fun readStatus(c: Cursor) = Status(
        c.getLong(0), c.getString(2) ?: "", c.getInt(1) == 1, c.getInt(3), c.getString(4) ?: "",
        c.getString(5), c.getLong(6), c.getInt(7) == 1
    )

    private val scols = "id, mine, peerId, kind, body, path, ts, seen"

    private fun putStatus(s: Status): ContentValues {
        val v = ContentValues()
        v.put("id", s.id)
        v.put("mine", if (s.mine) 1 else 0)
        v.put("peerId", s.peerId)
        v.put("kind", s.kind)
        v.put("body", s.body)
        v.put("path", s.path)
        v.put("ts", s.ts)
        v.put("seen", if (s.seen) 1 else 0)
        return v
    }

    fun saveStatus(s: Status) {
        writableDatabase.insertWithOnConflict("status", null, putStatus(s), SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun saveStatusIfNew(s: Status) {
        writableDatabase.insertWithOnConflict("status", null, putStatus(s), SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun purgeStatuses(before: Long): ArrayList<String> {
        val paths = ArrayList<String>()
        readableDatabase.rawQuery("SELECT path FROM status WHERE ts<? AND path IS NOT NULL", arrayOf(before.toString())).use { c ->
            while (c.moveToNext()) paths.add(c.getString(0))
        }
        writableDatabase.delete("status", "ts<?", arrayOf(before.toString()))
        return paths
    }

    fun allStatuses(): ArrayList<Status> {
        val out = ArrayList<Status>()
        readableDatabase.rawQuery("SELECT $scols FROM status ORDER BY ts", null).use { c ->
            while (c.moveToNext()) out.add(readStatus(c))
        }
        return out
    }

    fun statusesOf(peer: String): ArrayList<Status> {
        val out = ArrayList<Status>()
        readableDatabase.rawQuery("SELECT $scols FROM status WHERE peerId=? ORDER BY ts", arrayOf(peer)).use { c ->
            while (c.moveToNext()) out.add(readStatus(c))
        }
        return out
    }

    fun setStatusPath(id: Long, mine: Int, path: String) {
        writableDatabase.execSQL("UPDATE status SET path=? WHERE id=? AND mine=?", arrayOf<Any>(path, id, mine))
    }

    fun markStatusSeen(id: Long, mine: Int) {
        writableDatabase.execSQL("UPDATE status SET seen=1 WHERE id=? AND mine=?", arrayOf<Any>(id, mine))
    }

    fun deleteStatus(id: Long, mine: Int) {
        writableDatabase.delete("status", "id=? AND mine=?", arrayOf(id.toString(), mine.toString()))
    }

    fun statusSent(id: Long, peer: String): Boolean {
        var r = false
        readableDatabase.rawQuery("SELECT 1 FROM statusSent WHERE id=? AND peerId=?", arrayOf(id.toString(), peer)).use { c ->
            r = c.moveToFirst()
        }
        return r
    }

    fun markStatusSent(id: Long, peer: String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO statusSent(id, peerId) VALUES(?,?)", arrayOf<Any>(id, peer))
    }
}

// ======================= hub (lives as long as the app process) =======================

class LinkHandler : LinkEvents {
    lateinit var link: BtLink
    var peerId = ""
    var manual = false

    override fun onHello(id: String, name: String, pub: ByteArray, salt: ByteArray) {
        Hub.onHello(this, id, name, pub, salt)
    }

    override fun onMesh(bytes: ByteArray) {
        if (peerId.isNotEmpty()) Hub.onMesh(this, bytes)
    }

    override fun onVideo(jpeg: ByteArray, rot: Int) {
        if (peerId.isNotEmpty()) Hub.onVideo(this, jpeg, rot)
    }

    override fun onVideoState(on: Boolean) {
        if (peerId.isNotEmpty()) Hub.onVideoState(this, on)
    }

    override fun onAnnounce(bytes: ByteArray) {
        if (peerId.isNotEmpty()) Hub.onAnnounce(this, bytes)
    }

    override fun onText(id: Long, text: String, replyId: Long, replyText: String) {
        if (peerId.isNotEmpty()) Hub.onText(this, id, text, replyId, replyText)
    }

    override fun onTyping() {
        if (peerId.isNotEmpty()) Hub.onTyping(this)
    }

    override fun onReact(id: Long, emoji: String) {
        if (peerId.isNotEmpty()) Hub.onReact(this, id, emoji)
    }

    override fun onPhoto(bytes: ByteArray) {
        if (peerId.isNotEmpty()) Hub.onPhoto(this, bytes)
    }

    override fun onStatus(id: Long, ts: Long, kind: Int, text: String) {
        if (peerId.isNotEmpty()) Hub.onStatus(this, id, ts, kind, text)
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

    override fun onFileCancelled(id: Long) {
        if (peerId.isNotEmpty()) Hub.onFileCancelled(this, id)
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
    @Volatile var callVideo = false
    @Volatile var remoteVideoOn = false
    @Volatile private var callRejected = false

    fun newId(): Long = idGen.incrementAndGet()

    // ---- settings ----
    fun flag(key: String, def: Boolean = true): Boolean = prefs.getBoolean(key, def)

    fun setFlag(key: String, v: Boolean) {
        prefs.edit().putBoolean(key, v).apply()
    }

    fun settingString(key: String): String? = prefs.getString(key, null)

    fun setSettingString(key: String, v: String?) {
        if (v == null) prefs.edit().remove(key).apply() else prefs.edit().putString(key, v).apply()
    }

    // ---- call audio ----
    @Volatile var speakerOn = false
    private var wake: PowerManager.WakeLock? = null

    private fun audioMgr(): AudioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun setSpeaker(on: Boolean) {
        speakerOn = on
        if (callState == 3) {
            try { audioMgr().isSpeakerphoneOn = on } catch (_: Exception) { }
        }
    }

    private fun applyAudio(on: Boolean) {
        try {
            val a = audioMgr()
            if (on) {
                a.mode = AudioManager.MODE_IN_COMMUNICATION
                a.isSpeakerphoneOn = speakerOn
            } else {
                a.mode = AudioManager.MODE_NORMAL
                a.isSpeakerphoneOn = false
                speakerOn = false
            }
        } catch (_: Exception) {
        }
    }

    fun isMuted(): Boolean {
        val p = callPeer ?: return false
        return links[p]?.muted ?: false
    }

    fun startService(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 31 &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            val i = Intent(ctx, HubService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (_: Exception) {
        }
    }

    fun getStr(k: String, d: String): String = prefs.getString(k, d) ?: d

    fun putStr(k: String, v: String) {
        prefs.edit().putString(k, v).apply()
    }

    fun hasLink(peer: String): Boolean = links[peer]?.alive == true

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
        loadKeys()
        bt = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        Notif.init()
        try { purgeOldStatuses() } catch (_: Exception) { }
        try { ensureAi() } catch (_: Exception) { }
        try { Net.start() } catch (_: Throwable) { }
    }

    private val rnd = java.security.SecureRandom()
    private lateinit var myPriv: java.security.PrivateKey
    lateinit var myPubBytes: ByteArray

    private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)

    private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)

    private fun loadKeys() {
        val p = prefs.getString("ecPriv", null)
        val q = prefs.getString("ecPub", null)
        if (p != null && q != null) {
            try {
                myPriv = Crypto.privFrom(unb64(p))
                myPubBytes = unb64(q)
                return
            } catch (_: Exception) {
            }
        }
        val kp = Crypto.newKeyPair()
        myPriv = kp.private
        myPubBytes = kp.public.encoded
        prefs.edit().putString("ecPriv", b64(kp.private.encoded)).putString("ecPub", b64(myPubBytes)).apply()
    }

    private fun helloBytes(salt: ByteArray): ByteArray {
        val idb = myId.toByteArray(Charsets.UTF_8)
        var nb = myName.toByteArray(Charsets.UTF_8)
        if (nb.size > 60) nb = nb.copyOf(60)
        val bb = ByteBuffer.allocate(1 + 1 + idb.size + 1 + nb.size + 2 + myPubBytes.size + 16)
        bb.put(2.toByte())
        bb.put(idb.size.toByte())
        bb.put(idb)
        bb.put(nb.size.toByte())
        bb.put(nb)
        bb.putShort(myPubBytes.size.toShort())
        bb.put(myPubBytes)
        bb.put(salt)
        return bb.array()
    }

    fun setName(n: String) {
        myName = n
        prefs.edit().putString("name", n).apply()
        for (l in links.values) l.sendHello(helloBytes(l.salt))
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

    const val AI_ID = "fsa-ai"

    fun isOnline(peer: String): Boolean = peer == AI_ID || links[peer]?.alive == true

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
        val t3 = Thread { nearbyLoop() }
        t3.isDaemon = true
        t3.start()
        val t4 = Thread { meshLoop() }
        t4.isDaemon = true
        t4.start()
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
                    attachConn(BtConn(s), false)
                }
            } catch (e: Exception) {
                try { server?.close() } catch (_: Exception) { }
                Thread.sleep(3000)
            }
        }
    }

    private val kickLock = java.lang.Object()
    private val dialing = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val addrLocks = ConcurrentHashMap<String, Any>()

    /** Wakes the connection loops up right now (app opened, Bluetooth turned on, friend added). */
    fun kick() {
        synchronized(kickLock) { kickLock.notifyAll() }
        try { Net.dialAll() } catch (_: Throwable) { }
    }

    private fun waitKick(ms: Long) {
        synchronized(kickLock) {
            try { kickLock.wait(ms) } catch (_: InterruptedException) { }
        }
    }

    private fun dialAsync(d: BluetoothDevice, delayMs: Long) {
        val addr = d.address
        if (!dialing.add(addr)) return
        Thread {
            try {
                if (delayMs > 0) Thread.sleep(delayMs)
                if (!isConnectedTo(addr)) dial(d, false)
            } catch (_: Exception) {
            } finally {
                dialing.remove(addr)
            }
        }.start()
    }

    fun hasPlaceholders(): Boolean = db.contacts().any { it.address.isEmpty() && !it.blocked }

    /** Adds a friend by the ID shown on their phone; the app then looks for that phone. */
    fun addPlaceholder(id: String) {
        if (db.contact(id) == null) db.saveContact(Contact(id, id, "", System.currentTimeMillis()))
        ui?.onContactsChanged()
        kick()
        try { Net.dial(id, true) } catch (_: Throwable) { }
    }

    private fun dialLoop() {
        var first = true
        while (true) {
            if (first) {
                first = false
                waitKick(1500)
            } else {
                waitKick(8000)
            }
            if (!btReady()) continue
            val a = bt ?: continue
            for (c in db.contacts()) {
                if (links.containsKey(c.peerId)) continue
                if (c.address.isEmpty() || c.blocked) continue
                val d = try {
                    a.getRemoteDevice(c.address)
                } catch (e: Exception) {
                    continue
                }
                // both phones try; the one with the bigger ID waits a little so they do not collide
                dialAsync(d, if (myId < c.peerId) 0L else 3000L)
            }
        }
    }

    private fun isConnectedTo(address: String): Boolean =
        links.values.any { it.alive && it.address() == address }

    fun dial(d: BluetoothDevice, manual: Boolean): Boolean {
        val a = bt ?: return false
        synchronized(addrLocks.getOrPut(d.address) { Any() }) {
            if (isConnectedTo(d.address)) return true
            if (tryConnect(a, d, false, manual)) return true
            if (manual && tryConnect(a, d, true, manual)) return true
            Unit
        }
        return false
    }

    private fun tryConnect(a: BluetoothAdapter, d: BluetoothDevice, legacy: Boolean, manual: Boolean): Boolean {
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
            attachConn(BtConn(s), true, manual)
            return true
        } catch (e: Exception) {
            return false
        }
    }

    fun attachConn(s: Conn, outgoing: Boolean, manual: Boolean = false) {
        val h = LinkHandler()
        h.manual = manual
        val salt = ByteArray(16)
        rnd.nextBytes(salt)
        val l = BtLink(s, receivedDir(app), outgoing, helloBytes(salt), salt, h)
        h.link = l
        l.start()
    }

    private fun preferred(l: BtLink, peer: String): Boolean =
        if (l.outgoing) myId < peer else peer < myId

    fun onHello(h: LinkHandler, id: String, name: String, pub: ByteArray, salt: ByteArray) {
        if (h.link.secure) {
            // a later hello on an open link only changes the name
            if (h.peerId == id) {
                db.saveContact(Contact(id, name, h.link.address().ifEmpty { db.contact(id)?.address ?: "" }, System.currentTimeMillis()))
                ui?.onContactsChanged()
            }
            return
        }
        if (id.isEmpty() || id == myId) {
            h.link.close()
            return
        }
        val pubB64 = b64(pub)
        val c0 = db.contact(id)
        if (c0 != null && c0.pub.isNotEmpty() && c0.pub != pubB64) {
            ui?.onNote("Security code changed for " + c0.name + ". Connection refused. You can reset it from the chat menu.")
            h.link.close()
            return
        }
        if (c0 != null && c0.blocked) {
            h.link.close()
            return
        }
        if (h.link.outgoing && c0 == null && !h.manual && !flag("nearby", true) && !flag("tower", false)) {
            h.link.close()
            return
        }
        try {
            val shared = Crypto.sharedKey(myPriv, Crypto.pubFrom(pub))
            val iAmLow = myId < id
            val lowSalt = if (iAmLow) h.link.salt else salt
            val highSalt = if (iAmLow) salt else h.link.salt
            val base = Crypto.sha256(shared, lowSalt, highSalt)
            val kLH = Crypto.sha256(base, byteArrayOf(1))
            val kHL = Crypto.sha256(base, byteArrayOf(2))
            h.link.enableCrypto(if (iAmLow) kLH else kHL, if (iAmLow) kHL else kLH)
        } catch (e: Exception) {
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
        val addr = h.link.address().ifEmpty { c0?.address ?: "" }
        db.saveContact(Contact(id, name, addr, System.currentTimeMillis()))
        if (c0 == null || c0.pub.isEmpty()) db.setPub(id, pubB64)
        if (c0 == null && !h.manual && !h.link.isBonded()) db.setReq(id, true)
        val link = h.link
        flushPending(id)
        sendMyPhoto(link)
        sendAllStatusesTo(link, id)
        announceSelf()
        sendDirectoryTo(link)
        ui?.onContactsChanged()
        ui?.onMessagesChanged(id)
        HubService.refresh()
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
            HubService.refresh()
        }
    }

    // ---- messages ----

    fun onText(h: LinkHandler, id: Long, text: String, replyId: Long, replyText: String) {
        val m = Msg(id, false, text)
        m.peerId = h.peerId
        m.unread = true
        m.replyId = replyId
        m.replyText = replyText
        db.saveMsg(m)
        if (ui?.isViewing(h.peerId) == true) markRead(h.peerId)
        else if (db.contact(h.peerId)?.muted != true) Notif.message(h.peerId, db.contact(h.peerId)?.name ?: tr("New message"), text)
        ui?.onMessagesChanged(h.peerId)
    }

    fun onAck(h: LinkHandler, id: Long, status: Int) {
        db.setStatus(id, 1, status + 1)
        ui?.onMessagesChanged(h.peerId)
    }

    fun onFileStart(h: LinkHandler, id: Long, name: String, size: Long, kind: Int) {
        if (kind == 4) {
            statusFileIds.add(id)
            return
        }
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
        if (statusFileIds.remove(id)) {
            db.setStatusPath(id, 0, path)
            ui?.onStatusChanged()
            return
        }
        db.finishFile(id, 0, path)
        if (ui?.isViewing(h.peerId) == true) {
            markRead(h.peerId)
        } else {
            val fname = File(path).name
            val mime = mimeOf(fname)
            val preview = when {
                fname.startsWith("voice_") -> "\uD83C\uDFA4 Voice message"
                mime.startsWith("image/") -> "\uD83D\uDDBC Photo"
                mime.startsWith("video/") -> "\uD83C\uDFAC Video"
                else -> "\uD83D\uDCCE " + fname
            }
            if (db.contact(h.peerId)?.muted != true) Notif.message(h.peerId, db.contact(h.peerId)?.name ?: tr("New file"), preview)
        }
        ui?.onMessagesChanged(h.peerId)
    }

    fun onFileCancelled(h: LinkHandler, id: Long) {
        db.deleteMsg(id, 0)
        ui?.onMessagesChanged(h.peerId)
    }

    fun markRead(peer: String) {
        val ids = db.markRead(peer)
        if (peer != AI_ID) {
            for (i in ids) ackTo(peer, i, 2)
        }
    }

    fun snippet(m: Msg): String {
        val t = when {
            m.isFile && m.fileKind == 3 && m.fileName.startsWith("voice_") -> "\uD83C\uDFA4 " + tr("Voice message")
            m.isFile -> "\uD83D\uDCCE " + m.fileName
            else -> m.text
        }
        return if (t.length > 80) t.substring(0, 80) else t
    }

    fun ensureAi() {
        if (db.contact(AI_ID) == null) {
            db.saveContact(Contact(AI_ID, "FSA AI", "ai", System.currentTimeMillis()))
            db.setContactFlag(AI_ID, "pinned", true)
            val w = Msg(newId(), false, FsaAi.welcome(lang()))
            w.peerId = AI_ID
            w.unread = true
            db.saveMsg(w)
        }
    }

    fun kbBest(low: String): String? {
        val ws = low.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }.distinct().take(6)
        if (ws.isEmpty()) return null
        val rows = db.kbSearch(ws)
        var best: String? = null
        var bestScore = 0
        for ((q, a) in rows) {
            val ql = q.lowercase()
            val al = a.lowercase()
            var sc = 0
            var keyHits = 0
            for (w in ws) {
                if (ql.contains(w)) {
                    sc += 3
                    keyHits++
                }
                if (al.contains(w)) sc += 1
            }
            if (keyHits < minOf(2, ws.size)) continue
            if (sc > bestScore) {
                bestScore = sc
                best = a
            }
        }
        val r = best ?: return null
        if (bestScore < 3) return null
        return if (r.length > 700) r.substring(0, 700) + "\u2026" else r
    }

    /** Reads a text file: lines like "question | answer", or paragraphs separated by blank lines. */
    fun kbImport(uri: Uri): Int {
        val ins = app.contentResolver.openInputStream(uri) ?: return 0
        val text = ins.use { String(it.readBytes(), Charsets.UTF_8) }
        var n = 0
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            for (para in text.split(Regex("\\r?\\n\\s*\\r?\\n"))) {
                val t = para.trim()
                if (t.isEmpty()) continue
                var handled = false
                for (line in t.lines()) {
                    val idx = line.indexOf('|')
                    if (idx > 0 && idx < line.length - 1) {
                        db.kbAdd(line.substring(0, idx).trim(), line.substring(idx + 1).trim())
                        n++
                        handled = true
                    }
                }
                if (!handled) {
                    db.kbAdd(t.take(120), t)
                    n++
                }
            }
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        return n
    }

    @Volatile var lastThing: Things.Thing? = null
    @Volatile var aiThinking = false
    @Volatile var aiStage = ""

    private fun aiPost(r: Msg) {
        aiThinking = false
        aiStage = ""
        db.saveMsg(r)
        if (ui?.isViewing(AI_ID) == true) markRead(AI_ID)
        else if (!flag("tower", false)) {
            val label = if (r.isFile) "\uD83D\uDDBC " + tr("Picture") else r.text
            Notif.message(AI_ID, "FSA AI", label)
        }
        ui?.onContactsChanged()
        ui?.onMessagesChanged(AI_ID)
    }

    private fun aiText(t: String) {
        val r = Msg(newId(), false, t)
        r.peerId = AI_ID
        r.unread = true
        aiPost(r)
    }

    fun aiSay(t: String) = aiText(t)

    private fun aiImage(bmp: Bitmap) {
        val dir = receivedDir(app)
        dir.mkdirs()
        val f = File(dir, "ai_" + System.currentTimeMillis() + ".jpg")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bmp.recycle()
        val im = Msg(newId(), false, "")
        im.peerId = AI_ID
        im.isFile = true
        im.fileName = "FSA-AI-picture.jpg"
        im.fileSize = f.length()
        im.fileKind = 1
        im.progress = 100
        im.path = f.absolutePath
        im.unread = true
        aiPost(im)
    }

    private fun aiChat(text: String, reply: Msg?) {
        val m = Msg(newId(), true, text)
        m.peerId = AI_ID
        m.status = 3
        if (reply != null) {
            m.replyId = reply.id
            m.replyText = snippet(reply)
        }
        db.saveMsg(m)
        ui?.onMessagesChanged(AI_ID)
        Thread {
            try {
                ui?.onTyping(AI_ID)
                aiThinking = true
                ui?.onMessagesChanged(AI_ID)
                val low = text.trim().lowercase()
                val rm = RomanUrdu.normalize(low)
                val hasUrdu = text.any { it in '\u0600'..'\u06FF' }
                val ur0 = rm != null || hasUrdu
                Thread.sleep(300L)
                val learn = Regex("^(learn|teach|سیکھو|یاد رکھو)\\s*[:：]\\s*(.+?)\\s*(=>|=|\\|)\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(text.trim())
                if (learn != null) {
                    db.kbAdd(learn.groupValues[2].trim(), learn.groupValues[4].trim())
                    aiText(if (ur0) "سیکھ لیا! اب مجھے " + db.kbCount() + " چیزیں یاد ہیں جو آپ نے سکھائیں۔" else "Learned! I now remember " + db.kbCount() + " things you taught me.")
                    return@Thread
                }
                val xt = Xlate.parse(text, low)
                if (xt != null) {
                    if (xt.second.isBlank()) {
                        aiText(if (ur0) "اس طرح لکھیں: translate to urdu: Hello how are you\nیا: اردو ترجمہ: Good morning" else "Write it like this: translate to urdu: Hello how are you")
                    } else {
                        Xlate.translate(xt.second, xt.first.code) { res, err ->
                            if (res != null) aiText((if (ur0) xt.first.ur else xt.first.en) + ":\n" + res)
                            else aiText(if (ur0) (when (err) {
                                "Network is unstable. I saved the language pack and will download and install it by myself when the network is back." -> "نیٹ ورک مستحکم نہیں۔ میں نے زبان کا پیک اپنی قطار میں رکھ لیا ہے اور نیٹ آتے ہی خود ڈاؤن لوڈ کر کے انسٹال کر لوں گا۔"
                                "Could not detect the language of this text." -> "متن کی زبان پہچان نہیں سکا۔"
                                "This language is not supported offline." -> "یہ زبان آف لائن سپورٹ نہیں۔"
                                else -> "ترجمہ نہیں ہو سکا۔"
                            }) else (err ?: "Translation failed."))
                        }
                    }
                    return@Thread
                }

                val netWord = low.contains("internet") || low.contains("انٹرنیٹ") || low.contains("online")
                val statusAsk = low == "status" || low.contains("internet status") || low.contains("online status") || low.contains("learning status") ||
                    low.contains("are you online") || low.contains("سٹیٹس") ||
                    (netWord && listOf("status", "halat", "حالت", "learning", "collect", "data le", "data jama", "جمع", "حاصل", "سیکھ", "le rahe", "لے رہ").any { low.contains(it) })
                if (statusAsk) {
                    val on = Xlate.online()
                    val lr = Learner.learned()
                    val ai = OnlineAi.enabled()
                    val al = Learner.enabled()
                    val busy = Learner.running
                    aiText(
                        if (ur0) "\uD83C\uDF10 انٹرنیٹ: " + (if (on) "جڑا ہوا ہے" else "نہیں جڑا") + "\n\uD83E\uDDE0 آن لائن AI: " + (if (ai) "آن" else "آف") +
                            "\n\uD83D\uDCDA خودکار سیکھنا: " + (if (al) "آن" else "آف") + (if (busy) " (ابھی نیٹ سے سیکھ رہا ہوں)" else "") +
                            "\nسیکھے ہوئے موضوعات: " + lr + " / " + Learner.TOPICS.size + "\nمحفوظ جوابات: " + db.kbCount()
                        else "\uD83C\uDF10 Internet: " + (if (on) "connected" else "not connected") + "\n\uD83E\uDDE0 Online AI: " + (if (ai) "on" else "off") +
                            "\n\uD83D\uDCDA Auto-learn: " + (if (al) "on" else "off") + (if (busy) " (learning from the internet right now)" else "") +
                            "\nLearned topics: " + lr + " / " + Learner.TOPICS.size + "\nSaved answers: " + db.kbCount()
                    )
                    return@Thread
                }

                // understand which language the person is writing in, and answer in the same language
                var userLang = "en"
                var q = text
                var engUr = false
                if (rm != null) {
                    userLang = "ur"
                    q = rm
                    engUr = true
                } else if (hasUrdu) {
                    val d = AiLang.detect(text, "ur")
                    if (d == "ur" || d == "und") {
                        userLang = "ur"
                        engUr = true
                    } else {
                        userLang = d
                        val t = AiLang.toEnglish(text, d)
                        if (t != null) q = t
                    }
                } else if (text.trim().length >= 12) {
                    val d = AiLang.detect(text, "en")
                    if (d != "en" && d != "und") {
                        val t = AiLang.toEnglish(text, d)
                        if (t != null) {
                            userLang = d
                            q = t
                        }
                    }
                }
                val ql = q.lowercase()
                val tokens = ql.split(Regex("[^a-z]+")).toSet()
                var ansUr = engUr
                var inUserLang = false
                var fromNet = false
                var ans: String? = Kb2.answer(ql, q, engUr)
                if (ans == null) ans = FsaAi.tryAnswer(q, if (engUr) "ur" else "en", app) { kbBest(it) }
                if (ans == null) {
                    var th = Things.find(ql)
                    if (th == null && (tokens.contains("it") || tokens.contains("this") || tokens.contains("that") || tokens.contains("its") || ql.contains("اس") || ql.contains("یہ"))) th = lastThing
                    if (th != null) {
                        lastThing = th
                        ans = Things.answer(th, ql, engUr)
                    }
                }
                if (ans == null && Xlate.online()) {
                    aiStage = "net"
                    ui?.onMessagesChanged(AI_ID)
                    val simple = Wiki.isSimple(q)
                    var llm: String? = null
                    if (!simple) llm = OnlineAi.ask(text)
                    if (llm == null) {
                        val wl = if (hasUrdu && userLang == "ur") "ur" else "en"
                        val w = Wiki.answer(q, wl)
                        if (w != null) {
                            ans = w
                            ansUr = wl == "ur"
                            try {
                                db.kbAdd(Wiki.topic(q), w)
                            } catch (e: Exception) {
                            }
                        }
                    }
                    if (ans == null && llm == null && simple) llm = OnlineAi.ask(text)
                    if (llm != null) {
                        ans = llm
                        inUserLang = true
                        fromNet = true
                        try {
                            db.kbAdd(low.replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim().take(120), llm)
                        } catch (e: Exception) {
                        }
                    }
                }
                var out = ans ?: FsaAi.fallback(engUr)
                if (ans == null) ansUr = engUr
                if (fromNet && !flag("online_notice", false)) {
                    setFlag("online_notice", true)
                    aiText(if (ur0) "\u2139\uFE0F آن لائن AI آن ہے: جو بات مجھے نہیں آتی وہ سوال میں ایک مفت آن لائن AI سروس (text.pollinations.ai) کو بھیج کر جواب لیتا اور محفوظ کر لیتا ہوں۔ بند کرنے کے لیے 🌐 والا بٹن دبائیں۔" else "\u2139\uFE0F Online AI is on: when I do not know something, I send your question to a free online AI service (text.pollinations.ai) and save the answer. Tap the 🌐 chip to turn it off.")
                }
                if (!inUserLang && !ansUr && userLang != "en") {
                    val tr = AiLang.fromEnglish(out, userLang)
                    if (tr != null) out = tr
                    else out = out + (if (userLang == "ur") "\n\n(اردو جواب کے لیے 📚 لائبریریز میں اردو کا پیک انسٹال کریں)" else "\n\n(Install this language in 📚 Libraries to get answers in your language.)")
                }
                if (fromNet) out = out + "\n\n\uD83C\uDF10 online"
                aiText(out)
            } catch (_: Exception) {
            } finally {
                aiStage = ""
                if (aiThinking) {
                    aiThinking = false
                    ui?.onMessagesChanged(AI_ID)
                }
            }
        }.start()
    }

    fun sendText(peer: String, text: String, reply: Msg? = null) {
        if (peer == AI_ID) {
            aiChat(text, reply)
            return
        }
        val m = Msg(newId(), true, text)
        m.peerId = peer
        m.status = 0
        if (reply != null) {
            m.replyId = reply.id
            m.replyText = snippet(reply)
        }
        db.saveMsg(m)
        val l = links[peer]
        if (l != null && l.alive) {
            if (m.replyId != 0L) l.sendTextReply(m.id, text, m.replyId, m.replyText) else l.sendText(m.id, text)
            db.setStatus(m.id, 1, 1)
        } else if (meshReachable(peer) && sendMeshText(peer, m)) {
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
        if (peer == AI_ID) {
            ui?.onNote("FSA AI understands text messages only.")
            return
        }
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
                sendPrepared(l, peer, id, dest, name, kind)
            } catch (e: Exception) {
                ui?.onNote("Could not send: ${e.message}")
            }
        }.start()
    }

    /** For files the app made itself (camera, voice messages). */
    fun sendLocalFile(peer: String, file: File, name: String, kind: Int) {
        if (peer == AI_ID) {
            ui?.onNote("FSA AI understands text messages only.")
            return
        }
        val l = links[peer]
        if (l == null || !l.alive) {
            ui?.onNote("Contact is offline. Files can only be sent while connected.")
            return
        }
        Thread {
            try {
                sendPrepared(l, peer, newId(), file, name, kind)
            } catch (e: Exception) {
                ui?.onNote("Could not send: ${e.message}")
            }
        }.start()
    }

    private fun sendPrepared(l: BtLink, peer: String, id: Long, file: File, name: String, kind: Int) {
        val size = file.length()
        val m = Msg(id, true, "")
        m.peerId = peer
        m.isFile = true
        m.fileName = name
        m.fileSize = size
        m.fileKind = kind
        m.progress = 0
        m.path = file.absolutePath
        m.status = 1
        db.saveMsg(m)
        ui?.onMessagesChanged(peer)
        l.sendFile(id, name, size, kind, FileInputStream(file)) { pct ->
            db.setProgress(id, 1, pct)
            ui?.onMessagesChanged(peer)
        }
    }

    fun cancelSend(m: Msg) {
        links[m.peerId]?.cancelFile(m.id)
        deleteMessage(m)
    }

    // ---- nearby discovery: find phones that run BT Chat without pairing ----
    private val failedAt = ConcurrentHashMap<String, Long>()
    @Volatile private var scanning = false

    fun hasScanPerm(): Boolean =
        if (Build.VERSION.SDK_INT >= 31)
            app.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        else
            app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun canScan(): Boolean {
        val a = bt ?: return false
        return a.isEnabled && hasScanPerm()
    }

    private fun looksLikePhone(d: BluetoothDevice): Boolean {
        val c = try { d.bluetoothClass } catch (e: Exception) { null } ?: return true
        val major = c.majorDeviceClass
        return major == android.bluetooth.BluetoothClass.Device.Major.PHONE ||
            major == android.bluetooth.BluetoothClass.Device.Major.UNCATEGORIZED
    }

    /** Looks around for about 12 seconds and returns phones that are not connected yet. Run on a background thread. */
    fun scanOnce(): List<BluetoothDevice> {
        val a = bt ?: return emptyList()
        if (!canScan() || scanning) return emptyList()
        scanning = true
        val found = java.util.Collections.synchronizedList(ArrayList<BluetoothDevice>())
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == BluetoothDevice.ACTION_FOUND) {
                    val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (d != null && found.none { it.address == d.address }) found.add(d)
                }
            }
        }
        try {
            app.registerReceiver(r, IntentFilter(BluetoothDevice.ACTION_FOUND))
            a.startDiscovery()
            Thread.sleep(12500)
        } catch (_: Exception) {
        } finally {
            try { a.cancelDiscovery() } catch (_: Exception) { }
            try { app.unregisterReceiver(r) } catch (_: Exception) { }
            scanning = false
        }
        return ArrayList(found).filter { looksLikePhone(it) && !isConnectedTo(it.address) }
    }

    private fun nearbyLoop() {
        var first = true
        while (true) {
            if (first) {
                first = false
                waitKick(4000)
            } else {
                waitKick(if (hasPlaceholders()) 15000L else 40000L)
            }
            val searching = hasPlaceholders()
            if (!(flag("nearby", true) || searching) || !btReady() || !canScan()) continue
            val window = if (searching) 60000L else 10 * 60 * 1000L
            var tries = 0
            for (d in scanOnce()) {
                if (tries >= 5) break
                val addr = d.address
                val last = failedAt[addr] ?: 0L
                if (System.currentTimeMillis() - last < window) continue
                tries++
                if (!dial(d, false)) failedAt[addr] = System.currentTimeMillis()
            }
        }
    }

    fun setReq(peer: String, v: Boolean) {
        db.setReq(peer, v)
        ui?.onContactsChanged()
    }

    // ---- app lock ----
    @Volatile var unlockedSession = false
    @Volatile var lastLeftAt = 0L

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun hashPin(pin: String, salt: ByteArray): ByteArray {
        val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt, 20000, 256)
        return javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
    }

    fun hasPin(): Boolean = prefs.contains("pinHash")

    fun pinLen(): Int = prefs.getInt("pinLen", 4)

    fun setPin(pin: String) {
        val salt = ByteArray(16)
        java.security.SecureRandom().nextBytes(salt)
        prefs.edit()
            .putString("pinSalt", hex(salt))
            .putString("pinHash", hex(hashPin(pin, salt)))
            .putInt("pinLen", pin.length)
            .apply()
    }

    fun checkPin(pin: String): Boolean {
        val s = prefs.getString("pinSalt", null) ?: return false
        val h = prefs.getString("pinHash", null) ?: return false
        return java.security.MessageDigest.isEqual(unhex(h), hashPin(pin, unhex(s)))
    }

    fun clearPin() {
        prefs.edit().remove("pinSalt").remove("pinHash").remove("pinLen").apply()
    }

    // ---- mesh network (end-to-end encrypted messages that hop through other phones) ----
    val directory = ConcurrentHashMap<String, MeshPeer>()
    private val lastSeq = ConcurrentHashMap<String, Long>()
    private val seenS = HashSet<Long>()
    private val seenQ = java.util.ArrayDeque<Long>()

    fun relayOn(): Boolean = flag("relay", true) || flag("tower", false)

    private fun firstSeen(pkt: Long): Boolean = synchronized(seenS) {
        if (!seenS.add(pkt)) {
            false
        } else {
            seenQ.add(pkt)
            if (seenQ.size > 2000) seenS.remove(seenQ.poll())
            true
        }
    }

    fun meshReachable(peer: String): Boolean {
        val p = directory[peer] ?: return false
        if (System.currentTimeMillis() - p.heardAt > 150000) return false
        val l = links[p.via] ?: return false
        return l.alive && l.secure
    }

    fun meshHops(peer: String): Int = directory[peer]?.hops ?: 0

    fun resetPub(peer: String) {
        db.setPub(peer, "")
    }

    fun addFromMesh(id: String) {
        val p = directory[id] ?: return
        db.saveContact(Contact(id, p.name, "", System.currentTimeMillis()))
        db.setPub(id, b64(p.pub))
        ui?.onContactsChanged()
    }

    fun safetyCode(peer: String): String {
        val c = db.contact(peer) ?: return ""
        if (c.pub.isEmpty()) return ""
        val a = myPubBytes
        val b = unb64(c.pub)
        val aFirst = b64(a) < c.pub
        val d = Crypto.sha256(if (aFirst) a else b, if (aFirst) b else a)
        val groups = ArrayList<String>()
        for (k in 0 until 6) {
            val v = ((d[k * 3].toInt() and 0xFF) shl 16) or ((d[k * 3 + 1].toInt() and 0xFF) shl 8) or (d[k * 3 + 2].toInt() and 0xFF)
            groups.add("%05d".format(v % 100000))
        }
        return groups.joinToString("  ")
    }

    private fun announceBytes(ttl: Int, hops: Int, seq: Long, id: String, name: String, pub: ByteArray): ByteArray {
        var nb = name.toByteArray(Charsets.UTF_8)
        if (nb.size > 60) nb = nb.copyOf(60)
        val bb = ByteBuffer.allocate(1 + 1 + 8 + 8 + 1 + nb.size + 2 + pub.size)
        bb.put(ttl.toByte())
        bb.put(hops.toByte())
        bb.putLong(seq)
        bb.putLong(id.toLongOrNull() ?: 0L)
        bb.put(nb.size.toByte())
        bb.put(nb)
        bb.putShort(pub.size.toShort())
        bb.put(pub)
        return bb.array()
    }

    fun announceSelf() {
        val b = announceBytes(12, 0, System.currentTimeMillis(), myId, myName, myPubBytes)
        for (l in links.values) {
            if (l.alive && l.secure) l.sendAnnounce(b)
        }
    }

    private fun sendDirectoryTo(l: BtLink) {
        if (!relayOn()) return
        val now = System.currentTimeMillis()
        for (p in directory.values) {
            if (now - p.heardAt < 150000) l.sendAnnounce(announceBytes(8, p.hops, p.seq, p.id, p.name, p.pub))
        }
    }

    fun onAnnounce(h: LinkHandler, d: ByteArray) {
        try {
            val bb = ByteBuffer.wrap(d)
            val ttl = bb.get().toInt() and 0xFF
            val hops = bb.get().toInt() and 0xFF
            val seq = bb.getLong()
            val idl = bb.getLong()
            val nl = bb.get().toInt() and 0xFF
            val nb = ByteArray(nl)
            bb.get(nb)
            val pl = bb.getShort().toInt() and 0xFFFF
            val pb = ByteArray(pl)
            bb.get(pb)
            val id = idl.toString()
            if (id == myId) return
            val last = lastSeq[id] ?: 0L
            if (seq <= last) return
            lastSeq[id] = seq
            val name = String(nb, Charsets.UTF_8)
            val c = db.contact(id)
            if (c != null && c.pub.isNotEmpty() && c.pub != b64(pb)) return
            directory[id] = MeshPeer(id, name, pb, System.currentTimeMillis(), hops + 1, h.peerId, seq)
            if (ttl > 1 && relayOn()) {
                val fwd = announceBytes(ttl - 1, hops + 1, seq, id, name, pb)
                for ((pid, l) in links) {
                    if (pid != h.peerId && l.alive && l.secure) l.sendAnnounce(fwd)
                }
            }
            flushPending(id)
            ui?.onContactsChanged()
        } catch (_: Exception) {
        }
    }

    private fun peerPubOf(peer: String): ByteArray? {
        val c = db.contact(peer)
        if (c != null && c.pub.isNotEmpty()) return unb64(c.pub)
        return directory[peer]?.pub
    }

    private fun meshKey(peerPub: ByteArray): ByteArray? = try {
        Crypto.sha256(Crypto.sharedKey(myPriv, Crypto.pubFrom(peerPub)), "mesh".toByteArray(Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    private fun routeFrame(dst: String, frame: ByteArray, incoming: String?): Boolean {
        val direct = links[dst]
        if (direct != null && direct.alive && direct.secure) {
            direct.sendMesh(frame)
            return true
        }
        val via = directory[dst]?.via
        val vl = if (via != null) links[via] else null
        if (vl != null && vl.alive && vl.secure && via != incoming) {
            vl.sendMesh(frame)
            return true
        }
        var sent = false
        for ((pid, l) in links) {
            if (pid != incoming && l.alive && l.secure) {
                l.sendMesh(frame)
                sent = true
            }
        }
        return sent
    }

    private fun sendMeshPacket(dst: String, kind: Int, inner: ByteArray): Boolean {
        try {
            val pub = peerPubOf(dst) ?: return false
            val key = meshKey(pub) ?: return false
            val src = myId.toLongOrNull() ?: return false
            val dl = dst.toLongOrNull() ?: return false
            val pkt = rnd.nextLong()
            val nonce = ByteArray(12)
            rnd.nextBytes(nonce)
            val aad = ByteBuffer.allocate(25).putLong(pkt).putLong(src).putLong(dl).put(kind.toByte()).array()
            val ct = Crypto.seal(key, nonce, aad, inner)
            val frame = ByteBuffer.allocate(8 + 8 + 8 + 1 + 1 + 12 + ct.size)
                .putLong(pkt).putLong(src).putLong(dl).put(12.toByte()).put(kind.toByte()).put(nonce).put(ct).array()
            firstSeen(pkt)
            return routeFrame(dst, frame, null)
        } catch (e: Exception) {
            return false
        }
    }

    private fun sendMeshText(peer: String, m: Msg): Boolean {
        val tb = m.text.toByteArray(Charsets.UTF_8)
        var rb = m.replyText.toByteArray(Charsets.UTF_8)
        if (rb.size > 400) rb = rb.copyOf(400)
        val inner = ByteBuffer.allocate(8 + 8 + 2 + rb.size + tb.size)
            .putLong(m.id).putLong(m.replyId).putShort(rb.size.toShort()).put(rb).put(tb).array()
        return sendMeshPacket(peer, 1, inner)
    }

    fun ackTo(peer: String, id: Long, status: Int) {
        val l = links[peer]
        if (l != null && l.alive && l.secure) {
            l.sendAck(id, status)
            return
        }
        sendMeshPacket(peer, 2, ByteBuffer.allocate(9).putLong(id).put(status.toByte()).array())
    }

    private fun flushPending(peer: String) {
        for (m in db.pendingText(peer)) {
            val l = links[peer]
            val ok: Boolean
            if (l != null && l.alive && l.secure) {
                if (m.replyId != 0L) l.sendTextReply(m.id, m.text, m.replyId, m.replyText) else l.sendText(m.id, m.text)
                ok = true
            } else if (meshReachable(peer)) {
                ok = sendMeshText(peer, m)
            } else {
                ok = false
            }
            if (ok) db.setStatus(m.id, 1, 1) else break
        }
        ui?.onMessagesChanged(peer)
    }

    fun onMesh(h: LinkHandler, d: ByteArray) {
        try {
            if (d.size < 38 + 16) return
            val bb = ByteBuffer.wrap(d)
            val pkt = bb.getLong()
            val src = bb.getLong()
            val dst = bb.getLong()
            val ttl = bb.get().toInt() and 0xFF
            val kind = bb.get().toInt() and 0xFF
            if (!firstSeen(pkt)) return
            val dstId = dst.toString()
            if (dstId == myId) {
                deliverMesh(src.toString(), pkt, kind, d)
                return
            }
            if (ttl <= 1 || !relayOn()) return
            val fwd = d.copyOf()
            fwd[24] = (ttl - 1).toByte()
            routeFrame(dstId, fwd, h.peerId)
        } catch (_: Exception) {
        }
    }

    private fun deliverMesh(src: String, pkt: Long, kind: Int, d: ByteArray) {
        val c = db.contact(src)
        if (c != null && c.blocked) return
        val pub = peerPubOf(src) ?: return
        val key = meshKey(pub) ?: return
        val nonce = d.copyOfRange(26, 38)
        val ct = d.copyOfRange(38, d.size)
        val aad = ByteBuffer.allocate(25).putLong(pkt).putLong(src.toLong()).putLong(myId.toLong()).put(kind.toByte()).array()
        val plain = Crypto.open(key, nonce, aad, ct) ?: return
        if (kind == 1) {
            if (plain.size < 18) return
            val bb = ByteBuffer.wrap(plain)
            val mid = bb.getLong()
            val rid = bb.getLong()
            val rl = bb.getShort().toInt() and 0xFFFF
            if (18 + rl > plain.size) return
            val rt = String(plain, 18, rl, Charsets.UTF_8)
            val tx = String(plain, 18 + rl, plain.size - 18 - rl, Charsets.UTF_8)
            if (c == null) {
                val mp = directory[src]
                db.saveContact(Contact(src, mp?.name ?: src, "", System.currentTimeMillis()))
                db.setPub(src, b64(pub))
                db.setReq(src, true)
            } else if (c.pub.isEmpty()) {
                db.setPub(src, b64(pub))
            }
            val m = Msg(mid, false, tx)
            m.peerId = src
            m.unread = true
            m.replyId = rid
            m.replyText = rt
            db.saveMsg(m)
            if (ui?.isViewing(src) == true) markRead(src)
            else if (db.contact(src)?.muted != true) Notif.message(src, db.contact(src)?.name ?: tr("New message"), tx)
            ackTo(src, mid, 1)
            ui?.onContactsChanged()
            ui?.onMessagesChanged(src)
        } else if (kind == 2) {
            if (plain.size < 9) return
            val bb = ByteBuffer.wrap(plain)
            val mid = bb.getLong()
            val st = bb.get().toInt()
            db.setStatus(mid, 1, st + 1)
            ui?.onMessagesChanged(src)
        }
    }

    private fun meshLoop() {
        while (true) {
            Thread.sleep(45000)
            try { announceSelf() } catch (_: Exception) { }
            val now = System.currentTimeMillis()
            for (p in directory.values) {
                if (now - p.heardAt > 300000) directory.remove(p.id)
            }
            ui?.onContactsChanged()
        }
    }

    // ---- language ----
    fun lang(): String = prefs.getString("lang", "en") ?: "en"

    fun tr(s: String): String = if (lang() == "ur") (I18n.ur[s] ?: s) else s

    // ---- contacts: block / mute / pin ----
    fun setContactFlag(peer: String, col: String, v: Boolean) {
        db.setContactFlag(peer, col, v)
        if (col == "blocked" && v) links[peer]?.close()
        ui?.onContactsChanged()
    }

    fun setNick(peer: String, nick: String) {
        db.setNick(peer, nick)
        ui?.onContactsChanged()
    }

    // ---- typing ----
    private val lastTypingSent = ConcurrentHashMap<String, Long>()

    fun sendTyping(peer: String) {
        val now = System.currentTimeMillis()
        val last = lastTypingSent[peer] ?: 0L
        if (now - last < 3000) return
        lastTypingSent[peer] = now
        links[peer]?.sendTyping()
    }

    fun onTyping(h: LinkHandler) {
        ui?.onTyping(h.peerId)
    }

    // ---- reactions ----
    fun react(peer: String, id: Long, emoji: String) {
        db.setReact(id, peer, 0, emoji)
        links[peer]?.sendReact(id, emoji)
        ui?.onMessagesChanged(peer)
    }

    fun onReact(h: LinkHandler, id: Long, emoji: String) {
        db.setReact(id, h.peerId, 1, emoji)
        ui?.onMessagesChanged(h.peerId)
    }

    // ---- profile photo ----
    fun myPhotoFile(): File = File(app.filesDir, "profile.jpg")

    fun photoFile(peer: String): File = File(File(app.filesDir, "photos"), peer + ".jpg")

    private fun sendMyPhoto(l: BtLink) {
        val f = myPhotoFile()
        if (f.exists() && f.length() > 0 && f.length() < 60000) {
            try { l.sendPhoto(f.readBytes()) } catch (_: Exception) { }
        }
    }

    fun onPhoto(h: LinkHandler, bytes: ByteArray) {
        try {
            File(app.filesDir, "photos").mkdirs()
            photoFile(h.peerId).writeBytes(bytes)
        } catch (_: Exception) {
        }
        ui?.onContactsChanged()
    }

    fun setMyPhoto(uri: Uri) {
        Thread {
            if (prepareImage(uri, 128, 85, true, myPhotoFile())) {
                for (l in links.values) sendMyPhoto(l)
                ui?.onContactsChanged()
            } else {
                ui?.onNote("Could not read this photo.")
            }
        }.start()
    }

    fun prepareImage(uri: Uri, maxSide: Int, quality: Int, square: Boolean, out: File): Boolean {
        try {
            val cr = app.contentResolver
            val o = BitmapFactory.Options()
            o.inJustDecodeBounds = true
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
            var s = 1
            while (o.outWidth / s > maxSide * 2 || o.outHeight / s > maxSide * 2) s *= 2
            val o2 = BitmapFactory.Options()
            o2.inSampleSize = s
            var bmp: Bitmap = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return false
            if (square) {
                val side = minOf(bmp.width, bmp.height)
                bmp = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
            }
            val k = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
            if (k < 1f) {
                bmp = Bitmap.createScaledBitmap(
                    bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true
                )
            }
            out.parentFile?.mkdirs()
            FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            return true
        } catch (e: Exception) {
            return false
        }
    }

    // ---- status (24 hours) ----
    private val statusFileIds = ConcurrentHashMap.newKeySet<Long>()
    private const val DAY = 24L * 3600L * 1000L

    fun purgeOldStatuses() {
        for (p in db.purgeStatuses(System.currentTimeMillis() - DAY)) {
            try { File(p).delete() } catch (_: Exception) { }
        }
    }

    private fun sendStatusTo(l: BtLink, peer: String, s: Status) {
        if (db.statusSent(s.id, peer)) return
        if (s.kind == 0) {
            db.markStatusSent(s.id, peer)
            l.sendStatus(s.id, s.ts, 0, s.body)
        } else {
            val p = s.path ?: return
            val f = File(p)
            if (!f.exists()) return
            l.sendStatus(s.id, s.ts, 1, "")
            Thread {
                try {
                    l.sendFile(s.id, f.name, f.length(), 4, FileInputStream(f)) { pct ->
                        if (pct >= 100) db.markStatusSent(s.id, peer)
                    }
                } catch (_: Exception) {
                }
            }.start()
        }
    }

    private fun sendAllStatusesTo(l: BtLink, peer: String) {
        val now = System.currentTimeMillis()
        for (s in db.statusesOf(myId)) {
            if (now - s.ts < DAY) sendStatusTo(l, peer, s)
        }
    }

    fun postTextStatus(text: String) {
        val s = Status(newId(), myId, true, 0, text, null, System.currentTimeMillis(), true)
        db.saveStatus(s)
        for ((peer, l) in links) {
            if (l.alive) sendStatusTo(l, peer, s)
        }
        ui?.onStatusChanged()
    }

    fun postImageStatus(uri: Uri) {
        Thread {
            val id = newId()
            val dir = receivedDir(app)
            dir.mkdirs()
            val f = File(dir, "status_" + id + ".jpg")
            if (!prepareImage(uri, 1080, 80, false, f)) {
                ui?.onNote("Could not read this photo.")
                return@Thread
            }
            val s = Status(id, myId, true, 1, "", f.absolutePath, System.currentTimeMillis(), true)
            db.saveStatus(s)
            for ((peer, l) in links) {
                if (l.alive) sendStatusTo(l, peer, s)
            }
            ui?.onStatusChanged()
        }.start()
    }

    fun deleteMyStatus(s: Status) {
        db.deleteStatus(s.id, 1)
        val p = s.path
        if (p != null) {
            try { File(p).delete() } catch (_: Exception) { }
        }
        ui?.onStatusChanged()
    }

    fun onStatus(h: LinkHandler, id: Long, ts: Long, kind: Int, text: String) {
        if (System.currentTimeMillis() - ts > DAY) return
        db.saveStatusIfNew(Status(id, h.peerId, false, kind, text, null, ts, false))
        ui?.onStatusChanged()
    }

    // ---- forward ----
    fun forward(m: Msg, peer: String) {
        if (!m.isFile) {
            sendText(peer, m.text)
            return
        }
        val p = m.path ?: return
        Thread {
            try {
                val src = File(p)
                val dst = File(src.parentFile, "fwd_" + System.currentTimeMillis() + "_" + m.fileName)
                src.copyTo(dst, overwrite = true)
                sendLocalFile(peer, dst, m.fileName, m.fileKind)
            } catch (e: Exception) {
                ui?.onNote("Could not forward: " + e.message)
            }
        }.start()
    }

    // ---- call quality (called about once a second during a call) ----
    fun callQuality(): Int {
        val p = callPeer ?: return 0
        val n = links[p]?.sampleAudioFrames() ?: 0
        return if (n >= 20) 3 else if (n >= 12) 2 else 1
    }

    // ---- backup / restore ----
    fun exportBackup(): String {
        val tmp = File(app.cacheDir, "btchat-backup.zip")
        java.util.zip.ZipOutputStream(FileOutputStream(tmp)).use { z ->
            fun add(name: String, f: File) {
                if (!f.exists() || !f.isFile) return
                z.putNextEntry(java.util.zip.ZipEntry(name))
                FileInputStream(f).use { it.copyTo(z) }
                z.closeEntry()
            }
            add("btchat.db", app.getDatabasePath("btchat.db"))
            z.putNextEntry(java.util.zip.ZipEntry("meta.txt"))
            z.write((myId + "\n" + myName + "\n").toByteArray(Charsets.UTF_8))
            z.closeEntry()
            add("profile.jpg", myPhotoFile())
            receivedDir(app).listFiles()?.forEach { add("files/" + it.name, it) }
            File(app.filesDir, "photos").listFiles()?.forEach { add("photos/" + it.name, it) }
        }
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HHmm", java.util.Locale.US).format(java.util.Date())
        val name = "BTChat-backup-" + stamp + ".zip"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues()
            cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download")
            val u = app.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IOException("cannot create backup file")
            val o = app.contentResolver.openOutputStream(u) ?: throw IOException("cannot write backup file")
            o.use { out -> FileInputStream(tmp).use { it.copyTo(out) } }
            tmp.delete()
            return name
        }
        val dest = File(app.getExternalFilesDir(null) ?: app.filesDir, name)
        tmp.copyTo(dest, overwrite = true)
        tmp.delete()
        return dest.absolutePath
    }

    fun restoreBackup(uri: Uri): String? {
        try {
            val dir = receivedDir(app)
            dir.mkdirs()
            val photos = File(app.filesDir, "photos")
            photos.mkdirs()
            var newId: String? = null
            var newName: String? = null
            var gotDb = false
            val dbTmp = File(app.cacheDir, "restore.db")
            val ins = app.contentResolver.openInputStream(uri) ?: return "Cannot open this file."
            java.util.zip.ZipInputStream(ins).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val n = e.name
                    val base = File(n).name
                    if (n == "btchat.db") {
                        FileOutputStream(dbTmp).use { z.copyTo(it) }
                        gotDb = true
                    } else if (n == "meta.txt") {
                        val parts = String(z.readBytes(), Charsets.UTF_8).split("\n")
                        if (parts.size >= 2) {
                            newId = parts[0]
                            newName = parts[1]
                        }
                    } else if (n == "profile.jpg") {
                        FileOutputStream(myPhotoFile()).use { z.copyTo(it) }
                    } else if (n.startsWith("files/")) {
                        FileOutputStream(File(dir, base)).use { z.copyTo(it) }
                    } else if (n.startsWith("photos/")) {
                        FileOutputStream(File(photos, base)).use { z.copyTo(it) }
                    }
                    z.closeEntry()
                }
            }
            if (!gotDb) return "This is not a BT Chat backup."
            for (l in links.values) l.close()
            db.close()
            val dest = app.getDatabasePath("btchat.db")
            dbTmp.copyTo(dest, overwrite = true)
            File(dest.path + "-journal").delete()
            db = Db(app)
            val id2 = newId
            if (id2 != null && id2.isNotEmpty()) {
                myId = id2
                prefs.edit().putString("id", id2).apply()
            }
            val nm2 = newName
            if (nm2 != null && nm2.isNotEmpty()) {
                myName = nm2
                prefs.edit().putString("name", nm2).apply()
            }
            ui?.onContactsChanged()
            return null
        } catch (e: Exception) {
            return "Restore failed: " + e.message
        }
    }

    // ---- calls ----

    fun call(peer: String, video: Boolean = false): Boolean {
        if (callState != 0) return false
        val l = links[peer] ?: return false
        callVideo = video
        l.requestCall(video)
        return true
    }

    fun sendVideo(jpeg: ByteArray, rot: Int) {
        if (callState != 3 || !callVideo) return
        val p = callPeer ?: return
        links[p]?.sendVideoFrame(jpeg, rot)
    }

    fun setLocalVideo(on: Boolean) {
        val p = callPeer ?: return
        links[p]?.sendVideoState(on)
    }

    fun onVideo(h: LinkHandler, jpeg: ByteArray, rot: Int) {
        if (callPeer == h.peerId) ui?.onVideoFrame(jpeg, rot)
    }

    fun onVideoState(h: LinkHandler, on: Boolean) {
        if (callPeer == h.peerId) {
            remoteVideoOn = on
            ui?.onCallStateChanged()
        }
    }

    fun acceptCall() {
        val p = callPeer ?: return
        links[p]?.accept()
    }

    fun hangup() {
        val p = callPeer ?: return
        if (callState == 2) callRejected = true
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
        var active = false
        synchronized(lock) {
            if (st == 1) {
                callPeer = h.peerId
                callState = 1
                callOutgoing = true
                callConnectedAt = 0L
                callRejected = false
                callVideo = h.link.videoCall
            } else if (st == 2) {
                val cp = callPeer
                if (cp != null && cp != h.peerId) {
                    reject = true
                } else {
                    callPeer = h.peerId
                    callState = 2
                    callOutgoing = false
                    callConnectedAt = 0L
                    callRejected = false
                    callVideo = h.link.videoCall
                }
            } else if (st == 3) {
                callState = 3
                callConnectedAt = System.currentTimeMillis()
                remoteVideoOn = callVideo
            } else {
                if (callPeer == h.peerId) {
                    active = true
                    finishCall()
                }
            }
            Unit
        }
        if (reject) {
            h.link.endCall()
            return
        }
        val name = db.contact(h.peerId)?.name ?: "Unknown"
        when (st) {
            1 -> Ringer.startRingback()
            2 -> {
                Ringer.startRinging()
                if (ui == null) Notif.incomingCall(h.peerId, name)
            }
            3 -> {
                Ringer.stop()
                applyAudio(true)
                try {
                    val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                    val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "btchat:call")
                    w.acquire(4 * 60 * 60 * 1000L)
                    wake = w
                } catch (_: Exception) {
                }
                HubService.instance?.callMode(true)
                Notif.ongoingCall(name)
            }
            else -> {
                if (active) {
                    Ringer.stop()
                    Notif.cancelCall()
                    applyAudio(false)
                    try { wake?.release() } catch (_: Exception) { }
                    wake = null
                    HubService.instance?.callMode(false)
                }
            }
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
            val dir = if (callOutgoing) 1 else 2
            db.addCall(p, name, dir, now, 0)
            if (dir == 2 && !callRejected) Notif.missedCall(name)
        }
        callPeer = null
        callState = 0
        callConnectedAt = 0L
        callRejected = false
        callVideo = false
        remoteVideoOn = false
        ui?.onCallsChanged()
    }
}



// ======================= FSA AI library of things (facts + picture cards) =======================

object Things {
    class Thing(val key: String, val emoji: String, val ur: String, val kind: String, val color: String, val home: String, val fact: String)

    private val DATA = """
lion|🦁|شیر|big cat (mammal)|golden-brown|African savannas and the Gir forest in India|Lions live in groups called prides and the male has a mane.
tiger|🐯|ببر|big cat (mammal)|orange with black stripes|forests of Asia|Every tiger has a unique stripe pattern.
elephant|🐘|ہاتھی|largest land animal|gray|Africa and Asia|An elephant can weigh up to 6 tonnes and uses its trunk like a hand.
camel|🐫|اونٹ|desert mammal|light brown|deserts of Asia and Africa|A camel can go many days without water and stores fat in its hump.
horse|🐴|گھوڑا|mammal|brown, black or white|farms and grasslands worldwide|Horses can run about 55 km/h.
cow|🐄|گائے|farm mammal|black, white or brown|farms worldwide|Cows give milk and have four stomach compartments.
goat|🐐|بکری|farm mammal|white, brown or black|hills and farms|Goats are good climbers and give milk and meat.
sheep|🐑|بھیڑ|farm mammal|white|farms and hills|Sheep give wool and milk.
dog|🐶|کتا|mammal (pet)|many colors|homes worldwide|Dogs have an excellent sense of smell and are loyal companions.
cat|🐱|بلی|mammal (pet)|many colors|homes worldwide|Cats sleep about 12 to 16 hours a day.
rabbit|🐰|خرگوش|small mammal|white, brown or gray|fields and burrows|Rabbits have long ears and strong back legs for jumping.
monkey|🐵|بندر|primate|brown or gray|forests of Asia, Africa and the Americas|Monkeys are clever and live in groups.
bear|🐻|ریچھ|large mammal|brown or black|forests and mountains|Bears sleep through much of the winter.
wolf|🐺|بھیڑیا|wild canine|gray|forests and mountains|Wolves hunt in packs and howl to communicate.
fox|🦊|لومڑی|wild canine|orange-red|forests and fields|Foxes are clever and mostly hunt at night.
deer|🦌|ہرن|mammal|brown|forests and grasslands|Male deer grow antlers every year.
giraffe|🦒|زرافہ|tallest land animal|yellow with brown spots|African savannas|A giraffe can be about 5 metres tall.
zebra|🦓|زیبرا|mammal|black and white stripes|African grasslands|Every zebra has a unique stripe pattern.
crocodile|🐊|مگرمچھ|reptile|green-gray|rivers and swamps|Crocodiles can stay underwater for over an hour.
snake|🐍|سانپ|reptile with no legs|many colors|worldwide except cold regions|Snakes smell with their tongues.
frog|🐸|مینڈک|amphibian|green|ponds and wet places|Frogs start life as tadpoles in water.
fish|🐟|مچھلی|water animal|many colors|rivers, lakes and seas|Fish breathe underwater using gills.
shark|🦈|شارک|large fish|gray|oceans|Sharks have existed for over 400 million years.
whale|🐋|وہیل|largest sea mammal|blue-gray|oceans|The blue whale is the biggest animal known.
dolphin|🐬|ڈولفن|sea mammal|gray|oceans and some rivers|Dolphins are very intelligent and talk with clicks and whistles.
eagle|🦅|عقاب|bird of prey|brown and white|mountains and open country|Eagles can spot small prey from far away.
parrot|🦜|طوطا|bird|green or colorful|tropical forests|Some parrots can copy human speech.
peacock|🦚|مور|bird|blue and green|South Asia|Peacocks spread colorful feathers to attract mates.
owl|🦉|الو|night bird|brown|forests|Owls hunt at night and can turn their heads very far.
chicken|🐔|مرغی|farm bird|white, brown or red|farms|Hens lay eggs almost every day.
duck|🦆|بطخ|water bird|brown or white|ponds and rivers|Ducks have waterproof feathers.
butterfly|🦋|تتلی|insect|many colors|gardens and fields|Butterflies taste with their feet.
bee|🐝|شہد کی مکھی|insect|yellow and black|gardens and hives|Bees make honey and pollinate flowers.
ant|🐜|چیونٹی|insect|black or red|almost everywhere on land|Ants can carry many times their own weight.
spider|🕷️|مکڑی|arachnid with 8 legs|brown or black|worldwide|Spiders make silk to build webs.
scorpion|🦂|بچھو|arachnid with 8 legs|brown or black|deserts|Scorpions have a stinger on the tail.
turtle|🐢|کچھوا|reptile|green or brown|oceans, rivers and land|Some turtles live over 100 years.
penguin|🐧|پینگوئن|flightless bird|black and white|Antarctica and southern seas|Penguins swim very well but cannot fly.
panda|🐼|پانڈا|bear|black and white|bamboo forests of China|Pandas eat bamboo for most of the day.
kangaroo|🦘|کینگرو|marsupial|brown or gray|Australia|Kangaroos carry babies in a pouch and hop.
apple|🍎|سیب|fruit|red, green or yellow|orchards|Apples float because they are about a quarter air.
banana|🍌|کیلا|fruit|yellow|tropical regions|Bananas are rich in potassium.
mango|🥭|آم|fruit|yellow, orange or green|South Asia|Mango is called the king of fruits in South Asia.
orange|🍊|مالٹا|citrus fruit|orange|warm regions|Oranges are rich in vitamin C.
grapes|🍇|انگور|fruit|green or purple|vineyards|Raisins are dried grapes.
watermelon|🍉|تربوز|fruit|green outside and red inside|warm regions|Watermelon is about 92 percent water.
strawberry|🍓|اسٹرابیری|fruit|red|gardens|Strawberries carry their seeds on the outside.
pineapple|🍍|انناس|fruit|yellow|tropical regions|A pineapple takes about two years to grow.
lemon|🍋|لیموں|citrus fruit|yellow|warm regions|Lemons are very sour and rich in vitamin C.
tomato|🍅|ٹماٹر|fruit used as a vegetable|red|gardens and farms|Botanically a tomato is a fruit.
potato|🥔|آلو|vegetable|brown skin|farms worldwide|Potatoes grow underground.
onion|🧅|پیاز|vegetable|white, red or yellow|farms|Onions make your eyes water when cut.
carrot|🥕|گاجر|vegetable|orange|farms|Carrots contain vitamin A which is good for the eyes.
corn|🌽|مکئی|grain|yellow|farms|Corn grows in rows of kernels on a cob.
car|🚗|گاڑی|vehicle|many colors|roads|Cars usually have four wheels and run on petrol, diesel or electricity.
bus|🚌|بس|vehicle|many colors|roads|Buses carry many passengers.
train|🚆|ریل گاڑی|vehicle|many colors|railways|Trains run on tracks.
airplane|✈️|ہوائی جہاز|vehicle|white or silver|airports and the sky|Airplanes fly because their wings create lift.
ship|🚢|بحری جہاز|vehicle|many colors|seas and oceans|Ships carry people and goods across water.
bicycle|🚲|سائیکل|vehicle with two wheels|many colors|roads and paths|A bicycle is pushed by pedals.
motorcycle|🏍️|موٹر سائیکل|vehicle with two wheels|many colors|roads|A motorcycle has an engine.
rocket|🚀|راکٹ|vehicle|white or silver|launch sites and space|A rocket must reach about 28,000 km/h to orbit Earth.
helicopter|🚁|ہیلی کاپٹر|vehicle|many colors|airports and the sky|Helicopters can hover in one place.
phone|📱|فون|device|black, silver or other|everywhere|Phones connect people through calls and messages.
computer|💻|کمپیوٹر|device|silver or black|homes and offices|Computers follow instructions called programs.
book|📚|کتاب|object|many colors|libraries and homes|Books keep knowledge for many years.
clock|🕒|گھڑی|device|many colors|homes and offices|A day has 24 hours.
key|🔑|چابی|object|silver or golden|locks|Keys open locks.
umbrella|☂️|چھتری|object|many colors|rainy places|Umbrellas protect from rain and sun.
lamp|💡|بلب|object|white or yellow light|homes|A light bulb turns electricity into light.
chair|🪑|کرسی|furniture|brown or black|homes and offices|Chairs are for sitting.
table|🍽️|میز|furniture|brown|homes and offices|Tables hold things.
bed|🛏️|بستر|furniture|many colors|bedrooms|People sleep about a third of their lives.
camera|📷|کیمرہ|device|black|everywhere|A camera captures light to make pictures.
guitar|🎸|گٹار|instrument|brown or black|music|A guitar usually has six strings.
football|⚽|فٹ بال|ball|black and white|sports fields|A football team has eleven players.
cricket|🏏|کرکٹ|sport|green field|Pakistan, India, England, Australia|A cricket team has eleven players.
sun|☀️|سورج|star|yellow|center of our solar system|The Sun is about 150 million km from Earth.
moon|🌙|چاند|natural satellite|silver-gray|orbits the Earth|The Moon takes about 27 days to orbit the Earth.
star|⭐|ستارہ|ball of hot gas|white, yellow or blue|space|Stars shine because of nuclear fusion.
earth|🌍|زمین|planet|blue and green|third planet from the Sun|About 71 percent of Earth is covered by water.
mountain|⛰️|پہاڑ|landform|brown, gray and white|worldwide|Mountains form when Earth's plates push together.
river|🏞️|دریا|flowing water|blue|valleys and plains|Rivers flow toward seas or lakes.
ocean|🌊|سمندر|large body of salt water|blue|covers most of Earth|The Pacific is the largest ocean.
rain|🌧️|بارش|weather|gray clouds|falls from clouds|Rain forms when water vapor cools into drops.
snow|❄️|برف|weather|white|cold regions|Every snowflake has six sides.
fire|🔥|آگ|burning|orange and red|wherever there is fuel and oxygen|Fire needs fuel, heat and oxygen.
tree|🌳|درخت|plant|green leaves and brown trunk|forests and gardens|Trees give oxygen and shade.
rose|🌹|گلاب|flower|red, pink or white|gardens|Roses have thorns on their stems.
cloud|☁️|بادل|weather|white or gray|the sky|Clouds are made of tiny water droplets.
rainbow|🌈|قوس قزح|weather|seven colors|appears when sun shines through rain|A rainbow has red, orange, yellow, green, blue, indigo and violet.
volcano|🌋|آتش فشاں|landform|dark gray|near the edges of tectonic plates|A volcano can erupt hot lava and ash.
mosque|🕌|مسجد|building|white or green|cities and villages|A mosque is a place of prayer for Muslims.
school|🏫|اسکول|building|many colors|towns and cities|Students learn many subjects at school.
hospital|🏥|ہسپتال|building|white|towns and cities|Doctors and nurses care for patients in hospitals.
bridge|🌉|پل|structure|gray|over rivers and roads|A bridge connects two sides of a gap.
castle|🏰|قلعہ|building|gray stone|many countries|Castles were built to protect rulers.
bread|🍞|روٹی|food|golden-brown|everywhere|Bread is made from flour and water.
rice|🍚|چاول|grain|white|Asia|Rice feeds more than half of the world.
milk|🥛|دودھ|drink|white|from cows, goats and buffaloes|Milk contains calcium for strong bones.
tea|🍵|چائے|drink|brown|South Asia and worldwide|Tea is one of the most drunk drinks after water.
egg|🥚|انڈا|food|white or brown|from hens|An egg is a good source of protein.
pizza|🍕|پیزا|food|red, yellow and brown|Italy and worldwide|Pizza began in Naples, Italy.
cake|🎂|کیک|food|many colors|celebrations|People often eat cake on birthdays.
pakistan|🇵🇰|پاکستان|country in South Asia|green and white|South Asia, on the Arabian Sea|Pakistan became independent on 14 August 1947 and its capital is Islamabad.
karachi|🌆|کراچی|largest city of Pakistan|many colors|Sindh, on the Arabian Sea coast|Karachi is Pakistan's biggest city and main seaport.
lahore|🌆|لاہور|historic city|many colors|Punjab, Pakistan|Lahore is the capital of Punjab and home to the Badshahi Mosque and Lahore Fort.
islamabad|🌆|اسلام آباد|capital of Pakistan|green|north of Pakistan near the Margalla Hills|Islamabad is a planned city built in the 1960s.
k2|🏔️|کے ٹو|mountain|white and gray|Karakoram range, Pakistan|K2 is the second highest mountain in the world at about 8,611 metres.
indus|🏞️|دریائے سندھ|river|blue|from Tibet through Pakistan to the Arabian Sea|The Indus is Pakistan's longest river at about 3,180 km.
badshahi|🕌|بادشاہی مسجد|historic mosque|red sandstone|Lahore, Pakistan|The Badshahi Mosque was built in 1673 by Emperor Aurangzeb.
leopard|🐆|تیندوا|big cat|golden with dark spots|forests of Africa and Asia|Leopards are strong climbers and often carry prey up into trees.
cheetah|🐆|چیتا|big cat|golden with black spots|African savannas|The cheetah is the fastest land animal, reaching about 100 km/h in short sprints.
rhino|🦏|گینڈا|large mammal|gray|Africa and Asia|Rhino horns are made of keratin, the same material as hair and nails.
hippo|🦛|دریائی گھوڑا|large mammal|gray-brown|rivers and lakes of Africa|A hippo can stay underwater for several minutes.
donkey|🫏|گدھا|farm mammal|gray or brown|farms and villages|Donkeys are strong, patient animals used to carry loads.
buffalo|🐃|بھینس|farm mammal|black or dark gray|South Asia and Asia|In South Asia buffalo milk is used to make butter and ghee.
squirrel|🐿️|گلہری|small rodent|gray or brown|trees and parks|Squirrels bury nuts and forget some, which then grow into trees.
mouse|🐭|چوہا|small rodent|gray or brown|homes and fields|A mouse can squeeze through a gap the size of a pencil.
hedgehog|🦔|خارپشت|small mammal|brown with spines|gardens and woods|A hedgehog rolls into a ball when scared.
bat|🦇|چمگادڑ|flying mammal|dark brown|caves and trees|Bats are the only mammals that can truly fly.
gorilla|🦍|گوریلا|largest primate|black|forests of Africa|Gorillas live in family groups led by a strong male.
seal|🦭|سیل|sea mammal|gray or brown|cold seas and coasts|Seals are good swimmers and rest on ice or beaches.
octopus|🐙|آکٹوپس|sea animal|many colors|seas and oceans|An octopus has three hearts and eight arms.
crab|🦀|کیکڑا|sea animal with a shell|red or brown|beaches and seas|Crabs walk sideways and have a hard shell.
jellyfish|🪼|جیلی فش|sea animal|transparent|seas and oceans|Jellyfish have no brain, no heart and no bones.
swan|🦢|ہنس|water bird|white|lakes and rivers|Swans are large water birds with long graceful necks.
pigeon|🕊️|کبوتر|bird|gray|cities and villages|Pigeons can find their way home from very far away.
crow|🐦|کوا|bird|black|almost everywhere|Crows are among the smartest birds and can use tools.
sparrow|🐦|چڑیا|small bird|brown|towns and villages|Sparrows are small birds that often live near people.
flamingo|🦩|فلیمنگو|water bird|pink|lakes and lagoons|Flamingos get their pink color from the food they eat.
mosquito|🦟|مچھر|insect|gray or brown|near water, worldwide|Only female mosquitoes bite, and some spread diseases like malaria and dengue.
fly|🪰|مکھی|insect|gray or black|homes and fields|A housefly tastes with its feet.
caterpillar|🐛|سنڈی|young insect|green|plants and gardens|A caterpillar later turns into a butterfly or moth.
snail|🐌|گھونگھا|slow animal with a shell|brown|gardens and damp places|A snail carries its shell on its back.
worm|🪱|کیڑا|soft animal|pink or brown|soil|Earthworms help keep soil healthy.
lizard|🦎|چھپکلی|reptile|green or brown|warm places|Some lizards can drop their tail and grow a new one.
dinosaur|🦖|ڈائنوسار|extinct reptile|many colors|lived millions of years ago|Most dinosaurs died out about 66 million years ago.
cherry|🍒|چیری|fruit|red|orchards|A cherry has a small hard stone inside.
peach|🍑|آڑو|fruit|orange-pink|orchards|A peach has soft fuzzy skin and one large stone.
pear|🍐|ناشپاتی|fruit|green or yellow|orchards|Pears are sweet and juicy and shaped like a bell.
coconut|🥥|ناریل|fruit|brown outside and white inside|tropical coasts|A coconut tree gives water, flesh and oil.
kiwi|🥝|کیوی|fruit|green inside|orchards|Kiwi fruit is rich in vitamin C.
cucumber|🥒|کھیرا|vegetable|green|farms and gardens|A cucumber is about 95 percent water.
broccoli|🥦|بروکلی|vegetable|green|farms|Broccoli is a healthy vegetable full of vitamins.
garlic|🧄|لہسن|vegetable|white|farms|Garlic adds flavor to food and has a strong smell.
chili|🌶️|مرچ|spice|red or green|farms|Chilies are hot because of a chemical called capsaicin.
mushroom|🍄|کھمبی|fungus|white or brown|damp soil and forests|Mushrooms are fungi, not plants.
eggplant|🍆|بینگن|vegetable|purple|farms|Eggplant is called baingan in Urdu and is used in many curries.
peanut|🥜|مونگ پھلی|legume|light brown|farms|Peanuts grow underground.
honey|🍯|شہد|sweet food|golden|made by bees|Bees make honey from flower nectar.
cheese|🧀|پنیر|dairy food|yellow or white|made from milk|Cheese is made from milk.
butter|🧈|مکھن|dairy food|yellow|made from cream|Butter is made by churning cream.
chocolate|🍫|چاکلیٹ|sweet|brown|made from cocoa beans|Chocolate is made from cocoa beans.
icecream|🍦|آئس کریم|frozen sweet|many colors|shops and homes|Ice cream is made from milk or cream and sugar and served frozen.
burger|🍔|برگر|food|brown and yellow|restaurants|A burger is a bun with a meat or vegetable patty.
sandwich|🥪|سینڈوچ|food|many colors|homes and cafes|The sandwich is named after the Earl of Sandwich.
noodles|🍜|نوڈلز|food|yellow|Asia|Noodles are long thin strips made from dough.
coffee|☕|کافی|drink|brown|made from roasted beans|Coffee is made from roasted coffee beans.
juice|🧃|جوس|drink|many colors|made from fruits|Juice is the liquid squeezed from fruit.
water|💧|پانی|liquid|colorless|rivers, seas and rain|Water covers about 71 percent of Earth and all life needs it.
salt|🧂|نمک|seasoning|white|sea water and mines|Pakistan has the Khewra Salt Mine, one of the largest in the world.
sugar|🍬|چینی|sweetener|white|made from sugarcane or beet|Sugar is made from sugarcane or sugar beet.
knife|🔪|چھری|tool|silver|kitchens|A knife has a sharp blade for cutting.
spoon|🥄|چمچ|tool|silver|kitchens|A spoon is used to eat and stir.
fork|🍴|کانٹا|tool|silver|kitchens|A fork has prongs for picking up food.
scissors|✂️|قینچی|tool|silver|homes and offices|Scissors cut paper and cloth with two blades.
hammer|🔨|ہتھوڑی|tool|gray and brown|workshops|A hammer is used to drive nails.
pen|🖊️|قلم|writing tool|blue or black|schools and offices|A pen writes with ink.
pencil|✏️|پنسل|writing tool|yellow|schools|A pencil writes with graphite and can be erased.
ladder|🪜|سیڑھی|tool|brown or silver|homes and workshops|A ladder helps you climb up high.
door|🚪|دروازہ|part of a building|brown|homes|A door opens and closes an entrance.
window|🪟|کھڑکی|part of a building|clear glass|homes|A window lets light and air in.
mirror|🪞|آئینہ|object|silver|homes|A mirror reflects light to show your image.
television|📺|ٹی وی|device|black|homes|Television shows moving pictures and sound.
radio|📻|ریڈیو|device|black or brown|homes and cars|Radio carries sound through waves in the air.
battery|🔋|بیٹری|device|many colors|phones and cars|A battery stores energy to power devices.
magnet|🧲|مقناطیس|object|red and silver|labs and homes|A magnet attracts iron.
telescope|🔭|دوربین|instrument|black or white|observatories|A telescope makes faraway things like stars look closer.
microscope|🔬|خوردبین|instrument|white|labs|A microscope shows tiny things the eye cannot see.
glasses|👓|عینک|object|black or brown|worn on the face|Glasses help people see clearly.
backpack|🎒|بستہ|bag|many colors|schools|A backpack carries books on your back.
shoe|👟|جوتا|clothing|many colors|worn on the feet|Shoes protect the feet.
shirt|👕|قمیض|clothing|many colors|worn on the body|A shirt covers the upper body.
hat|👒|ٹوپی|clothing|many colors|worn on the head|A hat protects the head from sun and cold.
ring|💍|انگوٹھی|jewelry|gold or silver|worn on a finger|A ring is worn on the finger.
crown|👑|تاج|royal object|gold|worn by kings and queens|A crown is a sign of a ruler.
money|💰|پیسہ|currency|many colors|used everywhere|Money is used to buy things and Pakistan's currency is the rupee.
desert|🏜️|صحرا|dry land|sandy yellow|Asia, Africa and others|Pakistan has the Thar and Cholistan deserts.
island|🏝️|جزیرہ|land in water|green and sandy|seas and oceans|An island is land surrounded by water.
forest|🌲|جنگل|woodland|green|many countries|A forest is a large area full of trees.
lake|🏞️|جھیل|body of water|blue|mountains and plains|A lake is water surrounded by land.
waterfall|🌊|آبشار|flowing water|white and blue|mountains|A waterfall is where a river drops from a height.
galaxy|🌌|کہکشاں|group of stars|many colors|space|Our galaxy is called the Milky Way and has billions of stars.
planet|🪐|سیارہ|space body|many colors|orbits a star|Our solar system has eight planets.
mars|🔴|مریخ|planet|red|fourth planet from the Sun|Mars is called the Red Planet.
jupiter|🪐|مشتری|planet|orange and white bands|fifth planet from the Sun|Jupiter is the biggest planet in the solar system.
saturn|🪐|زحل|planet|pale yellow|sixth planet from the Sun|Saturn is famous for its bright rings.
comet|☄️|دم دار ستارہ|space body|white|orbits the Sun|A comet grows a glowing tail near the Sun.
lightning|⚡|بجلی|weather|bright white|storm clouds|Lightning is a huge spark of electricity in the sky.
tornado|🌪️|بگولا|weather|gray|open plains|A tornado is a spinning column of air.
heart|❤️|دل|body part|red|inside the chest|The heart pumps blood around the body.
brain|🧠|دماغ|body part|pink-gray|inside the head|The brain controls thinking and the whole body.
eye|👁️|آنکھ|body part|many colors|on the face|Eyes let us see light and color.
ear|👂|کان|body part|skin color|on the head|Ears let us hear and keep balance.
hand|✋|ہاتھ|body part|skin color|at the end of the arm|A hand has five fingers.
tooth|🦷|دانت|body part|white|in the mouth|An adult has 32 teeth.
bone|🦴|ہڈی|body part|white|inside the body|An adult has 206 bones.
doctor|🧑‍⚕️|ڈاکٹر|profession|white coat|hospitals and clinics|A doctor treats sick people.
teacher|🧑‍🏫|استاد|profession|many colors|schools|A teacher helps students learn.
farmer|🧑‍🌾|کسان|profession|many colors|farms|A farmer grows crops and raises animals.
pilot|🧑‍✈️|پائلٹ|profession|uniform|airplanes|A pilot flies an airplane.
engineer|👷|انجینئر|profession|many colors|offices and sites|An engineer designs and builds things.
gold|🥇|سونا|metal|shiny yellow|mines and jewelry|Gold is a shiny yellow metal used for jewelry.
silver|🥈|چاندی|metal|shiny white|mines and jewelry|Silver is a shiny white metal.
iron|🔩|لوہا|metal|gray|mines and factories|Iron is a strong metal used to build things.
diamond|💎|ہیرا|gemstone|clear and sparkling|mines|Diamond is the hardest natural material.
oil|🛢️|تیل|fuel|black or brown|underground|Oil is used to make petrol and diesel.
coal|⚫|کوئلہ|fuel|black|mines|Coal is a black rock burned for energy.
""".trimIndent()

    val all: List<Thing> by lazy {
        DATA.lines().mapNotNull { ln ->
            val p = ln.split("|")
            if (p.size >= 7) Thing(p[0].trim(), p[1].trim(), p[2].trim(), p[3].trim(), p[4].trim(), p[5].trim(), p[6].trim()) else null
        }
    }

    private val colorUr = mapOf(
        "many colors" to "کئی رنگ", "red" to "سرخ", "yellow" to "پیلا", "green" to "سبز", "blue" to "نیلا", "white" to "سفید",
        "black" to "کالا", "brown" to "بھورا", "orange" to "نارنجی", "gray" to "سرمئی", "pink" to "گلابی",
        "silver" to "چاندی جیسا", "golden" to "سنہرا", " and " to " اور ", " or " to " یا "
    )

    private fun uColor(c: String): String {
        var r = c
        for ((k, v) in colorUr) r = r.replace(k, v)
        return r
    }

    private fun has(low: String, vararg k: String): Boolean = k.any { low.contains(it) }

    fun find(low: String): Thing? {
        val tokens = low.split(Regex("[^a-z]+")).toSet()
        var best: Thing? = null
        var bl = 0
        for (t in all) {
            val en = tokens.contains(t.key) || tokens.contains(t.key + "s") || (t.key.contains(' ') && low.contains(t.key)) ||
                (t.key.endsWith("y") && tokens.contains(t.key.dropLast(1) + "ies"))
            val ur = t.ur.isNotEmpty() && low.contains(t.ur)
            if ((en || ur) && t.key.length > bl) {
                best = t
                bl = t.key.length
            }
        }
        return best
    }

    private fun title(t: Thing): String = t.emoji + " " + t.key.replaceFirstChar { it.uppercase() } + " (" + t.ur + ")"

    fun answer(t: Thing, low: String, ur: Boolean): String {
        val colorQ = has(low, "color", "colour", "rang", "رنگ")
        val whereQ = has(low, "where", "live", "found", "habitat", "kahan", "کہاں", "رہتا", "رہتی")
        if (colorQ) return if (ur) t.emoji + " " + t.ur + " کا رنگ: " + uColor(t.color) else t.emoji + " The " + t.key + " is usually " + t.color + "."
        if (whereQ) return if (ur) t.emoji + " " + t.ur + " یہاں پایا جاتا ہے: " + t.home else t.emoji + " " + t.key.replaceFirstChar { it.uppercase() } + ": " + t.home + "."
        return if (ur)
            title(t) + "\nقسم: " + t.kind + "\nرنگ: " + uColor(t.color) + "\nکہاں: " + t.home + "\nدلچسپ بات: " + t.fact
        else
            title(t) + "\nType: " + t.kind + "\nColor: " + t.color + "\nFound: " + t.home + "\nFact: " + t.fact
    }

    /** A picture card for the thing: big emoji, name and key facts. */
    fun card(t: Thing): Bitmap {
        val w = 1024
        val h = 1024
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val palette = arrayOf(
            intArrayOf(Color.parseColor("#0F766E"), Color.parseColor("#134E4A")),
            intArrayOf(Color.parseColor("#7C3AED"), Color.parseColor("#1E1B4B")),
            intArrayOf(Color.parseColor("#F97316"), Color.parseColor("#9A3412")),
            intArrayOf(Color.parseColor("#2563EB"), Color.parseColor("#1E3A8A")),
            intArrayOf(Color.parseColor("#DB2777"), Color.parseColor("#831843"))
        )
        val pal = palette[(t.key.hashCode() and 0x7fffffff) % palette.size]
        p.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), pal, null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        p.color = Color.argb(40, 255, 255, 255)
        c.drawCircle(w * 0.5f, 380f, 300f, p)
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.textSize = 380f
        c.drawText(t.emoji, w / 2f, 500f, p)
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 84f
        c.drawText(t.key.replaceFirstChar { it.uppercase() }, w / 2f, 640f, p)
        val tp = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG)
        tp.color = Color.argb(235, 255, 255, 255)
        tp.textSize = 38f
        val text = t.kind + "\n" + t.color + "\n" + t.home
        val layout = android.text.StaticLayout.Builder.obtain(text, 0, text.length, tp, w - 200)
            .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).build()
        c.save()
        c.translate(100f, 700f)
        layout.draw(c)
        c.restore()
        p.typeface = Typeface.DEFAULT
        p.color = Color.argb(150, 255, 255, 255)
        p.textSize = 28f
        p.textAlign = Paint.Align.RIGHT
        c.drawText("FSA AI", w - 40f, h - 40f, p)
        return bmp
    }
}

// ======================= Offline translation (Google ML Kit, language packs downloaded once) =======================

object Xlate {
    class L(val code: String, val en: String, val ur: String, val alias: String)

    val langs = listOf(
        L("en", "English", "انگریزی", "english,انگریزی,انگلش,انگلیش,angrezi,angreezi,inglish"),
        L("ur", "Urdu", "اردو", "urdu,اردو"),
        L("ar", "Arabic", "عربی", "arabic,عربی,arabi"),
        L("hi", "Hindi", "ہندی", "hindi,ہندی"),
        L("fa", "Persian", "فارسی", "persian,farsi,فارسی"),
        L("tr", "Turkish", "ترکی", "turkish,ترکی,turki"),
        L("fr", "French", "فرانسیسی", "french,فرانسیسی,فرانسیسی"),
        L("de", "German", "جرمن", "german,جرمن"),
        L("es", "Spanish", "ہسپانوی", "spanish,ہسپانوی,سپینش"),
        L("zh", "Chinese", "چینی", "chinese,چینی,cheeni,chini"),
        L("ru", "Russian", "روسی", "russian,روسی,rusi,roosi"),
        L("bn", "Bengali", "بنگالی", "bengali,bangla,بنگالی"),
        L("ja", "Japanese", "جاپانی", "japanese,جاپانی,japani"),
        L("ko", "Korean", "کورین", "korean,کورین,کوریائی"),
        L("it", "Italian", "اطالوی", "italian,اطالوی,italvi"),
        L("pt", "Portuguese", "پرتگالی", "portuguese,پرتگالی")
    )

    fun findLang(low: String): L? {
        var best: L? = null
        var bl = 0
        for (l in langs) for (a in l.alias.split(",")) {
            if (a.isNotEmpty() && low.contains(a) && a.length > bl) {
                best = l
                bl = a.length
            }
        }
        return best
    }

    /** "translate to urdu: hello", "اردو ترجمہ: hello". Returns target language and the text (may be empty). */
    fun parse(text: String, low: String): Pair<L, String>? {
        val isT = low.startsWith("translate") || low.contains("ترجمہ") || low.contains("tarjuma")
        if (!isT) return null
        val colon = text.indexOf(':')
        val head = if (colon >= 0) low.substring(0, colon) else low
        val lg = findLang(head) ?: findLang(low) ?: return null
        var body: String
        if (colon >= 0) {
            body = text.substring(colon + 1).trim()
        } else {
            body = text
            for (a in lg.alias.split(",")) body = body.replace(a, " ", ignoreCase = true)
            body = body.replace(Regex("(?i)\\b(translate|to|into|in|tarjuma|tarjumah|ka|ki|mein|me|karo|kijiye|karein|kardo|kar|do|dein)\\b"), " ")
            for (w in listOf("ترجمہ", "کا", "میں", "کریں", "کرو", "کر دو", "کر دیں")) body = body.replace(w, " ")
            body = body.replace(Regex("\\s+"), " ").trim()
        }
        return Pair(lg, body)
    }

    fun translate(text: String, target: String, done: (String?, String?) -> Unit) {
        try {
            com.google.mlkit.nl.languageid.LanguageIdentification.getClient().identifyLanguage(text)
                .addOnSuccessListener { code ->
                    if (code == "und") {
                        done(null, "Could not detect the language of this text.")
                        return@addOnSuccessListener
                    }
                    val src = com.google.mlkit.nl.translate.TranslateLanguage.fromLanguageTag(code)
                    val tgt = com.google.mlkit.nl.translate.TranslateLanguage.fromLanguageTag(target)
                    if (src == null || tgt == null) {
                        done(null, "This language is not supported offline.")
                        return@addOnSuccessListener
                    }
                    if (src == tgt) {
                        done(text, null)
                        return@addOnSuccessListener
                    }
                    val opts = com.google.mlkit.nl.translate.TranslatorOptions.Builder()
                        .setSourceLanguage(src).setTargetLanguage(tgt).build()
                    val tr = com.google.mlkit.nl.translate.Translation.getClient(opts)
                    tr.downloadModelIfNeeded(com.google.mlkit.common.model.DownloadConditions.Builder().build())
                        .addOnSuccessListener {
                            tr.translate(text)
                                .addOnSuccessListener { r ->
                                    done(r, null)
                                    tr.close()
                                }
                                .addOnFailureListener {
                                    done(null, "Translation failed.")
                                    tr.close()
                                }
                        }
                        .addOnFailureListener {
                            queue(src)
                            queue(tgt)
                            done(null, "Network is unstable. I saved the language pack and will download and install it by myself when the network is back.")
                            tr.close()
                        }
                }
                .addOnFailureListener { done(null, "Translation failed.") }
        } catch (e: Throwable) {
            done(null, "Translation failed.")
        }
    }

    private fun mgr() = com.google.mlkit.common.model.RemoteModelManager.getInstance()

    val installing = java.util.concurrent.CopyOnWriteArraySet<String>()
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile private var watching = false

    fun byCode(code: String): L? = langs.firstOrNull { it.code == code }

    fun queued(code: String): Boolean = Hub.flag("xq_" + code, false)

    fun queue(code: String) {
        if (code != "en") Hub.setFlag("xq_" + code, true)
    }

    private fun unqueue(code: String) = Hub.setFlag("xq_" + code, false)

    fun online(): Boolean = try {
        val cm = Hub.app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val n = cm.activeNetwork
        val caps = if (n == null) null else cm.getNetworkCapabilities(n)
        caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (e: Throwable) {
        true
    }

    fun queuedMsg(code: String, ur: Boolean): String {
        val l = byCode(code)
        val name = if (l == null) code else if (ur) l.ur else l.en
        return if (ur)
            "نیٹ ورک مستحکم نہیں، اس لیے " + name + " کا پیک ڈاؤن لوڈ نہیں ہو سکا۔ میں نے اسے اپنی قطار میں رکھ لیا ہے اور نیٹ آتے ہی خود ڈاؤن لوڈ کر کے انسٹال کر لوں گا۔"
        else
            "The network is unstable, so I could not download the " + name + " pack. I saved it in my waiting list and I will download and install it by myself as soon as the network is back."
    }

    fun doneMsg(code: String, ur: Boolean): String {
        val l = byCode(code)
        val name = if (l == null) code else if (ur) l.ur else l.en
        return if (ur) "\u2705 " + name + " کا پیک انسٹال ہو گیا۔ اب آپ اس زبان میں ترجمہ کر سکتے ہیں، انٹرنیٹ کے بغیر بھی۔"
        else "\u2705 The " + name + " pack is installed. You can now translate with it, even without internet."
    }

    /** Download and install a pack inside the app. Without network it is queued and installed automatically later. */
    fun install(code: String, done: (Boolean) -> Unit) {
        if (installing.contains(code)) return
        if (!online()) {
            queue(code)
            done(false)
            onChange?.invoke()
            return
        }
        installing.add(code)
        download(code) { ok ->
            installing.remove(code)
            if (ok) unqueue(code) else queue(code)
            done(ok)
            onChange?.invoke()
        }
    }

    fun retryQueue() {
        if (!online()) return
        Learner.run(10)
        for (l in langs) {
            if (l.code != "en" && queued(l.code) && !installing.contains(l.code)) {
                val ur = Hub.lang() == "ur"
                install(l.code) { ok -> if (ok) Hub.aiSay(doneMsg(l.code, ur)) }
            }
        }
    }

    /** Retries waiting downloads by itself whenever a network comes back. */
    fun watch() {
        if (watching) return
        watching = true
        try {
            val cm = Hub.app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ retryQueue() }, 2500)
                }
            })
        } catch (e: Throwable) {
        }
    }

    fun downloaded(done: (Set<String>) -> Unit) {
        try {
            mgr().getDownloadedModels(com.google.mlkit.nl.translate.TranslateRemoteModel::class.java)
                .addOnSuccessListener { set -> done(set.map { it.language }.toSet()) }
                .addOnFailureListener { done(emptySet()) }
        } catch (e: Throwable) {
            done(emptySet())
        }
    }

    fun download(code: String, done: (Boolean) -> Unit) {
        try {
            val model = com.google.mlkit.nl.translate.TranslateRemoteModel.Builder(code).build()
            mgr().download(model, com.google.mlkit.common.model.DownloadConditions.Builder().build())
                .addOnSuccessListener { done(true) }
                .addOnFailureListener { done(false) }
        } catch (e: Throwable) {
            done(false)
        }
    }

    fun delete(code: String, done: () -> Unit) {
        try {
            val model = com.google.mlkit.nl.translate.TranslateRemoteModel.Builder(code).build()
            mgr().deleteDownloadedModel(model)
                .addOnSuccessListener { done() }
                .addOnFailureListener { done() }
        } catch (e: Throwable) {
            done()
        }
    }
}


// ======================= Internet link (relay server) =======================

/** A friend connection that travels through the relay server instead of Bluetooth. */
class NetConn(val sid: String) : Conn {
    private val q = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private val endMark = ByteArray(0)
    @Volatile private var closed = false
    private val sidBytes = ByteArray(8) { sid.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun push(b: ByteArray) {
        if (!closed) q.add(b)
    }

    fun remoteClosed() {
        if (!closed) {
            closed = true
            q.add(endMark)
        }
    }

    override val inputStream: java.io.InputStream = object : java.io.InputStream() {
        private var cur: ByteArray? = null
        private var pos = 0
        private var eof = false

        private fun fill(): Boolean {
            while (true) {
                val c = cur
                if (c != null && pos < c.size) return true
                if (eof) return false
                val nx = try {
                    q.take()
                } catch (e: InterruptedException) {
                    eof = true
                    return false
                }
                if (nx.isEmpty()) {
                    eof = true
                    return false
                }
                cur = nx
                pos = 0
            }
        }

        override fun read(): Int {
            if (!fill()) return -1
            return cur!![pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val c = cur!!
            val n = Math.min(len, c.size - pos)
            System.arraycopy(c, pos, b, off, n)
            pos += n
            return n
        }
    }

    override val outputStream: java.io.OutputStream = object : java.io.OutputStream() {
        private val buf = java.io.ByteArrayOutputStream()

        private fun sendBuf() {
            if (buf.size() == 0) return
            val data = buf.toByteArray()
            buf.reset()
            val f = ByteArray(8 + data.size)
            System.arraycopy(sidBytes, 0, f, 0, 8)
            System.arraycopy(data, 0, f, 8, data.size)
            Net.sendBin(f)
        }

        override fun write(b: Int) {
            synchronized(this) { buf.write(b) }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            synchronized(this) {
                buf.write(b, off, len)
                if (buf.size() >= 12288) sendBuf()
            }
        }

        override fun flush() {
            synchronized(this) { sendBuf() }
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            q.add(endMark)
        }
        Net.sendEnd(sid)
        Net.drop(sid)
    }

    override fun address(): String = ""

    override fun isBonded(): Boolean = false
}

object Net {
    @Volatile var connected = false
    @Volatile var status = "Off"
    @Volatile var onStatus: (() -> Unit)? = null
    @Volatile private var ws: okhttp3.WebSocket? = null
    private var client: okhttp3.OkHttpClient? = null
    private val conns = java.util.concurrent.ConcurrentHashMap<String, NetConn>()
    private val dialPeer = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastDial = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val offUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var retry = 0
    @Volatile private var connecting = false
    private var ticking = false
    private val h = android.os.Handler(android.os.Looper.getMainLooper())
    private val rnd = java.security.SecureRandom()

    fun url(): String = Hub.getStr("net_url", "").trim()

    fun enabled(): Boolean = Hub.flag("net_on", false) && url().isNotEmpty()

    private fun token(): String {
        var t = Hub.getStr("net_tok", "")
        if (t.isEmpty()) {
            val b = ByteArray(16)
            rnd.nextBytes(b)
            t = b.joinToString("") { "%02x".format(it) }
            Hub.putStr("net_tok", t)
        }
        return t
    }

    private fun setStatus(s: String) {
        status = s
        onStatus?.invoke()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (enabled()) {
                if (connected) dialAll() else if (ws == null && !connecting) start()
                h.postDelayed(this, 15000)
            } else ticking = false
        }
    }

    fun start() {
        if (!enabled()) {
            stop()
            return
        }
        if (!ticking) {
            ticking = true
            h.postDelayed(tick, 15000)
        }
        if (ws != null || connecting) return
        connect()
    }

    fun stop() {
        try {
            ws?.close(1000, null)
        } catch (e: Throwable) {
        }
        ws = null
        connected = false
        connecting = false
        for (c in conns.values) c.remoteClosed()
        conns.clear()
        setStatus("Off")
    }

    fun restart() {
        stop()
        retry = 0
        start()
    }

    private fun connect() {
        connecting = true
        setStatus("Connecting...")
        val c = client ?: okhttp3.OkHttpClient.Builder()
            .pingInterval(25, java.util.concurrent.TimeUnit.SECONDS)
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .build().also { client = it }
        val req = try {
            okhttp3.Request.Builder().url(url()).build()
        } catch (e: Exception) {
            connecting = false
            setStatus("Bad address")
            return
        }
        ws = c.newWebSocket(req, object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                val j = org.json.JSONObject()
                j.put("t", "reg")
                j.put("id", Hub.myId)
                j.put("tok", token())
                webSocket.send(j.toString())
            }

            override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                handleText(webSocket, text)
            }

            override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) {
                val b = bytes.toByteArray()
                if (b.size <= 8) return
                val sid = b.copyOfRange(0, 8).joinToString("") { "%02x".format(it) }
                conns[sid]?.push(b.copyOfRange(8, b.size))
            }

            override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                lost(webSocket)
            }

            override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                lost(webSocket)
            }
        })
    }

    private fun handleText(w: okhttp3.WebSocket, text: String) {
        try {
            val j = org.json.JSONObject(text)
            when (j.optString("t")) {
                "ok" -> {
                    connected = true
                    connecting = false
                    retry = 0
                    setStatus("Connected")
                    dialAll()
                }
                "bad" -> {
                    connecting = false
                    setStatus("This ID is already used with another key")
                    try {
                        w.close(1000, null)
                    } catch (e: Throwable) {
                    }
                }
                "in" -> {
                    val sid = j.getString("sid")
                    val conn = NetConn(sid)
                    conns[sid] = conn
                    Hub.attachConn(conn, false)
                }
                "off" -> {
                    val sid = j.getString("sid")
                    val peer = dialPeer.remove(sid)
                    if (peer != null) offUntil[peer] = System.currentTimeMillis() + 40000L
                    conns.remove(sid)?.remoteClosed()
                }
                "end" -> {
                    val sid = j.getString("sid")
                    conns.remove(sid)?.remoteClosed()
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun lost(w: okhttp3.WebSocket) {
        if (ws != null && w !== ws) return
        ws = null
        connected = false
        connecting = false
        for (c in conns.values) c.remoteClosed()
        conns.clear()
        if (!enabled()) {
            setStatus("Off")
            return
        }
        setStatus("Offline - retrying")
        retry++
        h.postDelayed({ start() }, Math.min(30000L, 2000L * retry))
    }

    fun sendBin(frame: ByteArray) {
        try {
            ws?.send(okio.ByteString.of(*frame))
        } catch (e: Throwable) {
        }
    }

    fun sendEnd(sid: String) {
        try {
            val j = org.json.JSONObject()
            j.put("t", "end")
            j.put("sid", sid)
            ws?.send(j.toString())
        } catch (e: Throwable) {
        }
    }

    fun drop(sid: String) {
        conns.remove(sid)
        dialPeer.remove(sid)
    }

    fun dialAll() {
        if (!connected) return
        try {
            for (c in Hub.db.contacts()) {
                if (c.blocked) continue
                if (c.peerId.length == 8 && c.peerId.all { it.isDigit() }) dial(c.peerId, false)
            }
        } catch (e: Throwable) {
        }
    }

    fun dial(peer: String, manual: Boolean) {
        if (!connected) return
        if (Hub.hasLink(peer)) return
        val now = System.currentTimeMillis()
        if (!manual && now < (offUntil[peer] ?: 0L)) return
        if (now - (lastDial[peer] ?: 0L) < 20000L && !manual) return
        lastDial[peer] = now
        val b = ByteArray(8)
        rnd.nextBytes(b)
        val sid = b.joinToString("") { "%02x".format(it) }
        val conn = NetConn(sid)
        conns[sid] = conn
        dialPeer[sid] = peer
        val j = org.json.JSONObject()
        j.put("t", "dial")
        j.put("to", peer)
        j.put("sid", sid)
        ws?.send(j.toString())
        Hub.attachConn(conn, true, manual)
    }
}

// ======================= Online helpers: online AI answers and background learning =======================

object OnlineAi {
    fun enabled(): Boolean = Hub.flag("online_ai", true)

    /** Asks a free online AI service. The answer is in the language of the question. */
    fun ask(question: String): String? {
        if (!Xlate.online() || !enabled()) return null
        try {
            val sys = "You are FSA AI, a friendly assistant inside the BT Chat app. Reply in the same language and writing style as the user " +
                "(if the user writes Urdu in English letters, reply in Urdu in English letters). Be accurate and concise, under 150 words. If you are not sure, say so."
            val url = "https://text.pollinations.ai/" + Wiki.enc(question.take(600)) + "?model=openai&system=" + Wiki.enc(sys)
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "BtChat/1.0")
            if (c.responseCode != 200) return null
            var t = c.inputStream.bufferedReader().use { it.readText() }.trim()
            if (t.isEmpty() || (t.startsWith("{") && t.contains("error", true))) return null
            t = t.lines().filter { !it.contains("pollinations", true) }.joinToString("\n").replace("**", "").trim()
            if (t.isEmpty()) return null
            return if (t.length > 1800) t.substring(0, 1800) + "\u2026" else t
        } catch (e: Throwable) {
            return null
        }
    }
}

object Learner {
    @Volatile var running = false

    val TOPICS = listOf(
        "Pakistan", "Islamabad", "Lahore", "Karachi", "Peshawar", "Quetta", "Multan", "Faisalabad", "Rawalpindi", "Sialkot", "Gilgit-Baltistan",
        "India", "China", "United States", "United Kingdom", "Saudi Arabia", "Turkey", "Iran", "Egypt", "Japan", "Germany", "France", "Russia",
        "Canada", "Australia", "Brazil", "Afghanistan", "Bangladesh", "United Arab Emirates", "Malaysia", "Indonesia", "Italy", "Spain",
        "Mecca", "Medina", "Dubai", "London", "Paris", "New York City", "Tokyo", "Istanbul", "Cairo", "Beijing", "Jerusalem",
        "Albert Einstein", "Isaac Newton", "Muhammad Ali Jinnah", "Muhammad Iqbal", "Abdul Sattar Edhi", "Malala Yousafzai", "Abdus Salam",
        "Nikola Tesla", "Thomas Edison", "Stephen Hawking", "Marie Curie", "Charles Darwin", "Galileo Galilei", "Aristotle", "Leonardo da Vinci",
        "Salah ad-Din", "Tipu Sultan", "Akbar", "Babur", "Aurangzeb", "Bill Gates", "Elon Musk", "Steve Jobs", "Alan Turing", "Ibn Sina", "Al-Khwarizmi",
        "Photosynthesis", "Gravity", "Atom", "DNA", "Solar System", "Black hole", "Big Bang", "Evolution", "Electricity", "Magnet", "Vaccine",
        "Antibiotic", "Diabetes", "Hypertension", "Cancer", "Climate change", "Water cycle", "Earthquake", "Volcano", "Moon", "Sun", "Mars",
        "Jupiter", "Milky Way", "Oxygen", "Hydrogen", "Periodic table", "Energy", "Light", "Sound", "Chemistry", "Physics", "Biology", "Mathematics",
        "Internet", "Computer", "Artificial intelligence", "Machine learning", "Smartphone", "Bluetooth", "Wi-Fi", "Python (programming language)",
        "JavaScript", "HTML", "CSS", "Linux", "Android (operating system)", "Blockchain", "Bitcoin", "Cryptography", "Database", "Algorithm", "Cloud computing",
        "Islam", "Quran", "Hajj", "Ramadan", "Salah", "Zakat", "Eid al-Fitr", "Eid al-Adha", "Kaaba", "Hadith", "Muhammad", "Sunnah",
        "World War I", "World War II", "Mughal Empire", "Ottoman Empire", "Indus Valley Civilisation", "Partition of India", "Pakistan Movement",
        "French Revolution", "Industrial Revolution", "Cold War", "Roman Empire", "Silk Road", "United Nations",
        "Himalayas", "K2", "Mount Everest", "Indus River", "Nile", "Sahara", "Amazon rainforest", "Pacific Ocean", "Karakoram",
        "Urdu", "Persian language", "Arabic language", "English language", "Cricket", "Association football", "Field hockey", "Olympic Games", "FIFA World Cup",
        "Inflation", "Stock market", "Economy of Pakistan", "Vitamin", "Protein", "Immune system", "Human heart", "Human brain", "Blood"
    )

    fun learned(): Int = TOPICS.count { Hub.flag("lrn_" + it, false) }

    fun enabled(): Boolean = Hub.flag("autolearn", true)

    /** Collects short summaries from Wikipedia while the internet is on and keeps them for later, offline. */
    fun run(batch: Int) {
        if (running || !enabled() || !Xlate.online()) return
        val todo = TOPICS.filter { !Hub.flag("lrn_" + it, false) && !Hub.flag("lrnx_" + it, false) }.take(batch)
        if (todo.isEmpty()) return
        running = true
        Hub.ui?.onMessagesChanged(Hub.AI_ID)
        Thread {
            try {
                for (t in todo) {
                    if (!Xlate.online()) break
                    val en = Wiki.summaryOf("en", t)
                    if (en != null) {
                        Hub.db.kbAdd(t.lowercase(), en)
                        val ut = Wiki.urduTitle(t)
                        if (ut != null) {
                            val us = Wiki.summaryOf("ur", ut)
                            if (us != null) Hub.db.kbAdd(ut, us)
                        }
                        Hub.setFlag("lrn_" + t, true)
                    } else Hub.setFlag("lrnx_" + t, true)
                    Thread.sleep(700)
                }
            } catch (e: Throwable) {
            } finally {
                running = false
                Hub.ui?.onMessagesChanged(Hub.AI_ID)
            }
        }.start()
    }
}

// ======================= Understanding many languages =======================

object AiLang {
    /** Language code of the text (ur, ar, hi, fr, ...), or def when it cannot tell. */
    fun detect(text: String, def: String): String {
        val latch = java.util.concurrent.CountDownLatch(1)
        val out = arrayOf(def)
        try {
            val opts = com.google.mlkit.nl.languageid.LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.7f).build()
            com.google.mlkit.nl.languageid.LanguageIdentification.getClient(opts).identifyLanguage(text)
                .addOnSuccessListener { c ->
                    if (c != "und") out[0] = c
                    latch.countDown()
                }
                .addOnFailureListener { latch.countDown() }
        } catch (e: Throwable) {
            return def
        }
        latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
        return out[0]
    }

    private fun await(text: String, target: String): String? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val out = arrayOfNulls<String>(1)
        Xlate.translate(text, target) { r, _ ->
            out[0] = r
            latch.countDown()
        }
        latch.await(40, java.util.concurrent.TimeUnit.SECONDS)
        return out[0]
    }

    fun toEnglish(text: String, from: String): String? = if (from == "en") text else await(text, "en")

    fun fromEnglish(text: String, to: String): String? = if (to == "en") text else await(text, to)
}

object Wiki {
    private val stopEn = setOf(
        "what", "whats", "is", "are", "was", "were", "who", "whom", "whose", "the", "a", "an", "of", "tell", "me", "about",
        "explain", "define", "in", "on", "how", "does", "do", "did", "why", "when", "where", "which", "can", "you", "please",
        "give", "information", "info", "meaning", "mean", "to", "for", "and", "it", "this", "that", "with", "know", "i", "my"
    )
    private val stopUr = setOf(
        "کیا", "کون", "ہے", "ہیں", "کا", "کی", "کے", "میں", "بتاؤ", "بتائیں", "بتاو", "مجھے", "کس", "کب", "کہاں", "کیسے", "کیوں",
        "ہوتا", "ہوتی", "ہوتے", "سے", "اور", "کو", "پر", "یہ", "وہ", "تھا", "تھی", "کتنا", "کتنی", "کتنے", "بارے", "متعلق", "آپ", "تم"
    )

    fun topic(q: String): String {
        val words = Regex("[\\p{L}\\p{N}]+").findAll(q.lowercase()).map { it.value }.toList()
        return words.filter { !stopEn.contains(it) && !stopUr.contains(it) }.joinToString(" ").trim()
    }

    private fun get(url: String): String? {
        try {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "BtChat/1.0 (helper app)")
            if (c.responseCode != 200) return null
            return c.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Throwable) {
            return null
        }
    }

    private val complexWords = listOf(
        "why", "how", "explain", "compare", "difference", "between", "advantages", "benefits", "steps", "example", "write", "code",
        "solve", "calculate", "reason", "cause", "effect", "pros", "cons", "versus", "kyun", "kaise", "farq", "فرق", "کیوں", "کیسے", "وضاحت", "مثال", "فوائد", "نقصانات"
    )

    /** A short "who is / what is X" question that Wikipedia can answer directly. */
    fun isSimple(q: String): Boolean {
        val low = q.lowercase()
        if (complexWords.any { low.contains(it) }) return false
        val n = topic(q).split(" ").count { it.isNotEmpty() }
        return n in 1..3
    }

    fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun summaryOf(lang: String, title: String): String? {
        val sum = get("https://" + lang + ".wikipedia.org/api/rest_v1/page/summary/" + enc(title.replace(' ', '_'))) ?: return null
        try {
            var ex = org.json.JSONObject(sum).optString("extract", "")
            if (ex.isBlank() || ex.contains("may refer to") || ex.contains("کئی معانی")) return null
            if (ex.length > 700) {
                val cut = ex.lastIndexOf('.', 700)
                ex = if (cut > 250) ex.substring(0, cut + 1) else ex.substring(0, 700) + "..."
            }
            return ex
        } catch (e: Throwable) {
            return null
        }
    }

    fun urduTitle(en: String): String? {
        val s = get("https://en.wikipedia.org/w/api.php?action=query&titles=" + enc(en) + "&prop=langlinks&lllang=ur&redirects=1&format=json&formatversion=2") ?: return null
        try {
            val pages = org.json.JSONObject(s).getJSONObject("query").getJSONArray("pages")
            if (pages.length() == 0) return null
            val ll = pages.getJSONObject(0).optJSONArray("langlinks") ?: return null
            if (ll.length() == 0) return null
            return ll.getJSONObject(0).getString("title")
        } catch (e: Throwable) {
            return null
        }
    }

    /** Short summary from Wikipedia in the given language ("en" or "ur"), or null. */
    fun answer(q: String, lang: String): String? {
        if (!Xlate.online()) return null
        val t = topic(q)
        if (t.length < 2) return null
        try {
            val enc = java.net.URLEncoder.encode(t, "UTF-8")
            val s = get("https://" + lang + ".wikipedia.org/w/api.php?action=query&list=search&srsearch=" + enc + "&srlimit=1&format=json&utf8=1") ?: return null
            val arr = org.json.JSONObject(s).getJSONObject("query").getJSONArray("search")
            if (arr.length() == 0) return null
            val title = arr.getJSONObject(0).getString("title")
            val key = java.net.URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20")
            val sum = get("https://" + lang + ".wikipedia.org/api/rest_v1/page/summary/" + key) ?: return null
            var ex = org.json.JSONObject(sum).optString("extract", "")
            if (ex.isBlank() || ex.contains("may refer to") || ex.contains("کئی معانی")) return null
            if (ex.length > 650) {
                val cut = ex.lastIndexOf('.', 650)
                ex = if (cut > 200) ex.substring(0, cut + 1) else ex.substring(0, 650) + "..."
            }
            return ex + "\n\n(Wikipedia: " + title + ")"
        } catch (e: Throwable) {
            return null
        }
    }
}

object Kb2 {
    private val CAP = """
pakistan|پاکستان|Islamabad|اسلام آباد
india|بھارت|New Delhi|نئی دہلی
india|ہندوستان|New Delhi|نئی دہلی
china|چین|Beijing|بیجنگ
afghanistan|افغانستان|Kabul|کابل
iran|ایران|Tehran|تہران
iraq|عراق|Baghdad|بغداد
saudi arabia|سعودی عرب|Riyadh|ریاض
turkey|ترکی|Ankara|انقرہ
egypt|مصر|Cairo|قاہرہ
united arab emirates|متحدہ عرب امارات|Abu Dhabi|ابوظہبی
uae|امارات|Abu Dhabi|ابوظہبی
qatar|قطر|Doha|دوحہ
kuwait|کویت|Kuwait City|کویت سٹی
oman|عمان|Muscat|مسقط
bahrain|بحرین|Manama|منامہ
jordan|اردن|Amman|عمّان
lebanon|لبنان|Beirut|بیروت
syria|شام|Damascus|دمشق
yemen|یمن|Sanaa|صنعاء
bangladesh|بنگلہ دیش|Dhaka|ڈھاکہ
nepal|نیپال|Kathmandu|کھٹمنڈو
bhutan|بھوٹان|Thimphu|تھمپو
maldives|مالدیپ|Malé|مالے
japan|جاپان|Tokyo|ٹوکیو
south korea|جنوبی کوریا|Seoul|سیول
north korea|شمالی کوریا|Pyongyang|پیانگ یانگ
indonesia|انڈونیشیا|Jakarta|جکارتہ
malaysia|ملائیشیا|Kuala Lumpur|کوالالمپور
singapore|سنگاپور|Singapore|سنگاپور
thailand|تھائی لینڈ|Bangkok|بینکاک
vietnam|ویتنام|Hanoi|ہنوئی
philippines|فلپائن|Manila|منیلا
myanmar|میانمار|Naypyidaw|نیپیداو
kazakhstan|قازقستان|Astana|آستانہ
uzbekistan|ازبکستان|Tashkent|تاشقند
azerbaijan|آذربائیجان|Baku|باکو
russia|روس|Moscow|ماسکو
ukraine|یوکرین|Kyiv|کیف
poland|پولینڈ|Warsaw|وارسا
germany|جرمنی|Berlin|برلن
france|فرانس|Paris|پیرس
italy|اٹلی|Rome|روم
spain|سپین|Madrid|میڈرڈ
portugal|پرتگال|Lisbon|لزبن
netherlands|ہالینڈ|Amsterdam|ایمسٹرڈیم
belgium|بیلجیم|Brussels|برسلز
switzerland|سوئٹزرلینڈ|Bern|برن
austria|آسٹریا|Vienna|ویانا
sweden|سویڈن|Stockholm|سٹاک ہوم
norway|ناروے|Oslo|اوسلو
denmark|ڈنمارک|Copenhagen|کوپن ہیگن
finland|فن لینڈ|Helsinki|ہیلسنکی
greece|یونان|Athens|ایتھنز
ireland|آئرلینڈ|Dublin|ڈبلن
united kingdom|برطانیہ|London|لندن
uk|برطانیہ|London|لندن
england|انگلینڈ|London|لندن
united states|امریکہ|Washington, D.C.|واشنگٹن ڈی سی
usa|امریکا|Washington, D.C.|واشنگٹن ڈی سی
america|امریکہ|Washington, D.C.|واشنگٹن ڈی سی
canada|کینیڈا|Ottawa|اوٹاوا
mexico|میکسیکو|Mexico City|میکسیکو سٹی
brazil|برازیل|Brasília|برازیلیا
argentina|ارجنٹائن|Buenos Aires|بیونس آئرس
chile|چلی|Santiago|سینٹیاگو
colombia|کولمبیا|Bogotá|بوگوٹا
peru|پیرو|Lima|لیما
cuba|کیوبا|Havana|ہوانا
australia|آسٹریلیا|Canberra|کینبرا
new zealand|نیوزی لینڈ|Wellington|ویلنگٹن
south africa|جنوبی افریقہ|Pretoria|پریٹوریا
nigeria|نائیجیریا|Abuja|ابوجا
kenya|کینیا|Nairobi|نیروبی
ethiopia|ایتھوپیا|Addis Ababa|ادیس ابابا
morocco|مراکش|Rabat|رباط
algeria|الجزائر|Algiers|الجزائر شہر
tunisia|تیونس|Tunis|تیونس شہر
libya|لیبیا|Tripoli|طرابلس
sudan|سوڈان|Khartoum|خرطوم
somalia|صومالیہ|Mogadishu|موغادیشو
""".trimIndent()

    private val FACTS = """
founder pakistan|بانی پاکستان|The founder of Pakistan is Muhammad Ali Jinnah, known as Quaid-e-Azam.|پاکستان کے بانی محمد علی جناح ہیں جنہیں قائداعظم کہا جاتا ہے۔
national poet|قومی شاعر|Pakistan's national poet is Allama Muhammad Iqbal.|پاکستان کے قومی شاعر علامہ محمد اقبال ہیں۔
national language pakistan|پاکستان قومی زبان|The national language of Pakistan is Urdu.|پاکستان کی قومی زبان اردو ہے۔
independence day pakistan|پاکستان یوم آزادی|Pakistan became independent on 14 August 1947.|پاکستان 14 اگست 1947 کو آزاد ہوا۔
pakistan day|یوم پاکستان|Pakistan Day is on 23 March, remembering the Lahore Resolution of 1940.|یوم پاکستان 23 مارچ کو منایا جاتا ہے، یہ 1940 کی قرارداد لاہور کی یاد میں ہے۔
provinces pakistan|پاکستان صوبے|Pakistan has four provinces: Punjab, Sindh, Khyber Pakhtunkhwa and Balochistan, plus Gilgit-Baltistan, Azad Kashmir and the Islamabad Capital Territory.|پاکستان میں چار صوبے ہیں: پنجاب، سندھ، خیبر پختونخوا اور بلوچستان، ساتھ گلگت بلتستان، آزاد کشمیر اور اسلام آباد کیپٹل ٹیریٹری۔
national animal pakistan|پاکستان قومی جانور|The national animal of Pakistan is the Markhor.|پاکستان کا قومی جانور مارخور ہے۔
national bird pakistan|پاکستان قومی پرندہ|The national bird of Pakistan is the Chukar partridge (chakor).|پاکستان کا قومی پرندہ چکور ہے۔
national flower pakistan|پاکستان قومی پھول|The national flower of Pakistan is jasmine (chambeli).|پاکستان کا قومی پھول چنبیلی ہے۔
national sport pakistan|پاکستان قومی کھیل|The national sport of Pakistan is field hockey.|پاکستان کا قومی کھیل ہاکی ہے۔
currency pakistan|پاکستان کرنسی|The currency of Pakistan is the Pakistani rupee.|پاکستان کی کرنسی پاکستانی روپیہ ہے۔
first prime minister pakistan|پاکستان پہلے وزیراعظم|The first prime minister of Pakistan was Liaquat Ali Khan.|پاکستان کے پہلے وزیراعظم لیاقت علی خان تھے۔
largest city pakistan|پاکستان بڑا شہر|The largest city of Pakistan is Karachi.|پاکستان کا سب سے بڑا شہر کراچی ہے۔
highest mountain pakistan|پاکستان بلند پہاڑ|The highest mountain in Pakistan is K2 at about 8,611 metres.|پاکستان کا سب سے بلند پہاڑ کے ٹو ہے، اس کی اونچائی تقریباً 8,611 میٹر ہے۔
longest river pakistan|پاکستان طویل دریا|The longest river in Pakistan is the Indus.|پاکستان کا سب سے طویل دریا دریائے سندھ ہے۔
national anthem pakistan|قومی ترانہ|Pakistan's national anthem, Qaumi Tarana, was written by Hafeez Jalandhari.|پاکستان کا قومی ترانہ حفیظ جالندھری نے لکھا۔
population pakistan|پاکستان آبادی|Pakistan has a population of over 240 million people.|پاکستان کی آبادی 24 کروڑ سے زیادہ ہے۔
surahs quran|قرآن سورتیں|The Quran has 114 surahs.|قرآن مجید میں 114 سورتیں ہیں۔
paras quran|قرآن پارے|The Quran is divided into 30 paras (juz).|قرآن مجید 30 پاروں میں تقسیم ہے۔
pillars islam|ارکان اسلام|The five pillars of Islam are Shahada, Salah, Zakat, Sawm (fasting) and Hajj.|اسلام کے پانچ ارکان ہیں: کلمہ شہادت، نماز، زکوٰۃ، روزہ اور حج۔
ramadan month|رمضان مہینہ|Ramadan is the ninth month of the Islamic calendar.|رمضان اسلامی کیلنڈر کا نواں مہینہ ہے۔
first revelation|پہلی وحی|The first revelation came to the Prophet in the Cave of Hira near Makkah.|پہلی وحی نبی کریم ﷺ پر مکہ کے قریب غارِ حرا میں نازل ہوئی۔
hijra year|ہجرت سال|The Hijra to Madinah took place in 622 CE.|ہجرتِ مدینہ 622 عیسوی میں ہوئی۔
kaaba located|کعبہ کہاں|The Kaaba is in Makkah, Saudi Arabia, inside Masjid al-Haram.|کعبہ مکہ مکرمہ، سعودی عرب میں مسجد الحرام کے اندر ہے۔
speed light|روشنی رفتار|Light travels at about 299,792 km per second.|روشنی کی رفتار تقریباً 299,792 کلومیٹر فی سیکنڈ ہے۔
boiling point water|پانی ابلتا|Water boils at 100 °C at sea level.|پانی سطحِ سمندر پر 100 ڈگری سینٹی گریڈ پر ابلتا ہے۔
freezing point water|پانی جمتا|Water freezes at 0 °C.|پانی 0 ڈگری سینٹی گریڈ پر جمتا ہے۔
how many planets|کتنے سیارے|There are eight planets in the solar system.|نظامِ شمسی میں آٹھ سیارے ہیں۔
closest planet sun|سورج قریب سیارہ|Mercury is the closest planet to the Sun.|سورج کے سب سے قریب سیارہ عطارد (Mercury) ہے۔
largest planet|بڑا سیارہ|Jupiter is the largest planet in the solar system.|نظامِ شمسی کا سب سے بڑا سیارہ مشتری ہے۔
gravity earth|زمین کشش|Gravity on Earth is about 9.8 m/s².|زمین پر کششِ ثقل تقریباً 9.8 میٹر فی سیکنڈ مربع ہے۔
bones human body|ہڈیاں انسانی جسم|An adult human body has 206 bones.|بالغ انسان کے جسم میں 206 ہڈیاں ہوتی ہیں۔
teeth adult|دانت بالغ|An adult has 32 teeth.|بالغ انسان کے 32 دانت ہوتے ہیں۔
heart chambers|دل خانے|The human heart has four chambers.|انسانی دل کے چار خانے ہوتے ہیں۔
normal body temperature|جسم درجہ حرارت|Normal body temperature is about 37 °C (98.6 °F).|جسم کا عام درجہ حرارت تقریباً 37 ڈگری سینٹی گریڈ (98.6 ف) ہوتا ہے۔
blood groups|خون گروپ|The main blood groups are A, B, AB and O, each positive or negative.|خون کے بنیادی گروپ A، B، AB اور O ہیں، ہر ایک مثبت یا منفی۔
formula water|پانی فارمولا|The chemical formula of water is H2O.|پانی کا کیمیائی فارمولا H2O ہے۔
formula salt|نمک فارمولا|The chemical formula of table salt is NaCl.|کھانے کے نمک کا کیمیائی فارمولا NaCl ہے۔
what photosynthesis|فوٹو سنتھیسس|Photosynthesis is how plants make food from sunlight, water and carbon dioxide, releasing oxygen.|فوٹو سنتھیسس وہ عمل ہے جس میں پودے سورج کی روشنی، پانی اور کاربن ڈائی آکسائیڈ سے خوراک بناتے اور آکسیجن چھوڑتے ہیں۔
symbol gold|سونا علامت|The chemical symbol of gold is Au.|سونے کی کیمیائی علامت Au ہے۔
value pi|پائی قیمت|The value of pi is about 3.14159.|پائی کی قیمت تقریباً 3.14159 ہے۔
how many continents|کتنے براعظم|There are seven continents: Asia, Africa, North America, South America, Antarctica, Europe and Australia.|سات براعظم ہیں: ایشیا، افریقہ، شمالی امریکہ، جنوبی امریکہ، انٹارکٹیکا، یورپ اور آسٹریلیا۔
how many oceans|کتنے سمندر|There are five oceans: Pacific, Atlantic, Indian, Southern and Arctic.|پانچ بڑے سمندر ہیں: بحرالکاہل، بحرِ اوقیانوس، بحرِ ہند، جنوبی اور بحرِ منجمد شمالی۔
largest ocean|بڑا سمندر|The Pacific is the largest ocean.|سب سے بڑا سمندر بحرالکاہل (Pacific) ہے۔
largest continent|بڑا براعظم|Asia is the largest continent.|سب سے بڑا براعظم ایشیا ہے۔
highest mountain world|دنیا بلند پہاڑ|Mount Everest is the highest mountain in the world at about 8,849 metres.|دنیا کا سب سے بلند پہاڑ ماؤنٹ ایورسٹ ہے، اونچائی تقریباً 8,849 میٹر۔
longest river world|دنیا طویل دریا|The Nile (about 6,650 km) is usually named the longest river, though some measurements make the Amazon longer.|دریائے نیل (تقریباً 6,650 کلومیٹر) کو عموماً سب سے طویل دریا کہا جاتا ہے، بعض پیمائشوں میں ایمیزون زیادہ لمبا آتا ہے۔
largest animal|بڑا جانور|The blue whale is the largest animal.|سب سے بڑا جانور نیلی وہیل ہے۔
fastest animal|تیز جانور|The cheetah is the fastest land animal (about 100 km/h in sprints).|خشکی کا سب سے تیز جانور چیتا ہے، چھوٹے فاصلے پر تقریباً 100 کلومیٹر فی گھنٹہ۔
tallest animal|لمبا جانور|The giraffe is the tallest animal.|سب سے لمبا جانور زرافہ ہے۔
days leap year|لیپ سال دن|A leap year has 366 days.|لیپ کے سال میں 366 دن ہوتے ہیں۔
days year|سال دن|A normal year has 365 days.|عام سال میں 365 دن ہوتے ہیں۔
first man moon|پہلا انسان چاند|Neil Armstrong was the first person on the Moon, on 20 July 1969 (Apollo 11).|چاند پر پہلے انسان نیل آرمسٹرانگ تھے، 20 جولائی 1969 کو (اپولو 11)۔
invented telephone|ٹیلیفون ایجاد|The telephone was invented by Alexander Graham Bell in 1876.|ٹیلیفون الیگزینڈر گراہم بیل نے 1876 میں ایجاد کیا۔
invented light bulb|بلب ایجاد|Thomas Edison made the first practical light bulb in 1879.|تھامس ایڈیسن نے 1879 میں پہلا عملی بلب بنایا۔
invented web|ویب ایجاد|The World Wide Web was invented by Tim Berners-Lee in 1989.|ورلڈ وائیڈ ویب ٹم برنرز لی نے 1989 میں ایجاد کیا۔
first world war|پہلی عالمی جنگ|The First World War lasted from 1914 to 1918.|پہلی عالمی جنگ 1914 سے 1918 تک جاری رہی۔
second world war|دوسری عالمی جنگ|The Second World War lasted from 1939 to 1945.|دوسری عالمی جنگ 1939 سے 1945 تک جاری رہی۔
pakistan world cup|پاکستان ورلڈ کپ|Pakistan won the 50-over Cricket World Cup in 1992 under Imran Khan, and the T20 World Cup in 2009.|پاکستان نے 1992 میں عمران خان کی قیادت میں ون ڈے ورلڈ کپ اور 2009 میں ٹی ٹوئنٹی ورلڈ کپ جیتا۔
united nations founded|اقوام متحدہ قیام|The United Nations was founded in 1945.|اقوام متحدہ 1945 میں قائم ہوئی۔
google founded|گوگل قیام|Google was founded in 1998 by Larry Page and Sergey Brin.|گوگل 1998 میں لیری پیج اور سرگے برن نے قائم کیا۔
what html|ایچ ٹی ایم ایل|HTML (HyperText Markup Language) is the language used to structure web pages.|HTML ویب صفحات کا ڈھانچہ بنانے والی زبان ہے۔
what css|سی ایس ایس|CSS (Cascading Style Sheets) controls the colors, fonts and layout of web pages.|CSS ویب صفحات کے رنگ، فونٹ اور ترتیب کو کنٹرول کرتی ہے۔
what javascript|جاوا اسکرپٹ|JavaScript is the programming language that makes web pages interactive.|جاوا اسکرپٹ وہ پروگرامنگ زبان ہے جو ویب صفحات کو متحرک بناتی ہے۔
what api|اے پی آئی|An API (Application Programming Interface) lets one program talk to another.|API وہ ذریعہ ہے جس سے ایک پروگرام دوسرے پروگرام سے بات کرتا ہے۔
pythagoras theorem|فیثاغورث|Pythagoras theorem: in a right-angled triangle, a² + b² = c² where c is the longest side.|فیثاغورث کا قاعدہ: قائمہ الزاویہ تکون میں a² + b² = c² ہوتا ہے، جہاں c سب سے لمبا ضلع ہے۔
sum angles triangle|تکون زاویے مجموعہ|The angles of a triangle add up to 180°.|تکون کے تینوں زاویوں کا مجموعہ 180 ڈگری ہوتا ہے۔
area circle|دائرہ رقبہ|The area of a circle is π × r².|دائرے کا رقبہ π × r² ہوتا ہے۔
circumference circle|دائرہ محیط|The circumference of a circle is 2 × π × r.|دائرے کا محیط 2 × π × r ہوتا ہے۔
what prime number|مفرد عدد|A prime number is greater than 1 and divisible only by 1 and itself, like 2, 3, 5, 7.|مفرد عدد وہ ہے جو 1 سے بڑا ہو اور صرف 1 اور اپنے آپ سے تقسیم ہو، جیسے 2، 3، 5، 7۔
age earth|زمین عمر|The Earth is about 4.5 billion years old.|زمین کی عمر تقریباً 4.5 ارب سال ہے۔
distance moon|چاند فاصلہ|The Moon is about 384,400 km from the Earth.|چاند زمین سے تقریباً 384,400 کلومیٹر دور ہے۔
largest country|بڑا ملک|Russia is the largest country by area.|رقبے کے لحاظ سے سب سے بڑا ملک روس ہے۔
smallest country|چھوٹا ملک|Vatican City is the smallest country in the world.|دنیا کا سب سے چھوٹا ملک ویٹیکن سٹی ہے۔
tallest building|بلند عمارت|The Burj Khalifa in Dubai is the tallest building at about 828 metres.|دبئی کا برج خلیفہ سب سے بلند عمارت ہے، اونچائی تقریباً 828 میٹر۔
largest desert|بڑا صحرا|Antarctica is the largest desert overall, and the Sahara is the largest hot desert.|مجموعی طور پر سب سے بڑا صحرا انٹارکٹیکا ہے، اور گرم صحراؤں میں سب سے بڑا صحارا ہے۔
largest lake|بڑی جھیل|The Caspian Sea is the largest lake by area; Lake Superior is the largest freshwater lake by area.|رقبے کے لحاظ سے سب سے بڑی جھیل بحیرہ کیسپین ہے، اور میٹھے پانی کی سب سے بڑی جھیل سپیریئر ہے۔
deepest point ocean|سمندر گہرا|The Mariana Trench is the deepest point in the oceans, about 11,000 metres deep.|سمندر کا سب سے گہرا مقام ماریانا ٹرینچ ہے، گہرائی تقریباً 11,000 میٹر۔
largest island|بڑا جزیرہ|Greenland is the largest island in the world.|دنیا کا سب سے بڑا جزیرہ گرین لینڈ ہے۔
most populous country|آبادی زیادہ ملک|India and China are the two most populous countries, each with more than 1.4 billion people.|بھارت اور چین سب سے زیادہ آبادی والے ممالک ہیں، ہر ایک کی آبادی 1.4 ارب سے زیادہ ہے۔
world population|دنیا آبادی|The world population passed 8 billion in 2022.|دنیا کی آبادی 2022 میں 8 ارب سے بڑھ گئی۔
what atom|ایٹم|An atom is the smallest unit of an element, made of protons, neutrons and electrons.|ایٹم کسی عنصر کی سب سے چھوٹی اکائی ہے، جو پروٹون، نیوٹرون اور الیکٹرون سے بنتا ہے۔
what dna|ڈی این اے|DNA is the molecule that carries the genetic instructions of living things.|ڈی این اے وہ سالمہ ہے جس میں جاندار چیزوں کی جینیاتی ہدایات ہوتی ہیں۔
discovered gravity|کشش ثقل دریافت|Isaac Newton described the law of gravity in the 1600s.|آئزک نیوٹن نے 1600 کی دہائی میں قانونِ کششِ ثقل بیان کیا۔
theory relativity|نظریہ اضافیت|The theory of relativity was developed by Albert Einstein.|نظریۂ اضافیت البرٹ آئن سٹائن نے پیش کیا۔
unit electric current|برقی رو اکائی|Electric current is measured in amperes (amps).|برقی رو کو ایمپیئر (ایمپس) میں ناپا جاتا ہے۔
speed sound|آواز رفتار|Sound travels at about 343 metres per second in air.|ہوا میں آواز کی رفتار تقریباً 343 میٹر فی سیکنڈ ہے۔
vitamin d|وٹامن ڈی|Vitamin D is made by the skin in sunlight, and helps bones stay strong.|وٹامن ڈی جلد میں دھوپ سے بنتا ہے اور ہڈیوں کو مضبوط رکھتا ہے۔
hottest planet|گرم سیارہ|Venus is the hottest planet.|سب سے گرم سیارہ زہرہ (Venus) ہے۔
red planet|سرخ سیارہ|Mars is called the Red Planet.|مریخ کو سرخ سیارہ کہا جاتا ہے۔
rainbow colors|قوس قزح رنگ|A rainbow has seven colors: red, orange, yellow, green, blue, indigo and violet.|قوسِ قزح کے سات رنگ ہیں: سرخ، نارنجی، پیلا، سبز، نیلا، گہرا نیلا اور بنفشی۔
symbol oxygen|آکسیجن علامت|The chemical symbol of oxygen is O.|آکسیجن کی کیمیائی علامت O ہے۔
symbol iron|لوہا علامت|The chemical symbol of iron is Fe.|لوہے کی کیمیائی علامت Fe ہے۔
symbol silver|چاندی علامت|The chemical symbol of silver is Ag.|چاندی کی کیمیائی علامت Ag ہے۔
what ram|ریم|RAM is the temporary memory a computer or phone uses while programs are running.|RAM وہ عارضی میموری ہے جو کمپیوٹر یا فون پروگرام چلاتے وقت استعمال کرتا ہے۔
what cpu|سی پی یو|The CPU is the processor, the brain of a computer.|CPU کمپیوٹر کا پروسیسر یعنی اس کا دماغ ہے۔
what bluetooth|بلوٹوتھ|Bluetooth is a short-range wireless technology, named after the Danish king Harald Bluetooth.|بلوٹوتھ کم فاصلے کی وائرلیس ٹیکنالوجی ہے، اس کا نام ڈنمارک کے بادشاہ ہیرالڈ بلوٹوتھ پر ہے۔
what wifi|وائی فائی|Wi-Fi is a wireless technology that connects devices to the internet through a router.|وائی فائی وائرلیس ٹیکنالوجی ہے جو ڈیوائسز کو راؤٹر کے ذریعے انٹرنیٹ سے جوڑتی ہے۔
what internet|انٹرنیٹ|The internet is a worldwide network of connected computers.|انٹرنیٹ دنیا بھر کے جڑے ہوئے کمپیوٹروں کا نیٹ ورک ہے۔
what artificial intelligence|مصنوعی ذہانت|Artificial intelligence (AI) is software that can do tasks that normally need human intelligence.|مصنوعی ذہانت (AI) ایسا سافٹ ویئر ہے جو وہ کام کر سکے جن کے لیے عموماً انسانی ذہانت چاہیے۔
founder microsoft|مائیکروسافٹ بانی|Microsoft was founded in 1975 by Bill Gates and Paul Allen.|مائیکروسافٹ 1975 میں بل گیٹس اور پال ایلن نے قائم کیا۔
founder apple|ایپل بانی|Apple was founded in 1976 by Steve Jobs, Steve Wozniak and Ronald Wayne.|ایپل 1976 میں اسٹیو جابز، اسٹیو وزنیاک اور رونالڈ وین نے قائم کیا۔
founder facebook|فیس بک بانی|Facebook was founded in 2004 by Mark Zuckerberg.|فیس بک 2004 میں مارک زکربرگ نے قائم کیا۔
founder amazon|ایمیزون بانی|Amazon was founded in 1994 by Jeff Bezos.|ایمیزون 1994 میں جیف بیزوس نے قائم کیا۔
what android|اینڈرائیڈ|Android is Google's mobile operating system, based on Linux.|اینڈرائیڈ گوگل کا موبائل آپریٹنگ سسٹم ہے جو لینکس پر مبنی ہے۔
what github|گٹ ہب|GitHub is a website for storing and sharing code using Git.|گٹ ہب وہ ویب سائٹ ہے جہاں Git کے ذریعے کوڈ محفوظ اور شیئر کیا جاتا ہے۔
what php|پی ایچ پی|PHP is a programming language mostly used to build websites on the server side.|PHP پروگرامنگ زبان ہے جو زیادہ تر سرور کی طرف ویب سائٹس بنانے میں استعمال ہوتی ہے۔
what sql|ایس کیو ایل|SQL is a language used to store, read and change data in databases.|SQL وہ زبان ہے جس سے ڈیٹا بیس میں ڈیٹا محفوظ، پڑھا اور تبدیل کیا جاتا ہے۔
how many prayers|کتنی نمازیں|Muslims pray five times a day: Fajr, Dhuhr, Asr, Maghrib and Isha.|مسلمان دن میں پانچ نمازیں پڑھتے ہیں: فجر، ظہر، عصر، مغرب اور عشاء۔
fard rakats|فرض رکعات|Fard rakats: Fajr 2, Dhuhr 4, Asr 4, Maghrib 3, Isha 4. Witr is 3 rakats.|فرض رکعات: فجر 2، ظہر 4، عصر 4، مغرب 3، عشاء 4۔ وتر 3 رکعات ہیں۔
zakat percent|زکوٰۃ فیصد|Zakat is 2.5 percent of savings that stay above the nisab for a year.|زکوٰۃ ان بچتوں کا ڈھائی فیصد ہے جو ایک سال تک نصاب سے اوپر رہیں۔
hajj month|حج مہینہ|Hajj takes place in Dhul Hijjah, the 12th month of the Islamic calendar.|حج ذوالحجہ میں ہوتا ہے جو اسلامی سال کا بارہواں مہینہ ہے۔
eid ul adha|عید الاضحی|Eid ul Adha is celebrated on 10 Dhul Hijjah.|عید الاضحیٰ 10 ذوالحجہ کو منائی جاتی ہے۔
eid ul fitr|عید الفطر|Eid ul Fitr is celebrated on 1 Shawwal, after Ramadan.|عید الفطر رمضان کے بعد یکم شوال کو منائی جاتی ہے۔
first caliph|پہلے خلیفہ|The first caliph of Islam was Abu Bakr (RA), followed by Umar, Uthman and Ali (RA).|اسلام کے پہلے خلیفہ حضرت ابوبکر صدیقؓ تھے، پھر حضرت عمرؓ، حضرت عثمانؓ اور حضرت علیؓ۔
longest surah|لمبی سورت|The longest surah of the Quran is Al-Baqarah.|قرآن کی سب سے لمبی سورت سورۃ البقرہ ہے۔
shortest surah|چھوٹی سورت|The shortest surah of the Quran is Al-Kawthar.|قرآن کی سب سے چھوٹی سورت سورۃ الکوثر ہے۔
capital punjab|پنجاب دارالحکومت|The capital of Punjab (Pakistan) is Lahore.|پنجاب کا دارالحکومت لاہور ہے۔
capital sindh|سندھ دارالحکومت|The capital of Sindh is Karachi.|سندھ کا دارالحکومت کراچی ہے۔
capital khyber pakhtunkhwa|خیبر پختونخوا دارالحکومت|The capital of Khyber Pakhtunkhwa is Peshawar.|خیبر پختونخوا کا دارالحکومت پشاور ہے۔
capital balochistan|بلوچستان دارالحکومت|The capital of Balochistan is Quetta.|بلوچستان کا دارالحکومت کوئٹہ ہے۔
area pakistan|پاکستان رقبہ|Pakistan covers about 881,913 square kilometres.|پاکستان کا رقبہ تقریباً 881,913 مربع کلومیٹر ہے۔
jinnah born|جناح پیدائش|Quaid-e-Azam was born on 25 December 1876 in Karachi and died on 11 September 1948.|قائداعظم 25 دسمبر 1876 کو کراچی میں پیدا ہوئے اور 11 ستمبر 1948 کو وفات پائی۔
iqbal born|اقبال پیدائش|Allama Iqbal was born on 9 November 1877 in Sialkot and died on 21 April 1938.|علامہ اقبال 9 نومبر 1877 کو سیالکوٹ میں پیدا ہوئے اور 21 اپریل 1938 کو وفات پائی۔
constitution pakistan|پاکستان آئین|Pakistan's current constitution was adopted in 1973.|پاکستان کا موجودہ آئین 1973 میں نافذ ہوا۔
flag pakistan|پاکستان پرچم|The Pakistani flag is green with a white stripe, a crescent and a star. The white stripe stands for minorities.|پاکستان کا پرچم سبز ہے جس میں سفید پٹی، چاند اور ستارہ ہے۔ سفید پٹی اقلیتوں کی علامت ہے۔
mohenjo daro|موہنجو داڑو|Mohenjo-daro is an ancient Indus Valley city in Sindh, built about 2500 BCE.|موہنجو داڑو سندھ میں وادیٔ سندھ کا قدیم شہر ہے جو تقریباً 2500 قبل مسیح میں بنا۔
khewra salt mine|کھیوڑہ نمک کان|The Khewra Salt Mine in Punjab is one of the largest salt mines in the world.|پنجاب کی کھیوڑہ نمک کی کان دنیا کی بڑی کانوں میں سے ایک ہے۔
tarbela dam|تربیلا ڈیم|Tarbela Dam on the Indus is one of the largest earth-filled dams in the world.|دریائے سندھ پر تربیلا ڈیم دنیا کے بڑے مٹی سے بھرے ڈیموں میں سے ایک ہے۔
mughal empire founder|مغل سلطنت بانی|The Mughal Empire was founded by Babur in 1526.|مغل سلطنت کی بنیاد بابر نے 1526 میں رکھی۔
taj mahal|تاج محل|The Taj Mahal was built by Emperor Shah Jahan and completed around 1653.|تاج محل شہنشاہ شاہ جہاں نے بنوایا اور تقریباً 1653 میں مکمل ہوا۔
berlin wall|دیوار برلن|The Berlin Wall fell in 1989.|دیوارِ برلن 1989 میں گرائی گئی۔
titanic sank|ٹائی ٹینک|The Titanic sank in 1912.|ٹائی ٹینک 1912 میں ڈوبا۔
columbus reached|کولمبس|Christopher Columbus reached the Americas in 1492.|کرسٹوفر کولمبس 1492 میں امریکہ پہنچا۔
american independence|امریکہ آزادی|The United States declared independence in 1776.|امریکہ نے 1776 میں آزادی کا اعلان کیا۔
days week|ہفتے دن|A week has 7 days.|ایک ہفتے میں 7 دن ہوتے ہیں۔
months year|سال مہینے|A year has 12 months.|ایک سال میں 12 مہینے ہوتے ہیں۔
minutes hour|گھنٹے منٹ|An hour has 60 minutes, and a day has 24 hours.|ایک گھنٹے میں 60 منٹ اور ایک دن میں 24 گھنٹے ہوتے ہیں۔
letters english alphabet|انگریزی حروف تہجی|The English alphabet has 26 letters.|انگریزی حروفِ تہجی میں 26 حروف ہیں۔
most spoken language|زبان زیادہ بولی|Mandarin Chinese has the most native speakers, and English is the most widely spoken language overall.|سب سے زیادہ مادری زبان والے چینی (مینڈرن) بولتے ہیں، اور مجموعی طور پر انگریزی سب سے زیادہ پھیلی ہوئی زبان ہے۔
largest bird|بڑا پرندہ|The ostrich is the largest bird.|سب سے بڑا پرندہ شتر مرغ ہے۔
smallest bird|چھوٹا پرندہ|The bee hummingbird is the smallest bird.|سب سے چھوٹا پرندہ بی ہمنگ برڈ ہے۔
first modern olympics|اولمپکس پہلے|The first modern Olympic Games were held in Athens in 1896, and the Olympics happen every four years.|جدید اولمپکس کا پہلا مقابلہ 1896 میں ایتھنز میں ہوا، اور اولمپکس ہر چار سال بعد ہوتے ہیں۔
world cup 2022|ورلڈ کپ 2022|Argentina won the 2022 FIFA World Cup in Qatar.|ارجنٹائن نے قطر میں 2022 کا فیفا ورلڈ کپ جیتا۔
players football team|فٹ بال کھلاڑی|A football team has 11 players on the field.|فٹ بال ٹیم کے میدان میں 11 کھلاڑی ہوتے ہیں۔
overs odi|ون ڈے اوورز|An ODI cricket match has 50 overs per side, and a T20 match has 20 overs.|ون ڈے کرکٹ میچ میں ہر ٹیم کے 50 اوور ہوتے ہیں، اور ٹی ٹوئنٹی میں 20۔
chess pieces|شطرنج مہرے|In chess each player has 16 pieces, and the board has 64 squares.|شطرنج میں ہر کھلاڑی کے 16 مہرے ہوتے ہیں اور بورڈ پر 64 خانے ہوتے ہیں۔
currency usa|امریکہ کرنسی|The currency of the USA is the US dollar.|امریکہ کی کرنسی امریکی ڈالر ہے۔
currency saudi arabia|سعودی عرب کرنسی|The currency of Saudi Arabia is the riyal.|سعودی عرب کی کرنسی ریال ہے۔
currency uae|امارات کرنسی|The currency of the UAE is the dirham.|متحدہ عرب امارات کی کرنسی درہم ہے۔
currency india|بھارت کرنسی|The currency of India is the Indian rupee.|بھارت کی کرنسی بھارتی روپیہ ہے۔
currency japan|جاپان کرنسی|The currency of Japan is the yen.|جاپان کی کرنسی ین ہے۔
currency china|چین کرنسی|The currency of China is the yuan (renminbi).|چین کی کرنسی یوآن (رینمنبی) ہے۔
currency turkey|ترکی کرنسی|The currency of Turkey is the Turkish lira.|ترکی کی کرنسی ترک لیرا ہے۔
currency britain|برطانیہ کرنسی|The currency of the United Kingdom is the pound sterling.|برطانیہ کی کرنسی پاؤنڈ سٹرلنگ ہے۔
tallest waterfall|بلند آبشار|Angel Falls in Venezuela is the tallest waterfall, about 979 metres high.|وینزویلا کی اینجل فالز سب سے بلند آبشار ہے، اونچائی تقریباً 979 میٹر۔
""".trimIndent()

    private fun capRows(): List<List<String>> = CAP.lines().map { it.split("|") }.filter { it.size == 4 }
    private fun factRows(): List<List<String>> = FACTS.lines().map { it.split("|") }.filter { it.size == 4 }

    fun answer(ql: String, q: String, ur: Boolean): String? {
        val en = ql.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()
        val uTok = q.split(Regex("[\\s،۔؟?!.,]+")).filter { it.isNotEmpty() }.toSet()
        val askCap = en.contains("capital") || uTok.contains("دارالحکومت") || uTok.contains("راجدھانی") || uTok.contains("کیپیٹل")
        if (askCap) {
            var best: List<String>? = null
            var bl = 0
            for (r in capRows()) {
                val hitEn = if (r[0].contains(' ')) ql.contains(r[0]) else en.contains(r[0])
                val hitUr = q.contains(r[1])
                if ((hitEn || hitUr) && r[0].length > bl) {
                    best = r
                    bl = r[0].length
                }
            }
            if (best != null) {
                val cn = best[0].split(' ').joinToString(" ") { w -> w.replaceFirstChar { c -> c.uppercase() } }
                return if (ur) best[1] + " کا دارالحکومت " + best[3] + " ہے۔" else "The capital of " + cn + " is " + best[2] + "."
            }
        }
        for (r in factRows()) {
            val ke = r[0].split(' ').filter { it.isNotEmpty() }
            val ku = r[1].split(' ').filter { it.isNotEmpty() }
            val okEn = ke.isNotEmpty() && ke.all { en.contains(it) }
            val okUr = ku.isNotEmpty() && ku.all { uTok.contains(it) }
            if (okEn || okUr) return if (ur) r[3] else r[2]
        }
        return null
    }
}

// ======================= Roman Urdu understanding (Urdu written with English letters) =======================

object RomanUrdu {
    val rom: Map<String, String> = mapOf(
        "sher" to "lion", "babbar" to "tiger", "haathi" to "elephant", "hathi" to "elephant", "unth" to "camel",
        "ghora" to "horse", "gaye" to "cow", "gai" to "cow", "bakri" to "goat", "bheir" to "sheep", "kutta" to "dog",
        "billi" to "cat", "khargosh" to "rabbit", "bandar" to "monkey", "reech" to "bear", "bheriya" to "wolf",
        "lomri" to "fox", "hiran" to "deer", "zarafa" to "giraffe", "magarmach" to "crocodile", "saanp" to "snake",
        "machli" to "fish", "uqab" to "eagle", "tota" to "parrot", "mor" to "peacock", "ullu" to "owl",
        "murghi" to "hen", "titli" to "butterfly", "makri" to "spider", "kachwa" to "turtle", "chidiya" to "bird",
        "pahar" to "mountain", "paharon" to "mountains", "samundar" to "sea", "darya" to "river", "jheel" to "lake",
        "raat" to "night", "din" to "daytime", "subah" to "morning", "shaam" to "evening", "chand" to "moon",
        "sitare" to "stars", "sitara" to "star", "suraj" to "sun", "badal" to "clouds", "barish" to "rain",
        "barf" to "snow", "aag" to "fire", "darakht" to "tree", "ped" to "tree", "jungle" to "forest",
        "phool" to "flower", "phoolon" to "flowers", "gulab" to "rose", "bagh" to "garden", "registan" to "desert",
        "aasman" to "sky", "asman" to "sky", "ghar" to "house", "masjid" to "mosque", "makan" to "building",
        "pul" to "bridge", "qila" to "castle", "gaari" to "car", "gadi" to "car", "kashti" to "boat",
        "jahaz" to "ship", "sadak" to "road", "shehr" to "city", "gaon" to "village", "khet" to "field",
        "larka" to "boy", "larki" to "girl", "aurat" to "woman", "aadmi" to "man", "bacha" to "child",
        "bachon" to "children", "buzurg" to "elderly man", "dulhan" to "bride", "roti" to "bread", "chawal" to "rice",
        "doodh" to "milk", "chai" to "tea", "anda" to "egg", "aam" to "mango", "seb" to "apple", "kela" to "banana",
        "angoor" to "grapes", "tarbooz" to "watermelon", "laal" to "red", "lal" to "red", "neela" to "blue",
        "nila" to "blue", "hara" to "green", "peela" to "yellow", "pila" to "yellow", "kala" to "black",
        "safed" to "white", "gulabi" to "pink", "narangi" to "orange", "bhoora" to "brown", "bara" to "big",
        "badi" to "big", "chota" to "small", "choti" to "small", "khoobsurat" to "beautiful", "sundar" to "beautiful",
        "purana" to "old", "naya" to "new", "par" to "on", "mein" to "in", "me" to "in", "andar" to "inside",
        "saath" to "with", "neeche" to "under", "upar" to "above", "samne" to "in front of", "aur" to "and",
        "baghair" to "without", "hawai" to "flying",
        "tendua" to "leopard", "chita" to "cheetah", "gainda" to "rhino", "gadha" to "donkey", "bhains" to "buffalo",
        "chooha" to "mouse", "kauwa" to "crow", "kabootar" to "pigeon", "machar" to "mosquito", "makhi" to "fly",
        "chhipkali" to "lizard", "kekra" to "crab", "dil" to "heart", "dimagh" to "brain", "aankh" to "eye",
        "kaan" to "ear", "haath" to "hand", "dant" to "tooth", "ustad" to "teacher", "kisan" to "farmer",
        "sona" to "gold", "chandi" to "silver", "heera" to "diamond", "paani" to "water", "pani" to "water",
        "namak" to "salt", "chini" to "sugar", "shehad" to "honey", "pyaz" to "onion", "lehsan" to "garlic",
        "mirch" to "chili", "khira" to "cucumber", "baingan" to "eggplant", "kitab" to "book", "qalam" to "pen",
        "darwaza" to "door", "khirki" to "window", "sheesha" to "mirror", "chabi" to "key", "chatri" to "umbrella",
        "joota" to "shoe", "jootay" to "shoe", "topi" to "hat", "paisa" to "money", "kuta" to "dog", "gaadi" to "car"
    )

    private val markers = setOf(
        "aap", "ap", "tum", "tumhara", "tumhari", "mujhe", "mera", "meri", "mere", "hai", "hain", "kya", "kaise", "kaisa",
        "kaisi", "kaisay", "kahan", "kab", "kyun", "kyon", "kaun", "kon", "kitna", "kitne", "kitni", "batao", "bataiye",
        "bataen", "dein", "ka", "ki", "ko", "mein", "nahi", "nahin", "haan", "theek", "thik", "shukriya", "salam", "assalam",
        "khuda", "hafiz", "madad", "naam", "karo", "kijiye", "sakte", "sakta", "chahiye", "abhi", "aaj", "kal", "bhi", "aur",
        "yeh", "woh", "iska", "uska", "hoon", "hun", "ho", "kidhar", "konsa", "konsi", "samjhao", "sunao", "likho", "dikhao",
        "rehta", "rehti", "rehte", "hota", "hoti", "hote", "tasveer", "tasvir", "tasweer", "banao", "bana", "tarjuma"
    )

    private val rw = mapOf(
        "waqt" to "time", "baje" to "time", "tareekh" to "date", "tarikh" to "date", "sikka" to "coin", "paansa" to "dice",
        "pansa" to "dice", "latifa" to "joke", "lateefa" to "joke", "chutkula" to "joke", "iqtibas" to "quote", "qaul" to "quote",
        "madad" to "help", "shukriya" to "thanks", "mehrbani" to "thanks", "naam" to "name", "batao" to "tell", "bataiye" to "tell",
        "bataen" to "tell", "rang" to "color", "kahan" to "where", "kidhar" to "where", "rehta" to "live", "rehti" to "live",
        "rehte" to "live", "kaun" to "who", "kon" to "who", "kya" to "what", "kab" to "when", "kyun" to "why", "kyon" to "why",
        "kitna" to "how much", "kitne" to "how many", "kitni" to "how many", "kaise" to "how", "kaisa" to "how", "kaisay" to "how",
        "plus" to "+", "jama" to "+", "minus" to "-", "ghata" to "-", "tafreeq" to "-", "guna" to "*", "zarb" to "*", "taqseem" to "/",
        "tarjuma" to "translate", "samjhao" to "explain", "sunao" to "tell", "likho" to "write", "dikhao" to "show"
    )

    private val drop = setOf(
        "ka", "ki", "ke", "ko", "mein", "hai", "hain", "ho", "hun", "hoon", "aap", "ap", "tum", "mujhe", "mera", "meri", "mere",
        "karo", "kijiye", "dein", "do", "aur", "bhi", "yeh", "woh", "abhi", "hota", "hoti", "hote", "sakte", "sakta", "chahiye",
        "tumhara", "tumhari", "nahi", "nahin", "haan", "theek", "thik", "hafiz", "alaikum"
    )

    private val phrases = listOf(
        Pair(Regex("\\b(kaise|kaisay|kaisa|kaisi) (ho|hain|hai|hein)\\b"), "how are you"),
        Pair(Regex("\\bkya haal( hai| hain)?\\b"), "how are you"),
        Pair(Regex("\\bhaal chaal\\b"), "how are you"),
        Pair(Regex("\\b(assalam ?o? ?alaikum|assalamualaikum|salam|salaam)\\b"), "hello"),
        Pair(Regex("\\b(khuda|allah) hafiz\\b"), "bye"),
        Pair(Regex("\\bkitne baje\\b|\\bkya waqt\\b|\\bwaqt kya\\b"), "what time"),
        Pair(Regex("\\baaj (ki )?(tareekh|tarikh|date)\\b|\\b(tareekh|tarikh) kya\\b"), "date today"),
        Pair(Regex("\\b([a-z]+) (ka|ki) (capital|rajdhani|darulhukumat|dar ul hukumat)\\b"), "capital of $1")
    )

    fun isRoman(low: String): Boolean {
        if (low.any { it in '\u0600'..'\u06FF' }) return false
        val toks = Regex("[a-z]+").findAll(low).map { it.value }.toList()
        if (toks.isEmpty()) return false
        val hits = toks.count { markers.contains(it) }
        return hits >= 1 && hits * 3 >= toks.size
    }

    /** Returns the message in simple English words, or null when it is not Roman Urdu. */
    fun normalize(low: String): String? {
        if (!isRoman(low)) return null
        var t = low
        for (p in phrases) t = p.first.replace(t, p.second)
        val out = ArrayList<String>()
        for (w in Regex("[a-z]+|[0-9]+|[+*/=-]").findAll(t).map { it.value }) {
            if (drop.contains(w)) continue
            out.add(rw[w] ?: rom[w] ?: w)
        }
        return out.joinToString(" ").trim().ifBlank { low }
    }
}

// ======================= FSA AI (offline assistant built into the app) =======================

object FsaAi {
    private class Qa(val keys: List<String>, val en: String, val ur: String)

    private val rnd = java.util.Random()

    private val qa = listOf(
        Qa(listOf("hello", "hi", "hey", "salam", "assalam", "aoa", "سلام", "ہیلو", "السلام"),
            "Assalam o Alaikum! I am FSA AI, your offline helper inside BT Chat. Ask me about the app, the time, or a calculation. Type \"help\" to see what I can do.",
            "السلام علیکم! میں FSA AI ہوں، BT Chat کے اندر آپ کا آف لائن مددگار۔ مجھ سے ایپ، وقت یا حساب کے بارے میں پوچھیں۔ \"help\" لکھیں تو بتاؤں گا میں کیا کر سکتا ہوں۔"),
        Qa(listOf("who are you", "your name", "what are you", "tum kon", "aap kon", "kaun ho", "کون ہو", "آپ کون", "تمہارا نام", "آپ کا نام"),
            "I am FSA AI, a small assistant built into BT Chat. I work fully offline, so nothing you write to me leaves your phone. I am not a big AI model, so I can help with the app and simple everyday things.",
            "میں FSA AI ہوں، BT Chat میں بنا ہوا ایک چھوٹا اسسٹنٹ۔ میں مکمل آف لائن ہوں، اس لیے آپ کی کوئی بات فون سے باہر نہیں جاتی۔ میں کوئی بڑا AI ماڈل نہیں، ایپ اور روزمرہ کی سادہ باتوں میں مدد کر سکتا ہوں۔"),
        Qa(listOf("thanks", "thank you", "shukriya", "shukria", "jazak", "شکریہ", "جزاک"),
            "You are welcome! Ask me anything else about the app.",
            "کوئی بات نہیں! ایپ کے بارے میں اور کچھ پوچھنا ہو تو بتائیں۔"),
        Qa(listOf("bye", "goodbye", "allah hafiz", "khuda hafiz", "اللہ حافظ", "خدا حافظ"),
            "Allah Hafiz! Take care.", "اللہ حافظ! خیال رکھیے گا۔"),
        Qa(listOf("how are you", "kaisay ho", "kaise ho", "kia hal", "kya haal", "کیسے ہو", "کیا حال"),
            "I am doing well, thank you! How can I help you?", "میں ٹھیک ہوں، شکریہ! بتائیں میں آپ کی کیا مدد کروں؟"),
        Qa(listOf("help", "what can you do", "madad", "مدد"),
            "I can help with:\n\u2022 How to add a friend, connect and chat\n\u2022 Voice messages, video calls, status\n\u2022 Mesh network, tower mode, app lock, backup\n\u2022 Notifications and battery problems\n\u2022 Time, date, battery level\n\u2022 Calculations (for example 12*5 or 15% of 200)\n\u2022 Coin flip, dice, a joke",
            "میں ان میں مدد کر سکتا ہوں:\n\u2022 دوست شامل کرنا، جڑنا اور چیٹ کرنا\n\u2022 وائس میسیج، ویڈیو کال، اسٹیٹس\n\u2022 مَیش نیٹ ورک، ٹاور موڈ، ایپ لاک، بیک اپ\n\u2022 نوٹیفکیشن اور بیٹری کے مسائل\n\u2022 وقت، تاریخ، بیٹری لیول\n\u2022 حساب (مثلاً 12*5 یا 200 کا 15%)\n\u2022 سکہ اچھالنا، پانسہ، لطیفہ"),
        Qa(listOf("add friend", "add a friend", "add contact", "how to connect", "how do i connect", "connect kaise", "kaise connect", "dost add", "friend id", "دوست شامل", "کیسے جڑ", "آئی ڈی"),
            "To add a friend: tap + on the Chats tab, type the 8-digit ID shown in your friend's Me tab and tap Add. Keep BT Chat open on both phones with Bluetooth on. You can also tap \"Scan for nearby users\" or choose a phone you have already paired.",
            "دوست شامل کرنے کے لیے: Chats ٹیب میں + دبائیں، دوست کے Me ٹیب میں نظر آنے والی 8 ہندسوں کی ID لکھیں اور Add دبائیں۔ دونوں فونز پر بلوٹوتھ آن اور BT Chat کھلی رکھیں۔ آپ \"قریبی لوگ ڈھونڈیں\" بھی دبا سکتے ہیں یا پہلے سے جوڑا ہوا فون چن سکتے ہیں۔"),
        Qa(listOf("not connecting", "not connect", "cannot connect", "connection problem", "slow connect", "connect nahi", "connect nahin", "جڑ نہیں", "کنیکٹ نہیں", "کنکشن"),
            "If phones do not connect: 1) turn Bluetooth on for both, 2) open BT Chat on both phones, 3) stay within about 10 metres, 4) allow Nearby devices or Location when asked, 5) wait up to 20 seconds. If it still fails, switch Bluetooth off and on again on both phones.",
            "اگر فون نہیں جڑ رہے: 1) دونوں میں بلوٹوتھ آن کریں، 2) دونوں پر BT Chat کھولیں، 3) تقریباً 10 میٹر کے اندر رہیں، 4) جب مانگے تو Nearby devices یا Location کی اجازت دیں، 5) 20 سیکنڈ تک انتظار کریں۔ پھر بھی نہ جڑے تو دونوں فونز میں بلوٹوتھ بند کر کے دوبارہ آن کریں۔"),
        Qa(listOf("voice message", "voice note", "voice msg", "وائس میسیج", "voice"),
            "To send a voice message, tap the microphone button next to the text box, speak, then tap the send arrow. Tap a voice message to play it. The other phone must be connected.",
            "وائس میسیج بھیجنے کے لیے ٹیکسٹ باکس کے ساتھ مائیک کا بٹن دبائیں، بولیں، پھر بھیجنے کا تیر دبائیں۔ وائس میسیج پر ٹیپ کرنے سے وہ چلتا ہے۔ دوسرا فون جڑا ہونا چاہیے۔"),
        Qa(listOf("video call", "video", "ویڈیو"),
            "For a video call, open a chat and tap the camera button at the top. The other phone must be directly connected. The picture is small and a little blurry because Bluetooth is slow, but it fills the screen.",
            "ویڈیو کال کے لیے چیٹ کھولیں اور اوپر کیمرے کا بٹن دبائیں۔ دوسرا فون براہِ راست جڑا ہونا چاہیے۔ بلوٹوتھ سست ہونے کی وجہ سے تصویر چھوٹی اور تھوڑی دھندلی ہوتی ہے مگر پوری سکرین پر آتی ہے۔"),
        Qa(listOf("voice call", "how to call", "call kaise", "make a call", "کال کیسے", "کال کرنا"),
            "To call, open the chat and tap the green phone button. Use the speaker button during the call if needed, and use earphones to avoid echo.",
            "کال کرنے کے لیے چیٹ کھولیں اور ہرا فون کا بٹن دبائیں۔ ضرورت ہو تو کال میں سپیکر کا بٹن استعمال کریں، اور ایکو سے بچنے کے لیے ہیڈفون لگائیں۔"),
        Qa(listOf("status", "اسٹیٹس"),
            "Open the Status tab and tap + to post text or a photo. It lasts 24 hours and reaches your contacts whenever they are connected.",
            "Status ٹیب کھولیں اور متن یا تصویر لگانے کے لیے + دبائیں۔ یہ 24 گھنٹے رہتا ہے اور آپ کے contacts کو جڑتے ہی پہنچ جاتا ہے۔"),
        Qa(listOf("mesh", "relay", "tower", "ٹاور", "مَیش", "میش"),
            "Mesh lets messages hop through other phones to reach people who are out of range. In Me, turn on \"Help the network\" to relay, or Tower mode for a spare phone left plugged in. Everything is end-to-end encrypted, so relay phones cannot read it.",
            "مَیش میں میسیج دوسرے فونز کے ذریعے آگے جا کر رینج سے باہر لوگوں تک پہنچتے ہیں۔ Me میں \"نیٹ ورک کی مدد\" آن کریں، یا فالتو فون کے لیے ٹاور موڈ۔ سب کچھ شروع سے آخر تک انکرپٹ ہے، اس لیے بیچ والے فون اسے پڑھ نہیں سکتے۔"),
        Qa(listOf("app lock", "pin", "lock", "fingerprint", "لاک", "پن", "فنگر"),
            "Go to Me \u2192 App lock, switch it on and create a 4 to 6 digit PIN. You can also use fingerprint and choose the auto-lock time.",
            "Me \u2192 ایپ لاک میں جائیں، اسے آن کریں اور 4 سے 6 ہندسوں کا پن بنائیں۔ آپ فنگر پرنٹ اور خود لاک ہونے کا وقت بھی چن سکتے ہیں۔"),
        Qa(listOf("backup", "restore", "بیک اپ"),
            "In Me \u2192 Backup and sharing, tap \"Back up chats\" to save a file in Downloads. On a new phone choose \"Restore from backup\". After restoring, a contact may need \"Reset security code\" once.",
            "Me \u2192 بیک اپ اور شیئرنگ میں \"چیٹ کا بیک اپ بنائیں\" دبائیں تو فائل Downloads میں محفوظ ہو جاتی ہے۔ نئے فون پر \"بیک اپ سے واپس لائیں\" چنیں۔ واپس لانے کے بعد کسی contact پر ایک بار \"سیکیورٹی کوڈ ری سیٹ\" کرنا پڑ سکتا ہے۔"),
        Qa(listOf("language", "urdu", "english", "dark mode", "dark", "زبان", "اردو", "ڈارک"),
            "Go to Me \u2192 Language and appearance to switch between English and Urdu and to turn Dark mode on or off.",
            "Me \u2192 زبان اور ظاہری شکل میں جا کر انگریزی اور اردو بدلیں اور ڈارک موڈ آن یا آف کریں۔"),
        Qa(listOf("notification", "notifications", "not getting messages", "background", "battery", "نوٹیفکیشن", "بیٹری", "پس منظر"),
            "To get messages and calls when the app is closed: allow Notifications, set Battery to unrestricted, and allow Auto-start. You will find shortcuts in Me \u2192 Keep BT Chat running. Also lock the app in the Recent apps list.",
            "ایپ بند ہونے پر میسیج اور کالز لینے کے لیے: نوٹیفکیشن کی اجازت دیں، بیٹری کو بغیر پابندی کریں اور آٹو سٹارٹ کی اجازت دیں۔ Me \u2192 BT Chat کو چلتا رکھیں میں شارٹ کٹ مل جائیں گے۔ ایپ کو Recent apps میں لاک بھی کر دیں۔"),
        Qa(listOf("nearby", "auto connect", "auto-connect", "without pairing", "pairing", "pair", "قریب", "خود جڑ"),
            "Turn on Me \u2192 \"Auto-connect to nearby users\" to find phones that have BT Chat without pairing. New people appear as requests you can accept or block. Android may ask for the Nearby devices or Location permission.",
            "Me \u2192 \"قریبی لوگوں سے خود جڑیں\" آن کریں تو بغیر pair کیے وہ فون مل جاتے ہیں جن پر BT Chat ہے۔ نئے لوگ درخواست کی صورت میں آتے ہیں جنہیں آپ قبول یا بلاک کر سکتے ہیں۔ اینڈرائیڈ Nearby devices یا Location کی اجازت مانگ سکتا ہے۔"),
        Qa(listOf("secure", "security", "encrypt", "encryption", "safe", "private", "privacy", "محفوظ", "انکرپشن", "سیکیورٹی"),
            "Everything between phones is encrypted. In a chat's menu choose \"Security code\" and compare the code with your friend in person to be sure nobody is in the middle. Nothing you write to me leaves your phone.",
            "فونز کے درمیان سب کچھ انکرپٹڈ ہے۔ چیٹ کے مینو میں \"سیکیورٹی کوڈ\" چنیں اور اپنے دوست کے ساتھ آمنے سامنے کوڈ ملائیں تاکہ یقین ہو کہ بیچ میں کوئی نہیں۔ جو کچھ آپ مجھے لکھتے ہیں وہ فون سے باہر نہیں جاتا۔"),
        Qa(listOf("share app", "share this app", "send app", "apk", "ایپ شیئر", "ایپ بھیج"),
            "Me \u2192 Backup and sharing \u2192 \"Share this app\", or in a chat tap the paperclip and choose \"This app (APK)\" to send the app by Bluetooth to a nearby phone.",
            "Me \u2192 بیک اپ اور شیئرنگ \u2192 \"یہ ایپ شیئر کریں\"، یا چیٹ میں کلپ دبا کر \"یہ ایپ (APK)\" چنیں تاکہ ایپ بلوٹوتھ سے قریبی فون کو بھیج سکیں۔"),
        Qa(listOf("delete chat", "clear chat", "block", "delete message", "ڈیلیٹ", "بلاک"),
            "Press and hold a message to delete it. Open the \u22EE menu in a chat to clear the chat, block someone, mute it or pin it.",
            "میسیج پر دیر تک دبائیں تو وہ ڈیلیٹ ہو سکتا ہے۔ چیٹ میں \u22EE مینو سے چیٹ صاف کریں، کسی کو بلاک کریں، آواز بند کریں یا اوپر لگائیں۔"),
        Qa(listOf("range", "distance", "how far", "meter", "metre", "فاصلہ", "رینج"),
            "Bluetooth reaches about 10 metres directly. With the mesh, messages can hop through other phones to go further.",
            "بلوٹوتھ براہِ راست تقریباً 10 میٹر تک پہنچتا ہے۔ مَیش میں میسیج دوسرے فونز کے ذریعے آگے جا سکتے ہیں۔"),
        Qa(listOf("profile", "photo", "my name", "change name", "پروفائل", "تصویر", "نام بدل"),
            "Open Me. Tap your picture to set a photo, type a new name and tap Save name.",
            "Me کھولیں۔ تصویر لگانے کے لیے اپنی تصویر پر ٹیپ کریں، نیا نام لکھیں اور نام محفوظ کریں دبائیں۔"),
        Qa(listOf("send photo", "send file", "send video", "file", "attach", "فائل", "تصویر بھیج"),
            "In a chat tap the paperclip to take a photo, record a video, or pick a photo, video or file. Press and hold a received file to save it to your phone or share it.",
            "چیٹ میں کلپ دبا کر تصویر کھینچیں، ویڈیو ریکارڈ کریں، یا تصویر، ویڈیو یا فائل چنیں۔ موصول فائل پر دیر تک دبا کر اسے فون میں محفوظ یا شیئر کریں۔"),
        Qa(listOf("who made", "developer", "who built", "created you", "ڈیولپر", "کس نے بنایا", "بنانے والا"),
            "BT Chat was built by Aoun Abbas.", "BT Chat کو عون عباس نے بنایا ہے۔"),
        Qa(listOf("internet", "wifi", "data", "انٹرنیٹ"),
            "BT Chat needs no internet. Everything works over Bluetooth, and I work offline too.",
            "BT Chat کو انٹرنیٹ کی ضرورت نہیں۔ سب کچھ بلوٹوتھ پر چلتا ہے، اور میں بھی آف لائن ہوں۔"),
        Qa(listOf("joke", "funny", "لطیفہ"), "", ""),
        Qa(listOf("motivate", "motivation", "quote", "inspire", "حوصلہ"), "", "")
    )

    private val jokesEn = listOf(
        "Why did the phone go to the doctor? It lost its signal!",
        "I would tell you a Bluetooth joke, but I am afraid you would not connect with it."
    )
    private val jokesUr = listOf(
        "موبائل ڈاکٹر کے پاس کیوں گیا؟ اس کا سگنل کھو گیا تھا!",
        "میں بلوٹوتھ کا لطیفہ سناتا، مگر ڈر ہے کہ آپ اس سے جڑ نہیں پائیں گے!"
    )
    private val quotesEn = listOf(
        "Small steps every day lead to big results.",
        "Do not wait for the perfect moment. Start now and improve as you go.",
        "Hard work in silence makes success speak loudly."
    )
    private val quotesUr = listOf(
        "روز کے چھوٹے قدم بڑے نتیجے تک لے جاتے ہیں۔",
        "بہترین موقع کا انتظار مت کریں۔ ابھی شروع کریں اور چلتے چلتے بہتر کریں۔",
        "خاموشی سے کی گئی محنت کامیابی کو بولنے پر مجبور کر دیتی ہے۔"
    )

    private fun hit(q: String, k: String): Boolean =
        if (k.length <= 4 && k.all { it in 'a'..'z' }) q.split(Regex("[^a-z0-9]+")).contains(k) else q.contains(k)

    private fun any(q: String, vararg keys: String): Boolean = keys.any { hit(q, it) }

    private class P(val s: String) {
        var i = 0
        fun ws() {
            while (i < s.length && s[i] == ' ') i++
        }

        fun expr(): Double {
            var v = term()
            while (true) {
                ws()
                if (i < s.length && s[i] == '+') {
                    i++
                    v += term()
                } else if (i < s.length && s[i] == '-') {
                    i++
                    v -= term()
                } else {
                    break
                }
            }
            return v
        }

        fun term(): Double {
            var v = factor()
            while (true) {
                ws()
                if (i < s.length && s[i] == '*') {
                    i++
                    v *= factor()
                } else if (i < s.length && s[i] == '/') {
                    i++
                    v /= factor()
                } else {
                    break
                }
            }
            return v
        }

        fun factor(): Double {
            ws()
            var v: Double
            if (i < s.length && s[i] == '-') {
                i++
                v = -factor()
            } else if (i < s.length && s[i] == '(') {
                i++
                v = expr()
                ws()
                if (i < s.length && s[i] == ')') i++
            } else {
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                if (st == i) throw IllegalArgumentException("number expected")
                v = s.substring(st, i).toDouble()
            }
            ws()
            while (i < s.length && s[i] == '%') {
                i++
                v /= 100.0
                ws()
            }
            return v
        }
    }

    private fun fmt(d: Double): String {
        if (d.isNaN() || d.isInfinite()) return "?"
        if (d == Math.floor(d) && Math.abs(d) < 1e15) return d.toLong().toString()
        return String.format(java.util.Locale.US, "%.6f", d).trimEnd('0').trimEnd('.')
    }

    private fun calc(low: String): String? {
        try {
            val pct = Regex("(\\d+(?:\\.\\d+)?)\\s*%\\s*(?:of|کا)\\s*(\\d+(?:\\.\\d+)?)").find(low)
            if (pct != null) {
                val a = pct.groupValues[1].toDouble()
                val b = pct.groupValues[2].toDouble()
                return fmt(a * b / 100.0)
            }
            val norm = low.replace('\u00D7', '*').replace('\u00F7', '/')
                .replace(Regex("(?<=\\d)\\s*x\\s*(?=\\d)"), "*")
            val m = Regex("[0-9(][0-9+\\-*/().%\\s]*[0-9)%]").find(norm) ?: return null
            val ex = m.value.trim()
            if (!ex.any { it == '+' || it == '-' || it == '*' || it == '/' || it == '%' }) return null
            val p = P(ex)
            val v = p.expr()
            p.ws()
            if (p.i < ex.length) return null
            return fmt(v)
        } catch (e: Exception) {
            return null
        }
    }

    // ---------- extra built-in knowledge ----------

    private val capitals = mapOf(
        "pakistan" to "Islamabad", "india" to "New Delhi", "china" to "Beijing", "usa" to "Washington, D.C.",
        "united states" to "Washington, D.C.", "uk" to "London", "united kingdom" to "London", "france" to "Paris",
        "germany" to "Berlin", "italy" to "Rome", "spain" to "Madrid", "russia" to "Moscow", "japan" to "Tokyo",
        "turkey" to "Ankara", "saudi arabia" to "Riyadh", "uae" to "Abu Dhabi", "united arab emirates" to "Abu Dhabi",
        "egypt" to "Cairo", "iran" to "Tehran", "iraq" to "Baghdad", "afghanistan" to "Kabul", "bangladesh" to "Dhaka",
        "nepal" to "Kathmandu", "sri lanka" to "Sri Jayawardenepura Kotte", "canada" to "Ottawa", "australia" to "Canberra",
        "brazil" to "Brasilia", "argentina" to "Buenos Aires", "mexico" to "Mexico City", "south africa" to "Pretoria",
        "nigeria" to "Abuja", "kenya" to "Nairobi", "ethiopia" to "Addis Ababa", "indonesia" to "Jakarta",
        "malaysia" to "Kuala Lumpur", "singapore" to "Singapore", "thailand" to "Bangkok", "vietnam" to "Hanoi",
        "south korea" to "Seoul", "north korea" to "Pyongyang", "qatar" to "Doha", "kuwait" to "Kuwait City",
        "oman" to "Muscat", "jordan" to "Amman", "lebanon" to "Beirut", "syria" to "Damascus", "yemen" to "Sanaa",
        "libya" to "Tripoli", "tunisia" to "Tunis", "algeria" to "Algiers", "morocco" to "Rabat", "sudan" to "Khartoum",
        "greece" to "Athens", "portugal" to "Lisbon", "netherlands" to "Amsterdam", "belgium" to "Brussels",
        "switzerland" to "Bern", "sweden" to "Stockholm", "norway" to "Oslo", "denmark" to "Copenhagen",
        "finland" to "Helsinki", "poland" to "Warsaw", "ukraine" to "Kyiv", "austria" to "Vienna", "ireland" to "Dublin",
        "new zealand" to "Wellington", "cuba" to "Havana", "peru" to "Lima", "chile" to "Santiago", "colombia" to "Bogota",
        "uzbekistan" to "Tashkent", "kazakhstan" to "Astana", "azerbaijan" to "Baku", "maldives" to "Male", "bhutan" to "Thimphu"
    )

    private val urCountry = mapOf(
        "پاکستان" to "pakistan", "بھارت" to "india", "انڈیا" to "india", "چین" to "china", "امریکہ" to "usa",
        "سعودی" to "saudi arabia", "ترکی" to "turkey", "ایران" to "iran", "افغانستان" to "afghanistan",
        "بنگلہ دیش" to "bangladesh", "مصر" to "egypt", "جاپان" to "japan", "برطانیہ" to "uk", "فرانس" to "france"
    )

    private val urCapital = mapOf(
        "Islamabad" to "اسلام آباد", "New Delhi" to "نئی دہلی", "Beijing" to "بیجنگ", "Washington, D.C." to "واشنگٹن ڈی سی",
        "London" to "لندن", "Riyadh" to "ریاض", "Ankara" to "انقرہ", "Tehran" to "تہران", "Kabul" to "کابل",
        "Dhaka" to "ڈھاکہ", "Cairo" to "قاہرہ", "Tokyo" to "ٹوکیو", "Paris" to "پیرس"
    )

    private val words = mapOf(
        "hello" to "سلام", "thank you" to "شکریہ", "please" to "مہربانی", "sorry" to "معذرت", "yes" to "جی ہاں",
        "no" to "نہیں", "water" to "پانی", "food" to "کھانا", "house" to "گھر", "school" to "اسکول", "book" to "کتاب",
        "friend" to "دوست", "family" to "خاندان", "mother" to "ماں", "father" to "باپ", "brother" to "بھائی",
        "sister" to "بہن", "love" to "محبت", "time" to "وقت", "day" to "دن", "night" to "رات", "morning" to "صبح",
        "evening" to "شام", "today" to "آج", "tomorrow" to "کل", "good" to "اچھا", "bad" to "برا", "big" to "بڑا",
        "small" to "چھوٹا", "red" to "سرخ", "blue" to "نیلا", "green" to "سبز", "white" to "سفید", "black" to "کالا",
        "computer" to "کمپیوٹر", "phone" to "فون", "internet" to "انٹرنیٹ", "work" to "کام", "money" to "پیسہ",
        "help" to "مدد", "welcome" to "خوش آمدید", "good morning" to "صبح بخیر", "good night" to "شب بخیر",
        "where" to "کہاں", "when" to "کب", "why" to "کیوں", "what" to "کیا", "who" to "کون", "how" to "کیسے",
        "doctor" to "ڈاکٹر", "hospital" to "ہسپتال", "market" to "بازار", "car" to "گاڑی", "road" to "سڑک",
        "city" to "شہر", "country" to "ملک", "hand" to "ہاتھ", "eye" to "آنکھ", "sun" to "سورج", "moon" to "چاند",
        "star" to "ستارہ", "tree" to "درخت", "flower" to "پھول", "rain" to "بارش", "hot" to "گرم", "cold" to "ٹھنڈا",
        "one" to "ایک", "two" to "دو", "three" to "تین", "four" to "چار", "five" to "پانچ", "six" to "چھ",
        "seven" to "سات", "eight" to "آٹھ", "nine" to "نو", "ten" to "دس", "teacher" to "استاد", "student" to "طالب علم",
        "mobile" to "موبائل", "message" to "پیغام", "call" to "کال", "battery" to "بیٹری", "light" to "روشنی"
    )

    private val facts = listOf(
        Qa(listOf("speed of light"), "Light travels about 299,792 km every second.", "روشنی ایک سیکنڈ میں تقریباً 299,792 کلومیٹر سفر کرتی ہے۔"),
        Qa(listOf("boiling point", "freezing point", "water boil"), "Water boils at 100\u00B0C and freezes at 0\u00B0C at sea level.", "سطحِ سمندر پر پانی 100\u00B0C پر ابلتا اور 0\u00B0C پر جمتا ہے۔"),
        Qa(listOf("how many planets", "planets in solar", "سیارے"), "There are eight planets: Mercury, Venus, Earth, Mars, Jupiter, Saturn, Uranus and Neptune.", "آٹھ سیارے ہیں: عطارد، زہرہ، زمین، مریخ، مشتری، زحل، یورینس اور نیپچون۔"),
        Qa(listOf("largest planet", "biggest planet"), "Jupiter is the largest planet in our solar system.", "مشتری ہمارے نظامِ شمسی کا سب سے بڑا سیارہ ہے۔"),
        Qa(listOf("bones in", "human bones", "ہڈیاں"), "An adult human body has 206 bones.", "بالغ انسان کے جسم میں 206 ہڈیاں ہوتی ہیں۔"),
        Qa(listOf("largest ocean", "biggest ocean"), "The Pacific Ocean is the largest ocean.", "بحرالکاہل سب سے بڑا سمندر ہے۔"),
        Qa(listOf("tallest mountain", "highest mountain", "mount everest", "everest"), "Mount Everest is the highest mountain (8,849 m). K2 in Pakistan is the second highest (8,611 m).", "ماؤنٹ ایورسٹ سب سے اونچا پہاڑ ہے (8,849 میٹر)۔ پاکستان کا کے ٹو دوسرا سب سے اونچا ہے (8,611 میٹر)۔"),
        Qa(listOf("moon distance", "distance to the moon", "distance to moon"), "The Moon is about 384,400 km from Earth.", "چاند زمین سے تقریباً 384,400 کلومیٹر دور ہے۔"),
        Qa(listOf("founder of pakistan", "quaid", "jinnah", "قائد", "جناح"), "Muhammad Ali Jinnah (Quaid-e-Azam) founded Pakistan.", "محمد علی جناح (قائدِ اعظم) پاکستان کے بانی ہیں۔"),
        Qa(listOf("independence day", "14 august", "آزادی"), "Pakistan became independent on 14 August 1947.", "پاکستان 14 اگست 1947 کو آزاد ہوا۔"),
        Qa(listOf("national language", "قومی زبان"), "Urdu is the national language of Pakistan; English is also an official language.", "پاکستان کی قومی زبان اردو ہے؛ انگریزی بھی سرکاری زبان ہے۔"),
        Qa(listOf("national animal", "قومی جانور", "markhor"), "The markhor is the national animal of Pakistan.", "مارخور پاکستان کا قومی جانور ہے۔"),
        Qa(listOf("national flower", "قومی پھول", "jasmine"), "Jasmine is the national flower of Pakistan.", "چنبیلی پاکستان کا قومی پھول ہے۔"),
        Qa(listOf("national sport", "قومی کھیل"), "Field hockey is the national sport of Pakistan.", "ہاکی پاکستان کا قومی کھیل ہے۔"),
        Qa(listOf("largest city of pakistan", "biggest city of pakistan", "سب سے بڑا شہر"), "Karachi is the largest city in Pakistan.", "کراچی پاکستان کا سب سے بڑا شہر ہے۔"),
        Qa(listOf("currency of pakistan", "pakistani currency", "پاکستانی کرنسی"), "The currency of Pakistan is the Pakistani rupee (PKR).", "پاکستان کی کرنسی پاکستانی روپیہ (PKR) ہے۔"),
        Qa(listOf("bits in a byte", "byte"), "1 byte = 8 bits. 1 KB = 1024 bytes.", "1 بائٹ = 8 بٹ۔ 1 KB = 1024 بائٹ۔"),
        Qa(listOf("days in a leap year", "leap year"), "A leap year has 366 days; February has 29 days.", "لیپ ایئر میں 366 دن ہوتے ہیں اور فروری 29 دن کی۔"),
        Qa(listOf("center a div", "centre a div", "center div css"), "CSS: .parent { display:flex; justify-content:center; align-items:center; }", "CSS: .parent { display:flex; justify-content:center; align-items:center; }"),
        Qa(listOf("html template", "html boilerplate", "basic html"), "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n  <meta charset=\"UTF-8\">\n  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n  <title>Page</title>\n</head>\n<body>\n</body>\n</html>", "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n  <meta charset=\"UTF-8\">\n  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n  <title>Page</title>\n</head>\n<body>\n</body>\n</html>"),
        Qa(listOf("javascript loop", "js loop", "loop array"), "JavaScript: items.forEach(x => console.log(x));  or  for (const x of items) { console.log(x); }", "JavaScript: items.forEach(x => console.log(x));  یا  for (const x of items) { console.log(x); }"),
        Qa(listOf("git commands", "git commit", "git push", "git basics"), "git init\ngit add .\ngit commit -m \"message\"\ngit branch -M main\ngit remote add origin <url>\ngit push -u origin main", "git init\ngit add .\ngit commit -m \"message\"\ngit branch -M main\ngit remote add origin <url>\ngit push -u origin main"),
        Qa(listOf("sql select", "sql query", "sql basics"), "SQL: SELECT name, age FROM users WHERE age > 18 ORDER BY name;", "SQL: SELECT name, age FROM users WHERE age > 18 ORDER BY name;"),
        Qa(listOf("python hello", "python print"), "Python: print(\"Hello, world!\")", "Python: print(\"Hello, world!\")")
    )

    private fun norm(u: String): String = when {
        u.startsWith("kilomet") || u == "km" -> "km"
        u == "mi" || u.startsWith("mile") -> "mi"
        u == "kg" || u.startsWith("kilogram") -> "kg"
        u.startsWith("pound") || u == "lb" || u == "lbs" -> "lb"
        u == "c" || u == "celsius" -> "c"
        u == "f" || u == "fahrenheit" -> "f"
        u == "m" || u.startsWith("meter") || u.startsWith("metre") -> "m"
        u == "ft" || u == "feet" -> "ft"
        u == "cm" -> "cm"
        u == "in" || u.startsWith("inch") -> "in"
        u.startsWith("lit") -> "l"
        u.startsWith("gallon") -> "gal"
        else -> u
    }

    private fun unitConv(low: String): String? {
        val u = "km|kilometers?|kilometres?|miles?|mi|kg|kilograms?|pounds?|lbs?|lb|c|celsius|f|fahrenheit|m|meters?|metres?|feet|ft|cm|inch(?:es)?|in|liters?|litres?|gallons?"
        val m = Regex("(-?\\d+(?:\\.\\d+)?)\\s*($u)\\s*(?:to|in|into|=)\\s*($u)\\b").find(low) ?: return null
        val v = m.groupValues[1].toDouble()
        val a = norm(m.groupValues[2])
        val b = norm(m.groupValues[3])
        val r: Double = when (a + ">" + b) {
            "km>mi" -> v * 0.621371
            "mi>km" -> v * 1.609344
            "kg>lb" -> v * 2.204623
            "lb>kg" -> v * 0.453592
            "c>f" -> v * 9.0 / 5.0 + 32.0
            "f>c" -> (v - 32.0) * 5.0 / 9.0
            "m>ft" -> v * 3.28084
            "ft>m" -> v * 0.3048
            "cm>in" -> v / 2.54
            "in>cm" -> v * 2.54
            "l>gal" -> v * 0.264172
            "gal>l" -> v * 3.785412
            else -> return null
        }
        return fmt(v) + " " + a + " = " + fmt(r) + " " + b
    }

    private fun capitalOf(low: String, ur: Boolean): String? {
        if (!(low.contains("capital") || low.contains("دارالحکومت") || low.contains("راجدھانی"))) return null
        var key: String? = null
        for (k in capitals.keys) {
            if (low.contains(k) && (key == null || k.length > key.length)) key = k
        }
        if (key == null) {
            for ((k, v) in urCountry) {
                if (low.contains(k)) key = v
            }
        }
        if (key == null) return null
        val cap = capitals[key] ?: return null
        val shown = key.split(" ").joinToString(" ") { it.replaceFirstChar { ch -> ch.uppercase() } }
        return if (ur) "$shown کا دارالحکومت ${urCapital[cap] ?: cap} ہے۔" else "The capital of $shown is $cap."
    }

    private fun translate(low: String): String? {
        if (!any(low, "translate", "meaning", "urdu", "english", "matlab", "ترجمہ", "مطلب", "انگریزی", "اردو میں")) return null
        var bestEn: String? = null
        for (k in words.keys) {
            if (hit(low, k) && (bestEn == null || k.length > bestEn.length)) bestEn = k
        }
        if (bestEn != null) return bestEn + " = " + words[bestEn]
        for ((en, u) in words) {
            if (low.contains(u)) return u + " = " + en
        }
        return null
    }

    fun drawHelp(ur: Boolean): String = if (ur)
        "میں سادہ منظر فوراً بنا سکتا ہوں: غروبِ آفتاب، رات اور چاند، پہاڑ، سمندر، جنگل، گھر، پھول، کشتی، پاکستان کا جھنڈا، یا \"کوٹیشن میں لکھا متن\" والا پوسٹر۔ مثلاً: draw a sunset over the sea۔ اصلی تصویروں جیسی AI تصویر کے لیے بڑا ماڈل چاہیے جو ابھی ایپ میں شامل نہیں۔"
    else
        "I can draw simple scenes instantly: sunset, night with moon and stars, mountains, sea, forest, house, flower, boat, the Pakistan flag, or a poster with text in \"quotes\". For example: draw a sunset over the sea. Photo-like AI pictures need a big AI model that is not part of the app yet."

    fun welcome(lang: String): String {
        val first = qa[0]
        return if (lang == "ur") first.ur else first.en
    }

    fun tryAnswer(q0: String, appLang: String, ctx: Context, kb: (String) -> String?): String? {
        val low = q0.trim().lowercase()
        val ur = appLang == "ur" || low.any { it in '\u0600'..'\u06FF' }

        val u = unitConv(low)
        if (u != null) return u
        val c = calc(low)
        if (c != null) return "= " + c
        val cap = capitalOf(low, ur)
        if (cap != null) return cap
        val tr = translate(low)
        if (tr != null) return tr

        if (any(low, "battery level", "battery percent", "how much battery", "بیٹری کتنی", "battery kitni")) {
            return try {
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                val lvl = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (ur) "بیٹری $lvl% ہے۔" else "Your battery is at $lvl%."
            } catch (e: Exception) {
                if (ur) "بیٹری کا لیول معلوم نہیں ہو سکا۔" else "I could not read the battery level."
            }
        }
        if (any(low, "what time", "the time", "time now", "waqt", "kitne baje", "وقت", "ٹائم", "کتنے بجے")) {
            val t = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date())
            return if (ur) "ابھی وقت $t ہے۔" else "The time is $t."
        }
        if (any(low, "date", "today", "tarikh", "تاریخ", "آج کی")) {
            val d = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", java.util.Locale.getDefault()).format(java.util.Date())
            return if (ur) "آج $d ہے۔" else "Today is $d."
        }
        if (any(low, "flip a coin", "coin", "sikka", "سکہ")) {
            val head = rnd.nextBoolean()
            return if (ur) (if (head) "سکہ: چِت" else "سکہ: پٹ") else (if (head) "Heads!" else "Tails!")
        }
        if (any(low, "roll a dice", "dice", "pansa", "پانسہ")) {
            val n = rnd.nextInt(6) + 1
            return if (ur) "پانسہ: $n" else "You rolled a $n"
        }

        var best: Qa? = null
        var bestScore = 0
        for (x in qa) {
            val sc = x.keys.count { hit(low, it) }
            if (sc > bestScore) {
                bestScore = sc
                best = x
            }
        }
        if (best != null) {
            if (best.keys.contains("joke")) {
                return if (ur) jokesUr[rnd.nextInt(jokesUr.size)] else jokesEn[rnd.nextInt(jokesEn.size)]
            }
            if (best.keys.contains("motivate")) {
                return if (ur) quotesUr[rnd.nextInt(quotesUr.size)] else quotesEn[rnd.nextInt(quotesEn.size)]
            }
            return if (ur) best.ur else best.en
        }

        val learned = kb(low)
        if (learned != null) return learned

        var fb: Qa? = null
        var fbScore = 0
        for (x in facts) {
            val sc = x.keys.count { low.contains(it) }
            if (sc > fbScore) {
                fbScore = sc
                fb = x
            }
        }
        if (fb != null) return if (ur) fb.ur else fb.en

        return null
    }

    fun fallback(ur: Boolean): String = if (ur)
        "مجھے اس کا جواب نہیں ملا۔ انٹرنیٹ آن ہو تو میں ویکیپیڈیا سے ڈھونڈ لیتا ہوں۔ آپ مجھے سکھا بھی سکتے ہیں: لکھیں \"learn: سوال = جواب\"۔ یا مجھ سے BT Chat، وقت، حساب کتاب، ترجمہ، ممالک اور عام معلومات کے بارے میں پوچھیں۔"
    else
        "I could not find an answer to that. When the internet is on I look things up on Wikipedia. You can also teach me: write \"learn: question = answer\". Or ask me about BT Chat, the time, calculations, translation, countries and general knowledge."

    fun answer(q0: String, appLang: String, ctx: Context, kb: (String) -> String?): String {
        val ur = appLang == "ur" || q0.any { it in '\u0600'..'\u06FF' }
        return tryAnswer(q0, appLang, ctx, kb) ?: fallback(ur)
    }
}

// ======================= notifications, ringing, background service =======================

object Notif {
    private const val CH_SERVICE = "service"
    private const val CH_CALL = "calls"
    private const val CH_MISSED = "missed"
    private const val CH_ALERT = "alerts"
    private const val ID_CALL = 2
    private const val ID_BT = 3
    private const val ID_MISSED = 4
    private const val ID_SUMMARY = 5
    private const val GROUP = "btchat_messages"
    private val TEAL = Color.parseColor("#0F766E")
    private val PALETTE = intArrayOf(
        Color.parseColor("#0F766E"), Color.parseColor("#2563EB"), Color.parseColor("#9333EA"),
        Color.parseColor("#DB2777"), Color.parseColor("#EA580C"), Color.parseColor("#CA8A04"),
        Color.parseColor("#16A34A"), Color.parseColor("#0891B2")
    )

    private fun nm(): NotificationManager =
        Hub.app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun msgChannel(s: Boolean, v: Boolean) =
        "msg_" + (if (s) "s" else "n") + (if (v) "v" else "n")

    private fun channel(id: String, name: String, imp: Int, group: String, desc: String): NotificationChannel {
        val ch = NotificationChannel(id, name, imp)
        ch.group = group
        ch.description = desc
        return ch
    }

    fun init() {
        if (Build.VERSION.SDK_INT < 26) return
        val m = nm()
        m.createNotificationChannelGroup(NotificationChannelGroup("g_msgs", "Messages"))
        m.createNotificationChannelGroup(NotificationChannelGroup("g_calls", "Calls"))
        m.createNotificationChannelGroup(NotificationChannelGroup("g_system", "System"))
        m.createNotificationChannel(
            channel(CH_SERVICE, "Background service", NotificationManager.IMPORTANCE_LOW, "g_system",
                "Shows that BT Chat is running and looking for nearby phones.")
        )
        val call = channel(CH_CALL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH, "g_calls", "Rings when someone calls you.")
        call.setSound(null, null)
        call.enableVibration(false)
        m.createNotificationChannel(call)
        m.createNotificationChannel(
            channel(CH_MISSED, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT, "g_calls", "Tells you about calls you missed.")
        )
        m.createNotificationChannel(
            channel(CH_ALERT, "Alerts", NotificationManager.IMPORTANCE_DEFAULT, "g_system",
                "Important alerts, for example when Bluetooth is turned off.")
        )
        for (s in booleanArrayOf(true, false)) {
            for (v in booleanArrayOf(true, false)) {
                val nameTxt = "Messages " + (if (s) "with sound" else "silent") + (if (v) ", vibrate" else "")
                val imp = if (s || v) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_LOW
                val ch = channel(msgChannel(s, v), nameTxt, imp, "g_msgs", "Alerts for new messages and files.")
                if (!s) ch.setSound(null, null)
                ch.enableVibration(v)
                m.createNotificationChannel(ch)
            }
        }
    }

    private fun builder(ch: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(Hub.app, ch) else Notification.Builder(Hub.app)

    private fun openApp(req: Int, key: String, value: Any): PendingIntent {
        val i = Intent(Hub.app, MainActivity::class.java)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (value is Boolean) i.putExtra(key, value) else i.putExtra(key, value.toString())
        return PendingIntent.getActivity(Hub.app, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun receiverIntent(req: Int, cls: Class<*>, action: String): PendingIntent {
        val i = Intent(Hub.app, cls)
        i.action = action
        return PendingIntent.getBroadcast(Hub.app, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun icon(): Icon = Icon.createWithResource(Hub.app, R.drawable.ic_notif)

    /** Round picture of the contact (photo or coloured initial) for the notification. */
    private fun avatarBitmap(peer: String, name: String): Bitmap {
        val size = 128
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val f = Hub.photoFile(peer)
        var photo: Bitmap? = null
        if (f.exists()) {
            photo = try { BitmapFactory.decodeFile(f.absolutePath) } catch (e: Exception) { null }
        }
        if (photo != null) {
            val scaled = Bitmap.createScaledBitmap(photo, size, size, true)
            c.drawCircle(size / 2f, size / 2f, size / 2f, p)
            p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            c.drawBitmap(scaled, 0f, 0f, p)
        } else {
            p.color = PALETTE[(peer.hashCode() and 0x7fffffff) % PALETTE.size]
            c.drawCircle(size / 2f, size / 2f, size / 2f, p)
            p.color = Color.WHITE
            p.textSize = size * 0.5f
            p.textAlign = Paint.Align.CENTER
            p.typeface = Typeface.DEFAULT_BOLD
            val ch = if (name.isEmpty()) "?" else name.substring(0, 1).uppercase()
            c.drawText(ch, size / 2f, size / 2f - (p.descent() + p.ascent()) / 2f, p)
        }
        return out
    }

    fun serviceNotification(text: String): Notification {
        val b = builder(CH_SERVICE)
            .setSmallIcon(R.drawable.ic_notif)
            .setColor(TEAL)
            .setContentTitle("BT Chat")
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp(1, "home", true))
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_MIN)
        return b.build()
    }

    private fun msgId(peer: String) = 1000 + (peer.hashCode() and 0xFFFF)

    private fun publicVersion(): Notification =
        builder(CH_ALERT)
            .setSmallIcon(R.drawable.ic_notif)
            .setColor(TEAL)
            .setContentTitle("BT Chat")
            .setContentText(Hub.tr("New message"))
            .build()

    fun message(peer: String, name: String, preview: String) {
        try {
            if (Hub.flag("tower", false)) return
            if (Hub.flag("lockOn", false) && Hub.flag("lockHide", true)) {
                val s0 = Hub.flag("msgSound")
                val v0 = Hub.flag("msgVibrate")
                val hb = builder(msgChannel(s0, v0))
                    .setSmallIcon(R.drawable.ic_notif)
                    .setColor(TEAL)
                    .setContentTitle("BT Chat")
                    .setContentText(Hub.tr("New message"))
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setContentIntent(openApp(msgId(peer), "peer", peer))
                if (Build.VERSION.SDK_INT < 26) {
                    hb.setPriority(Notification.PRIORITY_HIGH)
                    var dd = 0
                    if (s0) dd = dd or Notification.DEFAULT_SOUND
                    if (v0) dd = dd or Notification.DEFAULT_VIBRATE
                    hb.setDefaults(dd)
                }
                nm().notify(msgId(peer), hb.build())
                return
            }
            val unread = Hub.db.unreadMsgs(peer, 5)
            val count = Hub.db.unreadCount(peer)
            val sound = Hub.flag("msgSound")
            val vib = Hub.flag("msgVibrate")
            val b = builder(msgChannel(sound, vib))
                .setSmallIcon(R.drawable.ic_notif)
                .setLargeIcon(avatarBitmap(peer, name))
                .setColor(TEAL)
                .setContentTitle(name)
                .setContentText(if (count > 1) count.toString() + " " + Hub.tr("new messages") else preview)
                .setSubText("BT Chat")
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setGroup(GROUP)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion())
                .setContentIntent(openApp(msgId(peer), "peer", peer))
            if (unread.size > 1) {
                val st = Notification.InboxStyle()
                for (k in unread.indices.reversed()) st.addLine(Hub.snippet(unread[k]))
                st.setBigContentTitle(name)
                if (count > unread.size) st.setSummaryText("+" + (count - unread.size) + " " + Hub.tr("more"))
                b.setStyle(st)
            } else {
                b.setStyle(Notification.BigTextStyle().bigText(preview))
            }
            if (Build.VERSION.SDK_INT < 26) {
                b.setPriority(Notification.PRIORITY_HIGH)
                var d = 0
                if (sound) d = d or Notification.DEFAULT_SOUND
                if (vib) d = d or Notification.DEFAULT_VIBRATE
                b.setDefaults(d)
            }
            val ri = RemoteInput.Builder("reply").setLabel(Hub.tr("Reply")).build()
            val ri2 = Intent(Hub.app, ReplyReceiver::class.java)
            ri2.putExtra("peer", peer)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val rpi = PendingIntent.getBroadcast(Hub.app, msgId(peer), ri2, flags)
            b.addAction(Notification.Action.Builder(icon(), Hub.tr("Reply"), rpi).addRemoteInput(ri).build())
            val rd = Intent(Hub.app, ReplyReceiver::class.java)
            rd.action = "read"
            rd.putExtra("peer", peer)
            val rdp = PendingIntent.getBroadcast(Hub.app, msgId(peer) + 100000, rd, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(icon(), Hub.tr("Mark as read"), rdp).build())
            nm().notify(msgId(peer), b.build())
            postSummary()
        } catch (_: Exception) {
        }
    }

    private fun postSummary() {
        try {
            if (Build.VERSION.SDK_INT < 23) return
            var n = 0
            for (a in nm().activeNotifications) {
                if (a.id >= 1000 && a.id <= 1000 + 0xFFFF) n++
            }
            if (n < 2) {
                nm().cancel(ID_SUMMARY)
                return
            }
            val b = builder(CH_SERVICE)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(TEAL)
                .setContentTitle("BT Chat")
                .setContentText(n.toString() + " " + Hub.tr("chats with new messages"))
                .setGroup(GROUP)
                .setGroupSummary(true)
                .setAutoCancel(true)
                .setContentIntent(openApp(ID_SUMMARY, "home", true))
            if (Build.VERSION.SDK_INT >= 26) b.setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            nm().notify(ID_SUMMARY, b.build())
        } catch (_: Exception) {
        }
    }

    fun cancelMessage(peer: String) {
        try { nm().cancel(msgId(peer)) } catch (_: Exception) { }
        postSummary()
    }

    fun incomingCall(peer: String, name: String) {
        try {
            val full = openApp(2001, "call", peer)
            val acc = openApp(2002, "accept", peer)
            val dec = receiverIntent(2003, CallActionReceiver::class.java, "decline")
            val avatar = avatarBitmap(peer, name)
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    val person = android.app.Person.Builder().setName(name).setIcon(Icon.createWithBitmap(avatar)).setImportant(true).build()
                    val nb = builder(CH_CALL)
                        .setSmallIcon(R.drawable.ic_notif)
                        .setColor(TEAL)
                        .setStyle(Notification.CallStyle.forIncomingCall(person, dec, acc))
                        .setCategory(Notification.CATEGORY_CALL)
                        .setOngoing(true)
                        .setContentIntent(full)
                        .setFullScreenIntent(full, true)
                    nm().notify(ID_CALL, nb.build())
                    return
                } catch (_: Exception) {
                }
            }
            val b = builder(CH_CALL)
                .setSmallIcon(R.drawable.ic_notif)
                .setLargeIcon(avatar)
                .setColor(TEAL)
                .setContentTitle(name)
                .setContentText(Hub.tr("Incoming call"))
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(full)
                .setFullScreenIntent(full, true)
                .addAction(Notification.Action.Builder(icon(), Hub.tr("Decline"), dec).build())
                .addAction(Notification.Action.Builder(icon(), Hub.tr("Accept"), acc).build())
            if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_MAX)
            nm().notify(ID_CALL, b.build())
        } catch (_: Exception) {
        }
    }

    fun ongoingCall(name: String) {
        try {
            val hang = receiverIntent(2004, CallActionReceiver::class.java, "hangup")
            val b = builder(CH_SERVICE)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(TEAL)
                .setContentTitle(name)
                .setContentText(Hub.tr("Call in progress"))
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)
                .setUsesChronometer(true)
                .setWhen(System.currentTimeMillis())
                .setContentIntent(openApp(2005, "call", "1"))
                .addAction(Notification.Action.Builder(icon(), Hub.tr("Hang up"), hang).build())
            nm().notify(ID_CALL, b.build())
        } catch (_: Exception) {
        }
    }

    fun cancelCall() {
        try { nm().cancel(ID_CALL) } catch (_: Exception) { }
    }

    fun missedCall(name: String) {
        try {
            val b = builder(CH_MISSED)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(TEAL)
                .setContentTitle(Hub.tr("Missed call"))
                .setContentText(name)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MISSED_CALL)
                .setContentIntent(openApp(2006, "home", true))
            nm().notify(ID_MISSED, b.build())
        } catch (_: Exception) {
        }
    }

    fun btOff() {
        try {
            val b = builder(CH_ALERT)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(TEAL)
                .setContentTitle(Hub.tr("Bluetooth is off"))
                .setContentText(Hub.tr("You are disconnected from nearby phones. Tap to turn it on."))
                .setStyle(Notification.BigTextStyle().bigText(Hub.tr("You are disconnected from nearby phones. Tap to turn it on.")))
                .setAutoCancel(true)
                .setContentIntent(openApp(3001, "enableBt", true))
            nm().notify(ID_BT, b.build())
        } catch (_: Exception) {
        }
    }

    fun cancelBtOff() {
        try { nm().cancel(ID_BT) } catch (_: Exception) { }
    }
}

object Ringer {
    private var ringtone: Ringtone? = null
    private var vib: Vibrator? = null
    private var tone: ToneGenerator? = null

    @Synchronized
    fun startRinging() {
        stop()
        if (Hub.flag("ringSound")) {
            try {
                val s = Hub.settingString("ringtone")
                val uri = if (s != null) android.net.Uri.parse(s) else RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                val r = RingtoneManager.getRingtone(Hub.app, uri)
                if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
                r.play()
                ringtone = r
            } catch (_: Exception) {
            }
        }
        if (Hub.flag("ringVibrate")) {
            try {
                val v = Hub.app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(longArrayOf(0, 800, 700), 0)
                vib = v
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun startRingback() {
        stop()
        try {
            val t = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70)
            t.startTone(ToneGenerator.TONE_SUP_RINGTONE)
            tone = t
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun stop() {
        try { ringtone?.stop() } catch (_: Exception) { }
        ringtone = null
        try { vib?.cancel() } catch (_: Exception) { }
        vib = null
        try {
            tone?.stopTone()
            tone?.release()
        } catch (_: Exception) {
        }
        tone = null
    }
}

@SuppressLint("MissingPermission")
class HubService : Service() {
    companion object {
        @Volatile var instance: HubService? = null
        fun refresh() {
            instance?.updateNotification()
        }
    }

    private var btReceiver: BroadcastReceiver? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun statusText(): String {
        val a = Hub.bt
        if (a == null || !a.isEnabled) return Hub.tr("Bluetooth is off. Tap to open.")
        val n = Hub.onlineCount()
        val base = if (n > 0) n.toString() + " " + Hub.tr("connected") else Hub.tr("Looking for nearby phones")
        return if (Hub.relayOn()) base + "  \u2022  " + Hub.tr("Relaying") else base
    }

    fun enter(call: Boolean) {
        val n = Notif.serviceNotification(statusText())
        try {
            if (Build.VERSION.SDK_INT >= 30 && call) {
                startForeground(
                    1, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Exception) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else {
                    startForeground(1, n)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun updateNotification() {
        try {
            val m = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            m.notify(1, Notif.serviceNotification(statusText()))
        } catch (_: Exception) {
        }
    }

    fun callMode(on: Boolean) {
        enter(on)
    }

    override fun onCreate() {
        super.onCreate()
        Hub.init(this)
        instance = this
        enter(false)
        Hub.start()
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                if (st == BluetoothAdapter.STATE_OFF) Notif.btOff()
                else if (st == BluetoothAdapter.STATE_ON) {
                    Notif.cancelBtOff()
                    Hub.kick()
                }
                updateNotification()
            }
        }
        registerReceiver(r, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        btReceiver = r
        val a = Hub.bt
        if (a != null && !a.isEnabled) Notif.btOff()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        try {
            val r = btReceiver
            if (r != null) unregisterReceiver(r)
        } catch (_: Exception) {
        }
        try { wake?.release() } catch (_: Exception) { }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val a = i.action
        if (a == Intent.ACTION_BOOT_COMPLETED || a == "android.intent.action.QUICKBOOT_POWERON") {
            Hub.init(c)
            Hub.startService(c)
        }
    }
}

class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Hub.init(c)
        val peer = i.getStringExtra("peer") ?: return
        if (i.action == "read") {
            Hub.markRead(peer)
            Notif.cancelMessage(peer)
            return
        }
        val txt = RemoteInput.getResultsFromIntent(i)?.getCharSequence("reply")?.toString()?.trim() ?: ""
        if (txt.isNotEmpty()) Hub.sendText(peer, txt)
        Hub.markRead(peer)
        Notif.cancelMessage(peer)
    }
}

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Hub.init(c)
        Hub.hangup()
    }
}

class BtTileService : TileService() {
    override fun onStartListening() {
        val t = qsTile ?: return
        val on = BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "BT Chat"
        t.updateTile()
    }

    @Suppress("DEPRECATION")
    override fun onClick() {
        val i = Intent(this, MainActivity::class.java)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        i.putExtra("enableBt", true)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else {
            startActivityAndCollapse(i)
        }
    }
}
