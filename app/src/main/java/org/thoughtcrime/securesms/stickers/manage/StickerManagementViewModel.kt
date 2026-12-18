/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.stickers.manage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.signal.core.util.Util
import org.signal.core.util.swap
import org.thoughtcrime.securesms.database.model.StickerPackId
import org.thoughtcrime.securesms.database.model.StickerPackKey
import org.thoughtcrime.securesms.database.model.StickerPackRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.stickers.BlessedPacks
import org.thoughtcrime.securesms.stickers.StickerUrl
import org.thoughtcrime.securesms.stickers.manage.StickerPack.DownloadStatus

class StickerManagementViewModel : ViewModel() {
  private val stickerManagementRepo = StickerManagementRepository

  private val internalUiState = MutableStateFlow(StickerManagementUiState())
  val uiState: StateFlow<StickerManagementUiState> = internalUiState.asStateFlow()

  private val downloadStatusByPackId: MutableStateFlow<Map<StickerPackId, DownloadStatus>> = MutableStateFlow(emptyMap())

  init {
    viewModelScope.launch {
      stickerManagementRepo.fetchUnretrievedReferencePacks()
      loadStickerPacks()
    }
  }

  fun onScreenVisible() {
    viewModelScope.launch {
      stickerManagementRepo.deleteOrphanedStickerPacks()
    }
  }

  private suspend fun loadStickerPacks() {
    combine(stickerManagementRepo.getStickerPacks(), downloadStatusByPackId, ::Pair)
      .collectLatest { (stickerPacksResult, downloadStatuses) ->
        val allRecords = stickerPacksResult.blessedPacks + stickerPacksResult.availablePacks + stickerPacksResult.installedPacks
        val installedPackIds = allRecords
          .filter { it.isInstalled }
          .map { StickerPackId(it.packId) }
          .filter { downloadStatuses.containsKey(it) }
          .toSet()
        if (installedPackIds.isNotEmpty()) {
          downloadStatusByPackId.update { it - installedPackIds }
          return@collectLatest
        }

        val allPacks = allRecords
          .map { record ->
            val packId = StickerPackId(record.packId)
            StickerPack(
              record = record,
              isBlessed = BlessedPacks.contains(record.packId),
              isVerified = org.thoughtcrime.securesms.supabase.CipherBackend
                .isCipherStickerPackVerified(AppDependencies.application, record.packId),
              isCipherCatalog = org.thoughtcrime.securesms.supabase.CipherBackend
                .isCipherStickerPackCatalog(AppDependencies.application, record.packId),
              isCipherMine = org.thoughtcrime.securesms.supabase.CipherBackend
                .isOwnCipherStickerPack(AppDependencies.application, record.packId),
              publishedAt = org.thoughtcrime.securesms.supabase.CipherBackend
                .cipherStickerPackPublishedAt(AppDependencies.application, record.packId),
              downloadStatus = if (record.isInstalled) {
                DownloadStatus.Downloaded
              } else {
                downloadStatuses.getOrDefault(packId, DownloadStatus.NotDownloaded)
              }
            )
          }
          .sortedBy { stickerPacksResult.sortOrderByPackId.getValue(it.id) }

        val blessedPacks = allPacks.filter { it.isBlessed }
        // Public catalog: published, non-suspended user packs for everyone,
        // newest first. Own drafts/suspended packs never appear in All.
        val cipherCatalogPacks = allPacks
          .filter { !it.isBlessed && it.isCipherCatalog }
          .sortedByDescending { it.publishedAt }
        val notBlessedPacks = allPacks.filter {
          !it.isBlessed && !it.isCipherCatalog && !it.isCipherMine
        }
        val installedPacks = allPacks.filter { it.isInstalled }
        val hiddenPacks = stickerPacksResult.hiddenPacks
          .map { record -> StickerPack(record = record, isBlessed = false, downloadStatus = DownloadStatus.NotDownloaded) }
          .sortedBy { stickerPacksResult.sortOrderByPackId.getValue(it.id) }

        internalUiState.update {
          it.copy(
            blessedPacks = blessedPacks,
            cipherCatalogPacks = cipherCatalogPacks,
            notBlessedPacks = notBlessedPacks,
            installedPacks = installedPacks,
            hiddenPacks = hiddenPacks,
            multiSelectEnabled = if (installedPacks.isEmpty()) false else it.multiSelectEnabled
          )
        }
      }
  }

