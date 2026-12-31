package org.paulsens.trip.action;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.reread;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The Store's two privileges are OPT-IN and outside every allow-list (owner decision, 2026-12-09;
 * {@code docs/store.md}, "Access"): an organization may grant {@code storeAdmin} and {@code storeItems} only once
 * a SITE administrator turned its store on, whatever its allow-list says, and no writer of the organization row
 * but that one switch can change the answer. Real commands, real privilege rows, the in-memory store.
 */
public class OrgStorePrivilegesTest {

    private static final List<String> STORE_BASES =
            List.of(PrivilegeCommands.STORE_ADMIN, PrivilegeCommands.STORE_ITEMS);

    // ------------------------------------------------------------------ off until a site administrator says so

    @Test
    public void aNeverRestrictedOrganizationMayNotGrantTheStoresPrivilegesUntilASiteAdminTurnsTheStoreOn() {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        TenancyFixtures.addMember(org, member);
        final OrgCommands asOrgAdmin = TenancyFixtures.orgsFor(orgAdmin);

        assertNull(reread(org).getGrantablePrivileges(), "the allow-list was never set: everything else is allowed");
        assertTrue(asOrgAdmin.grantableOrgPrivileges(orgId).contains(PrivilegeCommands.PEOPLE_ADMIN));
        for (final String base : STORE_BASES) {
            assertFalse(reread(org).mayGrant(base), base + " is not everything: it is opt-in");
            assertFalse(asOrgAdmin.grantOrgPrivilege(orgId, member.getId(), base), "the organization may not grant it");
            assertFalse(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(orgId, member.getId(), base),
                    "nor may a site administrator, who passes an allow-list but not a feature that is off");
            assertFalse(new PrivilegeCommands().check(base, orgId, member.getId()), "nothing was written");
        }
        assertEquals(storeBasesIn(asOrgAdmin.grantableOrgPrivileges(orgId)), List.of());
        assertEquals(storeBasesIn(basesOf(asOrgAdmin.addableOrgPrivs(orgId, member.getId()))), List.of(),
                "the People page offers no Store chip");
        assertEquals(storeBasesIn(rowBases(asOrgAdmin, orgId)), List.of(), "the Privileges tab lists no Store row");

        StoreTestOrgs.turnOn(org);

        assertEquals(storeBasesIn(asOrgAdmin.grantableOrgPrivileges(orgId)), STORE_BASES, "once on, both");
        assertEquals(storeBasesIn(basesOf(asOrgAdmin.addableOrgPrivs(orgId, member.getId()))), STORE_BASES,
                "and the People page's Add privilege list offers both chips");
        assertEquals(storeBasesIn(rowBases(asOrgAdmin, orgId)), STORE_BASES);
        assertTrue(asOrgAdmin.grantOrgPrivilege(orgId, member.getId(), PrivilegeCommands.STORE_ADMIN),
                "the organization's own admin grants it");
        assertTrue(new PrivilegeCommands().check(PrivilegeCommands.STORE_ADMIN, orgId, member.getId()));
        final List<Map<String, String>> held = asOrgAdmin.heldOrgPrivs(orgId, member.getId());
        assertEquals(basesOf(held), List.of(PrivilegeCommands.STORE_ADMIN));
        assertEquals(held.get(0).get("name"), "Store Admin", "the chip shows the display name");
        assertFalse(held.get(0).get("desc").isBlank(), "and its tooltip says what it lets the holder do");
        assertEquals(storeBasesIn(basesOf(asOrgAdmin.addableOrgPrivs(orgId, member.getId()))),
                List.of(PrivilegeCommands.STORE_ITEMS), "a held base leaves the Add list");
        final Map<String, String> names = asOrgAdmin.orgPrivilegeRows(orgId).stream().collect(
                Collectors.toMap(OrgCommands.OrgPrivilegeRow::base, OrgCommands.OrgPrivilegeRow::name));
        assertEquals(names.get(PrivilegeCommands.STORE_ADMIN), "Store Admin");
        assertEquals(names.get(PrivilegeCommands.STORE_ITEMS), "Store Catalog Editor");
    }

    // ------------------------------------------------------------------ outside the allow-list

