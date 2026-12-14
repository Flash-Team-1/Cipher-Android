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
    titleRow.addView(TextView(this).apply {
      text = "✓"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
      setTypeface(typeface, Typeface.BOLD)
      background = circle(VERIFIED_BLUE)
      layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(6) }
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

private fun PassphraseRequiredActivity.openChat(conv: CipherBackend.Conversation) {
  startActivity(
    Intent(this, CipherChatActivity::class.java)
      .putExtra("conversation_id", conv.id).putExtra("kind", conv.kind)
      .putExtra("title", conv.title)
      .putStringArrayListExtra("members", ArrayList(conv.memberIds))
      .putExtra("read_only", conv.readOnly)
      .putExtra("is_official", conv.isOfficial)
      .putExtra("is_verified", conv.isVerified)
      .putExtra("peer_id", conv.peerId)
      .putExtra("peer_username", conv.peerUsername)
      .putExtra("avatar_path", conv.avatarPath)
  )
}

/** Cipher email registration / login — Signal-style onboarding, Cipher branding,
 *  backed by the owner's Supabase (email + password instead of phone/SMS).
 *  Always renders: a signed-in but unprovisioned account gets retry/sign-out,
 *  never a blank screen. */
class CipherAuthActivity : PassphraseRequiredActivity() {
  private var registerMode = false
  private var busy = false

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
      text = "Welcome to Cipher • مراسلة مشفرة من Flash Team\nسجل بالإيميل وكلمة السر — من غير رقم موبايل ولا رسائل SMS."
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

    val name = root.field("الاسم الظاهر • Profile name")
    val username = root.field("اسم المستخدم • Username (a-z, 0-9, _)")
    val email = root.field("الإيميل • Email", email = true)
    val password = root.field("كلمة السر • Password", password = true)
    val primary = root.primaryButton("تسجيل الدخول • Log in") {}
    val forgot = TextView(this).apply {
      text = "نسيت كلمة السر؟ • Forgot password?"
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
      primary.text = if (busy) "جاري التحميل… Loading"
        else if (registerMode) "إنشاء حساب • Create account" else "تسجيل الدخول • Log in"
      primary.isEnabled = !busy
      primary.alpha = if (busy) 0.55f else 1f
      toggle.text = if (registerMode) "عندك حساب؟ سجل دخولك • Already have an account? Log in"
        else "جديد على Cipher؟ إنشاء حساب • New to Cipher? Create account"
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
      applyPendingAndProvision(mail)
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
      val mail = email.text.toString().trim().lowercase()
      val pass = password.text.toString()
      val user = username.text.toString().trim().lowercase().removePrefix("@")
      when {
        !android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches() -> {
          showStatus("اكتب إيميل صحيح • Enter a valid email"); return@setOnClickListener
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
    container.primaryButton("حاول تاني • Retry") {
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
    container.rowButton("تسجيل الخروج • Sign out") {
      lifecycleScope.launch {
        runCatching { CipherBackend.logout(this@CipherAuthActivity) }
        recreate()
      }
    }
  }

  private fun openHome() {
    startActivity(
      Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    finish()
  }
}

/** New Cipher chat (by username search) or new group — separate entry points
 *  from the real compose / create-group flows. */
class CipherComposeActivity : PassphraseRequiredActivity() {
  private var busy = false

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val groupMode = intent.getStringExtra("mode") == "group"
    val (_, root) = page(
      toolbar(if (groupMode) "مجموعة جديدة • New group" else "محادثة جديدة • New chat")
    )

    if (!groupMode) {
      root.bodyText("ابحث باسم مستخدم Cipher وابدأ محادثة مشفرة.")
      val username = root.field("اسم المستخدم • @username")
      val resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
      lateinit var searchButton: Button
      searchButton = root.primaryButton("بحث • Search") {
        if (busy) return@primaryButton
        val query = username.text.toString().trim().lowercase().removePrefix("@")
        if (!CipherBackend.isValidUsername(query)) {
          toast("اسم مستخدم غير صالح"); return@primaryButton
        }
        busy = true; searchButton.isEnabled = false
        resultBox.removeAllViews()
        resultBox.bodyText("جاري البحث…")
        lifecycleScope.launch {
          runCatching { CipherBackend.findProfileByUsername(this@CipherComposeActivity, query) }
            .onSuccess { profile ->
              busy = false; searchButton.isEnabled = true
              resultBox.removeAllViews()
              if (profile == null) {
                resultBox.bodyText("مفيش مستخدم بالاسم ده على Cipher.")
                return@onSuccess
              }
              val myId = CipherBackend.client(this@CipherComposeActivity).session?.userId
              when {
                profile.optString("user_id") == myId ->
                  resultBox.bodyText("ده حسابك انت 🙂")
                profile.optBoolean("is_banned") ->
                  resultBox.bodyText("الحساب ده محظور من إدارة Cipher.")
                else -> {
                  val display = profile.optString("display_name")
                    .ifBlank { profile.optString("username") }
                  val row = LinearLayout(this@CipherComposeActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(12), 0, dp(12))
                  }
                  row.addView(avatarView(display, profile.optString("avatar_path"), 48,
                    profile.optBoolean("is_official")))
                  val texts = LinearLayout(this@CipherComposeActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                  }
                  texts.addView(TextView(this@CipherComposeActivity).apply {
                    text = display + when {
                      profile.optBoolean("is_official") -> "  ✓ رسمي"
                      profile.optBoolean("is_verified") -> "  ✓ موثق"
                      else -> ""
                    }
                    textSize = 17f; setTextColor(ink()); setTypeface(typeface, Typeface.BOLD)
                  })
                  texts.addView(TextView(this@CipherComposeActivity).apply {
                    text = "@${profile.optString("username")}"
                    textSize = 14f; setTextColor(muted())
                  })
                  row.addView(texts)
                  resultBox.addView(row)
                  resultBox.primaryButton("بدء محادثة • Start chat") {
                    if (busy) return@primaryButton
                    busy = true
                    lifecycleScope.launch {
                      runCatching {
                        val cid = CipherBackend.directConversation(
                          this@CipherComposeActivity, profile.getString("user_id"))
                        CipherBackend.listConversations(this@CipherComposeActivity)
                          .first { it.id == cid }
                      }.onSuccess { conv ->
                        CipherBackend.mirrorConversations(this@CipherComposeActivity, listOf(conv))
                        openChat(conv); finish()
                      }.onFailure { busy = false; toast("خطأ: ${it.message}") }
                    }
                  }
                }
              }
            }
            .onFailure {
              busy = false; searchButton.isEnabled = true
              resultBox.removeAllViews()
              resultBox.bodyText("خطأ في البحث: ${it.message}")
            }
        }
      }
      root.addView(resultBox)
      root.rowButton("إنشاء مجموعة • New group", "محادثة جماعية مشفرة") {
        startActivity(Intent(this, CipherComposeActivity::class.java).putExtra("mode", "group"))
      }
    } else {
      // Group form first, as in the original create-group flow.
      root.bodyText("سمّي المجموعة واكتب أسماء مستخدمي الأعضاء مفصولة بفاصلة.")
      val groupTitle = root.field("اسم المجموعة • Group name")
      val members = root.field("الأعضاء • @user1, @user2")
      lateinit var createButton: Button
      createButton = root.primaryButton("إنشاء مجموعة • Create group") {
        if (busy) return@primaryButton
        val names = members.text.toString().split(",")
          .map { it.trim().lowercase().removePrefix("@") }.filter { it.isNotEmpty() }
        if (names.isEmpty()) { toast("اكتب عضو واحد على الأقل"); return@primaryButton }
        if (names.any { !CipherBackend.isValidUsername(it) }) {
          toast("فيه اسم مستخدم غير صالح"); return@primaryButton
        }
        busy = true; createButton.isEnabled = false
        lifecycleScope.launch {
          runCatching {
            val myId = CipherBackend.client(this@CipherComposeActivity).session?.userId
            val ids = names.map { name ->
              val profile = CipherBackend.findProfileByUsername(this@CipherComposeActivity, name)
                ?: throw IllegalStateException("مفيش مستخدم: @$name")
              if (profile.optBoolean("is_banned")) throw IllegalStateException("@$name محظور")
              if (profile.optString("user_id") == myId) throw IllegalStateException("انت عضو تلقائيًا")
              profile.getString("user_id")
            }
            val cid = CipherBackend.createGroup(
              this@CipherComposeActivity,
              groupTitle.text.toString().trim().ifBlank { "مجموعة Cipher" }, ids
            )
            CipherBackend.listConversations(this@CipherComposeActivity).first { it.id == cid }
          }.onSuccess { conv ->
            CipherBackend.mirrorConversations(this@CipherComposeActivity, listOf(conv))
            openChat(conv); finish()
          }.onFailure {
            busy = false; createButton.isEnabled = true
            toast("خطأ: ${it.message}")
          }
        }
      }
      root.rowButton("محادثة فردية • New chat", "ابحث باسم مستخدم") {
        startActivity(Intent(this, CipherComposeActivity::class.java).putExtra("mode", "direct"))
      }
    }
    root.rowButton("محادثاتي على Cipher • My Cipher chats") {
      startActivity(Intent(this, CipherChatsActivity::class.java))
    }
  }
}

/** Existing Cipher (Supabase) conversations, Signal list-row style.
 *  The same chats are mirrored into the real ConversationList. */
class CipherChatsActivity : PassphraseRequiredActivity() {
  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val (_, root) = page(toolbar("Cipher"))
    val state = TextView(this).apply { textSize = 15f; setTextColor(muted()); text = "جاري التحميل…" }
    root.addView(state)
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.addView(list)
    fun load() {
      lifecycleScope.launch {
        runCatching { CipherBackend.listConversations(this@CipherChatsActivity) }
          .onSuccess { convs ->
            CipherBackend.mirrorConversations(this@CipherChatsActivity, convs)
            state.text = if (convs.isEmpty()) "لسه مفيش محادثات على Cipher. ابدأ محادثة من زر المحادثة الجديدة." else ""
            list.removeAllViews()
            for (conv in convs) {
              val row = LinearLayout(this@CipherChatsActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10)); isClickable = true
                setOnClickListener { openChat(conv) }
              }
              row.addView(avatarView(conv.title, conv.avatarPath, 52, conv.isOfficial))
              val texts = LinearLayout(this@CipherChatsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
              }
              texts.addView(TextView(this@CipherChatsActivity).apply {
                text = conv.title + when {
                  conv.isOfficial -> "  ✓"
                  conv.isVerified -> "  ✓"
                  else -> ""
                }
                textSize = 17f; setTextColor(ink()); setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
              })
              texts.addView(TextView(this@CipherChatsActivity).apply {
                text = conv.lastSnippet ?: if (conv.isOfficial) "Official chat" else ""
                textSize = 14f; setTextColor(muted()); maxLines = 1
              })
              row.addView(texts)
              if (conv.unread > 0) {
                row.addView(TextView(this@CipherChatsActivity).apply {
                  text = conv.unread.toString(); textSize = 12f; gravity = Gravity.CENTER
                  setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
                  background = rounded(SIGNAL_BLUE, 999)
                  setPadding(dp(8), dp(2), dp(8), dp(2))
                })
              }
              list.addView(row)
            }
          }
          .onFailure { state.text = "خطأ: ${it.message}" }
      }
    }
    load()
    root.rowButton("تحديث • Refresh") { state.text = "جاري التحميل…"; load() }
  }
}

