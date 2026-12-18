package org.thoughtcrime.securesms.notifications;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.annotation.NonNull;

import java.util.stream.Collectors;

import org.signal.core.models.recipients.RecipientId;
import org.signal.core.util.concurrent.SignalExecutors;
import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.database.CallTable;
import org.thoughtcrime.securesms.database.MessageTable.ExpirationInfo;
import org.thoughtcrime.securesms.database.MessageTable.MarkedMessageInfo;
import org.thoughtcrime.securesms.database.MessageTable.SyncMessageId;
import org.thoughtcrime.securesms.database.SignalDatabase;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.jobs.CallLogEventSendJob;
import org.thoughtcrime.securesms.jobs.MultiDeviceReadUpdateJob;
import org.thoughtcrime.securesms.jobs.SendReadReceiptJob;
import org.thoughtcrime.securesms.notifications.v2.ConversationId;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

public class MarkReadReceiver extends BroadcastReceiver {

  private static final String TAG                   = Log.tag(MarkReadReceiver.class);
  public static final  String CLEAR_ACTION          = "org.thoughtcrime.securesms.notifications.CLEAR";
  public static final  String THREADS_EXTRA         = "threads";
  public static final  String NOTIFICATION_ID_EXTRA = "notification_id";

  // Cipher notification actions. Cipher messages bypass the original
  // MessageNotifier state, so their Mark as read / Mute actions arrive
  // here as explicit intents (this receiver is already registered in the
  // manifest, exported=false) and are handled by CipherBackend, which
  // also sends the Cipher server read receipts / sets the original
  // recipient mute flag.
  public static final  String CIPHER_MARK_READ_ACTION   = "org.thoughtcrime.securesms.notifications.CIPHER_MARK_READ";
  public static final  String CIPHER_MUTE_ACTION        = "org.thoughtcrime.securesms.notifications.CIPHER_MUTE";
  public static final  String CIPHER_THREAD_ID_EXTRA    = "cipher_thread_id";
  public static final  String CIPHER_RECIPIENT_ID_EXTRA = "cipher_recipient_id";

  @SuppressLint("StaticFieldLeak")
  @Override
  public void onReceive(final Context context, Intent intent) {
    if (CIPHER_MARK_READ_ACTION.equals(intent.getAction()) ||
        CIPHER_MUTE_ACTION.equals(intent.getAction())) {
      long        threadId       = intent.getLongExtra(CIPHER_THREAD_ID_EXTRA, -1L);
      RecipientId recipientId    = intent.getParcelableExtra(CIPHER_RECIPIENT_ID_EXTRA);
      int         notificationId = intent.getIntExtra(NOTIFICATION_ID_EXTRA, -1);
      if (threadId < 0) return;
      if (CIPHER_MARK_READ_ACTION.equals(intent.getAction())) {
        org.thoughtcrime.securesms.supabase.CipherBackend
            .handleNotificationMarkRead(context, threadId, recipientId, notificationId);
      } else {
        org.thoughtcrime.securesms.supabase.CipherBackend
            .handleNotificationMute(context, threadId, recipientId, notificationId);
      }
      return;
    }

    if (!CLEAR_ACTION.equals(intent.getAction()))
      return;

    final ArrayList<ConversationId> threads = intent.getParcelableArrayListExtra(THREADS_EXTRA);

    if (threads != null) {
      MessageNotifier notifier = AppDependencies.getMessageNotifier();
      for (ConversationId thread : threads) {
        notifier.removeStickyThread(thread);
      }

      int notificationId = intent.getIntExtra(NOTIFICATION_ID_EXTRA, -1);

      PendingResult finisher = goAsync();
      SignalExecutors.BOUNDED.execute(() -> {
        NotificationCancellationHelper.cancel(context, notificationId);

        List<MarkedMessageInfo> messageIdsCollection = new LinkedList<>();

        for (ConversationId thread : threads) {
          Log.i(TAG, "Marking as read: " + thread);
          List<MarkedMessageInfo> messageIds = SignalDatabase.threads().setRead(thread);
          messageIdsCollection.addAll(messageIds);
        }

        process(messageIdsCollection);
        processCallEvents(threads, System.currentTimeMillis());

        AppDependencies.getMessageNotifier().updateNotification(context);
        finisher.finish();
      });
    }
  }

  public static void process(@NonNull List<MarkedMessageInfo> markedReadMessages) {
    if (markedReadMessages.isEmpty()) return;

    List<SyncMessageId>  syncMessageIds = markedReadMessages.stream()
                                                            .map(MarkedMessageInfo::getSyncMessageId)
                                                            .collect(Collectors.toList());
    List<ExpirationInfo> expirationInfo = markedReadMessages.stream()
                                                            .map(MarkedMessageInfo::getExpirationInfo)
                                                            .filter(info -> info.getExpiresIn() > 0 && info.getExpireStarted() <= 0)
                                                            .collect(Collectors.toList());

    scheduleDeletion(expirationInfo);

    MultiDeviceReadUpdateJob.enqueue(syncMessageIds);

    Map<Long, List<MarkedMessageInfo>> threadToInfo = markedReadMessages.stream()
                                                                        .collect(Collectors.groupingBy(MarkedMessageInfo::getThreadId));

    threadToInfo.entrySet().stream().forEach(threadToInfoEntry -> {
      Map<RecipientId, List<MarkedMessageInfo>> recipientIdToInfo = threadToInfoEntry.getValue().stream()
                                                                                     .map(info -> info)
                                                                                     .collect(Collectors.groupingBy(info -> info.getSyncMessageId().getRecipientId()));

      recipientIdToInfo.entrySet().stream().forEach(entry -> {
        long                    threadId    = threadToInfoEntry.getKey();
        RecipientId             recipientId = entry.getKey();
        List<MarkedMessageInfo> infos       = entry.getValue();

        SendReadReceiptJob.enqueue(threadId, recipientId, infos);
      });
    });
  }

  public static void processCallEvents(@NonNull List<ConversationId> threads, long timestamp) {
    List<RecipientId> peers = SignalDatabase.threads().getRecipientIdsForThreadIds(threads.stream()
                                                                                          .filter(it -> it.getGroupStoryId() == null)
                                                                                          .map(ConversationId::getThreadId)
                                                                                          .collect(Collectors.toList()));

    for (RecipientId peer : peers) {
      CallTable.Call lastCallInThread = SignalDatabase.calls().markAllCallEventsWithPeerBeforeTimestampRead(peer, timestamp, System.currentTimeMillis());
      if (lastCallInThread != null) {
        CallLogEventSendJob job = CallLogEventSendJob.forMarkedAsReadInConversation(lastCallInThread);
        if (job != null) {
          AppDependencies.getJobManager().add(job);
        }
      }
    }
  }

  private static void scheduleDeletion(@NonNull List<ExpirationInfo> expirationInfo) {
    if (expirationInfo.size() > 0) {
      long now = System.currentTimeMillis();
      SignalDatabase.messages().markExpireStarted(expirationInfo.stream().map(info -> new kotlin.Pair<>(info.getId(), now)).collect(Collectors.toList()));

      AppDependencies.getExpiringMessageManager()
                     .scheduleDeletion(expirationInfo.stream().map(info -> info.copy(info.getId(), info.getExpiresIn(), now, info.isMms())).collect(Collectors.toList()));
    }
  }
}
