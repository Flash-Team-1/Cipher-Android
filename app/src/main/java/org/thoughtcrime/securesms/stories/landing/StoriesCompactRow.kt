package org.thoughtcrime.securesms.stories.landing

import android.text.SpannableStringBuilder
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.signal.core.ui.util.SpanUtil
import org.signal.core.util.requireDrawable
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.avatar.view.AvatarView
import org.thoughtcrime.securesms.badges.BadgeImageView
import org.thoughtcrime.securesms.components.settings.PreferenceModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.stories.dialogs.StoryContextMenu
import org.thoughtcrime.securesms.util.adapter.mapping.LayoutFactory
import org.thoughtcrime.securesms.util.adapter.mapping.MappingAdapter
import org.thoughtcrime.securesms.util.adapter.mapping.MappingViewHolder
import org.thoughtcrime.securesms.util.visible

/**
 * 8.38.28: compact horizontal stories row for the WhatsApp-style
 * Updates page (Beta, channels visible) only. One row of circular
 * avatars with the name underneath — Your story first with its +
 * badge, then every visible story — above the Channels section,
 * instead of the full-width vertical story rows that pushed
 * Channels far down the page.
 *
 * The cells wrap the exact same [StoriesLandingItem.Model] the
 * vertical rows use, so tap-to-viewer, the long-press context menu
 * (forward / chat / hide / share / save / delete / info), the
 * avatar tap to the camera on your own story, the story ring and
 * the failed-send state all keep their existing behaviour. The
 * date / reply-count metadata of the vertical row is not shown in
 * the compact cell; "See all" expands the section back to those
 * full rows (which is also where hidden stories live, behind the
 * existing Hidden stories header), and "See less" collapses it.
 *
 * This file is only referenced from the updates branch of
 * [StoriesLandingFragment.getConfiguration]; the non-beta original
 * landing page never builds these models.
 */

/** "Status" heading + See all / See less toggle for Updates. */
object StoriesCompactHeader {

  fun register(mappingAdapter: MappingAdapter) {
    mappingAdapter.registerFactory(Model::class.java, LayoutFactory(::ViewHolder, R.layout.stories_compact_header))
  }

  class Model(
    val isExpanded: Boolean,
    val onClick: () -> Unit
  ) : PreferenceModel<Model>() {
    override fun areItemsTheSame(newItem: Model): Boolean = true

    override fun areContentsTheSame(newItem: Model): Boolean {
      return super.areContentsTheSame(newItem) &&
        isExpanded == newItem.isExpanded
    }
  }

  private class ViewHolder(itemView: View) : MappingViewHolder<Model>(itemView) {

    private val seeAll: TextView = itemView.findViewById(R.id.see_all)

    override fun bind(model: Model) {
      seeAll.setText(
        if (model.isExpanded) {
          R.string.CipherChannel__see_less
        } else {
          R.string.CipherChannel__see_all
        }
      )
      seeAll.setOnClickListener { model.onClick() }
    }
  }
}

/** The single horizontal row of compact story cells. */
object StoriesCompactRow {

  fun register(mappingAdapter: MappingAdapter) {
    mappingAdapter.registerFactory(Model::class.java, LayoutFactory(::ViewHolder, R.layout.stories_compact_row))
  }

  sealed class Cell {
    /** "Your story" add cell, shown when the user has no story yet. */
    class MyStory(
      val lifecycleOwner: LifecycleOwner,
      val onClick: () -> Unit
    ) : Cell()

    /** One visible story, wrapping its vertical-row model. */
    class Story(val model: StoriesLandingItem.Model) : Cell()
  }

  class Model(
    val cells: List<Cell>
  ) : PreferenceModel<Model>() {
    override fun areItemsTheSame(newItem: Model): Boolean = true

    override fun areContentsTheSame(newItem: Model): Boolean {
      if (!super.areContentsTheSame(newItem) || cells.size != newItem.cells.size) {
        return false
      }
      // Reporting unchanged contents keeps the row (and its
      // horizontal scroll position) untouched on unrelated state
      // emissions; real changes diff inside the row instead.
      return cells.zip(newItem.cells).all { (old, new) ->
        when {
          old is Cell.MyStory && new is Cell.MyStory -> true
          old is Cell.Story && new is Cell.Story ->
            old.model.areItemsTheSame(new.model) &&
              old.model.areContentsTheSame(new.model)
          else -> false
        }
      }
    }
  }

  private class ViewHolder(itemView: View) : MappingViewHolder<Model>(itemView) {

    private val rowAdapter = CompactCellAdapter()

    init {
      val recycler = itemView.findViewById<RecyclerView>(R.id.compact_recycler)
      // Horizontal LinearLayoutManager follows the layout direction,
      // so in RTL the first cell (Your story) sits at the start
      // (right) and the row scrolls the other way, like WhatsApp.
      recycler.layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
      recycler.adapter = rowAdapter
      recycler.itemAnimator = null
      // Nested scrolling stays enabled so horizontal drags are
      // consumed by this row while vertical drags scroll the whole
      // Updates page around it.
      recycler.isNestedScrollingEnabled = true
    }

    override fun bind(model: Model) {
      rowAdapter.submitList(model.cells)
    }
  }

  private class CompactCellAdapter : ListAdapter<Cell, RecyclerView.ViewHolder>(CellDiff) {

