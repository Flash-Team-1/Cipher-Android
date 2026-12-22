/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.channels.ChannelsActivity
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.groups.v2.GroupInviteLinkUrl
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.supabase.CipherBackend
import org.thoughtcrime.securesms.util.CommunicationActions
import java.security.MessageDigest

/**
 * Rich invite card rendered inside a message bubble (chat, group,
 * business chat and channel posts all share this one view) whenever the
 * message text contains a Cipher group/channel invite link. The raw
 * link is never shown: the bubble strips it and this card takes its
 * place, WhatsApp-style, in Cipher's own design language (original
 * Signal surfaces/colours/typography, rounded card, pill action).
 *
 * States: loading, ready (avatar, name, member/follower count,
 * description snippet, Join/Follow action), already joined/following,
 * request sent, beta-locked (channels, non-beta: no name/avatar/count
 * is ever fetched or shown), expired/unavailable, error with retry,
 * and message-request (no preview fetched until the request is
 * accepted).
 *
 * Tap behaviour reuses the existing flows only: group cards open the
 * original group join preview sheet, channel cards open the channel,
 * Follow calls the existing follow RPC (server re-checks beta), and a
 * beta-locked card opens Settings > App updates where beta is
 * requested. No new screen is created here.
 */
class CipherInviteCardsView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

  private var longClickListener: OnLongClickListener? = null

  init {
    orientation = VERTICAL
  }

  /**
   * Show cards for [matches] (at most [MAX_CARDS]; any extra invites
   * are summarised in one muted line, never as raw links).
   * [previewAllowed] is false for unaccepted message requests: the
   * card renders generically and no preview request is made.
   * [interactive] is false in multiselect: taps are inert so selection
   * keeps working.
   */
  @JvmOverloads
  fun bind(
    matches: List<CipherInviteLink.Match>,
    previewAllowed: Boolean = true,
    interactive: Boolean = true
  ) {
    removeAllViews()
    if (matches.isEmpty()) {
      visibility = GONE
      return
    }
    visibility = VISIBLE
    matches.take(MAX_CARDS).forEachIndexed { index, match ->
      val card = CipherInviteCardView(context)
      card.layoutParams = LayoutParams(
        LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
      ).apply { if (index > 0) topMargin = dp(8) }
      longClickListener?.let { card.setCardLongClickListener(it) }
      addView(card)
      card.bind(match, previewAllowed, interactive)
    }
    if (matches.size > MAX_CARDS) {
      val more = TextView(context).apply {
        text = resources.getQuantityString(
          R.plurals.CipherInvite__more_invites,
          matches.size - MAX_CARDS, matches.size - MAX_CARDS
        )
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(color(R.color.signal_text_secondary))
        layoutParams = LayoutParams(
          LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
      }
      addView(more)
    }
  }

  fun unbind() {
    for (i in 0 until childCount) {
      (getChildAt(i) as? CipherInviteCardView)?.unbind()
    }
    removeAllViews()
    visibility = GONE
  }

  /** Long-press must reach the bubble's own handler (context menu). */
  fun setCardLongClickListener(listener: OnLongClickListener?) {
    longClickListener = listener
    for (i in 0 until childCount) {
      (getChildAt(i) as? CipherInviteCardView)?.setCardLongClickListener(listener)
    }
  }

  override fun onDetachedFromWindow() {
    unbind()
    super.onDetachedFromWindow()
  }

  private fun dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

  private fun color(res: Int): Int = ContextCompat.getColor(context, res)

  companion object {
    const val MAX_CARDS = 3
  }
}

