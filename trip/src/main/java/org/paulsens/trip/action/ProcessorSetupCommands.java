package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.faces.context.FacesContext;
import jakarta.inject.Named;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.ProcessorType;
import org.paulsens.trip.pay.ProcessorSetup;

/**
 * The organization processor page's setup checklist and its Save, exposed as {@code #{procSetup}}
 * ({@code admin/orgProcessors.xhtml}). The checklist rule is {@link ProcessorSetup}'s; this bean feeds it the
 * stored secret flags and the page's own values. Every read and write goes through {@link OrgCommands}, so its
 * tenancy checks ({@code canManageOrg}, the (org, config) composite get) apply unchanged.
 *
 * <p>Here rather than on {@code OrgCommands}, which sits at the checkstyle line cap.
 */
@Named("procSetup")
@ApplicationScoped
public class ProcessorSetupCommands {
    private final OrgCommands orgs;

    public ProcessorSetupCommands() {
        this(Caller::current);
    }

    /** Test seam: {@code Caller.current()} needs a FacesContext. */
    public ProcessorSetupCommands(final Supplier<Caller> callerSource) {
        this.orgs = new OrgCommands(callerSource);
    }

    /** A saved config's checklist, for the page's list of processors. Null config: only the name step. */
    public ProcessorSetup of(final PaymentProcessorConfig config) {
        if (config == null) {
            return ProcessorSetup.of(null, null, null, null, null, false, false, false, false, false);
        }
        final String id = config.getId().getValue();
        return ProcessorSetup.of(config.getType(), config.getMode(), config.getLabel(),
                config.getPublicConfig().get("clientId"), config.getSandboxPublicConfig().get("clientId"),
                orgs.hasProcessorSecret(id, false), orgs.hasProcessorSecret(id, true),
                orgs.hasWebhookSecret(id, false), orgs.hasWebhookSecret(id, true), config.isEnabled());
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
            final String label, final String livePub, final String sandboxPub, final boolean enabled) {
        final boolean saved = configId != null && !configId.isBlank();
        final PaymentProcessorConfig.ProcessorMode mode = "LIVE".equalsIgnoreCase(modeName)
                ? PaymentProcessorConfig.ProcessorMode.LIVE : PaymentProcessorConfig.ProcessorMode.SANDBOX;
        return ProcessorSetup.of(parseType(typeName), mode, label, livePub, sandboxPub,
                saved && orgs.hasProcessorSecret(configId, false), saved && orgs.hasProcessorSecret(configId, true),
                saved && orgs.hasWebhookSecret(configId, false), saved && orgs.hasWebhookSecret(configId, true),
                enabled);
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
        final PaymentProcessorConfig config = orgs.canManageOrg(orgId) ? orgs.findProcessorConfig(orgId, configId)
                : null;
        viewValues(config).forEach((key, value) -> putOrRemove(view, key, value));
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
        return values;
    }

    private static void putOrRemove(final Map<String, Object> view, final String key, final Object value) {
        if (value == null) {
            view.remove(key);
        } else {
            view.put(key, value);
        }
    }

    /**
     * The page's Save, on every step: {@link OrgCommands#saveProcessorConfigId}, then
     * {@link OrgCommands#setProcessorSecrets} under the id it answers, so a NEW config gets the secrets pasted in
     * the same Save. Answers the saved id, or null when the config was refused (growled). A refused secret write
     * is growled too but still answers the id: the config itself saved, and the page must stay on it.
     */
    public String save(final String orgId, final String configId, final String label, final String typeName,
            final String modeName, final boolean enabled, final String clientId, final String sandboxClientId,
            final int feeBps, final int feeFixedCents, final String liveSecret, final String sandboxSecret,
            final String liveWebhookSecret, final String sandboxWebhookSecret) {
        final String savedId = orgs.saveProcessorConfigId(orgId, configId, label, typeName, modeName, enabled,
                clientId, sandboxClientId, feeBps, feeFixedCents);
        if (savedId != null) {
            orgs.setProcessorSecrets(orgId, savedId, liveSecret, sandboxSecret, liveWebhookSecret,
                    sandboxWebhookSecret);
        }
        return savedId;
    }

    /** The same reading as the Save's: blank, unknown or not configurable (OFFLINE) is no type. */
    private static ProcessorType parseType(final String typeName) {
        final String wanted = (typeName == null) ? "" : typeName.trim().toUpperCase(Locale.ROOT);
        return Arrays.stream(ProcessorType.values())
                .filter(t -> t.isConfigurable() && t.name().equals(wanted))
                .findFirst().orElse(null);
    }
}
