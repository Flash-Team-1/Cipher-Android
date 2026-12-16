package org.thoughtcrime.securesms.components.settings.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.navigation.NavDirections
import io.reactivex.rxjava3.subjects.PublishSubject
import io.reactivex.rxjava3.subjects.Subject
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.appsettings.routes.UsernameEditMode
import org.signal.core.ui.permissions.Permissions
import org.signal.core.util.getParcelableExtraCompat
import org.signal.core.util.logging.Log
import org.signal.donations.InAppPaymentType
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.NavGraphHostActivity
import org.thoughtcrime.securesms.components.settings.app.backups.local.usesOnDeviceBackupsScreen
import org.thoughtcrime.securesms.components.settings.app.subscription.GooglePayComponent
import org.thoughtcrime.securesms.components.settings.app.subscription.GooglePayRepository
import org.thoughtcrime.securesms.help.HelpFragment
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.util.navigation.safeNavigate

private const val START_ROUTE = "app.settings.args.START_ROUTE"
private const val NOTIFICATION_CATEGORY = "android.intent.category.NOTIFICATION_PREFERENCES"
internal const val EXTRA_PERFORM_ACTION_ON_CREATE = "extra_perform_action_on_create"

class AppSettingsActivity : NavGraphHostActivity(), GooglePayComponent {

  private val TAG = Log.tag(AppSettingsActivity::class)

  override val googlePayRepository: GooglePayRepository by lazy { GooglePayRepository(this) }
  override val googlePayResultPublisher: Subject<GooglePayComponent.GooglePayResult> = PublishSubject.create()

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    if (savedInstanceState == null && RemoteConfig.useAppSettingsNavigation) {
      openInNavigationActivity()
      return
    }

    super.onCreate(savedInstanceState, ready)

