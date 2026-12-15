package org.thoughtcrime.securesms.jobmanager.impl;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import androidx.annotation.NonNull;

import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.jobmanager.ConstraintObserver;

public class NetworkConstraintObserver implements ConstraintObserver {

  private static final String REASON = Log.tag(NetworkConstraintObserver.class);

  private final Application application;

  public NetworkConstraintObserver(Application application) {
    this.application = application;
  }

  @Override
  public void register(@NonNull Notifier notifier) {
    // Modern network callback: CONNECTIVITY_ACTION is deprecated and is
    // not reliably delivered, so queued send jobs never learned the
    // internet came back. Notify on every available/capable network.
    try {
      ConnectivityManager connectivityManager =
          (ConnectivityManager) application.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (connectivityManager != null) {
        connectivityManager.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
          @Override
          public void onAvailable(@NonNull Network network) {
            notifyIfMet(notifier);
          }

          @Override
          public void onCapabilitiesChanged(@NonNull Network network,
                                            @NonNull NetworkCapabilities capabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
              notifyIfMet(notifier);
            }
          }
        });
      }
    } catch (Exception ignored) {
    }
    application.registerReceiver(new BroadcastReceiver() {
      @Override
      public void onReceive(Context context, Intent intent) {
        NetworkConstraint constraint = new NetworkConstraint.Factory(application).create();

        if (constraint.isMet()) {
          notifier.onConstraintMet(REASON);
        }
      }
    }, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
  }

  private void notifyIfMet(@NonNull Notifier notifier) {
    NetworkConstraint constraint = new NetworkConstraint.Factory(application).create();
    if (constraint.isMet()) {
      notifier.onConstraintMet(REASON);
    }
  }
}
