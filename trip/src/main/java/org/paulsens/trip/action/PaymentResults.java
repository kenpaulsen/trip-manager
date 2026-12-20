package org.paulsens.trip.action;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.paulsens.trip.action.PaymentCommands.Completion;
import org.paulsens.trip.action.PaymentCommands.Step;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.pay.FeeCase;
import org.paulsens.trip.pay.MoneyMath;

/**
 * What a payer is told after a payment attempt (docs/payments.md, "After a payment attempt: what the payer sees"):
 * the kind of outcome, its headline, what happened, what happens next and when, and a timeline. Built in Java so the
 * payment page, the registration page and the apps read the same sentences, and so no page holds flow logic. Pure:
 * the caller resolves the payment, the organization and whether mail will go out, and passes them in.
 */
public final class PaymentResults {
    /** Recorded: the money is on the payer's balance. */
    public static final String RECEIVED = "received";
    /** A sandbox (dry-run) payment that completed. */
    public static final String SANDBOX = "sandbox";
    /** Canceled before any money moved. */
    public static final String CANCELED = "canceled";
    /** Refused at the processor (a capture refusal, an intent canceled there). */
    public static final String FAILED = "failed";
    /** The payer's bank returned a debit it had accepted. */
    public static final String BANK_RETURNED = "bankReturned";
    /** The bank account was never verified (timed out, too many tries, deposits not sent). */
    public static final String VERIFY_FAILED = "verifyFailed";
    /** The method was declined after the payer came back; the payment may be tried again. */
    public static final String DECLINED = "declined";
    /** The bank account was accepted and the debit is settling. */
    public static final String SETTLING = "settling";
    /** The payer must verify the bank account with the processor's small deposits. */
    public static final String VERIFY_BANK = "verifyBank";
    /** The payer left a step unfinished; nothing was charged. */
    public static final String UNFINISHED = "unfinished";
    /** The processor could not be asked yet; check again. */
    public static final String CHECKING = "checking";
    /**
     * The processor has the money and the payment goes on the balance once its fee is posted (a payer-pays credit
     * follows the fee: docs/payments.md, "A fee higher than quoted is the payer's"); usually seconds.
     */
    public static final String RECORDING = "recording";
    /** The money was received and an administrator must finish it. */
    public static final String HELD = "held";
    /** Recorded, then refunded in part or in full. */
    public static final String REFUNDED = "refunded";
    /** No such payment for this caller. */
    public static final String NOT_FOUND = "notFound";

    static final String DONE = "done";
    static final String CURRENT = "current";
    static final String TODO = "todo";
    static final String FAILED_STEP = "failed";

    private static final String KEY = "feedback.paymentResult.";
    /** The shared word (MessageBundlePolicyIT: one key per meaning). */
    private static final String PAID = "common.paid";
    private static final String REFUNDED_WORD = "labels.enum.OrderStatus.REFUNDED";
    private static final String MICRODEPOSIT_CODE = "payment_method_microdeposit_";
    static final String TIMEOUT = "payment_method_microdeposit_verification_timeout";
    private static final String ATTEMPTS = "payment_method_microdeposit_verification_attempts_exceeded";

    private PaymentResults() {
    }

    /**
     * What a payment page needs to know beyond the payment: the organization paid, the processor as people read it,
     * the trip or trips paid for, whether the payment's mail really goes out, and the zone for the time in words.
     */
    public record Facts(String orgName, String processorName, List<String> titles, boolean mailExpected,
            ZoneId zone) {
        public Facts {
            titles = titles == null ? List.of() : List.copyOf(titles);
        }
    }

    /**
     * The state chip's PrimeFaces severity for a kind: success for money received, warning when the payer owes a
     * step, info while it waits on someone else, danger when it went wrong, and none (quiet) when nothing happened.
     */
    public static String severityOf(final String kind) {
        if (kind == null) {
            return "info";
        }
        return switch (kind) {
            case RECEIVED -> "success";
            case VERIFY_BANK -> "warning";
            case SETTLING, CHECKING, RECORDING, HELD, SANDBOX, REFUNDED -> "info";
            case CANCELED, UNFINISHED -> "";
            default -> "danger";
        };
    }

