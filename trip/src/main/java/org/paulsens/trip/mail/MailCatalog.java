package org.paulsens.trip.mail;

import java.util.Arrays;
import java.util.List;
import org.paulsens.trip.content.StarterTemplates;

/**
 * The emails the system sends on its own about a trip, each declared once ({@code docs/content-templates.md}, "The
 * mail catalog"): which editable email it is, what a facilitator calls it, when it is sent, and when a trip has it at
 * all. The Communications page's "Sent automatically" list reads it, so a new automatic email appears there by being
 * declared here, in the order the page lists them. The rest of the system's mail (sign-in codes, staff notices, the
 * store's and the chat's) joins it with the templates browser.
 */
public enum MailCatalog {
    REGISTRATION_RECEIVED(StarterTemplates.REGISTRATION_RECEIVED_ID,
            "feedback.reminderCommands.autoRegistrationReceived",
            "feedback.reminderCommands.autoRegistrationReceivedWhen", Applies.ALWAYS),
    REGISTRATION_APPROVED(StarterTemplates.REGISTRATION_APPROVED_ID, "push.reg.title",
            "feedback.reminderCommands.autoRegistrationApprovedWhen", Applies.ALWAYS),
    CHECKOUT_CONFIRMATION(StarterTemplates.CHECKOUT_CONFIRMATION_ID, "feedback.reminderCommands.autoCheckout",
            "feedback.reminderCommands.autoCheckoutWhen", Applies.CHECKOUT),
    /** The default: a trip's payments may name another confirmation ({@code TripPaymentConfig}). */
    PAYMENT_CONFIRMATION(StarterTemplates.PAYMENT_CONFIRMATION_ID,
            "feedback.reminderCommands.autoPaymentConfirmation",
            "feedback.reminderCommands.autoPaymentConfirmationWhen", Applies.PAYABLE),
    PAYMENT_FAILED(StarterTemplates.PAYMENT_FAILED_ID, "feedback.reminderCommands.autoPaymentFailed",
            "feedback.reminderCommands.autoPaymentFailedWhen", Applies.PAYABLE),
    BANK_VERIFY(StarterTemplates.BANK_VERIFY_ID, "feedback.reminderCommands.autoBankVerify",
            "feedback.reminderCommands.autoBankVerifyWhen", Applies.PAYABLE);

    /** When a trip has the email: always, with a priced checkout, or when the trip is paid in the app. */
    public enum Applies {
        ALWAYS, CHECKOUT, PAYABLE
    }

    private final String templateId;
    private final String nameKey;
    private final String whenKey;
    private final Applies applies;

    MailCatalog(final String templateId, final String nameKey, final String whenKey, final Applies applies) {
        this.templateId = templateId;
        this.nameKey = nameKey;
        this.whenKey = whenKey;
        this.applies = applies;
    }

    /** The editable email's id. */
    public String templateId() {
        return templateId;
    }

    /** What a facilitator calls it: a bundle key. */
    public String nameKey() {
        return nameKey;
    }

    /** "When ...": a bundle key. */
    public String whenKey() {
        return whenKey;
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
