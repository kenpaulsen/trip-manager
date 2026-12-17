package org.paulsens.trip.web;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.paulsens.trip.action.TextCommands;
import org.paulsens.trip.model.Language;

/**
 * Serves {@code window.TripText}, the words a browser script shows ({@code docs/i18n.md}, "In a script"), as a
 * script file: {@code /trip-text.js?l={language}&v={hash}}, the address {@code #{text.scriptMessagesUrl}} writes
 * into every page's head. It used to be written into every page,
 * the same 17 KB again on every request; as a file whose address changes with its words, the browser keeps it for
 * a year (perf plan 2026-12-17, area 4).
 *
 * <p>Everything it needs is in the address, so it reads no session, creates none, and gives the same answer on
 * any task: a page rendered by the previous deploy still gets its words. Only a request naming the CURRENT hash
 * is cached for a year; another {@code v} (that previous deploy's) gets the bytes with a short age, so an old
 * address is never pinned to new words. A language this build does not speak is a 404. Nothing else the request
 * carries reaches the script: it is built from the bundles alone, once per language ({@link TextCommands#scriptFor}).
 */
public class TripTextServlet extends HttpServlet {

    /** The age of an answer to an address that is not the current one. */
    static final String SHORT = "public, max-age=300";

    @Override
    protected void doGet(final HttpServletRequest request, final HttpServletResponse response) throws IOException {
        final Optional<Language> language = Language.forTag(request.getParameter("l"));
        if (language.isEmpty()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        final TextCommands.Script script = TextCommands.scriptFor(language.get().getLocale());
        response.setStatus(HttpServletResponse.SC_OK);
        // The site sends nosniff: a script must say it is one.
        response.setContentType("text/javascript");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control",
                script.hash().equals(request.getParameter("v")) ? ContentAddress.IMMUTABLE : SHORT);
        response.getWriter().write(script.text());
    }
}
