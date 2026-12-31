package org.paulsens.trip.action;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.content.HtmlCheck;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.StoreAccounts;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.store.TaxRates;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import static org.paulsens.trip.action.StoreStaffFixtures.assertSaid;
import static org.paulsens.trip.action.StoreStaffFixtures.callerOf;
import static org.paulsens.trip.action.StoreStaffFixtures.growls;
import static org.paulsens.trip.action.StoreStaffFixtures.growlsIn;
import static org.paulsens.trip.action.StoreStaffFixtures.storedSettings;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * A store's settings as its Store Admin changes them ({@code docs/store.md}, "StoreSettingsCommands"): who may,
 * that every write is ONE change on a fresh read, what keeps a store from opening, pickup locations and their
 * sales tax, and the audit trail. Every store here is the test's own.
 */
public class StoreSettingsCommandsTest {

    private static final Locale SPANISH = Locale.forLanguageTag("es");
    private static final Locale CROATIAN = Locale.forLanguageTag("hr");
    private static final String NOT_ALLOWED = "feedback.storeSettings.notAllowed";

    /** One store of a test's own: its organization, and the Store Admin who changes it. */
    private record Shop(Organization org, String orgId, Person admin) {

        StoreSettingsCommands settings() {
            return as(admin);
        }
    }

    @BeforeClass
    public void seed() {
        StoreStaffFixtures.reseed();
    }

    private static Shop newShop() {
        final Organization org = StoreStaffFixtures.orgWithStore("Shop");
        return new Shop(org, org.getId().getValue(),
                StoreStaffFixtures.memberHolding(org, "Sasha", PrivilegeCommands.STORE_ADMIN));
    }

    /** A store with everything it needs to open, still closed unless {@code open}. */
    private static Shop readyShop(final boolean open) {
        final Shop shop = newShop();
        StoreStaffFixtures.readyStore(shop.org(), open);
        return shop;
    }

    private static StoreSettingsCommands as(final Person person) {
        return new StoreSettingsCommands(() -> callerOf(person));
    }

    private static void assertRefused(final BooleanSupplier command, final String sentence) {
        assertSaid(growls(() -> assertFalse(command.getAsBoolean())), sentence);
    }

    /** {@code after} is {@code before} with exactly {@code change} made, the save's own stamp aside. */
    private static void assertOnlyChange(final StoreSettings before, final StoreSettings after,
            final Consumer<StoreSettings> change) {
        change.accept(before);
        before.setUpdated(after.getUpdated());
        before.setUpdatedBy(after.getUpdatedBy());
        before.setVersion(after.getVersion());
        assertEquals(after, before);
    }

    private static PickupLocation location(final String name, final String percent) {
        final PickupLocation location = new PickupLocation();
        location.setName(name);
        location.setAddress("5 Sample Lane");
        location.setRatePpm(TaxRates.ppm(new BigDecimal(percent)));
        return location;
    }

    private static String onlyPickupId(final String orgId) {
        return storedSettings(orgId).getPickupLocations().get(0).getId();
    }

    // ------------------------------------------------------------------ who

    @Test
    public void everyWriterRefusesAnyoneWhoDoesNotManageThisStore() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final String pickupId = onlyPickupId(orgId);
        final Person items = StoreStaffFixtures.memberHolding(shop.org(), "Ivy", PrivilegeCommands.STORE_ITEMS);
        final Person orgAdmin = StoreStaffFixtures.member(shop.org(), "Olga");
        TenancyFixtures.makeOrgAdmin(shop.org(), orgAdmin);
        final Person elsewhere = newShop().admin();
        final long version = storedSettings(orgId).getVersion();
        final String refusal = Text.get(NOT_ALLOWED);

        final Map<String, StoreSettingsCommands> refused = Map.of(
                "a Store Items holder", as(items),
                "an org admin without the grant", as(orgAdmin),
                "another organization's Store Admin", as(elsewhere),
                "nobody signed in", new StoreSettingsCommands(StoreStaffFixtures::anonymous));
        for (final Map.Entry<String, StoreSettingsCommands> who : refused.entrySet()) {
            final StoreSettingsCommands bean = who.getValue();
            final StoreSettings typed = storedSettings(orgId);
            typed.setName("Taken over");
            assertRefused(() -> bean.save(typed), refusal);
            assertRefused(() -> bean.setEnabled(orgId, true), refusal);
            assertRefused(() -> bean.setCollectsTax(orgId, true), refusal);
            assertRefused(() -> bean.savePickup(orgId, location("Side door", "5")), refusal);
            assertRefused(() -> bean.retirePickup(orgId, pickupId), refusal);
            assertRefused(() -> bean.restorePickup(orgId, pickupId), refusal);
            assertNull(bean.forEdit(orgId), who.getKey() + " reads no settings");
            assertNull(bean.pickupForEdit(orgId, pickupId));
            assertNull(bean.pickupForEdit(orgId, ""));
            assertTrue(bean.openProblems(orgId).isEmpty());
            assertTrue(bean.openProblemCodes(orgId).isEmpty());
            assertTrue(bean.processorChoices(orgId).isEmpty());
        }
        assertNull(as(items).policyDocument(orgId, "STORE_TERMS"));
        assertNull(as(elsewhere).policyDocument(orgId, "STORE_TERMS"));
        assertNull(as(orgAdmin).policyDocument(orgId, "STORE_TERMS"), "nor does its admin, who holds no document");
        final Person docs = StoreStaffFixtures.memberHolding(shop.org(), "Dora", PrivilegeCommands.DOC_ADMIN);
        assertNotNull(as(docs).policyDocument(orgId, "STORE_TERMS"),
                "the policies alone also answer to the organization's documents managers");
        assertEquals(storedSettings(orgId).getVersion(), version, "and nothing was written");

