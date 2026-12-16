package org.thoughtcrime.securesms.profiles.edit;

import android.animation.Animator;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.ImageButton;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Spanned;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.widget.EditText;
import android.widget.TextView;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewAnimationUtils;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.Navigation;

import com.airbnb.lottie.SimpleColorFilter;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;

import org.signal.core.models.media.Media;
import org.signal.core.ui.logging.LoggingFragment;
import org.signal.core.util.EditTextUtil;
import org.signal.core.util.StreamUtil;
import org.signal.core.util.StringUtil;
import org.signal.core.util.concurrent.SimpleTask;
import org.signal.core.util.logging.Log;
import org.signal.remoteconfig.RemoteConfig;
import org.thoughtcrime.securesms.R;
import org.thoughtcrime.securesms.avatar.Avatars;
import org.thoughtcrime.securesms.avatar.picker.AvatarPickerFragment;
import org.thoughtcrime.securesms.databinding.CreateProfileFragmentBinding;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.thoughtcrime.securesms.groups.GroupId;
import org.thoughtcrime.securesms.groups.v2.CipherGroupDescriptionFormatting;
import org.thoughtcrime.securesms.supabase.CipherBackend;
import org.signal.storage.keyvalue.PhoneNumberPrivacyValues;
import org.thoughtcrime.securesms.keyvalue.SignalStore;
import org.thoughtcrime.securesms.profiles.edit.pnp.WhoCanFindMeByPhoneNumberFragment;
import org.thoughtcrime.securesms.profiles.ProfileName;
import org.thoughtcrime.securesms.util.CommunicationActions;
import org.thoughtcrime.securesms.util.SystemWindowInsetsSetter;
import org.signal.core.ui.util.ViewUtil;
import org.thoughtcrime.securesms.util.navigation.SafeNavigation;
import org.thoughtcrime.securesms.util.text.AfterTextChanged;

import java.io.IOException;
import java.io.InputStream;

import static org.thoughtcrime.securesms.profiles.edit.CreateProfileActivity.EXCLUDE_SYSTEM;
import static org.thoughtcrime.securesms.profiles.edit.CreateProfileActivity.GROUP_ID;
import static org.thoughtcrime.securesms.profiles.edit.CreateProfileActivity.IS_DESCRIPTION_FOCUSED;
import static org.thoughtcrime.securesms.profiles.edit.CreateProfileActivity.NEXT_BUTTON_TEXT;
import static org.thoughtcrime.securesms.profiles.edit.CreateProfileActivity.NEXT_INTENT;
import static org.thoughtcrime.securesms.profiles.edit.CreateProfileActivity.SHOW_TOOLBAR;

/**
 * Used for profile creation during registration.
 */
public class CreateProfileFragment extends LoggingFragment {

  private static final String TAG                    = Log.tag(CreateProfileFragment.class);
  // WhatsApp-style limits, counted in Unicode code points (letters,
  // spaces and emoji all count), enforced again on the Cipher server.
  private static final int    MAX_DESCRIPTION_CHARACTERS = CipherGroupDescriptionFormatting.MAX_DESCRIPTION_CHARACTERS;
  private static final int    MAX_GROUP_NAME_CHARACTERS  = CipherGroupDescriptionFormatting.MAX_GROUP_NAME_CHARACTERS;
  private static final int    NAME_MAX_GLYPHS        = 26;

  private Intent nextIntent;

  private EditProfileViewModel         viewModel;
  private CreateProfileFragmentBinding binding;

  private Controller controller;
  private GroupId    editingGroupId;
  private boolean    descriptionFormattingApplied;

  @Override
  public void onAttach(@NonNull Context context) {
    super.onAttach(context);

    if (context instanceof Controller) {
      controller = (Controller) context;
    } else {
      throw new IllegalStateException("Context must subclass Controller");
    }
  }

  @Override
  public @Nullable View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
    binding = CreateProfileFragmentBinding.inflate(inflater, container, false);
    return binding.getRoot();
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    SystemWindowInsetsSetter.attach(binding.container, getViewLifecycleOwner(), SystemWindowInsetsSetter.SAFE_AREA_WITH_KEYBOARD);

    GroupId groupId = GroupId.parseNullableOrThrow(requireArguments().getString(GROUP_ID, null));
    this.editingGroupId = groupId;

    initializeViewModel(requireArguments().getBoolean(EXCLUDE_SYSTEM, false), groupId, savedInstanceState != null);
    initializeResources(groupId);
    initializeProfileAvatar();
    initializeProfileName();

