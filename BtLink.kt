package com.aoun.btchat

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors

val APP_UUID: UUID = UUID.fromString("8ce255c0-200a-11e0-ac64-0800200c9a66")

interface LinkEvents {
    fun onText(id: Long, text: String)
    fun onAck(id: Long, status: Int)
    fun onFileStart(id: Long, name: String, size: Long, kind: Int)
    fun onFileProgress(id: Long, percent: Int)
    fun onFileDone(id: Long, path: String)
    fun onCallState(st: Int)
    fun onNote(text: String)
    fun onClosed()
}

/**
 * Frame: [type:1][len:4][payload]
 * 1 text   : id(8) + utf8
 * 2 audio  : pcm
 * 3 call   : 1 ring, 2 accept, 0 end
 * 4 ack    : id(8) + status(1)  (1 delivered, 2 seen)
 * 5 file start : id(8) size(8) kind(1) nameLen(2) name
 * 6 file chunk : id(8) + bytes
 * 7 file end   : id(8)
 * call state: 0 idle, 1 calling, 2 ringing, 3 in call
 */
@SuppressLint("MissingPermission")
class BtLink(
    private val socket: BluetoothSocket,
    private val recvDir: File,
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
    @Volatile var state = 0
        private set
    private var track: AudioTrack? = null
    private var rec: AudioRecord? = null

    fun peerName(): String = try {
        socket.remoteDevice.name ?: socket.remoteDevice.address
    } catch (e: Exception) {
        "phone"
    }

    fun start() {
        Thread { readLoop() }.start()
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

    /** Call this from a background thread. */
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
                        if (n > 0) send(2, buf.copyOf(n)) else if (n < 0) break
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

    private fun close() {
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
