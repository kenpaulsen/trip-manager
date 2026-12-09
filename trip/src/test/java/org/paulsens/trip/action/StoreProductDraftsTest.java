package org.paulsens.trip.action;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.TripPicture;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * The heap registry behind the product editor ({@code docs/page-state-and-identity.md}, "Edit page"): a draft is
 * the SAME object every postback, belongs to the organization and the person it was opened for, idles out, and
 * takes a picture write without becoming an unsaved change. Each test works on a registry of its own, made
 * through the private constructor: the shared one is the whole suite's.
 */
public class StoreProductDraftsTest {

    private static final String ORG = "org-one";
    private static final String OTHER_ORG = "org-two";
    private static final Person.Id OWNER = Person.Id.from("owner");
    private static final Person.Id INTRUDER = Person.Id.from("intruder");

    private StoreProductDrafts drafts;

    @BeforeMethod
    public void newRegistry() throws ReflectiveOperationException {
        final Constructor<StoreProductDrafts> hidden = StoreProductDrafts.class.getDeclaredConstructor();
        hidden.setAccessible(true);
        drafts = hidden.newInstance();
    }

    /** A stored product with two variants, as an editor opens it. */
    private static StoreProduct stored(final String productId, final long version) {
        return StoreProduct.builder().orgId(ORG).productId(productId).title("Hoodie " + productId)
                .variants(List.of(StoreVariant.builder().variantId("VAR0000001").priceCents(4200L).build(),
                        StoreVariant.builder().variantId("VAR0000002").priceCents(4200L).build()))
                .minPerOrder(1).version(version).build();
    }

    /** Sets when a draft was last touched: the registry has no clock to hand in. */
    private void touchedAt(final String token, final Instant when) throws ReflectiveOperationException {
        final Field entries = StoreProductDrafts.class.getDeclaredField("entries");
        entries.setAccessible(true);
        final Object entry = ((Map<?, ?>) entries.get(drafts)).get(token);
        final Field touched = entry.getClass().getDeclaredField("touched");
        touched.setAccessible(true);
        touched.set(entry, when);
    }

    private static TripPicture picture(final String stem) {
        return new TripPicture(stem, "A hoodie", 1920, 1920, "#112233");
    }

    // ------------------------------------------------------------------ the working copy

    @Test
    public void theSharedRegistryIsOneForTheWholeProcess() {
        assertSame(StoreProductDrafts.shared(), StoreProductDrafts.shared());
    }

    @Test
    public void getAnswersTheSameInstanceEveryTimeSoEditsAccumulate() {
        final StoreProduct working = stored("PRD0000001", 3L);
        final String token = drafts.open(ORG, OWNER, working);
        assertNotNull(token);
        assertSame(drafts.get(ORG, token, OWNER), working, "a copy would lose every edit but the last");
        drafts.get(ORG, token, OWNER).setTitle("First edit");
        drafts.get(ORG, token, OWNER).setSubtitle("Second edit");
        assertEquals(drafts.get(ORG, token, OWNER).getTitle(), "First edit");
        assertEquals(drafts.get(ORG, token, OWNER).getSubtitle(), "Second edit");
        assertEquals(drafts.productIdOf(ORG, token, OWNER), "PRD0000001");
    }

    @Test
    public void aDraftIsItsOpenersAloneAndItsOrganizationsAlone() {
        final String token = drafts.open(ORG, OWNER, stored("PRD0000001", 1L));
        assertNull(drafts.get(ORG, token, INTRUDER), "another person's token answers nothing");
        assertNull(drafts.get(OTHER_ORG, token, OWNER), "nor does another organization's page");
        assertNull(drafts.get(ORG, token, null), "nor an anonymous request");
        assertNull(drafts.get(ORG, null, OWNER));
        assertNull(drafts.get(ORG, "no-such-token", OWNER));
        assertNull(drafts.productIdOf(ORG, token, INTRUDER));
        assertFalse(drafts.isDirty(ORG, token, INTRUDER));
        assertFalse(drafts.discard(ORG, token, INTRUDER), "and nobody else ends it");
        assertFalse(drafts.discard(OTHER_ORG, token, OWNER));
        assertNotNull(drafts.get(ORG, token, OWNER), "a foreign attempt does not damage the draft");
    }

