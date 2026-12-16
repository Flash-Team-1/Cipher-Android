package org.thoughtcrime.securesms.groups;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import org.signal.core.models.ServiceId;
import org.signal.core.models.recipients.RecipientId;
import org.signal.core.util.groups.GroupChangeBusyException;
import org.signal.core.util.groups.GroupChangeFailedException;
import org.signal.core.util.groups.GroupInsufficientRightsException;
import org.signal.core.util.groups.GroupNotAMemberException;
import org.signal.core.util.groups.MembershipNotSuitableForV2Exception;
import org.signal.core.util.logging.Log;
import org.signal.libsignal.zkgroup.VerificationFailedException;
import org.signal.libsignal.zkgroup.groups.GroupMasterKey;
import org.signal.libsignal.zkgroup.groups.GroupSecretParams;
import org.signal.libsignal.zkgroup.groups.UuidCiphertext;
import org.signal.storageservice.storage.protos.groups.ExternalGroupCredential;
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupJoinInfo;
import org.thoughtcrime.securesms.database.SignalDatabase;
import org.thoughtcrime.securesms.database.model.GroupRecord;
import org.thoughtcrime.securesms.groups.v2.GroupInviteLinkUrl;
import org.thoughtcrime.securesms.groups.v2.GroupLinkPassword;
import org.thoughtcrime.securesms.groups.v2.processing.GroupUpdateResult;
import org.thoughtcrime.securesms.groups.v2.processing.TriggeringMessage;
import org.thoughtcrime.securesms.jobs.ConversationShortcutUpdateJob;
import org.thoughtcrime.securesms.recipients.Recipient;
import org.whispersystems.signalservice.api.groupsv2.GroupLinkNotActiveException;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class GroupManager {

  private static final String TAG = Log.tag(GroupManager.class);

  // Cipher groups live on the Cipher server only. When a Cipher
  // session exists, a failed/unresolved Cipher action must surface
  // as itself, never fall through to the dead Signal network path
  // (that fallthrough produced the misleading network-error toast).
  private static void failIfCipherSignedIn(@NonNull Context context)
      throws GroupChangeFailedException
  {
    if (org.thoughtcrime.securesms.supabase.CipherBackend.isSignedIn(context)) {
      throw new GroupChangeFailedException("Group action could not be completed on the Cipher server");
    }
  }

  @WorkerThread
  public static @NonNull GroupActionResult createGroup(@NonNull Context context,
                                                       @NonNull Set<RecipientId> members,
                                                       @Nullable byte[] avatar,
                                                       @Nullable String name,
                                                       int disappearingMessagesTimer)
      throws GroupChangeBusyException, GroupChangeFailedException, IOException
  {
    try (GroupManagerV2.GroupCreator groupCreator = new GroupManagerV2(context).create()) {
      return groupCreator.createGroup(members, name, avatar, disappearingMessagesTimer);
    } catch (MembershipNotSuitableForV2Exception e) {
      Log.w(TAG, "Attempted to make a GV2, but membership was not suitable", e);
      throw new GroupChangeFailedException(e);
    }
  }

  @WorkerThread
  public static void updateGroupDetails(@NonNull Context context,
                                        @NonNull GroupId groupId,
                                        @Nullable byte[] avatar,
                                        boolean avatarChanged,
                                        @NonNull String name,
                                        boolean nameChanged,
                                        @NonNull String description,
                                        boolean descriptionChanged)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (!groupId.isV2()) {
      throw new GroupChangeFailedException("Not gv2");
    }

    if (org.thoughtcrime.securesms.supabase.CipherBackend.saveGroupDetailsBlocking(
          context, groupId.requireV2(), name, description, avatar, avatarChanged)) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor edit = new GroupManagerV2(context).edit(groupId.requireV2())) {
      edit.updateGroupTitleDescriptionAndAvatar(nameChanged ? name : null,
                                                descriptionChanged ? description : null,
                                                avatar,
                                                avatarChanged);
    }
  }

  @WorkerThread
  public static void updateGroupDetails(@NonNull Context context,
                                        @NonNull GroupId groupId,
                                        @Nullable byte[] avatar,
                                        boolean avatarChanged,
                                        @NonNull String name,
                                        boolean nameChanged,
                                        @NonNull String description,
                                        boolean descriptionChanged,
                                        @Nullable String descriptionFormatting)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (!groupId.isV2()) {
      throw new GroupChangeFailedException("Not gv2");
    }

    if (org.thoughtcrime.securesms.supabase.CipherBackend.saveGroupDetailsBlocking(
          context, groupId.requireV2(), name, description, avatar, avatarChanged, descriptionFormatting)) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor edit = new GroupManagerV2(context).edit(groupId.requireV2())) {
      edit.updateGroupTitleDescriptionAndAvatar(nameChanged ? name : null,
                                                descriptionChanged ? description : null,
                                                avatar,
                                                avatarChanged);
    }
  }

  @WorkerThread
  public static void terminateGroup(@NonNull Context context, @NonNull GroupId.V2 groupId)
      throws GroupChangeBusyException, GroupChangeFailedException, IOException
  {
    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.terminateGroupBlocking(context, groupId.requireV2())) {
        SignalDatabase.groups().setTerminatedBy(groupId, Recipient.self().getId());
        ConversationShortcutUpdateJob.enqueue();
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor edit = new GroupManagerV2(context).edit(groupId.requireV2())) {
      edit.terminateGroup();
      SignalDatabase.groups().setTerminatedBy(groupId, Recipient.self().getId());
      ConversationShortcutUpdateJob.enqueue();
      Log.i(TAG, "Terminated group " + groupId);
    } catch (GroupInsufficientRightsException e) {
      Log.w(TAG, "Insufficient rights to terminate " + groupId, e);
      throw new GroupChangeFailedException(e);
    } catch (GroupNotAMemberException e) {
      Log.w(TAG, "Not a member of " + groupId, e);
      throw new GroupChangeFailedException(e);
    }
  }

  @WorkerThread
  public static void leaveGroup(@NonNull Context context, @NonNull GroupId.Push groupId, boolean sendToMembers)
      throws GroupChangeBusyException, GroupChangeFailedException, IOException
  {
    if (!groupId.isV2()) {
      Log.w(TAG, "Not gv2");
      return;
    }

    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.leaveGroupBlocking(context, groupId.requireV2())) {
        SignalDatabase.recipients().getByGroupId(groupId).ifPresent(id -> SignalDatabase.messages().deleteScheduledMessages(id));
        SignalDatabase.groups().clearGroupIfLeftAndDeleted(groupId);
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor edit = new GroupManagerV2(context).edit(groupId.requireV2())) {
      edit.leaveGroup(sendToMembers);
      Log.i(TAG, "Left group " + groupId);
    } catch (GroupInsufficientRightsException e) {
      Log.w(TAG, "Unexpected prevention from leaving " + groupId + " due to rights", e);
      throw new GroupChangeFailedException(e);
    } catch (GroupNotAMemberException e) {
      Log.w(TAG, "Already left group " + groupId, e);
    }

    SignalDatabase.recipients().getByGroupId(groupId).ifPresent(id -> SignalDatabase.messages().deleteScheduledMessages(id));
    SignalDatabase.groups().clearGroupIfLeftAndDeleted(groupId);
  }

  @WorkerThread
  public static void leaveGroupFromBlockOrMessageRequest(@NonNull Context context, @NonNull GroupId.Push groupId)
      throws IOException, GroupChangeBusyException, GroupChangeFailedException
  {
    if (!groupId.isV2()) {
      Log.w(TAG, "Not gv2");
      return;
    }

    boolean sendToMembers = Recipient.externalGroupExact(groupId).resolve().isProfileSharing();

    leaveGroup(context, groupId.requireV2(), sendToMembers);
  }

  @WorkerThread
  public static void addMemberAdminsAndLeaveGroup(@NonNull Context context, @NonNull GroupId.V2 groupId, @NonNull Collection<RecipientId> newAdmins)
      throws GroupChangeBusyException, GroupChangeFailedException, IOException, GroupInsufficientRightsException, GroupNotAMemberException
  {
    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.addAdminsAndLeaveGroupBlocking(context, groupId.requireV2(), newAdmins)) {
        SignalDatabase.groups().clearGroupIfLeftAndDeleted(groupId);
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor edit = new GroupManagerV2(context).edit(groupId.requireV2())) {
      edit.addMemberAdminsAndLeaveGroup(newAdmins);
      Log.i(TAG, "Left group " + groupId);
    }
    SignalDatabase.groups().clearGroupIfLeftAndDeleted(groupId);
  }

  @WorkerThread
  public static void ejectAndBanFromGroup(@NonNull Context context, @NonNull GroupId.V2 groupId, @NonNull Recipient recipient)
      throws GroupChangeBusyException, GroupChangeFailedException, GroupInsufficientRightsException, GroupNotAMemberException, IOException
  {
    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.removeGroupMemberBlocking(context, groupId.requireV2(), recipient.getId(), true)) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor edit = new GroupManagerV2(context).edit(groupId.requireV2())) {
      edit.ejectMember(recipient.requireAci(), false, true, true);
      Log.i(TAG, "Member removed from group " + groupId);
    }
  }

  /**
   * @throws GroupNotAMemberException When Self is not a member of the group.
   *                                  The exception to this is when Self is a requesting member and
   *                                  there is a supplied signedGroupChange. This allows for
   *                                  processing deny messages.
   */
  @WorkerThread
  public static void updateGroupFromServer(@NonNull Context context,
                                           @NonNull GroupMasterKey groupMasterKey,
                                           int revision,
                                           long timestamp)
      throws GroupChangeBusyException, IOException, GroupNotAMemberException
  {
    try (GroupManagerV2.GroupUpdater updater = new GroupManagerV2(context).updater(groupMasterKey)) {
      updater.updateLocalToServerRevision(revision, timestamp);
    }
  }

  @WorkerThread
  public static GroupUpdateResult updateGroupFromServer(@NonNull Context context,
                                                        @NonNull GroupMasterKey groupMasterKey,
                                                        @NonNull Optional<GroupRecord> groupRecord,
                                                        @Nullable GroupSecretParams groupSecretParams,
                                                        int revision,
                                                        long timestamp,
                                                        @Nullable byte[] signedGroupChange,
                                                        @Nullable TriggeringMessage triggeringMessage)
      throws GroupChangeBusyException, IOException, GroupNotAMemberException
  {
    try (GroupManagerV2.GroupUpdater updater = new GroupManagerV2(context).updater(groupMasterKey)) {
      return updater.updateLocalToServerRevision(revision, timestamp, groupRecord, groupSecretParams, signedGroupChange, triggeringMessage);
    }
  }

  @WorkerThread
  public static void forceSanityUpdateFromServer(@NonNull Context context,
                                                 @NonNull GroupMasterKey groupMasterKey,
                                                 long timestamp)
      throws GroupChangeBusyException, IOException, GroupNotAMemberException
  {
    try (GroupManagerV2.GroupUpdater updater = new GroupManagerV2(context).updater(groupMasterKey)) {
      updater.forceSanityUpdateFromServer(timestamp);
    }
  }

  @WorkerThread
  public static void updateGroupSendEndorsements(@NonNull Context context,
                                                 @NonNull GroupMasterKey groupMasterKey)
      throws GroupChangeBusyException, IOException, GroupNotAMemberException
  {
    try (GroupManagerV2.GroupUpdater updater = new GroupManagerV2(context).updater(groupMasterKey)) {
      updater.updateGroupSendEndorsements();
    }
  }

  @WorkerThread
  public static void setMemberAdmin(@NonNull Context context,
                                    @NonNull GroupId.V2 groupId,
                                    @NonNull RecipientId recipientId,
                                    boolean admin)
      throws GroupChangeBusyException, GroupChangeFailedException, GroupInsufficientRightsException, GroupNotAMemberException, IOException
  {
    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.setMemberAdminBlocking(context, groupId.requireV2(), recipientId, admin)) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.setMemberAdmin(recipientId, admin);
    }
  }

  @WorkerThread
  public static void updateSelfProfileKeyInGroup(@NonNull Context context, @NonNull GroupId.V2 groupId)
      throws IOException, GroupChangeBusyException, GroupInsufficientRightsException, GroupNotAMemberException, GroupChangeFailedException
  {
    if (!SignalDatabase.groups().groupExists(groupId)) {
      Log.i(TAG, "Group is not available locally " + groupId);
      return;
    }

    if (org.thoughtcrime.securesms.supabase.CipherBackend.isCipherGroupBlocking(context, groupId.requireV2())) {
      return;
    }

    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.updateSelfProfileKeyInGroup();
    }
  }

  @WorkerThread
  public static void acceptInvite(@NonNull Context context, @NonNull GroupId.V2 groupId)
      throws GroupChangeBusyException, GroupChangeFailedException, GroupNotAMemberException, GroupInsufficientRightsException, IOException
  {
    if (org.thoughtcrime.securesms.supabase.CipherBackend.isCipherGroupBlocking(context, groupId.requireV2())) {
      SignalDatabase.groups().setMember(groupId, true);
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.acceptInvite();
      SignalDatabase.groups().setMember(groupId, true);
    }
  }

  @WorkerThread
  public static void updateGroupTimer(@NonNull Context context, @NonNull GroupId.Push groupId, int expirationTime)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (!groupId.isV2()) {
      throw new GroupChangeFailedException("Not gv2");
    }

    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.setGroupTimerBlocking(context, groupId.requireV2(), expirationTime)) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.updateGroupTimer(expirationTime);
    }
  }

  @WorkerThread
  public static void updateMemberLabel(@NonNull Context context, @NonNull GroupId.V2 groupId, @NonNull String labelString, @NonNull String labelEmoji)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (!groupId.isV2()) {
      throw new GroupChangeFailedException("Not gv2");
    }

    if (org.thoughtcrime.securesms.supabase.CipherBackend.saveMemberLabelBlocking(
          context, groupId, labelString, labelEmoji)) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId)) {
      editor.updateMemberLabel(labelString, labelEmoji);
    }
  }

  @WorkerThread
  public static void revokeInvites(@NonNull Context context,
                                   @NonNull ServiceId authServiceId,
                                   @NonNull GroupId.V2 groupId,
                                   @NonNull Collection<UuidCiphertext> uuidCipherTexts)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (org.thoughtcrime.securesms.supabase.CipherBackend.isCipherGroupBlocking(context, groupId.requireV2())) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.revokeInvites(authServiceId, uuidCipherTexts, true);
    }
  }

  @WorkerThread
  public static void ban(@NonNull Context context,
                         @NonNull GroupId.V2 groupId,
                         @NonNull RecipientId recipientId)
      throws GroupChangeBusyException, IOException, GroupChangeFailedException, GroupNotAMemberException, GroupInsufficientRightsException
  {
    Recipient recipient = Recipient.resolved(recipientId);

    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.banGroupMemberBlocking(context, groupId.requireV2(), recipientId, true)) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.ban(recipient.requireServiceId());
    }
  }

  @WorkerThread
  public static void applyMembershipAdditionRightsChange(@NonNull Context context,
                                                         @NonNull GroupId.V2 groupId,
                                                         @NonNull GroupAccessControl newRights)
       throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (org.thoughtcrime.securesms.supabase.CipherBackend.saveGroupPermissionBlocking(
          context, groupId.requireV2(), "membership", newRights.name())) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.updateMembershipRights(newRights);
    }
  }

  @WorkerThread
  public static void applyAttributesRightsChange(@NonNull Context context,
                                                 @NonNull GroupId.V2 groupId,
                                                 @NonNull GroupAccessControl newRights)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (org.thoughtcrime.securesms.supabase.CipherBackend.saveGroupPermissionBlocking(
          context, groupId.requireV2(), "attributes", newRights.name())) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.updateAttributesRights(newRights);
    }
  }

  @WorkerThread
  public static void applyMemberLabelRightsChange(@NonNull Context context,
                                                  @NonNull GroupId.V2 groupId,
                                                  @NonNull GroupAccessControl newRights)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (org.thoughtcrime.securesms.supabase.CipherBackend.saveMemberLabelRightsBlocking(
          context, groupId.requireV2(), newRights.name())) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.updateMemberLabelRights(newRights);
    }
  }

  @WorkerThread
  public static void applyAnnouncementGroupChange(@NonNull Context context,
                                                  @NonNull GroupId.V2 groupId,
                                                  boolean isAnnouncementGroup)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    if (org.thoughtcrime.securesms.supabase.CipherBackend.saveGroupPermissionBlocking(
          context, groupId.requireV2(), "announcement", Boolean.toString(isAnnouncementGroup))) {
      return;
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.updateAnnouncementGroup(isAnnouncementGroup);
    }
  }

  @WorkerThread
  public static void cycleGroupLinkPassword(@NonNull Context context,
                                            @NonNull GroupId.V2 groupId)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    try {
      byte[] password = org.thoughtcrime.securesms.supabase.CipherBackend.cycleGroupInvitePasswordBlocking(context, groupId.requireV2());
      if (password != null) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.cycleGroupLinkPassword();
    }
  }

  @WorkerThread
  public static GroupInviteLinkUrl setGroupLinkEnabledState(@NonNull Context context,
                                                            @NonNull GroupId.V2 groupId,
                                                            @NonNull GroupLinkState state)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    try {
      boolean enabled = state != GroupLinkState.DISABLED;
      boolean approval = state == GroupLinkState.ENABLED_WITH_APPROVAL;
      byte[] password = org.thoughtcrime.securesms.supabase.CipherBackend.setGroupInviteBlocking(context, groupId.requireV2(), enabled, approval, false);
      if (password != null) {
        GroupRecord record = SignalDatabase.groups().requireGroup(groupId);
        GroupMasterKey masterKey = record.requireV2GroupProperties().getGroupMasterKey();
        return GroupInviteLinkUrl.forGroup(masterKey,
          record.requireV2GroupProperties().getDecryptedGroup());
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      return editor.setJoinByGroupLinkState(state);
    }
  }

  @WorkerThread
  public static void approveRequests(@NonNull Context context,
                                     @NonNull GroupId.V2 groupId,
                                     @NonNull Collection<RecipientId> recipientIds)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.approveJoinRequestsBlocking(context, groupId.requireV2(), recipientIds, true)) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.approveRequests(recipientIds);
    }
  }

  @WorkerThread
  public static void denyRequests(@NonNull Context context,
                                  @NonNull GroupId.V2 groupId,
                                  @NonNull Collection<RecipientId> recipientIds)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException
  {
    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.approveJoinRequestsBlocking(context, groupId.requireV2(), recipientIds, false)) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      editor.denyRequests(recipientIds);
    }
  }

  @WorkerThread
  public static @NonNull GroupActionResult addMembers(@NonNull Context context,
                                                      @NonNull GroupId.Push groupId,
                                                      @NonNull Collection<RecipientId> newMembers)
      throws GroupChangeFailedException, GroupInsufficientRightsException, IOException, GroupNotAMemberException, GroupChangeBusyException, MembershipNotSuitableForV2Exception
  {
    if (!groupId.isV2()) {
      throw new GroupChangeFailedException("Not gv2");
    }

    try {
      int added = org.thoughtcrime.securesms.supabase.CipherBackend.addGroupMembersBlocking(context, groupId.requireV2(), newMembers);
      if (added >= 0) {
        Recipient groupRecipient = Recipient.externalGroupExact(groupId).resolve();
        long threadId = SignalDatabase.threads().getOrCreateThreadIdFor(groupRecipient);
        return new GroupActionResult(groupRecipient, threadId, added, java.util.Collections.emptyList());
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId.requireV2())) {
      return editor.addMembers(newMembers);
    }
  }

  /**
   * Use to get a group's details direct from server bypassing the database.
   * <p>
   * Useful when you don't yet have the group in the database locally.
   */
  @WorkerThread
  public static @NonNull DecryptedGroupJoinInfo getGroupJoinInfoFromServer(@NonNull Context context,
                                                                           @NonNull GroupMasterKey groupMasterKey,
                                                                           @Nullable GroupLinkPassword groupLinkPassword)
      throws IOException, VerificationFailedException, GroupLinkNotActiveException
  {
    if (groupLinkPassword != null) {
      org.thoughtcrime.securesms.supabase.CipherBackend.GroupJoinInfo info = org.thoughtcrime.securesms.supabase.CipherBackend.groupJoinInfoBlocking(
        context, groupMasterKey.serialize(), groupLinkPassword.serialize());
      if (info != null) {
        return new DecryptedGroupJoinInfo.Builder()
          .title(info.getTitle())
          .description(info.getDescription())
          .memberCount(info.getMemberCount())
          .addFromInviteLink(info.getApproval()
            ? org.signal.storageservice.storage.protos.groups.AccessControl.AccessRequired.ADMINISTRATOR
            : org.signal.storageservice.storage.protos.groups.AccessControl.AccessRequired.ANY)
          .pendingAdminApproval(info.getApproval())
          .isAnnouncementGroup(info.getAnnouncementOnly())
          .build();
      }
    }
    if (org.thoughtcrime.securesms.supabase.CipherBackend.isSignedIn(context)) {
      throw new GroupLinkNotActiveException(new IOException("Cipher group link not active"), Optional.empty());
    }
    return new GroupManagerV2(context).getGroupJoinInfoFromServer(groupMasterKey, groupLinkPassword);
  }

  /** Cipher group photo for the original invite preview sheet, or null. */
  @WorkerThread
  public static @Nullable byte[] getGroupJoinAvatarBytes(@NonNull Context context,
                                                         @NonNull GroupMasterKey groupMasterKey,
                                                         @Nullable GroupLinkPassword groupLinkPassword) {
    if (groupLinkPassword == null) {
      return null;
    }
    try {
      return org.thoughtcrime.securesms.supabase.CipherBackend.groupJoinAvatarBytesBlocking(
        context, groupMasterKey.serialize(), groupLinkPassword.serialize());
    } catch (RuntimeException e) {
      return null;
    }
  }

  @WorkerThread
  public static GroupActionResult joinGroup(@NonNull Context context,
                                            @NonNull GroupMasterKey groupMasterKey,
                                            @NonNull GroupLinkPassword groupLinkPassword,
                                            @NonNull DecryptedGroupJoinInfo decryptedGroupJoinInfo,
                                            @Nullable byte[] avatar)
      throws IOException, GroupChangeBusyException, GroupChangeFailedException, MembershipNotSuitableForV2Exception, GroupLinkNotActiveException
  {
    try {
      String convId = org.thoughtcrime.securesms.supabase.CipherBackend.joinGroupByLinkBlocking(
        context, groupMasterKey.serialize(), groupLinkPassword.serialize());
      if (convId != null) {
        GroupId.V2 groupId = GroupId.v2(groupMasterKey);
        Recipient groupRecipient = Recipient.externalGroupExact(groupId).resolve();
        long threadId = SignalDatabase.threads().getOrCreateThreadIdFor(groupRecipient);
        return new GroupActionResult(groupRecipient, threadId, 0, java.util.Collections.emptyList());
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupJoiner join = new GroupManagerV2(context).join(groupMasterKey, groupLinkPassword)) {
      return join.joinGroup(decryptedGroupJoinInfo, avatar);
    }
  }

  @WorkerThread
  public static void cancelJoinRequest(@NonNull Context context,
                                       @NonNull GroupId.V2 groupId)
      throws GroupChangeFailedException, IOException, GroupChangeBusyException
  {
    try {
      if (org.thoughtcrime.securesms.supabase.CipherBackend.cancelJoinRequestBlocking(context, groupId.requireV2())) {
        return;
      }
    } catch (RuntimeException e) {
      throw new GroupChangeFailedException(e);
    }
    failIfCipherSignedIn(context);
    try (GroupManagerV2.GroupJoiner editor = new GroupManagerV2(context).cancelRequest(groupId.requireV2())) {
      editor.cancelJoinRequest();
    }
  }

  @WorkerThread
  public static @NonNull ExternalGroupCredential getExternalGroupCredential(@NonNull Context context,
                                                                            @NonNull GroupId.V2 groupId)
      throws IOException, VerificationFailedException
  {
    return new GroupManagerV2(context).getExternalGroupCredential(groupId);
  }

  @WorkerThread
  public static @NonNull Map<UUID, UuidCiphertext> getUuidCipherTexts(@NonNull Context context, @NonNull GroupId.V2 groupId) {
    return new GroupManagerV2(context).getUuidCipherTexts(groupId);
  }

  public static class GroupActionResult {
    private final Recipient         groupRecipient;
    private final long              threadId;
    private final int               addedMemberCount;
    private final List<RecipientId> invitedMembers;

    public GroupActionResult(@NonNull Recipient groupRecipient,
                             long threadId,
                             int addedMemberCount,
                             @NonNull List<RecipientId> invitedMembers)
    {
      this.groupRecipient   = groupRecipient;
      this.threadId         = threadId;
      this.addedMemberCount = addedMemberCount;
      this.invitedMembers   = invitedMembers;
    }

    public @NonNull Recipient getGroupRecipient() {
      return groupRecipient;
    }

    public long getThreadId() {
      return threadId;
    }

    public int getAddedMemberCount() {
      return addedMemberCount;
    }

    public @NonNull List<RecipientId> getInvitedMembers() {
      return invitedMembers;
    }
  }

  public enum GroupLinkState {
    DISABLED,
    ENABLED,
    ENABLED_WITH_APPROVAL
  }
}
