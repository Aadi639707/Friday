package com.friday

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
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

    private val REQ_SPEECH = 1
    private var tts: TextToSpeech? = null
    private lateinit var statusView: TextView
    private lateinit var keyBox: EditText
    private val prefs by lazy { getSharedPreferences("friday", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.forLanguageTag("en-IN")
            }
        }

        keyBox = EditText(this).apply {
            hint = "Groq API key yahan paste karo"
            setText(prefs.getString("key", ""))
        }
        statusView = TextView(this).apply { text = "Ready" }

        val saveBtn = Button(this).apply {
            text = "Key save karo"
            setOnClickListener {
                prefs.edit().putString("key", keyBox.text.toString().trim()).apply()
                say("Key save ho gayi")
            }
        }
        val talkBtn = Button(this).apply {
            text = "Friday, bolo"
            setOnClickListener { listen() }
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)
            addView(keyBox)
            addView(saveBtn)
            addView(talkBtn)
            addView(statusView)
        })
    }

    private fun say(text: String) {
        statusView.text = text
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "friday")
    }

    private fun listen() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Friday, bolo...")
        }
        try {
            startActivityForResult(intent, REQ_SPEECH)
        } catch (e: Exception) {
            say("Speech recognition chalu nahi hai. Google app check karo.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SPEECH && resultCode == RESULT_OK) {
            val heard = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
            statusView.text = "Aapne bola: $heard"
            ask(heard)
        }
    }

    private fun ask(userText: String) {
        val key = prefs.getString("key", "") ?: ""
        if (key.isEmpty()) {
            say("Pehle Groq key save karo")
            return
        }
        Thread {
            try {
                val json = callGroq(key, userText)
                runOnUiThread { handle(json) }
            } catch (e: Exception) {
                runOnUiThread { say("Error: ${e.message}") }
            }
        }.start()
    }

    private fun callGroq(key: String, userText: String): JSONObject {
        val system = """
            You are Friday, a voice assistant on an Android phone.
            The user speaks Hinglish. Reply ONLY with a JSON object, no extra text.
            Formats:
            {"action":"open_app","app":"<app name>","reply":"<short Hinglish reply>"}
            {"action":"flashlight","state":"on" or "off","reply":"<short Hinglish reply>"}
            {"action":"none","reply":"<short Hinglish answer>"}
            Use "none" for normal questions. Keep replies short.
        """.trimIndent()

        val body = JSONObject().apply {
            put("model", "llama-3.3-70b-versatile")
            put("temperature", 0.2)
            put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", userText)))
        }

        val conn = URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toString().toByteArray()) }

        val code = conn.responseCode
        val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText() ?: ""
        if (code !in 200..299) throw Exception("HTTP $code: $resp")

        val content = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content")
        return JSONObject(content.substring(content.indexOf('{'), content.lastIndexOf('}') + 1))
    }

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
        tts?.shutdown()
        super.onDestroy()
    }
}
