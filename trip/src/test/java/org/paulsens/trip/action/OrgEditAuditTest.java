package org.paulsens.trip.action;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.mockito.Mockito;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.SpendCategories;
import org.paulsens.trip.util.RandomData;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * {@link OrgEditAudit}: an organization edit's audit row names a change of "Shared sites" and its direction, since
 * that checkbox is the organization's consent to being listed across organizations (medjugorje#155).
 */
public class OrgEditAuditTest {

    private static Organization org(final Boolean allowShared) {
        final Organization org = Organization.builder().name("Holy Redeemer Parish").build();
        org.setAllowSharedSites(allowShared);
        return org;
    }

    @Test
    public void anEditThatLeavesSharedSitesAloneSaysOnlyEdited() {
        Assert.assertEquals(OrgEditAudit.message(org(null), org(null)), "Organization 'Holy Redeemer Parish' edited");
        Assert.assertEquals(OrgEditAudit.message(org(Boolean.FALSE), org(Boolean.FALSE)),
                "Organization 'Holy Redeemer Parish' edited");
        Assert.assertEquals(OrgEditAudit.message(org(null), org(Boolean.TRUE)),
                "Organization 'Holy Redeemer Parish' edited", "never set and explicitly on are the same answer");
        Assert.assertEquals(OrgEditAudit.message(null, org(Boolean.FALSE)),
                "Organization 'Holy Redeemer Parish' edited", "nothing to compare with names no change");
    }

    /** A save of the spending-category list says so and how long the list now is; an unchanged list says nothing. */
    @Test
    public void aSpendingCategoryChangeIsNamed() {
        final Organization before = org(null);
        final Organization after = org(null);
        after.setSpendCategories(SpendCategories.newOrganization());
        Assert.assertEquals(OrgEditAudit.message(before, after),
                "Organization 'Holy Redeemer Parish' edited; spending categories changed (4 categories)");
        Assert.assertEquals(OrgEditAudit.message(after, before),
                "Organization 'Holy Redeemer Parish' edited; spending categories changed (0 categories)",
                "a cleared list reads the old one again");
        before.setSpendCategories(SpendCategories.newOrganization());
        Assert.assertEquals(OrgEditAudit.message(before, after), "Organization 'Holy Redeemer Parish' edited");
    }

    /** The default processor decides which account every inheriting trip's payments reach: its change is named. */
    @Test
    public void aDefaultProcessorChangeIsNamed() {
        final Organization before = org(null);
        final Organization after = org(null);
        after.getPaymentDefaults().setProcessorConfigId("cfg-unknown");
        Assert.assertEquals(OrgEditAudit.message(before, after),
                "Organization 'Holy Redeemer Parish' edited; default processor set to 'cfg-unknown' (cfg-unknown)",
                "an unreadable config is named by its id");
        Assert.assertEquals(OrgEditAudit.message(after, before),
                "Organization 'Holy Redeemer Parish' edited; default processor cleared");
    }

    /** A processor save names the prices it changed, and says nothing of prices it left alone. */
    @Test
    public void aProcessorSaveNamesThePricesItChanged() {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder().feeBps(290).feeFixedCents(30)
                .methods(Map.of("klarna", new PaymentProcessorConfig.MethodSetting(null, 599, 30, null))).build();
        final String before = OrgEditAudit.prices(config);
        Assert.assertEquals(before, "card 290 bps + 30c, klarna 599 bps + 30c");
        Assert.assertEquals(OrgEditAudit.priceChange(before, OrgEditAudit.prices(config)), "");
        config.setFeeBps(0);
        Assert.assertEquals(OrgEditAudit.priceChange(before, OrgEditAudit.prices(config)),
                "; prices card 290 bps + 30c, klarna 599 bps + 30c -> card 0 bps + 30c, klarna 599 bps + 30c");
        config.setMethods(Map.of("us_bank_account", new PaymentProcessorConfig.MethodSetting(null, null, null, 300)));
        Assert.assertEquals(OrgEditAudit.prices(config),
                "card 0 bps + 30c, us_bank_account default + default, cap 300c", "an unset part is the default");
    }

    /**
     * An entry with no price part holds only a legacy on-or-off switch: it is no price, so a save that drops it
     * names no price change, and the switch it cleared is named apart from the prices.
     */
    @Test
    public void aLegacySwitchIsNoPriceAndItsClearingIsNamedApart() {
        final PaymentProcessorConfig config = PaymentProcessorConfig.builder().feeBps(290).feeFixedCents(30)
                .methods(Map.of("klarna", new PaymentProcessorConfig.MethodSetting(false, null, null, null),
                        "affirm", new PaymentProcessorConfig.MethodSetting(true, 600, 30, null))).build();
        Assert.assertEquals(OrgEditAudit.prices(config), "card 290 bps + 30c, affirm 600 bps + 30c");
        Assert.assertEquals(OrgEditAudit.switches(config), "affirm on, klarna off");
        final OrgEditAudit.ProcessorState before = OrgEditAudit.ProcessorState.of(config);
        Assert.assertEquals(OrgEditAudit.processorChange(before, config), "", "nothing moved");

        config.setMethods(Map.of("affirm", new PaymentProcessorConfig.MethodSetting(null, 600, 30, null)));
        Assert.assertEquals(OrgEditAudit.processorChange(before, config),
                "; method switches cleared: affirm on, klarna off", "same prices: only the switches are named");

        config.setFeeBps(300);
        Assert.assertEquals(OrgEditAudit.processorChange(before, config),
                "; prices card 290 bps + 30c, affirm 600 bps + 30c -> card 300 bps + 30c, affirm 600 bps + 30c"
                        + "; method switches cleared: affirm on, klarna off");

        final OrgEditAudit.ProcessorState none = OrgEditAudit.ProcessorState.of(config);
        config.setMethods(Map.of("affirm", new PaymentProcessorConfig.MethodSetting(true, 600, 30, null)));
        Assert.assertEquals(OrgEditAudit.processorChange(none, config), "; method switches none -> affirm on",
                "a switch set (which no page or API does today) is named too");
    }

