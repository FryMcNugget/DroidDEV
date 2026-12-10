@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.droiddev.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.droiddev.R
import dev.droiddev.adb.PhantomProcessLimit
import dev.droiddev.adb.PhantomProcessStatus
import dev.droiddev.adb.WirelessAdbFix
import dev.droiddev.agent.AgentSetup
import dev.droiddev.agent.AgentSpeech
import dev.droiddev.runtime.RuntimeInstaller

/** Counts up whenever the app comes back to the front, so checks that depend on system settings run again. */
@Composable
internal fun rememberResumes(): Int {
    var resumes by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resumes++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return resumes
}

@Composable
internal fun Card(title: String, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(Modifier.fillMaxWidth().clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14)) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, modifier = Modifier.padding(start = 14.dp, top = 12.dp, bottom = 4.dp))
        content()
    }
}

/** The first step: Ubuntu, which everything else runs in. */
@Composable
internal fun RuntimeCard() {
    val context = LocalContext.current
    val pal = LocalPalette.current
    val state = RuntimeInstaller.state
    Card(stringResource(R.string.runtime_title)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.runtime_hint), fontSize = 13.sp, color = pal.onSurfaceVariant)
            when (state) {
                is RuntimeInstaller.State.Working -> {
                    Text(state.step, fontSize = 14.sp, color = MaterialTheme.colorScheme.onBackground)
                    val progress = state.progress
                    if (progress != null) LinearProgressIndicator(progress = { progress }, color = pal.primary, trackColor = pal.surfaceVariant, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(color = pal.primary, trackColor = pal.surfaceVariant, modifier = Modifier.fillMaxWidth())
                }
                is RuntimeInstaller.State.Failed -> {
                    Text(state.error, fontSize = 13.sp, color = pal.error)
                    PrimaryButton(stringResource(R.string.agent_setup_retry), compact = true) { RuntimeInstaller.install(context) { AgentSetup.check(context) } }
                }
                RuntimeInstaller.State.Idle -> PrimaryButton(stringResource(R.string.runtime_install), compact = true) {
                    RuntimeInstaller.install(context) { AgentSetup.check(context) }
                }
            }
        }
    }
}

/** What lets the agent act on the phone and keeps its builds alive, each one button away. */
@Composable
internal fun PhoneCard() {
    val context = LocalContext.current
    val resumes = rememberResumes()
    var refresh by remember { mutableIntStateOf(0) }
    val paired = remember(resumes, refresh) { WirelessAdbFix.hasSavedPairing(context) }
    val limit = remember(resumes, refresh) { PhantomProcessLimit.read(context) }
    val limitOff = limit == PhantomProcessStatus.DISABLED || limit == PhantomProcessStatus.NOT_APPLICABLE
    val battery = remember(resumes) { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) }
    val files = remember(resumes) { Environment.isExternalStorageManager() }
    var notify by remember(resumes) { mutableStateOf(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notify = it }
    Card(stringResource(R.string.phone_title)) {
        CheckRow(
            if (paired) CheckState.OK else CheckState.WARN, stringResource(R.string.phone_pairing),
            stringResource(if (paired) R.string.phone_pairing_done else R.string.phone_pairing_hint),
            action = { SecondaryButton(stringResource(if (paired) R.string.phone_pair_again else R.string.agent_action_pair), compact = true) { pair(context) } },
        )
        CheckRow(
            when {
                working -> CheckState.BUSY
                limitOff -> CheckState.OK
                else -> CheckState.WARN
            },
            stringResource(R.string.phone_child_processes),
            error ?: stringResource(if (limitOff) R.string.phone_child_processes_off else R.string.phone_child_processes_hint),
            action = if (!limitOff && !working) ({
                SecondaryButton(stringResource(R.string.phone_turn_off), compact = true) {
                    if (!paired) return@SecondaryButton pair(context)
                    working = true
                    error = null
                    Thread({
                        val result = runCatching { WirelessAdbFix.setUsingSavedPairing(context, false) }
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            working = false
                            error = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                            refresh++
                        }
                    }, "child-process-limit").start()
                }
            }) else null,
        )
        CheckRow(
            if (battery) CheckState.OK else CheckState.WARN, stringResource(R.string.phone_battery),
            stringResource(R.string.phone_battery_hint),
            action = if (!battery) ({
                SecondaryButton(stringResource(R.string.libraries_access_allow), compact = true) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                    }
                }
            }) else null,
        )
        CheckRow(
            if (notify) CheckState.OK else CheckState.WARN, stringResource(R.string.phone_notifications),
            stringResource(R.string.phone_notifications_hint),
            action = if (!notify) ({
                SecondaryButton(stringResource(R.string.libraries_access_allow), compact = true) { askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }) else null,
        )
        CheckRow(
            if (files) CheckState.OK else CheckState.WARN, stringResource(R.string.phone_files),
            stringResource(R.string.phone_files_hint), divider = false,
            action = if (!files) ({
                SecondaryButton(stringResource(R.string.libraries_access_allow), compact = true) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")))
                    }
                }
            }) else null,
        )
    }
}

