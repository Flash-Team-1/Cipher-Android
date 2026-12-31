package org.thoughtcrime.securesms.supabase

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.signal.core.ui.compose.Dialogs
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.ServiceId
import org.signal.libsignal.usernames.Username
import org.signal.registration.screens.addusername.AddUsernameScreen
import org.signal.registration.screens.addusername.AddUsernameScreenEvents
import org.signal.registration.screens.addusername.AddUsernameState
import org.signal.registration.screens.aepentry.AepInput
import org.signal.registration.screens.signallogincredentials.SignalLoginCredentialEntryScreen
import org.signal.registration.screens.signallogincredentials.SignalLoginCredentialEntryScreenEvents
import org.signal.registration.screens.signallogincredentials.SignalLoginCredentialEntryState
import org.signal.registration.screens.signallogincredentials.SignalLoginError
import org.signal.registration.screens.signallogininfo.SignalLoginInfoScreen
import org.signal.registration.screens.signallogininfo.SignalLoginInfoScreenEvents
import org.signal.registration.screens.signallogininfo.SignalLoginInfoState
import org.signal.registration.screens.signalloginmanualsave.SignalLoginViewDetailsForManualSaveScreen
import org.signal.registration.screens.signalloginmanualsave.SignalLoginViewDetailsForManualSaveScreenEvents
import org.signal.registration.screens.signalloginmanualsave.SignalLoginViewDetailsForManualSaveState
import org.signal.registration.screens.signalloginpayment.PaymentAvailability
import org.signal.registration.screens.signalloginpayment.SignalLoginPaymentScreen
import org.signal.registration.screens.signalloginpayment.SignalLoginPaymentScreenEvents
import org.signal.registration.screens.signalloginpayment.SignalLoginPaymentState
import org.signal.registration.screens.countrycode.Country
import org.signal.registration.screens.countrycode.CountryCodePickerRepository
import org.signal.registration.screens.countrycode.CountryCodePickerScreen
import org.signal.registration.screens.countrycode.CountryCodePickerScreenEvents
import org.signal.registration.screens.countrycode.CountryCodeState
import org.signal.registration.screens.countrycode.CountryUtils
import org.signal.registration.screens.phonenumber.PhoneNumberEntryScreenEvents
import org.signal.registration.screens.phonenumber.PhoneNumberEntryState
import org.signal.registration.screens.phonenumber.PhoneNumberScreen
import org.signal.registration.screens.verificationcode.SmsAndCallRateLimits
import org.signal.registration.screens.verificationcode.VerificationCodeScreen
import org.signal.registration.screens.verificationcode.VerificationCodeScreenEvents
import org.signal.registration.screens.verificationcode.VerificationCodeState
import org.signal.registration.screens.welcome.WelcomeScreen
import org.signal.registration.screens.welcome.WelcomeScreenEvents
import org.signal.registration.screens.welcome.WelcomeScreenState
import org.signal.uicomponents.codeentryfield.CodeEntryFieldState
import org.thoughtcrime.securesms.R

/**
 * Free reverse-Telegram phone verification, hosted in the original
 * registration screens (Welcome / PhoneNumber / CountryCodePicker /
 * VerificationCode). The server returns a one-time code and a
 * https://t.me/<bot>?start=<code> link; the user opens it in Telegram and
 * sends the code to the official Cipher bot from their own number, and the
 * app polls the server until verification completes, so it costs nothing.
 * (The earlier reverse-WhatsApp route is dormant server-side.)
 *
 * The bot token and bot settings live server-side (Edge Function secrets);
 * the app reads availability from the server, so activating the bot later
 * needs no rebuild. Until then config reports enabled=false and the flow
 * is closed with an honest not-activated message; Cipher Login (register
 * without a number) remains available.
 */
object CipherPhoneAuth {

  // Same timeouts as the rest of the Cipher backend client. The OkHttp
  // defaults (10s) are too short for an Edge Function cold start on a
  // slow mobile network: the config request timed out before it ever
  // reached the server and the Cipher Login card died as Unavailable.
  private val http = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .build()

  private suspend fun call(context: Context, body: JSONObject, authed: Boolean = false): JSONObject {
    suspend fun attempt(token: String): JSONObject = withContext(Dispatchers.IO) {
      val builder = Request.Builder()
        .url("${CipherSupabaseConfig.url}/functions/v1/cipher-phone-auth")
        .header("apikey", CipherSupabaseConfig.publishableKey)
        .header("content-type", "application/json")
        .header("authorization", "Bearer $token")
        .post(body.toString().toRequestBody("application/json".toMediaType()))
      http.newCall(builder.build()).execute().use { response ->
        val text = response.body?.string().orEmpty()
        val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
        if (!response.isSuccessful) {
          throw CipherSupabaseException(
            response.code,
            json.optString("error").ifBlank { json.optString("code") }
              .ifBlank { json.optString("message") }
              .ifBlank { "phone_auth_${response.code}" }
          )
        }
        json
      }
    }
    // Unauthed login / Cipher Login: no session exists yet, a
    // 401/403 is a login answer, never a session refresh.
    if (!authed) return attempt(CipherSupabaseConfig.publishableKey)
    // Authed link/find/admin (8.38.32): global helper -- 401/403
    // refresh once + retry the original call once; dead session
    // routes to the original login; transient failure keeps the
    // session and all local data.
    return CipherBackend.withSessionRetry(context) { token -> attempt(token) }
  }

