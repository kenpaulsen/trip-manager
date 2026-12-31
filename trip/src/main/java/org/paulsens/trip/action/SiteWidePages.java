package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.function.Supplier;

/**
 * The door of the three pages that show what belongs to no single organization: the people search over every
 * organization ({@code admin/people}), the media library of rows with no organization ({@code admin/media} as the
 * site library) and the audit trail of records with no organization ({@code admin/audit} as the site trail). Each
 * is a site administrator's alone, and a site administrator opens it from any host: no privilege row opens one,
 * a site-wide grant included, and neither does being an organization's admin (docs/org-admin.md, "Site-wide
 * pages").
 *
 * <p>An organization's own People page, Media card and Audit Trail card are that organization's and are not
 * asked about here.
 */
@Named("siteWide")
@ApplicationScoped
public class SiteWidePages {

    /**
     * The request-bound caller, as the other door beans read it ({@code OrgSiteRoles}, {@code MediaCommands}): the
     * media bean asks this rule from pages, the REST API and the upload servlet alike, and
     * {@code Caller.current()} answers only inside a Faces request. Both read the same session role, so an
     * administrator viewing as somebody is no site administrator to either.
     */
    private Supplier<Caller> callerSource = Caller::bound;

    /** Whether the signed-in caller may open a site-wide page: site administrators only. */
    public boolean isOpen() {
        return admits(callerSource.get());
    }

    /** {@link #isOpen} for an explicit caller: the one rule the page, the beans and the REST API ask. */
    public static boolean admits(final Caller caller) {
        return caller != null && caller.isAuthenticated() && caller.isSiteAdmin();
    }

    /** Seam for tests. */
    void setCallerSource(final Supplier<Caller> source) {
        this.callerSource = source;
    }
}
