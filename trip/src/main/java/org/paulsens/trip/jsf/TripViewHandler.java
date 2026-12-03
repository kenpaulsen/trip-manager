package org.paulsens.trip.jsf;

import jakarta.faces.application.ResourceHandler;
import jakarta.faces.application.ViewHandler;
import jakarta.faces.application.ViewHandlerWrapper;
import jakarta.faces.component.UIViewRoot;
import jakarta.faces.context.FacesContext;
import jakarta.faces.view.ViewDeclarationLanguage;
import java.util.Locale;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.content.OrgPageBootstrap;
import org.paulsens.trip.model.SitePage;

/**
 * Gives every view the language its request was resolved to ({@code docs/i18n.md}), and serves an organization
 * site's Editable Pages at their short address, {@code /p/{name}} ({@link SitePage#PATH}).
 *
 * <p><b>Language.</b> Faces would otherwise match the browser's {@code Accept-Language} against
 * {@code locale-config} by itself, which knows nothing of the visitor's explicit choice, the signed-in person's
 * preference or the languages this SITE offers. {@code SessionRecoveryFilter} has already weighed all of those
 * into {@code RequestContext.locale}; answering it here is what makes converters, PrimeFaces' client locale and
 * {@code #{view.locale}} agree with the words on the page, with no {@code f:view locale} in any template.
 *
 * <p><b>The page route.</b> The live {@code web.xml} maps the Faces Servlet to {@code /p/*} as well as to its
 * suffixes. A prefix mapping would, left to Mojarra, make EVERY view reachable under it
 * ({@code /p/admin/orgPages.xhtml}), so on a request whose servlet path is {@link #ROUTE} this handler answers
 * exactly one view, {@link #PAGE_VIEW}, whatever the rest of the path says, and never hands a view id to the
 * wrapped handler. What the path may contribute is a NAME: one segment that is a well-formed page name is put in
 * the request attribute {@link #PAGE_NAME_ATTRIBUTE}; anything else ({@code /p/a/b}, {@code /p/index.xhtml},
 * {@code /p/}) leaves it blank, and {@code page.xhtml} answers a blank or unknown name with its 404
 * ({@code orgPages.requestedName}, {@code WEB-INF/noSuchPage.xhtml}). The page's own gates (the org host, the
 * page's access) run exactly as they do for {@code /page.jsf?name=}, because it is the same view.
 *
 * <p>Going around the wrapped handler is not only the guard. Mojarra strips the mapping's prefix from a view id
 * with a plain {@code startsWith} ({@code MultiViewHandler.normalizeRequestURI}, 4.1.20), so on this route it
 * would turn {@code /page.xhtml} into {@code age.xhtml} and the path {@code /pricing} into {@code ricing}.
 *
 * <p>Three addresses Mojarra would build from the prefix mapping are put back in the site's one form: the
 * page's own form posts to {@code /p/{name}} (so a postback keeps both the short address and the name), any
 * other view is addressed by its {@code .jsf} suffix, and a resource keeps the address every other page gives
 * it ({@code /jakarta.faces.resource/x.jsf}), which is the one the cache headers and the content security
 * policy know. {@link TripResourceHandler} keeps the route from SERVING a resource.
 */
public class TripViewHandler extends ViewHandlerWrapper {

    /** The servlet path of the Editable Page route: {@link SitePage#PATH} without its trailing slash. */
    public static final String ROUTE = SitePage.PATH.substring(0, SitePage.PATH.length() - 1);

    /**
     * The request attribute holding the page name a route request asked for: blank when the path is not exactly
     * one well-formed name. Read through {@link #routedName}, which checks the request is on the route first: a
     * 404 here is forwarded to another view on the same request, attribute and all.
     */
    public static final String PAGE_NAME_ATTRIBUTE = "org.paulsens.trip.sitePageName";

    /** The one view the route serves. */
    static final String PAGE_VIEW = "/page.xhtml";

    private static final String VIEW_SUFFIX = ".xhtml";
    /** The suffix the site addresses its views and resources by. */
    private static final String ADDRESS_SUFFIX = ".jsf";
    private static final String ROUTE_RESOURCES = ROUTE + ResourceHandler.RESOURCE_IDENTIFIER + "/";

    public TripViewHandler(final ViewHandler wrapped) {
        super(wrapped);
    }

