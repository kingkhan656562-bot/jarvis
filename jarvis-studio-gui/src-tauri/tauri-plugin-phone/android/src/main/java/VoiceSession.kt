package com.jarvis.phone

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** What one spoken line in an active session means. Pure, no Android. */
sealed class SessionCommand {
    object Off : SessionCommand()
    object Stop : SessionCommand()
    object Next : SessionCommand()
    object Previous : SessionCommand()
    object Back : SessionCommand()
    object Home : SessionCommand()
    class Open(val app: String) : SessionCommand()
    class Task(val goal: String) : SessionCommand()
    object Ignore : SessionCommand()

    companion object {
        private val WAKE = Regex(
            "(?:\\b(?:hey|hi|hay|hei|ay|eh|kay|ok(?:ay)?|hello|yo)\\b[\\s,.!-]*(?:j|ch|tr)[ae]r?v[aeiu]s\\b" +
                "|(?:हे|है|हाय|हेलो|ओके)[\\s,.!-]*(?:जार्विस|जारविस))",
            RegexOption.IGNORE_CASE,
        )
        private val NAME = Regex("^\\W*(?:jarvis|jervis|javis)\\b", RegexOption.IGNORE_CASE)
        private val OFF = Regex("(?:code|कोड|কোড)[\\s-]*(?:10|ten|टेन|১০|টেন)")
        private val STOP = Regex("stop|ruko|ruk jao|bas|cancel|रुको|बस")
        private val NEXT = Regex(
            "(?:scroll(?: down| karo| kar| it)?|next(?: reel| video)?|agla|neeche(?: karo)?|स्क्रॉल(?: करो)?|अगला|नीचे)",
        )
        private val PREVIOUS = Regex(
            "(?:scroll (?:up|back)|previous(?: reel| video)?|pichla|pichhla|upar(?: karo)?|पिछला|ऊपर)",
        )
        private val BACK = Regex("(?:go )?back|peeche(?: jao)?|wapas(?: jao)?|पीछे|वापस")
        private val HOME = Regex("(?:go )?home|home screen|होम")
        private val OPEN = Regex("(?:open (.+)|(.+?) (?:kholo|khol do|open karo|open kar do|खोलो))")
        /** A free task needs one of these, so that nearby talk never drives the phone. */
        private val ACTION = Regex(
            "(?<![\\p{L}])(?:open|send|message|massage|msg|sms|whatsapp|call|dial|search|play|pause|like|comment|" +
                "share|post|story|selfie|photo|camera|set|alarm|timer|turn|switch|type|write|reply|follow|" +
                "kholo|khol|bhejo|bhej|likho|chalao|chala|lagao|laga|dhundo|band karo|chalu karo|on karo|off karo|" +
                "खोलो|भेजो|भेज|मैसेज|कॉल|लगाओ|चलाओ|लिखो)(?![\\p{L}])",
        )
        /** What a recogniser invents out of noise. */
        private val NOISE = setOf("thank you", "thanks", "thanks for watching", "you", "bye", "okay boss", "yes boss")

        /** The command after "Hey Jarvis", "" for the name alone, null when it wasn't said. */
        fun afterWake(text: String): String? {
            // The on-device model already heard the phrase, so a leading bare name is enough.
            val last = WAKE.findAll(text).lastOrNull() ?: NAME.find(text) ?: return null
            return text.substring(last.range.last + 1).trim(' ', ',', '.', '!', '?', ':', ';', '-', '।')
        }

        /** [mediaPlaying]: the phone's own video is in the microphone too, so a free task
         *  counts only when the line starts with "Jarvis". */
        fun parse(text: String, mediaPlaying: Boolean): SessionCommand {
            val said = text.trim().trim('.', '!', '?', ',', '।').lowercase()
            val named = said.startsWith("jarvis")
            val t = said.removePrefix("jarvis").trim(' ', ',', '.')
            return when {
                t.isEmpty() || t in NOISE -> Ignore
                OFF.matches(t) -> Off
                STOP.matches(t) -> Stop
                PREVIOUS.matches(t) -> Previous
                NEXT.matches(t) -> Next
                BACK.matches(t) -> Back
                HOME.matches(t) -> Home
                else -> {
                    val open = OPEN.matchEntire(t)
                    val app = open?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }.orEmpty()
                    when {
                        app.isNotEmpty() && app.split(' ').size <= 3 -> Open(app)
                        mediaPlaying && !named -> Ignore
                        t.split(Regex("\\s+")).size >= 2 && (named || ACTION.containsMatchIn(t)) -> Task(text.trim())
                        else -> Ignore
                    }
                }
            }
        }
    }
}

