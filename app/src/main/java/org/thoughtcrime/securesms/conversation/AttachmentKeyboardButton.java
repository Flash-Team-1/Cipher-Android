package org.thoughtcrime.securesms.conversation;

import androidx.annotation.DrawableRes;
import androidx.annotation.StringRes;

import org.thoughtcrime.securesms.R;

public enum AttachmentKeyboardButton {

  GALLERY(R.string.AttachmentKeyboard_gallery, R.drawable.symbol_album_tilt_24),
  FILE(R.string.AttachmentKeyboard_file, R.drawable.symbol_file_24),
  PAYMENT(R.string.AttachmentKeyboard_payment, org.signal.core.ui.R.drawable.symbol_payment_24),
  CONTACT(R.string.AttachmentKeyboard_contact, org.signal.core.ui.R.drawable.symbol_person_circle_24),
  LOCATION(R.string.AttachmentKeyboard_location, R.drawable.symbol_location_circle_24),
  POLL(R.string.AttachmentKeyboard_poll, R.drawable.symbol_poll_24),
  BUTTON(R.string.CipherAttachment__button, R.drawable.symbol_open_24),
  // Cipher Business: quick replies for the business owner, catalog for
  // a customer chatting with a business. Filtered in
  // AttachmentKeyboardFragment so ordinary chats never see them.
  QUICK_REPLY(R.string.CipherBusiness__quick_replies, org.signal.core.ui.R.drawable.symbol_chat_24),
  CATALOG(R.string.CipherBusiness__view_catalog, org.signal.core.ui.R.drawable.symbol_album_24);

  private final int titleRes;
  private final int iconRes;

  AttachmentKeyboardButton(@StringRes int titleRes, @DrawableRes int iconRes) {
    this.titleRes = titleRes;
    this.iconRes = iconRes;
  }

  public @StringRes int getTitleRes() {
    return titleRes;
  }

  public @DrawableRes int getIconRes() {
    return iconRes;
  }
}
