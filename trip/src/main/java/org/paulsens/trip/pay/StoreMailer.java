package org.paulsens.trip.pay;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.Caller;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.action.OrgCommands;
import org.paulsens.trip.action.PaymentCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.mail.EditableMail;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.StoreOrder;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.site.SiteUrls;
import org.paulsens.trip.store.StorePaths;
import org.paulsens.trip.store.TaxRates;
import org.paulsens.trip.util.PersonNames;

/**
 * The store's mail (docs/store.md): the buyer's order confirmation (the {@code store-order-confirmation} MAIL
 * starter, the organization's own copy when it has one), the staff notice of a new order, and the notice that an
 * accepted payment for an order later failed. {@link PaymentMailer}'s contract throughout: mail never decides an
 * order's fate, so a send that cannot happen logs and answers false, and the caller audits it and moves on (the
 * order and its ledger rows are already written). Each mail is composed on the caller's thread and SENT in the
 * background, as the given actor ({@code MailCommands.sendLater}): the payer's return page and the processor's
 * webhook wait on no SES round trip, and "false" still means only "nothing to send", never "SES refused it".
 *
 * <p>Everything about the order comes from the STORED order: the lines, prices, tax and pickup location are the
 * snapshots the buyer paid for, never the catalog as it stands now. The seller is the organization, and every
 * mail says so; the From and Reply-To are the organization's rung of the payment ladder
 * ({@code OrgCommands.orgPaymentConfig}: a store order has no trip to carry an override), sent only from an
 * address that organization may send from ({@code sendableOrgPaymentFrom}).
 */
@Slf4j
public class StoreMailer {

    private final MailCommands mail;
    private final Function<Person.Id, Person> people;
    private final OrgCommands orgs;

    public StoreMailer(final MailCommands mail, final Function<Person.Id, Person> people) {
        this.mail = mail;
        this.people = people;
        this.orgs = new OrgCommands(Caller::current, () -> mail);
    }

    // ------------------------------------------------------------------ the buyer's confirmation

    /** {@link #sendConfirmation(StoreOrder, Payment, AuditActor)} as the request's actor. */
    public boolean sendConfirmation(final StoreOrder order, final Payment payment) {
        return sendConfirmation(order, payment, AuditActor.current());
    }

    /**
     * Sends the buyer their order confirmation, in the buyer's language. False when it cannot be sent (no address,
     * no From): logged, never thrown. The internal copy follows the payments rule, not a store rule: the config's
     * own bcc plus the payment notify address of THIS organization and no other
     * ({@code PaymentCommands.orgNotifyEmail}); the store's notify list gets its own mail ({@link #notifyStaff}).
     *
     * @param actor who finished the payment (the payer, the processor's webhook, an administrator)
     */
    public boolean sendConfirmation(final StoreOrder order, final Payment payment, final AuditActor actor) {
        final Person buyer = order.getBuyerId() == null ? null : people.apply(order.getBuyerId());
        final String to = emailOf(buyer, order);
        if (to == null) {
            log.warn("Store order {}: the buyer has no address; confirmation not sent", order.getOrderId());
            return false;
        }
        final TripPaymentConfig config = orgs.orgPaymentConfig(order.getOrgId());
        final String from = orgs.sendableOrgPaymentFrom(order.getOrgId(), config);
        if (from == null) {
            log.warn("Store order {}: confirmation unconfigured (no From)", order.getOrderId());
            return false;
        }
        final Locale locale = ReaderLanguage.ofCustomer(buyer, orgOf(order.getOrgId()));
        return mail.sendManagedTemplateForOrgLater(StarterTemplates.STORE_ORDER_CONFIRMATION_ID, order.getOrgId(),
                locale, confirmationValues(order, payment, locale), to, from, config.getReplyTo(),
                PaymentMailer.joinAddresses(config.getBcc(), PaymentCommands.orgNotifyEmail(order.getOrgId())),
                actor);
    }

