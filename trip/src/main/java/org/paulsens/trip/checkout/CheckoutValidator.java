package org.paulsens.trip.checkout;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.i18n.Formats;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.CheckoutConfig;
import org.paulsens.trip.model.DiscountCode;
import org.paulsens.trip.model.OptionChoice;
import org.paulsens.trip.model.RegistrationOption;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;

/**
 * Whether ONE person's checkout may proceed (docs/checkout.md): the window, required answers, the picked choices,
 * their attestations and the discount code. Pure, like {@link CheckoutPricing}; capacity, which needs the trip's
 * other registrations, is {@link CheckoutCapacity}'s. An empty list means the person may be priced and charged.
 */
public final class CheckoutValidator {

    private CheckoutValidator() {
    }

    /**
     * Every problem with this person's checkout, in form order. A closed window is reported alone: nothing else
     * the person could fix would let them register.
     *
     * @param codeUsesSoFar how many registrations already carry the code ({@link CheckoutCapacity#codeUses}),
     *                      counting earlier members of the same party
     */
    public static List<CheckoutProblem> problems(final Trip trip, final String personId,
            final Map<String, String> answers, final String codeText, final Set<String> attestedChoiceIds,
            final LocalDateTime now, final int codeUsesSoFar) {
        final String closed = closedMessage(trip, now);
        if (closed != null) {
            return List.of(new CheckoutProblem(CheckoutProblem.CHECKOUT_CLOSED, personId, trip.getId(), closed));
        }
        final Map<String, String> given = (answers == null) ? Map.of() : answers;
        final Set<String> attested = (attestedChoiceIds == null) ? Set.of() : attestedChoiceIds;
        final List<CheckoutProblem> problems = new ArrayList<>();
        for (final RegistrationOption question : trip.getRegOptions()) {
            if (Boolean.TRUE.equals(question.getShow())) {
                checkQuestion(question, given.get(question.getKey()), personId, attested, problems);
            }
        }
        final String normalized = DiscountCode.normalize(codeText);
        if (!normalized.isEmpty()) {
            final List<String> picked = CheckoutPricing.picks(trip, given).stream()
                    .map(pick -> pick.choice().getId())
                    .toList();
            final String refusal = codeRefusal(trip.getCheckout().code(normalized), normalized, picked,
                    now.toLocalDate(), codeUsesSoFar);
            if (refusal != null) {
                problems.add(new CheckoutProblem(CheckoutProblem.CODE_INVALID, personId, normalized, refusal));
            }
        }
        return problems;
    }

    /**
     * Why {@code code} cannot be used, as the sentence a page shows, or null when it can. Shared with the pricing
     * engine, which passes zero uses: only the caller can count them.
     *
     * @param typed     the normalized code the person typed (named in the message when the code is unknown)
     * @param pickedIds the choices being priced, which the code must apply to at least one of
     */
    static String codeRefusal(final DiscountCode code, final String typed, final Collection<String> pickedIds,
            final LocalDate today, final int usesSoFar) {
        if (code == null) {
            return Text.get("server.checkout.codeUnknown", typed);
        }
        if (!code.isActive()) {
            return Text.get("server.checkout.codeInactive", code.getCode());
        }
        if (code.isExpiredOn(today)) {
            return Text.get("server.checkout.codeExpired", code.getCode(),
                    Formats.format(code.getExpiresOn(), "yMMMMd", RequestContext.currentLocale()));
        }
        if (code.getMaxUses() != null && usesSoFar >= code.getMaxUses()) {
            return Text.get("server.checkout.codeUsedUp", code.getCode());
        }
        if (pickedIds.stream().noneMatch(code::appliesTo)) {
            return Text.get("server.checkout.codeNotApplicable", code.getCode());
        }
        return null;
    }

    /** Where a trip's registration window stands, in the order checkout refuses: started first. */
    public enum Window {
        /** Within the window (or no window), and the trip has not started. */
        OPEN,
        /** The trip has started (its start instant has come): nobody registers any more. */
        STARTED,
        /** Before {@code CheckoutConfig.opensAt}. */
        NOT_OPEN,
        /** From {@code CheckoutConfig.closesAt} on. */
        CLOSED
    }

