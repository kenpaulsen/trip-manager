package org.paulsens.trip.api;

import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.paulsens.trip.action.ChatAlbumAccess;
import org.paulsens.trip.action.ChatCommands;
import org.paulsens.trip.action.ChatPhotos;
import org.paulsens.trip.action.ExpenseReceipts;
import org.paulsens.trip.action.MediaCommands;
import org.paulsens.trip.action.PersonCommands;
import org.paulsens.trip.action.PrivilegeCommands;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.action.TestCallers;
import org.paulsens.trip.action.TripCommands;
import org.paulsens.trip.api.dto.MediaItemDto;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.MediaItem;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.SiteContext;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.paulsens.trip.action.TenancyFixtures.onSite;

/**
 * A slot name is normalized before it is checked ({@link MediaCommands#slotName}): surrounding white space and
 * the letter case of a reserved prefix are not part of the name, so every way of writing a slot is the same slot
 * to the rules and to the read. Over the real media commands and the real store, on an organization's own site.
 */
public class MediaSlotNamesTest extends ResourceTestSupport {

    private static final String LIBRARY_SLOT = "home-docs";

    private SiteContext site;
    private Trip trip;
    private Person member;
    private Person.Id editor;
    private String chatSlot;
    private String receiptSlot;

    @BeforeMethod
    public void seed() throws IOException {
        DAO.getInstance();
        final MediaCommands media = bind(MediaCommands.class, new MediaCommands());
        bindMock(PersonCommands.class);
        bindMock(TripCommands.class);
        bind(ChatAlbumAccess.class, new ChatAlbumAccess(ChatCommands::getChatCommands, () -> media));

        member = TenancyFixtures.savedPerson("slot-member");
        final Organization org = TenancyFixtures.org("slot-names", member);
        final String orgId = org.getId().getValue();
        site = TenancyFixtures.siteOf(orgId);
        editor = TestCallers.grant(PrivilegeCommands.EDITOR, orgId);

        trip = Trip.builder().id(UUID.randomUUID().toString()).title("Album").build();
        trip.setOrgId(orgId);
        trip.setOpenToPublic(false);
        Assert.assertTrue(DAO.getInstance().saveTrip(TenancyFixtures.tenanted(trip)));
        chatSlot = ChatPhotos.slotFor(trip.getId());
        receiptSlot = ExpenseReceipts.slotFor(trip.getId());

        save("chat-shown", chatSlot, false, orgId);
        save("chat-hidden", chatSlot, true, orgId);
        save("receipt", receiptSlot, false, orgId);
        save("doc-shown", LIBRARY_SLOT, false, orgId);
        save("doc-hidden", LIBRARY_SLOT, true, orgId);
    }

    /** One stored row, its id made this test's own so earlier rows in the shared store never match it. */
    private void save(final String name, final String slot, final boolean hidden, final String orgId) {
        final String id = name + "-" + trip.getId();
        Assert.assertTrue(DAO.getInstance().saveMedia(new MediaItem(id, "slot-names/" + id + ".jpg", name, "desc",
                "image/jpeg", 9L, slot, 0, LocalDateTime.now(), "who@example.com", null, hidden, orgId)));
    }

    private String id(final String name) {
        return name + "-" + trip.getId();
    }

    /** The answer the slot listing gives this caller: its status, and for a list the ids in it that are ours. */
    private String asked(final Person.Id caller, final String slot) {
        signedInAs(caller);
        final MediaResource resource = resource(new MediaResource());
        final Response response = onSite(site, () -> resource.inSlot(slot));
        return response.getStatus() + (response.getStatus() == 200 ? " " + oursIn(response) : "");
    }

    private List<String> oursIn(final Response response) {
        return ((List<?>) response.getEntity()).stream()
                .map(item -> ((MediaItemDto) item).id())
                .filter(itemId -> itemId.endsWith(trip.getId()))
                .sorted()
                .toList();
    }