    /**
     * The confirmation's token values (the list in {@code StarterTemplates.storeOrderConfirmation}). Scalars are
     * escaped by the mail layer; the four HTML blocks are built here with every value escaped.
     */
    Map<String, Object> confirmationValues(final StoreOrder order, final Payment payment, final Locale locale) {
        final Map<String, Object> values = new HashMap<>();
        values.put("buyerName", nullToBlank(order.getBuyerName()));
        values.put("orgName", nullToBlank(order.getSellerName()));
        values.put("orderNumber", nullToBlank(order.getOrderNumber()));
        values.put("itemsBlock", itemsBlock(order.getLines(), locale));
        values.put("subtotal", MoneyMath.formatCents(order.getSubtotalCents()));
        values.put("taxLine", taxLine(order, locale));
        values.put("totalPaid", MoneyMath.formatCents(order.getTotalCents()));
        values.put("paymentMethod", methodOf(order, payment, locale));
        values.put("pickupBlock", pickupBlock(order.getPickup(), locale));
        values.put("sellerBlock", sellerBlock(order));
        final String base = SiteUrls.baseUrlForOrgId(order.getOrgId(), KnownSettings.REG_MAIL_BASE_URL,
                new ConfigCommands());
        values.put("orderUrl", base + StorePaths.order(order.getOrgId(), order.getOrderId()));
        values.put("policyUrl", base + StorePaths.policy(order.getOrgId()));
        values.put("captureId", payment == null || payment.getCaptureId() == null ? "" : payment.getCaptureId());
        values.put("paymentDate", payment == null ? "" : PaymentMailer.paymentDate(payment, locale));
        return values;
    }

    /** One list item per order line: quantity, title, options, line total, and what the buyer was told of it. */
    private static MailTemplates.Raw itemsBlock(final List<OrderLine> lines, final Locale locale) {
        final String items = lines.stream().map(line -> "<li>" + itemHtml(line, locale) + "</li>")
                .collect(Collectors.joining());
        return new MailTemplates.Raw(items.isEmpty() ? "" : "<ul>" + items + "</ul>");
    }

    private static String itemHtml(final OrderLine line, final Locale locale) {
        final String options = line.getOptionLabel();
        final String money = MoneyMath.formatCents(line.getLineCents());
        final String item = options.isBlank()
                ? MailTemplates.html(locale, "mail.store.item", line.getQuantity(), line.getTitle(), money).html()
                : MailTemplates.html(locale, "mail.store.itemWithOptions", line.getQuantity(), line.getTitle(),
                        options, money).html();
        final String finalSale = line.isFinalSale()
                ? " <i>" + MailTemplates.escape(Text.forLocale(locale, "common.finalSale")) + "</i>" : "";
        final String note = line.getPickupNote() == null || line.getPickupNote().isBlank() ? ""
                : "<br/>" + MailTemplates.escape(line.getPickupNote());
        return item + finalSale + note;
    }

    /** The tax paragraph, naming who it was collected for; nothing for an order of a store that collects none. */
    private static MailTemplates.Raw taxLine(final StoreOrder order, final Locale locale) {
        if (order.getTaxMode() == null || order.getTaxMode() == TaxMode.NONE) {
            return new MailTemplates.Raw("");
        }
        final PickupSnapshot pickup = order.getPickup();
        final String place = pickup == null ? null : pickup.getJurisdictionLabel();
        final String tax = MoneyMath.formatCents(order.getTaxCents());
        // The number alone, in the one spelling of a rate ("8.375"); the sign and the words are the bundle's.
        final String rate = TaxRates.percentText(pickup == null ? 0 : pickup.getRatePpm());
        final MailTemplates.Raw sentence = place == null || place.isBlank()
                ? MailTemplates.html(locale, "mail.store.taxLineNoPlace", rate, tax)
                : MailTemplates.html(locale, "mail.store.taxLine", place, rate, tax);
        return new MailTemplates.Raw("<p>" + sentence.html() + "</p>");
    }

    /** Where to pick the order up, as the order snapshot holds it. */
    private static MailTemplates.Raw pickupBlock(final PickupSnapshot pickup, final Locale locale) {
        if (pickup == null) {
            return new MailTemplates.Raw("<p>" + MailTemplates.escape(Text.forLocale(locale, "mail.store.pickupLater"))
                    + "</p>");
        }
        final StringBuilder html = new StringBuilder("<p><b>").append(MailTemplates.escape(pickup.getName()))
                .append("</b>");
        appendLine(html, pickup.getAddress());
        appendLine(html, pickup.getInstructions());
        return new MailTemplates.Raw(html.append("</p>").toString());
    }

