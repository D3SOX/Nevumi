package me.d3sox.nevumi.ui

import me.d3sox.nevumi.app.MusicController
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal expect fun appVersion(): String

@Composable
internal fun AboutNevumi(controller: MusicController, dismiss: () -> Unit) {
    val openLink = rememberLinkOpener(controller)
    val source = "https://github.com/D3SOX/Nevumi"
    var subpage by remember { mutableStateOf<String?>(null) }
    val crashReports = LocalCrashReports.current
    val crashCount = crashReports?.reports?.collectAsState()?.value?.size ?: 0
    var license by remember { mutableStateOf("") }
    LaunchedEffect(subpage) {
        if (subpage == "license") license = Res.readBytes("files/LICENSE").decodeToString()
    }
    AnimatedNavigation(subpage, null, canGoBack = subpage != null, onBack = { subpage = null },
        depth = { if (it != null) 1 else 0 }) { shown ->
    if (shown == "crashes" && crashReports != null) CrashReportsPage(crashReports) { subpage = null }
    else if (shown == "license") {
        SettingsScreen(onDismissRequest = { subpage = null }, title = { Text(stringResource(Res.string.settings_license)) },
            text = { Text(license, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) })
    } else SettingsScreen(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.about_nevumi)) }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Image(painterResource(Res.drawable.nevumi_logo), stringResource(Res.string.settings_nevumi_logo), Modifier.size(144.dp))
            Text(stringResource(Res.string.app_name), style = MaterialTheme.typography.headlineLarge)
            Text(stringResource(Res.string.settings_version, appVersion()), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(Res.string.settings_about_tagline), textAlign = TextAlign.Center)
            Text("AGPL-3.0-or-later", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            FilledTonalButton(onClick = { openLink(source) }, Modifier.widthIn(max = 360.dp).fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(AppIcon.CODE.vector, null); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.settings_source_code))
            }
            OutlinedButton(onClick = { subpage = "license" }, Modifier.widthIn(max = 360.dp).fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(AppIcon.LICENSE.vector, null); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.settings_view_license))
            }
            if (crashCount > 0) OutlinedButton(onClick = { subpage = "crashes" }, Modifier.widthIn(max = 360.dp).fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(AppIcon.BUG_REPORT.vector, null); Spacer(Modifier.width(8.dp)); Text("${stringResource(Res.string.crash_reports)} ($crashCount)")
            }
        }
    })
    }
}
