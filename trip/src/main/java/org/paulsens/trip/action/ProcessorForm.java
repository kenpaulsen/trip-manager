package org.paulsens.trip.action;

import java.util.Map;
import org.paulsens.trip.model.PaymentProcessorConfig;

/**
 * What a processor page's Save sends for one config, besides its secrets ({@link OrgCommands#saveProcessorConfig},
 * the one way a config is saved from a form). One record rather than one more forwarding overload per setting: a
 * new setting is a new component, so every caller fails to compile until it says what to send, and no older
 * overload can quietly drop it.
 *
 * <p>{@code modeName} is read only at creation (null or anything but {@code LIVE} is SANDBOX); a saved config's
 * mode moves only through Go live and back. {@code methods} REPLACES the stored per-method settings (a method it does
 * not name keeps the list's defaults); null leaves the stored ones alone.
 */
public record ProcessorForm(String label, String typeName, String modeName, boolean enabled, String clientId,
        String sandboxClientId, int feeBps, int feeFixedCents,
        Map<String, PaymentProcessorConfig.MethodSetting> methods) {
}