    /**
     * The seller's postal address and contact email as the ORDER snapshotted them, each on a line of its own
     * after the template's "Sold by" sentence; nothing for an order that holds neither. The name is the
     * template's own {@code orgName}.
     */
    private static MailTemplates.Raw sellerBlock(final StoreOrder order) {
        final StringBuilder html = new StringBuilder();
        appendLine(html, order.getSellerAddress());
        appendLine(html, order.getSellerEmail());
        return new MailTemplates.Raw(html.toString());
    }

    private static void appendLine(final StringBuilder html, final String text) {
        if (text != null && !text.isBlank()) {
            html.append("<br/>").append(MailTemplates.escape(text.trim()).replace("\n", "<br/>"));
        }
    }

    /** How the order was paid, for the buyer: the processor's name, or "no charge" for an order that cost nothing. */
    private static String methodOf(final StoreOrder order, final Payment payment, final Locale locale) {
        if (order.getTotalCents() == 0L || payment == null || payment.getProcessorType() == null
                || payment.getProcessorType() == ProcessorType.OFFLINE) {
            return Text.forLocale(locale, "mail.payment.noCharge");
        }
        return payment.getProcessorType().getLabel();
    }

    // ------------------------------------------------------------------ the staff notice

    /** {@link #notifyStaff(StoreOrder, AuditActor)} as the request's actor. */
    public void notifyStaff(final StoreOrder order) {
        notifyStaff(order, AuditActor.current());
    }

    /**
     * Tells the store's own notify list ({@code StoreSettings.notifyEmails}) that an order was paid: who bought,
     * what, where it is picked up, and a link to the order in the staff area. Never fails the order: every
     * failure is logged and swallowed. A store with no notify list sends nothing.
     */
    public void notifyStaff(final StoreOrder order, final AuditActor actor) {
        try {
            final StoreSettings settings = DAO.getInstance().getStoreSettings(order.getOrgId(), Cached.YES)
                    .orElse(null);
            final String to = settings == null ? "" : String.join(",", settings.getNotifyEmails());
            if (to.isBlank()) {
                return;
            }
            final TripPaymentConfig config = orgs.orgPaymentConfig(order.getOrgId());
            final String from = orgs.sendableOrgPaymentFrom(order.getOrgId(), config);
            if (from == null) {
                log.warn("Store order {}: staff notice unconfigured (no From)", order.getOrderId());
                return;
            }
            final Locale locale = ReaderLanguage.ofStaffAddress(to, orgOf(order.getOrgId()));
            final EditableMail.Words words = EditableMail.of(NoticeStarters.STORE_ORDER_NOTICE_ID, order.getOrgId(),
                    locale, staffValues(order, locale), () -> new EditableMail.Words(
                            Text.forLocale(locale, "mail.store.staffSubject", order.getOrderNumber(),
                                    nullToBlank(order.getSellerName())), staffBody(order, locale)));
            mail.sendLater(from, to, null, config.getReplyTo(), words.subject(), words.body(), actor);
        } catch (final RuntimeException ex) {
            log.error("Store order {}: the staff notice was not sent", order.getOrderId(), ex);
        }
    }

    /**
     * The staff notice: bundle sentences, each with every argument escaped by {@link MailTemplates#html} before
     * it is formatted in, so the only markup is the bundles' own and the paragraph tags here.
     */
    private static String staffBody(final StoreOrder order, final Locale locale) {
        final String base = SiteUrls.baseUrlForOrgId(order.getOrgId(), KnownSettings.REG_MAIL_BASE_URL,
                new ConfigCommands());
        final PickupSnapshot pickup = order.getPickup();
        final String intro = paragraph(MailTemplates.html(locale, "mail.store.staffIntro",
                nullToBlank(order.getBuyerName()), nullToBlank(order.getBuyerEmail()),
                nullToBlank(order.getOrderNumber()), MoneyMath.formatCents(order.getTotalCents())));
        final String where = (pickup == null || pickup.getName() == null) ? ""
                : paragraph(MailTemplates.html(locale, "mail.store.staffPickup", pickup.getName()));
        final String link = paragraph(MailTemplates.html(locale, "mail.store.staffLink",
                base + StorePaths.admin(order.getOrgId(), "orders")));
        return intro + itemsBlock(order.getLines(), locale).html() + where + link;
    }

