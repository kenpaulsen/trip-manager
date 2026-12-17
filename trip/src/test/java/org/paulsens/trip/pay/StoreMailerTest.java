package org.paulsens.trip.pay;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.action.PaymentCommands;
import org.paulsens.trip.action.StoreFlow;
import org.paulsens.trip.action.StoreFlow.Sent;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Config;
import org.paulsens.trip.model.ContentTemplate;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.SettingDef;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.PendingOrder;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxMode;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * The store's mail (docs/store.md, "StoreMailer"): the buyer's confirmation, the staff notice and the notice of a
 * payment that failed, rendered through the REAL templates and bundles with only the send captured. Every token
 * is filled, every value that came from a person or a catalog is escaped, the buyer reads their own language, the
 * From is the selling organization's, and the internal copy is that organization's own and nobody else's.
 */
public class StoreMailerTest {
    private static final Pattern TOKEN = Pattern.compile("\\{\\{(\\w+)}}");

    @BeforeClass
    public void seed() {
        DAO.getInstance();
        FakeData.addFakeData();
    }

    // ------------------------------------------------------------------ tokens

    /** The contract between the mailer and the starter: every token the template names is one the mailer fills. */
    @Test
    public void theMailerFillsEveryTokenTheConfirmationTemplateNamesInEveryLanguage() {
        final Organization org = seller("Tokens", "en");
        final Person buyer = buyer("Maria", "Lopez", null);
        final StoreOrder order = order(org, buyer);
        final Map<String, Object> values = new StoreMailer(StoreFlow.capturingMail(), id -> buyer)
                .confirmationValues(order, payment(order), Locale.ENGLISH);
        assertEquals(values.keySet(), Set.of("buyerName", "orgName", "orderNumber", "itemsBlock",
                "subtotal", "taxLine", "totalPaid", "paymentMethod", "pickupBlock", "sellerBlock", "orderUrl",
                "policyUrl", "captureId", "paymentDate"));
        final List<String> versions = List.of(StarterTemplates.STORE_ORDER_CONFIRMATION_ID,
                StarterTemplates.STORE_ORDER_CONFIRMATION_ID + "@es", StarterTemplates.STORE_ORDER_CONFIRMATION_ID
                        + "@hr");
        for (final String id : versions) {
            final ContentTemplate template = StarterTemplates.all().stream()
                    .filter(candidate -> id.equals(candidate.getId())).findFirst().orElseThrow();
            final Matcher tokens = TOKEN.matcher(template.getName() + template.getBody());
            int found = 0;
            while (tokens.find()) {
                assertTrue(values.containsKey(tokens.group(1)), id + " names {{" + tokens.group(1) + "}}");
                found++;
            }
            assertTrue(found >= 14, id + " uses the tokens: " + found);
        }
        assertEquals(values.get("subtotal"), "$116.95");
        assertEquals(values.get("totalPaid"), "$126.60");
        assertEquals(values.get("paymentMethod"), "Stripe");
        assertEquals(values.get("captureId"), "pi_3StoreMail");
        assertEquals(values.get("paymentDate"), "December 9, 2026, 10:00 AM UTC");
        assertEquals(values.get("orderNumber"), "1209-7K3Q");
        final String base = "https://visitqueenofpeace.com";
        assertEquals(values.get("orderUrl"), base + "/store/order.jsf?org=" + order.getOrgId()
                + "&order=20261209183015-pay-1");
        assertEquals(values.get("policyUrl"), base + "/store/policy.jsf?org=" + order.getOrgId());
    }