class CipherInviteCardView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var job: Job? = null
  private var bindToken = 0
  private var match: CipherInviteLink.Match? = null
  private var preview: CipherInvitePreview? = null
  private var interactive = true
  private var cardLongClickListener: OnLongClickListener? = null

  private val avatarFrame: FrameLayout
  private val avatarInitial: TextView
  private val avatarImage: ImageView
  private val kindLabel: TextView
  private val nameLabel: TextView
  private val metaLabel: TextView
  private val descriptionLabel: TextView
  private val progress: ProgressBar
  private val actionButton: TextView

  init {
    orientation = VERTICAL
    minimumWidth = dp(248)
    setPadding(dp(14), dp(14), dp(14), dp(12))
    background = GradientDrawable().apply {
      cornerRadius = dp(18).toFloat()
      setColor(color(org.signal.core.ui.R.color.signal_neutralSurface))
      setStroke(dp(1), color(org.signal.core.ui.R.color.signal_colorOutline))
    }
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
      override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, dp(18).toFloat())
      }
    }
    isClickable = true
    isFocusable = true
    setOnClickListener { onCardClicked() }
    setOnLongClickListener { view ->
      cardLongClickListener?.onLongClick(view) ?: false
    }

    val header = LinearLayout(context).apply {
      orientation = HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }

    avatarFrame = FrameLayout(context).apply {
      layoutParams = LayoutParams(dp(56), dp(56))
      background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        colors = intArrayOf(
          color(org.signal.core.ui.R.color.signal_colorPrimary),
          color(org.signal.core.ui.R.color.core_ultramarine)
        )
        gradientType = GradientDrawable.LINEAR_GRADIENT
        orientation = GradientDrawable.Orientation.TL_BR
      }
      clipToOutline = true
      outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
          outline.setOval(0, 0, view.width, view.height)
        }
      }
    }
    avatarInitial = TextView(context).apply {
      gravity = Gravity.CENTER
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
      setTypeface(typeface, Typeface.BOLD)
      setTextColor(color(org.signal.core.ui.R.color.signal_colorOnPrimary))
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
      )
    }
    avatarImage = ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      visibility = GONE
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
      )
    }
    avatarFrame.addView(avatarInitial)
    avatarFrame.addView(avatarImage)
    header.addView(avatarFrame)

    val titles = LinearLayout(context).apply {
      orientation = VERTICAL
      layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
        marginStart = dp(12)
      }
    }
    kindLabel = TextView(context).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      setTypeface(typeface, Typeface.BOLD)
      letterSpacing = 0.08f
      setTextColor(color(org.signal.core.ui.R.color.signal_colorPrimary))
      isAllCaps = true
      maxLines = 1
    }
    nameLabel = TextView(context).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
      setTypeface(typeface, Typeface.BOLD)
      setTextColor(color(R.color.signal_text_primary))
      maxLines = 2
      ellipsize = android.text.TextUtils.TruncateAt.END
    }
    metaLabel = TextView(context).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      setTextColor(color(R.color.signal_text_secondary))
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
    }
    titles.addView(kindLabel)
    titles.addView(nameLabel)
    titles.addView(metaLabel)
    header.addView(titles)
    addView(header)

    descriptionLabel = TextView(context).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      setTextColor(color(R.color.signal_text_secondary))
      maxLines = 2
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LayoutParams(
        LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(10) }
      visibility = GONE
    }
    addView(descriptionLabel)

    progress = ProgressBar(context).apply {
      isIndeterminate = true
      layoutParams = LayoutParams(dp(28), dp(28)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        topMargin = dp(12)
      }
      visibility = GONE
    }
    addView(progress)

    actionButton = TextView(context).apply {
      gravity = Gravity.CENTER
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      setTypeface(typeface, Typeface.BOLD)
      setPadding(dp(16), dp(11), dp(16), dp(11))
      layoutParams = LayoutParams(
        LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(12) }
      isClickable = true
      isFocusable = true
      setOnClickListener { onActionClicked() }
      setOnLongClickListener { view ->
        cardLongClickListener?.onLongClick(view) ?: false
      }
    }
    addView(actionButton)
  }

  fun setCardLongClickListener(listener: OnLongClickListener?) {
    cardLongClickListener = listener
  }

  fun bind(
    match: CipherInviteLink.Match,
    previewAllowed: Boolean,
    interactive: Boolean
  ) {
    this.match = match
    this.interactive = interactive
    this.preview = null
    val token = ++bindToken
    job?.cancel()

    kindLabel.setText(
      when (match.kind) {
        CipherInviteLink.Kind.GROUP -> R.string.CipherInvite__group_invite
        CipherInviteLink.Kind.CHANNEL -> R.string.CipherInvite__channel_invite
        CipherInviteLink.Kind.USER -> R.string.CipherInvite__user_invite
        CipherInviteLink.Kind.STICKER -> R.string.CipherInvite__sticker_invite
      }
    )
    avatarImage.visibility = GONE
    avatarImage.setImageDrawable(null)
    avatarInitial.text = when (match.kind) {
      CipherInviteLink.Kind.GROUP -> "G"
      CipherInviteLink.Kind.CHANNEL -> "C"
      CipherInviteLink.Kind.USER -> "@"
      CipherInviteLink.Kind.STICKER -> "S"
    }
    descriptionLabel.visibility = GONE

    if (!previewAllowed) {
      renderMessageRequest()
      return
    }

    CipherInvitePreviewCache.get(context, match)?.let { cached ->
      preview = cached
      render(cached)
      loadAvatar(cached, token)
      return
    }

    renderLoading()
    job = scope.launch {
      val result = runCatching {
        CipherInvitePreviewCache.load(context.applicationContext, match)
      }
      if (token != bindToken) return@launch
      result.onSuccess { loaded ->
        preview = loaded
        render(loaded)
        loadAvatar(loaded, token)
      }.onFailure {
        renderError()
      }
    }
  }

  fun unbind() {
    bindToken++
    job?.cancel()
    job = null
    match = null
    preview = null
  }

  override fun onDetachedFromWindow() {
    unbind()
    scope.cancel()
    super.onDetachedFromWindow()
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    // Cap the card so it stays a card inside wide bubbles/tablets,
    // while still stretching to the bubble on phones.
    val maxWidth = dp(340)
    val widthSize = MeasureSpec.getSize(widthMeasureSpec)
    val capped = if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
      widthSize > maxWidth
    ) {
      MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST)
    } else {
      widthMeasureSpec
    }
    super.onMeasure(capped, heightMeasureSpec)
  }

  // ---- Rendering ----------------------------------------------------

  private fun renderLoading() {
    nameLabel.setText(R.string.CipherInvite__loading)
    metaLabel.text = null
    metaLabel.visibility = GONE
    progress.visibility = VISIBLE
    setAction(R.string.CipherInvite__loading, enabled = false, primary = false)
    contentDescription = context.getString(R.string.CipherInvite__loading)
  }

  private fun renderMessageRequest() {
    nameLabel.setText(R.string.CipherInvite__invite)
    metaLabel.setText(R.string.CipherInvite__message_request_body)
    metaLabel.visibility = VISIBLE
    metaLabel.maxLines = 3
    progress.visibility = GONE
    setAction(R.string.CipherInvite__invite, enabled = false, primary = false)
  }

  private fun renderError() {
    progress.visibility = GONE
    nameLabel.setText(R.string.CipherInvite__error_title)
    metaLabel.setText(R.string.CipherInvite__error_body)
    metaLabel.visibility = VISIBLE
    metaLabel.maxLines = 3
    setAction(R.string.CipherInvite__retry, enabled = true, primary = false)
  }

  private fun render(preview: CipherInvitePreview) {
    progress.visibility = GONE
    metaLabel.maxLines = 1
    when (preview.state) {
      CipherInvitePreview.STATE_OK -> renderReady(preview)
      CipherInvitePreview.STATE_BETA_LOCKED -> {
        nameLabel.setText(R.string.CipherInvite__beta_title)
        avatarInitial.text = "C"
        metaLabel.setText(
          if (preview.betaStatus == "pending") {
            R.string.CipherInvite__beta_pending_body
          } else {
            R.string.CipherInvite__beta_body
          }
        )
        metaLabel.visibility = VISIBLE
        metaLabel.maxLines = 3
        if (preview.betaStatus == "pending") {
          setAction(
            R.string.CipherInvite__beta_pending_button,
            enabled = false, primary = false
          )
        } else {
          setAction(
            R.string.CipherInvite__request_beta,
            enabled = true, primary = true
          )
        }
      }
      CipherInvitePreview.STATE_EXPIRED -> {
        nameLabel.setText(R.string.CipherInvite__expired_title)
        metaLabel.setText(R.string.CipherInvite__expired_body)
        metaLabel.visibility = VISIBLE
        metaLabel.maxLines = 3
        setAction(
          R.string.CipherInvite__expired_button,
          enabled = false, primary = false
        )
      }
      else -> {
        nameLabel.setText(R.string.CipherInvite__unavailable_title)
        metaLabel.setText(R.string.CipherInvite__expired_body)
        metaLabel.visibility = VISIBLE
        metaLabel.maxLines = 3
        setAction(
          R.string.CipherInvite__expired_button,
          enabled = false, primary = false
        )
      }
    }
    contentDescription = listOfNotNull(
      kindLabel.text?.toString(),
      nameLabel.text?.toString(),
      metaLabel.text?.toString()
    ).joinToString(", ")
  }

  private fun renderReady(preview: CipherInvitePreview) {
    // Never "Unknown": fall back to the handle, then the app name.
    val displayName = preview.name.trim().ifBlank {
      preview.handle?.let { "@$it" } ?: "Cipher"
    }
    nameLabel.text = displayName
    avatarInitial.text = displayName.trim().firstOrNull()
      ?.uppercase() ?: "C"
    val metaParts = mutableListOf<String>()
    when (preview.kind) {
      CipherInviteLink.Kind.GROUP -> metaParts.add(
        resources.getQuantityString(
          R.plurals.CipherInvite__members,
          preview.count.toInt(), preview.count.toInt()
        )
      )
      CipherInviteLink.Kind.CHANNEL -> metaParts.add(
        resources.getQuantityString(
          R.plurals.CipherInvite__followers,
          preview.count.toInt(), preview.count.toInt()
        )
      )
      CipherInviteLink.Kind.STICKER -> metaParts.add(
        resources.getQuantityString(
          R.plurals.CipherInvite__stickers,
          preview.count.toInt(), preview.count.toInt()
        )
      )
      CipherInviteLink.Kind.USER -> Unit // @username below is the meta
    }
    preview.handle?.let { metaParts.add("@$it") }
    preview.author?.let { metaParts.add(it) }
    // Badge state is server data (blue badge / written official
    // label are separate flags); shown as text in the meta line so
    // no badge artwork is redrawn here.
    if (preview.officialLabel) {
      metaParts.add(context.getString(R.string.CipherInvite__official))
    } else if (preview.verified) {
      metaParts.add(context.getString(R.string.CipherInvite__verified))
    }
    if (preview.approval) {
      metaParts.add(context.getString(R.string.CipherInvite__approval_required))
    }
    if (preview.announcementOnly) {
      metaParts.add(context.getString(R.string.CipherInvite__announcement_only))
    }
    metaLabel.text = metaParts.joinToString(" · ")
    metaLabel.visibility = if (metaParts.isEmpty()) GONE else VISIBLE

    val description = preview.description?.trim().orEmpty()
    if (description.isNotEmpty()) {
      descriptionLabel.text = description
      descriptionLabel.visibility = VISIBLE
    } else {
      descriptionLabel.visibility = GONE
    }

    when {
      preview.kind == CipherInviteLink.Kind.GROUP && preview.joined ->
        setAction(R.string.CipherInvite__open_group, enabled = true, primary = true)
      preview.kind == CipherInviteLink.Kind.GROUP && preview.pending ->
        setAction(R.string.CipherInvite__requested, enabled = false, primary = false)
      preview.kind == CipherInviteLink.Kind.GROUP && preview.approval ->
        setAction(R.string.CipherInvite__request_join, enabled = true, primary = true)
      preview.kind == CipherInviteLink.Kind.GROUP ->
        setAction(R.string.CipherInvite__join, enabled = true, primary = true)
      preview.kind == CipherInviteLink.Kind.USER && preview.isSelf ->
        setAction(R.string.CipherInvite__open_profile, enabled = true, primary = true)
      preview.kind == CipherInviteLink.Kind.USER ->
        setAction(R.string.CipherInvite__message, enabled = true, primary = true)
      preview.kind == CipherInviteLink.Kind.STICKER &&
        (preview.installed || preview.isMine) ->
        setAction(R.string.CipherInvite__open_stickers, enabled = true, primary = true)
      preview.kind == CipherInviteLink.Kind.STICKER ->
        setAction(R.string.CipherInvite__install_stickers, enabled = true, primary = true)
      preview.isMine || preview.isAdmin ->
        setAction(R.string.CipherInvite__open_channel, enabled = true, primary = true)
      preview.following ->
        setAction(R.string.CipherInvite__following, enabled = true, primary = false)
      else ->
        setAction(R.string.CipherInvite__follow, enabled = true, primary = true)
    }
  }

  private fun setAction(labelRes: Int, enabled: Boolean, primary: Boolean) {
    actionButton.setText(labelRes)
    actionButton.isEnabled = enabled && interactive
    actionButton.isClickable = enabled && interactive
    actionButton.alpha = if (enabled) 1f else 0.55f
    actionButton.setTextColor(
      color(
        if (primary) org.signal.core.ui.R.color.signal_colorOnPrimary
        else org.signal.core.ui.R.color.signal_colorPrimary
      )
    )
    actionButton.background = GradientDrawable().apply {
      cornerRadius = dp(999).toFloat()
      if (primary) {
        setColor(color(org.signal.core.ui.R.color.signal_colorPrimary))
      } else {
        setColor(color(org.signal.core.ui.R.color.signal_colorSurface))
        setStroke(dp(1), color(org.signal.core.ui.R.color.signal_colorOutline))
      }
    }
  }

  private fun loadAvatar(preview: CipherInvitePreview, token: Int) {
    val path = preview.avatarPath ?: return
    CipherInvitePreviewCache.avatar(path)?.let { bitmap ->
      avatarImage.setImageBitmap(bitmap)
      avatarImage.visibility = VISIBLE
      return
    }
    scope.launch {
      val bytes = withContext(Dispatchers.IO) {
        runCatching {
          if (preview.kind == CipherInviteLink.Kind.GROUP ||
            preview.kind == CipherInviteLink.Kind.USER
          ) {
            // Group/user avatars: public bucket, and the server has
            // already masked the path by photo privacy (a hidden
            // photo arrives as no path, so only the initial shows).
            CipherBackend.downloadAvatarBytes(path)
          } else if (preview.kind == CipherInviteLink.Kind.STICKER) {
            CipherBackend.downloadCipherSticker(context.applicationContext, path)
          } else {
            // Channel avatars live in the private cipher-channels
            // bucket; storage RLS serves accepted beta only, which is
            // exactly who can reach a ready channel card.
            CipherBackend.downloadChannelMedia(context.applicationContext, path)
          }
        }.getOrNull()
      } ?: return@launch
      if (token != bindToken) return@launch
      val bitmap = withContext(Dispatchers.Default) {
        runCatching {
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
      } ?: return@launch
      CipherInvitePreviewCache.putAvatar(path, bitmap)
      if (token != bindToken) return@launch
      avatarImage.setImageBitmap(bitmap)
      avatarImage.visibility = VISIBLE
    }
  }

  // ---- Actions --------------------------------------------------------

  private fun onCardClicked() {
    if (!interactive) return
    val currentMatch = match ?: return
    val currentPreview = preview
    when {
      currentPreview == null -> Unit // still loading / message request
      currentPreview.state == CipherInvitePreview.STATE_BETA_LOCKED ->
        openBetaRequest()
      currentPreview.state != CipherInvitePreview.STATE_OK -> Unit
      currentMatch.kind == CipherInviteLink.Kind.GROUP -> openGroupJoin(currentMatch)
      currentMatch.kind == CipherInviteLink.Kind.USER -> openUser(currentMatch)
      currentMatch.kind == CipherInviteLink.Kind.STICKER -> openStickerPack(currentMatch)
      else -> openChannel(currentMatch, currentPreview)
    }
  }

  private fun onActionClicked() {
    if (!interactive) return
    val currentMatch = match ?: return
    val currentPreview = preview
    if (currentPreview == null) {
      // Error state: the button is Retry.
      bind(currentMatch, previewAllowed = true, interactive = true)
      return
    }
    when {
      currentPreview.state == CipherInvitePreview.STATE_BETA_LOCKED ->
        openBetaRequest()
      currentPreview.state != CipherInvitePreview.STATE_OK -> Unit
      currentMatch.kind == CipherInviteLink.Kind.GROUP -> openGroupJoin(currentMatch)
      currentMatch.kind == CipherInviteLink.Kind.USER -> openUser(currentMatch)
      currentMatch.kind == CipherInviteLink.Kind.STICKER -> openStickerPack(currentMatch)
      currentPreview.following || currentPreview.isMine || currentPreview.isAdmin ->
        openChannel(currentMatch, currentPreview)
      else -> followChannel(currentMatch, currentPreview)
    }
  }

  private fun openGroupJoin(match: CipherInviteLink.Match) {
    CipherInvitePreviewCache.invalidate(context, match)
    // Existing original flow: already-a-member opens the group,
    // otherwise the original join preview sheet (name/photo/members,
    // approval and password handling included) is shown.
    val activity = findFragmentActivity()
    if (activity != null) {
      CommunicationActions.handlePotentialGroupLinkUrl(activity, match.url)
    } else {
      runCatching {
        context.startActivity(
          Intent(Intent.ACTION_VIEW, Uri.parse(match.url))
            .setPackage(context.packageName)
        )
      }
    }
  }

  private fun openChannel(
    match: CipherInviteLink.Match,
    preview: CipherInvitePreview
  ) {
    CipherInvitePreviewCache.invalidate(context, match)
    val channelId = preview.channelId ?: return
    runCatching {
      context.startActivity(ChannelsActivity.createIntent(context, channelId))
    }
  }

  private fun openUser(match: CipherInviteLink.Match) {
    CipherInvitePreviewCache.invalidate(context, match)
    // Existing original flow, same as tapping a cipher u/ deep link:
    // resolve the username on the Cipher server and open the direct
    // chat (note-to-self for your own link). No new screen.
    val username = match.ref ?: return
    val appContext = context.applicationContext
    scope.launch {
      val opened = runCatching {
        val recipientId = CipherBackend.resolveUsernameRecipient(appContext, username)
        recipientId != null && CipherBackend.openDirectForRecipient(context, recipientId)
      }.getOrDefault(false)
      if (!opened) {
        Toast.makeText(
          context, R.string.CipherInvite__unavailable_title, Toast.LENGTH_SHORT
        ).show()
      }
    }
  }

  private fun openStickerPack(match: CipherInviteLink.Match) {
    CipherInvitePreviewCache.invalidate(context, match)
    // Existing original sticker-pack preview/install flow, entered
    // through its own deep link exactly as a tapped link would.
    runCatching {
      context.startActivity(
        Intent(Intent.ACTION_VIEW, Uri.parse(match.url))
          .setPackage(context.packageName)
      )
    }
  }

  private fun openBetaRequest() {
    if (preview?.betaStatus == "pending") return
    runCatching {
      context.startActivity(AppSettingsActivity.appUpdates(context))
    }
  }

  private fun followChannel(
    match: CipherInviteLink.Match,
    currentPreview: CipherInvitePreview
  ) {
    val channelId = currentPreview.channelId ?: return
    val token = bindToken
    setAction(R.string.CipherInvite__loading, enabled = false, primary = true)
    scope.launch {
      val result = runCatching {
        withContext(Dispatchers.IO) {
          CipherBackend.followChannel(context.applicationContext, channelId)
        }
      }
      if (token != bindToken) return@launch
      result.onSuccess { channel ->
        val updated = currentPreview.copy(
          following = true,
          count = channel.followerCount
        )
        preview = updated
        CipherInvitePreviewCache.put(context, match, updated)
        render(updated)
      }.onFailure {
        // Server re-checks beta on follow; a refusal (e.g. beta was
        // removed after the preview loaded) refreshes the card so it
        // falls back to the locked state instead of claiming success.
        CipherInvitePreviewCache.invalidate(context, match)
        Toast.makeText(
          context, R.string.CipherInvite__error_title, Toast.LENGTH_SHORT
        ).show()
        bind(match, previewAllowed = true, interactive = true)
      }
    }
  }

  private fun findFragmentActivity(): FragmentActivity? {
    var current: Context? = context
    while (current is android.content.ContextWrapper) {
      if (current is FragmentActivity) return current
      current = current.baseContext
    }
    return current as? FragmentActivity
  }

  private fun dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

  private fun color(res: Int): Int = ContextCompat.getColor(context, res)
}