@Composable
internal fun VoiceCard() {
    val context = LocalContext.current
    val pal = LocalPalette.current
    val resumes = rememberResumes()
    val ready = remember(resumes) { voiceReady(context) }
    var setup by remember { mutableStateOf(false) }
    remember { AgentSpeech.load(context); true }
    Card(stringResource(R.string.voice_title)) {
        CheckRow(
            if (ready) CheckState.OK else CheckState.WARN, stringResource(R.string.voice_dictation),
            stringResource(if (ready) R.string.voice_dictation_ready else R.string.voice_dictation_hint),
            action = if (!ready) ({ SecondaryButton(stringResource(R.string.voice_set_up), compact = true) { setup = !setup } }) else null,
        )
        if (setup && !ready) Column(Modifier.padding(horizontal = 10.dp)) { AgentVoiceSetup(onReady = { setup = false }, onClose = { setup = false }) }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 6.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.voice_speak), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
                Text(stringResource(R.string.voice_speak_hint), fontSize = 13.sp, color = pal.onSurfaceVariant)
            }
            ToggleSwitch(AgentSpeech.enabled, label = stringResource(R.string.voice_speak)) { AgentSpeech.choose(context, it) }
        }
    }
}

private val TEMPLATES = listOf(
    R.string.template_compose to "an empty Jetpack Compose app (Kotlin, Material 3, one screen)",
    R.string.template_tile to "a Quick Settings tile app (a TileService that toggles a setting, with a small settings screen)",
    R.string.template_a11y to "an accessibility service app (a service that reacts to window changes, with a screen that explains how to turn it on)",
    R.string.template_widget to "a home screen widget app (an AppWidgetProvider with a Glance or RemoteViews layout)",
)

