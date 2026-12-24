package com.aoun.btchat

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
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
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Vibrator
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.webkit.MimeTypeMap
import android.content.ComponentName
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.PowerManager
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.WindowManager
import android.widget.Switch
import java.io.IOException
import android.content.res.Configuration
import android.view.ViewOutlineProvider
import java.util.Locale
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One chat item. */
class Msg(val id: Long, val mine: Boolean, val text: String, val system: Boolean = false) {
    var peerId = ""
    var status = 1          // mine: 0 waiting, 1 sent, 2 delivered, 3 seen
    var isFile = false
    var fileName = ""
    var fileSize = 0L
    var fileKind = 0        // 0 file, 1 image, 2 video, 3 audio
    var progress = 100
    var path: String? = null
    var ts = System.currentTimeMillis()
    var unread = false
    var replyId = 0L
    var replyText = ""
}

fun receivedDir(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "received")

fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
}

/** Lets other apps (gallery, PDF viewer, email...) read files kept by the app. */
class FileShareProvider : ContentProvider() {
    override fun onCreate() = true

    private fun target(uri: Uri): File =
        File(receivedDir(context!!), File(uri.lastPathSegment ?: "x").name)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(target(uri), ParcelFileDescriptor.parseMode(mode))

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

/** Line icons for the bottom bar: 0 chat, 1 call, 2 status, 3 person. */
class TabIcon(ctx: Context, private val kind: Int) : View(ctx) {
    var tint: Int = Color.GRAY
        set(v) {
            field = v
            invalidate()
        }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val u = min(width, height) / 24f
        p.reset()
        p.isAntiAlias = true
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f * u
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = tint
        c.save()
        c.translate(width / 2f - 12f * u, height / 2f - 12f * u)
        path.reset()
        when (kind) {
            0 -> {
                path.moveTo(7f * u, 4f * u)
                path.lineTo(17f * u, 4f * u)
                path.quadTo(21f * u, 4f * u, 21f * u, 8f * u)
                path.lineTo(21f * u, 13f * u)
                path.quadTo(21f * u, 17f * u, 17f * u, 17f * u)
                path.lineTo(11f * u, 17f * u)
                path.lineTo(6f * u, 21f * u)
                path.lineTo(6f * u, 17f * u)
                path.quadTo(3f * u, 17f * u, 3f * u, 13f * u)
                path.lineTo(3f * u, 8f * u)
                path.quadTo(3f * u, 4f * u, 7f * u, 4f * u)
                path.close()
                c.drawPath(path, p)
                p.style = Paint.Style.FILL
                c.drawCircle(8f * u, 10.5f * u, 1.2f * u, p)
                c.drawCircle(12f * u, 10.5f * u, 1.2f * u, p)
                c.drawCircle(16f * u, 10.5f * u, 1.2f * u, p)
            }
            1 -> {
                path.moveTo(5f * u, 4f * u)
                path.lineTo(9f * u, 4f * u)
                path.lineTo(11f * u, 9f * u)
                path.lineTo(8.5f * u, 10.5f * u)
                path.quadTo(10f * u, 14f * u, 13.5f * u, 15.5f * u)
                path.lineTo(15f * u, 13f * u)
                path.lineTo(20f * u, 15f * u)
                path.lineTo(20f * u, 19f * u)
                path.quadTo(20f * u, 21f * u, 18f * u, 21f * u)
                path.quadTo(7f * u, 20f * u, 3f * u, 7f * u)
                path.quadTo(3f * u, 4f * u, 5f * u, 4f * u)
                path.close()
                c.drawPath(path, p)
            }
            2 -> {
                val r = RectF(3.5f * u, 3.5f * u, 20.5f * u, 20.5f * u)
                c.drawArc(r, -80f, 100f, false, p)
                c.drawArc(r, 40f, 100f, false, p)
                c.drawArc(r, 160f, 100f, false, p)
                p.style = Paint.Style.FILL
                c.drawCircle(12f * u, 12f * u, 3.2f * u, p)
            }
            else -> {
                c.drawCircle(12f * u, 8f * u, 4f * u, p)
                path.moveTo(4f * u, 21f * u)
                path.quadTo(4f * u, 14f * u, 12f * u, 14f * u)
                path.quadTo(20f * u, 14f * u, 20f * u, 21f * u)
                c.drawPath(path, p)
            }
        }
        c.restore()
    }
}

/** Drawn icons for round buttons: 0 phone, 1 hang up, 2 microphone, 3 speaker, 4 paperclip, 5 send. */
class GlyphView(ctx: Context, var kind: Int) : View(ctx) {
    var tint: Int = Color.WHITE
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val u = min(width, height) / 24f
        p.reset()
        p.isAntiAlias = true
        p.color = tint
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        c.save()
        c.translate(width / 2f - 12f * u, height / 2f - 12f * u)
        path.reset()
        when (kind) {
            0, 1 -> {
                if (kind == 1) c.rotate(135f, 12f * u, 12f * u)
                p.style = Paint.Style.FILL
                path.moveTo(5f * u, 4f * u)
                path.lineTo(9f * u, 4f * u)
                path.lineTo(11f * u, 9f * u)
                path.lineTo(8.5f * u, 10.5f * u)
                path.quadTo(10f * u, 14f * u, 13.5f * u, 15.5f * u)
                path.lineTo(15f * u, 13f * u)
                path.lineTo(20f * u, 15f * u)
                path.lineTo(20f * u, 19f * u)
                path.quadTo(20f * u, 21f * u, 18f * u, 21f * u)
                path.quadTo(7f * u, 20f * u, 3f * u, 7f * u)
                path.quadTo(3f * u, 4f * u, 5f * u, 4f * u)
                path.close()
                c.drawPath(path, p)
            }
            2 -> {
                p.style = Paint.Style.FILL
                c.drawRoundRect(RectF(9f * u, 2f * u, 15f * u, 14f * u), 3f * u, 3f * u, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * u
                c.drawArc(RectF(5f * u, 6f * u, 19f * u, 19f * u), 0f, 180f, false, p)
                c.drawLine(12f * u, 19f * u, 12f * u, 22f * u, p)
                c.drawLine(8f * u, 22f * u, 16f * u, 22f * u, p)
            }
            3 -> {
                p.style = Paint.Style.FILL
                path.moveTo(3f * u, 9f * u)
                path.lineTo(8f * u, 9f * u)
                path.lineTo(13f * u, 4f * u)
                path.lineTo(13f * u, 20f * u)
                path.lineTo(8f * u, 15f * u)
                path.lineTo(3f * u, 15f * u)
                path.close()
                c.drawPath(path, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * u
                c.drawArc(RectF(10f * u, 8f * u, 18f * u, 16f * u), -50f, 100f, false, p)
                c.drawArc(RectF(8f * u, 5f * u, 21f * u, 19f * u), -50f, 100f, false, p)
            }
            4 -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * u
                path.moveTo(16f * u, 7f * u)
                path.lineTo(8.5f * u, 14.5f * u)
                path.quadTo(7f * u, 17f * u, 9.5f * u, 18.5f * u)
                path.quadTo(11.5f * u, 19.5f * u, 13f * u, 18f * u)
                path.lineTo(19f * u, 11.5f * u)
                path.quadTo(21.5f * u, 8f * u, 18.5f * u, 5.5f * u)
                path.quadTo(15.5f * u, 3.5f * u, 12.5f * u, 6.5f * u)
                path.lineTo(6f * u, 13.5f * u)
                c.drawPath(path, p)
            }
            6 -> {
                p.style = Paint.Style.FILL
                c.drawRoundRect(RectF(2f * u, 6f * u, 16f * u, 18f * u), 3f * u, 3f * u, p)
                path.moveTo(16f * u, 10f * u)
                path.lineTo(22f * u, 6.5f * u)
                path.lineTo(22f * u, 17.5f * u)
                path.lineTo(16f * u, 14f * u)
                path.close()
                c.drawPath(path, p)
            }
            7 -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * u
                c.drawArc(RectF(5f * u, 4f * u, 19f * u, 18f * u), 200f, 240f, false, p)
                p.style = Paint.Style.FILL
                path.moveTo(13f * u, 22f * u)
                path.lineTo(17f * u, 17f * u)
                path.lineTo(9.5f * u, 17f * u)
                path.close()
                c.drawPath(path, p)
            }
            else -> {
                p.style = Paint.Style.FILL
                path.moveTo(3f * u, 3f * u)
                path.lineTo(21f * u, 12f * u)
                path.lineTo(3f * u, 21f * u)
                path.lineTo(6f * u, 12f * u)
                path.close()
                c.drawPath(path, p)
            }
        }
        c.restore()
    }
}

/** Soft expanding rings behind the avatar while a call is ringing. */
class PulseRings(ctx: Context, private val active: Boolean) : View(ctx) {
    private var t = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var anim: ValueAnimator? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!active) return
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 2400
        a.repeatCount = ValueAnimator.INFINITE
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            t = it.animatedValue as Float
            invalidate()
        }
        a.start()
        anim = a
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val d = resources.displayMetrics.density
        val r0 = 62f * d
        val rMax = min(width, height) / 2f
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f * d
        if (!active) {
            p.color = Color.argb(50, 255, 255, 255)
            c.drawCircle(cx, cy, r0 + 8f * d, p)
            return
        }
        for (k in 0..2) {
            val ph = (t + k / 3f) % 1f
            p.color = Color.argb(((1f - ph) * 110f).toInt(), 255, 255, 255)
            c.drawCircle(cx, cy, r0 + ph * (rMax - r0), p)
        }
    }
}

/** Opening animation: Bluetooth messages between two chats + a plane flying around the world. */
class SnowView(ctx: Context) : View(ctx) {
    var level = 1f
    var darkMode = false
    private val d = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rnd = java.util.Random(5)
    private val count = 90
    private val fx = FloatArray(count) { rnd.nextFloat() }
    private val fy = FloatArray(count) { rnd.nextFloat() }
    private val depth = FloatArray(count) { 0.25f + rnd.nextFloat() * 0.75f }
    private val phase = FloatArray(count) { rnd.nextFloat() * 6.283f }
    private var last = 0L

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val now = System.nanoTime()
        val dt = if (last == 0L) 0.016f else Math.min(0.05f, (now - last) / 1.0e9f)
        last = now
        val t = now / 1.0e9
        val gust = d * 22f * (Math.sin(t * 0.25).toFloat() * 0.6f + Math.sin(t * 0.07 + 1.0).toFloat() * 0.4f)
        val n = (count * level).toInt().coerceIn(0, count)
        for (i in 0 until n) {
            val z = depth[i]
            val speed = (26f + 70f * z) * d
            var x = fx[i] * w
            var y = fy[i] * h
            y += speed * dt
            x += (gust * z + Math.sin(t * (0.6 + z) + phase[i]).toFloat() * 14f * d * z) * dt
            if (y > h + 12f * d) {
                y = -12f * d
                x = rnd.nextFloat() * w
            }
            if (x > w + 12f * d) x = -12f * d
            if (x < -12f * d) x = w + 12f * d
            fx[i] = x / w
            fy[i] = y / h
            val r = d * (0.9f + 3.0f * z)
            p.style = Paint.Style.FILL
            p.color = Color.WHITE
            p.alpha = (26 + 54 * z).toInt()
            c.drawCircle(x, y, r * 2.3f, p)
            p.alpha = (120 + 120 * z).toInt()
            c.drawCircle(x, y, r, p)
            if (!darkMode) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = d * 0.8f
                p.color = 0xFF9FC3E6.toInt()
                p.alpha = (60 + 70 * z).toInt()
                c.drawCircle(x, y, r, p)
            }
        }
        if (visibility == VISIBLE && n > 0) postInvalidateOnAnimation()
    }
}

class AiIntroView(ctx: Context) : View(ctx) {
    var progress = 0f
    var title = "FSA AI"
    var subtitle = ""
    private val d = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rnd = java.util.Random(11)
    private val starX = FloatArray(70) { rnd.nextFloat() }
    private val starY = FloatArray(70) { rnd.nextFloat() }
    private val starP = FloatArray(70) { rnd.nextFloat() * 6.283f }
    private val n = 26
    private val pkAng = FloatArray(n) { it * 6.2832f / n + rnd.nextFloat() * 0.18f }
    private val pkDelay = FloatArray(n) { 0.03f + it * 0.021f }
    private val pkCurve = FloatArray(n) { (rnd.nextFloat() - 0.5f) * 1.7f }
    private val glyph = arrayOf(
        "\uD83C\uDF0D", "\uD83D\uDCDA", "\uD83D\uDD2C", "\uD83D\uDD4C", "\uD83D\uDCA1", "\uD83E\uDDE0", "\uD83D\uDCF0",
        "\uD83D\uDDFA\uFE0F", "\u26BD", "\uD83C\uDF93", "\uD83E\uDDEC", "\uD83D\uDE80", "\uD83D\uDCE1"
    )
    private val tint = intArrayOf(0xFF7DD3FC.toInt(), 0xFF93C5FD.toInt(), 0xFFFCD34D.toInt(), 0xFF6EE7B7.toInt())
    private val dur = 0.4f

    private fun eio(t: Float): Float {
        return if (t < 0.5f) 4f * t * t * t else {
            val u = -2f * t + 2f
            1f - u * u * u / 2f
        }
    }

    private fun eo(t: Float): Float {
        val u = 1f - t
        return 1f - u * u * u
    }

    private fun sn(x: Float): Float = Math.sin(x.toDouble()).toFloat()
    private fun cs(x: Float): Float = Math.cos(x.toDouble()).toFloat()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val t = progress
        val cx = w / 2f
        val cy = h * 0.44f
        val base = Math.min(w, h)
        val zoom = if (t > 0.78f) (t - 0.78f) / 0.22f else 0f
        val zz = zoom * zoom
        val R = base * 0.17f * (1f + zz * 9f)
        val appear = Math.min(1f, t * 5f)

        // night sky
        p.reset()
        p.isAntiAlias = true
        p.shader = RadialGradient(cx, cy, Math.max(w, h) * 0.8f, intArrayOf(0xFF10294A.toInt(), 0xFF070B1A.toInt(), 0xFF02030A.toInt()), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        p.alpha = (255 * appear).toInt()
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null
        for (i in starX.indices) {
            p.color = Color.WHITE
            p.alpha = ((60f + 120f * (0.5f + 0.5f * sn(t * 14f + starP[i]))) * appear * (1f - zoom)).toInt().coerceIn(0, 255)
            c.drawCircle(starX[i] * w, starY[i] * h, d * (0.6f + (i % 3) * 0.5f), p)
        }

        // energy from arriving data
        var energy = 0f
        for (i in 0 until n) {
            val ta = pkDelay[i] + dur
            energy += Math.max(0f, 1f - Math.abs(t - ta) / 0.07f) * 0.05f
        }

        // glow around the globe
        p.shader = RadialGradient(cx, cy, R * (2.3f + energy * 2f), intArrayOf(0xAA3B8FD0.toInt(), 0x552563EB, 0x002563EB), floatArrayOf(0.35f, 0.7f, 1f), Shader.TileMode.CLAMP)
        p.alpha = (255 * appear * (1f - zoom)).toInt().coerceIn(0, 255)
        c.drawCircle(cx, cy, R * (2.3f + energy * 2f), p)

        // sphere
        p.shader = RadialGradient(cx - R * 0.35f, cy - R * 0.4f, R * 1.6f, intArrayOf(0xFFD6ECFF.toInt(), 0xFF1F5F99.toInt(), 0xFF08162B.toInt()), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        p.alpha = (255 * appear * (1f - zoom * 0.6f)).toInt().coerceIn(0, 255)
        c.drawCircle(cx, cy, R, p)
        p.shader = null

        // rotating globe lines
        val spin = 6.2832f * 2.5f * eo(Math.min(1f, t / 0.8f))
        val tilt = 0.38f
        p.style = Paint.Style.STROKE
        p.strokeWidth = d * 1.2f
        p.color = 0xFF67E8F9.toInt()
        val steps = 40
        for (mi in 0 until 10) {
            val lon0 = mi * 6.2832f / 10f + spin
            var px = 0f
            var py = 0f
            var pz = -1f
            for (s in 0..steps) {
                val lat = -1.5708f + 3.1416f * s / steps
                val x3 = cs(lat) * sn(lon0)
                val y3 = sn(lat)
                val z3 = cs(lat) * cs(lon0)
                val yy = y3 * cs(tilt) - z3 * sn(tilt)
                val zz3 = y3 * sn(tilt) + z3 * cs(tilt)
                val sx = cx + R * x3
                val sy = cy - R * yy
                if (s > 0 && pz > 0f && zz3 > 0f) {
                    p.alpha = (140f * Math.min(pz, zz3) * appear * (1f - zoom)).toInt().coerceIn(0, 255)
                    c.drawLine(px, py, sx, sy, p)
                }
                px = sx
                py = sy
                pz = zz3
            }
        }
        for (li in -2..2) {
            val lat = li * 0.5f
            var px = 0f
            var py = 0f
            var pz = -1f
            for (s in 0..steps) {
                val lon = 6.2832f * s / steps + spin
                val x3 = cs(lat) * sn(lon)
                val y3 = sn(lat)
                val z3 = cs(lat) * cs(lon)
                val yy = y3 * cs(tilt) - z3 * sn(tilt)
                val zz3 = y3 * sn(tilt) + z3 * cs(tilt)
                val sx = cx + R * x3
                val sy = cy - R * yy
                if (s > 0 && pz > 0f && zz3 > 0f) {
                    p.alpha = (110f * Math.min(pz, zz3) * appear * (1f - zoom)).toInt().coerceIn(0, 255)
                    c.drawLine(px, py, sx, sy, p)
                }
                px = sx
                py = sy
                pz = zz3
            }
        }
        // rim
        p.strokeWidth = d * 2f
        p.color = 0xFFA5F3FC.toInt()
        p.alpha = (90f * appear * (1f - zoom)).toInt().coerceIn(0, 255)
        c.drawCircle(cx, cy, R, p)
        p.style = Paint.Style.FILL

        // data flying in from all around the world
        val rm = Math.max(w, h) * 0.62f
        for (i in 0 until n) {
            val u = ((t - pkDelay[i]) / dur).coerceIn(0f, 1f)
            if (u <= 0f) continue
            val e = eio(u)
            val ang = pkAng[i]
            val sxp = cx + cs(ang) * rm
            val syp = cy + sn(ang) * rm
            val tx = cx + cs(ang) * R * 0.97f
            val ty = cy + sn(ang) * R * 0.97f
            val mx = (sxp + tx) / 2f - sn(ang) * pkCurve[i] * rm * 0.5f
            val my = (syp + ty) / 2f + cs(ang) * pkCurve[i] * rm * 0.5f
            val col = tint[i % tint.size]
            for (k in 9 downTo 0) {
                val ek = Math.max(0f, e - k * 0.03f)
                val a1 = (1f - ek)
                val bx = a1 * a1 * sxp + 2f * a1 * ek * mx + ek * ek * tx
                val by = a1 * a1 * syp + 2f * a1 * ek * my + ek * ek * ty
                p.color = col
                p.alpha = (230f * (1f - k / 10f) * (1f - zoom) * (if (u > 0.96f) 0f else 1f)).toInt().coerceIn(0, 255)
                c.drawCircle(bx, by, d * (4.2f - k * 0.3f) * (1f - e * 0.4f), p)
            }
            val a1 = 1f - e
            val hx = a1 * a1 * sxp + 2f * a1 * e * mx + e * e * tx
            val hy = a1 * a1 * syp + 2f * a1 * e * my + e * e * ty
            if (u < 0.96f) {
                p.color = col
                p.alpha = (50f * (1f - zoom)).toInt()
                c.drawCircle(hx, hy, d * 13f, p)
                p.alpha = (110f * (1f - zoom)).toInt()
                c.drawCircle(hx, hy, d * 7.5f, p)
                p.color = Color.WHITE
                p.alpha = (255f * (1f - zoom)).toInt()
                c.drawCircle(hx, hy, d * 3.4f, p)
                if (i % 2 == 0) {
                    p.textSize = d * 20f * (1f - e * 0.45f)
                    p.textAlign = Paint.Align.CENTER
                    p.color = Color.WHITE
                    p.alpha = (255f * (1f - zoom)).toInt()
                    c.drawText(glyph[(i / 2) % glyph.size], hx, hy - d * 10f, p)
                }
            }
            // ripple where the data lands
            val rp = (t - (pkDelay[i] + dur)) / 0.12f
            if (rp in 0f..1f) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = d * 2f
                p.color = col
                p.alpha = (200f * (1f - rp) * (1f - zoom)).toInt().coerceIn(0, 255)
                c.drawCircle(tx, ty, d * 4f + d * 30f * rp, p)
                p.style = Paint.Style.FILL
            }
        }

        // shock wave as the globe opens up
        if (zoom > 0f && zoom < 0.7f) {
            val sp = zoom / 0.7f
            p.style = Paint.Style.STROKE
            p.strokeWidth = d * 3f
            p.color = 0xFFBFE1FA.toInt()
            p.alpha = (200f * (1f - sp)).toInt().coerceIn(0, 255)
            c.drawCircle(cx, cy, R + base * 0.9f * sp, p)
            p.style = Paint.Style.FILL
        }

        // name
        val ta = ((t - 0.22f) / 0.2f).coerceIn(0f, 1f) * (1f - Math.min(1f, zoom * 3f))
        if (ta > 0f) {
            p.textAlign = Paint.Align.CENTER
            p.typeface = Typeface.DEFAULT_BOLD
            p.letterSpacing = 0.22f
            p.textSize = d * 30f
            p.color = Color.WHITE
            p.setShadowLayer(d * 14f, 0f, 0f, 0xFF3B8FD0.toInt())
            p.alpha = (255f * ta).toInt()
            c.drawText(title, cx, cy + R * 2.15f + d * 30f, p)
            p.clearShadowLayer()
            p.letterSpacing = 0f
            p.typeface = Typeface.DEFAULT
            p.textSize = d * 14f
            p.color = 0xFFDBEAFE.toInt()
            p.alpha = (230f * ta).toInt()
            c.drawText(subtitle, cx, cy + R * 2.15f + d * 56f, p)
        }
    }
}

class IconBtn(ctx: Context, private val kind: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        p.style = Paint.Style.FILL
        p.color = Color.argb(70, 0, 0, 0)
        c.drawCircle(w / 2, h / 2, minOf(w, h) / 2, p)
        p.color = Color.WHITE
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = w * 0.07f
        val cx = w / 2
        val cy = h / 2
        val u = w * 0.2f
        if (kind == 0) {
            c.drawLine(cx - u * 1.1f, cy - u * 0.9f, cx + u * 1.1f, cy - u * 0.9f, p)
            c.drawLine(cx - u * 0.4f, cy - u * 1.3f, cx + u * 0.4f, cy - u * 1.3f, p)
            val body = Path()
            body.moveTo(cx - u * 0.9f, cy - u * 0.9f)
            body.lineTo(cx - u * 0.7f, cy + u * 1.3f)
            body.lineTo(cx + u * 0.7f, cy + u * 1.3f)
            body.lineTo(cx + u * 0.9f, cy - u * 0.9f)
            c.drawPath(body, p)
            c.drawLine(cx - u * 0.3f, cy - u * 0.3f, cx - u * 0.25f, cy + u * 0.8f, p)
            c.drawLine(cx + u * 0.3f, cy - u * 0.3f, cx + u * 0.25f, cy + u * 0.8f, p)
        } else {
            c.drawLine(cx - u, cy - u, cx + u, cy + u, p)
            c.drawLine(cx + u, cy - u, cx - u, cy + u, p)
        }
    }
}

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
        a.duration = 4800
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
            0f, 0f, 0f, h, Color.parseColor("#0B2239"), Color.parseColor("#2F7DB8"), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null

        // twinkling stars
        for (k in 0 until 36) {
            val sx = ((k * 7919) % 1000) / 1000f * w
            val sy = ((k * 104729) % 1000) / 1000f * h * 0.62f
            val tw = 0.5f + 0.5f * sin(t * 12.566f + k)
            p.style = Paint.Style.FILL
            p.color = Color.argb((40 + 120 * tw).toInt(), 255, 255, 255)
            c.drawCircle(sx, sy, (0.8f + (k % 3) * 0.6f) * d, p)
        }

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
            cx, cy, r * 2.2f,
            intArrayOf(Color.argb(110, 94, 234, 212), Color.argb(0, 94, 234, 212)), null, Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, r * 2.2f, p)
        p.shader = null
        p.style = Paint.Style.FILL
        p.shader = RadialGradient(
            cx - r * 0.35f, cy - r * 0.35f, r * 1.5f,
            intArrayOf(Color.parseColor("#9FD0F0"), Color.parseColor("#3B8FD0"), Color.parseColor("#12304A")),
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

        // fading trail behind the plane
        for (j in 1..16) {
            val aj = th - j * 0.07f
            p.style = Paint.Style.FILL
            p.color = Color.argb(((1f - j / 17f) * 150f).toInt(), 255, 255, 255)
            c.drawCircle(ox(aj), oy(aj), (3.2f - j * 0.15f).coerceAtLeast(0.6f) * d, p)
        }

        val ta = ((t - 0.2f) / 0.2f).coerceIn(0f, 1f)
        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 34f * d
        p.color = Color.argb((255 * ta).toInt(), 255, 255, 255)
        c.save()
        val sc = 0.85f + 0.15f * ta
        c.scale(sc, sc, cx, h * 0.57f)
        c.drawText("BT Chat", cx, h * 0.57f, p)
        c.restore()
        p.typeface = Typeface.DEFAULT
        p.textSize = 14f * d
        p.color = Color.argb((200 * ta).toInt(), 204, 251, 241)
        c.drawText("Bluetooth messages & calls", cx, h * 0.57f + 26f * d, p)
        p.textSize = 12f * d
        p.color = Color.argb((170 * ta).toInt(), 204, 251, 241)
        c.drawText(Hub.tr("Developed by") + " " + Hub.tr("Aoun Abbas"), cx, h * 0.95f, p)

        val y0 = h * 0.77f
        val bw = w * 0.27f
        val bh = bw * 0.62f
        val lx = w * 0.06f
        val rxp = w - w * 0.06f - bw
        p.style = Paint.Style.FILL
        p.color = Color.argb(240, 255, 255, 255)
        c.drawRoundRect(RectF(lx, y0 - bh / 2f, lx + bw, y0 + bh / 2f), 16f * d, 16f * d, p)
        p.color = Color.parseColor("#BFE1FA")
        c.drawRoundRect(RectF(rxp, y0 - bh / 2f, rxp + bw, y0 + bh / 2f), 16f * d, 16f * d, p)
        for (i in 0..2) {
            val top = y0 - bh / 2f + (14f + i * 14f) * d
            p.color = Color.parseColor("#94A3B8")
            c.drawRoundRect(RectF(lx + 12f * d, top, lx + bw - 12f * d - i * 18f * d, top + 6f * d), 3f * d, 3f * d, p)
            p.color = Color.parseColor("#2F7DB8")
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
        p.color = Color.parseColor("#2F7DB8")
        c.drawPath(path, p)

        val u1 = (t * 5f) % 1f
        val u2 = (t * 5f + 0.5f) % 1f
        packet(c, lerp(lx + bw, rxp, u1), y0 - bh * 0.72f, u1, d)
        packet(c, lerp(rxp, lx + bw, u2), y0 + bh * 0.72f, u2, d)

        // typing dots in the right chat
        for (k in 0..2) {
            val bounce = sin(t * 18.85f - k * 0.9f).coerceAtLeast(0f)
            p.style = Paint.Style.FILL
            p.color = Color.argb(220, 15, 118, 110)
            c.drawCircle(rxp + bw * 0.5f + (k - 1) * 9f * d, y0 + bh * 0.28f - bounce * 4f * d, 2.4f * d, p)
        }

        // loading bar
        val barW = w * 0.36f
        val barY = h * 0.90f
        p.style = Paint.Style.FILL
        p.color = Color.argb(60, 255, 255, 255)
        c.drawRoundRect(RectF(cx - barW / 2f, barY, cx + barW / 2f, barY + 4f * d), 2f * d, 2f * d, p)
        p.color = Color.parseColor("#9FD0F0")
        c.drawRoundRect(RectF(cx - barW / 2f, barY, cx - barW / 2f + barW * t, barY + 4f * d), 2f * d, 2f * d, p)
    }
}

