package org.paulsens.trip.action;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.PaymentProcessorConfig.MethodSetting;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.SpendCategories;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.site.DomainProbe;
import org.paulsens.trip.site.SiteContext;
import org.paulsens.trip.util.RandomData;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;
import static org.paulsens.trip.action.TenancyFixtures.orgWithAdmin;
import static org.paulsens.trip.action.TenancyFixtures.reload;
import static org.paulsens.trip.action.TestCallers.grantsNothing;
import static org.paulsens.trip.action.TestCallers.holdingNothing;
import static org.paulsens.trip.util.TestPeople.savedPerson;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The org tenancy matrix. Every test drives the REAL command + DAO + in-memory store; only the caller (no
 * FacesContext in tests) is stood in for -- the {@link FamilyCommandsTest} pattern.
 */
public class OrgCommandsTest {
    private DAO dao;

    @BeforeClass
    public void init() {
        dao = DAO.getInstance();
    }

    // ------------------------------------------------------------------ create

    @Test
    public void siteAdminCreatesAnOrganization() {
        final Organization org = admin().createOrganization("Create " + unique(), "CR", "cr@example.com");
        assertNotNull(org);
        assertTrue(org.getVersion() > 0, "Created means persisted");
        assertNotNull(org.getCreated());
        assertNotNull(org.getCreatedBy());
        final Organization stored = DAO.getInstance().getOrganization(org.getId(), Cached.NO).orElseThrow();
        assertEquals(stored.getSpendCategories(), SpendCategories.newOrganization(),
                "a new organization stores its own short list: Airfare, Lodging, Leader in two parts, Misc");
    }

    @Test
    public void nonSiteAdminCannotCreateAnOrganization() throws IOException {
        assertNull(commandsFor(savedPerson()).createOrganization("Nope " + unique(), null, null));
    }

    @Test
    public void blankOrDuplicateNamesAreRefused() {
        final String name = "Dup " + unique();
        assertNotNull(admin().createOrganization(name, null, null));
        assertNull(admin().createOrganization(name.toUpperCase(java.util.Locale.ROOT), null, null),
                "Duplicate check is case-insensitive");
        assertNull(admin().createOrganization("   ", null, null));
        assertNull(admin().createOrganization(null, null, null));
    }

    // ------------------------------------------------------------------ visibility (the isolation matrix)

    @Test
    public void orgAdminSeesOnlyTheirOwnOrgAsManageable() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final Organization other = admin().createOrganization("Other " + unique(), null, null);

