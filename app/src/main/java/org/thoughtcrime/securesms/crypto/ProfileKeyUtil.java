package org.thoughtcrime.securesms.crypto;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.signal.core.util.logging.Log;
import org.signal.libsignal.zkgroup.InvalidInputException;
import org.signal.libsignal.zkgroup.profiles.ProfileKey;
import org.thoughtcrime.securesms.database.SignalDatabase;
import org.thoughtcrime.securesms.recipients.Recipient;
import org.signal.core.util.Base64;
import org.signal.core.util.Util;

import java.io.IOException;
import java.util.Locale;
import java.util.Optional;

public final class ProfileKeyUtil {

  private static final String TAG = Log.tag(ProfileKeyUtil.class);

  private ProfileKeyUtil() {
  }

  public static synchronized @NonNull ProfileKey getSelfProfileKey() {
    // Cipher (Supabase email) accounts have no Signal registration, so the
    // self recipient may have no profile key yet. Generate + persist one
    // instead of crashing with an NPE on a null byte[].
    ProfileKey existing = profileKeyOrNull(Recipient.self().getProfileKey());
    if (existing != null) {
      return existing;
    }
    ProfileKey created = createNew();
    try {
      SignalDatabase.recipients().setProfileKeyIfAbsent(Recipient.self().getId(), created);
      ProfileKey stored = profileKeyOrNull(Recipient.self().getProfileKey());
      if (stored != null) {
        return stored;
      }
    } catch (Exception e) {
      Log.w(TAG, "Could not persist generated self profile key", e);
    }
    return created;
  }

  public static @Nullable ProfileKey profileKeyOrNull(@Nullable byte[] profileKey) {
    if (profileKey != null) {
      try {
        return new ProfileKey(profileKey);
      } catch (InvalidInputException e) {
        Log.w(TAG, String.format(Locale.US, "Seen non-null profile key of wrong length %d", profileKey.length), e);
      }
    }

    return null;
  }

  public static @Nullable ProfileKey profileKeyOrNull(@Nullable String base64) {
    if (base64 == null) {
      return null;
    }

    byte[] decoded;
    try {
      decoded = Base64.decode(base64);
    } catch (IOException e) {
      Log.w(TAG, "Failed to decode profile key.");
      return null;
    }

    try {
      return new ProfileKey(decoded);
    } catch (InvalidInputException e) {
      Log.w(TAG, String.format(Locale.US, "Seen non-null profile key of wrong length %d", decoded.length), e);
      return null;
    }
  }

  public static @NonNull ProfileKey profileKeyOrThrow(@NonNull byte[] profileKey) {
    try {
      return new ProfileKey(profileKey);
    } catch (InvalidInputException e) {
      throw new AssertionError(e);
    }
  }

  public static @NonNull Optional<ProfileKey> profileKeyOptional(@Nullable byte[] profileKey) {
    return Optional.ofNullable(profileKeyOrNull(profileKey));
  }

  public static @NonNull Optional<ProfileKey> profileKeyOptionalOrThrow(@NonNull byte[] profileKey) {
    return Optional.of(profileKeyOrThrow(profileKey));
  }

  public static @NonNull ProfileKey createNew() {
    try {
      return new ProfileKey(Util.getSecretBytes(32));
    } catch (InvalidInputException e) {
      throw new AssertionError(e);
    }
  }
}
