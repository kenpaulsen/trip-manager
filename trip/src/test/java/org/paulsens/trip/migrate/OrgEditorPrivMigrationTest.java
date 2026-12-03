package org.paulsens.trip.migrate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Privilege;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.PrivilegeCommands.CONTENT_ADMIN;
import static org.paulsens.trip.action.PrivilegeCommands.EDITOR;
import static org.paulsens.trip.action.PrivilegeCommands.JS_WEB_DEV;
import static org.paulsens.trip.action.PrivilegeCommands.MEDIA_ADMIN;
import static org.paulsens.trip.action.PrivilegeCommands.WEBDEV;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The org-scoped contentAdmin/mediaAdmin to editor/webdev migration ({@code docs/migrations/org-editor-privs.md})
 * through its command line, against the in-memory store. Every run sees only this test's own two organizations:
 * the suite shares one store, and a store-wide cleanup would delete other classes' rows.
 *
 * <p>Acme: Ann holds contentAdmin, Bob mediaAdmin, Cat both; Dan is a member with neither; Eve is no member.
 * Bravo: Frank holds mediaAdmin but has left; its allow-list offers both old bases.
 */
public class OrgEditorPrivMigrationTest {
    private static final List<String> BRAVO_LIST =
            List.of("peopleAdmin", CONTENT_ADMIN, "addTrip", MEDIA_ADMIN, EDITOR);
    private static final List<String> BRAVO_REWRITTEN =
            List.of("peopleAdmin", "addTrip", EDITOR, WEBDEV, PrivilegeCommands.DOC_ADMIN);

    private final PrivilegeCommands privileges = new PrivilegeCommands();
    private final ByteArrayOutputStream console = new ByteArrayOutputStream();
    private Path dir;
    private Person ann;
    private Person bob;
    private Person cat;
    private Person dan;
    private Person eve;
    private Person frank;
    private Organization acme;
    private Organization bravo;

    @BeforeMethod
    public void newRun() throws IOException {
        dir = Files.createTempDirectory("org-editor-privs-test");
        console.reset();
        ann = TenancyFixtures.savedPerson("Ann");
        bob = TenancyFixtures.savedPerson("Bob");
        cat = TenancyFixtures.savedPerson("Cat");
        dan = TenancyFixtures.savedPerson("Dan");
        eve = TenancyFixtures.savedPerson("Eve");
        frank = TenancyFixtures.savedPerson("Frank");
        acme = TenancyFixtures.org("Acme", ann, bob, cat, dan);
        bravo = TenancyFixtures.org("Bravo");
        oldRow(CONTENT_ADMIN, acme, ann, cat);
        oldRow(MEDIA_ADMIN, acme, bob, cat);
        oldRow(MEDIA_ADMIN, bravo, frank);
        final Organization stored = TenancyFixtures.reread(bravo);
        stored.setGrantablePrivileges(new ArrayList<>(BRAVO_LIST));
        assertTrue(DAO.getInstance().saveOrganization(stored));
    }

    /** Written raw: neither old base is org-scoped any more, so the org commands refuse to grant it. */
    private void oldRow(final String base, final Organization org, final Person... people) {
        final List<Person.Id> ids = new ArrayList<>();
        for (final Person person : people) {
            ids.add(person.getId());
        }
        assertTrue(privileges.savePrivilege(new Privilege(Privilege.idFor(base, id(org)), "old", ids),
                AuditActor.system()));
    }

    private static String id(final Organization org) {
        return org.getId().getValue();
    }

    private int run(final String... args) {
        final OrgEditorPrivMigration migration = new OrgEditorPrivMigration(
                () -> List.of(TenancyFixtures.reread(acme), TenancyFixtures.reread(bravo)));
        return new OrgEditorPrivCli(migration, new PrintStream(console, true, StandardCharsets.UTF_8)).run(args);
    }

    private String said() {
        return console.toString(StandardCharsets.UTF_8);
    }

    private Path mapping() {
        return dir.resolve("map.csv");
    }

    private Path allowLists() {
        return dir.resolve("map-allowlists.csv");
    }

    private static List<List<String>> records(final Path file) throws IOException {
        return LedgerCsv.parse(Files.readString(file));
    }

