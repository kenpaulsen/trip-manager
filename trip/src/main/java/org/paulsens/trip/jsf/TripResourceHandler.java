package org.paulsens.trip.jsf;

import jakarta.faces.application.Resource;
import jakarta.faces.application.ResourceHandler;
import jakarta.faces.application.ResourceHandlerWrapper;
import jakarta.faces.context.FacesContext;

/**
 * Keeps the Editable Page route ({@code /p/*}, {@link TripViewHandler}) from serving resources.
 *
 * <p>The Faces Servlet asks the resource handler about a request before any view handler sees it, and Mojarra
 * answers from the path info alone, so {@code /p/jakarta.faces.resource/x.css} would be served: a second address
 * for every script and stylesheet, one that {@code SecurityHeadersFilter} (which knows a resource by its servlet
 * path) would not recognize. Saying "not a resource" on the route sends such a request through the ordinary
 * lifecycle instead, where the route's guard answers it as it answers any path that is not a page name: 404.
 *
 * <p>It also addresses the site's own scripts, stylesheets and images by their content ({@link VersionedResource}), so
 * a browser may keep them for a year without ever running a stale copy.
 */
public class TripResourceHandler extends ResourceHandlerWrapper {

    public TripResourceHandler(final ResourceHandler wrapped) {
        super(wrapped);
    }

    @Override
    public boolean isResourceRequest(final FacesContext context) {
        return !TripViewHandler.onRoute(context) && getWrapped().isResourceRequest(context);
    }

    @Override
    public Resource createResource(final String resourceName) {
        return VersionedResource.of(getWrapped().createResource(resourceName));
    }

    @Override
    public Resource createResource(final String resourceName, final String libraryName) {
        return VersionedResource.of(getWrapped().createResource(resourceName, libraryName));
    }

    @Override
    public Resource createResource(final String resourceName, final String libraryName, final String contentType) {
        return VersionedResource.of(getWrapped().createResource(resourceName, libraryName, contentType));
    }
}