@SuppressLint("MissingPermission")
class MainActivity : Activity(), UiListener {
    private val teal = Color.parseColor("#2F7DB8")
    private val tealDark = Color.parseColor("#174A73")
    private val tealLight = Color.parseColor("#DDEEFB")
    private val dark: Boolean get() = Hub.flag("dark", false)
    private val surface: Int get() = if (dark) Color.parseColor("#12202F") else Color.WHITE
    private val pageBg: Int get() = if (dark) Color.parseColor("#0B1622") else Color.parseColor("#EEF4FA")
    private val ink: Int get() = if (dark) Color.parseColor("#E2E8F0") else Color.parseColor("#0F172A")
    private val gray: Int get() = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#64748B")
    private val line: Int get() = if (dark) Color.parseColor("#1F3347") else Color.parseColor("#DCE6F0")
    private val btnBg: Int get() = if (dark) Color.parseColor("#12304A") else tealLight
    private val btnFg: Int get() = if (dark) Color.parseColor("#BFE1FA") else tealDark
    private lateinit var snow: SnowView
    private val brand1 = Color.parseColor("#1F4E79")
    private val brand2 = Color.parseColor("#4A90C2")
    private val green = Color.parseColor("#16A34A")
    private val red = Color.parseColor("#DC2626")
    private val palette = intArrayOf(
        Color.parseColor("#2F7DB8"), Color.parseColor("#2563EB"), Color.parseColor("#9333EA"),
        Color.parseColor("#DB2777"), Color.parseColor("#EA580C"), Color.parseColor("#CA8A04"),
        Color.parseColor("#16A34A"), Color.parseColor("#0891B2")
    )
    private val M = ViewGroup.LayoutParams.MATCH_PARENT
    private val W = ViewGroup.LayoutParams.WRAP_CONTENT

    private lateinit var audio: AudioManager
    private lateinit var frame: FrameLayout
    private lateinit var body: FrameLayout
    private val handler = Handler(Looper.getMainLooper())

    private var screen = 0          // 0 home, 1 chat, 2 add phone
    private var tab = 0             // 0 chats, 1 calls, 2 me
    private var chatPeer = ""
    private var resumed = false

    // home
    private var tabContent: FrameLayout? = null
    private var homeSub: TextView? = null
    private val tabIcons = ArrayList<TextView>()
    private val tabTexts = ArrayList<TextView>()
    private val tabPills = ArrayList<FrameLayout>()
    private val tabIconViews = ArrayList<TabIcon>()
    private var chatsBadge: TextView? = null
    private var contactList = ArrayList<Contact>()
    private val lastMsgs = HashMap<String, Msg>()
    private val unreads = HashMap<String, Int>()
    private var chatsAdapter: BaseAdapter? = null
    private var chatsEmpty: TextView? = null
    private var callList = ArrayList<CallLog>()
    private var callsAdapter: BaseAdapter? = null
    private var callsEmpty: TextView? = null

    // chat
    private val chatMsgs = ArrayList<Msg>()
    private var chatAdapter: BaseAdapter? = null
    private var chatStatus: TextView? = null
    private var offlineBar: TextView? = null
    private var chatInput: EditText? = null
    private val thumbs = HashMap<Long, Bitmap>()
    private val thumbReq = HashSet<Long>()

    // call screen
    private var callView: View? = null
    private var callTimerTv: TextView? = null
    private var ringtone: Ringtone? = null
    private var vib: Vibrator? = null
    private var tone: ToneGenerator? = null
    private var speakerOn = false
    private var muted = false
    private var lastCallState = 0

    // voice messages / camera
    private var recorder: MediaRecorder? = null
    private var recFile: File? = null
    private var recStart = 0L
    private var recBar: LinearLayout? = null
    private var recTimer: TextView? = null
    private var barView: View? = null
    private var player: MediaPlayer? = null
    private var playingId = 0L
    private var capFile: File? = null
    private var photoRefresh = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
    private fun updateBadge() {
        val b = chatsBadge ?: return
        var n = 0
        for (c in Hub.db.contacts()) n += Hub.db.unreadCount(c.peerId)
        if (n > 0) {
            b.text = if (n > 99) "99+" else n.toString()
            b.visibility = View.VISIBLE
        } else {
            b.visibility = View.GONE
        }
    }

    private fun fadeIn(v: View) {
        v.alpha = 0f
        v.translationY = dp(8).toFloat()
        v.animate().alpha(1f).translationY(0f).setDuration(200).start()
    }

    private fun popIn(v: View) {
        v.scaleX = 0f
        v.scaleY = 0f
        v.animate().scaleX(1f).scaleY(1f).setStartDelay(150).setDuration(260)
            .setInterpolator(android.view.animation.OvershootInterpolator()).start()
    }

    private fun rippleColor(): Int = if (dark) Color.parseColor("#33FFFFFF") else Color.parseColor("#1F000000")