  fun installStickerPack(pack: StickerPack) {
    viewModelScope.launch {
      updatePackDownloadStatus(pack.id, DownloadStatus.InProgress)

      val cipherPack = runCatching {
        org.thoughtcrime.securesms.supabase.CipherBackend
          .cipherStickerPackByLocalId(AppDependencies.application, pack.id.value)
      }.getOrNull()
      if (cipherPack != null) {
        runCatching {
          org.thoughtcrime.securesms.supabase.CipherBackend
            .installCipherStickerPack(AppDependencies.application, cipherPack.id)
          org.thoughtcrime.securesms.supabase.CipherBackend
            .materializeCipherStickerPack(AppDependencies.application, cipherPack, installed = true)
        }
      } else {
        StickerManagementRepository.installStickerPack(packId = pack.id, packKey = pack.key, notify = true)
      }
      updatePackDownloadStatus(pack.id, DownloadStatus.Downloaded)

      internalUiState.update {
        it.copy(actionConfirmation = StickerManagementConfirmation.InstalledPack(pack.record.title))
      }
    }
  }

  private fun updatePackDownloadStatus(packId: StickerPackId, newStatus: DownloadStatus?) {
    downloadStatusByPackId.update {
      if (newStatus == null) it - packId else it + (packId to newStatus)
    }
  }

  fun onUninstallStickerPacksRequested(packIds: Set<StickerPackId>) {
    val installedPackIds = internalUiState.value.installedPacks.map { it.id }.filter { packIds.contains(it) }.toSet()

    if (installedPackIds.isEmpty()) {
      return
    }

    internalUiState.update {
      it.copy(userPrompt = StickerManagementPrompt.ConfirmRemovePacks(packIds = installedPackIds))
    }
  }

  fun onUninstallStickerPacksConfirmed(packIds: Set<StickerPackId>) {
    internalUiState.update { it.copy(userPrompt = null) }
    uninstallStickerPacks(packIds)
  }

  fun onUninstallStickerPacksCanceled() {
    internalUiState.update { it.copy(userPrompt = null) }
  }

  private fun uninstallStickerPacks(packIds: Set<StickerPackId>) {
    val packsToUninstall = internalUiState.value.installedPacks.filter { packIds.contains(it.id) }
    viewModelScope.launch {
      StickerManagementRepository.uninstallStickerPacks(packsToUninstall.associate { it.id to it.key })
      packsToUninstall.forEach { pack ->
        runCatching {
          org.thoughtcrime.securesms.supabase.CipherBackend
            .cipherStickerPackByLocalId(AppDependencies.application, pack.id.value)
            ?.let {
              org.thoughtcrime.securesms.supabase.CipherBackend
                .uninstallCipherStickerPack(AppDependencies.application, it.id)
            }
        }
      }

      internalUiState.update {
        it.copy(
          actionConfirmation = if (packsToUninstall.size == 1) {
            StickerManagementConfirmation.UninstalledPack(packsToUninstall.single().record.title)
          } else {
            StickerManagementConfirmation.UninstalledPacks(packsToUninstall.size)
          },
          selectedPackIds = it.selectedPackIds.minus(packIds)
        )
      }
    }
  }

  fun onHideStickerPackRequested(pack: StickerPack) {
    internalUiState.update {
      it.copy(userPrompt = StickerManagementPrompt.ConfirmHidePack(pack = pack))
    }
  }

  fun onHideStickerPackConfirmed(pack: StickerPack) {
    internalUiState.update { it.copy(userPrompt = null) }
    hideStickerPack(pack)
  }

  fun onHideStickerPackCanceled() {
    internalUiState.update { it.copy(userPrompt = null) }
  }

  private fun hideStickerPack(pack: StickerPack) {
    viewModelScope.launch {
      StickerManagementRepository.hideStickerPack(packId = pack.id, packKey = pack.key)
      updatePackDownloadStatus(pack.id, null)

      internalUiState.update {
        it.copy(
          actionConfirmation = StickerManagementConfirmation.HiddenPack(pack.id),
          selectedPackIds = it.selectedPackIds.minus(pack.id)
        )
      }
    }
  }

  fun unhideStickerPack(packId: StickerPackId) {
    internalUiState.update { it.copy(actionConfirmation = null) }

    viewModelScope.launch {
      StickerManagementRepository.unhideStickerPack(packId)
    }
  }

  fun updatePosition(fromIndex: Int, toIndex: Int) {
    internalUiState.update { it.copy(installedPacks = internalUiState.value.installedPacks.swap(fromIndex, toIndex)) }
  }

  fun saveInstalledPacksSortOrder() {
    viewModelScope.launch {
      StickerManagementRepository.setStickerPacksOrder(internalUiState.value.installedPacks.map { it.record })
    }
  }

