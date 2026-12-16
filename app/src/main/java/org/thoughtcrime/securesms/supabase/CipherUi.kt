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
      text = t("مرحبًا بك في Cipher\nمراسلة مشفرة من Flash Team. سجل بالإيميل وكلمة السر — من غير رقم موبايل ولا رسائل SMS.", "Welcome to Cipher\nEncrypted messaging by Flash Team. Sign in with email and password — no phone number or SMS.")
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

    val name = root.field(t("الاسم الظاهر","Profile name"))
    val username = root.field(t("اسم المستخدم (a-z, 0-9, _)","Username (a-z, 0-9, _)"))
    val email = root.field(t("الإيميل","Email"), email = true)
    val password = root.field(t("كلمة السر","Password"), password = true)
    val mfaCode = root.field(t("كود تطبيق المصادقة (٦ أرقام)","Authenticator code (6 digits)"))
    mfaCode.visibility = View.GONE
    val primary = root.primaryButton(t("تسجيل الدخول","Log in")) {}
    val forgot = TextView(this).apply {
      text = t("نسيت كلمة السر؟","Forgot password?")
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
      text = "التشفير بيتم على جهازك، والسيرفر بيخزن الرسائل المشفرة بس.\nCopyright © Flash Team"
      textSize = 12f; gravity = Gravity.CENTER; setTextColor(muted())
      setPadding(0, dp(20), 0, 0)
    })

    fun render() {
      name.visibility = if (registerMode) View.VISIBLE else View.GONE
      username.visibility = if (registerMode) View.VISIBLE else View.GONE
      forgot.visibility = if (registerMode) View.GONE else View.VISIBLE
      mfaCode.visibility = if (mfaPending) View.VISIBLE else View.GONE
      primary.text = if (busy) "جاري التحميل… Loading"
        else if (mfaPending) t("تأكيد الكود","Verify code")
        else if (registerMode) t("إنشاء حساب","Create account") else t("تسجيل الدخول","Log in")
      primary.isEnabled = !busy
      primary.alpha = if (busy) 0.55f else 1f
      toggle.text = if (registerMode) t("عندك حساب؟ سجل دخولك","Already have an account? Log in")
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
          showStatus("خطأ في تجهيز حساب Cipher: ${it.message}\nتقدر تحاول تاني أو تسجل خروج.")
          renderSignedInActions(signedInActions, ::showStatus)
        }
      }
    }

    // Signed-in cold open: try provision, but the form + retry/sign-out stay visible.
    if (CipherBackend.client(this).isSignedIn) {
      busy = true; render()
      showStatus("جاري تجهيز حسابك…", error = false)
      val mail = getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
        .getString("email", "").orEmpty()
      lifecycleScope.launch {
        val needsMfa = runCatching {
          CipherBackend.needsMfaStepUp(this@CipherAuthActivity)
        }.getOrDefault(false)
        if (needsMfa) {
          busy = false; mfaPending = true; render()
          showStatus(t("اكتب كود تطبيق المصادقة عشان تكمل تسجيل الدخول","Enter your authenticator code to finish signing in"), error = false)
        } else {
          applyPendingAndProvision(mail)
        }
      }
    }

    forgot.setOnClickListener {
      val mail = email.text.toString().trim()
      if (!android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches()) {
        showStatus("اكتب إيميلك الأول وبعدين اضغط نسيت كلمة السر")
        return@setOnClickListener
      }
      busy = true; render()
      lifecycleScope.launch {
        runCatching { CipherBackend.client(this@CipherAuthActivity).requestPasswordReset(mail) }
          .onSuccess {
            busy = false; render()
            showStatus("بعتنا لك إيميل استعادة كلمة السر على $mail ✅", error = false)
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
            .onFailure { busy = false; render(); showStatus(t("الكود غلط أو انتهت صلاحيته، جرب كود جديد","Wrong or expired code, try a new one")) }
        }
        return@setOnClickListener
      }
      val mail = email.text.toString().trim().lowercase()
      val pass = password.text.toString()
      val user = username.text.toString().trim().lowercase().removePrefix("@")
      when {
        !android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches() -> {
          showStatus(t("اكتب إيميل صحيح","Enter a valid email")); return@setOnClickListener
        }
        pass.length < 6 -> {
          showStatus("كلمة السر لازم تكون ٦ حروف على الأقل"); return@setOnClickListener
        }
        registerMode && !CipherBackend.isValidUsername(user) -> {
          showStatus("اسم المستخدم: ٣-٣٢ حرف، حروف وأرقام و _ و . بس، ويبدأ بحرف أو رقم")
          return@setOnClickListener
        }
        registerMode && name.text.toString().trim().isBlank() -> {
          showStatus("اكتب اسمك الظاهر"); return@setOnClickListener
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
                showStatus(t("اكتب كود تطبيق المصادقة عشان تكمل تسجيل الدخول","Enter your authenticator code to finish signing in"), error = false)
              } else {
                applyPendingAndProvision(mail)
              }
            }
          } else if (false) {
            applyPendingAndProvision(mail)
          } else {
            busy = false; registerMode = false; render()
            showStatus("اتعمل الحساب ✅ أكد إيميلك من الرسالة اللي وصلتك، وبعدين سجل دخولك من هنا.", error = false)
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
    container.primaryButton(t("حاول تاني","Retry")) {
      container.removeAllViews()
      showStatus("جاري تجهيز حسابك…", false)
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
            .setPositiveButton("تمام", null)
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
      toast(if (now) "اتكتمت المحادثة" else "اتلغى الكتم")
    }
    actions.addView(mutePill)
    actions.addView(actionPill("🔍 Search") {
      toast("استخدم بحث من قائمة ⋮ جوا المحادثة")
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
        t("أخبار Cipher وملاحظات الإصدارات بتوصلك هنا.","Cipher news and release notes arrive here.")
      ) { finish() }
    }
    rows.rowButton(t("الأصوات والإشعارات","Sounds & notifications"), t("أصوات وإشعارات المحادثة دي","Sounds and notifications for this chat")) {
      val now = !mutedPrefs.getBoolean(conversationId, false)
      mutedPrefs.edit().putBoolean(conversationId, now).apply()
      toast(if (now) "الإشعارات اتكتمت" else "الإشعارات شغالة")
      recreate()
    }
    rows.rowButton(t("المساعدة","Help"), t("مساعدة ودعم Cipher من Flash Team","Cipher help and support by Flash Team")) {
      AlertDialog.Builder(this)
        .setTitle("Cipher Help")
        .setMessage(
          t("للمساعدة راجع @cipher، أو بلّغ عن أي محادثة من قائمتها.\n\n","For help check @cipher, or report any chat from its menu.\n\n") +
            "Cipher by Flash Team • Copyright © Flash Team"
        )
        .setPositiveButton("تمام", null)
        .show()
    }
    if (!official && username != null) {
      rows.rowButton("إبلاغ عن @$username", "البلاغ بيوصل لإدارة Cipher") {
        val peerId = intent.getStringExtra("peer_id")
        if (peerId == null) { toast("مش متاح"); return@rowButton }
        lifecycleScope.launch {
          runCatching {
            CipherBackend.report(this@CipherOfficialProfileActivity, "user", peerId, "reported from profile")
          }.onSuccess { toast("وصل البلاغ لإدارة Cipher ✅") }
            .onFailure { toast("خطأ: ${it.message}") }
        }
      }
    }
  }
}

