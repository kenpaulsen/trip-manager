package org.paulsens.trip.jsf;

import jakarta.faces.application.Resource;
import jakarta.faces.application.ResourceWrapper;
import jakarta.faces.context.FacesContext;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.security.Digests;
import org.paulsens.trip.web.ContentAddress;

/**
 * One of the site's own scripts, stylesheets or images, addressed by its content: its URL carries {@code v=} and a
 * hash of its bytes, and a request that names the CURRENT hash may be cached for a year, unchanged
 * ({@code immutable}), so a returning visitor's browser asks nothing before it paints.
 *
 * <p>Why the hash and not a long age alone: {@code web.xml} keeps {@code defaultResourceMaxAge} at five minutes
 * because a script and the server command it calls once changed together, and a week-old cached copy called the old
 * command (2026-09-07). A URL that changes with the file cannot be stale: a deploy that changes a file changes its
 * address. A request whose {@code v} is missing or names another hash (a page rendered by the previous task during a
 * blue/green flip, asking this one) keeps the short age, so the old address is never pinned to the new bytes.
 *
 * <p>Only the libraries named in {@link #VERSIONED_LIBRARIES}: PrimeFaces' own resources already carry its release
 * as {@code v=}, and its dynamic content ({@code p:graphicImage} streams) is not a file.
 */
@Slf4j
final class VersionedResource extends ResourceWrapper {

    /** Our own resource libraries (the folders under {@code resources/}, and the Freya layout's jar). */
    static final Set<String> VERSIONED_LIBRARIES = Set.of("trip-js", "css", "images", "freya-layout");
    /** The query parameter that carries the hash; PrimeFaces uses the same name for its release. */
    static final String VERSION_PARAM = "v";
    /** Library/name to hash, for the life of the JVM: the image is immutable, and a deploy is a new JVM. */
    private static final Map<String, String> HASHES = new ConcurrentHashMap<>();

    private final String hash;

    private VersionedResource(final Resource wrapped, final String hash) {
        super(wrapped);
        this.hash = hash;
    }

    /** {@code resource} addressed by its content when it is one of ours and readable; otherwise itself. */
    static Resource of(final Resource resource) {
        // The null check is not redundant: Set.of answers contains(null) with a NullPointerException.
        if (resource == null || resource.getLibraryName() == null
                || !VERSIONED_LIBRARIES.contains(resource.getLibraryName())) {
            return resource;
        }
        final String hash = hashOf(resource);
        return hash == null ? resource : new VersionedResource(resource, hash);
    }

    @Override
    public String getRequestPath() {
        final String path = getWrapped().getRequestPath();
        return path + (path.indexOf('?') < 0 ? '?' : '&') + VERSION_PARAM + "=" + hash;
    }

    @Override
    public Map<String, String> getResponseHeaders() {
        final Map<String, String> headers = new HashMap<>(getWrapped().getResponseHeaders());
        final FacesContext context = FacesContext.getCurrentInstance();
        if (context != null
                && hash.equals(context.getExternalContext().getRequestParameterMap().get(VERSION_PARAM))) {
            headers.put("Cache-Control", ContentAddress.IMMUTABLE);
        }
        return headers;
    }

    String hash() {
        return hash;
    }

    /**
     * The resource's content hash, read once. Deliberately not {@code computeIfAbsent}: reading a stylesheet
     * evaluates the {@code #{resource[...]}} expressions inside it, which asks this class for the hash of each image
     * it names, and a nested {@code computeIfAbsent} on the same map throws.
     */
    private static String hashOf(final Resource resource) {
        final String key = resource.getLibraryName() + "/" + resource.getResourceName();
        final String known = HASHES.get(key);
        if (known != null) {
            return known;
        }
        final String hash = contentHash(resource);
        if (hash != null) {
            HASHES.putIfAbsent(key, hash);
        }
        return hash;
    }

    static String contentHash(final Resource resource) {
        try (InputStream in = resource.getInputStream()) {
            if (in == null) {
                return null;
            }
            return Digests.shortHash(in.readAllBytes(), ContentAddress.HASH_CHARS);
        } catch (final IOException | RuntimeException ex) {
            // An unreadable resource keeps its plain address and the short cache age: never a broken page.
            log.warn("Unable to hash resource " + resource.getLibraryName() + "/" + resource.getResourceName(), ex);
            return null;
        }
    }

    static void forgetHashes() {
        HASHES.clear();
    }
}