    val startingAction: NavDirections? = when (val appSettingsRoute: AppSettingsRoute? = resolveStartRoute()) {
      null, AppSettingsRoute.Empty -> null
      is AppSettingsRoute.BackupsRoute.Local -> {
        if (appSettingsRoute.usesOnDeviceBackupsScreen()) {
          AppSettingsFragmentDirections.actionDirectToLocalBackupsFragment()
            .setTriggerUpdateFlow(appSettingsRoute.triggerUpdateFlow)
        } else {
          AppSettingsFragmentDirections.actionDirectToBackupsPreferenceFragment()
        }
      }
      is AppSettingsRoute.HelpRoute.Help -> AppSettingsFragmentDirections.actionDirectToHelpFragment()
        .setStartCategoryIndex(appSettingsRoute.startCategoryIndex)
      AppSettingsRoute.DataAndStorageRoute.Proxy -> AppSettingsFragmentDirections.actionDirectToEditProxyFragment()
      AppSettingsRoute.NotificationsRoute.Notifications -> AppSettingsFragmentDirections.actionDirectToNotificationsSettingsFragment()
      AppSettingsRoute.ChangeNumberRoute.Start -> AppSettingsFragmentDirections.actionDirectToChangeNumberFragment()
      is AppSettingsRoute.DonationsRoute.Donations -> AppSettingsFragmentDirections.actionDirectToManageDonations().setDirectToCheckoutType(appSettingsRoute.directToCheckoutType)
      AppSettingsRoute.NotificationsRoute.MutedNotifications -> AppSettingsFragmentDirections.actionDirectToChatsSettingsFragment()
      AppSettingsRoute.NotificationsRoute.NotificationProfiles -> AppSettingsFragmentDirections.actionDirectToNotificationProfiles()
      is AppSettingsRoute.NotificationsRoute.EditProfile -> AppSettingsFragmentDirections.actionDirectToCreateNotificationProfiles()
      is AppSettingsRoute.NotificationsRoute.ProfileDetails -> AppSettingsFragmentDirections.actionDirectToNotificationProfileDetails(
        appSettingsRoute.profileId
      )

      AppSettingsRoute.PrivacyRoute.Privacy -> AppSettingsFragmentDirections.actionDirectToPrivacy()
      AppSettingsRoute.LinkDeviceRoute.LinkDevice -> AppSettingsFragmentDirections.actionDirectToDevices()
      AppSettingsRoute.UsernameLinkRoute.UsernameLink -> AppSettingsFragmentDirections.actionDirectToUsernameLinkSettings()
      is AppSettingsRoute.AccountRoute.Username -> AppSettingsFragmentDirections.actionDirectToUsernameRecovery()
      is AppSettingsRoute.BackupsRoute.Remote -> AppSettingsFragmentDirections.actionDirectToRemoteBackupsSettingsFragment().setForQuickRestore(appSettingsRoute.forQuickRestore)
      AppSettingsRoute.ChatFoldersRoute.ChatFolders -> AppSettingsFragmentDirections.actionDirectToChatFoldersFragment()
      is AppSettingsRoute.ChatFoldersRoute.CreateChatFolders -> AppSettingsFragmentDirections.actionDirectToCreateFoldersFragment(
        appSettingsRoute.folderId,
        appSettingsRoute.threadIds
      )

      AppSettingsRoute.ChatsRoute.Chats -> AppSettingsFragmentDirections.actionDirectToChatsSettingsFragment()
      is AppSettingsRoute.BackupsRoute.Backups -> AppSettingsFragmentDirections.actionDirectToBackupsSettingsFragment().setLaunchCheckoutFlow(appSettingsRoute.launchCheckoutFlow)
      AppSettingsRoute.Invite -> AppSettingsFragmentDirections.actionDirectToInviteFragment()
      AppSettingsRoute.DataAndStorageRoute.DataAndStorage -> AppSettingsFragmentDirections.actionDirectToDataAndStorageSettingsFragment()
      AppSettingsRoute.AccountRoute.Account -> if (SignalStore.account.isPrimaryDevice) {
        AppSettingsFragmentDirections.actionDirectToAccountSettingsFragment()
      } else {
        AppSettingsFragmentDirections.actionDirectToLinkedDeviceAccountSettingsFragment()
      }
      AppSettingsRoute.AppearanceRoute.Appearance -> AppSettingsFragmentDirections.actionDirectToAppearanceSettingsFragment()
      AppSettingsRoute.AppearanceRoute.AppIconSelection -> AppSettingsFragmentDirections.actionDirectToAppIconSelectionFragment()
      AppSettingsRoute.HelpRoute.Settings -> AppSettingsFragmentDirections.actionDirectToHelpSettingsFragment()
      AppSettingsRoute.HelpRoute.Licenses -> AppSettingsFragmentDirections.actionDirectToLicenseFragment()
      AppSettingsRoute.DataAndStorageRoute.Storage -> AppSettingsFragmentDirections.actionDirectToStoragePreferenceFragment()
      AppSettingsRoute.AppUpdates -> AppSettingsFragmentDirections.actionDirectToAppUpdatesFragment()
      AppSettingsRoute.DonationsRoute.Badges -> AppSettingsFragmentDirections.actionDirectToManageBadges()
      AppSettingsRoute.DonationsRoute.Featured -> AppSettingsFragmentDirections.actionDirectToManageBadges()
      AppSettingsRoute.DonationsRoute.Receipts -> AppSettingsFragmentDirections.actionDirectToDonationReceiptListFragment()
      AppSettingsRoute.PrivacyRoute.BlockedUsers -> AppSettingsFragmentDirections.actionDirectToBlockedUsersActivity()
      AppSettingsRoute.PrivacyRoute.HiddenContacts -> AppSettingsFragmentDirections.actionDirectToHiddenContactsFragment()
      AppSettingsRoute.PrivacyRoute.Advanced -> AppSettingsFragmentDirections.actionDirectToAdvancedPrivacySettingsFragment()
      AppSettingsRoute.PrivacyRoute.PhoneNumberPrivacy -> AppSettingsFragmentDirections.actionDirectToPhoneNumberPrivacySettingsFragment()
      AppSettingsRoute.PrivacyRoute.ScreenLock -> AppSettingsFragmentDirections.actionDirectToScreenLockSettingsFragment()
      AppSettingsRoute.PrivacyRoute.ExpiringMessages -> AppSettingsFragmentDirections.actionDirectToAppSettingsExpireTimer()
      is AppSettingsRoute.StoriesRoute.Privacy -> AppSettingsFragmentDirections.actionAppSettingsFragmentToStoryPrivacySettings(appSettingsRoute.titleId)
      AppSettingsRoute.Payments -> AppSettingsFragmentDirections.actionDirectToPaymentsActivity()
      else -> {
        // Deep links / future routes must never crash settings.
        Log.w(TAG, "Unsupported start location: ${appSettingsRoute.javaClass.name}")
        null
      }
    }

    intent = intent.putExtra(START_ROUTE, AppSettingsRoute.Empty)

