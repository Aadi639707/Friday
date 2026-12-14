package com.friday

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        private const val PERM_REQ = 101
        private const val WAKE_WORD = "friday"
        private val MODELS = listOf(
            "llama-3.3-70b-versatile",
            "llama-3.1-8b-instant",
            "meta-llama/llama-4-scout-17b-16e-instruct"
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("friday", Context.MODE_PRIVATE) }

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null

    private var resumed = false     // app screen par hai
    private var listening = false   // mic abhi on hai
    private var speaking = false    // Friday abhi bol raha hai
    private var busy = false        // Groq se jawab aa raha hai
    private var awaitingCommand = false
    private var awaitingUntil = 0L

    private lateinit var statusView: TextView
    private lateinit var keyBox: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        keyBox = EditText(this).apply {
            hint = "Groq API key yahan paste karo"
            setText(prefs.getString("key", ""))
        }
        statusView = TextView(this).apply { text = "Starting..." }

        val saveBtn = Button(this).apply {
            text = "Key save karo"
            setOnClickListener {
                prefs.edit().putString("key", keyBox.text.toString().trim()).apply()
                say("Key save ho gayi")
            }
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)
            addView(keyBox)
            addView(saveBtn)
            addView(statusView)
        })

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.forLanguageTag("en-IN")
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { handler.post { onSpeechFinished() } }
                    override fun onError(utteranceId: String?) { handler.post { onSpeechFinished() } }
                })
                ttsReady = true
                if (prefs.getString("key", "").isNullOrEmpty()) {
                    say("Pehle Groq key save karo")
                } else {
                    say("Friday ready hai, bolo")
                }
            }
        }

        askMicPermission()
    }

    private fun askMicPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startListening()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERM_REQ)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERM_REQ) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                startListening()
            } else {
                statusView.text = "Mic permission nahi mili. Settings mein Friday ko Microphone allow karo."
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        startListening()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        stopListening()
    }

    // ---------- Mic loop ----------

    private fun startListening() {
        if (!resumed || listening || speaking || busy) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusView.text = "Phone mein speech service nahi hai. Google app update karo."
            return
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(recognitionListener)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        listening = true
        statusView.text = "Sun raha hoon... \"Friday\" bolo"
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            listening = false
            restartSoon()
        }
    }

    private fun stopListening() {
        if (listening) {
            recognizer?.cancel()
            listening = false
        }
    }

    private fun restartSoon() {
        handler.postDelayed({ startListening() }, 400)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            listening = false
            restartSoon()
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (heard.isNullOrBlank()) restartSoon() else handleHeard(heard)
        }
    }

    private fun handleHeard(raw: String) {
        val text = raw.trim()
        val now = System.currentTimeMillis()
        val hasWake = text.contains(WAKE_WORD, ignoreCase = true)
        val inFollowUp = awaitingCommand && now < awaitingUntil

        if (!hasWake && !inFollowUp) {
            restartSoon()   // Friday ke liye nahi tha, chup chap sunte raho
            return
        }

        awaitingCommand = false
        statusView.text = "Suna: $text"

        val command = text.replace(WAKE_WORD, "", ignoreCase = true)
            .trim(' ', ',', '.', '!', '?')

        if (command.length < 2) {
            // Sirf "Friday" bola, ab agle 15 second mein command ka wait karo
            awaitingCommand = true
            awaitingUntil = System.currentTimeMillis() + 15000
            say("Haan, bolo")
            return
        }
        askGroq(command)
    }

    // ---------- Speaking ----------

    private fun say(text: String) {
        statusView.text = text
        if (!ttsReady) return
        stopListening()
        speaking = true
        val res = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "friday-${System.nanoTime()}")
        if (res == TextToSpeech.ERROR) {
            speaking = false
            restartSoon()
        }
    }

    private fun onSpeechFinished() {
        if (!speaking) return
        speaking = false
        startListening()
    }

    // ---------- Brain (Groq) ----------

    private fun askGroq(command: String) {
        val key = prefs.getString("key", "")?.trim().orEmpty()
        if (key.isEmpty()) {
            say("Pehle app mein Groq key save karo")
            return
        }
        busy = true
        statusView.text = "Soch raha hoon..."
        Thread {
            try {
                val json = callGroq(key, command)
                runOnUiThread {
                    busy = false
                    handle(json)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    say("Kuch problem aayi")
                    statusView.text = "Error: ${e.message}"
                }
            }
        }.start()
    }

    private fun callGroq(key: String, userText: String): JSONObject {
        var lastError = "Koi model nahi chala"
        for (model in MODELS) {
            val (code, resp) = postToGroq(key, model, userText)
            if (code in 200..299) return parseReply(resp)
            lastError = "HTTP $code ($model): ${resp.take(200)}"
            if (code != 404) break   // sirf "model nahi mila" par agla model try karo
        }
        throw Exception(lastError)
    }

    private fun postToGroq(key: String, model: String, userText: String): Pair<Int, String> {
        val system = """
            You are Friday, a voice assistant on an Android phone.
            The user speaks Hinglish. Your reply will be spoken aloud, so keep it short and natural. No symbols or emojis.
            Reply ONLY with one JSON object and nothing else. Formats:
            {"action":"open_app","app":"<app name>","reply":"<short Hinglish reply>"}
            {"action":"flashlight","state":"on" or "off","reply":"<short Hinglish reply>"}
            {"action":"none","reply":"<short Hinglish answer>"}
            Use "none" for normal questions and conversation.
        """.trimIndent()

        val body = JSONObject().apply {
            put("model", model)
            put("temperature", 0.2)
            put("max_tokens", 300)
            put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", userText)))
        }

        val conn = URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toString().toByteArray()) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return code to resp
    }

    private fun parseReply(resp: String): JSONObject {
        val content = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content")
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start < 0 || end <= start) throw Exception("Jawab samajh nahi aaya")
        return JSONObject(content.substring(start, end + 1))
    }

    // ---------- Actions ----------

    private fun handle(json: JSONObject) {
        val reply = json.optString("reply", "Theek hai")
        when (json.optString("action")) {
            "open_app" -> {
                val app = json.optString("app")
                say(if (openApp(app)) reply else "$app app nahi mila")
            }
            "flashlight" -> {
                val ok = setTorch(json.optString("state") == "on")
                say(if (ok) reply else "Flashlight chalu nahi hui")
            }
            else -> say(reply)
        }
    }

    private fun openApp(name: String): Boolean {
        if (name.isBlank()) return false
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = pm.queryIntentActivities(launcher, 0).firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(name.lowercase())
        } ?: return false
        val intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        startActivity(intent)
        return true
    }

    private fun setTorch(on: Boolean): Boolean {
        val cm = getSystemService(CAMERA_SERVICE) as CameraManager
        return try {
            cm.setTorchMode(cm.cameraIdList[0], on)
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}
