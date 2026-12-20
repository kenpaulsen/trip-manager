package org.paulsens.trip.action;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.paulsens.trip.audit.AuditActor;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Family;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.TestPeople;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The My email page's bean: it gathers choices that live elsewhere (a trip chat's settings) and writes them through
 * the same ChatCommands methods, so what it shows and what the chat dialog shows can never disagree.
 */
public class MyEmailCommandsTest {
    private final MyEmailCommands myEmail = new MyEmailCommands();
    private Person.Id me;
    private String tripId;

    @BeforeClass
    void beforeClass() throws IOException {
        DAO.getInstance();
        me = TestPeople.savedPerson("myemail").getId();
        tripId = UUID.randomUUID().toString();
        ChatTrips.save(tripId, "Rome 2027", me);
        // My Chats, and so this page, lists a trip once its chat exists (the first message makes it in real use).
        ChatCommands.getChatCommands().ensureChannel(tripId, AuditActor.system());
    }

    private MyEmailCommands.ChatRow row() {
        return myEmail.chats(me).stream().filter(r -> r.tripId().equals(tripId)).findFirst().orElseThrow();
    }

    @Test
    public void aTravelerWithNoChatSettingsSeesTheDefaults() {
        final MyEmailCommands.ChatRow row = row();
        assertEquals(row.title(), "Rome 2027");
        assertTrue(row.mention(), "mentions are emailed by default");
        assertTrue(row.digest(), "the daily summary is on by default since 2026-12-16");
        assertEquals(row.pushMode(), "ALL", "every message by default");
        assertTrue(myEmail.chats(null).isEmpty());
    }

    /**
     * The page's switches bind into their rows and decode by position, so a postback resolves the rows in the order
     * the render froze, whatever the chats' own order is now; a chat that vanished is skipped. The first render lists
     * them by title, never by latest activity.
     */
    @Test
    public void thePostbackSeesTheRowsInTheFrozenOrder() throws IOException {
        final String earlier = UUID.randomUUID().toString();
        ChatTrips.save(earlier, "Assisi 2027", me);
        ChatCommands.getChatCommands().ensureChannel(earlier, AuditActor.system());
        final List<String> titles = myEmail.chats(me).stream().map(MyEmailCommands.ChatRow::title).toList();
        assertTrue(titles.contains("Assisi 2027") && titles.contains("Rome 2027"), titles.toString());
        assertTrue(titles.indexOf("Assisi 2027") < titles.indexOf("Rome 2027"), "by title: " + titles);

        final List<String> frozen = List.of(tripId, "gone-" + UUID.randomUUID(), earlier);
        assertEquals(myEmail.chatsForFrozenIds(me, frozen).stream().map(MyEmailCommands.ChatRow::tripId).toList(),
                List.of(tripId, earlier), "the frozen order wins, and a vanished chat is skipped, not shifted");
        assertEquals(myEmail.tripIdsOf(myEmail.chats(me)), myEmail.chats(me).stream()
                .map(MyEmailCommands.ChatRow::tripId).toList());
        assertEquals(myEmail.chatsForFrozenIds(me, null), myEmail.chats(me), "nothing frozen yet: the first render");
    }

    @Test(dependsOnMethods = "aTravelerWithNoChatSettingsSeesTheDefaults")
    public void eachSwitchFlipsOnlyItselfAndIsWhatTheChatReads() {
        assertTrue(myEmail.setDigest(tripId, me, false));
        assertFalse(row().digest());
        assertTrue(row().mention(), "the other email switch is kept");
        assertFalse(ChatCommands.getChatCommands().dailyDigestForTrip(tripId, me), "the chat page reads the same");
        assertTrue(myEmail.setDigest(tripId, me, false));
        assertFalse(row().digest(), "a second press of Turn off stays off, never flips back");

        assertTrue(myEmail.setMention(tripId, me, false));
        assertFalse(row().mention());
        assertFalse(row().digest(), "still off");
        assertTrue(myEmail.setMention(tripId, me, true));
        assertTrue(row().mention());

        assertTrue(myEmail.setPush(tripId, me, "MENTIONS"));
        assertEquals(row().pushMode(), "MENTIONS");
        assertFalse(myEmail.setPush(tripId, me, "sometimes"), "an unknown choice is refused, never guessed");
        assertFalse(myEmail.setPush(tripId, me, null));
        assertEquals(row().pushMode(), "MENTIONS");
    }