    @Test
    public void theConfirmationIsRenderedWithEveryTokenFilledFromTheStoredOrder() {
        final Organization org = seller("Render", "en");
        final Person buyer = buyer("Maria", "Lopez", null);
        final StoreOrder order = order(org, buyer);
        final MailCommands mail = StoreFlow.capturingMail();
        final StoreMailer mailer = new StoreMailer(mail, id -> buyer);

        assertTrue(mailer.sendConfirmation(order, payment(order), AuditActor.system()));

        final Sent sent = onlySend(mail);
        assertEquals(sent.to(), buyer.getEmail());
        assertEquals(sent.subject(), "Order 1209-7K3Q confirmed - " + org.getName());
        final String body = sent.body();
        assertFalse(body.contains("{{"), body);
        assertTrue(body.contains("<p>Dear Maria Lopez,</p>"), body);
        assertTrue(body.contains("<ul><li>2 x Pilgrim Hoodie (M / Navy): $84.00 <i>Final sale</i><br/>Handed out at "
                + "the airport</li><li>1 x Olive Wood Rosary: $18.00</li></ul>"), body);
        assertTrue(body.contains("<p>Subtotal: $116.95</p>"), body);
        assertTrue(body.contains("<p>Sales tax (Texas, 8.375%): $9.65</p>"), body);
        assertTrue(body.contains("Total paid: <b>$126.60</b> (Stripe)"), body);
        assertTrue(body.contains("<p><b>Parish Hall</b><br/>100 Example Street<br/>Springfield, TX 75000"
                + "<br/>Sundays after the service.</p>"), body);
        assertTrue(body.contains("Sold by " + org.getName() + "<br/>1 Seller Road<br/>Sellerton<br/>"
                + "sales@seller.example</p>"), body);
        assertTrue(body.contains("UniteTrip provides the software and is not the seller."), body);
        assertTrue(body.contains("Reference pi_3StoreMail &middot; December 9, 2026"), body);

        // What an order does not have is simply left out, never printed as "null" or an empty tag.
        final StoreOrder bare = order(org, buyer);
        bare.setTaxMode(TaxMode.NONE);
        bare.setPickup(null);
        bare.setSellerAddress(null);
        bare.setSellerEmail(" ");
        bare.setTotalCents(0L);
        Mockito.clearInvocations(mail);
        assertTrue(mailer.sendConfirmation(bare, null));
        final String bareBody = onlySend(mail).body();
        assertFalse(bareBody.contains("null"), bareBody);
        assertFalse(bareBody.contains("Sales tax"), bareBody);
        assertTrue(bareBody.contains("<p>The store will tell you where and when to pick up your order.</p>"),
                bareBody);
        assertTrue(bareBody.contains("Sold by " + org.getName() + "</p>"), bareBody);
        assertTrue(bareBody.contains("Total paid: <b>$0.00</b> (no charge)"), bareBody);
        assertTrue(bareBody.contains("Reference  &middot; </p>"), bareBody);

        // A tax collected with nobody named to collect it for, and an offline payment.
        final StoreOrder nowhere = order(org, buyer);
        nowhere.getPickup().setJurisdictionLabel(" ");
        final Payment offline = payment(nowhere);
        offline.setProcessorType(ProcessorType.OFFLINE);
        Mockito.clearInvocations(mail);
        assertTrue(mailer.sendConfirmation(nowhere, offline));
        assertTrue(onlySend(mail).body().contains("<p>Sales tax (8.375%): $9.65</p>"), onlySend(mail).body());
        assertTrue(onlySend(mail).body().contains("(no charge)"), onlySend(mail).body());
    }

    // ------------------------------------------------------------------ escaping

