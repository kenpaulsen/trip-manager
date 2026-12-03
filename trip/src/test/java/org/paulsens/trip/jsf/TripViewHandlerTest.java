package org.paulsens.trip.jsf;

import jakarta.faces.application.ViewHandler;
import jakarta.faces.component.UIViewRoot;
import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.FacesContext;
import jakarta.faces.view.ViewDeclarationLanguage;
import java.util.HashMap;
import java.util.Map;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * {@link TripViewHandler}'s Editable Page route, {@code /p/{name}}.
 *
 * <p>The guard is the point: the live {@code web.xml} maps the Faces Servlet to {@code /p/*}, and a prefix mapping
 * left to Mojarra serves every view under it. These tests hold the handler to ONE view on that servlet path,
 * whatever the rest of the path spells, and to never handing the wrapped handler a view id there (it would
 * strip the {@code /p} off {@code /page.xhtml}). What Mojarra itself does with the answers is pinned in the
 * browser by the webtests' {@code SitePageRoutingPwIT}.
 */
public class TripViewHandlerTest {

    private ViewHandler wrapped;
    private ViewDeclarationLanguage language;
    private TripViewHandler handler;

    /** Fresh mocks per test: TestNG shares the instance, and the "never the wrapped handler" checks count calls. */
    @BeforeMethod
    void freshHandler() {
        wrapped = Mockito.mock(ViewHandler.class);
        language = Mockito.mock(ViewDeclarationLanguage.class);
        handler = new TripViewHandler(wrapped);
    }

    /** Path info under the route, and the page name it may contribute (blank: none, which the page answers 404). */
    @DataProvider
    public Object[][] paths() {
        return new Object[][] {
            {"/mission", "mission"},
            {"/pricing", "pricing"},
            {"/dm-day1", "dm-day1"},
            {null, ""},
            {"", ""},
            {"/", ""},
            {"/mission/", ""},
            {"/a/b", ""},
            {"/Mission", ""},
            {"/mission.jsf", ""},
            {"/index.xhtml", ""},
            {"/page.xhtml", ""},
            {"/admin/orgPages.xhtml", ""},
            {"/account/login.xhtml", ""},
            {"/dm/index.xhtml", ""},
            {"/WEB-INF/template.xhtml", ""},
            {"/jakarta.faces.resource/css/site.css", ""},
            {"/../admin/orgPages", ""},
            {"/mission name", ""},
        };
    }

    @Test(dataProvider = "paths")
    public void theRouteAnswersOnlyThePageViewAndOnlyAPageName(final String pathInfo, final String name) {
        final Map<String, Object> request = new HashMap<>();
        final FacesContext ctx = context("/p", pathInfo, request);
        final UIViewRoot created = Mockito.mock(UIViewRoot.class);
        final UIViewRoot restored = Mockito.mock(UIViewRoot.class);
        Mockito.when(wrapped.getViewDeclarationLanguage(ctx, TripViewHandler.PAGE_VIEW)).thenReturn(language);
        Mockito.when(language.createView(ctx, TripViewHandler.PAGE_VIEW)).thenReturn(created);
        Mockito.when(language.restoreView(ctx, TripViewHandler.PAGE_VIEW)).thenReturn(restored);

        Assert.assertEquals(handler.deriveLogicalViewId(ctx, pathInfo), TripViewHandler.PAGE_VIEW);
        Assert.assertEquals(request.get(TripViewHandler.PAGE_NAME_ATTRIBUTE), name, "the name the path contributes");
        Assert.assertEquals(handler.deriveViewId(ctx, pathInfo), TripViewHandler.PAGE_VIEW);
        Assert.assertSame(handler.createView(ctx, pathInfo), created, "a GET builds the page view");
        Assert.assertSame(handler.createView(ctx, "/admin/orgPages.xhtml"), created, "whatever id it is handed");
        Assert.assertSame(handler.restoreView(ctx, pathInfo), restored, "a postback restores the page view");
        Assert.assertEquals(TripViewHandler.routedName(ctx), name);
        Assert.assertEquals(TripViewHandler.routedName(context("/p", pathInfo, new HashMap<>())), name,
                "and before the view is resolved, from the path itself");

        // Never the wrapped handler's own derivation: on a /p mapping it would strip "/p" from "/page.xhtml".
        Mockito.verify(wrapped, Mockito.never()).deriveViewId(Mockito.any(), Mockito.any());
        Mockito.verify(wrapped, Mockito.never()).deriveLogicalViewId(Mockito.any(), Mockito.any());
        Mockito.verify(wrapped, Mockito.never()).createView(Mockito.any(), Mockito.any());
        Mockito.verify(wrapped, Mockito.never()).restoreView(Mockito.any(), Mockito.any());
        Mockito.verify(wrapped, Mockito.never()).getViewDeclarationLanguage(Mockito.any(),
                Mockito.argThat(viewId -> !TripViewHandler.PAGE_VIEW.equals(viewId)));
    }

    @Test
    public void offTheRouteEveryViewIsTheWrappedHandlersBusiness() {
        final Map<String, Object> request = new HashMap<>();
        final FacesContext ctx = context("/admin/orgPages.jsf", null, request);
        final UIViewRoot root = Mockito.mock(UIViewRoot.class);
        Mockito.when(wrapped.deriveViewId(ctx, "/admin/orgPages.jsf")).thenReturn("/admin/orgPages.xhtml");
        Mockito.when(wrapped.deriveLogicalViewId(ctx, "/admin/orgPages.jsf")).thenReturn("/admin/orgPages.xhtml");
        Mockito.when(wrapped.createView(ctx, "/admin/orgPages.xhtml")).thenReturn(root);
        Mockito.when(wrapped.restoreView(ctx, "/admin/orgPages.jsf")).thenReturn(root);
        Mockito.when(wrapped.getActionURL(ctx, "/admin/orgPages.xhtml")).thenReturn("/admin/orgPages.jsf");

        Assert.assertEquals(handler.deriveViewId(ctx, "/admin/orgPages.jsf"), "/admin/orgPages.xhtml");
        Assert.assertEquals(handler.deriveLogicalViewId(ctx, "/admin/orgPages.jsf"), "/admin/orgPages.xhtml");
        Assert.assertSame(handler.createView(ctx, "/admin/orgPages.xhtml"), root);
        Assert.assertSame(handler.restoreView(ctx, "/admin/orgPages.jsf"), root);
        Assert.assertEquals(handler.getActionURL(ctx, "/admin/orgPages.xhtml"), "/admin/orgPages.jsf");
        Assert.assertNull(TripViewHandler.routedName(ctx), "no route, no routed name: the page reads its parameter");
        Assert.assertTrue(request.isEmpty(), "and nothing is published");
        Assert.assertFalse(TripViewHandler.onRoute(context("/page.jsf", null, request)));
        Assert.assertFalse(TripViewHandler.onRoute(context("/pay", "/mission", request)), "a longer path is not it");
        Assert.assertFalse(TripViewHandler.onRoute(context(null, "/mission", request)));
    }

    @Test
    public void aPostbackOnTheRouteGoesToTheShortAddressAndOtherViewsToTheirOwn() {
        final FacesContext named = context("/p", "/mission", new HashMap<>());
        Assert.assertEquals(handler.getActionURL(named, TripViewHandler.PAGE_VIEW), "/p/mission");
        Assert.assertEquals(handler.getActionURL(named, "/account/login.xhtml"), "/account/login.jsf",
                "another view is addressed as everywhere else, never under the route");
        Assert.assertEquals(handler.getActionURL(named, "/pay/index.xhtml"), "/pay/index.jsf");
        final FacesContext unnamed = context("/p", "/a/b", new HashMap<>());
        Assert.assertEquals(handler.getActionURL(unnamed, TripViewHandler.PAGE_VIEW), "/page.jsf",
                "no name, nothing under the route to post to");
        Mockito.verify(wrapped, Mockito.never()).getActionURL(Mockito.any(), Mockito.any());

        Assert.assertEquals(TripViewHandler.routeAddress(null, TripViewHandler.PAGE_VIEW), "/page.jsf");
        Assert.assertEquals(TripViewHandler.routeAddress("mission", "/health"), "/health", "no suffix to swap");
    }

    @Test
    public void aResourceKeepsTheAddressEveryOtherPageGivesIt() {
        final FacesContext ctx = context("/p", "/mission", new HashMap<>());
        Mockito.when(wrapped.getResourceURL(Mockito.eq(ctx), Mockito.anyString()))
                .thenAnswer(call -> "/ctx" + call.getArgument(1));
        Assert.assertEquals(handler.getResourceURL(ctx, "/p/jakarta.faces.resource/css/site.css?ln=trip&v=3"),
                "/ctx/jakarta.faces.resource/css/site.css.jsf?ln=trip&v=3");
        Assert.assertEquals(handler.getResourceURL(ctx, "/p/jakarta.faces.resource/faces.js"),
                "/ctx/jakarta.faces.resource/faces.js.jsf");
        Assert.assertEquals(handler.getResourceURL(ctx, "/jakarta.faces.resource/css/site.css.jsf?ln=trip"),
                "/ctx/jakarta.faces.resource/css/site.css.jsf?ln=trip", "the site's own form passes through");
        Assert.assertEquals(handler.getResourceURL(ctx, "/p/mission"), "/ctx/p/mission", "a page is no resource");
        Assert.assertNull(TripViewHandler.siteResource(null));
    }

    @Test
    public void theLocaleIsTheRequestsResolvedOne() {
        Assert.assertNotNull(handler.calculateLocale(context("/index.jsf", null, new HashMap<>())));
    }

    static FacesContext context(final String servletPath, final String pathInfo, final Map<String, Object> request) {
        final ExternalContext external = Mockito.mock(ExternalContext.class);
        Mockito.when(external.getRequestServletPath()).thenReturn(servletPath);
        Mockito.when(external.getRequestPathInfo()).thenReturn(pathInfo);
        Mockito.when(external.getRequestContextPath()).thenReturn("");
        Mockito.when(external.getRequestMap()).thenReturn(request);
        final FacesContext ctx = Mockito.mock(FacesContext.class);
        Mockito.when(ctx.getExternalContext()).thenReturn(external);
        return ctx;
    }
}