/**
 * One invite preview as the card may show it. PRIVACY: name, avatar,
 * count and description only — no member/follower list, no owner id,
 * username, phone or email field exists here or in the RPC payload.
 */
data class CipherInvitePreview(
  val kind: CipherInviteLink.Kind,
  val state: String,
  val name: String = "",
  val description: String? = null,
  val avatarPath: String? = null,
  val count: Long = 0,
  val handle: String? = null,
  val channelId: String? = null,
  val approval: Boolean = false,
  val announcementOnly: Boolean = false,
  val joined: Boolean = false,
  val pending: Boolean = false,
  val following: Boolean = false,
  val isMine: Boolean = false,
  val isAdmin: Boolean = false,
  val betaStatus: String? = null,
  /** Blue badge (user/channel owner/sticker pack), server flag. */
  val verified: Boolean = false,
  /** Written official label (user/channel owner), separate flag. */
  val officialLabel: Boolean = false,
  /** Sticker pack already installed on this account. */
  val installed: Boolean = false,
  /** User card is the signed-in account itself. */
  val isSelf: Boolean = false,
  /** Sticker pack author display name. */
  val author: String? = null
) {
  companion object {
    const val STATE_OK = "ok"
    const val STATE_EXPIRED = "expired"
    const val STATE_UNAVAILABLE = "unavailable"
    const val STATE_BETA_LOCKED = "beta_locked"
  }
}