    /** The kind a bare status implies, before anything finer is known. */
    static String kindOf(final String status) {
        if (status == null) {
            return CHECKING;
        }
        return switch (status) {
            case "recorded" -> RECEIVED;
            case "sandbox" -> SANDBOX;
            case "cancelled" -> CANCELED;
            case "failed" -> FAILED;
            case "notfound" -> NOT_FOUND;
            case "mismatch" -> HELD;
            default -> CHECKING;
        };
    }

    /**
     * Fills the payer's words and timeline on {@code outcome}. A FAILED row the processor gave a reason for is told
     * apart here: a bank verification that ran out, or a debit the bank returned. {@code payment} null = not found.
     */
    static Completion describe(final Completion outcome, final Payment payment, final Facts facts) {
        if (payment == null || NOT_FOUND.equals(outcome.getKind())) {
            outcome.as(NOT_FOUND);
            outcome.describe(payment == null ? new Payment() : payment, text("notFound.headline"),
                    text("notFound.body"), null, List.of());
            return outcome;
        }
        refineFailure(outcome, payment);
        if (RECEIVED.equals(outcome.getKind()) && payment.getRefundedCents() > 0L) {
            outcome.as(REFUNDED);
        }
        final Locale locale = RequestContext.currentLocale();
        final ZonedDateTime started = payment.getCreatedAt() == null ? null
                : payment.getCreatedAt().atZone(ZoneOffset.UTC);
        final String startedText = started == null ? "" : inWords(started, facts.zone(), locale);
        final ZonedDateTime paid = paidAt(outcome, payment);
        final String paidText = paid == null ? "" : inWords(paid, facts.zone(), locale);
        outcome.facts(started == null ? null : started.toInstant().toString(), startedText,
                MoneyMath.formatCents(payment.getTotalChargedCents()), facts.orgName(), facts.titles(),
                facts.processorName(), facts.mailExpected());
        outcome.paid(paid == null ? null : paid.toInstant().toString(), paidText);
        final Words words = words(outcome, payment, facts, locale);
        outcome.describe(payment, words.headline(), words.body(), words.next(),
                steps(outcome, facts, startedText, new Moments(paid, paidText, paidStep(payment, facts, locale)),
                        locale));
        return outcome;
    }

    /**
     * When a FINISHED payment went on the payer's balance (recorded, else captured), in UTC; null while it is
     * still on its way, and for every outcome that did not end on the balance. The receipt then shows this instead
     * of when it started, and the timeline's last step carries it.
     */
    private static ZonedDateTime paidAt(final Completion outcome, final Payment payment) {
        if (!RECEIVED.equals(outcome.getKind()) && !REFUNDED.equals(outcome.getKind())) {
            return null;
        }
        final LocalDateTime when = payment.getRecordedAt() != null ? payment.getRecordedAt()
                : payment.getCapturedAt();
        return when == null ? null : when.atZone(ZoneOffset.UTC);
    }

    private static void refineFailure(final Completion outcome, final Payment payment) {
        if (!FAILED.equals(outcome.getKind()) || payment.getStatus() != Payment.Status.FAILED
                || payment.getFailureCode() == null) {
            return;
        }
        outcome.as(payment.getFailureCode().startsWith(MICRODEPOSIT_CODE) ? VERIFY_FAILED : BANK_RETURNED);
    }

    /** The moment in the reader's language, in {@code zone}, with the zone's short name ("Dec 9, 2026 4:12 PM PST"). */
    static String inWords(final ZonedDateTime when, final ZoneId zone, final Locale locale) {
        final ZonedDateTime there = when.withZoneSameInstant(zone == null ? ZoneId.of("UTC") : zone);
        return Formats.dateTime(there, locale) + " " + DateTimeFormatter.ofPattern("zzz", locale).format(there);
    }

    private record Words(String headline, String body, String next) {
    }