    /** The staff notice's fields ({@link NoticeStarters#STORE_ORDER_NOTICE_ID}): the parts of its built-in words. */
    private static Map<String, Object> staffValues(final StoreOrder order, final Locale locale) {
        final PickupSnapshot pickup = order.getPickup();
        final Map<String, Object> values = new HashMap<>();
        values.put("orderNumber", nullToBlank(order.getOrderNumber()));
        values.put("sellerName", nullToBlank(order.getSellerName()));
        values.put("buyerName", nullToBlank(order.getBuyerName()));
        values.put("buyerEmail", nullToBlank(order.getBuyerEmail()));
        values.put("totalPaid", MoneyMath.formatCents(order.getTotalCents()));
        values.put("itemsBlock", itemsBlock(order.getLines(), locale));
        values.put("pickupNote", new MailTemplates.Raw((pickup == null || pickup.getName() == null) ? ""
                : paragraph(MailTemplates.html(locale, "mail.store.staffPickup", pickup.getName()))));
        values.put("ordersUrl", SiteUrls.baseUrlForOrgId(order.getOrgId(), KnownSettings.REG_MAIL_BASE_URL,
                new ConfigCommands()) + StorePaths.admin(order.getOrgId(), "orders"));
        return values;
    }

    private static String paragraph(final MailTemplates.Raw sentence) {
        return "<p>" + sentence.html() + "</p>";
    }

    // ------------------------------------------------------------------ a payment that failed after "processing"

    /**
     * The "your bank payment did not go through" notice for an ORDER's payment that failed after the buyer saw
     * "processing" (a returned debit): the fixed {@code payment-failed} MAIL starter the trip payments use, whose
     * {@code tripTitle} token names the order instead of a trip. No order was ever written (pay-first), so the
     * values come from the payment's pending order. Same contract as the confirmation: false when unsendable.
     */
    public boolean sendPaymentFailed(final Payment payment, final String reason, final String processorName,
            final AuditActor actor) {
        final Person buyer = payment.getPayerId() == null ? null : people.apply(payment.getPayerId());
        if (buyer == null || buyer.getEmail() == null || buyer.getEmail().isBlank()) {
            log.warn("Payment {}: the buyer has no address; failure notice not sent", payment.getPaymentId());
            return false;
        }
        final TripPaymentConfig config = orgs.orgPaymentConfig(payment.getOrgId());
        final String from = orgs.sendableOrgPaymentFrom(payment.getOrgId(), config);
        if (from == null) {
            log.warn("Payment {}: failure notice unconfigured (no From)", payment.getPaymentId());
            return false;
        }
        final Organization org = orgOf(payment.getOrgId());
        final Locale locale = ReaderLanguage.ofCustomer(buyer, org);
        final Map<String, Object> values = new HashMap<>();
        values.put("payerName", PersonNames.display(buyer));
        values.put("tripTitle", Text.forLocale(locale, "mail.store.failedOrderTitle",
                payment.getOrder() == null ? "" : nullToBlank(payment.getOrder().getOrderNumber())));
        values.put("totalPaid", MoneyMath.formatCents(payment.getTotalChargedCents()));
        values.put("failureReason", nullToBlank(reason));
        values.put("orgName", org == null ? "" : nullToBlank(org.getName()));
        values.put("processorName", nullToBlank(processorName));
        values.put("captureId", nullToBlank(payment.getOrderRef()));
        return mail.sendManagedTemplateForOrgLater(StarterTemplates.PAYMENT_FAILED_ID, payment.getOrgId(), locale,
                values, buyer.getEmail(), from, config.getReplyTo(), PaymentMailer.joinAddresses(config.getBcc(),
                        PaymentCommands.orgNotifyEmail(payment.getOrgId())), actor);
    }

    // ------------------------------------------------------------------ helpers

    /** The buyer's address now, else the one the order recorded (an order outlives an account's address). */
    private static String emailOf(final Person buyer, final StoreOrder order) {
        if (buyer != null && buyer.getEmail() != null && !buyer.getEmail().isBlank()) {
            return buyer.getEmail();
        }
        return order.getBuyerEmail() == null || order.getBuyerEmail().isBlank() ? null : order.getBuyerEmail();
    }

    private static Organization orgOf(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getOrganization(Organization.Id.from(orgId), Cached.YES).orElse(null);
    }

    private static String nullToBlank(final String text) {
        return text == null ? "" : text;
    }
}