    @Test
    public void nothingOpensWithoutAnOrganizationAnOwnerAndAProduct() {
        assertNull(drafts.open(null, OWNER, stored("PRD0000001", 1L)));
        assertNull(drafts.open(" ", OWNER, stored("PRD0000001", 1L)));
        assertNull(drafts.open(ORG, null, stored("PRD0000001", 1L)), "an anonymous request cannot fill the registry");
        assertNull(drafts.open(ORG, OWNER, null));
        assertEquals(drafts.size(), 0);
    }

    @Test
    public void eachOpenIsItsOwnDraftUnderItsOwnToken() {
        final String first = drafts.open(ORG, OWNER, stored("PRD0000001", 1L));
        final String second = drafts.open(ORG, OWNER, stored("PRD0000001", 1L));
        assertFalse(first.equals(second));
        drafts.get(ORG, first, OWNER).setTitle("Only the first");
        assertEquals(drafts.get(ORG, second, OWNER).getTitle(), "Hoodie PRD0000001");
        assertEquals(drafts.size(), 2);
    }

    // ------------------------------------------------------------------ unsaved changes

    @Test
    public void aDraftIsDirtyOnlyWhenItDiffersFromWhatAStoredRowWouldReadBack() {
        final String token = drafts.open(ORG, OWNER, stored("PRD0000001", 1L));
        assertFalse(drafts.isDirty(ORG, token, OWNER), "as opened, nothing is unsaved");
        drafts.get(ORG, token, OWNER).setSubtitle("");
        drafts.get(ORG, token, OWNER).setPickupNote("   ");
        assertFalse(drafts.isDirty(ORG, token, OWNER),
                "an input that submits blank where the row holds nothing is not an edit");
        drafts.get(ORG, token, OWNER).getVariants().get(0).setPriceCents(4500L);
        assertTrue(drafts.isDirty(ORG, token, OWNER));
        assertFalse(drafts.isDirty(ORG, "no-such-token", OWNER), "no draft, nothing unsaved");
    }

    @Test
    public void aCopyIsNormalizedAsAStoredRowIsAndSharesNothingWithItsSource() {
        final StoreProduct source = stored("PRD0000001", 2L);
        source.setTitle("  Padded  ");
        source.setTags(null);
        final StoreProduct copy = StoreProductDrafts.copyOf(source);
        assertEquals(copy.getTitle(), "Padded");
        assertNotNull(copy.getTags(), "no null list");
        assertEquals(copy.getVersion(), 2L);
        copy.getVariants().get(0).setPriceCents(1L);
        assertEquals(source.getVariants().get(0).getPriceCents(), 4200L);
    }

    // ------------------------------------------------------------------ saving and ending

    @Test
    public void aSaveSwapsInAFreshWorkingObjectOnTheSavedRow() {
        final StoreProduct working = StoreProduct.builder().orgId(ORG).title("New product").build();
        final String token = drafts.open(ORG, OWNER, working);
        assertNull(drafts.productIdOf(ORG, token, OWNER), "a new product has no id until its first save");
        working.setTitle("Typed title");
        assertTrue(drafts.isDirty(ORG, token, OWNER));

        final StoreProduct saved = StoreProductDrafts.copyOf(working);
        saved.setProductId("PRD0000009");
        saved.setSlug("typed-title");
        saved.setVersion(1L);
        drafts.saved(token, saved);

        final StoreProduct after = drafts.get(ORG, token, OWNER);
        assertNotSame(after, working, "the editor goes on from a new object");
        assertNotSame(after, saved, "which is a copy of the saved row, never the row handed in");
        assertEquals(after, saved);
        assertEquals(drafts.productIdOf(ORG, token, OWNER), "PRD0000009");
        assertFalse(drafts.isDirty(ORG, token, OWNER), "nothing is unsaved any more");
        after.setTitle("Edited again");
        assertTrue(drafts.isDirty(ORG, token, OWNER));

        drafts.saved("no-such-token", saved);
        assertEquals(drafts.size(), 1, "saving an unknown draft is a no-op");
    }