    /** The other ways of writing one slot: padded on either side or both, and its prefix in another case. */
    private static List<String> spellingsOf(final String slot) {
        final int dash = slot.indexOf('-') + 1;
        return List.of(" " + slot, slot + " ", "  " + slot + "\t",
                slot.substring(0, dash).toUpperCase(Locale.ROOT) + slot.substring(dash),
                " " + slot.substring(0, dash).toLowerCase(Locale.ROOT) + slot.substring(dash) + " ");
    }

    @Test
    public void aPaddedOrRecasedSlotNameIsTheSameSlot() {
        final Person.Id plain = member.getId();
        // What each caller gets by the name as the code writes it.
        Assert.assertEquals(asked(plain, chatSlot), "404");
        Assert.assertEquals(asked(editor, chatSlot), "200 " + List.of(id("chat-hidden"), id("chat-shown")));
        Assert.assertEquals(asked(plain, receiptSlot), "404");
        Assert.assertEquals(asked(editor, receiptSlot), "404");
        Assert.assertEquals(asked(plain, LIBRARY_SLOT), "200 " + List.of(id("doc-shown")));
        Assert.assertEquals(asked(editor, LIBRARY_SLOT), "200 " + List.of(id("doc-hidden"), id("doc-shown")));

        for (final Person.Id caller : List.of(plain, editor)) {
            for (final String slot : List.of(chatSlot, receiptSlot, LIBRARY_SLOT)) {
                final String byItsName = asked(caller, slot);
                for (final String spelling : spellingsOf(slot)) {
                    Assert.assertEquals(asked(caller, spelling), byItsName,
                            "[" + spelling + "] is the slot " + slot);
                }
            }
        }
    }

    /** A library slot's own letter case was never part of its name, and still is not. */
    @Test
    public void aLibrarySlotIsReadWithoutRegardToLetterCase() {
        Assert.assertEquals(asked(member.getId(), "HOME-DOCS"), asked(member.getId(), LIBRARY_SLOT));
        Assert.assertEquals(asked(editor, " Home-Docs "), asked(editor, LIBRARY_SLOT));
    }

    /** The part after a reserved prefix is the trip's id as stored: another id is another trip's slot. */
    @Test
    public void theIdInAReservedSlotNameIsTakenAsWritten() {
        final String otherId = ChatPhotos.slotFor(trip.getId().toUpperCase(Locale.ROOT));
        Assert.assertEquals(asked(editor, otherId), "404");
        Assert.assertEquals(asked(member.getId(), otherId), "404");
    }

    @Test
    public void theCommandsReadASlotByTheSameName() {
        final MediaCommands media = bean(MediaCommands.class);
        for (final String slot : List.of(chatSlot, receiptSlot, LIBRARY_SLOT)) {
            final List<String> discoverable = onSite(site, () -> idsOf(media.getDiscoverableInSlot(slot)));
            final List<String> visible = onSite(site, () -> idsOf(media.getVisibleInSlot(slot, 0)));
            final List<String> onTheSharedSite = idsOf(media.getDiscoverableInSlot(slot));
            for (final String spelling : spellingsOf(slot)) {
                Assert.assertEquals(onSite(site, () -> idsOf(media.getDiscoverableInSlot(spelling))), discoverable,
                        "[" + spelling + "]");
                Assert.assertEquals(onSite(site, () -> idsOf(media.getVisibleInSlot(spelling, 0))), visible,
                        "[" + spelling + "]");
                Assert.assertEquals(idsOf(media.getInSlot(spelling)), idsOf(media.getInSlot(slot)),
                        "[" + spelling + "]");
                Assert.assertEquals(idsOf(media.getDiscoverableInSlot(spelling)), onTheSharedSite,
                        "[" + spelling + "] on the shared site");
            }
        }
    }

    private List<String> idsOf(final List<MediaItem> rows) {
        return rows.stream().map(MediaItem::getId).filter(itemId -> itemId.endsWith(trip.getId())).sorted().toList();
    }

