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
 * Free reverse-WhatsApp phone verification, hosted in the original
 * registration screens (Welcome / PhoneNumber / CountryCodePicker /
 * VerificationCode). The user sends a one-time code from their own WhatsApp
 * number to the dedicated Cipher business number; the server verifies the
 * sender and code and never replies on WhatsApp, so it costs nothing.
 *
 * The business number and Meta settings live server-side (Edge Function
 * secrets); the app reads availability from the server, so configuring Meta
 * later needs no rebuild. Until then the flow is closed with an honest
 * message and email sign-in remains available.
 */
object CipherPhoneAuth {

  private val http = OkHttpClient()

  private suspend fun call(context: Context, body: JSONObject, authed: Boolean = false): JSONObject =
    withContext(Dispatchers.IO) {
      val builder = Request.Builder()
        .url("${CipherSupabaseConfig.url}/functions/v1/cipher-phone-auth")
        .header("apikey", CipherSupabaseConfig.publishableKey)
        .header("content-type", "application/json")
        .post(body.toString().toRequestBody("application/json".toMediaType()))
      if (authed) {
        val token = CipherBackend.client(context).validAccessToken()
        builder.header("authorization", "Bearer $token")
      } else {
        builder.header("authorization", "Bearer ${CipherSupabaseConfig.publishableKey}")
      }
      http.newCall(builder.build()).execute().use { response ->
        val text = response.body?.string().orEmpty()
        val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
        if (!response.isSuccessful) {
          throw CipherSupabaseException(
            response.code,
            json.optString("error").ifBlank { "phone_auth_${response.code}" }
          )
        }
        json
      }
    }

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

  /** Linked-number state for Settings: only "linked" + last two digits. */
  suspend fun myPhone(context: Context): JSONObject =
    CipherBackend.client(context).rpc("cipher_my_phone", JSONObject())
}

/**
 * Legacy-account migration gate. The server is authoritative (phone link
 * state + whether WhatsApp verification is configured); this cache only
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
 * Original registration screens driving reverse-WhatsApp verification.
 * [onVerified] receives the exchange result once the server confirms:
 * login/admin carry a one-time token_hash to exchange for a session,
 * link carries status "linked". [onEmailFallback] is the original
 * "register without number" entry, relabeled for email sign-in.
 */
@Composable
fun CipherPhoneAuthFlow(
  purpose: CipherPhonePurpose,
  showWelcome: Boolean,
  onVerified: (JSONObject) -> Unit,
  onEmailFallback: (() -> Unit)?,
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
        isPhoneNumberlessRegistrationAvailable = onEmailFallback != null
      )
    )
  }
  var countryState by remember { mutableStateOf(CountryCodeState()) }
  var challengeId by remember { mutableStateOf<String?>(null) }
  var pollSecret by remember { mutableStateOf<String?>(null) }
  var code by remember { mutableStateOf("") }
  var waLink by remember { mutableStateOf<String?>(null) }
  var e164 by remember { mutableStateOf("") }
  var secondsLeft by remember { mutableStateOf(0) }
  var expired by remember { mutableStateOf(false) }
  var codeError by remember { mutableStateOf<String?>(null) }
  var finished by remember { mutableStateOf(false) }

  val notConfiguredMessage = stringResource(R.string.cipher_phone_not_configured)
  val whatsappMissingMessage = stringResource(R.string.cipher_phone_whatsapp_missing)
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

  fun openWhatsApp() {
    val link = waLink ?: return
    try {
      context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
    } catch (e: ActivityNotFoundException) {
      codeError = whatsappMissingMessage
    }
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
        val config = CipherPhoneAuth.config(context)
        if (!config.optBoolean("enabled")) {
          phoneState = phoneState.copy(showSpinner = false)
          codeError = notConfiguredMessage
          return@launch
        }
        val result = CipherPhoneAuth.start(context, purpose.serverValue, number)
        challengeId = result.getString("challenge_id")
        pollSecret = result.getString("poll_secret")
        code = result.getString("code")
        waLink = result.optString("wa_link").ifBlank { null }
        secondsLeft = 600
        expired = false
        codeError = null
        finished = false
        phoneState = phoneState.copy(showSpinner = false)
        step = PhoneStep.CODE
        openWhatsApp()
      } catch (e: CipherSupabaseException) {
        phoneState = phoneState.copy(
          showSpinner = false,
          dialogs = if (e.statusCode == 429) {
            phoneState.dialogs.copy(rateLimitedRetryAfter = 60.seconds)
          } else if (e.message == "not_configured") {
            phoneState.dialogs.copy(unknownError = true)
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
          PhoneNumberEntryScreenEvents.RegisterWithoutNumber -> onEmailFallback?.invoke()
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
          // "Open WhatsApp" slot: always available while waiting.
          smsResendTimeRemaining = if (expired) null else 0.seconds,
          // Countdown slot: time left, then "get a new code".
          callRequestTimeRemaining = if (expired) 0.seconds else secondsLeft.seconds
        ),
        codeEntry = CodeEntryFieldState(code = code)
      ),
      onEvent = { event ->
        when (event) {
          VerificationCodeScreenEvents.ResendSms -> openWhatsApp()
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
