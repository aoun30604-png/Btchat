package com.aoun.btchat

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.OrtUtil
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import org.json.JSONObject
import java.io.File
import java.nio.DoubleBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.Random

/** Small offline picture engine: CLIP tokenizer + text encoder + UNet loop (Euler) + VAE decoder, all through ONNX Runtime. */
object OnnxSd {
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    private fun findModel(root: File, word: String): File? =
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".onnx") && it.path.removePrefix(root.path).contains(word) }
            .sortedBy { it.name }.firstOrNull()

    private fun floatTensor(ti: TensorInfo, data: FloatArray, shape: LongArray): OnnxTensor {
        if (ti.type == OnnxJavaType.FLOAT16) {
            val bb = java.nio.ByteBuffer.allocateDirect(data.size * 2).order(java.nio.ByteOrder.nativeOrder())
            for (v in data) bb.putShort(OrtUtil.floatToFp16(v))
            bb.rewind()
            return OnnxTensor.createTensor(env, bb, shape, OnnxJavaType.FLOAT16)
        }
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
    }

    private fun open(f: File): OrtSession {
        val o = OrtSession.SessionOptions()
        o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
        o.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 6))
        o.setMemoryPatternOptimization(false)
        return env.createSession(f.absolutePath, o)
    }

    private fun floats(t: OnnxTensor): FloatArray {
        val fb = t.floatBuffer
        val a = FloatArray(fb.remaining())
        fb.get(a)
        return a
    }

    private fun firstFloatOut(res: OrtSession.Result, rank: Int): FloatArray {
        for (i in 0 until res.size()) {
            val v = res.get(i)
            if (v is OnnxTensor && v.info.shape.size == rank) return floats(v)
        }
        throw IllegalStateException("Model output not found")
    }

    private fun encodeText(sess: OrtSession, ids: IntArray): FloatArray {
        val name = sess.inputNames.first()
        val ti = sess.inputInfo[name]!!.info as TensorInfo
        val shape = longArrayOf(1, ids.size.toLong())
        val t = if (ti.type == OnnxJavaType.INT64)
            OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() }), shape)
        else OnnxTensor.createTensor(env, IntBuffer.wrap(ids), shape)
        val res = sess.run(mapOf(name to t))
        val out = firstFloatOut(res, 3)
        res.close()
        t.close()
        return out
    }

    fun generate(dir: String, prompt: String, steps: Int, seed: Int): Bitmap {
        val root = File(dir)
        val vocabFile = root.walkTopDown().firstOrNull { it.isFile && it.name == "vocab.json" } ?: throw IllegalStateException("tokenizer vocab missing")
        val mergesFile = root.walkTopDown().firstOrNull { it.isFile && it.name == "merges.txt" } ?: throw IllegalStateException("tokenizer merges missing")
        val tok = ClipTokenizer(vocabFile, mergesFile)
        val ids = tok.encode(prompt)
        val uids = tok.encode("blurry, low quality, distorted, ugly")

        val teFile = findModel(root, "text_encoder") ?: throw IllegalStateException("text_encoder model missing")
        val unetFile = findModel(root, "unet") ?: throw IllegalStateException("unet model missing")
        val vaeFile = findModel(root, "decoder") ?: throw IllegalStateException("decoder model missing")

        val te = open(teFile)
        val cond = encodeText(te, ids)
        val uncond = encodeText(te, uids)
        te.close()
        System.gc()

        val unet = open(unetFile)
        var sampleName = ""
        var hiddenName = ""
        var timeName = ""
        var timeInfo: TensorInfo? = null
        var sampleInfo: TensorInfo? = null
        var hiddenInfo: TensorInfo? = null
        var lh = 64
        var lw = 64
        for (n in unet.inputNames) {
            val ti = unet.inputInfo[n]!!.info as TensorInfo
            when (ti.shape.size) {
                4 -> {
                    sampleName = n
                    sampleInfo = ti
                    if (ti.shape[2] > 0) lh = ti.shape[2].toInt()
                    if (ti.shape[3] > 0) lw = ti.shape[3].toInt()
                }
                3 -> {
                    hiddenName = n
                    hiddenInfo = ti
                }
                else -> if (timeName.isEmpty()) {
                    timeName = n
                    timeInfo = ti
                }
            }
        }
        val tInfo = timeInfo
        val sInfo = sampleInfo
        val hInfo = hiddenInfo
        if (sampleName.isEmpty() || hiddenName.isEmpty() || tInfo == null || sInfo == null || hInfo == null) throw IllegalStateException("Unexpected unet inputs")
        val tShape = if (tInfo.shape.isEmpty()) LongArray(0) else longArrayOf(1)
        val sampleShape = longArrayOf(1, 4, lh.toLong(), lw.toLong())
        val hiddenShape = longArrayOf(1, 77, (cond.size / 77).toLong())

        fun unetRun(sample: FloatArray, hidden: FloatArray, t: Double): FloatArray {
            val s = floatTensor(sInfo, sample, sampleShape)
            val h = floatTensor(hInfo, hidden, hiddenShape)
            val tt = when (tInfo.type) {
                OnnxJavaType.INT64 -> OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(t.toLong())), tShape)
                OnnxJavaType.INT32 -> OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(t.toInt())), tShape)
                OnnxJavaType.DOUBLE -> OnnxTensor.createTensor(env, DoubleBuffer.wrap(doubleArrayOf(t)), tShape)
                else -> OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(t.toFloat())), tShape)
            }
            val res = unet.run(mapOf(sampleName to s, hiddenName to h, timeName to tt))
            val out = firstFloatOut(res, 4)
            res.close()
            s.close()
            h.close()
            tt.close()
            return out
        }

        val n = steps.coerceIn(4, 40)
        val ac = DoubleArray(1000)
        var cum = 1.0
        val b0 = Math.sqrt(0.00085)
        val b1 = Math.sqrt(0.012)
        for (i in 0 until 1000) {
            val sb = b0 + (b1 - b0) * i / 999.0
            cum *= (1.0 - sb * sb)
            ac[i] = cum
        }
        val sigFull = DoubleArray(1000) { Math.sqrt((1.0 - ac[it]) / ac[it]) }
        val sig = DoubleArray(n + 1)
        val ts = DoubleArray(n) { 999.0 * (1.0 - it.toDouble() / (n - 1)) }
        for (k in 0 until n) {
            val lo = Math.floor(ts[k]).toInt().coerceIn(0, 998)
            val fr = ts[k] - lo
            sig[k] = sigFull[lo] * (1 - fr) + sigFull[lo + 1] * fr
        }
        sig[n] = 0.0

        val rnd = Random(seed.toLong())
        val x = FloatArray(4 * lh * lw) { (rnd.nextGaussian() * sig[0]).toFloat() }
        val guidance = 7.5f
        for (k in 0 until n) {
            val sg = sig[k]
            val c = (1.0 / Math.sqrt(sg * sg + 1.0)).toFloat()
            val inp = FloatArray(x.size) { x[it] * c }
            val eu = unetRun(inp, uncond, ts[k])
            val ec = unetRun(inp, cond, ts[k])
            val dt = (sig[k + 1] - sg).toFloat()
            for (i in x.indices) {
                val e = eu[i] + guidance * (ec[i] - eu[i])
                x[i] += e * dt
            }
        }
        unet.close()
        System.gc()

        val vae = open(vaeFile)
        val vn = vae.inputNames.first()
        val vInfo = vae.inputInfo[vn]!!.info as TensorInfo
        val scale = if (vaeFile.name.contains("taesd")) 1.0f else 0.18215f
        val lat = FloatArray(x.size) { x[it] / scale }
        val lt = floatTensor(vInfo, lat, sampleShape)
        val vres = vae.run(mapOf(vn to lt))
        val img = firstFloatOut(vres, 4)
        vres.close()
        lt.close()
        vae.close()

        val w = lw * 8
        val h = lh * 8
        val px = IntArray(w * h)
        val plane = w * h
        var mn = Float.MAX_VALUE
        for (v in img) if (v < mn) mn = v
        val signed = mn < -0.05f
        for (yy in 0 until h) {
            for (xx in 0 until w) {
                val i = yy * w + xx
                val r = ((if (signed) img[i] / 2f + 0.5f else img[i]) * 255f).toInt().coerceIn(0, 255)
                val g = ((if (signed) img[plane + i] / 2f + 0.5f else img[plane + i]) * 255f).toInt().coerceIn(0, 255)
                val b = ((if (signed) img[2 * plane + i] / 2f + 0.5f else img[2 * plane + i]) * 255f).toInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    private class ClipTokenizer(vocabFile: File, mergesFile: File) {
        private val vocab = HashMap<String, Int>()
        private val ranks = HashMap<String, Int>()
        private val b2u = HashMap<Int, Char>()
        private val cache = HashMap<String, List<String>>()
        private val pat = Regex("<\\|startoftext\\|>|<\\|endoftext\\|>|'s|'t|'re|'ve|'m|'ll|'d|[\\p{L}]+|[\\p{N}]|[^\\s\\p{L}\\p{N}]+")

        init {
            val j = JSONObject(vocabFile.readText())
            val it = j.keys()
            while (it.hasNext()) {
                val k = it.next()
                vocab[k] = j.getInt(k)
            }
            val lines = mergesFile.readLines()
            for (i in 1 until lines.size) if (lines[i].isNotBlank()) ranks[lines[i]] = i - 1
            val bs = ArrayList<Int>()
            for (b in 33..126) bs.add(b)
            for (b in 161..172) bs.add(b)
            for (b in 174..255) bs.add(b)
            val cs = ArrayList<Int>(bs)
            var extra = 0
            for (b in 0..255) {
                if (!bs.contains(b)) {
                    bs.add(b)
                    cs.add(256 + extra)
                    extra++
                }
            }
            for (i in bs.indices) b2u[bs[i]] = cs[i].toChar()
        }

        private fun bpe(token: String): List<String> {
            val hit = cache[token]
            if (hit != null) return hit
            var word = ArrayList<String>()
            for (ch in token) word.add(ch.toString())
            if (word.isEmpty()) return word
            word[word.size - 1] = word[word.size - 1] + "</w>"
            while (word.size > 1) {
                var best = Int.MAX_VALUE
                var a = ""
                var b = ""
                for (i in 0 until word.size - 1) {
                    val r = ranks[word[i] + " " + word[i + 1]]
                    if (r != null && r < best) {
                        best = r
                        a = word[i]
                        b = word[i + 1]
                    }
                }
                if (best == Int.MAX_VALUE) break
                val nw = ArrayList<String>()
                var i = 0
                while (i < word.size) {
                    if (i < word.size - 1 && word[i] == a && word[i + 1] == b) {
                        nw.add(a + b)
                        i += 2
                    } else {
                        nw.add(word[i])
                        i++
                    }
                }
                word = nw
            }
            cache[token] = word
            return word
        }

        fun encode(text: String): IntArray {
            val start = vocab["<|startoftext|>"] ?: 49406
            val end = vocab["<|endoftext|>"] ?: 49407
            val out = ArrayList<Int>()
            out.add(start)
            val clean = text.replace(Regex("\\s+"), " ").trim().lowercase()
            for (m in pat.findAll(clean)) {
                val sb = StringBuilder()
                for (b in m.value.toByteArray(Charsets.UTF_8)) sb.append(b2u[b.toInt() and 0xFF] ?: '?')
                for (p in bpe(sb.toString())) {
                    val id = vocab[p]
                    if (id != null) out.add(id)
                }
            }
            while (out.size > 76) out.removeAt(out.size - 1)
            out.add(end)
            while (out.size < 77) out.add(end)
            return out.toIntArray()
        }
    }
}
