/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.groups;

import android.content.Context;
import org.signal.core.models.ServiceId;
import org.signal.core.models.ServiceId.ACI;
import org.signal.libsignal.zkgroup.groups.UuidCiphertext;
import org.thoughtcrime.securesms.database.SignalDatabase;
import org.thoughtcrime.securesms.recipients.Recipient;
import java.util.Collections;
import java.util.Set;

/** The guarded ADD clears an applicant's internal room ban. Removals preserve history and never ban. */
public final class GatewayGroupActions {
  private GatewayGroupActions() {}

  static void removeMember(GroupManagerV2.GroupEditor editor, ACI applicant) throws Exception {
    editor.ejectMember(applicant, /* allowWhenBlocked= */ false, /* ban= */ false, /* sendToMembers= */ true, /* deleteData= */ false);
  }

  /** One admin-requested change to this group only. No bans or device data deletion are added. */
  public static void applyAdminCleanup(Context context, GroupId.V2 groupId, Set<ACI> members, Set<ServiceId> bans, boolean sendToMembers, Runnable precondition) throws Exception {
    if (members.isEmpty() && bans.isEmpty()) return;
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId)) {
      editor.gatewayPrecondition = precondition;
      editor.cleanupMembers(members, bans, sendToMembers);
    }
  }

  public static GroupManager.GroupActionResult apply(Context context, GroupId.V2 groupId, Recipient applicant, String operation, Runnable precondition) throws Exception {
    precondition.run();
    try (GroupManagerV2.GroupEditor editor = new GroupManagerV2(context).edit(groupId)) {
      editor.gatewayPrecondition = precondition;
      switch (operation) {
        case "ADD":
          var current = SignalDatabase.groups().requireGroup(groupId).requireV2GroupProperties().getDecryptedGroup();
          if (current.members.stream().anyMatch(m -> m.aciBytes.equals(applicant.requireAci().toByteString())) ||
              current.pendingMembers.stream().anyMatch(m -> m.serviceIdBytes.equals(applicant.requireAci().toByteString()))) return null;
          return editor.addMembers(Collections.singleton(applicant.getId()));
        case "APPROVE":
          return editor.approveRequests(Collections.singleton(applicant.getId()));
        case "DENY":
          editor.denyRequests(Collections.singleton(applicant.getId()), false);
          break;
        case "REMOVE":
          removeMember(editor, applicant.requireAci());
          break;
        case "CLEANUP":
          var group = SignalDatabase.groups().requireGroup(groupId).requireV2GroupProperties().getDecryptedGroup();
          boolean member = group.members.stream().anyMatch(m -> m.aciBytes.equals(applicant.requireAci().toByteString()));
          if (member) {
            removeMember(editor, applicant.requireAci());
          } else {
            for (var pending : group.pendingMembers) {
              if (pending.serviceIdBytes.equals(applicant.requireAci().toByteString())) {
                editor.revokeInvites(Recipient.self().requireAci(), Collections.singleton(new UuidCiphertext(pending.serviceIdCipherText.toByteArray())), true);
              }
            }
          }
          break;
        default: throw new IllegalArgumentException("Unknown Gateway operation");
      }
      return null;
    }
  }
}
