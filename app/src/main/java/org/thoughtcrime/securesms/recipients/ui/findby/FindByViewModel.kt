/*
 * Copyright 2024 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.recipients.ui.findby

import androidx.annotation.WorkerThread
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.signal.core.util.UsernameUtil
import org.thoughtcrime.securesms.profiles.manage.UsernameRepository
import org.thoughtcrime.securesms.recipients.PhoneNumber
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientRepository
import org.thoughtcrime.securesms.registration.ui.countrycode.Country
import kotlinx.coroutines.runBlocking
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.supabase.CipherBackend
import org.thoughtcrime.securesms.supabase.CipherSupabaseClient

class FindByViewModel(
  mode: FindByMode
) : ViewModel() {

  private val internalState = mutableStateOf(
    FindByState.startingState(self = Recipient.self(), mode = mode)
  )

  val state: State<FindByState> = internalState

  fun onUserEntryChanged(userEntry: String) {
    val cleansed = if (state.value.mode == FindByMode.PHONE_NUMBER) {
      userEntry.filter { it.isDigit() }
    } else {
      userEntry
    }

    internalState.value = state.value.copy(userEntry = cleansed)
  }

  fun onCountrySelected(country: Country) {
    internalState.value = state.value.copy(selectedCountry = country)
  }

  suspend fun onNextClicked(): FindByResult {
    internalState.value = state.value.copy(isLookupInProgress = true)
    val findByResult = viewModelScope.async(context = Dispatchers.IO) {
      if (state.value.mode == FindByMode.USERNAME) {
        performUsernameLookup()
      } else {
        performPhoneLookup()
      }
    }.await()

    internalState.value = state.value.copy(isLookupInProgress = false)
    return findByResult
  }

  @WorkerThread
  private fun performUsernameLookup(): FindByResult {
    val username = state.value.userEntry.trim()

    if (!UsernameUtil.isValidUsernameForSearch(username)) {
      return FindByResult.InvalidEntry
    }

    val appContext = AppDependencies.application
    if (CipherSupabaseClient(appContext).isSignedIn) {
      val lookup = runBlocking {
        runCatching { CipherBackend.resolveUsernameRecipient(appContext, username) }
      }
      val recipientId = lookup.getOrNull()
      return when {
        recipientId != null -> FindByResult.Success(recipientId)
        // Offline/5xx/dead session is not "no such user": original
        // network-error screen, same as the upstream username path.
        lookup.exceptionOrNull() is java.io.IOException -> FindByResult.NetworkError
        else -> FindByResult.NotFound()
      }
    }

    return when (val result = UsernameRepository.fetchAciForUsername(usernameString = username.removePrefix("@"))) {
      UsernameRepository.UsernameAciFetchResult.NetworkError -> FindByResult.NetworkError
      UsernameRepository.UsernameAciFetchResult.NotFound -> FindByResult.NotFound()
      is UsernameRepository.UsernameAciFetchResult.Success -> FindByResult.Success(Recipient.externalUsername(result.aci, username).id)
    }
  }

  private suspend fun performPhoneLookup(): FindByResult {
    val stateSnapshot = state.value
    val countryCode = stateSnapshot.selectedCountry.countryCode
    val nationalNumber = stateSnapshot.userEntry.removePrefix(countryCode.toString())

    val e164 = "+$countryCode$nationalNumber"

    val appContext = AppDependencies.application
    if (CipherSupabaseClient(appContext).isSignedIn) {
      val lookup = runCatching {
        CipherBackend.resolvePhoneRecipient(appContext, e164)
      }
      val recipientId = lookup.getOrNull()
      return when {
        recipientId != null -> FindByResult.Success(recipientId)
        lookup.exceptionOrNull() is java.io.IOException -> FindByResult.NetworkError
        else -> FindByResult.NotFound()
      }
    }
    return FindByResult.NotFound()
  }

  fun filterCountries(filterBy: String) {
    if (filterBy.isEmpty()) {
      internalState.value = state.value.copy(
        query = filterBy,
        filteredCountries = emptyList()
      )
    } else {
      internalState.value = state.value.copy(
        query = filterBy,
        filteredCountries = state.value.supportedCountries.filter { country: Country ->
          country.name.contains(filterBy, ignoreCase = true) ||
            country.countryCode.toString().contains(filterBy.removePrefix("+")) ||
            (filterBy.equals("usa", ignoreCase = true) && country.name.equals("United States", ignoreCase = true))
        }
      )
    }
  }
}
