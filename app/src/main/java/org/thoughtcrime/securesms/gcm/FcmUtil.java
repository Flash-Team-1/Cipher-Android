package org.thoughtcrime.securesms.gcm;

import android.content.Context;
import android.text.TextUtils;

import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;

import org.signal.core.util.logging.Log;

import java.util.Optional;
import java.util.concurrent.ExecutionException;

public final class FcmUtil {

  private static final String TAG = Log.tag(FcmUtil.class);

  /**
   * Retrieves the current FCM token. If one isn't available, it'll be generated.
   */
  @WorkerThread
  public static Optional<String> getToken(Context context) {
    String token = null;

    // Cipher Business: org.flash.cipher.business is not yet registered in
    // Firebase project cipher-898f2, so FCM init/token may fail. Never crash
    // for push: realtime/poll notifications still work while the app is alive;
    // killed-app push needs the Firebase console registration (see NOTES).
    try {
      // Must be called manually if running outside of main process
      FirebaseApp.initializeApp(context);
    } catch (Throwable e) {
      Log.w(TAG, "Firebase unavailable (Business package not registered?), skipping FCM token.", e);
      return Optional.empty();
    }

    try {
      token = Tasks.await(FirebaseMessaging.getInstance().getToken());
    } catch (InterruptedException e) {
      Log.w(TAG, "Was interrupted while waiting for the token.");
    } catch (ExecutionException e) {
      Log.w(TAG, "Failed to get the token.", e.getCause());
    } catch (Throwable e) {
      Log.w(TAG, "FCM token unavailable, continuing without push.", e);
    }

    return Optional.ofNullable(TextUtils.isEmpty(token) ? null : token);
  }
}
