/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.chats

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.signal.appsettings.chats.ChatsSettingsEvents
import org.signal.appsettings.chats.ChatsSettingsScreen
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.LocalBackupListener

/**
 * Hosts [ChatsSettingsScreen]. The view model navigates by sending events to [parentEventEmitter], so this works from
 * whichever host owns the app settings back stack.
 */
@Composable
fun ChatsSettingsEntry(
  parentEventEmitter: (AppSettingsNavigationEvent) -> Unit
) {
  val viewModel: ChatsSettingsViewModel = viewModel { ChatsSettingsViewModel(parentEventEmitter) }
  val state by viewModel.state.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val backupDirectoryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
    if (uri != null) {
      try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
      } catch (_: SecurityException) {
        Toast.makeText(context, R.string.preferences_chats__backup_folder_access_failed, Toast.LENGTH_LONG).show()
        return@rememberLauncherForActivityResult
      }
      ChatsSettingsRepository.setChatBackupsLocationApi30(uri)
      SignalStore.settings.localBackupNextTime = 0
      LocalBackupListener.schedule(context)
      viewModel.onEvent(ChatsSettingsEvents.Refresh)
    }
  }

  ChatsSettingsScreen(
    state = state,
    onEvent = { event ->
      if (event == ChatsSettingsEvents.ChatBackupsLocationApi30Clicked) {
        MaterialAlertDialogBuilder(context)
          .setView(R.layout.backup_choose_location_dialog)
          .setNegativeButton(android.R.string.cancel, null)
          .setPositiveButton(R.string.BackupDialog_choose_folder) { _, _ ->
            try {
              backupDirectoryLauncher.launch(ChatsSettingsRepository.chatBackupDirectory() ?: SignalStore.settings.latestSignalBackupDirectory)
            } catch (_: ActivityNotFoundException) {
              Toast.makeText(context, R.string.BackupDialog_no_file_picker_available, Toast.LENGTH_LONG).show()
            }
          }
          .show()
      } else {
        viewModel.onEvent(event)
      }
    }
  )
}