/** 1:1 and group chat: Signal-protocol encrypted payloads via Supabase.
 *  Official direct chat matches the reference: avatar + name + blue verified
 *  badge + "Official chat" subtitle + mute/menu, announcement cards, bottom
 *  pill "The only official chat from Cipher", one-way (no reply box). */
class CipherChatActivity : PassphraseRequiredActivity() {
  private lateinit var conversation: CipherBackend.Conversation
  private lateinit var messagesLayout: LinearLayout
  private lateinit var scroll: ScrollView
  private var lastHash = 0
  private var searchQuery = ""

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    conversation = CipherBackend.Conversation(
      id = intent.getStringExtra("conversation_id") ?: "",
      kind = intent.getStringExtra("kind") ?: "direct",
      title = intent.getStringExtra("title") ?: "Cipher",
      memberIds = intent.getStringArrayListExtra("members") ?: emptyList(),
      readOnly = intent.getBooleanExtra("read_only", false),
      peerId = intent.getStringExtra("peer_id"),
      peerUsername = intent.getStringExtra("peer_username"),
      isOfficial = intent.getBooleanExtra("is_official", false),
      isVerified = intent.getBooleanExtra("is_verified", false),
      avatarPath = intent.getStringExtra("avatar_path")
    )
    val mutedPrefs = getSharedPreferences("cipher_muted", MODE_PRIVATE)
    fun isMuted() = mutedPrefs.getBoolean(conversation.id, false)

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL; setBackgroundColor(bg())
    }
    val subtitle = when {
      conversation.isOfficial -> "Official chat"
      conversation.kind == "group" -> "${conversation.memberIds.size} members"
      conversation.peerUsername != null -> "@${conversation.peerUsername}"
      else -> null
    }
    root.addView(
      toolbar(
        title = conversation.title,
        subtitle = subtitle,
        badge = when {
          conversation.isOfficial -> "Official"
          conversation.isVerified -> "Verified"
          else -> null
        },
        avatarName = conversation.title,
        avatarPath = conversation.avatarPath,
        official = conversation.isOfficial,
        onTitleClick = { openProfileDetails() },
        actions = listOf(
          (if (isMuted()) "🔕" else "🔔") to {
            mutedPrefs.edit().putBoolean(conversation.id, !isMuted()).apply()
            toast(if (isMuted()) "اتكتمت المحادثة" else "اتلغى الكتم")
            recreate()
          },
          "⋮" to { showMenu() }
        )
      )
    )
    scroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    messagesLayout = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(12), dp(16), dp(12))
    }
    scroll.addView(messagesLayout)
    root.addView(scroll)

    if (conversation.readOnly) {
      // Bottom pill, exactly as the official-chat reference. No reply box.
      val pillWrap = LinearLayout(this).apply {
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(10), dp(20), dp(18))
      }
      pillWrap.addView(TextView(this).apply {
        text = "The only official chat from Cipher"
        textSize = 14f; gravity = Gravity.CENTER; setTextColor(ink())
        background = rounded(surface(), 999)
        setPadding(dp(20), dp(12), dp(20), dp(12))
      })
      root.addView(pillWrap)
    } else {
      val inputRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(8), dp(10), dp(12))
      }
      inputRow.addView(TextView(this).apply {
        text = "+"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(muted())
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setOnClickListener { pickAttachment() }
      })
      val input = EditText(this).apply {
        hint = "Cipher message"; textSize = 16f
        setTextColor(ink()); setHintTextColor(muted())
        background = rounded(surface(), 999)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        maxLines = 4
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
      }
      inputRow.addView(input)
      inputRow.addView(TextView(this).apply {
        text = "☺"; textSize = 22f; gravity = Gravity.CENTER; setTextColor(muted())
        setPadding(dp(8), dp(4), dp(4), dp(4))
        setOnClickListener {
          @Suppress("DEPRECATION")
          startActivityForResult(Intent(this@CipherChatActivity, CipherStickersActivity::class.java), 43)
        }
      })
      inputRow.addView(TextView(this).apply {
        text = "➤"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        background = circle(SIGNAL_BLUE)
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(6) }
        setOnClickListener {
          val text = input.text.toString().trim()
          if (text.isEmpty()) return@setOnClickListener
          input.setText("")
          lifecycleScope.launch {
            runCatching { CipherBackend.sendMessage(this@CipherChatActivity, conversation, text) }
              .onSuccess { lastHash = 0; refresh() }
              .onFailure { toast("خطأ في الإرسال: ${it.message}") }
          }
        }
      })
      root.addView(inputRow)
    }
    setContentView(root)
    lifecycleScope.launch {
      while (isActive) {
        refresh()
        delay(3000)
      }
    }
  }

  private fun openProfileDetails() {
    startActivity(
      Intent(this, CipherOfficialProfileActivity::class.java)
        .putExtra("title", conversation.title)
        .putExtra("peer_id", conversation.peerId)
        .putExtra("peer_username", conversation.peerUsername)
        .putExtra("avatar_path", conversation.avatarPath)
        .putExtra("is_official", conversation.isOfficial)
        .putExtra("is_verified", conversation.isVerified)
        .putExtra("conversation_id", conversation.id)
        .putExtra("kind", conversation.kind)
    )
  }

  private fun showMenu() {
    val items = mutableListOf("تفاصيل المحادثة • Details", "بحث • Search", "إبلاغ • Report")
    if (!conversation.readOnly) items.add(1, "ملصقات • Stickers")
    AlertDialog.Builder(this)
      .setItems(items.toTypedArray()) { _, which ->
        when (items[which]) {
          "تفاصيل المحادثة • Details" -> openProfileDetails()
          "ملصقات • Stickers" -> {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, CipherStickersActivity::class.java), 43)
          }
          "بحث • Search" -> {
            val field = EditText(this).apply { hint = "ابحث في المحادثة" }
            AlertDialog.Builder(this)
              .setTitle("بحث • Search")
              .setView(field)
              .setPositiveButton("بحث") { _, _ ->
                searchQuery = field.text.toString().trim()
                lastHash = 0; refresh()
              }
              .setNegativeButton("إلغاء") { _, _ -> searchQuery = ""; lastHash = 0; refresh() }
              .show()
          }
          "إبلاغ • Report" -> lifecycleScope.launch {
            runCatching {
              val type = if (conversation.kind == "group") "group" else "user"
              val target = if (conversation.kind == "group") conversation.id
                else conversation.peerId ?: conversation.id
              CipherBackend.report(this@CipherChatActivity, type, target, "reported from chat")
            }.onSuccess { toast("وصل البلاغ لإدارة Cipher ✅") }
              .onFailure { toast("خطأ: ${it.message}") }
          }
        }
      }
      .show()
  }

  private fun pickAttachment() {
    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
      addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
    }
    @Suppress("DEPRECATION") startActivityForResult(intent, 42)
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == 43 && resultCode == RESULT_OK) {
      val payload = data?.getStringExtra("sticker_payload") ?: return
      lifecycleScope.launch {
        runCatching {
          CipherBackend.sendMessage(this@CipherChatActivity, conversation, payload, kind = "sticker")
        }.onSuccess { lastHash = 0; refresh() }
          .onFailure { toast("خطأ: ${it.message}") }
      }
      return
    }
    if (requestCode != 42 || resultCode != RESULT_OK) return
    val uri = data?.data ?: return
    lifecycleScope.launch {
      runCatching {
        val name = CipherBackend.sanitizeFileName(queryName(uri))
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val bytes = withContext(Dispatchers.IO) {
          contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("مش قادر أقرأ الملف")
        }
        if (bytes.size > 50 * 1024 * 1024) throw IllegalStateException("الملف أكبر من ٥٠ ميجا")
        val payload = CipherBackend.uploadAttachment(
          this@CipherChatActivity, conversation.id, name, mime, bytes)
        CipherBackend.sendMessage(this@CipherChatActivity, conversation, payload, kind = "attachment")
      }.onSuccess { lastHash = 0; refresh() }
        .onFailure { toast("خطأ في الإرفاق: ${it.message}") }
    }
  }

  private fun queryName(uri: Uri): String {
    contentResolver.query(uri, null, null, null, null)?.use { cursor ->
      val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
      if (index >= 0 && cursor.moveToFirst()) return cursor.getString(index) ?: "file"
    }
    return "file"
  }

  private fun refresh() {
    lifecycleScope.launch {
      runCatching { CipherBackend.fetchMessages(this@CipherChatActivity, conversation) }
        .onSuccess { messages ->
          // Diff-ish refresh: rebuild only when content actually changed.
          val hash = messages.fold(searchQuery.hashCode()) { acc, m -> acc * 31 + m.id.hashCode() + m.text.hashCode() }
          if (hash == lastHash) return@onSuccess
          lastHash = hash
          messagesLayout.removeAllViews()
          if (messages.isEmpty()) {
            messagesLayout.bodyText(
              if (conversation.isOfficial) "إعلانات Cipher الرسمية هتظهر هنا."
              else "ابدأ المحادثة — الرسائل مشفرة من الطرف للطرف."
            )
          }
          var matches = 0
          for (message in messages) {
            val parsed = runCatching { JSONObject(message.text) }.getOrNull()
            val attachment = parsed?.takeIf { it.optBoolean("cipher_attachment") }
            val sticker = parsed?.takeIf { it.optBoolean("cipher_sticker") }
            val highlighted = searchQuery.isNotBlank() &&
              message.text.contains(searchQuery, ignoreCase = true)
            if (highlighted) matches++

            if (conversation.isOfficial && !message.mine && sticker == null && attachment == null) {
              // Announcement card, as in the official-chat reference.
              val card = LinearLayout(this@CipherChatActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(surface(), 18)
                setPadding(dp(18), dp(16), dp(18), dp(16))
                layoutParams = LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
              }
              val head = LinearLayout(this@CipherChatActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
              }
              head.addView(avatarView("Cipher", conversation.avatarPath, 36, official = true))
              head.addView(TextView(this@CipherChatActivity).apply {
                text = "  Cipher  ✓"; textSize = 16f; setTextColor(ink())
                setTypeface(typeface, Typeface.BOLD)
              })
              card.addView(head)
              card.addView(TextView(this@CipherChatActivity).apply {
                text = message.text; textSize = 16f; setTextColor(ink())
                setPadding(0, dp(12), 0, dp(8))
              })
              card.addView(TextView(this@CipherChatActivity).apply {
                text = message.sentAt.take(16).replace('T', ' ')
                textSize = 12f; setTextColor(muted())
              })
              messagesLayout.addView(card)
              continue
            }

            if (sticker != null) {
              val image = ImageView(this@CipherChatActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(140), dp(140)).apply {
                  topMargin = dp(10)
                  gravity = if (message.mine) Gravity.END else Gravity.START
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
              }
              messagesLayout.addView(image)
              val url = sticker.optString("url")
              bitmapCache[url]?.let { image.setImageBitmap(it) } ?: lifecycleScope.launch {
                runCatching {
                  withContext(Dispatchers.IO) {
                    URL(url).openStream().use { BitmapFactory.decodeStream(it) }
                  }
                }.onSuccess { bmp ->
                  if (bmp != null) { bitmapCache[url] = bmp; image.setImageBitmap(bmp) }
                }
              }
              continue
            }

            if (!message.mine && conversation.kind == "group" && message.senderName.isNotBlank()) {
              messagesLayout.addView(TextView(this@CipherChatActivity).apply {
                text = message.senderName; textSize = 12f; setTextColor(SIGNAL_BLUE)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(6), dp(10), 0, dp(2))
              })
            }
            val bubble = TextView(this@CipherChatActivity).apply {
              text = if (attachment != null) {
                "📎 ${CipherBackend.sanitizeFileName(attachment.optString("name"))}\nاضغط للتنزيل"
              } else message.text
              textSize = 16f
              setTextColor(if (message.mine) Color.WHITE else ink())
              setPadding(dp(14), dp(10), dp(14), dp(10))
              background = rounded(
                when {
                  highlighted -> Color.rgb(255, 236, 170)
                  message.mine -> SIGNAL_BLUE
                  else -> surface()
                }, 18
              )
              if (highlighted && message.mine) setTextColor(ink())
              layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
              ).apply {
                topMargin = dp(6)
                gravity = if (message.mine) Gravity.END else Gravity.START
                marginStart = if (message.mine) dp(56) else 0
                marginEnd = if (message.mine) 0 else dp(56)
              }
              if (attachment != null) setOnClickListener { download(attachment) }
            }
            messagesLayout.addView(bubble)
          }
          if (searchQuery.isNotBlank()) toast("لقينا $matches رسالة مطابقة")
          scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
  }

  private fun download(payload: JSONObject) {
    lifecycleScope.launch {
      runCatching {
        val bytes = CipherBackend.downloadAttachment(this@CipherChatActivity, conversation.id, payload)
        val safeName = CipherBackend.sanitizeFileName(payload.optString("name", "cipher-file"))
        val file = File(cacheDir, safeName)
        withContext(Dispatchers.IO) { file.writeBytes(bytes) }
        val uri = FileProvider.getUriForFile(this@CipherChatActivity, "$packageName.fileprovider", file)
        startActivity(Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(uri, payload.optString("mime", "*/*"))
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
      }.onFailure { toast("خطأ في التنزيل: ${it.message}") }
    }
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
    if (official || verified) {
      nameRow.addView(TextView(this).apply {
        text = "✓"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        background = circle(VERIFIED_BLUE)
        layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
          marginStart = dp(8); gravity = Gravity.CENTER_VERTICAL
        }
        contentDescription = if (official) "Official" else "Verified"
      })
    }
    root.addView(nameRow)
    if (username != null) {
      root.addView(TextView(this).apply {
        text = "@$username"; textSize = 15f; gravity = Gravity.CENTER; setTextColor(muted())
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
              "الحساب الرسمي الوحيد لـ Cipher من Flash Team.\n" +
                "The only official Cipher account by Flash Team.\n" +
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
        "Official-only chat",
        "دي المحادثة الرسمية الوحيدة من Cipher — للقراءة بس، مش هتقدر ترد عليها."
      ) { finish() }
      rows.rowButton(
        "News & release notes",
        "أخبار Cipher وملاحظات الإصدارات بتوصلك في المحادثة الرسمية."
      ) { finish() }
    }
    rows.rowButton("Sounds & notifications", "أصوات وإشعارات المحادثة دي") {
      val now = !mutedPrefs.getBoolean(conversationId, false)
      mutedPrefs.edit().putBoolean(conversationId, now).apply()
      toast(if (now) "الإشعارات اتكتمت" else "الإشعارات شغالة")
      recreate()
    }
    rows.rowButton("Help / Support center", "مساعدة ودعم Cipher من Flash Team") {
      AlertDialog.Builder(this)
        .setTitle("Cipher Help")
        .setMessage(
          "للمساعدة: راجع المحادثة الرسمية @cipher لأخبار Cipher، " +
            "أو بلّغ عن أي محادثة من قائمتها وهيوصل البلاغ لإدارة Cipher.\n\n" +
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
    val (_, root) = page(toolbar("ملصقات Cipher • Stickers"))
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

/** Cipher admin: official-only dashboard (reports, verify, announce).
 *  Fresh server check on create — a stale pref never opens admin. */
class CipherAdminReportsActivity : PassphraseRequiredActivity() {
  private lateinit var statsLayout: LinearLayout
  private lateinit var listLayout: LinearLayout
  private lateinit var stateLabel: TextView
  private var reports: org.json.JSONArray? = null
  private var filter: String = "all"
  private var query: String = ""

  private fun card(parent: LinearLayout): LinearLayout {
    val card = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(18), dp(16), dp(18), dp(16))
      background = rounded(surface(), 18)
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(14) }
    }
    parent.addView(card)
    return card
  }

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val (_, root) = page(toolbar("إدارة Cipher • Admin"))
    val gate = TextView(this).apply {
      text = "جاري التحقق من الحساب الرسمي…"; textSize = 15f; setTextColor(muted())
    }
    root.addView(gate)
    lifecycleScope.launch {
      val profile = runCatching { CipherBackend.myProfile(this@CipherAdminReportsActivity) }
        .getOrNull()
      if (profile?.optBoolean("is_official") != true) {
        toast("قسم الإدارة للحساب الرسمي @cipher بس")
        finish()
        return@launch
      }
      gate.visibility = View.GONE
      buildDashboard(root)
    }
  }

  private fun buildDashboard(root: LinearLayout) {
    val badgeCard = card(root)
    badgeCard.sectionTitle("الحساب الرسمي ✓ رسمي")
    badgeCard.bodyText("علامة «رسمي» خاصة بـ Cipher نفسه، ومختلفة عن علامة «موثق» اللي بتديها للحسابات من هنا.")

    statsLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    root.addView(statsLayout)

    val verifyCard = card(root)
    verifyCard.sectionTitle("توثيق الحسابات ✓")
    verifyCard.bodyText("ابحث باسم المستخدم ووثّق الحساب أو ألغي توثيقه.")
    val verifyName = verifyCard.field("اسم المستخدم • @username")
    verifyCard.primaryButton("توثيق الحساب ✓ موثق") {
      act {
        val profile = CipherBackend.findProfileByUsername(
          this@CipherAdminReportsActivity, verifyName.text.toString())
          ?: throw IllegalStateException("مفيش مستخدم بالاسم ده")
        CipherBackend.adminSetVerified(
          this@CipherAdminReportsActivity, profile.getString("user_id"), true)
      }
    }
    verifyCard.rowButton("إلغاء التوثيق") {
      act {
        val profile = CipherBackend.findProfileByUsername(
          this@CipherAdminReportsActivity, verifyName.text.toString())
          ?: throw IllegalStateException("مفيش مستخدم بالاسم ده")
        CipherBackend.adminSetVerified(
          this@CipherAdminReportsActivity, profile.getString("user_id"), false)
      }
    }

    val announceCard = card(root)
    announceCard.sectionTitle("إعلان رسمي 📣")
    announceCard.bodyText("ينشر رسالة رسمية لكل المستخدمين في المحادثة الرسمية.")
    val announceText = announceCard.field("نص الإعلان")
    announceCard.primaryButton("نشر الإعلان") {
      val text = announceText.text.toString().trim()
      if (text.isBlank()) { toast("اكتب نص الإعلان"); return@primaryButton }
      lifecycleScope.launch {
        runCatching { CipherBackend.announce(this@CipherAdminReportsActivity, text) }
          .onSuccess { toast("اتنشر الإعلان ✅"); announceText.setText("") }
          .onFailure { toast("خطأ: ${it.message}") }
      }
    }

    val reportsCard = card(root)
    reportsCard.sectionTitle("بلاغات الإدارة 🚨")
    reportsCard.bodyText("البلاغات بتوصلك هنا. مفيش إشعار إيميل/بوش لسه، افتح الصفحة دي للمتابعة.")
    val search = reportsCard.field("بحث في البلاغات • search")
    search.addTextChangedListener(object : TextWatcher {
      override fun afterTextChanged(e: Editable?) {
        query = e?.toString()?.trim()?.lowercase().orEmpty(); render()
      }
      override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
    })
    val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    reportsCard.addView(filters)
    listOf(
      "all" to "الكل", "open" to "مفتوح", "user" to "مستخدم",
      "sticker_pack" to "ملصقات", "group" to "مجموعات"
    ).forEach { (key, label) ->
      filters.addView(Button(this).apply {
        text = label; textSize = 12f; isAllCaps = false
        setOnClickListener { filter = key; render() }
      })
    }
    stateLabel = TextView(this).apply { setTextColor(muted()); setPadding(0, dp(10), 0, dp(4)) }
    reportsCard.addView(stateLabel)
    listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    reportsCard.addView(listLayout)
    reportsCard.rowButton("تحديث البلاغات") { refresh() }
    refresh()
  }

  private fun refresh() {
    stateLabel.text = "جاري تحميل البلاغات… Loading"
    lifecycleScope.launch {
      runCatching { CipherBackend.listReports(this@CipherAdminReportsActivity) }
        .onSuccess { reports = it; render() }
        .onFailure {
          stateLabel.text = "حصل خطأ في التحميل: ${it.message}"
          listLayout.removeAllViews()
        }
    }
  }

  private fun render() {
    val all = reports ?: return
    var open = 0; var users = 0; var packs = 0
    for (i in 0 until all.length()) {
      val r = all.getJSONObject(i)
      if (r.optString("status") == "open") open++
      if (r.optString("target_type") == "user") users++
      if (r.optString("target_type") == "sticker_pack") packs++
    }
    statsLayout.removeAllViews()
    listOf(
      "البلاغات\n${all.length()}" to OFFICIAL_TEAL, "مفتوح\n$open" to Color.rgb(178, 44, 44),
      "مستخدمين\n$users" to SIGNAL_BLUE, "ملصقات\n$packs" to muted()
    ).forEach { (text, color) ->
      statsLayout.addView(TextView(this).apply {
        this.text = text; gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 13f
        setPadding(dp(8), dp(12), dp(8), dp(12))
        background = rounded(color, 14)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          .apply { marginEnd = dp(8); topMargin = dp(14) }
      })
    }
    listLayout.removeAllViews()
    var shown = 0
    for (i in 0 until all.length()) {
      val report = all.getJSONObject(i)
      val type = report.optString("target_type")
      val status = report.optString("status")
      if (filter != "all" && filter != type && filter != status) continue
      val hay = "$type $status ${report.optString("reason")} ${report.optString("target_id")}".lowercase()
      if (query.isNotBlank() && !hay.contains(query)) continue
      shown++
      val item = card(listLayout)
      item.bodyText(
        (when (type) {
          "user" -> "مستخدم"; "sticker_pack" -> "حزمة ملصقات"; "group" -> "مجموعة"; else -> type
        }) + " • " + (when (status) {
          "open" -> "مفتوح"; "dismissed" -> "تم التجاهل"; "actioned" -> "تم التصرف"; else -> status
        }),
        13f, if (status == "open") Color.rgb(178, 44, 44) else muted()
      )
      item.bodyText(report.optString("reason").ifBlank { "بدون سبب مكتوب" }, 15f, ink())
      item.bodyText("الهدف: ${report.optString("target_id")}")
      item.bodyText(report.optString("created_at"))
      if (status == "open") {
        item.rowButton("تجاهل البلاغ") {
          act {
            CipherBackend.adminSetReportStatus(
              this@CipherAdminReportsActivity, report.getString("id"), "dismissed")
          }
        }
        if (type == "user") item.rowButton("حظر المستخدم") {
          act {
            CipherBackend.adminSetBanned(
              this@CipherAdminReportsActivity, report.getString("target_id"), true)
            CipherBackend.adminSetReportStatus(
              this@CipherAdminReportsActivity, report.getString("id"), "actioned")
          }
        }
        if (type == "sticker_pack") item.rowButton("حذف حزمة الملصقات") {
          act {
            CipherBackend.adminRemoveStickerPack(
              this@CipherAdminReportsActivity, report.getString("target_id"))
            CipherBackend.adminSetReportStatus(
              this@CipherAdminReportsActivity, report.getString("id"), "actioned")
          }
        }
      }
    }
    stateLabel.text = when {
      all.length() == 0 -> "مفيش بلاغات 🎉"
      shown == 0 -> "مفيش نتائج مطابقة للبحث أو الفلتر."
      else -> "عرض $shown من ${all.length()} بلاغ"
    }
  }

  private fun act(block: suspend () -> Unit) {
    lifecycleScope.launch {
      runCatching { block() }
        .onSuccess { toast("تم ✅"); refresh() }
        .onFailure { toast("خطأ: ${it.message}") }
    }
  }
}

