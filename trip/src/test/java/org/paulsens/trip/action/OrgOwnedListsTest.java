package org.paulsens.trip.action;

import java.util.List;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.testng.Assert;
import org.testng.annotations.Test;

/** {@link OrgOwnedLists}: the write guard both of an organization's named lists start with, and the naming rule. */
public class OrgOwnedListsTest {

    private static final String ORG = "org-owned-lists-org";

    /** An org bean whose caller is no admin of the org and holds exactly the named org-scoped grant, if any. */
    private static OrgCommands orgsFor(final String orgBase) {
        final OrgCommands orgs = Mockito.mock(OrgCommands.class);
        final Person.Id who = Person.Id.newInstance();
        final PrivilegeCommands privs = TestCallers.grantsNothing();
        if (orgBase != null) {
            Mockito.when(privs.check(orgBase, ORG, who)).thenReturn(true);
        }
        Mockito.when(orgs.canManageOrg(ORG)).thenReturn(false);
        Mockito.when(orgs.caller()).thenReturn(new Caller(who, false, AuditActor.from(null), privs));
        return orgs;
    }

    @Test
    public void aCallerWhoMayNotManageTheOrgIsRefusedWithTheCallersOwnSentence() {
        final OrgCommands orgs = orgsFor(null);
        Assert.assertNull(OrgOwnedLists.editable(orgs, ORG, "Only its admins can."));
        Mockito.verify(orgs, Mockito.never()).freshOrg(ORG);
        final OrgCommands editor = orgsFor(PrivilegeCommands.EDITOR);
        Assert.assertNull(OrgOwnedLists.editable(editor, ORG, "refused"), "an Org Editor configures no site");
        Mockito.verify(editor, Mockito.never()).freshOrg(ORG);
    }

    /** The org's Org Web Dev edits its named lists (brand colors, palettes): SITE_CONFIG. */
    @Test
    public void anOrgWebDevGetsAFreshCopyToo() {
        final OrgCommands orgs = orgsFor(PrivilegeCommands.WEBDEV);
        final Organization org = new Organization();
        Mockito.when(orgs.freshOrg(ORG)).thenReturn(org);
        Assert.assertSame(OrgOwnedLists.editable(orgs, ORG, "refused"), org);
    }

    @Test
    public void anAdminIsRefusedAndAnOrgThatIsGoneGetsNothing() {
        final OrgCommands admin = orgsFor(null);
        Mockito.when(admin.canManageOrg(ORG)).thenReturn(true);
        Assert.assertNull(OrgOwnedLists.editable(admin, ORG, "refused"), "an admin configures no site by being one");
        final OrgCommands orgs = orgsFor(PrivilegeCommands.WEBDEV);
        final Organization org = new Organization();
        Mockito.when(orgs.freshOrg(ORG)).thenReturn(org);
        Assert.assertSame(OrgOwnedLists.editable(orgs, ORG, "refused"), org);
        Mockito.when(orgs.freshOrg(ORG)).thenReturn(null);
        Assert.assertNull(OrgOwnedLists.editable(orgs, ORG, "refused"), "a vanished org is refused, not saved");
    }

    @Test
    public void anItemIsFoundByItsIdOrNotAtAll() {
        final List<String[]> items = List.<String[]>of(new String[] {"a", "Sea"}, new String[] {"b", "Sky"});
        Assert.assertEquals(OrgOwnedLists.indexOf(items, item -> item[0], "b"), 1);
        Assert.assertEquals(OrgOwnedLists.indexOf(items, item -> item[0], "z"), -1);
        Assert.assertEquals(OrgOwnedLists.indexOf(items, item -> item[0], null), -1);
    }

    @Test
    public void aNameIsTrimmedCollapsedAndCappedAndUniqueWithoutCase() {
        Assert.assertEquals(OrgOwnedLists.clean("  Sea   blue ", 20), "Sea blue");
        Assert.assertNull(OrgOwnedLists.clean("   ", 20));
        Assert.assertNull(OrgOwnedLists.clean(null, 20));
        Assert.assertNull(OrgOwnedLists.clean("x".repeat(21), 20));
        final List<String[]> items = List.<String[]>of(new String[] {"a", "Sea Blue"}, new String[] {"b", null});
        Assert.assertFalse(OrgOwnedLists.free(items, item -> item[0], item -> item[1], "sea blue", null));
        Assert.assertTrue(OrgOwnedLists.free(items, item -> item[0], item -> item[1], "sea blue", "a"),
                "an item may keep its own name");
        Assert.assertTrue(OrgOwnedLists.free(items, item -> item[0], item -> item[1], "Green", null));
    }
}