    @Test
    public void discardEndsTheDraft() {
        final String token = drafts.open(ORG, OWNER, stored("PRD0000001", 1L));
        assertTrue(drafts.discard(ORG, token, OWNER));
        assertNull(drafts.get(ORG, token, OWNER));
        assertFalse(drafts.discard(ORG, token, OWNER), "there is none to end twice");
        assertFalse(drafts.discard(ORG, null, OWNER));
        assertEquals(drafts.size(), 0);
    }

    // ------------------------------------------------------------------ idling out

    @Test
    public void anIdleDraftExpiresAndATouchKeepsOneAlive() throws ReflectiveOperationException {
        final String abandoned = drafts.open(ORG, OWNER, stored("PRD0000001", 1L));
        final String nearlyIdle = drafts.open(ORG, OWNER, stored("PRD0000002", 1L));
        touchedAt(abandoned, Instant.now().minus(StoreProductDrafts.IDLE_TTL).minusSeconds(60));
        touchedAt(nearlyIdle, Instant.now().minus(StoreProductDrafts.IDLE_TTL).plusSeconds(60));

        assertNull(drafts.get(ORG, abandoned, OWNER), "a draft idle past the limit is gone");
        assertNull(drafts.productIdOf(ORG, abandoned, OWNER));
        assertFalse(drafts.discard(ORG, abandoned, OWNER));
        assertNotNull(drafts.get(ORG, nearlyIdle, OWNER), "one minute short of idle is still alive");
        touchedAt(abandoned, Instant.now());
        assertNotNull(drafts.get(ORG, abandoned, OWNER), "only the clock expired it: it was never somebody else's");
    }

    @Test
    public void idleDraftsAreSweptWhenANewOneOpens() throws ReflectiveOperationException {
        final Instant longAgo = Instant.now().minus(StoreProductDrafts.IDLE_TTL).minusSeconds(60);
        final String first = drafts.open(ORG, OWNER, stored("PRD0000001", 1L));
        final String second = drafts.open(ORG, OWNER, stored("PRD0000002", 1L));
        touchedAt(first, longAgo);
        touchedAt(second, longAgo);
        assertEquals(drafts.size(), 2, "an idle draft stays until somebody opens another");
        drafts.open(ORG, OWNER, stored("PRD0000003", 1L));
        assertEquals(drafts.size(), 1, "opening a draft sweeps the abandoned ones");
    }

    @Test
    public void aFullRegistryDropsTheLeastRecentlyTouchedDraft() throws ReflectiveOperationException {
        final List<String> tokens = new ArrayList<>();
        for (int i = 0; i < StoreProductDrafts.MAX_DRAFTS; i++) {
            tokens.add(drafts.open(ORG, OWNER, stored("PRD" + String.format("%07d", i), 1L)));
        }
        assertEquals(drafts.size(), StoreProductDrafts.MAX_DRAFTS);
        touchedAt(tokens.get(7), Instant.now().minusSeconds(600));

        final String newest = drafts.open(ORG, OWNER, stored("PRD9999999", 1L));
        assertEquals(drafts.size(), StoreProductDrafts.MAX_DRAFTS, "the registry cannot grow without bound");
        assertNull(drafts.get(ORG, tokens.get(7), OWNER), "the one touched longest ago made room");
        assertNotNull(drafts.get(ORG, tokens.get(8), OWNER));
        assertNotNull(drafts.get(ORG, newest, OWNER));
    }

    // ------------------------------------------------------------------ picture writes