  /**
   * Server-side restriction / service down (402 quota, 503 gateway):
   * not the user's connection and not their account. Registration and
   * Cipher Login show the honest service-limit dialog for this instead
   * of the original network-error dialog, and never close registration
   * or mark credentials incorrect because of it. Sessions untouched.
   */
  internal fun isServiceUnavailable(e: Throwable): Boolean =
    e is CipherSupabaseException && (e.statusCode == 402 || e.statusCode == 503 ||
      e.message.orEmpty().contains("exceed_egress_quota") ||
      e.message.orEmpty().contains("quota", ignoreCase = true))

  suspend fun config(context: Context): JSONObject =
    call(context, JSONObject().put("action", "config"))

  suspend fun start(context: Context, purpose: String, e164: String): JSONObject =
    call(
      context,
      JSONObject().put("action", "start").put("purpose", purpose).put("phone_e164", e164),
      authed = purpose == "link"
    )

  suspend fun exchange(context: Context, purpose: String, challengeId: String, pollSecret: String): JSONObject =
    call(
      context,
      JSONObject().put("action", "exchange")
        .put("challenge_id", challengeId).put("poll_secret", pollSecret),
      authed = purpose == "link"
    )

  suspend fun confirm(context: Context, purpose: String, challengeId: String, pollSecret: String) {
    runCatching {
      call(
        context,
        JSONObject().put("action", "confirm")
          .put("challenge_id", challengeId).put("poll_secret", pollSecret),
        authed = purpose == "link"
      )
    }
  }

  /** Find-by-phone on Cipher's server. Returns the profile JSON or null
   *  when not found / discovery privacy hides it. */
  suspend fun findByPhone(context: Context, e164: String): JSONObject? {
    // Transient/auth failure propagates (FindBy shows its original
    // network-error screen); only a real not-found/hidden returns null.
    // The number is sent to the server for matching, never stored/shown.
    val result = call(
      context, JSONObject().put("action", "find_phone").put("phone_e164", e164), authed = true
    )
    return if (result.optString("status") == "found") result.optJSONObject("profile") else null
  }

  /**
   * Cipher Login server config (enabled / fee_enabled). The Edge
   * Function is the primary route; transient failures (network, 5xx,
   * 429) are retried, and if it still cannot be reached the same
   * config is read through the anon-executable PostgREST RPC
   * cipher_login_status, the path the rest of the app already uses
   * against this project. Only a failure of both routes throws, so
   * a free server config enables the free card on a sideloaded build
   * instead of collapsing to Unavailable. The server stays
   * authoritative: enabled=false or fee_enabled=true from either
   * route closes new registration, and create re-checks server-side.
   */
  suspend fun cipherLoginConfig(context: Context): JSONObject {
    var lastError: IOException? = null
    for (attempt in 0 until 3) {
      try {
        return normalizeLoginConfig(
          call(context, JSONObject().put("action", "cipher_login_config"))
        )
      } catch (e: CipherSupabaseException) {
        lastError = e
        // An explicit 4xx answer (other than rate limiting) will not
        // change on retry; go straight to the RPC route.
        if (e.statusCode in 400..499 && e.statusCode != 429) break
      } catch (e: IOException) {
        lastError = e
      }
      if (attempt < 2) delay(800L * (attempt + 1))
    }
    return try {
      normalizeLoginConfig(cipherLoginStatusRpc())
    } catch (e: IOException) {
      throw lastError ?: e
    }
  }

  /** Anon RPC read of the same config row; no session exists yet. */
  private suspend fun cipherLoginStatusRpc(): JSONObject = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url("${CipherSupabaseConfig.url}/rest/v1/rpc/cipher_login_status")
      .header("apikey", CipherSupabaseConfig.publishableKey)
      .header("content-type", "application/json")
      .header("authorization", "Bearer ${CipherSupabaseConfig.publishableKey}")
      .post("{}".toRequestBody("application/json".toMediaType()))
      .build()
    http.newCall(request).execute().use { response ->
      val text = response.body?.string().orEmpty()
      val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
      if (!response.isSuccessful) {
        throw CipherSupabaseException(
          response.code,
          json.optString("error").ifBlank { json.optString("code") }
            .ifBlank { json.optString("message") }
            .ifBlank { "cipher_login_status_${response.code}" }
        )
      }
      json
    }
  }

  /** Accept the flat config object, or one nested under config/status. */
  private fun normalizeLoginConfig(json: JSONObject): JSONObject {
    if (json.has("enabled")) return json
    return json.optJSONObject("config")
      ?: json.optJSONObject("status")
      ?: json
  }

  suspend fun cipherLoginCreate(context: Context): JSONObject =
    call(
      context,
      JSONObject().put("action", "cipher_login_create")
        .put("device_id", deviceId(context))
    )

  suspend fun cipherLoginLogin(
    context: Context, accountId: String, recoveryKey: String
  ): JSONObject =
    call(
      context,
      JSONObject().put("action", "cipher_login_login")
        .put("account_id", accountId)
        .put("recovery_key", recoveryKey)
        .put("device_id", deviceId(context))
    )

  private fun deviceId(context: Context): String {
    val prefs = context.getSharedPreferences("cipher_device", Context.MODE_PRIVATE)
    return prefs.getString("install_id", null) ?: java.util.UUID.randomUUID().toString()
      .also { prefs.edit().putString("install_id", it).apply() }
  }

  /** Approve a Cipher Admin sign-in code from this signed-in account. */
  suspend fun adminApprove(context: Context, code: String): JSONObject =
    call(
      context,
      JSONObject().put("action", "admin_approve").put("code", code),
      authed = true
    )

  /** Linked-number state for Settings: only "linked" + last two digits. */
  suspend fun myPhone(context: Context): JSONObject =
    CipherBackend.client(context).rpc("cipher_my_phone", JSONObject())
}

