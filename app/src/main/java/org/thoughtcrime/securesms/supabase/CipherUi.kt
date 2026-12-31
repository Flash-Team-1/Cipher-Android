package org.thoughtcrime.securesms.supabase

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.signal.core.ui.compose.Buttons
import org.signal.core.ui.compose.ClearableTextField
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.PassphraseRequiredActivity
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import org.signal.registration.screens.OnePaneRegistrationScaffold
import org.signal.registration.screens.RegistrationScaffold
import org.signal.registration.screens.TwoPaneRegistrationScaffold
import org.signal.registration.screens.totpentry.TotpEntryScreen
import org.signal.registration.screens.totpentry.TotpEntryScreenEvents
import org.signal.registration.screens.totpentry.TotpEntryState
import org.signal.uicomponents.codeentryfield.CodeEntryFieldAction
import org.signal.uicomponents.codeentryfield.CodeEntryFieldPresenter
import org.signal.uicomponents.codeentryfield.CodeEntryFieldState
import org.thoughtcrime.securesms.R

/**
 * Cipher screens in the original Signal design language: same toolbar/rows/
 * bubbles, dp sizing, theme colors (light + dark), Cipher branding.
 * Transport/accounts live on the owner's Supabase via [CipherBackend].
 * Activities extend [PassphraseRequiredActivity] so app-lock applies.
 */

private val SIGNAL_BLUE = Color.rgb(44, 107, 237)
private val VERIFIED_BLUE = Color.rgb(30, 155, 240)
private val OFFICIAL_TEAL = Color.rgb(16, 122, 96)

private fun Context.isArabic(): Boolean =
  resources.configuration.locales[0].language == "ar"

private fun Context.t(ar: String, en: String): String = if (isArabic()) ar else en

/** Maps any internal/server error to a plain localized message. Raw JSON,
 *  error codes and exception text must never reach the user. */
private fun Context.cipherFriendlyError(error: Throwable): String {
  // Server restriction (402 quota / 503) first: honest service-limit
  // wording, never network/session wording. Session untouched.
  if (CipherPhoneAuth.isServiceUnavailable(error)) {
    return getString(R.string.cipher_service_temporarily_unavailable)
  }
  val raw = error.message.orEmpty()
  return when {
    raw.contains("cipher_username_taken") ->
      getString(R.string.cipher_username_taken)
    raw.contains("cipher_username_reserved") ->
      getString(R.string.cipher_username_reserved)
    raw.contains("cipher_username_invalid") ->
      getString(R.string.cipher_username_invalid)
    raw.contains("email_login_closed_use_phone") ->
      getString(R.string.cipher_email_login_closed)
    raw.contains("UnknownHost", ignoreCase = true) ||
      raw.contains("Unable to resolve host", ignoreCase = true) ||
      raw.contains("Failed to connect", ignoreCase = true) ||
      raw.contains("timeout", ignoreCase = true) ||
      raw.contains("network", ignoreCase = true) ->
      getString(R.string.cipher_phone_network_error)
    raw.contains("cipher_primary_claim_failed") ->
      getString(R.string.cipher_primary_claim_failed)
    raw.contains("cipher_profile_save_failed") ->
      getString(R.string.cipher_profile_save_failed)
    raw.contains("cipher_device_publish_failed") ->
      getString(R.string.cipher_device_publish_failed)
    raw.contains("cipher_not_signed_in") ->
      getString(R.string.cipher_auth_session_expired)
    raw.contains("refresh token", ignoreCase = true) ||
      raw.contains("jwt", ignoreCase = true) ||
      raw.contains("session", ignoreCase = true) ->
      getString(R.string.cipher_auth_session_expired)
    else -> getString(R.string.cipher_auth_error)
  }
}

private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

private fun Context.themeColor(attr: Int, fallback: Int): Int {
  val typed = TypedValue()
  return if (theme.resolveAttribute(attr, typed, true)) {
    if (typed.resourceId != 0) getColor(typed.resourceId) else typed.data
  } else fallback
}

private fun Context.bg(): Int = themeColor(android.R.attr.colorBackground, Color.WHITE)
private fun Context.ink(): Int = themeColor(android.R.attr.textColorPrimary, Color.rgb(27, 27, 27))
private fun Context.muted(): Int = themeColor(android.R.attr.textColorSecondary, Color.rgb(110, 110, 110))
private fun Context.surface(): Int {
  val base = bg()
  val dark = Color.red(base) + Color.green(base) + Color.blue(base) < 384
  return if (dark) Color.rgb(38, 38, 42) else Color.rgb(242, 242, 245)
}

