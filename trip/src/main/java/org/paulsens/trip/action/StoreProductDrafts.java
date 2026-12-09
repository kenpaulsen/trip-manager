package org.paulsens.trip.action;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.StoreProduct;
import org.paulsens.trip.model.store.StoreVariant;

/**
 * The product editor's work in progress, on this process's heap behind a token: the {@link TripEditDrafts} idea
 * for a store product ({@code docs/page-state-and-identity.md}, "Edit page"). The editor is a tabbed page whose
 * inputs bind straight into ONE working copy across many postbacks, and a view may hold ids and scalars only, so
 * the view keeps the token and {@link #get} answers the same instance every request.
 *
 * <p>A draft is bound to the organization it was opened for and to the person who opened it: a token names
 * nothing for another organization's page or another person. Beside the working copy it keeps a {@code baseline}
 * (the product as opened or last saved), which is what "unsaved changes" compares against.
 *
 * <p><b>Pictures are not the draft's.</b> {@code StorePictureCommands} writes a product's pictures, and which
 * variant shows which, straight to the stored row, which moves the row's version under an open editor. Each such
 * write calls {@link #pictureWrite}, which carries the stored pictures, picture references and version into every
 * draft of that product that was current before it, so the editor's Save neither conflicts with its own upload
 * nor puts an older picture list back.
 *
 * <p>Heap-only, like its model: a draft dies on {@link #discard}, after {@link #IDLE_TTL} without a postback, or
 * with the process. One task serves the site, so there is no second heap for a postback to land on; during a
 * deploy's overlap an editor may be told to start over from the saved product, which is the loss an expired view
 * always had. Not a CDI bean (the {@code PendingUploads} shape): the commands that use it are also built with
 * {@code new}, and they must all see the one registry.
 */
final class StoreProductDrafts {

    /** Idle time, not total time: every {@link #get} refreshes it, so only an abandoned draft expires. */
    static final Duration IDLE_TTL = Duration.ofHours(2);

    /** Far above any real number of open editors; a cap so the map cannot grow without bound. */
    static final int MAX_DRAFTS = 200;

    private static final StoreProductDrafts SHARED = new StoreProductDrafts();

    /** The row codec's mapper: a copy made through it is normalized exactly as a stored row is when read. */
    private static final ObjectMapper MAPPER = DAO.createObjectMapper();

    /** One open editor. Everything but the two ids and the owner changes under {@link #entries}' lock. */
    private static final class Entry {
        private final String orgId;
        private final Person.Id owner;
        /** Null until a new product's first save gives it an id. */
        private String productId;
        private StoreProduct working;
        private StoreProduct baseline;
        private Instant touched = Instant.now();

        private Entry(final String orgId, final Person.Id owner, final StoreProduct working) {
            this.orgId = orgId;
            this.owner = owner;
            this.productId = working.getProductId();
            this.working = working;
            this.baseline = copyOf(working);
        }

        private boolean isFor(final String org, final Person.Id who) {
            return orgId.equals(org) && owner.equals(who);
        }

        private boolean idle() {
            return touched.isBefore(Instant.now().minus(IDLE_TTL));
        }
    }

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Entry> entries = new HashMap<>();

    private StoreProductDrafts() {
    }

    /** The one registry of this process. */
    static StoreProductDrafts shared() {
        return SHARED;
    }

    /**
     * A product's copy as a stored row would read back: trimmed text, no null list, every default in place. The
     * baseline and the "has it changed" comparison are made of these, so an input that submits "" where the row
     * holds nothing does not count as an edit.
     */
    static StoreProduct copyOf(final StoreProduct product) {
        try {
            return MAPPER.readValue(MAPPER.writeValueAsString(product), StoreProduct.class);
        } catch (final JsonProcessingException ex) {
            // A product is plain data the same mapper stores and reads on every save; this cannot happen.
            throw new IllegalStateException("A store product could not be copied", ex);
        }
    }

    /**
     * Registers {@code working} as {@code owner}'s draft for {@code orgId} and answers its new token; null for no
     * organization, no owner or no product (an anonymous request cannot fill the registry).
     */
    String open(final String orgId, final Person.Id owner, final StoreProduct working) {
        if (orgId == null || orgId.isBlank() || owner == null || working == null) {
            return null;
        }
        final String token = newToken();
        synchronized (entries) {
            entries.values().removeIf(Entry::idle);
            if (entries.size() >= MAX_DRAFTS) {
                dropLeastRecent();
            }
            entries.put(token, new Entry(orgId, owner, working));
        }
        return token;
    }