/**
 * Legacy-account migration gate. The server is authoritative (phone link
 * state + whether Telegram verification is configured); this cache only
 * lets the synchronous cold-open gate decide whether to route through
 * CipherAuthActivity for a fresh server check. Rechecked at least daily
 * and whenever the signed-in account changes, so signing out/in or
 * switching variants cannot bypass linking.
 */
object CipherPhoneGate {
  private const val PREFS = "cipher_phone_gate"
  private const val RECHECK_MILLIS = 24L * 60 * 60 * 1000

  @JvmStatic
  fun needsGateCheck(context: Context): Boolean {
    val session = CipherBackend.client(context).session ?: return false
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (prefs.getString("user_id", null) != session.userId) return true
    if (prefs.getBoolean("linked", false)) return false
    val checkedAt = prefs.getLong("checked_at", 0L)
    return System.currentTimeMillis() - checkedAt > RECHECK_MILLIS
  }

  fun markChecked(context: Context, linked: Boolean) {
    val session = CipherBackend.client(context).session ?: return
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putString("user_id", session.userId)
      .putBoolean("linked", linked)
      .putLong("checked_at", System.currentTimeMillis())
      .apply()
  }
}

enum class CipherPhonePurpose(val serverValue: String) {
  LOGIN("login"),
  LINK("link"),
  ADMIN("admin")
}

private enum class PhoneStep { WELCOME, PHONE, COUNTRY, CODE }

/**
 * Original registration screens driving reverse-Telegram verification.
 * [onVerified] receives the exchange result once the server confirms:
 * login/admin carry a one-time token_hash to exchange for a session,
 * link carries status "linked". [onRegisterWithoutNumber] is the original
 * "register without number" entry, opening Cipher Login.
 */
