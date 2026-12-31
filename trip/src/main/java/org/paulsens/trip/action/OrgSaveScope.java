package org.paulsens.trip.action;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.paulsens.trip.config.OrgSettingsTabs;
import org.paulsens.trip.model.Organization;

/**
 * The part of an organization's row each of its people may save (docs/org-admin.md, "Org-site roles" and "What
 * an org admin holds"). Only a site administrator saves the whole row ({@link OrgCommands#saveOrganization}).
 * An Org Web Dev saves the site's settings ({@link #SITE_CONFIG}), an Org Editor its Editable Pages
 * ({@link #SITE_PAGES}), an Email Admin the sending address ({@link #SENDING_ADDRESS}), and the organization's
 * admins the two things about it no privilege covers: its Shared sites consent ({@link #SHARED_SITES}) and its
 * trip partners ({@link #TRIP_PARTNERS}). Such a save starts from an uncached read of the stored row and carries
 * over ONLY its own fields from the edited copy, so a field this enum does not name (an admin, the allow-list, a
 * processor, one added later) can never ride along. Here rather than on {@code OrgCommands}, which sits at the
 * checkstyle line cap.
 */
public enum OrgSaveScope {
    /** Organization Settings as an Org Web Dev sees them: Profile (not Shared sites), Appearance, Email. */
    SITE_CONFIG {
        @Override
        boolean admits(final OrgCommands orgs, final String orgId) {
            return orgs.caller().isOrgWebDev(orgId);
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
        boolean admits(final OrgCommands orgs, final String orgId) {
            return orgs.caller().isOrgEditor(orgId);
        }

        @Override
        void carry(final Organization from, final Organization to) {
            to.setSitePages(from.getSitePages());
            to.setSitePagesSeededAt(from.getSitePagesSeededAt());
            to.setPageStylesheets(from.getPageStylesheets());
        }
    },
    /** Whether shared sites and Discover may list the organization's trips: its admins' consent to give. */
    SHARED_SITES {
        @Override
        boolean admits(final OrgCommands orgs, final String orgId) {
            return orgs.canManageOrg(orgId);
        }

        @Override
        void carry(final Organization from, final Organization to) {
            to.setAllowSharedSites(from.getAllowSharedSites());
        }
    },
    /** The organizations this one lets list its trips: its admins' to name. */
    TRIP_PARTNERS {
        @Override
        boolean admits(final OrgCommands orgs, final String orgId) {
            return orgs.canManageOrg(orgId);
        }

        @Override
        void carry(final Organization from, final Organization to) {
            to.setTripPartnerIds(from.getTripPartnerIds());
        }
    },
    /** The address the organization's mail goes out from: its Email Admin's choice. */
    SENDING_ADDRESS {
        @Override
        boolean admits(final OrgCommands orgs, final String orgId) {
            return orgs.caller().has(PrivilegeCommands.EMAIL_ADMIN, orgId);
        }

        @Override
        void carry(final Organization from, final Organization to) {
            to.setMailFromMode(from.getMailFromMode());
            to.setMailFrom(from.getMailFrom());
        }
    };

    abstract boolean admits(OrgCommands orgs, String orgId);

    private static void carryOverride(final Organization from, final Organization to, final String key) {
        final String value = from.getSettingsOverrides().get(key);
        if (value == null) {
            to.getSettingsOverrides().remove(key);
        } else {
            to.getSettingsOverrides().put(key, value);
        }
    }

    /**
     * Whether the caller may make this scope's edits: whoever this scope names, and a site administrator. Being
     * the organization's admin opens only the scopes that name its admins. A blank organization is nobody's.
     */
    public boolean allows(final OrgCommands orgs, final String orgId) {
        final Caller caller = orgs.caller();
        return caller != null && caller.isAuthenticated() && orgId != null && !orgId.isBlank()
                && admits(orgs, orgId);
    }

    abstract void carry(Organization from, Organization to);

    /**
     * Saves {@code edited}: the whole row for a site administrator, this scope's fields alone for whoever it
     * names, a refusal for anyone else ({@link OrgCommands#saveOrganization} says why).
     */
    public boolean save(final OrgCommands orgs, final Organization edited) {
        return saveAny(orgs, edited, this);
    }

    /**
     * {@link #save} for an edit that spans several scopes (the Profile tab holds a web dev's fields and the
     * admins' Shared sites box): the fields of every scope the caller may edit are stored, the rest are left as
     * they are stored now, and a caller who may edit none of them is refused.
     */
    public static boolean saveAny(final OrgCommands orgs, final Organization edited, final OrgSaveScope... scopes) {
        if (edited == null || edited.getId() == null || orgs.caller().isSiteAdmin()) {
            return orgs.saveOrganization(edited);
        }
        final String orgId = edited.getId().getValue();
        final List<OrgSaveScope> mine = Stream.of(scopes).filter(scope -> scope.allows(orgs, orgId)).toList();
        final Organization base = mine.isEmpty() ? null : orgs.freshOrg(orgId);
        if (base == null) {
            return orgs.saveOrganization(edited);
        }
        base.setVersion(edited.getVersion());
        mine.forEach(scope -> scope.carry(edited, base));
        return orgs.saveAuthorized(base);
    }
}