    /**
     * THE registration-window rule, at its edges: started from the start instant itself, not open before
     * {@code opensAt}, closed from {@code closesAt} itself ({@link CheckoutConfig#isOpenAt}). Checkout's refusal
     * ({@link #problems}) and the public phase every page and Discover show ({@code TripPageCommands}) both read
     * it, so the form and what is said about the trip cannot disagree; whether the window applies at all (checkout
     * on, a hosted trip) is each caller's question.
     */
    public static Window windowAt(final Trip trip, final LocalDateTime now) {
        if (trip.getStartDate() != null && !now.isBefore(trip.getStartDate())) {
            return Window.STARTED;
        }
        final CheckoutConfig policy = trip.getCheckout();
        if (policy.getOpensAt() != null && now.isBefore(policy.getOpensAt())) {
            return Window.NOT_OPEN;
        }
        return policy.isOpenAt(now) ? Window.OPEN : Window.CLOSED;
    }

    /** Why registration is closed at {@code now}, or null while it is open. */
    private static String closedMessage(final Trip trip, final LocalDateTime now) {
        // An untitled trip is "this trip": a sentence of its own, since a translation cannot splice the words in,
        // and an untitled conference is "this conference" (Text.forKind). A titled refusal is read for the kind
        // too: in Spanish and Croatian "closed when it started" has to name what started, the trip or the
        // conference. The other two name neither in any language, so they have no wording for a kind to read.
        final String title = trip.getTitle();
        final boolean untitled = title == null || title.isBlank();
        final TripKind kind = trip.getKind();
        return switch (windowAt(trip, now)) {
            case STARTED -> untitled ? Text.forKind(kind, "server.checkout.closedStartedThisTrip")
                    : Text.forKind(kind, "server.checkout.closedStarted", title);
            case NOT_OPEN -> untitled ? Text.forKind(kind, "server.checkout.notOpenYetThisTrip")
                    : Text.get("server.checkout.notOpenYet", title);
            case CLOSED -> untitled ? Text.forKind(kind, "server.checkout.closedThisTrip")
                    : Text.get("server.checkout.closed", title);
            case OPEN -> null;
        };
    }

    /** The question's required-answer, known-choice and attestation problems (each choice id once). */
    private static void checkQuestion(final RegistrationOption question, final String answer, final String personId,
            final Set<String> attested, final List<CheckoutProblem> problems) {
        // The same rule as RegistrationCommands.missingAnswers (shown + required + unanswered), which this pure
        // package cannot call: it lives on a CDI bean.
        if (question.isRequiredFlag() && !question.isAnswered(answer)) {
            problems.add(new CheckoutProblem(CheckoutProblem.ANSWERS_REQUIRED, personId, question.getKey(),
                    Text.get("server.checkout.answerRequired", question.getShortDesc())));
            return;
        }
        for (final String choiceId : new LinkedHashSet<>(question.choiceIdsOf(answer))) {
            final OptionChoice choice = question.choice(choiceId);
            if (choice == null) {
                problems.add(new CheckoutProblem(CheckoutProblem.CHOICE_REQUIRED, personId, choiceId,
                        Text.get("server.checkout.choiceUnknown", choiceId, question.getShortDesc())));
            } else if (!choice.isOffered()) {
                problems.add(new CheckoutProblem(CheckoutProblem.CHOICE_REQUIRED, personId, choiceId,
                        Text.get("server.checkout.choiceWithdrawn", choice.getLabel(), question.getShortDesc())));
            } else if (choice.isAttestationRequired() && !attested.contains(choiceId)) {
                problems.add(new CheckoutProblem(CheckoutProblem.ATTESTATION_REQUIRED, personId, choiceId,
                        Text.get("server.checkout.attestationRequired", choice.getLabel(),
                                choice.getAttestationText())));
            }
        }
    }
}