/**
 * Preview loading + a small in-memory cache. Bubble recycling rebinds
 * constantly while scrolling, so a card must never fire a request per
 * bind: ready previews are cached for [TTL_MS], terminal states
 * (expired/locked) for [TERMINAL_TTL_MS], and concurrent binds of the
 * same link share one request. Nothing is persisted — a group invite
 * payload is a secret and never touches disk or preferences; the cache
 * key is a hash of the link.
 */
object CipherInvitePreviewCache {

  private const val TTL_MS = 5 * 60 * 1000L
  private const val TERMINAL_TTL_MS = 60 * 1000L
  private const val MAX_ENTRIES = 64

  private data class Entry(val preview: CipherInvitePreview, val at: Long)

  private val entries = LinkedHashMap<String, Entry>()
  private val inFlight = HashMap<String, Deferred<CipherInvitePreview>>()
  private val avatars =
    LinkedHashMap<String, Pair<android.graphics.Bitmap, Long>>()
  private var accountTag: String? = null

  @Synchronized
  private fun checkAccount(context: Context) {
    val tag = runCatching {
      Recipient.self().aci.orElse(null)?.toString()
    }.getOrNull() ?: "signed-out"
    if (accountTag != null && accountTag != tag) {
      entries.clear()
      avatars.clear()
    }
    accountTag = tag
  }