  fun toggleSelection(pack: StickerPack) {
    internalUiState.update {
      val wasItemSelected = it.selectedPackIds.contains(pack.id)
      val selectedPackIds = if (wasItemSelected) it.selectedPackIds.minus(pack.id) else it.selectedPackIds.plus(pack.id)

      it.copy(
        multiSelectEnabled = selectedPackIds.isNotEmpty(),
        selectedPackIds = selectedPackIds
      )
    }
  }

  fun toggleSelectAll() {
    internalUiState.update {
      val visiblePackIds = it.filteredInstalledPacks.map { pack -> pack.id }.toSet()

      it.copy(
        multiSelectEnabled = true,
        selectedPackIds = if (it.selectedPackIds.containsAll(visiblePackIds)) {
          it.selectedPackIds.minus(visiblePackIds)
        } else {
          it.selectedPackIds.plus(visiblePackIds)
        }
      )
    }
  }

  fun setMultiSelectEnabled(isEnabled: Boolean) {
    internalUiState.update {
      it.copy(
        multiSelectEnabled = isEnabled,
        selectedPackIds = emptySet()
      )
    }
  }

  fun setSearchModeEnabled(isEnabled: Boolean) {
    internalUiState.update {
      it.copy(
        searchMode = isEnabled,
        searchQuery = if (isEnabled) it.searchQuery else ""
      )
    }
  }

  fun onSearchQueryChanged(query: String) {
    internalUiState.update { it.copy(searchQuery = query) }
  }

  fun onCopyPack(id: StickerPackId, key: StickerPackKey) {
    Util.copyToClipboard(AppDependencies.application, StickerUrl.createShareLink(id.value, key.value))
    internalUiState.update {
      it.copy(actionConfirmation = StickerManagementConfirmation.CopiedPack)
    }
  }

  fun onSnackbarDismiss() {
    internalUiState.update {
      it.copy(actionConfirmation = null)
    }
  }
}

data class StickerManagementUiState(
  val blessedPacks: List<StickerPack> = emptyList(),
  val cipherCatalogPacks: List<StickerPack> = emptyList(),
  val notBlessedPacks: List<StickerPack> = emptyList(),
  val installedPacks: List<StickerPack> = emptyList(),
  val hiddenPacks: List<StickerPack> = emptyList(),
  val multiSelectEnabled: Boolean = false,
  val selectedPackIds: Set<StickerPackId> = emptySet(),
  val userPrompt: StickerManagementPrompt? = null,
  val actionConfirmation: StickerManagementConfirmation? = null,
  val searchMode: Boolean = false,
  val searchQuery: String = ""
) {
  val searchActive: Boolean = searchQuery.isNotBlank()
  private fun matches(pack: StickerPack): Boolean {
    val q = searchQuery.trim()
    return q.isEmpty() || pack.record.title.contains(q, ignoreCase = true) ||
      pack.record.author.contains(q, ignoreCase = true)
  }
  val filteredBlessedPacks: List<StickerPack> = blessedPacks.filter { matches(it) }
  val filteredCipherCatalogPacks: List<StickerPack> = cipherCatalogPacks.filter { matches(it) }
  val filteredNotBlessedPacks: List<StickerPack> = notBlessedPacks.filter { matches(it) }
  val filteredInstalledPacks: List<StickerPack> = installedPacks.filter { matches(it) }
  val filteredHiddenPacks: List<StickerPack> = hiddenPacks.filter { matches(it) }
}

sealed interface StickerManagementPrompt {
  data class ConfirmRemovePacks(val packIds: Set<StickerPackId>) : StickerManagementPrompt
  data class ConfirmHidePack(val pack: StickerPack) : StickerManagementPrompt
}

sealed interface StickerManagementConfirmation {
  data class InstalledPack(val packTitle: String) : StickerManagementConfirmation
  data class UninstalledPack(val packTitle: String) : StickerManagementConfirmation
  data class UninstalledPacks(val numPacksUninstalled: Int) : StickerManagementConfirmation
  data class HiddenPack(val packId: StickerPackId) : StickerManagementConfirmation
  data object CopiedPack : StickerManagementConfirmation
}

data class StickerPack(
  val record: StickerPackRecord,
  val isBlessed: Boolean,
  val downloadStatus: DownloadStatus,
  /** Server is_verified (Cipher pack or blessed catalog): blue badge. */
  val isVerified: Boolean = false,
  /** Published user pack in the public Cipher catalog (Stickers > All). */
  val isCipherCatalog: Boolean = false,
  val isCipherMine: Boolean = false,
  val publishedAt: String = ""
) {
  val id = StickerPackId(record.packId)
  val key = StickerPackKey(record.packKey)
  val isInstalled = record.isInstalled

  sealed class DownloadStatus {
    data object NotDownloaded : DownloadStatus()
    data object InProgress : DownloadStatus()
    data object Downloaded : DownloadStatus()
  }
}
