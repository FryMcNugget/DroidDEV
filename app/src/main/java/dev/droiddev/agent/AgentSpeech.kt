package dev.droiddev.agent

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Reads the agent's replies aloud when the user turned it on. */
object AgentSpeech {
    private const val KEY = "speak_replies"
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    var enabled by mutableStateOf(false)
        private set

    fun load(context: Context) {
        enabled = AgentHost.prefs(context).getBoolean(KEY, false)
    }

    fun choose(context: Context, on: Boolean) {
        enabled = on
        AgentHost.prefs(context).edit().putBoolean(KEY, on).apply()
        if (!on) stop()
    }

    fun say(context: Context, reply: String) {
        if (!enabled) return
        val text = spoken(reply).takeIf { it.isNotBlank() } ?: return
        val engine = tts
        if (engine != null && ready) {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
            return
        }
        pending = text
        if (engine == null) tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) pending?.let { tts?.speak(it, TextToSpeech.QUEUE_FLUSH, null, "reply") }
            pending = null
        }
    }

    fun stop() {
        tts?.stop()
    }

    /** Markdown read as prose: code blocks are skipped, and marks and link targets are dropped. */
    internal fun spoken(markdown: String): String = markdown
        .replace(Regex("(?s)```.*?```"), " ")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("[*_#>|]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(3000)
}
