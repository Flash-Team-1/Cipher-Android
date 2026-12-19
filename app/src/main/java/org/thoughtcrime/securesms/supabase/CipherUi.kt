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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
class CipherAuthActivity : PassphraseRequiredActivity() {
  private var registerMode = false
  private var busy = false
  private var mfaPending = false

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val (_, root) = page()
    root.gravity = Gravity.CENTER_HORIZONTAL
    root.setPadding(dp(28), dp(40), dp(28), dp(28))

    root.addView(TextView(this).apply {
      text = "C"; textSize = 44f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
      setTypeface(typeface, Typeface.BOLD)
      background = rounded(SIGNAL_BLUE, 28)
      layoutParams = LinearLayout.LayoutParams(dp(88), dp(88)).apply { bottomMargin = dp(20) }
    })
    root.addView(TextView(this).apply {
      text = "مرحبًا بك في Cipher"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(ink())
      setTypeface(typeface, Typeface.BOLD)
    })
    root.addView(TextView(this).apply {
      text = t("مرحبًا بك في Cipher\nمراسلة مشفرة من Flash Team. سجّل بالبريد الإلكتروني وكلمة المرور — من دون رقم هاتف أو رسائل SMS.", "Welcome to Cipher\nEncrypted messaging by Flash Team. Sign in with email and password — no phone number or SMS.")
      textSize = 14f; gravity = Gravity.CENTER; setTextColor(muted())
      setPadding(0, dp(10), 0, dp(20))
    })