        final List<Organization> manageable = commandsFor(acmeAdmin).getManageableOrgs();
        assertTrue(manageable.contains(acme), "An org admin manages their own org");
        assertFalse(manageable.contains(other), "...and never sees another tenant's org as manageable");
    }

    /**
     * The Admin menu's per-org entries. A site admin gets none on a shared host (they use the Organizations
     * page, and one entry per tenant is not a menu), but on an organization's OWN site they get that org --
     * managing Acme from acme.unitetrip.com is exactly what that host is for.
     */
    @Test
    public void menuOrgsSkipsSiteAdminsOnSharedHostsButNotOnAnOrgsOwnSite() throws Exception {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final SiteContext acmeSite = SiteContext.org(acme.getId(), "acme-menu", "acme-menu.localhost");

        assertTrue(admin().menuOrgs().isEmpty(), "a site admin on a shared host gets no per-org entries");
        assertTrue(commandsFor(acmeAdmin).menuOrgs().contains(acme), "an org admin gets their own org");

        assertEquals(onSite(acmeSite, () -> admin().menuOrgs()), List.of(acme),
                "on the org's own site a site admin gets that org, and only that org");
        assertEquals(onSite(acmeSite, () -> commandsFor(acmeAdmin).menuOrgs()), List.of(acme));
    }

    /** The trip editor's Organization row: shown only when there is more than one org to pick from. */
    @Test
    public void anOrgChoiceNeedsTwoManageableOrgs() throws IOException {
        final Person acmeAdmin = savedPerson();
        orgWithAdmin(acmeAdmin);
        assertFalse(commandsFor(acmeAdmin).canChooseOrg(), "one org: nothing to choose");
        assertFalse(commandsFor(savedPerson()).canChooseOrg(), "no org at all");
        final Organization second = orgWithAdmin(savedPerson());
        assertTrue(admin().setOrgAdmin(second.getId().getValue(), acmeAdmin.getId(), true));
        assertTrue(commandsFor(acmeAdmin).canChooseOrg(), "two orgs: a choice");
        assertTrue(admin().canChooseOrg(), "a site admin manages every org");
    }

    @Test
    public void siteAdminManagesEveryOrg() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        assertTrue(admin().getManageableOrgs().contains(acme));
        assertTrue(admin().canManageOrg(acme.getId().getValue()));
    }

    @Test
    public void canManageOrgMatrix() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Person outsider = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);

        assertTrue(commandsFor(acmeAdmin).canManageOrg(acme.getId().getValue()));
        assertFalse(commandsFor(outsider).canManageOrg(acme.getId().getValue()));
        assertFalse(commandsFor(outsider).canManageOrg("no-such-org"));
        assertFalse(anonymous().canManageOrg(acme.getId().getValue()));
    }

    // ------------------------------------------------------------------ autocomplete

    @Test
    public void completeOrgsMatchesContainsIgnoreCaseOnNameAndAbbreviation() {
        final String marker = unique();
        final Organization org = admin().createOrganization("Pilgrim " + marker + " Tours", "ZZ" + marker,
                null);
        assertNotNull(org);

        final OrgCommands cmds = admin();
        assertTrue(cmds.completeOrgs("grim " + marker.toUpperCase(java.util.Locale.ROOT)).contains(org),
                "contains + ignore-case on the name");
        assertTrue(cmds.completeOrgs("zz" + marker).contains(org), "abbreviation matches too");
        assertTrue(cmds.completeOrgs("  ").contains(org), "blank query lists everything manageable");
        assertFalse(cmds.completeOrgs("no-such-" + unique()).contains(org));
    }

    // ------------------------------------------------------------------ membership

    @Test
    public void addMemberWritesTheRowAndSyncsTheBackPointer() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final Person traveler = savedPerson();

        assertTrue(commandsFor(acmeAdmin).addMember(acme.getId().getValue(), traveler.getId()));
        assertTrue(commandsFor(acmeAdmin).isMember(acme.getId().getValue(), traveler.getId()));
        assertTrue(reload(traveler).getOrgIds().contains(acme.getId()),
                "The derived Person.orgIds gains the org");
        assertTrue(commandsFor(acmeAdmin).addMember(acme.getId().getValue(), traveler.getId()),
                "Re-adding is an idempotent no-op");
        assertEquals(reload(traveler).getOrgIds().stream()
                .filter(acme.getId()::equals).count(), 1L, "...and never duplicates the back-pointer");
    }

    @Test
    public void outsiderCannotTouchAnotherOrgsMembership() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        final Person outsider = savedPerson();
        final Person traveler = savedPerson();

        assertFalse(commandsFor(outsider).addMember(acme.getId().getValue(), traveler.getId()));
        assertFalse(commandsFor(outsider).removeMember(acme.getId().getValue(), traveler.getId()));
        assertFalse(commandsFor(outsider).setOrgAdmin(acme.getId().getValue(), outsider.getId(), true));
    }

    @Test
    public void removeMemberEnforcesTheLastOrgRule() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final Person traveler = savedPerson();
        final OrgCommands cmds = commandsFor(acmeAdmin);
        assertTrue(cmds.addMember(acme.getId().getValue(), traveler.getId()));

        assertFalse(cmds.removeMember(acme.getId().getValue(), traveler.getId()),
                "Every person must keep at least one organization");

        // Once they belong somewhere else, removal is allowed and syncs the back-pointer.
        final Organization second = admin().createOrganization("Second " + unique(), null, null);
        assertTrue(admin().addMember(second.getId().getValue(), traveler.getId()));
        assertTrue(cmds.removeMember(acme.getId().getValue(), traveler.getId()));
        assertFalse(cmds.isMember(acme.getId().getValue(), traveler.getId()));
        assertEquals(reload(traveler).getOrgIds(), List.of(second.getId()));
    }

    @Test
    public void removingAnOrgAdminRequiresRevokingFirst() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        // A second admin, so revoking the first is not blocked by the last-admin rule below.
        assertTrue(admin().setOrgAdmin(acme.getId().getValue(), savedPerson().getId(), true));

        assertFalse(admin().removeMember(acme.getId().getValue(), acmeAdmin.getId()),
                "An admin member cannot be removed while still an admin");

        assertTrue(admin().setOrgAdmin(acme.getId().getValue(), acmeAdmin.getId(), false));
        // Still refused: last-org rule (the admin only belongs to acme). The refusal ORDER matters --
        // admin-ness is checked first, so this now trips the other rule.
        assertFalse(admin().removeMember(acme.getId().getValue(), acmeAdmin.getId()));
    }

    @Test
    public void theLastAdminCannotBeRevoked() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final String orgId = acme.getId().getValue();

        assertFalse(admin().setOrgAdmin(orgId, acmeAdmin.getId(), false),
                "Revoking the org's ONLY admin would lock every non-site-admin out");
        assertTrue(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().isAdmin(acmeAdmin.getId()));

        final Person second = savedPerson();
        assertTrue(admin().setOrgAdmin(orgId, second.getId(), true));
        assertTrue(commandsFor(acmeAdmin).setOrgAdmin(orgId, acmeAdmin.getId(), false),
                "Self-demotion is fine once another admin exists");
        assertFalse(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().isAdmin(acmeAdmin.getId()));
    }

    @Test
    public void removingANonMemberIsRefused() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        assertFalse(admin().removeMember(acme.getId().getValue(), savedPerson().getId()));
    }

    // ------------------------------------------------------------------ admins

    @Test
    public void grantingAdminAutoAddsMembership() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final Person promoted = savedPerson();

        assertTrue(commandsFor(acmeAdmin).setOrgAdmin(acme.getId().getValue(), promoted.getId(), true));
        assertTrue(commandsFor(acmeAdmin).isMember(acme.getId().getValue(), promoted.getId()),
                "Admins are members");
        assertTrue(commandsFor(promoted).canManageOrg(acme.getId().getValue()),
                "The grant is effective immediately");
        assertTrue(commandsFor(acmeAdmin).setOrgAdmin(acme.getId().getValue(), promoted.getId(), true),
                "Granting twice is a no-op");

        assertTrue(commandsFor(acmeAdmin).setOrgAdmin(acme.getId().getValue(), promoted.getId(), false));
        assertFalse(commandsFor(promoted).canManageOrg(acme.getId().getValue()));
    }

    // ------------------------------------------------------------------ edits

    @Test
    public void theWholeRowIsASiteAdminsAndAnOrgAdminSavesNoneOfIt() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final OrgCommands cmds = admin();

        final Organization edit = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        edit.setContactEmail("front-desk@acme.example");
        assertFalse(realPrivs(acmeAdmin).saveOrganization(edit), "An org admin holds no part of the row by being one");
        assertNull(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getContactEmail());
        assertTrue(cmds.saveOrganization(edit));

        final String renamed = "Renamed " + unique();
        final Organization rename = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        rename.setName(renamed);
        assertTrue(cmds.saveOrganization(rename), "A site admin renames any organization");
        assertEquals(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getName(), renamed);

        final Organization blank = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        blank.setName("  ");
        assertFalse(cmds.saveOrganization(blank), "A blank name is still refused");

        final Organization adminRename = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        adminRename.setName("Renamed " + unique());
        assertTrue(admin().saveOrganization(adminRename));
    }

    @Test
    public void anOutsiderCannotRenameSomeoneElsesOrganization() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        final OrgCommands outsider = commandsFor(savedPerson());
        assertFalse(outsider.saveOrgEdits(acme.getId().getValue(), "Seized " + unique(), null, null),
                "canManageOrg is the whole authorization, and an outsider fails it");
    }

    @Test
    public void aPagesMultiSelectValueNormalizesFromEveryShapeJsfLeavesBehind() {
        final OrgCommands cmds = admin();
        assertEquals(cmds.asStringList(null), List.of(), "nothing selected, nothing decoded");
        assertEquals(cmds.asStringList(new Object[] {"acme.test", " ", null, "beta.test"}),
                List.of("acme.test", "beta.test"), "a decoded selectMany hands back an Object[]");
        // The regression that mattered: a DISABLED selectMany never decodes, so the List initPage seeded
        // survives the post. util.asList took only an Object[], and its EL miss killed the whole save.
        assertEquals(cmds.asStringList(List.of("acme.test")), List.of("acme.test"));
        assertEquals(cmds.asStringList(List.of()), List.of());
        assertEquals(cmds.asStringList("acme.test"), List.of("acme.test"), "a lone value is a list of one");
    }

    @Test
    public void staleEditFailsWithoutClobbering() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final OrgCommands cmds = admin();

        final Organization stale = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        final Organization winner = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        winner.setContactEmail("winner@acme.example");
        assertTrue(cmds.saveOrganization(winner));

        stale.setContactEmail("loser@acme.example");
        assertFalse(cmds.saveOrganization(stale), "A lost race surfaces; it is never retried silently");
        assertEquals(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getContactEmail(),
                "winner@acme.example");
    }

    @Test
    public void savingAnUnknownOrUnsavedOrgIsRefused() {
        assertFalse(admin().saveOrganization(null));
        assertFalse(admin().saveOrganization(new Organization()),
                "Version 0 means never persisted -- creation goes through createOrganization");
    }

    // ------------------------------------------------------------------ lookups

    @Test
    public void lookupContractsHoldForUnknownIds() {
        assertNull(admin().findOrganization("no-such-org"));
        assertNull(admin().findOrganization("  "));
        assertNull(admin().findOrganization(null));
        assertNotNull(admin().getOrganization("no-such-org"), "Bean get* never answers null");
        assertEquals(admin().getOrganization("no-such-org").getVersion(), 0L, "...it answers a blank");
    }

    @Test
    public void membershipViewsResolve() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);

        assertTrue(commandsFor(acmeAdmin).getMembers(acme).stream()
                .anyMatch(p -> p.getId().equals(acmeAdmin.getId())));
        assertTrue(commandsFor(acmeAdmin).membershipsOf(reload(acmeAdmin)).contains(acme));
        assertTrue(commandsFor(acmeAdmin).membershipsOf(null).isEmpty());
        assertTrue(commandsFor(acmeAdmin).getMembers(null).isEmpty());
        assertFalse(commandsFor(acmeAdmin).isMember(null, acmeAdmin.getId()));
    }

    // ------------------------------------------------------------------ refusal tails

    @Test
    public void theDefaultConstructorWiresTheFacesCallerSource() {
        assertNotNull(new OrgCommands(), "CDI's no-arg path must construct without a FacesContext");
    }

    @Test
    public void anonymousCallersSeeAndManageNothing() {
        assertEquals(anonymous().getManageableOrgs(), List.of());
        assertEquals(anonymous().completeOrgs("acme"), List.of());
    }

    @Test
    public void unknownOrgIdsAreRefusedAcrossTheWriteApi() {
        final Person.Id somebody = Person.Id.newInstance();
        assertFalse(admin().addMember("no-such-org", somebody));
        assertFalse(admin().removeMember("no-such-org", somebody));
        assertFalse(admin().setOrgAdmin("no-such-org", somebody, true));
    }

    @Test
    public void unknownPeopleAreRefused() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        assertFalse(admin().addMember(acme.getId().getValue(), Person.Id.newInstance()),
                "A membership row must never anchor a person that does not exist");
        assertFalse(admin().setOrgAdmin(acme.getId().getValue(), Person.Id.newInstance(), true),
                "Granting admin to an unknown person fails at the auto-add");
        assertFalse(admin().addMember(acme.getId().getValue(), null));
    }

    @Test
    public void savingAVersionedButUnknownOrgIsRefused() {
        final Organization ghost = new Organization();
        ghost.setName("Ghost");
        ghost.setVersion(5L);
        assertFalse(admin().saveOrganization(ghost));
    }

    @Test
    public void blankNameOnSaveIsRefused() {
        final Organization org = admin().createOrganization("Blankable " + unique(), null, null);
        assertNotNull(org);
        final Organization edit = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        edit.setName("   ");
        assertFalse(admin().saveOrganization(edit));
    }

    @Test
    public void saveOrgEditsAppliesOntoAFreshRead() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.WEBDEV);
        final OrgCommands cmds = realPrivs(acmeAdmin);

        assertTrue(cmds.saveOrgEdits(acme.getId().getValue(), acme.getName(), "AI", "desk@acme.example"));
        final Organization stored = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        assertEquals(stored.getAbbreviation(), "AI");
        assertEquals(stored.getContactEmail(), "desk@acme.example");

        final String renamed = "Renamed " + unique();
        assertTrue(cmds.saveOrgEdits(acme.getId().getValue(), renamed, "AI", "desk@acme.example"),
                "The page-facing edit renames for an Org Web Dev too");
        assertEquals(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getName(), renamed);
        assertFalse(cmds.saveOrgEdits("no-such-org", "X", null, null));
        assertFalse(cmds.saveOrgEdits("  ", "X", null, null));
    }

    // ------------------------------------------------------------------ subdomain slugs (org sites)

    @Test
    public void aSiteAdminAssignsAndClearsASlugThroughTheProfileSave() throws IOException {
        final Organization org = admin().createOrganization("Sluggable " + unique(), null, null);
        final String slug = "s" + unique().toLowerCase(java.util.Locale.ROOT);
        assertTrue(admin().saveOrgEdits(org.getId().getValue(), org.getName(), null, null, null, null,
                "  " + slug.toUpperCase(java.util.Locale.ROOT) + "  "), "slugs normalize: trim + lowercase");
        assertEquals(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getSlug(), slug);
        assertEquals(admin().storedSlug(org.getId().getValue()), slug);

        assertTrue(admin().saveOrgEdits(org.getId().getValue(), org.getName(), null, null, null, null, " "),
                "blank clears the slug: the ONLINE downgrade to the shared-site tier");
        assertNull(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getSlug());
        assertEquals(admin().storedSlug(org.getId().getValue()), "");
    }

    @Test
    public void malformedReservedAndDuplicateSlugsAreRefused() throws IOException {
        final Organization org = admin().createOrganization("BadSlugs " + unique(), null, null);
        final String id = org.getId().getValue();
        assertFalse(admin().saveOrgEdits(id, org.getName(), null, null, null, null, "-bad"));
        assertFalse(admin().saveOrgEdits(id, org.getName(), null, null, null, null, "bad-"));
        assertFalse(admin().saveOrgEdits(id, org.getName(), null, null, null, null, "has.dots"));
        assertFalse(admin().saveOrgEdits(id, org.getName(), null, null, null, null, "x".repeat(64)));
        assertFalse(admin().saveOrgEdits(id, org.getName(), null, null, null, null, "api"),
                "reserved platform labels are never grantable");
        assertNull(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getSlug(),
                "a refused slug save must save NOTHING");

        final Organization other = admin().createOrganization("SlugOwner " + unique(), null, null);
        final String taken = "t" + unique().toLowerCase(java.util.Locale.ROOT);
        assertTrue(admin().saveOrgEdits(other.getId().getValue(), other.getName(), null, null, null, null,
                taken));
        assertFalse(admin().saveOrgEdits(id, org.getName(), null, null, null, null, taken),
                "a slug is unique across organizations");
        assertTrue(admin().saveOrgEdits(other.getId().getValue(), other.getName(), null, null, null, null,
                taken), "re-saving an org with its OWN slug is not a collision");
    }

    /** The mailbox rule on slugs grows after slugs are granted (static forwarding names arrive at run time): an org
     *  whose stored slug is now a reserved mailbox keeps saving its profile, and simply has no alias. */
    @Test
    public void anUnchangedSlugIsNotRecheckedAgainstTheMailboxRule() throws IOException {
        final Organization org = admin().createOrganization("Hostmaster " + unique(), null, null);
        final String id = org.getId().getValue();
        assertFalse(admin().saveOrgEdits(id, org.getName(), null, null, null, null, "hostmaster"),
                "premise: a new slug that is a reserved mailbox is refused");
        final Organization granted = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        granted.setSlug("hostmaster");
        assertTrue(dao.saveOrganization(granted), "stored before the mailbox rule named it");
        assertTrue(admin().saveOrgEdits(id, org.getName(), "HM", null, null, null, "hostmaster"),
                "the profile still saves with its own slug");
        assertEquals(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getAbbreviation(), "HM");
        assertNull(new OrgSendingAddress().aliasOf(dao.getOrganization(org.getId(), Cached.NO).orElseThrow()),
                "and it has no alias");
        assertTrue(admin().saveOrgEdits(id, org.getName(), "HM", null, null, null, " "), "the fixed slug, freed");
    }

    @Test
    public void anOrgAdminsSlugEditIsSilentlyIgnored() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        assertTrue(commandsFor(acmeAdmin).saveOrgEdits(acme.getId().getValue(), acme.getName(), null, null,
                null, null, "hijack"), "the save succeeds -- the slug field is ignored, not refused");
        assertNull(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getSlug(),
                "a subdomain is a public namespace grant: site-admin only, like mailDomains");
    }

    @Test
    public void memberCountCountsRowsWithoutResolvingPeople() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        assertEquals(admin().getMemberCount(acme), 1);
        assertTrue(admin().addMember(acme.getId().getValue(), savedPerson().getId()));
        assertEquals(admin().getMemberCount(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow()), 2);
        assertEquals(admin().getMemberCount(null), 0);
    }

    @Test
    public void completeOrgsToleratesAMissingAbbreviation() {
        final Organization org = admin().createOrganization("NoAbbr " + unique(), null, null);
        assertNotNull(org);
        assertTrue(admin().completeOrgs("noabbr").contains(org),
                "A null abbreviation must not break the contains matching");
    }

    // ------------------------------------------------------------------ processor configs (tenancy matrix)

    @Test
    public void aPaymentsAdminManagesOnlyTheirOwnOrgsProcessorConfigs() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final Organization other = orgWithAdmin(savedPerson(), PrivilegeCommands.PAYMENTS_ADMIN);
        final OrgCommands cmds = realPrivs(acmeAdmin);

        assertNotNull(cmds.saveProcessorConfig(acme.getId().getValue(), null, new ProcessorForm("Acme Fake", "FAKE",
                "SANDBOX", true, "client-1", "sb-client-1", 0, 0, null)));
        final List<org.paulsens.trip.model.PaymentProcessorConfig> mine =
                cmds.getProcessorConfigs(acme.getId().getValue());
        assertEquals(mine.size(), 1);
        assertEquals(mine.get(0).getLabel(), "Acme Fake");
        assertEquals(mine.get(0).getPublicConfig().get("clientId"), "client-1");

        assertEquals(cmds.getProcessorConfigs(other.getId().getValue()), List.of(),
                "Another tenant's configs are invisible");
        assertNull(cmds.saveProcessorConfig(other.getId().getValue(), null, new ProcessorForm("Sneaky", "FAKE",
                "SANDBOX", true, null, null, 0, 0, null)), "...and unwritable");
        assertNull(cmds.findProcessorConfig(other.getId().getValue(), mine.get(0).getId().getValue()),
                "The composite key means a foreign config id simply misses");
    }

    @Test
    public void processorEditsApplyOntoAFreshReadAndValidate() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final OrgCommands cmds = realPrivs(acmeAdmin);
        assertNotNull(cmds.saveProcessorConfig(acme.getId().getValue(), null, new ProcessorForm("Editable", "PAYPAL",
                "SANDBOX", true, null, null, 0, 0, null)));
        final String cfgId = cmds.getProcessorConfigs(acme.getId().getValue()).get(0).getId().getValue();

        assertNotNull(cmds.saveProcessorConfig(acme.getId().getValue(), cfgId, new ProcessorForm("Edited", "PAYPAL",
                "LIVE", false, "live-id", "sb-id", 350, 45, null)));
        assertNull(cmds.saveProcessorConfig(acme.getId().getValue(), cfgId, new ProcessorForm("Now Stripe", "STRIPE",
                "SANDBOX", true, "pk_live_1", "pk_test_1", 0, 0, null)),
                "a saved config keeps its type: its open payments' orders are PayPal's");
        final org.paulsens.trip.model.PaymentProcessorConfig edited =
                cmds.findProcessorConfig(acme.getId().getValue(), cfgId);
        assertEquals(edited.getLabel(), "Edited");
        assertEquals(edited.getType(), org.paulsens.trip.model.ProcessorType.PAYPAL);
        assertEquals(edited.getMode(), org.paulsens.trip.model.PaymentProcessorConfig.ProcessorMode.SANDBOX,
                "an edit never moves the mode: only Go live and back do (ProcessorSetupCommands)");
        assertFalse(edited.isEnabled());
        assertEquals(edited.getFeeBps(), 350);
        assertEquals(edited.getPublicConfig().get("clientId"), "live-id", "the refused type change stored nothing");

        assertNull(cmds.saveProcessorConfig(acme.getId().getValue(), cfgId, new ProcessorForm("  ", "PAYPAL", "LIVE",
                true, null, null, 0, 0, null)), "A blank label is refused");
        assertNull(cmds.saveProcessorConfig(acme.getId().getValue(), cfgId, new ProcessorForm("X", "NOT_A_TYPE", "LIVE",
                true, null, null, 0, 0, null)), "An unknown type is refused");
        assertNull(cmds.saveProcessorConfig(acme.getId().getValue(), "no-such-config", new ProcessorForm("X", "FAKE",
                "LIVE", true, null, null, 0, 0, null)));
    }

    @Test
    public void secretsRoundTripThroughTheStoreNeverTheRow() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final OrgCommands cmds = realPrivs(acmeAdmin);
        final ProcessorSetupCommands setup = new ProcessorSetupCommands(() -> TenancyFixtures.callerFor(acmeAdmin));
        final String orgId = acme.getId().getValue();
        assertNotNull(cmds.saveProcessorConfig(orgId, null,
                new ProcessorForm("Secretive", "FAKE", "SANDBOX", true, null, null, 0, 0, null)));
        final String cfgId = cmds.getProcessorConfigs(orgId).get(0).getId().getValue();

        assertFalse(secretSaved(cfgId, false));
        assertEquals(setup.save(orgId, cfgId, "Secretive", "FAKE", true, null, null, 0, 0, null, "live-secret", null,
                null, null), cfgId);
        assertTrue(secretSaved(cfgId, false));
        assertFalse(secretSaved(cfgId, true), "Blank sandbox secret left unchanged");
        setup.save(orgId, cfgId, "Secretive", "FAKE", true, null, null, 0, 0, null, "", "sb-secret", null, null);
        assertTrue(secretSaved(cfgId, true));
        assertTrue(secretSaved(cfgId, false), "Blank live secret left unchanged");

        assertNull(new ProcessorSetupCommands(() -> holdingNothing(savedPerson())).save(orgId, cfgId, "Stolen",
                "FAKE", true, null, null, 0, 0, null, "stolen", null, null, null), "Outsiders cannot write secrets");
        assertEquals(org.paulsens.trip.security.ProcessorSecrets.getInstance().get(cfgId)
                .get(KeySet.LIVE.secretField()), "live-secret", "the outsider's secret went nowhere");
        assertNull(cmds.findProcessorConfig(orgId, cfgId).getPublicConfig()
                .get("clientSecret"), "Secret material never lands in the row");
    }

    @Test
    public void stripeConfigsCarryWebhookSecretsAndNeedAPublishableKey() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final OrgCommands cmds = realPrivs(acmeAdmin);
        assertNull(cmds.saveProcessorConfig(acme.getId().getValue(), null, new ProcessorForm("Acme Stripe", "STRIPE",
                "LIVE", true, "  ", " ", 0, 0, null)), "Stripe needs a publishable key in at least one set");
        // Before Stripe verifies an account there is no live key yet: the sandbox key alone saves.
        final Organization newcomer = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final String early = cmds.saveProcessorConfig(newcomer.getId().getValue(), null,
                new ProcessorForm("Newcomer Stripe", "STRIPE", "LIVE", true, "", "pk_test_1", 0, 0, null));
        assertEquals(cmds.findProcessorConfig(newcomer.getId().getValue(), early).getSandboxPublicConfig()
                .get("clientId"), "pk_test_1", "the sandbox-only config saved");
        final String cfgId = cmds.saveProcessorConfig(acme.getId().getValue(), null,
                new ProcessorForm("Acme Stripe", "STRIPE", "SANDBOX", true, "pk_live_1", "pk_test_1", 0, 0, null));
        assertEquals(cfgId, cmds.getProcessorConfigs(acme.getId().getValue()).get(0).getId().getValue(),
                "the page needs the NEW config's id to store its secrets and show its webhook URL");
        assertNull(cmds.saveProcessorConfig(acme.getId().getValue(), null,
                new ProcessorForm(" ", "STRIPE", "SANDBOX", true,
                "pk_live_1", null, 0, 0, null)), "a refusal answers null");

        assertFalse(hookSaved(cfgId, false));
        final ProcessorSetupCommands setup = new ProcessorSetupCommands(() -> TenancyFixtures.callerFor(acmeAdmin));
        // The local stand-in's key: its account is read without the network.
        setup.save(acme.getId().getValue(), cfgId, "Acme Stripe", "STRIPE", true, "pk_live_1", "pk_test_1", 0, 0, null,
                "sk_live_fake1", null, " whsec_live ", null);
        assertTrue(secretSaved(cfgId, false));
        assertTrue(hookSaved(cfgId, false));
        assertFalse(hookSaved(cfgId, true), "blank leaves the sandbox webhook secret unset");
        final Map<String, String> stored = org.paulsens.trip.security.ProcessorSecrets.getInstance().get(cfgId);
        assertEquals(stored.get(KeySet.LIVE.webhookField()), "whsec_live", "pasted values are trimmed");
        assertEquals(stored.get(KeySet.LIVE.accountField()), "acct_fake", "the key's account is kept beside it");
        setup.save(acme.getId().getValue(), cfgId, "Acme Stripe", "STRIPE", true, "pk_live_1", "pk_test_1", 0, 0, null,
                null, null, null, "whsec_test");
        assertTrue(hookSaved(cfgId, true));

        assertEquals(OrgCommands.webhookUrl("https://acme.unitetrip.com", cfgId),
                "https://acme.unitetrip.com/api/webhooks/stripe/" + cfgId);
        assertNull(OrgCommands.webhookUrl(null, cfgId), "off-request there is no host to build on");
        assertNull(OrgCommands.webhookUrl("https://x", " "), "unsaved config = no URL yet");
        assertNull(cmds.webhookUrl(cfgId), "no FacesContext in a unit test");

        assertFalse(cmds.registerPaymentDomain(acme.getId().getValue(), "no-such-config", false));
        assertFalse(cmds.registerPaymentDomain(acme.getId().getValue(), cfgId, false),
                "no request host in a unit test");

        assertTrue(admin().deleteProcessorConfig(acme.getId().getValue(), cfgId));
        assertFalse(hookSaved(cfgId, false), "delete wipes the webhook secrets too");
        assertFalse(hookSaved(cfgId, true));
        assertFalse(secretSaved(cfgId, false));
        assertTrue(org.paulsens.trip.security.ProcessorSecrets.getInstance().get(cfgId).isEmpty(),
                "and the account kept beside the key");
    }

    @Test
    public void walletRegistrationIsStripeOnly() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final OrgCommands cmds = realPrivs(acmeAdmin);
        assertNotNull(cmds.saveProcessorConfig(acme.getId().getValue(), null, new ProcessorForm("Acme Fake", "FAKE",
                "SANDBOX", true, "x", "y", 0, 0, null)));
        final String cfgId = cmds.getProcessorConfigs(acme.getId().getValue()).get(0).getId().getValue();
        assertFalse(cmds.registerPaymentDomain(acme.getId().getValue(), cfgId, false));
        assertFalse(commandsFor(savedPerson()).registerPaymentDomain(acme.getId().getValue(), cfgId, false),
                "outsiders cannot register domains on someone else's account");
    }

    @Test
    public void testConnectionAndDeleteFollowTheRules() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final OrgCommands cmds = realPrivs(acmeAdmin);
        assertNotNull(cmds.saveProcessorConfig(acme.getId().getValue(), null, new ProcessorForm("Pingable", "FAKE",
                "SANDBOX", true, null, null, 0, 0, null)));
        final String cfgId = cmds.getProcessorConfigs(acme.getId().getValue()).get(0).getId().getValue();

        assertTrue(cmds.testProcessorConnection(acme.getId().getValue(), cfgId, false),
                "FAKE always pings OK");
        assertFalse(cmds.testProcessorConnection(acme.getId().getValue(), "no-such-config", false));

        assertFalse(cmds.deleteProcessorConfig(acme.getId().getValue(), cfgId),
                "Delete is site-admin only; org admins disable instead");
        assertTrue(admin().deleteProcessorConfig(acme.getId().getValue(), cfgId));
        assertNull(cmds.findProcessorConfig(acme.getId().getValue(), cfgId));
        assertFalse(admin().deleteProcessorConfig(acme.getId().getValue(), cfgId),
                "Deleting a missing config is refused, not silently OK");
    }

    /**
     * The processor save's audit line, through the REAL save (OrgEditAudit, review of 0ad8a98c F3 and F5): a save
     * that changes no price names none, even when it drops a legacy entry that held only an on-or-off switch; the
     * switch it cleared is named on its own; a changed price is named before and after.
     */
    @Test
    public void aProcessorSaveAuditsChangedPricesAndClearedSwitches() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final String orgId = acme.getId().getValue();
        final List<String> audited = new ArrayList<>();
        final OrgCommands cmds = recordingFor(acmeAdmin, audited);
        final Map<String, MethodSetting> klarna599 = Map.of("klarna", new MethodSetting(null, 599, 30, null));
        final String cfgId = cmds.saveProcessorConfig(orgId, null,
                new ProcessorForm("Audited", "FAKE", "SANDBOX", true, null, null, 290, 30, klarna599));
        assertNotNull(cfgId);

        // A row stored under the old per-config allow-list: Affirm switched off, with no price of its own.
        final PaymentProcessorConfig legacy = dao.getPaymentProcessorConfig(acme.getId(),
                PaymentProcessorConfig.Id.from(cfgId), Cached.NO).orElseThrow();
        legacy.setMethods(Map.of("klarna", new MethodSetting(null, 599, 30, null),
                "affirm", new MethodSetting(false, null, null, null)));
        assertTrue(dao.savePaymentProcessorConfig(legacy));
        audited.clear();

        assertNotNull(cmds.saveProcessorConfig(orgId, cfgId,
                new ProcessorForm("Relabeled", "FAKE", "SANDBOX", true, null, null, 290, 30, klarna599)));
        assertEquals(audited, List.of("Processor config 'Relabeled' (FAKE) saved; enabled=true"
                + "; method switches cleared: affirm off"), "same prices: no price summary, the switch apart");
        assertNull(dao.getPaymentProcessorConfig(acme.getId(), PaymentProcessorConfig.Id.from(cfgId), Cached.NO)
                .orElseThrow().getMethods().get("affirm"), "the save dropped it");

        assertNotNull(cmds.saveProcessorConfig(orgId, cfgId, new ProcessorForm("Relabeled", "FAKE", "SANDBOX", true,
                null, null, 300, 30, Map.of("klarna", new MethodSetting(null, 650, 30, null)))));
        assertEquals(audited.get(1), "Processor config 'Relabeled' (FAKE) saved; enabled=true; prices card 290 bps"
                + " + 30c, klarna 599 bps + 30c -> card 300 bps + 30c, klarna 650 bps + 30c");

        assertNotNull(cmds.saveProcessorConfig(orgId, cfgId, new ProcessorForm("Relabeled", "FAKE", "SANDBOX", false,
                null, null, 300, 30, Map.of("klarna", new MethodSetting(null, 650, 30, null)))));
        assertEquals(audited.get(2), "Processor config 'Relabeled' (FAKE) saved; enabled=false",
                "unchanged prices say nothing");
    }

    /** {@link #realPrivs}, recording each audit row's message in {@code audited} (the row is still written). */
    private static OrgCommands recordingFor(final Person person, final List<String> audited) {
        return new OrgCommands(() -> TenancyFixtures.callerFor(person)) {
            @Override
            void audit(final Caller current, final Organization about, final String message) {
                audited.add(message);
                super.audit(current, about, message);
            }
        };
    }

    // ------------------------------------------------------------------ payment config ladder

    @Test
    public void thePaymentLadderResolvesTripOverOrgOverSite() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final OrgCommands cmds = commandsFor(acmeAdmin);

        final org.paulsens.trip.model.Trip tripless = null;
        final org.paulsens.trip.model.TripPaymentConfig site = cmds.effectivePaymentConfig(tripless);
        assertEquals(site.getFeesPaidBy(), org.paulsens.trip.model.FeesPaidBy.ORGANIZATION,
                "The site rung ships ORGANIZATION");
        assertEquals(site.getConfirmationTemplateId(), "payment-confirmation");
        assertFalse(site.isPayable(), "No processor anywhere means not payable");

        // Org rung: defaults set on the org flow into its trips.
        final Organization freshOrg = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        freshOrg.getPaymentDefaults().setMailFrom("Org <no-reply@acme.example>");
        freshOrg.getPaymentDefaults().setFeesPaidBy(org.paulsens.trip.model.FeesPaidBy.PAYER);
        assertTrue(admin().saveOrganization(freshOrg));
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .id("ladder-" + unique()).title("Ladder").build();
        trip.setOrgId(acme.getId().getValue());
        final org.paulsens.trip.model.TripPaymentConfig viaOrg = cmds.effectivePaymentConfig(trip);
        assertEquals(viaOrg.getMailFrom(), "Org <no-reply@acme.example>");
        assertEquals(viaOrg.getFeesPaidBy(), org.paulsens.trip.model.FeesPaidBy.PAYER);

        // Trip rung wins over both.
        trip.getPaymentConfig().setFeesPaidBy(org.paulsens.trip.model.FeesPaidBy.ORGANIZATION);
        trip.getPaymentConfig().setMailFrom("Trip <trips@acme.example>");
        final org.paulsens.trip.model.TripPaymentConfig viaTrip = cmds.effectivePaymentConfig(trip);
        assertEquals(viaTrip.getMailFrom(), "Trip <trips@acme.example>");
        assertEquals(viaTrip.getFeesPaidBy(), org.paulsens.trip.model.FeesPaidBy.ORGANIZATION);
    }

    @Test
    public void tripEditorsPickFromTheirOrgsEnabledConfigsOnly() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin, PrivilegeCommands.PAYMENTS_ADMIN);
        final OrgCommands cmds = realPrivs(acmeAdmin);
        assertNotNull(cmds.saveProcessorConfig(acme.getId().getValue(), null, new ProcessorForm("On", "FAKE", "SANDBOX",
                true, null, null, 0, 0, null)));
        assertNotNull(cmds.saveProcessorConfig(acme.getId().getValue(), null,
                new ProcessorForm("Off", "FAKE", "SANDBOX", false, null, null, 0, 0, null)));

        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .id("choices-" + unique()).build();
        trip.setOrgId(acme.getId().getValue());
        // A non-org-admin (a plain trip editor) still sees the picker choices.
        final Person editor = savedPerson();
        final List<org.paulsens.trip.model.PaymentProcessorConfig> choices =
                commandsFor(editor).getConfigChoicesForTrip(trip);
        assertEquals(choices.size(), 1, "Enabled configs only");
        assertEquals(choices.get(0).getLabel(), "On");

        assertEquals(commandsFor(editor).getConfigChoicesForTrip(
                org.paulsens.trip.model.Trip.builder().id("orgless-" + unique()).build()), List.of(),
                "An org-less legacy trip has no choices");
        assertEquals(anonymous().getConfigChoicesForTrip(trip), List.of());
    }

    @Test
    public void extraTokenTextRoundTrips() {
        final OrgCommands cmds = admin();
        final org.paulsens.trip.model.TripPaymentConfig config =
                new org.paulsens.trip.model.TripPaymentConfig();
        cmds.applyTokensText(config, "officePhone=555-1212\nbroken line\n taxId = 12-345 \n");
        assertEquals(config.getExtraTokens(),
                java.util.Map.of("officePhone", "555-1212", "taxId", "12-345"),
                "Lines without '=' are ignored; keys and values trim");
        assertEquals(cmds.tokensToText(config.getExtraTokens()), "officePhone=555-1212\ntaxId=12-345");
        assertEquals(cmds.tokensToText(null), "");
        cmds.applyTokensText(config, null);
        assertTrue(config.getExtraTokens().isEmpty(), "Clearing the textarea clears the map");
        cmds.applyTokensText(null, "x=y");
    }

    @Test
    public void testSendFollowsTheEffectiveConfigAndRefusesLoudly() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final MailCommands mail = TestMail.accepting();
        final OrgCommands cmds = new OrgCommands(callerOf(acmeAdmin), () -> mail);

        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .id("mailtest-" + unique()).title("Mail Test Trip").build();
        trip.setOrgId(acme.getId().getValue());
        assertFalse(cmds.sendPaymentTestMail(trip, acmeAdmin.getEmail()),
                "No From address anywhere resolves to a loud refusal, not a broken send");

        trip.getPaymentConfig().setMailFrom("Trip <no-reply@unitetrip.com>");
        assertTrue(cmds.sendPaymentTestMail(trip, "  tester@example.org  "),
                "The test goes to the PROMPTED address, trimmed");
        // The trip's ORG is threaded through: a test send must resolve the same copy the live send does.
        Mockito.verify(mail).sendManagedTemplateForOrg(Mockito.eq("payment-confirmation"),
                Mockito.eq(acme.getId().getValue()), Mockito.any(), Mockito.anyMap(),
                Mockito.eq("tester@example.org"), Mockito.eq("Trip <no-reply@unitetrip.com>"),
                Mockito.any(), Mockito.any(), Mockito.any());

        assertFalse(cmds.sendPaymentTestMail(trip, "not-an-address"), "A bogus To is refused");
        assertFalse(cmds.sendPaymentTestMail(trip, null), "A blank To is refused, never defaulted");
    }

    @Test
    public void paymentMailPreviewRendersTheEffectiveTemplateWithSampleValues() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final org.paulsens.trip.action.MailCommands mail =
                Mockito.mock(org.paulsens.trip.action.MailCommands.class);
        Mockito.when(mail.renderManagedTemplateForOrg(Mockito.anyString(), Mockito.any(), Mockito.any(),
                Mockito.anyMap()))
                .thenReturn(new org.paulsens.trip.action.MailCommands.ManagedMail(
                        "Payment received - Preview Trip", "<p>Dear Sample</p>"));
        final OrgCommands cmds = new OrgCommands(callerOf(acmeAdmin), () -> mail);

        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .id("preview-" + unique()).title("Preview Trip").build();
        trip.setOrgId(acme.getId().getValue());
        assertEquals(cmds.previewPaymentMailSubject(trip), "Payment received - Preview Trip");
        assertEquals(cmds.previewPaymentMailBody(trip), "<p>Dear Sample</p>");

        // The pane shows the body unescaped: whatever a body or a typed value holds goes through mail's list.
        Mockito.when(mail.renderManagedTemplateForOrg(Mockito.anyString(), Mockito.any(), Mockito.any(),
                Mockito.anyMap()))
                .thenReturn(new org.paulsens.trip.action.MailCommands.ManagedMail("S",
                        "<p>Hi</p><img src=\"x\" alt=x onerror=alert(1)><a href=\"javascript:y\">a</a>"));
        final String cleaned = cmds.previewPaymentMailBody(trip);
        assertTrue(cleaned.contains("Hi") && !cleaned.contains("onerror") && !cleaned.contains("javascript"), cleaned);

        assertEquals(cmds.previewPaymentMailSubject(null), "", "no trip previews as empty, never errors");
        assertEquals(anonymous().previewPaymentMailBody(trip), "", "anonymous previews empty");
    }

    private java.util.function.Supplier<Caller> callerOf(final Person person) {
        return () -> new Caller(person.getId(), false,
                new AuditActor(person.getEmail(), person.getId().getValue()), grantsNothing());
    }

    // ------------------------------------------------------------------ creator trip roles

    @Test
    public void creatorRolesAllLandWhenTheOrgIsUnrestricted() throws IOException {
        final Person creator = savedPerson();
        final Organization acme = orgWithAdmin(creator);   // null allow-list: everything grantable
        final org.paulsens.trip.model.Trip trip = tripOwnedBy(acme);
        final SupportChatCommands support = Mockito.mock(SupportChatCommands.class);
        final OrgCommands cmds = new OrgCommands(callerOf(creator),
                () -> Mockito.mock(org.paulsens.trip.action.MailCommands.class), () -> support);

        assertEquals(cmds.grantCreatorTripRoles(trip), List.of(), "nothing withheld");
        final PrivilegeCommands priv = new PrivilegeCommands();
        assertTrue(priv.check(PrivilegeCommands.TRIP_MGR, trip.getId(), creator.getId()));
        assertTrue(priv.check(PrivilegeCommands.TRIP_VIEW, trip.getId(), creator.getId()));
        assertTrue(priv.check("registrationAdmin", trip.getId(), creator.getId()),
                "the creator holds registrationAdmin on their new trip");
        Mockito.verifyNoInteractions(support);
    }

    @Test
    public void withheldCreatorRolesWarnAndNoticeTheSupportChannel() throws IOException {
        final Person creator = savedPerson();
        final Organization acme = orgWithAdmin(creator);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().setGrantablePrivileges(orgId, List.of(PrivilegeCommands.TRIP_VIEW)),
                "restrict the org to Viewer only");
        final org.paulsens.trip.model.Trip trip = tripOwnedBy(dao.getOrganization(acme.getId(),
                Cached.NO).orElseThrow());
        final SupportChatCommands support = Mockito.mock(SupportChatCommands.class);
        final OrgCommands cmds = new OrgCommands(callerOf(creator),
                () -> Mockito.mock(org.paulsens.trip.action.MailCommands.class), () -> support);

        final List<String> missing = cmds.grantCreatorTripRoles(trip);
        assertEquals(missing.size(), 2, "Editor Admin and Registration Admin are withheld: " + missing);
        assertTrue(missing.contains("Trip Manager"), "" + missing);
        final PrivilegeCommands priv = new PrivilegeCommands();
        assertTrue(priv.check(PrivilegeCommands.TRIP_VIEW, trip.getId(), creator.getId()),
                "the allowed role still lands");
        assertFalse(priv.check(PrivilegeCommands.TRIP_MGR, trip.getId(), creator.getId()),
                "the withheld role must NOT be granted (no allow-list bypass)");
        Mockito.verify(support).fileMissingTripRolesNotice(trip.getId(), trip.getTitle(),
                acme.getName(), missing);
    }

    @Test
    public void creatorRolesRefuseGarbageQuietly() throws IOException {
        final Person creator = savedPerson();
        final SupportChatCommands support = Mockito.mock(SupportChatCommands.class);
        final OrgCommands cmds = new OrgCommands(callerOf(creator),
                () -> Mockito.mock(org.paulsens.trip.action.MailCommands.class), () -> support);
        assertEquals(cmds.grantCreatorTripRoles(null), List.of());
        final org.paulsens.trip.model.Trip orgless = org.paulsens.trip.model.Trip.builder()
                .id("orgless-" + unique()).title("No Org").build();
        assertEquals(cmds.grantCreatorTripRoles(orgless), List.of(), "no org, no grants, no notice");
        final org.paulsens.trip.model.Trip ghost = org.paulsens.trip.model.Trip.builder()
                .id("ghost-" + unique()).title("Ghost Org").build();
        ghost.setOrgId("no-such-org");
        assertEquals(cmds.grantCreatorTripRoles(ghost), List.of());
        Mockito.verifyNoInteractions(support);
    }

    /** A saved trip owned by the given org -- the create paths call the grant AFTER the first save.
     *  The id must be a canonical UUID: privilege scope suffixes refuse anything else. */
    private org.paulsens.trip.model.Trip tripOwnedBy(final Organization owner) throws IOException {
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .id(java.util.UUID.randomUUID().toString()).title("Roles " + unique()).build();
        trip.setOrgId(owner.getId().getValue());
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        return trip;
    }

    // ------------------------------------------------------------------ add-by-email + invite

    @Test
    public void addMemberByEmailAddsAMatchedAccount() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person existing = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();

        assertNull(commandsFor(orgAdmin).addMemberByEmail(orgId, "  " + existing.getEmail() + "  "),
                "A matched address is handled here (added) -- nothing left to invite");
        assertTrue(dao.getOrgMember(acme.getId(), existing.getId(), Cached.NO).isPresent());
    }

    @Test
    public void addMemberByEmailOffersAnInviteOnlyForPlausibleUnknownAddresses() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        final OrgCommands cmds = commandsFor(orgAdmin);

        final String unknown = "nobody-" + unique() + "@example.org";
        assertEquals(cmds.addMemberByEmail(orgId, " " + unknown + " "), unknown,
                "An unknown address comes back trimmed so the page can offer the invite dialog");
        assertNull(cmds.addMemberByEmail(orgId, "not-an-address"), "No @: refused, no invite");
        assertNull(cmds.addMemberByEmail(orgId, "@nope"), "No local part: refused");
        assertNull(cmds.addMemberByEmail(orgId, "nope@"), "No domain: refused");
        assertNull(cmds.addMemberByEmail(orgId, null));
        assertNull(cmds.addMemberByEmail("no-such-org", unknown));
    }

    @Test
    public void addMemberByEmailIsOrgAdminOnly() throws IOException {
        final Person outsider = savedPerson();
        final Person existing = savedPerson();
        final Organization acme = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();

        assertNull(commandsFor(outsider).addMemberByEmail(orgId, existing.getEmail()));
        assertFalse(dao.getOrgMember(acme.getId(), existing.getId(), Cached.NO).isPresent(),
                "A refused add must not write membership");
    }

    @Test
    public void sendOrgInviteMailsTheTemplateWithOrgTokens() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        final org.paulsens.trip.action.MailCommands mail =
                Mockito.mock(org.paulsens.trip.action.MailCommands.class);
        Mockito.when(mail.sendManagedTemplateForOrg(Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.anyMap(),
                Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(true);
        final OrgCommands cmds = new OrgCommands(callerOf(orgAdmin), () -> mail);

        final String unknown = "invitee-" + unique() + "@example.org";
        assertTrue(cmds.sendOrgInvite(orgId, unknown));

        @SuppressWarnings("unchecked")
        final org.mockito.ArgumentCaptor<java.util.Map<String, Object>> values =
                org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        // The invited org is threaded through, so an org that customized org-invite sends its own copy.
        Mockito.verify(mail).sendManagedTemplateForOrg(
                Mockito.eq(org.paulsens.trip.content.StarterTemplates.ORG_INVITE_ID), Mockito.eq(orgId),
                Mockito.any(),
                values.capture(), Mockito.eq(unknown), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any());
        assertEquals(values.getValue().get("orgName"), acme.getName());
        // The link lands on the LOGIN page with the address pre-filled (2026-09-01), never on the
        // create-account page: an account may exist by the time the invite is opened.
        assertTrue(values.getValue().get("createAccountUrl").toString()
                .endsWith("/account/login.jsf?email=" + java.net.URLEncoder.encode(unknown,
                        java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test
    public void theInviteLinkIsTheLoginPageWithTheAddressEncoded() {
        assertEquals(OrgCommands.inviteLoginUrl("https://acme.unitetrip.com", "a+b@example.org"),
                "https://acme.unitetrip.com/account/login.jsf?email=a%2Bb%40example.org",
                "the address is query-encoded: a + or & in it must not split the parameter");
        assertFalse(OrgCommands.inviteLoginUrl("https://x", "x@y").contains("createAccount"),
                "never the create-account page");
    }

    @Test
    public void sendOrgInviteRefusalsAndTheRaceFold() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person outsider = savedPerson();
        final Person existing = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        final org.paulsens.trip.action.MailCommands mail =
                Mockito.mock(org.paulsens.trip.action.MailCommands.class);
        Mockito.when(mail.sendManagedTemplateForOrg(Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.anyMap(),
                Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(false);
        final OrgCommands cmds = new OrgCommands(callerOf(orgAdmin), () -> mail);

        assertFalse(new OrgCommands(callerOf(outsider), () -> mail).sendOrgInvite(orgId, "x@example.org"),
                "Org-admin only");
        assertFalse(cmds.sendOrgInvite(orgId, "bogus"), "Invalid address");
        assertFalse(cmds.sendOrgInvite("no-such-org", "x@example.org"));
        assertFalse(cmds.sendOrgInvite(orgId, "fails-" + unique() + "@example.org"),
                "A failed send refuses loudly rather than pretending the invite went out");

        assertTrue(cmds.sendOrgInvite(orgId, existing.getEmail()),
                "An account that appeared since the check folds into a plain add");
        assertTrue(dao.getOrgMember(acme.getId(), existing.getId(), Cached.NO).isPresent());
        Mockito.verify(mail, Mockito.never()).sendManagedTemplateForOrg(Mockito.anyString(), Mockito.any(),
                Mockito.any(),
                Mockito.anyMap(), Mockito.eq(existing.getEmail()), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any());
    }

    // ------------------------------------------------------------------ org-scoped privileges

    /**
     * The org-scoped bases an allow-list decides: every one but the Store's two. Those are opt-in (owner,
     * 2026-12-09): no allow-list names them, a never-set one included, and an organization may grant them only
     * once a site administrator turned its store on ({@code OrgStorePrivilegesTest} holds that side).
     */
    private static final List<String> ALLOW_LIST_ORG_BASES = PrivilegeCommands.ORG_SCOPED_BASES.stream()
            .filter(base -> !PrivilegeCommands.OPT_IN_BASES.contains(base))
            .toList();

    @Test
    public void thePrivilegesTabListsEveryOrgBaseWithItsHolders() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, member.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, member.getId(), PrivilegeCommands.PEOPLE_ADMIN));

        final List<OrgCommands.OrgPrivilegeRow> rows = realPrivs(orgAdmin).orgPrivilegeRows(orgId);
        assertEquals(rows.stream().map(OrgCommands.OrgPrivilegeRow::base).toList(), ALLOW_LIST_ORG_BASES,
                "every org base, in order, held or not; the Store's two only where the store is turned on");
        assertEquals(ALLOW_LIST_ORG_BASES.size(), PrivilegeCommands.ORG_SCOPED_BASES.size() - 3,
                "and exactly those two are left out");
        final OrgCommands.OrgPrivilegeRow peopleAdmin = rows.get(0);
        assertEquals(peopleAdmin.name(), "People Admin");
        assertFalse(peopleAdmin.description().isBlank());
        final Person stored = dao.getPerson(member.getId(), Cached.NO).orElseThrow();
        assertEquals(peopleAdmin.holders(), List.of(stored.getPreferredName() + " " + stored.getLast()));
        assertTrue(rows.get(1).holders().isEmpty(), "nobody holds Create Trips here");
        final java.util.Map<String, String> names = rows.stream().collect(java.util.stream.Collectors.toMap(
                OrgCommands.OrgPrivilegeRow::base, OrgCommands.OrgPrivilegeRow::name));
        assertEquals(names.get(PrivilegeCommands.EDITOR), "Org Editor");
        assertEquals(names.get(PrivilegeCommands.WEBDEV), "Org Web Dev");
        assertEquals(names.get(PrivilegeCommands.DOC_ADMIN), "Documents Admin");
        assertFalse(names.containsKey(PrivilegeCommands.CONTENT_ADMIN), "the shared site's editor is global only");
        assertFalse(names.containsKey(PrivilegeCommands.MEDIA_ADMIN));
        assertTrue(rows.stream().noneMatch(row -> row.name().equals(row.base())),
                "every org base has a display name of its own");
        assertTrue(realPrivs(member).orgPrivilegeRows(orgId).isEmpty(),
                "holding a privilege here is not managing the org");
        assertTrue(admin().orgPrivilegeRows(null).isEmpty());
        assertTrue(admin().orgPrivilegeRows(" ").isEmpty());
    }

    @Test
    public void orgAdminGrantsAnOrgScopedPrivilegeToAMember() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, member.getId()));

        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, member.getId(), PrivilegeCommands.PEOPLE_ADMIN));
        assertTrue(new PrivilegeCommands().check(PrivilegeCommands.PEOPLE_ADMIN, orgId, member.getId()),
                "The grantee holds peopleAdmin@org without being an org admin");
    }

    @Test
    public void grantsAreRefusedForNonMembersOutsidersAndWrongScopeKinds() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person stranger = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();

        assertFalse(realPrivs(orgAdmin).grantOrgPrivilege(orgId, stranger.getId(),
                PrivilegeCommands.PEOPLE_ADMIN), "Grantee must be a member");
        assertFalse(realPrivs(stranger).grantOrgPrivilege(orgId, orgAdmin.getId(),
                PrivilegeCommands.PEOPLE_ADMIN), "Only org admins grant");
        assertFalse(realPrivs(orgAdmin).grantOrgPrivilege(orgId, orgAdmin.getId(),
                PrivilegeCommands.TRIP_MGR), "Trip-scoped bases are not org-grantable");
    }

    @Test
    public void allowListBoundsOrgGrantsButNotSiteAdminsOrRevocations() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, member.getId()));
        assertTrue(admin().setGrantablePrivileges(orgId, List.of(PrivilegeCommands.ADD_TRIP)));

        assertFalse(realPrivs(orgAdmin).grantOrgPrivilege(orgId, member.getId(),
                PrivilegeCommands.PEOPLE_ADMIN), "The allow-list bounds org-side grants");
        assertFalse(admin().grantOrgPrivilege(orgId, member.getId(), PrivilegeCommands.PEOPLE_ADMIN),
                "a site admin too: a grant the organization may not make would be inert");
        // A grant from before the list was narrowed: held, shown, inert, and still removable.
        final PrivilegeCommands rows = new PrivilegeCommands();
        assertTrue(rows.savePrivilege(rows.getOrCreate(PrivilegeCommands.PEOPLE_ADMIN, orgId, "left over")
                .withNewPerson(member.getId())));
        assertTrue(rows.holds(PrivilegeCommands.PEOPLE_ADMIN, orgId, member.getId()), "the row is there");
        assertFalse(rows.check(PrivilegeCommands.PEOPLE_ADMIN, orgId, member.getId()), "and does nothing");
        assertEquals(realPrivs(orgAdmin).heldOrgPrivs(orgId, member.getId()).get(0).get("inert"), "true",
                "its chip says so");
        assertTrue(realPrivs(orgAdmin).revokeOrgPrivilege(orgId, member.getId(),
                PrivilegeCommands.PEOPLE_ADMIN), "Revocation works even when the allow-list forbids granting");
        assertFalse(new PrivilegeCommands().check(PrivilegeCommands.PEOPLE_ADMIN, orgId, member.getId()));
        assertTrue(realPrivs(orgAdmin).revokeOrgPrivilege(orgId, member.getId(),
                PrivilegeCommands.PEOPLE_ADMIN), "Revoking a non-holder is a quiet success");
    }

    @Test
    public void heldAndAddablePrivsDriveTheChipRow() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, member.getId()));
        final OrgCommands cmds = realPrivs(orgAdmin);

        assertEquals(cmds.heldOrgPrivs(orgId, member.getId()), List.of(), "nothing held yet");
        assertEquals(cmds.addableOrgPrivs(orgId, member.getId()).stream().map(def -> def.get("base")).toList(),
                ALLOW_LIST_ORG_BASES, "null allow-list: everything addable, but never the Store's opt-in privileges");

        assertTrue(cmds.grantOrgPrivilege(orgId, member.getId(), PrivilegeCommands.ADD_TRIP));
        final List<java.util.Map<String, String>> held = cmds.heldOrgPrivs(orgId, member.getId());
        assertEquals(held.size(), 1);
        assertEquals(held.get(0).get("base"), PrivilegeCommands.ADD_TRIP);
        assertEquals(held.get(0).get("name"), "Trip Creator", "chips show the friendly display name");
        assertFalse(held.get(0).get("desc").isBlank(), "the chip tooltip carries the description");
        assertFalse(cmds.addableOrgPrivs(orgId, member.getId()).stream()
                .anyMatch(def -> PrivilegeCommands.ADD_TRIP.equals(def.get("base"))),
                "a held base leaves the + Add menu");

        // Restrict the allow-list to exclude the held base: the chip must STAY (revocation is not
        // allow-list-checked), and the addable menu shrinks to the allow-list minus held.
        assertTrue(admin().setGrantablePrivileges(orgId, List.of(PrivilegeCommands.EMAIL_ADMIN)));
        assertEquals(cmds.heldOrgPrivs(orgId, member.getId()).get(0).get("base"),
                PrivilegeCommands.ADD_TRIP, "a grant outside the allow-list still shows on its holder");
        assertEquals(cmds.addableOrgPrivsFor(orgId, member.getId().getValue()).stream()
                .map(def -> def.get("base")).toList(), List.of(PrivilegeCommands.EMAIL_ADMIN),
                "the string-id overlay variant agrees with the typed one");

        assertEquals(cmds.addableOrgPrivsFor(orgId, null), List.of(), "no subject picked yet: empty");
        assertEquals(cmds.addableOrgPrivsFor(orgId, "  "), List.of());
        assertEquals(cmds.heldOrgPrivs(orgId, null), List.of());
        assertEquals(cmds.addableOrgPrivs(orgId, null), List.of());
        assertEquals(realPrivs(savedPerson()).heldOrgPrivs(orgId, member.getId()), List.of(),
                "an outsider cannot read the chip row");
    }

    @Test
    public void setGrantablePrivilegesIsSiteAdminOnlyAndValidatesNames() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();

        assertFalse(realPrivs(orgAdmin).setGrantablePrivileges(orgId, List.of(PrivilegeCommands.TRIP_MGR)),
                "Org admins cannot edit their own allow-list");
        assertFalse(admin().setGrantablePrivileges(orgId, List.of("notAPrivilege")));
        assertTrue(admin().setGrantablePrivileges(orgId, List.of(PrivilegeCommands.TRIP_MGR)));
        assertEquals(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getGrantablePrivileges(),
                List.of(PrivilegeCommands.TRIP_MGR));
        assertTrue(admin().setGrantablePrivileges(orgId, null), "null resets to never-restricted");
        assertNull(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getGrantablePrivileges());
    }

    @Test
    public void canAdminPersonMatrix() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person deputy = savedPerson();
        final Person subject = savedPerson();
        final Person outsideSubject = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final Organization other = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, deputy.getId()));
        assertTrue(admin().addMember(orgId, subject.getId()));
        assertTrue(admin().addMember(other.getId().getValue(), outsideSubject.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, deputy.getId(),
                PrivilegeCommands.PEOPLE_ADMIN));

        assertTrue(admin().canAdminPerson(subject.getId()), "Site admin reaches everyone");
        assertTrue(realPrivs(deputy).canAdminPerson(subject.getId()), "peopleAdmin@shared-org reaches them");
        assertFalse(realPrivs(deputy).canAdminPerson(outsideSubject.getId()),
                "...but never a person from a disjoint org");
        assertFalse(realPrivs(subject).canAdminPerson(deputy.getId()), "No privilege, no reach");
        assertFalse(realPrivs(deputy).canAdminPerson(null));
    }

    @Test
    public void holdersSeeTheirOrgDoorsAndViewGatesAgree() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person deputy = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, deputy.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, deputy.getId(),
                PrivilegeCommands.PEOPLE_ADMIN));

        final OrgCommands deputyCmds = realPrivs(deputy);
        assertTrue(deputyCmds.holdsAnywhere(PrivilegeCommands.PEOPLE_ADMIN));
        assertFalse(deputyCmds.holdsAnywhere(PrivilegeCommands.EMAIL_ADMIN));
        assertTrue(deputyCmds.orgsWithPriv(PrivilegeCommands.PEOPLE_ADMIN).contains(acme));
        assertTrue(deputyCmds.canViewOrgHub(orgId), "An org-scoped privilege opens the hub");
        assertTrue(deputyCmds.canViewOrgPeople(orgId));
        assertFalse(deputyCmds.canViewOrgTrips(orgId), "peopleAdmin does not open the Trips page");
        assertFalse(deputyCmds.canManageOrg(orgId), "...and never implies org admin");
        assertTrue(deputyCmds.visibleOrgs().contains(acme));
        assertFalse(deputyCmds.canViewOrgMedia(orgId), "peopleAdmin is no site editor");
        assertFalse(realPrivs(savedPerson()).canViewOrgHub(orgId));

        // The org-site roles open the hub and the Media card, and no operational card.
        for (final String base : List.of(PrivilegeCommands.EDITOR, PrivilegeCommands.WEBDEV)) {
            final Person siteRole = savedPerson();
            assertTrue(admin().addMember(orgId, siteRole.getId()));
            assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, siteRole.getId(), base));
            final OrgCommands roleCmds = realPrivs(siteRole);
            assertTrue(roleCmds.canViewOrgHub(orgId), base + " opens the hub");
            assertTrue(roleCmds.canViewOrgMedia(orgId), base + " manages the org's library");
            assertFalse(roleCmds.canViewOrgPeople(orgId), base);
            assertFalse(roleCmds.canManageOrg(orgId), base);
        }
        assertFalse(realPrivs(orgAdmin).canViewOrgMedia(orgId), "the org's admin edits no site by being admin");
    }

    @Test
    public void canCreateTripForMatrix() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person builder = savedPerson();
        final Person member = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, builder.getId()));
        assertTrue(admin().addMember(orgId, member.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, builder.getId(), PrivilegeCommands.ADD_TRIP));

        assertFalse(realPrivs(orgAdmin).canCreateTripFor(orgId), "an admin creates no trip by being one");
        assertTrue(realPrivs(orgAdmin).canViewOrgTrips(orgId), "but keeps the organization's Trips page");
        final String otherOrg = orgWithAdmin(savedPerson()).getId().getValue();
        assertFalse(realPrivs(builder).canCreateTripFor(otherOrg), "addTrip here creates nothing elsewhere");
        assertTrue(realPrivs(builder).canCreateTripFor(orgId), "addTrip@org suffices");
        assertTrue(realPrivs(builder).canViewOrgTrips(orgId));
        assertFalse(realPrivs(member).canCreateTripFor(orgId));
        assertFalse(realPrivs(orgAdmin).canCreateTripFor(null));
    }

    @Test
    public void grantableListsFollowTheAllowList() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        final OrgCommands cmds = realPrivs(orgAdmin);

        assertEquals(cmds.grantableOrgPrivileges(orgId), ALLOW_LIST_ORG_BASES,
                "Never-restricted means every org base an allow-list decides: the Store's two are opt-in");
        assertTrue(admin().setGrantablePrivileges(orgId,
                List.of(PrivilegeCommands.TRIP_MGR, PrivilegeCommands.ADD_TRIP)));
        assertEquals(cmds.grantableOrgPrivileges(orgId), List.of(PrivilegeCommands.ADD_TRIP));
        assertEquals(realPrivs(savedPerson()).grantableOrgPrivileges(orgId), List.of(),
                "No view access, no list");

        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .title("Acme Trip " + unique()).build();
        trip.setOrgId(orgId);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        assertEquals(cmds.grantableTripBases(trip), List.of(PrivilegeCommands.TRIP_MGR));
        assertEquals(admin().grantableTripBases(trip), List.of(PrivilegeCommands.TRIP_MGR),
                "a site admin is offered what the organization may grant, like its own admins");
        assertEquals(cmds.allGrantableBases().size(),
                PrivilegeCommands.TRIP_SCOPED_BASES.size() + ALLOW_LIST_ORG_BASES.size(),
                "the allow-list checkboxes: every trip role and every org base but the opt-in ones");
        assertEquals(cmds.tripRoleDefs(trip), List.of(java.util.Map.of("name", "Trip Manager",
                        "desc", PrivilegeCommands.canonicalDescription(PrivilegeCommands.TRIP_MGR), "base",
                        PrivilegeCommands.TRIP_MGR)),
                "Role defs mirror the allow-list filter with the editor's display names");
        assertEquals(admin().tripRoleDefs(trip).size(), 1, "the same list for a site admin");
        assertTrue(admin().setGrantablePrivileges(orgId, null));
        assertEquals(admin().tripRoleDefs(trip).size(), PrivilegeCommands.TRIP_SCOPED_BASES.size() - 1,
                "A pilgrimage is offered every role but Check-in Staff");
        assertTrue(admin().setGrantablePrivileges(orgId, admin().allGrantableBases()));
        assertNull(dao.getOrganization(acme.getId(), Cached.NO).orElseThrow().getGrantablePrivileges(),
                "every box ticked is stored as never restricted, so a privilege added later is offered here");
        assertTrue(admin().setGrantablePrivileges(orgId,
                List.of(PrivilegeCommands.TRIP_MGR, PrivilegeCommands.ADD_TRIP)));
        assertEquals(cmds.effectiveGrantable(orgId),
                List.of(PrivilegeCommands.TRIP_MGR, PrivilegeCommands.ADD_TRIP));
        assertEquals(cmds.allTripRoleBases(), PrivilegeCommands.TRIP_SCOPED_BASES);
    }

    /** Every allow-list checkbox shows the privilege's own name and what it does, in one of two groups. */
    @Test
    public void everyGrantableBaseHasANameAndADescriptionForTheAllowListEditor() {
        final PrivilegeCommands priv = new PrivilegeCommands();
        final List<String> boxes = priv.ticked(priv.ticks(admin().allGrantableBases()));
        assertEquals(boxes, admin().allGrantableBases(), "the two groups are the whole allow-list, in its order");
        for (final String base : boxes) {
            assertFalse(priv.baseDescription(base).isBlank(), base + " says what it does");
            assertFalse(priv.grantName(base).equals(base), base + " is shown by its display name");
        }
        assertEquals(priv.grantName(PrivilegeCommands.TRIP_MGR), "Trip Manager");
        assertEquals(priv.grantName(PrivilegeCommands.PEOPLE_ADMIN), "People Admin");
        assertEquals(priv.ticked(priv.ticks(List.of(PrivilegeCommands.PEOPLE_ADMIN, "noSuchBase"))),
                List.of(PrivilegeCommands.PEOPLE_ADMIN), "only a box can be ticked");
        assertEquals(priv.ticked(priv.ticks(null)), List.of(), "nothing ticked");
        assertEquals(priv.ticked(null), List.of());
    }

    /** Retired 2026-10-25: the trip editor neither offers nor names the old hotel-staff role any more. */
    @Test
    @SuppressWarnings("deprecation")
    public void theRetiredLodgingManagerIsNoTripRole() {
        assertEquals(OrgPrivNames.tripRoleName(PrivilegeCommands.LODGING_MANAGER), null);
        assertEquals(OrgPrivNames.tripRoleName(PrivilegeCommands.REGISTRATION_ADMIN), "Registration Admin");
        assertFalse(admin().allTripRoleBases().contains(PrivilegeCommands.LODGING_MANAGER));
        assertFalse(admin().allGrantableBases().contains(PrivilegeCommands.LODGING_MANAGER));
    }

    @Test
    public void setTripRoleEnforcesOrgAdminAndAllowList() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person manager = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, manager.getId()));
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .title("Role Trip " + unique()).build();
        trip.setOrgId(orgId);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));

        assertTrue(realPrivs(orgAdmin).setTripRole(trip.getId(), manager.getId(),
                PrivilegeCommands.TRIP_MGR, true), "An org admin assigns trip roles on their org's trips");
        assertTrue(new PrivilegeCommands().check(PrivilegeCommands.TRIP_MGR, trip.getId(), manager.getId()));
        assertFalse(realPrivs(manager).setTripRole(trip.getId(), manager.getId(),
                PrivilegeCommands.TRIP_VIEW, true), "A non-admin cannot self-assign");

        assertTrue(admin().setGrantablePrivileges(orgId, List.of(PrivilegeCommands.TRIP_MGR)));
        assertFalse(realPrivs(orgAdmin).setTripRole(trip.getId(), manager.getId(),
                PrivilegeCommands.TRIP_FIN_ADMIN, true), "The allow-list bounds trip roles too");
        assertFalse(admin().setTripRole(trip.getId(), manager.getId(),
                PrivilegeCommands.TRIP_FIN_ADMIN, true), "a site admin's grant is bound by it too");

        // A trip whose id is not a UUID (the local demo trips) cannot carry a scoped row: a refusal with a
        // message, not the exception that 500-ed trip/edit locally (2026-09-06).
        final org.paulsens.trip.model.Trip demo = org.paulsens.trip.model.Trip.builder().id("demo-" + unique())
                .title("Demo " + unique()).build();
        demo.setOrgId(orgId);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(demo)));
        assertFalse(admin().setTripRole(demo.getId(), manager.getId(), PrivilegeCommands.TRIP_FIN_ADMIN, true),
                "a non-UUID trip id is refused, not thrown");
        assertTrue(realPrivs(orgAdmin).setTripRole(trip.getId(), manager.getId(),
                PrivilegeCommands.TRIP_MGR, false), "Revoke through the same path");
        assertFalse(new PrivilegeCommands().check(PrivilegeCommands.TRIP_MGR, trip.getId(), manager.getId()));
    }

    /** The manager-roster helpers behind the trip editor's chips: held vs addable, and the grantable flag. */
    @Test
    public void rosterHelpersMirrorHeldRolesAndTheAllowList() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person manager = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, manager.getId()), "Roles require membership now");
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .title("Roster Trip " + unique()).build();
        trip.setOrgId(orgId);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        final OrgCommands cmds = realPrivs(orgAdmin);

        assertEquals(cmds.heldTripRoles(trip, manager.getId()), List.of(), "Nothing held yet");
        assertTrue(cmds.addableTripRoles(trip, manager.getId()).stream()
                        .anyMatch(def -> def.get("base").equals(PrivilegeCommands.REGISTRATION_ADMIN)),
                "The new registrationAdmin role is offered");

        assertTrue(cmds.setTripRole(trip.getId(), manager.getId(),
                PrivilegeCommands.REGISTRATION_ADMIN, true));
        final List<java.util.Map<String, String>> held = cmds.heldTripRoles(trip, manager.getId());
        assertEquals(held.size(), 1);
        assertEquals(held.get(0).get("name"), "Registration Admin");
        assertEquals(held.get(0).get("base"), PrivilegeCommands.REGISTRATION_ADMIN);
        assertEquals(held.get(0).get("inert"), "false");
        assertFalse(cmds.addableTripRoles(trip, manager.getId()).stream()
                        .anyMatch(def -> def.get("base").equals(PrivilegeCommands.REGISTRATION_ADMIN)),
                "A held role leaves the addable list");

        // Restricting the allow-list keeps the holder VISIBLE, marks the role inert (it does nothing until the
        // organization is allowed it again) and leaves it removable, by the org's own admin too.
        assertTrue(admin().setGrantablePrivileges(orgId, List.of(PrivilegeCommands.TRIP_MGR)));
        final List<java.util.Map<String, String>> restricted =
                realPrivs(orgAdmin).heldTripRoles(trip, manager.getId());
        assertEquals(restricted.size(), 1, "Holders never vanish on an allow-list change");
        assertEquals(restricted.get(0).get("inert"), "true");
        final PrivilegeCommands rows = new PrivilegeCommands();
        assertFalse(rows.check(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId(), manager.getId()),
                "the role is not in effect");
        assertTrue(admin().setGrantablePrivileges(orgId, null));
        assertTrue(rows.check(PrivilegeCommands.REGISTRATION_ADMIN, trip.getId(), manager.getId()),
                "and is again the moment the organization may grant it: nothing was deleted");
        assertTrue(admin().setGrantablePrivileges(orgId, List.of(PrivilegeCommands.TRIP_MGR)));
        assertTrue(realPrivs(orgAdmin).setTripRole(trip.getId(), manager.getId(),
                PrivilegeCommands.REGISTRATION_ADMIN, false), "an inert role can still be taken away");
        assertEquals(realPrivs(orgAdmin).heldTripRoles(trip, manager.getId()), List.of());

        assertEquals(cmds.heldTripRoles(null, manager.getId()), List.of());
        assertEquals(cmds.addableTripRoles(trip, null), List.of());
    }

    /**
     * Check-in Staff is a conference role (owner decision 2026-11-07): a pilgrimage's editor never offers it,
     * nor grants it, but a holder left over from a kind flip still shows and can still be revoked.
     */
    @Test
    public void checkinStaffIsOfferedOnConferencesOnly() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person staff = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, staff.getId()));
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .title("Kind Trip " + unique()).build();
        trip.setOrgId(orgId);
        trip.setKind(org.paulsens.trip.model.TripKind.CONFERENCE);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        final OrgCommands cmds = realPrivs(orgAdmin);

        assertTrue(offers(cmds.tripRoleDefs(trip)), "A conference's Add Manager menu offers it");
        assertTrue(offers(cmds.addableTripRoles(trip, staff.getId())), "So does its per-row Add role");
        assertTrue(cmds.setTripRole(trip.getId(), staff.getId(), PrivilegeCommands.CHECKIN_STAFF, true));

        trip.setKind(org.paulsens.trip.model.TripKind.PILGRIMAGE);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));
        assertFalse(offers(cmds.tripRoleDefs(trip)), "A pilgrimage's Add Manager menu does not");
        assertFalse(offers(admin().tripRoleDefs(trip)), "Not even for a site admin");
        final List<java.util.Map<String, String>> held = cmds.heldTripRoles(trip, staff.getId());
        assertEquals(held.size(), 1, "The holder from the conference days still shows");
        assertEquals(held.get(0).get("inert"), "false", "... and still in effect for its holder");

        final Person other = savedPerson();
        assertTrue(admin().addMember(orgId, other.getId()));
        assertFalse(offers(cmds.addableTripRoles(trip, other.getId())), "The per-row Add role does not offer it");
        assertFalse(cmds.setTripRole(trip.getId(), other.getId(), PrivilegeCommands.CHECKIN_STAFF, true),
                "A crafted grant is refused");
        assertFalse(new PrivilegeCommands().check(PrivilegeCommands.CHECKIN_STAFF, trip.getId(), other.getId()));

        assertTrue(cmds.setTripRole(trip.getId(), staff.getId(), PrivilegeCommands.CHECKIN_STAFF, false),
                "The revoke still goes through");
        assertFalse(new PrivilegeCommands().check(PrivilegeCommands.CHECKIN_STAFF, trip.getId(), staff.getId()));
    }

    private static boolean offers(final List<java.util.Map<String, String>> defs) {
        return defs.stream().anyMatch(def -> PrivilegeCommands.CHECKIN_STAFF.equals(def.get("base")));
    }

    /**
     * Tenancy on the manager surfaces (2026-08-24): the Add Manager autocomplete offers the trip's org
     * members ONLY, and {@code setTripRole} refuses to grant across the boundary -- site admins included,
     * the {@code grantOrgPrivilege} stance. Revokes stay open so a departed member's stale role is
     * removable.
     */
    @Test
    public void tripRolesAndTheManagerPickerAreOrgMembershipBounded() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Person outsider = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, member.getId()));
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .title("Picker Trip " + unique()).build();
        trip.setOrgId(orgId);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(trip)));

        final OrgCommands onPage = realPrivsOnPage(orgAdmin, trip);
        final List<Person> everyone = onPage.completeTripManagerCandidates("");
        assertTrue(listed(everyone, member), "An empty query offers the whole org roster");
        assertTrue(listed(everyone, orgAdmin));
        assertFalse(listed(everyone, outsider), "People outside the org are NEVER offered");
        final List<Person> narrowed = onPage.completeTripManagerCandidates(
                member.getLast().toLowerCase(java.util.Locale.ROOT));
        assertTrue(listed(narrowed, member), "The query filters by name");
        assertFalse(listed(narrowed, orgAdmin));
        assertEquals(realPrivsOnPage(member, trip).completeTripManagerCandidates("").size(), 0,
                "A caller who may not manage roles gets nothing from the completion endpoint");
        assertEquals(realPrivsOnPage(orgAdmin, null).completeTripManagerCandidates("").size(), 0,
                "No pinned trip, no candidates");

        assertEquals(onPage.addableRolesFor(trip, null), List.of());
        assertEquals(onPage.addableRolesFor(trip, "  "), List.of());
        assertEquals(onPage.addableRolesFor(trip, member.getId().getValue()),
                onPage.addableTripRoles(trip, member.getId()),
                "The string-id form answers exactly what the typed form does");

        assertFalse(realPrivs(orgAdmin).setTripRole(trip.getId(), outsider.getId(),
                PrivilegeCommands.TRIP_MGR, true), "An org's trip roles only go to its members");
        assertFalse(admin().setTripRole(trip.getId(), outsider.getId(),
                PrivilegeCommands.TRIP_MGR, true), "No site-admin bypass on the tenancy boundary");
        assertTrue(realPrivs(orgAdmin).setTripRole(trip.getId(), member.getId(),
                PrivilegeCommands.TRIP_MGR, true));
        // A second org so the departure passes the last-organization guard.
        assertTrue(admin().addMember(orgWithAdmin(savedPerson()).getId().getValue(), member.getId()));
        assertTrue(admin().removeMember(orgId, member.getId()));
        assertTrue(realPrivs(orgAdmin).setTripRole(trip.getId(), member.getId(),
                PrivilegeCommands.TRIP_MGR, false), "A departed member's stale role is still removable");

        // There is no org-less trip to be site-admin territory any more: a save without an organization is
        // refused (2026-12-01), whoever saves it.
        final org.paulsens.trip.model.Trip orgless = org.paulsens.trip.model.Trip.builder()
                .title("Orgless Trip " + unique()).build();
        assertFalse(dao.saveTrip(orgless), "every trip belongs to an organization");
    }

    @Test
    public void removalIsBlockedByAnOrgTripAndStripsOrgPrivileges() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person member = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final Organization other = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, member.getId()));
        assertTrue(admin().addMember(other.getId().getValue(), member.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, member.getId(),
                PrivilegeCommands.EMAIL_ADMIN));

        final org.paulsens.trip.model.Trip acmeTrip = org.paulsens.trip.model.Trip.builder()
                .title("Removal Trip " + unique()).people(new java.util.ArrayList<>(List.of(member.getId())))
                .build();
        acmeTrip.setOrgId(orgId);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(acmeTrip)));

        assertTrue(realPrivs(orgAdmin).isOnAnyOrgTrip(orgId, member.getId()));
        assertFalse(realPrivs(orgAdmin).removeMember(orgId, member.getId()),
                "A member on an org trip cannot be removed from the org");

        acmeTrip.getPeople().remove(member.getId());
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(acmeTrip)));
        assertFalse(realPrivs(orgAdmin).isOnAnyOrgTrip(orgId, member.getId()),
                "An unrelated org's trips never block");
        assertTrue(realPrivs(orgAdmin).removeMember(orgId, member.getId()));
        assertFalse(new PrivilegeCommands().check(PrivilegeCommands.EMAIL_ADMIN, orgId, member.getId()),
                "Leaving the org revokes its org-scoped privileges");
    }

    // ------------------------------------------------------------------ org-bounded mail merge

    /**
     * A stored trip whose organization is the empty string, as only a row older than the save rule can be:
     * {@code TripDAO.saveTrip} refuses one, so the row goes straight into the fake store's table.
     */
    private org.paulsens.trip.model.Trip plantedTripOfNoOrganization() throws ReflectiveOperationException,
            IOException {
        final org.paulsens.trip.model.Trip trip = org.paulsens.trip.model.Trip.builder()
                .id(java.util.UUID.randomUUID().toString()).title("Old Trip " + unique()).build();
        trip.setOrgId("");
        final java.lang.reflect.Field field = DAO.class.getDeclaredField("persistence");
        field.setAccessible(true);
        final org.paulsens.trip.dynamo.Persistence store = (org.paulsens.trip.dynamo.Persistence) field.get(dao);
        final Map<String, software.amazon.awssdk.services.dynamodb.model.AttributeValue> row = Map.of(
                "id", store.toStrAttr(trip.getId()),
                "content", store.toStrAttr(dao.getMapper().writeValueAsString(trip)));
        store.putItem(put -> put.tableName("trips").item(row));
        assertEquals(dao.getTrip(trip.getId(), Cached.YES).orElseThrow().getOrgId(), "",
                "test setup: the stored trip names no organization");
        return trip;
    }

    /**
     * A scope that is blank asks the site-wide row, so a trip with no organization must be nobody's to mail but a
     * site admin's. The holder here opens the mail page by an organization's {@code emailAdmin} row and holds the
     * site-wide row as well: they mail that organization's trips, and neither this one nor another organization's.
     */
    @Test
    public void aTripWithABlankOrganizationIsNoEmailAdminsToMail() throws ReflectiveOperationException, IOException {
        final Person orgAdmin = savedPerson();
        final Person holder = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        assertTrue(admin().addMember(acme.getId().getValue(), holder.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(acme.getId().getValue(), holder.getId(),
                PrivilegeCommands.EMAIL_ADMIN));
        final org.paulsens.trip.model.Trip acmeTrip = TenancyFixtures.tripOwnedBy(acme);
        final org.paulsens.trip.model.Trip othersTrip = TenancyFixtures.tripOwnedBy(orgWithAdmin(savedPerson()));
        final org.paulsens.trip.model.Trip old = plantedTripOfNoOrganization();
        final PrivilegeCommands privs = new PrivilegeCommands();
        assertTrue(privs.savePrivilege(privs.getOrCreate(PrivilegeCommands.EMAIL_ADMIN, null, "Email Admin")
                .withNewPerson(holder.getId())));
        try {
            final OrgCommands asHolder = realPrivs(holder);
            assertTrue(privs.check(PrivilegeCommands.EMAIL_ADMIN, "", holder.getId()),
                    "test setup: a blank scope asks the site-wide row, which this person holds");
            assertTrue(asHolder.canMailTrip(acmeTrip.getId()), "as before: their organization's trip");
            assertFalse(asHolder.canMailTrip(othersTrip.getId()), "as before: not another organization's");
            assertFalse(asHolder.canMailTrip(old.getId()), "a trip of no organization is a site admin's only");
            assertTrue(admin().canMailTrip(old.getId()), "and the site admin still mails it");
        } finally {
            assertTrue(privs.savePrivilege(privs.getPrivilege(PrivilegeCommands.EMAIL_ADMIN, null)
                    .withoutPerson(holder.getId())));
        }
    }

    @Test
    public void mailMergeIsBoundedToTheEmailAdminOrgs() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person sender = savedPerson();
        final Person member = savedPerson();
        final Person outsider = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final Organization other = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, sender.getId()));
        assertTrue(admin().addMember(orgId, member.getId()));
        assertTrue(admin().addMember(other.getId().getValue(), outsider.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, sender.getId(),
                PrivilegeCommands.EMAIL_ADMIN));
        final org.paulsens.trip.model.Trip acmeTrip = org.paulsens.trip.model.Trip.builder()
                .title("Mail Trip " + unique())
                .people(new java.util.ArrayList<>(List.of(outsider.getId()))).build();
        acmeTrip.setOrgId(orgId);
        assertTrue(dao.saveTrip(TenancyFixtures.tenanted(acmeTrip)));

        final OrgCommands asSender = realPrivs(sender);
        assertTrue(asSender.canMail());
        assertFalse(realPrivs(member).canMail(), "emailAdmin is the door, membership is not");
        assertNull(admin().allowedRecipientEmails(), "site admins are unrestricted");
        final java.util.Set<String> allowed = asSender.allowedRecipientEmails();
        assertTrue(allowed.contains(member.getEmail().toLowerCase(java.util.Locale.ROOT)),
                "org members are mailable");
        assertTrue(allowed.contains(outsider.getEmail().toLowerCase(java.util.Locale.ROOT)),
                "an org trip's roster is mailable even when the person belongs to another org");

        assertTrue(asSender.canMailTrip(acmeTrip.getId()));
        assertFalse(asSender.canMailTrip("no-such-trip"));
        assertFalse(realPrivs(member).canMailTrip(acmeTrip.getId()));
        assertTrue(asSender.mailableTrips(100).stream()
                .anyMatch(trip -> trip.getId().equals(acmeTrip.getId())));
        assertTrue(admin().mailableTrips(100).size() >= asSender.mailableTrips(100).size());

        final List<Person.Id> hits = asSender.searchMailablePeople(member.getLast(), 25).stream()
                .map(Person::getId).toList();
        assertTrue(hits.contains(member.getId()));
        assertEquals(realPrivs(member).searchMailablePeople(member.getLast(), 25), List.of());

        // The merge From is COMPOSED against verified domains, so an unverified contact address (the
        // common case: a parish gmail) seeds Reply-To instead of From, and the site address seeds From.
        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, "contact@acme.example"));
        assertEquals(asSender.mergeReplyToSeed(), "contact@acme.example");
        assertNotEquals(asSender.mergeFromSeed(), "contact@acme.example");
        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, "hello@example.com"));
        assertNotEquals(asSender.mergeFromSeed(), "hello@example.com",
                "verified is not enough: SES verifies for everyone, so a site admin must vouch for the address");
        assertEquals(asSender.mergeReplyToSeed(), "hello@example.com", "the contact is still where replies go");
        assertTrue(new OrgSendingAddress().saveMailAddresses(admin(), orgId, "hello@example.com"));
        assertTrue(asSender.mergeFromSeed().endsWith("<hello@example.com>"), "a vouched-for contact IS the From");
        assertEquals(asSender.mergeReplyToSeed(), "hello@example.com");

        // A true stranger: another org's member who is on NO Acme trip (the roster made outsider mailable).
        final Person stranger = savedPerson();
        assertTrue(admin().addMember(other.getId().getValue(), stranger.getId()));
        assertFalse(allowed.contains(stranger.getEmail().toLowerCase(java.util.Locale.ROOT)));
        assertEquals(admin().boundedBcc("anyone@anywhere.example"), "anyone@anywhere.example",
                "site-admin bcc passes through");
        assertEquals(asSender.boundedBcc(member.getEmail() + ", " + stranger.getEmail()),
                member.getEmail(), "out-of-org bcc entries are dropped");
        assertNull(asSender.boundedBcc(stranger.getEmail()), "nothing in-org leaves no bcc at all");
        assertNull(asSender.boundedBcc(null));
    }

    @Test
    public void sendMergeDropsOutOfOrgRecipientsAndRefusesAnEmptySend() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person sender = savedPerson();
        final Person member = savedPerson();
        final Person outsider = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final Organization other = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, sender.getId()));
        assertTrue(admin().addMember(orgId, member.getId()));
        assertTrue(admin().addMember(other.getId().getValue(), outsider.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, sender.getId(),
                PrivilegeCommands.EMAIL_ADMIN));

        final MailCommands mail = Mockito.mock(MailCommands.class);
        Mockito.when(mail.emailsToPeople(Mockito.anyList())).thenReturn(List.of(member));
        final MailMerge asSender = new MailMerge(() -> new Caller(sender.getId(), false,
                new AuditActor(sender.getEmail(), sender.getId().getValue()), new PrivilegeCommands()),
                () -> mail);
        // A From must be on a verified sending domain; the composer can only produce one, so this is the
        // forged-post guard. "from@x" is what the old free-text box happily accepted and SES then refused.
        assertFalse(asSender.send("from@x", List.of(member.getEmail()), null, "r", "S", "B", null),
                "an unverified From domain is refused here, not silently at SES");
        Mockito.verifyNoInteractions(mail);

        final String from = "no-reply@example.com";
        // The page's recipients are "Pref Last <email>": the org bound compares the bare address.
        final String pageForm = "Some Body <" + member.getEmail() + ">";
        assertTrue(asSender.send(from, List.of(pageForm, outsider.getEmail()),
                outsider.getEmail(), "reply@x", "Subj {{firstName}}", "Body", null));
        // The out-of-org recipient AND the out-of-org bcc were dropped before the send.
        Mockito.verify(mail).emailsToPeople(List.of(member.getEmail()));
        Mockito.verify(mail).sendMerged(from, null, "reply@x", List.of(new MailCommands.Merged(member,
                "Subj " + java.util.Objects.toString(member.getPreferredName(), ""), "Body")));

        assertFalse(asSender.send(from, List.of(outsider.getEmail()), null, "r", "S", "B", null),
                "nothing in-org to mail is a refusal");
        assertFalse(asSender.send(from, List.of(member.getEmail()), null, "r", "S", "Hi #{to.first}", null),
                "an expression is refused, never evaluated");
        assertFalse(new MailMerge(() -> new Caller(member.getId(), false,
                        new AuditActor(member.getEmail(), member.getId().getValue()),
                        new PrivilegeCommands()), () -> mail)
                .send(from, List.of(member.getEmail()), null, "r", "S", "B", null),
                "no emailAdmin anywhere, no sending");
    }

    /** The bound mails ONE checked address: a list hidden in an entry or in an allowed address is never in bounds. */
    @Test
    public void theRecipientBoundKeepsOnlySingleCheckedAddresses() {
        final java.util.Set<String> allowed = java.util.Set.of("a@x.org", "a@x.org,b@evil.com", "a@x.org;b@evil.com");
        assertFalse(OrgCommands.isAllowedEmail(allowed, "a@x.org,b@evil.com"));
        assertFalse(OrgCommands.isAllowedEmail(allowed, "a@x.org;b@evil.com"));
        assertFalse(OrgCommands.isAllowedEmail(allowed, "Ann X <a@x.org,b@evil.com>"), "checked as its bare address");
        assertTrue(OrgCommands.isAllowedEmail(allowed, "Ann X <a@x.org>"));
        assertEquals(OrgCommands.boundRecipients(allowed, java.util.Arrays.asList("Ann X <a@x.org>",
                "b@evil.com,<a@x.org>", null, "c@other.org")), List.of("a@x.org", "a@x.org"));
        assertEquals(OrgCommands.boundBcc("Ann X <a@x.org>, c@other.org", allowed), "a@x.org");
        assertEquals(OrgCommands.boundBcc("Ann X <a@x.org>", null), "a@x.org", "a site admin's bcc is reduced too");
    }

    /**
     * The machine check for "the address checked is the address mailed": whatever boundRecipients returns is ONE
     * address with nothing the mailer could split, and it is approved as exactly itself. Nested and doubled
     * entries, the shapes three review rounds found, are refused outright, for a site admin too.
     */
    @Test
    public void whatTheBoundReturnsIsExactlyOneCheckedAddress() {
        final List<String> tricky = java.util.Arrays.asList("<b@evil.example,<a@x.org>>", "<b@evil.example <a@x.org>>",
                "b@evil.example,<a@x.org>", "<a@x.org;b@evil.example>", "\"a@x.org\" <b@evil.example>>", "a@x.org",
                "Ann <a@x.org>", "", null, "<>", "not an address");
        for (final java.util.Set<String> allowed : java.util.Arrays.asList(java.util.Set.of("a@x.org"), null)) {
            for (final String mailed : OrgCommands.boundRecipients(allowed, tricky)) {
                assertFalse(mailed.matches(".*[,;<>\"\\s].*"), "nothing to split or re-read: " + mailed);
                assertTrue(OrgCommands.isAllowedEmail(java.util.Set.of(mailed.toLowerCase(java.util.Locale.ROOT)),
                        mailed), "approved as exactly itself: " + mailed);
            }
            assertEquals(OrgCommands.boundRecipients(allowed, tricky), List.of("a@x.org", "a@x.org", "a@x.org"),
                    "only the member's own address survives: from the bare entry, from the bracketed one (its "
                            + "display name ignored), and never where the brackets hold more than one");
        }
    }

    @Test
    public void addCreatedPersonAdmitsPeopleAdminsAndRefusesEveryoneElse() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person deputy = savedPerson();
        final Person fresh = savedPerson();
        final Person fresh2 = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, deputy.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, deputy.getId(),
                PrivilegeCommands.PEOPLE_ADMIN));

        assertTrue(realPrivs(deputy).addCreatedPerson(orgId, fresh.getId()),
                "peopleAdmin@org tenants the people they create");
        assertTrue(reload(fresh).getOrgIds().contains(acme.getId()));
        assertFalse(realPrivs(savedPerson()).addCreatedPerson(orgId, fresh2.getId()));
        assertFalse(realPrivs(deputy).addCreatedPerson(orgId, null));
    }

    // ------------------------------------------------------------------ helpers

    /** The family path's membership write: only into orgs the anchor is in, idempotent, nothing for junk. */
    @org.testng.annotations.Test
    public void aCreatedFamilyMemberJoinsOnlyWhereTheAnchorBelongs() throws IOException {
        final org.paulsens.trip.model.Organization org = admin().createOrganization("Fam " + unique(), null, null);
        final String orgId = org.getId().getValue();
        final Person anchor = savedPerson();
        final Person child = savedPerson();
        final OrgCommands asAnchor = commandsFor(anchor);
        assertFalse(asAnchor.addCreatedFamilyMember(orgId, child.getId(), anchor), "the anchor is not in the org");
        assertTrue(admin().addMember(orgId, anchor.getId()));
        assertTrue(asAnchor.addCreatedFamilyMember(orgId, child.getId(), anchor),
                "a plain member tenants their new child");
        assertTrue(asAnchor.isMember(orgId, child.getId()));
        assertTrue(asAnchor.addCreatedFamilyMember(orgId, child.getId(), anchor), "idempotent");
        assertFalse(asAnchor.addCreatedFamilyMember("no-such-org", child.getId(), anchor));
        assertFalse(asAnchor.addCreatedFamilyMember(orgId, null, anchor));
        assertFalse(asAnchor.addCreatedFamilyMember(orgId, child.getId(), null));
    }

    private OrgCommands commandsFor(final Person person) {
        return new OrgCommands(() -> new Caller(person.getId(), false,
                new AuditActor(person.getEmail(), person.getId().getValue()), grantsNothing()));
    }

    /** Like {@link #commandsFor}, but with REAL privilege checks -- for the org-scoped grant matrix. */
    private OrgCommands realPrivs(final Person person) {
        return new OrgCommands(() -> new Caller(person.getId(), false,
                new AuditActor(person.getEmail(), person.getId().getValue()), new PrivilegeCommands()));
    }

    /** {@link #realPrivs} standing on the trip editor: {@code tripFromView} answers the given trip. */
    private OrgCommands realPrivsOnPage(final Person person, final org.paulsens.trip.model.Trip trip) {
        return new OrgCommands(() -> new Caller(person.getId(), false,
                new AuditActor(person.getEmail(), person.getId().getValue()), new PrivilegeCommands())) {
            @Override
            protected org.paulsens.trip.model.Trip tripFromView() {
                return trip;
            }
        };
    }

    /** {@link #admin} standing on the trip editor. */
    private OrgCommands adminOnPage(final org.paulsens.trip.model.Trip trip) {
        return new OrgCommands(() -> new Caller(Person.Id.from("admin-" + unique()), true,
                new AuditActor("admin@test", "admin"), grantsNothing())) {
            @Override
            protected org.paulsens.trip.model.Trip tripFromView() {
                return trip;
            }
        };
    }

    private static boolean listed(final List<Person> people, final Person who) {
        return people.stream().anyMatch(person -> person.getId().equals(who.getId()));
    }

    /** A site-admin caller; {@code Caller.isSiteAdmin} short-circuits, so no privilege rows are needed. */
    private OrgCommands admin() {
        return new OrgCommands(() -> new Caller(Person.Id.from("admin-" + unique()), true,
                new AuditActor("admin@test", "admin"), grantsNothing()));
    }

    private OrgCommands anonymous() {
        return new OrgCommands(() -> new Caller(null, false, AuditActor.system(), grantsNothing()));
    }

    // ------------------------------------------------------------------ lodging contacts

    @Test
    public void lodgingContactJoinsTheOrgForLodgingAdminsOnly() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        final Person contact = savedPerson();
        final Person stranger = savedPerson();

        assertFalse(commandsFor(stranger).addLodgingContact(orgId, contact.getId()),
                "A plain member of nothing cannot pull a person into an org");
        assertFalse(realPrivs(orgAdmin).addLodgingContact(orgId, contact.getId()),
                "An org admin holds no lodging by being one");
        assertFalse(admin().isMember(orgId, contact.getId()));
        assertFalse(admin().addLodgingContact(orgId, null));
        assertFalse(admin().addLodgingContact("no-such-org", contact.getId()));
        assertTrue(admin().addLodgingContact(orgId, contact.getId()));
        assertTrue(admin().isMember(orgId, contact.getId()));
        assertTrue(admin().addLodgingContact(orgId, contact.getId()), "Idempotent");

        // An org-scoped lodging admin (a REAL privilege row) may add a contact to that org, and only that org.
        final Person lodgingAdmin = savedPerson();
        assertTrue(admin().addMember(orgId, lodgingAdmin.getId()));
        assertTrue(admin().grantOrgPrivilege(orgId, lodgingAdmin.getId(), PrivilegeCommands.LODGING_ADMIN));
        final Person second = savedPerson();
        assertTrue(realPrivs(lodgingAdmin).addLodgingContact(orgId, second.getId()));
        assertTrue(admin().isMember(orgId, second.getId()));
        final Organization other = admin().createOrganization("Other " + unique(), null, null);
        assertFalse(realPrivs(lodgingAdmin).addLodgingContact(other.getId().getValue(), second.getId()),
                "lodgingAdmin@acme grants nothing on another org");
    }

    // ------------------------------------------------------------------ sending domains

    /** The local shared domains (FakeData's seed adds example.com), as SES-verified: everything but cfpw. */
    private static final List<String> SHARED = List.of("example.com", "unitetrip.com", "visitqueenofpeace.com");

    @Test
    public void anUnrestrictedOrgMayUseEverySharedDomain() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();
        assertEquals(admin().storedMailDomains(orgId), List.of(), "a new org is never restricted");
        assertEquals(admin().mailDomains(orgId), SHARED,
                "verified but nobody's custom domain (centerforpeacewest.com locally) is offered to nobody");
        assertEquals(admin().candidateDomains(orgId), SHARED);
        assertEquals(admin().mailDomainsLabel(acme), "any verified");
        assertEquals(admin().defaultMailDomain(orgId), "", "nothing preferred yet");
        // An unknown org is not a hole: it falls back to the shared list, never to "anything goes".
        assertEquals(admin().mailDomains("no-such-org"), SHARED);
        assertTrue(admin().isSharedDomain(" UniteTrip.com "));
        assertFalse(admin().isSharedDomain("centerforpeacewest.com"));
        assertFalse(admin().isSharedDomain(null));
    }

    @Test
    public void anOrgsCustomDomainIsSendableByThatOrgOnly() throws IOException {
        final Organization cfpw = orgWithAdmin(savedPerson());
        final Organization other = orgWithAdmin(savedPerson());
        final String cfpwId = cfpw.getId().getValue();
        final String otherId = other.getId().getValue();
        assertTrue(admin().saveOrgEdits(cfpwId, cfpw.getName(), null, null, null, null, "cfpw" + unique().toLowerCase(),
                null, null, "https://www.CenterForPeaceWest.com/"));
        assertEquals(admin().storedCustomDomain(cfpwId), "centerforpeacewest.com", "stored in one spelling");
        assertEquals(admin().candidateDomains(cfpwId), MailCommands.LOCAL_SENDING_DOMAINS,
                "its own domain joins the shared ones");
        assertEquals(admin().candidateDomains(otherId), SHARED);
        // A stale allow-list naming another tenant's domain grants nothing: candidates bound every list.
        assertTrue(admin().saveOrgMailDomains(otherId, List.of("centerforpeacewest.com", "example.com"), null));
        assertEquals(admin().mailDomains(otherId), List.of("example.com"));
        assertFalse(admin().isOrgFromSendable(otherId, "x@centerforpeacewest.com"));
        assertTrue(admin().isOrgFromSendable(cfpwId, "Ken <ken@centerforpeacewest.com>"));
        assertTrue(admin().isOrgFromSendable(null, "a@unitetrip.com"), "a blank org is the shared rung");
        assertFalse(admin().isOrgFromSendable(null, "a@centerforpeacewest.com"));

        // A site admin mailing on CFPW's own site mails as CFPW; on a shared host, as the site.
        final SiteContext cfpwSite = SiteContext.org(cfpw.getId(), "cfpw", "centerforpeacewest.com");
        try {
            assertEquals(onSite(cfpwSite, () -> admin().mergeMailDomains()), MailCommands.LOCAL_SENDING_DOMAINS);
            assertEquals(onSite(cfpwSite, () -> admin().mailingOrg().getId()), cfpw.getId());
            assertEquals(onSite(SiteContext.shared("visitqueenofpeace.com"), () -> admin().mergeMailDomains()),
                    SHARED);
        } catch (final Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    public void aCustomDomainNeedsASubdomainAndMayBeClaimedOnce() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final Organization rival = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final String rivalId = rival.getId().getValue();
        final String domain = unique().toLowerCase() + ".example.org";

        assertFalse(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, null, null, null, domain),
                "no subdomain yet");
        assertEquals(admin().storedCustomDomain(orgId), "");
        final String slug = "cd" + unique().toLowerCase();
        assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug, null, null, domain));
        assertEquals(admin().storedCustomDomain(orgId), domain);
        assertTrue(admin().saveOrgEdits(rivalId, rival.getName(), null, null, null, null, "rv" + unique().toLowerCase(),
                null, null, null));
        assertFalse(admin().saveOrgEdits(rivalId, rival.getName(), null, null, null, null, null, null, null,
                "www." + domain), "the same domain in another spelling is still taken");
        assertFalse(admin().saveOrgEdits(rivalId, rival.getName(), null, null, null, null, null, null, null,
                "visitqueenofpeace.com"), "a shared domain is nobody's");
        assertFalse(admin().saveOrgEdits(rivalId, rival.getName(), null, null, null, null, null, null, null,
                "not a domain"));

        // An org admin's post carries the field and is ignored, like the slug.
        assertTrue(commandsFor(orgAdmin).saveOrgEdits(orgId, org.getName(), "ORG", null, null, null, null, null, null,
                "hijack.example.org"));
        assertEquals(admin().storedCustomDomain(orgId), domain);

        // Re-posting the stored domain beside a cleared subdomain is the clear, not a refused claim.
        assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, "", null, null, domain));
        assertEquals(admin().storedCustomDomain(orgId), "", "no site, no address");
        assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug, null, null, domain));
        assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, null, null, null, " "));
        assertEquals(admin().storedCustomDomain(orgId), "", "blank clears it");
        assertEquals(admin().storedCustomDomain("no-such-org"), "");

        // The pages' save takes the form as typed: Faces decodes an emptied field as null, which must clear.
        assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug, null, null, domain));
        assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, null, null, null, null));
        assertEquals(admin().storedCustomDomain(orgId), domain, "the Java save reads null as leave it alone");
        assertTrue(admin().saveOrgProfile(orgId, org.getName(), null, null, null, null, slug, null, null, null));
        assertEquals(admin().storedCustomDomain(orgId), "", "the page save reads an emptied Custom Domain as clear");
        assertTrue(admin().saveOrgProfile(orgId, org.getName(), null, null, null, null, null, null, null, null));
        assertEquals(admin().storedSlug(orgId), "", "and an emptied Subdomain too");
    }

    @Test
    public void aNewCustomDomainMustAnswerTheLiveProbe() throws IOException {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final String slug = "lp" + unique().toLowerCase();
        final String domain = unique().toLowerCase() + ".example.org";
        final List<String> asked = new ArrayList<>();
        final DomainProbe.Check previous = DomainProbe.useCheck((probed, code) -> refuse(asked, probed));
        try {
            assertFalse(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug, null, null, domain),
                    "a domain that does not echo the code is refused");
            assertEquals(asked, List.of(domain));
            assertEquals(admin().storedCustomDomain(orgId), "", "and nothing is stored");
            DomainProbe.useCheck((probed, code) -> null);
            assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug, null, null, domain));
            assertEquals(admin().storedCustomDomain(orgId), domain);
            DomainProbe.useCheck((probed, code) -> refuse(asked, probed));
            assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug, null, null,
                    "www." + domain), "re-saving the stored domain is not a new claim");
            assertEquals(asked.size(), 1, "so it is not probed again");
            assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug, null, null, ""));
            assertEquals(admin().storedCustomDomain(orgId), "", "a clear is never probed");
        } finally {
            DomainProbe.useCheck(previous);
        }
    }

    private static String refuse(final List<String> asked, final String domain) {
        asked.add(domain);
        return domain + " did not answer";
    }

    @Test
    public void onlyASiteAdminNarrowsTheAllowList() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin, PrivilegeCommands.WEBDEV);
        final String orgId = acme.getId().getValue();

        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null,
                List.of("EXAMPLE.com", " example.com ", "nope.invalid"), null));
        assertEquals(admin().storedMailDomains(orgId), List.of("example.com", "nope.invalid"),
                "lower-cased, trimmed, de-duplicated");
        assertEquals(admin().mailDomains(orgId), List.of("example.com"),
                "a listed domain SES does not verify is not offered");
        assertEquals(admin().mailDomainsLabel(admin().findOrganization(orgId)),
                "example.com, nope.invalid", "the table shows what was ALLOWED, not what SES has");

        // The org admin posts the same form; the field rides along and is ignored rather than refused,
        // which is what makes one shared include safe to render for both kinds of admin.
        assertTrue(realPrivs(orgAdmin).saveOrgEdits(orgId, acme.getName(), "ACME", null,
                List.of("centerforpeacewest.com"), null));
        assertEquals(admin().storedMailDomains(orgId), List.of("example.com", "nope.invalid"));
        assertEquals(admin().findOrganization(orgId).getAbbreviation(), "ACME", "the rest still saved");

        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null, List.of(), null));
        assertEquals(admin().storedMailDomains(orgId), List.of(), "checking none is unrestricted again");
        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null, null, null));
        assertEquals(admin().storedMailDomains(orgId), List.of(), "a null list leaves it unrestricted");
    }

    @Test
    public void theEmailTabSavesTheDomainsAndNothingElse() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin, PrivilegeCommands.WEBDEV);
        final String orgId = acme.getId().getValue();

        assertTrue(admin().saveOrgMailDomains(orgId, List.of(" EXAMPLE.com "), "example.com"));
        final Organization stored = admin().findOrganization(orgId);
        assertEquals(admin().storedMailDomains(orgId), List.of("example.com"));
        assertEquals(admin().defaultMailDomain(orgId), "example.com");
        assertEquals(stored.getName(), acme.getName(), "the profile is not re-posted, so it cannot change");

        assertTrue(realPrivs(orgAdmin).saveOrgMailDomains(orgId, List.of("centerforpeacewest.com"), ""),
                "a web dev's post carries the allow-list too; it is ignored, the default still saves");
        assertEquals(admin().storedMailDomains(orgId), List.of("example.com"));
        assertEquals(admin().defaultMailDomain(orgId), "", "the default is the org's own choice");
        assertFalse(commandsFor(savedPerson()).saveOrgMailDomains(orgId, null, "example.com"),
                "an outsider is no web dev of it");
        assertFalse(admin().saveOrgMailDomains("no-such-org", null, null));
    }

    @Test
    public void anOrgWebDevPicksTheDefaultDomainWithinWhatIsAllowed() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin, PrivilegeCommands.WEBDEV);
        final String orgId = acme.getId().getValue();
        final org.paulsens.trip.model.Trip trip = tripOwnedBy(acme);

        assertTrue(realPrivs(orgAdmin).saveOrgEdits(orgId, acme.getName(), null, null, null,
                "EXAMPLE.com"));
        assertEquals(admin().defaultMailDomain(orgId), "example.com");
        assertEquals(admin().defaultMailDomainForTrip(trip), "example.com");
        assertEquals(admin().mailDomainsForTrip(trip), SHARED);

        // Narrowing the allow-list past the preferred domain drops it rather than leaving a default the
        // dropdown cannot offer (a preselected-but-absent item silently posts back as the first option).
        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null,
                List.of("unitetrip.com"), "example.com"));
        assertEquals(admin().defaultMailDomain(orgId), "");
        assertEquals(admin().mailDomainsForTrip(trip), List.of("unitetrip.com"));
        assertEquals(admin().defaultMailDomainForTrip(null), "", "an org-less trip has no preference");
        assertEquals(admin().mailDomainsForTrip(null), SHARED, "an org-less trip gets the shared domains");
    }

    @Test
    public void composeMergeFromRefusesAnythingSesWouldRefuse() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person sender = savedPerson();
        final Organization acme = orgWithAdmin(orgAdmin);
        final String orgId = acme.getId().getValue();
        assertTrue(admin().addMember(orgId, sender.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, sender.getId(),
                PrivilegeCommands.EMAIL_ADMIN));
        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null, List.of("example.com"), null));

        final OrgCommands asSender = realPrivs(sender);
        assertEquals(asSender.mailingOrg().getId(), acme.getId());
        assertNull(admin().mailingOrg(), "a site admin is not standing in any one tenant");
        assertEquals(asSender.mergeMailDomains(), List.of("example.com"));
        assertEquals(admin().mergeMailDomains(), SHARED, "off an org site a site admin mails as the site");

        assertEquals(asSender.composeMergeFrom("Acme", "no-reply", "example.com"),
                "Acme <no-reply@example.com>");
        assertEquals(asSender.composeMergeFrom("", "no-reply", "example.com"), "no-reply@example.com");
        assertNull(asSender.composeMergeFrom("Acme", "no reply", "example.com"), "bad mailbox");
        assertNull(asSender.composeMergeFrom("Acme", "no-reply", "visitqueenofpeace.com"),
                "verified by SES, but not allowed for THIS org");
    }

    @Test
    public void thePaymentDialogsFromComposesOnlyAllowedDomains() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();
        final org.paulsens.trip.model.Trip trip = tripOwnedBy(acme);
        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null, List.of("example.com"), null));

        assertEquals(admin().paymentFromMode(trip), "", "nothing overridden yet");
        assertEquals(admin().paymentFromMode(null), "");
        assertFalse(admin().paymentFromSeed(trip).isBlank(), "the site address seeds an empty composer");

        assertTrue(admin().applyPaymentFrom(trip, "custom", "Acme", "no-reply", "example.com"));
        assertEquals(trip.getPaymentConfig().getMailFrom(), "Acme <no-reply@example.com>");
        assertEquals(admin().paymentFromMode(trip), "custom");
        assertEquals(admin().paymentFromSeed(trip), "Acme <no-reply@example.com>");

        assertFalse(admin().applyPaymentFrom(trip, "custom", "Acme", "no-reply", "visitqueenofpeace.com"),
                "a domain outside the org's allow-list is refused");
        assertEquals(trip.getPaymentConfig().getMailFrom(), "Acme <no-reply@example.com>",
                "and the working config is left untouched, never half-applied");

        assertTrue(admin().applyPaymentFrom(trip, "", "Acme", "no-reply", "example.com"));
        assertNull(trip.getPaymentConfig().getMailFrom(), "blank mode means inherit");
        assertFalse(admin().applyPaymentFrom(null, "custom", "a", "b", "example.com"));
    }

    /** The composer's seed (and PaymentMailer's fallback) is the ladder minus the trip's own override, and the org
     *  rung counts only while the org may send from it. */
    @Test
    public void theInheritedPaymentFromSkipsAnOrgDefaultTheOrgMayNotSendFrom() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        final String orgId = acme.getId().getValue();
        final org.paulsens.trip.model.Trip trip = tripOwnedBy(acme);
        final String siteEmail = admin().inheritedPaymentFrom(null);
        assertFalse(siteEmail.isBlank(), "no trip: the site's payment From, else the Site email");
        assertEquals(admin().paymentFromSeed(trip), siteEmail, "an org with no default inherits the site's");

        final Organization fresh = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        fresh.getPaymentDefaults().setMailFrom("Acme <pay@example.com>");
        assertTrue(admin().saveOrganization(fresh));
        assertEquals(admin().paymentFromSeed(trip), "Acme <pay@example.com>", "the org default, while sendable");
        trip.getPaymentConfig().setMailFrom("Trip <trip@example.com>");
        assertEquals(admin().paymentFromSeed(trip), "Trip <trip@example.com>", "the trip's own override seeds");
        assertEquals(admin().inheritedPaymentFrom(trip), "Acme <pay@example.com>", "but is never inherited");

        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null, List.of("unitetrip.com"), null));
        assertEquals(admin().inheritedPaymentFrom(trip), siteEmail, "a default the allow-list excludes is skipped");
    }

    /** The test mail and real receipts agree on the From: an org default the org may no longer send from tests as
     *  the From the receipts really go out from. */
    @Test
    public void theTestMailUsesTheFromReceiptsUse() throws IOException {
        final Person acmeAdmin = savedPerson();
        final Organization acme = orgWithAdmin(acmeAdmin);
        final String orgId = acme.getId().getValue();
        final org.paulsens.trip.model.Trip trip = tripOwnedBy(acme);
        final Organization fresh = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        fresh.getPaymentDefaults().setMailFrom("Acme <pay@example.com>");
        assertTrue(admin().saveOrganization(fresh));
        assertEquals(admin().sendablePaymentFrom(trip, admin().effectivePaymentConfig(trip)),
                "Acme <pay@example.com>", "a sendable From is the one shown and used");

        assertTrue(admin().saveOrgEdits(orgId, acme.getName(), null, null, List.of("unitetrip.com"), null));
        final org.paulsens.trip.model.TripPaymentConfig narrowed = admin().effectivePaymentConfig(trip);
        assertEquals(narrowed.getMailFrom(), "Acme <pay@example.com>", "the premise: the ladder still has it");
        final String inherited = admin().inheritedPaymentFrom(trip);
        assertNotEquals(inherited, narrowed.getMailFrom());
        assertEquals(admin().sendablePaymentFrom(trip, narrowed), inherited, "the substitute is what is sent");
        assertNull(admin().sendablePaymentFrom(trip, org.paulsens.trip.model.TripPaymentConfig.builder().build()),
                "no From stays no From");

        final MailCommands mail = TestMail.accepting();
        assertTrue(new OrgCommands(callerOf(acmeAdmin), () -> mail).sendPaymentTestMail(trip, "tester@example.org"));
        Mockito.verify(mail).sendManagedTemplateForOrg(Mockito.anyString(), Mockito.eq(orgId), Mockito.any(),
                Mockito.anyMap(), Mockito.eq("tester@example.org"), Mockito.eq(inherited), Mockito.any(), Mockito.any(),
                Mockito.any());
    }

    /** Every Inherit label in the payment dialog reads the ladder WITHOUT the trip's own overlay: with a Custom From
     *  and other overrides set, each names what choosing Inherit gives, never the override that choice clears. */
    @Test
    public void theInheritLabelsShowTheInheritedValueNotTheTripsOwnOverride() throws IOException {
        final Organization acme = orgWithAdmin(savedPerson());
        final org.paulsens.trip.model.Trip trip = tripOwnedBy(acme);
        final org.paulsens.trip.model.TripPaymentConfig own = trip.getPaymentConfig();
        own.setMailFrom("Trips <trips@example.com>");
        own.setFeesPaidBy(org.paulsens.trip.model.FeesPaidBy.ORGANIZATION);
        own.setDonationEnabled(Boolean.TRUE);
        own.setConfirmationTemplateId("trip-own-template");
        own.setProcessorConfigId("trip-own-processor");
        own.setReplyTo("trip@acme.example");
        own.setBcc("records@acme.example");
        assertNull(admin().inheritedPaymentConfig(null).getMailFrom(), "premise: the site ships no payment From");
        assertNull(admin().sendablePaymentFrom(trip, admin().inheritedPaymentConfig(trip)),
                "no From on the org or the site: Inherit sends no mail, so the label says NOT SET");
        assertEquals(admin().sendablePaymentFrom(trip, admin().effectivePaymentConfig(trip)),
                "Trips <trips@example.com>", "while the trip's own Custom From is what receipts use now");

        final Organization fresh = dao.getOrganization(acme.getId(), Cached.NO).orElseThrow();
        fresh.getPaymentDefaults().setMailFrom("Acme <pay@example.com>");
        fresh.getPaymentDefaults().setFeesPaidBy(org.paulsens.trip.model.FeesPaidBy.PAYER);
        fresh.getPaymentDefaults().setReplyTo("office@acme.example");
        assertTrue(admin().saveOrganization(fresh));
        final org.paulsens.trip.model.TripPaymentConfig inherited = admin().inheritedPaymentConfig(trip);
        assertEquals(admin().sendablePaymentFrom(trip, inherited), "Acme <pay@example.com>",
                "the From label names the org default Inherit falls back to, not the trip's Custom From");
        assertEquals(admin().sendablePaymentFrom(trip, inherited), admin().inheritedPaymentFrom(trip),
                "the same address the composer seeds and PaymentMailer falls back to");
        assertEquals(inherited.getFeesPaidBy(), org.paulsens.trip.model.FeesPaidBy.PAYER);
        assertFalse(inherited.isDonationOn(), "the site rung ships donations off");
        assertEquals(inherited.getConfirmationTemplateId(), "payment-confirmation");
        assertNull(inherited.getProcessorConfigId(), "no org default processor: the label says none");
        assertEquals(inherited.getReplyTo(), "office@acme.example");
        assertNull(inherited.getBcc());
        assertEquals(own.getMailFrom(), "Trips <trips@example.com>", "reading it leaves the trip's own config alone");
        assertEquals(admin().effectivePaymentConfig(trip).getFeesPaidBy(),
                org.paulsens.trip.model.FeesPaidBy.ORGANIZATION, "and the effective config still has the override");
    }

    private static String unique() {
        return RandomData.genAlpha(10);
    }

    // ------------------------------------------------------------------ per-org settings ladder

    @Test
    public void orgSettingsEditorListsEveryOverridableSettingAsInheritedUntilSet() throws IOException {
        final Organization org = orgWithAdmin(savedPerson());
        final String orgId = org.getId().getValue();
        final List<SettingDef> defs = admin().orgSettingDefs();
        assertEquals(defs, KnownSettings.orgOverridable());
        final java.util.Map<String, String> edit = admin().orgSettingsEdit(orgId);
        assertEquals(edit.keySet(), new java.util.LinkedHashSet<>(defs.stream()
                .map(SettingDef::getName).toList()), "one row per overridable setting");
        assertTrue(edit.values().stream().allMatch(String::isEmpty), "a new org inherits everything");
        assertTrue(admin().orgSettingsEdit("no-such-org").values().stream().allMatch(String::isEmpty),
                "an unknown org renders as all-inherited rather than failing the page");
        assertEquals(admin().inheritedSetting(KnownSettings.SITE_ORG_NAME),
                new ConfigCommands().siteString(KnownSettings.SITE_ORG_NAME),
                "the placeholder is the SITE rung");
        assertEquals(admin().inheritedSetting(KnownSettings.SITE_ANALYTICS_ID),
                KnownSettings.SITE_ANALYTICS_ID.getDefaultValue(),
                "an org-only setting inherits the compiled default, never the site's row");
        final SettingDef notify = KnownSettings.PAYMENT_NOTIFY_EMAIL;
        assertTrue(new ConfigCommands().save(new Config(notify.getName(), "site-office@example.org",
                notify.getType(), "test", LocalDateTime.now(), "tester"), "tester"));
        try {
            assertEquals(admin().inheritedSetting(notify), "",
                    "the payment notify address is never inherited, so its placeholder never shows the site's");
        } finally {
            assertTrue(new ConfigCommands().save(new Config(notify.getName(), null, notify.getType(), "test",
                    LocalDateTime.now(), "tester"), "tester"));
        }
    }

    /**
     * The editor's "Inherit (Yes/No)" reads the site's value the way the server does: a site row stored as TRUE, on
     * or 1 is yes, never shown as no.
     */
    @Test
    public void anInheritedYesNoIsReadTheWayTheServerReadsIt() throws IOException {
        final SettingDef edits = KnownSettings.REG_ALLOW_EDITS;
        try {
            for (final String yes : List.of("TRUE", "on", " 1 ", "Yes")) {
                assertTrue(new ConfigCommands().save(new Config(edits.getName(), yes, edits.getType(), "test",
                        LocalDateTime.now(), "tester"), "tester"));
                assertTrue(admin().inheritsYes(edits), yes);
            }
            assertTrue(new ConfigCommands().save(new Config(edits.getName(), "0", edits.getType(), "test",
                    LocalDateTime.now(), "tester"), "tester"));
            assertFalse(admin().inheritsYes(edits));
        } finally {
            assertTrue(new ConfigCommands().save(new Config(edits.getName(), null, edits.getType(), "test",
                    LocalDateTime.now(), "tester"), "tester"));
        }
        assertTrue(admin().inheritsYes(edits), "unset: the compiled default, true");
        assertFalse(ConfigCommands.booleanOf("x", "maybe", false), "an unreadable value is the default");
    }

    /** Owner decision 2026-11-24: an organization may name several mailboxes for its payment copy. */
    @Test
    public void anOrgAdminSavesAListOfPaymentNotifyAddressesAndEachIsCopied() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final OrgCommands cmds = commandsFor(orgAdmin);
        final String notify = KnownSettings.PAYMENT_NOTIFY_EMAIL.getName();

        assertTrue(cmds.saveOrgSettings(orgId, java.util.Map.of(notify, " office@acme.example, books@acme.example ")));
        final String stored = dao.getOrganization(org.getId(), Cached.NO).orElseThrow().settingOverride(notify);
        assertEquals(stored, "office@acme.example, books@acme.example");
        // The mailer appends the value to the payment config's own bcc with a comma (PaymentMailer.joinAddresses)
        // and the send splits on commas: each piece is its own recipient, the space after the comma gone.
        assertEquals(new MailCommands().splitEmail("config-bcc@acme.example," + stored),
                List.of("config-bcc@acme.example", "office@acme.example", "books@acme.example"));

        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(notify, "office@acme.example, not-an-address")),
                "one unusable piece refuses the whole value");
        assertEquals(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().settingOverride(notify), stored,
                "and the stored list is untouched");
    }

    @Test
    public void anOrgWebDevSavesOverridesAndBlankGivesTheValueBack() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin, PrivilegeCommands.WEBDEV);
        final String orgId = org.getId().getValue();
        final OrgCommands cmds = realPrivs(orgAdmin);
        final SettingDef name = KnownSettings.FINANCE_TREASURER_EMAIL;
        final SettingDef days =
                KnownSettings.HOME_COUNTDOWN_SOON_DAYS;

        final java.util.Map<String, String> edit = new java.util.HashMap<>();
        edit.put(name.getName(), "  treasurer@acme.example ");
        edit.put(days.getName(), "14");
        assertTrue(cmds.saveOrgSettings(orgId, edit));
        final Organization stored = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        assertEquals(stored.settingOverride(name.getName()), "treasurer@acme.example", "trimmed on save");
        assertEquals(stored.settingOverride(days.getName()), "14");
        assertEquals(cmds.effectiveSetting(name, orgId), "treasurer@acme.example");
        assertEquals(cmds.effectiveSetting(days, "no-such-org"), days.getDefaultValue(),
                "an unknown org is the site rung");
        assertEquals(cmds.orgSettingsEdit(orgId).get(days.getName()), "14", "the editor shows the override");

        // Same values again: nothing changes, nothing is written (the version stays put).
        final long version = stored.getVersion();
        assertTrue(cmds.saveOrgSettings(orgId, java.util.Map.of(days.getName(), "14")));
        assertEquals(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getVersion(), version,
                "an unchanged save must not stamp a new version");
        assertTrue(cmds.saveOrgSettings(orgId, null), "no map at all is a no-op success");

        // Blank means inherit: the override goes away rather than becoming an empty string.
        assertTrue(cmds.saveOrgSettings(orgId, java.util.Map.of(days.getName(), "   ")));
        final Organization cleared = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        assertNull(cleared.settingOverride(days.getName()));
        assertFalse(cleared.getSettingsOverrides().containsKey(days.getName()), "removed, not blanked");
        assertEquals(cleared.settingOverride(name.getName()), "treasurer@acme.example", "the other override stays");
        assertEquals(cmds.effectiveSetting(days, orgId), days.getDefaultValue());
        assertTrue(cmds.saveOrgSettings(orgId, java.util.Map.of(days.getName(), "")),
                "clearing an already-inherited setting is a quiet no-op");
    }

    @Test
    public void orgSettingsRefuseForeignKeysBadValuesAndOutsiders() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person outsider = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final OrgCommands cmds = commandsFor(orgAdmin);
        final String siteOnly = KnownSettings.CHAT_MAIL_BASE_URL.getName();
        final String days = KnownSettings.HOME_COUNTDOWN_SOON_DAYS.getName();

        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(siteOnly, "https://evil.example")),
                "a site-only key is refused: the map comes from a browser, the server decides");
        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of("no.such.setting", "x")));
        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(days, "soon")),
                "a value that is not the setting's type is refused, like the site Settings page does");
        assertFalse(commandsFor(outsider).saveOrgSettings(orgId, java.util.Map.of(days, "3")),
                "only the org's admins (and site admins) may change its settings");
        assertFalse(anonymous().saveOrgSettings(orgId, java.util.Map.of(days, "3")));
        assertFalse(admin().saveOrgSettings("no-such-org", java.util.Map.of(days, "3")));
        assertFalse(admin().saveOrgSettings(null, java.util.Map.of(days, "3")));
        assertTrue(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getSettingsOverrides().isEmpty(),
                "a refused save writes NOTHING, even when other entries were valid");
        assertTrue(admin().saveOrgSettings(orgId, java.util.Map.of(days, "3")), "site admins may save too");
    }

    /** An Org Web Dev saves the settings of the tabs they see (OrgSettingsTabs.webDevMayWrite), and no other. */
    @Test
    public void orgSettingsAdmitAWebDevForTheSitesOwnTabsOnly() throws IOException {
        final Person orgAdmin = savedPerson();
        final Person webDev = savedPerson();
        final Person editor = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        assertTrue(admin().addMember(orgId, webDev.getId()));
        assertTrue(admin().addMember(orgId, editor.getId()));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, webDev.getId(), PrivilegeCommands.WEBDEV));
        assertTrue(realPrivs(orgAdmin).grantOrgPrivilege(orgId, editor.getId(), PrivilegeCommands.EDITOR));
        final String days = KnownSettings.HOME_COUNTDOWN_SOON_DAYS.getName();
        final String palette = KnownSettings.SITE_THEME_PALETTE.getName();
        final String tripsKey = KnownSettings.REG_ALLOW_EDITS.getName();
        final OrgCommands cmds = realPrivs(webDev);

        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(tripsKey, "true")),
                "Trips & money is the org admins' tab");
        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(days, "3", tripsKey, "true")),
                "one key off the web dev's tabs refuses the whole save");
        assertFalse(realPrivs(editor).saveOrgSettings(orgId, java.util.Map.of(days, "3")),
                "an Org Editor configures nothing");
        assertFalse(cmds.saveOrgSettings(anotherOrgId(), java.util.Map.of(days, "3")), "never another org's");
        assertTrue(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getSettingsOverrides().isEmpty(),
                "a refused save writes NOTHING");

        assertTrue(cmds.saveOrgSettings(orgId, java.util.Map.of(days, "3", palette, "green")),
                "the Home page and Appearance tabs are the web dev's");
        final Organization stored = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        assertEquals(stored.settingOverride(days), "3");
        assertEquals(stored.settingOverride(palette), "green");
        assertTrue(realPrivs(orgAdmin).saveOrgSettings(orgId, java.util.Map.of(tripsKey, "true")),
                "the org's admin saves every tab");
    }

    /** A second organization, to prove a web dev's grant stops at their own. */
    private String anotherOrgId() throws IOException {
        return orgWithAdmin(savedPerson()).getId().getValue();
    }

    @Test
    public void brandingOverridesAreHeldToTheirChoicesAndUrlRules() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin, PrivilegeCommands.WEBDEV);
        final String orgId = org.getId().getValue();
        final OrgCommands cmds = realPrivs(orgAdmin);
        final String palette = KnownSettings.SITE_THEME_PALETTE.getName();
        final String logo = KnownSettings.SITE_LOGO_URL.getName();

        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(palette, "pink")),
                "a palette outside the choices is a stylesheet 404, so it is refused at save");
        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(palette, "Green")), "exact match only");
        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(logo, "javascript:alert(1)")),
                "a *.url branding value must be an http(s) URL");
        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(logo, "cdn.example/logo.png")));
        assertFalse(cmds.saveOrgSettings(orgId, java.util.Map.of(logo, "https://x.example/a b")));
        assertTrue(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getSettingsOverrides().isEmpty(),
                "a refused save writes NOTHING");

        assertTrue(cmds.saveOrgSettings(orgId, java.util.Map.of(palette, " green ", logo,
                "https://cdn.example/logo.png")));
        final Organization stored = dao.getOrganization(org.getId(), Cached.NO).orElseThrow();
        assertEquals(stored.settingOverride(palette), "green");
        assertEquals(stored.settingOverride(logo), "https://cdn.example/logo.png");
        assertTrue(cmds.saveOrgSettings(orgId, java.util.Map.of(palette, "", logo, "  ")),
                "blank stays 'unset' whatever the choices say");
        assertTrue(dao.getOrganization(org.getId(), Cached.NO).orElseThrow().getSettingsOverrides().isEmpty());
    }

    @Test
    public void orgInviteNamesTheOrgsOwnSiteWhenItHasOne() throws IOException {
        final Person orgAdmin = savedPerson();
        final Organization org = orgWithAdmin(orgAdmin);
        final String orgId = org.getId().getValue();
        final org.paulsens.trip.action.MailCommands mail =
                Mockito.mock(org.paulsens.trip.action.MailCommands.class);
        Mockito.when(mail.sendManagedTemplateForOrg(Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.anyMap(),
                Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(true);
        final OrgCommands cmds = new OrgCommands(callerOf(orgAdmin), () -> mail);
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<java.util.Map<String, Object>> values = ArgumentCaptor.forClass(java.util.Map.class);

        // No subdomain: the shared site, by the reg.mail.baseUrl setting and the site's org name.
        final String sharedInvitee = "shared-" + unique() + "@example.org";
        assertTrue(cmds.sendOrgInvite(orgId, sharedInvitee));
        Mockito.verify(mail).sendManagedTemplateForOrg(Mockito.anyString(), Mockito.eq(orgId),
                Mockito.any(),
                values.capture(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any());
        final String regBase = KnownSettings.REG_MAIL_BASE_URL.getDefaultValue();
        assertEquals(values.getValue().get("createAccountUrl"),
                OrgCommands.inviteLoginUrl(regBase, sharedInvitee));
        assertEquals(values.getValue().get("siteHost"), "visitqueenofpeace.com");
        assertEquals(values.getValue().get("siteName"), new ConfigCommands()
                .siteString(KnownSettings.SITE_ORG_NAME));

        // With a subdomain: the org's own site, its own name, whatever host the admin was browsing.
        final String slug = "inv" + unique().toLowerCase(java.util.Locale.ROOT);
        assertTrue(admin().saveOrgEdits(orgId, org.getName(), null, null, null, null, slug));
        Mockito.clearInvocations(mail);
        final String ownInvitee = "own-" + unique() + "@example.org";
        assertTrue(cmds.sendOrgInvite(orgId, ownInvitee));
        Mockito.verify(mail).sendManagedTemplateForOrg(Mockito.anyString(), Mockito.eq(orgId),
                Mockito.any(),
                values.capture(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any());
        assertEquals(values.getValue().get("createAccountUrl"),
                OrgCommands.inviteLoginUrl("https://" + slug + ".unitetrip.com", ownInvitee));
        assertEquals(values.getValue().get("siteHost"), slug + ".unitetrip.com");
        assertEquals(values.getValue().get("siteName"), org.getName());
        assertEquals(values.getValue().get("orgName"), org.getName());
    }

    /**
     * {@code www} names the platform's own organization: NOT reserved (a site admin assigns it once, and
     * FakeData's platform org already holds it), and uniqueness keeps every other org from claiming it.
     */
    @Test
    public void theWwwSlugNamesThePlatformOrganizationOnce() throws IOException {
        assertFalse(OrgCommands.RESERVED_SLUGS.contains(Organization.PLATFORM_SLUG), "assignable, not reserved");
        final Organization platform = dao.getOrganization(
                Organization.Id.from(org.paulsens.trip.dynamo.FakeData.PLATFORM_ORG_ID), Cached.NO).orElseThrow();
        assertTrue(platform.isPlatform());
        final Organization other = orgWithAdmin(savedPerson());
        assertFalse(admin().saveOrgEdits(other.getId().getValue(), other.getName(), null, null, null, null,
                Organization.PLATFORM_SLUG), "a second claim is refused: slugs are unique");
        assertFalse(dao.getOrganization(other.getId(), Cached.NO).orElseThrow().isPlatform());
        assertTrue(dao.getOrganization(platform.getId(), Cached.NO).orElseThrow().isPlatform(),
                "and the platform org keeps it");
    }

    /** Whether a key set's processor secret is stored for the config (the page's badges read SecretHints). */
    private static boolean secretSaved(final String configId, final boolean test) {
        return org.paulsens.trip.security.ProcessorSecrets.getInstance().hasSecret(configId,
                KeySet.of(test).secretField());
    }

    /** Whether a key set's Stripe webhook signing secret is stored for the config. */
    private static boolean hookSaved(final String configId, final boolean test) {
        return org.paulsens.trip.security.ProcessorSecrets.getInstance().hasSecret(configId,
                KeySet.of(test).webhookField());
    }
}