    /** The mapping row for this person (personId is the third column). */
    private static List<String> rowOf(final List<List<String>> records, final Person person) {
        return records.stream().filter(record -> record.get(2).equals(person.getId().getValue())).findFirst()
                .orElseThrow();
    }

    private static void write(final Path file, final List<List<String>> records) throws IOException {
        Files.writeString(file, String.join("\n", records.stream().map(LedgerCsv::line).toList()) + "\n");
    }

    private boolean holds(final String base, final Organization org, final Person person) {
        return privileges.check(base, org == null ? null : id(org), person.getId());
    }

    private void plan() {
        assertEquals(run("plan", "--out", mapping().toString()), 0, said());
    }

    private int apply(final String... more) {
        final List<String> args = new ArrayList<>(List.of("apply", "--mapping", mapping().toString(),
                "--allowlists", allowLists().toString()));
        args.addAll(List.of(more));
        return run(args.toArray(String[]::new));
    }

    @Test
    public void planProposesWebdevForTemplateAuthorsEditorForTheRestAndNoneForLeavers() throws IOException {
        plan();
        final List<List<String>> records = records(mapping());
        assertEquals(records.get(0), OrgEditorPrivMigration.MAPPING_HEADER);
        assertEquals(records.size(), 5, "Ann, Bob, Cat and Frank: nobody else holds an old org grant here");
        final List<String> annRow = rowOf(records, ann);
        assertEquals(annRow.get(0), id(acme));
        assertTrue(annRow.get(3).startsWith("Ann "));
        assertEquals(annRow.subList(4, 7), List.of(CONTENT_ADMIN, WEBDEV, ""));
        assertTrue(annRow.get(7).contains("gains media"), annRow.get(7));
        final List<String> bobRow = rowOf(records, bob);
        assertEquals(bobRow.subList(4, 7), List.of(MEDIA_ADMIN, EDITOR, ""));
        assertTrue(bobRow.get(7).contains("loses stylesheets"), bobRow.get(7));
        final List<String> catRow = rowOf(records, cat);
        assertEquals(catRow.subList(4, 6), List.of(CONTENT_ADMIN + "+" + MEDIA_ADMIN, WEBDEV));
        assertTrue(catRow.get(7).contains("templates + stylesheets"), catRow.get(7));
        final List<String> frankRow = rowOf(records, frank);
        assertEquals(frankRow.get(0), id(bravo));
        assertEquals(frankRow.get(5), OrgEditorPrivMigration.NONE, "Frank is not in Bravo: apply would refuse a grant");
        assertTrue(said().contains("they lose the grant at cleanup): 1"), said());
        assertTrue(said().contains(frank.getId().getValue() + " (Frank "), "the plan names who is not a member");

        final List<List<String>> lists = records(allowLists());
        assertEquals(lists.size(), 2, "only Bravo's list is explicit");
        assertEquals(lists.get(1).get(0), id(bravo));
        assertEquals(lists.get(1).get(2), String.join(" ", BRAVO_LIST));
        assertEquals(lists.get(1).get(3), String.join(" ", BRAVO_REWRITTEN));
        assertFalse(holds(WEBDEV, acme, ann), "plan reads only");

        console.reset();
        assertEquals(run("plan", "--out", mapping().toString()), 1, "a second plan would overwrite the edits");
        assertTrue(said().contains("never overwrites"), said());
    }