    @Test
    public void aSlotNameIsNormalizedBeforeItIsChecked() {
        Assert.assertNull(MediaCommands.slotName(null));
        Assert.assertEquals(MediaCommands.slotName("  home-docs\t"), "home-docs");
        Assert.assertEquals(MediaCommands.slotName("Home-Docs"), "Home-Docs", "a library slot keeps its letters");
        Assert.assertEquals(MediaCommands.slotName(" TRIPCHAT-abc "), "tripChat-abc");
        Assert.assertEquals(MediaCommands.slotName("Receipts-ABC"), "receipts-ABC", "the id is left as written");
        Assert.assertEquals(MediaCommands.slotName("LODGING-h1"), "lodging-h1");
        Assert.assertEquals(MediaCommands.slotName("tripChat"), "tripChat", "shorter than the prefix");
        Assert.assertEquals(MediaCommands.slotName("   "), "");
    }

    /** A save that names an item's own slot in another spelling stores the slot as it was, and lists it there. */
    @Test
    public void savingAnItemUnderAnotherSpellingOfItsSlotKeepsItsSlot() {
        final MediaCommands media = TestCallers.mediaAsSiteAdmin();
        final String slot = "lodging-" + trip.getId();
        final String rowId = "hotel-picture-" + trip.getId();
        Assert.assertTrue(DAO.getInstance().saveMedia(new MediaItem(rowId, "slot-names/" + rowId + ".jpg", "Picture",
                "desc", "image/jpeg", 9L, slot, 0, LocalDateTime.now(), "who@example.com")));
        for (final String spelling : spellingsOf(slot)) {
            Assert.assertTrue(media.update(rowId, null, "Picture", "desc", spelling, 0, "editor@example.com"),
                    "[" + spelling + "]");
            Assert.assertEquals(media.get(rowId).getSlot(), slot, "[" + spelling + "] stored");
            Assert.assertEquals(idsOf(media.getInSlot(slot)), List.of(rowId), "[" + spelling + "] listed");
            Assert.assertTrue(media.assignToSlot(rowId, spelling, "editor@example.com"), "[" + spelling + "]");
            Assert.assertEquals(media.get(rowId).getSlot(), slot, "[" + spelling + "] stored after a placement");
        }
        Assert.assertTrue(media.update(rowId, null, "Picture", "desc", slot, 0, "editor@example.com"));
        Assert.assertEquals(idsOf(media.getInSlot(slot)), List.of(rowId));
    }

    /** A library slot is stored without the white space around it, as before. */
    @Test
    public void aLibrarySlotIsStoredWithoutSurroundingWhiteSpace() {
        final MediaCommands media = TestCallers.mediaAsSiteAdmin();
        final String rowId = "library-file-" + trip.getId();
        Assert.assertTrue(DAO.getInstance().saveMedia(new MediaItem(rowId, "slot-names/" + rowId + ".pdf", "File",
                "desc", "application/pdf", 9L, "downloads", 0, LocalDateTime.now(), "who@example.com")));
        Assert.assertTrue(media.update(rowId, null, "File", "desc", "  Shelf-" + trip.getId() + " ", 0,
                "editor@example.com"));
        Assert.assertEquals(media.get(rowId).getSlot(), "Shelf-" + trip.getId());
    }

    /** Placing a row asks the same name: a reserved slot is reserved however it is written. */
    @Test
    public void aReservedSlotIsReservedHoweverItIsWritten() {
        for (final String slot : List.of(chatSlot, receiptSlot, "lodging-h1")) {
            Assert.assertNotNull(MediaCommands.slotRefusal(slot, null));
            for (final String spelling : spellingsOf(slot)) {
                Assert.assertNotNull(MediaCommands.slotRefusal(spelling, null), "[" + spelling + "]");
                Assert.assertNull(MediaCommands.slotRefusal(spelling, slot), "[" + spelling + "] is where it is");
            }
        }
        Assert.assertNull(MediaCommands.slotRefusal(" Home-Docs ", null));
        Assert.assertNull(MediaCommands.slotRefusal(null, null));
    }
}