  @Synchronized
  fun avatar(path: String): android.graphics.Bitmap? {
    val entry = avatars[path] ?: return null
    if (System.currentTimeMillis() - entry.second > TTL_MS) {
      avatars.remove(path)
      return null
    }
    return entry.first
  }

  @Synchronized
  fun putAvatar(path: String, bitmap: android.graphics.Bitmap) {
    avatars[path] = bitmap to System.currentTimeMillis()
    while (avatars.size > MAX_ENTRIES) {
      avatars.remove(avatars.keys.first())
    }
  }

  @Synchronized
  fun get(
    context: Context,
    match: CipherInviteLink.Match
  ): CipherInvitePreview? {
    checkAccount(context)
    val entry = entries[key(match)] ?: return null
    val ttl = if (entry.preview.state == CipherInvitePreview.STATE_OK) {
      TTL_MS
    } else {
      TERMINAL_TTL_MS
    }
    if (System.currentTimeMillis() - entry.at > ttl) {
      entries.remove(key(match))
      return null
    }
    return entry.preview
  }

  @Synchronized
  fun put(
    context: Context,
    match: CipherInviteLink.Match,
    preview: CipherInvitePreview
  ) {
    checkAccount(context)
    entries[key(match)] = Entry(preview, System.currentTimeMillis())
    while (entries.size > MAX_ENTRIES) {
      entries.remove(entries.keys.first())
    }
  }