/** Cipher profile (Supabase-backed). The real EditProfile screens also write
 *  through CipherBackend; this is the Cipher summary entry. */
class CipherProfileActivity : PassphraseRequiredActivity() {
  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val (_, root) = page(toolbar("Profile • البروفايل"))
    val state = TextView(this).apply {
      textSize = 15f; setTextColor(muted()); text = "جاري تحميل بروفايلك من Cipher…"
    }
    root.addView(state)
    val content = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
    }
    root.addView(content)
    lifecycleScope.launch {
      runCatching { CipherBackend.myProfile(this@CipherProfileActivity) }
        .onSuccess { profile ->
          if (profile == null) {
            state.text = "لسه مفيش بروفايل Cipher للحساب ده. سجل دخولك تاني عشان يتعمل."
            return@onSuccess
          }
          state.text = ""
          val username = profile.optString("username")
          val display = profile.optString("display_name").ifBlank { username.ifBlank { "Cipher" } }
          val official = profile.optBoolean("is_official")
          val verified = profile.optBoolean("is_verified")
          content.addView(avatarView(display, profile.optString("avatar_path"), 96, official).apply {
            (layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
          })
          content.addView(TextView(this@CipherProfileActivity).apply {
            text = display + if (official || verified) "  ✓" else ""
            textSize = 24f; gravity = Gravity.CENTER; setTextColor(ink())
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(14), 0, 0)
          })
          if (username.isNotBlank()) {
            content.addView(TextView(this@CipherProfileActivity).apply {
              text = "@$username"; textSize = 16f; gravity = Gravity.CENTER; setTextColor(muted())
            })
          }
          if (official) content.bodyText("✓ رسمي • OFFICIAL — الحساب الرسمي لـ Cipher")
          else if (verified) content.bodyText("✓ موثق • Verified")
          val form = LinearLayout(this@CipherProfileActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
          }
          content.addView(form)
          val nameInput = form.field("Profile name • الاسم الظاهر").apply { setText(display) }
          val aboutInput = form.field("About • نبذة").apply { setText(profile.optString("about")) }
          form.primaryButton("حفظ البروفايل • Save") {
            lifecycleScope.launch {
              runCatching {
                CipherBackend.updateMyProfile(
                  this@CipherProfileActivity,
                  nameInput.text.toString(), aboutInput.text.toString()
                )
                CipherBackend.syncProfile(this@CipherProfileActivity, force = true)
              }.onSuccess { toast("اتحفظ البروفايل ✅"); recreate() }
                .onFailure { toast("خطأ: ${it.message}") }
            }
          }
          form.rowButton("محادثاتي على Cipher • My Cipher chats") {
            startActivity(Intent(this@CipherProfileActivity, CipherChatsActivity::class.java))
          }
          form.rowButton("ملصقاتي • My stickers") {
            startActivity(
              Intent(this@CipherProfileActivity, CipherStickersActivity::class.java)
                .putExtra("manage_mode", true)
            )
          }
          if (official) form.rowButton("قسم الإدارة • Admin dashboard") {
            startActivity(Intent(this@CipherProfileActivity, CipherAdminReportsActivity::class.java))
          }
          form.rowButton("تسجيل الخروج • Log out") {
            lifecycleScope.launch {
              runCatching { CipherBackend.logout(this@CipherProfileActivity) }
              startActivity(
                Intent(this@CipherProfileActivity, CipherAuthActivity::class.java)
                  .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
              )
              finish()
            }
          }
        }
        .onFailure { state.text = "حصل خطأ في تحميل البروفايل: ${it.message}\nحاول تاني." }
    }
  }
}
