package org.paulsens.trip.chat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.ChatOnBehalf;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.action.MailCommands;
import org.paulsens.trip.action.OrgSet;
import org.paulsens.trip.action.PersonCommands;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.cache.CacheClient;
import org.paulsens.trip.cache.CacheKeys;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.content.NoticeStarters;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.TripWindow;
import org.paulsens.trip.i18n.ReaderLanguage;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.mail.EditableMail;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripKind;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatMembership;
import org.paulsens.trip.model.chat.ChatMessage;
import org.paulsens.trip.model.chat.ChatPage;
import org.paulsens.trip.model.chat.ChatVisibility;
import org.paulsens.trip.site.SiteUrls;
import org.paulsens.trip.util.EmailAddresses;
import software.amazon.awssdk.services.ses.model.SendEmailResponse;

/**
 * Works out who is owed a digest and sends it.
 *
 * <p>Two conditions, both required, both checked per person per run: they <b>want it</b> (the daily summary is on
 * by default since 2026-12-16, the owner's call, so only someone who turned it off is skipped), and they
 * <b>have something to receive</b>. An empty digest is never sent — "here is your nothing" is the fastest way to
 * make someone turn off a thing they asked for. A third, quieter condition: they must have a usable email address.
 */
@Slf4j
public class ChatDigestSender {

    private static final int MAX_MESSAGES_PER_DIGEST = 50;
    /**
     * Nothing older than this is ever summarised, whatever the cursor and watermark say (or fail to say).
     * Matches the cache TTL those two live under, so the worst case is a week of catch-up, never the archive.
     */
    private static final Duration MAX_LOOKBACK = Duration.ofDays(7);
    /** How far back to look for trips whose chat may still be open; isArchived makes the real decision. */
    private static final Duration CLOSED_TRIP_LOOKBACK = Duration.ofDays(400);

    private final DAO dao;
    private final CacheClient cacheClient;
    private final MailCommands mail;
    private final ConfigCommands config;

    public ChatDigestSender() {
        this(DAO.getInstance(), DAO.getInstance().getCacheClient(), new MailCommands(), new ConfigCommands());
    }

    public ChatDigestSender(
            final DAO dao,
            final CacheClient cacheClient,
            final MailCommands mail,
            final ConfigCommands config) {
        this.dao = dao;
        this.cacheClient = cacheClient;
        this.mail = mail;
        this.config = config;
    }

    /** One person owed a digest, with everything needed to send it. */
    public record Candidate(
            ChatChannel channel, Trip trip, Person.Id personId, ChatMembership member, ChatPage page) {

        /** Stable per (run, person, channel) so progress can be recorded before the send is attempted. */
        public String progressField() {
            return channel.getId().getValue() + "|" + personId.getValue();
        }
    }

    /**
     * Everyone owed a digest right now, across every trip.
     *
     * <p>Computed fresh on each attempt rather than snapshotted at the start of a run: a retry half an hour later
     * should reflect what is true then, and the progress hash — not this list — is what prevents a double send.
     */
    public List<Candidate> candidates(final Instant now) {
        final List<Candidate> out = new ArrayList<>();
        // Trips that have ENDED still have open chats: a chat stays writable until archiveAfterTripEndDays, which
        // defaults to 90. Asking only for currently-active trips stopped every digest the day a trip ended, which
        // is exactly when people are still talking about it. So look back far enough to cover any archive setting
        // and let isArchived decide per channel -- that is the setting that actually closes a chat.
        final LocalDateTime cutoff = LocalDateTime.ofInstant(now.minus(CLOSED_TRIP_LOOKBACK), ZoneOffset.UTC);
        // Every organization, under the scheduler's own authority: no person's request is behind a digest run.
        final OrgSet everyOrg = OrgSet.background();
        for (final Trip trip : dao.listTrips(everyOrg, TripWindow.active(cutoff), Cached.NO)) {
            collectForTrip(out, trip, now);
        }
        return out;
    }

