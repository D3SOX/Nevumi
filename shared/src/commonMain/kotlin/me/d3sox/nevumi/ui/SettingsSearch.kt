package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.settings_search_hint
import me.d3sox.nevumi.resources.settings_search_no_results
import me.d3sox.nevumi.resources.settings_search_query
import me.d3sox.nevumi.resources.settings_search_settings
import org.jetbrains.compose.resources.stringResource

/** A search result: [def] with its localized title, page and keywords. */
private class SettingResult(val def: SettingDef, val title: String, val page: String, val keywords: String)

/** Finds settings by their displayed name, page and keywords, among the settings this device offers. */
@Composable
internal fun SettingsSearch(query: String, onQuery: (String) -> Unit, back: () -> Unit, controller: MusicController, open: (SettingDef) -> Unit) {
    // Some settings only show in some states, such as an edit waiting for review, so search follows the app state.
    val appState by controller.state.collectAsState()
    val available = remember(appState) { SettingDefs.all.filter { it.available(controller) } }
    // Search the displayed, localized names together with the localized keywords.
    val index = available.map { def ->
        val page = def.page.parent?.let { "${stringResource(it.title)} › ${stringResource(def.page.title)}" } ?: stringResource(def.page.title)
        SettingResult(def, stringResource(def.title), page, def.keywords?.let { stringResource(it) }.orEmpty())
    }
    val terms = query.trim().lowercase().split(' ').filter { it.isNotBlank() }
    val results = remember(query, index) { if (terms.isEmpty()) emptyList() else index.filter { result ->
        val text = "${result.title} ${result.page} ${result.keywords}".lowercase()
        terms.all(text::contains)
    } }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val queryDescription = stringResource(Res.string.settings_search_query)
    CompositionLocalProvider(LocalOpenSettingsSearch provides null) {
        SettingsScreen(onDismissRequest = back, title = {
            val (value, change) = rememberJoinedLines(query, onQuery)
            TextField(value, change, placeholder = { Text(stringResource(Res.string.settings_search_settings)) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = queryDescription },
                colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface))
        }, text = {
            if (results.isEmpty()) Text(stringResource(if (terms.isEmpty()) Res.string.settings_search_hint else Res.string.settings_search_no_results),
                Modifier.padding(vertical = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(results, key = { "${it.def.page}:${it.title}" }) { result ->
                    SettingsLink(result.title, result.def.icon, result.page) { focusManager.clearFocus(); keyboard?.hide(); open(result.def) }
                }
            }
        })
    }
}
