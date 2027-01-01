package org.paulsens.trip.push;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.chat.ChatNotification;
import org.paulsens.trip.chat.ChatNotifications;
import org.paulsens.trip.chat.ChatNotifier;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMarkup;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatNotifyPref;

/**
 * The push route of the chat notifier chain ({@code ChatNotifications.notifier()}): mentions, replies,
 * photo comments and announcements to everyone whose per-channel {@code pushMode} is not OFF; every-message
 * alerts to the explicit ALL rows the policy layer already selected; then the silent refresh walk that keeps
 * badges fresh on every other phone on the trip.
 *
 * <p>Enabled by {@code push.enabled} alone -- the per-person switch, quiet hours and devices are
 * {@link PushSender}'s gates. Photo-comment preferences are read from the photo's TRIP channel, where people
 * actually manage chat notifications (the mail route's rule).
 */
@Slf4j
public final class PushChatNotifier implements ChatNotifier {

    /** The English forms, for the tests and for a caller with no reader in hand; senders pass a locale. */
    static final String OPEN_THE_CHAT = Text.forLocale(Locale.ENGLISH, "push.chat.openChat");
    static final String PHOTO_BODY = Text.forLocale(Locale.ENGLISH, "push.chat.photo");

    /** Up to this many recipients, each one's row is read on its own; beyond it, the channel's rows once. */
    private static final int FEW_RECIPIENTS = 8;

    private final PushSender sender;
    private final ConfigCommands config;

    public PushChatNotifier() {
        this(PushSender.getInstance(), new ConfigCommands());
    }

    public PushChatNotifier(final PushSender sender, final ConfigCommands config) {
        this.sender = sender;
        this.config = config;
    }

    @Override
    public Channel channel() {
        return Channel.PUSH;
    }

    @Override
    public boolean isEnabled() {
        return config.getBoolean(KnownSettings.PUSH_ENABLED);
    }

    @Override
    public void notify(final ChatNotification notification) {
        if (notification == null || notification.getReason() == ChatNotification.Reason.DIGEST
                || notification.getChannelId() == null) {
            return;
        }
        try {
            deliver(notification);
        } catch (final RuntimeException ex) {
            // Never propagate: the message this is about has already been acknowledged to its sender.
            log.warn("Push chat notification failed for {}", notification.getMessageId(), ex);
        }
    }

    private void deliver(final ChatNotification notification) {
        final Trip trip = tripOf(notification.getTripId());
        final List<Person.Id> alerted = new ArrayList<>();
        final List<Person.Id> unreachable = new ArrayList<>();
        final Function<Person.Id, ChatNotifyPref.PushMode> modes = modesFor(notification);
        for (final Person.Id recipient : notification.getRecipients()) {
            if (!wantsPush(notification, modes.apply(recipient))) {
                continue;
            }
            final String dedupe = ChatNotification.dedupeKeyFor(notification.getMessageId(), recipient,
                    channel().name());
            // Built per recipient: each reads their own language (docs/i18n.md, ReaderLanguage).
            final PushSender.Report report = sender.sendAlert(recipient,
                    payloadFor(notification, trip, null, ReaderLanguage.of(recipient, trip)), dedupe);
            if (report.skipped() == null) {
                alerted.add(recipient);
            } else if (PushSender.SKIPPED_NO_DEVICES.equals(report.skipped())) {
                unreachable.add(recipient);
            }
        }
        if (notification.getReason() != ChatNotification.Reason.ALL_MESSAGES) {
            for (final Person.Id person : unreachable) {
                alertManagers(notification, trip, person, alerted, modes);
            }
        }
        if (notification.getReason() == ChatNotification.Reason.ALL_MESSAGES && isTripChannel(notification)) {
            silentRefresh(trip, notification, alerted);
        }
    }