    /**
     * Everything a person or a catalog wrote is escaped wherever it lands: a product titled like a script, a
     * buyer whose name holds an apostrophe and an ampersand, and every other text of the order.
     */
    @Test
    public void everyValueIsEscapedInTheConfirmationAndInTheStaffNotice() throws IOException {
        final Organization org = seller("Escape & <Co>", "en");
        final Person buyer = buyer("O'Brien & Sons", "<i>Ltd</i>", null);
        final StoreOrder order = order(org, buyer);
        order.setBuyerName("O'Brien & Sons");
        order.setBuyerEmail("o'brien&sons@example.com");
        order.setOrderNumber("12<09>");
        order.setSellerAddress("1 <b>Seller</b> Road\nSuite \"A\" & B");
        order.setSellerEmail("sales&<returns>@seller.example");
        final OrderLine line = order.getLines().get(0);
        line.setTitle("<script>alert(1)</script>");
        line.setOptions(Map.of("Size", "<M>", "Color", "Navy & Gold"));
        line.setPickupNote("Ask for <Tom> & \"Jerry\"");
        final PickupSnapshot pickup = order.getPickup();
        pickup.setName("<Hall>");
        pickup.setAddress("100 <Example> St\nA & B");
        pickup.setInstructions("Ring \"twice\" & <wait>");
        pickup.setJurisdictionLabel("Tom & <Jerry> County");
        storeSettings(org, settings -> settings.setNotifyEmails(List.of("staff@seller.example")));
        final MailCommands mail = StoreFlow.capturingMail();
        final StoreMailer mailer = new StoreMailer(mail, id -> buyer);

        assertTrue(mailer.sendConfirmation(order, payment(order)));
        mailer.notifyStaff(order);

        final List<Sent> sent = sends(mail);
        assertEquals(sent.size(), 2);
        for (final Sent one : sent) {
            final String body = one.body();
            assertFalse(body.contains("<script>"), body);
            assertFalse(body.contains("<M>"), body);
            assertFalse(body.contains("Navy & Gold"), body);
            assertFalse(body.contains("<Tom>"), body);
            assertFalse(body.contains("<Hall>"), body);
            assertFalse(body.contains("O'Brien & Sons"), body);
            assertFalse(body.contains("12<09>"), body);
            assertTrue(body.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), body);
            assertTrue(body.contains(MailTemplates.escape("O'Brien & Sons")), body);
            assertTrue(body.contains("12&lt;09&gt;"), body);
            assertTrue(body.contains("Navy &amp; Gold"), body);
            assertTrue(body.contains("Ask for &lt;Tom&gt; &amp; " + MailTemplates.escape("\"Jerry\"")), body);
            assertTrue(body.contains("&lt;Hall&gt;"), body);
        }
        final String confirmation = sent.get(0).body();
        assertFalse(confirmation.contains("<Example>"), confirmation);
        assertFalse(confirmation.contains("<wait>"), confirmation);
        assertFalse(confirmation.contains("<Jerry>"), confirmation);
        assertFalse(confirmation.contains("<b>Seller</b>"), confirmation);
        assertFalse(confirmation.contains("<returns>"), confirmation);
        assertFalse(confirmation.contains("<Co>"), confirmation);
        assertTrue(confirmation.contains("<br/>100 &lt;Example&gt; St<br/>A &amp; B"), confirmation);
        assertTrue(confirmation.contains("&lt;wait&gt;"), confirmation);
        assertTrue(confirmation.contains("Sales tax (Tom &amp; &lt;Jerry&gt; County, 8.375%): $9.65"), confirmation);
        assertTrue(confirmation.contains("<br/>1 &lt;b&gt;Seller&lt;/b&gt; Road<br/>Suite "
                + MailTemplates.escape("\"A\"") + " &amp; B"), confirmation);
        assertTrue(confirmation.contains("sales&amp;&lt;returns&gt;@seller.example"), confirmation);
        assertTrue(confirmation.contains("Escape &amp; &lt;Co&gt;"), confirmation);
        final String notice = sent.get(1).body();
        assertTrue(notice.contains(MailTemplates.escape("o'brien&sons@example.com")), notice);
        assertFalse(notice.contains("o'brien&sons@example.com"), notice);
    }

    // ------------------------------------------------------------------ the buyer's language

    @Test
    public void theBuyerReadsTheirOwnLanguageWhereTheSellersSiteOffersIt() {
        final Organization org = seller("Idiomas", "en,es,hr");
        final MailCommands mail = StoreFlow.capturingMail();

        final Person spanish = buyer("Ana", "Ruiz", "es");
        final StoreOrder order = order(org, spanish);
        assertTrue(new StoreMailer(mail, id -> spanish).sendConfirmation(order, payment(order)));
        Sent sent = onlySend(mail);
        assertEquals(sent.subject(), "Pedido 1209-7K3Q confirmado - " + org.getName());
        assertTrue(sent.body().contains("<p>Hola, Ana Ruiz:</p>"), sent.body());
        assertTrue(sent.body().contains("<p>Impuesto sobre las ventas (Texas, 8.375%): $9.65</p>"), sent.body());
        assertTrue(sent.body().contains("<i>Venta final</i>"), sent.body());
        assertTrue(sent.body().contains("9 de diciembre de 2026"), sent.body());
        assertFalse(sent.body().contains("{{"), sent.body());

        final Person croatian = buyer("Ivana", "Horvat", "hr");
        Mockito.clearInvocations(mail);
        assertTrue(new StoreMailer(mail, id -> croatian).sendConfirmation(order(org, croatian), payment(order)));
        sent = onlySend(mail);
        assertEquals(sent.subject(), "Narudžba 1209-7K3Q potvrđena - " + org.getName());
        assertTrue(sent.body().contains("<p>Porez na promet (Texas, 8.375%): $9.65</p>"), sent.body());
        assertTrue(sent.body().contains("<i>Konačna prodaja</i>"), sent.body());
        assertFalse(sent.body().contains("{{"), sent.body());

        // No choice of their own, or one this site does not offer: the language the site lists first.
        for (final String language : new String[] {null, "fr"}) {
            final Person other = buyer("Sam", "Reader", language);
            Mockito.clearInvocations(mail);
            assertTrue(new StoreMailer(mail, id -> other).sendConfirmation(order(org, other), payment(order)));
            assertEquals(onlySend(mail).subject(), "Order 1209-7K3Q confirmed - " + org.getName());
        }
        // A site that offers one language sends that one, whatever the buyer reads elsewhere.
        final Organization english = seller("English", "en");
        Mockito.clearInvocations(mail);
        assertTrue(new StoreMailer(mail, id -> spanish).sendConfirmation(order(english, spanish), payment(order)));
        assertEquals(onlySend(mail).subject(), "Order 1209-7K3Q confirmed - " + english.getName());

        // The failed-payment notice follows the same rule.
        Mockito.clearInvocations(mail);
        assertTrue(new StoreMailer(mail, id -> spanish).sendPaymentFailed(payment(order), "el banco devolvió el cargo",
                "Stripe", AuditActor.system()));
        sent = onlySend(mail);
        assertEquals(sent.subject(), "Pago no completado - pedido 1209-7K3Q de la tienda");
        assertTrue(sent.body().contains("el banco devolvió el cargo"), sent.body());
        assertFalse(sent.body().contains("{{"), sent.body());
    }

    // ------------------------------------------------------------------ From, Reply-To and the internal copy

    @Test
    public void theFromAndReplyToAreTheSellingOrganizationsAndTheCopyIsItsOwnAddressOnly() throws IOException {
        final Organization org = seller("Rung", "en");
        final Organization other = seller("Neighbor", "en");
        final Person buyer = buyer("Maria", "Lopez", null);
        final StoreOrder order = order(org, buyer);
        storeSettings(org, settings -> settings.setNotifyEmails(List.of("desk@seller.example",
                "manager@seller.example")));
        final MailCommands mail = StoreFlow.capturingMail();
        final StoreMailer mailer = new StoreMailer(mail, id -> buyer);
        try {
            TenancyFixtures.orgSetting(org.getId().getValue(), KnownSettings.PAYMENT_NOTIFY_EMAIL,
                    "office@seller.example");
            TenancyFixtures.orgSetting(other.getId().getValue(), KnownSettings.PAYMENT_NOTIFY_EMAIL,
                    "office@neighbor.example");
            siteNotify("site-office@example.org");

            assertTrue(mailer.sendConfirmation(order, payment(order)));
            mailer.notifyStaff(order);
            final List<Sent> sent = sends(mail);
            assertEquals(sent.size(), 2);
            final Sent confirmation = sent.get(0);
            assertEquals(confirmation.from(), "Rung <no-reply@example.com>");
            assertEquals(confirmation.replyTo(), "help@seller.example");
            assertEquals(confirmation.bcc(), "books@seller.example,office@seller.example",
                    "the config's own copy and THIS organization's payment notify address, nobody else's");
            // The store's own notify list is additive: its own mail, to the list, beside the payment copy.
            final Sent notice = sent.get(1);
            assertEquals(notice.to(), "desk@seller.example,manager@seller.example");
            assertEquals(notice.from(), "Rung <no-reply@example.com>");
            assertEquals(notice.replyTo(), "help@seller.example");
            assertEquals(notice.bcc(), null);
            assertEquals(notice.subject(), "New store order 1209-7K3Q - " + org.getName());
            assertTrue(notice.body().contains("<p>Pickup: Parish Hall</p>"), notice.body());
            assertTrue(notice.body().contains("/admin/orgStore.jsf?orgId=" + org.getId().getValue()
                    + "&amp;tab=orders\">Open the store orders</a>"), notice.body());

            // With no address of its own the organization gets NO payment copy: never the site's mailbox.
            TenancyFixtures.orgSetting(org.getId().getValue(), KnownSettings.PAYMENT_NOTIFY_EMAIL, null);
            Mockito.clearInvocations(mail);
            assertTrue(mailer.sendConfirmation(order, payment(order)));
            assertEquals(onlySend(mail).bcc(), "books@seller.example");
            assertEquals(PaymentCommands.orgNotifyEmail(org.getId().getValue()), "");
            assertEquals(PaymentCommands.orgNotifyEmail(other.getId().getValue()), "office@neighbor.example");
            Mockito.clearInvocations(mail);
            assertTrue(mailer.sendPaymentFailed(payment(order), "returned", "Stripe", AuditActor.system()));
            assertEquals(onlySend(mail).bcc(), "books@seller.example");
            assertEquals(onlySend(mail).from(), "Rung <no-reply@example.com>");
        } finally {
            siteNotify(null);
        }
    }

    @Test
    public void mailThatCannotBeSentAnswersFalseAndNeverThrows() throws IOException {
        final Organization org = seller("Unsendable", "en");
        final Person buyer = buyer("Maria", "Lopez", null);
        final StoreOrder order = order(org, buyer);
        final MailCommands mail = StoreFlow.capturingMail();

        // Nobody to send to: the account has no address and the order recorded none.
        final Person addressless = Person.builder().first("No").last("Address").build();
        final StoreOrder anonymous = order(org, addressless);
        anonymous.setBuyerEmail(null);
        assertFalse(new StoreMailer(mail, id -> addressless).sendConfirmation(anonymous, payment(order)));
        assertFalse(new StoreMailer(mail, id -> null).sendPaymentFailed(payment(order), "x", "Stripe",
                AuditActor.system()));
        assertFalse(new StoreMailer(mail, id -> addressless).sendPaymentFailed(payment(order), "x", "Stripe",
                AuditActor.system()));
        // The order's own address serves when the account's is gone (an order outlives an account's address).
        final StoreOrder remembered = order(org, addressless);
        remembered.setBuyerId(null);
        assertTrue(new StoreMailer(mail, id -> addressless).sendConfirmation(remembered, payment(order)));
        assertEquals(onlySend(mail).to(), "maria.lopez@example.com");
        Mockito.verify(mail, Mockito.times(1)).send(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any());

        // No From: an organization that may send from nothing, and no site address behind it.
        final Organization mute = TenancyFixtures.org("Mute");
        final StoreOrder unsendable = order(mute, buyer);
        storeSettings(mute, settings -> settings.setNotifyEmails(List.of("desk@mute.example")));
        Mockito.clearInvocations(mail);
        final StoreMailer mailer = new StoreMailer(mail, id -> buyer);
        assertFalse(mailer.sendConfirmation(unsendable, payment(unsendable)));
        mailer.notifyStaff(unsendable);
        assertFalse(mailer.sendPaymentFailed(payment(unsendable), "x", "Stripe", AuditActor.system()));
        assertTrue(sends(mail).isEmpty(), "no From, no mail, of any kind");

        // The staff notice: none without a list or settings, and a send that throws is swallowed.
        Mockito.clearInvocations(mail);
        final StoreMailer staff = new StoreMailer(mail, id -> buyer);
        staff.notifyStaff(order, AuditActor.system());
        assertTrue(sends(mail).isEmpty(), "the store has no settings row at all");
        storeSettings(org, settings -> settings.setNotifyEmails(List.of()));
        staff.notifyStaff(order, AuditActor.system());
        assertTrue(sends(mail).isEmpty(), "an empty notify list");
        storeSettings(org, settings -> settings.setNotifyEmails(List.of("desk@seller.example")));
        Mockito.doThrow(new IllegalStateException("SES is down")).when(mail).send(ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any());
        staff.notifyStaff(order, AuditActor.system());
        // The send happens in the background (MailCommands.sendLater), so its failure is logged there and never
        // reaches the order: true means the confirmation was composed and handed over, as it always meant that
        // SES was asked, never that it accepted.
        assertTrue(staff.sendConfirmation(order, payment(order)), "a failed send is logged, not an exception");
    }

    // ------------------------------------------------------------------ fixtures

    private static List<Sent> sends(final MailCommands mail) {
        return StoreFlow.sentThrough(mail);
    }

    private static Sent onlySend(final MailCommands mail) {
        final List<Sent> all = sends(mail);
        assertEquals(all.size(), 1, all.toString());
        return all.get(0);
    }

    /**
     * A selling organization with its own rung of the payment ladder (From, Reply-To, the config's bcc) and a site
     * that offers {@code languages}.
     */
    private static Organization seller(final String tag, final String languages) {
        final Organization org = TenancyFixtures.reread(TenancyFixtures.org(tag));
        org.getPaymentDefaults().setMailFrom("Rung <no-reply@example.com>");
        org.getPaymentDefaults().setReplyTo("help@seller.example");
        org.getPaymentDefaults().setBcc("books@seller.example");
        org.getSettingsOverrides().put(KnownSettings.SITE_LANGUAGES.getName(), languages);
        try {
            assertTrue(DAO.getInstance().saveOrganization(org));
        } catch (final IOException ex) {
            throw new IllegalStateException(ex);
        }
        return org;
    }

    private static void storeSettings(final Organization org, final Consumer<StoreSettings> change)
            throws IOException {
        final String orgId = org.getId().getValue();
        final StoreSettings settings = DAO.getInstance().getStoreSettings(orgId, Cached.NO)
                .orElseGet(() -> StoreSettings.blank(orgId));
        change.accept(settings);
        assertTrue(DAO.getInstance().saveStoreSettings(settings));
    }

    private static void siteNotify(final String email) {
        final SettingDef def = KnownSettings.PAYMENT_NOTIFY_EMAIL;
        assertTrue(new ConfigCommands().save(new Config(def.getName(), email, def.getType(), "test",
                LocalDateTime.now(), "tester"), "tester"));
    }

    private static Person buyer(final String first, final String last, final String language) {
        final Person person = Person.builder().first(first).last(last)
                .email((first + "." + last).toLowerCase(Locale.ROOT).replaceAll("[^a-z.]", "") + "@example.com")
                .build();
        person.setLanguage(language);
        return person;
    }

    /** An order as it is stored: two lines, tax at 8.375% for "Texas", a pickup location and the seller's lines. */
    private static StoreOrder order(final Organization org, final Person buyer) {
        final Map<String, String> options = new LinkedHashMap<>();
        options.put("Size", "M");
        options.put("Color", "Navy");
        return StoreOrder.builder()
                .orderId("20261209183015-pay-1").orderNumber("1209-7K3Q").paymentId("pay-1")
                .orgId(org.getId().getValue()).buyerId(buyer.getId())
                .buyerName(buyer.getFirst() + " " + buyer.getLast()).buyerEmail("maria.lopez@example.com")
                .sellerName(org.getName()).sellerAddress("1 Seller Road\nSellerton")
                .sellerEmail("sales@seller.example")
                .lines(List.of(
                        OrderLine.builder().productId("P1").variantId("V1").title("Pilgrim Hoodie").options(options)
                                .unitCents(4200L).quantity(2).taxableCents(8400L).finalSale(true)
                                .pickupNote("Handed out at the airport").build(),
                        OrderLine.builder().productId("P2").variantId("V2").title("Olive Wood Rosary")
                                .unitCents(1800L).quantity(1).taxableCents(1800L).build()))
                .pickup(PickupSnapshot.builder().locationId("PK1").name("Parish Hall")
                        .address("100 Example Street\nSpringfield, TX 75000")
                        .instructions("Sundays after the service.").jurisdictionLabel("Texas").ratePpm(83_750)
                        .build())
                .subtotalCents(11695L).taxCents(965L).totalCents(12660L).taxMode(TaxMode.MANUAL)
                .createdAt(LocalDateTime.of(2026, 12, 9, 18, 30, 15)).build();
    }

    private static Payment payment(final StoreOrder order) {
        final Payment payment = Payment.builder().paymentId(order.getPaymentId()).orgId(order.getOrgId())
                .payerId(order.getBuyerId()).processorType(ProcessorType.STRIPE).totalChargedCents(12660L)
                .captureId("pi_3StoreMail").orderRef("pi_3StoreMail")
                .capturedAt(LocalDateTime.of(2026, 12, 9, 10, 0)).build();
        payment.setOrder(PendingOrder.builder().orderId(order.getOrderId()).orderNumber(order.getOrderNumber())
                .build());
        return payment;
    }
}
