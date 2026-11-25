package com.aoun.btchat

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import android.media.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID

val APP_UUID: UUID = UUID.fromString("8ce255c0-200a-11e0-ac64-0800200c9a66")

/** Frame: [type:1][len:4][payload]  type 1=text, 2=audio, 3=call(1 start / 0 end) */
class BtLink(
    private val socket: BluetoothSocket,
    private val onText: (String) -> Unit,
    private val onCall: (Boolean) -> Unit,
    private val onClosed: () -> Unit
) {
    private val inp = DataInputStream(socket.inputStream)
    private val out = DataOutputStream(socket.outputStream)
    private val rate = 8000
    @Volatile private var live = false
    @Volatile private var closed = false
    private var track: AudioTrack? = null
    private var rec: AudioRecord? = null

    fun start() { Thread { readLoop() }.start() }

    private fun send(type: Int, data: ByteArray) {
        synchronized(out) {
            try {
                out.writeByte(type); out.writeInt(data.size); out.write(data); out.flush()
            } catch (e: IOException) { close() }
        }
    }

    fun sendText(t: String) = send(1, t.toByteArray())
    fun startCall() { send(3, byteArrayOf(1)); startAudio() }
    fun endCall() { send(3, byteArrayOf(0)); stopAudio() }

    private fun readLoop() {
        try {
            while (true) {
                val t = inp.readUnsignedByte()
                val n = inp.readInt()
                if (n < 0 || n > 65536) break
                val d = ByteArray(n); inp.readFully(d)
                when (t) {
                    1 -> onText(String(d))
                    2 -> track?.write(d, 0, n)
                    3 -> if (d[0].toInt() == 1) startAudio() else stopAudio()
                }
            }
        } catch (_: IOException) { }
        close()
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun startAudio() {
        if (live) return
        live = true
        val minOut = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(minOut * 2)
            .setTransferMode(AudioTrack.MODE_STREAM).build().also { it.play() }
        val minIn = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minIn * 2
        ).also { it.startRecording() }
        Thread {
            val buf = ByteArray(640)
            while (live) {
                val n = rec?.read(buf, 0, buf.size) ?: break
                if (n > 0) send(2, buf.copyOf(n))
            }
        }.start()
        onCall(true)
    }

    @Synchronized
    private fun stopAudio() {
        if (!live) return
        live = false
        try { rec?.stop(); rec?.release() } catch (_: Exception) { }
        try { track?.stop(); track?.release() } catch (_: Exception) { }
        rec = null; track = null
        onCall(false)
    }

    private fun close() {
        if (closed) return
        closed = true
        stopAudio()
        try { socket.close() } catch (_: IOException) { }
        onClosed()
    }
}
