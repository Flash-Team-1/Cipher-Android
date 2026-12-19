/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.updates

import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.navigateBack
import org.signal.appsettings.updates.AppUpdatesSettingsEvent
import org.signal.appsettings.updates.AppUpdatesSettingsState
import org.signal.core.ui.compose.EventDrivenViewModel
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobs.ApkUpdateJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.supabase.CipherBackend
import kotlin.time.Duration.Companion.milliseconds

class AppUpdatesSettingsViewModel(
  private val parentEventEmitter: (AppSettingsNavigationEvent) -> Unit,
  private val isAutoUpdateSupported: Boolean = Build.VERSION.SDK_INT >= 31
) : EventDrivenViewModel<AppUpdatesSettingsEvent>(TAG) {

  companion object {
    private val TAG = Log.tag(AppUpdatesSettingsViewModel::class)
  }

  private var betaStatus: String =
    CipherBackend.cachedBetaStatus(AppDependencies.application)
  private var betaBusy: Boolean = false
  private var betaError: Boolean = false

  private val _state = MutableStateFlow(readState())

  val state: StateFlow<AppUpdatesSettingsState> = _state.asStateFlow()

  override suspend fun processEvent(event: AppUpdatesSettingsEvent) {
    when (event) {
      AppUpdatesSettingsEvent.ScreenResumed -> { refresh(); refreshBeta() }

      AppUpdatesSettingsEvent.NavigateBackClicked -> parentEventEmitter.navigateBack()

      is AppUpdatesSettingsEvent.AutoUpdateToggled -> {
        SignalStore.apkUpdate.autoUpdate = event.enabled
        refresh()
      }

      AppUpdatesSettingsEvent.CheckForUpdatesClicked -> AppDependencies.jobManager.add(ApkUpdateJob())

      AppUpdatesSettingsEvent.BetaSubscribeClicked -> changeBeta { CipherBackend.requestBeta(it) }

      AppUpdatesSettingsEvent.BetaCancelClicked -> changeBeta { CipherBackend.cancelBeta(it) }
    }
  }

  /** Beta request/cancel/leave: server-authoritative, the row only
   *  changes state after the server confirms. Requesting grants
   *  nothing until an admin accepts in Cipher Admin; leaving/cancelling
   *  returns to the stable channel and re-checks for updates. */
  private suspend fun changeBeta(action: suspend (android.content.Context) -> String) {
    if (betaBusy) return
    betaBusy = true
    betaError = false
    refresh()
    try {
      betaStatus = action(AppDependencies.application)
      AppDependencies.jobManager.add(ApkUpdateJob())
    } catch (e: Exception) {
      Log.w(TAG, "Failed to change beta status", e)
      betaError = true
    } finally {
      betaBusy = false
      refresh()
    }
  }

  /** Refresh the beta status from the server (admin decision, other
   *  devices); keeps the cached value when it cannot be read. */
  private suspend fun refreshBeta() {
    CipherBackend.refreshBetaStatus(AppDependencies.application)?.let {
      betaStatus = it
      refresh()
    }
  }

  private fun refresh() {
    _state.value = readState()
  }

  private fun readState(): AppUpdatesSettingsState {
    return AppUpdatesSettingsState(
      lastCheckedTime = SignalStore.apkUpdate.lastSuccessfulCheck.milliseconds,
      autoUpdateEnabled = SignalStore.apkUpdate.autoUpdate,
      isAutoUpdateSupported = isAutoUpdateSupported,
      betaStatus = betaStatus,
      betaBusy = betaBusy,
      betaError = betaError
    )
  }
}
