package org.paulsens.trip.action;

import java.util.HashSet;
import java.util.Set;
import org.paulsens.trip.config.OrgSettingsTabs;
import org.paulsens.trip.model.Organization;

/**
 * The part of an organization's row a site role may save (owner, 2026-12-02; docs/org-admin.md, "Org-site
 * roles"). The organization's admins save the whole row through {@link OrgCommands#saveOrganization}; an Org Web
 * Dev saves the site's settings ({@link #SITE_CONFIG}) and an Org Editor its Editable Pages ({@link #SITE_PAGES}),
 * and nothing else. A role save starts from an uncached read of the stored row and carries over ONLY its own fields
 * from the edited copy, so a field this enum does not name (an admin, the allow-list, a processor, one added
 * later) can never ride along. Here rather than on {@code OrgCommands}, which sits at the checkstyle line cap.
 */
public enum OrgSaveScope {
    /** Organization Settings as an Org Web Dev sees them: Profile (not Shared sites), Appearance, Email. */
    SITE_CONFIG {
        @Override
        boolean admits(final Caller caller, final String orgId) {
            return caller.isOrgWebDev(orgId);
        }

        @Override
        void carry(final Organization from, final Organization to) {
            to.setName(from.getName());
            to.setAbbreviation(from.getAbbreviation());
            to.setContactEmail(from.getContactEmail());
            to.setDefaultMailDomain(from.getDefaultMailDomain());
            to.setSharedSiteRegisterTarget(from.getSharedSiteRegisterTarget());
            to.setBrandColors(from.getBrandColors());
            to.setCustomPalettes(from.getCustomPalettes());
            // A palette delete also drops the site setting that named it (CustomPalettes.deleted): the web dev's
            // own setting keys ride along, and no other override can (OrgSettingsTabs.webDevMayWrite).
            final Set<String> keys = new HashSet<>(from.getSettingsOverrides().keySet());
            keys.addAll(to.getSettingsOverrides().keySet());
            keys.stream().filter(OrgSettingsTabs::webDevMayWrite).forEach(key -> carryOverride(from, to, key));
        }
    },
    /** The Editable Pages list, its starter seeding and each page's chosen stylesheet: an Org Editor's. */
    SITE_PAGES {
        @Override
        boolean admits(final Caller caller, final String orgId) {
            return caller.isOrgEditor(orgId);
        }

        @Override
        void carry(final Organization from, final Organization to) {
            to.setSitePages(from.getSitePages());
            to.setSitePagesSeededAt(from.getSitePagesSeededAt());
            to.setPageStylesheets(from.getPageStylesheets());
        }
    };

    abstract boolean admits(Caller caller, String orgId);

    private static void carryOverride(final Organization from, final Organization to, final String key) {
        final String value = from.getSettingsOverrides().get(key);
        if (value == null) {
            to.getSettingsOverrides().remove(key);
        } else {
            to.getSettingsOverrides().put(key, value);
        }
    }

    /** Whether the caller may make this scope's edits: the org's admins (and site admins), or this role's holder. */
    public boolean allows(final OrgCommands orgs, final String orgId) {
        final Caller caller = orgs.caller();
        return orgs.canManageOrg(orgId) || caller != null && orgId != null && !orgId.isBlank() && admits(caller, orgId);
    }

    abstract void carry(Organization from, Organization to);

    /**
     * Saves {@code edited}: the whole row for the org's admins (and site admins), this scope's fields alone for a
     * holder of this scope's role, a refusal for anyone else ({@link OrgCommands#saveOrganization} says why).
     */
    public boolean save(final OrgCommands orgs, final Organization edited) {
        if (edited == null || edited.getId() == null) {
            return orgs.saveOrganization(edited);
        }
        final String orgId = edited.getId().getValue();
        if (orgs.canManageOrg(orgId) || !allows(orgs, orgId)) {
            return orgs.saveOrganization(edited);
        }
        final Organization base = orgs.freshOrg(orgId);
        if (base == null) {
            return orgs.saveOrganization(edited);
        }
        base.setVersion(edited.getVersion());
        carry(edited, base);
        return orgs.saveAuthorized(base);
    }
}
