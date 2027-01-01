package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.Data;
import lombok.Value;
import org.paulsens.trip.util.Util;

/**
 * An organization: the tenancy boundary of the platform. Trips belong to an organization, people are members of
 * at least one, and org-owned configuration (payment processors first, theming and content later) is visible
 * only inside it.
 *
 * <p>Membership itself is NOT stored on this row: a roster can reach the whole user base, which would push a
 * single item toward the DynamoDB size cap and serialize every join on one optimistic-version row. Member rows
 * live in the {@code org_members} table (source of truth), with {@link Person#getOrgIds()} as the derived
 * reverse edge -- the same row-is-truth/back-pointer split {@link Family} uses. Only {@code adminIds} lives
 * here: admins are few, and every authorization check needs them in hand with the org.
 *
 * <p>Ids are canonical UUIDs on purpose: {@link Privilege} scope suffixes must round-trip through a UUID-anchored
 * parse, so a non-UUID org id would foreclose org-scoped privileges later.
 *
 * <p>{@code version} implements optimistic concurrency exactly like {@link Family}: saves are conditioned on the
 * stored version matching the loaded one, and a lost race surfaces to the caller rather than retrying silently.
 */
@Data
public final class Organization implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    private Id id;
    private String name;
    private String abbreviation;
    private String contactEmail;
    private List<Person.Id> adminIds;
    private Person.Id createdBy;
    private LocalDateTime created;
    private long version;
    /**
     * Org-level payment defaults: the middle rung of the trip &rarr; org &rarr; site settings ladder, the
     * same {@link TripPaymentConfig} type the trip-level override uses. Like {@code Person.familyId},
     * deliberately NOT a constructor parameter (setter-populated) so the 8-arg creator's callers stay
     * untouched; never null via the lazy getter.
     */
    private TripPaymentConfig paymentDefaults;
    /**
     * The SES-verified sending domains this org's From addresses may use -- the site-admin allow-list
     * behind every From composer on the org's pages (mail merge, trip payment settings). {@code null} OR
     * empty means "never restricted": the composer offers every domain SES has verified. Unlike
     * {@link #grantablePrivileges}, empty is NOT "nothing allowed" -- an org that may send from no domain
     * cannot send at all, which is a footgun rather than a useful state, so restriction is expressed only
     * by listing the domains that ARE allowed. Setter-populated, outside the 8-arg creator like
     * {@link #paymentDefaults}.
     */
    private List<String> mailDomains;
    /**
     * The org's preferred domain among {@link #mailDomains} -- what a From composer preselects. Not
     * an authorization control (the allow-list is), just the default choice, which is why its Org Web Dev may
     * set it while only a site admin may edit the list itself. Ignored when it is not currently allowed.
     */
    private String defaultMailDomain;

    /**
     * Which address this org's mail goes out From (docs/org-admin.md, "The organization's sending address"):
     * {@code contact}, {@code alias}, {@code noreply} or {@code custom}; null = automatic (the contact when it
     * may be sent from, else the alias). Read only through {@code OrgSendingAddress}, which falls back to the
     * automatic choice whenever the stored one is no longer sendable. Its Email Admins pick among the first three;
     * {@code custom} is a site admin's. Setter-populated, outside the 8-arg creator like {@link #paymentDefaults}.
     */
    private String mailFromMode;
    /** The site admin's literal From ("Name &lt;addr&gt;") for {@code mailFromMode=custom}; null = none. */
    private String mailFrom;
    /**
     * Exact addresses a site admin vouches this org may send AS -- what lets an external Contact Email (verified
     * in SES one address at a time) be the From. Kept apart from {@link #mailDomains} so an address never shows
     * up in a domain dropdown. Null or empty = none; site-admin only, like the domain allow-list.
     */
    private List<String> mailAddresses;

    /**
     * The org's subdomain label on the org-site base domain: slug {@code acme} makes
     * {@code acme.unitetrip.com} serve this org's site. {@code null} (or blank) means the org has no
     * subdomain site (the shared-site service tier). Site-admin only -- a slug is a public namespace grant,
     * like {@link #mailDomains} -- and validated by {@code OrgCommands} (sole writer): lowercase DNS-label
     * grammar, unique across orgs, never a reserved platform name. Setter-populated, outside the 8-arg
     * creator like {@link #paymentDefaults}. Assigning or clearing it is an ONLINE tier change: the
     * {@code SiteIndex} refreshes on save, wildcard DNS and the wildcard certificate already cover every
     * label, and no deploy or restart is involved.
     */
    private String slug;

    /**
     * The org's own domain (service tier 2): {@code example.org} makes both {@code example.org} and
     * {@code www.example.org} serve this org's site, the same site its {@link #slug} serves, and it becomes the
     * site's canonical address in mail and links. Stored lowercase without a leading {@code www.}; null = none.
     * Requires a slug (a custom domain is a second address of an org site, never a site of its own), site-admin
     * only, and validated by {@code OrgCommands} (sole writer): hostname grammar, unique across orgs, never the
     * org-site base domain or a shared sending domain. The domain is also this org's own sending domain: no
     * other organization may send from it. Its TLS certificate is provisioned outside the app (the private
     * repo's {@code org-custom-domain.sh}); mapping or clearing it here is an ONLINE change like a slug.
     */
    private String customDomain;

    /**
     * The pages and links of the org site's menu, in menu order (see {@link SitePage}). Null or empty = none.
     * Managed by its Org Editors on the Editable Pages page ({@code SitePageCommands}); a PAGE's content lives in the
     * {@code content} table under {@code page:org:{id}:{name}}, not here. Setter-populated, outside the 8-arg
     * creator like {@link #paymentDefaults}; the getter never lazy-inits, so an untouched row stays untouched.
     */
    private List<SitePage> sitePages;

    /**
     * The stylesheet each of the org site's pages links, by page NAME ({@code home}, {@code about}, ...) to a
     * library URL (docs/content-templates.md, "A page's own stylesheet"). Keyed by name rather than kept on the
     * {@link SitePage} because the home page has no entry in {@link #sitePages}. Null or empty = no page has one.
     * Written only through {@code PageStylesheets}; setter-populated like {@link #sitePages}.
     */
    private Map<String, String> pageStylesheets;

    /**
     * The organization's own color palettes (see {@link CustomPalette}), in the order its Appearance page shows
     * them. Null or empty = none. Managed by its Org Web Devs through {@code CustomPalettes}; the site uses one when
     * its {@code site.theme.palette} setting is {@code custom:<id>}. Setter-populated, outside the 8-arg creator like
     * {@link #sitePages}; the getter never lazy-inits, so an untouched row stays untouched.
     */
    private List<CustomPalette> customPalettes;

    /**
     * The organization's own named colors (see {@link BrandColor}), in the order its Appearance page lists them. Null
     * or empty = none. Managed by its Org Web Devs through {@code BrandColors}; unlike {@link #customPalettes} they
     * apply whatever palette the site uses. Setter-populated, outside the 8-arg creator like {@link #sitePages}; the
     * getter never lazy-inits, so an untouched row stays untouched.
     */
    private List<BrandColor> brandColors;

    /**
     * The categories its trips' budget and expense lines are filed under (see {@link SpendCategory}), in menu
     * order. Null or empty = never saved, which reads as {@link SpendCategories#legacy()}; read it only through
     * {@link SpendCategories#of(Organization)}. Written by {@code SpendCategoryCommands}, and set to
     * {@link SpendCategories#newOrganization()} when an organization is created. Setter-populated, outside the
     * 8-arg creator like {@link #sitePages}; the getter never lazy-inits, so an untouched row stays untouched.
     */
    private List<SpendCategory> spendCategories;

    /**
     * The subdomain label of the PLATFORM's own organization -- the one whose site is
     * {@code www.{base}} and the base domain's apex (the product's marketing site). Exactly one org may
     * hold it (slugs are unique), a site admin assigns it, and {@code SiteContext.isMarketing()} is true
     * on its site so the few marketing-only rules (no auto-join, no trip menus) still apply.
     */
    public static final String PLATFORM_SLUG = "www";

    /**
     * When the org's default home page was seeded (see {@code OrgPageBootstrap}); null until the org first
     * gets a subdomain. Recorded on the org row rather than inferred from the page's content so that seeding
     * happens exactly ONCE: an org that later deletes every section has an empty page by choice, and must
     * not find the starter sections back the next time an admin opens its settings. Setter-populated,
     * outside the 8-arg creator like {@link #paymentDefaults}.
     */
    private LocalDateTime homePageSeededAt;

    /**
     * When the org site's starter Editable Pages ({@code OrgPageBootstrap.starterPages()}) were added to
     * {@link #sitePages}; null until the org first gets a subdomain. Once only, like {@link #homePageSeededAt}: a
     * starter page its admins delete stays deleted. Setter-populated, outside the 8-arg creator like
     * {@link #paymentDefaults}.
     */
    private LocalDateTime sitePagesSeededAt;

    /**
     * When the org's "How to pay" page ({@code page:org:{id}:pay}) got its starter text, or was found already
     * authored; null until the page is first rendered. Once only, like {@link #homePageSeededAt}: a page its
     * editors later empty stays empty, and a signed-out visitor's render of it writes nothing. Setter-populated,
     * outside the 8-arg creator like {@link #paymentDefaults}.
     */
    private LocalDateTime payPageSeededAt;

    /**
     * The organization's consent to its public content (trips, albums) being shown ANYWHERE but its own site.
     * Three things read it, all through {@link #allowsSharedSites()}:
     * <ul>
     *   <li>shared sites: the org side of their double gate (the site side's own pick list is opt-in);</li>
     *   <li>Discover, the apps' list of public trips for anyone, signed in or not, which has NO site-side pick
     *       list: this flag and each trip's "Show on homepage" are all that decide it
     *       ({@code ListingScope.discoverable}, {@code docs/discover-tenancy-review.md});</li>
     *   <li>the product host's signed-in open listing and album gate ({@code ListingScope.listedAcrossOrgs},
     *       {@code albumAcrossOrgs}).</li>
     * </ul>
     * {@code null} = allow (the default, and what every row nobody touched holds), {@code false} = never. No
     * writer stores {@code true}, so the row cannot tell "chose yes" from "never asked"; write it only through
     * {@link #setSharedSitesAllowed}. Changing what null means changes what anonymous Discover lists across
     * organizations: an owner decision (2026-11-17), not a default to tidy. Org-admin controlled, it is the
     * org's content. Has no effect on the org's OWN site. Setter-populated, outside the 8-arg creator like
     * {@link #paymentDefaults}.
     */
    private Boolean allowSharedSites;

    /**
     * Where a shared site's card and Trips menu send a visitor for one of this org's trips: a
     * {@link SharedSiteRegisterTarget} NAME, stored as a string so a value from a newer build reads back as
     * the default rather than failing the whole row. {@code null} = {@link SharedSiteRegisterTarget#DETAIL_PAGE},
     * the behavior every existing row already has. Its Org Web Dev's choice, on the Profile tab.
     * Setter-populated, outside the 8-arg creator like {@link #paymentDefaults}.
     */
    private String sharedSiteRegisterTarget;

    /**
     * The organizations (ids) this org shares its public trips with: the GRANTING half of trip partners
     * ({@code docs/org-admin.md}, "Trip partners"). A partner's own site may then list these trips in its Trip
     * Listings section, but only the ones its editors pick there -- the RECEIVING half -- and only while both
     * orgs have a site of their own ({@code ListingScope.partnerShares}). A deliberate, owner-requested exception
     * to "no data crosses organizations" (2026-12-03): the partner lists the trips and, since 2026-12-31, may show
     * their public albums; every page about the trip stays on this org's host. Independent of
     * {@link #allowSharedSites}: a grant names one organization explicitly.
     * {@code null} or empty = shares with nobody (every existing row). Org-admin controlled
     * ({@code OrgTripPartners}); neither the Web Dev's nor the Editor's save scope carries it. Setter-populated,
     * outside the 8-arg creator like {@link #paymentDefaults}.
     */
    private List<String> tripPartnerIds;

    /**
     * The privilege base names this org may grant (site-admin controlled allow-list, bounding both the
     * trip-scoped roles on the trip editor and the org-scoped grants on the org People page). {@code null}
     * means "never restricted" == everything allowed, so existing rows need no migration and restriction is
     * always an explicit act; an EMPTY list means "nothing grantable". That distinction is why -- unlike
     * {@link #paymentDefaults} -- the getter must NOT lazy-init. Setter-populated, deliberately outside the
     * 8-arg creator for the same reason {@code paymentDefaults} is.
     */
    private List<String> grantablePrivileges;

    /**
     * The org's own values for the settings marked {@link SettingDef#isOrgOverridable() org-overridable}, keyed
     * by setting name -- the org rung of the org &rarr; site &rarr; default ladder ({@code ConfigCommands}
     * resolves it on the org's host; {@code OrgCommands.effectiveSetting} for background code). Only
     * org-overridable keys are ever stored ({@code OrgCommands.saveOrgSettings} refuses the rest), plus a
     * translatable one's text per language under a marked key ({@code site.footer.text@es}), and a
     * blank or absent value means "inherit". Kept on the org row rather than re-keying the {@code config}
     * table: a few short strings per org, read on every request of its site alongside the org itself.
     * Setter-populated, outside the 8-arg creator like {@link #paymentDefaults}; never null via the getter.
     */
    private Map<String, String> settingsOverrides;

    /** The Store ({@code docs/store.md}): an opt-in feature, a name in {@link #optInFeatures}. */
    public static final String FEATURE_STORE = "store";
    /** Conferences ({@code docs/conference.md}, "Access"): opt-in; its base is Conference Creator. */
    public static final String FEATURE_CONFERENCES = "conferences";

    /**
     * The privilege bases that exist only while a feature is on, each with its feature. Spelled here, not read
     * from {@code PrivilegeCommands} (which derives its {@code OPT_IN_BASES} from this map): {@link #mayGrant}
     * needs the mapping, and the model does not import the bean layer.
     */
    private static final Map<String, String> FEATURE_OF_BASE =
            Map.of("storeAdmin", FEATURE_STORE, "storeItems", FEATURE_STORE, "addConference", FEATURE_CONFERENCES);

    /**
     * The features a SITE administrator has turned on for this organization ({@link #FEATURE_STORE}). Unlike
     * {@link #grantablePrivileges} there is no "null means everything": absent or empty is nothing, so a feature
     * is off for every organization, one whose allow-list was never set included, until it is turned on (owner
     * decision 2026-12-09). Written ONLY by {@code StoreAccess.setStoreAvailable}; every other save of the row
     * carries the stored value ({@code OrgCommands.saveAuthorized}, {@code OrgSaveScope.carry}). Not stored while
     * empty, so a row nobody opted in stays as it was. Setter-populated, outside the 8-arg creator like
     * {@link #paymentDefaults}; never null via the getter.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Set<String> optInFeatures;

    @Builder
    @JsonCreator
    public Organization(
            @JsonProperty("id") final Id id,
            @JsonProperty("name") final String name,
            @JsonProperty("abbreviation") final String abbreviation,
            @JsonProperty("contactEmail") final String contactEmail,
            @JsonProperty("adminIds") final List<Person.Id> adminIds,
            @JsonProperty("createdBy") final Person.Id createdBy,
            @JsonProperty("created") final LocalDateTime created,
            @JsonProperty("version") final long version) {
        this.id = (id == null) ? Id.newInstance() : id;
        this.name = trim(name);
        this.abbreviation = trim(abbreviation);
        this.contactEmail = trim(contactEmail);
        this.adminIds = (adminIds == null) ? new ArrayList<>() : new ArrayList<>(adminIds);
        this.createdBy = createdBy;
        this.created = created;
        this.version = version;
    }

    public Organization() {
        this(null, null, null, null, null, null, null, 0L);
    }

    public TripPaymentConfig getPaymentDefaults() {
        if (paymentDefaults == null) {
            paymentDefaults = new TripPaymentConfig();
        }
        return paymentDefaults;
    }

    public Map<String, String> getSettingsOverrides() {
        if (settingsOverrides == null) {
            settingsOverrides = new LinkedHashMap<>();
        }
        return settingsOverrides;
    }

    /**
     * Never null (a session copy from before the field existed reads empty too), and read-only: change it with
     * {@link #setOptInFeatures}. The getter does not lazy-init, so reading it never changes the row's equality.
     */
    public Set<String> getOptInFeatures() {
        return optInFeatures == null ? Set.of() : Collections.unmodifiableSet(optInFeatures);
    }

    /** A copy, so the row never shares a caller's set; none is stored as absent, null included. */
    public void setOptInFeatures(final Set<String> features) {
        this.optInFeatures = (features == null || features.isEmpty()) ? null : new LinkedHashSet<>(features);
    }

    /** Whether a site administrator turned {@code feature} on for this organization ({@link #optInFeatures}). */
    public boolean hasFeature(final String feature) {
        return feature != null && optInFeatures != null && optInFeatures.contains(feature);
    }

    /** Whether {@code baseName} is a privilege of an opt-in feature: outside every allow-list ({@link #mayGrant}). */
    public static boolean isOptInBase(final String baseName) {
        return baseName != null && FEATURE_OF_BASE.containsKey(baseName);
    }

    /** The org's non-blank override for a setting name, or null when it inherits (never a blank string). */
    @JsonIgnore
    public String settingOverride(final String name) {
        final String value = (settingsOverrides == null || name == null) ? null : settingsOverrides.get(name);
        return Util.trimToNull(value);
    }

    @JsonIgnore
    public boolean isAdmin(final Person.Id personId) {
        return personId != null && adminIds.contains(personId);
    }

    /**
     * Whether this org has a site of its own: a slug, which a custom domain needs too. THE test, so every reader
     * changes together if the rule does. The platform org has one ({@link #PLATFORM_SLUG}).
     */
    @JsonIgnore
    public boolean hasOwnSite() {
        return slug != null && !slug.isBlank();
    }

    /** True for the platform's own organization ({@link #PLATFORM_SLUG}). */
    @JsonIgnore
    public boolean isPlatform() {
        return PLATFORM_SLUG.equals(slug);
    }

    /**
     * Whether shared sites, Discover and the product host's listings may show this org's public content -- see
     * {@link #allowSharedSites}; null reads as allow.
     */
    @JsonIgnore
    public boolean allowsSharedSites() {
        return !Boolean.FALSE.equals(allowSharedSites);
    }

    /**
     * THE write of {@link #allowSharedSites}, for the Profile tab and the REST profile alike: stored as null when
     * allowed (what every untouched row already holds), false when not. One home for the storage rule, so the
     * two writers cannot come to store the same choice differently.
     */
    @JsonIgnore
    public void setSharedSitesAllowed(final boolean allowed) {
        this.allowSharedSites = allowed ? null : Boolean.FALSE;
    }

    /** The resolved {@link #sharedSiteRegisterTarget}: null or unknown reads as the detail page. */
    @JsonIgnore
    public SharedSiteRegisterTarget registerTarget() {
        return SharedSiteRegisterTarget.from(sharedSiteRegisterTarget);
    }

    /** The orgs this one shares its trips with ({@link #tripPartnerIds}), never null; a copy, read-only. */
    @JsonIgnore
    public List<String> tripPartners() {
        return tripPartnerIds == null ? List.of() : List.copyOf(tripPartnerIds);
    }

    /** Whether this org grants {@code orgId} its trips ({@link #tripPartnerIds}). */
    @JsonIgnore
    public boolean sharesTripsWith(final String orgId) {
        return orgId != null && tripPartnerIds != null && tripPartnerIds.contains(orgId);
    }

    /**
     * True when this org may grant the given privilege base name -- see {@link #grantablePrivileges}. A base of
     * an opt-in feature ({@link #isOptInBase}) is answered by the feature alone, whatever the allow-list says:
     * no list can offer it to an organization without the feature, and none can withhold it from one with it.
     */
    @JsonIgnore
    public boolean mayGrant(final String baseName) {
        if (isOptInBase(baseName)) {
            return hasFeature(FEATURE_OF_BASE.get(baseName));
        }
        return grantablePrivileges == null || grantablePrivileges.contains(baseName);
    }

    /** The short label when one was set, otherwise the full name -- what compact UI (chips, notes) shows. */
    @JsonIgnore
    public String getShortName() {
        return (abbreviation == null || abbreviation.isBlank()) ? name : abbreviation;
    }

    private static String trim(final String str) {
        return (str == null) ? null : str.trim();
    }

    @Value
    public static class Id implements Serializable, Comparable<Id> {
        @Serial
        private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

        @JsonValue
        String value;

        public static Id from(final String id) {
            return new Id(id);
        }

        public static Id newInstance() {
            return new Id(UUID.randomUUID().toString());
        }

        @Override
        public int compareTo(final Id o) {
            return value.compareTo(o.getValue());
        }
    }
}