    @Test
    public void applyGrantsTheEditedMappingAndTheListsAndARerunAddsNothing() throws IOException {
        plan();
        final List<List<String>> records = records(mapping());
        rowOf(records, cat).set(6, "yes");
        records.add(new ArrayList<>(List.of(id(acme), "", dan.getId().getValue(), "", "", EDITOR, "", "")));
        write(mapping(), records);

        assertEquals(apply(), 0, said());
        assertTrue(holds(WEBDEV, acme, ann));
        assertTrue(holds(WEBDEV, acme, cat));
        assertTrue(holds(EDITOR, acme, bob));
        assertTrue(holds(EDITOR, acme, dan), "a row the owner added");
        assertFalse(holds(EDITOR, acme, ann));
        assertFalse(holds(EDITOR, bravo, frank));
        assertFalse(holds(WEBDEV, bravo, frank));
        assertTrue(holds(JS_WEB_DEV, null, cat), "global, as the jsWebDev column asked");
        assertFalse(holds(JS_WEB_DEV, null, ann));
        assertEquals(privileges.getPrivilege(WEBDEV, id(acme)).getDescription(), privileges.baseDescription(WEBDEV));
        assertEquals(TenancyFixtures.reread(bravo).getGrantablePrivileges(), BRAVO_REWRITTEN);
        assertTrue(holds(CONTENT_ADMIN, acme, ann), "the old rows stay until cleanup");

        console.reset();
        assertEquals(apply(), 0, said());
        assertFalse(said().contains("granted "), said());
        assertTrue(said().contains("unchanged allow-list"), said());
        assertEquals(privileges.getPrivilege(WEBDEV, id(acme)).getPeople(), List.of(ann.getId(), cat.getId()));
        assertTrue(privileges.remove(JS_WEB_DEV, null, cat.getId()), "test cleanup: the global row is shared");
    }

    @Test
    public void dryRunWritesNothing() {
        plan();
        assertEquals(apply("--dry-run"), 0, said());
        assertTrue(said().contains("would grant " + WEBDEV + " in " + id(acme)), said());
        assertTrue(said().contains("would set the allow-list"), said());
        assertFalse(holds(WEBDEV, acme, ann));
        assertEquals(TenancyFixtures.reread(bravo).getGrantablePrivileges(), BRAVO_LIST);
    }

    @Test
    public void anyErrorRefusesTheWholeRunAndNamesEveryOne() throws IOException {
        final String acmeId = id(acme);
        final String unknownOrg = UUID.randomUUID().toString();
        final String unknownPerson = UUID.randomUUID().toString();
        write(mapping(), List.of(OrgEditorPrivMigration.MAPPING_HEADER,
                mappingRow(acmeId, ann.getId().getValue(), WEBDEV, ""),
                mappingRow(unknownOrg, bob.getId().getValue(), EDITOR, ""),
                mappingRow(acmeId, unknownPerson, EDITOR, ""),
                mappingRow(acmeId, eve.getId().getValue(), EDITOR, ""),
                mappingRow(acmeId, dan.getId().getValue(), "admin", ""),
                mappingRow(acmeId, bob.getId().getValue(), EDITOR, "maybe"),
                mappingRow(acmeId, ann.getId().getValue(), EDITOR, ""),
                mappingRow(acmeId, "", EDITOR, "")));
        write(allowLists(), List.of(OrgEditorPrivMigration.ALLOW_LIST_HEADER,
                List.of(id(bravo), "", "peopleAdmin", EDITOR),
                List.of(id(bravo), "", String.join(" ", BRAVO_LIST), CONTENT_ADMIN + " " + EDITOR),
                List.of(unknownOrg, "", "", EDITOR)));

        assertEquals(apply(), 2, said());
        final String said = said();
        assertTrue(said.contains("no organization " + unknownOrg), said);
        assertTrue(said.contains("no person " + unknownPerson), said);
        assertTrue(said.contains(eve.getId().getValue() + " is not a member"), said);
        assertTrue(said.contains("not 'admin'"), said);
        assertTrue(said.contains("not 'maybe'"), said);
        assertTrue(said.contains("the same person in the same organization again"), said);
        assertTrue(said.contains("orgId and personId are required"), said);
        assertTrue(said.contains("allow-list changed since the plan"), said);
        assertTrue(said.contains("not a grantable privilege: " + CONTENT_ADMIN), said);
        assertTrue(said.contains("nothing written"), said);
        assertFalse(holds(WEBDEV, acme, ann), "the valid row is not written either");
        assertEquals(TenancyFixtures.reread(bravo).getGrantablePrivileges(), BRAVO_LIST);

        console.reset();
        Files.writeString(mapping(), "orgId,personId\n" + acmeId + "," + ann.getId().getValue() + "\n");
        assertEquals(run("apply", "--mapping", mapping().toString()), 2, said());
        assertTrue(said().contains("has no column proposed, jsWebDev"), said());
    }

