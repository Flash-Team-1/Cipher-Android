package org.thoughtcrime.securesms.mediasend.v2.text

import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import androidx.annotation.ColorInt
import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Flowable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.kotlin.plusAssign
import io.reactivex.rxjava3.processors.BehaviorProcessor
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.BehaviorSubject
import io.reactivex.rxjava3.subjects.Subject
import org.signal.core.util.BreakIteratorCompat
import org.signal.core.util.getParcelableCompat
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.contacts.paged.ContactSearchKey
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.fonts.TextFont
import org.thoughtcrime.securesms.fonts.TextToScript
import org.thoughtcrime.securesms.fonts.TypefaceCache
import org.thoughtcrime.securesms.linkpreview.LinkPreview
import org.thoughtcrime.securesms.linkpreview.LinkPreviewUtil
import org.thoughtcrime.securesms.mediasend.v2.text.send.TextStoryPostSendRepository
import org.thoughtcrime.securesms.mediasend.v2.text.send.TextStoryPostSendResult
import org.thoughtcrime.securesms.util.rx.RxStore

class TextStoryPostCreationViewModel(
  savedStateHandle: SavedStateHandle,
  private val repository: TextStoryPostSendRepository,
  draftText: CharSequence? = null,
  initialPost: String? = null,
  private val identityChangesSince: Long = System.currentTimeMillis()
) : ViewModel() {

  private val store = RxStore(
    restoreState(savedStateHandle) ?: buildInitialState(draftText, initialPost)
  )
  private val textFontSubject: Subject<TextFont> = BehaviorSubject.create()
  private val temporaryBodySubject: Subject<String> = BehaviorSubject.createDefault("")
  private val disposables = CompositeDisposable()

  private val internalTypeface = BehaviorProcessor.create<Typeface>()

  val state: Flowable<TextStoryPostCreationState> = store.stateFlowable.observeOn(AndroidSchedulers.mainThread())
  val typeface: Flowable<Typeface> = internalTypeface.observeOn(AndroidSchedulers.mainThread())

  init {
    savedStateHandle.setSavedStateProvider(TEXT_STORY_INSTANCE_STATE) {
      bundleOf(TEXT_STORY_INSTANCE_STATE to store.state)
    }

    textFontSubject.onNext(store.state.textFont)

    val scriptGuess = temporaryBodySubject.observeOn(Schedulers.io()).map { TextToScript.guessScript(it) }

    disposables += Observable.combineLatest(textFontSubject, scriptGuess, ::Pair)
      .observeOn(Schedulers.io())
      .distinctUntilChanged()
      .switchMapSingle { (textFont, script) -> TypefaceCache.get(AppDependencies.application, textFont, script) }
      .subscribeOn(Schedulers.io())
      .subscribe {
        internalTypeface.onNext(it)
      }
  }

  fun compressToBlob(bitmap: Bitmap): Single<Uri> {
    return repository.compressToBlob(bitmap)
  }

  override fun onCleared() {
    disposables.clear()
  }

  fun getBody(): CharSequence {
    return store.state.body
  }

  @ColorInt
  fun getTextColor(): Int {
    return store.state.textColor
  }

  fun setTextColor(@ColorInt textColor: Int) {
    store.update { it.copy(textColor = textColor) }
  }

  fun setBody(body: CharSequence) {
    store.update { it.copy(body = body) }
  }

  fun setAlignment(textAlignment: TextAlignment) {
    store.update { it.copy(textAlignment = textAlignment) }
  }

  fun setTextScale(scale: Int) {
    store.update { it.copy(textScale = scale) }
  }

  fun setTextColorStyle(textColorStyle: TextColorStyle) {
    store.update { it.copy(textColorStyle = textColorStyle) }
  }

  fun setTextFont(textFont: TextFont) {
    textFontSubject.onNext(textFont)
    store.update { it.copy(textFont = textFont) }
  }

  fun cycleBackgroundColor() {
    store.update { it.copy(backgroundColor = TextStoryBackgroundColors.cycleBackgroundColor(it.backgroundColor)) }
  }

  fun setLinkPreview(url: String?) {
    store.update { it.copy(linkPreviewUri = url) }
  }

  fun setTemporaryBody(temporaryBody: String) {
    temporaryBodySubject.onNext(temporaryBody)
  }

  fun send(contacts: Set<ContactSearchKey>, linkPreview: LinkPreview?): Single<TextStoryPostSendResult> {
    return repository.send(
      contacts,
      store.state,
      linkPreview,
      identityChangesSince
    )
  }

  fun getLinkInputPreset(): String? {
    return store.state.linkPreviewUri
  }

  companion object {
    private val TAG = Log.tag(TextStoryPostCreationViewModel::class.java)
    private const val TEXT_STORY_INSTANCE_STATE = "text.story.instance.state"
    private const val MAX_DRAFT_LENGTH = 700

    fun create(
      extras: CreationExtras,
      draftText: CharSequence? = null,
      initialPost: String? = null
    ): TextStoryPostCreationViewModel {
      return TextStoryPostCreationViewModel(
        savedStateHandle = extras.createSavedStateHandle(),
        repository = TextStoryPostSendRepository(),
        draftText = draftText,
        initialPost = initialPost
      )
    }

    private fun restoreState(savedStateHandle: SavedStateHandle): TextStoryPostCreationState? {
      return savedStateHandle
        .get<Bundle>(TEXT_STORY_INSTANCE_STATE)
        ?.getParcelableCompat(TEXT_STORY_INSTANCE_STATE, TextStoryPostCreationState::class.java)
    }

    private fun buildInitialState(
      draftText: CharSequence?,
      initialPost: String? = null
    ): TextStoryPostCreationState {
      // Edited repost: seed body, font, background and text colors from
      // the original text story so the editor opens exactly as posted.
      val original = initialPost?.let {
        runCatching {
          org.thoughtcrime.securesms.database.model.databaseprotos.StoryTextPost.ADAPTER
            .decode(android.util.Base64.decode(it, android.util.Base64.NO_WRAP))
        }.getOrNull()
      }
      if (original != null) {
        val body = draftText?.toString()?.takeIf { it.isNotBlank() } ?: original.body
        return TextStoryPostCreationState(
          body = body,
          textColor = original.textForegroundColor,
          textColorStyle = if (original.textBackgroundColor == android.graphics.Color.TRANSPARENT) {
            TextColorStyle.NO_BACKGROUND
          } else {
            TextColorStyle.NORMAL
          },
          textFont = TextFont.fromStyle(original.style),
          backgroundColor = original.background?.let { bg ->
            org.thoughtcrime.securesms.conversation.colors.ChatColors.forChatColor(
              org.thoughtcrime.securesms.conversation.colors.ChatColors.Id.NotSet, bg
            )
          } ?: TextStoryBackgroundColors.getInitialBackgroundColor()
        )
      }
      val message: String = draftText?.toString()?.takeIf { it.isNotBlank() } ?: return TextStoryPostCreationState()

      val firstLinkUrl: String? = LinkPreviewUtil
        .findValidPreviewUrls(message)
        .findFirst()
        .map { it.url }
        .orElse(null)

      val iterator = BreakIteratorCompat.getInstance()
      iterator.setText(message)
      val trimmedMessage = iterator.take(MAX_DRAFT_LENGTH).toString()

      return when {
        firstLinkUrl == null -> TextStoryPostCreationState(body = trimmedMessage.trim())
        firstLinkUrl == message -> TextStoryPostCreationState(linkPreviewUri = firstLinkUrl)
        else -> TextStoryPostCreationState(
          body = trimmedMessage.replace(firstLinkUrl, "").trim(),
          linkPreviewUri = firstLinkUrl
        )
      }
    }
  }
}