/** Sticker packs on Cipher Supabase: browse/install published packs,
 *  create your own pack (pick images, name, publish), report packs.
 *  From chat: tap a sticker to send it. From settings (manage_mode): tap
 *  only previews — it never closes as if sending. */
class CipherStickersActivity : PassphraseRequiredActivity() {
  private lateinit var packsLayout: LinearLayout
  private var selectedPack: JSONObject? = null
  private val manageMode get() = intent.getBooleanExtra("manage_mode", false)

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val (_, root) = page(toolbar(t("ملصقات Cipher","Cipher stickers")))
    root.bodyText(
      if (manageMode) "اعمل حزمة ملصقاتك زي واتساب: سمّيها، اختار صور، وانشرها. أو ثبّت حزم غيرك."
      else "اختار حزمة واضغط ملصق عشان تبعته في المحادثة."
    )
    val slug = root.field("معرف الحزمة بالإنجليزي (مثال: my-pack)")
    val title = root.field("اسم الحزمة")
    root.primaryButton("إنشاء/تحديث حزمتي ونشرها") {
      val cleanSlug = slug.text.toString().trim().lowercase()
      if (cleanSlug.isBlank() || title.text.toString().trim().isBlank()) {
        toast("اكتب معرف واسم الحزمة"); return@primaryButton
      }
      lifecycleScope.launch {
        runCatching {
          selectedPack = CipherBackend.upsertStickerPack(
            this@CipherStickersActivity, cleanSlug, title.text.toString(), published = true)
        }.onSuccess { toast("الحزمة جاهزة ✅ دلوقتي اختار صور الملصقات"); refresh() }
          .onFailure { toast("خطأ: ${it.message}") }
      }
    }
    root.rowButton("إضافة صور ملصقات للحزمة المختارة") {
      if (selectedPack == null) { toast("اختار أو اعمل حزمة الأول"); return@rowButton }
      val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
      }
      @Suppress("DEPRECATION") startActivityForResult(intent, 44)
    }
    root.sectionTitle("الحزم المنشورة")
    packsLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.addView(packsLayout)
    refresh()
  }

  private fun refresh() {
    lifecycleScope.launch {
      runCatching { CipherBackend.listStickerPacks(this@CipherStickersActivity) }
        .onSuccess { packs ->
          packsLayout.removeAllViews()
          if (packs.length() == 0) packsLayout.bodyText("لسه مفيش حزم منشورة.")
          for (i in 0 until packs.length()) {
            val pack = packs.getJSONObject(i)
            packsLayout.sectionTitle("📦 ${pack.optString("title")} (${pack.optString("slug")})")
            packsLayout.rowButton("عرض ملصقات الحزمة") {
              selectedPack = pack
              showStickers(pack)
            }
            packsLayout.rowButton("تثبيت الحزمة") {
              lifecycleScope.launch {
                runCatching {
                  CipherBackend.installStickerPack(this@CipherStickersActivity, pack.getString("id"))
                }.onSuccess { toast("اتثبتت ✅") }.onFailure { toast("خطأ: ${it.message}") }
              }
            }
            packsLayout.rowButton("إبلاغ عن الحزمة") {
              lifecycleScope.launch {
                runCatching {
                  CipherBackend.reportStickerPack(
                    this@CipherStickersActivity, pack.getString("id"), "reported from app")
                }.onSuccess { toast("وصل البلاغ، شكرًا") }.onFailure { toast("خطأ: ${it.message}") }
              }
            }
          }
        }
        .onFailure { toast("خطأ: ${it.message}") }
    }
  }

  private fun showStickers(pack: JSONObject) {
    lifecycleScope.launch {
      runCatching { CipherBackend.listStickers(this@CipherStickersActivity, pack.getString("id")) }
        .onSuccess { stickers ->
          packsLayout.bodyText(
            "ملصقات ${pack.optString("title")}: ${stickers.length()}" +
              if (manageMode) "" else " — اضغط ملصق لإرساله"
          )
          val grid = LinearLayout(this@CipherStickersActivity).apply {
            orientation = LinearLayout.HORIZONTAL
          }
          packsLayout.addView(grid)
          var row = grid
          for (i in 0 until stickers.length()) {
            if (i > 0 && i % 4 == 0) {
              row = LinearLayout(this@CipherStickersActivity).apply {
                orientation = LinearLayout.HORIZONTAL
              }
              packsLayout.addView(row)
            }
            val sticker = stickers.getJSONObject(i)
            val url = CipherBackend.stickerPublicUrl(sticker.getString("object_path"))
            val image = ImageView(this@CipherStickersActivity).apply {
              layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply {
                marginEnd = dp(8); topMargin = dp(8)
              }
              scaleType = ImageView.ScaleType.FIT_CENTER
              setOnClickListener {
                if (manageMode) {
                  toast("دي معاينة بس — ابعت الملصق من جوا المحادثة")
                } else {
                  val payload = JSONObject().put("cipher_sticker", true).put("url", url)
                    .put("pack", pack.optString("slug")).toString()
                  setResult(RESULT_OK, Intent().putExtra("sticker_payload", payload))
                  finish()
                }
              }
            }
            row.addView(image)
            bitmapCache[url]?.let { image.setImageBitmap(it) } ?: lifecycleScope.launch {
              runCatching {
                withContext(Dispatchers.IO) {
                  URL(url).openStream().use { BitmapFactory.decodeStream(it) }
                }
              }.onSuccess { bmp ->
                if (bmp != null) { bitmapCache[url] = bmp; image.setImageBitmap(bmp) }
              }
            }
          }
        }
        .onFailure { toast("خطأ: ${it.message}") }
    }
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode != 44 || resultCode != RESULT_OK) return
    val pack = selectedPack ?: return
    val uris = mutableListOf<Uri>()
    data?.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
    data?.data?.let { uris.add(it) }
    lifecycleScope.launch {
      runCatching {
        for (uri in uris) {
          val name = "sticker-${System.currentTimeMillis()}.png"
          val mime = contentResolver.getType(uri) ?: "image/png"
          val bytes = withContext(Dispatchers.IO) {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
              ?: throw IllegalStateException("مش قادر أقرأ الصورة")
          }
          CipherBackend.uploadSticker(
            this@CipherStickersActivity, pack.getString("id"), pack.getString("slug"),
            name, mime, bytes
          )
        }
      }.onSuccess { toast("اترفعت الملصقات ✅"); showStickers(pack) }
        .onFailure { toast("خطأ في الرفع: ${it.message}") }
    }
  }
}

