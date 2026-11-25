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
import java.io.IOException
import java.util.UUID

val APP_UUID: UUID = UUID.fromString("8ce255c0-200a-11e0-ac64-0800200c9a66")

/**
 * Frame: [type:1][len:4][payload]
 * type 1 = text, 2 = audio, 3 = call control (1 ring, 2 accept, 0 end)
 * state: 0 idle, 1 calling (outgoing), 2 ringing (incoming), 3 in call
 */
@SuppressLint("MissingPermission")
class BtLink(
    private val socket: BluetoothSocket,
    private val onText: (String) -> Unit,
    private val onState: (Int) -> Unit,
    private val onClosed: () -> Unit
) {
    private val inp = DataInputStream(socket.inputStream)
    private val out = DataOutputStream(socket.outputStream)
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

    fun sendText(t: String) = send(1, t.toByteArray())

    private fun setState(s: Int) {
        state = s
        onState(s)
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

    private fun readLoop() {
        try {
            while (true) {
                val t = inp.readUnsignedByte()
                val n = inp.readInt()
                if (n < 0 || n > 65536) break
                val d = ByteArray(n)
                inp.readFully(d)
                when (t) {
                    1 -> onText(String(d))
                    2 -> if (live) track?.write(d, 0, n)
                    3 -> if (n > 0) handleCall(d[0].toInt())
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
            onText("Microphone/audio error: ${e.message}")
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
        try { socket.close() } catch (_: IOException) { }
        onClosed()
    }
}