    /**
     * A person with no phone is answered for by their family managers' phones (OnBehalf): every manager who
     * was not named themselves and has not just been alerted, under the manager's own per-channel choice,
     * with a dedupe key naming the child and copy that says whose mention it is. Not for ALL_MESSAGES: that
     * is a per-person choice (on by default for the person's own phone), and a manager gets it as themselves.
     */
    private void alertManagers(final ChatNotification notification, final Trip trip, final Person.Id personId,
            final List<Person.Id> alerted, final Function<Person.Id, ChatNotifyPref.PushMode> modes) {
        final Person person = DAO.getInstance().getPerson(personId, Cached.NO).orElse(null);
        if (person == null) {
            return;
        }
        for (final Person manager : org.paulsens.trip.chat.OnBehalf.managers(person)) {
            final Person.Id managerId = manager.getId();
            if (managerId == null || alerted.contains(managerId) || notification.getRecipients().contains(managerId)
                    || !wantsPush(notification, modes.apply(managerId))) {
                continue;
            }
            final String dedupe = ChatNotification.dedupeKeyFor(notification.getMessageId(), managerId,
                    org.paulsens.trip.chat.OnBehalf.route(channel().name(), personId));
            final PushPayload payload = payloadFor(notification, trip, person, ReaderLanguage.of(manager, trip));
            if (sender.sendAlert(managerId, payload, dedupe).skipped() == null) {
                alerted.add(managerId);
            }
        }
    }

    /**
     * The per-channel choice, read from the trip channel (photo threads have no preferences of their own).
     * An implicit member has no row and therefore holds the default ({@code ChatNotifyPref.DEFAULT_PUSH}), not
     * "off". A traveler with no row IS on the every-message notification (ChatNotifications walks the trip's
     * people too), so a missing row must keep reading as the default here.
     */
    private static boolean wantsPush(final ChatNotification notification, final ChatNotifyPref.PushMode mode) {
        if (mode == ChatNotifyPref.PushMode.OFF) {
            return false;
        }
        return notification.getReason() != ChatNotification.Reason.ALL_MESSAGES
                || mode == ChatNotifyPref.PushMode.ALL;
    }

    /**
     * Each person's choice for one notification. One that names most of the trip (every message, an announcement,
     * an @all mention) reads the channel's rows ONCE: asking for each row in turn was one round trip per traveler
     * per message. One that names a few people (a mention, a reply, a photo comment) asks for each of their rows,
     * rather than reading a large chat's whole list for two of them.
     */
    private static Function<Person.Id, ChatNotifyPref.PushMode> modesFor(final ChatNotification notification) {
        final ChatChannel.Id home = prefHome(notification);
        if (notification.getReason() != ChatNotification.Reason.ALL_MESSAGES
                && notification.getReason() != ChatNotification.Reason.ADMIN_ANNOUNCEMENT
                && notification.getRecipients().size() <= FEW_RECIPIENTS) {
            return recipient -> modeFor(home, recipient);
        }
        final Map<Person.Id, ChatNotifyPref.PushMode> stored = new HashMap<>();
        for (final ChatMembership row : DAO.getInstance().listChatMembers(home, Cached.NO)) {
            if (row.getPersonId() != null) {
                stored.put(row.getPersonId(), row.getNotify().getPushMode());
            }
        }
        return recipient -> stored.getOrDefault(recipient, ChatNotifyPref.DEFAULT_PUSH);
    }

    private static ChatNotifyPref.PushMode modeFor(final ChatChannel.Id home, final Person.Id recipient) {
        final Optional<ChatMembership> row = DAO.getInstance().getChatMembership(home, recipient, Cached.NO);
        return row.map(ChatMembership::getNotify).map(ChatNotifyPref::getPushMode)
                .orElse(ChatNotifyPref.DEFAULT_PUSH);
    }

    private static ChatChannel.Id prefHome(final ChatNotification notification) {
        final String tripId = notification.getTripId();
        if (notification.getChannelId().photoKeyOrNull() != null && tripId != null) {
            return ChatChannel.Id.forTrip(tripId);
        }
        return notification.getChannelId();
    }

    private static boolean isTripChannel(final ChatNotification notification) {
        return notification.getChannelId().tripIdOrNull() != null
                && notification.getChannelId().photoKeyOrNull() == null;
    }

    /**
     * Everyone on the trip who was not just alerted gets a coalesced background push, so the badge and the
     * unread state on a phone that nobody named still update without opening the app.
     */
    private void silentRefresh(final Trip trip, final ChatNotification notification,
            final List<Person.Id> alerted) {
        if (trip == null) {
            return;
        }
        for (final Person.Id person : ChatNotifications.everyoneIn(trip, notification.getAuthorId())) {
            if (!alerted.contains(person)) {
                sender.sendSilent(person);
            }
        }
    }

    PushPayload payloadFor(final ChatNotification notification, final Trip trip) {
        return payloadFor(notification, trip, null);
    }