    getParentFragmentManager().setFragmentResultListener(AvatarPickerFragment.REQUEST_KEY_SELECT_AVATAR, getViewLifecycleOwner(), (key, bundle) -> {
      if (bundle.getBoolean(AvatarPickerFragment.SELECT_AVATAR_CLEAR)) {
        viewModel.setAvatarMedia(null);
        viewModel.setAvatar(null);
        binding.avatar.setImageDrawable(null);
      } else {
        Media media = bundle.getParcelable(AvatarPickerFragment.SELECT_AVATAR_MEDIA);
        handleMediaFromResult(media);
      }
    });
  }

  @Override
  public void onDestroyView() {
    super.onDestroyView();
    binding = null;
  }

  private void handleMediaFromResult(@NonNull Media media) {
    SimpleTask.run(() -> {
      try {
        InputStream stream = AppDependencies.getBlobs().getStream(requireContext(), media.getUri());

        return StreamUtil.readFully(stream);
      } catch (IOException ioException) {
        Log.w(TAG, ioException);
        return null;
      }
    },
    (avatarBytes) -> {
      if (avatarBytes != null) {
        viewModel.setAvatarMedia(media);
        viewModel.setAvatar(avatarBytes);
        Glide.with(CreateProfileFragment.this)
                .load(avatarBytes)
                .skipMemoryCache(true)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .circleCrop()
                .into(binding.avatar);
      } else {
        Toast.makeText(requireActivity(), R.string.CreateProfileActivity_error_setting_profile_photo, Toast.LENGTH_LONG).show();
      }
    });
  }

  private void initializeViewModel(boolean excludeSystem, @Nullable GroupId groupId, boolean hasSavedInstanceState) {
    EditProfileRepository repository;

    if (groupId != null) {
      repository = new EditGroupProfileRepository(requireContext(), groupId);
    } else {
      repository = new EditSelfProfileRepository(requireContext(), excludeSystem);
    }

    EditProfileViewModel.Factory factory = new EditProfileViewModel.Factory(repository, hasSavedInstanceState, groupId);

    viewModel = new ViewModelProvider(requireActivity(), factory).get(EditProfileViewModel.class);
  }

  private void initializeResources(@Nullable GroupId groupId) {
    Bundle  arguments      = requireArguments();
    boolean isEditingGroup = groupId != null;

    this.nextIntent = arguments.getParcelable(NEXT_INTENT);
    boolean isDescriptionFocused = arguments.getBoolean(IS_DESCRIPTION_FOCUSED);

    binding.avatar.setOnClickListener(v -> startAvatarSelection());
    binding.mmsGroupHint.setVisibility(isEditingGroup && groupId.isMms() ? View.VISIBLE : View.GONE);

    if (isEditingGroup) {
      binding.givenName.setFilters(new InputFilter[] {
        CipherGroupDescriptionFormatting.codePointLimitFilter(MAX_GROUP_NAME_CHARACTERS)
      });
      binding.profileDescriptionText.setVisibility(View.GONE);
      binding.whoCanFindMeContainer.setVisibility(View.GONE);
      binding.givenName.addTextChangedListener(new AfterTextChanged(s -> viewModel.setGivenName(s.toString())));
      binding.givenNameWrapper.setHint(R.string.EditProfileFragment__group_name);
      if (!isDescriptionFocused) {
        binding.givenName.requestFocus();
      }
      binding.toolbar.setTitle(R.string.EditProfileFragment__edit_group);
      binding.namePreview.setVisibility(View.GONE);

      if (groupId.isV2()) {
        binding.familyName.setFilters(new InputFilter[] {
          CipherGroupDescriptionFormatting.codePointLimitFilter(MAX_DESCRIPTION_CHARACTERS)
        });
        binding.familyName.addTextChangedListener(new AfterTextChanged(s -> {
          viewModel.setFamilyName(s.toString());
          updateDescriptionCounter(s);
          updateFormattingToolbarState();
        }));
        initializeDescriptionFormattingToolbar();
        binding.familyNameWrapper.setHint(R.string.EditProfileFragment__group_description);
        if (isDescriptionFocused) {
          binding.familyName.requestFocus();
        }
        binding.familyName.setSingleLine(false);
        binding.familyName.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        // Comfortable multiline editor: room to read/write a long
        // formatted description, text starts at the top.
        float density = getResources().getDisplayMetrics().density;
        binding.familyName.setMinHeight((int) (112 * density));
        binding.familyName.setMaxHeight((int) (240 * density));
        binding.familyName.setGravity(Gravity.TOP | Gravity.START);
        binding.familyName.setLineSpacing(4 * density, 1.12f);
        binding.familyName.setVerticalScrollBarEnabled(true);
        binding.familyName.setPadding((int) (16 * density), (int) (28 * density),
                                      (int) (16 * density), (int) (14 * density));

        binding.groupDescriptionText.setLearnMoreVisible(false);
        binding.groupDescriptionText.setText(R.string.CreateProfileActivity_group_descriptions_will_be_visible_to_members_of_this_group_and_people_who_have_been_invited);
      } else {
        binding.familyNameWrapper.setVisibility(View.GONE);
        binding.familyName.setEnabled(false);
        binding.groupDescriptionText.setVisibility(View.GONE);
      }
      binding.avatarPlaceholder.setImageResource(R.drawable.ic_group_outline_40);
    } else {
      EditTextUtil.addGraphemeClusterLimitFilter(binding.givenName, NAME_MAX_GLYPHS);
      EditTextUtil.addGraphemeClusterLimitFilter(binding.familyName, NAME_MAX_GLYPHS);
      binding.givenName.addTextChangedListener(new AfterTextChanged(s -> {
                                                                        trimFieldToMaxByteLength(s, ProfileName.MAX_PART_LENGTH);
                                                                        viewModel.setGivenName(s.toString());
                                                                      }));
      binding.familyName.addTextChangedListener(new AfterTextChanged(s -> {
                                                                         trimFieldToMaxByteLength(s, ProfileName.MAX_PART_LENGTH);
                                                                         viewModel.setFamilyName(s.toString());
                                                                       }));
      binding.groupDescriptionText.setVisibility(View.GONE);
      binding.profileDescriptionText.setLearnMoreVisible(true);
      binding.profileDescriptionText.setLinkColor(ContextCompat.getColor(requireContext(), org.signal.core.ui.R.color.signal_colorPrimary));
      binding.profileDescriptionText.setOnLinkClickListener(v -> CommunicationActions.openBrowserLink(requireContext(), getString(R.string.EditProfileFragment__support_link)));

      if (SignalStore.account().isPhoneNumberless()) {
        binding.whoCanFindMeContainer.setVisibility(View.GONE);
      } else {
        getParentFragmentManager().setFragmentResultListener(WhoCanFindMeByPhoneNumberFragment.REQUEST_KEY, getViewLifecycleOwner(), (requestKey, result) -> {
          if (WhoCanFindMeByPhoneNumberFragment.REQUEST_KEY.equals(requestKey)) {
            presentWhoCanFindMeDescription(SignalStore.phoneNumberPrivacy().getPhoneNumberDiscoverabilityMode());
          }
        });

        binding.whoCanFindMeContainer.setVisibility(View.VISIBLE);
        binding.whoCanFindMeContainer.setOnClickListener(v -> SafeNavigation.safeNavigate(Navigation.findNavController(v), CreateProfileFragmentDirections.actionCreateProfileFragmentToPhoneNumberPrivacy()));
        presentWhoCanFindMeDescription(SignalStore.phoneNumberPrivacy().getPhoneNumberDiscoverabilityMode());
      }
    }

    binding.finishButton.setOnClickListener(v -> {
      binding.finishButton.setSpinning();
      handleUpload();
    });

    binding.finishButton.setText(arguments.getInt(NEXT_BUTTON_TEXT, R.string.CreateProfileActivity_next));

    if (arguments.getBoolean(SHOW_TOOLBAR, true)) {
      binding.toolbar.setVisibility(View.VISIBLE);
      binding.toolbar.setNavigationOnClickListener(v -> requireActivity().finish());
      binding.title.setVisibility(View.GONE);
    }
  }

  private void initializeProfileName() {
    viewModel.isFormValid().observe(getViewLifecycleOwner(), isValid -> {
      binding.finishButton.setEnabled(isValid);
      binding.finishButton.setAlpha(isValid ? 1f : 0.5f);
    });

    viewModel.givenName().observe(getViewLifecycleOwner(), givenName -> updateFieldIfNeeded(binding.givenName, givenName));

    viewModel.familyName().observe(getViewLifecycleOwner(), familyName -> {
      updateFieldIfNeeded(binding.familyName, familyName);
      if (viewModel.isGroup()) {
        applyStoredDescriptionFormatting();
      }
    });

    viewModel.profileName().observe(getViewLifecycleOwner(), profileName -> binding.namePreview.setText(profileName.toString()));
  }

  private void initializeProfileAvatar() {
    viewModel.avatar().observe(getViewLifecycleOwner(), bytes -> {
      if (bytes == null) {
        Glide.with(this).clear(binding.avatar);
        return;
      }

      Glide.with(this)
              .load(bytes)
              .circleCrop()
              .into(binding.avatar);
    });

    viewModel.avatarColor().observe(getViewLifecycleOwner(), avatarColor -> {
      Avatars.ForegroundColor foregroundColor = Avatars.getForegroundColor(avatarColor);

      binding.avatarPlaceholder.getDrawable().setColorFilter(new SimpleColorFilter(foregroundColor.getColorInt()));
      binding.avatarBackground.getDrawable().setColorFilter(new SimpleColorFilter(avatarColor.colorInt()));
    });
  }

  private static void updateFieldIfNeeded(@NonNull EditText field, @NonNull String value) {
    String fieldTrimmed = field.getText().toString().trim();
    String valueTrimmed = value.trim();

    if (!fieldTrimmed.equals(valueTrimmed)) {
      boolean setSelectionToEnd = field.getText().length() == 0;

      field.setText(value);

      if (setSelectionToEnd) {
        field.setSelection(field.getText().length());
      }
    }
  }

  private void presentWhoCanFindMeDescription(PhoneNumberPrivacyValues.PhoneNumberDiscoverabilityMode phoneNumberListingMode) {
    switch (phoneNumberListingMode) {
      case DISCOVERABLE:
      case UNDECIDED:
        binding.whoCanFindMeIcon.setImageResource(R.drawable.symbol_group_24);
        binding.whoCanFindMeDescription.setText(org.signal.appsettings.R.string.PhoneNumberPrivacy_everyone);
        break;
      case NOT_DISCOVERABLE:
        binding.whoCanFindMeIcon.setImageResource(org.signal.core.ui.R.drawable.symbol_lock_24);
        binding.whoCanFindMeDescription.setText(org.signal.appsettings.R.string.PhoneNumberPrivacy_nobody);
        break;
    }
  }

  private void startAvatarSelection() {
    if (viewModel.isGroup()) {
      SafeNavigation.safeNavigate(Navigation.findNavController(requireView()), CreateProfileFragmentDirections.actionCreateProfileFragmentToAvatarPicker(viewModel.getGroupId(), viewModel.getAvatarMedia()));
    } else {
      SafeNavigation.safeNavigate(Navigation.findNavController(requireView()), CreateProfileFragmentDirections.actionCreateProfileFragmentToAvatarPicker(null, null));
    }
  }

  private void updateDescriptionCounter(@NonNull CharSequence text) {
    binding.groupDescriptionCounter.setText(getString(
      R.string.CipherGroup__description_counter,
      CipherGroupDescriptionFormatting.codePointCount(text),
      MAX_DESCRIPTION_CHARACTERS));
  }

  /** WhatsApp-style formatting toolbar over the existing description
   *  editor: bold, italic, strikethrough, monospace, link, bulleted and
   *  numbered lists, stored as server-synced ranges. */
  private void initializeDescriptionFormattingToolbar() {
    binding.groupDescriptionToolbar.setVisibility(View.VISIBLE);
    ((TextView) binding.formatStrike).setPaintFlags(
      ((TextView) binding.formatStrike).getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
    updateDescriptionCounter(binding.familyName.getText());

    binding.formatBold.setOnClickListener(v -> toggleStyleSpan(new StyleSpan(Typeface.BOLD), StyleSpan.class));
    binding.formatItalic.setOnClickListener(v -> toggleStyleSpan(new StyleSpan(Typeface.ITALIC), StyleSpan.class));
    binding.formatStrike.setOnClickListener(v -> toggleStyleSpan(new StrikethroughSpan(), StrikethroughSpan.class));
    binding.formatMono.setOnClickListener(v -> toggleStyleSpan(new TypefaceSpan("monospace"), TypefaceSpan.class));
    binding.formatLink.setOnClickListener(v -> showAddLinkSheet());
    // Tasteful original press feedback: subtle scale on the formatting
    // toolbar and the primary Save button (Material ripple stays).
    for (View button : new View[] {
        binding.formatBold, binding.formatItalic, binding.formatStrike,
        binding.formatMono, binding.formatLink, binding.formatBullet,
        binding.formatNumbered, binding.finishButton }) {
      addPressScaleAnimation(button);
    }
    binding.formatBullet.setOnClickListener(v -> toggleListSpan(true));
    binding.formatNumbered.setOnClickListener(v -> toggleListSpan(false));
    binding.familyName.setOnClickListener(v -> updateFormattingToolbarState());
    binding.familyName.setOnFocusChangeListener((v, hasFocus) -> updateFormattingToolbarState());
    binding.familyName.setOnTouchListener((v, event) -> {
      v.post(this::updateFormattingToolbarState);
      return false;
    });
    updateFormattingToolbarState();
  }

  /** Highlight the formatting buttons active at the cursor/selection,
   *  in the original surface-variant pill style. */
  private void updateFormattingToolbarState() {
    if (binding == null || binding.groupDescriptionToolbar.getVisibility() != View.VISIBLE) {
      return;
    }
    Editable text  = binding.familyName.getText();
    int      start = Math.max(binding.familyName.getSelectionStart(), 0);
    int      end   = Math.max(binding.familyName.getSelectionEnd(), start);
    int      from  = Math.min(start, Math.max(text.length() - 1, 0));
    int      to    = Math.max(end, Math.min(start + 1, text.length()));

    boolean bold = false, italic = false;
    for (StyleSpan span : text.getSpans(from, to, StyleSpan.class)) {
      if (span.getStyle() == Typeface.BOLD || span.getStyle() == Typeface.BOLD_ITALIC) bold = true;
      if (span.getStyle() == Typeface.ITALIC || span.getStyle() == Typeface.BOLD_ITALIC) italic = true;
    }
    setFormatButtonActive(binding.formatBold, bold);
    setFormatButtonActive(binding.formatItalic, italic);
    setFormatButtonActive(binding.formatStrike,
                          text.getSpans(from, to, StrikethroughSpan.class).length > 0);
    boolean mono = false;
    for (TypefaceSpan span : text.getSpans(from, to, TypefaceSpan.class)) {
      if ("monospace".equals(span.getFamily())) mono = true;
    }
    setFormatButtonActive(binding.formatMono, mono);
    setFormatButtonActive(binding.formatLink,
                          text.getSpans(from, to, CipherGroupDescriptionFormatting.CipherLinkSpan.class).length > 0);
    int lineStart = text.toString().lastIndexOf('\n', Math.max(start - 1, 0)) + 1;
    int lineEnd   = text.toString().indexOf('\n', end);
    if (lineEnd < 0) lineEnd = text.length();
    setFormatButtonActive(binding.formatBullet,
                          text.getSpans(lineStart, Math.max(lineEnd, lineStart),
                                        CipherGroupDescriptionFormatting.CipherBulletSpan.class).length > 0);
    setFormatButtonActive(binding.formatNumbered,
                          text.getSpans(lineStart, Math.max(lineEnd, lineStart),
                                        CipherGroupDescriptionFormatting.CipherNumberedSpan.class).length > 0);
  }

  private void setFormatButtonActive(@NonNull View button, boolean active) {
    Object previous = button.getTag();
    boolean changed = !(previous instanceof Boolean) || (Boolean) previous != active;
    button.setTag(active);
    button.setSelected(active);
    button.setAlpha(button.isEnabled() ? 1f : 0.38f);
    if (active) {
      GradientDrawable pill = new GradientDrawable();
      pill.setShape(GradientDrawable.RECTANGLE);
      pill.setCornerRadius(18 * getResources().getDisplayMetrics().density);
      pill.setColor(ContextCompat.getColor(
        requireContext(), org.signal.core.ui.R.color.signal_colorSecondaryContainer));
      button.setBackground(pill);
    } else {
      button.setBackgroundResource(android.R.color.transparent);
      button.setBackgroundTintList(null);
    }
    if (changed) {
      float target = active ? 1.05f : 1f;
      button.animate().scaleX(target).scaleY(target).setDuration(140)
        .withEndAction(() -> {
          if (active) {
            button.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
          }
        }).start();
    }
    int color = ContextCompat.getColor(requireContext(),
      active ? org.signal.core.ui.R.color.signal_colorPrimary : R.color.signal_icon_tint_primary);
    if (button instanceof TextView) {
      ((TextView) button).setTextColor(color);
    } else if (button instanceof ImageButton) {
      ((ImageButton) button).setColorFilter(color);
    }
  }

  private void toggleStyleSpan(@NonNull Object span, @NonNull Class<?> spanClass) {
    Editable text  = binding.familyName.getText();
    int      start = binding.familyName.getSelectionStart();
    int      end   = binding.familyName.getSelectionEnd();
    if (start < 0) start = text.length();
    if (end < start) end = start;

    for (Object existing : text.getSpans(start, Math.max(end, start + 1), spanClass)) {
      if (text.getSpanStart(existing) <= start && text.getSpanEnd(existing) >= end && end > start) {
        text.removeSpan(existing);
        updateFormattingToolbarState();
        return;
      }
    }
    int flags = end > start ? Spanned.SPAN_EXCLUSIVE_EXCLUSIVE : Spanned.SPAN_INCLUSIVE_INCLUSIVE;
    text.setSpan(span, start, end, flags);
    updateFormattingToolbarState();
  }

  private void toggleListSpan(boolean bullet) {
    Editable text  = binding.familyName.getText();
    int      start = Math.max(binding.familyName.getSelectionStart(), 0);
    int      end   = Math.max(binding.familyName.getSelectionEnd(), start);
    int      lineStart = text.toString().lastIndexOf('\n', Math.max(start - 1, 0)) + 1;
    int      lineEnd   = text.toString().indexOf('\n', end);
    if (lineEnd < 0) lineEnd = text.length();
    if (lineEnd <= lineStart) return;

    Class<?> spanClass = bullet
      ? CipherGroupDescriptionFormatting.CipherBulletSpan.class
      : CipherGroupDescriptionFormatting.CipherNumberedSpan.class;
    for (Object existing : text.getSpans(lineStart, lineEnd, spanClass)) {
      text.removeSpan(existing);
      updateFormattingToolbarState();
      return;
    }
    Object span = bullet
      ? new CipherGroupDescriptionFormatting.CipherBulletSpan()
      : new CipherGroupDescriptionFormatting.CipherNumberedSpan(
          text.getSpans(0, lineStart, CipherGroupDescriptionFormatting.CipherNumberedSpan.class).length + 1);
    text.setSpan(span, lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    updateFormattingToolbarState();
  }

  /** Subtle press scale (0.96) with the original Material ripple. */
  private void addPressScaleAnimation(@NonNull View view) {
    view.setOnTouchListener((v, event) -> {
      switch (event.getActionMasked()) {
        case android.view.MotionEvent.ACTION_DOWN:
          v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
          break;
        case android.view.MotionEvent.ACTION_UP:
        case android.view.MotionEvent.ACTION_CANCEL:
          v.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
          break;
      }
      return false;
    });
  }

  private static String normalizeLinkUrl(@NonNull String raw) {
    String url = raw.trim();
    if (url.isEmpty() || url.contains(" ") || url.contains("\n")) {
      return null;
    }
    String lower = url.toLowerCase(java.util.Locale.ROOT);
    if (lower.startsWith("cipher://")) {
      return url.length() > "cipher://".length() ? url : null;
    }
    if (lower.startsWith("http://")) {
      url = "https://" + url.substring("http://".length());
      lower = url.toLowerCase(java.util.Locale.ROOT);
    } else if (!lower.startsWith("https://")) {
      url = "https://" + url;
      lower = url.toLowerCase(java.util.Locale.ROOT);
    }
    String host = url.substring("https://".length());
    int slash = host.indexOf('/');
    if (slash >= 0) host = host.substring(0, slash);
    int colon = host.indexOf(':');
    if (colon >= 0) host = host.substring(0, colon);
    if (!host.contains(".") || host.startsWith(".") || host.endsWith(".")) {
      return null;
    }
    return url;
  }

  /**
   * WhatsApp-like Add link Bottom Sheet rendered in the original Cipher
   * design: drag handle, X close, title, remove icon when editing an
   * existing link, helper text, URL + display-text fields, and an
   * Add/Save button disabled until the URL is valid.
   */
  private void showAddLinkSheet() {
    Editable text  = binding.familyName.getText();
    int      start = Math.max(binding.familyName.getSelectionStart(), 0);
    int      end   = Math.max(binding.familyName.getSelectionEnd(), start);
    String   selected = text.subSequence(start, end).toString();

    // Editing an existing link under the cursor/selection?
    CipherGroupDescriptionFormatting.CipherLinkSpan existing = null;
    int existingStart = -1, existingEnd = -1;
    for (CipherGroupDescriptionFormatting.CipherLinkSpan span :
         text.getSpans(Math.min(start, Math.max(text.length() - 1, 0)),
                       Math.max(end, Math.min(start + 1, text.length())),
                       CipherGroupDescriptionFormatting.CipherLinkSpan.class)) {
      existing = span;
      existingStart = text.getSpanStart(span);
      existingEnd = text.getSpanEnd(span);
      break;
    }
    final CipherGroupDescriptionFormatting.CipherLinkSpan editingSpan = existing;
    final int spanStart = existing != null ? existingStart : start;
    final int spanEnd   = existing != null ? existingEnd : end;
    String existingText = existing != null
      ? text.subSequence(existingStart, existingEnd).toString() : selected.trim();

    android.content.Context ctx = requireContext();
    float density = getResources().getDisplayMetrics().density;
    int pad = (int) (24 * density);

    LinearLayout root = new LinearLayout(ctx);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(pad, (int) (8 * density), pad, (int) (20 * density));

    // Drag handle (original sheet style).
    View handle = new View(ctx);
    GradientDrawable handleBg = new GradientDrawable();
    handleBg.setShape(GradientDrawable.RECTANGLE);
    handleBg.setCornerRadius(2 * density);
    handleBg.setColor(ContextCompat.getColor(ctx, org.signal.core.ui.R.color.signal_colorSurfaceVariant));
    handle.setBackground(handleBg);
    LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(
      (int) (36 * density), (int) (4 * density));
    handleParams.gravity = Gravity.CENTER_HORIZONTAL;
    handleParams.bottomMargin = (int) (12 * density);
    root.addView(handle, handleParams);

    // Title row: X close, centered title, remove (editing only).
    LinearLayout titleRow = new LinearLayout(ctx);
    titleRow.setOrientation(LinearLayout.HORIZONTAL);
    titleRow.setGravity(Gravity.CENTER_VERTICAL);
    ImageView close = new ImageView(ctx);
    close.setImageResource(org.signal.core.ui.R.drawable.symbol_x_24);
    close.setColorFilter(ContextCompat.getColor(ctx, R.color.signal_icon_tint_primary));
    close.setContentDescription(getString(R.string.CipherGroup__link_close));
    close.setPadding((int) (8 * density), (int) (8 * density),
                     (int) (8 * density), (int) (8 * density));
    titleRow.addView(close, new LinearLayout.LayoutParams(
      (int) (40 * density), (int) (40 * density)));
    TextView title = new TextView(ctx);
    title.setText(existing != null
      ? R.string.CipherGroup__edit_link : R.string.CipherGroup__add_link);
    title.setTextAppearance(org.signal.core.ui.R.style.Signal_Text_TitleMedium);
    title.setGravity(Gravity.CENTER);
    titleRow.addView(title, new LinearLayout.LayoutParams(
      0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    ImageView remove = new ImageView(ctx);
    remove.setImageResource(org.signal.core.ui.R.drawable.symbol_trash_24);
    remove.setColorFilter(ContextCompat.getColor(ctx, R.color.signal_icon_tint_primary));
    remove.setContentDescription(getString(R.string.CipherGroup__link_remove));
    remove.setPadding((int) (8 * density), (int) (8 * density),
                      (int) (8 * density), (int) (8 * density));
    remove.setVisibility(existing != null ? View.VISIBLE : View.INVISIBLE);
    titleRow.addView(remove, new LinearLayout.LayoutParams(
      (int) (40 * density), (int) (40 * density)));
    root.addView(titleRow);

    TextView helper = new TextView(ctx);
    helper.setText(R.string.CipherGroup__add_link_helper);
    helper.setTextAppearance(org.signal.core.ui.R.style.Signal_Text_BodyMedium);
    helper.setTextColor(ContextCompat.getColor(
      ctx, org.signal.core.ui.R.color.signal_colorOnSurfaceVariant));
    LinearLayout.LayoutParams helperParams = new LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    helperParams.topMargin = (int) (8 * density);
    helperParams.bottomMargin = (int) (16 * density);
    root.addView(helper, helperParams);

    com.google.android.material.textfield.TextInputLayout urlLayout =
      new com.google.android.material.textfield.TextInputLayout(
        new android.view.ContextThemeWrapper(ctx, R.style.Signal_ThemeOverlay_TextInputLayout));
    urlLayout.setBoxBackgroundMode(com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_OUTLINE);
    urlLayout.setBoxCornerRadii(12 * density, 12 * density, 12 * density, 12 * density);
    urlLayout.setHint(R.string.CipherGroup__link_url_label);
    EditText urlInput = new EditText(ctx);
    urlInput.setHint(R.string.CipherGroup__add_link);
    urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    urlInput.setSingleLine(true);
    urlInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
    if (existing != null) {
      urlInput.setText(existing.getURL());
    } else if (selected.trim().startsWith("http://")
               || selected.trim().startsWith("https://")
               || selected.trim().startsWith("cipher://")) {
      urlInput.setText(selected.trim());
    }
    urlLayout.addView(urlInput);
    root.addView(urlLayout, new LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    com.google.android.material.textfield.TextInputLayout textLayout =
      new com.google.android.material.textfield.TextInputLayout(
        new android.view.ContextThemeWrapper(ctx, R.style.Signal_ThemeOverlay_TextInputLayout));
    textLayout.setBoxBackgroundMode(com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_OUTLINE);
    textLayout.setBoxCornerRadii(12 * density, 12 * density, 12 * density, 12 * density);
    textLayout.setHint(R.string.CipherGroup__link_text_label);
    EditText textInput = new EditText(ctx);
    textInput.setHint(R.string.CipherGroup__link_text_label);
    textInput.setSingleLine(true);
    textInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
    if (!existingText.isEmpty()
        && !existingText.startsWith("http://")
        && !existingText.startsWith("https://")) {
      textInput.setText(existingText);
    }
    textLayout.addView(textInput);
    LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    textParams.topMargin = (int) (12 * density);
    root.addView(textLayout, textParams);

    com.google.android.material.button.MaterialButton addButton =
      new com.google.android.material.button.MaterialButton(ctx);
    addButton.setText(existing != null
      ? R.string.CipherGroup__link_save : R.string.CipherGroup__link_add);
    addButton.setCornerRadius((int) (28 * density));
    addButton.setEnabled(normalizeLinkUrl(urlInput.getText().toString()) != null);
    LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, (int) (52 * density));
    addParams.topMargin = (int) (20 * density);
    root.addView(addButton, addParams);
    addPressScaleAnimation(addButton);
    addPressScaleAnimation(close);
    if (existing != null) addPressScaleAnimation(remove);

    urlInput.addTextChangedListener(new AfterTextChanged(s ->
      addButton.setEnabled(normalizeLinkUrl(s.toString()) != null)));

    com.google.android.material.bottomsheet.BottomSheetDialog sheet =
      new com.google.android.material.bottomsheet.BottomSheetDialog(ctx);
    sheet.setContentView(root);
    sheet.setOnShowListener(d -> {
      View bottomSheet = sheet.findViewById(
        com.google.android.material.R.id.design_bottom_sheet);
      if (bottomSheet != null) {
        com.google.android.material.bottomsheet.BottomSheetBehavior<View> behavior =
          com.google.android.material.bottomsheet.BottomSheetBehavior.from(bottomSheet);
        behavior.setState(
          com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
        behavior.setSkipCollapsed(true);
      }
      urlInput.requestFocus();
      urlInput.setSelection(urlInput.getText().length());
      android.view.inputmethod.InputMethodManager imm =
        (android.view.inputmethod.InputMethodManager)
          ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
      if (imm != null) {
        imm.showSoftInput(urlInput,
          android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
      }
    });

    close.setOnClickListener(v -> sheet.dismiss());
    remove.setOnClickListener(v -> {
      if (editingSpan != null) {
        text.removeSpan(editingSpan);
        updateFormattingToolbarState();
      }
      sheet.dismiss();
    });
    addButton.setOnClickListener(v -> {
      String url = normalizeLinkUrl(urlInput.getText().toString());
      if (url == null) return;
      String display = textInput.getText().toString().trim();
      if (display.isEmpty()) display = url;
      int from = spanStart;
      int to = spanEnd;
      if (editingSpan != null) {
        text.removeSpan(editingSpan);
      }
      if (to > from) {
        if (!text.subSequence(from, to).toString().equals(display)) {
          text.replace(from, to, display);
          to = from + display.length();
        }
      } else {
        text.insert(from, display);
        to = from + display.length();
      }
      text.setSpan(new CipherGroupDescriptionFormatting.CipherLinkSpan(url),
                   from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      binding.familyName.setSelection(to);
      updateDescriptionCounter(text);
      updateFormattingToolbarState();
      sheet.dismiss();
    });
    textInput.setOnEditorActionListener((v, actionId, event) -> {
      if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
          && addButton.isEnabled()) {
        addButton.performClick();
        return true;
      }
      return false;
    });
    sheet.show();
  }

  /** Apply the server-synced formatting ranges once the current
   *  description text has loaded into the editor. */
  private void applyStoredDescriptionFormatting() {
    if (descriptionFormattingApplied || editingGroupId == null || !editingGroupId.isV2()) {
      return;
    }
    CipherBackend.GroupOwnerInfo info =
      CipherBackend.groupOwnerInfo(requireContext(), editingGroupId.requireV2());
    // Never open over an empty field when a synced description exists
    // (local record can lag the server copy shown in group details).
    if (binding.familyName.getText().length() == 0
        && info.getDescription() != null && !info.getDescription().isEmpty()) {
      binding.familyName.setText(info.getDescription());
      binding.familyName.setSelection(binding.familyName.getText().length());
      viewModel.setFamilyName(info.getDescription());
    }
    if (binding.familyName.getText().length() == 0) {
      updateDescriptionCounter(binding.familyName.getText());
      return;
    }
    descriptionFormattingApplied = true;
    String formatting = info.getDescriptionFormatting();
    if (formatting != null) {
      CipherGroupDescriptionFormatting.applyRanges(
        binding.familyName.getText(),
        formatting,
        ContextCompat.getColor(requireContext(), org.signal.core.ui.R.color.signal_colorPrimary));
    }
    updateDescriptionCounter(binding.familyName.getText());
    updateFormattingToolbarState();
  }

  private void handleUpload() {
    if (viewModel.isGroup()) {
      viewModel.setDescriptionFormatting(
        CipherGroupDescriptionFormatting.extractRanges(binding.familyName.getText()));
    }
    viewModel.getUploadResult().observe(getViewLifecycleOwner(), uploadResult -> {
      if (uploadResult == EditProfileRepository.UploadResult.SUCCESS) {
        if (!viewModel.isGroup()) {
          handleFinishedLollipop();
        }
        else {
          handleFinishedLegacy();
        }
      } else {
        Toast.makeText(requireContext(), R.string.CreateProfileActivity_problem_setting_profile, Toast.LENGTH_LONG).show();
        binding.finishButton.cancelSpinning();
      }
    });

    viewModel.submitProfile();
  }

  private void handleFinishedLegacy() {
    ViewUtil.hideKeyboard(requireContext(), binding.finishButton);
    binding.finishButton.cancelSpinning();
    if (nextIntent != null) startActivity(nextIntent);

    controller.onProfileNameUploadCompleted();
  }

  private void handleFinishedLollipop() {
    int[] finishButtonLocation = new int[2];
    int[] revealLocation       = new int[2];

    binding.finishButton.getLocationInWindow(finishButtonLocation);
    binding.reveal.getLocationInWindow(revealLocation);

    int finishX = finishButtonLocation[0] - revealLocation[0];
    int finishY = finishButtonLocation[1] - revealLocation[1];

    finishX += binding.finishButton.getWidth() / 2;
    finishY += binding.finishButton.getHeight() / 2;

    Animator animation = ViewAnimationUtils.createCircularReveal(binding.reveal, finishX, finishY, 0f, (float) Math.max(binding.reveal.getWidth(), binding.reveal.getHeight()));
    animation.setDuration(500);
    animation.addListener(new Animator.AnimatorListener() {
      @Override
      public void onAnimationStart(Animator animation) {}

      @Override
      public void onAnimationEnd(Animator animation) {
        ViewUtil.hideKeyboard(requireContext(), binding.finishButton);
        binding.finishButton.cancelSpinning();
        if (nextIntent != null && getActivity() != null) {
          startActivity(nextIntent);
        }

        controller.onProfileNameUploadCompleted();
      }

      @Override
      public void onAnimationCancel(Animator animation) {}

      @Override
      public void onAnimationRepeat(Animator animation) {}
    });

    binding.reveal.setVisibility(View.VISIBLE);
    animation.start();
  }

  public interface Controller {
    void onProfileNameUploadCompleted();
  }

  private static void trimFieldToMaxByteLength(@NonNull Editable s, int length) {
    int trimmedLength = StringUtil.trimToFit(s.toString(), length).length();

    if (s.length() > trimmedLength) {
      s.delete(trimmedLength, s.length());
    }
  }
}