    @Test
    public void theSummaryLinesSayOnceWhenEveryChatAgrees() {
        final MyEmailCommands.ChatRow a = new MyEmailCommands.ChatRow("a", "A", true, false, "ALL");
        final MyEmailCommands.ChatRow b = new MyEmailCommands.ChatRow("b", "B", true, true, "ALL");
        assertTrue(myEmail.sameEmailChoice(List.of(a, a)));
        assertFalse(myEmail.sameEmailChoice(List.of(a, b)));
        assertTrue(myEmail.samePushChoice(List.of(a, b)));
        assertTrue(myEmail.sameEmailChoice(List.of()));
    }

    @Test
    public void theSwitchesBindIntoMapsKeyedByTrip() {
        final MyEmailCommands.ChatRow a = new MyEmailCommands.ChatRow("a", "A", true, false, "ALL");
        final MyEmailCommands.ChatRow b = new MyEmailCommands.ChatRow("b", "B", false, true, "OFF");
        assertEquals(myEmail.mentionByTrip(List.of(a, b)), Map.of("a", true, "b", false));
        assertEquals(myEmail.digestByTrip(List.of(a, b)), Map.of("a", false, "b", true));
        final Map<String, String> push = myEmail.pushByTrip(List.of(a, b));
        assertEquals(push, Map.of("a", "ALL", "b", "OFF"));
        push.put("a", "MENTIONS");
        assertEquals(push.get("a"), "MENTIONS", "a switch posts its value into the map");
    }

    @Test
    public void pressingTheOpenQuestionClosesIt() {
        assertEquals(myEmail.toggledTopic("", "addr"), "addr");
        assertEquals(myEmail.toggledTopic(null, "addr"), "addr");
        assertEquals(myEmail.toggledTopic("lang", "addr"), "addr", "one question open at a time");
        assertEquals(myEmail.toggledTopic("addr", "addr"), "");
        assertEquals(myEmail.toggledTopic("addr", null), "");
    }

    @Test
    public void aManagerSeesWhoGetsEmailForAMemberWithNoAddress() throws IOException {
        final Person ken = TestPeople.savedPerson("Ken", "Family");
        final Person lucy = new Person();
        lucy.setFirst("Lucy");
        lucy.setLast("Family");
        TestPeople.save(lucy);
        final Family family = Family.builder().id(Family.Id.from("fam-" + UUID.randomUUID()))
                .memberIds(List.of(ken.getId(), lucy.getId())).managerIds(List.of(ken.getId()))
                .createdBy(ken.getId()).build();
        assertTrue(DAO.getInstance().saveFamily(family));
        ken.setFamilyId(family.getId());
        lucy.setFamilyId(family.getId());
        assertTrue(DAO.getInstance().savePerson(ken));
        assertTrue(DAO.getInstance().savePerson(lucy));

        final List<MyEmailCommands.FamilyLine> lines = myEmail.membersWithoutAddress(ken.getId());
        assertEquals(lines.size(), 1);
        assertEquals(lines.get(0).name(), "Lucy");
        assertEquals(lines.get(0).mailedTo(), List.of(ken.getPreferredName()));
        assertFalse(myEmail.anyoneUnreachable(lines));
        assertTrue(myEmail.anyoneUnreachable(List.of(new MyEmailCommands.FamilyLine("Ann", List.of()))));

        assertTrue(myEmail.membersWithoutAddress(lucy.getId()).isEmpty(), "only a manager is told");
        assertTrue(myEmail.membersWithoutAddress(me).isEmpty(), "nobody without a family is told anything");
        assertTrue(myEmail.hasUsableAddress(ken));
        assertFalse(myEmail.hasUsableAddress(lucy));
        assertFalse(myEmail.hasUsableAddress(null));
    }

    @Test
    public void namesAndLanguagesReadInTheReadersLanguage() {
        assertEquals(TenancyFixtures.onSite(null, Locale.ENGLISH,
                () -> myEmail.namesOf(List.of("Ken", "Trinity"))), "Ken and Trinity");
        assertEquals(TenancyFixtures.onSite(null, Locale.forLanguageTag("es"),
                () -> myEmail.namesOf(List.of("Ken", "Trinity"))), "Ken y Trinity");
        assertEquals(myEmail.languageName("es"), "Español");
        assertNull(myEmail.languageName(null), "nothing saved: the browser's language is used");
        assertTrue(myEmail.deviceCount(me) >= 0);
        assertEquals(myEmail.deviceCount(null), 0);
    }
}