private fun Context.rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
  GradientDrawable().apply {
    cornerRadius = dp(radiusDp).toFloat()
    setColor(color)
    if (strokeColor != null) setStroke(dp(1), strokeColor)
  }

private fun Context.circle(color: Int): GradientDrawable =
  GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

private fun avatarColorFor(seed: String): Int {
  val palette = listOf(
    Color.rgb(44, 107, 237), Color.rgb(16, 122, 96), Color.rgb(156, 39, 176),
    Color.rgb(230, 126, 34), Color.rgb(0, 150, 136), Color.rgb(63, 81, 181),
    Color.rgb(194, 24, 91), Color.rgb(84, 110, 122)
  )
  return palette[(seed.hashCode().mod(palette.size))]
}

private val bitmapCache = mutableMapOf<String, Bitmap>()

/** Signal-style circular avatar: photo if available, else colored initial. Official = Cipher logo mark. */
private fun PassphraseRequiredActivity.avatarView(
  name: String, avatarPath: String?, sizeDp: Int, official: Boolean = false
): FrameLayout {
  val frame = FrameLayout(this).apply {
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
  }
  val initial = TextView(this).apply {
    text = if (official) "C" else name.trim().take(1).uppercase().ifBlank { "C" }
    textSize = sizeDp * 0.42f
    gravity = Gravity.CENTER
    setTextColor(Color.WHITE)
    setTypeface(typeface, Typeface.BOLD)
    background = circle(if (official) SIGNAL_BLUE else avatarColorFor(name))
    layoutParams = FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
    )
  }
  frame.addView(initial)
  val url = CipherBackend.avatarPublicUrl(avatarPath)
  if (url != null) {
    val image = ImageView(this).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      layoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
      )
      clipToOutline = true
      outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
          outline.setOval(0, 0, view.width, view.height)
        }
      }
    }
    frame.addView(image)
    bitmapCache[url]?.let { image.setImageBitmap(it) } ?: lifecycleScope.launch {
      runCatching {
        withContext(Dispatchers.IO) { URL(url).openStream().use { BitmapFactory.decodeStream(it) } }
      }.onSuccess { bmp ->
        if (bmp != null) {
          bitmapCache[url] = bmp
          image.setImageBitmap(bmp)
        }
      }
    }
  }
  return frame
}

private fun PassphraseRequiredActivity.toolbar(
  title: String, subtitle: String? = null, badge: String? = null,
  avatarName: String? = null, avatarPath: String? = null, official: Boolean = false,
  onTitleClick: (() -> Unit)? = null,
  actions: List<Pair<String, () -> Unit>> = emptyList()
): LinearLayout {
  val bar = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(8), dp(10), dp(8), dp(10))
    setBackgroundColor(bg())
  }
  bar.addView(TextView(this).apply {
    text = "←"; textSize = 22f; setTextColor(ink()); gravity = Gravity.CENTER
    setPadding(dp(10), dp(6), dp(10), dp(6))
    setOnClickListener { finish() }
  })
  if (avatarName != null) {
    bar.addView(avatarView(avatarName, avatarPath, 40, official).apply {
      (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(12)
      if (onTitleClick != null) setOnClickListener { onTitleClick() }
    })
  }
  val texts = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    if (onTitleClick != null) setOnClickListener { onTitleClick() }
  }
  val titleRow = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
  }
  titleRow.addView(TextView(this).apply {
    text = title; textSize = 18f; setTextColor(ink())
    setTypeface(typeface, Typeface.BOLD)
    maxLines = 1
  })
  if (badge != null) {
    titleRow.addView(ImageView(this).apply {
      setImageResource(org.thoughtcrime.securesms.R.drawable.ic_official_24)
      layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(6) }
      contentDescription = badge
    })
  }
  texts.addView(titleRow)
  if (subtitle != null) {
    texts.addView(TextView(this).apply {
      text = subtitle; textSize = 13f; setTextColor(muted()); maxLines = 1
    })
  }
  bar.addView(texts)
  for ((label, click) in actions) {
    bar.addView(TextView(this).apply {
      text = label; textSize = 15f; setTextColor(ink()); gravity = Gravity.CENTER
      setPadding(dp(10), dp(8), dp(10), dp(8))
      setOnClickListener { click() }
    })
  }
  return bar
}

