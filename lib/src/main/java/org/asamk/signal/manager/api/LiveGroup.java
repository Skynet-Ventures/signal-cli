package org.asamk.signal.manager.api;

import java.util.List;

/**
 * Group state as returned by the server.
 *
 * @param members ACIs of all full members, with an empty string for each member without a valid ACI
 * @param admins  same as members, but only those with the administrator role
 */
public record LiveGroup(
        GroupIdV2 groupId, boolean isMember, int revision, String title, List<String> members, List<String> admins
) {

    public static LiveGroup notMember(final GroupIdV2 groupId) {
        return new LiveGroup(groupId, false, 0, null, List.of(), List.of());
    }
}
