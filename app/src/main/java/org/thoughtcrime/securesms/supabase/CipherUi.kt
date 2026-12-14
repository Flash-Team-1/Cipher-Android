package org.thoughtcrime.securesms.supabase

import android.app.Activity
import android.content.Intent
import android.graphics.Color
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

/** Cipher email registration / login on the owner's Supabase. */
class CipherAuthActivity : Activity() {
  private val scope = CoroutineScope(Dispatchers.Main + Job())

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (CipherBackend.client(this).isSignedIn) {
      scope.launch {
        runCatching { CipherBackend.provision(this@CipherAuthActivity, null, null) }
        openHome()
      }
      return
    }
    val root = column()
    root.title("Cipher")
    root.label("مراسلة مشفرة على قاعدة بياناتك. سجل بالإيميل وكلمة السر.")
    val name = root.input("الاسم الظاهر")
    val username = root.input("اسم المستخدم (حروف وأرقام، للبحث عنك)")
    val email = root.input("الإيميل")
    val password = root.input("كلمة السر", password = true)
    val status = TextView(this).apply { setPadding(0, 16, 0, 0) }
    root.action("إنشاء حساب") {
      scope.launch {
        status.text = "جاري إنشاء الحساب…"
        runCatching {
          CipherBackend.client(this@CipherAuthActivity)
            .signUp(email.text.toString().trim(), password.text.toString())
        }.onSuccess {
          status.text = "اتعمل الحساب ✅ أكد إيميلك من الرسالة اللي وصلتك، وبعدين سجل دخولك."
        }.onFailure { status.text = "خطأ: ${it.message}" }
      }
    }
    root.action("تسجيل الدخول") {
      scope.launch {
        status.text = "جاري تسجيل الدخول…"
        runCatching {
          CipherBackend.client(this@CipherAuthActivity)
            .signIn(email.text.toString().trim(), password.text.toString())
          CipherBackend.provision(
            this@CipherAuthActivity,
            username.text.toString().trim().ifBlank { null },
            name.text.toString().trim().ifBlank { null }
          )
        }.onSuccess { openHome() }
          .onFailure { status.text = "خطأ: ${it.message}" }
      }
    }
    root.addView(status)
  }

  private fun openHome() {
    startActivity(Intent(this, CipherHomeActivity::class.java))
    finish()
  }
}

/** Conversation list + new direct/group chat on Supabase. */
class CipherHomeActivity : Activity() {
  private val scope = CoroutineScope(Dispatchers.Main + Job())
  private lateinit var listLayout: LinearLayout
  private lateinit var status: TextView

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = column()
    root.title("Cipher")
    status = TextView(this)
    root.addView(status)
    val peer = root.input("اسم مستخدم الطرف التاني")
    root.action("بدء محادثة") {
      scope.launch {
        runCatching {
          val profile = CipherBackend.findProfileByUsername(this@CipherHomeActivity, peer.text.toString())
            ?: throw IllegalStateException("مفيش مستخدم بالاسم ده")
          val cid = CipherBackend.directConversation(this@CipherHomeActivity, profile.getString("user_id"))
          val conv = CipherBackend.listConversations(this@CipherHomeActivity).first { it.id == cid }
          openChat(conv)
        }.onFailure { toast("خطأ: ${it.message}") }
      }
    }
    val groupTitle = root.input("اسم المجموعة")
    val groupMembers = root.input("أسماء مستخدمين المجموعة مفصولة بفاصلة")
    root.action("إنشاء مجموعة") {
      scope.launch {
        runCatching {
          val ids = groupMembers.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .map { name ->
              CipherBackend.findProfileByUsername(this@CipherHomeActivity, name)?.getString("user_id")
                ?: throw IllegalStateException("مفيش مستخدم: $name")
            }
          val cid = CipherBackend.createGroup(this@CipherHomeActivity,
            groupTitle.text.toString().trim().ifBlank { "مجموعة Cipher" }, ids)
          val conv = CipherBackend.listConversations(this@CipherHomeActivity).first { it.id == cid }
          openChat(conv)
        }.onFailure { toast("خطأ: ${it.message}") }
      }
    }
    root.label("المحادثات")
    listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.addView(listLayout)
    root.action("فتح واجهة Cipher الكاملة (ميزات Signal)") {
      startActivity(Intent(this, MainActivity::class.java).putExtra("cipher_signal_ui", true))
    }
    root.action("تسجيل الخروج") {
      scope.launch {
        runCatching { CipherBackend.client(this@CipherHomeActivity).signOut() }
        startActivity(Intent(this@CipherHomeActivity, CipherAuthActivity::class.java))
        finish()
      }
    }
  }

  override fun onResume() {
    super.onResume()
    refresh()
  }

  private fun refresh() {
    scope.launch {
      status.text = "جاري التحميل…"
      runCatching {
        val profile = CipherBackend.myProfile(this@CipherHomeActivity)
        val username = profile?.optString("username").orEmpty()
        status.text = if (username.isNotBlank()) "حسابك: @$username" else "حسابك على Cipher"
        val conversations = CipherBackend.listConversations(this@CipherHomeActivity)
        listLayout.removeAllViews()
        if (conversations.isEmpty()) {
          listLayout.label("لسه مفيش محادثات. ابدأ محادثة باسم مستخدم الطرف التاني.")
        }
        for (conv in conversations) {
          listLayout.action((if (conv.kind == "group") "👥 " else "💬 ") + conv.title) { openChat(conv) }
        }
      }.onFailure { status.text = "خطأ: ${it.message}" }
    }
  }

  private fun openChat(conv: CipherBackend.Conversation) {
    startActivity(Intent(this, CipherChatActivity::class.java)
      .putExtra("conversation_id", conv.id)
      .putExtra("kind", conv.kind)
      .putExtra("title", conv.title)
      .putStringArrayListExtra("members", ArrayList(conv.memberIds)))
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
      intent.getStringArrayListExtra("members") ?: emptyList()
    )
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 48, 32, 32) }
    root.title(conversation.title)
    scroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    messagesLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    scroll.addView(messagesLayout)
    root.addView(scroll)
    val input = root.input("اكتب رسالة مشفرة…")
    root.action("إرسال") {
      val text = input.text.toString().trim()
      if (text.isEmpty()) return@action
      input.setText("")
      scope.launch {
        runCatching { CipherBackend.sendMessage(this@CipherChatActivity, conversation, text) }
          .onSuccess { lastCount = -1; refresh() }
          .onFailure { toast("خطأ في الإرسال: ${it.message}") }
      }
    }
    root.action("إرفاق ملف مشفر") {
      val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
      }
      @Suppress("DEPRECATION") startActivityForResult(intent, 42)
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
