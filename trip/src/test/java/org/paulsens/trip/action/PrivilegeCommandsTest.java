package org.paulsens.trip.action;

import java.util.List;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class PrivilegeCommandsTest {
    private final PrivilegeCommands privCmds = new PrivilegeCommands();
    private final Person.Id noAccess = FakeData.getFakePeople().get(0).getId();
    private final Person.Id hasAccess1 = FakeData.getFakePeople().get(1).getId();
    private final Person.Id hasAccess2 = FakeData.getFakePeople().get(2).getId();

    @Test
    public void deleteRemovesExactlyOneRowAndAnswersFalseOnAMiss() {
        final String scope = java.util.UUID.randomUUID().toString();
        final Privilege doomed = privCmds.createPrivilege("del" + RandomData.genAlpha(8), "doomed", scope,
                List.of(hasAccess1));
        final Privilege survivor = privCmds.createPrivilege("keep" + RandomData.genAlpha(8), "kept", scope,
                List.of(hasAccess2));
        assertTrue(privCmds.savePrivilege(doomed));
        assertTrue(privCmds.savePrivilege(survivor));

        assertTrue(privCmds.deletePrivilege(doomed.getName(), scope));
        assertEquals(privCmds.getPrivilege(doomed.getName(), scope), Privilege.NONE, "The row is gone");
        assertEquals(privCmds.getPrivilege(survivor.getName(), scope).getPeople(), List.of(hasAccess2),
                "Its partition neighbour survives (removeOne, never a partition invalidate)");
        assertFalse(privCmds.deletePrivilege(doomed.getName(), scope), "Deleting a miss reports false");
        assertFalse(privCmds.deletePrivilege("  ", scope));
    }

    @Test
    public void knownBasesAnswerPerScopeKind() {
        assertEquals(privCmds.knownBases("GLOBAL"), PrivilegeCommands.GLOBAL_BASES);
        assertEquals(privCmds.knownBases("TRIP"), PrivilegeCommands.TRIP_SCOPED_BASES);
        assertEquals(privCmds.knownBases("ORG"), PrivilegeCommands.ORG_SCOPED_BASES);
        assertEquals(privCmds.knownBases(null), PrivilegeCommands.GLOBAL_BASES);
        assertEquals(privCmds.knownBases("ACCOMMODATION"), PrivilegeCommands.ACCOMMODATION_SCOPED_BASES);
        assertTrue(PrivilegeCommands.ORG_SCOPED_BASES.contains(PrivilegeCommands.LODGING_ADMIN)
                && PrivilegeCommands.GLOBAL_BASES.contains(PrivilegeCommands.LODGING_ADMIN)
                && PrivilegeCommands.ORG_HUB_BASES.contains(PrivilegeCommands.LODGING_ADMIN),
                "lodgingAdmin is both org-scoped (offers, reservations) and global (every hotel), like auditAdmin");
        // viewFinances MOVED to org scope (2026-11): offered for an organization, never as a global grant. It
        // opens the org dashboard like every org grant since its Trips card lists the trips whose money it reads.
        assertTrue(privCmds.knownBases("ORG").contains(PrivilegeCommands.VIEW_FINANCES));
        assertFalse(privCmds.knownBases("GLOBAL").contains(PrivilegeCommands.VIEW_FINANCES));
        assertFalse(privCmds.knownBases("TRIP").contains(PrivilegeCommands.VIEW_FINANCES));
        assertEquals(PrivilegeCommands.ORG_HUB_BASES, PrivilegeCommands.ORG_SCOPED_BASES,
                "every org-scoped base opens the dashboard");
        assertEquals(privCmds.baseDescription(PrivilegeCommands.VIEW_FINANCES),
                "Read the money of every trip of the organization (ledgers, reports, budgets and expenses), "
                        + "listed on the organization's Trips page");
        for (final String base : privCmds.knownBases("ACCOMMODATION")) {
            assertFalse(privCmds.baseDescription(base).isBlank(), "Missing description: " + base);
        }
    }

    /**
     * The org-site roles (2026-12): Org Editor, Org Web Dev and Documents Admin are org-scoped only; the shared
     * site's contentAdmin and mediaAdmin, and jsWebDev (site admins grant it), are global only. A leftover
     * org-scoped contentAdmin row grants nothing, so no org page may offer the name again.
     */
    @Test
    public void theOrgSiteRolesAreOrgScopedAndTheSharedSiteEditorsGlobalOnly() {
        for (final String base : List.of(PrivilegeCommands.EDITOR, PrivilegeCommands.WEBDEV,
                PrivilegeCommands.DOC_ADMIN)) {
            assertTrue(PrivilegeCommands.ORG_SCOPED_BASES.contains(base), base + " is org-scoped");
            assertTrue(PrivilegeCommands.ORG_HUB_BASES.contains(base), base + " opens the org dashboard");
            assertFalse(PrivilegeCommands.GLOBAL_BASES.contains(base), base + " is never global");
            assertFalse(privCmds.baseDescription(base).isBlank(), "Missing description: " + base);
        }
        for (final String base : List.of(PrivilegeCommands.CONTENT_ADMIN, PrivilegeCommands.MEDIA_ADMIN,
                PrivilegeCommands.JS_WEB_DEV)) {
            assertTrue(PrivilegeCommands.GLOBAL_BASES.contains(base), base + " is global");
            assertFalse(PrivilegeCommands.ORG_SCOPED_BASES.contains(base), base + " is no longer org-scoped");
            assertFalse(PrivilegeCommands.ORG_HUB_BASES.contains(base), base + " opens no org dashboard");
        }
        assertEquals(PrivilegeCommands.ORG_EDITOR_BASES, List.of(PrivilegeCommands.EDITOR, PrivilegeCommands.WEBDEV),
                "a web dev is an Org Editor too");
        assertEquals(List.of(PrivilegeCommands.EDITOR, PrivilegeCommands.WEBDEV, PrivilegeCommands.DOC_ADMIN,
                PrivilegeCommands.JS_WEB_DEV), List.of("editor", "webdev", "docAdmin", "jsWebDev"),
                "the stored base names");
    }

    @Test
    public void isOrgEditorTakesEditorOrWebDevOfThatOrganizationOnly() {
        final String org = java.util.UUID.randomUUID().toString();
        final String otherOrg = java.util.UUID.randomUUID().toString();
        final Person.Id editor = TestCallers.grant(PrivilegeCommands.EDITOR, org);
        final Person.Id webDev = TestCallers.grant(PrivilegeCommands.WEBDEV, org);
        final Person.Id docAdmin = TestCallers.grant(PrivilegeCommands.DOC_ADMIN, org);
        final Person.Id legacyContent = TestCallers.grant(PrivilegeCommands.CONTENT_ADMIN, org);

        assertTrue(privCmds.isOrgEditor(org, editor));
        assertTrue(privCmds.isOrgEditor(org, webDev), "webdev implies Org Editor");
        assertFalse(privCmds.isOrgEditor(org, docAdmin), "Documents Admin edits no page");
        assertFalse(privCmds.isOrgEditor(org, legacyContent), "a leftover org-scoped contentAdmin grants nothing");
        assertFalse(privCmds.isOrgEditor(otherOrg, editor), "another organization's editor");
        assertFalse(privCmds.isOrgEditor(null, editor));
        assertFalse(privCmds.isOrgEditor(" ", editor));
        assertFalse(privCmds.isOrgEditor(org, null));
    }

    @Test
    public void everyCanonicalBaseHasADescriptionAndCustomNamesHaveNone() {
        for (final String base : privCmds.knownBases("GLOBAL")) {
            assertFalse(privCmds.baseDescription(base).isBlank(), "Missing description: " + base);
        }
        for (final String base : privCmds.knownBases("TRIP")) {
            assertFalse(privCmds.baseDescription(base).isBlank(), "Missing description: " + base);
        }
        for (final String base : privCmds.knownBases("ORG")) {
            assertFalse(privCmds.baseDescription(" " + base + " ").isBlank(), "Untrimmed lookup: " + base);
        }
        assertEquals(privCmds.baseDescription("someCustomEditorPriv"), "");
        assertEquals(privCmds.baseDescription(null), "");
    }

    @Test
    public void badGetPrivNameReturnsNull() {
        final String name = RandomData.genAlpha(15);
        privCmds.getPrivilege(name, null);
    }

    @Test
    public void canGetExistingPriv() {
        final Privilege before = getTestPriv();
        assertTrue(privCmds.savePrivilege(before));
        final Privilege after = privCmds.getPrivilege(before.getName(), null);
        assertEquals(after, before);
    }

    @Test
    public void testCheck() {
        final Privilege priv = getTestPriv();
        assertTrue(privCmds.savePrivilege(priv));
        assertTrue(privCmds.check(priv.getName(), null, hasAccess1));
        assertTrue(privCmds.check(priv.getName(), null, hasAccess1));
        assertFalse(privCmds.check(priv.getName(), null, noAccess));
    }

    @Test
    public void testAdd() {
        final Privilege priv = getTestPriv();
        assertTrue(privCmds.savePrivilege(priv));
        assertFalse(privCmds.check(priv.getName(), null, noAccess));
        privCmds.add(priv.getName(), null, noAccess);
        assertTrue(privCmds.check(priv.getName(), null, noAccess));
    }

    @Test
    public void testRemove() {
        final Privilege priv = getTestPriv();
        assertEquals(priv.getPeople().size(), 2);
        assertTrue(privCmds.savePrivilege(priv));
        assertTrue(privCmds.check(priv.getName(), null, hasAccess2));
        privCmds.remove(priv.getName(), null, hasAccess2);
        assertFalse(privCmds.check(priv.getName(), null, hasAccess2));
        final Privilege after = privCmds.getPrivilege(priv.getName(), null);
        assertEquals(after.getPeople().size(), 1);
        assertFalse(privCmds.check(priv.getName(), null, hasAccess2));
        assertFalse(privCmds.check(priv.getName(), null, noAccess));
        assertTrue(privCmds.check(priv.getName(), null, hasAccess1));
    }

    @Test
    public void canGetGlobalPrivs() {
        DAO.getInstance().clearAllCaches();
        // Test privileges have plain (non-UUID) names, so they land in the global partition.
        final Privilege priv1 = getTestPriv();
        assertTrue(privCmds.savePrivilege(priv1));
        final Privilege priv2 = getTestPriv();
        assertTrue(privCmds.savePrivilege(priv2));
        final List<Privilege> privs = privCmds.getGlobalPrivileges();
        assertEquals(privs.size(), 2);
        assertTrue(privs.contains(priv1));
        assertTrue(privs.contains(priv2));
    }

    @Test
    public void tripScopedPrivsListByTrip() {
        DAO.getInstance().clearAllCaches();
        final String tripId = java.util.UUID.randomUUID().toString();
        final Privilege tripPriv = privCmds.createPrivilege("tripMgr", "Manage", tripId, List.of(hasAccess1));
        assertTrue(privCmds.savePrivilege(tripPriv));
        final Privilege globalPriv = getTestPriv();
        assertTrue(privCmds.savePrivilege(globalPriv));
        // The trip partition holds only the trip privilege; the global partition holds only the global one.
        final List<Privilege> tripPrivs = privCmds.getTripPrivileges(tripId);
        assertEquals(tripPrivs.size(), 1);
        assertEquals(tripPrivs.get(0).getName(), "tripMgr");
        assertEquals(tripPrivs.get(0).getTripId(), tripId);
        assertTrue(privCmds.getGlobalPrivileges().contains(globalPriv));
        assertFalse(privCmds.getGlobalPrivileges().contains(tripPriv));
    }

    @Test
    public void canCreateAGlobalPrivilege() {
        final String name = RandomData.genAlpha(5);
        final String description = RandomData.genAlpha(7);
        final Privilege priv = privCmds.createPrivilege(
                name, description, null, List.of(hasAccess1, hasAccess2, noAccess));
        assertNotNull(priv);
        assertEquals(priv.getPeople().size(), 3);
        assertEquals(priv.getName(), name);
        assertNull(priv.getTripId());
        assertEquals(priv.getDescription(), description);
    }

    @Test
    public void createTripPrivilegeAppendsTripId() {
        final String tripId = java.util.UUID.randomUUID().toString();
        final Privilege priv = privCmds.createPrivilege("tripView", "desc", tripId, List.of(hasAccess1));
        assertEquals(priv.getName(), "tripView");
        assertEquals(priv.getTripId(), tripId);
        assertEquals(priv.getId(), "tripView" + tripId);
    }

    @Test
    public void tripScopedCheckAddRemoveUseNameAndTripId() {
        DAO.getInstance().clearAllCaches();
        final String tripId = java.util.UUID.randomUUID().toString();
        assertTrue(privCmds.savePrivilege(privCmds.createPrivilege("tripMgr", "desc", tripId, List.of(hasAccess1))));
        // Same base name resolves per-trip; the caller never builds the combined key.
        assertTrue(privCmds.check("tripMgr", tripId, hasAccess1));
        assertFalse(privCmds.check("tripMgr", tripId, noAccess));
        // A different trip's privilege of the same base name is independent.
        assertFalse(privCmds.check("tripMgr", java.util.UUID.randomUUID().toString(), hasAccess1));
        assertTrue(privCmds.add("tripMgr", tripId, noAccess));
        assertTrue(privCmds.check("tripMgr", tripId, noAccess));
        assertTrue(privCmds.remove("tripMgr", tripId, noAccess));
        assertFalse(privCmds.check("tripMgr", tripId, noAccess));
        assertEquals(privCmds.getPrivilege("tripMgr", tripId).getTripId(), tripId);
        assertEquals(privCmds.getOrCreate("tripMgr", tripId, "x").getPeople(), List.of(hasAccess1));
    }

    /** The retired ids are in no base list, so no editor, roster or allow-list offers one, and none is described. */
    @Test
    public void theRetiredIdsAreInNoBaseListAndTheHotelOperatorIsNamed() {
        for (final String retired : List.of("lodgingManager", "privilegeAdmin", "eventAdmin")) {
            for (final String kind : List.of("GLOBAL", "TRIP", "ORG", "ACCOMMODATION")) {
                assertFalse(privCmds.knownBases(kind).contains(retired), retired + " is offered for " + kind);
            }
            assertEquals(privCmds.baseDescription(retired), "", retired + ": no canonical copy");
            assertFalse(PrivilegeCommands.isKnown(retired, null), retired);
            assertFalse(PrivilegeCommands.isKnown(retired, java.util.UUID.randomUUID().toString()), retired);
            assertEquals(privCmds.displayName(retired, "GLOBAL"), retired, "unnamed: shown as stored");
        }
        assertEquals(PrivilegeCommands.ACCOMMODATION_ROLE_NAME, "Hotel Operator");
        assertEquals(privCmds.displayName(PrivilegeCommands.ACCOMMODATION_ADMIN, "ACCOMMODATION"), "Hotel Operator");
        assertTrue(privCmds.baseDescription(PrivilegeCommands.ACCOMMODATION_ADMIN).startsWith("Operate this hotel"),
                "the description says what the operator does, every trip included");
        assertEquals(PrivilegeCommands.ACCOMMODATION_ADMIN, "accommodationAdmin", "the stored base name is unchanged");
    }

    /**
     * The Store's two privileges (docs/store.md, "Access"): org-scoped, so the hub and the People page pick them
     * up like any other; and opt-in, the one list that keeps them out of every allow-list.
     */
    @Test
    public void theStoresPrivilegesAreOrgScopedOptInAndNowhereElse() {
        final List<String> store = List.of(PrivilegeCommands.STORE_ADMIN, PrivilegeCommands.STORE_ITEMS);
        assertEquals(store, List.of("storeAdmin", "storeItems"), "the stored base names");
        assertEquals(PrivilegeCommands.OPT_IN_BASES, List.of(PrivilegeCommands.ADD_CONFERENCE,
                PrivilegeCommands.STORE_ADMIN, PrivilegeCommands.STORE_ITEMS),
                "the opt-in bases: Conference Creator (the Conferences add-on) and the Store's two");
        assertEquals(PrivilegeCommands.ORG_SCOPED_BASES.subList(PrivilegeCommands.ORG_SCOPED_BASES.size() - 2,
                PrivilegeCommands.ORG_SCOPED_BASES.size()), store, "the last two org-scoped bases");
        assertTrue(PrivilegeCommands.ORG_HUB_BASES.containsAll(store), "a store grant opens the org dashboard");
        assertTrue(privCmds.knownBases("ORG").containsAll(store), "the org privilege editor names them");
        for (final String base : store) {
            assertTrue(org.paulsens.trip.model.Organization.isOptInBase(base), "the model's mapping is the source");
            for (final String kind : List.of("GLOBAL", "TRIP", "ACCOMMODATION")) {
                assertFalse(privCmds.knownBases(kind).contains(base), base + " is offered for " + kind);
            }
            assertFalse(PrivilegeCommands.TRIP_SCOPED_BASES.contains(base));
            assertFalse(PrivilegeCommands.ORG_EDITOR_BASES.contains(base), "a store grant edits no site");
        }
        for (final String base : PrivilegeCommands.ORG_SCOPED_BASES) {
            assertEquals(PrivilegeCommands.OPT_IN_BASES.contains(base),
                    store.contains(base) || PrivilegeCommands.ADD_CONFERENCE.equals(base),
                    base + ": no other org base is opt-in");
        }
        // A base that is both site-wide and per organization is stamped with what it means at that scope.
        assertEquals(privCmds.stampedDescription("auditAdmin", "GLOBAL"), "Read and export every audit trail");
        assertEquals(privCmds.stampedDescription("auditAdmin", "ORG"), "Read the organization's audit trail");
        assertEquals(privCmds.stampedDescription("auditAdmin", null), privCmds.stampedDescription("auditAdmin"));
        assertEquals(privCmds.stampedDescription("addTrip", "GLOBAL"), privCmds.stampedDescription("addTrip"),
                "a base with one meaning has one description");
        assertEquals(privCmds.stampedDescription("noSuchBase", "GLOBAL"), "");
        assertEquals(privCmds.baseDescription(PrivilegeCommands.STORE_ADMIN),
                "Run the organization's store: settings, tax, policies, orders, refunds, reports and products");
        assertEquals(privCmds.baseDescription(PrivilegeCommands.STORE_ITEMS),
                "Manage the store's products and their pictures");
        assertEquals(PrivilegeCommands.canonicalDescription(" storeItems "),
                privCmds.baseDescription(PrivilegeCommands.STORE_ITEMS), "trimmed, with or without an instance");
    }

    /**
     * A row is created only under a name known at its scope: site-wide, the site-wide bases; at a trip, an
     * organization or a hotel, the bases scoped to one. A trip role stored site-wide would answer a page that
     * asks with a blank trip id.
     */
    @Test
    public void aNameIsKnownOnlyAtTheScopeItBelongsTo() {
        final String scope = java.util.UUID.randomUUID().toString();
        for (final String base : PrivilegeCommands.GLOBAL_BASES) {
            assertTrue(PrivilegeCommands.isKnown(base, null), base);
            assertTrue(PrivilegeCommands.isKnown(base, " "), base + ": blank is site-wide");
        }
        for (final String base : List.of(PrivilegeCommands.TRIP_VIEW, PrivilegeCommands.PEOPLE_ADMIN,
                PrivilegeCommands.ACCOMMODATION_ADMIN, PrivilegeCommands.VIEW_FINANCES)) {
            assertFalse(PrivilegeCommands.isKnown(base, null), base + " has no site-wide form");
            assertTrue(PrivilegeCommands.isKnown(base, scope), base);
        }
        for (final String base : List.of(PrivilegeCommands.CONFIG_ADMIN, PrivilegeCommands.CHAT_ADMIN,
                PrivilegeCommands.JS_WEB_DEV)) {
            assertFalse(PrivilegeCommands.isKnown(base, scope), base + " is site-wide only");
        }
        assertTrue(PrivilegeCommands.isKnown(PrivilegeCommands.LODGING_ADMIN, scope), "both site-wide and scoped");
        assertFalse(PrivilegeCommands.isKnown("someTypedName", null));
        assertFalse(PrivilegeCommands.isKnown("someTypedName", scope));
        assertFalse(PrivilegeCommands.isKnown(null, scope));
        assertTrue(privCmds.knownName(PrivilegeCommands.CONFIG_ADMIN, ""), "the page's spelling of the same rule");
        assertFalse(privCmds.knownName("", ""), "a blank create names nothing");
    }

    /** The privilege editor's name menu: the display name, then the stored id. */
    @Test
    public void theEditorsMenuShowsTheDisplayNameBesideTheStoredId() {
        assertEquals(privCmds.menuLabel(PrivilegeCommands.LODGING_ADMIN, "GLOBAL"),
                "Hotel Directory Admin (lodgingAdmin)");
        assertEquals(privCmds.menuLabel(PrivilegeCommands.LODGING_ADMIN, "ORG"), "Lodging Admin (lodgingAdmin)");
        assertEquals(privCmds.menuLabel(PrivilegeCommands.CHAT_ADMIN, null), "Chat Admin (chatAdmin)");
        assertEquals(privCmds.menuLabel(PrivilegeCommands.CHAT_MGR, "TRIP"), "Chat Moderator (chatMgr)");
        assertEquals(privCmds.menuLabel("someTypedName", "TRIP"), "someTypedName");
        assertEquals(privCmds.menuLabel("someTypedName", "ACCOMMODATION"), "someTypedName");
        assertTrue(privCmds.baseDescription(PrivilegeCommands.CHAT_ADMIN)
                .startsWith("Moderate any trip's chat (remove"));
    }

    /**
     * A page with no trip to name asks about a trip role with a blank id (the trip photos and contacts pages).
     * A row of the role's name stored site-wide must not answer that: it would open the page for every trip.
     */
    @Test
    public void aTripRoleAskedAboutWithNoTripIsHeldByNobody() {
        final Person.Id holder = Person.Id.newInstance();
        final String trip = java.util.UUID.randomUUID().toString();
        for (final String role : PrivilegeCommands.TRIP_SCOPED_BASES) {
            assertTrue(privCmds.savePrivilege(privCmds.createPrivilege(role, "site-wide", null, List.of(holder))));
            try {
                assertTrue(privCmds.holds(role, null, holder), role + ": the row is there, and still lists");
                for (final String noTrip : java.util.Arrays.asList(null, "", " ")) {
                    assertFalse(privCmds.check(role, noTrip, holder), role + " with no trip named");
                    assertFalse(privCmds.isAuthorized(null, null, role, noTrip), role + ": a page's own gate");
                }
                assertFalse(privCmds.check(role, trip, holder), role + ": and it is no grant on a trip");
            } finally {
                assertTrue(privCmds.deletePrivilege(role, null));
            }
        }
        final Person.Id manager = TestCallers.grant(PrivilegeCommands.TRIP_MGR, trip);
        assertTrue(privCmds.check(PrivilegeCommands.TRIP_VIEW, trip, manager), "a role on a trip still answers");
        assertFalse(privCmds.check(PrivilegeCommands.TRIP_VIEW, null, manager));
        // A site-wide privilege is asked about with no scope, and is not touched by the rule.
        final String siteWide = "site" + RandomData.genAlpha(8);
        final Person.Id global = TestCallers.grant(siteWide, null);
        assertTrue(privCmds.check(siteWide, null, global));
        assertTrue(privCmds.deletePrivilege(siteWide, null));
        assertTrue(privCmds.deletePrivilege(PrivilegeCommands.TRIP_MGR, trip));
    }

    /**
     * The privilege editor's Save on a stored row whose name is not known at its scope (a retired id, a trip role
     * stored site-wide): holders can be taken away, and nobody can be added.
     */
    @Test
    public void aStoredRowOfAnUnknownNameOnlyLosesHolders() {
        final Person.Id newcomer = Person.Id.newInstance();
        for (final String unknown : List.of("old" + RandomData.genAlpha(8), PrivilegeCommands.TRIP_FIN_VIEW)) {
            assertFalse(PrivilegeCommands.isKnown(unknown, null));
            assertFalse(privCmds.saveKeepingKnown(unknown, "made up", null, List.of()),
                    "a row of an unknown name is never created, even with nobody in it");
            assertEquals(privCmds.getPrivilege(unknown, null), Privilege.NONE);
            assertTrue(privCmds.savePrivilege(
                    privCmds.createPrivilege(unknown, "stored", null, List.of(hasAccess1, hasAccess2))));

            assertFalse(privCmds.saveKeepingKnown(unknown, "x", null, List.of(hasAccess1, hasAccess2, newcomer)),
                    "the stored holders plus one more");
            assertFalse(privCmds.saveKeepingKnown(unknown, "x", null, List.of(newcomer)), "one swapped in");
            assertEquals(privCmds.getPrivilege(unknown, null).getPeople(), List.of(hasAccess1, hasAccess2),
                    "a refusal writes nothing");
            assertEquals(privCmds.getPrivilege(unknown, null).getDescription(), "stored");

            assertTrue(privCmds.saveKeepingKnown(unknown, "fewer", null, List.of(hasAccess2)), "a removal");
            assertEquals(privCmds.getPrivilege(unknown, null).getPeople(), List.of(hasAccess2));
            assertEquals(privCmds.getPrivilege(unknown, null).getDescription(), "fewer");
            assertTrue(privCmds.saveKeepingKnown(unknown, "nobody", null, null), "emptied");
            assertTrue(privCmds.getPrivilege(unknown, null).getPeople().isEmpty());
            assertFalse(privCmds.saveKeepingKnown(unknown, "x", null, List.of(hasAccess1)), "and not refilled");
            assertTrue(privCmds.deletePrivilege(unknown, null));
        }
    }

    /** The same Save on a name known at its scope is an ordinary save: it creates the row and takes new holders. */
    @Test
    public void aKnownNameSavesWithNewHolders() {
        final String trip = java.util.UUID.randomUUID().toString();
        final Person.Id newcomer = Person.Id.newInstance();
        assertTrue(privCmds.saveKeepingKnown(PrivilegeCommands.TRIP_VIEW, "created", trip, List.of(hasAccess1)));
        assertTrue(privCmds.saveKeepingKnown(PrivilegeCommands.TRIP_VIEW, "grown", trip,
                List.of(hasAccess1, newcomer)));
        assertEquals(privCmds.getPrivilege(PrivilegeCommands.TRIP_VIEW, trip).getPeople(),
                List.of(hasAccess1, newcomer));
        assertTrue(privCmds.deletePrivilege(PrivilegeCommands.TRIP_VIEW, trip));
    }

    /**
     * The Save's three endings on real rows, told apart: the page has a sentence for each failure, and showed
     * "removals only" for a removal the store did not take.
     */
    @Test
    public void saveOutcomeTellsSavedRefusedAndFailedApart() {
        final String unknown = "old" + RandomData.genAlpha(8);
        final String trip = java.util.UUID.randomUUID().toString();
        final List<Person.Id> both = List.of(hasAccess1, hasAccess2);
        assertTrue(privCmds.savePrivilege(privCmds.createPrivilege(unknown, "stored", null, both)));

        assertEquals(privCmds.saveOutcome(unknown, "x", null, List.of(hasAccess1, noAccess)),
                PrivilegeCommands.SaveOutcome.REFUSED, "an unknown name would gain a holder");
        assertEquals(failingSave(unknown, null, List.of(hasAccess1)), PrivilegeCommands.SaveOutcome.FAILED,
                "a removal the rule allows, which the store did not take, is the store's failure");
        assertEquals(privCmds.getPrivilege(unknown, null).getPeople(), both, "neither wrote anything");
        assertEquals(failingSave(PrivilegeCommands.TRIP_VIEW, trip, both), PrivilegeCommands.SaveOutcome.FAILED,
                "and so is a known name's save");
        assertEquals(privCmds.getPrivilege(PrivilegeCommands.TRIP_VIEW, trip), Privilege.NONE);
        assertEquals(failingSave(unknown, null, List.of(noAccess)), PrivilegeCommands.SaveOutcome.REFUSED,
                "a refusal never reaches the store, failing or not");

        assertEquals(privCmds.saveOutcome(unknown, "fewer", null, List.of(hasAccess1)),
                PrivilegeCommands.SaveOutcome.SAVED);
        assertEquals(privCmds.getPrivilege(unknown, null).getPeople(), List.of(hasAccess1));
        assertFalse(privCmds.saveKeepingKnown(unknown, "x", null, both), "the boolean form: saved or not");
        assertEquals(privCmds.saveOutcomeName(unknown, "x", null, both), "REFUSED", "the word the page compares");
        assertEquals(privCmds.saveOutcomeName(unknown, "none", null, List.of()), "SAVED");
        assertTrue(privCmds.deletePrivilege(unknown, null));
    }

    /**
     * {@code saveOutcome} against a store whose privilege write throws. A bean made inside the mocked scope: it
     * takes its store when it is constructed, so {@code privCmds} would write to the real one.
     */
    private static PrivilegeCommands.SaveOutcome failingSave(final String name, final String scopeId,
            final List<Person.Id> people) {
        final DAO failing = Mockito.spy(DAO.getInstance());
        Mockito.doThrow(new IllegalStateException(StoreFailures.STORE_WORDS)).when(failing)
                .savePrivilege(ArgumentMatchers.any());
        try (MockedStatic<DAO> statics = Mockito.mockStatic(DAO.class, Mockito.CALLS_REAL_METHODS)) {
            statics.when(DAO::getInstance).thenReturn(failing);
            return new PrivilegeCommands().saveOutcome(name, "x", scopeId, people);
        }
    }

    private Privilege getTestPriv() {
        return new Privilege(RandomData.genAlpha(8), RandomData.genAlpha(18), List.of(hasAccess1, hasAccess2));
    }
}
