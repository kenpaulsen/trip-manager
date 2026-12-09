package org.paulsens.trip.store;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.model.store.FulfillmentMode;
import org.paulsens.trip.model.store.InventoryMode;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.PickupSnapshot;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxMode;
import org.testng.annotations.Test;

import static org.paulsens.trip.store.GoldenStore.DESK;
import static org.paulsens.trip.store.GoldenStore.ORG;
import static org.paulsens.trip.store.GoldenStore.ROSARY;
import static org.paulsens.trip.store.GoldenStore.line;
import static org.paulsens.trip.store.GoldenStore.productOf;
import static org.paulsens.trip.store.GoldenStore.settings;
import static org.paulsens.trip.store.GoldenStore.variantOf;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * The one switch from a store's modes to its modules ({@code docs/store.md}, "Plug-in seams"), and what the three
 * modules v1 ships promise: no tax, no stock tracking, pickup only.
 */
public class StoreModulesTest {

    private static final Map<TaxMode, Class<? extends TaxCalculator>> TAX = Map.of(TaxMode.NONE, NoTax.class,
            TaxMode.MANUAL, ManualTax.class);
    private static final Map<InventoryMode, Class<? extends InventoryModule>> INVENTORY = Map.of(
            InventoryMode.NONE, NoInventory.class);
    private static final Map<FulfillmentMode, Class<? extends FulfillmentModule>> FULFILLMENT = Map.of(
            FulfillmentMode.PICKUP, PickupFulfillment.class);

    @Test
    public void everyTaxModeHasItsCalculator() {
        for (final TaxMode mode : TaxMode.values()) {
            final StoreSettings collecting = settings();
            collecting.setTaxMode(mode);
            assertSame(StoreModules.tax(collecting).getClass(), TAX.get(mode), mode.name());
        }
    }

    @Test
    public void aStoreThatDoesNotCollectHasNoTaxWhateverModeIsStored() {
        final StoreSettings notCollecting = settings();
        notCollecting.setCollectsTax(false);
        assertEquals(notCollecting.getTaxMode(), TaxMode.MANUAL);
        assertSame(StoreModules.tax(notCollecting).getClass(), NoTax.class);
        assertSame(StoreModules.tax(null).getClass(), NoTax.class);
        assertSame(StoreModules.tax(StoreSettings.blank(ORG)).getClass(), NoTax.class);
    }

    @Test
    public void everyInventoryModeHasItsModule() {
        for (final InventoryMode mode : InventoryMode.values()) {
            final StoreSettings settings = settings();
            settings.setInventoryMode(mode);
            assertSame(StoreModules.inventory(settings).getClass(), INVENTORY.get(mode), mode.name());
        }
        final StoreSettings unset = settings();
        unset.setInventoryMode(null);
        assertSame(StoreModules.inventory(unset).getClass(), NoInventory.class);
        assertSame(StoreModules.inventory(null).getClass(), NoInventory.class);
    }

    @Test
    public void everyFulfillmentModeHasItsModule() {
        for (final FulfillmentMode mode : FulfillmentMode.values()) {
            final StoreSettings settings = settings();
            settings.setFulfillmentMode(mode);
            assertSame(StoreModules.fulfillment(settings).getClass(), FULFILLMENT.get(mode), mode.name());
        }
        final StoreSettings unset = settings();
        unset.setFulfillmentMode(null);
        assertSame(StoreModules.fulfillment(unset).getClass(), PickupFulfillment.class);
        assertSame(StoreModules.fulfillment(null).getClass(), PickupFulfillment.class);
    }

    @Test
    public void noInventoryAlwaysHasStock() {
        final InventoryModule inventory = new NoInventory();
        for (final int qty : new int[] {0, 1, 99, Integer.MAX_VALUE}) {
            final InventoryModule.Availability stock = inventory.availability(ORG, productOf(ROSARY),
                    variantOf(ROSARY), qty);
            assertTrue(stock.available());
            assertNull(stock.remaining(), "not tracked: no count to show");
            assertSame(stock, InventoryModule.Availability.untracked());
        }
        assertTrue(inventory.availability(null, null, null, 1).available());
    }