/**
 * "Active mode": after "Hey Jarvis" every spoken line is a command, without the wake word,
 * until "CODE 10". It runs in the wake-word service, so it works on any screen while the
 * WebView sleeps. It says "Okay Boss" for the first command and is silent after that.
 * A phone task it starts keeps the operator's own rules: sends and payments still ask.
 */
object VoiceSession {
    private const val TAG = "VoiceSession"

    @Volatile var active = false
        private set

    /** Until then the microphone is hearing JARVIS's own voice. */
    @Volatile var deafUntil = 0L
        private set

    private var acknowledged = false
    @Volatile private var taskId: String? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inOrder = Mutex()

    fun prepare(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch { OfflineSpeech.load(app) }
        if (tts == null) {
            tts = TextToSpeech(ctx.applicationContext) { ttsReady = it == TextToSpeech.SUCCESS }
        }
    }

    fun release() {
        active = false
        tts?.shutdown()
        tts = null
        ttsReady = false
    }

    /** One recorded clip: the wake itself (not yet active), or a line said while active. */
    fun hear(ctx: Context, audio: ShortArray, inSession: Boolean) {
        val app = ctx.applicationContext
        scope.launch {
            inOrder.withLock {
                try {
                    DebugPanel.log("4. Samajh raha hun")
                    val start = System.currentTimeMillis()
                    val (heard, by) = recognise(app, audio, inSession)
                    DebugPanel.log("5. $by ${(System.currentTimeMillis() - start) / 1000}s: \"$heard\"")
                    handle(app, heard, inSession)
                } catch (e: Exception) {
                    Log.w(TAG, "command failed: ${e.message}")
                    show(app, "Jarvis error: ${e.message}")
                    fail()
                }
            }
        }
    }

    /**
     * The phone first. Only a line it can't act on by itself (a message, a call: names need
     * the better ear) goes to Groq, and the phone's text stands when Groq refuses.
     */
    private fun recognise(ctx: Context, audio: ShortArray, inSession: Boolean): Pair<String, String> {
        val local = OfflineSpeech.transcribe(ctx, audio) ?: return transcribe(ctx, audio) to "Groq"
        val free = local to "PHONE (free)"
        val named = SessionCommand.afterWake(local)
        val words = local.split(' ').count { it.isNotEmpty() }
        // The wake model already heard "Hey Jarvis"; a short clip it spells oddly is just that.
        if (!inSession && named == null && words in 1..3) return "hey jarvis" to "PHONE (free)"
        val line = named ?: local
        val command = SessionCommand.parse(line, false)
        val simple = command !is SessionCommand.Task && command != SessionCommand.Ignore
        if (simple || line.split(' ').count { it.isNotEmpty() } < 2) return free
        return try {
            transcribe(ctx, audio) to "Groq"
        } catch (e: Exception) {
            DebugPanel.log("Groq nahi chala: ${e.message}")
            free
        }
    }

