package org.paulsens.trip.action;

import jakarta.faces.context.FacesContext;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.Audit;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.audit.AuditEventBuilder;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditOutcome;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatInvite;
import org.paulsens.trip.model.chat.ChatMembership;

/**
 * The two ways a membership row comes into being for someone who is not simply on the trip's roster: redeeming
 * an invite link, and posting for the first time. One class so both write the same row shape, the same reverse
 * index row and the same audit record.
 *
 * <p>Why this exists (2026-09-20): a family member of a roster person, a {@code tripView} holder and a site
 * admin all participate through {@code ChatCommands.isTripMember} with NO row at all, because an absent row
 * means JOINED. Everything that answers "who is in this chat" walks the trip roster unioned with explicit
 * JOINED rows -- the admin roster table, the {@code @all} audience, the daily digest, the mention list -- so
 * those people were invisible in every one of them, and redeeming an invite was a silent no-op that counted no
 * use. The row this class writes for them is bookkeeping, NOT a grant: their access still comes from
 * {@code isTripMember}, and the locked rule that only a GUEST-marked row admits anybody is untouched.
 *
 * <p>Since 2026-10-21 it also owns the ways a LEFT row comes back without a click: a trip member OPENING the
 * chat ({@link #viewDenial}), and since 2026-12-08 a trip save adding them back to the roster
 * ({@link #byTripReAdd}).
 *
 * <p>Its own class rather than more of {@link ChatCommands}, which is at its checkstyle length limit.
 */
@Slf4j
final class ChatJoin {

    /**
     * The {@code leftReason} a trip save writes when it drops someone ({@code ChatCommands.leaveOnTripRemoval}),
     * and the only LEFT row {@link #byTripReAdd} reverses. Also the audit line's point: it reads apart from "self".
     */
    static final String TRIP_REMOVAL = "removed from the trip";

    private ChatJoin() {
    }

    /**
     * The {@code joinedAt} floor for someone who has been in the channel implicitly: the channel's own creation,
     * which is what {@code ChatCommands.materialize} uses. Writing {@code now} instead would hide every earlier
     * message from them the moment the row appeared, on a channel whose history they could already read.
     */
    static Instant floor(final ChatChannel channel, final Instant now) {
        final Instant created = channel == null ? null : channel.getCreated();
        return created == null ? now : created;
    }

    /**
     * The {@code joinedAt} of the membership row a READ may create, so the read cursor has a durable home
     * ({@code ChatDAO.saveCursor}), or null when reading must create none and the cursor stays in the cache alone
     * (owner, 2026-12-26). A row is written only where it changes nothing but the cursor, and the settings page's
     * roster table, which lists stored rows, gaining a line for a roster member who has read:
     *
     * <ul>
     *   <li>for someone on the trip's roster, the row {@code ChatCommands.backfillRoster} would write. A family
     *       member, a {@code tripView} holder or a site admin who only READS gets none: a row puts them on the
     *       roster, in {@code @all}, the digest and the mention list, which only posting does ({@link #byPosting});
     *   <li>while the channel shows its full history. With that off, {@code joinedAt} is how far back a reader
     *       sees and no row means nothing at all ({@code ChatVisibility}), so a row floored at the channel's
     *       creation, written because a client posted a read receipt, would hand a newcomer the whole history.
     * </ul>
     */
    static Instant byReading(final ChatChannel channel, final Trip trip, final Person.Id reader, final Instant now) {
        final boolean onRoster = trip != null && reader != null && trip.getPeople().contains(reader);
        final boolean fullHistory = channel.getSettings() == null || channel.getSettings().isFullHistoryForNewMembers();
        return onRoster && fullHistory ? floor(channel, now) : null;
    }

    /**
     * The tail of {@code ChatCommands.redeemInvite}, after the token, expiry, archive and REMOVED refusals.
     *
     * @param participant whether this person already has standing without the link ({@code isTripMember}) -- if
     *                    so the row is NOT guest-marked, because a link must not outlive the family membership
     *                    or privilege it was clicked with.
     * @return the status token the redeem page renders: {@code ok}, {@code error}, or {@code invalid} when the
     *         link was revoked while this redemption was in flight.
     */
    static String redeem(final ChatChannel channel, final Person.Id me, final ChatMembership existing,
            final boolean participant, final ChatInvite invite, final Instant now, final AuditActor actor) {
        final DAO dao = DAO.getInstance();
        if (existing != null && existing.isJoined() && (existing.isGuest() || participant)) {
            // Already in, by a row that says so: idempotent, and no use counted for a join that did not happen.
            // The reverse-row rewrite is the self-heal for a write lost below on an earlier click.
            dao.addGuestChatChannel(me, channel.getId());
            return "ok";
        }
        final AuditActor who = actor == null ? AuditActor.current() : actor;
        // The use is counted FIRST, by a write that only succeeds while the link still exists: a link revoked
        // since redeemInvite read it is refused here, before anybody has been let in through it (and the count
        // can no longer write a revoked link back). Counting last made the count the one write nothing checked.
        if (!dao.recordChatInviteUse(invite)) {
            return revoked(who, channel, invite.getSelector());
        }
        final ChatMembership row = admission(channel, me, existing, participant, invite.getSelector(), now, who);
        // Then the membership row, then the reverse row: losing the reverse row only hides the chat from that
        // person's own list, and a membership row that fails to save leaves a use counted for nobody (the count
        // is informational); re-clicking heals both.
        if (!dao.saveChatMembership(row)) {
            return "error";
        }
        dao.addGuestChatChannel(me, channel.getId());
        audit(who, channel, joinMessage(existing, participant, invite.getSelector()));
        return "ok";
    }