    @Override
    public Locale calculateLocale(final FacesContext context) {
        return RequestContext.currentLocale();
    }

    /** Whether the request came in through the Editable Page route. */
    public static boolean onRoute(final FacesContext context) {
        return ROUTE.equals(context.getExternalContext().getRequestServletPath());
    }

    /**
     * The page name a route request asked for, blank for a path that names none; null off the route, where the
     * name is the page's own business (its {@code name} parameter).
     */
    public static String routedName(final FacesContext context) {
        if (!onRoute(context)) {
            return null;
        }
        // Before the view is resolved (a form's action URL can be asked for early) the path itself answers.
        return context.getExternalContext().getRequestMap().get(PAGE_NAME_ATTRIBUTE) instanceof String published
                ? published : pageNameOf(context.getExternalContext().getRequestPathInfo());
    }

    /** The page name in a route's path info ({@code /mission}): its only segment when that is a page name. */
    static String pageNameOf(final String pathInfo) {
        final String segment = pathInfo == null || pathInfo.isEmpty() ? "" : pathInfo.substring(1);
        return OrgPageBootstrap.isPageName(segment) ? segment : "";
    }

    @Override
    public String deriveViewId(final FacesContext context, final String requestViewId) {
        return onRoute(context) ? routeView(context) : getWrapped().deriveViewId(context, requestViewId);
    }

    @Override
    public String deriveLogicalViewId(final FacesContext context, final String requestViewId) {
        return onRoute(context) ? routeView(context) : getWrapped().deriveLogicalViewId(context, requestViewId);
    }

    @Override
    public UIViewRoot createView(final FacesContext context, final String viewId) {
        return onRoute(context) ? pageLanguage(context).createView(context, routeView(context))
                : getWrapped().createView(context, viewId);
    }

    @Override
    public UIViewRoot restoreView(final FacesContext context, final String viewId) {
        return onRoute(context) ? pageLanguage(context).restoreView(context, routeView(context))
                : getWrapped().restoreView(context, viewId);
    }

    @Override
    public String getActionURL(final FacesContext context, final String viewId) {
        return onRoute(context)
                ? context.getExternalContext().getRequestContextPath() + routeAddress(routedName(context), viewId)
                : getWrapped().getActionURL(context, viewId);
    }

    @Override
    public String getResourceURL(final FacesContext context, final String path) {
        return getWrapped().getResourceURL(context, siteResource(path));
    }

    /** Publishes the name the path asked for and answers the route's only view. */
    private String routeView(final FacesContext context) {
        context.getExternalContext().getRequestMap().put(PAGE_NAME_ATTRIBUTE,
                pageNameOf(context.getExternalContext().getRequestPathInfo()));
        return PAGE_VIEW;
    }

    /** The page view's language, asked for by its own id: the wrapped handler would mangle it (class comment). */
    private ViewDeclarationLanguage pageLanguage(final FacesContext context) {
        return getWrapped().getViewDeclarationLanguage(context, PAGE_VIEW);
    }

    /**
     * Where a form on a route request posts for {@code viewId}: the page's short address when it is the page view
     * of a named page, else the view's ordinary suffix address (the page view with no name included: it has
     * nothing to post back to, and {@code /p/} would only be another spelling of nothing).
     */
    static String routeAddress(final String name, final String viewId) {
        if (PAGE_VIEW.equals(viewId) && name != null && !name.isEmpty()) {
            return SitePage.pathOf(name);
        }
        return viewId.endsWith(VIEW_SUFFIX)
                ? viewId.substring(0, viewId.length() - VIEW_SUFFIX.length()) + ADDRESS_SUFFIX : viewId;
    }

    /**
     * A resource address as every other page writes it. On the route Mojarra builds {@code /p/jakarta.faces
     * .resource/name?ln=lib} from the prefix mapping; the site's form is {@code /jakarta.faces.resource/name.jsf
     * ?ln=lib}. Anything else is returned as it came.
     */
    static String siteResource(final String path) {
        if (path == null || !path.startsWith(ROUTE_RESOURCES)) {
            return path;
        }
        final String resource = path.substring(ROUTE.length());
        final int query = resource.indexOf('?');
        return query < 0 ? resource + ADDRESS_SUFFIX
                : resource.substring(0, query) + ADDRESS_SUFFIX + resource.substring(query);
    }
}