  @Synchronized
  fun invalidate(context: Context, match: CipherInviteLink.Match) {
    checkAccount(context)
    entries.remove(key(match))
  }

  /**
   * Drop every cached preview/avatar. Call after a group/channel/
   * profile rename or re-photo, a follow/join state change, or an
   * admin badge change, so cards re-fetch instead of showing the
   * old name/photo/count for up to [TTL_MS].
   */
  @Synchronized
  fun invalidateAll() {
    entries.clear()
    avatars.clear()
  }

  suspend fun load(
    context: Context,
    match: CipherInviteLink.Match
  ): CipherInvitePreview {
    get(context, match)?.let { return it }
    val deferred = synchronized(this) {
      inFlight[key(match)] ?: kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
        .asyncLoad(context, match)
        .also { inFlight[key(match)] = it }
    }
    try {
      val preview = deferred.await()
      put(context, match, preview)
      return preview
    } finally {
      synchronized(this) { inFlight.remove(key(match)) }
    }
  }

  private fun CoroutineScope.asyncLoad(
    context: Context,
    match: CipherInviteLink.Match
  ): Deferred<CipherInvitePreview> =
    async(Dispatchers.IO) { fetch(context, match) }

  private suspend fun fetch(
    context: Context,
    match: CipherInviteLink.Match
  ): CipherInvitePreview = when (match.kind) {
    CipherInviteLink.Kind.GROUP -> fetchGroup(context, match)
    CipherInviteLink.Kind.CHANNEL -> fetchChannel(context, match)
    CipherInviteLink.Kind.USER -> fetchUser(context, match)
    CipherInviteLink.Kind.STICKER -> fetchSticker(context, match)
  }