private fun PassphraseRequiredActivity.page(
  toolbar: LinearLayout? = null
): Pair<LinearLayout, LinearLayout> {
  val root = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setBackgroundColor(bg())
  }
  if (toolbar != null) root.addView(toolbar)
  val content = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(20), dp(12), dp(20), dp(24))
  }
  root.addView(ScrollView(this).apply {
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
    )
    addView(content)
  })
  setContentView(root)
  return root to content
}

private fun LinearLayout.sectionTitle(text: String) {
  addView(TextView(context).apply {
    this.text = text; textSize = 15f
    setTextColor((context as PassphraseRequiredActivity).muted())
    setTypeface(typeface, Typeface.BOLD)
    setPadding(0, context.dp(18), 0, context.dp(8))
  })
}

private fun LinearLayout.bodyText(text: String, size: Float = 15f, color: Int? = null) {
  val ctx = context as PassphraseRequiredActivity
  addView(TextView(context).apply {
    this.text = text; textSize = size
    setTextColor(color ?: ctx.muted())
    setPadding(0, context.dp(4), 0, context.dp(4))
  })
}

private fun LinearLayout.field(hint: String, password: Boolean = false, email: Boolean = false): EditText {
  val ctx = context as PassphraseRequiredActivity
  val edit = EditText(context).apply {
    this.hint = hint; textSize = 16f
    setTextColor(ctx.ink()); setHintTextColor(ctx.muted())
    setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
    background = ctx.rounded(ctx.surface(), 12)
    inputType = when {
      password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
      email -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
      else -> InputType.TYPE_CLASS_TEXT
    }
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = context.dp(12) }
  }
  addView(edit)
  return edit
}

private fun LinearLayout.primaryButton(text: String, onClick: () -> Unit): Button {
  val button = Button(context).apply {
    this.text = text; textSize = 16f; setTextColor(Color.WHITE); isAllCaps = false
    setTypeface(typeface, Typeface.BOLD)
    setPadding(0, context.dp(14), 0, context.dp(14))
    background = (context as PassphraseRequiredActivity).rounded(SIGNAL_BLUE, 999)
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = context.dp(8); bottomMargin = context.dp(8) }
    setOnClickListener { onClick() }
  }
  addView(button)
  return button
}

private fun LinearLayout.rowButton(text: String, subtitle: String? = null, onClick: () -> Unit) {
  val ctx = context as PassphraseRequiredActivity
  val row = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(context.dp(4), context.dp(14), context.dp(4), context.dp(14))
    isClickable = true
    setOnClickListener { onClick() }
  }
  row.addView(TextView(context).apply {
    this.text = text; textSize = 16f; setTextColor(ctx.ink())
  })
  if (subtitle != null) {
    row.addView(TextView(context).apply {
      this.text = subtitle; textSize = 13f; setTextColor(ctx.muted())
      setPadding(0, context.dp(2), 0, 0)
    })
  }
  addView(row)
}

private fun PassphraseRequiredActivity.toast(text: String) =
  Toast.makeText(this, text, Toast.LENGTH_LONG).show()

/** Cipher email registration / login — Signal-style onboarding, Cipher branding,
 *  backed by the owner's Supabase (email + password instead of phone/SMS).
 *  Always renders: a signed-in but unprovisioned account gets retry/sign-out,
 *  never a blank screen. */
/**
 * Cipher sign-in in the original registration interface: WelcomeScreen ->
 * PhoneNumberScreen -> CountryCodePickerScreen -> VerificationCodeScreen
 * (reverse-WhatsApp verification, free), with email/password as the
 * original "register without number" fallback and TotpEntryScreen for
 * authenticator step-up. The previous invented email form is gone from
 * the path. Existing sessions never see this screen (PassphraseRequired
 * gate), and phone login lands in the same session + provision path.
 */
class CipherAuthActivity : PassphraseRequiredActivity() {

