package org.thoughtcrime.securesms.deeplinks

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.signal.donations.InAppPaymentType
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.components.settings.app.subscription.donate.CheckoutFlowActivity
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.blocked.BlockedUsersActivity
import org.thoughtcrime.securesms.channels.ChannelsActivity
import org.thoughtcrime.securesms.main.MainListRoute
import org.thoughtcrime.securesms.payments.preferences.PaymentsActivity
import org.thoughtcrime.securesms.profiles.manage.EditProfileActivity
import org.thoughtcrime.securesms.supabase.CipherBackend
import org.thoughtcrime.securesms.wallpaper.ChatWallpaperActivity

/**
 * Whitelist router for cipher:// section links. Every destination is an
 * existing original screen; nothing here creates UI. Existing payload links
 * (cipher://group/#…, cipher://me/#eu/…, cipher://addstickers…) keep their
 * original handlers and return false here.
 */
object CipherDeepLinks {

  @JvmStatic
  fun handle(context: Context, uri: Uri?): Boolean {
    if (uri == null) return false
    // HTTPS deep-link domain (flash.deltadev.me/group, /u, /channel,
    // /profile): normalise to the cipher scheme form and re-enter
    // through the app's own handlers, so a tapped HTTPS app link
    // lands on the same original screens as the cipher link. The
    // group payload stays in the fragment, on-device only.
    if (uri.scheme.equals("https", ignoreCase = true) &&
      uri.host.equals("flash.deltadev.me", ignoreCase = true)
    ) {
      val segments = uri.pathSegments.map { it.lowercase() }
      val target = when {
        segments == listOf("group") && !uri.fragment.isNullOrBlank() ->
          "cipher://group/#" + uri.fragment
        segments.size == 2 && segments[0] == "channel" ->
          "cipher://channel/" + uri.pathSegments[1]
        segments.size == 2 && (segments[0] == "u" || segments[0] == "profile") ->
          "cipher://u/" + uri.pathSegments[1]
        else -> null
      } ?: return false
      return runCatching {
        context.startActivity(
          Intent(Intent.ACTION_VIEW, Uri.parse(target))
            .setPackage(context.packageName)
        )
        true
      }.getOrDefault(false)
    }
    if (!uri.scheme.equals("cipher", ignoreCase = true)) return false
    val host = uri.host?.lowercase() ?: return false
    val path = uri.pathSegments.map { it.lowercase() }
    val route = (listOf(host) + path).joinToString("/")

    if (host == "u" && path.size == 1) {
      openUser(context, path[0])
      return true
    }

    // Channel invite link. ChannelsActivity re-checks accepted beta
    // from the server and finishes for anyone else, and every channel
    // RPC re-checks server-side, so routing the link here exposes
    // nothing to non-beta users.
    if (host == "channel" && path.size == 1 && path[0].isNotBlank()) {
      val started = runCatching {
        context.startActivity(ChannelsActivity.createIntent(context, path[0]))
      }.isSuccess
      if (!started) {
        runCatching {
          context.startActivity(
            MainActivity.clearTopAndOpenTab(context, MainListRoute.Chats))
        }
      }
      return true
    }

    val intent: Intent? = when (route) {
      "chats" -> MainActivity.clearTopAndOpenTab(context, MainListRoute.Chats)
      "archive", "archived" -> MainActivity.clearTopAndOpenTab(context, MainListRoute.Archive)
      "calls" -> MainActivity.clearTopAndOpenTab(context, MainListRoute.Calls)
      "stories" -> MainActivity.clearTopAndOpenTab(context, MainListRoute.Stories)
      "settings" -> AppSettingsActivity.home(context)
      "settings/account" -> AppSettingsActivity.account(context)
      "settings/appearance" -> AppSettingsActivity.appearance(context)
      "settings/wallpaper" -> ChatWallpaperActivity.createIntent(context)
      "settings/app-icon" -> AppSettingsActivity.appIcon(context)
      "settings/chats" -> AppSettingsActivity.chats(context)
      "settings/chat-folders" -> AppSettingsActivity.chatFolders(context)
      "settings/stories" -> AppSettingsActivity.storiesPrivacy(context)
      "settings/notifications" -> AppSettingsActivity.notifications(context)
      "settings/notification-profiles" -> AppSettingsActivity.notificationProfiles(context)
      "settings/privacy" -> AppSettingsActivity.privacy(context)
      "settings/privacy/blocked" -> Intent(context, BlockedUsersActivity::class.java)
      "settings/privacy/hidden" -> AppSettingsActivity.privacyHidden(context)
      "settings/privacy/advanced" -> AppSettingsActivity.privacyAdvanced(context)
      "settings/privacy/phone-number" -> AppSettingsActivity.privacyPhoneNumber(context)
      "settings/privacy/screen-lock" -> AppSettingsActivity.privacyScreenLock(context)
      "settings/privacy/disappearing" -> AppSettingsActivity.privacyDisappearing(context)
      "settings/data" -> AppSettingsActivity.dataAndStorage(context)
      "settings/storage" -> AppSettingsActivity.manageStorage(context)
      "settings/proxy" -> AppSettingsActivity.proxy(context)
      "settings/backup" -> AppSettingsActivity.backupsSettings(context)
      "settings/backup/remote" -> if (SignalStore.backup.areBackupsEnabled) {
        AppSettingsActivity.remoteBackups(context)
      } else {
        AppSettingsActivity.backupsSettings(context, launchCheckoutFlow = true)
      }
      "settings/backup/local" -> AppSettingsActivity.backups(context)
      "settings/devices", "settings/linked-devices" -> AppSettingsActivity.linkedDevices(context)
      "settings/help", "help", "about", "settings/about" -> AppSettingsActivity.helpSettings(context)
      "settings/help/contact", "support", "settings/support" -> AppSettingsActivity.help(context)
      "settings/help/licenses", "settings/licenses" -> AppSettingsActivity.licenses(context)
      "settings/invite", "invite" -> AppSettingsActivity.invite(context)
      "settings/updates" -> AppSettingsActivity.appUpdates(context)
      "settings/payments" -> Intent(context, PaymentsActivity::class.java)
      "settings/donations", "donate", "settings/donate" -> AppSettingsActivity.manageSubscriptions(context)
      "donate/boost" -> AppSettingsActivity.boost(context)
      "donate/monthly" -> AppSettingsActivity.subscriptions(context)
      "gift-badge" -> CheckoutFlowActivity.createIntent(context, InAppPaymentType.ONE_TIME_GIFT)
      "badges", "settings/badges" -> AppSettingsActivity.badges(context)
      "badges/featured", "settings/badges/featured" -> AppSettingsActivity.featuredBadge(context)
      "badges/receipts", "settings/donations/receipts" -> AppSettingsActivity.donationReceipts(context)
      "profile", "settings/profile" -> EditProfileActivity.getIntent(context)
      "username", "settings/username" -> EditProfileActivity.getIntentForUsernameEdit(context)
      "qr", "username-link", "settings/qr", "settings/username-link" -> AppSettingsActivity.usernameLinkSettings(context)
      else -> null
    } ?: run {
      // Unknown cipher:// links must never crash (e.g. tapped in message
      // text with no manifest filter). Consume them safely, except the
      // payload hosts that keep their original handlers.
      // "notification" is exempt too: pre-8.38.8 Cipher notifications
      // still sitting in the shade carry a cipher://notification/...
      // data URI on their conversation intent; consuming it here
      // would swallow the recipient/thread extras and land the tap
      // on home instead of the exact chat.
      return host !in setOf("group", "me", "addstickers", "notification")
    }

    // A deep link must never crash the app: any destination failure
    // falls back to the original settings home, then to chats.
    val started = runCatching { context.startActivity(intent) }.isSuccess
    if (!started) {
      runCatching { context.startActivity(AppSettingsActivity.home(context)) }
        .onFailure {
          runCatching {
            context.startActivity(
              MainActivity.clearTopAndOpenTab(context, MainListRoute.Chats))
          }
        }
    }
    return true
  }

  /** cipher://u/<username> — resolve on the Cipher server, open the direct chat. */
  private fun openUser(context: Context, rawUsername: String) {
    val username = rawUsername.removePrefix("@").trim()
    if (!username.matches(Regex("[A-Za-z0-9_.]{1,64}"))) {
      Toast.makeText(context, R.string.CipherDeepLink__user_not_found, Toast.LENGTH_LONG).show()
      return
    }
    val appContext = context.applicationContext
    CoroutineScope(Dispatchers.Main).launch {
      val opened = runCatching {
        val recipientId = CipherBackend.resolveUsernameRecipient(appContext, username)
        recipientId != null && CipherBackend.openDirectForRecipient(context, recipientId)
      }.getOrDefault(false)
      if (!opened) {
        Toast.makeText(context, R.string.CipherDeepLink__user_not_found, Toast.LENGTH_LONG).show()
      }
    }
  }
}
