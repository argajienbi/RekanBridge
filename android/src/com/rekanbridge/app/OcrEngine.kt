package com.rekanbridge.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Perception fallback (PROTOCOL-V3.md §7): ML Kit Text Recognition
 * Latin OCR (model bundled in the APK) and two-stage NCC template
 * matching. Explicit command only; blocked apps are rejected by the
 * caller (Executor) before reaching here. ML Kit init failure ->
 * ocr_unavailable.
 */
object OcrEngine {

    @Volatile private var recognizer: TextRecognizer? = null
    @Volatile private var initFailed: Boolean = false

    private fun recognizer(): TextRecognizer {
        recognizer?.let { return it }
        if (initFailed) throw CmdException("ocr_unavailable", "ML Kit failed to initialize earlier")
        return try {
            val r = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            recognizer = r
            r
        } catch (t: Throwable) {
            initFailed = true
            throw CmdException("ocr_unavailable", "ML Kit failed to initialize: ${t.message}")
        }
    }

    data class OcrLine(val text: String, val l: Int, val t: Int, val r: Int, val b: Int)

    /** OCR a screen region (default full screen). Bounds in real screen coordinates. */
    fun ocrLines(a11y: BridgeAccessibilityService, x: Int?, y: Int?, w: Int?, h: Int?): Pair<List<OcrLine>, Long> {
        val t0 = System.currentTimeMillis()
        val bmp = a11y.captureRegionBitmap(x, y, w, h)
        val ox = x ?: 0
        val oy = y ?: 0
        try {
            val image = InputImage.fromBitmap(bmp, 0)
            val task = recognizer().process(image)
            val result = try {
                Tasks.await(task, 30, TimeUnit.SECONDS)
            } catch (t: Throwable) {
                throw CmdException("ocr_unavailable", "ML Kit OCR failed: ${t.message}")
            }
            val lines = ArrayList<OcrLine>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val text = line.text.trim()
                    if (text.isEmpty()) continue
                    lines.add(
                        OcrLine(
                            text,
                            box.left + ox, box.top + oy,
                            box.right + ox, box.bottom + oy
                        )
                    )
                }
            }
            return lines to (System.currentTimeMillis() - t0)
        } finally {
            bmp.recycle()
        }
    }

    fun ocrCommand(a11y: BridgeAccessibilityService, args: JSONObject): JSONObject {
        val x = if (args.has("x")) args.optInt("x") else null
        val y = if (args.has("y")) args.optInt("y") else null
        val w = if (args.has("w")) args.optInt("w") else null
        val h = if (args.has("h")) args.optInt("h") else null
        val (lines, ms) = ocrLines(a11y, x, y, w, h)
        val arr = JSONArray()
        for (ln in lines) {
            arr.put(
                JSONObject()
                    .put("t", ln.text)
                    .put("b", JSONArray().put(ln.l).put(ln.t).put(ln.r).put(ln.b))
            )
        }
        val region = JSONArray()
            .put(x ?: 0).put(y ?: 0)
            .put(w ?: a11y.screenWidth()).put(h ?: a11y.screenHeight())
        return JSONObject().put("lines", arr).put("ms", ms).put("region", region)
    }

    private fun toGray(bmp: Bitmap): IntArray {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val gray = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = (r * 299 + g * 587 + b * 114) / 1000
        }
        return gray
    }

    fun templateCommand(a11y: BridgeAccessibilityService, args: JSONObject): JSONObject {
        val tplB64 = args.optString("tpl_b64")
        if (tplB64.isEmpty()) throw CmdException("internal", "template needs tpl_b64")
        val tplBytes = try {
            Crypto.b64d(tplB64)
        } catch (e: Exception) {
            throw CmdException("internal", "tpl_b64 is not valid: ${e.message}")
        }
        val tplBmp = BitmapFactory.decodeByteArray(tplBytes, 0, tplBytes.size)
            ?: throw CmdException("internal", "tpl_b64 is not a readable image")
        val x = if (args.has("x")) args.optInt("x") else null
        val y = if (args.has("y")) args.optInt("y") else null
        val w = if (args.has("w")) args.optInt("w") else null
        val h = if (args.has("h")) args.optInt("h") else null
        val screen = a11y.captureRegionBitmap(x, y, w, h)
        try {
            val result = TemplateMatch.find(
                toGray(screen), screen.width, screen.height,
                toGray(tplBmp), tplBmp.width, tplBmp.height
            )
            val ox = x ?: 0
            val oy = y ?: 0
            return JSONObject()
                .put("found", result.found)
                .put("score", result.score)
                .put(
                    "b", JSONArray()
                        .put(result.l + ox).put(result.t + oy)
                        .put(result.r + ox).put(result.b + oy)
                )
        } finally {
            screen.recycle()
            tplBmp.recycle()
        }
    }
}
