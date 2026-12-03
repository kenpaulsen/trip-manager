package org.paulsens.trip.site;

import java.util.Set;
import org.paulsens.trip.model.Trip;
import org.testng.Assert;
import org.testng.annotations.Test;

/** The stored form of a Trip Listings section's trip-partner picks. */
public class PartnerPicksTest {

    @Test
    public void parsesWholeOrgAndSingleTripPicks() {
        final PartnerPicks picks = PartnerPicks.parse(" org:o1 , trip:t1,org:o2,trip:t2 ");
        Assert.assertEquals(picks.orgs(), Set.of("o1", "o2"));
        Assert.assertEquals(picks.trips(), Set.of("t1", "t2"));
        Assert.assertFalse(picks.isEmpty());
        Assert.assertEquals(PartnerPicks.orgChoice("o1"), "org:o1");
        Assert.assertEquals(PartnerPicks.tripChoice("t1"), "trip:t1");
    }

    @Test
    public void blankAndUnknownValuesPickNothing() {
        Assert.assertTrue(PartnerPicks.parse(null).isEmpty());
        Assert.assertTrue(PartnerPicks.parse("  ").isEmpty());
        Assert.assertTrue(PartnerPicks.parse("o1,org:,trip:,person:p1").isEmpty(),
                "a bare id or an empty prefix is no pick");
        Assert.assertSame(PartnerPicks.parse(""), PartnerPicks.none());
        Assert.assertTrue(new PartnerPicks(null, null).isEmpty());
    }

    @Test
    public void picksATripByItsOrganizationOrByItself() {
        final Trip trip = Trip.builder().id("t1").build();
        trip.setOrgId("o1");
        Assert.assertTrue(PartnerPicks.parse("org:o1").picks(trip));
        Assert.assertTrue(PartnerPicks.parse("trip:t1").picks(trip));
        Assert.assertFalse(PartnerPicks.parse("org:o2,trip:t2").picks(trip));
        Assert.assertFalse(PartnerPicks.parse("org:o1").picks(null));
        trip.setOrgId(null);
        Assert.assertFalse(PartnerPicks.parse("org:o1").picks(trip), "a trip with no organization is no org's");
    }
}
