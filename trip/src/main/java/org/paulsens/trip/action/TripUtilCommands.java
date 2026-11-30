package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.application.FacesMessage.Severity;
import jakarta.faces.context.FacesContext;
import jakarta.faces.model.SelectItem;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Array;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.dynamo.LocalMode;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.util.ScopeUtil;
import org.paulsens.trip.web.LocalRedirect;
import org.paulsens.trip.web.Sessions;
import org.primefaces.model.SortMeta;
import org.primefaces.model.SortOrder;

@Slf4j
@ApplicationScoped
@Named("tripUtil")
@SuppressWarnings("unused")
public class TripUtilCommands {
    /**
     * Whether this JVM is running on fake data rather than against AWS, for EL that must not fire in a
     * non-production deployment -- {@code #{tripUtil.local}}.
     *
     * <p>The motivating case is the analytics tag in {@code template.xhtml}: every local run, every
     * {@code TRIP_LOCAL_MODE=true} container and every webtest page load was reporting hits to the real Google
     * Analytics property, so the production numbers included test traffic. It also made the test suite wait on an
     * internet round trip for a script it had no interest in.
     *
     * @return {@code true} when {@link LocalMode} resolved this JVM to local mode.
     */
    public boolean isLocal() {
        return LocalMode.isLocal();
    }

    /**
     *  This method creates a {@code FacesMessage}.  It takes 3 String arguments: severity, summary, and detail.
     *
     *  @param  severity    "INFO", "WARN", "ERROR", or "FATAL".
     *  @param  summary     The message summary field.
     *  @param  detail      The message detail field.
     *
     *  @return A new instance of {@code jakarta.faces.application.FacesMessage}.
     */
    public FacesMessage createFacesMessage(final String severity, final String summary, final String detail) {
        final Severity sevObj;
        if ("WARN".equals(severity)) {
            sevObj = FacesMessage.SEVERITY_WARN;
        } else if ("ERROR".equals(severity)) {
            sevObj = FacesMessage.SEVERITY_ERROR;
        } else if ("FATAL".equals(severity)) {
            sevObj = FacesMessage.SEVERITY_FATAL;
        } else  {
            sevObj = FacesMessage.SEVERITY_INFO;
        }
        return new FacesMessage(sevObj, summary, detail);
    }

    /**
     * The page-side growls ({@code tripUtil.errorMsg("Not saved", "...")}), routed through
     * {@link PageFeedback#message} so a page's explanation is shown the same way a bean's is -- 55 pages
     * were passing one that never rendered.
     */
    public void infoMsg(final String summary, final String detail) {
        PageFeedback.info(summary, detail);
    }
    public void warnMsg(final String summary, final String detail) {
        PageFeedback.warn(summary, detail);
    }
    public void errorMsg(final String summary, final String detail) {
        PageFeedback.error(summary, detail);
    }
    public void fatalMsg(final String summary, final String detail) {
        PageFeedback.message(FacesMessage.SEVERITY_FATAL, summary, detail);
    }
    static void addFacesMessage(final Severity severity, final String summary, final String detail) {
        addMessage(null, new FacesMessage(severity, summary, detail));
    }