    /** @param onBehalfOf the family member a manager is being told about; null for the person themselves */
    PushPayload payloadFor(final ChatNotification notification, final Trip trip, final Person onBehalfOf) {
        return payloadFor(notification, trip, onBehalfOf, Locale.ENGLISH);
    }

    /** @param locale the RECIPIENT's language: what the title's fallback, the subtitle and a content-free body use */
    PushPayload payloadFor(final ChatNotification notification, final Trip trip, final Person onBehalfOf,
            final Locale locale) {
        final String tripId = notification.getTripId();
        final String photoKey = notification.getChannelId().photoKeyOrNull();
        final boolean photo = photoKey != null;
        final String title = notification.getTripTitle() == null
                ? Text.forKindIn(locale, notification.getTripKind(), "push.chat.title") : notification.getTripTitle();
        final String link = photo ? PushLinks.photosLink(tripId) : PushLinks.chatLink(tripId);
        final String url = photo ? PushLinks.photoUrl(trip, tripId, photoKey, config)
                : PushLinks.chatUrl(trip, tripId, config);
        return PushPayload.alert(kindOf(notification), title, subtitleOf(notification, onBehalfOf, locale),
                        bodyOf(notification, locale), notification.getChannelId().getValue(), link, url)
                .withChat(notification.getChannelId().getValue(),
                        notification.getMessageId() == null ? null : notification.getMessageId().getValue())
                .withImage(notification.getImageUrl())
                .withIcon(PushLinks.iconFor(trip, config));
    }

    static String kindOf(final ChatNotification notification) {
        return switch (notification.getReason()) {
            case REPLY -> PushPayload.KIND_CHAT_REPLY;
            case PHOTO_COMMENT -> PushPayload.KIND_CHAT_PHOTO_COMMENT;
            case ADMIN_ANNOUNCEMENT -> PushPayload.KIND_CHAT_ANNOUNCEMENT;
            case ALL_MESSAGES -> PushPayload.KIND_CHAT_MESSAGE;
            default -> PushPayload.KIND_CHAT_MENTION;
        };
    }

    static String subtitleOf(final ChatNotification notification) {
        return subtitleOf(notification, null);
    }

    static String subtitleOf(final ChatNotification notification, final Person onBehalfOf) {
        return subtitleOf(notification, onBehalfOf, Locale.ENGLISH);
    }

    /**
     * Who did what to whom, as ONE sentence per case: "you" and a family member's name are different sentences
     * in most languages, not one sentence with a word swapped, so each has its own message.
     */
    static String subtitleOf(final ChatNotification notification, final Person onBehalfOf, final Locale locale) {
        final String author = notification.getAuthorName() == null ? Text.forLocale(locale, "common.someone")
                : notification.getAuthorName();
        final boolean self = onBehalfOf == null;
        final String whom = self ? null : org.paulsens.trip.chat.OnBehalf.nameOf(onBehalfOf);
        return switch (notification.getReason()) {
            case REPLY -> self ? Text.forLocale(locale, "push.chat.replySelf", author)
                    : Text.forLocale(locale, "push.chat.replyOther", author, whom);
            case PHOTO_COMMENT -> self ? Text.forLocale(locale, "push.chat.photoSelf", author)
                    : Text.forLocale(locale, "push.chat.photoOther", author, whom);
            case ADMIN_ANNOUNCEMENT -> self ? Text.forLocale(locale, "push.chat.announcement")
                    : Text.forLocale(locale, "push.chat.announcementFor", whom);
            case ALL_MESSAGES -> author;
            default -> self ? Text.forLocale(locale, "push.chat.mentionSelf", author)
                    : Text.forLocale(locale, "push.chat.mentionOther", author, whom);
        };
    }

    /**
     * The snippet, with its formatting markers removed (APNs and Web Push carry plain text); the content-free line
     * for a short-retention channel; a camera for a bare photo.
     */
    static String bodyOf(final ChatNotification notification) {
        return bodyOf(notification, Locale.ENGLISH);
    }

    static String bodyOf(final ChatNotification notification, final Locale locale) {
        if (notification.hasSnippet()) {
            return ChatMarkup.plain(notification.getSnippet());
        }
        return Text.forLocale(locale, notification.getImageUrl() != null ? "push.chat.photo" : "push.chat.openChat");
    }

    private static Trip tripOf(final String tripId) {
        if (tripId == null || tripId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getTrip(tripId, Cached.YES).orElse(null);
    }
}
