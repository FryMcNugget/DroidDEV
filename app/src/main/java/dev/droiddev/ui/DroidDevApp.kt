package dev.droiddev.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.droiddev.R
import dev.droiddev.agent.AgentHost
import dev.droiddev.agent.AgentSpeech

/** The tab on screen, which a share or a keyboard shortcut can change from outside the composition. */
internal object Nav {
    var tab by mutableIntStateOf(0)
    const val CHAT = 0
    const val FILES = 1
    const val TERMINAL = 2
    const val SETTINGS = 3
}

@Composable
fun DroidDevApp() {
    val context = LocalContext.current
    val pal = LocalPalette.current
    remember { AgentHost.refresh(context); AgentSpeech.load(context); 0 }
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Column(Modifier.fillMaxSize().background(pal.background).statusBarsPadding()) {
        Box(Modifier.weight(1f)) {
            when (Nav.tab) {
                Nav.CHAT -> AgentPage(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp))
                Nav.FILES -> FilesPage(Modifier.fillMaxSize()) { Nav.tab = Nav.CHAT }
                Nav.TERMINAL -> TerminalPage(Modifier.fillMaxSize())
                else -> AgentSetupView(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp), onDone = { Nav.tab = Nav.CHAT })
            }
        }
        // The keyboard needs the height more than the tabs do.
        if (!keyboard) NavigationBar(containerColor = pal.surface, tonalElevation = 0.dp) {
            val colors = NavigationBarItemDefaults.colors(
                selectedIconColor = pal.onPrimary, indicatorColor = pal.primary,
                selectedTextColor = pal.onBackground, unselectedIconColor = pal.onSurfaceVariant, unselectedTextColor = pal.onSurfaceVariant,
            )
            val items = listOf(
                Triple(Nav.CHAT, Icons.AutoMirrored.Outlined.Chat, R.string.tab_chat),
                Triple(Nav.FILES, Icons.Outlined.Folder, R.string.tab_files),
                Triple(Nav.TERMINAL, Icons.Outlined.Terminal, R.string.tab_terminal),
                Triple(Nav.SETTINGS, Icons.Outlined.Settings, R.string.tab_settings),
            )
            for ((index, icon, label) in items) NavigationBarItem(
                selected = Nav.tab == index, onClick = { Nav.tab = index },
                icon = { Icon(icon, null) }, label = { Text(stringResource(label)) }, colors = colors,
            )
        }
    }
}