    @Test
    public void noAllowListCanOfferOrWithholdTheStoresPrivileges() {
        final Person orgAdmin = savedPerson();
        final Organization off = orgWithAdmin(orgAdmin);
        final Organization on = orgWithAdmin(orgAdmin);
        StoreTestOrgs.turnOn(on);
        final OrgCommands siteAdmin = TenancyFixtures.asSiteAdmin();
        final OrgCommands asOrgAdmin = TenancyFixtures.orgsFor(orgAdmin);

        assertEquals(storeBasesIn(siteAdmin.allGrantableBases()), List.of(), "no allow-list checkbox names them");
        for (final String base : STORE_BASES) {
            assertFalse(new PrivilegeCommands().getAllowListOrgBases().contains(base), base + " has no checkbox");
            for (final Organization org : List.of(off, on)) {
                final String orgId = org.getId().getValue();
                assertFalse(siteAdmin.setGrantablePrivileges(orgId, List.of(PrivilegeCommands.ADD_TRIP, base)),
                        "an allow-list naming " + base + " is refused whole, the store on or off");
                assertNull(reread(org).getGrantablePrivileges(), "and nothing of it was stored");
            }
        }
        for (final Organization org : List.of(off, on)) {
            assertEquals(storeBasesIn(siteAdmin.effectiveGrantable(org.getId().getValue())), List.of(),
                    "a never-set allow-list ticks every box, and none of them is the Store's");
        }

        // A list that names one privilege, then the empty list ("nothing grantable"): the Store's two follow the
        // switch through both, on the organization that has it and on the one that has not.
        for (final List<String> allowList : List.of(List.of(PrivilegeCommands.ADD_TRIP), List.<String>of())) {
            for (final Organization org : List.of(off, on)) {
                assertTrue(siteAdmin.setGrantablePrivileges(org.getId().getValue(), allowList));
            }
            assertEquals(asOrgAdmin.grantableOrgPrivileges(on.getId().getValue()), plus(allowList, STORE_BASES),
                    "the allow-list's own bases, and the Store's two beside them: " + allowList);
            assertEquals(asOrgAdmin.grantableOrgPrivileges(off.getId().getValue()), allowList,
                    "an organization without the store gets only its allow-list: " + allowList);
            assertEquals(siteAdmin.effectiveGrantable(on.getId().getValue()), allowList,
                    "the checkboxes show the stored list and nothing of the Store");
        }
        final Person member = savedPerson();
        TenancyFixtures.addMember(on, member);
        assertTrue(asOrgAdmin.grantOrgPrivilege(on.getId().getValue(), member.getId(), PrivilegeCommands.STORE_ITEMS),
                "an EMPTY allow-list withholds everything else, never an opted-in feature's privilege");
        assertFalse(asOrgAdmin.grantOrgPrivilege(on.getId().getValue(), member.getId(), PrivilegeCommands.ADD_TRIP));
    }

    // ------------------------------------------------------------------ turning it off

