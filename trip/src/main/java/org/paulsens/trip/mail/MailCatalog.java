package org.paulsens.trip.mail;

import java.util.Arrays;
import java.util.List;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.content.ReminderDefaults;
import org.paulsens.trip.content.StarterTemplates;

/**
 * Every email the system sends, each declared once ({@code docs/content-templates.md}, "The mail catalog"): which
 * editable email it is (null for one the code builds), what a facilitator calls it, when it is sent, when a trip has
 * it at all, and where it falls along a trip (the stage) and who reads it (the traveler or the office). Two pages read
 * it: the Communications page's "Sent automatically" list ({@link #forTrip}, a trip's own automatic emails, in the
 * order declared) and the templates browser's journey ({@code MailJourney}, every entry by stage and lane).
 *
 * <p>Every email but one has editable words. The office notices and the chat's mail became editable in phase 6
 * ({@link NoticeStarters}, {@link EditableMail}): the parts the code varies or repeats (whose mention, the day's
 * messages, a deletion's tables) reach their template as one field each, and each sender keeps its built-in words
 * for a reader no stored wording is written for. The one entry with no template is the sign-in code, built by the
 * code alone: a wrong word there locks people out. It is listed so the journey is complete, read only.
 */
public enum MailCatalog {
    // ---- When a traveler is invited or signs in
    ORG_INVITE(StarterTemplates.ORG_INVITE_ID, "feedback.mailCatalog.orgInvite",
            "feedback.mailCatalog.orgInviteWhen", Applies.OTHER, Stage.INVITE, Lane.TRAVELER),
    /** Never an organization's wording: the code carries no organization, and a wrong word here locks people out. */
    SIGN_IN_CODE(null, "feedback.mailCatalog.signInCode", "feedback.mailCatalog.signInCodeWhen", Applies.OTHER,
            Stage.INVITE, Lane.TRAVELER),
    ACCOUNT_CREATED_NOTICE(NoticeStarters.ACCOUNT_CREATED_NOTICE_ID,
            "feedback.mailCatalog.accountCreated", "feedback.mailCatalog.accountCreatedWhen",
            Applies.OTHER, Stage.INVITE, Lane.SUPPORT),

    // ---- When a traveler registers
    REGISTRATION_RECEIVED(StarterTemplates.REGISTRATION_RECEIVED_ID,
            "feedback.reminderCommands.autoRegistrationReceived",
            "feedback.reminderCommands.autoRegistrationReceivedWhen", Applies.ALWAYS, Stage.REGISTER, Lane.TRAVELER),
    REGISTRATION_APPROVED(StarterTemplates.REGISTRATION_APPROVED_ID, "push.reg.title",
            "feedback.reminderCommands.autoRegistrationApprovedWhen", Applies.ALWAYS, Stage.REGISTER, Lane.TRAVELER),
    CHECKOUT_CONFIRMATION(StarterTemplates.CHECKOUT_CONFIRMATION_ID, "feedback.reminderCommands.autoCheckout",
            "feedback.reminderCommands.autoCheckoutWhen", Applies.CHECKOUT, Stage.REGISTER, Lane.TRAVELER),
    NEW_REGISTRATION_NOTICE(NoticeStarters.NEW_REGISTRATION_NOTICE_ID,
            "feedback.mailCatalog.newRegistration", "feedback.mailCatalog.newRegistrationWhen",
            Applies.OTHER, Stage.REGISTER, Lane.OFFICE),
    REGISTRATION_REMOVED_NOTICE(NoticeStarters.REGISTRATION_REMOVED_NOTICE_ID,
            "feedback.mailCatalog.registrationRemoved",
            "feedback.mailCatalog.registrationRemovedWhen", Applies.OTHER, Stage.REGISTER, Lane.OFFICE),

    // ---- When a traveler pays
    /** The default: a trip's payments may name another confirmation ({@code TripPaymentConfig}). */
    PAYMENT_CONFIRMATION(StarterTemplates.PAYMENT_CONFIRMATION_ID,
            "feedback.reminderCommands.autoPaymentConfirmation",
            "feedback.reminderCommands.autoPaymentConfirmationWhen", Applies.PAYABLE, Stage.PAY, Lane.TRAVELER),
    PAYMENT_FAILED(StarterTemplates.PAYMENT_FAILED_ID, "feedback.reminderCommands.autoPaymentFailed",
            "feedback.reminderCommands.autoPaymentFailedWhen", Applies.PAYABLE, Stage.PAY, Lane.TRAVELER),
    BANK_VERIFY(StarterTemplates.BANK_VERIFY_ID, "feedback.reminderCommands.autoBankVerify",
            "feedback.reminderCommands.autoBankVerifyWhen", Applies.PAYABLE, Stage.PAY, Lane.TRAVELER),

    // ---- When a traveler gets ready to leave: the starting words of the four suggested trip messages
    BALANCE_DUE(ReminderDefaults.BALANCE_DUE_ID, "feedback.mailCatalog.balanceDue",
            "feedback.mailCatalog.suggestedWhen", Applies.OTHER, Stage.READY, Lane.TRAVELER),
    DOCUMENTS(ReminderDefaults.WAIVER_ID, "feedback.mailCatalog.documents", "feedback.mailCatalog.suggestedWhen",
            Applies.OTHER, Stage.READY, Lane.TRAVELER),
    PASSPORT(ReminderDefaults.PASSPORT_ID, "feedback.mailCatalog.passport", "feedback.mailCatalog.suggestedWhen",
            Applies.OTHER, Stage.READY, Lane.TRAVELER),
    COUNTDOWN(ReminderDefaults.COUNTDOWN_ID, "feedback.mailCatalog.countdown", "feedback.mailCatalog.suggestedWhen",
            Applies.OTHER, Stage.READY, Lane.TRAVELER),
    EXPENSE_REPORT(NoticeStarters.EXPENSE_REPORT_ID,
            "feedback.mailCatalog.expenseReport", "feedback.mailCatalog.expenseReportWhen",
            Applies.OTHER, Stage.READY, Lane.OFFICE),

