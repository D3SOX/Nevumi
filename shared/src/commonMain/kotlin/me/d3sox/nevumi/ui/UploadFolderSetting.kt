package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.sftp.isUploadFolder
import org.jetbrains.compose.resources.stringResource

/** Opens [UploadFolderDialog]. */
@Composable
internal fun UploadFolderSetting(folder: String, controller: MusicController) {
    var editing by remember { mutableStateOf(false) }
    SettingsLink(SettingDefs.uploadFolder, folder.ifEmpty { stringResource(Res.string.settings_upload_folder_none) }) { editing = true }
    if (editing) UploadFolderDialog(folder, controller) { editing = false }
}

@Composable
private fun UploadFolderDialog(current: String, controller: MusicController, dismiss: () -> Unit) {
    var text by remember { mutableStateOf(current) }
    val folder = text.trim().trim('/')
    val valid = isUploadFolder(folder)
    KeyboardAlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.settings_upload_folder)) }, text = {
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), singleLine = true, isError = !valid,
            label = { Text(stringResource(Res.string.settings_upload_folder_label)) },
            supportingText = { Text(stringResource(Res.string.settings_upload_folder_hint)) })
    }, confirmButton = {
        TextButton(enabled = valid, onClick = {
            controller.updatePreferences { it.copy(uploadFolder = folder) }
            dismiss()
        }) { Text(stringResource(Res.string.save)) }
    }, dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(Res.string.cancel)) } })
}
