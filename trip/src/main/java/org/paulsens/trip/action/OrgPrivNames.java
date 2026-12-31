package org.paulsens.trip.action;

import java.util.Locale;
import java.util.Map;
import org.paulsens.trip.i18n.Text;

/**
 * The display names of the privilege bases an organization grants, in the reader's language: the org-scoped ones
 * ("People Admin": the People page's chips, the Privileges tab, the privilege summaries, a page's "who can see it")
 * and the trip roles as the trip editor labels them. Here rather than on {@code OrgCommands}, which sits at the
 * checkstyle line cap.
 */
final class OrgPrivNames {

    /** Message keys of the org-scoped privilege bases' display names (the trip roster's labels). */
    private static final Map<String, String> KEYS = Map.ofEntries(
            Map.entry(PrivilegeCommands.PEOPLE_ADMIN, "feedback.orgCommands.privPeopleAdmin"),
            Map.entry(PrivilegeCommands.ADD_TRIP, "feedback.orgCommands.privTripCreator"),
            Map.entry(PrivilegeCommands.ADD_CONFERENCE, "feedback.orgCommands.privConferenceCreator"),
            Map.entry(PrivilegeCommands.EMAIL_ADMIN, "feedback.orgCommands.privEmailAdmin"),
            Map.entry(PrivilegeCommands.PAYMENTS_ADMIN, "feedback.orgCommands.privPaymentsAdmin"),
            Map.entry(PrivilegeCommands.EDITOR, "feedback.orgCommands.privOrgEditor"),
            Map.entry(PrivilegeCommands.WEBDEV, "feedback.orgCommands.privOrgWebDev"),
            Map.entry(PrivilegeCommands.DOC_ADMIN, "feedback.orgCommands.privDocAdmin"),
            Map.entry(PrivilegeCommands.AUDIT_ADMIN, "feedback.orgCommands.privAuditViewer"),
            Map.entry(PrivilegeCommands.LODGING_ADMIN, "feedback.orgCommands.privLodgingAdmin"),
            Map.entry(PrivilegeCommands.VIEW_FINANCES, "feedback.orgCommands.privOrgFinanceViewer"),
            Map.entry(PrivilegeCommands.STORE_ADMIN, "feedback.orgCommands.privStoreAdmin"),
            Map.entry(PrivilegeCommands.STORE_ITEMS, "feedback.orgCommands.privStoreCatalogEditor"));

    /** Message keys of the trip-scoped role bases' display names, as the trip editor labels them. */
    private static final Map<String, String> TRIP_ROLE_KEYS = Map.of(
            PrivilegeCommands.TRIP_MGR, "feedback.orgCommands.roleTripManager",
            PrivilegeCommands.TRIP_FIN_ADMIN, "feedback.orgCommands.roleTripFinanceAdmin",
            PrivilegeCommands.TRIP_FIN_VIEW, "feedback.orgCommands.roleTripFinanceViewer",
            PrivilegeCommands.TRIP_VIEW, "feedback.orgCommands.roleTripViewer",
            PrivilegeCommands.CHAT_MGR, "feedback.orgCommands.roleChatModerator",
            PrivilegeCommands.REGISTRATION_ADMIN, "feedback.orgCommands.roleRegistrationAdmin",
            PrivilegeCommands.CHECKIN_STAFF, "feedback.orgCommands.roleCheckinStaff");

    private OrgPrivNames() {
    }

    /** The trip editor's display name for a trip-scoped role base, or null when the base is not one. */
    static String tripRoleName(final String base) {
        return (base == null || !TRIP_ROLE_KEYS.containsKey(base)) ? null : roleLabel(base);
    }

    /** The role's display name in the reader's language, or the base itself when it has none. */
    static String roleLabel(final String base) {
        // A null is asked before the map is: Map.of throws on containsKey(null), and an empty role must reach
        // the caller's own refusal.
        return (base != null && TRIP_ROLE_KEYS.containsKey(base)) ? Text.get(TRIP_ROLE_KEYS.get(base)) : base;
    }

    /** A trip role's name in English, whoever reads it: the support notice about roles that could not be granted. */
    static String englishRoleName(final String base) {
        return Text.forLocale(Locale.ENGLISH, TRIP_ROLE_KEYS.get(base));
    }

    /** The display name of an org-scoped privilege base ("People Admin"), or the base itself when unnamed. */
    static String orgPrivName(final String base) {
        return KEYS.containsKey(base) ? Text.get(KEYS.get(base)) : base;
    }

    /** A trip role as a page lists it: its name, what it lets the holder do, and its base. */
    static Map<String, String> roleDef(final String base) {
        return Map.of("name", roleLabel(base), "desc", PrivilegeText.description(base), "base", base);
    }

    /** {@link #roleDef} for a role someone HOLDS, with whether it is inert ("true" / "false"). */
    static Map<String, String> heldRoleDef(final String base, final boolean inert) {
        return Map.of("name", roleLabel(base), "desc", PrivilegeText.description(base), "base", base,
                "inert", Boolean.toString(inert));
    }

    /** An org-scoped privilege as a page lists it: its name, what it lets the holder do, and its base. */
    static Map<String, String> privDef(final String base) {
        return Map.of("name", orgPrivName(base), "desc", PrivilegeText.description(base), "base", base);
    }

    /** {@link #privDef} for a privilege someone HOLDS, with whether it is inert ("true" / "false"). */
    static Map<String, String> heldPrivDef(final String base, final boolean inert) {
        return Map.of("name", orgPrivName(base), "desc", PrivilegeText.description(base), "base", base,
                "inert", Boolean.toString(inert));
    }
}