    // ---- When a traveler talks in the trip chat
    CHAT_MENTION(NoticeStarters.CHAT_MENTION_ID,
            "feedback.mailCatalog.chatMention", "feedback.mailCatalog.chatMentionWhen", Applies.OTHER,
            Stage.CHAT, Lane.TRAVELER),
    CHAT_PHOTO(NoticeStarters.CHAT_PHOTO_ID,
            "feedback.mailCatalog.chatPhoto", "feedback.mailCatalog.chatPhotoWhen", Applies.OTHER,
            Stage.CHAT, Lane.TRAVELER),
    CHAT_DIGEST(NoticeStarters.CHAT_DIGEST_ID,
            "feedback.mailCatalog.chatDigest", "feedback.mailCatalog.chatDigestWhen", Applies.OTHER,
            Stage.CHAT, Lane.TRAVELER),
    CONTENT_REPORT(NoticeStarters.CONTENT_REPORT_ID,
            "feedback.mailCatalog.contentReport", "feedback.mailCatalog.contentReportWhen",
            Applies.OTHER, Stage.CHAT, Lane.OFFICE),

    // ---- When a traveler buys from the store
    STORE_ORDER_CONFIRMATION(StarterTemplates.STORE_ORDER_CONFIRMATION_ID, "feedback.mailCatalog.storeOrder",
            "feedback.mailCatalog.storeOrderWhen", Applies.OTHER, Stage.STORE, Lane.TRAVELER),
    STORE_ORDER_NOTICE(NoticeStarters.STORE_ORDER_NOTICE_ID,
            "feedback.mailCatalog.storeOrderNotice", "feedback.mailCatalog.storeOrderNoticeWhen",
            Applies.OTHER, Stage.STORE, Lane.OFFICE),

    // ---- When someone asks for help or closes their account
    SUPPORT_REQUEST(StarterTemplates.SUPPORT_REQUEST_ID, "push.support.title",
            "feedback.mailCatalog.supportRequestWhen", Applies.OTHER, Stage.HELP, Lane.SUPPORT),
    ACCOUNT_DELETED_NOTICE(NoticeStarters.ACCOUNT_DELETED_NOTICE_ID,
            "feedback.mailCatalog.accountDeleted", "feedback.mailCatalog.accountDeletedWhen",
            Applies.OTHER, Stage.HELP, Lane.OFFICE);

    /**
     * When a trip has the email: always, with a priced checkout, or when the trip is paid in the app; OTHER for
     * an email that is not one of a trip's own automatic emails (the Communications page does not list it).
     */
    public enum Applies {
        ALWAYS, CHECKOUT, PAYABLE, OTHER
    }

    /** The moments along a trip, in the journey's order. */
    public enum Stage {
        INVITE, REGISTER, PAY, READY, CHAT, STORE, HELP
    }

    /**
     * Who reads the email: the traveler (or their family), the office of the organization that runs the trip, or
     * the site's own support team (a notice addressed by a site setting, whatever the organization: a new account
     * has none yet, and a support request goes to the support channel's members).
     */
    public enum Lane {
        TRAVELER, OFFICE, SUPPORT
    }

    private final String templateId;
    private final String nameKey;
    private final String whenKey;
    private final Applies applies;
    private final Stage stage;
    private final Lane lane;

    MailCatalog(final String templateId, final String nameKey, final String whenKey, final Applies applies,
            final Stage stage, final Lane lane) {
        this.templateId = templateId;
        this.nameKey = nameKey;
        this.whenKey = whenKey;
        this.applies = applies;
        this.stage = stage;
        this.lane = lane;
    }

    /** The editable email's id; null for an email the code builds. */
    public String templateId() {
        return templateId;
    }

    /** Whether an admin can change its words: only an email with a template. */
    public boolean isEditable() {
        return templateId != null;
    }

    /** What a facilitator calls it: a bundle key. */
    public String nameKey() {
        return nameKey;
    }

    /** "When ...": a bundle key. */
    public String whenKey() {
        return whenKey;
    }

    public Stage stage() {
        return stage;
    }

    public Lane lane() {
        return lane;
    }

    /** The entry an editable email's id belongs to, or null when no entry names it. */
    public static MailCatalog forTemplate(final String templateId) {
        return (templateId == null) ? null : Arrays.stream(values())
                .filter(entry -> templateId.equals(entry.templateId)).findFirst().orElse(null);
    }

    /** The automatic emails of a trip with (or without) a priced checkout and in-app payments, in page order. */
    public static List<MailCatalog> forTrip(final boolean checkout, final boolean payable) {
        return Arrays.stream(values()).filter(entry -> entry.appliesTo(checkout, payable)).toList();
    }

    private boolean appliesTo(final boolean checkout, final boolean payable) {
        return applies == Applies.ALWAYS || (applies == Applies.CHECKOUT && checkout)
                || (applies == Applies.PAYABLE && payable);
    }
}
