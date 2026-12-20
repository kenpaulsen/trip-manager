package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.text.ListFormat;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Language;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.chat.ChatChannel;
import org.paulsens.trip.model.chat.ChatNotifyPref;
import org.paulsens.trip.push.PushDevices;
import org.paulsens.trip.util.EmailAddresses;

/**
 * The "My email" page ({@code account/email.xhtml}): one place that answers "what email do I get, and where do my
 * alerts go?" for the signed-in person.
 *
 * <p>It stores nothing of its own. Every switch it shows already exists elsewhere (a trip chat's settings, the
 * profile's alerts) and is written through the same method that page uses, so the two can never disagree. The
 * email address itself is never changed here: it is also the sign-in, so the page files a support request for an
 * admin instead ({@link SupportChatCommands#fileEmailChangeRequest}, the owner's decision of 2026-12-16).
 */
@Named("myEmail")
@ApplicationScoped
public class MyEmailCommands {

    /** One trip chat's three choices, as the page shows them. Built per request; never held in a view. */
    public record ChatRow(String tripId, String title, boolean mention, boolean digest, String pushMode) {
    }

    private static final Comparator<ChatRow> STABLE_ORDER = Comparator
            .comparing((final ChatRow row) -> row.title() == null ? "" : row.title(), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(ChatRow::tripId, Comparator.nullsLast(Comparator.naturalOrder()));

    /** A family member with no address of their own, and who gets their email instead. Per request only. */
    public record FamilyLine(String name, List<String> mailedTo) {
    }

    private ChatCommands chat() {
        return ChatCommands.getChatCommands();
    }

    /** Whether mail can reach this person at all: a usable address of their own. */
    public boolean hasUsableAddress(final Person person) {
        return person != null && EmailAddresses.isValid(person.getEmail());
    }

    /**
     * The trip chats this person is in, each with its current choices. A member with no stored row reads the
     * defaults, exactly as the chat's own settings dialog does ({@code ChatCommands.notifyPrefFor}).
     */
    public List<ChatRow> chats(final Person.Id me) {
        if (me == null) {
            return List.of();
        }
        // A STABLE order (title, then trip id), not the chat list's most-recent-activity one: the page's switches
        // bind into their rows, and a row that moved between render and click (someone posted in another chat)
        // would decode a press into the wrong chat and silently drop it.
        return chat().myChats(me).stream()
                .filter(summary -> summary.channel().getKind() == ChatChannel.Kind.TRIP)
                .map(summary -> rowFor(summary.channel().getTripId(), summary.tripTitle(), me))
                .sorted(STABLE_ORDER)
                .toList();
    }

    /** The trip ids of {@code rows}, in order: the scalar key list the page freezes in its view. */
    public List<String> tripIdsOf(final List<ChatRow> rows) {
        return rows.stream().map(ChatRow::tripId).toList();
    }

    /**
     * This person's chat rows in the FROZEN order of {@code tripIds} (docs/page-state-and-identity.md, "Frozen key
     * list"): the page's switches bind into their rows and decode by position, so a postback must see the rows the
     * render produced, whatever chat started or was renamed since. A chat that vanished is skipped, not shifted;
     * a chat that appeared waits for the next page load.
     */
    public List<ChatRow> chatsForFrozenIds(final Person.Id me, final List<String> tripIds) {
        if (tripIds == null) {
            return chats(me);
        }
        final Map<String, ChatRow> byTrip = new HashMap<>();
        for (final ChatRow row : chats(me)) {
            byTrip.put(row.tripId(), row);
        }
        return tripIds.stream().map(byTrip::get).filter(Objects::nonNull).toList();
    }

    private ChatRow rowFor(final String tripId, final String title, final Person.Id me) {
        final ChatNotifyPref pref = chat().notifyPrefFor(tripId, me);
        return new ChatRow(tripId, title, pref.isMentionEmail(), pref.isDailyDigest(), pref.getPushMode().name());
    }

    /** The saved language's own name ("Español"), or null when none is saved and the browser's language is used. */
    public String languageName(final String tag) {
        return Language.forTag(tag).map(Language::getDisplayName).orElse(null);
    }

    /**
     * Turns "email me when I am named" on or off for one trip chat, keeping the daily summary as it is. The page
     * posts the value its switch now shows, never "the other way": a flip would undo a change made in the chat's
     * own dialog since this page was drawn, or a second press of the same switch.
     */
    public boolean setMention(final String tripId, final Person.Id me, final boolean on) {
        return chat().setEmailPrefs(tripId, me, on, chat().dailyDigestForTrip(tripId, me));
    }

    /** Turns the daily summary on or off for one trip chat, keeping the mention email as it is. */
    public boolean setDigest(final String tripId, final Person.Id me, final boolean on) {
        return chat().setEmailPrefs(tripId, me, chat().mentionEmailForTrip(tripId, me), on);
    }

    /** Stores one trip chat's phone and browser choice; an unknown value is refused, never guessed. */
    public boolean setPush(final String tripId, final Person.Id me, final String mode) {
        return chat().setPushMode(tripId, me, ChatCommands.pushModeOf(mode));
    }

    /**
     * Each chat's "email me when I am named" choice by trip id, for the page's switches to bind into. A mutable map
     * on purpose: the switch writes its posted value here, and its command reads the entry named by its own
     * {@code tripId} f:param, so a list that moved between render and click changes no other chat.
     */
    public Map<String, Boolean> mentionByTrip(final List<ChatRow> rows) {
        return byTrip(rows, ChatRow::mention);
    }

    /** Each chat's daily summary choice by trip id; mutable for the same reason as {@link #mentionByTrip}. */
    public Map<String, Boolean> digestByTrip(final List<ChatRow> rows) {
        return byTrip(rows, ChatRow::digest);
    }

    /** Each chat's phone and browser choice by trip id; mutable for the same reason as {@link #mentionByTrip}. */
    public Map<String, String> pushByTrip(final List<ChatRow> rows) {
        return byTrip(rows, ChatRow::pushMode);
    }

    private static <T> Map<String, T> byTrip(final List<ChatRow> rows, final Function<ChatRow, T> choice) {
        final Map<String, T> out = new HashMap<>();
        for (final ChatRow row : rows) {
            out.put(row.tripId(), choice.apply(row));
        }
        return out;
    }

    /**
     * The question that is open after its button is pressed: pressing the open one closes it ("" for none). A
     * method because the page's one question include names its topic in an f:param, and a page script comparing two
     * values, rather than a value and a literal, is a parse error waiting to happen.
     */
    public String toggledTopic(final String open, final String pressed) {
        return (pressed == null || pressed.equals(open)) ? "" : pressed;
    }

    /** Whether every chat shares one email answer, so the page can say it once instead of chat by chat. */
    public boolean sameEmailChoice(final List<ChatRow> rows) {
        return rows.stream().map(row -> row.mention() + ":" + row.digest()).distinct().count() <= 1;
    }

    /** Whether every chat shares one phone and browser answer. */
    public boolean samePushChoice(final List<ChatRow> rows) {
        return rows.stream().map(ChatRow::pushMode).distinct().count() <= 1;
    }

    /**
     * For a family MANAGER: each member of their family with no usable address, and the managers whose inbox gets
     * that member's mail ({@link PersonCommands#mailableManagers}, the one rule the senders use). Empty for anyone
     * who manages no family. An empty {@code mailedTo} is the problem the page flags: nobody can be mailed.
     */
    public List<FamilyLine> membersWithoutAddress(final Person.Id me) {
        final Family family = familyManagedBy(me);
        if (family == null) {
            return List.of();
        }
        final PersonCommands people = PersonCommands.getPersonCommands();
        return family.getMemberIds().stream()
                .filter(id -> !id.equals(me))
                .map(id -> DAO.getInstance().getPerson(id, Cached.YES).orElse(null))
                .filter(Objects::nonNull)
                .filter(member -> !hasUsableAddress(member))
                .map(member -> new FamilyLine(member.getPreferredName(),
                        people.mailableManagers(member).stream().map(Person::getPreferredName).toList()))
                .toList();
    }

    /** Names as one phrase in the reader's language ("Ken and Trinity", "Ken y Trinity"). */
    public String namesOf(final List<String> names) {
        return ListFormat.getInstance(RequestContext.currentLocale(), ListFormat.Type.STANDARD,
                ListFormat.Style.FULL).format(names);
    }

    /** How many phones and browsers this person has set up for alerts. */
    public int deviceCount(final Person.Id me) {
        return (me == null) ? 0 : PushDevices.getInstance().prefsOf(me).getDevices().size();
    }

    /** Whether some member without an address has nobody who can be mailed for them. */
    public boolean anyoneUnreachable(final List<FamilyLine> lines) {
        return lines.stream().anyMatch(line -> line.mailedTo().isEmpty());
    }

    private static Family familyManagedBy(final Person.Id me) {
        final Person person = (me == null) ? null : DAO.getInstance().getPerson(me, Cached.YES).orElse(null);
        if (person == null || person.getFamilyId() == null) {
            return null;
        }
        return DAO.getInstance().getFamily(person.getFamilyId(), Cached.YES)
                .filter(family -> family.isManager(me))
                .orElse(null);
    }
}
