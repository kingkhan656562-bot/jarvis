package com.jarvis.phone

import android.content.Context
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * Speech to text on the phone itself (Vosk, Indian English), so short commands cost no API
 * quota. The model is put into assets by the APK workflow; without it this returns null.
 */
object OfflineSpeech {
    private const val DIR = "vosk-en-in"
    private var model: Model? = null

    /** Copies the model out of the APK once and loads it. Slow the first time. */
    @Synchronized
    fun load(ctx: Context): Model? {
        model?.let { return it }
        return try {
            val target = File(ctx.filesDir, DIR)
            val done = File(target, ".complete")
            if (!done.exists()) {
                target.deleteRecursively()
                copy(ctx, DIR, target)
                done.createNewFile()
            }
            Model(target.absolutePath).also {
                model = it
                DebugPanel.log("Offline awaaz model tayyar")
            }
        } catch (e: Throwable) {
            DebugPanel.log("Offline model nahi chala: ${e.message}")
            null
        }
    }

    private fun copy(ctx: Context, asset: String, to: File) {
        val children = ctx.assets.list(asset).orEmpty()
        if (children.isEmpty()) {
            ctx.assets.open(asset).use { input -> to.outputStream().use { input.copyTo(it) } }
        } else {
            to.mkdirs()
            for (name in children) copy(ctx, "$asset/$name", File(to, name))
        }
    }

    fun transcribe(ctx: Context, audio: ShortArray): String? {
        val m = load(ctx) ?: return null
        return try {
            Recognizer(m, 16_000f).use { r ->
                val words = StringBuilder()
                fun add(json: String) = words.append(' ').append(JSONObject(json).optString("text"))
                var at = 0
                while (at < audio.size) {
                    val part = audio.copyOfRange(at, minOf(at + 4_000, audio.size))
                    if (r.acceptWaveForm(part, part.size)) add(r.result)
                    at += part.size
                }
                add(r.finalResult)
                words.toString().trim().replace(Regex("\\s+"), " ")
            }
        } catch (e: Throwable) {
            DebugPanel.log("Offline recognition: ${e.message}")
            null
        }
    }
}
