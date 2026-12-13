package org.paulsens.trip.action;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.ProcessorPing;
import org.paulsens.trip.security.ProcessorSecrets;

/**
 * Refuses a Stripe secret key from a DIFFERENT Stripe account once payments on that key set have gone through its
 * account ({@code docs/payments.md}, "Processor configs and secrets"). A payment's PaymentIntent exists in exactly one
 * Stripe account, so the other account's key answers "no such payment_intent" on an open payment's capture, status
 * read and cancel, and on the refund read of a recorded one; and once the signing secret changes too, the old
 * account's webhooks (a dashboard refund among them) stop matching. A new account needs a new processor.
 *
 * <p>Each set's stored secret key keeps the id of its account beside it in the secret store
 * ({@link KeySet#accountField}), written in the SAME put as the key, so the id always describes the stored key. A key
 * stored before the id existed has none: the guard then reads the stored key's account, and when Stripe cannot say
 * (the key was rolled, or is a restricted key without the Account permission), asks whether the new key can read an
 * payment's intent, which is what the payments actually need. With no answer at all it refuses: trying again
 * costs a click, a wrong key strands the payments.
 *
 * <p>Only the secret key is checked. A webhook signing secret or a publishable key names no account Stripe will
 * confirm, and PayPal has no account read; those are the owner's to keep consistent.
 */
@Slf4j
final class ProcessorKeyGuard {
    /** The most intents one Save asks Stripe about: each is a round trip while the admin waits. */
    static final int PROBES = 5;

    private final ProcessorPing ping;

    ProcessorKeyGuard(final ProcessorPing ping) {
        this.ping = ping;
    }

    /**
     * Checks the secrets about to be stored for {@code config} (field name to pasted value, blank ones already
     * dropped) and adds the account field of each set whose Stripe secret key changes. Answers the refusal for the
     * page, or null when they may be stored. Call it before ANY write of the Save, so a refusal stores nothing.
     */
    String check(final PaymentProcessorConfig config, final Map<String, String> fields) {
        if (config.getType() != ProcessorType.STRIPE) {
            return null;
        }
        final Map<String, String> stored = ProcessorSecrets.getInstance().get(config.getId().getValue());
        for (final KeySet set : KeySet.values()) {
            final String refusal = checkSet(config, set, fields, stored);
            if (refusal != null) {
                return refusal;
            }
        }
        return null;
    }

    /** {@link #check} for a config not saved yet: it has no payments, so only the account fields are added. */
    void stampNew(final ProcessorType type, final Map<String, String> fields) {
        if (type != ProcessorType.STRIPE) {
            return;
        }
        for (final KeySet set : KeySet.values()) {
            final String key = fields.get(set.secretField());
            if (key != null) {
                stamp(set, fields, ping.stripeAccount(key));
            }
        }
    }

    private String checkSet(final PaymentProcessorConfig config, final KeySet set, final Map<String, String> fields,
            final Map<String, String> stored) {
        final String key = fields.get(set.secretField());
        if (key == null || key.equals(stored.get(set.secretField()))) {
            return null;
        }
        final ProcessorPing.AccountRead read = ping.stripeAccount(key);
        stamp(set, fields, read);
        final List<Payment> through = paymentsThrough(config, set);
        if (through.isEmpty()) {
            return null;
        }
        final String baseline = storedAccount(set, stored);
        if (read.known() && baseline != null) {
            return read.accountId().equals(baseline) ? null : otherAccount(config, set, through.size());
        }
        return intentsDecide(config, set, key, through, read);
    }

