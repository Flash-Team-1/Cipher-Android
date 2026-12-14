package org.thoughtcrime.securesms.supabase

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.ImageView
import android.graphics.BitmapFactory
import java.net.URL
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.thoughtcrime.securesms.MainActivity
import java.io.File

private fun Activity.column(): LinearLayout {
  val layout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(48, 64, 48, 48)
  }
  setContentView(ScrollView(this).apply { addView(layout) })
  return layout
}

private fun LinearLayout.title(text: String) {
  addView(TextView(context).apply {
    this.text = text; textSize = 28f; setTextColor(Color.rgb(20, 90, 70))
    setPadding(0, 0, 0, 24)
  })
}

private fun LinearLayout.label(text: String) {
  addView(TextView(context).apply { this.text = text; textSize = 15f; setPadding(0, 12, 0, 12) })
}

private fun LinearLayout.input(hint: String, password: Boolean = false): EditText {
  val edit = EditText(context).apply {
    this.hint = hint
    if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
  }
  addView(edit)
  return edit
}

private fun LinearLayout.action(text: String, onClick: () -> Unit): Button {
  val button = Button(context).apply {
    this.text = text
    setOnClickListener { onClick() }
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      .apply { topMargin = 20 }
  }
  addView(button)
  return button
}

private fun Activity.toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

/** Cipher email registration / login — Signal-style onboarding, Cipher branding,
 *  backed by the owner's Supabase (email + password instead of phone/SMS). */
class CipherAuthActivity : Activity() {
  private val scope = CoroutineScope(Dispatchers.Main + Job())
  private val signalBlue = Color.rgb(44, 107, 237)
  private val ink = Color.rgb(27, 27, 27)
  private val muted = Color.rgb(110, 110, 110)
  private val fieldBg = Color.rgb(242, 242, 242)
  private val danger = Color.rgb(178, 44, 44)
  private var registerMode = false
  private var busy = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (CipherBackend.client(this).isSignedIn) {
      scope.launch {
        runCatching { CipherBackend.provision(this@CipherAuthActivity, null, null) }
        openHome()
      }
      return
    }

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(64, 96, 64, 64)
      gravity = Gravity.CENTER_HORIZONTAL
    }
    setContentView(ScrollView(this).apply { addView(root) })

    // Signal-style speech-bubble mark, Cipher "C".
    root.addView(TextView(this).apply {
      text = "C"; textSize = 54f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
      setTypeface(typeface, android.graphics.Typeface.BOLD)
      background = GradientDrawable().apply {
        cornerRadius = 72f; setColor(signalBlue)
      }
      layoutParams = LinearLayout.LayoutParams(210, 210).apply { bottomMargin = 40 }
    })
    root.addView(TextView(this).apply {
      text = "مرحبًا بك في Cipher"; textSize = 28f; gravity = Gravity.CENTER; setTextColor(ink)
      setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    root.addView(TextView(this).apply {
      text = "Welcome to Cipher • مراسلة مشفرة على قاعدة بياناتك\nسجل بالإيميل وكلمة السر — من غير رقم موبايل ولا رسائل SMS."
      textSize = 15f; gravity = Gravity.CENTER; setTextColor(muted); setPadding(0, 16, 0, 36)
    })

    val error = TextView(this).apply {
      textSize = 14f; setTextColor(danger); gravity = Gravity.CENTER; setPadding(24, 16, 24, 16)
      background = GradientDrawable().apply { cornerRadius = 24f; setColor(Color.rgb(253, 238, 238)) }
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 24 }
    }
    root.addView(error)
    fun showError(msg: String?) {
      error.text = msg.orEmpty()
      error.visibility = if (msg.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun field(hint: String, password: Boolean = false, email: Boolean = false): EditText =
      EditText(this).apply {
        this.hint = hint; textSize = 16f; setTextColor(ink); setHintTextColor(muted)
        setPadding(36, 34, 36, 34)
        background = GradientDrawable().apply { cornerRadius = 28f; setColor(fieldBg) }
        inputType = when {
          password -> android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
          email -> android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
          else -> android.text.InputType.TYPE_CLASS_TEXT
        }
        layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 20 }
      }.also { root.addView(it) }

    val name = field("الاسم الظاهر • Profile name")
    val username = field("اسم المستخدم • Username (حروف وأرقام)")
    val email = field("الإيميل • Email", email = true)
    val password = field("كلمة السر • Password", password = true)

    val primary = Button(this).apply {
      textSize = 17f; setTextColor(Color.WHITE); isAllCaps = false
      setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, 36, 0, 36)
      background = GradientDrawable().apply { cornerRadius = 999f; setColor(signalBlue) }
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 12 }
    }
    root.addView(primary)
    val toggle = TextView(this).apply {
      textSize = 15f; gravity = Gravity.CENTER; setTextColor(signalBlue); setPadding(0, 32, 0, 0)
    }
    root.addView(toggle)
    root.addView(TextView(this).apply {
      text = "التشفير بيتم على جهازك، والسيرفر بيخزن الرسائل المشفرة بس."
      textSize = 13f; gravity = Gravity.CENTER; setTextColor(muted); setPadding(0, 28, 0, 0)
    })

    fun render() {
      name.visibility = if (registerMode) View.VISIBLE else View.GONE
      username.visibility = if (registerMode) View.VISIBLE else View.GONE
      primary.text = if (busy) "جاري التحميل… Loading"
        else if (registerMode) "إنشاء حساب • Create account" else "تسجيل الدخول • Log in"
      primary.isEnabled = !busy
      primary.alpha = if (busy) 0.55f else 1f
      toggle.text = if (registerMode) "عندك حساب؟ سجل دخولك • Already have an account? Log in"
        else "جديد على Cipher؟ إنشاء حساب • New to Cipher? Create account"
    }
    toggle.setOnClickListener { if (!busy) { registerMode = !registerMode; showError(null); render() } }
    render()

    primary.setOnClickListener {
      if (busy) return@setOnClickListener
      val mail = email.text.toString().trim()
      val pass = password.text.toString()
      when {
        !android.util.Patterns.EMAIL_ADDRESS.matcher(mail).matches() ->
          { showError("اكتب إيميل صحيح • Enter a valid email"); return@setOnClickListener }
        pass.length < 6 ->
          { showError("كلمة السر لازم تكون ٦ حروف على الأقل • Password must be at least 6 characters"); return@setOnClickListener }
        registerMode && username.text.toString().trim().length < 3 ->
          { showError("اسم المستخدم لازم يكون ٣ حروف على الأقل • Username must be at least 3 characters"); return@setOnClickListener }
      }
      busy = true; showError(null); render()
      scope.launch {
        runCatching {
          if (registerMode) {
            CipherBackend.client(this@CipherAuthActivity).signUp(mail, pass)
            // Remember chosen profile so first login applies it after email confirmation.
            getSharedPreferences("cipher_pending_profile", MODE_PRIVATE).edit()
              .putString("username", username.text.toString().trim().lowercase())
              .putString("display_name", name.text.toString().trim()).apply()
            "registered"
          } else {
            CipherBackend.client(this@CipherAuthActivity).signIn(mail, pass)
            val prefs = getSharedPreferences("cipher_pending_profile", MODE_PRIVATE)
            CipherBackend.provision(
              this@CipherAuthActivity,
              username.text.toString().trim().ifBlank { prefs.getString("username", null) },
              name.text.toString().trim().ifBlank { prefs.getString("display_name", null) }
            )
            "signed-in"
          }
        }.onSuccess { result ->
          busy = false
          if (result == "registered") {
            registerMode = false; render()
            showError("اتعمل الحساب ✅ أكد إيميلك من الرسالة اللي وصلتك، وبعدين سجل دخولك من هنا.")
          } else openHome()
        }.onFailure {
          busy = false; render()
          showError("خطأ: ${it.message}")
        }
      }
    }
  }

  private fun openHome() {
    startActivity(Intent(this, CipherHomeActivity::class.java))
    finish()
  }
}