    val status = TextView(this).apply {
      textSize = 14f; gravity = Gravity.CENTER
      setPadding(dp(14), dp(12), dp(14), dp(12))
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = dp(14) }
    }
    root.addView(status)
    fun showStatus(msg: String?, error: Boolean = true) {
      status.text = msg.orEmpty()
      status.setTextColor(if (error) Color.rgb(178, 44, 44) else OFFICIAL_TEAL)
      status.background = rounded(
        if (error) Color.rgb(253, 238, 238) else Color.rgb(232, 245, 240), 12
      )
      status.visibility = if (msg.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    val name = root.field(t("الاسم المعروض","Profile name"))
    val username = root.field(t("اسم المستخدم (a-z, 0-9, _)","Username (a-z, 0-9, _)"))
    val email = root.field(t("البريد الإلكتروني","Email"), email = true)
    val password = root.field(t("كلمة المرور","Password"), password = true)
    val mfaCode = root.field(t("كود تطبيق المصادقة (٦ أرقام)","Authenticator code (6 digits)"))
    mfaCode.visibility = View.GONE
    val primary = root.primaryButton(t("تسجيل الدخول","Log in")) {}
    val forgot = TextView(this).apply {
      text = t("نسيت كلمة المرور؟","Forgot password?")
      textSize = 14f; gravity = Gravity.CENTER; setTextColor(SIGNAL_BLUE)
      setPadding(0, dp(10), 0, dp(4))
    }
    root.addView(forgot)
    val toggle = TextView(this).apply {
      textSize = 15f; gravity = Gravity.CENTER; setTextColor(SIGNAL_BLUE)
      setPadding(0, dp(14), 0, 0)
    }
    root.addView(toggle)
    val signedInActions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.addView(signedInActions)
    root.addView(TextView(this).apply {
      text = "يتم التشفير على جهازك، ولا يخزن الخادم سوى الرسائل المشفرة.\nCopyright © Flash Team"
      textSize = 12f; gravity = Gravity.CENTER; setTextColor(muted())
      setPadding(0, dp(20), 0, 0)
    })

    fun render() {
      name.visibility = if (registerMode) View.VISIBLE else View.GONE
      username.visibility = if (registerMode) View.VISIBLE else View.GONE
      forgot.visibility = if (registerMode) View.GONE else View.VISIBLE
      mfaCode.visibility = if (mfaPending) View.VISIBLE else View.GONE
      primary.text = if (busy) "جارٍ التحميل… Loading"
        else if (mfaPending) t("تأكيد الكود","Verify code")
        else if (registerMode) t("إنشاء حساب","Create account") else t("تسجيل الدخول","Log in")
      primary.isEnabled = !busy
      primary.alpha = if (busy) 0.55f else 1f
      toggle.text = if (registerMode) t("لديك حساب؟ سجّل دخولك","Already have an account? Log in")
        else t("جديد على Cipher؟ إنشاء حساب","New to Cipher? Create account")
    }
    toggle.setOnClickListener { if (!busy) { registerMode = !registerMode; showStatus(null); render() } }
    render()

    fun applyPendingAndProvision(mail: String) {
      val prefs = getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
      val pendingEmail = prefs.getString("email", null)
      val pendingUser = if (pendingEmail == mail) prefs.getString("username", null) else null
      val pendingName = if (pendingEmail == mail) prefs.getString("display_name", null) else null
      lifecycleScope.launch {
        runCatching {
          CipherBackend.provision(
            this@CipherAuthActivity,
            username.text.toString().trim().ifBlank { pendingUser },
            name.text.toString().trim().ifBlank { pendingName }
          )
        }.onSuccess {
          // Pending profile applies once, to its own account only.
          prefs.edit().clear().apply()
          busy = false; render(); openHome()
        }.onFailure {
          busy = false; render()
          showStatus("خطأ في تجهيز حساب Cipher: ${it.message}\nيمكنك المحاولة مرة أخرى أو تسجيل الخروج.")
          renderSignedInActions(signedInActions, ::showStatus)
        }
      }
    }

    // Signed-in cold open: try provision, but the form + retry/sign-out stay visible.
    if (CipherBackend.client(this).isSignedIn) {
      busy = true; render()
      showStatus("جارٍ تجهيز حسابك…", error = false)
      val mail = getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
        .getString("email", "").orEmpty()
      lifecycleScope.launch {
        val needsMfa = runCatching {
          CipherBackend.needsMfaStepUp(this@CipherAuthActivity)
        }.getOrDefault(false)
        if (needsMfa) {
          busy = false; mfaPending = true; render()
          showStatus(t("اكتب كود تطبيق المصادقة لإكمال تسجيل الدخول","Enter your authenticator code to finish signing in"), error = false)
        } else {
          applyPendingAndProvision(mail)
        }
      }
    }

    forgot.setOnClickListener {
      val mail = email.text.toString().trim()
      if (!android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches()) {
        showStatus("اكتب بريدك الإلكتروني أولًا ثم اضغط «نسيت كلمة المرور»")
        return@setOnClickListener
      }
      busy = true; render()
      lifecycleScope.launch {
        runCatching { CipherBackend.client(this@CipherAuthActivity).requestPasswordReset(mail) }
          .onSuccess {
            busy = false; render()
            showStatus("أرسلنا إليك بريد استعادة كلمة المرور إلى $mail ✅", error = false)
          }
          .onFailure { busy = false; render(); showStatus("خطأ: ${it.message}") }
      }
    }

    primary.setOnClickListener {
      if (busy) return@setOnClickListener
      if (mfaPending) {
        val code = mfaCode.text.toString().trim()
        if (code.length != 6) { showStatus(t("اكتب الكود المكون من ٦ أرقام","Enter the 6-digit code")); return@setOnClickListener }
        busy = true; showStatus(null); render()
        lifecycleScope.launch {
          runCatching { CipherBackend.verifyMfaStepUp(this@CipherAuthActivity, code) }
            .onSuccess {
              mfaPending = false
              applyPendingAndProvision(email.text.toString().trim().lowercase())
            }
            .onFailure { busy = false; render(); showStatus(t("الكود خاطئ أو انتهت صلاحيته، جرّب كودًا جديدًا","Wrong or expired code, try a new one")) }
        }
        return@setOnClickListener
      }
      val mail = email.text.toString().trim().lowercase()
      val pass = password.text.toString()
      val user = username.text.toString().trim().lowercase().removePrefix("@")
      when {
        !android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches() -> {
          showStatus(t("اكتب بريدًا إلكترونيًا صحيحًا","Enter a valid email")); return@setOnClickListener
        }
        pass.length < 6 -> {
          showStatus("يجب أن تكون كلمة المرور ٦ أحرف على الأقل"); return@setOnClickListener
        }
        registerMode && !CipherBackend.isValidUsername(user) -> {
          showStatus("اسم المستخدم: من ٣ إلى ٣٢ حرفًا، أحرف وأرقام و _ و . فقط، ويبدأ بحرف أو رقم")
          return@setOnClickListener
        }
        registerMode && name.text.toString().trim().isBlank() -> {
          showStatus("اكتب اسمك المعروض"); return@setOnClickListener
        }
      }
      busy = true; showStatus(null); render()
      lifecycleScope.launch {
        runCatching {
          if (registerMode) {
            CipherBackend.client(this@CipherAuthActivity).signUp(mail, pass)
            getSharedPreferences("cipher_pending_profile", MODE_PRIVATE).edit()
              .putString("email", mail)
              .putString("username", user)
              .putString("display_name", name.text.toString().trim()).apply()
            // If email confirmation is off, sign in immediately.
            runCatching { CipherBackend.client(this@CipherAuthActivity).signIn(mail, pass) }
              .isSuccess
          } else {
            CipherBackend.client(this@CipherAuthActivity).signIn(mail, pass)
            true
          }
        }.onSuccess { signedIn ->
          if (signedIn) {
            lifecycleScope.launch {
              val needsMfa = runCatching {
                CipherBackend.needsMfaStepUp(this@CipherAuthActivity)
              }.getOrDefault(false)
              if (needsMfa) {
                busy = false; mfaPending = true; render()
                showStatus(t("اكتب كود تطبيق المصادقة لإكمال تسجيل الدخول","Enter your authenticator code to finish signing in"), error = false)
              } else {
                applyPendingAndProvision(mail)
              }
            }
          } else if (false) {
            applyPendingAndProvision(mail)
          } else {
            busy = false; registerMode = false; render()
            showStatus("تم إنشاء الحساب ✅ أكّد بريدك الإلكتروني من الرسالة التي وصلتك، ثم سجّل دخولك من هنا.", error = false)
          }
        }.onFailure {
          busy = false; render()
          showStatus("خطأ: ${it.message}")
        }
      }
    }
  }

  private fun renderSignedInActions(
    container: LinearLayout, showStatus: (String?, Boolean) -> Unit
  ) {
    container.removeAllViews()
    container.primaryButton(t("حاول مرة أخرى","Retry")) {
      container.removeAllViews()
      showStatus("جارٍ تجهيز حسابك…", false)
      lifecycleScope.launch {
        runCatching { CipherBackend.provision(this@CipherAuthActivity, null, null) }
          .onSuccess { openHome() }
          .onFailure {
            showStatus("خطأ في تجهيز حساب Cipher: ${it.message}", true)
            renderSignedInActions(container, showStatus)
          }
      }
    }
    container.rowButton(t("تسجيل الخروج","Sign out")) {
      lifecycleScope.launch {
        runCatching { CipherBackend.logout(this@CipherAuthActivity) }
        recreate()
      }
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