    startingAction?.let { action ->
      // Direct-to-section navigation (e.g. cipher://badges/featured into
      // the nested manage_badges graph) must never crash the app. On any
      // failure fall back to the closest original parent screen.
      val navigated = runCatching { navController.safeNavigate(action) }.isSuccess
      if (navigated && resolveStartRoute() == AppSettingsRoute.DonationsRoute.Featured) {
        // Featured lives inside the nested manage_badges graph: enter the
        // graph first (above), then its internal action, exactly like the
        // original Badges overview -> Featured flow.
        runCatching {
          navController.safeNavigate(R.id.action_badgeManageFragment_to_featuredBadgeFragment)
        }
      }
      if (!navigated) {
        Log.w(TAG, "Direct settings navigation failed, falling back")
        runCatching {
          navController.safeNavigate(
            AppSettingsFragmentDirections.actionDirectToManageBadges())
        }
      }
    }

    recreateOnThemeChange()
    performActionOnCreate(savedInstanceState)
  }

  /**
   * Hands this launch to [AppSettingsNavigationActivity] before anything is drawn, for launches that still reach this
   * activity directly, such as the system's notification settings for the app or a notification posted before the
   * flag changed.
   */
  private fun openInNavigationActivity() {
    val navigationIntent = AppSettingsNavigationActivity.createIntent(this, resolveStartRoute() ?: AppSettingsRoute.Empty)
      .addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)

    if (!isExternalLaunch()) {
      intent.getStringExtra(EXTRA_PERFORM_ACTION_ON_CREATE)?.let { navigationIntent.putExtra(EXTRA_PERFORM_ACTION_ON_CREATE, it) }
    }

    startActivity(navigationIntent)
    finish()
    @Suppress("DEPRECATION")
    overridePendingTransition(0, 0)
  }

  /** The route this launch asked to open, or null to open on the settings home. */
  private fun resolveStartRoute(): AppSettingsRoute? {
    return when {
      intent?.categories?.contains(NOTIFICATION_CATEGORY) == true -> AppSettingsRoute.NotificationsRoute.Notifications
      isExternalLaunch() -> {
        Log.w(TAG, "Settings was launched by an external process. Ignoring starting route.")
        null
      }
      else -> intent?.getParcelableExtraCompat(START_ROUTE, AppSettingsRoute::class.java)
    }
  }

  private fun isExternalLaunch(): Boolean = Build.VERSION.SDK_INT >= 34 && getLaunchedFromUid() != Process.myUid()

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    finish()
    startActivity(intent)
  }

  override fun resolveNavGraphId(): Int = R.navigation.app_settings_with_change_number

  override fun resolveStartBundle(): Bundle? = null

  override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    Permissions.onRequestPermissionsResult(this, requestCode, permissions, grantResults)
  }

  @Suppress("DEPRECATION")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    googlePayResultPublisher.onNext(GooglePayComponent.GooglePayResult(requestCode, resultCode, data))
  }

  companion object {
    const val ACTION_CHANGE_NUMBER_SUCCESS = "action_change_number_success"

    const val REQUEST_CODE_UPGRADE_LOCAL_BACKUPS = 1205

    @JvmStatic
    @JvmOverloads
    fun home(context: Context, action: String? = null): Intent {
      return getIntentForStartLocation(context, AppSettingsRoute.Empty)
        .putExtra(EXTRA_PERFORM_ACTION_ON_CREATE, action)
    }

    @JvmStatic
    fun backups(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.BackupsRoute.Local())

    @JvmStatic
    fun help(context: Context, startCategoryIndex: Int = 0): Intent {
      return getIntentForStartLocation(context, AppSettingsRoute.HelpRoute.Help(startCategoryIndex = startCategoryIndex))
        .putExtra(HelpFragment.START_CATEGORY_INDEX, startCategoryIndex)
    }

    @JvmStatic
    fun proxy(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DataAndStorageRoute.Proxy)

    @JvmStatic
    fun notifications(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.NotificationsRoute.Notifications)

    @JvmStatic
    fun changeNumber(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.ChangeNumberRoute.Start)

    @JvmStatic
    fun account(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.AccountRoute.Account)

    @JvmStatic
    fun subscriptions(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DonationsRoute.Donations(directToCheckoutType = InAppPaymentType.RECURRING_DONATION))

    @JvmStatic
    fun boost(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DonationsRoute.Donations(directToCheckoutType = InAppPaymentType.ONE_TIME_DONATION))

    @JvmStatic
    fun manageSubscriptions(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DonationsRoute.Donations())

    fun manageStorage(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DataAndStorageRoute.Storage)

    @JvmStatic
    fun notificationProfiles(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.NotificationsRoute.NotificationProfiles)

    @JvmStatic
    fun createNotificationProfile(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.NotificationsRoute.EditProfile())

    @JvmStatic
    fun privacy(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.PrivacyRoute.Privacy)

    @JvmStatic
    fun notificationProfileDetails(context: Context, profileId: Long): Intent {
      return getIntentForStartLocation(context, AppSettingsRoute.NotificationsRoute.ProfileDetails(profileId = profileId))
    }

    @JvmStatic
    fun linkedDevices(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.LinkDeviceRoute.LinkDevice)

    @JvmStatic
    fun usernameLinkSettings(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.UsernameLinkRoute.UsernameLink)

    @JvmStatic
    fun usernameRecovery(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.AccountRoute.Username(mode = UsernameEditMode.RECOVERY))

    @JvmStatic
    @JvmOverloads
    fun remoteBackups(context: Context, forQuickRestore: Boolean = false): Intent = getIntentForStartLocation(context, AppSettingsRoute.BackupsRoute.Remote(forQuickRestore = forQuickRestore))

    @JvmStatic
    fun chats(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.ChatsRoute.Chats)

    @JvmStatic
    fun chatFolders(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.ChatFoldersRoute.ChatFolders)

    @JvmStatic
    fun createChatFolder(context: Context, id: Long = -1, threadIds: LongArray?): Intent {
      return getIntentForStartLocation(
        context,
        AppSettingsRoute.ChatFoldersRoute.CreateChatFolders(
          folderId = id,
          threadIds = threadIds ?: longArrayOf()
        )
      )
    }

    @JvmStatic
    @JvmOverloads
    fun backupsSettings(context: Context, launchCheckoutFlow: Boolean = false): Intent = getIntentForStartLocation(context, AppSettingsRoute.BackupsRoute.Backups(launchCheckoutFlow = launchCheckoutFlow))

    @JvmStatic
    fun invite(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.Invite)

    @JvmStatic
    fun upgradeLocalBackups(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.BackupsRoute.Local(triggerUpdateFlow = true))

    @JvmStatic
    fun appearance(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.AppearanceRoute.Appearance)

    @JvmStatic
    fun appIcon(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.AppearanceRoute.AppIconSelection)

    @JvmStatic
    fun helpSettings(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.HelpRoute.Settings)

    @JvmStatic
    fun licenses(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.HelpRoute.Licenses)

    @JvmStatic
    fun dataAndStorage(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DataAndStorageRoute.DataAndStorage)

    @JvmStatic
    fun appUpdates(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.AppUpdates)

    @JvmStatic
    fun badges(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DonationsRoute.Badges)

    @JvmStatic
    fun featuredBadge(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DonationsRoute.Featured)

    @JvmStatic
    fun donationReceipts(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.DonationsRoute.Receipts)

    @JvmStatic
    fun storiesPrivacy(context: Context): Intent =
      getIntentForStartLocation(context, AppSettingsRoute.StoriesRoute.Privacy(titleId = R.string.preferences__stories))

    @JvmStatic
    fun privacyBlocked(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.PrivacyRoute.BlockedUsers)

    @JvmStatic
    fun privacyHidden(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.PrivacyRoute.HiddenContacts)

    @JvmStatic
    fun privacyAdvanced(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.PrivacyRoute.Advanced)

    @JvmStatic
    fun privacyPhoneNumber(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.PrivacyRoute.PhoneNumberPrivacy)

    @JvmStatic
    fun privacyScreenLock(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.PrivacyRoute.ScreenLock)

    @JvmStatic
    fun privacyDisappearing(context: Context): Intent = getIntentForStartLocation(context, AppSettingsRoute.PrivacyRoute.ExpiringMessages)

    private fun getIntentForStartLocation(context: Context, startRoute: AppSettingsRoute): Intent {
      if (RemoteConfig.useAppSettingsNavigation) {
        return AppSettingsNavigationActivity.createIntent(context, startRoute)
      }

      return Intent(context, AppSettingsActivity::class.java)
        .putExtra(ARG_NAV_GRAPH, R.navigation.app_settings_with_change_number)
        .putExtra(START_ROUTE, startRoute)
    }
  }
}
