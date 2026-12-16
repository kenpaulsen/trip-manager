package org.paulsens.trip.mail;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.paulsens.trip.chat.MailTemplates;
import org.paulsens.trip.content.StarterTemplates;
import org.paulsens.trip.i18n.Text;

/**
 * The fields ({@code {{name}}}) each editable email may hold, declared once per email: what an author calls each
 * one, which group the template editor's "Insert field" menu files it under, a sample value for the preview, and
 * whether the email may be saved without it ({@code docs/content-templates.md}, "The side-by-side editor").
 *
 * <p>The names are the ones the senders fill ({@code PaymentMailer}, {@code RegistrationCommands},
 * {@code OrgCommands}, {@code StoreMailer}, {@code SupportChatCommands}) and the starters use
 * ({@link StarterTemplates}); an email not declared here gets no menu and no required check, exactly as before.
 * Keyed by the email's own id: an organization's copy and a language version are looked up by the id they copy
 * ({@code TemplateCommands.mailFieldsId}).
 *
 * <p>A required field is one whose absence breaks the email's purpose, not its looks: the bank email's
 * "Confirm my bank account" link, the invitation's sign-up link, the support request's own words. A missing
 * required field is refused at save with what to do next; nothing else about the wording is checked.
 */
public final class MailFields {

    /** Where the "Insert field" menu files a field. */
    public enum Group {
        PERSON("mail.fields.group.person"),
        TRIP("mail.fields.group.trip"),
        MONEY("mail.fields.group.money"),
        LINKS("mail.fields.group.links");

        private final String labelKey;

        Group(final String labelKey) {
            this.labelKey = labelKey;
        }

        /** The group's heading in the language of the request in progress. */
        public String getLabel() {
            return Text.get(labelKey);
        }
    }

    /**
     * One field an email may hold. A class, not a record: the page's EL reads a record's components only, so the
     * computed {@link #getMarkup} and {@link #getLabel} would not resolve on a record.
     */
    public static final class Field {
        private final String name;
        private final Group group;
        private final String sample;
        private final boolean html;
        private final boolean required;
        private final boolean optional;

        private Field(final String name, final Group group, final String sample, final int flags) {
            this.name = name;
            this.group = group;
            this.sample = sample;
            this.html = (flags & HTML) != 0;
            this.required = (flags & REQUIRED) != 0;
            this.optional = (flags & OPTIONAL) != 0;
        }

        public String getName() {
            return name;
        }

        public Group getGroup() {
            return group;
        }

        /** The field as it is typed: {@code {{name}}}. */
        public String getMarkup() {
            return "{{" + name + "}}";
        }

        /** What an author calls it ("First name"), in the language of the request in progress. */
        public String getLabel() {
            return Text.get(NAME_KEY + name);
        }

        /** The menu's help line: what it fills in, and how it is typed. */
        public String getHelp() {
            return Text.get("mail.fields.help", getLabel(), getMarkup());
        }

        public boolean isRequired() {
            return required;
        }

        /** Whether the sender leaves it blank for some readers (no fee, no donation): {@link Sample#SPARSE}'s. */
        public boolean isOptional() {
            return optional;
        }

        /** Whether the value is markup the sender builds (a list of travelers), written in verbatim. */
        public boolean isHtml() {
            return html;
        }

        /**
         * The preview's example value. Sentences, titles and dates live in the mail bundle
         * ({@code mail.fields.sample.*}) and read in the language of the version being previewed; names, amounts,
         * codes and addresses are data and stay as they are.
         */
        public String getSample() {
            return sample.startsWith(SAMPLE_KEY) ? Text.get(sample) : sample;
        }
    }

    /** One heading of the "Insert field" menu and its fields, in the declared order. */
    public static final class FieldGroup {
        private final Group group;
        private final List<Field> fields;

        private FieldGroup(final Group group, final List<Field> fields) {
            this.group = group;
            this.fields = fields;
        }

        public String getLabel() {
            return group.getLabel();
        }

        public List<Field> getFields() {
            return fields;
        }
    }

    /**
     * Who the preview shows the email to ("Show it as"): one reader with every field filled, and one for whom the
     * sender leaves each optional field blank, so an author sees what their words read like without it.
     */
    public enum Sample {
        FULL("Ann", "Ann Lee"),
        SPARSE("Ben", "Ben Ortiz");

        private final String firstName;
        private final String fullName;