    override fun getItemViewType(position: Int): Int {
      return when (getItem(position)) {
        is Cell.MyStory -> VIEW_TYPE_MY_STORY
        is Cell.Story -> VIEW_TYPE_STORY
      }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
      val inflater = LayoutInflater.from(parent.context)
      return when (viewType) {
        VIEW_TYPE_MY_STORY -> MyStoryCellHolder(
          inflater.inflate(R.layout.stories_compact_my_story_item, parent, false)
        )
        else -> StoryCellHolder(
          inflater.inflate(R.layout.stories_compact_item, parent, false)
        )
      }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
      when (val cell = getItem(position)) {
        is Cell.MyStory -> (holder as MyStoryCellHolder).bind(cell)
        is Cell.Story -> (holder as StoryCellHolder).bind(cell.model)
      }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
      if (holder is MyStoryCellHolder) {
        holder.unbind()
      }
      super.onViewRecycled(holder)
    }

    companion object {
      private const val VIEW_TYPE_MY_STORY = 0
      private const val VIEW_TYPE_STORY = 1
    }
  }

  private object CellDiff : DiffUtil.ItemCallback<Cell>() {
    override fun areItemsTheSame(oldItem: Cell, newItem: Cell): Boolean {
      return when {
        oldItem is Cell.MyStory && newItem is Cell.MyStory -> true
        oldItem is Cell.Story && newItem is Cell.Story ->
          oldItem.model.areItemsTheSame(newItem.model)
        else -> false
      }
    }

    override fun areContentsTheSame(oldItem: Cell, newItem: Cell): Boolean {
      return when {
        oldItem is Cell.MyStory && newItem is Cell.MyStory -> true
        oldItem is Cell.Story && newItem is Cell.Story ->
          oldItem.model.areContentsTheSame(newItem.model)
        else -> false
      }
    }
  }

  /** Your-story add cell: own avatar, + badge, tap opens the camera. */
  private class MyStoryCellHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {

    private val avatarView: AvatarView = itemView.findViewById(R.id.avatar)

    private var recipient: Recipient? = null

    private val recipientObserver = object : Observer<Recipient> {
      override fun onChanged(recipient: Recipient) {
        avatarView.displayProfileAvatar(recipient)
      }
    }

    fun bind(cell: Cell.MyStory) {
      itemView.setOnClickListener { cell.onClick() }
      itemView.contentDescription =
        itemView.context.getString(R.string.StoriesLandingFragment__my_stories)
      observeRecipient(cell.lifecycleOwner, Recipient.self())
    }

    fun unbind() {
      observeRecipient(null, null)
    }

    private fun observeRecipient(lifecycleOwner: LifecycleOwner?, recipient: Recipient?) {
      this.recipient?.live()?.liveData?.removeObserver(recipientObserver)

      this.recipient = recipient

      lifecycleOwner?.let {
        this.recipient?.live()?.liveData?.observe(lifecycleOwner, recipientObserver)
      }
    }
  }

  /** One story cell: ringed avatar, one-line name, tap / long-press. */
  private class StoryCellHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {

    private val avatarView: AvatarView = itemView.findViewById(R.id.avatar)
    private val badgeView: BadgeImageView = itemView.findViewById(R.id.badge)
    private val sender: TextView = itemView.findViewById(R.id.sender)
    private val errorIndicator: View = itemView.findViewById(R.id.error_indicator)
    private val addToStoriesView: View = itemView.findViewById(R.id.add_to_story)

    fun bind(model: StoriesLandingItem.Model) {
      val context = itemView.context
      val data = model.data

      if (data.storyRecipient.isMyStory) {
        avatarView.displayProfileAvatar(Recipient.self())
        badgeView.setBadgeFromRecipient(null)
      } else {
        avatarView.displayProfileAvatar(data.storyRecipient)
        badgeView.setBadgeFromRecipient(data.storyRecipient)
      }
      // Same ring as the vertical row: coloured while unviewed,
      // muted once viewed.
      avatarView.setStoryRingFromState(data.storyViewState)

      sender.text = when {
        data.storyRecipient.isMyStory ->
          context.getText(R.string.StoriesLandingFragment__my_stories)
        data.storyRecipient.isReleaseNotes -> {
          val official = context.requireDrawable(R.drawable.ic_official_20)
          val name = SpannableStringBuilder(data.storyRecipient.getDisplayName(context))
          SpanUtil.appendCenteredImageSpan(name, official, 20, 20)
          name
        }
        else -> data.storyRecipient.getDisplayName(context)
      }
      itemView.contentDescription = sender.text

      val failed = data.failureCount > 0 ||
        (data.primaryStory.messageRecord.isOutgoing && data.primaryStory.messageRecord.isFailed)
      errorIndicator.visible = failed
      if (failed) {
        itemView.contentDescription =
          "${sender.text}, ${context.getString(R.string.StoriesLandingItem__send_failed)}"
      }

      // Tap opens the viewer (or My Stories / resend for your own
      // story), exactly like tapping the vertical row; the viewer
      // transition anchors on the avatar.
      itemView.setOnClickListener {
        model.onRowClick(model, avatarView)
      }

      if (data.storyRecipient.isMyStory) {
        itemView.setOnLongClickListener(null)
        // The + badge adds another story, like tapping the avatar
        // on the vertical My Stories row.
        addToStoriesView.visible = true
        addToStoriesView.setOnClickListener { model.onAvatarClick() }
      } else {
        addToStoriesView.visible = false
        addToStoriesView.setOnClickListener(null)
        itemView.setOnLongClickListener {
          displayContext(model)
          true
        }
      }
    }

    private fun displayContext(model: StoriesLandingItem.Model) {
      itemView.isSelected = true
      model.onLockList()
      StoryContextMenu.show(itemView.context, itemView, avatarView, model) {
        itemView.isSelected = false
        model.onUnlockList()
      }
    }
  }
}