  private enum class Step { PHONE, CIPHER_LOGIN, PROFILE, USERNAME, MFA, PREPARING, LINK }

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    CipherBackend.registerPrimarySessionUi(this)
    setContent {
      SignalTheme {
        CipherAuthContent(
          initiallySignedIn = CipherBackend.client(this).isSignedIn,
          onOpenHome = { openHome() },
          onSignOut = {
            lifecycleScope.launch {
              runCatching { CipherBackend.logout(this@CipherAuthActivity) }
              recreate()
            }
          }
        )
      }
    }
  }

  @Composable
  private fun CipherAuthContent(
    initiallySignedIn: Boolean,
    onOpenHome: () -> Unit,
    onSignOut: () -> Unit
  ) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember {
      mutableStateOf(if (initiallySignedIn) Step.PREPARING else Step.PHONE)
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingUsername by remember { mutableStateOf<String?>(null) }
    var pendingName by remember { mutableStateOf<String?>(null) }
    var showSessionEnded by remember {
      mutableStateOf(
        (context as? android.app.Activity)?.intent
          ?.getBooleanExtra("cipher_session_ended", false) == true ||
          context.getSharedPreferences("cipher_backend", MODE_PRIVATE)
            .getString("session_ended_notice", null) != null
      )
    }
    if (showSessionEnded) {
      AlertDialog(
        onDismissRequest = {
          showSessionEnded = false
          context.getSharedPreferences("cipher_backend", MODE_PRIVATE)
            .edit().remove("session_ended_notice").apply()
        },
        title = { Text(stringResource(R.string.cipher_session_ended_title)) },
        text = { Text(stringResource(R.string.cipher_session_ended_message)) },
        confirmButton = {
          TextButton(onClick = {
            showSessionEnded = false
            context.getSharedPreferences("cipher_backend", MODE_PRIVATE)
              .edit().remove("session_ended_notice").apply()
          }) { Text(stringResource(android.R.string.ok)) }
        }
      )
    }

    fun provisionAndOpen(username: String?, displayName: String?) {
      pendingUsername = username
      pendingName = displayName
      // Persist before provisioning so an install-over / relaunch resumes
      // with the same name+username instead of an empty profile.
      context.getSharedPreferences("cipher_pending_profile", MODE_PRIVATE).edit()
        .apply {
          if (username.isNullOrBlank()) remove("username")
          else putString("username", username)
          if (displayName.isNullOrBlank()) remove("display_name")
          else putString("display_name", displayName)
        }.apply()
      step = Step.PREPARING
      busy = true
      error = null
      scope.launch {
        runCatching { CipherBackend.provision(context, username, displayName) }
          .onSuccess {
            context.getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
              .edit().clear().apply()
            busy = false
            onOpenHome()
          }
          .onFailure {
            busy = false
            val raw = it.message.orEmpty()
            when {
              raw.contains("cipher_primary_session_") -> {
                error = null
                step = Step.PHONE
                showSessionEnded = true
              }
              // Username taken/reserved/invalid: back to the original
              // username step to choose another or Skip. No sign-out,
              // session and typed profile name are preserved.
              raw.contains("cipher_username_taken") ||
                raw.contains("cipher_username_reserved") ||
                raw.contains("cipher_username_invalid") -> {
                error = context.cipherFriendlyError(it)
                pendingUsername = null
                context.getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
                  .edit().remove("username").apply()
                step = Step.USERNAME
              }
              else -> error = context.cipherFriendlyError(it)
            }
          }
      }
    }

    fun afterSignIn(username: String?, displayName: String?, needsProfile: Boolean) {
      pendingUsername = username
      pendingName = displayName
      scope.launch {
        // Legacy migration: a signed-in account without a linked number
        // must link it (original registration screens) before continuing,
        // once WhatsApp verification is configured on the server. The
        // server state is authoritative across all variants.
        val phoneState = runCatching { CipherPhoneAuth.myPhone(context) }.getOrNull()
        val linked = phoneState?.optBoolean("linked") == true ||
          phoneState?.optBoolean("cipher_login") == true
        if (linked) {
          CipherPhoneGate.markChecked(context, linked = true)
        } else {
          val enabled = runCatching {
            CipherPhoneAuth.config(context).optBoolean("enabled")
          }.getOrDefault(false)
          if (enabled) {
            step = Step.LINK
            return@launch
          }
          CipherPhoneGate.markChecked(context, linked = false)
        }
        val needsMfa = runCatching { CipherBackend.needsMfaStepUp(context) }
          .getOrDefault(false)
        val profileIncomplete = if (!needsProfile && displayName.isNullOrBlank()) {
          val profile = runCatching { CipherBackend.myProfile(context) }.getOrNull()
          profile != null &&
            (profile.isNull("display_name") ||
              profile.optString("display_name").isBlank())
        } else false
        when {
          needsMfa -> step = Step.MFA
          needsProfile || profileIncomplete -> step = Step.PROFILE
          else -> provisionAndOpen(username, displayName)
        }
      }
    }

    LaunchedEffect(Unit) {
      if (initiallySignedIn) {
        val prefs = context.getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
        afterSignIn(
          prefs.getString("username", null),
          prefs.getString("display_name", null),
          needsProfile = false
        )
      }
    }

    when (step) {
      Step.PHONE -> CipherPhoneAuthFlow(
        purpose = CipherPhonePurpose.LOGIN,
        showWelcome = true,
        onRegisterWithoutNumber = { step = Step.CIPHER_LOGIN },
        onBack = { finish() },
        onVerified = { result ->
          scope.launch {
            runCatching {
              CipherBackend.client(context).verifyTokenHash(
                result.optString("type").ifBlank { "magiclink" },
                result.getString("token_hash")
              )
            }.onSuccess {
              val challengeId = result.optString("challenge_id")
              val pollSecret = result.optString("poll_secret")
              if (challengeId.isNotBlank() && pollSecret.isNotBlank()) {
                scope.launch {
                  CipherPhoneAuth.confirm(context, "login", challengeId, pollSecret)
                }
              }
              afterSignIn(
                username = null,
                displayName = null,
                needsProfile = !result.optBoolean("has_profile", true)
              )
            }.onFailure {
              error = context.cipherFriendlyError(it)
              step = Step.PHONE
            }
          }
        }
      )

      Step.CIPHER_LOGIN -> CipherLoginFlow(
        onBack = { step = Step.PHONE },
        onVerified = { result ->
          scope.launch {
            runCatching {
              CipherBackend.client(context).verifyTokenHash(
                result.optString("type").ifBlank { "magiclink" },
                result.getString("token_hash")
              )
            }.onSuccess {
              afterSignIn(
                username = null,
                displayName = null,
                needsProfile = !result.optBoolean("has_profile", true)
              )
            }.onFailure {
              error = context.cipherFriendlyError(it)
              step = Step.CIPHER_LOGIN
            }
          }
        }
      )

      Step.PROFILE -> CipherProfileSetupScreen(
        busy = busy,
        error = error,
        onContinue = { displayName ->
          pendingName = displayName
          error = null
          context.getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
            .edit().putString("display_name", displayName).apply()
          step = Step.USERNAME
        }
      )

      Step.USERNAME -> CipherAddUsernameFlow(
        busy = busy,
        error = error,
        onErrorDismiss = { error = null },
        onSkip = { error = null; provisionAndOpen(null, pendingName) },
        onUsername = { username -> error = null; provisionAndOpen(username, pendingName) }
      )

      Step.MFA -> CipherMfaScreen(
        error = error,
        onCancel = { onSignOut() },
        onCode = { code ->
          scope.launch {
            runCatching { CipherBackend.verifyMfaStepUp(context, code) }
              .onSuccess {
                error = null
                provisionAndOpen(pendingUsername, pendingName)
              }
              .onFailure { error = context.getString(R.string.cipher_mfa_wrong) }
          }
        }
      )

      Step.LINK -> CipherPhoneAuthFlow(
        purpose = CipherPhonePurpose.LINK,
        showWelcome = false,
        onRegisterWithoutNumber = null,
        onBack = { onSignOut() },
        onVerified = { result ->
          val challengeId = result.optString("challenge_id")
          val pollSecret = result.optString("poll_secret")
          if (challengeId.isNotBlank() && pollSecret.isNotBlank()) {
            scope.launch {
              CipherPhoneAuth.confirm(context, "link", challengeId, pollSecret)
            }
          }
          CipherPhoneGate.markChecked(context, linked = true)
          scope.launch {
            val needsMfa = runCatching { CipherBackend.needsMfaStepUp(context) }
              .getOrDefault(false)
            if (needsMfa) step = Step.MFA
            else provisionAndOpen(pendingUsername, pendingName)
          }
        }
      )

      Step.PREPARING -> CipherPreparingScreen(
        error = error,
        onRetry = { provisionAndOpen(pendingUsername, pendingName) },
        onSignOut = onSignOut
      )
    }
  }

  private fun openHome() {
    val pending = runCatching {
      @Suppress("DEPRECATION")
      intent.getParcelableExtra<Intent>("next_intent")?.data
    }.getOrNull()
    startActivity(
      Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
        .apply { if (pending != null) data = pending }
    )
    finish()
  }
}