        Sample(final String firstName, final String fullName) {
            this.firstName = firstName;
            this.fullName = fullName;
        }

        /** The choice as the preview's menu shows it, in the language of the request in progress. */
        public String getLabel() {
            return Text.get(PERSON_KEY + name().toLowerCase(Locale.ROOT), fullName);
        }

        /** The sample a posted name stands for; the full one for anything else, null included. */
        public static Sample of(final String name) {
            return SPARSE.name().equals(name) ? SPARSE : FULL;
        }
    }

    private static final int HTML = 1;
    private static final int REQUIRED = 2;
    private static final int OPTIONAL = 4;
    private static final Set<String> FULL_NAMES = Set.of("payerName", "buyerName");
    private static final String FIRST = "firstName";
    // Key families, read by a computed key: BundlePolicyTest checks only a literal key handed to Text.
    private static final String SAMPLE_KEY = "mail.fields.sample.";
    private static final String NAME_KEY = "mail.fields.name.";
    private static final String PERSON_KEY = SAMPLE_KEY + "person.";
    private static final String SITE = "https://example.org";

    // Shared definitions: a field means the same thing in every email that holds it.
    // A name's sample is the chosen reader's (Sample), so the declared value is only the full sample's.
    private static final Field PAYER = text("payerName", Group.PERSON, "Ann Lee");
    private static final Field FIRST_NAME = text(FIRST, Group.PERSON, "Ann");
    private static final Field BUYER = text("buyerName", Group.PERSON, "Ann Lee");
    private static final Field TRIP_TITLE = text("tripTitle", Group.TRIP, SAMPLE_KEY + "tripTitle");
    private static final Field TRIP_DATES = text("tripDates", Group.TRIP, SAMPLE_KEY + "tripDates");
    private static final Field ORG_NAME = text("orgName", Group.TRIP, SAMPLE_KEY + "orgName");
    private static final Field TOTAL = text("totalPaid", Group.MONEY, "$1,250.00");
    private static final Field PROCESSOR = text("processorName", Group.MONEY, "Stripe");
    private static final Field CAPTURE = text("captureId", Group.MONEY, "ch_3PQ7x2");
    private static final Field PAID_ON = text("paymentDate", Group.MONEY, SAMPLE_KEY + "paymentDate");
    private static final Field METHOD = text("paymentMethod", Group.MONEY, SAMPLE_KEY + "paymentMethod");
    private static final Field FEE_NOTE = note("feeNote", Group.MONEY, 0);

    private static final Map<String, List<Field>> BY_EMAIL = byEmail();

    private MailFields() {
    }

    private static Map<String, List<Field>> byEmail() {
        final Map<String, List<Field>> all = new LinkedHashMap<>();
        all.put(StarterTemplates.REGISTRATION_RECEIVED_ID, List.of(TRIP_TITLE,
                html("travelersBlock", Group.PERSON, "<ul><li>Ann Lee</li><li>Ben Lee</li></ul>"),
                link("tripUrl", "/trip/tripDetails.jsf", false)));
        all.put(StarterTemplates.REGISTRATION_APPROVED_ID, List.of(FIRST_NAME, TRIP_TITLE,
                note("ticketBlock", Group.TRIP, HTML),
                link("itineraryUrl", "/trip/itinerary.jsf", false),
                link("profileUrl", "/account/person.jsf", false)));
        all.put(StarterTemplates.PAYMENT_CONFIRMATION_ID, List.of(PAYER, TOTAL, TRIP_TITLE, ORG_NAME,
                html("amountsBlock", Group.MONEY, SAMPLE_KEY + "amountsBlock"), FEE_NOTE,
                note("donationNote", Group.MONEY, 0), PROCESSOR, CAPTURE, PAID_ON));
        all.put(StarterTemplates.CHECKOUT_CONFIRMATION_ID, List.of(PAYER, TRIP_TITLE, TRIP_DATES,
                html("registrantsBlock", Group.PERSON, "<ul><li>Ann Lee</li><li>Ben Lee</li></ul>"),
                note("statusNote", Group.PERSON, 0), TOTAL, METHOD, FEE_NOTE, ORG_NAME,
                CAPTURE, PAID_ON));
        all.put(StarterTemplates.PAYMENT_FAILED_ID, List.of(PAYER, TOTAL, TRIP_TITLE,
                note("failureReason", Group.MONEY, 0), ORG_NAME, PROCESSOR, CAPTURE));
        all.put(StarterTemplates.BANK_VERIFY_ID, List.of(PAYER, TOTAL, TRIP_TITLE, PROCESSOR,
                link("verifyUrl", "/pay/verify.jsf", true),
                note("verifyByNote", Group.MONEY, 0)));
        all.put(StarterTemplates.STORE_ORDER_CONFIRMATION_ID, List.of(BUYER, ORG_NAME,
                text("orderNumber", Group.MONEY, "1042"),
                html("itemsBlock", Group.MONEY, SAMPLE_KEY + "itemsBlock"),
                text("subtotal", Group.MONEY, "$30.00"), note("taxLine", Group.MONEY, 0),
                TOTAL, METHOD, note("pickupBlock", Group.TRIP, HTML),
                link("orderUrl", "/store/order.jsf", false), link("policyUrl", "/p/store-policy", false),
                note("sellerBlock", Group.TRIP, HTML), CAPTURE, PAID_ON));
        all.put(StarterTemplates.ORG_INVITE_ID, List.of(ORG_NAME,
                text("siteName", Group.TRIP, "UniteTrip"), text("siteHost", Group.TRIP, "example.org"),
                link("createAccountUrl", "/account/createAccount.jsf", true)));
        all.put(StarterTemplates.SUPPORT_REQUEST_ID, List.of(
                text("subject", Group.PERSON, SAMPLE_KEY + "subject"),
                new Field("requestBlock", Group.PERSON, SAMPLE_KEY + "requestBlock", HTML | REQUIRED)));
        return all;
    }

