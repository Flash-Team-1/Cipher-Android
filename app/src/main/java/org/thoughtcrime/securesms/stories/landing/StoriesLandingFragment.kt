package org.thoughtcrime.securesms.stories.landing

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.ViewCompat
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView.AdapterDataObserver
import io.reactivex.rxjava3.kotlin.subscribeBy
import kotlinx.coroutines.launch
import org.signal.core.ui.permissions.Permissions
import org.signal.core.ui.util.ViewUtil
import org.signal.core.ui.view.Stub
import org.signal.core.util.concurrent.LifecycleDisposable
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.supabase.CipherBackend
import org.thoughtcrime.securesms.banner.BannerManager
import org.thoughtcrime.securesms.banner.banners.DeprecatedBuildBanner
import org.thoughtcrime.securesms.banner.banners.UnauthorizedBanner
import org.thoughtcrime.securesms.components.settings.DSLConfiguration
import org.thoughtcrime.securesms.components.settings.DSLSettingsFragment
import org.thoughtcrime.securesms.components.settings.DSLSettingsText
import org.thoughtcrime.securesms.components.settings.configure
import org.thoughtcrime.securesms.components.snackbars.SnackbarState
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.conversation.mutiselect.forward.MultiselectForwardFragment
import org.thoughtcrime.securesms.conversation.mutiselect.forward.MultiselectForwardFragmentArgs
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.StoryViewState
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.main.MainDetailRoute
import org.thoughtcrime.securesms.main.MainListRoute
import org.thoughtcrime.securesms.main.MainNavigationEvents
import org.thoughtcrime.securesms.main.MainNavigationViewModel
import org.thoughtcrime.securesms.main.MainSnackbarHostKey
import org.thoughtcrime.securesms.main.MainToolbarViewModel
import org.thoughtcrime.securesms.main.Material3OnScrollHelperBinder
import org.thoughtcrime.securesms.safety.SafetyNumberBottomSheet
import org.thoughtcrime.securesms.stories.StoryTextPostModel
import org.thoughtcrime.securesms.stories.StoryViewerArgs
import org.thoughtcrime.securesms.stories.dialogs.StoryContextMenu
import org.thoughtcrime.securesms.stories.dialogs.StoryDialogs
import org.thoughtcrime.securesms.stories.viewer.StoryViewerActivity
import org.thoughtcrime.securesms.util.adapter.mapping.MappingAdapter
import org.thoughtcrime.securesms.util.fragments.requireListener
import org.thoughtcrime.securesms.util.visible

/**
 * The "landing page" for Stories.
 */
class StoriesLandingFragment : DSLSettingsFragment(layoutId = R.layout.stories_landing_fragment) {

  companion object {
    private const val LIST_SMOOTH_SCROLL_TO_TOP_THRESHOLD = 25
    private const val KEY_UPDATES_EXPANDED = "updates_stories_expanded"
  }

  /**
   * 8.38.28 Updates only: false shows the compact horizontal
   * stories row, true (See all) expands the section to the full
   * vertical story rows, including the Hidden stories header.
   * Never read outside the channels-visible Updates page.
   */
  private var updatesExpanded: Boolean = false

  /** Latest emitted state, so the See all toggle rebuilds from
   *  current data instead of the snapshot it was bound with. */
  private var lastState: StoriesLandingState? = null

  private lateinit var emptyNotice: View

  private lateinit var bannerView: Stub<ComposeView>

  private val lifecycleDisposable = LifecycleDisposable()

  private val viewModel: StoriesLandingViewModel by activityViewModels(
    factoryProducer = {
      StoriesLandingViewModel.Factory(StoriesLandingRepository(requireContext()))
    }
  )

  private val mainToolbarViewModel: MainToolbarViewModel by activityViewModels()
  private val mainNavigationViewModel: MainNavigationViewModel by activityViewModels()

  private lateinit var adapter: MappingAdapter

  override fun onResume() {
    super.onResume()
    syncUpdatesSectionHeight()
    viewModel.isTransitioningToAnotherScreen = false
    initializeSearchAction()
    viewModel.markStoriesRead()

    AppDependencies.expireStoriesManager.scheduleIfNecessary()
  }

  private fun initializeSearchAction() {
    lifecycleDisposable += mainToolbarViewModel.getSearchEventsFlowable().subscribeBy {
      when (it) {
        MainToolbarViewModel.Event.Search.Close -> {
          viewModel.setSearchQuery("")
        }
        MainToolbarViewModel.Event.Search.Open -> {
          mainToolbarViewModel.setSearchHint(R.string.SearchToolbar_search)
        }
        is MainToolbarViewModel.Event.Search.Query -> {
          viewModel.setSearchQuery(it.query.trim())
        }
      }
    }
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    updatesExpanded = savedInstanceState?.getBoolean(KEY_UPDATES_EXPANDED) ?: false
    super.onViewCreated(view, savedInstanceState)

    bannerView = ViewUtil.findStubById(view, R.id.banner_stub)
    initializeBanners()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putBoolean(KEY_UPDATES_EXPANDED, updatesExpanded)
  }

