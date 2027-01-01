package org.paulsens.trip.push;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.pay.MoneyMath;
import org.paulsens.trip.util.TripThreads;

/**
 * The non-chat push events, one method per event, each a one-liner at its call site
 * ({@code RegistrationCommands.approvePending}, {@code PaymentCommands.recordNow},
 * {@code SupportChatCommands.notifyAdmins}). Every call returns immediately: the fan-out runs on a fresh
 * virtual thread under the system actor, and nothing here can fail the request that triggered it.
 */
@Slf4j
public class PushNotifications {

    private static volatile PushNotifications instance;

    private final PushSender sender;
    private final ConfigCommands config;
    private final Consumer<Runnable> dispatcher;

    public static PushNotifications getInstance() {
        PushNotifications local = instance;
        if (local == null) {
            synchronized (PushNotifications.class) {
                local = instance;
                if (local == null) {
                    local = new PushNotifications();
                    instance = local;
                }
            }
        }
        return local;
    }

    /** Test seam (null restores the default). */
    public static void setInstance(final PushNotifications replacement) {
        instance = replacement;
    }

    public PushNotifications() {
        this(PushSender.getInstance(), new ConfigCommands(),
                task -> TripThreads.startAs(AuditActor.system(), task));
    }

    /** Test seam: {@code Runnable::run} as the dispatcher makes the fan-out synchronous. */
    public PushNotifications(final PushSender sender, final ConfigCommands config,
            final Consumer<Runnable> dispatcher) {
        this.sender = sender;
        this.config = config;
        this.dispatcher = dispatcher;
    }

    /**
     * "Registration approved" to the person and their family managers ({@code approvalRecipientIds}): the
     * person reads "You're confirmed", a manager reads who was confirmed.
     */
    public void registrationApproved(final Person person, final Trip trip, final List<Person.Id> recipients) {
        if (person == null || trip == null || recipients == null || recipients.isEmpty()) {
            return;
        }
        dispatch(() -> fanOutApproval(person, trip, recipients));
    }

    private void fanOutApproval(final Person person, final Trip trip, final List<Person.Id> recipients) {
        final String link = PushLinks.paymentsLink(trip.getId());
        final String url = PushLinks.tripUrl(trip, KnownSettings.REG_MAIL_BASE_URL, config);
        final String icon = PushLinks.iconFor(trip, config);
        for (final Person.Id recipient : new ArrayList<>(recipients)) {
            if (recipient == null) {
                continue;
            }
            // Each recipient reads their OWN language (docs/i18n.md): the traveler and a manager may differ.
            final Locale locale = ReaderLanguage.of(recipient, trip);
            final String title = trip.getTitle() == null
                    ? Text.forKindIn(locale, trip.getKind(), "push.trip.untitled") : trip.getTitle();
            final String name = person.getPreferredName() == null
                    ? Text.forKindIn(locale, trip.getKind(), "push.reg.someone") : person.getPreferredName();
            final String body = recipient.equals(person.getId())
                    ? Text.forLocale(locale, "push.reg.self", title)
                    : Text.forLocale(locale, "push.reg.other", name, title);
            final PushPayload payload = PushPayload.alert(PushPayload.KIND_REGISTRATION_APPROVED, title,
                    Text.forLocale(locale, "push.reg.title"), body, "trip:" + trip.getId(), link, url)
                    .withIcon(icon);
            sender.sendAlert(recipient, payload, dedupe("reg:" + trip.getId() + ":" + person.getId().getValue(),
                    recipient));
        }
    }

    /** "Payment received" to the payer. Called only for real (non-sandbox) RECORDED payments. */
    public void paymentRecorded(final Payment payment, final Trip trip, final String orgName) {
        if (payment == null || payment.getPayerId() == null) {
            return;
        }
        dispatch(() -> fanOutPayment(payment, trip, orgName));
    }

    private void fanOutPayment(final Payment payment, final Trip trip, final String orgName) {
        final Locale locale = ReaderLanguage.of(payment.getPayerId(), trip);
        final String org = orgName == null || orgName.isBlank() ? Text.forLocale(locale, "push.pay.org") : orgName;
        final String title = trip != null && trip.getTitle() != null ? trip.getTitle() : org;
        final String tripId = payment.getTripId() != null ? payment.getTripId()
                : trip == null ? null : trip.getId();
        final PushPayload payload = PushPayload.alert(PushPayload.KIND_PAYMENT_RECORDED, title,
                Text.forLocale(locale, "push.pay.title"), Text.forLocale(locale, "push.pay.body",
                        MoneyMath.formatCents(payment.getTotalChargedCents()), org),
                "trip:" + tripId, PushLinks.paymentsLink(tripId),
                PushLinks.paymentsUrl(trip, tripId, config)).withIcon(PushLinks.iconFor(trip, config));
        sender.sendAlert(payment.getPayerId(), payload, dedupe("pay:" + payment.getPaymentId(),
                payment.getPayerId()));
    }