    private static Field text(final String name, final Group group, final String sample) {
        return new Field(name, group, sample, 0);
    }

    private static Field html(final String name, final Group group, final String sample) {
        return new Field(name, group, sample, HTML);
    }

    /** A field the sender leaves blank for some readers; its sample is a sentence in the mail bundle. */
    private static Field note(final String name, final Group group, final int flags) {
        return new Field(name, group, SAMPLE_KEY + name, flags | OPTIONAL);
    }

    private static Field link(final String name, final String path, final boolean required) {
        return new Field(name, Group.LINKS, SITE + path, required ? REQUIRED : 0);
    }

    /** The fields of an email by its own id; empty for an email not declared here. */
    public static List<Field> of(final String emailId) {
        return (emailId == null) ? List.of() : BY_EMAIL.getOrDefault(emailId, List.of());
    }

    /** The "Insert field" menu: the email's fields under their group headings, empty groups left out. */
    public static List<FieldGroup> groupsOf(final String emailId) {
        final List<Field> fields = of(emailId);
        return Arrays.stream(Group.values())
                .map(group -> new FieldGroup(group, fields.stream().filter(f -> f.getGroup() == group).toList()))
                .filter(group -> !group.getFields().isEmpty())
                .toList();
    }

    /** The required fields that neither the subject nor the body holds, in the declared order. */
    public static List<Field> missingRequired(final String emailId, final String subject, final String body) {
        final String both = (subject == null ? "" : subject) + (body == null ? "" : body);
        return of(emailId).stream().filter(Field::isRequired).filter(f -> !both.contains(f.getMarkup())).toList();
    }

    /**
     * The preview's values, in the {@code MailTemplates} contract the real send uses: plain text as a String
     * (escaped when written into the body), a sender-built block as {@link MailTemplates.Raw}.
     */
    public static Map<String, Object> sampleValues(final String emailId, final Sample sample) {
        final Map<String, Object> values = new LinkedHashMap<>();
        of(emailId).forEach(f -> values.put(f.getName(), valueOf(f, sample)));
        return values;
    }

    /** The fields the sample reader gets blank: what the preview's note names. */
    public static List<Field> blankFor(final String emailId, final Sample sample) {
        return sample == Sample.SPARSE ? of(emailId).stream().filter(Field::isOptional).toList() : List.of();
    }

    private static Object valueOf(final Field field, final Sample sample) {
        final String text = textOf(field, sample);
        return field.isHtml() ? new MailTemplates.Raw(text) : text;
    }

    private static String textOf(final Field field, final Sample sample) {
        if (sample == Sample.SPARSE && field.isOptional()) {
            return "";
        }
        if (FULL_NAMES.contains(field.getName())) {
            return sample.fullName;
        }
        return FIRST.equals(field.getName()) ? sample.firstName : field.getSample();
    }
}
