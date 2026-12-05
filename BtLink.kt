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
import android.graphics.Paint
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
@SuppressLint("MissingPermission")
class BtLink(
    private val socket: BluetoothSocket,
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

    fun isBonded(): Boolean = try {
        socket.remoteDevice.bondState == BluetoothDevice.BOND_BONDED
    } catch (e: Exception) {
        false
    }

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
                try { socket.close() } catch (_: IOException) { }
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
        try { socket.close() } catch (_: IOException) { }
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

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "btchat.db", null, 5) {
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
                    attachSocket(s, false)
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
            attachSocket(s, true, manual)
            return true
        } catch (e: Exception) {
            return false
        }
    }

    private fun attachSocket(s: BluetoothSocket, outgoing: Boolean, manual: Boolean = false) {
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
                db.saveContact(Contact(id, name, h.link.address(), System.currentTimeMillis()))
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
        if (h.link.outgoing && c0 == null && !h.manual && !flag("nearby", false) && !flag("tower", false)) {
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
        val addr = h.link.address()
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
                Thread.sleep(500L + (text.length * 15L).coerceAtMost(900L))
                val ans = FsaAi.answer(text, lang(), app)
                val r = Msg(newId(), false, ans)
                r.peerId = AI_ID
                r.unread = true
                db.saveMsg(r)
                if (ui?.isViewing(AI_ID) == true) markRead(AI_ID)
                else if (!flag("tower", false)) Notif.message(AI_ID, "FSA AI", ans)
                ui?.onContactsChanged()
                ui?.onMessagesChanged(AI_ID)
            } catch (_: Exception) {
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
            if (!(flag("nearby", false) || searching) || !btReady() || !canScan()) continue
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

    fun relayOn(): Boolean = flag("relay", false) || flag("tower", false)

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

    fun welcome(lang: String): String {
        val first = qa[0]
        return if (lang == "ur") first.ur else first.en
    }

    fun answer(q0: String, appLang: String, ctx: Context): String {
        val low = q0.trim().lowercase()
        val ur = appLang == "ur" || low.any { it in '\u0600'..'\u06FF' }

        val c = calc(low)
        if (c != null) return "= " + c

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
            return if (ur) (if (head) "سکہ: چِت 🪙" else "سکہ: پٹ 🪙") else (if (head) "Heads! 🪙" else "Tails! 🪙")
        }
        if (any(low, "roll a dice", "dice", "pansa", "پانسہ")) {
            val n = rnd.nextInt(6) + 1
            return if (ur) "پانسہ: $n 🎲" else "You rolled a $n 🎲"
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
        return if (ur)
            "میں ایک چھوٹا آف لائن اسسٹنٹ ہوں، شاید مجھے یہ معلوم نہ ہو۔ میں BT Chat، وقت اور تاریخ، حساب، سکہ یا لطیفے میں مدد کر سکتا ہوں۔ سب کچھ دیکھنے کے لیے \"help\" لکھیں۔"
        else
            "I am a small offline assistant, so I may not know that. I can help with BT Chat, the time and date, calculations, a coin flip or a joke. Type \"help\" to see everything."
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