    /**
     * A support request to the support channel's admins (minus the requester). Rides {@code push.enabled}
     * only -- the mail switch is the mail route's. No app deep link: support lives on the admin site.
     */
    public void supportRequest(final ChatMessage stored, final Person requester, final List<Person> admins,
            final String subject) {
        if (stored == null || stored.getId() == null || admins == null || admins.isEmpty()) {
            return;
        }
        dispatch(() -> fanOutSupport(stored, requester, admins, subject));
    }

    private void fanOutSupport(final ChatMessage stored, final Person requester, final List<Person> admins,
            final String subject) {
        for (final Person admin : admins) {
            if (admin == null || admin.getId() == null
                    || (requester != null && admin.getId().equals(requester.getId()))) {
                continue;
            }
            sender.sendAlert(admin.getId(), supportPayload(stored, requester, subject, admin),
                    dedupe("sup:" + stored.getId().getValue(), admin.getId()));
        }
    }

    /** One admin's copy, in that admin's language; the subject is the requester's own words and is not ours. */
    private PushPayload supportPayload(final ChatMessage stored, final Person requester, final String subject,
            final Person admin) {
        // Staff read their own saved choice or English, never a site default: the same as the email.
        final Locale locale = ReaderLanguage.ofStaff(admin, null);
        final String who = requester == null || requester.getPreferredName() == null
                ? Text.forLocale(locale, "common.someone") : requester.getPreferredName();
        return PushPayload.alert(PushPayload.KIND_SUPPORT_REQUEST, Text.forLocale(locale, "push.support.title"),
                        who, subject == null ? Text.forLocale(locale, "push.support.body") : subject,
                        ChatChannel.Id.forSupport().getValue(), null, PushLinks.supportUrl(config))
                .withChat(ChatChannel.Id.forSupport().getValue(), stored.getId().getValue())
                .withIcon(PushLinks.base(null, config) + PushLinks.SITE_LOGO);
    }

    /**
     * A facilitator-approved trip message, to one recipient's devices ({@code docs/reminders.md}). The text is
     * the reminder's own push text, already merged: nothing is composed here. A balance reminder opens the
     * trip's payments, every other kind the trip. Deduped per reminder, send date and recipient.
     */
    public void tripReminder(final Trip trip, final TripReminder reminder, final Person.Id recipient,
            final String title, final String text) {
        if (trip == null || reminder == null || recipient == null || text == null || text.isBlank()) {
            return;
        }
        dispatch(() -> sendReminder(trip, reminder, recipient, title, text));
    }

    private void sendReminder(final Trip trip, final TripReminder reminder, final Person.Id recipient,
            final String title, final String text) {
        final boolean balance = reminder.getKind() == TripReminder.Kind.BALANCE_DUE;
        final String link = balance ? PushLinks.paymentsLink(trip.getId()) : PushLinks.tripLink(trip.getId());
        final String url = balance ? PushLinks.paymentsUrl(trip, trip.getId(), config)
                : PushLinks.tripUrl(trip, KnownSettings.REG_MAIL_BASE_URL, config);
        final String tripTitle = trip.getTitle() == null
                ? Text.forKindIn(ReaderLanguage.of(recipient, trip), trip.getKind(), "push.trip.untitled")
                : trip.getTitle();
        final PushPayload payload = PushPayload.alert(PushPayload.KIND_TRIP_REMINDER, tripTitle, title, text,
                "trip:" + trip.getId(), link, url).withIcon(PushLinks.iconFor(trip, config));
        sender.sendAlert(recipient, payload,
                dedupe("rem:" + trip.getId() + ":" + reminder.getId() + ":" + reminder.sendDate(trip), recipient));
    }

    /** The test push to the caller's own devices: no dedupe, so it can be pressed twice. */
    public PushSender.Report sendTest(final Person.Id me) {
        final Locale locale = ReaderLanguage.of(me, null);
        final PushPayload payload = PushPayload.alert(PushPayload.KIND_TEST, "UniteTrip",
                        Text.forLocale(locale, "push.test.title"), Text.forLocale(locale, "push.test.body"),
                        "test", null, null)
                .withIcon(PushLinks.base(null, config) + PushLinks.SITE_LOGO);
        return sender.sendAlert(me, payload, null);
    }

    /** The same claim-key shape as chat: {@code "{eventKey}|{personId}|PUSH"} under the 24 h sent marker. */
    static String dedupe(final String eventKey, final Person.Id recipient) {
        return eventKey + "|" + recipient.getValue() + "|PUSH";
    }

    private void dispatch(final Runnable task) {
        try {
            dispatcher.accept(() -> guarded(task));
        } catch (final RuntimeException ex) {
            log.warn("Push fan-out could not be dispatched", ex);
        }
    }

    private static void guarded(final Runnable task) {
        try {
            task.run();
        } catch (final RuntimeException ex) {
            log.warn("Push fan-out failed", ex);
        }
    }
}
