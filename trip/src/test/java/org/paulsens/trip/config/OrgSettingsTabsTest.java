package org.paulsens.trip.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.paulsens.trip.action.ConfigCommands;
import org.paulsens.trip.model.SettingDef;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/** The org settings page's tabs: addressed by key, and together they show every org-overridable setting once. */
public class OrgSettingsTabsTest {

    @Test
    public void everyOrgOverridableSettingIsOnExactlyOneTab() {
        final List<SettingDef> shown = new ArrayList<>(OrgSettingsTabs.appearanceDefs());
        for (final String key : OrgSettingsTabs.KEYS) {
            shown.addAll(OrgSettingsTabs.defsFor(key));
        }
        assertEquals(shown.size(), shown.stream().distinct().count(), "no setting is offered on two tabs");
        assertEquals(new java.util.HashSet<>(shown), new java.util.HashSet<>(KnownSettings.orgOverridable()),
                "a new org-overridable setting must be given a tab (or a purpose-built Appearance control)");
        assertTrue(OrgSettingsTabs.appearanceDefs().stream().allMatch(def -> KnownSettings.isBranding(def.getName())),
                "the Appearance tab edits branding settings only");
        assertTrue(OrgSettingsTabs.defsFor(OrgSettingsTabs.PROFILE).contains(KnownSettings.SITE_CONTACT_NAME),
                "contact details sit together on Profile");
        assertTrue(OrgSettingsTabs.defsFor(OrgSettingsTabs.HOME).contains(KnownSettings.SITE_DONATE_URL));
        assertTrue(OrgSettingsTabs.defsFor(OrgSettingsTabs.HOME).contains(KnownSettings.SITE_DONATE_PAYPAL_IMAGE));
    }

    @Test
    public void aTabIsAddressedByKeyAndAStaleLinkOpensTheFirst() {
        assertEquals(OrgSettingsTabs.KEYS, List.of("profile", "appearance", "home", "trips", "chat", "email",
                "privileges"), "page order; older ?tab= links depend on these keys, never on positions");
        assertEquals(OrgSettingsTabs.indexOf("chat"), 4);
        assertEquals(OrgSettingsTabs.indexOf(" privileges "), 6);
        assertEquals(OrgSettingsTabs.indexOf("profile"), 0);
        assertEquals(OrgSettingsTabs.indexOf(""), 0, "an empty ?tab= arrives as \"\", not null");
        assertEquals(OrgSettingsTabs.indexOf("nonesuch"), 0);
        assertEquals(OrgSettingsTabs.indexOf(null), 0);
        assertTrue(OrgSettingsTabs.defsFor(OrgSettingsTabs.EMAIL).isEmpty(), "Email has purpose-built controls only");
        assertTrue(OrgSettingsTabs.defsFor(null).isEmpty());
        assertTrue(OrgSettingsTabs.defsFor("nonesuch").isEmpty());
    }

    /**
     * An Org Web Dev (2026-12) sees the site's own tabs only: never Trips &amp; money or Privileges. A hidden tab is
     * not built, so the positions are among the tabs SHOWN, and a link to a hidden tab opens the first.
     */
    @Test
    public void aWebDevSeesTheSitesOwnTabsAndPositionsCountOnlyThoseShown() {
        assertEquals(OrgSettingsTabs.keysFor(true), OrgSettingsTabs.KEYS, "the org's admins see every tab");
        assertEquals(OrgSettingsTabs.keysFor(false), List.of("profile", "appearance", "home", "chat", "email"));
        assertEquals(OrgSettingsTabs.WEB_DEV_KEYS, OrgSettingsTabs.keysFor(false));
        assertTrue(OrgSettingsTabs.KEYS.containsAll(OrgSettingsTabs.WEB_DEV_KEYS), "a web dev's tabs are real tabs");

        assertEquals(OrgSettingsTabs.indexOf("chat", true), 4, "an admin's positions are the page's");
        assertEquals(OrgSettingsTabs.indexOf("chat", false), 3, "the hidden Trips tab takes no position");
        assertEquals(OrgSettingsTabs.indexOf(" email ", false), 4);
        assertEquals(OrgSettingsTabs.indexOf("privileges", true), 6);
        assertEquals(OrgSettingsTabs.indexOf("privileges", false), 0, "a hidden tab opens the first");
        assertEquals(OrgSettingsTabs.indexOf("trips", false), 0);
        assertEquals(OrgSettingsTabs.indexOf(null, false), 0);
        assertEquals(OrgSettingsTabs.indexOf("", true), 0);
    }

    @Test
    public void aWebDevMayWriteOnlyTheSettingsOfTheTabsTheySee() {
        for (final String key : OrgSettingsTabs.WEB_DEV_KEYS) {
            for (final SettingDef def : OrgSettingsTabs.defsFor(key)) {
                assertTrue(OrgSettingsTabs.webDevMayWrite(def.getName()), key + ": " + def.getName());
            }
        }
        for (final SettingDef def : OrgSettingsTabs.appearanceDefs()) {
            assertTrue(OrgSettingsTabs.webDevMayWrite(def.getName()), "appearance: " + def.getName());
        }
        assertTrue(OrgSettingsTabs.webDevMayWrite(KnownSettings.SITE_BACKGROUND_COLOR.getName()));
        assertTrue(OrgSettingsTabs.webDevMayWrite(KnownSettings.SITE_BACKGROUND_URL.getName()));
        assertTrue(OrgSettingsTabs.webDevMayWrite(KnownSettings.SITE_DONATE_TEXT.getName() + "@es"),
                "in any language");
        for (final SettingDef def : OrgSettingsTabs.defsFor(OrgSettingsTabs.TRIPS)) {
            assertFalse(OrgSettingsTabs.webDevMayWrite(def.getName()), "Trips & money is the admins': "
                    + def.getName());
        }
        assertFalse(OrgSettingsTabs.webDevMayWrite(KnownSettings.FINANCE_TREASURER_EMAIL.getName() + "@es"));
        assertFalse(OrgSettingsTabs.webDevMayWrite(KnownSettings.CHAT_MAIL_BASE_URL.getName()), "a site-only key");
        assertFalse(OrgSettingsTabs.webDevMayWrite("no.such.setting"));
    }

    @Test
    public void aTabsSaveCarriesOnlyItsOwnSettings() {
        final Map<String, String> edit = new LinkedHashMap<>();
        edit.put(KnownSettings.REG_ALLOW_EDITS.getName(), "true");
        edit.put(KnownSettings.CHAT_REACTIONS_PALETTE.getName(), "unsaved chat edit");
        final Map<String, String> trips = OrgSettingsTabs.valuesFor(OrgSettingsTabs.TRIPS, edit);
        assertEquals(trips, Map.of(KnownSettings.REG_ALLOW_EDITS.getName(), "true"),
                "another tab's unsaved edit never rides this tab's Save; absent keys are not invented");
        assertTrue(OrgSettingsTabs.valuesFor(OrgSettingsTabs.TRIPS, null).isEmpty());

        final ConfigCommands config = new ConfigCommands();
        assertEquals(config.orgTabIndex("home"), 2);
        assertEquals(config.orgTabDefs("chat"), OrgSettingsTabs.defsFor("chat"));
        assertEquals(config.orgTabValues("trips", edit), trips);
    }
}