/** Where the agent works, a quick start for new apps, and the release keys builds sign with. */
@Composable
internal fun ProjectsCard() {
    val context = LocalContext.current
    val pal = LocalPalette.current
    var folder by remember { mutableStateOf(dev.droiddev.agent.AgentHost.workspace(context)) }
    var name by remember { mutableStateOf("") }
    var keys by remember { mutableStateOf(listKeys(context)) }
    var keyName by remember { mutableStateOf("") }
    var keyWorking by remember { mutableStateOf(false) }
    var keyError by remember { mutableStateOf<String?>(null) }
    Card(stringResource(R.string.projects_title)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.projects_folder), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    AdbTextField(folder, { folder = it }, stringResource(R.string.projects_folder), androidx.compose.ui.text.input.KeyboardType.Uri,
                        androidx.compose.ui.text.input.ImeAction.Done, compact = true, showLabel = false)
                }
                SecondaryButton(stringResource(R.string.agent_key_save), compact = true, enabled = folder.startsWith("/")) {
                    dev.droiddev.agent.AgentHost.chooseWorkspace(context, folder)
                }
            }
            Text(stringResource(R.string.projects_new), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
            AdbTextField(name, { name = it.filter { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }, stringResource(R.string.projects_name),
                androidx.compose.ui.text.input.KeyboardType.Ascii, androidx.compose.ui.text.input.ImeAction.Done, compact = true, showLabel = false,
                placeholder = stringResource(R.string.projects_name))
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, what) in TEMPLATES) SecondaryButton(stringResource(label), compact = true, enabled = name.isNotBlank()) {
                    val dir = "${dev.droiddev.agent.AgentHost.workspace(context)}/$name"
                    // Its own chat, so a template starts even while another chat works.
                    dev.droiddev.agent.AgentHost.forget(context)
                    dev.droiddev.agent.AgentHost.send(context,
                        "Create $what called $name in $dir: package dev.${name.lowercase().replace(Regex("[^a-z0-9]"), "")}, a Gradle wrapper, " +
                            "git init with a .gitignore, then build it with ./gradlew assembleDebug, install it with `phone install` and launch it. " +
                            "Show me a screenshot when it runs.")
                    name = ""
                    Nav.tab = Nav.CHAT
                }
            }
            Text(stringResource(R.string.keys_title), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
            Text(
                if (keys.isEmpty()) stringResource(R.string.keys_none) else keys.joinToString("\n") { "/root/keys/$it.jks" },
                fontSize = 13.sp, color = pal.onSurfaceVariant, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            )
            keyError?.let { Text(it, fontSize = 13.sp, color = pal.error) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    AdbTextField(keyName, { keyName = it.filter { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }, stringResource(R.string.keys_name),
                        androidx.compose.ui.text.input.KeyboardType.Ascii, androidx.compose.ui.text.input.ImeAction.Done, compact = true, showLabel = false,
                        placeholder = stringResource(R.string.keys_name))
                }
                SecondaryButton(stringResource(R.string.keys_create), compact = true, enabled = keyName.isNotBlank() && !keyWorking && keyName !in keys) {
                    keyWorking = true
                    keyError = null
                    val alias = keyName
                    Thread({
                        val error = createKey(context, alias)
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            keyWorking = false
                            keyError = error
                            if (error == null) keyName = ""
                            keys = listKeys(context)
                        }
                    }, "create-key").start()
                }
            }
            Text(stringResource(R.string.keys_hint), fontSize = 12.5.sp, color = pal.onSurfaceVariant)
        }
    }
}

private fun keysDir(context: android.content.Context) = java.io.File(dev.droiddev.runtime.LinuxRuntime.rootDir(context), "root/keys")

private fun listKeys(context: android.content.Context) =
    keysDir(context).listFiles { f -> f.name.endsWith(".jks") }.orEmpty().map { it.name.removeSuffix(".jks") }.sorted()

/** A 4096-bit RSA key with a random password, saved beside it in a properties file a build can read; null when it worked. */
private fun createKey(context: android.content.Context, alias: String): String? = runCatching {
    val password = java.security.SecureRandom().let { r -> (1..24).map { "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"[r.nextInt(57)] }.joinToString("") }
    val script = "set -e; command -v keytool >/dev/null || { echo 'Install the Android build tools first'; exit 1; }; mkdir -p /root/keys; chmod 700 /root/keys; " +
        "read -r pw; keytool -genkeypair -keystore /root/keys/$alias.jks -alias $alias -keyalg RSA -keysize 4096 -validity 36500 " +
        "-storepass \"\$pw\" -keypass \"\$pw\" -dname \"CN=$alias\" >/dev/null 2>&1; " +
        "printf 'storeFile=/root/keys/%s.jks\\nstorePassword=%s\\nkeyAlias=%s\\nkeyPassword=%s\\n' $alias \"\$pw\" $alias \"\$pw\" > /root/keys/$alias.properties; " +
        "chmod 600 /root/keys/$alias.jks /root/keys/$alias.properties"
    val process = dev.droiddev.agent.AgentHost.guest(context, listOf("bash", "-c", script), connectAdb = false).start()
    // The password goes in on stdin, so it is never in a command line.
    process.outputStream.bufferedWriter().use { it.write(password + "\n") }
    val output = process.inputStream.bufferedReader().readText()
    if (process.waitFor() != 0) return output.lines().lastOrNull { it.isNotBlank() && !it.startsWith("proot warning") } ?: "keytool failed"
    null
}.getOrElse { it.message ?: "failed" }
