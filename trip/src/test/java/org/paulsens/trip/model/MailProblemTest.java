package org.paulsens.trip.model;

import java.time.Instant;
import org.paulsens.trip.dynamo.DAO;
import org.testng.Assert;
import org.testng.annotations.Test;

public class MailProblemTest {

    @Test
    public void anAddressIsStoredBareTrimmedAndLowerCase() {
        Assert.assertEquals(MailProblem.addressOf("  Ann Lee <Ann.Lee@Example.COM> "), "ann.lee@example.com");
        Assert.assertEquals(MailProblem.addressOf(" B@x.org "), "b@x.org");
        Assert.assertNull(MailProblem.addressOf(null));
        Assert.assertNull(MailProblem.addressOf("   "));
        Assert.assertNull(MailProblem.addressOf("<>"));
        Assert.assertEquals(new MailProblem("C@X.org", MailProblem.Kind.BOUNCE, null, null, null).address(), "c@x.org");
    }

    @Test
    public void itRoundTripsAsJson() throws Exception {
        final MailProblem problem = new MailProblem("d@x.org", MailProblem.Kind.COMPLAINT,
                Instant.parse("2026-12-12T10:00:00Z"), "abuse", "m-1");
        final String json = DAO.getInstance().getMapper().writeValueAsString(problem);
        Assert.assertEquals(DAO.getInstance().getMapper().readValue(json, MailProblem.class), problem);
        Assert.assertFalse(DAO.getInstance().getMapper().writeValueAsString(
                new MailProblem("e@x.org", MailProblem.Kind.BOUNCE, null, null, null)).contains("detail"),
                "absent fields are left out");
    }
}
