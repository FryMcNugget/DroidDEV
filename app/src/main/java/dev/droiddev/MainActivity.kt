package dev.droiddev

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import dev.droiddev.agent.AgentAttachments
import dev.droiddev.agent.AgentDraft
import dev.droiddev.agent.AgentHost
import dev.droiddev.ui.DroidDevApp
import dev.droiddev.ui.DroidDevTheme
import dev.droiddev.ui.Nav

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent { DroidDevTheme { DroidDevApp() } }
        if (savedInstanceState == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    /** Text and files shared from another app go into the chat's draft and attachments. */
    private fun receive(intent: Intent?) {
        intent ?: return
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = if (intent.action == Intent.ACTION_SEND) listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        val text = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getStringExtra(Intent.EXTRA_TEXT)).joinToString("\n").trim()
        Nav.tab = Nav.CHAT
        if (text.isNotEmpty()) AgentDraft.append(this, text)
        if (uris.isNotEmpty()) {
            val chat = AgentHost.chat
            Thread({
                val paths = AgentAttachments.copy(this, chat, uris)
                runOnUiThread { AgentAttachments.pending.addAll(paths) }
            }, "share-in").start()
        }
    }

    /** Ctrl+N starts a new chat and Escape stops the agent, for a hardware keyboard. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && Nav.tab == Nav.CHAT && AgentHost.state == AgentHost.State.WORKING) {
                AgentHost.stop(this)
                return true
            }
            if (event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_N && Nav.tab == Nav.CHAT && AgentHost.state != AgentHost.State.WORKING) {
                AgentHost.forget(this)
                return true
            }
            if (event.isCtrlPressed && event.keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_4) {
                Nav.tab = event.keyCode - KeyEvent.KEYCODE_1
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
