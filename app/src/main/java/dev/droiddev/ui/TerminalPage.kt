package dev.droiddev.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.droiddev.R
import dev.droiddev.agent.AgentHost
import dev.droiddev.runtime.LinuxRuntime

/** One login shell in the userland, kept while the app runs so leaving the tab does not end it. */
internal object DevTerminal {
    var session: TerminalSession? = null
        private set
    var view: TerminalView? = null
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)
    /** Bumped when a new shell starts, so the page attaches it. */
    var generation by mutableIntStateOf(0)
        private set
    var fontSize = 0

    val client = Client()

    /** Starts the shell off the main thread: finding adb's port can block. */
    fun start(context: Context) {
        if (session?.isRunning == true) return
        val app = context.applicationContext
        Thread({
            val argv = AgentHost.guestCommand(app, listOf("/bin/bash", "-l"), AgentHost.workspace(app))
            val env = HashMap(System.getenv()).also { LinuxRuntime.environment(app, it) }.map { (k, v) -> "$k=$v" }.toTypedArray()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (session?.isRunning == true) return@post
                session = TerminalSession(argv.first(), app.filesDir.path, argv.toTypedArray(), env, 5000, client)
                generation++
            }
        }, "terminal-start").start()
    }

    fun restart(context: Context) {
        session?.finishIfRunning()
        session = null
        start(context)
    }

    fun write(text: String) = session?.write(text)

    class Client : TerminalSessionClient, TerminalViewClient {
        override fun onTextChanged(changedSession: TerminalSession) { view?.onScreenUpdated() }
        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onSessionFinished(finishedSession: TerminalSession) { view?.onScreenUpdated() }
        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            val v = view ?: return
            (v.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Terminal", text))
        }
        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val v = view ?: return
            val clip = (v.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            if (clip != null && clip.itemCount > 0) session.write(clip.getItemAt(0).coerceToText(v.context).toString())
        }
        override fun onBell(session: TerminalSession) { view?.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP) }
        override fun onColorsChanged(changedSession: TerminalSession) { view?.invalidate() }
        override fun onTerminalCursorStateChange(state: Boolean) { view?.setTerminalCursorBlinkerRate(if (state) 600 else 0) }
        override fun getTerminalCursorStyle(): Int = TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, e.message, e) }

        override fun onScale(scale: Float): Float {
            val v = view ?: return 1f
            if (scale < 0.9f || scale > 1.1f) {
                val density = v.resources.displayMetrics.density
                val base = if (fontSize > 0) fontSize else (13 * density).toInt()
                fontSize = (base * scale).toInt().coerceIn((8 * density).toInt(), (28 * density).toInt())
                v.setTextSize(fontSize)
                return 1f
            }
            return scale
        }
        override fun onSingleTapUp(e: MotionEvent) {
            val v = view ?: return
            v.requestFocus()
            (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
        }
        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) = Unit
        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
        override fun onLongPress(event: MotionEvent): Boolean = false
        override fun readControlKey(): Boolean = ctrl
        override fun readAltKey(): Boolean = alt
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
        override fun onEmulatorSet() { view?.onScreenUpdated() }
    }
}

@Composable
internal fun TerminalPage(modifier: Modifier) {
    val context = LocalContext.current
    val pal = LocalPalette.current
    if (!LinuxRuntime.isInstalled(context)) {
        Box(modifier.padding(16.dp)) { RuntimeCard() }
        return
    }
    remember { DevTerminal.start(context); 0 }
    val generation = DevTerminal.generation
    Column(modifier.fillMaxSize().background(Color.Black).imePadding()) {
        AndroidView(
            factory = { ctx ->
                TerminalView(ctx, null).apply {
                    setTerminalViewClient(DevTerminal.client)
                    if (DevTerminal.fontSize == 0) DevTerminal.fontSize = (13 * resources.displayMetrics.density).toInt()
                    setTextSize(DevTerminal.fontSize)
                    setTypeface(Typeface.MONOSPACE)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    DevTerminal.view = this
                }
            },
            update = { view ->
                DevTerminal.view = view
                val session = DevTerminal.session
                if (session != null && view.currentSession !== session && generation >= 0) {
                    view.attachSession(session)
                    view.post { view.requestFocus() }
                }
            },
            onRelease = { if (DevTerminal.view === it) DevTerminal.view = null },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().background(pal.surface).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            TermKey("Esc") { DevTerminal.write("\u001b") }
            TermKey("Tab") { DevTerminal.write("\t") }
            TermKey("Ctrl", DevTerminal.ctrl) { DevTerminal.ctrl = !DevTerminal.ctrl }
            TermKey("Alt", DevTerminal.alt) { DevTerminal.alt = !DevTerminal.alt }
            TermKey("↑") { DevTerminal.write("\u001b[A") }
            TermKey("↓") { DevTerminal.write("\u001b[B") }
            TermKey("←") { DevTerminal.write("\u001b[D") }
            TermKey("→") { DevTerminal.write("\u001b[C") }
            TermKey("^C") { DevTerminal.write("\u0003") }
            TermKey("^D") { DevTerminal.write("\u0004") }
            TermKey("|") { DevTerminal.write("|") }
            TermKey("/") { DevTerminal.write("/") }
            TermKey("~") { DevTerminal.write("~") }
            TermKey("-") { DevTerminal.write("-") }
            TermKey(stringResource(R.string.terminal_restart)) { DevTerminal.restart(context) }
        }
    }
}

@Composable
private fun TermKey(label: String, on: Boolean = false, onClick: () -> Unit) {
    val pal = LocalPalette.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.heightIn(min = 38.dp).clip(Shape12).background(if (on) pal.primary else pal.surfaceVariant)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(label, fontSize = 14.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
            color = if (on) pal.onPrimary else MaterialTheme.colorScheme.onBackground)
    }
}
