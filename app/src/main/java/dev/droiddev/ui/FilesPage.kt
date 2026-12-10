package dev.droiddev.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import dev.droiddev.R
import dev.droiddev.agent.AgentAttachments
import dev.droiddev.agent.AgentHost
import dev.droiddev.runtime.LinuxRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** The project folder: browse and read files, and see what changed in git. */
@Composable
internal fun FilesPage(modifier: Modifier, onAttached: () -> Unit) {
    val context = LocalContext.current
    if (!LinuxRuntime.isInstalled(context)) {
        Box(modifier.padding(16.dp)) { RuntimeCard() }
        return
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var path by rememberSaveable { mutableStateOf(AgentHost.workspace(context)) }
    Column(modifier.fillMaxSize()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            val labels = listOf(stringResource(R.string.files_browse), stringResource(R.string.files_changes))
            labels.forEachIndexed { i, label ->
                if (i == tab) PrimaryButton(label, compact = true) {} else SecondaryButton(label, compact = true) { tab = i }
            }
        }
        if (tab == 0) Browser(path, { path = it }, onAttached) else Changes(path)
    }
}

/** A guest path as a file the app can open; an absolute link points into the userland, not the host. */
private fun host(root: File, guest: String): File {
    var file = File(root, guest.removePrefix("/"))
    repeat(8) {
        val p = file.toPath()
        if (!Files.isSymbolicLink(p)) return file
        val target = Files.readSymbolicLink(p).toString()
        file = if (target.startsWith("/")) File(root, target.removePrefix("/")) else File(file.parentFile, target).canonicalFile
    }
    return file
}

private data class Entry(val name: String, val dir: Boolean, val size: Long)

@Composable
private fun Browser(path: String, onPath: (String) -> Unit, onAttached: () -> Unit) {
    val context = LocalContext.current
    val pal = LocalPalette.current
    val root = remember { LinuxRuntime.rootDir(context) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val parent = path.substringBeforeLast('/', "").ifEmpty { "/" }
    BackHandler(open != null || path != "/") { if (open != null) open = null else onPath(parent) }
    val viewing = open
    if (viewing != null) {
        FileViewer(viewing, host(root, viewing), onClose = { open = null }, onAttach = {
            AgentAttachments.pending.add(viewing)
            open = null
            onAttached()
        })
        return
    }
    var entries by remember(path) { mutableStateOf<List<Entry>?>(null) }
    LaunchedEffect(path) {
        entries = withContext(Dispatchers.IO) {
            val dir = host(root, path).apply { if (path == AgentHost.workspace(context)) mkdirs() }
            dir.listFiles().orEmpty().map { f ->
                val dir2 = f.isDirectory || (Files.isSymbolicLink(f.toPath()) && host(root, "$path/${f.name}".replace("//", "/")).isDirectory)
                Entry(f.name, dir2, if (dir2) 0 else runCatching { Files.size(f.toPath()) }.getOrDefault(0))
            }.sortedWith(compareBy<Entry>({ !it.dir }, { it.name.startsWith(".") }, { it.name.lowercase() }))
        }
    }
    Column(Modifier.fillMaxSize()) {
        Text(path, fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = pal.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp))
        val list = entries
        if (list == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = pal.primary) }
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize()) {
            if (path != "/") item {
                Row(Modifier.fillMaxWidth().clickable { onPath(parent) }.heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Folder, null, tint = pal.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Text("..", fontSize = 15.sp, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.padding(start = 12.dp))
                }
            }
            if (list.isEmpty()) item {
                Text(stringResource(R.string.files_empty), fontSize = 14.sp, color = pal.onSurfaceVariant, modifier = Modifier.padding(16.dp))
            }
            items(list, key = { it.name }) { e ->
                val child = if (path == "/") "/${e.name}" else "$path/${e.name}"
                Row(
                    Modifier.fillMaxWidth().clickable { if (e.dir) onPath(child) else open = child }.heightIn(min = 48.dp).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        when {
                            e.dir -> Icons.Outlined.Folder
                            AgentAttachments.isImage(e.name) -> Icons.Outlined.Image
                            else -> Icons.AutoMirrored.Outlined.InsertDriveFile
                        },
                        null, tint = if (e.dir) pal.primary else pal.onSurfaceVariant, modifier = Modifier.size(20.dp),
                    )
                    Text(e.name, fontSize = 15.sp, color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 12.dp))
                    if (!e.dir) Text(Formatter.formatShortFileSize(context, e.size), fontSize = 12.sp, color = pal.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun FileViewer(guest: String, file: File, onClose: () -> Unit, onAttach: () -> Unit) {
    val pal = LocalPalette.current
    val image = AgentAttachments.isImage(guest)
    var text by remember(guest) { mutableStateOf<String?>(null) }
    if (!image) LaunchedEffect(guest) {
        text = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = file.inputStream().use { it.readNBytes(MAX_VIEW) }
                if (bytes.take(8000).any { it == 0.toByte() }) null
                else bytes.decodeToString() + if (file.length() > MAX_VIEW) "\n…" else ""
            }.getOrNull() ?: ""
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            Text(guest.substringAfterLast('/'), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            SecondaryButton(stringResource(R.string.files_attach), compact = true, onClick = onAttach)
            Box(Modifier.padding(start = 8.dp)) { SecondaryButton(stringResource(R.string.files_close), compact = true, onClick = onClose) }
        }
        if (image) {
            AsyncImage(file, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(8.dp))
            return@Column
        }
        val content = text
        when {
            content == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = pal.primary) }
            content.isEmpty() && file.length() > 0 -> Text(stringResource(R.string.files_binary), fontSize = 14.sp, color = pal.onSurfaceVariant, modifier = Modifier.padding(16.dp))
            else -> SelectionContainer {
                Text(
                    content, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onBackground,
                    softWrap = false,
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp),
                )
            }
        }
    }
}

