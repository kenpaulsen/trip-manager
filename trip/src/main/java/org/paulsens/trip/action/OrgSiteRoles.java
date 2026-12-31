package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.function.Supplier;
import org.paulsens.trip.site.SiteContext;

/**
 * The org-site roles as pages and beans ask for them (docs/org-admin.md, "Org-site roles", 2026-12): Org Editor
 * ({@code editor}), Org Web Dev ({@code webdev}, implies Org Editor) and Documents Admin ({@code docAdmin}). The
 * privilege test itself is {@link Caller#isOrgEditor} / {@link Caller#isOrgWebDev}; this adds the door each page
 * opens, which is that role alone: being the organization's admin opens none of them.
 *
 * <p>Here rather than on {@code OrgCommands}, which sits at the checkstyle line cap.
 */
@Named("siteRoles")
@ApplicationScoped
public class OrgSiteRoles {

    @Inject
    private OrgCommands orgs;

    private Supplier<Caller> callerSource = Caller::bound;

    /** Org Editor of this organization (web devs and site admins included). */
    public boolean isEditor(final String orgId) {
        return callerSource.get().isOrgEditor(orgId);
    }

    /** Org Web Dev of this organization (site admins included). */
    public boolean isWebDev(final String orgId) {
        return callerSource.get().isOrgWebDev(orgId);
    }

    /** The shared site's media editor, or an Org Editor on their org's own site. */
    public boolean mediaEditorHere() {
        return callerSource.get().isEditorHere(PrivilegeCommands.MEDIA_ADMIN);
    }

    /** The shared site's content editor, or an Org Editor on their org's own site. */
    public boolean contentEditorHere() {
        return callerSource.get().isEditorHere(PrivilegeCommands.CONTENT_ADMIN);
    }

    /** Any site editor here, media or content: whoever gets the edit-mode toggle and the Admin menu for it. */
    public boolean anyEditorHere() {
        return mediaEditorHere() || contentEditorHere();
    }

    /** The shared site's template author (global {@code contentAdmin}), or an Org Web Dev on their org's site. */
    public boolean webDevHere() {
        return callerSource.get().isWebDevHere();
    }

    /**
     * {@code emailAdmin} of the organization whose own site this is; site admins pass. The organization's row
     * alone: a site-wide {@code emailAdmin} row opens no site's templates page, and on a shared host nobody but
     * a site admin passes.
     */
    public boolean emailAdminHere() {
        final Caller caller = callerSource.get();
        final SiteContext site = SiteContext.current();
        return caller.isSiteAdmin()
                || (site.isOrg() && caller.has(PrivilegeCommands.EMAIL_ADMIN, site.orgId().getValue()));
    }

    /** Documents Admin of this organization: the Administrative Documents page. */
    public boolean canManageDocuments(final String orgId) {
        return orgId != null && !orgId.isBlank() && callerSource.get().has(PrivilegeCommands.DOC_ADMIN, orgId);
    }

    /** The Editable Pages list: the organization's Org Editors. */
    public boolean canEditSitePages(final String orgId) {
        return OrgSaveScope.SITE_PAGES.allows(orgs, orgId);
    }

    /** The site's own settings (the tabs a web dev sees, the palettes, the uploads): Org Web Devs. */
    public boolean canConfigureSite(final String orgId) {
        return OrgSaveScope.SITE_CONFIG.allows(orgs, orgId);
    }

    /** Seam for tests. */
    void setCallerSource(final Supplier<Caller> source) {
        this.callerSource = source;
    }

    /** Seam for tests. */
    void setOrgs(final OrgCommands orgs) {
        this.orgs = orgs;
    }
}