@Composable
fun CipherPhoneAuthFlow(
  purpose: CipherPhonePurpose,
  showWelcome: Boolean,
  onVerified: (JSONObject) -> Unit,
  onRegisterWithoutNumber: (() -> Unit)?,
  onBack: () -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val util = remember { PhoneNumberUtil.getInstance() }

  var step by remember { mutableStateOf(if (showWelcome) PhoneStep.WELCOME else PhoneStep.PHONE) }
  var phoneState by remember {
    val region = CountryUtils.localeToRegionCode(Locale.getDefault()) ?: "EG"
    val code = util.getCountryCodeForRegion(region)
    mutableStateOf(
      PhoneNumberEntryState(
        regionCode = region,
        countryCode = if (code > 0) code.toString() else "20",
        countryName = Locale("", region).getDisplayCountry(Locale.getDefault()),
        countryEmoji = CountryUtils.countryToEmoji(region),
        initialized = true,
        isPhoneNumberlessRegistrationAvailable = onRegisterWithoutNumber != null
      )
    )
  }
  var countryState by remember { mutableStateOf(CountryCodeState()) }
  var challengeId by remember { mutableStateOf<String?>(null) }
  var pollSecret by remember { mutableStateOf<String?>(null) }
  var code by remember { mutableStateOf("") }
  var telegramLink by remember { mutableStateOf<String?>(null) }
  var e164 by remember { mutableStateOf("") }
  var secondsLeft by remember { mutableStateOf(0) }
  var expired by remember { mutableStateOf(false) }
  var codeError by remember { mutableStateOf<String?>(null) }
  var finished by remember { mutableStateOf(false) }

  val notConfiguredMessage = stringResource(R.string.cipher_phone_not_configured)
  val serviceUnavailableMessage =
    stringResource(R.string.cipher_service_temporarily_unavailable)
  val telegramMissingMessage = stringResource(R.string.cipher_phone_telegram_missing)
  val expiredMessage = stringResource(R.string.cipher_phone_code_expired)
  val rejectedMessage = stringResource(R.string.cipher_phone_rejected)
  val inUseMessage = stringResource(R.string.cipher_phone_in_use)
  val accountHasPhoneMessage = stringResource(R.string.cipher_phone_account_has_phone)
  val networkMessage = stringResource(R.string.cipher_phone_network_error)

  fun recomputePhone(state: PhoneNumberEntryState): PhoneNumberEntryState {
    val digits = state.nationalNumber.filter { it.isDigit() }
    val parsed = try {
      util.parse(digits, state.regionCode.ifBlank { null })
    } catch (e: NumberParseException) {
      null
    }
    val possible = parsed != null && util.isPossibleNumber(parsed)
    val valid = parsed != null && util.isValidNumber(parsed)
    return state.copy(
      formattedNumber = parsed?.let {
        util.format(it, PhoneNumberUtil.PhoneNumberFormat.NATIONAL)
      } ?: digits,
      isNumberPossible = possible,
      isNumberInvalid = digits.isNotEmpty() && parsed != null && !possible
    ).also {
      if (valid && parsed != null) {
        e164 = util.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164)
      }
    }
  }

  fun openTelegram() {
    val link = telegramLink
    if (link.isNullOrBlank()) {
      codeError = notConfiguredMessage
      return
    }
    // Target a Telegram client directly so a missing app is reported
    // honestly instead of silently opening the t.me link in a browser.
    for (telegramPackage in listOf("org.telegram.messenger", "org.thunderdog.challegram")) {
      try {
        context.startActivity(
          Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(telegramPackage)
        )
        return
      } catch (e: ActivityNotFoundException) {
        // Try the next known Telegram client.
      }
    }
    codeError = telegramMissingMessage
  }

  fun startChallenge() {
    val number = e164
    if (number.isBlank()) {
      phoneState = phoneState.copy(
        dialogs = phoneState.dialogs.copy(invalidPhoneNumber = true)
      )
      return
    }
    phoneState = phoneState.copy(showSpinner = true)
    scope.launch {
      try {
        // Config is a read: bounded retry on transient failure only
        // (IOException / 429 / 5xx, 800/1600ms). A 402 restriction
        // will not clear in seconds and must not be hammered; it goes
        // straight to the honest service dialog below. The start POST
        // is never blind-replayed (challenge creation).
        var configResult: JSONObject? = null
        var configError: IOException? = null
        for (attempt in 0 until 3) {
          try {
            configResult = CipherPhoneAuth.config(context)
            configError = null
            break
          } catch (e: CipherSupabaseException) {
            configError = e
            if (e.statusCode != 429 && e.statusCode !in 500..599) break
          } catch (e: IOException) {
            configError = e
          }
          if (attempt < 2) delay(800L * (attempt + 1))
        }
        val config = configResult ?: throw (configError ?: IOException("config"))
        if (!config.optBoolean("enabled")) {
          phoneState = phoneState.copy(showSpinner = false)
          codeError = notConfiguredMessage
          return@launch
        }
        val result = CipherPhoneAuth.start(context, purpose.serverValue, number)
        challengeId = result.getString("challenge_id")
        pollSecret = result.getString("poll_secret")
        code = result.getString("code")
        telegramLink = result.optString("telegram_link").ifBlank { null }
        secondsLeft = 600
        expired = false
        codeError = null
        finished = false
        phoneState = phoneState.copy(showSpinner = false)
        step = PhoneStep.CODE
        openTelegram()
      } catch (e: CipherSupabaseException) {
        phoneState = phoneState.copy(
          showSpinner = false,
          dialogs = if (e.statusCode == 429) {
            phoneState.dialogs.copy(rateLimitedRetryAfter = 60.seconds)
          } else if (e.message == "not_configured") {
            codeError = notConfiguredMessage
            phoneState.dialogs
          } else if (CipherPhoneAuth.isServiceUnavailable(e)) {
            codeError = serviceUnavailableMessage
            phoneState.dialogs
          } else {
            phoneState.dialogs.copy(networkError = true)
          }
        )
      } catch (e: IOException) {
        phoneState = phoneState.copy(
          showSpinner = false,
          dialogs = phoneState.dialogs.copy(networkError = true)
        )
      }
    }
  }

  // Poll the server while the code screen is up; advance automatically.
  LaunchedEffect(step, challengeId) {
    if (step != PhoneStep.CODE) return@LaunchedEffect
    val id = challengeId ?: return@LaunchedEffect
    val secret = pollSecret ?: return@LaunchedEffect
    while (!finished) {
      delay(2500)
      val result = runCatching {
        CipherPhoneAuth.exchange(context, purpose.serverValue, id, secret)
      }.getOrNull() ?: continue
      when (result.optString("status")) {
        "verified", "linked" -> {
          finished = true
          // Hand the challenge to the caller so it can confirm the
          // exchange once the session exists (finish_exchange recording).
          result.put("challenge_id", id)
          if (secret.isNotBlank()) result.put("poll_secret", secret)
          onVerified(result)
        }
        "expired", "locked", "superseded", "failed" -> {
          expired = true
          codeError = expiredMessage
          finished = true
        }
        "rejected" -> {
          codeError = rejectedMessage
          expired = true
          finished = true
        }
        "error" -> {
          codeError = when (result.optString("error")) {
            "phone_in_use" -> inUseMessage
            "account_has_phone" -> accountHasPhoneMessage
            else -> networkMessage
          }
          expired = true
          finished = true
        }
        else -> Unit // pending: keep waiting
      }
    }
  }

  LaunchedEffect(step, challengeId) {
    if (step != PhoneStep.CODE) return@LaunchedEffect
    while (secondsLeft > 0 && !finished) {
      delay(1000)
      secondsLeft -= 1
      if (secondsLeft == 0) {
        expired = true
        codeError = expiredMessage
      }
    }
  }

  when (step) {
    PhoneStep.WELCOME -> WelcomeScreen(
      state = WelcomeScreenState(isLinkAndSyncAvailable = false, showRestoreOrTransfer = false),
      onEvent = { event ->
        when (event) {
          WelcomeScreenEvents.Continue -> step = PhoneStep.PHONE
          WelcomeScreenEvents.ViewTermsAndPrivacy -> Unit
          else -> Unit
        }
      }
    )

    PhoneStep.PHONE -> PhoneNumberScreen(
      state = phoneState,
      onEvent = { event ->
        when (event) {
          is PhoneNumberEntryScreenEvents.CountryCodeChanged -> {
            val digits = event.value.filter { it.isDigit() }
            val region = util.getRegionCodeForCountryCode(digits.toIntOrNull() ?: 0)
            phoneState = recomputePhone(
              phoneState.copy(
                countryCode = digits,
                regionCode = if (region.isNullOrBlank() || region == "ZZ") phoneState.regionCode else region,
                countryEmoji = if (region.isNullOrBlank() || region == "ZZ") phoneState.countryEmoji
                else CountryUtils.countryToEmoji(region)
              )
            )
          }
          is PhoneNumberEntryScreenEvents.NationalNumberChanged -> {
            phoneState = recomputePhone(phoneState.copy(nationalNumber = event.newValue))
          }
          is PhoneNumberEntryScreenEvents.CountrySelected -> {
            phoneState = recomputePhone(
              phoneState.copy(
                countryCode = event.countryCode.toString(),
                regionCode = event.regionCode,
                countryName = event.countryName,
                countryEmoji = event.countryEmoji
              )
            )
          }
          is PhoneNumberEntryScreenEvents.FullPhoneNumberEntered -> {
            // Prefill only; never auto-submit a hinted/SIM number.
            val parsed = try {
              util.parse(event.e164, null)
            } catch (e: NumberParseException) {
              null
            }
            if (parsed != null) {
              val region = util.getRegionCodeForNumber(parsed) ?: phoneState.regionCode
              phoneState = recomputePhone(
                phoneState.copy(
                  regionCode = region,
                  countryCode = parsed.countryCode.toString(),
                  countryName = Locale("", region).getDisplayCountry(Locale.getDefault()),
                  countryEmoji = CountryUtils.countryToEmoji(region),
                  nationalNumber = parsed.nationalNumber.toString()
                )
              )
            }
          }
          PhoneNumberEntryScreenEvents.NextClicked -> {
            phoneState = phoneState.copy(
              dialogs = phoneState.dialogs.copy(confirmNumber = true)
            )
          }
          PhoneNumberEntryScreenEvents.PhoneNumberConfirmed -> {
            phoneState = phoneState.copy(
              dialogs = phoneState.dialogs.copy(confirmNumber = false)
            )
            startChallenge()
          }
          PhoneNumberEntryScreenEvents.PhoneNumberCancelled -> {
            phoneState = phoneState.copy(
              dialogs = phoneState.dialogs.copy(confirmNumber = false)
            )
          }
          PhoneNumberEntryScreenEvents.CountryPicker -> {
            step = PhoneStep.COUNTRY
            scope.launch {
              val repo = CountryCodePickerRepository()
              val all = runCatching { repo.getCountries() }.getOrDefault(emptyList())
              val common = runCatching { repo.getCommonCountries() }.getOrDefault(emptyList())
              countryState = CountryCodeState(
                countryList = all,
                commonCountryList = common,
                filteredList = all
              )
            }
          }
          PhoneNumberEntryScreenEvents.RegisterWithoutNumber -> onRegisterWithoutNumber?.invoke()
          PhoneNumberEntryScreenEvents.NetworkErrorDialogDismissed ->
            phoneState = phoneState.copy(dialogs = phoneState.dialogs.copy(networkError = false))
          PhoneNumberEntryScreenEvents.UnknownErrorDialogDismissed ->
            phoneState = phoneState.copy(dialogs = phoneState.dialogs.copy(unknownError = false))
          PhoneNumberEntryScreenEvents.RateLimitedDialogDismissed ->
            phoneState = phoneState.copy(dialogs = phoneState.dialogs.copy(rateLimitedRetryAfter = null))
          PhoneNumberEntryScreenEvents.InvalidPhoneNumberDialogDismissed ->
            phoneState = phoneState.copy(dialogs = phoneState.dialogs.copy(invalidPhoneNumber = false))
          PhoneNumberEntryScreenEvents.UnableToSendSmsDialogDismissed ->
            phoneState = phoneState.copy(dialogs = phoneState.dialogs.copy(unableToSendSms = false))
          else -> Unit
        }
      }
    )

    PhoneStep.COUNTRY -> CountryCodePickerScreen(
      state = countryState,
      onEvent = { event ->
        when (event) {
          is CountryCodePickerScreenEvents.Search -> {
            val query = event.query.trim()
            countryState = countryState.copy(
              query = event.query,
              filteredList = if (query.isEmpty()) countryState.countryList
              else countryState.countryList.filter {
                it.name.contains(query, ignoreCase = true) ||
                  it.countryCode.toString().startsWith(query.removePrefix("+"))
              }
            )
          }
          is CountryCodePickerScreenEvents.CountrySelected -> {
            val country: Country = event.country
            phoneState = recomputePhone(
              phoneState.copy(
                countryCode = country.countryCode.toString(),
                regionCode = country.regionCode,
                countryName = country.name,
                countryEmoji = country.emoji
              )
            )
            step = PhoneStep.PHONE
          }
          CountryCodePickerScreenEvents.Dismissed -> step = PhoneStep.PHONE
        }
      }
    )

    PhoneStep.CODE -> VerificationCodeScreen(
      state = VerificationCodeState(
        e164 = e164,
        isSubmittingCode = !expired && codeError == null,
        rateLimits = SmsAndCallRateLimits(
          // "Open Telegram" slot: always available while waiting.
          smsResendTimeRemaining = if (expired) null else 0.seconds,
          // Countdown slot: time left, then "get a new code".
          callRequestTimeRemaining = if (expired) 0.seconds else secondsLeft.seconds
        ),
        codeEntry = CodeEntryFieldState(code = code)
      ),
      onEvent = { event ->
        when (event) {
          VerificationCodeScreenEvents.ResendSms -> openTelegram()
          VerificationCodeScreenEvents.CallMe -> {
            if (expired) {
              finished = false
              step = PhoneStep.PHONE
              startChallenge()
            }
          }
          VerificationCodeScreenEvents.WrongNumber -> {
            finished = true
            step = PhoneStep.PHONE
          }
          VerificationCodeScreenEvents.UnknownErrorSnackbarDismissed -> codeError = null
          else -> Unit
        }
      }
    )
  }

  codeError?.let { message ->
    Dialogs.SimpleMessageDialog(
      message = message,
      dismiss = stringResource(android.R.string.ok),
      onDismiss = { codeError = null }
    )
  }
}