    /**
     * Use with {@link #createFacesMessage(String, String, String)} to create / send a message that is tied to
     * a clientId.
     * @param clientId  The clientId related to this message.
     * @param msg       The {@code FacesMessage}.
     */
    public static void addMessage(final String clientId, final FacesMessage msg) {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx != null) {
            ctx.addMessage(clientId, msg);
        } else {
            log.warn("ClientId '" + clientId + "' had message: '" + msg.getSummary()
                    + "', level: " + msg.getSeverity());
        }
    }

    /** Path + query of the current request (no scheme/host), the format {@code afterLoginURL} is stashed in. */
    public String currentPathAndQuery() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || !(ctx.getExternalContext().getRequest() instanceof HttpServletRequest req)) {
            return "/";
        }
        final String query = req.getQueryString();
        return req.getRequestURI() + ((query == null) ? "" : "?" + query);
    }

    /** Query parameters that say something ONCE (a growl) and must not ride a "come back here" redirect. */
    private static final Set<String> ONE_SHOT_PARAMS = Set.of(
            "info", "infoDetail", "warn", "warnDetail", "error", "errorDetail");

    /** View-map keys of a page's declared return target; {@code template.xhtml} seeds {@code qs}. */
    private static final String RETURN_QS = "qs";
    private static final String SWITCH_QS = "switchQs";
    private static final String RETURN_PAGE = "returnPage";
    private static final String FIRST_LOAD_QS = "qsFirstLoad";

    /**
     * Where an action in the page chrome (the organization selector, Back to Admin) sends the browser so the
     * person stays where they were. Such an action is a postback, and a postback carries no query string, so
     * "the current URL" is not in the request. It is what the page declared: {@link #declareReturn} for the
     * query parameters that identify the view, {@link #pinReturn} for a value the URL may not hold (a trip the
     * page resolved), {@link #declareReturnPage} for a different page altogether. {@code template.xhtml}'s
     * whole-query seed of {@code viewScope.qs} is only the default for a page that declared nothing.
     *
     * <p>Read from the view map HERE, never handed over as arguments by the page script: EL coerces a null
     * {@code String} argument to {@code ""}, which erased the difference between "this page declared no switch
     * query" and "it declared an empty one" and sent every switch back to a bare page (review, 2026-11-29).
     *
     * <p>The top bar used to rebuild the URL from the postback request, which lost {@code ?trip=}; the family
     * switcher went to a bare {@code /trip/itinerary.jsf} instead, where a member with no trip was handed the
     * registration form of whichever trip the resolver picked (2026-11-29).
     */
    public String returnTarget() {
        final Map<String, Object> view = viewMapOrEmpty();
        return returnUrl(text(view.get(RETURN_PAGE)), text(view.get(RETURN_QS)));
    }

    /**
     * {@link #returnTarget} for the family "Viewing:" switcher. A page that declared ({@link #declareReturn})
     * is taken at its word, an empty list included. One that did not loses {@code id}: on most pages it names
     * the person shown, an explicit {@code ?id=} outranks the switcher's selection
     * ({@code PersonCommands.getSubject}), and coming back with the old one would show the person just
     * switched AWAY from.
     */
    public String switchTarget() {
        final Map<String, Object> view = viewMapOrEmpty();
        final String declared = view.containsKey(SWITCH_QS) ? text(view.get(SWITCH_QS)) : null;
        return switchPersonUrl(text(view.get(RETURN_PAGE)), text(view.get(RETURN_QS)), declared);
    }

    /** {@code qs} on {@code page} (null: the current page), without the one-shot parameters; local only. */
    String returnUrl(final String page, final String qs) {
        return returnUrl(page, qs, ONE_SHOT_PARAMS);
    }

    /** As {@link #switchTarget}: {@code switchQs} when the page declared one (non-null), else qs minus id. */
    String switchPersonUrl(final String page, final String qs, final String switchQs) {
        if (switchQs != null) {
            return returnUrl(page, switchQs, ONE_SHOT_PARAMS);
        }
        final Set<String> dropped = new HashSet<>(ONE_SHOT_PARAMS);
        dropped.add("id");
        return returnUrl(page, qs, dropped);
    }

    /**
     * A page's DECLARATION of the query parameters that identify what it shows: the ones the top bar's actions
     * put back when they return here. Called first thing in the page's {@code initPage}:
     * {@code tripUtil.declareReturn("trip,tab");}. Parameters not named are left behind (a payment token, a
     * one-shot flag), which is the point: remembering the whole first-load query string is right most of the
     * time, and only the page knows the rest (owner design, 2026-11-29).
     *
     * <p>Safe wherever it sits: for a signed-out visitor it does nothing at all, so it never reads the view
     * map, which would mint a session on a public page (issue 19). It re-runs on every postback and always
     * filters the FIRST load's query, so it does not matter whether {@code template.xhtml} seeded
     * {@code viewScope.qs} before or after it. A person switch carries the same list without {@code id}.
     *
     * @param names  Comma-separated parameter names, in no particular order; blank for "none".
     */
    public void declareReturn(final String names) {
        declareReturn(names, withoutId(names));
    }

    /**
     * {@link #declareReturn(String)} for a page whose person switch carries something else than "the same
     * list without {@code id}": a page whose {@code id} is not a person (a trip, a photo) passes {@code "*"}
     * so the switch keeps it.
     *
     * @param switchNames  The names a family "Viewing:" switch carries; {@code "*"} for the same list as
     *                     {@code names}; blank for none.
     */
    public void declareReturn(final String names, final String switchNames) {
        final Map<String, Object> view = signedInViewMap();
        if (view == null) {
            return;
        }
        final String firstLoad = firstLoadQuery(FacesContext.getCurrentInstance(), view);
        final boolean same = switchNames != null && "*".equals(switchNames.trim());
        view.put(RETURN_QS, queryKeeping(firstLoad, names));
        view.put(SWITCH_QS, queryKeeping(firstLoad, same ? names : switchNames));
    }

    /**
     * Adds to the declared return target a value the URL may not hold: a page that resolved a trip nobody
     * named calls {@code tripUtil.pinReturn("trip", viewScope.theTripId);} after it pinned the id, on every
     * request (the declaration above it starts again from the first load's query each time). A blank value
     * changes nothing, so the page needs no guard; a signed-out visitor's view is never touched.
     */
    public void pinReturn(final String name, final String value) {
        final Map<String, Object> view = signedInViewMap();
        if (view == null) {
            return;
        }
        view.put(RETURN_QS, queryWith(text(view.get(RETURN_QS)), name, value));
        if (view.containsKey(SWITCH_QS)) {
            view.put(SWITCH_QS, queryWith(text(view.get(SWITCH_QS)), name, value));
        }
    }

    /**
     * Sends the top bar's actions to another page instead of back here: a page that makes no sense to return
     * to (a one-shot landing that redeems a token) or should not be re-entered under another identity names
     * {@code "/"}. The declared query still applies, so such a page usually declares none.
     */
    public void declareReturnPage(final String page) {
        final Map<String, Object> view = signedInViewMap();
        if (view != null) {
            view.put(RETURN_PAGE, page);
        }
    }

    private static String withoutId(final String names) {
        return names == null ? null : Arrays.stream(names.split(","))
                .map(String::trim).filter(name -> !"id".equals(name)).collect(Collectors.joining(","));
    }

    private static String text(final Object value) {
        return value == null ? null : value.toString();
    }

    /** The view map, or an empty one off a request: reading a return target never creates anything. */
    private static Map<String, Object> viewMapOrEmpty() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || ctx.getViewRoot() == null) {
            return Map.of();
        }
        final Map<String, Object> view = ctx.getViewRoot().getViewMap(false);
        return view == null ? Map.of() : view;
    }

    /** The view map of a SIGNED-IN request, created on demand; null for a visitor or off a request. */
    private static Map<String, Object> signedInViewMap() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || ctx.getViewRoot() == null || !signedIn(ctx)) {
            return null;
        }
        return ctx.getViewRoot().getViewMap(true);
    }

    private static boolean signedIn(final FacesContext ctx) {
        return ctx.getExternalContext().getSession(false) != null
                && ctx.getExternalContext().getSessionMap().get(PersonCommands.ACTIVE_USER_ID) != null;
    }

    /** The query string this view was first loaded with: a postback has none, so the first load's is kept. */
    private static String firstLoadQuery(final FacesContext ctx, final Map<String, Object> view) {
        if (!ctx.isPostback() && ctx.getExternalContext().getRequest() instanceof HttpServletRequest req) {
            view.put(FIRST_LOAD_QS, req.getQueryString() == null ? "" : req.getQueryString());
        }
        return (String) view.get(FIRST_LOAD_QS);
    }

    /** Only the parameters of {@code qs} that {@code names} lists, in their original order and encoding. */
    static String queryKeeping(final String qs, final String names) {
        if (names == null) {
            return "";
        }
        final Set<String> kept = Arrays.stream(names.split(",")).map(String::trim).collect(Collectors.toSet());
        return filterQuery(qs, kept::contains);
    }

    /**
     * {@code qs} with {@code name} set to {@code value}, replacing any value it had, and every other parameter
     * kept. A null or blank value leaves {@code qs} as it was.
     */
    static String queryWith(final String qs, final String name, final String value) {
        if (name == null || name.isBlank() || value == null || value.isBlank()) {
            return qs;
        }
        final String rest = filterQuery(qs, other -> !name.equals(other));
        final String pair = URLEncoder.encode(name, StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(value, StandardCharsets.UTF_8);
        return rest.isEmpty() ? pair : rest + "&" + pair;
    }

    private String returnUrl(final String page, final String qs, final Set<String> dropped) {
        final String declared = (page == null || page.isBlank()) ? currentPath() : page.trim();
        final String target = LocalRedirect.sanitizeLocalTarget(declared);
        if (target == null || target.indexOf('?') >= 0) {
            // Not a plain local path: home rather than a guess. A declared page carries its query in qs.
            return "/";
        }
        final String query = filterQuery(qs, name -> !dropped.contains(name));
        return query.isEmpty() ? target : target + "?" + query;
    }

    private String currentPath() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || !(ctx.getExternalContext().getRequest() instanceof HttpServletRequest req)) {
            return "/";
        }
        return req.getRequestURI();
    }

    /**
     * The ONE filter every return query goes through: the pairs of {@code qs} whose (decoded) name
     * {@code keepName} accepts, in their original order and encoding; empty when none remain. A query holding
     * a line break is dropped whole, and so is a pair whose name is not a valid escape: a mangled link
     * ({@code ?trip=x&50%off}) must not turn the page into a 500.
     */
    private static String filterQuery(final String qs, final Predicate<String> keepName) {
        if (qs == null || qs.indexOf('\r') >= 0 || qs.indexOf('\n') >= 0) {
            return "";
        }
        return Arrays.stream(qs.replaceFirst("^\\?", "").split("&"))
                .filter(pair -> !pair.isBlank() && keeps(keepName, paramName(pair)))
                .collect(Collectors.joining("&"));
    }

    private static boolean keeps(final Predicate<String> keepName, final String name) {
        return name != null && keepName.test(name);
    }

    /** The decoded parameter name of {@code name=value}; null when the name is not a decodable escape. */
    private static String paramName(final String pair) {
        final int eq = pair.indexOf('=');
        try {
            return URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
        } catch (final IllegalArgumentException ex) {
            return null;
        }
    }

    /**
     * The login URL for an auth redirect, carrying the return target as {@code ?to=} rather than trusting the
     * session alone: the stash-only flow lost the deep link whenever the session died between the gated page
     * and the end of login (a redeploy, or a user parked on the login screen past the session timeout) -- they
     * signed in fine and landed on the home page instead of where they were going.
     */
    public String loginUrl() {
        return "/account/login.jsf?to=" + URLEncoder.encode(currentPathAndQuery(), StandardCharsets.UTF_8);
    }

    /**
     * Where a page gate sends a SIGNED-IN user it refuses: home, with an error naming what the page needs.
     * The login page is the answer only for a visitor. Sending a signed-in user there looped, because
     * signing in again grants nothing and {@code ?to=} brings them straight back to the same refusal
     * (2026-09-24: a trip creator without tripFinAdmin could not reach the trip's money pages and saw only
     * the login screen, over and over).
     *
     * @param privName  The privilege base the page asked for (blank/null when it demands only a role).
     */
    public String notAllowedUrl(final String privName) {
        return "/?error=" + URLEncoder.encode(notAllowedMessage(privName), StandardCharsets.UTF_8);
    }

    /**
     * The refusal text for {@link #notAllowedUrl}, all in one summary: the growl never shows a detail. A trip
     * role is named as the trip editor labels it, so the user can ask for exactly that role.
     */
    static String notAllowedMessage(final String privName) {
        final String base = (privName == null) ? "" : privName.trim();
        final String roleName = OrgCommands.tripRoleName(base);
        final String description = PrivilegeCommands.canonicalDescription(base);
        if (roleName != null) {
            return Text.get("feedback.tripUtilCommands.needsRole", roleName);
        }
        if (!description.isEmpty()) {
            return Text.get("feedback.tripUtilCommands.needsPermission", Character.toLowerCase(description.charAt(0))
                    + description.substring(1));
        }
        return Text.get("feedback.tripUtilCommands.askAdmin");
    }

    /**
     * A value safe to drop into a query string. Free text reaches links unencoded otherwise: an ampersand
     * then ENDS the parameter and a plus arrives as a space, which is how a floor named "0 & Ground" became
     * a floor called "0 " and grew a phantom entry nobody could delete (2026-09-07).
     */
    public String encodeParam(final String value) {
        return (value == null) ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * {@code afterLoginURL} exposed as a form value so the STATELESS login pages carry it through their own
     * POSTs (an {@code h:inputHidden} re-stashes it into whatever session the POST lands on). The setter is
     * fed by a user-controlled field, so it accepts only same-site absolute paths -- anything else (foreign
     * hosts, protocol-relative {@code //}, backslash tricks) is dropped rather than becoming an open redirect.
     * An empty submitted value is a no-op: it must not wipe a stash some other page just set.
     */
    public String getReturnPath() {
        final Object stash = ScopeUtil.getInstance().getSessionMap(Sessions.AFTER_LOGIN_URL);
        return (stash == null) ? null : normalizeReturnPath(stash.toString());
    }

    public void setReturnPath(final String value) {
        final String clean = normalizeReturnPath(value);
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (clean != null && ctx != null) {
            ctx.getExternalContext().getSessionMap().put(Sessions.AFTER_LOGIN_URL, clean);
        }
    }

    /**
     * Where the browser says it came FROM, as a same-site path -- or null when that is unknown, foreign, or
     * useless as a return target (a login page, or this very page). Lets a form's Save send people back to
     * whatever page linked here instead of a hardcoded landing page. Null means "use your fallback": the
     * Referer header is optional and privacy settings routinely strip it, so callers must always have one.
     */
    public String refererPath() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        if (ctx == null || !(ctx.getExternalContext().getRequest() instanceof HttpServletRequest req)) {
            return null;
        }
        // The sign-in pages are already dropped by the normalizer; only "this very page" is left to refuse.
        final String referer = normalizeReturnPath(req.getHeader("Referer"));
        if (referer == null || referer.startsWith(req.getRequestURI())) {
            return null;
        }
        return referer;
    }

    /** {@code path} with an {@code info=} banner message appended (encoded), joining ? or &amp; correctly. */
    public String withInfo(final String path, final String message) {
        return path + (path.contains("?") ? "&" : "?") + "info="
                + URLEncoder.encode(message, StandardCharsets.UTF_8);
    }

    /**
     * The sign-in pages themselves, which can never be a sensible place to land AFTER signing in. The topbar's
     * Login link names whatever page it is on as the return target, and on Create Account that sent a visitor
     * who had typed the wrong address first, then signed in correctly, straight back to a "not yet registered"
     * form for the account they had just signed in to (2026-10-09).
     */
    private static final List<String> SIGN_IN_PAGES = List.of(
            "/account/login", "/account/createAccount", "/account/resetPass");

    /**
     * Same-site path+query from a stash or form value, or null when it cannot be trusted or would land on a
     * sign-in page. Absolute URLs (the legacy stash format every gated page writes) are reduced to their path;
     * everything else must already be an absolute path.
     *
     * <p>A value holding ANY control character is refused outright. Browsers delete tabs and line breaks from a
     * URL before they parse it, in a Location header and in a script's {@code window.location} assignment
     * alike, so {@code /<tab>/evil.example/login} passed the {@code //} check below as written and still sent
     * a freshly signed-in visitor to {@code //evil.example/login}.
     */
    static String normalizeReturnPath(final String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (raw.strip().chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        String path = raw.trim();
        if (path.startsWith("http://") || path.startsWith("https://")) {
            final int hostStart = path.indexOf("//") + 2;
            final int firstSlash = path.indexOf('/', hostStart);
            path = (firstSlash < 0) ? "/" : path.substring(firstSlash);
        }
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("\\")) {
            return null;
        }
        return isSignInPage(path) ? null : path;
    }

    private static boolean isSignInPage(final String path) {
        return SIGN_IN_PAGES.stream().anyMatch(path::startsWith);
    }

    public SortMeta sortBy(final String sortBy) {
        return SortMeta.builder()
                .field(sortBy)
                .order(SortOrder.ASCENDING)
                .build();
    }

    public <T> List<T> asList(final Collection<T> collection) {
        return (collection instanceof List) ? ((List<T>) collection) : new ArrayList<>(collection);
    }

    public boolean isEmpty(final Object listOrArray) {
        if (listOrArray == null) {
            return true;
        }
        if (listOrArray instanceof Collection<?>) {
            return ((Collection<?>) listOrArray).isEmpty();
        }
        if (listOrArray.getClass().isArray()) {
            return ((Object[]) listOrArray).length == 0;
        }
        return false;
    }

    /** A pattern's formatter in the request's language, so its month and day names are the reader's. */
    public DateTimeFormatter getDateTimeFormatter(final String pattern) {
        return DateTimeFormatter.ofPattern(pattern, RequestContext.currentLocale());
    }

    public String formatDateTime(final String pattern, final TemporalAccessor dateTime) {
        return getDateTimeFormatter(pattern).format(dateTime);
    }

    public LocalDateTime localDateTimeNow() {
        return LocalDateTime.now();
    }

    public ZonedDateTime withTimeZone(final LocalDateTime time, final String zoneId) {
        if (time == null) {
            return null;
        }
        final ZonedDateTime atUTC = time.atZone(ZoneId.of("UTC"));
        return zoneId == null ? atUTC : atUTC.withZoneSameInstant(ZoneId.of(zoneId));
    }

    public LocalDate localDateNow() {
        return LocalDate.now();
    }

    public LocalDateTime epochSecondsToUTCLocalDateTime(final Long epochSeconds) {
        return epochSeconds == null ? null : LocalDateTime.ofEpochSecond(epochSeconds, 0, ZoneOffset.UTC);
    }

    public <T> List<T> getMapValues(final Map<?, T> map) {
        return asList(map.values());
    }

    public static <T> List<T> arrayToList(final T[] arr) {
        if (arr == null || arr.length == 0) {
            return List.of();
        }
        return Arrays.asList(arr);
    }

    public SelectItem[] getSelectItems(final Collection<String> labels, final Collection<Object> values) {
        if ((labels == null) || (values == null)) {
            return new SelectItem[0];
        }
        final int len = labels.size();
        if (len != values.size()) {
            throw new IllegalArgumentException(
                    "'labels' and 'values' size must be equal length!");
        }
        final SelectItem[] options = (SelectItem[]) Array.newInstance(SelectItem.class, len);

        // Iterate through and create the SelectItems
        final Iterator<String> labelIT = labels.iterator();
        final Iterator<Object> valueIT = values.iterator();
        for (int idx = 0; idx < len; idx++) {
            options[idx] = new SelectItem(valueIT.next(), labelIT.next());
        }

        // Return the result
        return options;
    }

    /**
     * One named ajax callback param from a page's jsft script ({@code args.name} in the button's oncomplete):
     * how a dialog's Save says "keep me open" or "go here" after the server decided. A no-op outside an ajax
     * request.
     */
    public void setCallbackParam(final String name, final Object value) {
        PageFeedback.callbackParam(name, value);
    }

    /** The deployment's context path ("" at the root), for scripts composing an absolute page URL. */
    public String getContextPath() {
        final FacesContext ctx = FacesContext.getCurrentInstance();
        return (ctx == null) ? "" : ctx.getExternalContext().getRequestContextPath();
    }

    public void throwException(final String msg) {
        throw new RuntimeException(msg);
    }
}
