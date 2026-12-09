package org.paulsens.trip.store;

import java.util.Collection;
import java.util.Set;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.model.store.ProductVisibility;
import org.paulsens.trip.model.store.StoreProduct;

/**
 * Who is looking at a store, as far as its products care: nobody signed in, or a person and the trips of the
 * store's organization they travel on. Built for the request's caller by {@code StoreAccess.viewer(orgId)}; the
 * pure code takes it as a value, so a test and the anonymous storefront API build their own.
 *
 * <p>{@link #maySee} is THE visibility rule, for the catalog, the product page and the quote alike. It is about
 * buyers only: store staff reading drafts go through {@code StoreAccess.canManageItems}, never through here.
 *
 * @param personId null for an anonymous visitor.
 * @param tripIds  the trips of the organization whose roster holds the person; empty for none.
 */
public record Viewer(Person.Id personId, Set<String> tripIds) {

    private static final Viewer ANONYMOUS = new Viewer(null, Set.of());

    public Viewer {
        tripIds = (tripIds == null) ? Set.of() : Set.copyOf(tripIds);
    }

    /** A visitor who is not signed in. */
    public static Viewer anonymous() {
        return ANONYMOUS;
    }

    public boolean signedIn() {
        return personId != null;
    }

    /** Whether the viewer travels on any of {@code trips}. */
    public boolean travelsOnAny(final Collection<String> trips) {
        return trips != null && trips.stream().anyMatch(tripIds::contains);
    }

    /**
     * Whether this viewer may see and buy {@code product}, by its {@link ProductVisibility} alone: everyone,
     * anyone signed in, or a traveler of one of the trips it names. Status and order windows are not asked here
     * ({@link StoreQuotes#quote} says why a visible product cannot be bought right now).
     */
    public boolean maySee(final StoreProduct product) {
        if (product == null) {
            return false;
        }
        return switch (product.getVisibility()) {
            case EVERYONE -> true;
            case SIGNED_IN -> signedIn();
            case TRAVELERS -> signedIn() && travelsOnAny(product.getTripIds());
        };
    }
}