    private static Words words(final Completion outcome, final Payment payment, final Facts facts,
            final Locale locale) {
        final String failureCode = payment.getFailureCode();
        final String processor = facts.processorName();
        final boolean mail = facts.mailExpected();
        return switch (outcome.getKind()) {
            case RECEIVED -> new Words(text("received.headline"), receivedBody(payment, facts),
                    mail ? text(outcome.isRecordedBefore() ? "receiptSent" : "receiptOnItsWay") : null);
            case RECORDING -> new Words(text("received.headline"), text("recording.body", processor),
                    text("recording.next"));
            case REFUNDED -> refundedWords(outcome, payment);
            case SANDBOX -> new Words(text("sandbox.headline"), text("sandbox.body"), null);
            case CANCELED -> new Words(Text.get("common.paymentCancelled"), text("canceled.body"), null);
            case BANK_RETURNED -> new Words(text("bankReturned.headline"),
                    text("bankReturned.body", facts.orgName()), mail ? text("emailedAboutIt") : null);
            case VERIFY_FAILED -> new Words(text("verifyFailed.headline"), verifyFailedBody(failureCode),
                    text("verifyFailed.next"));
            case DECLINED -> new Words(text("declined.headline"), text("declined.body"),
                    blank(outcome.getDeclineMessage()) ? null : text("declined.said", outcome.getDeclineMessage()));
            case SETTLING -> new Words(text("settling.headline"), text("settling.body"),
                    mail ? text("settling.nextMail") : text("settling.nextNoMail"));
            case VERIFY_BANK -> new Words(text("verifyBank.headline"), verifyBody(outcome, processor, locale),
                    text("verifyBank.next"));
            case UNFINISHED -> new Words(text("unfinished.headline"), text("unfinished.body"), null);
            case HELD -> new Words(text("held.headline", facts.orgName()), outcome.getMessage(), text("held.next"));
            case FAILED -> new Words(text("failed.headline"), text("failed.body"), null);
            default -> new Words(text("checking.headline", processor), text("checking.body"), null);
        };
    }

    /**
     * A received payment's body: on the balance, and, when the processor's fee was higher than the one in the total,
     * by how much less than the amounts entered (docs/payments.md, "A fee higher than quoted is the payer's").
     */
    private static String receivedBody(final Payment payment, final Facts facts) {
        final long shortfall = payment.getCreditShortCents();
        return switch (FeeCase.of(payment)) {
            case FROM_CREDIT -> text("received.shortCoveredBody", facts.orgName(),
                    MoneyMath.formatCents(payment.getCreditedCents()), MoneyMath.formatCents(shortfall),
                    MoneyMath.formatCents(payment.getCreditTotalCents()));
            case OVER_QUOTE -> text("received.shortBody", facts.orgName(),
                    MoneyMath.formatCents(payment.getCreditedCents()), MoneyMath.formatCents(shortfall),
                    MoneyMath.formatCents(payment.getCreditFeeCents()),
                    MoneyMath.formatCents(payment.getCreditTotalCents()));
            case ADDED, COVERED, NONE -> text("received.body", facts.orgName());
        };
    }

    /** A recorded payment that was refunded, in full or in part: the page says so, never "on its way". */
    private static Words refundedWords(final Completion outcome, final Payment payment) {
        final boolean full = payment.getRefundedCents() >= payment.getTotalChargedCents();
        return new Words(text(full ? "refunded.headline" : "refunded.partHeadline"),
                text("refunded.body", MoneyMath.formatCents(payment.getRefundedCents()),
                        outcome.getAmountFormatted()), null);
    }

    private static String verifyFailedBody(final String failureCode) {
        if (TIMEOUT.equals(failureCode)) {
            return text("verifyFailed.timeout");
        }
        return text(ATTEMPTS.equals(failureCode) ? "verifyFailed.attempts" : "verifyFailed.notSent");
    }

    /**
     * Whether the processor sends two deposits whose AMOUNTS the payer enters, rather than one with a code: the one
     * test for both the body and the timeline (Stripe's default and anything it names later read as the code).
     */
    private static boolean usesAmounts(final Completion outcome) {
        return "amounts".equals(outcome.getMicrodepositType());
    }

    private static String verifyBody(final Completion outcome, final String processor, final Locale locale) {
        final boolean amounts = usesAmounts(outcome);
        if (outcome.getDepositsBy() == null) {
            return text(amounts ? "verifyBank.amountsSoon" : "verifyBank.codeSoon", processor);
        }
        return text(amounts ? "verifyBank.amounts" : "verifyBank.code", processor,
                Formats.longDate(outcome.getDepositsBy(), locale));
    }

    /** The timeline's moments: when it went on the balance (and in words), and its "Paid" step. */
    private record Moments(ZonedDateTime paid, String paidText, Step paidStep) {
    }