  private fun initializeBanners() {
    val bannerManager = BannerManager(
      banners = listOf(
        DeprecatedBuildBanner(),
        UnauthorizedBanner(requireContext())
      ),
      onNewBannerShownListener = {
        if (bannerView.resolved()) {
          bannerView.get().addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            recyclerView?.setPadding(0, bottom - top, 0, 0)
            // The banner adds top padding to the list; in the
            // Updates page the section height must grow with it.
            syncUpdatesSectionHeight()
          }
          recyclerView?.clipToPadding = false
        }
      },
      onNoBannerShownListener = {
        recyclerView?.clipToPadding = true
      }
    )
    bannerManager.updateContent(bannerView.get())
  }

  override fun bindAdapter(adapter: MappingAdapter) {
    this.adapter = adapter

    StoriesLandingItem.register(adapter)
    MyStoriesItem.register(adapter)
    ExpandHeader.register(adapter)
    StoriesCompactHeader.register(adapter)
    StoriesCompactRow.register(adapter)

    requireListener<Material3OnScrollHelperBinder>().bindScrollHelper(recyclerView!!, viewLifecycleOwner)

    lifecycleDisposable.bindTo(viewLifecycleOwner)
    emptyNotice = requireView().findViewById(R.id.empty_notice)

    // 8.38.25: in the WhatsApp-style Updates page this fragment is a
    // section of one outer scroll, so it must size itself to its
    // full measured content whenever rows are inserted, removed or
    // changed, and when its width changes (rotation, split pane).
    adapter.registerAdapterDataObserver(object : AdapterDataObserver() {
      override fun onChanged() = syncUpdatesSectionHeight()
      override fun onItemRangeInserted(positionStart: Int, itemCount: Int) =
        syncUpdatesSectionHeight()
      override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) =
        syncUpdatesSectionHeight()
      override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) =
        syncUpdatesSectionHeight()
    })
    recyclerView?.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
      if (right - left != oldRight - oldLeft) {
        syncUpdatesSectionHeight()
      }
    }

    viewModel.state.observe(viewLifecycleOwner) {
      lastState = it
      if (it.loadingState == StoriesLandingState.LoadingState.LOADED) {
        adapter.submitList(getConfiguration(it).toMappingModelList())
        syncUpdatesSectionHeight()
        // In the WhatsApp-style Updates layout the stories section is
        // squeezed above Channels; the centered empty notice would
        // overlap the My Stories row, and WA shows no such text there.
        emptyNotice.visible = it.hasNoStories &&
          !CipherBackend.channelsVisible(requireContext())
      }
    }

    lifecycleDisposable += mainNavigationViewModel.tabClickEventsObservable
      .filter { it == MainListRoute.Stories }
      .subscribeBy(onNext = {
        val layoutManager = recyclerView?.layoutManager as? LinearLayoutManager ?: return@subscribeBy
        if (layoutManager.findFirstVisibleItemPosition() <= LIST_SMOOTH_SCROLL_TO_TOP_THRESHOLD) {
          recyclerView?.smoothScrollToPosition(0)
        } else {
          recyclerView?.scrollToPosition(0)
        }
      })

    this.adapter.registerAdapterDataObserver(object : AdapterDataObserver() {
      override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
        (requireActivity() as? MainActivity)?.onFirstRender()
        this@StoriesLandingFragment.adapter.unregisterAdapterDataObserver(this)
      }
    })
  }

  /**
   * 8.38.25 Updates scroll fix, kept for 8.38.28. When Channels
   * are visible this fragment sits inside the single scrolling
   * Updates page (StoriesListPane), above the Channels section.
   * It must occupy exactly the height of its content — the Status
   * heading plus the one compact horizontal stories row, or, when
   * expanded with See all, every full story row and the
   * hidden-stories header — so the outer page scrolls through all
   * of it and nothing is clipped by the Channels heading below,
   * and no empty space is left under the compact row.
   *
   * The RecyclerView is measured with an unspecified height, which
   * makes the LinearLayoutManager measure every row at the real
   * width and font scale, and that exact height is applied to the
   * fragment root. Nested scrolling is disabled so a drag starting
   * on a story row scrolls the whole Updates page, not this list.
   * Outside Updates (non-beta) the original full-height, internally
   * scrolling landing page is restored untouched.
   */
  private fun syncUpdatesSectionHeight() {
    val recycler = recyclerView ?: return
    val root = view ?: return
    val context = context ?: return
    if (!CipherBackend.channelsVisible(context)) {
      recycler.isNestedScrollingEnabled = true
      val params = root.layoutParams
      if (params != null && params.height != ViewGroup.LayoutParams.MATCH_PARENT) {
        params.height = ViewGroup.LayoutParams.MATCH_PARENT
        root.layoutParams = params
      }
      return
    }
    recycler.isNestedScrollingEnabled = false
    recycler.post {
      if (!isAdded || recycler.width <= 0) {
        return@post
      }
      recycler.measure(
        View.MeasureSpec.makeMeasureSpec(recycler.width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
      )
      val contentHeight = recycler.measuredHeight
      val params = root.layoutParams ?: return@post
      if (contentHeight > 0 && params.height != contentHeight) {
        params.height = contentHeight
        root.layoutParams = params
      }
    }
  }

  private fun getConfiguration(state: StoriesLandingState): DSLConfiguration {
    // WhatsApp Updates rows have no story-preview thumbnail on the
    // right; the original landing page keeps it. Decided once per
    // list build so every row agrees.
    val updatesLayout = CipherBackend.channelsVisible(requireContext())
    return configure {
      val (stories, hidden) = state.storiesLandingItems.filter {
        if (state.searchQuery.isNotEmpty()) {
          val storyRecipientName = it.storyRecipient.getDisplayName(requireContext())
          val individualRecipientName = it.individualRecipient.getDisplayName(requireContext())

          storyRecipientName.contains(state.searchQuery, ignoreCase = true) || individualRecipientName.contains(state.searchQuery, ignoreCase = true)
        } else {
          true
        }
      }.map {
        createStoryLandingItem(it, updatesLayout)
      }.partition {
        !it.data.isHidden
      }

      if (updatesLayout) {
        // 8.38.28: Status heading + See all, then ONE compact
        // horizontal row (Your story first, then every visible
        // story) so Channels follow immediately below with no
        // large empty space. See all expands this section in
        // place to the full vertical rows below — the same rows,
        // including the Hidden stories header, so hidden stories
        // stay reachable there instead of breaking the row.
        customPref(
          StoriesCompactHeader.Model(
            isExpanded = updatesExpanded,
            onClick = {
              updatesExpanded = !updatesExpanded
              lastState?.let { current ->
                adapter.submitList(getConfiguration(current).toMappingModelList())
              }
              syncUpdatesSectionHeight()
            }
          )
        )

        if (!updatesExpanded) {
          val cells = buildList {
            // While searching, the row shows only matching stories.
            if (state.displayMyStoryItem && state.searchQuery.isEmpty()) {
              add(
                StoriesCompactRow.Cell.MyStory(
                  lifecycleOwner = viewLifecycleOwner,
                  onClick = {
                    mainNavigationViewModel.onEvent(MainNavigationEvents.GoToCameraFirstStoryCapture)
                  }
                )
              )
            }
            stories.forEach { item ->
              add(StoriesCompactRow.Cell.Story(item))
            }
          }
          if (cells.isNotEmpty()) {
            customPref(StoriesCompactRow.Model(cells))
          }
        }
      }

      // Full vertical rows: the original non-beta landing,
      // and the Updates section expanded with See all.
      if (!updatesLayout || updatesExpanded) {
        if (state.displayMyStoryItem) {
          customPref(
            MyStoriesItem.Model(
              lifecycleOwner = viewLifecycleOwner,
              updatesLayout = updatesLayout,
              onClick = {
                mainNavigationViewModel.onEvent(MainNavigationEvents.GoToCameraFirstStoryCapture)
              }
            )
          )
        }

        stories.forEach { item ->
          customPref(item)
        }

        if (hidden.isNotEmpty()) {
          customPref(
            ExpandHeader.Model(
              title = DSLSettingsText.from(R.string.StoriesLandingFragment__hidden_stories),
              isExpanded = state.isHiddenContentVisible,
              onClick = { viewModel.setHiddenContentVisible(it) }
            )
          )
        }

        if (state.isHiddenContentVisible) {
          hidden.forEach { item ->
            customPref(item)
          }
        }
      }
    }
  }

  private fun createStoryLandingItem(data: StoriesLandingItemData, updatesLayout: Boolean): StoriesLandingItem.Model {
    return StoriesLandingItem.Model(
      data = data,
      showStoryPreview = !updatesLayout,
      onRowClick = { model, preview ->
        openStoryViewer(model, preview, false)
      },
      onForwardStory = {
        MultiselectForwardFragmentArgs.create(requireContext(), it.data.primaryStory.multiselectCollection.toSet()) { args ->
          MultiselectForwardFragment.showBottomSheet(childFragmentManager, args)
        }
      },
      onGoToChat = { model ->
        lifecycleDisposable += ConversationIntents.createBuilder(requireContext(), model.data.storyRecipient.id, -1L)
          .subscribeBy {
            startActivityIfAble(it.build())
          }
      },
      onHideStory = {
        if (!it.data.isHidden) {
          handleHideStory(it)
        } else {
          lifecycleDisposable += viewModel.setHideStory(it.data.storyRecipient, !it.data.isHidden).subscribe()
        }
      },
      onShareStory = {
        StoryContextMenu.share(this@StoriesLandingFragment, it.data.primaryStory.messageRecord as MmsMessageRecord)
      },
      onSave = {
        lifecycleScope.launch {
          StoryContextMenu.save(
            fragment = this@StoriesLandingFragment,
            messageRecord = it.data.primaryStory.messageRecord
          )
        }
      },
      onDeleteStory = {
        handleDeleteStory(it)
      },
      onInfo = { model, preview ->
        openStoryViewer(model, preview, true)
      },
      onAvatarClick = {
        mainNavigationViewModel.onEvent(MainNavigationEvents.GoToCameraFirstStoryCapture)
      },
      onLockList = {
        recyclerView?.suppressLayout(true)
      },
      onUnlockList = {
        recyclerView?.suppressLayout(false)
      }
    )
  }

  private fun openStoryViewer(model: StoriesLandingItem.Model, preview: View, isFromInfoContextMenuAction: Boolean) {
    if (model.data.storyRecipient.isMyStory) {
      mainNavigationViewModel.onEvent(MainNavigationEvents.GoToDetail(MainDetailRoute.Stories.MyStories))
    } else if (model.data.primaryStory.messageRecord.isOutgoing && model.data.primaryStory.messageRecord.isFailed) {
      if (model.data.primaryStory.messageRecord.isIdentityMismatchFailure) {
        SafetyNumberBottomSheet
          .forOutgoingMessageRecord(requireContext(), model.data.primaryStory.messageRecord)
          .show(childFragmentManager)
      } else {
        StoryDialogs.resendStory(requireContext()) {
          lifecycleDisposable += viewModel.resend(model.data.primaryStory.messageRecord).subscribe()
        }
      }
    } else {
      val options = ActivityOptionsCompat.makeSceneTransitionAnimation(requireActivity(), preview, ViewCompat.getTransitionName(preview) ?: "")

      val record = model.data.primaryStory.messageRecord as MmsMessageRecord
      val blur = record.slideDeck.thumbnailSlide?.placeholderBlur
      val (text: StoryTextPostModel?, image: Uri?) = if (record.storyType.isTextStory) {
        StoryTextPostModel.parseFrom(record) to null
      } else {
        null to record.slideDeck.thumbnailSlide?.uri
      }

      startActivityIfAble(
        StoryViewerActivity.createIntent(
          context = requireContext(),
          storyViewerArgs = StoryViewerArgs(
            recipientId = model.data.storyRecipient.id,
            storyId = -1L,
            isInHiddenStoryMode = model.data.isHidden,
            storyThumbTextModel = text,
            storyThumbUri = image,
            storyThumbBlur = blur,
            recipientIds = viewModel.getRecipientIds(model.data.isHidden, model.data.storyViewState == StoryViewState.UNVIEWED),
            isFromInfoContextMenuAction = isFromInfoContextMenuAction,
            isJumpToUnviewed = model.data.storyViewState == StoryViewState.UNVIEWED
          )
        ),
        options.toBundle()
      )
    }
  }

  private fun handleDeleteStory(model: StoriesLandingItem.Model) {
    lifecycleDisposable += StoryContextMenu.delete(requireContext(), model.data.primaryStory.messageRecord).subscribe()
  }

  private fun handleHideStory(model: StoriesLandingItem.Model) {
    StoryDialogs.hideStory(requireContext(), model.data.storyRecipient.getShortDisplayName(requireContext())) {
      viewModel.setHideStory(model.data.storyRecipient, true).subscribe {
        mainNavigationViewModel.snackbarRegistry.emit(
          SnackbarState(
            message = getString(R.string.StoriesLandingFragment__story_hidden),
            hostKey = MainSnackbarHostKey.MainChrome
          )
        )
      }
    }
  }

  @Suppress("OVERRIDE_DEPRECATION")
  override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
    Permissions.onRequestPermissionsResult(this, requestCode, permissions, grantResults)
  }

  private fun startActivityIfAble(intent: Intent, options: Bundle? = null) {
    if (viewModel.isTransitioningToAnotherScreen) {
      return
    }

    viewModel.isTransitioningToAnotherScreen = true
    startActivity(intent, options)
  }
}