/** Cipher home: Signal-style conversation list. All Cipher tools live inside
 *  the app (profile / stickers / admin); admin + announce only for official. */
class CipherHomeActivity : Activity() {
  private val scope = CoroutineScope(Dispatchers.Main + Job())
  private lateinit var listLayout: LinearLayout
  private lateinit var status: TextView
  private lateinit var avatarBtn: TextView
  private var conversations: List<CipherBackend.Conversation> = emptyList()
  private var isOfficial = false
  private var query = ""
  private val blue = Color.rgb(44, 107, 237)
  private val ink = Color.rgb(27, 27, 27)
  private val muted = Color.rgb(110, 110, 110)
  private val teal = Color.rgb(16, 122, 96)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    setContentView(root)

    // Top bar: avatar (profile) • Cipher • overflow menu
    val bar = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
      setPadding(36, 48, 36, 20)
    }
    avatarBtn = TextView(this).apply {
      text = "C"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
      setTypeface(typeface, android.graphics.Typeface.BOLD)
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(teal) }
      layoutParams = LinearLayout.LayoutParams(104, 104)
      setOnClickListener { startActivity(Intent(this@CipherHomeActivity, CipherProfileActivity::class.java)) }
    }
    bar.addView(avatarBtn)
    bar.addView(TextView(this).apply {
      text = "Cipher"; textSize = 26f; setTextColor(ink)
      setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(28, 0, 0, 0)
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    bar.addView(TextView(this).apply {
      text = "⋮"; textSize = 30f; gravity = Gravity.CENTER; setTextColor(ink)
      layoutParams = LinearLayout.LayoutParams(96, 104)
      setOnClickListener { showMenu() }
    })
    root.addView(bar)

    status = TextView(this).apply { textSize = 14f; setTextColor(muted); setPadding(40, 0, 40, 8) }
    root.addView(status)

    val search = EditText(this).apply {
      hint = "بحث • Search"; textSize = 16f; setPadding(36, 30, 36, 30)
      background = GradientDrawable().apply { cornerRadius = 999f; setColor(Color.rgb(242, 242, 242)) }
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { marginStart = 32; marginEnd = 32; bottomMargin = 16 }
      addTextChangedListener(object : TextWatcher {
        override fun afterTextChanged(e: Editable?) { query = e?.toString()?.trim()?.lowercase().orEmpty(); render() }
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      })
    }
    root.addView(search)

    val scroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16, 8, 16, 160) }
    scroll.addView(listLayout)
    root.addView(scroll)

    // Floating new-chat button (Signal-style pencil FAB)
    val fabRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, 0, 40, 48)
    }
    fabRow.addView(TextView(this).apply {
      text = "✎"; textSize = 30f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(blue) }
      elevation = 12f
      layoutParams = LinearLayout.LayoutParams(144, 144)
      setOnClickListener { showNewChat() }
    })
    root.addView(fabRow)
  }

  private fun showMenu() {
    val items = mutableListOf("بروفايلي • My profile", "ملصقاتي • My stickers")
    if (isOfficial) { items += "قسم الإدارة • Admin"; items += "نشر إعلان رسمي • Announce" }
    items += "تسجيل الخروج • Log out"
    android.app.AlertDialog.Builder(this).setItems(items.toTypedArray()) { _, which ->
      when (items[which]) {
        "بروفايلي • My profile" -> startActivity(Intent(this, CipherProfileActivity::class.java))
        "ملصقاتي • My stickers" -> startActivity(Intent(this, CipherStickersActivity::class.java))
        "قسم الإدارة • Admin" -> startActivity(Intent(this, CipherAdminReportsActivity::class.java))
        "نشر إعلان رسمي • Announce" -> showAnnounce()
        else -> scope.launch {
          runCatching { CipherBackend.client(this@CipherHomeActivity).signOut() }
          startActivity(Intent(this@CipherHomeActivity, CipherAuthActivity::class.java)); finish()
        }
      }
    }.show()
  }

  private fun dialogInput(hint: String) = EditText(this).apply { this.hint = hint; setPadding(48, 36, 48, 36) }

  private fun showAnnounce() {
    val input = dialogInput("نص الإعلان الرسمي")
    android.app.AlertDialog.Builder(this).setTitle("إعلان رسمي 📣").setView(input)
      .setPositiveButton("نشر") { _, _ ->
        scope.launch {
          runCatching { CipherBackend.announce(this@CipherHomeActivity, input.text.toString().trim()) }
            .onSuccess { toast("اتنشر الإعلان لـ $it محادثة ✅") }
            .onFailure { toast("خطأ: ${it.message}") }
        }
      }.setNegativeButton("إلغاء", null).show()
  }

  private fun showNewChat() {
    android.app.AlertDialog.Builder(this).setTitle("محادثة جديدة")
      .setItems(arrayOf("محادثة جديدة • New chat", "مجموعة جديدة • New group")) { _, which ->
        if (which == 0) showDirect() else showGroup()
      }.show()
  }

  private fun showDirect() {
    val input = dialogInput("اسم المستخدم • Username")
    android.app.AlertDialog.Builder(this).setTitle("محادثة جديدة").setView(input)
      .setPositiveButton("بدء") { _, _ ->
        scope.launch {
          runCatching {
            val profile = CipherBackend.findProfileByUsername(this@CipherHomeActivity, input.text.toString())
              ?: throw IllegalStateException("مفيش مستخدم بالاسم ده")
            val cid = CipherBackend.directConversation(this@CipherHomeActivity, profile.getString("user_id"))
            CipherBackend.listConversations(this@CipherHomeActivity).first { it.id == cid }
          }.onSuccess { openChat(it) }.onFailure { toast("خطأ: ${it.message}") }
        }
      }.setNegativeButton("إلغاء", null).show()
  }

  private fun showGroup() {
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val title = dialogInput("اسم المجموعة • Group name").also { box.addView(it) }
    val members = dialogInput("أسماء المستخدمين مفصولة بفاصلة").also { box.addView(it) }
    android.app.AlertDialog.Builder(this).setTitle("مجموعة جديدة • New group").setView(box)
      .setPositiveButton("إنشاء") { _, _ ->
        scope.launch {
          runCatching {
            val ids = members.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
              .map { name ->
                CipherBackend.findProfileByUsername(this@CipherHomeActivity, name)?.getString("user_id")
                  ?: throw IllegalStateException("مفيش مستخدم: $name")
              }
            val cid = CipherBackend.createGroup(this@CipherHomeActivity,
              title.text.toString().trim().ifBlank { "مجموعة Cipher" }, ids)
            CipherBackend.listConversations(this@CipherHomeActivity).first { it.id == cid }
          }.onSuccess { openChat(it) }.onFailure { toast("خطأ: ${it.message}") }
        }
      }.setNegativeButton("إلغاء", null).show()
  }

  override fun onResume() { super.onResume(); refresh() }

  private fun refresh() {
    scope.launch {
      runCatching {
        val profile = CipherBackend.myProfile(this@CipherHomeActivity)
        isOfficial = profile?.optBoolean("is_official") == true
        val display = profile?.optString("display_name").orEmpty()
          .ifBlank { profile?.optString("username").orEmpty() }
        if (display.isNotBlank()) avatarBtn.text = display.take(1).uppercase()
        val username = profile?.optString("username").orEmpty()
        val badges = buildString {
          if (isOfficial) append("  ✓ رسمي")
          if (profile?.optBoolean("is_verified") == true) append("  ✓ موثق")
        }
        status.text = if (username.isNotBlank()) "$display  @$username$badges" else ""
        conversations = CipherBackend.listConversations(this@CipherHomeActivity)
        render()
      }.onFailure { status.text = "خطأ: ${it.message}" }
    }
  }

  private fun render() {
    listLayout.removeAllViews()
    val shown = conversations.filter { query.isBlank() || it.title.lowercase().contains(query) }
    if (shown.isEmpty()) {
      listLayout.addView(TextView(this).apply {
        text = if (conversations.isEmpty())
          "💬\nلسه مفيش محادثات\nدوس على ✎ وابدأ محادثة أو مجموعة باسم المستخدم."
        else "مفيش نتائج مطابقة للبحث."
        textSize = 16f; gravity = Gravity.CENTER; setTextColor(muted); setPadding(48, 120, 48, 48)
      })
      return
    }
    for (conv in shown) {
      val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(24, 22, 24, 22)
        setOnClickListener { openChat(conv) }
      }
      row.addView(TextView(this).apply {
        text = if (conv.kind == "group") "👥" else conv.title.take(1).uppercase()
        textSize = 22f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        background = GradientDrawable().apply {
          shape = GradientDrawable.OVAL; setColor(if (conv.readOnly) teal else blue)
        }
        layoutParams = LinearLayout.LayoutParams(116, 116)
      })
      val texts = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(28, 0, 0, 0)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
      }
      texts.addView(TextView(this).apply {
        text = conv.title; textSize = 18f; setTextColor(ink)
        setTypeface(typeface, android.graphics.Typeface.BOLD); maxLines = 1
      })
      texts.addView(TextView(this).apply {
        text = when {
          conv.readOnly -> "المحادثة الرسمية • للقراءة بس"
          conv.kind == "group" -> "مجموعة • ${conv.memberIds.size} أعضاء"
          else -> "محادثة مشفرة • Encrypted"
        }
        textSize = 14f; setTextColor(muted); maxLines = 1
      })
      row.addView(texts)
      listLayout.addView(row)
    }
  }

  private fun openChat(conv: CipherBackend.Conversation) {
    startActivity(Intent(this, CipherChatActivity::class.java)
      .putExtra("conversation_id", conv.id)
      .putExtra("kind", conv.kind)
      .putExtra("title", conv.title)
      .putStringArrayListExtra("members", ArrayList(conv.memberIds))
      .putExtra("read_only", conv.readOnly))
  }
}

