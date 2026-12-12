/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.components.settings.app.chats

import android.app.Application
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testutil.SignalStoreRule

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class ChatsSettingsRepositoryTest {
  @get:Rule
  val signalStore = SignalStoreRule()

  private val oldFolder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AOld")
  private val newFolder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AChosen")

  @Test
  fun `changing an archive folder keeps the legacy backup location intact`() {
    SignalStore.settings.signalBackupDirectory = oldFolder
    SignalStore.backup.newLocalBackupsEnabled = true

    ChatsSettingsRepository.setChatBackupsLocationApi30(newFolder)

    assertEquals(newFolder.toString(), SignalStore.backup.newLocalBackupsDirectory)
    assertEquals(newFolder, ChatsSettingsRepository.chatBackupDirectory())
    assertEquals(oldFolder, SignalStore.settings.signalBackupDirectory)
  }

  @Test
  fun `legacy backups still use the legacy directory until upgraded`() {
    SignalStore.settings.isBackupEnabled = true
    SignalStore.backup.newLocalBackupsDirectory = oldFolder.toString()

    ChatsSettingsRepository.setChatBackupsLocationApi30(newFolder)

    assertEquals(newFolder, SignalStore.settings.signalBackupDirectory)
    assertEquals(newFolder, ChatsSettingsRepository.chatBackupDirectory())
    assertEquals(oldFolder.toString(), SignalStore.backup.newLocalBackupsDirectory)
  }

  @Test
  fun `selecting a folder before setup does not enable backups`() {
    assertNull(ChatsSettingsRepository.chatBackupDirectory())
    ChatsSettingsRepository.setChatBackupsLocationApi30(newFolder)

    assertEquals(newFolder.toString(), SignalStore.backup.newLocalBackupsDirectory)
    assertFalse(ChatsSettingsRepository.isLocalBackupsEnabled())
    assertFalse(ChatsSettingsRepository.isLegacyLocalBackupEnabled())
  }
}