    @Test
    public void aPictureWriteIsCarriedIntoACurrentDraftWithoutBecomingAnUnsavedChange() {
        final String token = drafts.open(ORG, OWNER, stored("PRD0000001", 3L));
        final StoreProduct working = drafts.get(ORG, token, OWNER);
        working.setTitle("Typed but not saved");

        final StoreProduct saved = stored("PRD0000001", 4L);
        saved.getPictures().add(picture("storePictures/org-one/PRD0000001/1"));
        saved.getVariants().get(1).setPictureIndex(0);
        drafts.pictureWrite(saved, 3L);

        assertSame(drafts.get(ORG, token, OWNER), working, "the working object is still the same one");
        assertEquals(working.getPictures().size(), 1);
        assertEquals(working.getVariants().get(1).getPictureIndex(), Integer.valueOf(0));
        assertNull(working.getVariants().get(0).getPictureIndex());
        assertEquals(working.getVersion(), 4L, "so the editor's Save does not conflict with its own upload");
        assertEquals(working.getTitle(), "Typed but not saved", "and what was typed stays");

        working.setTitle("Hoodie PRD0000001");
        assertFalse(drafts.isDirty(ORG, token, OWNER), "the baseline took the pictures too");
        working.getPictures().get(0).setAlt("changed in the draft");
        assertEquals(saved.getPictures().get(0).getAlt(), "A hoodie", "the draft holds its own copies");
    }

    @Test
    public void aPictureWriteLeavesAStaleDraftAndEveryOtherProductAlone() {
        final String stale = drafts.open(ORG, OWNER, stored("PRD0000001", 2L));
        final String otherProduct = drafts.open(ORG, OWNER, stored("PRD0000002", 3L));
        final StoreProduct foreign = stored("PRD0000001", 3L);
        foreign.setOrgId(OTHER_ORG);
        final String otherOrg = drafts.open(OTHER_ORG, OWNER, foreign);
        final String unsaved = drafts.open(ORG, OWNER, StoreProduct.builder().orgId(ORG).version(3L).build());

        final StoreProduct saved = stored("PRD0000001", 4L);
        saved.getPictures().add(picture("storePictures/org-one/PRD0000001/1"));
        drafts.pictureWrite(saved, 3L);

        assertTrue(drafts.get(ORG, stale, OWNER).getPictures().isEmpty(),
                "somebody else saved since this draft opened: its Save must still be refused");
        assertEquals(drafts.get(ORG, stale, OWNER).getVersion(), 2L);
        assertTrue(drafts.get(ORG, otherProduct, OWNER).getPictures().isEmpty());
        assertTrue(drafts.get(OTHER_ORG, otherOrg, OWNER).getPictures().isEmpty(),
                "the same product id in another organization is another product");
        assertEquals(drafts.get(OTHER_ORG, otherOrg, OWNER).getVersion(), 3L);
        assertTrue(drafts.get(ORG, unsaved, OWNER).getPictures().isEmpty());
    }

    @Test
    public void carryingPicturesClearsAVariantTheStoredRowDoesNotKnow() {
        final StoreProduct stored = stored("PRD0000001", 5L);
        stored.getPictures().add(picture("storePictures/org-one/PRD0000001/1"));
        stored.getVariants().get(0).setPictureIndex(0);
        final StoreProduct target = stored("PRD0000001", 1L);
        target.getVariants().add(StoreVariant.builder().variantId("VARNEW0001").pictureIndex(3).build());
        target.getVariants().get(1).setPictureIndex(7);

        StoreProductDrafts.carryPictures(stored, target);
        assertEquals(target.getPictures(), stored.getPictures());
        assertNotSame(target.getPictures().get(0), stored.getPictures().get(0));
        assertEquals(target.getVariants().get(0).getPictureIndex(), Integer.valueOf(0));
        assertNull(target.getVariants().get(1).getPictureIndex(), "the stored row says this one shows none");
        assertNull(target.getVariants().get(2).getPictureIndex(), "a variant not saved yet shows none");
        assertEquals(target.getVersion(), 5L);
    }
}