/** Link a phone number to the signed-in account (Settings -> Account). */
class CipherPhoneLinkActivity : PassphraseRequiredActivity() {
  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    setContent {
      SignalTheme {
        var done by remember { mutableStateOf(false) }
        if (done) {
          CipherPreparingScreen(
            error = null,
            message = stringResource(R.string.cipher_phone_linked_done),
            onRetry = { finish() },
            retryLabel = stringResource(android.R.string.ok),
            onSignOut = { finish() },
            showSignOut = false
          )
        } else {
          CipherPhoneAuthFlow(
            purpose = CipherPhonePurpose.LINK,
            showWelcome = false,
            onRegisterWithoutNumber = null,
            onBack = { finish() },
            onVerified = { done = true }
          )
        }
      }
    }
  }
}

/** Approve a Cipher Admin sign-in from this signed-in account. The code is
 *  shown by Cipher Admin (8 digits, 5 minutes, one-time); the server only
 *  accepts approval from an account that already has Admin access and
 *  mints the Admin session for that same account. */
class CipherAdminApproveActivity : PassphraseRequiredActivity() {
  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    setContent {
      SignalTheme {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var code by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var done by remember { mutableStateOf(false) }
        if (done) {
          CipherPreparingScreen(
            error = null,
            message = stringResource(R.string.cipher_admin_approve_done),
            onRetry = { finish() },
            retryLabel = stringResource(android.R.string.ok),
            onSignOut = { finish() },
            showSignOut = false
          )
        } else {
          CipherAuthScaffold(
            title = stringResource(R.string.cipher_admin_approve_title),
            subtitle = stringResource(R.string.cipher_admin_approve_subtitle)
          ) {
            OutlinedTextField(
              value = code,
              onValueChange = { code = it.filter { ch -> ch.isDigit() }.take(8) },
              label = { Text(stringResource(R.string.cipher_admin_approve_code)) },
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
              modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(24.dp))
            Buttons.LargeTonal(
              onClick = {
                busy = true
                error = null
                scope.launch {
                  runCatching { CipherPhoneAuth.adminApprove(context, code) }
                    .onSuccess { busy = false; done = true }
                    .onFailure {
                      busy = false
                      error = if (it.message?.contains("invalid_or_expired") == true) {
                        context.getString(R.string.cipher_admin_approve_invalid)
                      } else {
                        context.cipherFriendlyError(it)
                      }
                    }
                }
              },
              enabled = !busy && code.length == 8,
              modifier = Modifier.fillMaxWidth()
            ) {
              Text(stringResource(R.string.cipher_admin_approve_button))
            }
            error?.let {
              Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 16.dp)
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun CipherAuthScaffold(
  title: String,
  subtitle: String,
  content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
  Column(
    modifier = Modifier
      .fillMaxSize()
      .padding(horizontal = 24.dp, vertical = 32.dp)
  ) {
    Text(text = title, style = MaterialTheme.typography.headlineMedium)
    Text(
      text = subtitle,
      style = MaterialTheme.typography.bodyLarge,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(top = 16.dp, bottom = 32.dp)
    )
    content()
  }
}

@Composable
private fun CipherProfileSetupScreen(
  busy: Boolean,
  error: String?,
  onContinue: (String) -> Unit
) {
  val context = LocalContext.current
  var name by remember { mutableStateOf("") }
  var localError by remember { mutableStateOf<String?>(null) }

  CipherAuthScaffold(
    title = stringResource(R.string.cipher_profile_title),
    subtitle = stringResource(R.string.cipher_profile_subtitle)
  ) {
    OutlinedTextField(
      value = name,
      onValueChange = { name = it },
      label = { Text(stringResource(R.string.cipher_email_name)) },
      singleLine = true,
      modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(24.dp))
    Buttons.LargeTonal(
      onClick = {
        if (name.isBlank()) {
          localError = context.getString(R.string.cipher_email_name_missing)
        } else {
          localError = null
          onContinue(name.trim())
        }
      },
      enabled = !busy,
      modifier = Modifier.fillMaxWidth()
    ) {
      Text(stringResource(R.string.cipher_profile_continue))
    }
    (localError ?: error)?.let {
      Text(
        text = it,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(top = 16.dp)
      )
    }
  }
}

@Composable
private fun CipherMfaScreen(
  error: String?,
  onCancel: () -> Unit,
  onCode: (String) -> Unit
) {
  val scope = rememberCoroutineScope()
  val presenter = remember { CodeEntryFieldPresenter(scope) }
  var codeEntry by remember { mutableStateOf(CodeEntryFieldState()) }

  LaunchedEffect(presenter) {
    launch { presenter.state.collect { codeEntry = it } }
    launch {
      presenter.actions.collect { action ->
        if (action is CodeEntryFieldAction.CodeEntered) onCode(action.code)
      }
    }
  }

  Column(modifier = Modifier.fillMaxSize()) {
    TotpEntryScreen(
      state = TotpEntryState(codeEntry = codeEntry),
      onEvent = { event ->
        when (event) {
          is TotpEntryScreenEvents.CodeEntryEvent ->
            scope.launch { presenter.onEvent(event.event) }
          TotpEntryScreenEvents.CancelClicked -> onCancel()
          else -> Unit
        }
      },
      modifier = Modifier.weight(1f)
    )
    error?.let {
      Text(
        text = it,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
      )
    }
  }
}

@Composable
private fun CipherPreparingScreen(
  error: String?,
  onRetry: () -> Unit,
  onSignOut: () -> Unit,
  message: String? = null,
  retryLabel: String? = null,
  showSignOut: Boolean = true
) {
  // Original registration surface components only: RegistrationScaffold
  // (one/two pane), its FooterSurface, headline/body typography and the
  // indeterminate LinearProgressIndicator used by MessageSyncScreen.
  // There is no original "preparing account" screen in the upstream app,
  // so this state is composed from those original components rather than
  // presented as an original screen.
  val layoutParams = RegistrationScaffold.rememberLayoutParams()
  val content: @Composable (androidx.compose.foundation.layout.PaddingValues, Boolean) -> Unit = { paddingValues, twoPane ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(paddingValues)
    ) {
      Text(
        text = message ?: stringResource(R.string.cipher_auth_preparing),
        style = if (twoPane) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.headlineMedium,
        modifier = Modifier.fillMaxWidth()
      )
      if (message == null) {
        Text(
          text = stringResource(R.string.cipher_auth_preparing_subtitle),
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(top = 16.dp)
        )
      }
      if (error != null) {
        Text(
          text = error,
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.padding(top = 32.dp)
        )
      } else if (message == null) {
        LinearProgressIndicator(
          modifier = Modifier
            .padding(top = 48.dp)
            .widthIn(max = 415.dp)
            .fillMaxWidth()
        )
      }
    }
  }
  val footer: @Composable () -> Unit = {
    if (error != null || message != null) {
      RegistrationScaffold.FooterSurface(isElevated = false) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          Buttons.LargeTonal(
            onClick = onRetry,
            modifier = Modifier
              .widthIn(max = layoutParams.maxButtonWidth)
              .fillMaxWidth()
          ) {
            Text(retryLabel ?: stringResource(R.string.cipher_auth_retry))
          }
          if (error != null && showSignOut) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onSignOut) {
              Text(stringResource(R.string.cipher_auth_sign_out))
            }
          }
        }
      }
    }
  }
  when (layoutParams) {
    is RegistrationScaffold.Params.OnePane -> OnePaneRegistrationScaffold(
      params = layoutParams,
      content = { paddingValues -> content(paddingValues, false) },
      footer = footer
    )
    is RegistrationScaffold.Params.TwoPane -> TwoPaneRegistrationScaffold(
      params = layoutParams,
      firstPane = { paddingValues ->
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
          content(paddingValues, true)
        }
      },
      secondPane = { Spacer(Modifier.weight(1f)) },
      footer = footer
    )
  }
}