    @Test
    public void turningSharedSitesOffOrOnIsNamedWithItsDirection() {
        final String off = OrgEditAudit.message(org(null), org(Boolean.FALSE));
        Assert.assertTrue(off.startsWith("Organization 'Holy Redeemer Parish' edited; Shared sites turned off"), off);
        Assert.assertTrue(off.contains("Discover"), off);

        final String on = OrgEditAudit.message(org(Boolean.FALSE), org(null));
        Assert.assertTrue(on.startsWith("Organization 'Holy Redeemer Parish' edited; Shared sites turned on"), on);
        Assert.assertNotEquals(on, off, "the direction is in the row");
    }

    /**
     * The message is only as right as the two organizations handed to it. Through the REAL saves (the Profile
     * tab's, then the REST profile's shape: a fresh read, one field, {@code saveOrganization}), the row an
     * organization's trail gets says which way the box went, and a save that leaves it alone says so too: swapping
     * the arguments, or comparing the saved row with itself, fails here and nowhere else.
     */
    @Test
    public void aRealSaveAuditsWhichWaySharedSitesWent() throws IOException {
        final List<String> audited = new ArrayList<>();
        final OrgCommands cmds = recording(audited);
        final Organization org = cmds.createOrganization("Audited " + RandomData.genAlpha(10), null, null);
        Assert.assertNotNull(org);
        final String orgId = org.getId().getValue();
        final String edited = "Organization '" + org.getName() + "' edited";
        audited.clear();

        Assert.assertTrue(
                cmds.saveOrgProfile(orgId, org.getName(), null, null, null, null, null, Boolean.FALSE, null, null));
        Assert.assertEquals(audited.size(), 1, "one save, one row: " + audited);
        Assert.assertTrue(audited.get(0).startsWith(edited + "; Shared sites turned off"), audited.get(0));

        final Organization fresh = DAO.getInstance().getOrganization(org.getId(), Cached.NO).orElseThrow();
        fresh.setSharedSitesAllowed(true);
        Assert.assertTrue(cmds.saveOrganization(fresh));
        Assert.assertEquals(audited.size(), 2, audited.toString());
        Assert.assertTrue(audited.get(1).startsWith(edited + "; Shared sites turned on"), audited.get(1));

        Assert.assertTrue(
                cmds.saveOrgProfile(orgId, org.getName(), null, null, null, null, null, Boolean.TRUE, null, null));
        Assert.assertEquals(audited.size(), 3, audited.toString());
        Assert.assertEquals(audited.get(2), edited, "left on: the row names no change");
    }

    /** A site admin's bean whose audit rows land in {@code audited} (the real row needs no reading back). */
    private static OrgCommands recording(final List<String> audited) {
        final PrivilegeCommands none = Mockito.mock(PrivilegeCommands.class);
        final Caller admin = new Caller(Person.Id.from("audit-admin-" + RandomData.genAlpha(10)), true,
                new AuditActor("admin@test", "admin"), none);
        return new OrgCommands(() -> admin) {
            @Override
            void audit(final Caller current, final Organization about, final String message) {
                audited.add(message);
                super.audit(current, about, message);
            }
        };
    }

    /** Trip partners: each organization added or removed is named, so the trail says who opened the door. */
    @Test
    public void tripPartnersAddedAndRemovedAreNamed() {
        final String a = "aaaaaaaa-0000-4000-8000-00000000000a";
        final String b = "bbbbbbbb-0000-4000-8000-00000000000b";
        final Map<String, String> names = Map.of(a, "Receiver Org", b, "Acme");
        final Function<Organization.Id, Optional<Organization>> lookup =
                id -> Optional.ofNullable(names.get(id.getValue()))
                        .map(name -> Organization.builder().name(name).build());
        final Organization before = org(null);
        before.setTripPartnerIds(List.of(b));
        final Organization after = org(null);
        after.setTripPartnerIds(List.of(a));
        Assert.assertEquals(OrgEditAudit.message(before, after, lookup), "Organization 'Holy Redeemer Parish' edited"
                + "; trips shared with 'Receiver Org'; stopped sharing trips with 'Acme'");
        Assert.assertEquals(OrgEditAudit.message(after, after, lookup), "Organization 'Holy Redeemer Parish' edited",
                "unchanged partners name nothing");
        final Organization unknown = org(null);
        unknown.setTripPartnerIds(List.of("cccccccc-0000-4000-8000-00000000000c"));
        Assert.assertTrue(OrgEditAudit.message(org(null), unknown, lookup)
                .endsWith("trips shared with 'cccccccc-0000-4000-8000-00000000000c'"), "an unreadable org by id");
    }
}
