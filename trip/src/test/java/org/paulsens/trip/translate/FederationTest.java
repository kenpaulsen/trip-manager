package org.paulsens.trip.translate;

import java.util.Optional;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

/** A server translates only when the deployment names its federation rule and organization. */
public class FederationTest {

    private static final String[] PROPS = {"anthropic.federation.rule.id", "anthropic.organization.id",
        "anthropic.service.account.id", "anthropic.workspace.id"};

    @AfterMethod
    public void clear() {
        for (final String prop : PROPS) {
            System.clearProperty(prop);
        }
    }

    @Test
    public void theRuleAndTheOrganizationAreRequired() {
        Assert.assertEquals(Federation.fromEnv(), Optional.empty());
        System.setProperty("anthropic.federation.rule.id", "fdrl_1");
        Assert.assertEquals(Federation.fromEnv(), Optional.empty(), "a rule with no organization is no federation");
        System.setProperty("anthropic.organization.id", " org-1 ");
        Assert.assertEquals(Federation.fromEnv(), Optional.of(new Federation("fdrl_1", "org-1", null, null)));
    }

    @Test
    public void theServiceAccountAndTheWorkspaceArePassedWhenSet() {
        System.setProperty("anthropic.federation.rule.id", "fdrl_1");
        System.setProperty("anthropic.organization.id", "org-1");
        System.setProperty("anthropic.service.account.id", "svac_1");
        System.setProperty("anthropic.workspace.id", "wrkspc_1");
        Assert.assertEquals(Federation.fromEnv(), Optional.of(new Federation("fdrl_1", "org-1", "svac_1", "wrkspc_1")));
    }
}
