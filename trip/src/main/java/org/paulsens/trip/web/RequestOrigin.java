package org.paulsens.trip.web;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The origin a request came in on, as text: {@code scheme://host[:port]/context}. Spelled here for every caller
 * that must turn a site-relative path into a full web address (a local-mode picture's address, a link an admin
 * page hands to a payment provider, an address the API hands an app). The port is left out when it is the scheme's
 * own, or when the container reports none (zero or less).
 */
public final class RequestOrigin {

    private static final int HTTP_PORT = 80;
    private static final int HTTPS_PORT = 443;

    private RequestOrigin() {
    }

    /** The origin of {@code request}. */
    public static String of(final HttpServletRequest request) {
        return of(request.getScheme(), request.getServerName(), request.getServerPort(), request.getContextPath());
    }

    /** The origin made of a request's four parts, for a caller that holds them another way (a Faces context). */
    public static String of(final String scheme, final String host, final int port, final String contextPath) {
        final boolean ownPort = port <= 0 || ("http".equals(scheme) && port == HTTP_PORT)
                || ("https".equals(scheme) && port == HTTPS_PORT);
        return scheme + "://" + host + (ownPort ? "" : ":" + port) + (contextPath == null ? "" : contextPath);
    }
}