        assertNotNull(shop.settings().forEdit(orgId), "its own Store Admin may");
        assertNotNull(new StoreSettingsCommands(TestCallers::siteAdmin).forEdit(orgId), "and a site administrator");
    }

    @Test
    public void nobodyManagesAStoreThatIsNotAvailable() {
        final Shop shop = readyShop(false);
        StoreStaffFixtures.available(shop.orgId(), false);
        for (final StoreSettingsCommands bean : List.of(shop.settings(),
                new StoreSettingsCommands(TestCallers::siteAdmin))) {
            assertNull(bean.forEdit(shop.orgId()));
            assertRefused(() -> bean.setEnabled(shop.orgId(), true), Text.get(NOT_ALLOWED));
            assertRefused(() -> bean.setCollectsTax(shop.orgId(), true), Text.get(NOT_ALLOWED));
        }
        assertFalse(storedSettings(shop.orgId()).isEnabled());
        assertFalse(shop.settings().save(null), "no settings, nothing to save");
    }

    // ------------------------------------------------------------------ one change on a fresh read

    @Test
    public void eachSwitchChangesItsOneField() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();

        StoreSettings before = storedSettings(orgId);
        assertTrue(bean.setCollectsTax(orgId, true));
        assertOnlyChange(before, storedSettings(orgId), StoreSettingsCommandsTest::taxOn);
        assertEquals(storedSettings(orgId).taxModeInForce(), TaxMode.MANUAL);
        assertEquals(storedSettings(orgId).getUpdatedBy(), shop.admin().getId(), "a save is stamped with who made it");

        final long version = storedSettings(orgId).getVersion();
        assertTrue(bean.setCollectsTax(orgId, true), "already on: nothing to do");
        assertEquals(storedSettings(orgId).getVersion(), version, "and nothing written");

        before = storedSettings(orgId);
        assertTrue(bean.setEnabled(orgId, true));
        assertOnlyChange(before, storedSettings(orgId), settings -> settings.setEnabled(true));
        assertTrue(bean.setEnabled(orgId, true), "already open");

        before = storedSettings(orgId);
        assertTrue(bean.setCollectsTax(orgId, false));
        assertOnlyChange(before, storedSettings(orgId), StoreSettingsCommandsTest::taxOff);
        assertEquals(storedSettings(orgId).taxModeInForce(), TaxMode.NONE);

        before = storedSettings(orgId);
        assertTrue(bean.setEnabled(orgId, false), "closing always works");
        assertOnlyChange(before, storedSettings(orgId), settings -> settings.setEnabled(false));
    }

    private static void taxOn(final StoreSettings settings) {
        settings.setCollectsTax(true);
        settings.setTaxMode(TaxMode.MANUAL);
    }

    private static void taxOff(final StoreSettings settings) {
        settings.setCollectsTax(false);
        settings.setTaxMode(TaxMode.NONE);
    }

    @Test
    public void aFormOpenedBeforeAnotherAdminsChangesPutsNothingOldBack() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands first = shop.settings();
        final StoreSettingsCommands second = new StoreSettingsCommands(TestCallers::siteAdmin);

        final StoreSettings openForm = first.forEdit(orgId);
        final PickupLocation openPickup = first.pickupForEdit(orgId, onlyPickupId(orgId));
        assertTrue(second.setCollectsTax(orgId, true));
        assertTrue(second.savePickup(orgId, location("Side door", "7.5")));
        assertTrue(second.setEnabled(orgId, true));

        openForm.setName("Renamed by the first admin");
        assertTrue(first.save(openForm), "a save of the general form does not race the other changes");
        final StoreSettings afterForm = storedSettings(orgId);
        assertEquals(afterForm.getName(), "Renamed by the first admin");
        assertTrue(afterForm.isCollectsTax(), "the tax switch the form never showed stays as the other admin set it");
        assertTrue(afterForm.isEnabled(), "and the open switch");
        assertEquals(afterForm.getPickupLocations().size(), 2, "and the pickup location added meanwhile");

        openPickup.setInstructions("Ring the bell");
        assertTrue(first.savePickup(orgId, openPickup));
        final StoreSettings afterPickup = storedSettings(orgId);
        assertEquals(afterPickup.pickup(openPickup.getId()).getInstructions(), "Ring the bell");
        assertEquals(afterPickup.getName(), "Renamed by the first admin", "one list entry changed, nothing else");
        assertEquals(afterPickup.getPickupLocations().size(), 2);
        assertEquals(afterPickup.getPickupLocations().get(1).getRatePpm(), 75_000);
    }

    // ------------------------------------------------------------------ the general form

    @Test
    public void theGeneralFormIsValidatedCleanedAndSaved() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final StoreSettings before = storedSettings(orgId);

        final StoreSettings form = bean.forEdit(orgId);
        form.setName("  Parish Shop  ");
        form.setIntroHtml("<p onclick=\"steal()\">Welcome <b>all</b></p><script>alert(1)</script>");
        form.setTimeZone(" America/Chicago ");
        assertTrue(bean.setCategoriesText(form, "Apparel, Books\napparel\n  Gifts ;Books\n\n"));
        assertTrue(bean.setNotifyText(form, "Store@Example.com\nstore@example.com, second@example.org"));
        form.setAccounts(StoreAccounts.builder().sales("Shop Sales").clearing(" ").build());
        form.setSellerAddress("  9 Example Way\nSpringfield, TX 75000  ");
        form.setSellerEmail(" shop@example.org ");
        form.setSellerPhone(" 555-0199 ");
        form.setEnabled(true);
        form.setCollectsTax(true);
        form.getPickupLocations().clear();
        assertTrue(bean.save(form));

        final StoreSettings saved = storedSettings(orgId);
        assertEquals(saved.getName(), "Parish Shop");
        assertTrue(saved.getIntroHtml().contains("Welcome <b>all</b>"), saved.getIntroHtml());
        assertFalse(saved.getIntroHtml().contains("script"), "the intro is stored cleaned");
        assertFalse(saved.getIntroHtml().contains("onclick"));
        assertEquals(saved.getTimeZone(), "America/Chicago");
        assertEquals(saved.getCategories(), List.of("Apparel", "Books", "Gifts"), "each once, whatever its case");
        assertEquals(saved.getNotifyEmails(), List.of("store@example.com", "second@example.org"),
                "addresses in lowercase, each once");
        assertEquals(saved.getAccounts().getSales(), "Shop Sales");
        assertEquals(saved.getAccounts().getClearing(), StoreAccounts.DEFAULT_CLEARING,
                "a blank account name reads as its default again");
        assertEquals(saved.getAccounts().getRefunds(), StoreAccounts.DEFAULT_REFUNDS);
        assertEquals(saved.getSellerAddress(), "9 Example Way\nSpringfield, TX 75000");
        assertEquals(saved.getSellerEmail(), "shop@example.org");
        assertEquals(saved.getSellerPhone(), "555-0199");
        assertFalse(saved.isEnabled(), "the form does not own the open switch");
        assertFalse(saved.isCollectsTax(), "nor the tax switch");
        assertEquals(saved.getPickupLocations(), before.getPickupLocations(), "nor the pickup locations");
        assertEquals(saved.getProcessorConfigId(), before.getProcessorConfigId());

        assertEquals(bean.categoriesText(saved), "Apparel\nBooks\nGifts");
        assertEquals(bean.notifyText(saved), "store@example.com\nsecond@example.org");
        assertEquals(bean.categoriesText(null), "");
        assertEquals(bean.notifyText(null), "");
        assertFalse(bean.setCategoriesText(null, "A"));
        assertFalse(bean.setNotifyText(null, "a@example.com"));

        final StoreSettings blanked = bean.forEdit(orgId);
        blanked.setName(" ");
        blanked.setIntroHtml(null);
        blanked.setTimeZone("");
        bean.setCategoriesText(blanked, null);
        bean.setNotifyText(blanked, " ");
        blanked.setAccounts(null);
        blanked.setSellerAddress(" ");
        blanked.setSellerEmail("");
        blanked.setSellerPhone(null);
        assertTrue(bean.save(blanked), "saving does not require the seller's address; opening does");
        final StoreSettings emptied = storedSettings(orgId);
        assertNull(emptied.getName());
        assertNull(emptied.getIntroHtml());
        assertNull(emptied.getTimeZone());
        assertEquals(emptied.zone().getId(), StoreSettings.DEFAULT_TIME_ZONE);
        assertTrue(emptied.getCategories().isEmpty());
        assertTrue(emptied.getNotifyEmails().isEmpty());
        assertEquals(emptied.getAccounts(), new StoreAccounts());
        assertNull(emptied.getSellerAddress());
        assertNull(emptied.getSellerEmail());
        assertNull(emptied.getSellerPhone());
    }

    @Test
    public void aBadGeneralFieldRefusesTheSaveWithItsSentence() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final long version = storedSettings(orgId).getVersion();

        refusedForm(bean, orgId, form -> form.setName("n".repeat(StoreSettingsCommands.MAX_NAME + 1)),
                Text.get("feedback.storeSettings.nameTooLong", StoreSettingsCommands.MAX_NAME));
        final String longIntro = "<p>" + "x".repeat(StoreSettingsCommands.MAX_INTRO) + "</p>";
        refusedForm(bean, orgId, form -> form.setIntroHtml(longIntro),
                Text.get("feedback.storeSettings.introTooLong", StoreSettingsCommands.MAX_INTRO));
        refusedForm(bean, orgId, form -> form.setTimeZone("Mars/Olympus_Mons"),
                Text.get("feedback.storeSettings.zoneUnknown"));
        final String tooMany = Text.get("feedback.storeSettings.categoriesTooMany",
                StoreSettingsCommands.MAX_CATEGORIES, StoreSettingsCommands.MAX_CATEGORY);
        refusedForm(bean, orgId, form -> form.setCategories(numbered("Category ",
                StoreSettingsCommands.MAX_CATEGORIES + 1)), tooMany);
        final String longCategory = "c".repeat(StoreSettingsCommands.MAX_CATEGORY + 1);
        refusedForm(bean, orgId, form -> form.setCategories(List.of(longCategory)), tooMany);
        refusedForm(bean, orgId, form -> bean.setNotifyText(form, "ok@example.com\nnot an address"),
                Text.get("feedback.storeSettings.notifyInvalid", "not an address"));
        refusedForm(bean, orgId, form -> form.setNotifyEmails(addresses(StoreSettingsCommands.MAX_NOTIFY + 1)),
                Text.get("feedback.storeSettings.notifyTooMany", StoreSettingsCommands.MAX_NOTIFY));
        refusedForm(bean, orgId, form -> form.setSellerAddress("a".repeat(StoreSettingsCommands.MAX_ADDRESS + 1)),
                Text.get("feedback.storeSettings.sellerAddressTooLong", StoreSettingsCommands.MAX_ADDRESS));
        refusedForm(bean, orgId, form -> form.setSellerEmail("not-an-address"),
                Text.get("feedback.storeSettings.notifyInvalid", "not-an-address"));
        final String longAddress = "a".repeat(StoreSettingsCommands.MAX_EMAIL) + "@example.com";
        refusedForm(bean, orgId, form -> form.setSellerEmail(longAddress),
                Text.get("feedback.storeSettings.notifyInvalid", longAddress));
        refusedForm(bean, orgId, form -> form.setSellerPhone("5".repeat(StoreSettingsCommands.MAX_SELLER_PHONE + 1)),
                Text.get("feedback.storeSettings.sellerPhoneTooLong", StoreSettingsCommands.MAX_SELLER_PHONE));
        final String accountTooLong = Text.get("feedback.storeSettings.accountTooLong",
                StoreSettingsCommands.MAX_ACCOUNT);
        final String longName = "a".repeat(StoreSettingsCommands.MAX_ACCOUNT + 1);
        refusedForm(bean, orgId, form -> form.setAccounts(StoreAccounts.builder().clearing(longName).build()),
                accountTooLong);
        refusedForm(bean, orgId, form -> form.setAccounts(StoreAccounts.builder().sales(longName).build()),
                accountTooLong);
        refusedForm(bean, orgId, form -> form.setAccounts(StoreAccounts.builder().salesTaxPayable(longName).build()),
                accountTooLong);
        refusedForm(bean, orgId, form -> form.setAccounts(StoreAccounts.builder().refunds(longName).build()),
                accountTooLong);
        assertEquals(storedSettings(orgId).getVersion(), version, "no refused form was saved");

        final StoreSettings atTheCaps = bean.forEdit(orgId);
        atTheCaps.setName("n".repeat(StoreSettingsCommands.MAX_NAME));
        atTheCaps.setSellerAddress("a".repeat(StoreSettingsCommands.MAX_ADDRESS));
        atTheCaps.setSellerPhone("5".repeat(StoreSettingsCommands.MAX_SELLER_PHONE));
        atTheCaps.setNotifyEmails(addresses(StoreSettingsCommands.MAX_NOTIFY));
        assertTrue(bean.save(atTheCaps), "exactly at each cap is fine");
    }

    private static void refusedForm(final StoreSettingsCommands bean, final String orgId,
            final Consumer<StoreSettings> typed, final String sentence) {
        final StoreSettings form = bean.forEdit(orgId);
        typed.accept(form);
        final List<String> said = growls(() -> assertFalse(bean.save(form)));
        assertSaid(said, sentence);
        assertSaid(said, Text.get("feedback.shared.notSaved"));
    }

    private static List<String> numbered(final String prefix, final int count) {
        final List<String> all = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            all.add(prefix + i);
        }
        return all;
    }

    private static List<String> addresses(final int count) {
        return numbered("staff", count).stream().map(name -> name + "@example.com").toList();
    }

    // ------------------------------------------------------------------ the processor

    @Test
    public void theProcessorMenuIsThisOrganizationsEnabledConfigsAndTheOneTheStoreNames() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final String stored = storedSettings(orgId).getProcessorConfigId();
        final String second = StoreStaffFixtures.processor(orgId, "Another Processor", true);
        final String off = StoreStaffFixtures.processor(orgId, "Switched Off", false);
        final String foreign = StoreStaffFixtures.processor(newShop().orgId(), "Somebody Else's", true);

        assertEquals(labels(bean.processorChoices(orgId)), List.of("Another Processor", "Test Processor"),
                "enabled ones, by label, and never another organization's");
        assertEquals(ids(bean.processorChoices(" " + orgId + " ")), List.of(second, stored));

        StoreStaffFixtures.processorEnabled(orgId, stored, false);
        final List<PaymentProcessorConfig> choices = bean.processorChoices(orgId);
        assertEquals(labels(choices), List.of("Another Processor",
                Text.get("feedback.storeSettings.processorNotEnabled", "Test Processor")),
                "the config the store names is listed even when it was turned off, and says so");
        assertEquals(choices.get(1).getLabel(), "Test Processor (not enabled)");
        assertFalse(choices.get(1).isEnabled());
        assertEquals(choices.get(1).getId().getValue(), stored);
        assertEquals(DAO.getInstance().getPaymentProcessorConfig(shop.org().getId(),
                PaymentProcessorConfig.Id.from(stored), Cached.NO).orElseThrow().getLabel(),
                "Test Processor", "the label is a display copy: the stored row is not touched");
        assertFalse(ids(choices).contains(off), "a disabled config the store does not name is not offered");
        assertFalse(ids(choices).contains(foreign));

        final StoreSettings unchanged = bean.forEdit(orgId);
        unchanged.setName("Saved with a disabled processor");
        assertTrue(bean.save(unchanged), "an unchanged processor is kept, whatever became of it");
        assertEquals(storedSettings(orgId).getProcessorConfigId(), stored);

        final String unknown = Text.get("feedback.storeSettings.processorUnknown");
        refusedForm(bean, orgId, form -> form.setProcessorConfigId(off), unknown);
        refusedForm(bean, orgId, form -> form.setProcessorConfigId(foreign), unknown);
        refusedForm(bean, orgId, form -> form.setProcessorConfigId("no-such-config"), unknown);

        final StoreSettings changed = bean.forEdit(orgId);
        changed.setProcessorConfigId(" " + second + " ");
        assertTrue(bean.save(changed), "a change must be one of the enabled configs");
        assertEquals(storedSettings(orgId).getProcessorConfigId(), second);
        refusedForm(bean, orgId, form -> form.setProcessorConfigId(stored), unknown);

        final StoreSettings cleared = bean.forEdit(orgId);
        cleared.setProcessorConfigId(" ");
        assertTrue(bean.save(cleared));
        assertNull(storedSettings(orgId).getProcessorConfigId(), "blank is the organization's default");
    }

    @Test
    public void theProcessorMenuIsKeptForTheRequestAndReadAgainAfterASave() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final String stored = storedSettings(orgId).getProcessorConfigId();
        final String second = StoreStaffFixtures.processor(orgId, "Another Processor", true);
        StoreStaffFixtures.processorEnabled(orgId, stored, false);

        TestFaces.install(new HashMap<>());
        try {
            assertEquals(bean.processorChoices(orgId).size(), 2);
            StoreStaffFixtures.processor(orgId, "Added Mid-Request", true);
            assertEquals(bean.processorChoices(orgId).size(), 2, "one answer per request");
            final StoreSettings form = bean.forEdit(orgId);
            form.setProcessorConfigId(second);
            assertTrue(bean.save(form));
            assertEquals(labels(bean.processorChoices(orgId)), List.of("Added Mid-Request", "Another Processor"),
                    "after the save the menu no longer lists the disabled config the store used to name");
        } finally {
            TestFaces.clear();
        }
    }

    private static List<String> labels(final List<PaymentProcessorConfig> choices) {
        return choices.stream().map(PaymentProcessorConfig::getLabel).toList();
    }

    private static List<String> ids(final List<PaymentProcessorConfig> choices) {
        return choices.stream().map(choice -> choice.getId().getValue()).toList();
    }

    // ------------------------------------------------------------------ opening

    @Test
    public void whatKeepsAStoreFromOpeningIsListedTwiceInOneOrder() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final List<String> codes = new ArrayList<>(List.of(StoreSettingsCommands.NO_PROCESSOR,
                StoreSettingsCommands.NO_PICKUP, StoreSettingsCommands.NO_TERMS,
                StoreSettingsCommands.NO_REFUND_POLICY, StoreSettingsCommands.NO_SELLER_ADDRESS));
        final List<String> sentences = new ArrayList<>(List.of(
                Text.get("feedback.storeSettings.open.noProcessor"),
                Text.get("feedback.storeSettings.open.noPickup"),
                Text.get("feedback.storeSettings.open.noTerms"),
                Text.get("feedback.storeSettings.open.noRefundPolicy"),
                Text.get("feedback.storeSettings.open.noSellerAddress")));
        assertEquals(bean.openProblemCodes(orgId), codes, "a store with nothing set up");
        assertEquals(bean.openProblems(orgId), sentences);
        cannotOpen(bean, orgId, sentences.get(0));

        // The seller's address first: the last problem goes, the order of the rest stays.
        final StoreSettings form = bean.forEdit(orgId);
        form.setSellerAddress("3 Example Court");
        assertTrue(bean.save(form));
        dropLast(codes, sentences);
        assertEquals(bean.openProblemCodes(orgId), codes);
        assertEquals(bean.openProblems(orgId), sentences);

        final WaiverCommands waivers = new WaiverCommands(() -> callerOf(shop.admin()));
        assertTrue(waivers.createDocument(orgId, AdminDocKind.STORE_REFUND, null, StoreStaffFixtures.REFUND_BODY,
                null).ok());
        dropLast(codes, sentences);
        assertEquals(bean.openProblemCodes(orgId), codes);
        assertEquals(bean.openProblems(orgId), sentences);
        assertTrue(waivers.createDocument(orgId, AdminDocKind.STORE_TERMS, null, StoreStaffFixtures.TERMS_BODY,
                null).ok());
        dropLast(codes, sentences);
        assertEquals(bean.openProblemCodes(orgId), codes);

        assertTrue(bean.savePickup(orgId, location("Front desk", "8.25")));
        dropLast(codes, sentences);
        assertEquals(bean.openProblemCodes(orgId), List.of(StoreSettingsCommands.NO_PROCESSOR));
        assertEquals(bean.openProblems(orgId), sentences);
        cannotOpen(bean, orgId, sentences.get(0));

        final String configId = StoreStaffFixtures.processor(orgId, "Shop Processor", false);
        final StoreSettings named = storedSettings(orgId);
        named.setProcessorConfigId(configId);
        StoreStaffFixtures.save(named);
        assertEquals(bean.openProblemCodes(orgId), List.of(StoreSettingsCommands.NO_PROCESSOR),
                "a processor that is not enabled is no processor");
        StoreStaffFixtures.processorEnabled(orgId, configId, true);
        assertTrue(bean.openProblemCodes(orgId).isEmpty());
        assertTrue(bean.openProblems(orgId).isEmpty());
        assertTrue(bean.setEnabled(orgId, true), "ready: it opens");
        assertTrue(storedSettings(orgId).isEnabled());
    }

    private static void cannotOpen(final StoreSettingsCommands bean, final String orgId, final String firstProblem) {
        final List<String> said = growls(() -> assertFalse(bean.setEnabled(orgId, true)));
        assertSaid(said, Text.get("feedback.storeSettings.notOpened"));
        assertSaid(said, firstProblem);
        assertFalse(storedSettings(orgId).isEnabled());
    }

    private static void dropLast(final List<String> codes, final List<String> sentences) {
        codes.remove(codes.size() - 1);
        sentences.remove(sentences.size() - 1);
    }

    @Test
    public void aStoreWhoseOnlyPickupLocationIsRetiredCannotOpen() {
        final Shop shop = readyShop(false);
        final StoreSettingsCommands bean = shop.settings();
        assertTrue(bean.retirePickup(shop.orgId(), onlyPickupId(shop.orgId())), "a closed store may retire its last");
        assertEquals(bean.openProblemCodes(shop.orgId()), List.of(StoreSettingsCommands.NO_PICKUP));
        cannotOpen(bean, shop.orgId(), Text.get("feedback.storeSettings.open.noPickup"));
    }

    @Test
    public void openingShowsInTheSameRequest() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreAccess access = new StoreAccess(() -> callerOf(shop.admin()));
        TestFaces.install(new HashMap<>());
        try {
            assertFalse(access.isOpen(orgId), "closed, and that answer is kept for the request");
            assertTrue(shop.settings().setEnabled(orgId, true));
            assertTrue(access.isOpen(orgId), "the page drawn by the request that opened the store shows it open");
            assertTrue(shop.settings().setEnabled(orgId, false));
            assertFalse(access.isOpen(orgId), "and closed again at once");
        } finally {
            TestFaces.clear();
        }
    }

    // ------------------------------------------------------------------ pickup locations

    @Test
    public void aPickupLocationIsAddedReplacedByItsIdRetiredRestoredAndNeverRemoved() {
        final Shop shop = readyShop(true);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final String firstId = onlyPickupId(orgId);

        final PickupLocation blank = bean.pickupForEdit(orgId, " ");
        assertNull(blank.getId(), "a blank id is a new location");
        blank.setName("  Airport Gate  ");
        blank.setAddress("Terminal B");
        blank.setInstructions("Look for the banner");
        blank.setJurisdictionLabel("City and county sales tax");
        blank.setRetired(true);
        assertTrue(bean.setRatePercent(blank, new BigDecimal("8.375")));
        assertTrue(bean.savePickup(orgId, blank));
        final PickupLocation added = storedSettings(orgId).getPickupLocations().get(1);
        assertTrue(StoreIds.isId(added.getId()));
        assertNotEquals(added.getId(), firstId);
        assertEquals(added.getName(), "Airport Gate");
        assertEquals(added.getAddress(), "Terminal B");
        assertEquals(added.getInstructions(), "Look for the banner");
        assertEquals(added.getJurisdictionLabel(), "City and county sales tax");
        assertEquals(added.getRatePpm(), 83_750);
        assertFalse(added.isRetired(), "whether it is retired is never taken from the form");

        final PickupLocation copy = bean.pickupForEdit(orgId, " " + firstId + " ");
        copy.setName("Welcome Desk");
        assertEquals(storedSettings(orgId).pickup(firstId).getName(), "Front Desk", "the form edits a copy");
        assertTrue(bean.savePickup(orgId, copy));
        final StoreSettings replaced = storedSettings(orgId);
        assertEquals(replaced.getPickupLocations().size(), 2);
        assertEquals(replaced.getPickupLocations().get(0).getId(), firstId, "an edit never moves a location");
        assertEquals(replaced.getPickupLocations().get(0).getName(), "Welcome Desk");

        assertTrue(bean.retirePickup(orgId, firstId));
        assertTrue(bean.retirePickup(orgId, firstId), "already retired");
        assertEquals(storedSettings(orgId).getPickupLocations().size(), 2, "retired, never removed");
        assertEquals(storedSettings(orgId).getOpenPickups().size(), 1);
        assertRefused(() -> bean.retirePickup(orgId, added.getId()), Text.get("feedback.storeSettings.lastPickup"));
        assertFalse(storedSettings(orgId).pickup(added.getId()).isRetired(),
                "an open store keeps its last open location");

        final PickupLocation retired = bean.pickupForEdit(orgId, firstId);
        assertTrue(retired.isRetired(), "a retired location stays editable");
        retired.setInstructions("Closed for the season");
        retired.setRetired(false);
        assertTrue(bean.savePickup(orgId, retired));
        assertTrue(storedSettings(orgId).pickup(firstId).isRetired(), "and an edit does not restore it");
        assertEquals(storedSettings(orgId).pickup(firstId).getInstructions(), "Closed for the season");

        assertTrue(bean.restorePickup(orgId, firstId));
        assertTrue(bean.restorePickup(orgId, firstId), "already offered");
        assertEquals(storedSettings(orgId).getOpenPickups().size(), 2);
        assertTrue(bean.retirePickup(orgId, added.getId()), "with another one open it may go");

        final String gone = Text.get("feedback.storeSettings.pickupGone");
        assertRefused(() -> bean.retirePickup(orgId, "NOSUCHPICK"), gone);
        assertRefused(() -> bean.restorePickup(orgId, null), gone);
        final PickupLocation unknown = location("Ghost", "0");
        unknown.setId("NOSUCHPICK");
        assertRefused(() -> bean.savePickup(orgId, unknown), gone);
        assertNull(bean.pickupForEdit(orgId, "NOSUCHPICK"));
        assertFalse(bean.savePickup(orgId, null));
        assertEquals(storedSettings(orgId).getPickupLocations().size(), 2);
    }

    @Test
    public void aPickupLocationNeedsANameAndTextThatFits() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final String tooLong = Text.get("feedback.storeSettings.pickupTextTooLong");
        final String rateInvalid = Text.get("feedback.storeSettings.rateInvalid");
        final String levelInvalid = Text.get("feedback.storeSettings.levelInvalid", StoreSettingsCommands.MAX_LEVELS);

        refusedPickup(bean, orgId, pickup -> pickup.setName(" "), Text.get("feedback.storeSettings.pickupNameNeeded"));
        refusedPickup(bean, orgId, pickup -> pickup.setName(null),
                Text.get("feedback.storeSettings.pickupNameNeeded"));
        refusedPickup(bean, orgId, pickup -> pickup.setName("n".repeat(StoreSettingsCommands.MAX_NAME + 1)), tooLong);
        refusedPickup(bean, orgId, pickup -> pickup.setAddress("a".repeat(StoreSettingsCommands.MAX_ADDRESS + 1)),
                tooLong);
        refusedPickup(bean, orgId,
                pickup -> pickup.setInstructions("i".repeat(StoreSettingsCommands.MAX_INSTRUCTIONS + 1)), tooLong);
        refusedPickup(bean, orgId,
                pickup -> pickup.setJurisdictionLabel("j".repeat(StoreSettingsCommands.MAX_JURISDICTION + 1)),
                tooLong);
        refusedPickup(bean, orgId, pickup -> pickup.setRatePpm(-1), rateInvalid);
        refusedPickup(bean, orgId, pickup -> pickup.setRatePpm(250_001), rateInvalid);
        refusedPickup(bean, orgId, pickup -> pickup.setLevels(levels(StoreSettingsCommands.MAX_LEVELS + 1)),
                levelInvalid);
        refusedPickup(bean, orgId, pickup -> pickup.setLevels(List.of(new TaxLevel(
                "l".repeat(StoreSettingsCommands.MAX_LEVEL_LABEL + 1), 50_000))), levelInvalid);
        refusedPickup(bean, orgId, pickup -> pickup.setLevels(List.of(new TaxLevel(null, 50_000))), levelInvalid);
        assertEquals(storedSettings(orgId).getPickupLocations().size(), 1, "no refused location was added");

        final PickupLocation highest = location("Highest rate", "25");
        assertTrue(bean.savePickup(orgId, highest), "exactly 25% is a rate");
        assertEquals(storedSettings(orgId).getPickupLocations().get(1).getRatePpm(), 250_000);
    }

    private static void refusedPickup(final StoreSettingsCommands bean, final String orgId,
            final Consumer<PickupLocation> typed, final String sentence) {
        final PickupLocation pickup = location("Side door", "5");
        typed.accept(pickup);
        final List<String> said = growls(() -> assertFalse(bean.savePickup(orgId, pickup)));
        assertSaid(said, sentence);
        assertSaid(said, Text.get("feedback.shared.notSaved"));
    }

    private static List<TaxLevel> levels(final int count) {
        final List<TaxLevel> all = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            all.add(new TaxLevel("Level " + i, 0));
        }
        return all;
    }

    // ------------------------------------------------------------------ tax rates as text

    @Test
    public void aRateIsTypedAsAPercentWithUpToFourDecimalsAndReadBackTheSame() {
        final StoreSettingsCommands bean = new StoreSettingsCommands(TestCallers::siteAdmin);
        final PickupLocation pickup = new PickupLocation();
        final Map<String, Integer> typed = Map.of("8.25", 82_500, "8.375", 83_750, "6.3125", 63_125,
                "8.2500", 82_500, "10", 100_000, "0", 0, "25", 250_000, "0.0001", 1);
        for (final Map.Entry<String, Integer> one : typed.entrySet()) {
            assertTrue(bean.setRatePercent(pickup, new BigDecimal(one.getKey())), one.getKey());
            assertEquals(pickup.getRatePpm(), one.getValue().intValue(), one.getKey());
        }
        pickup.setRatePpm(82_500);
        assertEquals(bean.ratePercent(pickup).toPlainString(), "8.25", "no trailing zeros");
        pickup.setRatePpm(83_750);
        assertEquals(bean.ratePercent(pickup).toPlainString(), "8.375");
        pickup.setRatePpm(63_125);
        assertEquals(bean.ratePercent(pickup).toPlainString(), "6.3125");
        pickup.setRatePpm(100_000);
        assertEquals(bean.ratePercent(pickup).toPlainString(), "10");
        assertEquals(bean.ratePercent(null), BigDecimal.ZERO);

        assertTrue(bean.setRatePercent(pickup, null), "blank is 0");
        assertEquals(pickup.getRatePpm(), 0);
    }

    @Test
    public void aRateNobodyCouldMeanIsRefusedInEveryLanguageAndNeverRounded() {
        final Shop shop = newShop();
        final StoreSettingsCommands bean = shop.settings();
        final PickupLocation pickup = new PickupLocation();
        pickup.setRatePpm(82_500);
        final String english = Text.get("feedback.storeSettings.rateInvalid");
        final String spanish = Text.forLocale(SPANISH, "feedback.storeSettings.rateInvalid");
        final String croatian = Text.forLocale(CROATIAN, "feedback.storeSettings.rateInvalid");
        assertTrue(spanish.startsWith("Ingresa") && croatian.startsWith("Unesite") && english.startsWith("Enter"));

        for (final String refused : List.of("8.37501", "-1", "-0.0001", "25.0001", "825")) {
            final BigDecimal percent = new BigDecimal(refused);
            assertEquals(growls(() -> assertFalse(bean.setRatePercent(pickup, percent))), List.of(english), refused);
            assertEquals(growlsIn(shop.orgId(), SPANISH, () -> assertFalse(bean.setRatePercent(pickup, percent))),
                    List.of(spanish), refused);
            assertEquals(growlsIn(shop.orgId(), CROATIAN, () -> assertFalse(bean.setRatePercent(pickup, percent))),
                    List.of(croatian), refused);
            assertEquals(pickup.getRatePpm(), 82_500, "the store never charges a rate nobody entered");
        }
        assertRefused(() -> bean.setRatePercent(null, new BigDecimal("8.25")), english);
    }

    @Test
    public void taxLevelsAreTypedOnePerLineAndReadBackTheSame() {
        final StoreSettingsCommands bean = new StoreSettingsCommands(TestCallers::siteAdmin);
        final PickupLocation pickup = new PickupLocation();
        assertEquals(bean.levelsText(pickup), "");
        assertEquals(bean.levelsText(null), "");

        assertTrue(bean.setLevelsText(pickup, "State 6.25\r\n\nCity: 2%\n Transit District = 0,125 \nSpecial 0.0625%"));
        assertEquals(pickup.getLevels(), List.of(new TaxLevel("State", 62_500), new TaxLevel("City", 20_000),
                new TaxLevel("Transit District", 1_250), new TaxLevel("Special", 625)));
        assertEquals(bean.levelsText(pickup), "State 6.25\nCity 2\nTransit District 0.125\nSpecial 0.0625",
                "no trailing zeros, one level per line");
        assertTrue(bean.setLevelsText(pickup, bean.levelsText(pickup)), "what is written is read the same");
        assertEquals(pickup.getLevels().size(), 4);

        final String invalid = Text.get("feedback.storeSettings.levelInvalid", StoreSettingsCommands.MAX_LEVELS);
        for (final String refused : List.of("just words", "6.25", "State 6.123456", "State 30", "State -2",
                "State 6.25\nnot a level")) {
            assertRefused(() -> bean.setLevelsText(pickup, refused), invalid);
            assertEquals(pickup.getLevels().size(), 4, "a refused text leaves the levels as they were: " + refused);
        }
        // The label is free text and the percent is the LAST thing on the line: a label may hold separators and
        // digits of its own, and a line with no separator before the number, or a malformed number, is no level.
        assertTrue(bean.setLevelsText(pickup, "Zone 2 = B: 1.5 %"));
        assertEquals(pickup.getLevels(), List.of(new TaxLevel("Zone 2 = B", 15_000)));
        final String hostile = "x".repeat(20_000) + " :=".repeat(20_000) + "!";
        for (final String refused : List.of("State6.25", "State 1,2.5", "State .5", "State 5.", ": 2", hostile)) {
            assertRefused(() -> bean.setLevelsText(pickup, refused), invalid);
        }
        assertFalse(bean.setLevelsText(null, "State 6.25"));
        assertTrue(bean.setLevelsText(pickup, " "), "blank clears the breakdown");
        assertTrue(pickup.getLevels().isEmpty());
        assertTrue(bean.setLevelsText(pickup, null));
    }

    @Test
    public void levelsMustAddUpToTheLocationsRateInEveryLanguage() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final PickupLocation pickup = location("Levels", "8");
        assertTrue(bean.setLevelsText(pickup, "State 6.25\nLocal 2"));

        final String key = "feedback.storeSettings.levelsSum";
        assertSaid(growls(() -> assertFalse(bean.savePickup(orgId, pickup))), Text.get(key, "8.25", "8"));
        assertSaid(growlsIn(orgId, SPANISH, () -> assertFalse(bean.savePickup(orgId, pickup))),
                Text.forLocale(SPANISH, key, "8.25", "8"));
        assertSaid(growlsIn(orgId, CROATIAN, () -> assertFalse(bean.savePickup(orgId, pickup))),
                Text.forLocale(CROATIAN, key, "8.25", "8"));
        assertTrue(Text.get(key, "8.25", "8").contains("8.25%") && Text.get(key, "8.25", "8").contains("8%"));
        assertEquals(storedSettings(orgId).getPickupLocations().size(), 1);

        assertTrue(bean.setRatePercent(pickup, new BigDecimal("8.25")));
        assertTrue(bean.savePickup(orgId, pickup), "levels that add up are saved with the rate");
        final PickupLocation saved = storedSettings(orgId).getPickupLocations().get(1);
        assertEquals(saved.getLevels(), List.of(new TaxLevel("State", 62_500), new TaxLevel("Local", 20_000)));
        assertEquals(saved.getRatePpm(), 82_500);

        final PickupLocation cleared = bean.pickupForEdit(orgId, saved.getId());
        assertTrue(bean.setLevelsText(cleared, ""));
        assertTrue(bean.setRatePercent(cleared, new BigDecimal("7")));
        assertTrue(bean.savePickup(orgId, cleared), "a rate with no breakdown needs no sum");
    }

    @Test
    public void aLocationDecidesPerCategoryOrLeavesTheCategorysOwnRule() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final PickupLocation pickup = bean.pickupForEdit(orgId, onlyPickupId(orgId));
        assertEquals(bean.taxableChoice(pickup, "CLOTHING"), StoreSettingsCommands.TAX_DEFAULT);
        assertTrue(bean.taxedByDefault("CLOTHING"));
        assertFalse(bean.taxedByDefault("NON_TAXABLE"));
        assertFalse(bean.taxedByDefault("NO_SUCH_CATEGORY"));
        assertFalse(bean.taxedByDefault(null));

        assertTrue(bean.setTaxable(pickup, "CLOTHING", StoreSettingsCommands.TAX_EXEMPT));
        assertEquals(bean.taxableChoice(pickup, "CLOTHING"), StoreSettingsCommands.TAX_EXEMPT);
        assertFalse(pickup.taxes(TaxCategory.CLOTHING));
        assertTrue(bean.setTaxable(pickup, "FOOD", StoreSettingsCommands.TAX_TAXED));
        assertEquals(bean.taxableChoice(pickup, "FOOD"), StoreSettingsCommands.TAX_TAXED);
        assertTrue(bean.setTaxable(pickup, "BOOK", StoreSettingsCommands.TAX_EXEMPT));
        assertTrue(bean.setTaxable(pickup, "BOOK", StoreSettingsCommands.TAX_DEFAULT));
        assertEquals(bean.taxableChoice(pickup, "BOOK"), StoreSettingsCommands.TAX_DEFAULT);
        assertTrue(bean.setTaxable(pickup, "GENERAL", "anything else"), "an unknown choice is the default");
        assertEquals(pickup.getTaxableOverrides(), Map.of(TaxCategory.CLOTHING, false, TaxCategory.FOOD, true));

        assertFalse(bean.setTaxable(pickup, "NO_SUCH_CATEGORY", StoreSettingsCommands.TAX_EXEMPT));
        assertFalse(bean.setTaxable(null, "CLOTHING", StoreSettingsCommands.TAX_EXEMPT));
        assertEquals(bean.taxableChoice(pickup, "NO_SUCH_CATEGORY"), StoreSettingsCommands.TAX_DEFAULT);
        assertEquals(bean.taxableChoice(null, "CLOTHING"), StoreSettingsCommands.TAX_DEFAULT);

        assertTrue(bean.savePickup(orgId, pickup));
        final PickupLocation saved = storedSettings(orgId).pickup(pickup.getId());
        assertEquals(saved.getTaxableOverrides(), Map.of(TaxCategory.CLOTHING, false, TaxCategory.FOOD, true));
        assertFalse(saved.taxes(TaxCategory.CLOTHING));
        assertTrue(saved.taxes(TaxCategory.GENERAL), "a category the location says nothing about keeps its rule");
    }

    /**
     * The pickup dialog reads and saves every tax category through one map built from TaxCategory, so a category
     * added there is never drawn without being saved.
     */
    @Test
    public void everyTaxCategoryIsReadAndSavedThroughOneMap() {
        final Shop shop = readyShop(false);
        final StoreSettingsCommands bean = shop.settings();
        final PickupLocation pickup = bean.pickupForEdit(shop.orgId(), onlyPickupId(shop.orgId()));
        final Map<String, String> choices = bean.taxableChoices(pickup);
        assertEquals(choices.keySet(), Arrays.stream(TaxCategory.values()).map(Enum::name)
                .collect(Collectors.toSet()), "one entry per category");
        assertTrue(choices.values().stream().allMatch(StoreSettingsCommands.TAX_DEFAULT::equals), choices.toString());

        choices.put("CLOTHING", StoreSettingsCommands.TAX_EXEMPT);
        choices.put("FOOD", StoreSettingsCommands.TAX_TAXED);
        choices.remove("BOOK");
        assertTrue(bean.setTaxableAll(pickup, choices));
        assertEquals(pickup.getTaxableOverrides(), Map.of(TaxCategory.CLOTHING, false, TaxCategory.FOOD, true));
        assertEquals(bean.taxableChoices(pickup).get("CLOTHING"), StoreSettingsCommands.TAX_EXEMPT);

        choices.put("CLOTHING", StoreSettingsCommands.TAX_DEFAULT);
        assertTrue(bean.setTaxableAll(pickup, choices));
        assertEquals(pickup.getTaxableOverrides(), Map.of(TaxCategory.FOOD, true), "back to the usual rule");
        assertFalse(bean.setTaxableAll(null, choices));
        assertFalse(bean.setTaxableAll(pickup, null));
        assertEquals(pickup.getTaxableOverrides(), Map.of(TaxCategory.FOOD, true), "a refused call changes nothing");
    }

    // ------------------------------------------------------------------ the audit trail

    @Test
    public void theTrailNamesOldAndNewForARateTheTaxSwitchAndTheOpenSwitch() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final String tail = "outcome=SUCCESS | target=store:settings | org=" + orgId;

        final String added = TestWaits.captureStdout(
                () -> assertTrue(bean.savePickup(orgId, location("Airport Gate", "8.25"))));
        assertAudited(added, "Pickup location 'Airport Gate' added at tax rate 8.25%", tail);

        final PickupLocation edited = bean.pickupForEdit(orgId, storedSettings(orgId).getPickupLocations().get(1)
                .getId());
        assertTrue(bean.setRatePercent(edited, new BigDecimal("8.375")));
        final String rate = TestWaits.captureStdout(() -> assertTrue(bean.savePickup(orgId, edited)));
        assertAudited(rate, "Pickup location 'Airport Gate' saved: tax rate 8.25% -> 8.375%", tail);
        edited.setInstructions("Gate B");
        final String noRate = TestWaits.captureStdout(() -> assertTrue(bean.savePickup(orgId, edited)));
        assertAudited(noRate, "Pickup location 'Airport Gate' saved |", tail);

        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.setCollectsTax(orgId, true))),
                "Sales tax collection turned ON (was OFF)", tail);
        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.setCollectsTax(orgId, false))),
                "Sales tax collection turned OFF (was ON)", tail);
        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.setEnabled(orgId, true))),
                "Store OPENED (was closed)", tail);
        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.setEnabled(orgId, false))),
                "Store CLOSED (was open)", tail);
        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.retirePickup(orgId, edited.getId()))),
                "Pickup location 'Airport Gate' retired", tail);
        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.restorePickup(orgId, edited.getId()))),
                "Pickup location 'Airport Gate' restored", tail);

        final String second = StoreStaffFixtures.processor(orgId, "Another Processor", true);
        final String first = storedSettings(orgId).getProcessorConfigId();
        final StoreSettings form = bean.forEdit(orgId);
        form.setTimeZone("America/Denver");
        form.setProcessorConfigId(second);
        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.save(form))),
                "Store settings saved: time zone null -> America/Denver; processor " + first + " -> " + second, tail);
        final StoreSettings renamed = bean.forEdit(orgId);
        renamed.setName("Only the name");
        assertAudited(TestWaits.captureStdout(() -> assertTrue(bean.save(renamed))), "Store settings saved |", tail);

        final String refusedOut = TestWaits.captureStdout(() -> assertFalse(bean.setEnabled("no-such-org", true)));
        // Stdout is the whole JVM's and the audit sink writes asynchronously, so a line this test (or another)
        // wrote a moment ago may land in the capture: only a line about the refused organization counts.
        assertFalse(refusedOut.lines().anyMatch(line -> line.contains("org=no-such-org")),
                "a refused change writes no line: " + refusedOut);
    }

    private static void assertAudited(final String out, final String message, final String tail) {
        assertTrue(out.lines().anyMatch(line -> line.contains("| STORE | " + message) && line.endsWith(tail)), out);
    }

    // ------------------------------------------------------------------ a save that fails

    @Test
    public void aSaveThatFailsSaysItsOwnSentenceAndNothingOfTheStores() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final String notSaved = Text.get("feedback.storeSettings.notSaved");

        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(StoreFailures.storeDown()).when(dao).saveStoreSettings(Mockito.any()),
                () -> bean.setCollectsTax(orgId, true)), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(new IllegalStateException(StoreFailures.STORE_WORDS)).when(dao)
                        .saveStoreSettings(Mockito.any()),
                () -> bean.setCollectsTax(orgId, true)), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doReturn(Boolean.FALSE).when(dao).saveStoreSettings(Mockito.any()),
                () -> bean.setCollectsTax(orgId, true)), notSaved);
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(new IllegalArgumentException(StoreFailures.STORE_WORDS)).when(dao)
                        .saveStoreSettings(Mockito.any()),
                () -> bean.setCollectsTax(orgId, true)), Text.get("feedback.storeSettings.tooLarge"));
        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doThrow(ConditionalCheckFailedException.builder().message(StoreFailures.STORE_WORDS)
                        .build()).when(dao).saveStoreSettings(Mockito.any()),
                () -> bean.setCollectsTax(orgId, true)), Text.get("feedback.shared.savedBySomeoneElse"));
        assertFalse(storedSettings(orgId).isCollectsTax());
    }

    @Test
    public void aWriteThatRacesAnotherInTheSameMomentIsRefusedAndLosesNothing() {
        final Shop shop = readyShop(false);
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();

        StoreFailures.assertSays(StoreFailures.growlsOfFailed(
                dao -> Mockito.doAnswer(StoreSettingsCommandsTest::afterACompetingRename).doCallRealMethod()
                        .when(dao).saveStoreSettings(Mockito.any()),
                () -> bean.setCollectsTax(orgId, true)), Text.get("feedback.shared.savedBySomeoneElse"));
        final StoreSettings after = storedSettings(orgId);
        assertEquals(after.getName(), "Renamed in the same moment", "the write that won stands");
        assertFalse(after.isCollectsTax(), "and the one that lost wrote nothing");
        assertTrue(bean.setCollectsTax(orgId, true), "tried again, it is one change on the new row");
        assertEquals(storedSettings(orgId).getName(), "Renamed in the same moment");
    }

    /**
     * Another admin's save landing between this write's read and its put; then the put itself, for real. The
     * competing save is the mock's SECOND call, which the lesson below hands to the real method.
     */
    private static Object afterACompetingRename(final InvocationOnMock call) throws Throwable {
        final StoreSettings losing = call.getArgument(0);
        final StoreSettings winning = storedSettings(losing.getOrgId());
        winning.setName("Renamed in the same moment");
        assertTrue(((DAO) call.getMock()).saveStoreSettings(winning));
        return call.callRealMethod();
    }

    // ------------------------------------------------------------------ menus and policies

    @Test
    public void theTimeZoneMenuIsSortedAndHoldsTheZonesAStoreCanBeIn() {
        final List<String> zones = new StoreSettingsCommands().timeZones();
        assertTrue(zones.containsAll(List.of("UTC", "America/Chicago", "America/New_York", "Pacific/Kiritimati",
                "Europe/Zagreb", "Asia/Manila", "Australia/Sydney", "Africa/Nairobi", "Atlantic/Azores")));
        assertEquals(zones, zones.stream().sorted().toList());
        assertTrue(zones.stream().noneMatch(zone -> zone.startsWith("Etc/") || zone.startsWith("SystemV/")));
        assertFalse(zones.contains("GMT"));
        assertFalse(zones.contains("EST"));
    }

    @Test
    public void theStartingPolicyTextsPassTheDocumentsValidatorInEveryLanguage() {
        final Shop shop = newShop();
        final StoreSettingsCommands bean = shop.settings();
        for (final String kind : bean.policyKinds()) {
            final String english = bean.defaultPolicyText(kind);
            final String spanish = TenancyFixtures.onSite(TenancyFixtures.siteOf(shop.orgId()), SPANISH,
                    () -> bean.defaultPolicyText(kind));
            final String croatian = TenancyFixtures.onSite(TenancyFixtures.siteOf(shop.orgId()), CROATIAN,
                    () -> bean.defaultPolicyText(kind));
            for (final String text : List.of(english, spanish, croatian)) {
                assertFalse(WaiverHtml.isBlank(text), kind);
                assertEquals(HtmlCheck.document(text), List.of(), kind + ": " + text);
                assertTrue(text.contains("["), "it leaves bracketed blanks for the admin to fill in");
            }
            assertNotEquals(spanish, english, kind);
            assertNotEquals(croatian, english, kind);
            assertNotEquals(croatian, spanish, kind);
        }
        assertEquals(bean.policyKinds(), List.of("STORE_TERMS", "STORE_REFUND"));
        assertNotEquals(bean.defaultPolicyText("STORE_TERMS"), bean.defaultPolicyText("STORE_REFUND"));
        assertEquals(bean.defaultPolicyText("PRIVACY"), "", "only the store's two kinds have a starting text");
        assertEquals(bean.defaultPolicyText("NO_SUCH_KIND"), "");
        assertEquals(bean.defaultPolicyText(null), "");
    }

    @Test
    public void aStartingTextIsPublishedAsItIsThroughTheDocumentsOwnDoor() {
        final Shop shop = newShop();
        final String orgId = shop.orgId();
        final StoreSettingsCommands bean = shop.settings();
        final WaiverCommands waivers = new WaiverCommands(() -> callerOf(shop.admin()));
        assertEquals(bean.policyTitle("STORE_TERMS"), "Terms of Sale");
        assertEquals(bean.policyTitle("STORE_REFUND"), "Refund Policy");
        assertEquals(bean.policyTitle("PRIVACY"), "", "another kind's title is not the store's to give");
        assertEquals(bean.policyTitle(null), "");
        assertNull(bean.policyDocument(orgId, "STORE_TERMS"), "none yet");
        assertNull(bean.policyDocument(orgId, "PRIVACY"));

        final String id = TenancyFixtures.onSite(TenancyFixtures.siteOf(orgId), SPANISH,
                () -> waivers.saveFromPage(orgId, "", "STORE_TERMS", "", bean.defaultPolicyText("STORE_TERMS"), null));
        assertNotNull(id, "the Spanish starting text is a document the library keeps");
        assertEquals(bean.policyDocument(orgId, "STORE_TERMS").getId(), id);
        assertEquals(bean.policyDocument(orgId, "STORE_TERMS").getCurrentNumber(), 1);
        assertNotNull(TenancyFixtures.onSite(TenancyFixtures.siteOf(orgId), CROATIAN,
                () -> waivers.saveFromPage(orgId, id, "STORE_TERMS", "", bean.defaultPolicyText("STORE_TERMS"), "hr")));
        assertEquals(bean.policyDocument(orgId, "STORE_TERMS").getCurrentNumber(), 2);
        assertNotNull(waivers.saveFromPage(orgId, "", "STORE_REFUND", "", bean.defaultPolicyText("STORE_REFUND"),
                null));
        assertNull(as(StoreStaffFixtures.member(shop.org(), "Pat")).policyDocument(orgId, "STORE_TERMS"),
                "a member who manages nothing reads no document");
    }
}
