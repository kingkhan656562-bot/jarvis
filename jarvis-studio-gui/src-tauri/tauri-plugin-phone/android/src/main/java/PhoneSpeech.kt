package com.jarvis.phone

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The phone's own speech recogniser, fed the clip we already recorded (Android 13+), so a
 * command costs no API quota. null = it can't do the job here; the caller uses Groq.
 */
object PhoneSpeech {
    /** Once it has heard something, its "no match" is trusted as silence. */
    @Volatile private var proven = false

    suspend fun transcribe(ctx: Context, audio: ShortArray): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
            attempt(ctx, audio, onDevice = true)?.let { return it }
        }
        if (SpeechRecognizer.isRecognitionAvailable(ctx)) return attempt(ctx, audio, onDevice = false)
        return null
    }

    private suspend fun attempt(ctx: Context, audio: ShortArray, onDevice: Boolean): String? = coroutineScope {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@coroutineScope null
        val pipe = ParcelFileDescriptor.createPipe()
        val result = CompletableDeferred<String?>()
        var recognizer: SpeechRecognizer? = null
        try {
            withContext(Dispatchers.Main) {
                val r = if (onDevice) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(ctx)
                }
                recognizer = r
                r.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!text.isNullOrBlank()) proven = true
                        result.complete(text.orEmpty())
                    }

                    override fun onError(error: Int) {
                        val silence = error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        if (!(silence && proven)) DebugPanel.log("Phone recognition error $error")
                        result.complete(if (silence && proven) "" else null)
                    }

                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                r.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000),
                )
            }
            val writer = launch(Dispatchers.IO) {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                        // A little silence after the words tells the recogniser they are over.
                        val bytes = ByteBuffer.allocate((audio.size + 8_000) * 2).order(ByteOrder.LITTLE_ENDIAN)
                        for (s in audio) bytes.putShort(s)
                        out.write(bytes.array())
                    }
                } catch (_: Exception) {
                }
            }
            val text = withTimeoutOrNull(8_000L) { result.await() }
            // Closing the read end frees a writer the recogniser never drained.
            pipe[0].close()
            writer.join()
            text
        } catch (e: Exception) {
            DebugPanel.log("Phone recognition: ${e.message}")
            null
        } finally {
            runCatching { pipe[0].close() }
            runCatching { pipe[1].close() }
            withContext(Dispatchers.Main) { recognizer?.destroy() }
        }
    }
}
