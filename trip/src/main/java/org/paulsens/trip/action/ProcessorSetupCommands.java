package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Payment;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripPaymentConfig;
import org.paulsens.trip.pay.KeySet;
import org.paulsens.trip.pay.PaymentMethods;
import org.paulsens.trip.pay.PricedMethod;
import org.paulsens.trip.pay.ProcessorPing;
import org.paulsens.trip.pay.ProcessorSetup;
import org.paulsens.trip.pay.ProcessorSetup.SetState;
import org.paulsens.trip.security.ProcessorSecrets;
import org.paulsens.trip.security.SecretHints;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * The organization processor page's setup checklist, its Save, its tests and its Go live, exposed as
 * {@code #{procSetup}} ({@code admin/orgProcessors.xhtml}). The checklist rule is {@link ProcessorSetup}'s; this bean
 * feeds it what is stored, and every read and write checks the caller may manage the organization's processors
 * ({@link #mayManage}, the one rule of who that is) and goes through the (org, config) composite get, so another
 * organization's config simply misses.
 *
 * <p>A config's MODE moves only here, through {@link #goLive} and {@link #useTestKeys}: the page's Save never sends
 * it. Going live tests the live keys and the live webhook endpoint at the click and switches only when both pass,
 * so no stored "tested" flag can go stale after a key is rotated.
 *
 * <p>Here rather than on {@code OrgCommands}, which sits at the checkstyle line cap.
 */
@Slf4j
@Named("procSetup")
@ApplicationScoped
public class ProcessorSetupCommands {
    static final String METHOD_BPS = "procMethodBps_";
    static final String METHOD_FIXED = "procMethodFixed_";
    static final String METHOD_CAP = "procMethodCap_";

    /** The page's names for the four stored secrets it may show a hint of, and where each is stored. */
    private static final Map<String, String> HINT_FIELDS = Map.of(
            "testSecret", KeySet.TEST.secretField(), "liveSecret", KeySet.LIVE.secretField(),
            "testHook", KeySet.TEST.webhookField(), "liveHook", KeySet.LIVE.webhookField());

    private final Supplier<Caller> callerSource;
    private final OrgCommands orgs;
    private final ProcessorPing ping;
    private final ProcessorKeyGuard keys;

    public ProcessorSetupCommands() {
        this(Caller::current);
    }

    /** Test seam: {@code Caller.current()} needs a FacesContext. */
    public ProcessorSetupCommands(final Supplier<Caller> callerSource) {
        this(callerSource, new ProcessorPing());
    }

    /** Test seam: a ping pointed at a local Stripe fake. */
    ProcessorSetupCommands(final Supplier<Caller> callerSource, final ProcessorPing ping) {
        this.callerSource = callerSource;
        this.orgs = new OrgCommands(callerSource);
        this.ping = ping;
        this.keys = new ProcessorKeyGuard(ping);
    }

    /**
     * Whether the signed-in person may manage this organization's payment processors: the Payment Processors page
     * and its Dashboard card, and every read and write behind them (the configs, their stored-secret hints, a Save
     * with its keys, the tests, Go live and the way back, the wallet domain, the organization's default processor).
     * An admin of the organization ({@link OrgCommands#canManageOrg}, a site admin among them), or a holder of
     * {@code paymentsAdmin} scoped to THIS organization: the person an organization names to run its payments, who
     * need not be an admin of everything else it has.
     *
     * <p>THE rule. The pages ask it as {@code #{procSetup.mayManage(orgId)}}, and every command here and on
     * {@link OrgCommands} asks it again, so changing who manages processors means changing this method alone. A
     * null or blank organization is manageable by nobody, and that is settled before anything a site admin would
     * pass. The grant counts for its own organization only. Removing a config is not part of it: that stays a site
     * admin's ({@link OrgCommands#deleteProcessorConfig}).
     */
    public boolean mayManage(final String orgId) {
        return mayManage(orgs, orgId);
    }

    /** {@link #mayManage(String)} for {@link OrgCommands}, which sits at the checkstyle line cap. */
    static boolean mayManage(final OrgCommands orgs, final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return false;
        }
        final Caller caller = orgs.caller();
        return caller.isAuthenticated()
                && (orgs.canManageOrg(orgId) || caller.has(PrivilegeCommands.PAYMENTS_ADMIN, orgId.trim()));
    }

    /** A saved config's checklist, for the page's list of processors. Null config: only the name step. */
    public ProcessorSetup of(final PaymentProcessorConfig config) {
        if (config == null) {
            return ProcessorSetup.of(null, null, null, SetState.NONE, SetState.NONE, false);
        }
        final Map<String, String> secrets = ProcessorSecrets.getInstance().get(config.getId().getValue());
        return ProcessorSetup.of(config.getType(), config.getMode(), config.getLabel(),
                setState(KeySet.TEST, KeySet.TEST.publicId(config), secrets),
                setState(KeySet.LIVE, KeySet.LIVE.publicId(config), secrets), config.isEnabled());
    }

    /**
     * The config the page opens on: the first (in the page's label order) with a step to do now, else the first,
     * else null (none yet). Through {@link OrgCommands#getProcessorConfigs}, so an outsider gets null.
     */
    public String firstToOpen(final String orgId) {
        final List<PaymentProcessorConfig> configs = orgs.getProcessorConfigs(orgId);
        return configs.stream().filter(c -> of(c).current() != null).findFirst()
                .or(() -> configs.stream().findFirst())
                .map(c -> c.getId().getValue()).orElse(null);
    }

    /**
     * The checklist of the config the page is EDITING, from the page's own values rather than the stored row: a
     * new config has no row yet, and after a refused Save the page still shows what was typed, so the step that
     * refusal points at is the one that opens. Secrets come from the store (they are write-only).
     */
    public ProcessorSetup editing(final String configId, final String typeName, final String modeName,
            final String label, final String livePub, final String testPub, final boolean enabled) {
        final boolean saved = configId != null && !configId.isBlank();
        final Map<String, String> secrets = saved ? ProcessorSecrets.getInstance().get(configId.trim()) : Map.of();
        final PaymentProcessorConfig.ProcessorMode mode = "LIVE".equalsIgnoreCase(modeName)
                ? PaymentProcessorConfig.ProcessorMode.LIVE : PaymentProcessorConfig.ProcessorMode.SANDBOX;
        return ProcessorSetup.of(parseType(typeName), mode, label, setState(KeySet.TEST, testPub, secrets),
                setState(KeySet.LIVE, livePub, secrets), enabled);
    }

    private static SetState setState(final KeySet set, final String pub, final Map<String, String> secrets) {
        final String hook = secrets.get(set.webhookField());
        return new SetState(pub, SecretHints.mask(secrets.get(set.secretField())), hook != null && !hook.isBlank());
    }

    /**
     * What the page shows of one config's stored secrets ({@link SecretHints#mask}: {@code sk_test_…a1b2}), by the
     * page's four names ({@code testSecret}, {@code liveSecret}, {@code testHook}, {@code liveHook}); a name with
     * nothing stored is absent, so it reads null. Empty for a new config, or when the caller may not manage this
     * organization's processors. ONE call per render (the page keeps it in requestScope): each field reads it up to
     * four times. The secrets themselves never leave.
     */
    public Map<String, String> secretHints(final String orgId, final String configId) {
        if (configId == null || configId.isBlank() || !mayManage(orgId)
                || orgs.findProcessorConfig(orgId, configId) == null) {
            return Map.of();
        }
        final Map<String, String> stored = ProcessorSecrets.getInstance().get(configId.trim());
        final Map<String, String> hints = new LinkedHashMap<>();
        HINT_FIELDS.forEach((name, field) -> putHint(hints, name, stored.get(field)));
        return Map.copyOf(hints);
    }

    private static void putHint(final Map<String, String> hints, final String name, final String secret) {
        final String hint = SecretHints.mask(secret);
        if (hint != null) {
            hints.put(name, hint);
        }
    }

    /** The Test button of a key step: {@code keySet} is TEST or LIVE (the button's f:param). */
    public boolean test(final String orgId, final String configId, final String keySet) {
        return orgs.testProcessorConnection(orgId, configId, KeySet.named(keySet).isTest());
    }

    /**
     * The Check endpoint button of a webhook step: whether Stripe has this config's endpoint, enabled, with the
     * events the app needs, in the {@code keySet}'s mode (TEST or LIVE). The outcome lands in a growl.
     */
    public boolean checkWebhook(final String orgId, final String configId, final String keySet) {
        final PaymentProcessorConfig config = managed(orgId, configId);
        if (config == null) {
            return false;
        }
        final KeySet set = KeySet.named(keySet);
        final String problem = endpointProblem(config, set);
        if (problem != null) {
            PageFeedback.error(Text.get("feedback.processorSetup.endpointFailed", problem));
            return false;
        }
        PageFeedback.info(Text.get(set.isTest() ? "feedback.processorSetup.endpointOkTest"
                : "feedback.processorSetup.endpointOkLive", config.getLabel()));
        return true;
    }

    /**
     * Go live: travelers' payments switch to the live keys. Refused (growled, mode unchanged) unless the live steps
     * are done, the live keys pass Test and, for Stripe, the live webhook endpoint passes its check, both run NOW,
     * and no payment that could still reach the processor was started before payments recorded their key set.
     */
    public boolean goLive(final String orgId, final String configId) {
        final PaymentProcessorConfig config = managed(orgId, configId);
        if (config == null) {
            return false;
        }
        if (config.getMode() == PaymentProcessorConfig.ProcessorMode.LIVE) {
            PageFeedback.info(Text.get("feedback.processorSetup.alreadyLive", config.getLabel()));
            return true;
        }
        if (!of(config).goLiveReady()) {
            return refuse(Text.get("feedback.processorSetup.liveStepsFirst"));
        }
        final String secret = ProcessorSecrets.getInstance().get(config.getId().getValue())
                .get(KeySet.LIVE.secretField());
        final String keyProblem = ping.ping(config, false, secret);
        if (keyProblem != null) {
            return refuse(Text.get("feedback.processorSetup.liveKeysFailed", keyProblem));
        }
        final String hookProblem = endpointProblem(config, KeySet.LIVE);
        if (hookProblem != null) {
            return refuse(Text.get("feedback.processorSetup.endpointFailed", hookProblem));
        }
        return switchMode(orgId, config, PaymentProcessorConfig.ProcessorMode.LIVE);
    }

    /**
     * Back to Sandbox: travelers' payments use the test keys again. Needs only a complete test set (no test runs,
     * so getting back is always easy) and, like {@link #goLive}, no unstamped payment still in flight.
     */
    public boolean useTestKeys(final String orgId, final String configId) {
        final PaymentProcessorConfig config = managed(orgId, configId);
        if (config == null) {
            return false;
        }
        if (config.getMode() != PaymentProcessorConfig.ProcessorMode.LIVE) {
            PageFeedback.info(Text.get("feedback.processorSetup.alreadyTest", config.getLabel()));
            return true;
        }
        if (!"DONE".equals(of(config).state(ProcessorSetup.TEST_KEYS))) {
            return refuse(Text.get("feedback.processorSetup.testKeysFirst"));
        }
        return switchMode(orgId, config, PaymentProcessorConfig.ProcessorMode.SANDBOX);
    }

    private boolean switchMode(final String orgId, final PaymentProcessorConfig config,
            final PaymentProcessorConfig.ProcessorMode mode) {
        final long inFlight = openUnstampedPayments(config.getId().getValue());
        if (inFlight > 0) {
            return refuse(Text.get("feedback.processorSetup.openPayments", inFlight));
        }
        config.setMode(mode);
        try {
            if (!Boolean.TRUE.equals(DAO.getInstance().savePaymentProcessorConfig(config))) {
                return refuse(Text.get("feedback.orgCommands.reloadConfig"));
            }
        } catch (final ConditionalCheckFailedException ex) {
            return refuse(Text.get("feedback.orgCommands.reloadConfig"));
        } catch (final RuntimeException | IOException ex) {
            log.error("Unable to switch processor config {} to {}", config.getId(), mode, ex);
            return refuse(Text.get("feedback.orgCommands.processorSaveFailed", ex.getMessage()));
        }
        final boolean live = mode == PaymentProcessorConfig.ProcessorMode.LIVE;
        orgs.audit(callerSource.get(), orgs.findOrganization(orgId), "Processor config '" + config.getLabel()
                + "' " + (live ? "went LIVE: travelers' payments use its live keys"
                        : "switched back to SANDBOX: travelers' payments use its test keys"));
        PageFeedback.info(Text.get(live ? "feedback.processorSetup.wentLive" : "feedback.processorSetup.backToTest",
                config.getLabel()));
        return true;
    }

    /**
     * Payments on this config that may still reach the processor (CREATED, or CAPTURED and held) and were started
     * before payments recorded their key set: {@code KeySet.of} reads such a payment by the config's CURRENT mode, so
     * switching it would send the payment's next call to the other set. Sandbox payments always use the test set and
     * do not count. The payments table is small; the webhook scans it the same way.
     */
    long openUnstampedPayments(final String configId) {
        return DAO.getInstance().getAllPayments().stream()
                .filter(p -> configId.equals(p.getProcessorConfigId()) && p.getTestKeys() == null && !p.isSandbox())
                .filter(Payment::isOpen)
                .count();
    }

    private String endpointProblem(final PaymentProcessorConfig config, final KeySet set) {
        final Map<String, String> secrets = ProcessorSecrets.getInstance().get(config.getId().getValue());
        final String hook = secrets.get(set.webhookField());
        return ping.webhookEndpoint(config, set.isTest(), secrets.get(set.secretField()),
                hook != null && !hook.isBlank());
    }

    /** The config, when the caller may manage its organization's processors; else null, the refusal growled. */
    private PaymentProcessorConfig managed(final String orgId, final String configId) {
        final PaymentProcessorConfig config = mayManage(orgId) ? orgs.findProcessorConfig(orgId, configId) : null;
        if (config == null) {
            PageFeedback.error(Text.get("feedback.orgCommands.noConfig"));
        }
        return config;
    }

    private static boolean refuse(final String message) {
        PageFeedback.error(message);
        return false;
    }

    /** The organization's default processor's id (the organization rung of the payment ladder), or null. */
    public String defaultOf(final String orgId) {
        final Organization org = orgs.findOrganization(orgId);
        return (org == null) ? null : Util.trimToNull(org.getPaymentDefaults().getProcessorConfigId());
    }

    /**
     * Makes {@code configId} the organization's default processor, the one a trip with no processor of its own pays
     * through, or clears the default when it is blank. Only for whoever may manage the organization's processors
     * ({@link #mayManage}), and only an ENABLED config of THIS organization, read uncached at the click (the
     * composite get is the tenancy check). The organization's row is saved with nothing else changed
     * ({@code saveAuthorized} on a fresh read), so the grant reaches no other organization setting. The save audits the
     * change ({@code OrgEditAudit}). A default turned off later takes no payments, like a trip's own processor: the
     * ladder never falls through to another config (docs/payments.md, "Configuration ladder").
     */
    public boolean setDefault(final String orgId, final String configId) {
        if (!mayManage(orgId)) {
            return refuse(Text.get("feedback.orgCommands.payAdminOnly"));
        }
        final boolean clear = configId == null || configId.isBlank();
        final PaymentProcessorConfig config = clear ? null : orgs.findProcessorConfig(orgId, configId);
        if (!clear && config == null) {
            return refuse(Text.get("feedback.orgCommands.noConfig"));
        }
        if (!clear && !config.isEnabled()) {
            return refuse(Text.get("feedback.processorSetup.defaultMustBeOn", config.getLabel()));
        }
        final Organization fresh = orgs.freshOrg(orgId);
        if (fresh == null) {
            return refuse(Text.get("feedback.orgCommands.unknownOrg"));
        }
        fresh.getPaymentDefaults().setProcessorConfigId(clear ? null : config.getId().getValue());
        if (!orgs.saveAuthorized(fresh)) {
            return false;
        }
        PageFeedback.info(clear ? Text.get("feedback.processorSetup.defaultCleared")
                : Text.get("feedback.processorSetup.defaultSet", config.getLabel()));
        return true;
    }

    /**
     * The processor a trip's Payment Settings "Inherit" choice gives: the one {@code inherited} (the dialog's own
     * {@link OrgCommands#inheritedPaymentConfig}, so the ladder runs once) names, the organization's default, so the
     * dialog can name it and say when it is off. Null when it names none, or for a caller not signed in. Read through
     * the trip's own organization, so a foreign id simply misses.
     */
    public PaymentProcessorConfig inheritedProcessor(final Trip trip, final TripPaymentConfig inherited) {
        if (trip == null || inherited == null || trip.getOrgId() == null || trip.getOrgId().isBlank()
                || !callerSource.get().isAuthenticated()) {
            return null;
        }
        final String configId = inherited.getProcessorConfigId();
        if (configId == null || configId.isBlank()) {
            return null;
        }
        return DAO.getInstance().getPaymentProcessorConfig(Organization.Id.from(trip.getOrgId()),
                PaymentProcessorConfig.Id.from(configId), Cached.YES).orElse(null);
    }

    /**
     * Opens a config in the page's editing values ({@code viewScope.proc*}), or clears them for a new config when
     * {@code configId} is blank, not this organization's, or the caller may not manage it. The page's first visit,
     * its list and its Add processor all come here, so a new editing value is added in ONE place: a copy that
     * missed it would show the field blank, and the next Save would write the blank over the stored value.
     */
    public void openInView(final String orgId, final String configId) {
        openInto(FacesContext.getCurrentInstance().getViewRoot().getViewMap(), orgId, configId);
    }

    /** {@link #openInView} on a given view map: the seam its test uses, since a view map needs a FacesContext. */
    void openInto(final Map<String, Object> view, final String orgId, final String configId) {
        final PaymentProcessorConfig config = mayManage(orgId) ? orgs.findProcessorConfig(orgId, configId) : null;
        viewValues(config).forEach((key, value) -> putOrRemove(view, key, value));
    }

    /**
     * One row of the processor page's method prices: the method's type (its view keys' suffix), its name, and its
     * price's defaults as the fields' placeholders (no cap: blank). Which methods a payer is offered is the
     * organization's Stripe dashboard alone (docs/payments.md, "Step 1 lists Stripe's methods"), so a row has no
     * on-or-off switch: only a method with a price of its own has a row, for its fee overrides.
     */
    public record MethodRow(String type, String name, String bpsHint, String fixedHint, String capHint) {
    }

    /** The rows of the processor page's method prices, in the list's order: every method with a price of its own. */
    public List<MethodRow> getMethodRows() {
        return Arrays.stream(PricedMethod.values()).filter(PricedMethod::ownPrice).map(ProcessorSetupCommands::rowOf)
                .toList();
    }

    private static MethodRow rowOf(final PricedMethod method) {
        final String name = PaymentMethods.methodName(method.type(), RequestContext.currentLocale());
        final PricedMethod.MethodFee fee = method.defaultFee();
        return new MethodRow(method.type(), name == null ? method.type() : name, String.valueOf(fee.bps()),
                String.valueOf(fee.fixedCents()), fee.capCents() == 0 ? "" : String.valueOf(fee.capCents()));
    }

    /** Whether a config of this type (the page's type name) takes the method list: the page shows it only then. */
    public boolean pricesMethods(final String typeName) {
        return PricedMethod.appliesTo(parseType(typeName));
    }

    /** The page's editing values for {@code config}; null gives a new config's (all empty, not enabled). */
    static Map<String, Object> viewValues(final PaymentProcessorConfig config) {
        final boolean none = config == null;
        final Map<String, Object> values = new LinkedHashMap<>();
        values.put("procId", none ? null : config.getId().getValue());
        values.put("procLabel", none ? null : config.getLabel());
        values.put("procType", none || config.getType() == null ? null : config.getType().name());
        values.put("procMode", none || config.getMode() == null ? null : config.getMode().name());
        values.put("procEnabled", !none && config.isEnabled());
        values.put("procClientId", none ? null : config.getPublicConfig().get("clientId"));
        values.put("procSandboxClientId", none ? null : config.getSandboxPublicConfig().get("clientId"));
        values.put("procFeeBps", none ? null : config.getFeeBps());
        values.put("procFeeFixed", none ? null : config.getFeeFixedCents());
        for (final PricedMethod method : PricedMethod.values()) {
            if (method.ownPrice()) {
                putMethod(values, method, config);
            }
        }
        return values;
    }

    /**
     * One method's editing values, scalars keyed by its type: its own price's STORED overrides only, so a blank
     * field shows the default (the page's placeholder) and keeps following it.
     */
    private static void putMethod(final Map<String, Object> values, final PricedMethod method,
            final PaymentProcessorConfig config) {
        final PaymentProcessorConfig.MethodSetting setting = (config == null) ? null
                : config.getMethods().get(method.type());
        values.put(METHOD_BPS + method.type(), setting == null ? null : setting.feeBps());
        values.put(METHOD_FIXED + method.type(), setting == null ? null : setting.feeFixedCents());
        values.put(METHOD_CAP + method.type(), setting == null ? null : setting.feeCapCents());
    }

    /**
     * The method prices as the page's Save sends them, read back from the view's scalars ({@link #viewValues}):
     * each price part the admin typed (blank keeps the default). A card-priced method is not here: it costs the
     * card estimate.
     */
    public static Map<String, PaymentProcessorConfig.MethodSetting> methodsFrom(final Map<String, Object> view) {
        final Map<String, PaymentProcessorConfig.MethodSetting> methods = new LinkedHashMap<>();
        for (final PricedMethod method : PricedMethod.values()) {
            if (method.ownPrice()) {
                methods.put(method.type(), settingFrom(view, method));
            }
        }
        return methods;
    }

    /** {@link #methodsFrom} for the page's Save, which hands it the view map ({@code processors/saveButton.xhtml}). */
    public Map<String, PaymentProcessorConfig.MethodSetting> methodsIn(final Map<String, Object> view) {
        return methodsFrom(view);
    }

    private static PaymentProcessorConfig.MethodSetting settingFrom(final Map<String, Object> view,
            final PricedMethod method) {
        return new PaymentProcessorConfig.MethodSetting(null, cents(view.get(METHOD_BPS + method.type())),
                cents(view.get(METHOD_FIXED + method.type())), cents(view.get(METHOD_CAP + method.type())));
    }

    /** A typed whole number, or null for a blank or unreadable field (the default then stands). */
    private static Integer cents(final Object value) {
        if (value instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        final String text = (value == null) ? "" : value.toString().trim();
        try {
            return text.isEmpty() ? null : Math.max(0, Integer.parseInt(text));
        } catch (final NumberFormatException ex) {
            return null;
        }
    }

    private static void putOrRemove(final Map<String, Object> view, final String key, final Object value) {
        if (value == null) {
            view.remove(key);
        } else {
            view.put(key, value);
        }
    }

    /**
     * The page's Save, on every step: {@link OrgCommands#saveProcessorConfig}, then the pasted secrets under the id
     * it answers, so a NEW config gets the secrets pasted in the same Save. Answers the saved id, or null when the
     * Save was refused (growled). A Stripe secret key from another Stripe account while payments on its set are open
     * ({@link ProcessorKeyGuard}) is refused BEFORE anything is written: storing the config's other edits (its
     * publishable key among them) beside the old secret would split the set across two accounts. A secret write the
     * store refuses is growled but still answers the id: the config itself saved, and the page must stay on it. It
     * never sends a mode: a new config starts in Sandbox, and only {@link #goLive} and {@link #useTestKeys} move it.
     */
    public String save(final String orgId, final String configId, final String label, final String typeName,
            final boolean enabled, final String liveClientId, final String testClientId, final int feeBps,
            final int feeFixedCents, final Map<String, PaymentProcessorConfig.MethodSetting> methods,
            final String liveSecret,
            final String testSecret, final String liveWebhookSecret, final String testWebhookSecret) {
        final Map<String, String> fields = secretFields(liveSecret, testSecret, liveWebhookSecret, testWebhookSecret);
        final PaymentProcessorConfig before = mayManage(orgId) ? orgs.findProcessorConfig(orgId, configId) : null;
        final String refusal = (before == null) ? null : keys.check(before, fields);
        if (refusal != null) {
            return refuseNull(refusal);
        }
        final String savedId = orgs.saveProcessorConfig(orgId, configId, new ProcessorForm(label, typeName, null,
                enabled, liveClientId, testClientId, feeBps, feeFixedCents, methods));
        if (savedId != null && !fields.isEmpty()) {
            if (before == null) {
                keys.stampNew(parseType(typeName), fields);
            }
            storeSecrets(orgId, savedId, label.trim(), fields);
        }
        return savedId;
    }

    private static String refuseNull(final String message) {
        refuse(message);
        return null;
    }

    /**
     * The secrets as the store takes them: blank means "leave the stored one", so only given fields go in, trimmed.
     * A Stripe config's webhook signing secrets are {@code whsec_...}, one per Stripe endpoint (live and test).
     */
    private static Map<String, String> secretFields(final String liveSecret, final String testSecret,
            final String liveWebhookSecret, final String testWebhookSecret) {
        final Map<String, String> fields = new HashMap<>();
        putIfGiven(fields, KeySet.LIVE.secretField(), liveSecret);
        putIfGiven(fields, KeySet.TEST.secretField(), testSecret);
        putIfGiven(fields, KeySet.LIVE.webhookField(), liveWebhookSecret);
        putIfGiven(fields, KeySet.TEST.webhookField(), testWebhookSecret);
        return fields;
    }

    private static void putIfGiven(final Map<String, String> fields, final String key, final String value) {
        if (value != null && !value.isBlank()) {
            fields.put(key, value.trim());
        }
    }

    /**
     * Stores pasted secrets for a saved config: the payment secret, never DynamoDB (write-only from the page). Only
     * after {@link OrgCommands#saveProcessorConfig} accepted the caller and the config.
     */
    private void storeSecrets(final String orgId, final String configId, final String label,
            final Map<String, String> fields) {
        if (!ProcessorSecrets.getInstance().put(configId, fields)) {
            PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgCommands.secretsRejected"));
            return;
        }
        orgs.audit(callerSource.get(), orgs.findOrganization(orgId), "Secrets updated for processor config '"
                + label + "' (" + String.join(", ", new TreeSet<>(fields.keySet())) + ")");
    }

    /** The same reading as the Save's: blank, unknown or not configurable (OFFLINE) is no type. */
    private static ProcessorType parseType(final String typeName) {
        final String wanted = (typeName == null) ? "" : typeName.trim().toUpperCase(Locale.ROOT);
        return Arrays.stream(ProcessorType.values())
                .filter(t -> t.isConfigurable() && t.name().equals(wanted))
                .findFirst().orElse(null);
    }
}