    /** Idempotent by order id: a second reserve, commit or release answers as the first did and changes nothing. */
    @Test
    public void noInventoryHoldsNothingHoweverOftenItIsAsked() {
        final InventoryModule inventory = new NoInventory();
        final String orderId = "20270210180000-pay-123";
        final List<CartLine> lines = List.of(line(ROSARY, 2));
        final Instant expiry = Instant.parse("2027-02-10T18:30:00Z");
        assertTrue(inventory.reserve(ORG, orderId, lines, expiry));
        assertTrue(inventory.reserve(ORG, orderId, lines, expiry));
        assertTrue(inventory.commit(ORG, orderId));
        assertTrue(inventory.commit(ORG, orderId));
        inventory.release(ORG, orderId);
        inventory.release(ORG, orderId);
        assertTrue(inventory.commit(ORG, "an-order-never-reserved"), "an expired reservation is tolerated");
        assertTrue(inventory.reserve(ORG, orderId, lines, expiry), "and a released order may be held again");
    }

    @Test
    public void pickupOffersOneFreeOptionPerOpenLocationTaxedWhereItIsHandedOver() {
        final StoreSettings settings = settings();
        final PickupLocation second = PickupLocation.builder().id("PKGDN00003").name("Airport Gate").ratePpm(70_000)
                .taxableOverrides(Map.of(TaxCategory.CLOTHING, Boolean.FALSE)).build();
        settings.getPickupLocations().add(second);
        final PickupLocation desk = settings.pickup(DESK);

        final List<FulfillmentOption> options = new PickupFulfillment().options(List.of(line(ROSARY, 1)), settings);
        assertEquals(options, List.of(
                new FulfillmentOption(DESK, "Welcome Desk", 0L, TaxDestination.of(desk), PickupSnapshot.of(desk)),
                new FulfillmentOption("PKGDN00003", "Airport Gate", 0L, TaxDestination.of(second),
                        PickupSnapshot.of(second))), "settings order, the retired location left out");
        final TaxDestination taxedAt = options.get(0).taxDestination();
        assertEquals(taxedAt.id(), DESK);
        assertEquals(taxedAt.ratePpm(), GoldenStore.RATE_PPM);
        assertEquals(taxedAt.jurisdictionLabel(), "Texas state and local sales tax");
        assertEquals(taxedAt.levels(), desk.getLevels());
        assertFalse(options.get(1).taxDestination().taxes(TaxCategory.CLOTHING));
        assertEquals(options.get(0).pickup().getLocationId(), DESK);
    }

    @Test
    public void pickupOffersNothingWithNoOpenLocation() {
        final StoreSettings settings = settings();
        settings.getPickupLocations().forEach(location -> location.setRetired(true));
        assertTrue(new PickupFulfillment().options(List.of(), settings).isEmpty());
        assertTrue(new PickupFulfillment().options(List.of(), StoreSettings.blank(ORG)).isEmpty());
        assertTrue(new PickupFulfillment().options(null, null).isEmpty());
    }

    @Test
    public void aDestinationTaxesACategoryByItsOwnAnswerElseTheDefault() {
        assertNull(TaxDestination.of(null));
        final TaxDestination plain = new TaxDestination("PK", "Somewhere", 50_000, null, null);
        assertTrue(plain.levels().isEmpty());
        assertTrue(plain.taxableOverrides().isEmpty());
        assertTrue(plain.taxes(TaxCategory.GENERAL));
        assertTrue(plain.taxes(TaxCategory.CLOTHING));
        assertTrue(plain.taxes(null), "no category reads as GENERAL");
        assertFalse(plain.taxes(TaxCategory.NON_TAXABLE));
        final TaxDestination own = new TaxDestination("PK", "Somewhere", 50_000, List.of(),
                Map.of(TaxCategory.FOOD, Boolean.FALSE, TaxCategory.BOOK, Boolean.TRUE));
        assertFalse(own.taxes(TaxCategory.FOOD));
        assertTrue(own.taxes(TaxCategory.BOOK));
        assertTrue(own.taxes(TaxCategory.DIGITAL));
    }
}