    @Test
    public void turningTheStoreOffLeavesItsGrantsInPlaceAndInert() {
        final Person orgAdmin = savedPerson();
        final Person storeAdmin = savedPerson();
        final Person itemsHolder = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        TenancyFixtures.addMember(org, storeAdmin);
        TenancyFixtures.addMember(org, itemsHolder);
        StoreTestOrgs.turnOn(org);
        final OrgCommands asOrgAdmin = TenancyFixtures.orgsFor(orgAdmin);
        assertTrue(asOrgAdmin.grantOrgPrivilege(orgId, storeAdmin.getId(), PrivilegeCommands.STORE_ADMIN));
        assertTrue(asOrgAdmin.grantOrgPrivilege(orgId, itemsHolder.getId(), PrivilegeCommands.STORE_ITEMS));
        assertTrue(StoreTestOrgs.accessFor(storeAdmin).canManageStore(orgId));
        assertTrue(StoreTestOrgs.accessFor(itemsHolder).canManageItems(orgId));

        StoreTestOrgs.turnOff(org);

        assertFalse(StoreTestOrgs.accessFor(storeAdmin).canManageStore(orgId), "the grant is inert");
        assertFalse(StoreTestOrgs.accessFor(storeAdmin).canManageItems(orgId));
        assertFalse(StoreTestOrgs.accessFor(itemsHolder).canManageItems(orgId));
        assertFalse(StoreTestOrgs.asSiteAdmin().canManageStore(orgId), "nobody manages a store that is off");
        assertTrue(new PrivilegeCommands().holds(PrivilegeCommands.STORE_ADMIN, orgId, storeAdmin.getId()),
                "but the row was not deleted");
        assertFalse(new PrivilegeCommands().check(PrivilegeCommands.STORE_ADMIN, orgId, storeAdmin.getId()),
                "and the one check every gate asks says it is not in effect");
        assertTrue(new PrivilegeCommands().holds(PrivilegeCommands.STORE_ITEMS, orgId, itemsHolder.getId()));
        assertEquals(basesOf(asOrgAdmin.heldOrgPrivs(orgId, storeAdmin.getId())),
                List.of(PrivilegeCommands.STORE_ADMIN), "a held chip always shows, so it stays removable");
        assertEquals(storeBasesIn(basesOf(asOrgAdmin.addableOrgPrivs(orgId, itemsHolder.getId()))), List.of(),
                "nothing of the Store is offered any more");
        assertEquals(storeBasesIn(rowBases(asOrgAdmin, orgId)),
                List.of(PrivilegeCommands.STORE_ADMIN, PrivilegeCommands.STORE_ITEMS),
                "its rows stay on the Privileges tab while somebody holds them");
        assertTrue(asOrgAdmin.orgPrivilegeRows(orgId).stream()
                .filter(row -> PrivilegeCommands.STORE_ADMIN.equals(row.base()))
                .allMatch(OrgCommands.OrgPrivilegeRow::inert), "marked as held to no effect");
        assertFalse(asOrgAdmin.grantOrgPrivilege(orgId, itemsHolder.getId(), PrivilegeCommands.STORE_ADMIN));

        StoreTestOrgs.turnOn(org);

        assertTrue(StoreTestOrgs.accessFor(storeAdmin).canManageStore(orgId), "on again: the same grant works again");
        assertTrue(StoreTestOrgs.accessFor(itemsHolder).canManageItems(orgId));

        StoreTestOrgs.turnOff(org);
        assertTrue(asOrgAdmin.revokeOrgPrivilege(orgId, storeAdmin.getId(), PrivilegeCommands.STORE_ADMIN),
                "revoking is never refused, the store off included");
        assertFalse(new PrivilegeCommands().check(PrivilegeCommands.STORE_ADMIN, orgId, storeAdmin.getId()));
    }

    // ------------------------------------------------------------------ one writer

    @Test
    public void anOrganizationsOwnAdminCannotTurnItsStoreOnOrOff() {
        final Person orgAdmin = savedPerson();
        final Organization off = orgWithAdmin(orgAdmin);
        final Organization on = orgWithAdmin(orgAdmin);
        StoreTestOrgs.turnOn(on);
        final StoreAccess asOrgAdmin = StoreTestOrgs.accessFor(orgAdmin);

        assertEquals(TestFaces.growlsOf(new HashMap<>(),
                        () -> assertFalse(asOrgAdmin.setStoreAvailable(off.getId().getValue(), true))),
                List.of("Not allowed: Only a site administrator can turn an organization's store on or off."));
        assertFalse(StoreTestOrgs.storedAsOn(off));
        assertFalse(asOrgAdmin.setStoreAvailable(on.getId().getValue(), false), "nor off");
        assertTrue(StoreTestOrgs.storedAsOn(on));
        final StoreAccess anonymousSiteAdmin = new StoreAccess(
                () -> new Caller(null, true, AuditActor.system(), new PrivilegeCommands()));
        assertFalse(anonymousSiteAdmin.setStoreAvailable(off.getId().getValue(), true),
                "a site-admin flag with nobody signed in behind it is not a site administrator");
        assertFalse(StoreTestOrgs.storedAsOn(off));
    }

    /**
     * Every other writer of the organization row keeps the switch as it is stored and none can set it: an
     * edited copy saved by a site administrator (the organization's admin saves no whole row), the profile
     * form, a role's scoped save, the settings and allow-list writes, and the admin and membership changes.
     */
    @Test
    public void everyOtherWriterOfTheOrganizationRowKeepsTheStoreSwitchAndNoneCanSetIt() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person webDev = savedPerson();
        final Organization on = orgWithAdmin(orgAdmin);
        final Organization off = orgWithAdmin(orgAdmin);
        StoreTestOrgs.turnOn(on);
        for (final Organization org : List.of(on, off)) {
            TenancyFixtures.addMember(org, webDev);
            assertTrue(TenancyFixtures.asSiteAdmin().grantOrgPrivilege(org.getId().getValue(), webDev.getId(),
                    PrivilegeCommands.WEBDEV));
        }
        final OrgCommands asOrgAdmin = TenancyFixtures.orgsFor(orgAdmin);
        final OrgCommands asWebDev = TenancyFixtures.orgsFor(webDev);