/** Official profile details, matching the reference: large logo avatar,
 *  name + blue badge, Internal Details pill, Muted/Search actions, and the
 *  official-only / news / sounds / help rows. Also used for peer details. */
class CipherOfficialProfileActivity : PassphraseRequiredActivity() {
  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val title = intent.getStringExtra("title") ?: "Cipher"
    val username = intent.getStringExtra("peer_username")
    val official = intent.getBooleanExtra("is_official", false)
    val officialLabel = intent.getBooleanExtra("is_official_label", false)
    val verified = intent.getBooleanExtra("is_verified", false)
    val avatarPath = intent.getStringExtra("avatar_path")
    val conversationId = intent.getStringExtra("conversation_id") ?: ""

    val (_, root) = page(toolbar(""))
    root.gravity = Gravity.CENTER_HORIZONTAL
    root.addView(avatarView(title, avatarPath, 110, official).apply {
      (layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
    })
    val nameRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
      setPadding(0, dp(16), 0, 0)
    }
    nameRow.addView(TextView(this).apply {
      text = title; textSize = 26f; setTextColor(ink()); setTypeface(typeface, Typeface.BOLD)
    })
    if (verified) {
      nameRow.addView(ImageView(this).apply {
        setImageResource(org.thoughtcrime.securesms.R.drawable.ic_official_28)
        layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
          marginStart = dp(8); gravity = Gravity.CENTER_VERTICAL
        }
        contentDescription = null
      })
    }
    root.addView(nameRow)
    if (username != null) {
      root.addView(TextView(this).apply {
        text = "@$username"; textSize = 15f; gravity = Gravity.CENTER; setTextColor(muted())
        setPadding(0, dp(4), 0, 0)
      })
    }
    if (officialLabel) {
      root.addView(TextView(this).apply {
        text = t("حساب رسمي", "Official account")
        textSize = 15f; gravity = Gravity.CENTER; setTextColor(muted())
        setPadding(0, dp(4), 0, 0)
      })
    }
    if (official) {
      root.addView(TextView(this).apply {
        text = "Internal Details"
        textSize = 14f; gravity = Gravity.CENTER; setTextColor(ink())
        background = rounded(surface(), 999)
        setPadding(dp(18), dp(10), dp(18), dp(10))
        layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14); gravity = Gravity.CENTER_HORIZONTAL }
        setOnClickListener {
          AlertDialog.Builder(this@CipherOfficialProfileActivity)
            .setTitle("Cipher")
            .setMessage(
              t("حساب Cipher من Flash Team.\n","Cipher by Flash Team.\n") +
                "Copyright © Flash Team"
            )
            .setPositiveButton("حسنًا", null)
            .show()
        }
      })
    }

    // Muted / Search actions
    val mutedPrefs = getSharedPreferences("cipher_muted", MODE_PRIVATE)
    val actions = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
      setPadding(0, dp(22), 0, dp(6))
    }
    fun actionPill(label: String, click: () -> Unit): TextView = TextView(this).apply {
      text = label; textSize = 15f; gravity = Gravity.CENTER; setTextColor(ink())
      background = rounded(surface(), 16)
      setPadding(dp(26), dp(14), dp(26), dp(14))
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
      ).apply { marginEnd = dp(12) }
      setOnClickListener { click() }
    }
    val mutePill = actionPill(
      if (mutedPrefs.getBoolean(conversationId, false)) "🔕 Muted" else "🔔 Mute"
    ) {}
    mutePill.setOnClickListener {
      val now = !mutedPrefs.getBoolean(conversationId, false)
      mutedPrefs.edit().putBoolean(conversationId, now).apply()
      mutePill.text = if (now) "🔕 Muted" else "🔔 Mute"
      toast(if (now) "تم كتم المحادثة" else "تم إلغاء الكتم")
    }
    actions.addView(mutePill)
    actions.addView(actionPill("🔍 Search") {
      toast("استخدم البحث من قائمة ⋮ داخل المحادثة")
      finish()
    })
    root.addView(actions)

    val rows = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(16) }
    }
    root.addView(rows)
    if (official) {
      rows.rowButton(
        t("الأخبار وملاحظات الإصدارات","News & release notes"),
        t("تصلك أخبار Cipher وملاحظات الإصدارات هنا.","Cipher news and release notes arrive here.")
      ) { finish() }
    }
    rows.rowButton(t("الأصوات والإشعارات","Sounds & notifications"), t("أصوات هذه المحادثة وإشعاراتها","Sounds and notifications for this chat")) {
      val now = !mutedPrefs.getBoolean(conversationId, false)
      mutedPrefs.edit().putBoolean(conversationId, now).apply()
      toast(if (now) "تم كتم الإشعارات" else "الإشعارات مفعّلة")
      recreate()
    }
    rows.rowButton(t("المساعدة","Help"), t("مساعدة ودعم Cipher من Flash Team","Cipher help and support by Flash Team")) {
      AlertDialog.Builder(this)
        .setTitle("Cipher Help")
        .setMessage(
          t("للمساعدة راجع @cipher، أو بلّغ عن أي محادثة من قائمتها.\n\n","For help check @cipher, or report any chat from its menu.\n\n") +
            "Cipher by Flash Team • Copyright © Flash Team"
        )
        .setPositiveButton("حسنًا", null)
        .show()
    }
    if (!official && username != null) {
      rows.rowButton("إبلاغ عن @$username", "يصل البلاغ إلى إدارة Cipher") {
        val peerId = intent.getStringExtra("peer_id")
        if (peerId == null) { toast("غير متاح"); return@rowButton }
        lifecycleScope.launch {
          runCatching {
            CipherBackend.report(this@CipherOfficialProfileActivity, "user", peerId, "reported from profile")
          }.onSuccess { toast("تم إرسال البلاغ إلى إدارة Cipher ✅") }
            .onFailure { toast("خطأ: ${it.message}") }
        }
      }
    }
  }
}