    private fun rippleRow(color: Int): android.graphics.drawable.Drawable =
        android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(rippleColor()),
            android.graphics.drawable.ColorDrawable(color), null
        )

    private fun rippleRounded(color: Int, r: Int): android.graphics.drawable.Drawable =
        android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(rippleColor()), rounded(color, r), rounded(Color.WHITE, r)
        )

    private fun dayNum(ts: Long): Int {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = ts
        return c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
    }

    private fun dayLabel(ts: Long): String {
        val d = dayNum(ts)
        if (d == dayNum(System.currentTimeMillis())) return tr("Today")
        val y = java.util.Calendar.getInstance()
        y.add(java.util.Calendar.DAY_OF_YEAR, -1)
        if (d == dayNum(y.timeInMillis)) return tr("Yesterday")
        return java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault()).format(java.util.Date(ts))
    }

    private fun brandCircle(): GradientDrawable {
        val g = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(brand1, brand2))
        g.shape = GradientDrawable.OVAL
        return g
    }

    private fun brandBar(): GradientDrawable = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(brand1, brand2))

    private fun pillGrad(c1: String, c2: String): GradientDrawable {
        val g = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.parseColor(c1), Color.parseColor(c2)))
        g.cornerRadius = dp(18).toFloat()
        return g
    }

    private fun outlinePill(fill: Int, stroke: Int, radius: Int = 18): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(fill)
        g.cornerRadius = dp(radius).toFloat()
        g.setStroke(dp(1), stroke)
        return g
    }

    private fun bubbleShape(mine: Boolean, color: Int, grouped: Boolean): GradientDrawable {
        val g = GradientDrawable()
        if (mine && color == teal) {
            g.orientation = GradientDrawable.Orientation.TL_BR
            g.colors = intArrayOf(brand1, brand2)
        } else {
            g.setColor(color)
            if (!mine) g.setStroke(dp(1), line)
        }
        val big = dp(18).toFloat()
        val tail = if (grouped) big else dp(4).toFloat()
        val tailRight = if (Hub.lang() == "ur") !mine else mine
        g.cornerRadii = if (tailRight) floatArrayOf(big, big, tail, tail, big, big, big, big)
        else floatArrayOf(tail, tail, big, big, big, big, big, big)
        return g
    }

    private fun iconBtn(kind: Int, bg: Int, tint: Int, click: () -> Unit): FrameLayout {
        val f = FrameLayout(this)
        f.background = circle(bg)
        val g = GlyphView(this, kind)
        g.tint = tint
        f.addView(g, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        f.setOnClickListener { click() }
        pressable(f)
        return f
    }

    private var listBuiltAt = 0L
    private var lastPopped = 0L

    private fun staggerIn(v: View, pos: Int) {
        if (System.currentTimeMillis() - listBuiltAt > 800) return
        v.alpha = 0f
        v.translationY = dp(14).toFloat()
        v.animate().alpha(1f).translationY(0f).setStartDelay((minOf(pos, 8) * 35).toLong()).setDuration(260)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun pressable(v: View) {
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
    }

    private fun tr(s: String): String = Hub.tr(s)

    private fun toast(t: String) = Toast.makeText(this, tr(t), Toast.LENGTH_LONG).show()

    private fun backArrow(): String = if (Hub.lang() == "ur") "\u2192" else "\u2190"

    private fun dlg(): AlertDialog.Builder =
        if (dark && Build.VERSION.SDK_INT >= 21) AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        else AlertDialog.Builder(this)

    private fun rounded(color: Int, r: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun label(t: String, size: Float, color: Int) = TextView(this).apply {
        text = tr(t)
        textSize = size
        setTextColor(color)
    }

    private fun btn(t: String, bg: Int, fg: Int, click: () -> Unit) = Button(this).apply {
        text = tr(t)
        isAllCaps = false
        textSize = 15f
        setTextColor(fg)
        background = rippleRounded(bg, 12)
        stateListAnimator = null
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { click() }
        pressable(this)
    }

    private fun fmtTime(ts: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))

    private fun fmtDay(ts: Long): String {
        val now = java.util.Calendar.getInstance()
        val t = java.util.Calendar.getInstance()
        t.timeInMillis = ts
        val same = now.get(java.util.Calendar.YEAR) == t.get(java.util.Calendar.YEAR) &&
            now.get(java.util.Calendar.DAY_OF_YEAR) == t.get(java.util.Calendar.DAY_OF_YEAR)
        return if (same) fmtTime(ts)
        else java.text.SimpleDateFormat("dd MMM", java.util.Locale.getDefault()).format(java.util.Date(ts))
    }

    private fun fmtDur(s: Long): String = "%d:%02d".format(s / 60, s % 60)

    private fun fmtSize(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "%.1f MB".format(n / 1048576.0)
    }

    private fun colorFor(key: String): Int = palette[(key.hashCode() and 0x7fffffff) % palette.size]

    private val photoCache = HashMap<String, Bitmap>()

    private fun decodeSampled(path: String, maxSide: Int): Bitmap? = try {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeFile(path, o)
        var s = 1
        while (o.outWidth / s > maxSide || o.outHeight / s > maxSide) s *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = s
        BitmapFactory.decodeFile(path, o2)
    } catch (e: Exception) {
        null
    }

    private fun photoOf(key: String): Bitmap? {
        val f = if (key == Hub.myId) Hub.myPhotoFile() else Hub.photoFile(key)
        if (!f.exists()) return null
        val tag = key + "_" + f.lastModified()
        val c = photoCache[tag]
        if (c != null) return c
        val b = decodeSampled(f.absolutePath, 256)
        if (b != null) photoCache[tag] = b
        return b
    }

    private fun avatar(name: String, key: String, size: Int, online: Boolean): View {
        val f = FrameLayout(this)
        val ph = photoOf(key)
        if (ph != null) {
            val iv = ImageView(this)
            iv.setImageBitmap(ph)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.background = circle(colorFor(key))
            iv.outlineProvider = ViewOutlineProvider.BACKGROUND
            iv.clipToOutline = true
            f.addView(iv, FrameLayout.LayoutParams(dp(size), dp(size)))
        } else {
            val tv = TextView(this)
            tv.text = if (key == Hub.AI_ID) "AI" else if (name.isEmpty()) "?" else name.substring(0, 1).uppercase()
            tv.gravity = Gravity.CENTER
            tv.setTextColor(Color.WHITE)
            tv.textSize = size * (if (key == Hub.AI_ID) 0.32f else 0.4f)
            tv.setTypeface(null, Typeface.BOLD)
            tv.background = circle(colorFor(key))
            f.addView(tv, FrameLayout.LayoutParams(dp(size), dp(size)))
        }
        if (online) {
            val dot = View(this)
            val g = GradientDrawable()
            g.shape = GradientDrawable.OVAL
            g.setColor(green)
            g.setStroke(dp(2), surface)
            dot.background = g
            f.addView(dot, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.END or Gravity.BOTTOM))
        }
        return f
    }

    // ================= lifecycle =================

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Hub.init(this)
        Xlate.watch()
        if (Hub.bt == null) {
            toast("This phone has no Bluetooth")
            finish()
            return
        }
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        window.statusBarColor = tealDark
        locked = lockEnabled() && !(Hub.unlockedSession && Hub.lastLeftAt > 0 &&
            android.os.SystemClock.elapsedRealtime() - Hub.lastLeftAt < lockTimeoutMs())
        frame = FrameLayout(this)
        body = FrameLayout(this)
        frame.addView(body, FrameLayout.LayoutParams(M, M))
        snow = SnowView(this)
        snow.darkMode = dark
        snow.visibility = if (Hub.flag("winter", true)) View.VISIBLE else View.GONE
        frame.addView(snow, FrameLayout.LayoutParams(M, M))
        val splash = SplashView(this)
        val showSplash = (b == null)
        if (showSplash) frame.addView(splash, FrameLayout.LayoutParams(M, M))
        setContentView(frame)
        if (b != null) tab = b.getInt("tab", 0)
        showHome()
        Hub.start()
        handleIntent(intent)
        if (!showSplash) {
            askPermissions()
            return
        }
        var done = false
        splash.start {
            if (!done) {
                done = true
                splash.animate().alpha(0f).scaleX(1.12f).scaleY(1.12f).setDuration(420).withEndAction {
                    frame.removeView(splash)
                    askPermissions()
                }.start()
            }
        }
    }

    companion object {
        val sysLocale: Locale = Locale.getDefault()
    }

    override fun attachBaseContext(base: Context) {
        val lang = base.getSharedPreferences("profile", Context.MODE_PRIVATE).getString("lang", "en")
        if (lang == "ur") {
            val cfg = Configuration(base.resources.configuration)
            val loc = Locale("ur")
            Locale.setDefault(loc)
            cfg.setLocale(loc)
            cfg.setLayoutDirection(loc)
            super.attachBaseContext(base.createConfigurationContext(cfg))
        } else {
            Locale.setDefault(sysLocale)
            super.attachBaseContext(base)
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("tab", tab)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Hub.ui = this
        Hub.kick()
        Xlate.retryQueue()
        if (camPaused) {
            camPaused = false
            if (Hub.callState == 3 && Hub.callVideo && camWanted) startCamera()
        }
        if (leaving) {
            leaving = false
        } else if (lockEnabled() && !locked && Hub.lastLeftAt > 0 &&
            android.os.SystemClock.elapsedRealtime() - Hub.lastLeftAt >= lockTimeoutMs()
        ) {
            locked = true
        }
        applySecure()
        updateLock()
        if (pendingCore) {
            pendingCore = false
            askCorePermissions()
        }
        refreshCurrent()
        renderCall()
        if (screen == 1) {
            Hub.markRead(chatPeer)
            Notif.cancelMessage(chatPeer)
        }
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        Hub.lastLeftAt = android.os.SystemClock.elapsedRealtime()
        if (cam != null) {
            camPaused = true
            stopCamera()
            Hub.setLocalVideo(false)
        }
        if (recorder != null) finishRecording(false)
        stopPlay()
        if (Hub.ui === this) Hub.ui = null
    }

    override fun onBackPressed() {
        if (lockView != null) {
            if (padMode == 0) moveTaskToBack(true) else hideLock()
            return
        }
        if (scanView != null) {
            closeScanner()
            return
        }
        if (libsView != null) {
            closeLibs()
            return
        }
        if (statusView != null) {
            closeStatus()
            return
        }
        if (callView != null) return
        if (screen != 0) showHome() else super.onBackPressed()
    }

    // ================= permissions =================

    private fun hasBtPerm() =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private var pendingCore = false
    private var scanAfter: (() -> Unit)? = null
    private var reqBar: LinearLayout? = null

    private fun locationOn(): Boolean {
        if (Build.VERSION.SDK_INT >= 31) return true
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        return try {
            lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) {
            true
        }
    }

    private fun afterLocationCheck(onOk: () -> Unit) {
        if (locationOn()) {
            onOk()
            return
        }
        explain(
            "Turn on Location",
            "Android needs Location switched on to find nearby Bluetooth phones on this version. BT Chat does not use your location.",
            "Open settings",
            { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
            { }
        )
    }

    private fun ensureScanPermission(onOk: () -> Unit) {
        if (Hub.hasScanPerm()) {
            afterLocationCheck(onOk)
            return
        }
        val perm = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION
        val why = if (Build.VERSION.SDK_INT >= 31)
            "To find nearby phones, Android needs your permission for Nearby devices."
        else
            "To find nearby phones, Android needs the Location permission. BT Chat does not use your location."
        explain("Find nearby users", why, "Allow", {
            scanAfter = onOk
            requestPermissions(arrayOf(perm), 3)
        }, { })
    }

    private fun scanNearby(status: TextView) {
        ensureScanPermission {
            status.text = tr("Looking for nearby phones...")
            Thread {
                val list = Hub.scanOnce()
                runOnUiThread {
                    if (list.isEmpty()) {
                        status.text = tr("No new phones found nearby. Make sure BT Chat is open on the other phone.")
                    } else {
                        status.text = ""
                        val names = list.map { it.name ?: it.address }.toTypedArray()
                        dlg().setTitle(tr("Nearby phones")).setItems(names) { _, which ->
                            val d = list[which]
                            status.text = tr("Connecting to") + " " + (d.name ?: d.address) + "..."
                            Thread {
                                val ok = Hub.dial(d, true)
                                runOnUiThread {
                                    if (ok) {
                                        toast("Connected")
                                        showHome()
                                    } else {
                                        status.text = tr("Could not connect. Open BT Chat on that phone and try again.")
                                    }
                                }
                            }.start()
                        }.show()
                    }
                }
            }.start()
        }
    }

    private fun notifEnabled(): Boolean =
        (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).areNotificationsEnabled()

    private fun explain(title: String, msg: String, ok: String, onOk: () -> Unit, onSkip: () -> Unit) {
        dlg().setTitle(tr(title)).setMessage(tr(msg)).setCancelable(false)
            .setPositiveButton(tr(ok)) { _, _ -> onOk() }
            .setNegativeButton(tr("Not now")) { _, _ -> onSkip() }
            .show()
    }

    /** Step 1: notifications (explained first), then Bluetooth + microphone, then background. */
    private fun askPermissions() {
        val permMissing = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if ((permMissing || !notifEnabled()) && !Hub.flag("notifAsked", false)) {
            Hub.setFlag("notifAsked", true)
            explain(
                "Turn on notifications",
                "Allow notifications so you never miss a message or an incoming call, even when the app is closed.",
                "Allow",
                {
                    if (permMissing) {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
                    } else {
                        pendingCore = true
                        openNotifSettings()
                    }
                },
                { askCorePermissions() }
            )
        } else {
            askCorePermissions()
        }
    }

    private fun askCorePermissions() {
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (!hasBtPerm()) need.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (need.isEmpty()) {
            afterPermissions()
        } else if (!Hub.flag("coreExplained", false)) {
            Hub.setFlag("coreExplained", true)
            explain(
                "Bluetooth and microphone",
                "BT Chat uses Bluetooth to find and connect to nearby phones, and the microphone for voice messages and calls.",
                "Continue",
                { requestPermissions(need.toTypedArray(), 1) },
                { afterPermissions() }
            )
        } else {
            requestPermissions(need.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (c == 2) {
            askCorePermissions()
            return
        }
        if (c == 5) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openScanner() else toast("Camera permission is needed to scan.")
            return
        }
        if (c == 4) {
            val pp = pendingVideoPeer
            pendingVideoPeer = null
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                if (pp != null) startCall(pp, true) else if (camWanted) startCamera()
            }
            return
        }
        if (c == 3) {
            val f = scanAfter
            scanAfter = null
            if (Hub.hasScanPerm() && f != null) afterLocationCheck(f) else toast("Permission was not granted.")
            return
        }
        if (!hasBtPerm()) {
            toast("Bluetooth permission is needed. Open phone Settings > Apps > BT Chat > Permissions and allow it.")
        } else {
            afterPermissions()
        }
    }

    private fun afterPermissions() {
        val a = Hub.bt
        if (a != null && !a.isEnabled) {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
        }
        Hub.startService(this)
        refreshCurrent()
        if (a != null && a.isEnabled) {
            if (!Hub.flag("netAsked", false)) maybeAskNetwork() else maybeAskBackground()
        }
    }

    /** First run: the phone joins the network (auto-connect + relay) and Android asks for the scan permission. */
    private fun maybeAskNetwork() {
        Hub.setFlag("netAsked", true)
        dlg().setTitle(tr("Join the BT Chat network"))
            .setMessage(tr("BT Chat connects to nearby phones automatically and passes encrypted messages between phones that are out of range. Your phone cannot read them. You can turn this off anytime in Me \u2192 Mesh network."))
            .setCancelable(false)
            .setPositiveButton(tr("Continue")) { _, _ ->
                val perm = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION
                if (Hub.hasScanPerm()) {
                    afterLocationCheck { Hub.kick() }
                } else {
                    scanAfter = { Hub.kick() }
                    requestPermissions(arrayOf(perm), 3)
                }
            }
            .show()
    }

    private fun maybeAskBackground() {
        if (Hub.flag("bgAsked", false)) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= 23 && pm.isIgnoringBatteryOptimizations(packageName)) return
        Hub.setFlag("bgAsked", true)
        explain(
            "Keep running in the background",
            "To receive messages and calls when the app is closed, allow BT Chat to run without battery limits.",
            "Open settings",
            { openBatterySettings() },
            { }
        )
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (res != RESULT_OK) {
            if (req == 11 || req == 12) {
                capFile?.delete()
                capFile = null
            }
            return
        }
        when (req) {
            33 -> {
                val said = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                if (said != null) chatInput?.append(said)
            }
            32 -> {
                val qu = data?.data
                if (qu != null) decodeQrImage(qu)
            }
            10 -> {
                val cd = data?.clipData
                if (cd != null && cd.itemCount > 0) {
                    for (k in 0 until cd.itemCount) Hub.sendFile(chatPeer, cd.getItemAt(k).uri)
                } else {
                    val u = data?.data
                    if (u != null) Hub.sendFile(chatPeer, u)
                }
            }
            11, 12 -> {
                val f = capFile
                capFile = null
                if (f != null && f.exists() && f.length() > 0) {
                    Hub.sendLocalFile(chatPeer, f, f.name, if (req == 12) 2 else 1)
                }
            }
            13 -> {
                val u = data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
                Hub.setSettingString("ringtone", u?.toString())
                toast("Ringtone saved")
            }
            14 -> {
                val u = data?.data
                if (u != null) {
                    photoRefresh = true
                    Hub.setMyPhoto(u)
                    toast("Photo updated")
                }
            }
            16 -> {
                val u = data?.data
                if (u != null) {
                    Hub.postImageStatus(u)
                    toast("Status posted")
                }
            }
            15 -> {
                val u = data?.data
                if (u != null) restoreBackupUi(u)
            }
            17 -> {
                val u = data?.data
                if (u != null) {
                    toast("Reading the file...")
                    Thread {
                        val n = try { Hub.kbImport(u) } catch (e: Exception) { -1 }
                        runOnUiThread { toast(if (n >= 0) tr("Learned") + ": " + n else "Could not read this file.") }
                    }.start()
                }
            }
        }
    }

    // ================= UiListener =================

    override fun onContactsChanged() {
        runOnUiThread {
            if (photoRefresh && screen == 0 && tab == 3) {
                photoRefresh = false
                showTab()
            } else {
                refreshCurrent()
            }
        }
    }

    override fun onTyping(peerId: String) {
        runOnUiThread {
            if (screen == 1 && chatPeer == peerId) {
                typingUntil = System.currentTimeMillis() + 4000
                updateChatStatus()
                handler.removeCallbacks(typingReset)
                handler.postDelayed(typingReset, 4200)
            }
        }
    }

    override fun onStatusChanged() {
        runOnUiThread { if (screen == 0 && tab == 2) reloadStatus() }
    }

    override fun onMessagesChanged(peerId: String) {
        runOnUiThread {
            refreshCurrent()
            if (peerId == Hub.AI_ID && autoSpeak && chatPeer == Hub.AI_ID) {
                val last = Hub.db.msgs(Hub.AI_ID).lastOrNull()
                if (last != null && !last.mine && !last.isFile && last.id != lastSpokenId && last.text.isNotBlank() && !last.text.startsWith("\u23F3")) {
                    lastSpokenId = last.id
                    speak(last.text)
                }
            }
        }
    }

    override fun onCallStateChanged() {
        runOnUiThread {
            renderCall()
            applyVideoUi()
            updateLock()
            refreshCurrent()
        }
    }

    override fun onCallsChanged() {
        runOnUiThread { refreshCurrent() }
    }

    override fun onNote(text: String) {
        runOnUiThread { toast(text) }
    }

    override fun isViewing(peerId: String): Boolean = resumed && screen == 1 && chatPeer == peerId

    private fun refreshCurrent() {
        if (!this::body.isInitialized) return
        when (screen) {
            0 -> refreshHome()
            1 -> reloadChat()
        }
    }

    private fun setScreen(v: View) {
        body.removeAllViews()
        body.addView(v, FrameLayout.LayoutParams(M, M))
        fadeIn(v)
        if (::snow.isInitialized) snow.level = if (chatPeer.isEmpty()) 1f else if (chatPeer == Hub.AI_ID) 0.9f else 0.35f
    }

    private fun simpleHeader(title: String, onBack: () -> Unit): View {
        val h = LinearLayout(this)
        h.background = brandBar()
        h.elevation = dp(4).toFloat()
        h.gravity = Gravity.CENTER_VERTICAL
        h.setPadding(dp(8), dp(14), dp(12), dp(14))
        h.addView(label(backArrow(), 24f, Color.WHITE).apply {
            setPadding(dp(8), 0, dp(14), 0)
            setOnClickListener { onBack() }
        })
        h.addView(label(title, 20f, Color.WHITE).apply { setTypeface(null, Typeface.BOLD) })
        return h
    }

    // ================= home =================

    private fun showHome() {
        screen = 0
        chatPeer = ""
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(pageBg)

        val header = LinearLayout(this)
        header.orientation = LinearLayout.VERTICAL
        val hg = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(brand1, brand2))
        val hr = dp(22).toFloat()
        hg.cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, hr, hr, hr, hr)
        header.background = hg
        header.setPadding(dp(18), dp(16), dp(18), dp(20))
        header.elevation = dp(4).toFloat()
        header.addView(label("BT Chat", 24f, Color.WHITE).apply { setTypeface(null, Typeface.BOLD) })
        val sub = label("", 13f, tealLight)
        homeSub = sub
        header.addView(sub)
        root.addView(header, lp(M, W))

        val content = FrameLayout(this)
        tabContent = content
        root.addView(content, lp(M, 0, 1f))

        val bar = LinearLayout(this)
        bar.setBackgroundColor(surface)
        bar.elevation = dp(10).toFloat()
        bar.setPadding(dp(4), dp(6), dp(4), dp(6))
        tabIcons.clear()
        tabTexts.clear()
        tabPills.clear()
        tabIconViews.clear()
        val names = arrayOf("Chats", "Calls", "Status", "Me")
        for (i in 0..3) {
            val item = LinearLayout(this)
            item.orientation = LinearLayout.VERTICAL
            item.gravity = Gravity.CENTER_HORIZONTAL
            val pill = FrameLayout(this)
            val icon = TabIcon(this, i)
            pill.addView(icon, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            if (i == 0) {
                val badge = label("", 10f, Color.WHITE)
                badge.gravity = Gravity.CENTER
                badge.background = rounded(red, 8)
                badge.setPadding(dp(5), 0, dp(5), 0)
                badge.visibility = View.GONE
                chatsBadge = badge
                val blp = FrameLayout.LayoutParams(W, dp(16), Gravity.TOP or Gravity.END)
                blp.setMargins(0, 0, dp(8), 0)
                pill.addView(badge, blp)
            }
            item.addView(pill, lp(dp(60), dp(32)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            val tx = label(names[i], 11f, gray)
            tx.gravity = Gravity.CENTER
            tx.setPadding(0, dp(2), 0, 0)
            item.addView(tx, lp(W, W).apply { gravity = Gravity.CENTER_HORIZONTAL })
            tabPills.add(pill)
            tabIconViews.add(icon)
            tabTexts.add(tx)
            item.setOnClickListener {
                tab = i
                showTab()
            }
            pressable(item)
            bar.addView(item, lp(0, W, 1f))
        }
        root.addView(bar, lp(M, W))
        setScreen(root)
        showTab()
    }

    private fun showTab() {
        val c = tabContent ?: return
        listBuiltAt = System.currentTimeMillis()
        c.removeAllViews()
        for (i in 0..3) {
            val sel = i == tab
            tabTexts[i].setTextColor(if (sel) teal else gray)
            tabTexts[i].setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
            tabIconViews[i].tint = if (sel) (if (dark) Color.parseColor("#BFE1FA") else tealDark) else gray
            tabPills[i].background = if (sel) rounded(btnBg, 16) else null
            if (sel) {
                tabPills[i].scaleX = 0.6f
                tabPills[i].animate().scaleX(1f).setDuration(240)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
                tabIconViews[i].scaleX = 0.8f
                tabIconViews[i].scaleY = 0.8f
                tabIconViews[i].animate().scaleX(1f).scaleY(1f).setDuration(260)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
            }
        }
        when (tab) {
            0 -> c.addView(buildChats(), FrameLayout.LayoutParams(M, M))
            1 -> c.addView(buildCalls(), FrameLayout.LayoutParams(M, M))
            2 -> c.addView(buildStatus(), FrameLayout.LayoutParams(M, M))
            else -> c.addView(buildMe(), FrameLayout.LayoutParams(M, M))
        }
        if (c.childCount > 0) fadeIn(c.getChildAt(0))
        val pill = label("\u2728 FSA AI", 13f, Color.WHITE)
        pill.gravity = Gravity.CENTER
        pill.setTypeface(null, Typeface.BOLD)
        pill.setPadding(dp(14), 0, dp(14), 0)
        val pillBg = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.parseColor("#3B8FD0"), Color.parseColor("#2563EB")))
        pillBg.cornerRadius = dp(18).toFloat()
        pill.background = pillBg
        pill.elevation = dp(4).toFloat()
        pill.setOnClickListener { openAiAnimated(pill) }
        pressable(pill)
        val plp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(36), Gravity.START or Gravity.BOTTOM)
        plp.setMargins(dp(16), 0, 0, dp(22))
        c.addView(pill, plp)
        updateBadge()
        updateHomeSub()
    }

    private fun updateHomeSub() {
        val n = Hub.onlineCount()
        homeSub?.text = tr("You") + ": " + Hub.myName + "  \u2022  ID " + Hub.myId + "  \u2022  " + n + " " + tr("online") + (if (Hub.flag("tower", false)) "  \u2022  " + tr("Tower mode") else "")
    }

    private fun refreshHome() {
        updateHomeSub()
        updateBadge()
        if (tab == 0) reloadContacts() else if (tab == 1) reloadCalls() else if (tab == 2) reloadStatus()
    }

    // ----- chats tab -----

    private fun buildChats(): View {
        val f = FrameLayout(this)
        val lv = ListView(this)
        lv.divider = null
        lv.dividerHeight = 0
        chatsAdapter = object : BaseAdapter() {
            override fun getCount() = contactList.size
            override fun getItem(i: Int): Any = contactList[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val r = contactRow(contactList[i])
                staggerIn(r, i)
                return r
            }
        }
        lv.adapter = chatsAdapter
        lv.setOnItemClickListener { _, v, pos, _ ->
            val pid = contactList[pos].peerId
            if (pid == Hub.AI_ID) openAiAnimated(v) else showChat(pid)
        }
        lv.setOnItemLongClickListener { _, _, pos, _ ->
            contactMenu(contactList[pos])
            true
        }
        f.addView(lv, FrameLayout.LayoutParams(M, M))
        val empty = label("No contacts yet.\nTap + to add a paired phone.", 15f, gray)
        empty.gravity = Gravity.CENTER
        chatsEmpty = empty
        f.addView(empty, FrameLayout.LayoutParams(M, M))
        val fab = label("+", 30f, Color.WHITE)
        fab.gravity = Gravity.CENTER
        fab.background = brandCircle()
        fab.elevation = dp(8).toFloat()
        fab.setOnClickListener { showAdd() }
        popIn(fab)
        pressable(fab)
        val flp = FrameLayout.LayoutParams(dp(58), dp(58), Gravity.END or Gravity.BOTTOM)
        flp.setMargins(0, 0, dp(18), dp(18))
        f.addView(fab, flp)

        reloadContacts()
        return f
    }

    private fun reloadContacts() {
        val l = Hub.db.contacts()
        lastMsgs.clear()
        unreads.clear()
        for (c in l) {
            val m = Hub.db.lastMsg(c.peerId)
            if (m != null) lastMsgs[c.peerId] = m
            unreads[c.peerId] = Hub.db.unreadCount(c.peerId)
        }
        l.sortByDescending {
            (if (it.pinned) (1L shl 61) else 0L) + (if (Hub.isOnline(it.peerId)) (1L shl 60) else 0L) +
                (lastMsgs[it.peerId]?.ts ?: it.lastSeen)
        }
        contactList = l
        chatsAdapter?.notifyDataSetChanged()
        chatsEmpty?.visibility = if (l.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun contactRow(c: Contact): View {
        val online = Hub.isOnline(c.peerId)
        val last = lastMsgs[c.peerId]
        val unread = unreads[c.peerId] ?: 0
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.background = rippleRow(if (c.peerId == Hub.AI_ID) (if (dark) Color.parseColor("#10294A") else Color.parseColor("#E8F3FC")) else surface)
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(14), dp(11), dp(14), dp(11))
        row.addView(avatar(c.name, c.peerId, 52, online))
        val mid = LinearLayout(this)
        mid.orientation = LinearLayout.VERTICAL
        mid.setPadding(dp(12), 0, dp(8), 0)
        val nm = label(
            (if (c.pinned) "\uD83D\uDCCC " else "") + c.name + (if (c.muted) " \uD83D\uDD07" else "") +
                (if (c.blocked) " (" + tr("blocked") + ")" else "") + (if (c.req) " (" + tr("new") + ")" else ""), 16f, ink
        )
        nm.setTypeface(null, Typeface.BOLD)
        nm.maxLines = 1
        nm.ellipsize = TextUtils.TruncateAt.END
        mid.addView(nm)
        val preview = when {
            last == null -> if (online) "online" else "Tap to chat"
            last.isFile -> "\uD83D\uDCCE " + last.fileName
            else -> last.text
        }
        val pv = label(preview, 14f, if (online && last == null) green else gray)
        pv.maxLines = 1
        pv.ellipsize = TextUtils.TruncateAt.END
        mid.addView(pv)
        row.addView(mid, lp(0, W, 1f))
        val right = LinearLayout(this)
        right.orientation = LinearLayout.VERTICAL
        right.gravity = Gravity.END
        right.addView(label(fmtDay(last?.ts ?: c.lastSeen), 11f, if (unread > 0) teal else gray))
        if (unread > 0) {
            val b = label(unread.toString(), 11f, Color.WHITE)
            b.gravity = Gravity.CENTER
            b.background = brandBar().apply { cornerRadius = dp(10).toFloat() }
            b.setPadding(dp(7), dp(1), dp(7), dp(1))
            right.addView(b, lp(W, W).apply { topMargin = dp(4) })
        }
        row.addView(right)
        wrap.addView(row)
        val div = View(this)
        div.setBackgroundColor(line)
        wrap.addView(div, lp(M, 1).apply { leftMargin = dp(76) })
        return wrap
    }

    private fun contactMenu(c: Contact, inChat: Boolean = false) {
        val keys = ArrayList<String>()
        if (inChat) keys.add("Search")
        keys.add("Rename")
        if (c.pub.isNotEmpty()) {
            keys.add("Security code")
            keys.add("Reset security code")
        }
        keys.add(if (c.muted) "Unmute chat" else "Mute chat")
        keys.add(if (c.pinned) "Unpin chat" else "Pin chat")
        keys.add(if (c.blocked) "Unblock" else "Block")
        keys.add("Clear chat")
        keys.add("Delete contact and chat")
        val labels = keys.map { tr(it) }.toTypedArray()
        dlg().setTitle(c.name).setItems(labels) { _, which ->
            when (keys[which]) {
                "Search" -> toggleSearch()
                "Rename" -> renameContact(c)
                "Security code" -> dlg().setTitle(tr("Security code"))
                    .setMessage(Hub.safetyCode(c.peerId) + "\n\n" + tr("Compare this code with your contact in person. If it matches, nobody is listening in between."))
                    .setPositiveButton(tr("OK"), null).show()
                "Reset security code" -> {
                    Hub.resetPub(c.peerId)
                    toast("Security code reset. It will be saved again when you next connect.")
                }
                "Mute chat" -> Hub.setContactFlag(c.peerId, "muted", true)
                "Unmute chat" -> Hub.setContactFlag(c.peerId, "muted", false)
                "Pin chat" -> Hub.setContactFlag(c.peerId, "pinned", true)
                "Unpin chat" -> Hub.setContactFlag(c.peerId, "pinned", false)
                "Block" -> {
                    Hub.setContactFlag(c.peerId, "blocked", true)
                    toast("Blocked. This contact can no longer connect to you.")
                }
                "Unblock" -> {
                    Hub.setContactFlag(c.peerId, "blocked", false)
                    toast("Unblocked")
                }
                "Clear chat" -> Hub.clearChat(c.peerId)
                else -> {
                    Hub.deleteContact(c.peerId)
                    if (inChat) showHome()
                }
            }
        }.show()
    }

    // ----- calls tab -----

    private fun buildCalls(): View {
        val f = FrameLayout(this)
        val lv = ListView(this)
        lv.divider = null
        lv.dividerHeight = 0
        callsAdapter = object : BaseAdapter() {
            override fun getCount() = callList.size
            override fun getItem(i: Int): Any = callList[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val r = callRow(callList[i])
                staggerIn(r, i)
                return r
            }
        }
        lv.adapter = callsAdapter
        lv.setOnItemClickListener { _, _, pos, _ -> startCall(callList[pos].peerId) }
        lv.setOnItemLongClickListener { _, _, pos, _ ->
            val cl = callList[pos]
            dlg()
                .setTitle(cl.name)
                .setItems(arrayOf(tr("Delete this entry"), tr("Clear all call history"))) { _, which ->
                    if (which == 0) Hub.db.deleteCall(cl.cid) else Hub.db.clearCalls()
                    reloadCalls()
                }
                .show()
            true
        }
        f.addView(lv, FrameLayout.LayoutParams(M, M))
        val empty = label("No calls yet.", 15f, gray)
        empty.gravity = Gravity.CENTER
        callsEmpty = empty
        f.addView(empty, FrameLayout.LayoutParams(M, M))
        reloadCalls()
        return f
    }

    private fun reloadCalls() {
        callList = Hub.db.calls()
        callsAdapter?.notifyDataSetChanged()
        callsEmpty?.visibility = if (callList.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun callRow(c: CallLog): View {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.background = rippleRow(surface)
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(14), dp(10), dp(14), dp(10))
        row.addView(avatar(c.name, c.peerId, 46, false))
        val mid = LinearLayout(this)
        mid.orientation = LinearLayout.VERTICAL
        mid.setPadding(dp(12), 0, dp(8), 0)
        val nm = label(c.name, 16f, if (c.dir == 2) red else ink)
        nm.setTypeface(null, Typeface.BOLD)
        mid.addView(nm)
        val what = when (c.dir) {
            0 -> "\u2199 " + tr("Incoming")
            1 -> "\u2197 " + tr("Outgoing")
            else -> "\u2199 " + tr("Missed")
        }
        val extra = if (c.dur > 0) "  \u2022  " + fmtDur(c.dur) else ""
        mid.addView(label(what + extra, 13f, if (c.dir == 2) red else gray))
        row.addView(mid, lp(0, W, 1f))
        row.addView(label(fmtDay(c.ts), 12f, gray))
        wrap.addView(row)
        val div = View(this)
        div.setBackgroundColor(line)
        wrap.addView(div, lp(M, 1).apply { leftMargin = dp(72) })
        return wrap
    }

    // ----- me tab -----

    private fun buildMe(): View {
        val sv = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(16), dp(16), dp(16))

        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.gravity = Gravity.CENTER_HORIZONTAL
        card.background = rounded(surface, 16)
        card.elevation = dp(2).toFloat()
        card.setPadding(dp(16), dp(20), dp(16), dp(20))
        val myAv = avatar(Hub.myName, Hub.myId, 84, false)
        myAv.setOnClickListener { pickImage(14) }
        card.addView(myAv)
        card.addView(label("Tap the picture to change your photo", 12f, gray).apply { setPadding(0, dp(6), 0, 0) })
        val idv = label("ID " + Hub.myId, 14f, gray)
        idv.setPadding(0, dp(10), 0, dp(14))
        card.addView(idv)
        val nameIn = EditText(this)
        nameIn.setText(Hub.myName)
        nameIn.hint = tr("Your name")
        nameIn.setTextColor(ink)
        nameIn.setHintTextColor(gray)
        nameIn.isSingleLine = true
        nameIn.background = rounded(pageBg, 12)
        nameIn.setPadding(dp(14), dp(10), dp(14), dp(10))
        card.addView(nameIn, lp(M, W))
        card.addView(btn("Save name", teal, Color.WHITE) {
            val n = nameIn.text.toString().trim()
            if (n.isNotEmpty()) {
                Hub.setName(n)
                toast("Saved")
                updateHomeSub()
            }
        }, lp(M, W).apply { topMargin = dp(10) })
        col.addView(card, lp(M, W))

        val info = label(
            "How it works\n\n" +
                "\u2022 Pair a phone once in Bluetooth settings, then tap Add phone.\n" +
                "\u2022 After that, phones you added connect automatically whenever they are in range and BT Chat is open.\n" +
                "\u2022 Messages are saved on this phone. If a contact is offline, your message waits and is sent when they come back.",
            14f, ink
        )
        info.background = rounded(surface, 16)
        info.elevation = dp(2).toFloat()
        info.setPadding(dp(16), dp(14), dp(16), dp(14))
        col.addView(info, lp(M, W).apply { topMargin = dp(14) })
        col.addView(btn("Add a phone", btnBg, btnFg) { showAdd() }, lp(M, W).apply { topMargin = dp(14) })
        col.addView(btn("Open Bluetooth settings", btnBg, btnFg) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }, lp(M, W).apply { topMargin = dp(8) })
        val gen = LinearLayout(this)
        gen.orientation = LinearLayout.VERTICAL
        gen.background = rounded(surface, 16)
        gen.elevation = dp(2).toFloat()
        gen.setPadding(dp(16), dp(12), dp(16), dp(12))
        gen.addView(label("Language and appearance", 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        gen.addView(
            btn(tr("Language") + ": " + (if (Hub.lang() == "ur") "\u0627\u0631\u062F\u0648" else "English"), btnBg, btnFg) {
                chooseLanguage()
            }, lp(M, W).apply { topMargin = dp(8) }
        )
        val dr = LinearLayout(this)
        dr.gravity = Gravity.CENTER_VERTICAL
        dr.setPadding(0, dp(10), 0, dp(4))
        dr.addView(label("Dark mode", 15f, ink), lp(0, W, 1f))
        val ds = Switch(this)
        ds.isChecked = dark
        ds.setOnCheckedChangeListener { _, c ->
            Hub.setFlag("dark", c)
            recreate()
        }
        dr.addView(ds)
        gen.addView(dr)
        val wr = LinearLayout(this)
        wr.gravity = Gravity.CENTER_VERTICAL
        wr.setPadding(0, dp(10), 0, dp(4))
        wr.addView(label("Snowfall", 15f, ink), lp(0, W, 1f))
        val ws = Switch(this)
        ws.isChecked = Hub.flag("winter", true)
        ws.setOnCheckedChangeListener { _, c ->
            Hub.setFlag("winter", c)
            snow.visibility = if (c) View.VISIBLE else View.GONE
            if (c) snow.invalidate()
        }
        wr.addView(ws)
        gen.addView(wr)
        val ni = LinearLayout(this)
        ni.orientation = LinearLayout.VERTICAL
        ni.setPadding(0, dp(12), 0, dp(4))
        ni.addView(label("Internet messaging and calls", 15f, ink).apply { setTypeface(null, Typeface.BOLD) })
        ni.addView(label("Chat and call your friends over the internet too. This needs a free relay server (one-time setup).", 12f, gray).apply { setPadding(0, dp(2), 0, dp(6)) })
        val nrow = LinearLayout(this)
        nrow.gravity = Gravity.CENTER_VERTICAL
        nrow.addView(label("Use the internet", 15f, ink), lp(0, W, 1f))
        val nsw = Switch(this)
        nsw.isChecked = Hub.flag("net_on", false)
        nrow.addView(nsw)
        ni.addView(nrow)
        val netUrl = EditText(this)
        netUrl.setText(Net.url())
        netUrl.hint = "wss://your-server.example.com"
        netUrl.setSingleLine()
        netUrl.textSize = 14f
        netUrl.setTextColor(ink)
        netUrl.setHintTextColor(gray)
        netUrl.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        netUrl.background = outlinePill(surface, line, 12)
        netUrl.setPadding(dp(12), dp(10), dp(12), dp(10))
        ni.addView(netUrl, lp(M, W).apply { topMargin = dp(8) })
        val netSt = label(tr(Net.status), 12f, teal)
        netSt.setPadding(0, dp(6), 0, dp(4))
        ni.addView(netSt)
        Net.onStatus = { runOnUiThread { netSt.text = tr(Net.status) } }
        val nbtn = LinearLayout(this)
        val bSave = btn("Save and connect", btnBg, btnFg) {
            Hub.putStr("net_url", netUrl.text.toString().trim())
            Hub.setFlag("net_on", nsw.isChecked)
            Net.restart()
            toast(if (nsw.isChecked) "Connecting..." else "Internet is off")
        }
        bSave.textSize = 12f
        nbtn.addView(bSave, lp(0, W, 1f).apply { rightMargin = dp(6) })
        val bHow = btn("How to set up the server", btnBg, btnFg) {
            val howEn = "1) Create a free account on replit.com (or render.com).\n2) Create a Node.js project and upload the two files server.js and package.json (they come with this update).\n3) In the console run: npm install, then press Run (on Render the start command is: node server.js).\n4) Copy the public web address, change https:// to wss:// and paste it here.\n5) Turn on Use the internet and tap Save and connect. Do the same on your friend's phone with the same address.\nFree servers can sleep when not used, so the first connection may take up to a minute. Messages stay end-to-end encrypted; the server only passes them along."
            dlg().setTitle(tr("How to set up the server")).setMessage(if (Hub.lang() == "ur") tr("NET_HOWTO") else howEn).setPositiveButton("OK", null).show()
        }
        bHow.textSize = 12f
        nbtn.addView(bHow, lp(0, W, 1f).apply { leftMargin = dp(6) })
        ni.addView(nbtn, lp(M, W))
        gen.addView(ni)
        val nr = LinearLayout(this)
        nr.gravity = Gravity.CENTER_VERTICAL
        nr.setPadding(0, dp(10), 0, dp(2))
        nr.addView(label("Auto-connect to nearby users", 15f, ink), lp(0, W, 1f))
        val ns = Switch(this)
        ns.isChecked = Hub.flag("nearby", true)
        ns.setOnCheckedChangeListener { _, on ->
            if (!on) {
                Hub.setFlag("nearby", false)
            } else if (Hub.hasScanPerm()) {
                Hub.setFlag("nearby", true)
            } else {
                ns.isChecked = false
                ensureScanPermission {
                    Hub.setFlag("nearby", true)
                    showTab()
                }
            }
        }
        nr.addView(ns)
        gen.addView(nr)
        gen.addView(label("Finds phones around you that have BT Chat and connects without pairing. New people appear as requests that you can accept or block.", 12f, gray).apply {
            setPadding(0, dp(2), 0, 0)
        })
        col.addView(gen, lp(M, W).apply { topMargin = dp(14) })

        val lk = LinearLayout(this)
        lk.orientation = LinearLayout.VERTICAL
        lk.background = rounded(surface, 16)
        lk.elevation = dp(2).toFloat()
        lk.setPadding(dp(16), dp(12), dp(16), dp(12))
        lk.addView(label("App lock", 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        val lr = LinearLayout(this)
        lr.gravity = Gravity.CENTER_VERTICAL
        lr.setPadding(0, dp(8), 0, dp(2))
        lr.addView(label("Lock the app with a PIN", 15f, ink), lp(0, W, 1f))
        val ls = Switch(this)
        ls.isChecked = lockEnabled()
        var guard = false
        ls.setOnCheckedChangeListener { _, on ->
            if (!guard) {
                guard = true
                ls.isChecked = !on
                guard = false
                if (on) {
                    showPad(1) {
                        Hub.setFlag("lockOn", true)
                        Hub.unlockedSession = true
                        showTab()
                    }
                } else {
                    showPad(3) {
                        Hub.setFlag("lockOn", false)
                        Hub.clearPin()
                        showTab()
                    }
                }
            }
        }
        lr.addView(ls)
        lk.addView(lr)
        if (lockEnabled()) {
            lk.addView(btn("Change PIN", btnBg, btnFg) {
                showPad(3) {
                    showPad(1) {
                        Hub.unlockedSession = true
                        toast("PIN changed")
                        showTab()
                    }
                }
            }, lp(M, W).apply { topMargin = dp(6) })
            lk.addView(btn(tr("Auto-lock after") + ": " + lockTimeoutLabel(), btnBg, btnFg) { chooseLockTimeout() },
                lp(M, W).apply { topMargin = dp(6) })
            if (Build.VERSION.SDK_INT >= 28) lk.addView(switchRowDef("Use fingerprint or face", "lockBio", false) { })
            lk.addView(switchRowDef("Hide message content in notifications", "lockHide", true) { })
        }
        lk.addView(switchRowDef("Block screenshots and hide in recent apps", "secure", false) { applySecure() })
        col.addView(lk, lp(M, W).apply { topMargin = dp(14) })

        val mc = LinearLayout(this)
        mc.orientation = LinearLayout.VERTICAL
        mc.background = rounded(surface, 16)
        mc.elevation = dp(2).toFloat()
        mc.setPadding(dp(16), dp(12), dp(16), dp(12))
        mc.addView(label("Mesh network", 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        mc.addView(label("Messages can hop through other phones to reach people who are out of range. Everything is end-to-end encrypted, so phones in the middle cannot read it.", 12f, gray).apply {
            setPadding(0, dp(4), 0, dp(4))
        })
        mc.addView(switchRowDef("Help the network by relaying for others", "relay", true) { HubService.refresh() })
        val tw = LinearLayout(this)
        tw.gravity = Gravity.CENTER_VERTICAL
        tw.setPadding(0, dp(8), 0, dp(2))
        tw.addView(label("Tower mode (spare phone, keep it plugged in)", 15f, ink), lp(0, W, 1f))
        val ts = Switch(this)
        ts.isChecked = Hub.flag("tower", false)
        ts.setOnCheckedChangeListener { _, on ->
            if (!on) {
                Hub.setFlag("tower", false)
                HubService.refresh()
            } else if (Hub.hasScanPerm()) {
                Hub.setFlag("tower", true)
                Hub.setFlag("nearby", true)
                HubService.refresh()
            } else {
                ts.isChecked = false
                ensureScanPermission {
                    Hub.setFlag("tower", true)
                    Hub.setFlag("nearby", true)
                    showTab()
                }
            }
        }
        tw.addView(ts)
        mc.addView(tw)
        mc.addView(label(tr("In the network now") + ": " + Hub.directory.size, 13f, gray).apply { setPadding(0, dp(6), 0, 0) })
        mc.addView(btn("People in the network", btnBg, btnFg) { showMeshPeers() }, lp(M, W).apply { topMargin = dp(6) })
        col.addView(mc, lp(M, W).apply { topMargin = dp(14) })

        val snd = LinearLayout(this)
        snd.orientation = LinearLayout.VERTICAL
        snd.background = rounded(surface, 16)
        snd.elevation = dp(2).toFloat()
        snd.setPadding(dp(16), dp(12), dp(16), dp(12))
        snd.addView(label("Notifications and sounds", 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        snd.addView(switchRow("Message sound", "msgSound"))
        snd.addView(switchRow("Message vibration", "msgVibrate"))
        snd.addView(switchRow("Call ringtone", "ringSound"))
        snd.addView(switchRow("Call vibration", "ringVibrate"))
        snd.addView(btn("Choose call ringtone", btnBg, btnFg) { pickRingtone() }, lp(M, W).apply { topMargin = dp(6) })
        col.addView(snd, lp(M, W).apply { topMargin = dp(14) })

        val bgc = LinearLayout(this)
        bgc.orientation = LinearLayout.VERTICAL
        bgc.background = rounded(surface, 16)
        bgc.elevation = dp(2).toFloat()
        bgc.setPadding(dp(16), dp(12), dp(16), dp(12))
        bgc.addView(label("Keep BT Chat running", 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        bgc.addView(label("To get messages and calls when the app is closed, allow these:", 13f, gray).apply {
            setPadding(0, dp(4), 0, dp(8))
        })
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batOk = Build.VERSION.SDK_INT >= 23 && pm.isIgnoringBatteryOptimizations(packageName)
        bgc.addView(btn("1. Notifications", btnBg, btnFg) { openNotifSettings() }, lp(M, W))
        bgc.addView(
            btn(if (batOk) "2. Battery: unrestricted \u2713" else "2. Battery: tap to allow", btnBg, btnFg) {
                openBatterySettings()
            }, lp(M, W).apply { topMargin = dp(6) }
        )
        bgc.addView(btn("3. Auto-start (Huawei, vivo, Oppo, Xiaomi)", btnBg, btnFg) { openAutoStart() }, lp(M, W).apply { topMargin = dp(6) })
        bgc.addView(label("Also lock BT Chat in the Recent apps list so the phone does not close it.", 12f, gray).apply {
            setPadding(0, dp(8), 0, 0)
        })
        col.addView(bgc, lp(M, W).apply { topMargin = dp(14) })

        val bk = LinearLayout(this)
        bk.orientation = LinearLayout.VERTICAL
        bk.background = rounded(surface, 16)
        bk.elevation = dp(2).toFloat()
        bk.setPadding(dp(16), dp(12), dp(16), dp(12))
        bk.addView(label("Backup and sharing", 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        bk.addView(btn("Back up chats", btnBg, btnFg) { exportBackupUi() }, lp(M, W).apply { topMargin = dp(8) })
        bk.addView(btn("Restore from backup", btnBg, btnFg) { pickZip(15) }, lp(M, W).apply { topMargin = dp(6) })
        bk.addView(btn("Share this app", btnBg, btnFg) { shareApp() }, lp(M, W).apply { topMargin = dp(6) })
        col.addView(bk, lp(M, W).apply { topMargin = dp(14) })

        val about = LinearLayout(this)
        about.orientation = LinearLayout.VERTICAL
        about.gravity = Gravity.CENTER_HORIZONTAL
        about.background = rounded(surface, 16)
        about.elevation = dp(2).toFloat()
        about.setPadding(dp(16), dp(14), dp(16), dp(14))
        about.addView(label("About", 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "" }
        about.addView(label("BT Chat  " + (ver ?: ""), 14f, gray).apply { setPadding(0, dp(6), 0, 0) })
        about.addView(label(tr("Developed by") + ": " + tr("Aoun Abbas"), 14f, ink).apply { setPadding(0, dp(4), 0, 0) })
        col.addView(about, lp(M, W).apply { topMargin = dp(14) })
        sv.addView(col)
        return sv
    }

    // ================= add phone =================

    private fun showAdd() {
        screen = 2
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(pageBg)
        root.addView(simpleHeader("Add a phone") { showHome() }, lp(M, W))
        val hint = label(
            "Choose a phone you have already paired in Bluetooth settings. BT Chat must be open on that phone.",
            13f, gray
        )
        hint.setPadding(dp(16), dp(12), dp(16), dp(8))
        root.addView(hint, lp(M, W))

        val idCard = LinearLayout(this)
        idCard.orientation = LinearLayout.VERTICAL
        idCard.background = rounded(surface, 14)
        idCard.setPadding(dp(14), dp(12), dp(14), dp(12))
        idCard.addView(label(tr("Your ID") + ": " + Hub.myId, 14f, ink).apply { setTypeface(null, Typeface.BOLD) })
        idCard.addView(label("Add a friend by the ID shown on their phone (Me tab). Keep BT Chat open on both phones.", 12f, gray).apply {
            setPadding(0, dp(4), 0, dp(8))
        })
        val idRow = LinearLayout(this)
        idRow.gravity = Gravity.CENTER_VERTICAL
        val idIn = EditText(this)
        idIn.hint = tr("Friend's ID")
        idIn.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        idIn.filters = arrayOf<android.text.InputFilter>(android.text.InputFilter.LengthFilter(8))
        idIn.setTextColor(ink)
        idIn.setHintTextColor(gray)
        idIn.background = rounded(pageBg, 12)
        idIn.setPadding(dp(14), dp(10), dp(14), dp(10))
        idRow.addView(idIn, lp(0, W, 1f))
        idRow.addView(btn("Add", teal, Color.WHITE) { addById(idIn.text.toString()) }, lp(W, W).apply { leftMargin = dp(8) })
        idCard.addView(idRow)
        root.addView(idCard, lp(M, W).apply { setMargins(dp(14), dp(4), dp(14), dp(8)) })
        val qrRow = LinearLayout(this)
        qrRow.addView(btn("My QR code", btnBg, btnFg) { showMyQr() }, lp(0, W, 1f).apply { rightMargin = dp(6) })
        qrRow.addView(btn("Scan QR code", teal, Color.WHITE) { startQrScan() }, lp(0, W, 1f).apply { leftMargin = dp(6) })
        root.addView(qrRow, lp(M, W).apply { setMargins(dp(14), 0, dp(14), dp(8)) })
        val status = label("", 14f, teal)
        status.setPadding(dp(16), 0, dp(16), dp(8))

        val devs = Hub.bondedDevices()
        val lv = ListView(this)
        lv.divider = null
        lv.dividerHeight = 0
        lv.adapter = object : BaseAdapter() {
            override fun getCount() = devs.size
            override fun getItem(i: Int): Any = devs[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val d = devs[i]
                val nm = d.name ?: d.address
                val r = LinearLayout(this@MainActivity)
                r.gravity = Gravity.CENTER_VERTICAL
                r.background = rippleRow(surface)
                r.setPadding(dp(14), dp(12), dp(14), dp(12))
                r.addView(avatar(nm, d.address, 44, false))
                val col = LinearLayout(this@MainActivity)
                col.orientation = LinearLayout.VERTICAL
                col.setPadding(dp(12), 0, 0, 0)
                col.addView(label(nm, 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
                col.addView(label(d.address, 12f, gray))
                r.addView(col)
                return r
            }
        }
        lv.setOnItemClickListener { _, _, pos, _ ->
            val d = devs[pos]
            status.text = tr("Connecting to") + " " + (d.name ?: d.address) + "..."
            Thread {
                val ok = Hub.dial(d, true)
                runOnUiThread {
                    if (ok) {
                        toast("Connected")
                        showHome()
                    } else {
                        status.text = tr("Could not connect. Open BT Chat on that phone and try again.")
                    }
                }
            }.start()
        }
        root.addView(lv, lp(M, 0, 1f))
        if (devs.isEmpty()) {
            root.addView(label("No paired phones found. Pair one first.", 14f, red).apply {
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }, lp(M, W))
        }
        root.addView(status, lp(M, W))
        root.addView(btn("Scan for nearby users", teal, Color.WHITE) { scanNearby(status) },
            lp(M, W).apply { setMargins(dp(14), dp(4), dp(14), 0) })
        root.addView(btn("People in the network", btnBg, btnFg) { showMeshPeers() },
            lp(M, W).apply { setMargins(dp(14), dp(6), dp(14), 0) })
        root.addView(btn("Pair a new phone (Bluetooth settings)", btnBg, btnFg) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }, lp(M, W).apply { setMargins(dp(14), dp(4), dp(14), dp(14)) })
        setScreen(root)
    }

    // ================= chat =================

    private var replyTo: Msg? = null
    private var replyBar: LinearLayout? = null
    private var replyPreview: TextView? = null
    private var searchBar: LinearLayout? = null
    private var chatFilter = ""
    private var typingUntil = 0L
    private val typingReset = Runnable { updateChatStatus() }

    private fun showChat(peer: String) {
        screen = 1
        chatPeer = peer
        replyTo = null
        chatFilter = ""
        typingUntil = 0L
        val c = Hub.db.contact(peer)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(pageBg)
        if (peer == Hub.AI_ID) {
            root.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                if (dark) intArrayOf(Color.parseColor("#0F172A"), Color.parseColor("#0F2236")) else intArrayOf(Color.parseColor("#EAF3FB"), Color.parseColor("#F7FBFF")))
        }

        val header = LinearLayout(this)
        header.background = brandBar()
        header.elevation = dp(4).toFloat()
        if (peer == Hub.AI_ID) {
            header.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.parseColor("#1B3A63"), Color.parseColor("#3A86C8")))
        }
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(8), dp(10), dp(12), dp(10))
        header.addView(label(backArrow(), 24f, Color.WHITE).apply {
            setPadding(dp(8), 0, dp(10), 0)
            setOnClickListener { showHome() }
        })
        header.addView(avatar(c?.name ?: "?", peer, 40, false))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(10), 0, dp(10), 0)
        col.addView(label(c?.name ?: "Unknown", 17f, Color.WHITE).apply { setTypeface(null, Typeface.BOLD) })
        val st = label("", 12f, tealLight)
        chatStatus = st
        col.addView(st)
        header.addView(col, lp(0, W, 1f))
        val vidB = iconBtn(6, tealDark, Color.WHITE) { startCall(peer, true) }
        header.addView(vidB, lp(dp(42), dp(42)).apply { rightMargin = dp(8) })
        val callB = iconBtn(0, green, Color.WHITE) { startCall(peer) }
        header.addView(callB, lp(dp(42), dp(42)).apply { rightMargin = dp(8) })
        val menuB = label("\u22EE", 24f, Color.WHITE)
        menuB.gravity = Gravity.CENTER
        menuB.setOnClickListener {
            val cc = Hub.db.contact(peer)
            if (cc != null) contactMenu(cc, true)
        }
        header.addView(menuB, lp(dp(36), dp(42)))
        root.addView(header, lp(M, W))

        // search bar (hidden until chosen from the menu)
        val sb = LinearLayout(this)
        sb.setBackgroundColor(surface)
        sb.gravity = Gravity.CENTER_VERTICAL
        sb.setPadding(dp(10), dp(6), dp(10), dp(6))
        sb.visibility = View.GONE
        val se = EditText(this)
        se.hint = tr("Search in chat")
        se.isSingleLine = true
        se.setTextColor(ink)
        se.setHintTextColor(gray)
        se.background = rounded(pageBg, 18)
        se.setPadding(dp(14), dp(8), dp(14), dp(8))
        se.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                chatFilter = s.toString()
                reloadChat()
            }

            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        })
        sb.addView(se, lp(0, W, 1f))
        val sx = label("\u2716", 18f, gray)
        sx.setPadding(dp(12), 0, dp(4), 0)
        sx.setOnClickListener { toggleSearch() }
        sb.addView(sx)
        searchBar = sb
        root.addView(sb, lp(M, W))

        val qb = LinearLayout(this)
        qb.setBackgroundColor(Color.parseColor("#FEF3C7"))
        qb.gravity = Gravity.CENTER_VERTICAL
        qb.setPadding(dp(12), dp(8), dp(12), dp(8))
        qb.visibility = View.GONE
        qb.addView(label("This person found you nearby. Do you want to chat with them?", 13f, Color.parseColor("#92400E")), lp(0, W, 1f))
        qb.addView(btn("Accept", teal, Color.WHITE) {
            Hub.setReq(peer, false)
            reloadChat()
        }, lp(W, W).apply { leftMargin = dp(8) })
        qb.addView(btn("Block", red, Color.WHITE) {
            Hub.setContactFlag(peer, "blocked", true)
            Hub.setReq(peer, false)
            reloadChat()
        }, lp(W, W).apply { leftMargin = dp(8) })
        reqBar = qb
        root.addView(qb, lp(M, W))

        chatAdapter = object : BaseAdapter() {
            override fun getCount() = chatMsgs.size
            override fun getItem(i: Int): Any = chatMsgs[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val m = chatMsgs[i]
                val r = bubbleRow(m, if (i > 0) chatMsgs[i - 1] else null)
                if (i == chatMsgs.size - 1 && m.id != lastPopped) {
                    lastPopped = m.id
                    r.alpha = 0f
                    r.translationX = dp(if (m.mine) 40 else -40).toFloat()
                    r.translationY = dp(10).toFloat()
                    r.animate().alpha(1f).translationX(0f).translationY(0f).setDuration(260)
                        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
                }
                return r
            }
        }
        val lv = ListView(this)
        lv.divider = null
        lv.dividerHeight = 0
        lv.transcriptMode = android.widget.AbsListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
        lv.adapter = chatAdapter
        lv.setOnItemClickListener { _, _, pos, _ -> openMsg(chatMsgs[pos]) }
        lv.setOnItemLongClickListener { _, _, pos, _ ->
            msgMenu(chatMsgs[pos])
            true
        }
        root.addView(lv, lp(M, 0, 1f))

        val off = label("Offline. Messages will be sent when this contact is back in range.", 12f, Color.parseColor("#92400E"))
        off.setBackgroundColor(Color.parseColor("#FEF3C7"))
        off.gravity = Gravity.CENTER
        off.setPadding(dp(10), dp(6), dp(10), dp(6))
        offlineBar = off
        root.addView(off, lp(M, W))

        // reply preview bar
        val rbar = LinearLayout(this)
        rbar.setBackgroundColor(surface)
        rbar.gravity = Gravity.CENTER_VERTICAL
        rbar.setPadding(dp(12), dp(6), dp(8), dp(6))
        rbar.visibility = View.GONE
        val rp = label("", 13f, ink)
        rp.maxLines = 2
        rp.ellipsize = TextUtils.TruncateAt.END
        rp.background = rounded(pageBg, 8)
        rp.setPadding(dp(10), dp(6), dp(10), dp(6))
        replyPreview = rp
        rbar.addView(rp, lp(0, W, 1f))
        val rx = label("\u2716", 18f, gray)
        rx.setPadding(dp(12), dp(4), dp(8), dp(4))
        rx.setOnClickListener { setReply(null) }
        rbar.addView(rx)
        replyBar = rbar
        root.addView(rbar, lp(M, W))

        if (peer == Hub.AI_ID) {
            val hs = android.widget.HorizontalScrollView(this)
            hs.isHorizontalScrollBarEnabled = false
            hs.setBackgroundColor(Color.TRANSPARENT)
            val chips = LinearLayout(this)
            chips.setPadding(dp(8), dp(6), dp(8), dp(4))
            val libChip = label("\uD83D\uDCDA " + tr("Libraries"), 13f, Color.WHITE)
            libChip.background = pillGrad("#3B8FD0", "#2E6DA4")
            libChip.setPadding(dp(14), dp(7), dp(14), dp(7))
            libChip.setOnClickListener { showLibraries() }
            chips.addView(libChip, lp(W, W).apply { rightMargin = dp(8) })
            autoSpeak = Hub.flag("auto_speak", false)
            val speakChip = label("", 13f, Color.WHITE)
            val setSpeakLabel = { speakChip.text = "\uD83D\uDD0A " + tr("Read aloud") + ": " + tr(if (autoSpeak) "On" else "Off") }
            setSpeakLabel()
            speakChip.background = pillGrad("#2563EB", "#0EA5E9")
            speakChip.setPadding(dp(14), dp(7), dp(14), dp(7))
            speakChip.setOnClickListener {
                autoSpeak = !autoSpeak
                Hub.setFlag("auto_speak", autoSpeak)
                setSpeakLabel()
                if (autoSpeak) initTts() else tts?.stop()
            }
            chips.addView(speakChip, lp(W, W).apply { rightMargin = dp(8) })
            val netChip = label("", 13f, Color.WHITE)
            val setNetLabel = { netChip.text = "\uD83C\uDF10 " + tr("Online AI") + ": " + tr(if (Hub.flag("online_ai", true)) "On" else "Off") }
            setNetLabel()
            netChip.background = pillGrad("#3B8FD0", "#0EA5E9")
            netChip.setPadding(dp(14), dp(7), dp(14), dp(7))
            netChip.setOnClickListener {
                Hub.setFlag("online_ai", !Hub.flag("online_ai", true))
                setNetLabel()
            }
            chips.addView(netChip, lp(W, W).apply { rightMargin = dp(8) })
            for (s in arrayOf("Help", "Internet status", "Why is the sky blue", "Explain how Wi-Fi works", "What time is it", "Capital of Pakistan", "pakistan ki capital kya hai", "Who is Albert Einstein", "Tell me a joke", "15% of 200", "translate to urdu: Good morning")) {
                val chip = label(s, 13f, if (dark) Color.parseColor("#BFE1FA") else Color.parseColor("#1B3A63"))
                chip.background = outlinePill(surface, if (dark) Color.parseColor("#1B3A63") else Color.parseColor("#CFE3F5"))
                chip.elevation = dp(1).toFloat()
                chip.setPadding(dp(14), dp(7), dp(14), dp(7))
                chip.setOnClickListener { Hub.sendText(peer, s) }
                chips.addView(chip, lp(W, W).apply { rightMargin = dp(8) })
            }
            hs.addView(chips)
            root.addView(hs, lp(M, W))
        }

        val bar = LinearLayout(this)
        bar.setBackgroundColor(surface)
        bar.elevation = dp(10).toFloat()
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(10), dp(8), dp(10), dp(8))
        val attach = iconBtn(4, pageBg, ink) { showAttachMenu() }
        if (peer != Hub.AI_ID) bar.addView(attach, lp(dp(46), dp(46)).apply { rightMargin = dp(8) })
        val input = EditText(this)
        input.hint = tr("Type a message")
        input.setTextColor(ink)
        input.setHintTextColor(gray)
        input.isSingleLine = true
        input.imeOptions = EditorInfo.IME_ACTION_SEND
        input.background = outlinePill(if (dark) Color.parseColor("#0F172A") else Color.parseColor("#F8FAFC"), line, 22)
        input.setPadding(dp(16), dp(10), dp(16), dp(10))
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMsg()
                true
            } else {
                false
            }
        }
        chatInput = input
        bar.addView(input, lp(0, W, 1f))
        val actionGlyph = GlyphView(this, 2)
        val action = FrameLayout(this)
        action.background = brandCircle()
        action.elevation = dp(3).toFloat()
        action.addView(actionGlyph, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        action.setOnClickListener {
            if (input.text.toString().trim().isEmpty()) {
                if (peer == Hub.AI_ID) startDictation() else startRecording()
            } else sendMsg()
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val txt = s.toString().trim()
                val nk = if (txt.isEmpty()) 2 else 5
                if (actionGlyph.kind != nk) {
                    actionGlyph.kind = nk
                    actionGlyph.invalidate()
                    action.animate().scaleX(1.18f).scaleY(1.18f).setDuration(80).withEndAction {
                        action.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                    }.start()
                }
                if (txt.isNotEmpty()) Hub.sendTyping(chatPeer)
            }

            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        })
        bar.addView(action, lp(dp(46), dp(46)).apply { leftMargin = dp(8) })
        barView = bar
        root.addView(bar, lp(M, W))

        val rb = LinearLayout(this)
        rb.setBackgroundColor(surface)
        rb.gravity = Gravity.CENTER_VERTICAL
        rb.setPadding(dp(14), dp(8), dp(10), dp(8))
        rb.visibility = View.GONE
        rb.addView(label("\u25CF", 18f, red))
        val rt = label("0:00", 18f, ink)
        rt.setPadding(dp(10), 0, 0, 0)
        recTimer = rt
        rb.addView(rt, lp(0, W, 1f))
        val rc = label("\u2716", 20f, gray)
        rc.gravity = Gravity.CENTER
        rc.background = circle(pageBg)
        rc.setOnClickListener { finishRecording(false) }
        rb.addView(rc, lp(dp(46), dp(46)))
        val rs = label("\u27A4", 22f, Color.WHITE)
        rs.gravity = Gravity.CENTER
        rs.background = circle(teal)
        rs.setOnClickListener { finishRecording(true) }
        rb.addView(rs, lp(dp(46), dp(46)).apply { leftMargin = dp(8) })
        recBar = rb
        root.addView(rb, lp(M, W))

        setScreen(root)
        reloadChat()
        Hub.markRead(peer)
        Notif.cancelMessage(peer)
    }

    private fun toggleSearch() {
        val sb = searchBar ?: return
        if (sb.visibility == View.VISIBLE) {
            sb.visibility = View.GONE
            (sb.getChildAt(0) as? EditText)?.setText("")
            chatFilter = ""
            reloadChat()
        } else {
            sb.visibility = View.VISIBLE
            sb.getChildAt(0).requestFocus()
        }
    }

    private fun setReply(m: Msg?) {
        replyTo = m
        val bar = replyBar ?: return
        if (m == null) {
            bar.visibility = View.GONE
            return
        }
        replyPreview?.text = tr("Replying to") + ": " + Hub.snippet(m)
        bar.visibility = View.VISIBLE
        chatInput?.requestFocus()
    }

    private fun forwardMsg(m: Msg) {
        val cs = ArrayList<Contact>()
        for (c in Hub.db.contacts()) {
            if (c.peerId != m.peerId && !c.blocked) cs.add(c)
        }
        if (cs.isEmpty()) {
            toast("No other contacts to forward to.")
            return
        }
        val names = cs.map { it.name }.toTypedArray()
        dlg().setTitle(tr("Forward to")).setItems(names) { _, which ->
            Hub.forward(m, cs[which].peerId)
            toast("Sent")
        }.show()
    }

    private fun updateChatStatus() {
        if (screen != 1) return
        val c = Hub.db.contact(chatPeer)
        val on = Hub.isOnline(chatPeer)
        val mesh = !on && Hub.meshReachable(chatPeer)
        val seen = c?.lastSeen ?: 0L
        chatStatus?.text = when {
            c != null && c.blocked -> tr("blocked")
            on && System.currentTimeMillis() < typingUntil -> tr("typing...")
            chatPeer == Hub.AI_ID && Hub.aiThinking && Hub.aiStage == "net" -> "\uD83C\uDF10 " + tr("Searching the internet...")
            chatPeer == Hub.AI_ID && Hub.aiThinking -> tr("Thinking...")
            chatPeer == Hub.AI_ID && Learner.running -> "\uD83D\uDCDA " + tr("Learning from the internet...")
            chatPeer == Hub.AI_ID -> tr("Offline assistant")
            on -> tr("online")
            mesh -> tr("online via network") + " \u2022 " + Hub.meshHops(chatPeer) + " " + tr("hops")
            c != null && c.address.isEmpty() -> tr("Searching for this phone...")
            seen > 0 -> tr("last seen") + " " + fmtDay(seen)
            else -> tr("offline")
        }
        offlineBar?.visibility = if (on || mesh) View.GONE else View.VISIBLE
    }

    private fun reloadChat() {
        if (screen != 1) return
        chatMsgs.clear()
        val all = Hub.db.msgs(chatPeer)
        val f = chatFilter.trim().lowercase()
        if (f.isEmpty()) {
            chatMsgs.addAll(all)
        } else {
            for (x in all) {
                if (x.text.lowercase().contains(f) || x.fileName.lowercase().contains(f)) chatMsgs.add(x)
            }
        }
        if (chatPeer == Hub.AI_ID && Hub.aiThinking && f.isEmpty()) {
            val th = Msg(THINK_ID, false, "")
            th.peerId = Hub.AI_ID
            chatMsgs.add(th)
        }
        chatAdapter?.notifyDataSetChanged()
        updateChatStatus()
        reqBar?.visibility = if (Hub.db.contact(chatPeer)?.req == true) View.VISIBLE else View.GONE
        if (resumed) Hub.markRead(chatPeer)
    }

    private fun sendMsg() {
        val inp = chatInput ?: return
        val t = inp.text.toString().trim()
        if (t.isEmpty()) return
        Hub.sendText(chatPeer, t, replyTo)
        setReply(null)
        inp.text.clear()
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

    private fun thumbFor(m: Msg): Bitmap? {
        val p = m.path ?: return null
        if (m.fileKind != 1 || m.progress < 100) return null
        val key = m.id * 2 + (if (m.mine) 1 else 0)
        val t = thumbs[key]
        if (t != null) return t
        if (thumbReq.add(key)) {
            Thread {
                val b = thumbFrom { FileInputStream(p) }
                if (b != null) {
                    runOnUiThread {
                        thumbs[key] = b
                        chatAdapter?.notifyDataSetChanged()
                    }
                }
            }.start()
        }
        return null
    }

    private val THINK_ID = -777L
    private var aiAnimating = false

    private fun thinkingRow(): View {
        val row = LinearLayout(this)
        row.setPadding(dp(10), dp(5), dp(10), dp(1))
        row.gravity = Gravity.START
        val bubble = LinearLayout(this)
        bubble.gravity = Gravity.CENTER_VERTICAL
        bubble.background = bubbleShape(false, surface, false)
        bubble.setPadding(dp(14), dp(10), dp(14), dp(10))
        bubble.addView(label(if (Hub.aiStage == "net") "\uD83C\uDF10 " + tr("Searching the internet") else tr("Thinking"), 14f, gray))
        val dots = ArrayList<TextView>()
        for (i in 0 until 3) {
            val d = label("\u25CF", 11f, teal)
            d.alpha = 0.25f
            d.setPadding(dp(if (i == 0) 6 else 2), 0, 0, 0)
            bubble.addView(d)
            dots.add(d)
        }
        val anims = ArrayList<android.animation.ObjectAnimator>()
        for (i in 0 until 3) {
            val a = android.animation.ObjectAnimator.ofFloat(dots[i], "alpha", 0.25f, 1f, 0.25f)
            a.duration = 900
            a.repeatCount = android.animation.ValueAnimator.INFINITE
            a.startDelay = (i * 200).toLong()
            anims.add(a)
        }
        bubble.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                for (a in anims) a.start()
            }

            override fun onViewDetachedFromWindow(v: View) {
                for (a in anims) a.cancel()
            }
        })
        row.addView(bubble)
        return row
    }

    private fun easeOut(t: Float): Float {
        val u = 1f - t
        return 1f - u * u * u
    }

    private fun easeInOut(t: Float): Float {
        return if (t < 0.5f) 4f * t * t * t else {
            val u = -2f * t + 2f
            1f - u * u * u / 2f
        }
    }

    private fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    /** A spinning globe pulls in knowledge from all around the world, then FSA AI opens. Tap to skip. */
    private fun openAiAnimated(from: View?) {
        if (aiAnimating) return
        aiAnimating = true
        val iv = AiIntroView(this)
        iv.title = "FSA AI"
        iv.subtitle = tr("Gathering knowledge from around the world...")
        iv.isClickable = true
        frame.addView(iv, FrameLayout.LayoutParams(M, M))
        var opened = false
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f)
        anim.duration = 2800
        anim.interpolator = android.view.animation.LinearInterpolator()
        anim.addUpdateListener { va ->
            val t = va.animatedFraction
            iv.progress = t
            iv.alpha = if (t > 0.93f) 1f - (t - 0.93f) / 0.07f else 1f
            iv.invalidate()
            if (t > 0.88f && !opened) {
                opened = true
                showChat(Hub.AI_ID)
            }
        }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                frame.removeView(iv)
                aiAnimating = false
            }
        })
        iv.setOnClickListener {
            if (anim.animatedFraction < 0.8f) anim.currentPlayTime = (anim.duration * 0.8f).toLong()
        }
        anim.start()
    }

    private fun bubbleRow(m: Msg, prev: Msg?): View {
        if (m.id == THINK_ID) return thinkingRow()
        val newDay = prev == null || dayNum(prev.ts) != dayNum(m.ts)
        val grouped = prev != null && !newDay && prev.mine == m.mine
        val core = bubbleRowCore(m, grouped)
        if (!newDay) return core
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val chip = label(dayLabel(m.ts), 12f, gray)
        chip.gravity = Gravity.CENTER
        chip.background = rounded(surface, 12)
        chip.setPadding(dp(12), dp(4), dp(12), dp(4))
        box.addView(chip, lp(W, W).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
            bottomMargin = dp(6)
        })
        box.addView(core, lp(M, W))
        return box
    }

    private fun bubbleRowCore(m: Msg, grouped: Boolean): View {
        val row = LinearLayout(this)
        row.setPadding(dp(10), if (grouped) dp(1) else dp(5), dp(10), dp(1))
        row.gravity = if (m.mine) Gravity.END else Gravity.START
        val fg = if (m.mine) Color.WHITE else ink
        val bubble = LinearLayout(this)
        bubble.orientation = LinearLayout.VERTICAL
        bubble.background = bubbleShape(m.mine, if (m.mine) teal else surface, grouped)
        bubble.setPadding(dp(12), dp(8), dp(12), dp(6))
        if (m.replyId != 0L && m.replyText.isNotEmpty()) {
            val q = label(m.replyText, 12f, if (m.mine) tealLight else gray)
            q.maxLines = 2
            q.ellipsize = TextUtils.TruncateAt.END
            q.setPadding(dp(8), dp(4), dp(8), dp(4))
            q.background = rounded(if (m.mine) tealDark else pageBg, 8)
            bubble.addView(q, lp(W, W).apply { bottomMargin = dp(4) })
        }
        if (isVoice(m)) {
            val playing = playingId == m.id
            val vl = LinearLayout(this)
            vl.gravity = Gravity.CENTER_VERTICAL
            vl.addView(label(if (playing) "\u23F8" else "\u25B6", 22f, fg))
            val vt = label(
                if (m.progress < 100) tr("Voice message") + "  " + m.progress + "%"
                else tr("Voice message") + "  " + fmtDur(voiceSecs(m.fileName)), 15f, fg
            )
            vt.setPadding(dp(10), 0, dp(6), 0)
            vl.addView(vt)
            bubble.addView(vl)
            if (m.progress < 100) {
                val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                pb.max = 100
                pb.progress = m.progress
                bubble.addView(pb, lp(dp(180), W))
            }
        } else if (m.isFile) {
            val th = thumbFor(m)
            if (th != null) {
                val iv = ImageView(this)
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
            val nm = label(icon + m.fileName, 15f, fg)
            nm.maxWidth = dp(220)
            bubble.addView(nm)
            val sub = if (m.progress < 100) m.progress.toString() + "%  " + fmtSize(m.fileSize)
            else fmtSize(m.fileSize) + "  \u2022  " + tr("tap to open")
            bubble.addView(label(sub, 12f, if (m.mine) tealLight else gray))
            if (m.progress < 100) {
                val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                pb.max = 100
                pb.progress = m.progress
                bubble.addView(pb, lp(dp(200), W))
            }
        } else {
            val tv = label(m.text, 16f, fg)
            tv.maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
            bubble.addView(tv)
        }
        val tm = fmtTime(m.ts)
        val foot: TextView
        if (m.mine) {
            val tick = when (m.status) {
                0 -> "\uD83D\uDD52"
                1 -> "\u2713"
                else -> "\u2713\u2713"
            }
            foot = label("$tm  $tick", 11f, if (m.status >= 3) Color.parseColor("#7DD3FC") else tealLight)
            foot.gravity = Gravity.END
        } else {
            foot = label(tm, 11f, gray)
            foot.gravity = Gravity.START
        }
        bubble.addView(foot, lp(M, W))
        val rx = Hub.db.reactOf(m.id, m.peerId)
        if (rx.isNotEmpty()) {
            val chip = label(rx, 14f, fg)
            chip.background = rounded(if (m.mine) tealDark else pageBg, 12)
            chip.setPadding(dp(8), dp(1), dp(8), dp(1))
            bubble.addView(chip, lp(W, W).apply {
                topMargin = dp(3)
                gravity = if (m.mine) Gravity.END else Gravity.START
            })
        }
        row.addView(bubble)
        return row
    }

    private fun teachDialog() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(8), dp(20), 0)
        val q = EditText(this)
        q.hint = tr("Question")
        q.setTextColor(ink)
        q.setHintTextColor(gray)
        val a = EditText(this)
        a.hint = tr("Answer")
        a.setTextColor(ink)
        a.setHintTextColor(gray)
        a.minLines = 2
        box.addView(q)
        box.addView(a)
        dlg().setTitle(tr("Teach one answer")).setView(box)
            .setPositiveButton(tr("Save")) { _, _ ->
                val qq = q.text.toString().trim()
                val aa = a.text.toString().trim()
                if (qq.isNotEmpty() && aa.isNotEmpty()) {
                    Hub.db.kbAdd(qq, aa)
                    toast("Saved")
                }
            }
            .setNegativeButton(tr("Cancel"), null)
            .show()
    }

    private fun showAttachMenu() {
        if (chatPeer == Hub.AI_ID) {
            val keys = arrayOf(tr("Teach from a file"), tr("Teach one answer"))
            dlg().setTitle(tr("Teach FSA AI")).setItems(keys) { _, which ->
                if (which == 0) pickZip(17) else teachDialog()
            }.show()
            return
        }
        val items = arrayOf(tr("Take photo"), tr("Record video"), tr("Photo from gallery"), tr("Video from gallery"), tr("File"), tr("This app (APK)"))
        dlg()
            .setTitle(tr("Send"))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> capture(false)
                    1 -> capture(true)
                    2 -> pick("image/*")
                    3 -> pick("video/*")
                    4 -> pick("*/*")
                    else -> sendAppToContact()
                }
            }
            .show()
    }

    private fun msgUri(m: Msg): Uri? {
        val p = m.path ?: return null
        return Uri.parse("content://com.aoun.btchat.files/" + Uri.encode(File(p).name))
    }

    private fun openMsg(m: Msg) {
        if (isVoice(m)) {
            if (m.progress >= 100) togglePlay(m)
            return
        }
        if (!m.isFile || m.progress < 100) return
        val u = msgUri(m) ?: return
        val i = Intent(Intent.ACTION_VIEW)
        i.setDataAndType(u, mimeOf(m.fileName))
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (e: Exception) {
            toast("No app found to open this file")
        }
    }

    private fun shareMsg(m: Msg) {
        val i = Intent(Intent.ACTION_SEND)
        if (m.isFile) {
            if (m.progress < 100) return
            val u = msgUri(m) ?: return
            i.type = mimeOf(m.fileName)
            i.putExtra(Intent.EXTRA_STREAM, u)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_TEXT, m.text)
        }
        try {
            startActivity(Intent.createChooser(i, tr("Share / Email")))
        } catch (e: Exception) {
            toast("Nothing to share with")
        }
    }

    // ================= FSA AI libraries panel (slides in from the right) =================

    private var libsView: View? = null
    private var libsBody: LinearLayout? = null

    private fun showLibraries() {
        if (libsView != null) return
        val root = FrameLayout(this)
        root.isClickable = true
        val scrim = View(this)
        scrim.setBackgroundColor(Color.parseColor("#88000000"))
        scrim.setOnClickListener { closeLibs() }
        root.addView(scrim, FrameLayout.LayoutParams(M, M))
        val sheet = LinearLayout(this)
        sheet.orientation = LinearLayout.VERTICAL
        sheet.setBackgroundColor(surface)
        sheet.isClickable = true
        val head = LinearLayout(this)
        head.gravity = Gravity.CENTER_VERTICAL
        head.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.parseColor("#3B8FD0"), Color.parseColor("#2563EB")))
        head.setPadding(dp(16), dp(36), dp(12), dp(14))
        head.addView(label("\uD83D\uDCDA " + tr("FSA AI Libraries"), 17f, Color.WHITE).apply { setTypeface(null, Typeface.BOLD) }, lp(0, W, 1f))
        val x = IconBtn(this, 1)
        x.setOnClickListener { closeLibs() }
        head.addView(x, lp(dp(36), dp(36)))
        sheet.addView(head, lp(M, W))
        sheet.addView(label(tr("Install a language once (about 30 MB). After that FSA AI translates without internet. If the network is weak, FSA AI keeps the pack in a waiting list and installs it by itself when the network is back."), 12f, gray).apply {
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }, lp(M, W))
        val sc = android.widget.ScrollView(this)
        val body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        sc.addView(body, ViewGroup.LayoutParams(M, W))
        sheet.addView(sc, lp(M, 0, 1f))
        libsBody = body
        val w = minOf(dp(320), (resources.displayMetrics.widthPixels * 0.88f).toInt())
        root.addView(sheet, FrameLayout.LayoutParams(w, M, Gravity.END))
        frame.addView(root, FrameLayout.LayoutParams(M, M))
        libsView = root
        sheet.translationX = w.toFloat()
        sheet.animate().translationX(0f).setDuration(220).start()
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(220).start()
        Xlate.onChange = { runOnUiThread { renderLibs() } }
        renderLibs()
        Xlate.retryQueue()
    }

    private fun closeLibs() {
        val v = libsView ?: return
        libsView = null
        libsBody = null
        Xlate.onChange = null
        v.animate().alpha(0f).setDuration(150).withEndAction { frame.removeView(v) }.start()
    }

    private fun renderLibs() {
        if (libsBody == null) return
        Xlate.downloaded { have ->
            val b = libsBody ?: return@downloaded
            b.removeAllViews()
            val ur = Hub.lang() == "ur"
            val kc = LinearLayout(this)
            kc.orientation = LinearLayout.VERTICAL
            kc.setPadding(dp(16), dp(10), dp(16), dp(10))
            kc.addView(label("\uD83E\uDDE0 " + tr("Knowledge"), 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
            kc.addView(label(tr("Learned topics") + ": " + Learner.learned() + " / " + Learner.TOPICS.size + "   \u2022   " + tr("Saved answers") + ": " + Hub.db.kbCount(), 12f, gray).apply { setPadding(0, dp(2), 0, dp(4)) })
            kc.addView(label(tr("When the internet is on, FSA AI collects summaries from Wikipedia and keeps them for offline use."), 12f, gray))
            val krow = LinearLayout(this)
            val bLearn = btn("Learn now", btnBg, btnFg) {
                Learner.run(15)
                toast("Learning started. Keep the internet on.")
            }
            bLearn.textSize = 12f
            krow.addView(bLearn, lp(0, W, 1f).apply { rightMargin = dp(6) })
            val bAuto = btn(if (Learner.enabled()) "Auto-learn: On" else "Auto-learn: Off", btnBg, btnFg) {
                Hub.setFlag("autolearn", !Learner.enabled())
                renderLibs()
            }
            bAuto.textSize = 12f
            krow.addView(bAuto, lp(0, W, 1f).apply { leftMargin = dp(6) })
            kc.addView(krow, lp(M, W).apply { topMargin = dp(6) })
            b.addView(kc, lp(M, W))
            val dk = View(this)
            dk.setBackgroundColor(line)
            b.addView(dk, lp(M, 1))
            for (l in Xlate.langs) {
                if (l.code == "en") continue
                val installed = have.contains(l.code)
                val busy = Xlate.installing.contains(l.code)
                val waiting = Xlate.queued(l.code) && !installed && !busy
                val row = LinearLayout(this)
                row.gravity = Gravity.CENTER_VERTICAL
                row.setPadding(dp(16), dp(8), dp(12), dp(8))
                val col = LinearLayout(this)
                col.orientation = LinearLayout.VERTICAL
                col.addView(label(if (ur) l.ur else l.en, 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
                val st = if (installed) "\u2713 Installed" else if (busy) "Installing..." else if (waiting) "Waiting for network" else "About 30 MB"
                col.addView(label(tr(st), 12f, if (installed) teal else gray))
                row.addView(col, lp(0, W, 1f))
                val bt = btn(if (installed) "Remove" else if (busy) "Installing..." else "Install", btnBg, btnFg) {
                    if (installed) {
                        Xlate.delete(l.code) { renderLibs() }
                    } else {
                        Xlate.install(l.code) { ok ->
                            val u = Hub.lang() == "ur"
                            Hub.aiSay(if (ok) Xlate.doneMsg(l.code, u) else Xlate.queuedMsg(l.code, u))
                            renderLibs()
                        }
                        renderLibs()
                    }
                }
                bt.isEnabled = !busy
                bt.textSize = 13f
                row.addView(bt, lp(W, W))
                b.addView(row, lp(M, W))
                val d = View(this)
                d.setBackgroundColor(line)
                b.addView(d, lp(M, 1).apply { leftMargin = dp(16) })
            }
        }
    }

    private fun translateMsg(m: Msg) {
        val items = Xlate.langs
        val ur = Hub.lang() == "ur"
        val labels = items.map { if (ur) it.ur else it.en }.toTypedArray()
        dlg().setTitle(tr("Translate to")).setItems(labels) { _, w ->
            toast("Translating...")
            Xlate.translate(m.text, items[w].code) { res, err ->
                if (res != null) {
                    dlg().setTitle(tr("Translation")).setMessage(res)
                        .setPositiveButton(tr("Copy")) { _, _ ->
                            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("translation", res))
                            toast("Copied")
                        }
                        .setNegativeButton(tr("Close"), null)
                        .show()
                } else toast(err ?: "Translation failed.")
            }
        }.show()
    }

    private fun showPacks() {
        Xlate.downloaded { have ->
            val ur = Hub.lang() == "ur"
            val items = Xlate.langs.filter { it.code != "en" }
            val labels = items.map {
                (if (have.contains(it.code)) "\u2713 " else "") + (if (ur) it.ur else it.en) + " - " +
                    tr(if (have.contains(it.code)) "Downloaded - tap to delete" else "Tap to download (about 30 MB)")
            }.toTypedArray()
            dlg().setTitle(tr("Language packs")).setItems(labels) { _, w ->
                val l = items[w]
                if (have.contains(l.code)) {
                    Xlate.delete(l.code) {
                        toast("Language pack deleted")
                        showPacks()
                    }
                } else {
                    toast("Downloading...")
                    Xlate.download(l.code) { ok ->
                        toast(if (ok) "Language pack ready" else "Download failed. Check your internet.")
                        showPacks()
                    }
                }
            }.setNegativeButton(tr("Close"), null).show()
        }
    }

    // ================= Voice: read aloud and speak to type =================

    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private var autoSpeak = false
    private var lastSpokenId = 0L

    private fun initTts() {
        if (tts != null) return
        tts = android.speech.tts.TextToSpeech(this) { st -> ttsReady = st == android.speech.tts.TextToSpeech.SUCCESS }
    }

    private fun speak(text: String, tries: Int = 0) {
        initTts()
        val t = tts
        if (t == null || !ttsReady) {
            if (tries < 8) handler.postDelayed({ speak(text, tries + 1) }, 400) else toast("Voice engine is not ready.")
            return
        }
        val urdu = text.any { it in '\u0600'..'\u06FF' }
        val loc = if (urdu) java.util.Locale("ur", "PK") else java.util.Locale.US
        val r = t.setLanguage(loc)
        if (r == android.speech.tts.TextToSpeech.LANG_MISSING_DATA || r == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED) {
            toast("This language voice is not installed on the phone.")
            try {
                startActivity(Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (e: Exception) {
            }
            return
        }
        t.speak(text.take(1500), android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "btchat")
    }

    private fun startDictation() {
        val codes = arrayOf("ur-PK", "en-US", "hi-IN", "ar-SA")
        dlg().setTitle(tr("Speak your message")).setItems(arrayOf("اردو", "English", "हिन्दी", "العربية")) { _, w ->
            val i = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            i.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            i.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, codes[w])
            try {
                startActivityForResult(i, 33)
            } catch (e: Exception) {
                toast("Speech service is missing on this phone. Use the microphone key on your keyboard.")
                chatInput?.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(chatInput, 0)
            }
        }.show()
    }

    private fun reactMenu(m: Msg) {
        val emojis = arrayOf("\uD83D\uDC4D", "\u2764\uFE0F", "\uD83D\uDE02", "\uD83D\uDE2E", "\uD83D\uDE22", "\uD83D\uDE4F")
        val mine = Hub.db.myReact(m.id, m.peerId)
        val items = ArrayList<String>()
        for (e in emojis) items.add(if (e == mine) e + "  \u2713" else e)
        if (mine.isNotEmpty()) items.add(tr("Remove reaction"))
        dlg().setTitle(tr("React")).setItems(items.toTypedArray()) { _, w ->
            if (w < emojis.size) Hub.react(m.peerId, m.id, if (emojis[w] == mine) "" else emojis[w])
            else Hub.react(m.peerId, m.id, "")
        }.show()
    }

    private fun msgMenu(m: Msg) {
        if (m.id == THINK_ID) return
        val keys = ArrayList<String>()
        keys.add("Reply")
        if (m.peerId != Hub.AI_ID) keys.add("React")
        if (!m.isFile && m.text.isNotBlank()) keys.add("Speak")
        if (!m.isFile) keys.add("Copy")
        if (!m.isFile || m.progress >= 100) keys.add("Share / Email")
        if (m.isFile && m.progress >= 100) keys.add("Save to phone")
        if (m.isFile && m.mine && m.progress < 100) keys.add("Cancel sending")
        if (!m.isFile || m.progress >= 100) keys.add("Forward")
        if (!m.isFile && m.text.isNotBlank()) keys.add("Translate")
        keys.add("Delete")
        val labels = keys.map { tr(it) }.toTypedArray()
        dlg()
            .setItems(labels) { _, which ->
                when (keys[which]) {
                    "Copy" -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("message", m.text))
                        toast("Copied")
                    }
                    "Reply" -> setReply(m)
                    "React" -> reactMenu(m)
                    "Speak" -> speak(m.text)
                    "Translate" -> translateMsg(m)
                    "Forward" -> forwardMsg(m)
                    "Share / Email" -> shareMsg(m)
                    "Save to phone" -> saveToPhone(m)
                    "Cancel sending" -> Hub.cancelSend(m)
                    else -> Hub.deleteMessage(m)
                }
            }
            .show()
    }

    // ================= calling =================

    private var pendingVideoPeer: String? = null

    private fun startCall(peer: String, video: Boolean = false) {
        if (peer == Hub.AI_ID) {
            toast("FSA AI is a chat assistant. Type to talk to it.")
            return
        }
        if (!Hub.isOnline(peer)) {
            toast(if (Hub.meshReachable(peer)) "Calls need a direct Bluetooth connection." else "This contact is offline.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Please allow the microphone, then try again.")
            askPermissions()
            return
        }
        if (video && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingVideoPeer = peer
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 4)
            return
        }
        if (!Hub.call(peer, video)) toast("Cannot start a call right now.")
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (Hub.callState == 3 && Hub.callConnectedAt > 0) {
                val q = Hub.callQuality()
                adaptVideo(q)
                val bars = if (q >= 3) "\u2582\u2584\u2586" else if (q == 2) "\u2582\u2584" else "\u2582"
                callTimerTv?.text = fmtDur((System.currentTimeMillis() - Hub.callConnectedAt) / 1000) +
                    "   " + tr("Signal") + " " + bars + (if (q <= 1) "  " + tr("Weak signal") else "")
                handler.postDelayed(this, 1000)
            }
        }
    }

    private fun callAction(kind: Int, caption: String, bg: Int, fg: Int, click: () -> Unit): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        val b = FrameLayout(this)
        b.background = circle(bg)
        val gl = GlyphView(this, kind)
        gl.tint = fg
        b.addView(gl, FrameLayout.LayoutParams(dp(if (Hub.callVideo) 26 else 30), dp(if (Hub.callVideo) 26 else 30), Gravity.CENTER))
        b.setOnClickListener { click() }
        pressable(b)
        col.addView(b, lp(dp(callSize()), dp(callSize())))
        col.addView(label(caption, if (Hub.callVideo) 11f else 13f, Color.WHITE).apply { setPadding(0, dp(8), 0, 0) })
        return col
    }

    private fun stopRing() {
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

    private fun startRingtone() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val r = RingtoneManager.getRingtone(this, uri)
            if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
            r.play()
            ringtone = r
        } catch (_: Exception) {
        }
        try {
            val v = getSystemService(VIBRATOR_SERVICE) as Vibrator
            v.vibrate(longArrayOf(0, 800, 700), 0)
            vib = v
        } catch (_: Exception) {
        }
    }

    private fun startRingback() {
        try {
            val t = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70)
            t.startTone(ToneGenerator.TONE_SUP_RINGTONE)
            tone = t
        } catch (_: Exception) {
        }
    }

    private fun renderCall() {
        if (!this::frame.isInitialized) return
        val st = Hub.callState
        if (st == 0) {
            val old = callView
            if (old != null) {
                frame.removeView(old)
                callView = null
            }
            handler.removeCallbacks(ticker)
            stopCamera()
            camInit = false
            camWanted = false
            gotFrame = false
            allowOverLock(false)
            speakerOn = false
            muted = false
            lastCallState = 0
            return
        }
        if (st == lastCallState && callView != null) return
        lastCallState = st
        speakerOn = Hub.speakerOn
        muted = Hub.isMuted()
        val old = callView
        if (old != null) frame.removeView(old)

        val peer = Hub.callPeer ?: ""
        val name = Hub.db.contact(peer)?.name ?: "Unknown"
        val v = FrameLayout(this)
        v.isClickable = true
        v.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#0B2239"), Color.parseColor("#2F7DB8"))
        )
        gotFrame = false
        remoteIv = null
        localIv = null
        if (Hub.callVideo && st == 3) {
            val riv = ImageView(this)
            riv.scaleType = ImageView.ScaleType.CENTER_CROP
            riv.visibility = View.GONE
            remoteIv = riv
            v.addView(riv, FrameLayout.LayoutParams(M, M))
        }
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL

        val top = LinearLayout(this)
        top.orientation = LinearLayout.VERTICAL
        top.gravity = Gravity.CENTER
        val avWrap = FrameLayout(this)
        avWrap.addView(PulseRings(this, st != 3), FrameLayout.LayoutParams(dp(260), dp(260), Gravity.CENTER))
        avWrap.addView(avatar(name, peer, 120, false), FrameLayout.LayoutParams(dp(120), dp(120), Gravity.CENTER))
        top.addView(avWrap, lp(dp(260), dp(260)))
        top.addView(label(name, 28f, Color.WHITE).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(18), 0, dp(6))
        })
        val stTv = label(
            when (st) {
                1 -> if (Hub.callVideo) "Video calling..." else "Calling..."
                2 -> if (Hub.callVideo) "Incoming video call" else "Incoming call"
                else -> "Connected"
            }, 16f, tealLight
        )
        callTimerTv = stTv
        top.addView(stTv)
        callTop = top
        col.addView(top, lp(M, 0, 1f))

        val controls = LinearLayout(this)
        controls.gravity = Gravity.CENTER
        controls.setPadding(dp(if (Hub.callVideo) 8 else 20), 0, dp(if (Hub.callVideo) 8 else 20), dp(40))
        if (Hub.callVideo && st == 3) controls.setBackgroundColor(Color.parseColor("#66000000"))
        val dim = Color.parseColor("#33FFFFFF")
        if (st == 2) {
            controls.addView(callAction(1, "Decline", red, Color.WHITE) { Hub.hangup() })
            controls.addView(View(this), lp(dp(70), dp(1)))
            controls.addView(callAction(if (Hub.callVideo) 6 else 0, "Accept", green, Color.WHITE) { Hub.acceptCall() })
        } else {
            controls.addView(callAction(2, if (muted) "Muted" else "Mute", if (muted) Color.WHITE else dim, if (muted) ink else Color.WHITE) {
                muted = Hub.toggleMute()
                lastCallState = -1
                renderCall()
            })
            controls.addView(View(this), lp(dp(callGap()), dp(1)))
            controls.addView(callAction(3, if (speakerOn) "Speaker on" else "Speaker", if (speakerOn) Color.WHITE else dim, if (speakerOn) ink else Color.WHITE) {
                speakerOn = !speakerOn
                Hub.setSpeaker(speakerOn)
                lastCallState = -1
                renderCall()
            })
            controls.addView(View(this), lp(dp(callGap()), dp(1)))
            if (Hub.callVideo) {
                controls.addView(callAction(6, if (camOn) "Camera on" else "Camera", if (camOn) Color.WHITE else dim, if (camOn) ink else Color.WHITE) { toggleCamera() })
                controls.addView(View(this), lp(dp(callGap()), dp(1)))
                controls.addView(callAction(7, "Flip", dim, Color.WHITE) { flipCamera() })
                controls.addView(View(this), lp(dp(callGap()), dp(1)))
            }
            controls.addView(callAction(1, "End", red, Color.WHITE) { Hub.hangup() })
        }
        col.addView(controls, lp(M, W))
        v.addView(col, FrameLayout.LayoutParams(M, M))
        if (Hub.callVideo && st == 3) {
            val liv = ImageView(this)
            liv.scaleType = ImageView.ScaleType.CENTER_CROP
            liv.background = rounded(Color.parseColor("#33000000"), 14)
            liv.outlineProvider = ViewOutlineProvider.BACKGROUND
            liv.clipToOutline = true
            liv.visibility = View.GONE
            localIv = liv
            val llp = FrameLayout.LayoutParams(dp(96), dp(128), Gravity.TOP or Gravity.END)
            llp.setMargins(0, dp(48), dp(14), 0)
            v.addView(liv, llp)
        }
        frame.addView(v, FrameLayout.LayoutParams(M, M))
        callView = v
        v.alpha = 0f
        v.animate().alpha(1f).setDuration(250).start()

        allowOverLock(true)
        if (st == 3) {
            handler.removeCallbacks(ticker)
            handler.post(ticker)
            if (Hub.callVideo) {
                if (!camInit) {
                    camInit = true
                    camWanted = true
                }
                if (camWanted) startCamera()
                applyVideoUi()
            }
        }
    }

    private fun renameContact(c: Contact) {
        val et = EditText(this)
        et.setText(c.nick)
        et.hint = tr("Name")
        et.isSingleLine = true
        et.setTextColor(ink)
        et.setHintTextColor(gray)
        dlg().setTitle(tr("Rename")).setView(et)
            .setPositiveButton(tr("Save")) { _, _ ->
                Hub.setNick(c.peerId, et.text.toString().trim())
                if (screen == 1 && chatPeer == c.peerId) showChat(c.peerId)
            }
            .setNegativeButton(tr("Cancel"), null)
            .show()
    }

    // ================= status =================

    private class StatusRow(val peerId: String, val name: String, val ts: Long, val unseen: Boolean, val count: Int)

    private var statusRows = ArrayList<StatusRow>()
    private var statusAdapter: BaseAdapter? = null
    private var statusView: View? = null
    private var viewerList = ArrayList<Status>()
    private var viewerIdx = 0
    private val viewerNext = Runnable { nextStatus() }
    private var viewerAnim: android.animation.ObjectAnimator? = null
    private var viewerHeld = false

    private fun holdTap(v: View, onTap: () -> Unit) {
        val holdRun = Runnable {
            viewerHeld = true
            handler.removeCallbacks(viewerNext)
            viewerAnim?.pause()
        }
        v.setOnTouchListener { _, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    viewerHeld = false
                    handler.postDelayed(holdRun, 300)
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(holdRun)
                    if (viewerHeld) {
                        viewerHeld = false
                        val a = viewerAnim
                        if (a != null) {
                            val rest = (5000L - a.currentPlayTime).coerceAtLeast(300L)
                            a.resume()
                            handler.postDelayed(viewerNext, rest)
                        }
                    } else if (e.action == android.view.MotionEvent.ACTION_UP) {
                        onTap()
                    }
                }
            }
            true
        }
    }

    private fun confirmDeleteStatus(s: Status) {
        handler.removeCallbacks(viewerNext)
        viewerAnim?.pause()
        val resume = {
            val a = viewerAnim
            if (a != null && statusView != null) {
                val rest = (5000L - a.currentPlayTime).coerceAtLeast(300L)
                a.resume()
                handler.postDelayed(viewerNext, rest)
            }
        }
        dlg().setTitle(tr("Delete this status?"))
            .setMessage(tr("It will be removed for you and for everyone."))
            .setPositiveButton(tr("Delete")) { _, _ ->
                Hub.deleteMyStatus(s)
                viewerList.removeAt(viewerIdx)
                if (viewerList.isEmpty()) {
                    closeStatus()
                    toast(tr("Status deleted"))
                } else {
                    if (viewerIdx >= viewerList.size) viewerIdx = viewerList.size - 1
                    showStatusItem()
                    toast(tr("Status deleted"))
                }
            }
            .setNegativeButton(tr("Cancel")) { _, _ -> resume() }
            .setOnCancelListener { resume() }
            .show()
    }

    private fun buildStatus(): View {
        val f = FrameLayout(this)
        val lv = ListView(this)
        lv.divider = null
        lv.dividerHeight = 0
        statusAdapter = object : BaseAdapter() {
            override fun getCount() = statusRows.size
            override fun getItem(i: Int): Any = statusRows[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, p: ViewGroup?): View {
                val r = statusRow(statusRows[i], i == 0)
                staggerIn(r, i)
                return r
            }
        }
        lv.adapter = statusAdapter
        lv.setOnItemClickListener { _, _, pos, _ ->
            val r = statusRows[pos]
            if (pos == 0) {
                if (r.count > 0) openStatusViewer(Hub.myId) else addStatusMenu()
            } else {
                openStatusViewer(r.peerId)
            }
        }
        lv.setOnItemLongClickListener { _, _, pos, _ ->
            if (pos == 0) addStatusMenu()
            true
        }
        f.addView(lv, FrameLayout.LayoutParams(M, M))
        val fab = label("+", 30f, Color.WHITE)
        fab.gravity = Gravity.CENTER
        fab.background = brandCircle()
        fab.elevation = dp(8).toFloat()
        fab.setOnClickListener { addStatusMenu() }
        popIn(fab)
        pressable(fab)
        val flp = FrameLayout.LayoutParams(dp(58), dp(58), Gravity.END or Gravity.BOTTOM)
        flp.setMargins(0, 0, dp(18), dp(18))
        f.addView(fab, flp)
        reloadStatus()
        return f
    }

    private fun reloadStatus() {
        Hub.purgeOldStatuses()
        val mine = ArrayList<Status>()
        val groups = LinkedHashMap<String, ArrayList<Status>>()
        for (s in Hub.db.allStatuses()) {
            if (s.mine) mine.add(s) else groups.getOrPut(s.peerId) { ArrayList() }.add(s)
        }
        val others = ArrayList<StatusRow>()
        for ((peer, list) in groups) {
            val c = Hub.db.contact(peer)
            if (c != null && c.blocked) continue
            others.add(StatusRow(peer, c?.name ?: "Unknown", list[list.size - 1].ts, list.any { !it.seen }, list.size))
        }
        others.sortByDescending { (if (it.unseen) (1L shl 60) else 0L) + it.ts }
        val rows = ArrayList<StatusRow>()
        rows.add(StatusRow(Hub.myId, "My status", if (mine.isEmpty()) 0L else mine[mine.size - 1].ts, false, mine.size))
        rows.addAll(others)
        statusRows = rows
        statusAdapter?.notifyDataSetChanged()
    }

    private fun statusRow(r: StatusRow, mine: Boolean): View {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.background = rippleRow(surface)
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(14), dp(10), dp(14), dp(10))
        val ring = FrameLayout(this)
        val rg = GradientDrawable()
        rg.shape = GradientDrawable.OVAL
        rg.setColor(Color.TRANSPARENT)
        rg.setStroke(dp(3), if (r.unseen || (mine && r.count > 0)) teal else line)
        ring.background = rg
        ring.setPadding(dp(4), dp(4), dp(4), dp(4))
        ring.addView(avatar(if (mine) Hub.myName else r.name, r.peerId, 46, false))
        row.addView(ring)
        val mid = LinearLayout(this)
        mid.orientation = LinearLayout.VERTICAL
        mid.setPadding(dp(12), 0, dp(8), 0)
        mid.addView(label(r.name, 16f, ink).apply { setTypeface(null, Typeface.BOLD) })
        val sub = if (mine && r.count == 0) tr("Tap + to add a status")
        else r.count.toString() + " " + tr("updates") + "  \u2022  " + fmtDay(r.ts)
        mid.addView(label(sub, 13f, gray))
        row.addView(mid, lp(0, W, 1f))
        wrap.addView(row)
        val div = View(this)
        div.setBackgroundColor(line)
        wrap.addView(div, lp(M, 1).apply { leftMargin = dp(80) })
        return wrap
    }

    private fun addStatusMenu() {
        val items = arrayOf(tr("Text status"), tr("Photo status"))
        dlg().setItems(items) { _, which ->
            if (which == 0) postTextStatusDialog() else pickImage(16)
        }.show()
    }

    private fun postTextStatusDialog() {
        val et = EditText(this)
        et.hint = tr("Write your status")
        et.setTextColor(ink)
        et.setHintTextColor(gray)
        et.minLines = 3
        et.maxLines = 6
        et.gravity = Gravity.TOP
        dlg().setTitle(tr("Text status")).setView(et)
            .setPositiveButton(tr("Post")) { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) {
                    Hub.postTextStatus(t)
                    toast("Status posted")
                }
            }
            .setNegativeButton(tr("Cancel"), null)
            .show()
    }

    private fun openStatusViewer(peer: String) {
        Hub.purgeOldStatuses()
        val list = Hub.db.statusesOf(peer)
        if (list.isEmpty()) {
            toast("No status to show")
            return
        }
        viewerList = list
        var start = 0
        for (k in list.indices) {
            if (!list[k].seen) {
                start = k
                break
            }
        }
        viewerIdx = start
        showStatusItem()
    }

    private fun showStatusItem() {
        handler.removeCallbacks(viewerNext)
        viewerAnim?.cancel()
        viewerAnim = null
        val s = viewerList[viewerIdx]
        val old = statusView
        if (old != null) frame.removeView(old)
        val root = FrameLayout(this)
        root.isClickable = true
        root.setBackgroundColor(Color.BLACK)
        if (s.kind == 1) {
            val p = s.path
            val bmp = if (p != null) decodeSampled(p, 1280) else null
            if (bmp != null) {
                val iv = ImageView(this)
                iv.setImageBitmap(bmp)
                iv.scaleType = ImageView.ScaleType.FIT_CENTER
                root.addView(iv, FrameLayout.LayoutParams(M, M))
            } else {
                val t = label("Loading photo...", 16f, Color.WHITE)
                t.gravity = Gravity.CENTER
                root.addView(t, FrameLayout.LayoutParams(M, M))
            }
        } else {
            root.setBackgroundColor(colorFor(s.id.toString()))
            val t = label(s.body, 26f, Color.WHITE)
            t.gravity = Gravity.CENTER
            t.setTypeface(null, Typeface.BOLD)
            t.setPadding(dp(28), dp(80), dp(28), dp(80))
            root.addView(t, FrameLayout.LayoutParams(M, M))
        }

        // tap left third = previous, right two thirds = next
        val zones = LinearLayout(this)
        val left = View(this)
        holdTap(left) { prevStatus() }
        val right = View(this)
        holdTap(right) { nextStatus() }
        zones.addView(left, lp(0, M, 1f))
        zones.addView(right, lp(0, M, 2f))
        root.addView(zones, FrameLayout.LayoutParams(M, M))

        val top = LinearLayout(this)
        top.gravity = Gravity.CENTER_VERTICAL
        top.setBackgroundColor(Color.parseColor("#66000000"))
        top.setPadding(dp(12), dp(36), dp(12), dp(12))
        val who = if (s.mine) Hub.myName else (Hub.db.contact(s.peerId)?.name ?: "Unknown")
        top.addView(avatar(who, if (s.mine) Hub.myId else s.peerId, 36, false))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(10), 0, dp(10), 0)
        col.addView(label(if (s.mine) "My status" else who, 15f, Color.WHITE).apply { setTypeface(null, Typeface.BOLD) })
        col.addView(label(fmtDay(s.ts), 12f, Color.parseColor("#E2E8F0")))
        top.addView(col, lp(0, W, 1f))
        top.addView(label((viewerIdx + 1).toString() + "/" + viewerList.size, 13f, Color.WHITE))
        if (s.mine) {
            val del = IconBtn(this, 0)
            del.setOnClickListener { confirmDeleteStatus(s) }
            top.addView(del, lp(dp(38), dp(38)).apply { setMargins(dp(8), 0, dp(4), 0) })
        }
        val close = IconBtn(this, 1)
        close.setOnClickListener { closeStatus() }
        top.addView(close, lp(dp(38), dp(38)).apply { setMargins(dp(4), 0, 0, 0) })
        root.addView(top, FrameLayout.LayoutParams(M, W, Gravity.TOP))
        val segs = LinearLayout(this)
        for (k in viewerList.indices) {
            val seg = FrameLayout(this)
            seg.setBackgroundColor(Color.parseColor("#55FFFFFF"))
            if (k < viewerIdx) {
                seg.setBackgroundColor(Color.WHITE)
            } else if (k == viewerIdx) {
                val fill = View(this)
                fill.setBackgroundColor(Color.WHITE)
                fill.pivotX = 0f
                fill.scaleX = 0f
                seg.addView(fill, FrameLayout.LayoutParams(M, M))
                val oa = android.animation.ObjectAnimator.ofFloat(fill, "scaleX", 0f, 1f)
                oa.duration = 5000
                oa.interpolator = android.view.animation.LinearInterpolator()
                viewerAnim?.cancel()
                viewerAnim = oa
                oa.start()
            }
            segs.addView(seg, lp(0, dp(3), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        val slp = FrameLayout.LayoutParams(M, dp(3), Gravity.TOP)
        slp.setMargins(dp(8), dp(26), dp(8), 0)
        root.addView(segs, slp)

        frame.addView(root, FrameLayout.LayoutParams(M, M))
        statusView = root
        if (!s.mine) Hub.db.markStatusSeen(s.id, 0)
        handler.postDelayed(viewerNext, 5000)
    }

    private fun nextStatus() {
        if (viewerIdx + 1 < viewerList.size) {
            viewerIdx++
            showStatusItem()
        } else {
            closeStatus()
        }
    }

    private fun prevStatus() {
        if (viewerIdx > 0) {
            viewerIdx--
            showStatusItem()
        }
    }

    private fun closeStatus() {
        handler.removeCallbacks(viewerNext)
        val v = statusView
        if (v != null) frame.removeView(v)
        statusView = null
        refreshHome()
    }

    // ================= video call =================

    @Volatile private var cam: android.hardware.Camera? = null
    private var camThread: android.os.HandlerThread? = null
    private var camHandler: Handler? = null
    private var camOn = false
    private var camFront = true
    private var camWanted = false
    private var camInit = false
    private var camPaused = false
    private var camW = 320
    private var camH = 240
    private var vq = 40
    private var lastSent = 0L
    private var previewCount = 0
    private var gotFrame = false
    private var remoteIv: ImageView? = null
    private var localIv: ImageView? = null
    private var callTop: View? = null
    @Volatile private var latestRemote: Bitmap? = null
    @Volatile private var latestLocal: Bitmap? = null
    private val remotePosted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val localPosted = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun callSize() = if (Hub.callVideo) 54 else 68
    private fun callGap() = if (Hub.callVideo) 10 else 28

    private fun adaptVideo(q: Int) {
        vq = if (q >= 3) (vq + 4).coerceAtMost(55) else if (q <= 1) (vq - 10).coerceAtLeast(22) else vq
    }

    private fun applyVideoUi() {
        val showRemote = Hub.callState == 3 && Hub.callVideo && Hub.remoteVideoOn && gotFrame
        remoteIv?.visibility = if (showRemote) View.VISIBLE else View.GONE
        callTop?.visibility = if (showRemote) View.GONE else View.VISIBLE
        localIv?.visibility = if (camOn && Hub.callState == 3) View.VISIBLE else View.GONE
    }

    private fun rotated(jpeg: ByteArray, rot: Int): Bitmap? {
        val b0 = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        if (rot == 0) return b0
        val mx = android.graphics.Matrix()
        mx.postRotate(rot.toFloat())
        return Bitmap.createBitmap(b0, 0, 0, b0.width, b0.height, mx, true)
    }

    override fun onVideoFrame(jpeg: ByteArray, rot: Int) {
        if (Hub.callState != 3) return
        try {
            val b = rotated(jpeg, rot) ?: return
            latestRemote = b
            if (remotePosted.compareAndSet(false, true)) {
                runOnUiThread {
                    remotePosted.set(false)
                    val x = latestRemote
                    if (x != null) {
                        remoteIv?.setImageBitmap(x)
                        if (!gotFrame) {
                            gotFrame = true
                            applyVideoUi()
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun showLocal(jpeg: ByteArray, rot: Int) {
        try {
            val b = rotated(jpeg, rot) ?: return
            latestLocal = b
            if (localPosted.compareAndSet(false, true)) {
                runOnUiThread {
                    localPosted.set(false)
                    val x = latestLocal
                    val iv = localIv
                    if (x != null && iv != null) {
                        iv.scaleX = if (camFront) -1f else 1f
                        iv.setImageBitmap(x)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun startCamera() {
        if (cam != null || camThread != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 4)
            return
        }
        val th = android.os.HandlerThread("btcam")
        th.start()
        val h = Handler(th.looper)
        camThread = th
        camHandler = h
        h.post {
            try {
                val info = android.hardware.Camera.CameraInfo()
                var id = 0
                for (i in 0 until android.hardware.Camera.getNumberOfCameras()) {
                    android.hardware.Camera.getCameraInfo(i, info)
                    if ((info.facing == android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT) == camFront) {
                        id = i
                        break
                    }
                }
                android.hardware.Camera.getCameraInfo(id, info)
                val c = android.hardware.Camera.open(id)
                val p = c.parameters
                var best = p.supportedPreviewSizes[0]
                for (sz in p.supportedPreviewSizes) {
                    if (abs(sz.width - 224) + abs(sz.height - 168) < abs(best.width - 224) + abs(best.height - 168)) best = sz
                }
                p.setPreviewSize(best.width, best.height)
                p.previewFormat = android.graphics.ImageFormat.NV21
                c.parameters = p
                camW = best.width
                camH = best.height
                c.setPreviewTexture(android.graphics.SurfaceTexture(10))
                val rot = info.orientation
                c.setPreviewCallback { data, _ -> onCamFrame(data, rot) }
                c.startPreview()
                cam = c
                runOnUiThread {
                    camOn = true
                    Hub.setLocalVideo(true)
                    lastCallState = -1
                    renderCall()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("Could not start the camera.")
                    camWanted = false
                    Hub.setLocalVideo(false)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun stopCamera() {
        val h = camHandler
        val t = camThread
        camOn = false
        if (h == null || t == null) {
            cam = null
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        h.post {
            try {
                cam?.setPreviewCallback(null)
                cam?.stopPreview()
                cam?.release()
            } catch (_: Exception) {
            }
            cam = null
            latch.countDown()
        }
        try { latch.await(1000, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) { }
        t.quitSafely()
        camThread = null
        camHandler = null
    }

    private fun onCamFrame(data: ByteArray, rot: Int) {
        val now = System.currentTimeMillis()
        if (now - lastSent < 60) return
        lastSent = now
        try {
            val out = java.io.ByteArrayOutputStream(8192)
            android.graphics.YuvImage(data, android.graphics.ImageFormat.NV21, camW, camH, null)
                .compressToJpeg(android.graphics.Rect(0, 0, camW, camH), vq, out)
            val jpg = out.toByteArray()
            Hub.sendVideo(jpg, rot)
            previewCount++
            if (previewCount % 2 == 0) showLocal(jpg, rot)
        } catch (_: Exception) {
        }
    }

    private fun toggleCamera() {
        if (cam != null) {
            camWanted = false
            stopCamera()
            Hub.setLocalVideo(false)
        } else {
            camWanted = true
            startCamera()
        }
        lastCallState = -1
        renderCall()
    }

    private fun flipCamera() {
        camFront = !camFront
        if (cam != null) {
            stopCamera()
            startCamera()
        }
    }

    // ================= app lock =================

    private var lockView: View? = null
    private var padEntered = StringBuilder()
    private var padFirst: String? = null
    private var padMode = -1
    private var padDone: (() -> Unit)? = null
    private var padTitle: TextView? = null
    private var padMsg: TextView? = null
    private var padDots: LinearLayout? = null
    private var padWrong = 0
    private var padBlockedUntil = 0L
    private var locked = false
    private var leaving = false

    override fun startActivity(intent: Intent) {
        leaving = true
        super.startActivity(intent)
    }

    override fun startActivityForResult(intent: Intent, requestCode: Int) {
        leaving = true
        super.startActivityForResult(intent, requestCode)
    }

    private fun lockEnabled(): Boolean = Hub.flag("lockOn", false) && Hub.hasPin()

    private fun lockTimeoutMs(): Long = (Hub.settingString("lockTimeout")?.toLongOrNull() ?: 15L) * 1000L

    private fun lockTimeoutLabel(): String = when (Hub.settingString("lockTimeout")?.toLongOrNull() ?: 15L) {
        15L -> tr("15 seconds")
        60L -> tr("1 minute")
        300L -> tr("5 minutes")
        else -> tr("30 minutes")
    }

    private fun chooseLockTimeout() {
        val vals = longArrayOf(15, 60, 300, 1800)
        val labels = arrayOf(tr("15 seconds"), tr("1 minute"), tr("5 minutes"), tr("30 minutes"))
        dlg().setTitle(tr("Auto-lock after")).setItems(labels) { _, which ->
            Hub.setSettingString("lockTimeout", vals[which].toString())
            showTab()
        }.show()
    }

    private fun applySecure() {
        if (Hub.flag("secure", false)) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun switchRowDef(title: String, key: String, def: Boolean, after: () -> Unit): View {
        val r = LinearLayout(this)
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, dp(8), 0, dp(8))
        r.addView(label(title, 15f, ink), lp(0, W, 1f))
        val s = Switch(this)
        s.isChecked = Hub.flag(key, def)
        s.setOnCheckedChangeListener { _, c ->
            Hub.setFlag(key, c)
            after()
        }
        r.addView(s)
        return r
    }

    private fun updateLock() {
        if (!this::frame.isInitialized) return
        if (locked && lockEnabled() && Hub.callState == 0) {
            if (lockView == null) {
                showPad(0) {
                    locked = false
                    Hub.unlockedSession = true
                }
            }
        } else if (lockView != null && padMode == 0) {
            hideLock()
        }
    }

    private fun hideLock() {
        val v = lockView
        if (v != null) frame.removeView(v)
        lockView = null
        padMode = -1
    }

    /** mode 0 = unlock, 1 = create a new PIN, 3 = check the current PIN first. */
    private fun showPad(mode: Int, onDone: () -> Unit) {
        hideLock()
        padMode = mode
        padDone = onDone
        padEntered = StringBuilder()
        padFirst = null
        val root = FrameLayout(this)
        root.isClickable = true
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#0B2239"), Color.parseColor("#2F7DB8"))
        )
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER
        col.setPadding(dp(24), dp(24), dp(24), dp(16))

        val logo = label("BT", 22f, Color.WHITE)
        logo.gravity = Gravity.CENTER
        logo.setTypeface(null, Typeface.BOLD)
        logo.background = circle(Color.parseColor("#33FFFFFF"))
        col.addView(logo, lp(dp(72), dp(72)))
        val title = label(
            when (mode) {
                1 -> "Create a PIN"
                3 -> "Enter your current PIN"
                else -> "Enter your PIN"
            }, 20f, Color.WHITE
        )
        title.setTypeface(null, Typeface.BOLD)
        title.setPadding(0, dp(16), 0, dp(4))
        padTitle = title
        col.addView(title)
        val msg = label(if (mode == 1) "Use 4 to 6 digits" else " ", 13f, tealLight)
        padMsg = msg
        col.addView(msg)

        val dots = LinearLayout(this)
        dots.gravity = Gravity.CENTER
        dots.setPadding(0, dp(14), 0, dp(10))
        val n = if (mode == 1) 6 else Hub.pinLen()
        for (k in 0 until n) {
            val dot = View(this)
            dot.background = circle(Color.parseColor("#55FFFFFF"))
            dots.addView(dot, lp(dp(14), dp(14)).apply { setMargins(dp(6), 0, dp(6), 0) })
        }
        padDots = dots
        col.addView(dots)

        val keys = arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "L", "0", "B")
        for (r in 0 until 4) {
            val row = LinearLayout(this)
            row.gravity = Gravity.CENTER
            for (ci in 0 until 3) {
                val k = keys[r * 3 + ci]
                val b = TextView(this)
                b.gravity = Gravity.CENTER
                b.setTextColor(Color.WHITE)
                b.textSize = 24f
                if (k == "B") {
                    b.text = "\u2190"
                    b.background = rippleRounded(Color.TRANSPARENT, 36)
                    b.setOnClickListener { padBack() }
                } else if (k == "L") {
                    if (mode == 1) {
                        b.text = tr("OK")
                        b.textSize = 16f
                        b.background = circle(Color.parseColor("#33FFFFFF"))
                        b.setOnClickListener { padSubmit() }
                    }
                } else {
                    b.text = k
                    b.background = circle(Color.parseColor("#22FFFFFF"))
                    b.setOnClickListener { padKey(k) }
                }
                row.addView(b, lp(dp(70), dp(70)).apply { setMargins(dp(12), dp(6), dp(12), dp(6)) })
            }
            col.addView(row)
        }
        if (mode == 0 && Build.VERSION.SDK_INT >= 28 && Hub.flag("lockBio", false)) {
            val bio = label("Use fingerprint", 15f, tealLight)
            bio.setPadding(0, dp(12), 0, 0)
            bio.setOnClickListener { tryBiometric() }
            col.addView(bio)
        }
        if (mode != 0) {
            val cancel = label("Cancel", 15f, tealLight)
            cancel.setPadding(0, dp(12), 0, 0)
            cancel.setOnClickListener { hideLock() }
            col.addView(cancel)
        }
        root.addView(col, FrameLayout.LayoutParams(M, M))
        frame.addView(root, FrameLayout.LayoutParams(M, M))
        lockView = root
        if (mode == 0) tryBiometric()
    }

    private fun refreshDots() {
        val d = padDots ?: return
        for (k in 0 until d.childCount) {
            d.getChildAt(k).background = circle(if (k < padEntered.length) Color.WHITE else Color.parseColor("#55FFFFFF"))
        }
    }

    private fun padKey(digit: String) {
        if (System.currentTimeMillis() < padBlockedUntil) return
        val max = if (padMode == 1) 6 else Hub.pinLen()
        if (padEntered.length >= max) return
        padEntered.append(digit)
        refreshDots()
        if (padMode != 1 && padEntered.length == Hub.pinLen()) padSubmit()
    }

    private fun padBack() {
        if (padEntered.isNotEmpty()) {
            padEntered.setLength(padEntered.length - 1)
            refreshDots()
        }
    }

    private fun padError(text: String) {
        padMsg?.text = tr(text)
        padMsg?.setTextColor(Color.parseColor("#FCA5A5"))
        padEntered.setLength(0)
        refreshDots()
        val d = padDots ?: return
        d.animate().translationX(dp(14).toFloat()).setDuration(60).withEndAction {
            d.animate().translationX(-dp(14).toFloat()).setDuration(80).withEndAction {
                d.animate().translationX(0f).setDuration(60).start()
            }.start()
        }.start()
    }

    private fun padSubmit() {
        val pin = padEntered.toString()
        if (padMode == 1) {
            if (pin.length < 4) {
                padError("Use at least 4 digits")
                return
            }
            val f = padFirst
            if (f == null) {
                padFirst = pin
                padEntered.setLength(0)
                padTitle?.text = tr("Confirm your PIN")
                padMsg?.text = " "
                refreshDots()
            } else if (f == pin) {
                Hub.setPin(pin)
                val cb = padDone
                hideLock()
                cb?.invoke()
            } else {
                padFirst = null
                padTitle?.text = tr("Create a PIN")
                padError("PINs do not match")
            }
        } else {
            if (Hub.checkPin(pin)) {
                padWrong = 0
                val cb = padDone
                hideLock()
                cb?.invoke()
            } else {
                padWrong++
                if (padWrong >= 5) {
                    padWrong = 0
                    padBlockedUntil = System.currentTimeMillis() + 30000
                    padError("Too many tries. Wait 30 seconds.")
                } else {
                    padError("Wrong PIN")
                }
            }
        }
    }

    private fun tryBiometric() {
        if (Build.VERSION.SDK_INT < 28 || !Hub.flag("lockBio", false)) return
        try {
            val signal = android.os.CancellationSignal()
            val prompt = android.hardware.biometrics.BiometricPrompt.Builder(this)
                .setTitle(tr("Unlock BT Chat"))
                .setNegativeButton(tr("Use PIN"), mainExecutor) { _, _ -> }
                .build()
            prompt.authenticate(signal, mainExecutor, object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) {
                    runOnUiThread {
                        if (lockView != null && padMode == 0) {
                            val cb = padDone
                            hideLock()
                            cb?.invoke()
                        }
                    }
                }
            })
        } catch (e: Exception) {
        }
    }

    // ================= QR code: show mine / scan a friend's =================

    private var scanView: View? = null
    private var qrCam: android.hardware.Camera? = null
    @Volatile private var qrDecoding = false
    @Volatile private var qrDone = false

    private fun myQrText(): String = "btchat://add?id=" + Hub.myId + "&n=" + Uri.encode(Hub.myName)

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val mx = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size)
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (mx.get(x, y)) Color.BLACK else Color.WHITE
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        b.setPixels(px, 0, size, 0, 0, size, size)
        return b
    }

    private fun showMyQr() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER_HORIZONTAL
        box.setPadding(dp(20), dp(12), dp(20), 0)
        val iv = ImageView(this)
        iv.setImageBitmap(qrBitmap(myQrText(), 720))
        iv.setBackgroundColor(Color.WHITE)
        iv.setPadding(dp(8), dp(8), dp(8), dp(8))
        box.addView(iv, lp(dp(260), dp(260)))
        box.addView(label(Hub.myId, 22f, ink).apply {
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        })
        box.addView(label(tr("Your friend scans this code in Add a phone, Scan QR code. Keep BT Chat open on both phones."), 12f, gray).apply { gravity = Gravity.CENTER })
        dlg().setTitle(tr("My QR code")).setView(box).setPositiveButton(tr("Close"), null).show()
    }

    private fun handleQr(text: String) {
        val found = Regex("id=(\\d{8})").find(text)
        val plain = text.trim()
        val id: String? = if (found != null) found.groupValues[1] else if (plain.length == 8 && plain.all { it.isDigit() }) plain else null
        if (id == null) {
            toast("This is not a BT Chat QR code.")
            return
        }
        addById(id)
    }

    private fun startQrScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 5)
            return
        }
        openScanner()
    }

    private fun openScanner() {
        if (scanView != null) return
        qrDone = false
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.isClickable = true
        val sv = android.view.SurfaceView(this)
        root.addView(sv, FrameLayout.LayoutParams(M, M))
        val hint = label(tr("Point the camera at your friend's QR code"), 15f, Color.WHITE)
        hint.gravity = Gravity.CENTER
        hint.setPadding(dp(20), 0, dp(20), 0)
        root.addView(hint, FrameLayout.LayoutParams(M, W, Gravity.BOTTOM).apply { bottomMargin = dp(100) })
        val gal = btn("Pick QR image", btnBg, btnFg) {
            closeScanner()
            val it2 = Intent(Intent.ACTION_OPEN_DOCUMENT)
            it2.addCategory(Intent.CATEGORY_OPENABLE)
            it2.type = "image/*"
            startActivityForResult(it2, 32)
        }
        root.addView(gal, FrameLayout.LayoutParams(W, W, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(30) })
        val x = IconBtn(this, 1)
        x.setOnClickListener { closeScanner() }
        root.addView(x, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(40), dp(14), 0) })
        frame.addView(root, FrameLayout.LayoutParams(M, M))
        scanView = root
        sv.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(h: android.view.SurfaceHolder) {
                startQrCamera(h)
            }

            override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) {
            }

            override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
                stopQrCamera()
            }
        })
    }

    private fun startQrCamera(h: android.view.SurfaceHolder) {
        try {
            val c = android.hardware.Camera.open()
            qrCam = c
            val p = c.parameters
            var best = p.supportedPreviewSizes[0]
            for (s in p.supportedPreviewSizes) {
                if (Math.abs(s.width - 1280) + Math.abs(s.height - 720) < Math.abs(best.width - 1280) + Math.abs(best.height - 720)) best = s
            }
            p.setPreviewSize(best.width, best.height)
            if (p.supportedFocusModes.contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            }
            c.parameters = p
            c.setDisplayOrientation(90)
            c.setPreviewDisplay(h)
            val w = best.width
            val hh = best.height
            c.setPreviewCallback { data, _ ->
                if (!qrDecoding && !qrDone) {
                    qrDecoding = true
                    val copy = data.copyOf()
                    Thread {
                        try {
                            decodeQrFrame(copy, w, hh)
                        } finally {
                            qrDecoding = false
                        }
                    }.start()
                }
            }
            c.startPreview()
        } catch (e: Exception) {
            toast("Camera error: " + (e.message ?: ""))
            closeScanner()
        }
    }

    private fun decodeQrFrame(data: ByteArray, w: Int, h: Int) {
        try {
            val src = com.google.zxing.PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
            val bmp = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(src))
            val hints = mapOf<com.google.zxing.DecodeHintType, Any>(com.google.zxing.DecodeHintType.TRY_HARDER to true)
            val res = com.google.zxing.qrcode.QRCodeReader().decode(bmp, hints)
            val txt = res.text
            runOnUiThread {
                if (!qrDone) {
                    qrDone = true
                    closeScanner()
                    handleQr(txt)
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun stopQrCamera() {
        try {
            qrCam?.setPreviewCallback(null)
            qrCam?.stopPreview()
            qrCam?.release()
        } catch (e: Exception) {
        }
        qrCam = null
    }

    private fun closeScanner() {
        val v = scanView ?: return
        scanView = null
        stopQrCamera()
        frame.removeView(v)
    }

    private fun decodeQrImage(u: Uri) {
        Thread {
            var found: String? = null
            try {
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
                var s = 1
                while (maxOf(o.outWidth, o.outHeight) / s > 1600) s *= 2
                val o2 = BitmapFactory.Options()
                o2.inSampleSize = s
                val bmp = contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o2) }
                if (bmp != null) {
                    val w = bmp.width
                    val h = bmp.height
                    val px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, 0, 0, w, h)
                    val src = com.google.zxing.RGBLuminanceSource(w, h, px)
                    val hints = mapOf<com.google.zxing.DecodeHintType, Any>(com.google.zxing.DecodeHintType.TRY_HARDER to true)
                    val bins = listOf<com.google.zxing.Binarizer>(com.google.zxing.common.HybridBinarizer(src), com.google.zxing.common.GlobalHistogramBinarizer(src))
                    for (bin in bins) {
                        try {
                            found = com.google.zxing.qrcode.QRCodeReader().decode(com.google.zxing.BinaryBitmap(bin), hints).text
                            break
                        } catch (e: Exception) {
                        }
                    }
                }
            } catch (e: Exception) {
            }
            val t = found
            runOnUiThread { if (t != null) handleQr(t) else toast("No QR code found in this image.") }
        }.start()
    }

    private fun addById(text: String) {
        val id = text.trim()
        if (id.length != 8 || id.any { !it.isDigit() }) {
            toast("Enter the 8-digit ID shown on the other phone.")
            return
        }
        if (id == Hub.myId) {
            toast("That is your own ID.")
            return
        }
        if (Hub.db.contact(id) != null) {
            showChat(id)
            return
        }
        ensureScanPermission {
            Hub.addPlaceholder(id)
            toast("Added. Keep BT Chat open on both phones; connecting...")
            showChat(id)
        }
    }

    private fun showMeshPeers() {
        val list = ArrayList<MeshPeer>()
        val now = System.currentTimeMillis()
        for (p in Hub.directory.values) {
            if (now - p.heardAt < 150000 && Hub.db.contact(p.id) == null) list.add(p)
        }
        if (list.isEmpty()) {
            toast("Nobody new in the network right now.")
            return
        }
        val names = list.map { it.name + "  \u2022  " + it.hops + " " + tr("hops") }.toTypedArray()
        dlg().setTitle(tr("People in the network")).setItems(names) { _, which ->
            Hub.addFromMesh(list[which].id)
            showChat(list[which].id)
        }.show()
    }

    // ================= backup / share app =================

    private fun pickZip(code: Int) {
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.type = "*/*"
        i.addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(Intent.createChooser(i, tr("Choose")), code)
    }

    private fun exportBackupUi() {
        toast("Preparing backup...")
        Thread {
            val r = try { Hub.exportBackup() } catch (e: Exception) { "ERR:" + e.message }
            runOnUiThread {
                if (r.startsWith("ERR:")) toast("Backup failed: " + r.substring(4))
                else toast(tr("Backup saved") + ": " + r)
            }
        }.start()
    }

    private fun restoreBackupUi(u: Uri) {
        dlg().setTitle(tr("Restore from backup"))
            .setMessage(tr("This replaces the chats and contacts on this phone with the ones from the backup file."))
            .setPositiveButton(tr("Restore")) { _, _ ->
                Thread {
                    val err = Hub.restoreBackup(u)
                    runOnUiThread {
                        if (err == null) {
                            toast("Backup restored")
                            recreate()
                        } else {
                            toast(err)
                        }
                    }
                }.start()
            }
            .setNegativeButton(tr("Cancel"), null)
            .show()
    }

    private fun appApkFile(): File? = try {
        val src = File(applicationInfo.sourceDir)
        val dir = receivedDir(this)
        dir.mkdirs()
        val dst = File(dir, "BT-Chat.apk")
        src.copyTo(dst, overwrite = true)
        dst
    } catch (e: Exception) {
        null
    }

    private fun shareApp() {
        Thread {
            val f = appApkFile()
            runOnUiThread {
                if (f == null) {
                    toast("Could not prepare the app file.")
                } else {
                    val u = Uri.parse("content://com.aoun.btchat.files/" + Uri.encode(f.name))
                    val i = Intent(Intent.ACTION_SEND)
                    i.type = "application/vnd.android.package-archive"
                    i.putExtra(Intent.EXTRA_STREAM, u)
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    try {
                        startActivity(Intent.createChooser(i, tr("Share this app")))
                    } catch (e: Exception) {
                        toast("Nothing to share with")
                    }
                }
            }
        }.start()
    }

    private fun sendAppToContact() {
        Thread {
            val f = appApkFile()
            runOnUiThread {
                if (f == null) toast("Could not prepare the app file.")
                else Hub.sendLocalFile(chatPeer, f, "BT-Chat.apk", 0)
            }
        }.start()
    }

    // ================= language / photo =================

    private fun chooseLanguage() {
        val cur = Hub.lang()
        dlg().setTitle(tr("Language"))
            .setSingleChoiceItems(arrayOf("English", "\u0627\u0631\u062F\u0648"), if (cur == "ur") 1 else 0) { d, which ->
                Hub.setSettingString("lang", if (which == 1) "ur" else "en")
                d.dismiss()
                recreate()
            }
            .show()
    }

    private fun pickImage(code: Int) {
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.type = "image/*"
        i.addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(Intent.createChooser(i, tr("Choose")), code)
    }

    // ================= notifications / intents =================

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val peer = i.getStringExtra("peer")
        if (peer != null && peer.isNotEmpty() && Hub.db.contact(peer) != null) {
            showChat(peer)
            i.removeExtra("peer")
        }
        if (i.getBooleanExtra("enableBt", false)) {
            val a = Hub.bt
            if (a != null && !a.isEnabled && hasBtPerm()) {
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
            }
            i.removeExtra("enableBt")
        }
        if (i.getStringExtra("accept") != null) {
            Hub.acceptCall()
            i.removeExtra("accept")
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun allowOverLock(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(on)
            setTurnScreenOn(on)
        } else {
            val f = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (on) window.addFlags(f) else window.clearFlags(f)
        }
    }

    // ================= voice messages =================

    private fun isVoice(m: Msg) = m.isFile && m.fileKind == 3 && m.fileName.startsWith("voice_")

    private fun voiceSecs(name: String): Long =
        name.removePrefix("voice_").substringBefore("s_").toLongOrNull() ?: 0L

    private val recTick = object : Runnable {
        override fun run() {
            if (recorder == null) return
            val s = (System.currentTimeMillis() - recStart) / 1000
            recTimer?.text = fmtDur(s)
            if (s >= 120) {
                finishRecording(true)
                return
            }
            handler.postDelayed(this, 500)
        }
    }

    private fun startRecording() {
        if (!Hub.isOnline(chatPeer)) {
            toast("Voice messages can be sent only while this contact is connected.")
            return
        }
        if (Hub.callState != 0) {
            toast("Finish the call first.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Please allow the microphone, then try again.")
            askPermissions()
            return
        }
        stopPlay()
        try {
            val dir = receivedDir(this)
            dir.mkdirs()
            val f = File(dir, "voice_rec_" + System.currentTimeMillis() + ".m4a")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(24000)
            r.setAudioSamplingRate(16000)
            r.setAudioChannels(1)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            recFile = f
            recStart = System.currentTimeMillis()
            recTimer?.text = "0:00"
            barView?.visibility = View.GONE
            recBar?.visibility = View.VISIBLE
            handler.post(recTick)
        } catch (e: Exception) {
            toast("Could not start recording")
            recorder = null
        }
    }

    private fun finishRecording(send: Boolean) {
        val r = recorder ?: return
        recorder = null
        handler.removeCallbacks(recTick)
        val f = recFile
        recFile = null
        val secs = ((System.currentTimeMillis() - recStart) / 1000).coerceAtLeast(1)
        var ok = true
        try { r.stop() } catch (e: Exception) { ok = false }
        try { r.release() } catch (_: Exception) { }
        barView?.visibility = View.VISIBLE
        recBar?.visibility = View.GONE
        if (f == null) return
        if (!send || !ok) {
            f.delete()
            if (send && !ok) toast("Recording was too short.")
            return
        }
        val named = File(f.parentFile, "voice_" + secs + "s_" + System.currentTimeMillis() + ".m4a")
        if (f.renameTo(named)) Hub.sendLocalFile(chatPeer, named, named.name, 3)
        else Hub.sendLocalFile(chatPeer, f, f.name, 3)
    }

    private fun togglePlay(m: Msg) {
        val p = m.path ?: return
        if (playingId == m.id) {
            stopPlay()
            return
        }
        stopPlay()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(p)
            mp.prepare()
            mp.setOnCompletionListener { stopPlay() }
            mp.start()
            player = mp
            playingId = m.id
        } catch (e: Exception) {
            toast("Cannot play this voice message")
        }
        chatAdapter?.notifyDataSetChanged()
    }

    private fun stopPlay() {
        try { player?.stop() } catch (_: Exception) { }
        try { player?.release() } catch (_: Exception) { }
        player = null
        playingId = 0L
        chatAdapter?.notifyDataSetChanged()
    }

    // ================= camera / gallery / save =================

    private fun capture(video: Boolean) {
        val dir = receivedDir(this)
        dir.mkdirs()
        val f = File(dir, (if (video) "VID_" else "IMG_") + System.currentTimeMillis() + (if (video) ".mp4" else ".jpg"))
        capFile = f
        val u = Uri.parse("content://com.aoun.btchat.files/" + Uri.encode(f.name))
        val i = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE)
        i.putExtra(MediaStore.EXTRA_OUTPUT, u)
        i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivityForResult(i, if (video) 12 else 11)
        } catch (e: Exception) {
            capFile = null
            toast("No camera app found")
        }
    }

    private fun pick(mime: String) {
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.type = mime
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(Intent.createChooser(i, tr("Choose")), 10)
    }

    private fun saveToPhone(m: Msg) {
        val p = m.path ?: return
        if (m.progress < 100) return
        if (Build.VERSION.SDK_INT < 29) {
            toast("On this Android version use Share to save the file.")
            return
        }
        Thread {
            try {
                val cv = ContentValues()
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, m.fileName)
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(m.fileName))
                val coll: Uri
                when (m.fileKind) {
                    1 -> {
                        coll = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/BTChat")
                    }
                    2 -> {
                        coll = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/BTChat")
                    }
                    3 -> {
                        coll = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/BTChat")
                    }
                    else -> {
                        coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/BTChat")
                    }
                }
                val u = contentResolver.insert(coll, cv) ?: throw IOException("cannot create file")
                val o = contentResolver.openOutputStream(u) ?: throw IOException("cannot write file")
                o.use { out -> FileInputStream(p).use { i -> i.copyTo(out) } }
                runOnUiThread { toast("Saved to your phone (BTChat folder)") }
            } catch (e: Exception) {
                runOnUiThread { toast("Could not save: " + e.message) }
            }
        }.start()
    }

    // ================= settings helpers =================

    private fun switchRow(title: String, key: String): View {
        val r = LinearLayout(this)
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, dp(8), 0, dp(8))
        r.addView(label(title, 15f, ink), lp(0, W, 1f))
        val s = Switch(this)
        s.isChecked = Hub.flag(key)
        s.setOnCheckedChangeListener { _, c -> Hub.setFlag(key, c) }
        r.addView(s)
        return r
    }

    private fun pickRingtone() {
        val i = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
        i.putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
        i.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
        val cur = Hub.settingString("ringtone")
        if (cur != null) i.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(cur))
        try {
            startActivityForResult(i, 13)
        } catch (e: Exception) {
            toast("Cannot open the ringtone list")
        }
    }

    private fun openAppInfo() {
        val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        i.data = Uri.parse("package:" + packageName)
        try { startActivity(i) } catch (_: Exception) { }
    }

    private fun openNotifSettings() {
        try {
            val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            i.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            startActivity(i)
        } catch (e: Exception) {
            openAppInfo()
        }
    }

    @SuppressLint("BatteryLife")
    private fun openBatterySettings() {
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            i.data = Uri.parse("package:" + packageName)
            startActivity(i)
        } catch (e: Exception) {
            openAppInfo()
        }
    }

    private fun openAutoStart() {
        val list = arrayOf(
            arrayOf("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            arrayOf("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            arrayOf("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            arrayOf("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            arrayOf("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            arrayOf("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            arrayOf("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            arrayOf("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity")
        )
        for (p in list) {
            try {
                val i = Intent()
                i.component = ComponentName(p[0], p[1])
                startActivity(i)
                return
            } catch (_: Exception) {
            }
        }
        toast("Open Battery / Auto-start for BT Chat and allow it.")
        openAppInfo()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            tts?.shutdown()
        } catch (e: Exception) {
        }
        if (recorder != null) finishRecording(false)
        stopCamera()
        stopPlay()
        stopRing()
        handler.removeCallbacks(ticker)
        if (Hub.ui === this) Hub.ui = null
    }
}


/** Urdu translations. Keys are the exact English strings used in the app. */
object I18n {
    val ur: Map<String, String> = mapOf(
        "Chats" to "چیٹس",
        "Calls" to "کالز",
        "Me" to "میں",
        "You" to "آپ",
        "online" to "آن لائن",
        "offline" to "آف لائن",
        "typing..." to "لکھ رہا ہے...",
        "last seen" to "آخری بار دیکھا گیا",
        "connected" to "جڑے ہوئے ہیں",
        "No contacts yet.\nTap + to add a paired phone." to "ابھی کوئی رابطہ نہیں۔\nجوڑا ہوا فون شامل کرنے کے لیے + دبائیں۔",
        "Tap to chat" to "چیٹ کے لیے ٹیپ کریں",
        "Clear chat" to "چیٹ صاف کریں",
        "Delete contact and chat" to "رابطہ اور چیٹ حذف کریں",
        "Unknown" to "نامعلوم",
        "No calls yet." to "ابھی کوئی کال نہیں۔",
        "Delete this entry" to "یہ اندراج حذف کریں",
        "Clear all call history" to "تمام کال ہسٹری صاف کریں",
        "Incoming" to "آنے والی",
        "Outgoing" to "جانے والی",
        "Missed" to "مس کال",
        "Save name" to "نام محفوظ کریں",
        "Saved" to "محفوظ ہو گیا",
        "Your name" to "آپ کا نام",
        ("How it works\n\n" +
            "\u2022 Pair a phone once in Bluetooth settings, then tap Add phone.\n" +
            "\u2022 After that, phones you added connect automatically whenever they are in range and BT Chat is open.\n" +
            "\u2022 Messages are saved on this phone. If a contact is offline, your message waits and is sent when they come back.") to
            ("یہ کیسے کام کرتا ہے\n\n" +
                "\u2022 فون کو ایک بار بلوٹوتھ سیٹنگز میں جوڑیں، پھر فون شامل کریں دبائیں۔\n" +
                "\u2022 اس کے بعد آپ کے شامل کیے ہوئے فون رینج میں آتے ہی خود جڑ جاتے ہیں، بشرطیکہ BT Chat کھلی ہو۔\n" +
                "\u2022 میسیج اس فون میں محفوظ رہتے ہیں۔ اگر کوئی رابطہ آف لائن ہو تو آپ کا میسیج انتظار کرتا ہے اور اس کے واپس آتے ہی بھیج دیا جاتا ہے۔"),
        "Add a phone" to "فون شامل کریں",
        "Open Bluetooth settings" to "بلوٹوتھ سیٹنگز کھولیں",
        "Language and appearance" to "زبان اور ظاہری شکل",
        "Language" to "زبان",
        "Dark mode" to "ڈارک موڈ",
        "Tap the picture to change your photo" to "تصویر بدلنے کے لیے اس پر ٹیپ کریں",
        "Photo updated" to "تصویر اپڈیٹ ہو گئی",
        "Notifications and sounds" to "نوٹیفکیشن اور آوازیں",
        "Message sound" to "میسیج کی آواز",
        "Message vibration" to "میسیج پر وائبریشن",
        "Call ringtone" to "کال کی رنگ ٹون",
        "Call vibration" to "کال پر وائبریشن",
        "Choose call ringtone" to "کال کی رنگ ٹون چنیں",
        "Keep BT Chat running" to "BT Chat کو چلتا رکھیں",
        "To get messages and calls when the app is closed, allow these:" to "ایپ بند ہونے پر بھی میسیج اور کالز لینے کے لیے یہ اجازتیں دیں:",
        "1. Notifications" to "۱۔ نوٹیفکیشن",
        "2. Battery: unrestricted \u2713" to "۲۔ بیٹری: بغیر پابندی \u2713",
        "2. Battery: tap to allow" to "۲۔ بیٹری: اجازت کے لیے ٹیپ کریں",
        "3. Auto-start (Huawei, vivo, Oppo, Xiaomi)" to "۳۔ آٹو سٹارٹ (Huawei، vivo، Oppo، Xiaomi)",
        "Also lock BT Chat in the Recent apps list so the phone does not close it." to "BT Chat کو Recent apps میں لاک بھی کر دیں تاکہ فون اسے بند نہ کرے۔",
        "Choose a phone you have already paired in Bluetooth settings. BT Chat must be open on that phone." to "بلوٹوتھ سیٹنگز میں پہلے سے جوڑا ہوا فون چنیں۔ اس فون پر BT Chat کھلی ہونی چاہیے۔",
        "No paired phones found. Pair one first." to "کوئی جوڑا ہوا فون نہیں ملا۔ پہلے ایک فون جوڑیں۔",
        "Pair a new phone (Bluetooth settings)" to "نیا فون جوڑیں (بلوٹوتھ سیٹنگز)",
        "Connecting to" to "جڑ رہا ہے",
        "Could not connect. Open BT Chat on that phone and try again." to "جڑ نہیں سکا۔ اس فون پر BT Chat کھول کر دوبارہ کوشش کریں۔",
        "Connected" to "جڑ گیا",
        "Type a message" to "میسیج لکھیں",
        "Offline. Messages will be sent when this contact is back in range." to "آف لائن ہے۔ جیسے ہی یہ رابطہ رینج میں آئے گا میسیج بھیج دیے جائیں گے۔",
        "tap to open" to "کھولنے کے لیے ٹیپ کریں",
        "Voice message" to "وائس میسیج",
        "Copy" to "کاپی کریں",
        "Share / Email" to "شیئر / ای میل",
        "Save to phone" to "فون میں محفوظ کریں",
        "Cancel sending" to "بھیجنا منسوخ کریں",
        "Delete" to "حذف کریں",
        "Internet messaging and calls" to "انٹرنیٹ پر میسج اور کال",
        "Chat and call your friends over the internet too. This needs a free relay server (one-time setup)." to "اپنے دوستوں سے انٹرنیٹ پر بھی چیٹ اور کال کریں۔ اس کے لیے ایک مفت ریلے سرور چاہیے (صرف ایک بار سیٹ اپ)۔",
        "Use the internet" to "انٹرنیٹ استعمال کریں",
        "Save and connect" to "محفوظ کریں اور جوڑیں",
        "How to set up the server" to "سرور کیسے بنائیں",
        "Off" to "بند",
        "Connecting..." to "جڑ رہا ہے...",
        "Connected" to "جڑا ہوا ہے",
        "Offline - retrying" to "جڑا نہیں، دوبارہ کوشش",
        "Bad address" to "پتہ درست نہیں",
        "This ID is already used with another key" to "یہ ID کسی اور چابی کے ساتھ پہلے سے استعمال میں ہے",
        "Internet is off" to "انٹرنیٹ بند ہے",
        "NET_HOWTO" to "1) replit.com (یا render.com) پر مفت اکاؤنٹ بنائیں۔\n2) Node.js پراجیکٹ بنا کر دو فائلیں server.js اور package.json اپلوڈ کریں (یہ اس اپڈیٹ کے ساتھ آتی ہیں)۔\n3) کنسول میں چلائیں: npm install، پھر Run دبائیں (Render پر اسٹارٹ کمانڈ: node server.js)۔\n4) عوامی ویب ایڈریس کاپی کریں، https:// کو wss:// سے بدلیں اور یہاں پیسٹ کریں۔\n5) "انٹرنیٹ استعمال کریں" آن کر کے "محفوظ کریں اور جوڑیں" دبائیں۔ یہی اپنے دوست کے فون پر اسی ایڈریس کے ساتھ کریں۔\nمفت سرور استعمال نہ ہونے پر سو سکتے ہیں، اس لیے پہلا کنکشن ایک منٹ تک لے سکتا ہے۔ میسج پھر بھی اینڈ ٹو اینڈ انکرپٹڈ رہتے ہیں؛ سرور انہیں صرف آگے پہنچاتا ہے۔",
        "Snowfall" to "برف باری",
        "Gathering knowledge from around the world..." to "پوری دنیا سے علم جمع ہو رہا ہے...",
        "Searching the internet" to "انٹرنیٹ پر ڈھونڈ رہا ہے",
        "Searching the internet..." to "انٹرنیٹ پر ڈھونڈ رہا ہے...",
        "Learning from the internet..." to "انٹرنیٹ سے سیکھ رہا ہے...",
        "Internet status" to "انٹرنیٹ کی حالت",
        "Online AI" to "آن لائن AI",
        "Knowledge" to "علم",
        "Learned topics" to "سیکھے ہوئے موضوعات",
        "Saved answers" to "محفوظ جوابات",
        "Learn now" to "ابھی سیکھیں",
        "Auto-learn: On" to "خودکار سیکھنا: آن",
        "Auto-learn: Off" to "خودکار سیکھنا: آف",
        "When the internet is on, FSA AI collects summaries from Wikipedia and keeps them for offline use." to "انٹرنیٹ آن ہو تو FSA AI ویکیپیڈیا سے خلاصے جمع کر کے آف لائن استعمال کے لیے محفوظ رکھتا ہے۔",
        "Learning started. Keep the internet on." to "سیکھنا شروع ہو گیا۔ انٹرنیٹ آن رکھیں۔",
        "Thinking" to "سوچ رہا ہے",
        "Thinking..." to "سوچ رہا ہے...",
        "Speech service is missing on this phone. Use the microphone key on your keyboard." to "اس فون میں آواز پہچاننے کی سروس نہیں۔ اپنے کی بورڈ کی مائیک والی کلید استعمال کریں۔",
        "Who is Albert Einstein" to "البرٹ آئن سٹائن کون ہے",
        "Speak" to "بول کر سنائیں",
        "Speak your message" to "اپنا پیغام بولیں",
        "Read aloud" to "بلند آواز سے پڑھیں",
        "Dictate" to "بول کر لکھیں",
        "On" to "آن",
        "Off" to "آف",
        "Voice engine is not ready." to "آواز کا انجن ابھی تیار نہیں۔",
        "This language voice is not installed on the phone." to "اس زبان کی آواز فون میں انسٹال نہیں۔",
        "Voice typing is not available on this phone." to "اس فون پر بول کر لکھنے کی سہولت موجود نہیں۔",
        "My QR code" to "میرا QR کوڈ",
        "Scan QR code" to "QR کوڈ اسکین کریں",
        "Pick QR image" to "QR والی تصویر چنیں",
        "Point the camera at your friend's QR code" to "کیمرہ اپنے دوست کے QR کوڈ کی طرف کریں",
        "Your friend scans this code in Add a phone, Scan QR code. Keep BT Chat open on both phones." to "آپ کا دوست اسے \"فون شامل کریں\" میں \"QR کوڈ اسکین کریں\" سے اسکین کرے۔ دونوں فونز پر BT Chat کھلا رکھیں۔",
        "This is not a BT Chat QR code." to "یہ BT Chat کا QR کوڈ نہیں ہے۔",
        "No QR code found in this image." to "اس تصویر میں QR کوڈ نہیں ملا۔",
        "Camera permission is needed to scan." to "اسکین کے لیے کیمرے کی اجازت چاہیے۔",
        "React" to "ری ایکشن",
        "Remove reaction" to "ری ایکشن ہٹائیں",
        "Install tiny model (about 0.5 GB)" to "چھوٹا ترین ماڈل انسٹال (تقریباً 0.5 GB)",
        "Install small model (about 1 GB)" to "چھوٹا ماڈل انسٹال (تقریباً 1 GB)",
        "Install picture library" to "تصویری لائبریری انسٹال کریں",
        "IMG_CONFIRM" to "یہ Hugging Face سے تقریباً 1 GB ڈاؤن لوڈ کرے گا (Tiny Stable Diffusion، CreativeML OpenRAIL-M لائسنس) اور تقریباً 1.5 GB خالی جگہ چاہیے۔ ہو سکے تو Wi-Fi استعمال کریں۔ نیٹ ٹوٹ جائے تو وہیں سے جاری ہو جائے گا۔ فون پر ایک تصویر میں کئی منٹ لگ سکتے ہیں۔",
        "Realistic pictures (offline)" to "فوٹو جیسی تصاویر (آف لائن)",
        "Not installed" to "انسٹال نہیں",
        "Installed" to "انسٹال ہے",
        "Importing..." to "امپورٹ ہو رہا ہے...",
        "Small model of about 1 GB. Needs 3 GB RAM or more; a picture can take several minutes." to "چھوٹا ماڈل تقریباً 1 GB کا ہے۔ کم از کم 3 GB RAM چاہیے؛ ایک تصویر میں کئی منٹ لگ سکتے ہیں۔",
        "Import model (.zip)" to "ماڈل امپورٹ (.zip)",
        "How to get the model" to "ماڈل کیسے حاصل کریں",
        "Save last picture" to "آخری تصویر محفوظ کریں",
        "No picture to save yet." to "ابھی محفوظ کرنے کے لیے کوئی تصویر نہیں۔",
        "Image model installed" to "تصویری ماڈل انسٹال ہو گیا",
        "Import failed." to "امپورٹ ناکام ہوا۔",
        "HOWTO_MODEL" to "1) کمپیوٹر پر Python انسٹال کریں اور چلائیں: pip install torch typing_extensions numpy Pillow requests pytorch_lightning absl-py\n2) Hugging Face سے Stable Diffusion v1-5 کا EMA-only checkpoint ڈاؤن لوڈ کریں۔\n3) گوگل کے MediaPipe Image Generator گائیڈ (developers.google.com/edge/mediapipe) سے convert.py لے کر چلائیں: python3 convert.py --ckpt_path <checkpoint> --output_path <folder>\n4) <folder> کے اندر کی ساری فائلیں ایک ZIP میں رکھیں، اسے فون میں کاپی کریں (تقریباً 2 GB) اور ماڈل امپورٹ دبائیں۔",
        "Libraries" to "لائبریریز",
        "FSA AI Libraries" to "FSA AI لائبریریز",
        "Install a language once (about 30 MB). After that FSA AI translates without internet. If the network is weak, FSA AI keeps the pack in a waiting list and installs it by itself when the network is back." to "زبان ایک بار انسٹال کریں (تقریباً 30 MB)۔ اس کے بعد FSA AI انٹرنیٹ کے بغیر ترجمہ کرتا ہے۔ نیٹ ورک کمزور ہو تو FSA AI پیک کو انتظار کی فہرست میں رکھتا ہے اور نیٹ آتے ہی خود انسٹال کر لیتا ہے۔",
        "\u2713 Installed" to "\u2713 انسٹال ہے",
        "Waiting for network" to "نیٹ ورک کا انتظار",
        "About 30 MB" to "تقریباً 30 MB",
        "Installing..." to "انسٹال ہو رہا ہے...",
        "Remove" to "ہٹائیں",
        "Install" to "انسٹال کریں",
        "Offline translation" to "آف لائن ترجمہ",
        "Download a language once (about 30 MB each). After that, translating works without internet: long-press any message and choose Translate, or ask FSA AI." to "کوئی زبان ایک بار ڈاؤن لوڈ کریں (ہر ایک تقریباً 30 MB)۔ اس کے بعد ترجمہ انٹرنیٹ کے بغیر چلتا ہے: کسی میسج کو دبائے رکھیں اور Translate چنیں، یا FSA AI سے کہیں۔",
        "Language packs" to "زبان کے پیکس",
        "Translate" to "ترجمہ کریں",
        "Translate to" to "کس زبان میں ترجمہ؟",
        "Translation" to "ترجمہ",
        "Translating..." to "ترجمہ ہو رہا ہے...",
        "Close" to "بند کریں",
        "Downloaded - tap to delete" to "ڈاؤن لوڈ شدہ - ہٹانے کے لیے دبائیں",
        "Tap to download (about 30 MB)" to "ڈاؤن لوڈ کے لیے دبائیں (تقریباً 30 MB)",
        "Downloading..." to "ڈاؤن لوڈ ہو رہا ہے...",
        "Language pack ready" to "زبان کا پیک تیار ہے",
        "Language pack deleted" to "زبان کا پیک ہٹا دیا",
        "Download failed. Check your internet." to "ڈاؤن لوڈ نہیں ہوا۔ انٹرنیٹ چیک کریں۔",
        "Network is unstable. I saved the language pack and will download and install it by myself when the network is back." to "نیٹ ورک مستحکم نہیں۔ میں نے زبان کا پیک اپنی قطار میں رکھ لیا ہے اور نیٹ آتے ہی خود ڈاؤن لوڈ کر کے انسٹال کر لوں گا۔",
        "Could not detect the language of this text." to "متن کی زبان پہچان نہیں سکا۔",
        "This language is not supported offline." to "یہ زبان آف لائن سپورٹ نہیں۔",
        "Translation failed." to "ترجمہ نہیں ہو سکا۔",
        "Delete this status?" to "کیا یہ اسٹیٹس حذف کریں؟",
        "It will be removed for you and for everyone." to "یہ آپ کے اور سب کے لیے ہٹ جائے گا۔",
        "Status deleted" to "اسٹیٹس حذف ہو گیا",
        "Copied" to "کاپی ہو گیا",
        "Send" to "بھیجیں",
        "Take photo" to "تصویر کھینچیں",
        "Record video" to "ویڈیو ریکارڈ کریں",
        "Photo from gallery" to "گیلری سے تصویر",
        "Video from gallery" to "گیلری سے ویڈیو",
        "File" to "فائل",
        "Choose" to "چنیں",
        "Calling..." to "کال ہو رہی ہے...",
        "Incoming call" to "کال آ رہی ہے",
        "Decline" to "مسترد کریں",
        "Accept" to "قبول کریں",
        "Mute" to "خاموش",
        "Muted" to "خاموش ہے",
        "Speaker" to "سپیکر",
        "Speaker on" to "سپیکر آن",
        "End" to "ختم",
        "This contact is offline." to "یہ رابطہ آف لائن ہے۔",
        "Please allow the microphone, then try again." to "براہِ کرم مائیک کی اجازت دیں، پھر دوبارہ کوشش کریں۔",
        "Cannot start a call right now." to "ابھی کال شروع نہیں ہو سکتی۔",
        "Voice messages can be sent only while this contact is connected." to "وائس میسیج صرف اس وقت بھیجے جا سکتے ہیں جب یہ رابطہ جڑا ہو۔",
        "Finish the call first." to "پہلے کال ختم کریں۔",
        "Could not start recording" to "ریکارڈنگ شروع نہیں ہو سکی",
        "Recording was too short." to "ریکارڈنگ بہت چھوٹی تھی۔",
        "Cannot play this voice message" to "یہ وائس میسیج نہیں چل سکتا",
        "No camera app found" to "کیمرہ ایپ نہیں ملی",
        "On this Android version use Share to save the file." to "اس اینڈرائیڈ ورژن میں فائل محفوظ کرنے کے لیے شیئر استعمال کریں۔",
        "Saved to your phone (BTChat folder)" to "فون میں محفوظ ہو گیا (BTChat فولڈر)",
        "Ringtone saved" to "رنگ ٹون محفوظ ہو گئی",
        "Cannot open the ringtone list" to "رنگ ٹون کی فہرست نہیں کھل سکی",
        "Open Battery / Auto-start for BT Chat and allow it." to "BT Chat کے لیے بیٹری / آٹو سٹارٹ کھول کر اجازت دیں۔",
        "No app found to open this file" to "یہ فائل کھولنے والی کوئی ایپ نہیں ملی",
        "Nothing to share with" to "شیئر کرنے کے لیے کچھ نہیں ملا",
        "This phone has no Bluetooth" to "اس فون میں بلوٹوتھ نہیں ہے",
        "Bluetooth permission is needed. Open phone Settings > Apps > BT Chat > Permissions and allow it." to "بلوٹوتھ کی اجازت درکار ہے۔ فون کی Settings > Apps > BT Chat > Permissions میں جا کر اجازت دیں۔",
        "Contact is offline. Files can only be sent while connected." to "رابطہ آف لائن ہے۔ فائلیں صرف جڑے ہونے پر بھیجی جا سکتی ہیں۔",
        "Could not read this photo." to "یہ تصویر پڑھی نہیں جا سکی۔",
        "Call in progress" to "کال جاری ہے",
        "Hang up" to "کال بند کریں",
        "Missed call" to "مس کال",
        "Bluetooth is off" to "بلوٹوتھ بند ہے",
        "You are disconnected from nearby phones. Tap to turn it on." to "آپ قریبی فونز سے کٹ گئے ہیں۔ آن کرنے کے لیے ٹیپ کریں۔",
        "Reply" to "جواب دیں",
        "Bluetooth is off. Tap to open." to "بلوٹوتھ بند ہے۔ کھولنے کے لیے ٹیپ کریں۔",
        "Looking for nearby phones" to "قریبی فون ڈھونڈ رہا ہے",
        "New message" to "نیا میسیج",
        "New file" to "نئی فائل",
        "Forward" to "آگے بھیجیں",
        "Forward to" to "کس کو بھیجیں",
        "Sent" to "بھیج دیا",
        "No other contacts to forward to." to "آگے بھیجنے کے لیے کوئی اور رابطہ نہیں۔",
        "Search" to "تلاش کریں",
        "Search in chat" to "چیٹ میں تلاش کریں",
        "Replying to" to "جواب دے رہے ہیں",
        "Mute chat" to "چیٹ کی آواز بند کریں",
        "Unmute chat" to "چیٹ کی آواز کھولیں",
        "Pin chat" to "چیٹ اوپر لگائیں",
        "Unpin chat" to "چیٹ اوپر سے ہٹائیں",
        "Block" to "بلاک کریں",
        "Unblock" to "بلاک ہٹائیں",
        "blocked" to "بلاک ہے",
        "Blocked. This contact can no longer connect to you." to "بلاک کر دیا۔ یہ رابطہ اب آپ سے نہیں جڑ سکے گا۔",
        "Unblocked" to "بلاک ہٹا دیا",
        "Developed by" to "ڈیولپر",
        "Aoun Abbas" to "عون عباس",
        "About" to "ایپ کے بارے میں",
        "Signal" to "سگنل",
        "Weak signal" to "سگنل کمزور",
        "Rename" to "نام بدلیں",
        "Name" to "نام",
        "Save" to "محفوظ کریں",
        "Cancel" to "منسوخ",
        "Not now" to "ابھی نہیں",
        "Allow" to "اجازت دیں",
        "Continue" to "آگے بڑھیں",
        "Open settings" to "سیٹنگز کھولیں",
        "Turn on notifications" to "نوٹیفکیشن آن کریں",
        "Allow notifications so you never miss a message or an incoming call, even when the app is closed." to "نوٹیفکیشن کی اجازت دیں تاکہ ایپ بند ہونے پر بھی آپ کوئی میسیج یا آنے والی کال مس نہ کریں۔",
        "Bluetooth and microphone" to "بلوٹوتھ اور مائیک",
        "BT Chat uses Bluetooth to find and connect to nearby phones, and the microphone for voice messages and calls." to "BT Chat قریبی فون ڈھونڈنے اور جڑنے کے لیے بلوٹوتھ، اور وائس میسیج اور کالز کے لیے مائیک استعمال کرتی ہے۔",
        "Keep running in the background" to "پس منظر میں چلتی رہے",
        "To receive messages and calls when the app is closed, allow BT Chat to run without battery limits." to "ایپ بند ہونے پر بھی میسیج اور کالز لینے کے لیے BT Chat کو بیٹری کی پابندی کے بغیر چلنے دیں۔",
        "new messages" to "نئے میسیج",
        "more" to "مزید",
        "chats with new messages" to "چیٹس میں نئے میسیج",
        "Mark as read" to "پڑھا ہوا نشان لگائیں",
        "Status" to "اسٹیٹس",
        "My status" to "میرا اسٹیٹس",
        "Tap + to add a status" to "اسٹیٹس لگانے کے لیے + دبائیں",
        "updates" to "اپڈیٹس",
        "Text status" to "متن والا اسٹیٹس",
        "Photo status" to "تصویر والا اسٹیٹس",
        "Write your status" to "اپنا اسٹیٹس لکھیں",
        "Post" to "لگائیں",
        "Status posted" to "اسٹیٹس لگ گیا",
        "No status to show" to "دکھانے کے لیے کوئی اسٹیٹس نہیں",
        "Loading photo..." to "تصویر آ رہی ہے...",
        "Today" to "آج",
        "Yesterday" to "کل",
        "Scan for nearby users" to "قریبی لوگ ڈھونڈیں",
        "Nearby phones" to "قریبی فون",
        "Looking for nearby phones..." to "قریبی فون ڈھونڈ رہا ہے...",
        "No new phones found nearby. Make sure BT Chat is open on the other phone." to "کوئی نیا فون نہیں ملا۔ یقینی بنائیں کہ دوسرے فون پر BT Chat کھلی ہے۔",
        "Find nearby users" to "قریبی لوگ ڈھونڈیں",
        "To find nearby phones, Android needs your permission for Nearby devices." to "قریبی فون ڈھونڈنے کے لیے اینڈرائیڈ کو Nearby devices کی آپ کی اجازت چاہیے۔",
        "To find nearby phones, Android needs the Location permission. BT Chat does not use your location." to "قریبی فون ڈھونڈنے کے لیے اینڈرائیڈ کو Location کی اجازت چاہیے۔ BT Chat آپ کی لوکیشن استعمال نہیں کرتی۔",
        "Turn on Location" to "لوکیشن آن کریں",
        "Android needs Location switched on to find nearby Bluetooth phones on this version. BT Chat does not use your location." to "اس ورژن پر قریبی بلوٹوتھ فون ڈھونڈنے کے لیے اینڈرائیڈ کو لوکیشن آن چاہیے۔ BT Chat آپ کی لوکیشن استعمال نہیں کرتی۔",
        "Permission was not granted." to "اجازت نہیں ملی۔",
        "Auto-connect to nearby users" to "قریبی لوگوں سے خود جڑیں",
        "Finds phones around you that have BT Chat and connects without pairing. New people appear as requests that you can accept or block." to "آپ کے آس پاس جن فونز پر BT Chat ہے انہیں ڈھونڈ کر بغیر pair کیے جوڑ دیتی ہے۔ نئے لوگ درخواست کی صورت میں آتے ہیں جنہیں آپ قبول یا بلاک کر سکتے ہیں۔",
        "This person found you nearby. Do you want to chat with them?" to "اس شخص نے آپ کو قریب میں ڈھونڈا ہے۔ کیا آپ اس سے چیٹ کرنا چاہتے ہیں؟",
        "new" to "نیا",
        "Backup and sharing" to "بیک اپ اور شیئرنگ",
        "Back up chats" to "چیٹ کا بیک اپ بنائیں",
        "Restore from backup" to "بیک اپ سے واپس لائیں",
        "Share this app" to "یہ ایپ شیئر کریں",
        "Preparing backup..." to "بیک اپ تیار ہو رہا ہے...",
        "Backup saved" to "بیک اپ محفوظ ہو گیا",
        "Backup restored" to "بیک اپ واپس آ گیا",
        "This replaces the chats and contacts on this phone with the ones from the backup file." to "اس سے اس فون کی چیٹس اور رابطے بیک اپ فائل والی چیٹس اور رابطوں سے بدل جائیں گے۔",
        "Restore" to "واپس لائیں",
        "Could not prepare the app file." to "ایپ کی فائل تیار نہیں ہو سکی۔",
        "This app (APK)" to "یہ ایپ (APK)",
        "App lock" to "ایپ لاک",
        "Lock the app with a PIN" to "پن سے ایپ لاک کریں",
        "Change PIN" to "پن بدلیں",
        "Auto-lock after" to "خود لاک ہو",
        "15 seconds" to "15 سیکنڈ بعد",
        "1 minute" to "1 منٹ بعد",
        "5 minutes" to "5 منٹ بعد",
        "30 minutes" to "30 منٹ بعد",
        "Use fingerprint or face" to "فنگر پرنٹ یا چہرہ استعمال کریں",
        "Hide message content in notifications" to "نوٹیفکیشن میں میسیج کا مواد چھپائیں",
        "Block screenshots and hide in recent apps" to "سکرین شاٹ بند کریں اور recent apps میں چھپائیں",
        "Create a PIN" to "پن بنائیں",
        "Confirm your PIN" to "پن کی تصدیق کریں",
        "Enter your PIN" to "اپنا پن لکھیں",
        "Enter your current PIN" to "موجودہ پن لکھیں",
        "Use 4 to 6 digits" to "4 سے 6 ہندسے استعمال کریں",
        "Use at least 4 digits" to "کم از کم 4 ہندسے رکھیں",
        "PINs do not match" to "پن آپس میں نہیں ملتے",
        "Wrong PIN" to "غلط پن",
        "Too many tries. Wait 30 seconds." to "بہت زیادہ کوششیں۔ 30 سیکنڈ انتظار کریں۔",
        "PIN changed" to "پن بدل گیا",
        "Unlock BT Chat" to "BT Chat کھولیں",
        "Use PIN" to "پن استعمال کریں",
        "Use fingerprint" to "فنگر پرنٹ استعمال کریں",
        "OK" to "ٹھیک ہے",
        "Mesh network" to "مَیش نیٹ ورک",
        "Messages can hop through other phones to reach people who are out of range. Everything is end-to-end encrypted, so phones in the middle cannot read it." to "میسیج دوسرے فونز کے ذریعے آگے جا کر ان لوگوں تک پہنچ سکتے ہیں جو رینج سے باہر ہیں۔ سب کچھ شروع سے آخر تک انکرپٹ ہوتا ہے، اس لیے بیچ والے فون اسے پڑھ نہیں سکتے۔",
        "Help the network by relaying for others" to "دوسروں کے میسیج آگے بھیج کر نیٹ ورک کی مدد کریں",
        "Tower mode (spare phone, keep it plugged in)" to "ٹاور موڈ (فالتو فون، چارجر پر لگا رہنے دیں)",
        "In the network now" to "ابھی نیٹ ورک میں",
        "People in the network" to "نیٹ ورک میں موجود لوگ",
        "Nobody new in the network right now." to "ابھی نیٹ ورک میں کوئی نیا شخص نہیں۔",
        "hops" to "پڑاؤ",
        "online via network" to "نیٹ ورک کے ذریعے آن لائن",
        "Security code" to "سیکیورٹی کوڈ",
        "Reset security code" to "سیکیورٹی کوڈ ری سیٹ کریں",
        "Compare this code with your contact in person. If it matches, nobody is listening in between." to "یہ کوڈ اپنے رابطے کے ساتھ آمنے سامنے ملائیں۔ اگر مل جائے تو بیچ میں کوئی نہیں سن رہا۔",
        "Security code reset. It will be saved again when you next connect." to "سیکیورٹی کوڈ ری سیٹ ہو گیا۔ اگلی بار جڑنے پر دوبارہ محفوظ ہو جائے گا۔",
        "Calls need a direct Bluetooth connection." to "کال کے لیے براہِ راست بلوٹوتھ کنکشن چاہیے۔",
        "Tower mode" to "ٹاور موڈ",
        "Relaying" to "آگے بھیج رہا ہے",
        "Your ID" to "آپ کی ID",
        "Add a friend by the ID shown on their phone (Me tab). Keep BT Chat open on both phones." to "دوست کے فون پر (Me ٹیب میں) نظر آنے والی ID سے اسے شامل کریں۔ دونوں فونز پر BT Chat کھلی رکھیں۔",
        "Friend's ID" to "دوست کی ID",
        "Add" to "شامل کریں",
        "Enter the 8-digit ID shown on the other phone." to "دوسرے فون پر نظر آنے والی 8 ہندسوں کی ID لکھیں۔",
        "That is your own ID." to "یہ آپ کی اپنی ID ہے۔",
        "Added. Keep BT Chat open on both phones; connecting..." to "شامل ہو گیا۔ دونوں فونز پر BT Chat کھلی رکھیں؛ جڑ رہا ہے...",
        "Searching for this phone..." to "یہ فون ڈھونڈ رہا ہے...",
        "Video calling..." to "ویڈیو کال ہو رہی ہے...",
        "Incoming video call" to "ویڈیو کال آ رہی ہے",
        "Camera" to "کیمرہ",
        "Camera on" to "کیمرہ آن",
        "Flip" to "پلٹیں",
        "Could not start the camera." to "کیمرہ شروع نہیں ہو سکا۔",
        "FSA AI understands text messages only." to "FSA AI صرف ٹیکسٹ میسیج سمجھتا ہے۔",
        "FSA AI is a chat assistant. Type to talk to it." to "FSA AI ایک چیٹ اسسٹنٹ ہے۔ اس سے بات کرنے کے لیے لکھیں۔",
        "Offline assistant" to "آف لائن اسسٹنٹ",
        "Teach FSA AI" to "FSA AI کو سکھائیں",
        "Teach from a file" to "فائل سے سکھائیں",
        "Teach one answer" to "ایک جواب سکھائیں",
        "Question" to "سوال",
        "Answer" to "جواب",
        "Learned" to "سیکھا",
        "Picture" to "تصویر",
        "Reading the file..." to "فائل پڑھ رہا ہے...",
        "Could not read this file." to "یہ فائل پڑھی نہیں جا سکی۔",
        "Help" to "مدد",
        "Draw a sunset over the sea" to "سمندر پر غروبِ آفتاب بناؤ",
        "What time is it" to "کیا وقت ہوا ہے",
        "How do I add a friend" to "دوست کیسے شامل کروں",
        "Tell me a joke" to "لطیفہ سناؤ",
        "Capital of Pakistan" to "پاکستان کا دارالحکومت",
        "15% of 200" to "200 کا 15%",
        "Join the BT Chat network" to "BT Chat نیٹ ورک میں شامل ہوں",
        "BT Chat connects to nearby phones automatically and passes encrypted messages between phones that are out of range. Your phone cannot read them. You can turn this off anytime in Me \u2192 Mesh network." to "BT Chat قریبی فونز سے خود جڑتی ہے اور رینج سے باہر فونز کے درمیان انکرپٹڈ میسیج آگے پہنچاتی ہے۔ آپ کا فون انہیں پڑھ نہیں سکتا۔ آپ اسے کسی بھی وقت Me \u2192 مَیش نیٹ ورک میں بند کر سکتے ہیں۔"
    )
}