    private suspend fun handle(ctx: Context, heard: String, inSession: Boolean) {
        val line = if (inSession) {
            if (!active) return
            heard
        } else {
            val after = SessionCommand.afterWake(heard)
                ?: return show(ctx, "Suna: \"$heard\" (Hey Jarvis nahi mila)")
            active = true
            acknowledged = false
            if (after.isEmpty()) return say("Yes Boss")
            after
        }
        show(ctx, "Suna: $line")
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // The words that woke JARVIS were meant for it, whatever is playing.
        // "Hey Jarvis ..." or "Jarvis ..." is meant for JARVIS whatever is playing.
        val afterName = if (inSession) SessionCommand.afterWake(line) else null
        val command = SessionCommand.parse(afterName ?: line, inSession && afterName == null && audio.isMusicActive)
        DebugPanel.log("6. Samjha: ${command.javaClass.simpleName}")
        if (command == SessionCommand.Ignore) return
        if (command == SessionCommand.Off) {
            active = false
            stopTask(ctx)
            return tone(ToneGenerator.TONE_PROP_ACK)
        }
        if (!acknowledged) {
            acknowledged = true
            say("Okay Boss")
        }
        val svc = JarvisAccessibilityService.instance
            ?: return fail(ctx, "Accessibility band hai. Settings mein Jarvis on karo.")
        when (command) {
            SessionCommand.Next -> onMain { svc.flick(true) }
            SessionCommand.Previous -> onMain { svc.flick(false) }
            SessionCommand.Back -> onMain { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
            SessionCommand.Home -> onMain { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
            SessionCommand.Stop -> stopTask(ctx)
            is SessionCommand.Open -> if (!launchApp(svc, command.app)) startTask(ctx, afterName ?: line)
            is SessionCommand.Task -> startTask(ctx, command.goal)
            else -> Unit
        }
    }

    private suspend fun startTask(ctx: Context, goal: String) {
        val routes = ModelPlan.routes(ctx).map { it.second }
        if (routes.isEmpty()) return fail(ctx, "AI model set nahi. Jarvis ek baar kholo, phir Home dabao.")
        // A new command replaces the one still running.
        stopTask(ctx)
        var waited = 0
        while (NativeOperator.isRunning() && waited++ < 30) delay(100)
        if (NativeOperator.isRunning() || WorkflowRunner.isRunning() || DemoRecorder.active) {
            return fail(ctx, "Pichla kaam abhi band nahi hua. Dobara bolo.")
        }
        val dao = AutonomyTaskDatabase.get(ctx).tasks()
        val id = "voice-" + UUID.randomUUID().toString().replace("-", "").take(24)
        val risk = taskRisk(goal, "change", java.util.Locale.getDefault().language)
        val begun = dao.begin(
            AutonomyTaskEntity(
                taskId = id,
                goal = goal.take(200),
                state = "planning",
                risk = risk,
                deadlineAtMs = System.currentTimeMillis() + 10 * 60_000L,
                idempotencyKey = id,
                sourceDeviceId = "native-voice-session",
                retryBudget = 0,
            ),
        )
        if (!begun.created) return fail()
        taskId = id
        val error = NativeOperator.start(
            ctx, dao, id, goal, preAuthorizedR2 = false, goalRisk = risk, routes = routes, stayInApp = true,
        )
        DebugPanel.log(if (error == null) "7. Kaam shuru kiya" else "7. Kaam shuru nahi hua: $error")
        if (error != null) {
            dao.finishWithoutSuccess(id, "failed", "operator_busy", System.currentTimeMillis())
            fail()
        }
    }

    private suspend fun stopTask(ctx: Context) {
        val id = taskId ?: return
        taskId = null
        if (AutonomyTaskDatabase.get(ctx).tasks().cancel(id, System.currentTimeMillis()) == 1) {
            JarvisAccessibilityService.instance?.cancelAllActions()
        }
    }

    /** Groq Whisper with the user's own key; the next key when one is refused. */
    private fun transcribe(ctx: Context, audio: ShortArray): String {
        val keys = ModelPlan.splitKeys(SecureSecretStore(ctx).get("groqKey"))
        require(keys.isNotEmpty()) { "no Groq key" }
        val wav = pcm16Wav(audio, 16_000)
        var status = 0
        for (key in keys) {
            val boundary = "jarvis" + UUID.randomUUID().toString().replace("-", "")
            val c = URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"
                c.connectTimeout = 8_000
                c.readTimeout = 15_000
                c.doOutput = true
                c.setRequestProperty("Authorization", "Bearer $key")
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                c.outputStream.use { out ->
                    fun field(name: String, value: String) = out.write(
                        "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray(),
                    )
                    field("model", "whisper-large-v3-turbo")
                    field("temperature", "0")
                    // Latin letters: the commands are matched as English or Hinglish.
                    field("language", "en")
                    field("prompt", "Jarvis, ek voice command hai.")
                    out.write(
                        ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"c.wav\"\r\n" +
                            "Content-Type: audio/wav\r\n\r\n").toByteArray(),
                    )
                    out.write(wav)
                    out.write("\r\n--$boundary--\r\n".toByteArray())
                }
                status = c.responseCode
                if (status == 200) {
                    return JSONObject(c.inputStream.bufferedReader().readText()).optString("text").trim()
                }
            } finally {
                c.disconnect()
            }
        }
        error("speech recognition failed ($status)")
    }

    private fun say(text: String) {
        deafUntil = System.currentTimeMillis() + 1_500L
        if (ttsReady) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "session") else tone(ToneGenerator.TONE_PROP_ACK)
    }

    private fun fail() = tone(ToneGenerator.TONE_PROP_NACK)

    private fun fail(ctx: Context, why: String) {
        show(ctx, why)
        fail()
    }

    /** What was heard, or why nothing happened, on whatever screen is showing. */
    private fun show(ctx: Context, text: String) {
        DebugPanel.log(text)
    }

    private fun tone(kind: Int) {
        try {
            val t = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
            t.startTone(kind, 200)
            Handler(Looper.getMainLooper()).postDelayed({ t.release() }, 400)
        } catch (_: Exception) {
        }
    }

    private fun onMain(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post { block() }
    }
}