  /**
   * Profile preview through the existing exact-username search RPC.
   * The server masks avatar_path by the owner's photo privacy
   * (everyone/contacts/nobody, official always visible), filters
   * banned/blocked, and returns no phone/email. Fetching a preview
   * adds nobody as a contact; only tapping Message does, through the
   * existing u/ deep-link flow.
   */
  private suspend fun fetchUser(
    context: Context,
    match: CipherInviteLink.Match
  ): CipherInvitePreview {
    val username = match.ref.orEmpty()
    val profile = CipherBackend.findProfileByUsername(context, username)
      ?: return CipherInvitePreview(
        match.kind, CipherInvitePreview.STATE_EXPIRED
      )
    fun text(key: String): String? =
      if (profile.isNull(key)) null
      else profile.optString(key).ifBlank { null }
    val base = text("username") ?: username.substringBefore(".")
    val discriminator = text("discriminator")
    val handle = if (discriminator.isNullOrBlank()) base
      else "$base.$discriminator"
    return CipherInvitePreview(
      kind = match.kind,
      state = CipherInvitePreview.STATE_OK,
      name = text("display_name") ?: handle,
      description = text("about"),
      avatarPath = text("avatar_path"),
      handle = handle,
      verified = profile.optBoolean("is_verified"),
      officialLabel = profile.optBoolean("is_official_label") ||
        profile.optBoolean("is_official"),
      isSelf = CipherBackend.cachedUsername(context)
        ?.equals(handle, ignoreCase = true) == true
    )
  }

  /**
   * Sticker-pack preview from the existing pack row. RLS already
   * limits reads to published, non-suspended packs plus the owner's
   * own drafts, so a private/deleted pack is simply not found and
   * renders the expired card. The share key must match the current
   * one, exactly as the original addstickers flow requires, so a
   * reset link stops previewing too. Previewing installs nothing;
   * tapping opens the original pack preview.
   */
  private suspend fun fetchSticker(
    context: Context,
    match: CipherInviteLink.Match
  ): CipherInvitePreview {
    val packId = match.ref.orEmpty()
    val pack = CipherBackend.cipherStickerPackByLocalId(context, packId)
      ?: return CipherInvitePreview(
        match.kind, CipherInvitePreview.STATE_EXPIRED
      )
    if (!match.packKey.isNullOrBlank() && match.packKey != pack.shareKey) {
      return CipherInvitePreview(match.kind, CipherInvitePreview.STATE_EXPIRED)
    }
    if (pack.suspended || (!pack.published && !pack.mine)) {
      return CipherInvitePreview(match.kind, CipherInvitePreview.STATE_EXPIRED)
    }
    val count = runCatching {
      CipherBackend.listCipherStickers(context, pack.id).size
    }.getOrDefault(0)
    val installed = runCatching {
      pack.id in CipherBackend.installedCipherPackIds(context)
    }.getOrDefault(false)
    return CipherInvitePreview(
      kind = match.kind,
      state = CipherInvitePreview.STATE_OK,
      name = pack.title,
      description = pack.description,
      avatarPath = pack.coverPath,
      count = count.toLong(),
      author = pack.author,
      verified = pack.isVerified,
      installed = installed,
      isMine = pack.mine
    )
  }