        // An edited copy that says the opposite of what is stored, through each door an edited copy has.
        assertFalse(asOrgAdmin.saveOrganization(flipped(on)), "an org admin saves no whole row");
        assertFalse(asOrgAdmin.saveOrganization(flipped(off)));
        assertTrue(OrgSaveScope.SHARED_SITES.save(asOrgAdmin, flipped(on)), "what an admin does save");
        assertTrue(OrgSaveScope.TRIP_PARTNERS.save(asOrgAdmin, flipped(off)));
        assertSwitches(on, off, "an org admin's own scopes carry only the fields they name");
        assertTrue(TenancyFixtures.asSiteAdmin().saveOrganization(flipped(off)));
        assertTrue(TenancyFixtures.asSiteAdmin().saveOrganization(flipped(on)));
        assertSwitches(on, off, "not even a site administrator's whole-row save: the switch is the one writer");
        for (final Organization org : List.of(on, off)) {
            final Organization edited = flipped(org);
            edited.setAbbreviation("WD" + TenancyFixtures.unique().substring(0, 4));
            assertTrue(OrgSaveScope.SITE_CONFIG.save(asWebDev, edited), "an Org Web Dev's scoped save");
            assertEquals(reread(org).getAbbreviation(), edited.getAbbreviation(), "which did save its own field");
            assertTrue(OrgSaveScope.SITE_PAGES.save(asWebDev, flipped(org)), "and the Editable Pages scope");
        }
        assertSwitches(on, off, "a role's scoped save carries only the fields it names");

        // The writers that change one thing on a fresh read.
        for (final Organization org : List.of(on, off)) {
            final String orgId = org.getId().getValue();
            final Organization stored = reread(org);
            assertTrue(asWebDev.saveOrgEdits(orgId, stored.getName() + " renamed", "RN", "office@example.org"));
            assertTrue(asWebDev.saveOrgSettings(orgId, Map.of(KnownSettings.SITE_LANGUAGES.getName(), "en,es")));
            assertTrue(TenancyFixtures.asSiteAdmin().setGrantablePrivileges(orgId,
                    List.of(PrivilegeCommands.ADD_TRIP)));
            assertTrue(asOrgAdmin.setOrgAdmin(orgId, webDev.getId(), true));
            assertTrue(asOrgAdmin.setOrgAdmin(orgId, webDev.getId(), false));
            TenancyFixtures.orgSetting(orgId, KnownSettings.SITE_LANGUAGES, null);
        }
        assertSwitches(on, off, "the profile form, the settings, the allow-list and the admin seats");
        assertTrue(reread(on).getName().endsWith(" renamed"), "each of which did write");
        assertEquals(reread(on).getGrantablePrivileges(), List.of(PrivilegeCommands.ADD_TRIP));
    }

    // ------------------------------------------------------------------ helpers

    /** The stored row as an edited copy whose opt-in features say the OPPOSITE of what is stored. */
    private static Organization flipped(final Organization org) {
        final Organization copy = reread(org);
        copy.setOptInFeatures(copy.hasFeature(Organization.FEATURE_STORE) ? Set.of()
                : Set.of(Organization.FEATURE_STORE));
        return copy;
    }

    private static void assertSwitches(final Organization on, final Organization off, final String after) {
        assertEquals(reread(on).getOptInFeatures(), Set.of(Organization.FEATURE_STORE), "still on after " + after);
        assertEquals(reread(off).getOptInFeatures(), Set.of(), "still off after " + after);
    }

    private static List<String> storeBasesIn(final List<String> bases) {
        return bases.stream().filter(STORE_BASES::contains).toList();
    }

    private static List<String> basesOf(final List<Map<String, String>> defs) {
        return defs.stream().map(def -> def.get("base")).toList();
    }

    private static List<String> rowBases(final OrgCommands orgs, final String orgId) {
        return orgs.orgPrivilegeRows(orgId).stream().map(OrgCommands.OrgPrivilegeRow::base).toList();
    }

    private static List<String> plus(final List<String> first, final List<String> second) {
        return Stream.concat(first.stream(), second.stream()).toList();
    }
}
