package org.paulsens.trip.model.store;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Data;
import org.paulsens.trip.model.Person;
import org.paulsens.trip.util.Util;

/**
 * One organization's store, as its Store Admin set it up: ONE row per organization in {@code store_settings}
 * (PK orgId), read on every page view through a point cache. Whether the organization HAS a store at all is not
 * here: that is the site administrator's switch on the organization row ({@code Organization.optInFeatures});
 * {@link #enabled} is the organization's own "open for business" on top of it ({@code StoreAccess.isOpen}).
 *
 * <p>{@link #version} is the optimistic lock (version 0 only creates). See {@code docs/store.md}.
 */
@Data
public final class StoreSettings implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    /** The zone a store's order windows and order numbers are read in until its admin picks one. */
    public static final String DEFAULT_TIME_ZONE = "America/New_York";

    private String orgId;
    /** The store admin's own switch: closed until they open it, and closable at any time. */
    private boolean enabled;
    /** What the storefront is titled ("CFPW Store"); blank reads as the organization's name plus "Store". */
    private String name;
    /** Rich text above the catalog, stored cleaned ({@code RichTextHtml.clean}). */
    private String introHtml;
    /** An IANA zone id: what "available until March 1" and an order's date mean. Read through {@link #zone()}. */
    private String timeZone;
    /** The catalog's categories, in the order the storefront's chips show them. */
    private List<String> categories;
    /** "This store collects sales tax": off means no tax line anywhere, whatever {@link #taxMode} says. */
    private boolean collectsTax;
    private TaxMode taxMode;
    private InventoryMode inventoryMode;
    private FulfillmentMode fulfillmentMode;
    private List<PickupLocation> pickupLocations;
    /** The processor config store orders are paid through; null = the organization's payment default. */
    private String processorConfigId;
    /** Who is mailed a copy of each order confirmation; the organization's own choice, never the site's. */
    private List<String> notifyEmails;
    private StoreAccounts accounts;
    /**
     * Who the SELLER is, beside the organization's name: its postal address as it is printed (lines separated by
     * newlines), and how a buyer reaches it. A buyer is shown the seller's identity before paying (several
     * states require it), so a store cannot open without the address; the two contacts are optional, and a
     * blank email reads as the organization's contact address ({@code StoreCatalog.sellerEmail}). All three are
     * set through their setters, not the creator (the {@code Payment.checkout} additive pattern): code that
     * REBUILDS settings through the builder drops them, so change a fresh read instead.
     */
    private String sellerAddress;
    private String sellerEmail;
    private String sellerPhone;
    private Person.Id updatedBy;
    private LocalDateTime updated;
    private long version;

    @Builder
    @JsonCreator
    public StoreSettings(
            @JsonProperty("orgId") final String orgId,
            @JsonProperty("enabled") final boolean enabled,
            @JsonProperty("name") final String name,
            @JsonProperty("introHtml") final String introHtml,
            @JsonProperty("timeZone") final String timeZone,
            @JsonProperty("categories") final List<String> categories,
            @JsonProperty("collectsTax") final boolean collectsTax,
            @JsonProperty("taxMode") final TaxMode taxMode,
            @JsonProperty("inventoryMode") final InventoryMode inventoryMode,
            @JsonProperty("fulfillmentMode") final FulfillmentMode fulfillmentMode,
            @JsonProperty("pickupLocations") final List<PickupLocation> pickupLocations,
            @JsonProperty("processorConfigId") final String processorConfigId,
            @JsonProperty("notifyEmails") final List<String> notifyEmails,
            @JsonProperty("accounts") final StoreAccounts accounts,
            @JsonProperty("updatedBy") final Person.Id updatedBy,
            @JsonProperty("updated") final LocalDateTime updated,
            @JsonProperty("version") final long version) {
        this.orgId = orgId;
        this.enabled = enabled;
        this.name = Util.trimToNull(name);
        this.introHtml = Util.trimToNull(introHtml);
        this.timeZone = Util.trimToNull(timeZone);
        this.categories = (categories == null) ? new ArrayList<>() : new ArrayList<>(categories);
        this.collectsTax = collectsTax;
        this.taxMode = (taxMode == null) ? TaxMode.NONE : taxMode;
        this.inventoryMode = (inventoryMode == null) ? InventoryMode.NONE : inventoryMode;
        this.fulfillmentMode = (fulfillmentMode == null) ? FulfillmentMode.PICKUP : fulfillmentMode;
        this.pickupLocations = (pickupLocations == null) ? new ArrayList<>() : new ArrayList<>(pickupLocations);
        this.processorConfigId = Util.trimToNull(processorConfigId);
        this.notifyEmails = (notifyEmails == null) ? new ArrayList<>() : new ArrayList<>(notifyEmails);
        this.accounts = (accounts == null) ? new StoreAccounts() : accounts;
        this.updatedBy = updatedBy;
        this.updated = updated;
        this.version = version;
    }

    public StoreSettings() {
        this(null, false, null, null, null, null, false, null, null, null, null, null, null, null, null, null, 0L);
    }

    /** Trimmed; blank is stored as none. */
    public void setSellerAddress(final String sellerAddress) {
        this.sellerAddress = Util.trimToNull(sellerAddress);
    }

    /** Trimmed; blank is stored as none. */
    public void setSellerEmail(final String sellerEmail) {
        this.sellerEmail = Util.trimToNull(sellerEmail);
    }

    /** Trimmed; blank is stored as none. */
    public void setSellerPhone(final String sellerPhone) {
        this.sellerPhone = Util.trimToNull(sellerPhone);
    }

    /** The settings of an organization that has saved none yet: a closed store with every default. */
    public static StoreSettings blank(final String orgId) {
        return builder().orgId(orgId).build();
    }

    /** The store's zone; {@link #DEFAULT_TIME_ZONE} for none, and for a stored id this JVM does not know. */
    public ZoneId zone() {
        try {
            return ZoneId.of(timeZone == null ? DEFAULT_TIME_ZONE : timeZone);
        } catch (final DateTimeException ex) {
            return ZoneId.of(DEFAULT_TIME_ZONE);
        }
    }

    /** The tax calculator in force: {@link TaxMode#NONE} while the store does not collect tax. */
    public TaxMode taxModeInForce() {
        return collectsTax && taxMode != null ? taxMode : TaxMode.NONE;
    }

    /** The pickup location with this id, retired or not; null for none. */
    public PickupLocation pickup(final String id) {
        if (id == null || pickupLocations == null) {
            return null;
        }
        return pickupLocations.stream().filter(location -> id.equals(location.getId())).findFirst().orElse(null);
    }

    /** The pickup locations a buyer may choose: every one not retired, in settings order. */
    @JsonIgnore
    public List<PickupLocation> getOpenPickups() {
        return pickupLocations == null ? List.of()
                : pickupLocations.stream().filter(location -> !location.isRetired()).toList();
    }
}
