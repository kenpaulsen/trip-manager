package org.paulsens.trip.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.model.store.OrderLine;
import org.paulsens.trip.model.store.PendingOrder;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * What the store added to three models that were there before it ({@code docs/store.md}, "Existing models"): a
 * pending order on a {@link Payment}, the order a {@link Transaction} belongs to, and the features a site
 * administrator turned on for an {@link Organization}. Each is setter-populated, outside its model's creator, so
 * that every existing constructor call stays as it was; these tests are what says the mapper still reads and
 * writes them, and that a row without one is unchanged.
 */
public class StoreFieldsOnSharedModelsTest {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 9, 2, 12, 0, 0);
    private static final Person.Id BUYER = Person.Id.from("7a1c5e9b-2d4f-4b6a-8c0e-3f5a7b9d1c2e");

    private final ObjectMapper mapper = DAO.createObjectMapper();

    // ------------------------------------------------------------------ Payment.order

    @Test
    public void aPaymentCarriesItsPendingOrderThroughTheMapper() throws IOException {
        final Payment payment = Payment.builder().paymentId("pay-1").orgId("org-1").payerId(BUYER)
                .totalChargedCents(4547L).createdAt(AT).build();
        assertFalse(payment.hasOrder(), "an ordinary payment pays for no order");
        assertNull(payment.getOrder());
        final JsonNode plain = mapper.valueToTree(payment);
        assertFalse(plain.has("order"), "and its row is the row it always was");
        assertFalse(plain.has("hasOrder") || plain.has("isOrder"), "hasOrder() is a question, never a stored property");

        final PendingOrder pending = PendingOrder.builder().orderId("20260902120000-pay-1").orderNumber("0902-7K3Q")
                .lines(List.of(OrderLine.builder().variantId("V1").title("Rosary").unitCents(1800L).quantity(2)
                        .build()))
                .subtotalCents(3600L).totalCents(3600L).createdAt(AT).build();
        payment.setOrder(pending);

        assertTrue(payment.hasOrder());
        final String json = mapper.writeValueAsString(payment);
        final Payment read = mapper.readValue(json, Payment.class);
        assertEquals(read, payment, "the setter-populated order is read back: " + json);
        assertTrue(read.hasOrder());
        assertEquals(read.getOrder(), pending);
        assertEquals(read.getOrder().getItemCount(), 2);
        assertNull(read.getTripId(), "a store payment has an organization and no trip");
        assertEquals(mapper.readTree(json).get("order").get("orderNumber").asText(), "0902-7K3Q");

        payment.setOrder(null);
        assertFalse(payment.hasOrder());
        assertEquals(mapper.readValue(mapper.writeValueAsString(payment), Payment.class), payment);
    }

    @Test
    public void aBuilderBuiltPaymentHasNoOrderAndEqualsTheNoArgOneButForItsId() {
        final Payment built = Payment.builder().paymentId("pay-x").build();
        final Payment blank = new Payment();
        assertNotNull(blank.getPaymentId(), "a payment always has an id");
        // The id is generated when none is given, so the two are compared with the same one.
        assertEquals(built, Payment.builder().paymentId("pay-x").build());
        assertFalse(built.hasOrder() || blank.hasOrder() || built.hasCheckout(), "neither rides along by default");
    }

    // ------------------------------------------------------------------ Transaction.storeOrderId

    @Test
    public void aTransactionNamesItsStoreOrderThroughTheMapperAndOnlyThroughTheSetter() throws IOException {
        final Transaction bill = new Transaction("tx-1", BUYER, null, Transaction.Type.Tx,
                Transaction.TransactionType.Bill, AT, -45.47f, "Store", "Order 0902-7K3Q");
        assertNull(bill.getStoreOrderId());
        assertFalse(mapper.valueToTree(bill).has("storeOrderId"), "absent on every row that is no store row");

        bill.setOrgId("org-1");
        bill.setStoreOrderId("20260902120000-pay-1");

        final Transaction read = mapper.readValue(mapper.writeValueAsString(bill), Transaction.class);
        assertEquals(read.getStoreOrderId(), "20260902120000-pay-1", "the mapper sets it through the setter");
        assertEquals(read.getOrgId(), "org-1");
        assertEquals(read, bill);

        // The documented trap: a copy made through a constructor drops both setter-populated fields.
        final Transaction rebuilt = new Transaction(bill.getTxId(), bill.getUserId(), bill.getGroupId(),
                bill.getType(), bill.getTxType(), bill.getTxDate(), bill.getAmount(), bill.getCategory(),
                bill.getNote());
        assertNull(rebuilt.getStoreOrderId(), "copy with the setter, never by rebuilding");
        rebuilt.setStoreOrderId(bill.getStoreOrderId());
        rebuilt.setOrgId(bill.getOrgId());
        assertEquals(rebuilt, bill);
    }

    // ------------------------------------------------------------------ Organization.optInFeatures

    @Test
    public void anOrganizationsOptInFeaturesAreEmptyByDefaultNeverNullAndAbsentFromTheRowWhenEmpty()
            throws IOException {
        final Organization org = Organization.builder().name("Acme").build();

        assertEquals(org.getOptInFeatures(), Set.of(), "off for every organization until turned on; never null");
        assertFalse(org.hasFeature(Organization.FEATURE_STORE));
        assertFalse(org.hasFeature(null));
        assertFalse(mapper.valueToTree(org).has("optInFeatures"), "a row nobody opted in stays as it was");
        assertEquals(org, mapper.readValue(mapper.writeValueAsString(org), Organization.class));
        assertEquals(Organization.FEATURE_STORE, "store", "the stored name");

        final Set<String> mine = new LinkedHashSet<>(Set.of(Organization.FEATURE_STORE));
        org.setOptInFeatures(mine);
        mine.clear();

        assertEquals(org.getOptInFeatures(), Set.of("store"), "a copy: the row never shares a caller's set");
        assertTrue(org.hasFeature("store"));
        assertFalse(org.hasFeature("shipping"), "a feature nobody turned on");
        assertThrows(UnsupportedOperationException.class, () -> org.getOptInFeatures().add("shipping"));
        final String json = mapper.writeValueAsString(org);
        assertEquals(mapper.readTree(json).get("optInFeatures").get(0).asText(), "store");
        final Organization read = mapper.readValue(json, Organization.class);
        assertEquals(read, org);
        assertTrue(read.hasFeature(Organization.FEATURE_STORE), "the setter-populated set is read back");

        org.setOptInFeatures(Set.of());
        assertFalse(mapper.valueToTree(org).has("optInFeatures"), "none is stored as absent");
        org.setOptInFeatures(null);
        assertEquals(org.getOptInFeatures(), Set.of());
    }

    /**
     * {@code mayGrant} answers an opt-in base by the feature ALONE: no allow-list offers it to an organization
     * without the feature (not the never-set one that allows everything else), and none withholds it from one
     * with it (not the empty one that allows nothing else).
     */
    @Test
    public void anOptInBaseIsGrantableByTheFeatureAloneWhateverTheAllowListSays() {
        final List<String> storeBases = List.of("storeAdmin", "storeItems");
        for (final String base : storeBases) {
            assertTrue(Organization.isOptInBase(base));
        }
        assertFalse(Organization.isOptInBase("peopleAdmin"));
        assertFalse(Organization.isOptInBase("tripMgr"));
        assertFalse(Organization.isOptInBase(null));
        assertFalse(Organization.isOptInBase(""));

        final Organization org = Organization.builder().name("Acme").build();
        for (final List<String> allowList : allowLists(storeBases)) {
            org.setGrantablePrivileges(allowList);
            org.setOptInFeatures(Set.of());
            for (final String base : storeBases) {
                assertFalse(org.mayGrant(base), base + " without the feature, allow-list " + allowList);
            }
            org.setOptInFeatures(Set.of(Organization.FEATURE_STORE));
            for (final String base : storeBases) {
                assertTrue(org.mayGrant(base), base + " with the feature, allow-list " + allowList);
            }
            assertEquals(org.mayGrant("peopleAdmin"), allowList == null || allowList.contains("peopleAdmin"),
                    "every other base still follows the allow-list: " + allowList);
        }
        org.setOptInFeatures(Set.of("somethingElse"));
        assertFalse(org.mayGrant("storeAdmin"), "another feature is not the store");
    }

    /** Never set (everything else allowed), empty (nothing), one that names another base, one naming the two. */
    private static List<List<String>> allowLists(final List<String> storeBases) {
        final List<List<String>> lists = new ArrayList<>();
        lists.add(null);
        lists.add(List.of());
        lists.add(List.of("peopleAdmin"));
        lists.add(storeBases);
        return lists;
    }
}
