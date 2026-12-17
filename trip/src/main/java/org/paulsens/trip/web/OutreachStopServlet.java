package org.paulsens.trip.web;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import org.paulsens.trip.action.OrgOutreachSender;

/**
 * The "Stop these emails" button of {@code /account/stopEmails.jsf}: a plain POST, so a visitor who is not signed
 * in stops an organization's outreach without a session ever being made (issue #19: the stop page is anonymous
 * and stateless, and a JSF postback would mint one). The page's own link only SHOWS the question; this POST is
 * what stops, so a mail scanner that opens every link stops nothing. A GET here stops nothing either.
 *
 * <p>Every answer is a redirect back to the page, which says what happened: stopped, or a link that did not
 * match. The redirect is a fixed path on this site (the app is served at the root); no request value picks where it
 * goes, so the "done" page names no organization.
 */
public class OutreachStopServlet extends HttpServlet {
    static final String PAGE = "/account/stopEmails.jsf";
    static final String DONE = PAGE + "?done=1";
    static final String BAD = PAGE + "?bad=1";

    @Override
    protected void doPost(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
        final boolean stopped = OrgOutreachSender.stop(req.getParameter("org"), req.getParameter("p"),
                req.getParameter("c"), Instant.now());
        resp.setStatus(HttpServletResponse.SC_SEE_OTHER);
        // A constant: no request value, not even the context path, reaches where the browser is sent.
        resp.setHeader("Location", stopped ? DONE : BAD);
    }

    @Override
    protected void doGet(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
        resp.sendRedirect(PAGE);
    }
}