    /** The same answer and the same kind of record as any other dead link: {@code invalid}, audited as a failure. */
    private static String revoked(final AuditActor who, final ChatChannel channel, final String selector) {
        Audit.log(Audit.builder(AuditAction.CHAT_JOIN, AuditOutcome.FAILURE)
                .actor(who)
                .target(AuditEventBuilder.TARGET_CHAT_CHANNEL, channel.getId().getValue())
                .message("denied: invite " + selector + " was revoked while it was being redeemed")
                .build());
        return "invalid";
    }

    /**
     * A plain JOINED row for someone posting who has none, so the rosters can see them. Roster members are
     * skipped: they are already in every one of those lists through the trip itself, and a row for them, with
     * its audit record, would be noise an administrator has to read past (theirs comes unaudited, from a
     * preference, an approval or {@link #byReading}). Never throws and never reports failure -- the message it
     * follows is already durable, and a lost row is repaired by their next post.
     */
    static void byPosting(final ChatChannel channel, final Person.Id author, final Trip trip,
            final Instant now, final AuditActor actor) {
        if (trip == null || author == null || trip.getPeople().contains(author)) {
            return;
        }
        try {
            final DAO dao = DAO.getInstance();
            if (!dao.saveChatMembership(ChatMembership.joining(channel.getId(), author, floor(channel, now)))) {
                // The id, not getValue(): a save only refuses when a key is null, which is when it would NPE.
                log.warn("Chat membership row for {} posting in {} was not written", author, channel.getId());
                return;
            }
            dao.addGuestChatChannel(author, channel.getId());
            audit(actor == null ? AuditActor.current() : actor, channel, "joined by posting");
        } catch (final RuntimeException ex) {
            log.warn("Could not record {} joining a chat by posting", author, ex);
        }
    }

    /**
     * The read gate for an actual OPEN -- the phone's feed, the chat page's GET -- as opposed to the digest, the
     * export, the roster and the notification fan-out, which ask {@code ChatCommands.readDenial} and must never
     * change anyone's standing. The one difference: a trip member whose row says LEFT is put back and let in.
     *
     * <p>Coming off a trip marks the row LEFT ({@code ChatCommands.leaveOnTripRemoval}), and being added back to
     * the trip never un-marked it, so a re-added traveler opened the chat to a blank thread and "You left this
     * chat" (2026-10-21: removed in August, re-approved in September, nothing loaded on the phone in October).
     * Someone who left on purpose is treated the same, because opening the chat again IS asking to be back in;
     * Leave still works, since every client stops polling once it has left. A LEFT guest keeps the Rejoin button
     * (no roster standing, the refusal {@code rejoin} gives too), and REMOVED is never reversed here.
     *
     * @return the wire denial code, or {@code null} when they may read, including right after being put back.
     */
    static String viewDenial(final ChatCommands chat, final ChatChannel channel, final Person.Id me) {
        final String denial = chat.readDenial(channel, me);
        if (!"LEFT_CHANNEL".equals(denial) || !chat.isTripMember(channel.getTripId(), me)) {
            return denial;
        }
        final ChatMembership left = DAO.getInstance().getChatMembership(channel.getId(), me, Cached.NO).orElse(null);
        return left != null && byOpening(channel, left, Instant.now(), AuditActor.current()) ? null : denial;
    }

    /**
     * {@code ChatCommands.membershipStateForTrip} for the chat page's open, after the open has had its effect
     * ({@link #viewDenial}), so the page draws the conversation instead of a "You are not in this chat" notice.
     * Only on the GET that opens the page: initPage re-runs on every postback and the Leave button is one, so
     * running this on a postback would undo the leave in the same request.
     */
    static String pageState(final ChatCommands chat, final String tripId, final Person.Id personId) {
        final String state = chat.membershipStateForTrip(tripId, personId);
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (!"LEFT".equals(state) || (ctx != null && ctx.isPostback())) {
            return state;
        }
        final ChatChannel channel = chat.getChannel(tripId);
        return channel != null && viewDenial(chat, channel, personId) == null ? "JOINED" : state;
    }