    /**
     * The payments' intents decide when the accounts cannot be compared: one the new key can read proves it is the
     * account's, and goes ahead. Only a payment whose key set is CERTAIN (stamped when it started) can prove another
     * account: an unstamped one is placed by the config's current mode, so a recorded payment from before Go live
     * may be the other set's, and the right account's key cannot see its intent either. Stamped payments are asked
     * first, at most {@link #PROBES} in all. When every probe was answered and one was missing, the refusal says the
     * key cannot see the payments rather than "try again": a retry asks the same intents and gets the same answers.
     * One unanswered probe keeps "try again", since a retry may read that intent; its reason still says a probe was
     * missing when one was, as "no answer" would blame Stripe for an answer it gave.
     */
    private String intentsDecide(final PaymentProcessorConfig config, final KeySet set, final String key,
            final List<Payment> through, final ProcessorPing.AccountRead read) {
        boolean anotherAccount = false;
        boolean unseen = false;
        boolean unanswered = false;
        for (final Payment payment : probes(through)) {
            final ProcessorPing.IntentRead seen = ping.stripeIntent(key, payment.getOrderRef());
            if (seen == ProcessorPing.IntentRead.FOUND) {
                return null;
            }
            final boolean missing = seen == ProcessorPing.IntentRead.MISSING;
            anotherAccount |= missing && payment.getTestKeys() != null;
            unseen |= missing;
            unanswered |= seen == ProcessorPing.IntentRead.UNKNOWN;
        }
        if (anotherAccount) {
            return otherAccount(config, set, through.size());
        }
        if (unseen && !unanswered) {
            return Text.get("feedback.processorSetup.intentsUnseen", through.size());
        }
        return Text.get("feedback.processorSetup.accountUnconfirmed", through.size(), reasonOf(read, unseen));
    }

    /** Why the account went unconfirmed: the account read's problem, else what the intent probes answered. */
    private static String reasonOf(final ProcessorPing.AccountRead read, final boolean unseen) {
        if (read.problem() != null) {
            return read.problem();
        }
        return Text.get(unseen ? "feedback.processorSetup.intentsMissing" : "feedback.processorSetup.noAnswer");
    }

    /** The payments whose intents are asked: stamped ones (certain of their set) first, at most {@link #PROBES}. */
    private static List<Payment> probes(final List<Payment> through) {
        return through.stream()
                .sorted(Comparator.comparing((final Payment p) -> p.getTestKeys() == null))
                .limit(PROBES)
                .toList();
    }

    /** The new key's account beside it, or blank (the field is removed) when Stripe could not say. */
    private static void stamp(final KeySet set, final Map<String, String> fields,
            final ProcessorPing.AccountRead read) {
        fields.put(set.accountField(), read.known() ? read.accountId() : "");
    }

    /** The account the stored key belongs to: the id kept beside it, else (a key from before) Stripe's answer. */
    private String storedAccount(final KeySet set, final Map<String, String> stored) {
        final String kept = stored.get(set.accountField());
        if (kept != null && !kept.isBlank()) {
            return kept;
        }
        final ProcessorPing.AccountRead read = ping.stripeAccount(stored.get(set.secretField()));
        return read.known() ? read.accountId() : null;
    }

    private static String otherAccount(final PaymentProcessorConfig config, final KeySet set, final int through) {
        log.warn("Refused a {} secret key from another Stripe account for processor config {}: {} payment(s)",
                set, config.getId().getValue(), through);
        return Text.get("feedback.processorSetup.otherAccount", through);
    }

    /**
     * Payments on this config and key set that went through its Stripe account and may still need it: CREATED (a
     * form still open, a bank to verify, a debit settling), CAPTURED and held, or RECORDED (a refund in that account's
     * dashboard reaches the ledger only through its webhook and a read of the intent), with a Stripe intent made (a
     * payment from before a type change carries another processor's order). Sandbox payments are a payments admin's
     * dry runs, never on a ledger: they do not hold a key change back. The payments table is small;
     * {@code ProcessorSetupCommands.openUnstampedPayments} scans it the same way.
     */
    static List<Payment> paymentsThrough(final PaymentProcessorConfig config, final KeySet set) {
        final String configId = config.getId().getValue();
        return DAO.getInstance().getAllPayments().stream()
                .filter(p -> configId.equals(p.getProcessorConfigId()) && !p.isSandbox())
                .filter(p -> p.isOpen() || p.getStatus() == Payment.Status.RECORDED)
                .filter(p -> p.getOrderRef() != null && !p.getOrderRef().isBlank())
                .filter(p -> p.getProcessorType() == null || p.getProcessorType() == ProcessorType.STRIPE)
                .filter(p -> KeySet.of(p, config) == set)
                .toList();
    }
}