    /**
     * The "Paid" step: when the processor took the money (the capture), as a moment the page shows in the reader's
     * clock like the balance step's; a plain step when the capture time is not stored.
     */
    private static Step paidStep(final Payment payment, final Facts facts, final Locale locale) {
        if (payment.getCapturedAt() == null) {
            return new Step(Text.get(PAID), null, DONE);
        }
        final ZonedDateTime captured = payment.getCapturedAt().atZone(ZoneOffset.UTC);
        return new Step(Text.get(PAID), inWords(captured, facts.zone(), locale), DONE,
                captured.toInstant().toString());
    }

    private static List<Step> steps(final Completion outcome, final Facts facts, final String startedText,
            final Moments moments, final Locale locale) {
        final Step paidStep = moments.paidStep();
        final List<Step> steps = new ArrayList<>();
        steps.add(step("started", startedText, DONE));
        final String notCharged = text("detail.notCharged");
        final String onBalanceDetail = facts.mailExpected() ? text("detail.emailThen") : null;
        switch (outcome.getKind()) {
            case RECEIVED -> {
                steps.add(paidStep);
                steps.add(onBalanceDone(moments.paid(), moments.paidText(), facts.mailExpected()));
            }
            case REFUNDED -> {
                steps.add(paidStep);
                steps.add(new Step(Text.get(REFUNDED_WORD), null, DONE));
            }
            case SANDBOX -> steps.add(step("dryRun", null, DONE));
            case CANCELED -> steps.add(step("canceled", notCharged, FAILED_STEP));
            case FAILED -> steps.add(step("failed", notCharged, FAILED_STEP));
            case DECLINED -> steps.add(step("declined", notCharged, FAILED_STEP));
            case UNFINISHED -> steps.add(step("unfinished", notCharged, FAILED_STEP));
            case VERIFY_FAILED -> steps.add(step("notVerified", notCharged, FAILED_STEP));
            case BANK_RETURNED -> {
                steps.add(step("accepted", null, DONE));
                steps.add(step("returned", notCharged, FAILED_STEP));
            }
            case SETTLING -> {
                steps.add(step("accepted", null, DONE));
                steps.add(step("bankPays", text("detail.upToFourDays"), CURRENT));
                steps.add(step("onBalance", onBalanceDetail, TODO));
            }
            case VERIFY_BANK -> {
                final boolean amounts = usesAmounts(outcome);
                steps.add(step(amounts ? "depositsArrive" : "depositArrives", outcome.getDepositsBy() == null
                        ? text("detail.soon") : text("detail.by", Formats.longDate(outcome.getDepositsBy(), locale)),
                        CURRENT));
                steps.add(step(amounts ? "enterAmounts" : "enterCode",
                        text("detail.onPage", facts.processorName()), TODO));
                steps.add(step("bankPays", text("detail.upToFourDays"), TODO));
                steps.add(step("onBalance", onBalanceDetail, TODO));
            }
            case HELD -> {
                steps.add(paidStep);
                steps.add(step("review", null, CURRENT));
                steps.add(step("onBalance", null, TODO));
            }
            case RECORDING -> {
                steps.add(paidStep);
                steps.add(step("onBalance", text("detail.inAMoment"), CURRENT));
            }
            default -> {
                steps.add(new Step(text("step.waiting", facts.processorName()), text("detail.usually"), CURRENT));
                steps.add(step("onBalance", onBalanceDetail, TODO));
            }
        }
        return steps;
    }

    /**
     * A recorded payment's last step: when it went on the balance, as a moment the page shows in the reader's clock
     * (the receipt MAIL prints UTC instead, labeled, since a mail cannot know its reader: Formats.utcDateTime). The
     * receipt is promised by the result's next line; without a paid time the step says it went out instead.
     */
    private static Step onBalanceDone(final ZonedDateTime paid, final String paidText, final boolean mail) {
        if (paid == null) {
            return step("onBalance", mail ? text("detail.receiptEmailed") : null, DONE);
        }
        return new Step(text("step.onBalance"), paidText, DONE, paid.toInstant().toString());
    }

    private static Step step(final String name, final String detail, final String state) {
        return new Step(text("step." + name), blank(detail) ? null : detail, state);
    }

    private static boolean blank(final String value) {
        return value == null || value.isBlank();
    }

    private static String text(final String key, final Object... args) {
        return Text.get(KEY + key, args);
    }
}
