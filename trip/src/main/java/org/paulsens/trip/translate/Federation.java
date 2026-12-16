package org.paulsens.trip.translate;

import java.util.Optional;
import org.paulsens.trip.util.Env;

/**
 * Where page translation signs in to the Claude API: Workload Identity Federation from the server's own AWS identity,
 * never a stored API key (owner, 2026-12-15: no key to keep, rotate or leak, and no secret to pay for). The ids come
 * from the Claude Console's federation rule and are not secrets; the deployment sets them as environment variables,
 * the names the Anthropic SDKs use ({@code ANTHROPIC_FEDERATION_RULE_ID} and the rest, each also readable as a
 * system property in dots). The rule and the organization are required; the service account and the workspace are
 * passed when set (the rule names them anyway, and the server checks they match).
 *
 * @param ruleId           the federation rule ({@code fdrl_...})
 * @param organizationId   the Anthropic organization (a UUID)
 * @param serviceAccountId the service account the rule acts as ({@code svac_...}), or null
 * @param workspaceId      the workspace the calls are billed to ({@code wrkspc_...}), or null
 */
public record Federation(String ruleId, String organizationId, String serviceAccountId, String workspaceId) {

    static final String RULE_ENV = "ANTHROPIC_FEDERATION_RULE_ID";
    static final String ORGANIZATION_ENV = "ANTHROPIC_ORGANIZATION_ID";
    static final String SERVICE_ACCOUNT_ENV = "ANTHROPIC_SERVICE_ACCOUNT_ID";
    static final String WORKSPACE_ENV = "ANTHROPIC_WORKSPACE_ID";

    /** This server's federation, when the deployment sets the rule and the organization. */
    public static Optional<Federation> fromEnv() {
        final String rule = Env.setting(RULE_ENV);
        final String organization = Env.setting(ORGANIZATION_ENV);
        if (rule == null || organization == null) {
            return Optional.empty();
        }
        return Optional.of(new Federation(rule, organization, Env.setting(SERVICE_ACCOUNT_ENV),
                Env.setting(WORKSPACE_ENV)));
    }
}