    private static List<String> mappingRow(final String orgId, final String personId, final String proposed,
            final String jsWebDev) {
        return List.of(orgId, "", personId, "", "", proposed, jsWebDev, "");
    }

    @Test
    public void cleanupRefusesWhileSomeoneWouldLoseAccessThenDeletesOnlyTheOrgRows() throws IOException {
        final Person gina = TenancyFixtures.savedPerson("Gina");
        final Privilege global = privileges.getOrCreate(CONTENT_ADMIN, null, "shared site");
        assertTrue(privileges.savePrivilege(global.withNewPerson(gina.getId()), AuditActor.system()));
        plan();
        // The plan names Frank (not a member); only the cleanup's own words are under test below.
        console.reset();

        assertEquals(run("cleanup", "--mapping", mapping().toString()), 2, said());
        assertTrue(said().contains(ann.getId().getValue()), said());
        assertTrue(said().contains(bob.getId().getValue()), said());
        assertFalse(said().contains(frank.getId().getValue()), "Frank is marked none");
        assertTrue(holds(CONTENT_ADMIN, acme, ann), "a refused cleanup deletes nothing");

        assertEquals(apply(), 0, said());
        console.reset();
        assertEquals(run("cleanup", "--mapping", mapping().toString(), "--dry-run"), 0, said());
        assertTrue(said().contains("would delete " + MEDIA_ADMIN + " in "), said());
        assertTrue(holds(MEDIA_ADMIN, bravo, frank));

        console.reset();
        assertEquals(run("cleanup", "--mapping", mapping().toString()), 0, said());
        assertTrue(said().contains("3 old org row(s); 0 delete(s) failed"), said());
        for (final Organization org : List.of(acme, bravo)) {
            for (final String base : OrgEditorPrivMigration.OLD_BASES) {
                assertTrue(DAO.getInstance().getPrivilege(Privilege.idFor(base, id(org)), Cached.NO).isEmpty(),
                        base + " in " + org.getName());
            }
        }
        assertTrue(holds(CONTENT_ADMIN, null, gina), "the shared site's GLOBAL row is untouched");
        assertTrue(holds(WEBDEV, acme, ann), "the new rows stay");

        console.reset();
        assertEquals(run("cleanup", "--mapping", mapping().toString()), 0, said());
        assertTrue(said().contains("0 old org row(s)"), said());
        assertTrue(privileges.remove(CONTENT_ADMIN, null, gina.getId()), "test cleanup: the global row is shared");
    }

    @Test
    public void usageErrorsExitOne() {
        assertEquals(run(), 1);
        assertEquals(run("bogus"), 1);
        assertTrue(said().contains("Unknown command: bogus"), said());
        assertEquals(run("apply"), 1);
        assertTrue(said().contains("--mapping is required"), said());
        assertEquals(run("cleanup", "--mapping", dir.resolve("missing.csv").toString()), 1);
    }

    @Test
    public void allowListRewriteDropsTheOldBasesAndAddsEachNewOneOnce() {
        assertEquals(OrgEditorPrivMigration.rewrite(List.of(EDITOR, CONTENT_ADMIN, "tripMgr", MEDIA_ADMIN,
                "tripMgr")), List.of(EDITOR, "tripMgr", WEBDEV, PrivilegeCommands.DOC_ADMIN));
        assertFalse(OrgEditorPrivMigration.needsRewrite(null), "null offers everything already");
        assertFalse(OrgEditorPrivMigration.needsRewrite(List.of(EDITOR)));
        assertTrue(OrgEditorPrivMigration.needsRewrite(List.of(MEDIA_ADMIN)));
        assertEquals(OrgEditorPrivCli.allowListsBeside(Path.of("x", "Map.CSV")), Path.of("x", "Map-allowlists.csv"));
        assertEquals(OrgEditorPrivCli.allowListsBeside(Path.of("map")), Path.of("map-allowlists.csv"));
        final List<String> errors = new ArrayList<>();
        assertTrue(OrgEditorPrivMigration.parseMappings("", errors).isEmpty());
        assertEquals(errors, List.of("The mapping CSV is empty."));
    }
}