    /** The write behind {@link #viewDenial}: the LEFT row back to JOINED with its first joinedAt kept, audited. */
    private static boolean byOpening(final ChatChannel channel, final ChatMembership left, final Instant now,
            final AuditActor actor) {
        final AuditActor who = actor == null ? AuditActor.current() : actor;
        if (!DAO.getInstance().saveChatMembership(left.withRejoined(now, who.id()))) {
            return false;
        }
        // The reason is the audit line's point: "removed from the trip" reads apart from "self".
        audit(who, channel, "put back by opening the chat after leaving on " + left.getLeftAt()
                + (left.getLeftReason() == null ? "" : " (" + left.getLeftReason() + ")"));
        return true;
    }

    /**
     * Puts people back in the chat when a trip save adds them back to the roster: the other half of
     * {@code ChatCommands.leaveOnTripRemoval}. Only a row that save marked ({@link #TRIP_REMOVAL}) is reversed;
     * an administrator's REMOVED never is, and neither is a Leave the person chose while still on the trip.
     *
     * <p>Why (2026-12-08): opening the chat already puts such a person back ({@link #viewDenial}), but until
     * they did, the {@code @all} audience, mention mail, push and the digest all skipped them, because those
     * read the row as it is. A registration flipped Confirmed to Pending and straight back to Confirmed missed a
     * trip-wide {@code @all} that way, an hour after being approved.
     *
     * <p>Never throws: the trip save that added them has already succeeded, and opening the chat still heals a
     * row this fails to write.
     */
    static void byTripReAdd(final String tripId, final List<Person.Id> added, final Instant now,
            final AuditActor actor) {
        if (tripId == null || added == null || added.isEmpty()) {
            return;
        }
        final AuditActor who = actor == null ? AuditActor.current() : actor;
        try {
            final ChatChannel channel = ChatCommands.getChatCommands().getChannel(tripId);
            if (channel == null) {
                return;
            }
            for (final Person.Id person : added) {
                putBackAfterTripRemoval(channel, person, now, who);
            }
        } catch (final RuntimeException ex) {
            log.warn("Could not put people back in the chat for trip {} after a re-add", tripId, ex);
        }
    }

    private static void putBackAfterTripRemoval(final ChatChannel channel, final Person.Id person,
            final Instant now, final AuditActor who) {
        try {
            final ChatMembership left = DAO.getInstance().getChatMembership(channel.getId(), person, Cached.NO)
                    .orElse(null);
            if (left == null || left.getState() != ChatMembership.MemberState.LEFT
                    || !TRIP_REMOVAL.equals(left.getLeftReason())) {
                return;
            }
            if (DAO.getInstance().saveChatMembership(left.withRejoined(now, who.id()))) {
                // The actor is whoever saved the trip, so the person put back is named in the message.
                audit(who, channel, "person=" + person.getValue() + " put back on being added to the trip again"
                        + " after leaving on " + left.getLeftAt() + " (" + TRIP_REMOVAL + ")");
            }
        } catch (final RuntimeException ex) {
            log.warn("Could not put {} back in the chat {} after a trip re-add", person, channel.getId(), ex);
        }
    }

    /** The row a redemption writes: guest-marked only for someone with no standing of their own. */
    private static ChatMembership admission(final ChatChannel channel, final Person.Id me,
            final ChatMembership existing, final boolean participant, final String selector,
            final Instant now, final AuditActor who) {
        if (existing == null) {
            return participant
                    ? ChatMembership.joining(channel.getId(), me, floor(channel, now))
                            .withProvenance(false, selector)
                    : ChatMembership.guestJoining(channel.getId(), me, now, selector);
        }
        // A LEFT row (a guest who left, or someone taken off the roster) comes back with joinedAt untouched --
        // it is the first join and the history floor, and rewriting it would hide their own earlier messages.
        final ChatMembership base = existing.isJoined() ? existing : existing.withRejoined(now, who.id());
        return base.withProvenance(!participant, selector);
    }

    private static String joinMessage(final ChatMembership existing, final boolean participant,
            final String selector) {
        final String how = participant ? "joined via invite " : "joined as guest via invite ";
        if (existing != null && existing.getLeftAt() != null) {
            return "re-" + how + selector + " after leaving on " + existing.getLeftAt();
        }
        return how + selector;
    }

    private static void audit(final AuditActor who, final ChatChannel channel, final String message) {
        Audit.log(Audit.builder(AuditAction.CHAT_JOIN, AuditOutcome.SUCCESS)
                .actor(who)
                .target(AuditEventBuilder.TARGET_CHAT_CHANNEL, channel.getId().getValue())
                .message(message)
                .build());
    }
}
