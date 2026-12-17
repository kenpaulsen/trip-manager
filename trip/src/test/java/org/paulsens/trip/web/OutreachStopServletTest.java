package org.paulsens.trip.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.mockito.Mockito;
import org.paulsens.trip.action.TenancyFixtures;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.OutreachStop;
import org.paulsens.trip.model.Person;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertTrue;

/**
 * The stop page's button: a POST with the link's own code stops, anything else does not, and every answer is a
 * redirect to a fixed page address. Never a session.
 */
public class OutreachStopServletTest {

    @BeforeClass
    public void seed() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    private static HttpServletRequest post(final String org, final String person, final String code) {
        final HttpServletRequest req = Mockito.mock(HttpServletRequest.class);
        Mockito.when(req.getContextPath()).thenReturn("");
        Mockito.when(req.getParameter("org")).thenReturn(org);
        Mockito.when(req.getParameter("p")).thenReturn(person);
        Mockito.when(req.getParameter("c")).thenReturn(code);
        return req;
    }

    @Test
    public void theRightCodeStopsAndAWrongOneDoesNot() throws IOException {
        final String orgId = TenancyFixtures.org("Stop").getId().getValue();
        final Person.Id who = Person.Id.newInstance();
        DAO.getInstance().createOutreachStop(OutreachStop.builder().orgId(orgId).personId(who).code("abc").build());

        final HttpServletRequest wrong = post(orgId, who.getValue(), "nope");
        final HttpServletResponse wrongResp = Mockito.mock(HttpServletResponse.class);
        new OutreachStopServlet().doPost(wrong, wrongResp);
        Mockito.verify(wrongResp).setStatus(HttpServletResponse.SC_SEE_OTHER);
        Mockito.verify(wrongResp).setHeader("Location", "/account/stopEmails.jsf?bad=1");

        final HttpServletRequest right = post(orgId, who.getValue(), "abc");
        final HttpServletResponse rightResp = Mockito.mock(HttpServletResponse.class);
        new OutreachStopServlet().doPost(right, rightResp);
        Mockito.verify(rightResp).setHeader("Location", "/account/stopEmails.jsf?done=1");
        assertTrue(DAO.getInstance().getOutreachStop(orgId, who).orElseThrow().isStopped());
        Mockito.verify(right, Mockito.never()).getSession();
        Mockito.verify(right, Mockito.never()).getSession(Mockito.anyBoolean());
    }

    @Test
    public void nothingPostedReachesTheRedirect() throws IOException {
        final HttpServletResponse resp = Mockito.mock(HttpServletResponse.class);
        new OutreachStopServlet().doPost(post("https://evil.example\r\nX: y", "p", "c"), resp);
        Mockito.verify(resp).setHeader("Location", "/account/stopEmails.jsf?bad=1");
    }

    @Test
    public void aGetStopsNothingAndGoesToThePage() throws IOException {
        final HttpServletRequest req = post(null, null, null);
        final HttpServletResponse resp = Mockito.mock(HttpServletResponse.class);
        new OutreachStopServlet().doGet(req, resp);
        Mockito.verify(resp).sendRedirect("/account/stopEmails.jsf");
    }
}