/** 1:1 and group chat: Signal-protocol encrypted payloads via Supabase. */
class CipherChatActivity : Activity() {
  private val scope = CoroutineScope(Dispatchers.Main + Job())
  private lateinit var conversation: CipherBackend.Conversation
  private lateinit var messagesLayout: LinearLayout
  private lateinit var scroll: ScrollView
  private var lastCount = -1

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    conversation = CipherBackend.Conversation(
      intent.getStringExtra("conversation_id") ?: "",
      intent.getStringExtra("kind") ?: "direct",
      intent.getStringExtra("title") ?: "Cipher",
      intent.getStringArrayListExtra("members") ?: emptyList(),
      intent.getBooleanExtra("read_only", false)
    )
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 48, 32, 32) }
    root.title(conversation.title)
    scroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    messagesLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    scroll.addView(messagesLayout)
    root.addView(scroll)
    if (conversation.readOnly) {
      root.label("دي المحادثة الرسمية لـ Cipher ✓ للقراءة بس، مش هتقدر ترد عليها.")
    }
    val input = root.input("اكتب رسالة مشفرة…")
    input.isEnabled = !conversation.readOnly
    if (!conversation.readOnly) root.action("إرسال") {
      val text = input.text.toString().trim()
      if (text.isEmpty()) return@action
      input.setText("")
      scope.launch {
        runCatching { CipherBackend.sendMessage(this@CipherChatActivity, conversation, text) }
          .onSuccess { lastCount = -1; refresh() }
          .onFailure { toast("خطأ في الإرسال: ${it.message}") }
      }
    }
    if (!conversation.readOnly) root.action("إرفاق ملف مشفر") {
      val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
      }
      @Suppress("DEPRECATION") startActivityForResult(intent, 42)
    }
    root.action("إبلاغ عن المحادثة") {
      scope.launch {
        runCatching {
          val type = if (conversation.kind == "group") "group" else "user"
          val target = if (conversation.kind == "group") conversation.id
            else conversation.memberIds.firstOrNull { it != CipherBackend.client(this@CipherChatActivity).session?.userId }
              ?: conversation.id
          CipherBackend.report(this@CipherChatActivity, type, target, "reported from chat")
        }.onSuccess { toast("وصل البلاغ لإدارة Cipher ✅") }
          .onFailure { toast("خطأ: ${it.message}") }
      }
    }
    if (!conversation.readOnly) root.action("ملصقات") {
      @Suppress("DEPRECATION") startActivityForResult(Intent(this, CipherStickersActivity::class.java), 43)
    }
    setContentView(root)
    scope.launch {
      while (isActive) {
        refresh()
        delay(3000)
      }
    }
  }

  @Deprecated("Deprecated in Java")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == 43 && resultCode == RESULT_OK) {
      val payload = data?.getStringExtra("sticker_payload") ?: return
      scope.launch {
        runCatching { CipherBackend.sendMessage(this@CipherChatActivity, conversation, payload, kind = "sticker") }
          .onSuccess { lastCount = -1; refresh() }
          .onFailure { toast("خطأ: ${it.message}") }
      }
      return
    }
    if (requestCode != 42 || resultCode != RESULT_OK) return
    val uri = data?.data ?: return
    scope.launch {
      runCatching {
        val name = queryName(uri)
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val bytes = withContext(Dispatchers.IO) {
          contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("مش قادر أقرأ الملف")
        }
        if (bytes.size > 50 * 1024 * 1024) throw IllegalStateException("الملف أكبر من ٥٠ ميجا")
        val payload = CipherBackend.uploadAttachment(this@CipherChatActivity, conversation.id, name, mime, bytes)
        CipherBackend.sendMessage(this@CipherChatActivity, conversation, payload, kind = "attachment")
      }.onSuccess { lastCount = -1; refresh() }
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
    scope.launch {
      runCatching { CipherBackend.fetchMessages(this@CipherChatActivity, conversation) }
        .onSuccess { messages ->
          if (messages.size == lastCount) return@onSuccess
          lastCount = messages.size
          messagesLayout.removeAllViews()
          for (message in messages) {
            val attachment = runCatching { JSONObject(message.text) }.getOrNull()
              ?.takeIf { it.optBoolean("cipher_attachment") }
            val sticker = runCatching { JSONObject(message.text) }.getOrNull()
              ?.takeIf { it.optBoolean("cipher_sticker") }
            if (sticker != null) {
              val image = ImageView(this@CipherChatActivity).apply {
                layoutParams = LinearLayout.LayoutParams(320, 320).apply {
                  topMargin = 12
                  gravity = if (message.mine) Gravity.END else Gravity.START
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
              }
              messagesLayout.addView(image)
              scope.launch {
                runCatching {
                  withContext(Dispatchers.IO) {
                    URL(sticker.getString("url")).openStream().use { BitmapFactory.decodeStream(it) }
                  }
                }.onSuccess { image.setImageBitmap(it) }
              }
              continue
            }
            val bubble = TextView(this@CipherChatActivity).apply {
              text = when {
                attachment != null -> "📎 ${attachment.optString("name")} (اضغط للتنزيل)"
                message.mine -> message.text
                else -> message.text
              }
              textSize = 16f
              setPadding(24, 16, 24, 16)
              setBackgroundColor(if (message.mine) Color.rgb(210, 240, 225) else Color.rgb(238, 238, 238))
              layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
              ).apply {
                topMargin = 12
                gravity = if (message.mine) Gravity.END else Gravity.START
              }
              if (attachment != null) setOnClickListener { download(attachment) }
            }
            messagesLayout.addView(bubble)
          }
          scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
  }

  private fun download(payload: JSONObject) {
    scope.launch {
      runCatching {
        val bytes = CipherBackend.downloadAttachment(this@CipherChatActivity, conversation.id, payload)
        val file = File(cacheDir, payload.optString("name", "cipher-file"))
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


    /** Sticker packs on Cipher Supabase: browse/install published packs,
     *  create your own pack (pick images, name, publish), report packs. */
    class CipherStickersActivity : Activity() {
      private val scope = CoroutineScope(Dispatchers.Main + Job())
      private lateinit var packsLayout: LinearLayout
      private var selectedPack: JSONObject? = null

      override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column()
        root.title("ملصقات Cipher")
        root.label("اعمل حزمة ملصقاتك زي واتساب: سمّيها، اختار صور، وانشرها. أو ثبّت حزم غيرك.")
        val slug = root.input("معرف الحزمة بالإنجليزي (مثال: my-pack)")
        val title = root.input("اسم الحزمة")
        root.action("إنشاء/تحديث حزمتي ونشرها") {
          scope.launch {
            runCatching {
              selectedPack = CipherBackend.upsertStickerPack(
                this@CipherStickersActivity, slug.text.toString(), title.text.toString(), published = true)
            }.onSuccess { toast("الحزمة جاهزة ✅ دلوقتي اختار صور الملصقات"); refresh() }
              .onFailure { toast("خطأ: ${it.message}") }
          }
        }
        root.action("إضافة صور ملصقات للحزمة المختارة") {
          if (selectedPack == null) { toast("اختار أو اعمل حزمة الأول"); return@action }
          val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
          }
          @Suppress("DEPRECATION") startActivityForResult(intent, 44)
        }
        root.label("الحزم المنشورة")
        packsLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(packsLayout)
        refresh()
      }

      private fun refresh() {
        scope.launch {
          runCatching { CipherBackend.listStickerPacks(this@CipherStickersActivity) }
            .onSuccess { packs ->
              packsLayout.removeAllViews()
              if (packs.length() == 0) packsLayout.label("لسه مفيش حزم منشورة.")
              for (i in 0 until packs.length()) {
                val pack = packs.getJSONObject(i)
                packsLayout.label("📦 ${pack.optString("title")} (${pack.optString("slug")})")
                packsLayout.action("اختيار الحزمة وعرض ملصقاتها") {
                  selectedPack = pack
                  showStickers(pack)
                }
                packsLayout.action("تثبيت الحزمة") {
                  scope.launch {
                    runCatching { CipherBackend.installStickerPack(this@CipherStickersActivity, pack.getString("id")) }
                      .onSuccess { toast("اتثبتت ✅") }.onFailure { toast("خطأ: ${it.message}") }
                  }
                }
                packsLayout.action("إبلاغ عن الحزمة") {
                  scope.launch {
                    runCatching { CipherBackend.reportStickerPack(this@CipherStickersActivity, pack.getString("id"), "reported from app") }
                      .onSuccess { toast("وصل البلاغ، شكرًا") }.onFailure { toast("خطأ: ${it.message}") }
                  }
                }
              }
            }.onFailure { toast("خطأ: ${it.message}") }
        }
      }

      private fun showStickers(pack: JSONObject) {
        scope.launch {
          runCatching { CipherBackend.listStickers(this@CipherStickersActivity, pack.getString("id")) }
            .onSuccess { stickers ->
              packsLayout.label("ملصقات ${pack.optString("title")}: ${stickers.length()} — اضغط ملصق لإرساله في المحادثة")
              for (i in 0 until stickers.length()) {
                val sticker = stickers.getJSONObject(i)
                val url = CipherBackend.stickerPublicUrl(sticker.getString("object_path"))
                val image = ImageView(this@CipherStickersActivity).apply {
                  layoutParams = LinearLayout.LayoutParams(240, 240).apply { topMargin = 12 }
                  scaleType = ImageView.ScaleType.FIT_CENTER
                  setOnClickListener {
                    val payload = JSONObject().put("cipher_sticker", true).put("url", url)
                      .put("pack", pack.optString("slug")).toString()
                    setResult(RESULT_OK, Intent().putExtra("sticker_payload", payload))
                    finish()
                  }
                }
                packsLayout.addView(image)
                scope.launch {
                  runCatching {
                    withContext(Dispatchers.IO) { URL(url).openStream().use { BitmapFactory.decodeStream(it) } }
                  }.onSuccess { image.setImageBitmap(it) }
                }
              }
            }.onFailure { toast("خطأ: ${it.message}") }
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
        scope.launch {
          runCatching {
            for (uri in uris) {
              val name = "sticker-${System.currentTimeMillis()}.png"
              val mime = contentResolver.getType(uri) ?: "image/png"
              val bytes = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
                  ?: throw IllegalStateException("مش قادر أقرأ الصورة")
              }
              CipherBackend.uploadSticker(this@CipherStickersActivity,
                pack.getString("id"), pack.getString("slug"), name, mime, bytes)
            }
          }.onSuccess { toast("اترفعت الملصقات ✅"); showStickers(pack) }
            .onFailure { toast("خطأ في الرفع: ${it.message}") }
        }
      }
    }


    /** Cipher admin: official-only dashboard (reports, verify, announce). */
    class CipherAdminReportsActivity : Activity() {
      private val scope = CoroutineScope(Dispatchers.Main + Job())
      private lateinit var statsLayout: LinearLayout
      private lateinit var listLayout: LinearLayout
      private lateinit var stateLabel: TextView
      private var reports: org.json.JSONArray? = null
      private var filter: String = "all"
      private var query: String = ""

      private val ink = Color.rgb(18, 38, 34)
      private val teal = Color.rgb(16, 122, 96)
      private val muted = Color.rgb(96, 116, 110)
      private val cardBg = Color.rgb(246, 250, 248)
      private val danger = Color.rgb(178, 44, 44)

      private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(36, 28, 36, 28)
        background = GradientDrawable().apply {
          cornerRadius = 36f; setColor(cardBg); setStroke(2, Color.rgb(214, 230, 224))
        }
        elevation = 4f
        layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 24 }
      }

      private fun LinearLayout.heading(text: String) {
        addView(TextView(context).apply {
          this.text = text; textSize = 19f; setTextColor(ink)
          setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, 4, 0, 8)
        })
      }

      private fun LinearLayout.body(text: String, color: Int = muted, size: Float = 14f) {
        addView(TextView(context).apply {
          this.text = text; textSize = size; setTextColor(color); setPadding(0, 4, 0, 4)
        })
      }

      private fun LinearLayout.pill(text: String, bg: Int, fg: Int = Color.WHITE) {
        addView(TextView(context).apply {
          this.text = text; textSize = 13f; setTextColor(fg); gravity = Gravity.CENTER
          setPadding(28, 12, 28, 12)
          background = GradientDrawable().apply { cornerRadius = 999f; setColor(bg) }
          layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
          ).apply { topMargin = 10; bottomMargin = 6 }
        })
      }

      override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column()
        root.title("إدارة Cipher")
        root.label("Admin dashboard • للحساب الرسمي بس")
        val badgeCard = card().also { root.addView(it) }
        badgeCard.heading("الحساب الرسمي ✓ رسمي")
        badgeCard.body("علامة «رسمي» خاصة بـ Cipher نفسه، ومختلفة عن علامة «موثق» اللي بتديها للحسابات من هنا.")
        badgeCard.pill("OFFICIAL • رسمي ✓", teal)

        statsLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(statsLayout)

        val verifyCard = card().also { root.addView(it) }
        verifyCard.heading("توثيق الحسابات ✓")
        verifyCard.body("ابحث باسم المستخدم ووثّق الحساب أو ألغي توثيقه. Verify / unverify accounts.")
        val verifyName = verifyCard.input("اسم المستخدم • username")
        verifyCard.action("توثيق الحساب ✓ موثق") {
          act {
            val profile = CipherBackend.findProfileByUsername(this@CipherAdminReportsActivity, verifyName.text.toString())
              ?: throw IllegalStateException("مفيش مستخدم بالاسم ده")
            CipherBackend.adminSetVerified(this@CipherAdminReportsActivity, profile.getString("user_id"), true)
          }
        }
        verifyCard.action("إلغاء التوثيق") {
          act {
            val profile = CipherBackend.findProfileByUsername(this@CipherAdminReportsActivity, verifyName.text.toString())
              ?: throw IllegalStateException("مفيش مستخدم بالاسم ده")
            CipherBackend.adminSetVerified(this@CipherAdminReportsActivity, profile.getString("user_id"), false)
          }
        }

        val announceCard = card().also { root.addView(it) }
        announceCard.heading("إعلان رسمي 📣")
        announceCard.body("ينشر رسالة رسمية لكل المستخدمين. Announcements reach every user.")
        val announceText = announceCard.input("نص الإعلان")
        announceCard.action("نشر الإعلان") {
          scope.launch {
            runCatching { CipherBackend.announce(this@CipherAdminReportsActivity, announceText.text.toString().trim()) }
              .onSuccess { toast("اتنشر الإعلان لـ $it محادثة ✅"); announceText.setText("") }
              .onFailure { toast("خطأ: ${it.message}") }
          }
        }

        val reportsCard = card().also { root.addView(it) }
        reportsCard.heading("بلاغات الإدارة 🚨")
        reportsCard.body("البلاغات بتوصلك هنا. مفيش إشعار إيميل/بوش لسه، افتح الصفحة دي للمتابعة.")
        val search = reportsCard.input("بحث في البلاغات • search")
        search.addTextChangedListener(object : TextWatcher {
          override fun afterTextChanged(e: Editable?) { query = e?.toString()?.trim()?.lowercase().orEmpty(); render() }
          override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
          override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        reportsCard.addView(filters)
        listOf("all" to "الكل", "open" to "مفتوح", "user" to "مستخدم", "sticker_pack" to "ملصقات", "group" to "مجموعات")
          .forEach { (key, label) ->
            filters.addView(Button(this).apply {
              text = label; textSize = 12f
              setOnClickListener { filter = key; render() }
            })
          }
        stateLabel = TextView(this).apply { setTextColor(muted); setPadding(0, 16, 0, 8) }
        reportsCard.addView(stateLabel)
        listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        reportsCard.addView(listLayout)
        reportsCard.action("تحديث البلاغات") { refresh() }
        refresh()
      }

      private fun refresh() {
        stateLabel.text = "جاري تحميل البلاغات… Loading"
        scope.launch {
          runCatching { CipherBackend.listReports(this@CipherAdminReportsActivity) }
            .onSuccess { reports = it; render() }
            .onFailure {
              stateLabel.text = "حصل خطأ في التحميل: ${it.message}\nاتأكد إنك داخل بالحساب الرسمي وحاول تاني."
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
        listOf("البلاغات\n${all.length()}" to teal, "مفتوح\n$open" to danger,
               "مستخدمين\n$users" to ink, "ملصقات\n$packs" to muted).forEach { (text, color) ->
          statsLayout.addView(TextView(this).apply {
            this.text = text; gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 14f
            setPadding(16, 20, 16, 20)
            background = GradientDrawable().apply { cornerRadius = 28f; setColor(color) }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
              .apply { marginEnd = 12; topMargin = 24 }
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
          val item = card().also { listLayout.addView(it) }
          item.pill(
            when (type) { "user" -> "مستخدم"; "sticker_pack" -> "حزمة ملصقات"; "group" -> "مجموعة"; else -> type } +
              " • " + when (status) { "open" -> "مفتوح"; "dismissed" -> "تم التجاهل"; "actioned" -> "تم التصرف"; else -> status },
            if (status == "open") danger else muted
          )
          item.body(report.optString("reason").ifBlank { "بدون سبب مكتوب" }, ink, 15f)
          item.body("الهدف: ${report.optString("target_id")}")
          item.body(report.optString("created_at"))
          if (status == "open") {
            item.action("تجاهل البلاغ") {
              act { CipherBackend.adminSetReportStatus(this@CipherAdminReportsActivity, report.getString("id"), "dismissed") }
            }
            if (type == "user") item.action("حظر المستخدم") {
              act {
                CipherBackend.adminSetBanned(this@CipherAdminReportsActivity, report.getString("target_id"), true)
                CipherBackend.adminSetReportStatus(this@CipherAdminReportsActivity, report.getString("id"), "actioned")
              }
            }
            if (type == "sticker_pack") item.action("حذف حزمة الملصقات") {
              act {
                CipherBackend.adminRemoveStickerPack(this@CipherAdminReportsActivity, report.getString("target_id"))
                CipherBackend.adminSetReportStatus(this@CipherAdminReportsActivity, report.getString("id"), "actioned")
              }
            }
          }
        }
        stateLabel.text = when {
          all.length() == 0 -> "مفيش بلاغات 🎉 أو الحساب ده مش الحساب الرسمي."
          shown == 0 -> "مفيش نتائج مطابقة للبحث أو الفلتر."
          else -> "عرض $shown من ${all.length()} بلاغ"
        }
      }

      private fun act(block: suspend () -> Unit) {
        scope.launch {
          runCatching { block() }.onSuccess { toast("تم ✅"); refresh() }
            .onFailure { toast("خطأ: ${it.message}") }
        }
      }
    }

/** Cipher profile (Supabase-backed), replacing the empty Signal-local profile. */
class CipherProfileActivity : Activity() {
  private val scope = CoroutineScope(Dispatchers.Main + Job())
  private val ink = Color.rgb(18, 38, 34)
  private val teal = Color.rgb(16, 122, 96)
  private val blue = Color.rgb(30, 100, 200)
  private val muted = Color.rgb(96, 116, 110)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = column()
    root.title("Profile • البروفايل")
    val state = TextView(this).apply { textSize = 16f; setTextColor(muted) }
    state.text = "جاري تحميل بروفايلك من Cipher…"
    root.addView(state)
    val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.addView(content)
    scope.launch {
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
          // Avatar: initial in a teal circle (official = teal, verified = blue ring effect via label).
          content.addView(TextView(this@CipherProfileActivity).apply {
            text = display.take(1).uppercase(); textSize = 44f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (official) teal else muted) }
            layoutParams = LinearLayout.LayoutParams(220, 220).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = 24 }
          })
          content.addView(TextView(this@CipherProfileActivity).apply {
            text = display; textSize = 26f; gravity = Gravity.CENTER; setTextColor(ink)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
          })
          if (username.isNotBlank()) content.addView(TextView(this@CipherProfileActivity).apply {
            text = "@$username"; textSize = 17f; gravity = Gravity.CENTER; setTextColor(muted); setPadding(0, 6, 0, 12)
          })
          val pills = LinearLayout(this@CipherProfileActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
          }
          fun pill(text: String, bg: Int) {
            pills.addView(TextView(this@CipherProfileActivity).apply {
              this.text = text; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
              setPadding(32, 14, 32, 14)
              background = GradientDrawable().apply { cornerRadius = 999f; setColor(bg) }
              layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
              ).apply { marginEnd = 16 }
            })
          }
          if (official) pill("✓ رسمي • OFFICIAL", teal)
          if (verified) pill("✓ موثق • Verified", blue)
          if (official || verified) content.addView(pills)
          if (official) content.label("ده الحساب الرسمي لـ Cipher. علامة «رسمي» خاصة بيه ومختلفة عن علامة «موثق» للمستخدمين.")
          val nameInput = content.input("Profile name • الاسم الظاهر").apply { setText(display) }
          val aboutInput = content.input("About • نبذة").apply { setText(profile.optString("about")) }
          content.action("حفظ البروفايل • Save") {
            scope.launch {
              runCatching {
                CipherBackend.updateMyProfile(this@CipherProfileActivity,
                  nameInput.text.toString(), aboutInput.text.toString())
              }.onSuccess { toast("اتحفظ البروفايل ✅"); recreate() }
                .onFailure { toast("خطأ: ${it.message}") }
            }
          }
          if (official) content.action("قسم الإدارة • Admin dashboard") {
            startActivity(Intent(this@CipherProfileActivity, CipherAdminReportsActivity::class.java))
          }
          content.action("رجوع • Back") { finish() }
        }
        .onFailure { state.text = "حصل خطأ في تحميل البروفايل: ${it.message}\nحاول تاني." }
    }
  }
}