  private suspend fun fetchGroup(
    context: Context,
    match: CipherInviteLink.Match
  ): CipherInvitePreview {
    val link = runCatching { GroupInviteLinkUrl.fromUri(match.url) }
      .getOrNull()
      ?: return CipherInvitePreview(
        match.kind, CipherInvitePreview.STATE_EXPIRED
      )
    val body = JSONObject()
      .put("p_master_hash", sha256Hex(link.groupMasterKey.serialize()))
      .put("p_password_hash", sha256Hex(link.password.serialize()))
    val row = try {
      JSONObject(
        CipherBackend.rest(
          context, "POST", "/rest/v1/rpc/cipher_group_invite_preview",
          body.toString()
        )
      )
    } catch (e: Exception) {
      if (!isMissingRpc(e)) throw e
      // Pre-migration fallback: the existing join-info RPC. Its
      // payload also carries a member list for the join sheet; the
      // card reads only the fields below and discards the rest. The
      // preview RPC (migration 202612190006) removes that exposure.
      val info = CipherBackend.groupJoinInfoBlocking(
        context, link.groupMasterKey.serialize(), link.password.serialize()
      ) ?: return CipherInvitePreview(
        match.kind, CipherInvitePreview.STATE_EXPIRED
      )
      return CipherInvitePreview(
        kind = match.kind,
        state = CipherInvitePreview.STATE_OK,
        name = info.title,
        description = info.description,
        avatarPath = info.avatarPath,
        count = info.memberCount.toLong(),
        approval = info.approval,
        announcementOnly = info.announcementOnly
      )
    }
    return previewFromJson(match.kind, row)
  }

  private suspend fun fetchChannel(
    context: Context,
    match: CipherInviteLink.Match
  ): CipherInvitePreview {
    val ref = match.channelRef.orEmpty()
    val isUuid = ref.matches(
      Regex("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    )
    val body = JSONObject()
      .put("p_channel_id", if (isUuid) ref else JSONObject.NULL)
      .put(
        "p_handle",
        if (isUuid) JSONObject.NULL else ref.removePrefix("@").lowercase()
      )
    val row = try {
      JSONObject(
        CipherBackend.rest(
          context, "POST", "/rest/v1/rpc/cipher_channel_invite_preview",
          body.toString()
        )
      )
    } catch (e: Exception) {
      if (!isMissingRpc(e)) throw e
      // Pre-migration fallback, same gating as the RPC: non-beta gets
      // the locked card without any channel field being fetched.
      if (!CipherBackend.cachedBetaOptedIn(context)) {
        return CipherInvitePreview(
          kind = match.kind,
          state = CipherInvitePreview.STATE_BETA_LOCKED,
          betaStatus = CipherBackend.cachedBetaStatus(context)
        )
      }
      if (!isUuid) throw e
      val channel = runCatching {
        CipherBackend.getChannel(context, ref)
      }.getOrElse {
        return CipherInvitePreview(
          match.kind, CipherInvitePreview.STATE_EXPIRED
        )
      }
      return CipherInvitePreview(
        kind = match.kind,
        state = CipherInvitePreview.STATE_OK,
        name = channel.name,
        description = channel.description,
        avatarPath = channel.avatarPath,
        count = channel.followerCount,
        handle = channel.handle,
        channelId = channel.id,
        following = channel.following,
        isMine = channel.isMine,
        isAdmin = channel.isAdmin
      )
    }
    return previewFromJson(match.kind, row)
  }

  private fun previewFromJson(
    kind: CipherInviteLink.Kind,
    row: JSONObject
  ): CipherInvitePreview = CipherInvitePreview(
    kind = kind,
    state = row.optString("state").ifBlank {
      CipherInvitePreview.STATE_UNAVAILABLE
    },
    name = row.optString("name"),
    description = row.optString("description").ifBlank { null },
    avatarPath = row.optString("avatar_path").ifBlank { null },
    count = row.optLong("count"),
    handle = row.optString("handle").ifBlank { null },
    channelId = row.optString("channel_id").ifBlank { null },
    approval = row.optBoolean("approval"),
    announcementOnly = row.optBoolean("announcement_only"),
    joined = row.optBoolean("joined"),
    pending = row.optBoolean("pending"),
    following = row.optBoolean("following"),
    isMine = row.optBoolean("is_mine"),
    isAdmin = row.optBoolean("is_admin"),
    betaStatus = row.optString("beta_status").ifBlank { null },
    verified = row.optBoolean("owner_is_verified"),
    officialLabel = row.optBoolean("owner_is_official_label")
  )

  /** PostgREST answers 404 / PGRST202 for a function that does not
   *  exist yet; only then is the legacy fallback appropriate. A real
   *  network/server failure must surface as the error card. */
  private fun isMissingRpc(e: Exception): Boolean {
    val message = e.message.orEmpty()
    return message.contains("PGRST202") ||
      message.contains("404") ||
      message.contains("Could not find the function")
  }

  private fun key(match: CipherInviteLink.Match): String =
    sha256Hex(match.url.toByteArray(Charsets.UTF_8))

  private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
      .joinToString("") { "%02x".format(it) }
}
