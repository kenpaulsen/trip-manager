package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Creds;
import org.paulsens.trip.model.OrgMember;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.TestPeople;

import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * People, organizations and callers for the tests of the cross-tenant rules (who may change a sign-in, link a
 * family, remove a member, search a picker). Everything is saved through the real DAO and commands, with REAL
 * privilege checks: these rules are about which rows exist, so a stubbed check would prove nothing.
 */
public final class TenancyFixtures {

    private TenancyFixtures() {
    }

    public static String unique() {
        return TestPeople.unique();
    }

    /**
     * Runs {@code body} as a request to {@code site}: no actor and no credentials, only the site the request came
     * in on, which is what the tenancy rules read. Every test that binds a site calls one of the three flavors
     * here ({@link #runOnSite} for a body with no result, the next one down to bind a reader's language too), so
     * a change to how a request binds its site is made in this file alone. A body that throws nothing checked
     * needs no {@code throws}. A test that binds something more (an actor, as {@code OrgSelfJoinTest} does)
     * builds its own {@code RequestContext}.
     */
    public static <T, X extends Throwable> T onSite(final SiteContext site,
            final ScopedValue.CallableOp<T, X> body) throws X {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site)).call(body);
    }

    /** {@link #onSite(SiteContext, ScopedValue.CallableOp)} for a reader whose language is {@code locale}. */
    public static <T, X extends Throwable> T onSite(final SiteContext site, final Locale locale,
            final ScopedValue.CallableOp<T, X> body) throws X {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site).withLocale(locale))
                .call(body);
    }

    /**
     * {@link #onSite(SiteContext, ScopedValue.CallableOp)} for a body with no result. A name of its own, because
     * an overload taking a {@code Runnable} would make every lambda call ambiguous.
     */
    public static void runOnSite(final SiteContext site, final Runnable body) {
        ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site)).run(body);
    }

    /** An organization's own site, for {@link #onSite}. Its name and host are made up and mean nothing. */
    public static SiteContext siteOf(final String orgId) {
        return SiteContext.org(Organization.Id.from(orgId), "tfsite", "tfsite.localhost");
    }

    /**
     * A saved person whose address is NOT a local-mode persona: an {@code admin*} or {@code user*} address is
     * answered a login by {@code FakeData} whatever the store holds, which would make "has no login" and "is
     * not a site admin" untestable.
     */
    public static Person savedPerson(final String tag) {
        final Person person = Person.builder().first(tag).last("T" + unique())
                .email("tf." + tag.toLowerCase(Locale.ROOT) + "." + unique() + "@example.com").build();
        return saved(person);
    }

    public static Person saved(final Person person) {
        return TestPeople.save(person);
    }

    public static Person reload(final Person person) {
        return DAO.getInstance().getPerson(person.getId(), Cached.NO).orElseThrow();
    }

    /** A stored login for this person with the given role ("user" or "admin"). */
    public static void giveLogin(final Person person, final String role) {
        assertTrue(DAO.getInstance().saveCreds(
                new Creds(person.getEmail(), person.getId(), role, "password01", null)));
    }

    public static Caller siteAdminCaller() {
        return new Caller(Person.Id.from("tf-admin-" + unique()), true, new AuditActor("admin@test", "admin"),
                new PrivilegeCommands());
    }

    /** A stored person signed in as a site administrator, for beans that resolve the caller's own row. */
    public static Caller siteAdminAs(final Person person) {
        return new Caller(person.getId(), true, new AuditActor(person.getEmail(), person.getId().getValue()),
                new PrivilegeCommands());
    }

    /** The person as an ordinary signed-in caller, holding whatever privilege rows the store has for them. */
    public static Caller callerFor(final Person person) {
        return new Caller(person.getId(), false, new AuditActor(person.getEmail(), person.getId().getValue()),
                new PrivilegeCommands());
    }

    public static OrgCommands asSiteAdmin() {
        return new OrgCommands(TenancyFixtures::siteAdminCaller);
    }

    public static OrgCommands orgsFor(final Person person) {
        return new OrgCommands(() -> callerFor(person));
    }

    public static Organization org(final String tag, final Person... members) {
        final Organization org = asSiteAdmin().createOrganization(tag + " " + unique(), null, null);
        assertNotNull(org);
        for (final Person member : members) {
            assertTrue(asSiteAdmin().addMember(org.getId().getValue(), member.getId()));
        }
        return org;
    }

    /**
     * A new organization whose one admin is this person, re-read so the answer carries the admin row. No
     * {@code addMember} first: {@code setOrgAdmin} alone is the sequence the org-admin tests are written against.
     */
    public static Organization orgWithAdmin(final Person orgAdmin) {
        final Organization org = asSiteAdmin().createOrganization("Org " + unique(), null, null);
        assertNotNull(org);
        assertTrue(asSiteAdmin().setOrgAdmin(org.getId().getValue(), orgAdmin.getId(), true));
        return reread(org);
    }

    /**
     * {@link #orgWithAdmin(Person)} whose admin also holds these org privileges there. An admin holds nothing by
     * being one, so a test about what a privilege's holder does says which one its person holds.
     */
    public static Organization orgWithAdmin(final Person orgAdmin, final String... bases) {
        final Organization org = orgWithAdmin(orgAdmin);
        grant(org, orgAdmin, bases);
        return org;
    }

    /** Grants a member of the org each of these org privileges, through the real grant path. */
    public static void grant(final Organization org, final Person person, final String... bases) {
        for (final String base : bases) {
            assertTrue(asSiteAdmin().grantOrgPrivilege(org.getId().getValue(), person.getId(), base), base);
        }
    }

    /** Gives a member of the trip's org this trip role, through the real grant path. */
    public static void tripRole(final Trip trip, final Person person, final String base) {
        assertTrue(asSiteAdmin().setTripRole(trip.getId(), person.getId(), base, true), base);
    }

    /** The organization as the store holds it now, past the cache. */
    public static Organization reread(final Organization org) {
        return DAO.getInstance().getOrganization(org.getId(), Cached.NO).orElseThrow();
    }

    /**
     * Sets, or with a null value clears, one organization's own override of a setting, written straight to the
     * stored row (no validation, so a test can also store what the settings page would refuse).
     */
    public static void orgSetting(final String orgId, final SettingDef def, final String valueOrNull)
            throws IOException {
        final Organization org = DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.NO)
                .orElseThrow();
        if (valueOrNull == null) {
            org.getSettingsOverrides().remove(def.getName());
        } else {
            org.getSettingsOverrides().put(def.getName(), valueOrNull);
        }
        assertTrue(DAO.getInstance().saveOrganization(org));
    }

    /**
     * Clears the organization's stored spending categories, written straight to the row: it then reads the old
     * fixed list ({@code SpendCategories.legacy()}), as an organization created before orgs had their own does.
     */
    public static void legacyCategories(final String orgId) throws IOException {
        final Organization org = DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.NO)
                .orElseThrow();
        org.setSpendCategories(null);
        assertTrue(DAO.getInstance().saveOrganization(org));
    }

    public static void addMember(final Organization org, final Person person) {
        assertTrue(asSiteAdmin().addMember(org.getId().getValue(), person.getId()));
    }

    /**
     * {@code trip}, made savable as a test's own fixture: an organization when it has none (the seeded CFPW: every
     * trip belongs to one) and an {@code org_members} row for each person on its roster (a roster holds members of
     * the trip's organization only; {@code TripDAO.saveTrip} refuses anyone else). The membership rows are written
     * straight to the table, so a roster id with no saved person works too. Returns the same trip, not saved.
     */
    public static Trip tenanted(final Trip trip) {
        if (trip.getOrgId() == null || trip.getOrgId().isBlank()) {
            trip.setOrgId(FakeData.CFPW_ORG_ID);
        }
        members(trip.getOrgId(), trip.getPeople());
        return trip;
    }

    /**
     * Each person a member of the org (idempotent), in BOTH stores the app keeps: the {@code org_members} row the
     * roster rule reads, and a saved person's {@code orgIds} edge, which their own trip list is read from.
     */
    public static void members(final String orgId, final List<Person.Id> people) {
        final Organization.Id org = Organization.Id.from(orgId);
        for (final Person.Id person : people) {
            if (person != null) {
                memberRow(org, person);
                memberEdge(org, person);
            }
        }
    }

    private static void memberRow(final Organization.Id org, final Person.Id person) {
        if (DAO.getInstance().getOrgMember(org, person, Cached.NO).isPresent()) {
            return;
        }
        try {
            assertTrue(DAO.getInstance().saveOrgMember(new OrgMember(org, person, LocalDateTime.now())));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void memberEdge(final Organization.Id org, final Person.Id person) {
        final Person saved = DAO.getInstance().getPerson(person, Cached.NO).orElse(null);
        if (saved == null || saved.getOrgIds().contains(org)) {
            return;
        }
        saved.getOrgIds().add(org);
        try {
            assertTrue(DAO.getInstance().savePerson(saved));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static void makeOrgAdmin(final Organization org, final Person person) {
        assertTrue(asSiteAdmin().setOrgAdmin(org.getId().getValue(), person.getId(), true));
    }

    public static void grantPeopleAdmin(final Organization org, final Person person) {
        assertTrue(asSiteAdmin().grantOrgPrivilege(org.getId().getValue(), person.getId(),
                PrivilegeCommands.PEOPLE_ADMIN));
    }

    /**
     * The id of a saved trip that can carry ledger rows (it exists and has an organization, the seeded CFPW id),
     * for a test whose subject is the ROW: every new row must name such a trip
     * ({@code TransactionsCommands.tripProblem}). One per call, so tests never share books.
     */
    public static String ledgerTripId() {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Ledger " + unique()).build();
        trip.setOrgId(FakeData.CFPW_ORG_ID);
        try {
            assertTrue(DAO.getInstance().saveTrip(trip));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return trip.getId();
    }

    /**
     * A saved trip a month out that can carry ledger rows (it has an organization, the seeded CFPW one), with
     * this roster: for a test of who may read or write a trip's books.
     */
    public static Trip ledgerTrip(final Person.Id... roster) {
        final Trip trip = tenanted(Trip.builder().id(UUID.randomUUID().toString()).title("Books " + unique())
                .startDate(LocalDateTime.now().plusDays(30)).people(new ArrayList<>(List.of(roster))).build());
        try {
            assertTrue(DAO.getInstance().saveTrip(trip));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return trip;
    }

    /** A saved trip owned by the org (a canonical UUID id: privilege scopes refuse anything else). */
    public static Trip tripOwnedBy(final Organization owner, final Person... roster) {
        final Trip trip = Trip.builder().id(UUID.randomUUID().toString()).title("Trip " + unique())
                .people(new ArrayList<>(List.of(roster).stream().map(Person::getId).toList())).build();
        trip.setOrgId(owner.getId().getValue());
        tenanted(trip);
        try {
            assertTrue(DAO.getInstance().saveTrip(trip));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return trip;
    }
}