/**
 * Cipher Login: register without a phone number in the original Signal
 * Login screens (payment/info/manual-save/credential-entry), free now.
 * The server config decides enabled/fee; no price, payment, or Google
 * Play step is shown while the fee is disabled, in any distribution
 * flavor (play/website/github) of a sideloaded build. A failed config
 * fetch is retryable, never a terminal "Unavailable" card; only an
 * explicit server answer (enabled=false, or a future fee_enabled=true
 * before a payment route exists) closes new registration, and tapping
 * the card then explains that in Cipher wording. Restoring an existing
 * Cipher Login is never gated by the config. Account ID + recovery key
 * are issued by Cipher's server; the recovery key is stored only as a
 * hash there.
 */
@Composable
fun CipherLoginFlow(
  onBack: () -> Unit,
  onVerified: (JSONObject) -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var stage by remember { mutableStateOf("payment") }
  var paymentState by remember {
    mutableStateOf(
      SignalLoginPaymentState(
        price = SignalLoginPaymentState.Price.Loading,
        paymentAvailability = PaymentAvailability.Available
      )
    )
  }
  var created by remember { mutableStateOf<JSONObject?>(null) }
  // True only when the server explicitly answered that new Cipher Login
  // registration is closed (disabled, or fee enabled with no payment
  // route yet). A fetch failure must never set this.
  var configUnavailable by remember { mutableStateOf(false) }
  var configLoading by remember { mutableStateOf(false) }
  var showLearnMore by remember { mutableStateOf(false) }
  var serviceError by remember { mutableStateOf(false) }
  val serviceUnavailableMessage =
    stringResource(R.string.cipher_service_temporarily_unavailable)
  var credentialState by remember {
    mutableStateOf(SignalLoginCredentialEntryState(mode = SignalLoginCredentialEntryState.Mode.Login))
  }

  fun loadConfig() {
    if (configLoading) return
    configLoading = true
    paymentState = paymentState.copy(
      price = SignalLoginPaymentState.Price.Loading,
      dialogs = paymentState.dialogs.copy(purchaseUnavailable = false)
    )
    scope.launch {
      try {
        val config = runCatching { CipherPhoneAuth.cipherLoginConfig(context) }.getOrNull()
        val free = config?.optBoolean("enabled") == true && !config.optBoolean("fee_enabled")
        configUnavailable = config != null && !free
        paymentState = paymentState.copy(
          price = when {
            // Network/server failure: the card offers its original
            // retry button instead of dying as "Unavailable".
            config == null -> SignalLoginPaymentState.Price.TransientError
            free -> SignalLoginPaymentState.Price.Available(
              context.getString(R.string.cipher_login_free))
            else -> SignalLoginPaymentState.Price.Unavailable
          }
        )
      } finally {
        configLoading = false
      }
    }
  }

  LaunchedEffect(Unit) { loadConfig() }

  fun startCreate() {
    paymentState = paymentState.copy(showSpinner = true)
    scope.launch {
      runCatching { CipherPhoneAuth.cipherLoginCreate(context) }
        .onSuccess { result ->
          created = result
          paymentState = paymentState.copy(showSpinner = false)
          stage = "info"
        }
        .onFailure { error ->
          // Server restriction (402 quota / 503) first: honest service
          // dialog, price/card unchanged -- never close registration
          // on quota (its message can contain "unavailable").
          if (CipherPhoneAuth.isServiceUnavailable(error)) {
            serviceError = true
            paymentState = paymentState.copy(showSpinner = false)
            return@onFailure
          }
          // The server is authoritative at create time too: if it now
          // reports registration closed / a fee due, close the card
          // with the Cipher explanation instead of a network error.
          val message = error.message.orEmpty().lowercase()
          val serverClosed = listOf(
            "fee", "payment", "purchase", "not_enabled", "disabled", "unavailable"
          ).any { message.contains(it) }
          if (serverClosed) configUnavailable = true
          paymentState = paymentState.copy(
            showSpinner = false,
            price = if (serverClosed) {
              SignalLoginPaymentState.Price.Unavailable
            } else {
              paymentState.price
            },
            dialogs = if (serverClosed) {
              paymentState.dialogs.copy(purchaseUnavailable = true)
            } else {
              paymentState.dialogs.copy(networkError = true)
            }
          )
        }
    }
  }

  fun submitCredentials() {
    val accountId = credentialState.accountId
    val recoveryKey = credentialState.recoveryKey.normalized
    if (credentialState.mode == SignalLoginCredentialEntryState.Mode.ConfirmSaved) {
      val expectedId = created?.optString("account_id").orEmpty()
      val expectedKey = created?.optString("recovery_key").orEmpty().lowercase()
      if (accountId.equals(expectedId, ignoreCase = true) && recoveryKey == expectedKey) {
        created?.let(onVerified)
      } else {
        credentialState = credentialState.copy(areCredentialsIncorrect = true)
      }
      return
    }
    credentialState = credentialState.copy(isLoggingIn = true, areCredentialsIncorrect = false)
    scope.launch {
      runCatching { CipherPhoneAuth.cipherLoginLogin(context, accountId, recoveryKey) }
        .onSuccess { result ->
          credentialState = credentialState.copy(isLoggingIn = false)
          if (result.optString("status") == "verified") onVerified(result)
          else credentialState = credentialState.copy(areCredentialsIncorrect = true)
        }
        .onFailure { error ->
          // Server restriction first: not wrong credentials, not the
          // user's network.
          if (CipherPhoneAuth.isServiceUnavailable(error)) {
            serviceError = true
            credentialState = credentialState.copy(
              isLoggingIn = false, areCredentialsIncorrect = false, loginError = null)
            return@onFailure
          }
          val message = error.message.orEmpty().lowercase()
          val incorrect = listOf(
            "invalid", "incorrect", "not_found", "unauthorized"
          ).any { message.contains(it) }
          credentialState = credentialState.copy(
            isLoggingIn = false,
            areCredentialsIncorrect = incorrect,
            loginError = if (incorrect) null else SignalLoginError.NetworkError
          )
        }
    }
  }

  when (stage) {
    "payment" -> SignalLoginPaymentScreen(
      state = paymentState,
      onEvent = { event ->
        when (event) {
          SignalLoginPaymentScreenEvents.BackClicked -> onBack()
          is SignalLoginPaymentScreenEvents.OptionSelected -> {
            paymentState = paymentState.copy(selectedOption = event.option)
            if (event.option == SignalLoginPaymentState.Option.Purchase && configUnavailable) {
              paymentState = paymentState.copy(
                dialogs = paymentState.dialogs.copy(purchaseUnavailable = true))
            }
          }
          SignalLoginPaymentScreenEvents.ContinueClicked -> {
            if (paymentState.selectedOption == SignalLoginPaymentState.Option.ExistingLogin) {
              credentialState = SignalLoginCredentialEntryState(
                mode = SignalLoginCredentialEntryState.Mode.Login)
              stage = "credentials"
            } else if (paymentState.price is SignalLoginPaymentState.Price.Available) {
              startCreate()
            } else if (configUnavailable) {
              paymentState = paymentState.copy(
                dialogs = paymentState.dialogs.copy(purchaseUnavailable = true))
            }
          }
          SignalLoginPaymentScreenEvents.PriceRetryClicked -> loadConfig()
          SignalLoginPaymentScreenEvents.Foregrounded -> {
            // Returning to the app re-checks a closed/failed card, so a
            // server config flip (free registration reopened) applies
            // without restarting registration. An available free card
            // is left exactly as it is.
            if (paymentState.price !is SignalLoginPaymentState.Price.Available &&
              !paymentState.showSpinner && created == null
            ) {
              loadConfig()
            }
          }
          SignalLoginPaymentScreenEvents.LearnMoreClicked -> showLearnMore = true
          SignalLoginPaymentScreenEvents.NetworkErrorDialogDismissed ->
            paymentState = paymentState.copy(
              dialogs = paymentState.dialogs.copy(networkError = false))
          SignalLoginPaymentScreenEvents.PurchaseUnavailableDialogDismissed ->
            paymentState = paymentState.copy(
              dialogs = paymentState.dialogs.copy(purchaseUnavailable = false))
          else -> Unit
        }
      }
    )

    "info" -> {
      val result = created
      val accountId = result?.optString("account_id").orEmpty()
      val dashed = listOf(8, 4, 4, 4, 12).fold(accountId to mutableListOf<String>()) { (rest, parts), size ->
        rest.drop(size) to parts.apply { add(rest.take(size)) }
      }.second.joinToString("-")
      SignalLoginInfoScreen(
        state = SignalLoginInfoState(
          aci = runCatching { ServiceId.ACI.parseOrThrow(dashed) }.getOrNull(),
          aep = result?.optString("recovery_key")?.let { AccountEntropyPool(it) },
          isPasswordManagerAvailable = false
        ),
        onEvent = { event ->
          when (event) {
            SignalLoginInfoScreenEvents.SaveManuallyClicked,
            SignalLoginInfoScreenEvents.ViewDetailsClicked -> stage = "manual"
            else -> Unit
          }
        }
      )
    }

    "manual" -> SignalLoginViewDetailsForManualSaveScreen(
      state = SignalLoginViewDetailsForManualSaveState(
        accountId = created?.optString("account_id").orEmpty(),
        recoveryKey = created?.optString("recovery_key").orEmpty()
      ),
      onEvent = { event ->
        when (event) {
          SignalLoginViewDetailsForManualSaveScreenEvents.BackClicked -> stage = "info"
          SignalLoginViewDetailsForManualSaveScreenEvents.ContinueClicked,
          SignalLoginViewDetailsForManualSaveScreenEvents.ConfirmSavedContinueClicked -> {
            credentialState = SignalLoginCredentialEntryState(
              mode = SignalLoginCredentialEntryState.Mode.ConfirmSaved)
            stage = "credentials"
          }
          else -> Unit
        }
      }
    )

    else -> SignalLoginCredentialEntryScreen(
      state = credentialState,
      onEvent = { event ->
        when (event) {
          SignalLoginCredentialEntryScreenEvents.BackClicked ->
            stage = if (credentialState.mode == SignalLoginCredentialEntryState.Mode.ConfirmSaved) "manual" else "payment"
          is SignalLoginCredentialEntryScreenEvents.AccountIdChanged ->
            credentialState = credentialState.copy(
              accountId = event.value.filter { it.isLetterOrDigit() }.lowercase().take(32),
              areCredentialsIncorrect = false
            )
          is SignalLoginCredentialEntryScreenEvents.RecoveryKeyChanged ->
            credentialState = credentialState.copy(
              recoveryKey = AepInput.from(event.value, credentialState.recoveryKey.error),
              areCredentialsIncorrect = false
            )
          SignalLoginCredentialEntryScreenEvents.RecoveryKeyVisibilityToggled ->
            credentialState = credentialState.copy(
              isRecoveryKeyRevealed = !credentialState.isRecoveryKeyRevealed)
          SignalLoginCredentialEntryScreenEvents.NextClicked -> submitCredentials()
          SignalLoginCredentialEntryScreenEvents.ShowLoginInfoAgainClicked -> stage = "manual"
          SignalLoginCredentialEntryScreenEvents.DismissError ->
            credentialState = credentialState.copy(loginError = null)
          else -> Unit
        }
      }
    )
  }

  if (serviceError) {
    Dialogs.SimpleMessageDialog(
      message = serviceUnavailableMessage,
      dismiss = stringResource(android.R.string.ok),
      onDismiss = { serviceError = false }
    )
  }

  if (showLearnMore) {
    Dialogs.SimpleMessageDialog(
      message = stringResource(
        R.string.SignalLoginPaymentScreen__register_without_a_phone_number),
      dismiss = stringResource(android.R.string.ok),
      onDismiss = { showLearnMore = false }
    )
  }
}