    private void collectForTrip(final List<Candidate> out, final Trip trip, final Instant now) {
        if (!trip.getChatEnabled()) {
            return;
        }
        final ChatChannel channel = dao.getChatChannel(ChatChannel.Id.forTrip(trip.getId()), Cached.NO).orElse(null);
        if (channel == null || !digestAllowed(channel)) {
            return;
        }
        // A closed chat is read-only and finished; summarising it daily forever would be mail nobody can act on.
        if (ChatVisibility.isArchived(channel, trip, now)) {
            return;
        }
        final List<ChatMembership> rows = dao.listChatMembers(channel.getId(), Cached.NO);
        for (final ChatMembership member : rows) {
            collectForMember(out, channel, trip, member, now);
        }
        for (final ChatMembership member : rowless(trip, channel, rows)) {
            collectForMember(out, channel, trip, member, now);
        }
    }

    /**
     * The trip's travelers with no membership row, each as the row they would have: JOINED with the default
     * preferences (the digest on since 2026-12-16) and no join date, which reads history as an implicit member
     * does. Nothing is written: the watermark that keeps a digest from repeating lives in the cache.
     */
    private static List<ChatMembership> rowless(final Trip trip, final ChatChannel channel,
            final List<ChatMembership> rows) {
        return ChatNotifications.rowlessTravelers(trip, rows).stream()
                .map(id -> ChatMembership.joining(channel.getId(), id, null)).toList();
    }

    private void collectForMember(
            final List<Candidate> out,
            final ChatChannel channel,
            final Trip trip,
            final ChatMembership member,
            final Instant now) {
        if (!wantsDigest(member)) {
            return;
        }
        final ChatMessage.Id floor = digestFloor(channel, member, now);
        final ChatPage page = dao.getChatMessagesSince(
                channel.getId(), floor, MAX_MESSAGES_PER_DIGEST, member, channel, trip, now, Cached.NO);
        // Tombstones do not count as news. They stay visible in the app on purpose -- a client holding the message
        // must be told it was withdrawn -- but "1 new message" that turns out to be "Message removed" is a mail
        // nobody wanted, and a digest of nothing but removals is worse.
        if (newsIn(page).isEmpty()) {
            return;
        }
        out.add(new Candidate(channel, trip, member.getPersonId(), member, page));
    }

    /** The messages worth summarising: visible, and not withdrawn. */
    static List<ChatMessage> newsIn(final ChatPage page) {
        return page.getMessages().stream().filter(m -> m.getDeletedAt() == null).toList();
    }

    /**
     * A channel that keeps nothing durable gets no digest at all.
     *
     * <p>Not "an empty digest" — off. Mailing content out of a channel set to forget it immediately would defeat the
     * retention choice outright, and the mail would arrive describing messages nobody can go back and read.
     */
    static boolean digestAllowed(final ChatChannel channel) {
        final Long retention = channel.getSettings().getRetentionSeconds();
        return retention == null || retention > 0L;
    }

    /**
     * The digest defaults on (2026-12-16; before, it was an opt-in): a row that stores no choice, and a traveler with
     * no row at all ({@link #rowless}), get it. A family manager reading through whole-family access, with no row
     * and not on the roster, is not walked.
     *
     * <p>An unusable address counts as opted out. Without this the run would attempt a send per person per day
     * for someone whose email field holds a bare name, and the retry protocol would keep re-attempting it.
     *
     * <p>A member with no address of their own is summarized to their family managers only on a CHOSEN digest
     * ({@code ChatNotifyPref.digestChosen}: the box ticked when registering them, or a switch). Nothing a manager
     * can reach turns a member's digest off (every switch writes the signed-in person's own row), so neither a
     * traveler with no row ({@link #rowless}) nor a row the system wrote with the defaults (a roster backfill, an
     * added member) mails the managers.
     */
    private boolean wantsDigest(final ChatMembership member) {
        if (member.getState() == ChatMembership.MemberState.LEFT
                || member.getState() == ChatMembership.MemberState.REMOVED) {
            return false;
        }
        if (!member.getNotify().isDailyDigest()) {
            return false;
        }
        // this.dao, not DAO.getInstance(): the injected one is what the tests substitute. A person with no
        // address of their own still gets a digest when a family manager can be mailed for them (OnBehalf),
        // but only a chosen one: the daily-digest box ticked by the parent registering the child.
        final boolean chosen = member.getNotify().isDigestChosen();
        return dao.getPerson(member.getPersonId(), Cached.NO)
                .filter(person -> EmailAddresses.isValid(person.getEmail())
                        || (chosen && !OnBehalf.mailableManagers(person).isEmpty()))
                .isPresent();
    }