    /** The working copy, the SAME instance every call; null when unknown, idle, or not this org's and person's. */
    StoreProduct get(final String orgId, final String token, final Person.Id owner) {
        synchronized (entries) {
            final Entry entry = live(orgId, token, owner);
            return entry == null ? null : entry.working;
        }
    }

    /** The id of the draft's product; null for a new product that has not been saved yet, and for no draft. */
    String productIdOf(final String orgId, final String token, final Person.Id owner) {
        synchronized (entries) {
            final Entry entry = live(orgId, token, owner);
            return entry == null ? null : entry.productId;
        }
    }

    /**
     * The trips the draft's product named when it was opened or last saved: what the STORED row names, as far as
     * this editor knows. An id among them that is no trip of the organization any more was not typed by whoever
     * saves next, so the save drops it instead of refusing it. Empty for no draft and for a new product.
     */
    List<String> openedTripIds(final String orgId, final String token, final Person.Id owner) {
        synchronized (entries) {
            final Entry entry = live(orgId, token, owner);
            return entry == null ? List.of() : List.copyOf(entry.baseline.getTripIds());
        }
    }

    /** Whether the working copy differs from what was opened or last saved; false for no draft. */
    boolean isDirty(final String orgId, final String token, final Person.Id owner) {
        synchronized (entries) {
            final Entry entry = live(orgId, token, owner);
            return entry != null && !copyOf(entry.working).equals(entry.baseline);
        }
    }

    /**
     * The draft was saved as {@code saved}: the editor goes on from a copy of exactly that row (its id, version,
     * cleaned description and final slug included), and nothing is unsaved any more.
     */
    void saved(final String token, final StoreProduct saved) {
        synchronized (entries) {
            final Entry entry = entries.get(token);
            if (entry != null) {
                entry.productId = saved.getProductId();
                entry.working = copyOf(saved);
                entry.baseline = copyOf(saved);
            }
        }
    }

    /** Ends a draft (saved and left, or cancelled); false when there was none of this org's and person's. */
    boolean discard(final String orgId, final String token, final Person.Id owner) {
        synchronized (entries) {
            return live(orgId, token, owner) != null && entries.remove(token) != null;
        }
    }

    /**
     * A picture write just stored {@code saved} over version {@code before}: every draft of that product that was
     * at {@code before} takes the stored pictures, each variant's picture reference and the new version, in its
     * working copy and its baseline alike (so the write is not an "unsaved change"). A draft at any other version
     * is left alone: somebody else saved the product since it was opened, and its Save must still be refused.
     */
    void pictureWrite(final StoreProduct saved, final long before) {
        synchronized (entries) {
            for (final Entry entry : entries.values()) {
                if (entry.orgId.equals(saved.getOrgId()) && Objects.equals(entry.productId, saved.getProductId())
                        && entry.working.getVersion() == before) {
                    carryPictures(saved, entry.working);
                    carryPictures(saved, entry.baseline);
                }
            }
        }
    }

    /** How many drafts are open: the registry's size, for a test. */
    int size() {
        synchronized (entries) {
            return entries.size();
        }
    }

    /** Copies what {@code StorePictureCommands} owns from the stored row onto a draft's copy of it. */
    static void carryPictures(final StoreProduct stored, final StoreProduct target) {
        target.setPictures(new ArrayList<>(copyOf(stored).getPictures()));
        for (final StoreVariant variant : target.getVariants()) {
            final StoreVariant same = stored.variant(variant.getVariantId());
            variant.setPictureIndex(same == null ? null : same.getPictureIndex());
        }
        target.setVersion(stored.getVersion());
    }

    private Entry live(final String orgId, final String token, final Person.Id owner) {
        final Entry entry = (token == null) ? null : entries.get(token);
        if (entry == null || entry.idle() || !entry.isFor(orgId, owner)) {
            return null;
        }
        entry.touched = Instant.now();
        return entry;
    }

    private void dropLeastRecent() {
        final List<Map.Entry<String, Entry>> all = new ArrayList<>(entries.entrySet());
        all.sort((a, b) -> a.getValue().touched.compareTo(b.getValue().touched));
        entries.remove(all.get(0).getKey());
    }

    private String newToken() {
        final byte[] bytes = new byte[18];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