/**
 * Original AddUsernameScreen wired to Cipher's free username RPC. The
 * discriminator is assigned by Cipher's server on save (shown afterwards
 * in the profile), so the reservation here is a local validity marker.
 */
@Composable
fun CipherAddUsernameFlow(
  busy: Boolean,
  error: String?,
  onSkip: () -> Unit,
  onUsername: (String) -> Unit,
  onErrorDismiss: () -> Unit = {}
) {
  var state by remember { mutableStateOf(AddUsernameState()) }
  AddUsernameScreen(
    state = state.copy(showSpinner = busy),
    onEvent = { event ->
      when (event) {
        is AddUsernameScreenEvents.UsernameChanged -> {
          val value = event.value.trim().lowercase().removePrefix("@")
          val validation = when {
            value.isEmpty() -> null
            value.length < 3 -> AddUsernameState.ValidationError.TOO_SHORT
            value.length > 32 -> AddUsernameState.ValidationError.TOO_LONG
            value.first().isDigit() -> AddUsernameState.ValidationError.CANNOT_START_WITH_DIGIT
            !value.all { it.isLetterOrDigit() || it == '_' } ->
              AddUsernameState.ValidationError.INVALID_CHARACTERS
            value in setOf("cipher", "official", "admin", "support", "flashteam", "signal", "cipherofficial") ->
              AddUsernameState.ValidationError.NOT_AVAILABLE
            else -> null
          }
          state = state.copy(
            username = value,
            validationError = validation,
            reservation = if (validation == null && value.isNotBlank()) {
              runCatching { Username("$value.01") }.getOrNull()
            } else null
          )
        }
        AddUsernameScreenEvents.SkipClicked ->
          state = state.copy(dialogs = state.dialogs.copy(confirmSkip = true))
        AddUsernameScreenEvents.SkipConfirmed -> onSkip()
        AddUsernameScreenEvents.SkipDialogDismissed ->
          state = state.copy(dialogs = state.dialogs.copy(confirmSkip = false))
        AddUsernameScreenEvents.NextClicked -> onUsername(state.username)
        else -> Unit
      }
    }
  )
  error?.let {
    Dialogs.SimpleMessageDialog(
      message = it,
      dismiss = androidx.compose.ui.res.stringResource(android.R.string.ok),
      onDismiss = onErrorDismiss
    )
  }
}