    /**
     * The later of what they have read and what they have already been told about.
     *
     * <p>Taking only the read cursor would repeat yesterday's digest to anyone who never opened the chat; taking only
     * the watermark would re-summarise messages they have since read in the app.
     */
    private ChatMessage.Id digestFloor(
            final ChatChannel channel, final ChatMembership member, final Instant now) {
        final ChatMessage.Id cursor = dao.getChatCursor(channel.getId(), member.getPersonId(), Cached.NO).orElse(null);
        final ChatMessage.Id watermark = watermark(channel, member.getPersonId());
        // A hard floor, always applied. The watermark lives in the cache under a 7-day TTL and a cursor exists only
        // for someone who has read, so "no floor at all" is not exotic -- it is what a quiet week, a cache flush or
        // a brand-new member produces.
        // And a null floor is not "since yesterday": the query is an ASCENDING range with no lower bound, so it
        // returns the OLDEST messages in the channel. Someone would have received a digest of the trip's opening
        // conversation, months late, presented as new.
        final ChatMessage.Id lookback = ChatMessage.Id.of(now.minus(MAX_LOOKBACK).toEpochMilli());
        return latest(latest(cursor, watermark), lookback);
    }

    /** The later of two floors; nulls lose. */
    private static ChatMessage.Id latest(final ChatMessage.Id a, final ChatMessage.Id b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) >= 0 ? a : b;
    }

    private ChatMessage.Id watermark(final ChatChannel channel, final Person.Id personId) {
        return cacheClient.getValue(CacheKeys.chatDigestWatermarkKey(
                        channel.getId().getValue(), personId.getValue()))
                .map(ChatMessage.Id::from)
                .orElse(null);
    }

    /**
     * Sends one person's digest.
     *
     * @return true when it was sent (or there was nothing worth sending); false when it failed and should be retried
     */
    public boolean send(final Candidate candidate) {
        try {
            return deliver(candidate);
        } catch (final RuntimeException ex) {
            log.warn("Chat digest failed for {}", candidate.personId(), ex);
            return false;
        }
    }

    private boolean deliver(final Candidate candidate) {
        final Person person = dao.getPerson(candidate.personId(), Cached.NO).orElse(null);
        if (person == null) {
            return true;
        }
        final String own = mail.formatEmail(person);
        // Their own address, else every mailable family manager at once, told whose digest it is.
        final Person onBehalfOf = own == null ? person : null;
        final String to = own != null ? own : managerAddresses(person);
        if (to == null) {
            // Nothing to retry: they have no usable address and nobody to answer for them. Treat as done so
            // the run can finish.
            log.debug("Skipping chat digest for {}: no usable email address", candidate.personId());
            return true;
        }
        final Locale locale = ReaderLanguage.of(readerOf(person, onBehalfOf), candidate.trip());
        final EditableMail.Words words = digestWords(candidate, onBehalfOf, locale);
        if (words.body() == null) {
            return false;
        }
        // AWAITED, deliberately -- send() blocks until SES answers. Fire-and-forget reported success the moment
        // the request was handed to the SDK, so an SES rejection was recorded as a sent digest and that person
        // simply never heard from us -- and worse, the watermark below advanced anyway, so the retry found
        // nothing left to send and the day's summary was lost outright rather than retried. MailCommands maps a
        // failed send to a null response, and its client-level apiCallTimeout bounds a hung request, which
        // matters here: this runs on the single scheduler thread, so one hang would stall every remaining
        // recipient behind it.
        // System, not an empty actor: nobody asked for this send, the scheduler did. An unknown actor would
        // read as "we lost track of who did this"; System is an answer.
        final SendEmailResponse response = mail.send(from(candidate), to, null, replyTo(candidate), words.subject(),
                words.body(), AuditActor.system());
        if (response == null) {
            return false;
        }
        // Only after a confirmed send: the watermark is what stops tomorrow repeating today.
        advanceWatermark(candidate);
        return true;
    }

    /** The mailable managers' formatted addresses, comma-joined for one send; null when there are none. */
    private String managerAddresses(final Person person) {
        final List<String> addresses = new ArrayList<>();
        for (final Person manager : OnBehalf.mailableManagers(person)) {
            final String formatted = mail.formatEmail(manager);
            if (formatted != null) {
                addresses.add(formatted);
            }
        }
        return addresses.isEmpty() ? null : String.join(",", addresses);
    }

    /**
     * Whose language the digest is written in: the person's own, or, when it goes to their family managers in
     * one send, the first manager's (the family's creator leads that list). One mail has one language.
     */
    private static Person readerOf(final Person person, final Person onBehalfOf) {
        if (onBehalfOf == null) {
            return person;
        }
        final List<Person> managers = OnBehalf.mailableManagers(person);
        return managers.isEmpty() ? person : managers.get(0);
    }

    /**
     * The digest's words: the trip organization's, when it reworded the summary email
     * ({@code docs/content-templates.md}, "Notices and chat mail"), else the built-in template; both are filled
     * with the same values, the sentences and the day's messages already in the reader's language.
     */
    private EditableMail.Words digestWords(final Candidate candidate, final Person onBehalfOf, final Locale locale) {
        final Map<String, Object> values = digestValues(candidate, onBehalfOf, locale);
        final String subject = onBehalfOf == null
                ? Text.forLocale(locale, "mail.digest.subjectSelf", tripTitle(candidate, locale))
                : Text.forLocale(locale, "mail.digest.subjectOther", tripTitle(candidate, locale),
                        EmailChatNotifier.nameOf(onBehalfOf, locale));
        values.put("subjectLine", subject);
        final Trip trip = candidate.trip();
        return EditableMail.of(NoticeStarters.CHAT_DIGEST_ID, trip == null ? null : trip.getOrgId(), locale, values,
                () -> new EditableMail.Words(subject, MailTemplates.render("chat-digest", values)));
    }

    /** The words, already in the reader's language: the template holds structure only. */
    private Map<String, Object> digestValues(final Candidate candidate, final Person onBehalfOf,
            final Locale locale) {
        final String url = chatUrl(candidate);
        final String title = tripTitle(candidate, locale);
        final Map<String, Object> values = new LinkedHashMap<>();
        values.put("lead", onBehalfOf == null ? MailTemplates.html(locale, "mail.digest.leadSelf", url, title)
                : MailTemplates.html(locale, "mail.digest.leadOther", url, title,
                        EmailChatNotifier.nameOf(onBehalfOf, locale)));
        values.put("chatUrl", url);
        // The count people see must match what the body lists: tombstones are in the page but are not news.
        values.put("countLine", Text.forLocale(locale, "mail.digest.count", newsIn(candidate.page()).size()));
        values.put("messageBlock", messageBlock(candidate, locale));
        values.put("linkLabel", Text.forLocale(locale, "mail.chat.openChat"));
        final TripKind kind = kindOf(candidate);
        values.put("footerNote", onBehalfOf == null ? Text.forKindIn(locale, kind, "mail.digest.footerSelf")
                : Text.forKindIn(locale, kind, "mail.digest.footerOther",
                        EmailChatNotifier.nameOf(onBehalfOf, locale)));
        return values;
    }

    /**
     * The message list as HTML, escaped field by field.
     *
     * <p>Built here rather than looped in the template because this is where escaping happens, and because a
     * short-retention channel must produce a count-only digest: the body text would otherwise outlive the retention
     * policy inside people's inboxes.
     */
    private MailTemplates.Raw messageBlock(final Candidate candidate, final Locale locale) {
        if (!ChatNotifications.includeContent(candidate.channel())) {
            return new MailTemplates.Raw("<p style=\"color:#666;\">"
                    + MailTemplates.escape(Text.forLocale(locale, "mail.digest.contentWithheld")) + "</p>");
        }
        final PersonCommands people = PersonCommands.getPersonCommands();
        final StringBuilder html = new StringBuilder("<div>");
        for (final ChatMessage message : newsIn(candidate.page())) {
            appendMessage(html, message, people, locale);
        }
        return new MailTemplates.Raw(html.append("</div>").toString());
    }

    private void appendMessage(final StringBuilder html, final ChatMessage message, final PersonCommands people,
            final Locale locale) {
        final String author = authorName(message, people, locale);
        final String body = message.isDeleted()
                // Not "by an administrator": authors can remove their own too, so that would often be untrue.
                ? "<i>" + MailTemplates.escape(Text.forLocale(locale, "mail.digest.messageRemoved")) + "</i>"
                : ChatBodyHtml.html(ChatNotifications.snippet(message.getBody()));
        html.append("<p style=\"margin:0.5rem 0;\"><b>")
                .append(MailTemplates.escape(author))
                .append("</b><br />")
                .append(body)
                .append("</p>");
    }

    private String authorName(final ChatMessage message, final PersonCommands people, final Locale locale) {
        if (message.getAuthorId() == null) {
            return Text.forLocale(locale, "mail.digest.systemAuthor");
        }
        final String author = ChatOnBehalf.displayNameOrId(people, message.getAuthorId().getValue());
        if (message.getOnBehalfOfId() == null) {
            return author;
        }
        // The byline ChatOnBehalf.JOINER composes elsewhere, as one whole message so its word order can change.
        return Text.forLocale(locale, "mail.digest.authorOnBehalf", author,
                ChatOnBehalf.displayNameOrId(people, message.getOnBehalfOfId().getValue()));
    }

    /**
     * Records how far this digest went, so tomorrow's starts after it.
     *
     * <p>Written after the send rather than before: if it were written first and the send then failed, the retry
     * would skip the very messages it was meant to deliver.
     */
    private void advanceWatermark(final Candidate candidate) {
        final Optional<ChatMessage> newest = candidate.page().getMessages().stream()
                .max(java.util.Comparator.comparing(ChatMessage::getId));
        newest.ifPresent(message -> cacheClient.putValue(
                CacheKeys.chatDigestWatermarkKey(
                        candidate.channel().getId().getValue(), candidate.personId().getValue()),
                message.getId().getValue(),
                CacheKeys.GC_TTL));
    }

    private String tripTitle(final Candidate candidate, final Locale locale) {
        final Trip trip = candidate.trip();
        return trip == null || trip.getTitle() == null
                ? Text.forKindIn(locale, kindOf(candidate), "mail.chat.untitledTrip") : trip.getTitle();
    }

    /** The kind the digest is worded for ({@code docs/i18n.md}, "A trip's kind"); none when the trip is gone. */
    private static TripKind kindOf(final Candidate candidate) {
        return candidate.trip() == null ? null : candidate.trip().getKind();
    }

    /** The link's site comes from the digest TRIP's organization (its own site when it has one), never a host. */
    private String chatUrl(final Candidate candidate) {
        final String tripId = candidate.channel().getTripId();
        return SiteUrls.baseUrlForTrip(candidate.trip(), KnownSettings.CHAT_MAIL_BASE_URL, config)
                + "/trip/chat.jsf?trip=" + (tripId == null ? "" : tripId);
    }

    /** Per message: in org mode the From is the trip's organization's sending address (the site's for none). */
    private String from(final Candidate candidate) {
        return new org.paulsens.trip.action.MailAddressCommands(config)
                .tripFrom(KnownSettings.CHAT_MAIL_FROM, candidate == null ? null : candidate.trip());
    }

    /** Per candidate: in org mode the Reply-To is the digest trip's owning-org contact email. */
    private String replyTo(final Candidate candidate) {
        return new org.paulsens.trip.action.MailAddressCommands(config)
                .replyTo(KnownSettings.CHAT_MAIL_REPLY_TO, candidate == null ? null : candidate.trip());
    }
}