private const val MAX_VIEW = 512 * 1024

/** `git status` and `git diff` of the repository that holds [path], coloured like a terminal's. */
@Composable
private fun Changes(path: String) {
    val context = LocalContext.current
    val pal = LocalPalette.current
    var output by remember(path) { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(path, refresh) {
        output = null
        output = withContext(Dispatchers.IO) {
            runCatching {
                val script = "git rev-parse --show-toplevel >/dev/null 2>&1 || { echo '#not-a-repo'; exit 0; }; " +
                    "echo \"# \$(git rev-parse --show-toplevel) on \$(git branch --show-current)\"; git status --short; echo; " +
                    "git -c core.quotepath=false diff --no-color HEAD 2>/dev/null || git diff --no-color; " +
                    "git ls-files --others --exclude-standard | head -50 | sed 's/^/new file: /'"
                val process = AgentHost.guest(context, listOf("sh", "-c", script), path, connectAdb = false).start()
                process.outputStream.close()
                val text = process.inputStream.bufferedReader().readText()
                process.waitFor()
                text.lineSequence().filterNot { it.startsWith("proot warning") }.joinToString("\n").take(MAX_VIEW)
            }.getOrElse { it.message ?: "" }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Text(path, fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = pal.onSurfaceVariant, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            SecondaryButton(stringResource(R.string.files_refresh), compact = true) { refresh++ }
        }
        val text = output
        when {
            text == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = pal.primary) }
            text.trim() == "#not-a-repo" -> Text(stringResource(R.string.files_not_repo), fontSize = 14.sp, color = pal.onSurfaceVariant, modifier = Modifier.padding(16.dp))
            else -> SelectionContainer {
                Text(
                    colouredDiff(text, pal), fontSize = 12.sp, fontFamily = FontFamily.Monospace, softWrap = false,
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp),
                )
            }
        }
    }
}

private fun colouredDiff(text: String, pal: Palette): AnnotatedString = buildAnnotatedString {
    for (line in text.lineSequence()) {
        val style = when {
            line.startsWith("+++") || line.startsWith("---") || line.startsWith("diff ") || line.startsWith("index ") ->
                SpanStyle(color = pal.onBackground, fontWeight = FontWeight.Bold)
            line.startsWith("@@") -> SpanStyle(color = Color(0xFF7FB8FF))
            line.startsWith("+") -> SpanStyle(color = pal.good, background = pal.good.copy(alpha = 0.08f))
            line.startsWith("-") -> SpanStyle(color = pal.error, background = pal.error.copy(alpha = 0.08f))
            line.startsWith("# ") -> SpanStyle(color = pal.primary, fontWeight = FontWeight.Bold)
            line.startsWith("new file: ") -> SpanStyle(color = pal.warning)
            line.length > 2 && line[2] == ' ' && line.take(2).isNotBlank() && line.take(2).all { it in "MADRCU?! " } -> SpanStyle(color = pal.warning)
            else -> SpanStyle(color = pal.onSurfaceVariant)
        }
        withStyle(style) { append(line) }
        append('\n')
    }
}
