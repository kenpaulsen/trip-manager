package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.config.OrgSettingsTabs;

/**
 * Who may open an organization's settings page ({@code admin/orgConfig.xhtml}), and which of its tabs each of
 * them is shown ({@code docs/org-admin.md}, "The settings page's door").
 *
 * <p>Each tab answers to whoever owns what is on it, and the page opens for whoever owns a tab, as the trip
 * editor does for its rows ({@link TripEditorDoor}): a tab on a page its owner cannot open is no grant at all.
 * An Org Web Dev owns Profile, Appearance, Home page, Chat and Email. An Email Admin owns the sending address,
 * which is on the Email tab. The organization's admins own what no privilege covers: Trips and money, Privileges
 * (who holds what), and on the Profile tab the Shared sites box and the trip partners. Being an admin shows no
 * other tab, and on the Profile tab changes nothing else.
 *
 * <p>Here rather than on {@code OrgCommands}, which sits at the checkstyle line cap.
 */
@Named("orgDoor")
@ApplicationScoped
public class OrgSettingsDoor {

    @Inject
    private OrgCommands orgs;

    /** Whether the signed-in user is shown any tab of this organization's settings page. */
    public boolean mayOpen(final String orgId) {
        return !tabs(orgId).isEmpty();
    }

    /** The keys of the tabs the signed-in user is shown, in page order ({@code OrgSettingsTabs.KEYS}). */
    public List<String> tabs(final String orgId) {
        return tabs(orgs, orgId);
    }

    /** Whether the signed-in user is shown this tab: what the page builds it by. */
    public boolean shows(final String orgId, final String key) {
        return key != null && tabs(orgId).contains(key.trim());
    }

    /** The position of the tab a {@code ?tab=} key names among the tabs shown; the first for one that is not. */
    public int tabIndex(final String orgId, final String key) {
        return OrgSettingsTabs.indexOf(key, tabs(orgId));
    }

    static List<String> tabs(final OrgCommands orgs, final String orgId) {
        return OrgSettingsTabs.KEYS.stream().filter(key -> owns(orgs, orgId, key)).toList();
    }

    private static boolean owns(final OrgCommands orgs, final String orgId, final String key) {
        return switch (key) {
            case OrgSettingsTabs.PROFILE -> OrgSaveScope.SITE_CONFIG.allows(orgs, orgId)
                    || OrgSaveScope.SHARED_SITES.allows(orgs, orgId);
            case OrgSettingsTabs.EMAIL -> OrgSaveScope.SITE_CONFIG.allows(orgs, orgId)
                    || OrgSaveScope.SENDING_ADDRESS.allows(orgs, orgId);
            case OrgSettingsTabs.TRIPS, OrgSettingsTabs.PRIVILEGES -> orgs.canManageOrg(orgId);
            default -> OrgSaveScope.SITE_CONFIG.allows(orgs, orgId);
        };
    }

    /**
     * Whether {@code orgs}' caller may write every setting override in {@code values}: a site administrator any of
     * them, an Org Web Dev the ones on its tabs ({@code OrgSettingsTabs.webDevMayWrite}), the organization's admins
     * the Trips and money ones ({@code OrgSettingsTabs.adminMayWrite}), and somebody who is both, either kind. One
     * key outside what the caller owns refuses the whole save.
     */
    static boolean mayWrite(final OrgCommands orgs, final String orgId, final Map<String, String> values) {
        final boolean webDev = OrgSaveScope.SITE_CONFIG.allows(orgs, orgId);
        final boolean admin = orgs.canManageOrg(orgId);
        if (!webDev && !admin) {
            return false;
        }
        return values == null || orgs.caller().isSiteAdmin() || values.keySet().stream().allMatch(
                key -> webDev && OrgSettingsTabs.webDevMayWrite(key) || admin && OrgSettingsTabs.adminMayWrite(key));
    }

    /** Seam for tests. */
    void setOrgs(final OrgCommands orgs) {
        this.orgs = orgs;
    }
}
