package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.mail.MailRoutes;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.site.CustomDomains;
import org.paulsens.trip.site.SharedSiteOrg;
import org.paulsens.trip.util.EmailAddresses;

/**
 * The address an organization's mail goes out From (docs/org-admin.md, "The organization's sending address").
 *
 * <p>Every organization has an ALIAS on the org-site base domain, {@code <slug>@unitetrip.com}, verified with the
 * domain, so an organization whose Contact Email SES cannot send as still mails travelers from an address of its
 * own; mail to the alias is forwarded to the Contact Email. Its Email Admin picks the From among three choices: the
 * Contact Email (only when {@link #isContactSendable sendable}), the alias, or the shared no-reply; a site admin
 * may set a custom From. Automatic (nothing chosen) is the contact when sendable, else the alias. A stored choice
 * that stops being sendable (a verification lapsed, an allow-list entry removed) falls back to automatic rather
 * than failing every send.
 *
 * <p>Tenancy: SES accepts any address on a verified domain from anybody, so {@link #fromProblem} is what keeps
 * one organization from mailing as another's alias. On the base domain an organization may send only as its own
 * alias, its site-admin-set custom address, or the shared no-reply: every other mailbox there is refused,
 * including unclaimed ones, because a free name today may be another organization's slug tomorrow.
 *
 * <p>Resolution never growls ({@code PageFeedback}): background senders (chat, the digest, reminders) call it
 * with no Faces context. Only the {@code save*} methods, which pages call, report to the page.
 */
@Named("orgMail")
@ApplicationScoped
public class OrgSendingAddress {
    public static final String CONTACT = "contact";
    public static final String ALIAS = "alias";
    public static final String NOREPLY = "noreply";
    public static final String CUSTOM = "custom";
    /** The shared no-reply mailbox on the base domain, which every organization may send as. */
    static final String NO_REPLY_LOCAL = "no-reply";
    /** Every choice that may be stored; "" (automatic) is stored as null. */
    private static final Set<String> MODES = Set.of(CONTACT, ALIAS, NOREPLY, CUSTOM);

    /**
     * Mailboxes on the base domain no organization's alias may ever be: mail plumbing, role addresses that
     * receivers and abuse desks write to, and this application's own senders. The account's own forwarding
     * routes are added at run time ({@link #reservedLocalParts}) because they are deployment data, not code.
     */
    static final Set<String> RESERVED_LOCAL_PARTS = Set.of("postmaster", "abuse", "hostmaster", "webmaster",
            "mailer-daemon", "root", "forwarder", "bounce", NO_REPLY_LOCAL, "noreply", "info", "support",
            "security", "admin");

    private final Supplier<List<String>> verifiedDomains;
    private final Supplier<List<String>> verifiedAddresses;
    private final Supplier<String> baseDomain;
    private final Supplier<List<Organization>> organizations;
    private final Supplier<Set<String>> routedLocalParts;
    /** The shared sending domains: every organization sends from them, so no organization owns one's mailboxes. */
    private Supplier<List<String>> sharedDomains = OrgSendingAddress::configuredSharedDomains;

    public OrgSendingAddress() {
        this(MailCommands::siteVerifiedDomains, MailCommands::siteVerifiedAddresses,
                OrgSendingAddress::configuredBaseDomain, OrgSendingAddress::storedOrganizations,
                OrgSendingAddress::staticForwardingNames);
    }

    /** Test seam: SES's verified lists, the base domain, every organization, and the account's routed names. */
    OrgSendingAddress(final Supplier<List<String>> verifiedDomains, final Supplier<List<String>> verifiedAddresses,
            final Supplier<String> baseDomain, final Supplier<List<Organization>> organizations,
            final Supplier<Set<String>> routedLocalParts) {
        this.verifiedDomains = verifiedDomains;
        this.verifiedAddresses = verifiedAddresses;
        this.baseDomain = baseDomain;
        this.organizations = organizations;
        this.routedLocalParts = routedLocalParts;
    }

    // ------------------------------------------------------------------ resolution

    /**
     * The From this organization's mail goes out with, as {@code "Org Name <addr>"}, or null when it has none
     * (no organization, or no slug and no sendable contact): callers then use the site's From.
     */
    public String sendingAddress(final Organization org) {
        if (org == null) {
            return null;
        }
        final String chosen = chosenAddress(org, org.getMailFromMode());
        if (chosen != null) {
            return chosen;
        }
        return automaticAddress(org);
    }

    /** {@link #sendingAddress} for the organization that owns a trip; null for an org-less trip. */
    public String sendingAddressForTrip(final Trip trip) {
        return sendingAddress(ownerOf(trip));
    }

    /** {@link #sendingAddress} by organization id, for pages. */
    public String sendingAddressOf(final String orgId) {
        return sendingAddress(find(orgId));
    }

    /** The stored choice ("" = automatic), the Email tab's radio seed. */
    public String storedMode(final String orgId) {
        return modeOf(find(orgId));
    }

    private static String modeOf(final Organization org) {
        return (org == null || org.getMailFromMode() == null) ? "" : org.getMailFromMode();
    }

    /** The bare alias {@code <slug>@<base>}, or null without a slug, with a reserved slug, or off SES. */
    public String aliasOf(final Organization org) {
        return aliasOf(org, reservedLocalParts());
    }

    /** {@link #aliasOf} against a reserved set the caller read once, for loops over every organization. */
    private String aliasOf(final Organization org, final Set<String> reserved) {
        final String slug = (org == null || org.getSlug() == null) ? "" : org.getSlug().trim().toLowerCase(Locale.ROOT);
        if (slug.isEmpty() || reserved.contains(slug) || !isBaseVerified()) {
            return null;
        }
        return slug + "@" + base();
    }

    /** {@link #aliasOf} by organization id, for pages; "" when there is none. */
    public String aliasOfOrg(final String orgId) {
        final String alias = aliasOf(find(orgId));
        return alias == null ? "" : alias;
    }

    /** The shared no-reply address on the base domain, or null while SES does not verify that domain. */
    public String noReplyAddress() {
        return isBaseVerified() ? NO_REPLY_LOCAL + "@" + base() : null;
    }

    /**
     * Whether SES can send as this organization's Contact Email AND the organization is entitled to it: the
     * address is verified (its domain, or the address itself) and is either on the organization's own custom
     * domain or on the exact-address allow-list a site admin keeps for it ({@link Organization#getMailAddresses}).
     * Verified alone is not enough: every address SES verifies is verified for everyone in the one account, so an
     * org admin could otherwise name another tenant's (or the site owner's) address as their contact and send as it.
     */
    public boolean isContactSendable(final Organization org) {
        final String contact = bare(org == null ? null : org.getContactEmail());
        if (contact == null || !isVerified(contact)) {
            return false;
        }
        // A custom domain that is a shared sending domain owns none of that domain's mailboxes: other organizations
        // send from them, so a contact there needs the allow-list like anybody's. Two terms, either enough. The
        // DOMAIN is on the shared list: the same answer however an organization came to hold one. Or the
        // organization is the one that may hold such a domain (SharedSiteOrg): the list is a setting, and emptying
        // it must not hand that organization every mailbox of the domain it holds.
        final String custom = CustomDomains.normalize(org.getCustomDomain());
        final boolean shared = custom != null
                && (SharedSiteOrg.is(org) || lowered(sharedDomains.get()).contains(custom));
        final String own = shared ? null : custom;
        final boolean owned = domainOf(contact).equals(own) || lowered(org.getMailAddresses()).contains(contact);
        return owned && fromProblem(org, contact) == null;
    }

    /**
     * The Email tab's radio items as {@code label}/{@code value}/{@code disabled} maps ({@code f:selectItem} has
     * no {@code rendered}, so which items exist is decided here): Automatic, the Contact Email (disabled until it
     * is sendable), the alias (disabled without one), the shared no-reply, and Custom for a site admin. Each label
     * names the address it stands for, so no choice is a mystery.
     *
     * <p>The STORED choice is always offered and never disabled, Custom included for an Email Admin (labeled with
     * the site admin's address): a radio group with no checked item posts "" on Save, so a choice that is missing
     * or disabled would silently turn into automatic when somebody saves the tab for any other reason.
     */
    public List<Map<String, Object>> choices(final String orgId, final boolean siteAdmin) {
        final Organization org = find(orgId);
        final String stored = modeOf(org);
        final String automatic = (org == null) ? null : automaticAddress(org);
        final String contact = bare(org == null ? null : org.getContactEmail());
        final boolean contactSendable = isContactSendable(org);
        final String alias = aliasOf(org);
        final String noReply = noReplyAddress();
        final List<Map<String, Object>> items = new java.util.ArrayList<>();
        items.add(choice("", automatic == null ? Text.get("feedback.orgSendingAddress.choice.automaticSite")
                : Text.get("feedback.orgSendingAddress.choice.automatic", bare(automatic)), false));
        items.add(choice(CONTACT, contact == null ? Text.get("feedback.orgSendingAddress.choice.noContact")
                : Text.get(contactSendable ? "feedback.orgSendingAddress.choice.contact"
                        : "feedback.orgSendingAddress.choice.contactUnavailable", contact),
                !contactSendable && !CONTACT.equals(stored)));
        items.add(choice(ALIAS, alias == null ? Text.get("feedback.orgSendingAddress.choice.noAlias")
                : Text.get("feedback.orgSendingAddress.choice.alias", alias), alias == null && !ALIAS.equals(stored)));
        items.add(choice(NOREPLY, Text.get("feedback.orgSendingAddress.choice.noreply",
                noReply == null ? "" : noReply), noReply == null && !NOREPLY.equals(stored)));
        if (siteAdmin) {
            items.add(choice(CUSTOM, Text.get("feedback.orgSendingAddress.choice.custom"), false));
        } else if (CUSTOM.equals(stored)) {
            final String custom = bare(org.getMailFrom());
            items.add(choice(CUSTOM, Text.get("feedback.orgSendingAddress.choice.customStored",
                    custom == null ? "" : custom), false));
        }
        return items;
    }

    private static Map<String, Object> choice(final String value, final String label, final boolean disabled) {
        return Map.of("value", value, "label", label, "disabled", disabled);
    }

    /**
     * Where mail to this organization's alias is forwarded, for the Email tab's note: its Contact Email, or "" when
     * nothing is forwarded (no alias, no usable contact, or a contact on the base domain, which would loop).
     */
    public String forwardTarget(final String orgId) {
        final Organization org = find(orgId);
        final String alias = aliasOf(org);
        final Route route = (alias == null) ? null : inboundRoutes(List.of(org)).get(alias);
        return route == null ? "" : route.target();
    }

    // ------------------------------------------------------------------ tenancy on the base domain

    /**
     * Why {@code org} may not send as {@code from}, or null when it may. Only the base domain is restricted here:
     * there an organization may use its own alias, its custom address, or the shared no-reply, and nothing else.
     * Other domains are the domain allow-list's business ({@code OrgCommands.mailDomains}). A null organization is
     * site-level mail, composed by site admins, and is not restricted.
     */
    public String fromProblem(final Organization org, final String from) {
        final String address = bare(from);
        if (org == null || address == null || !domainOf(address).equals(base())) {
            return null;
        }
        if (address.equals(aliasOf(org)) || localOf(address).equals(NO_REPLY_LOCAL)
                || address.equals(bare(org.getMailFrom()))) {
            return null;
        }
        return Text.get("feedback.orgSendingAddress.notYours", address, ownChoices(org));
    }

    /**
     * Whether {@code from} is one of the addresses this organization may always send as, whatever its domain
     * allow-list says: its alias, the shared no-reply, its custom address and its sendable contact. The allow-list
     * narrows what a composer offers; it cannot take away the organization's own identity.
     */
    public boolean isOwnAddress(final Organization org, final String from) {
        final String address = bare(from);
        if (org == null || address == null) {
            return false;
        }
        return address.equals(aliasOf(org)) || address.equals(noReplyAddress())
                || address.equals(bare(customAddress(org)))
                || isContactSendable(org) && address.equals(bare(org.getContactEmail()));
    }

    /**
     * Why a site admin may not give {@code org} the custom From {@code from}, or null: the address must be valid
     * and verified, and on the base domain it must not be a reserved mailbox or another organization's alias or
     * custom address.
     */
    public String customProblem(final Organization org, final String from) {
        final String address = bare(from);
        if (address == null || !isVerified(address)) {
            return Text.get("feedback.orgSendingAddress.notVerified", from == null ? "" : from.trim());
        }
        if (!domainOf(address).equals(base())) {
            return null;
        }
        final Set<String> reserved = reservedLocalParts();
        if (reserved.contains(localOf(address))) {
            return Text.get("feedback.orgSendingAddress.reserved", address);
        }
        return claimedByAnother(org, address, reserved) ? Text.get("feedback.orgSendingAddress.taken", address) : null;
    }

    /**
     * Why {@code slug} may not be {@code org}'s, as far as its alias goes, or null: the alias it makes must not be
     * a reserved mailbox or another organization's custom address. The slug rules themselves (shape, the
     * platform's reserved labels, uniqueness) are {@code OrgCommands.applySlug}'s.
     */
    public String slugProblem(final Organization org, final String slug) {
        final String wanted = (slug == null) ? "" : slug.trim().toLowerCase(Locale.ROOT);
        if (wanted.isEmpty()) {
            return null;
        }
        final Set<String> reserved = reservedLocalParts();
        if (reserved.contains(wanted)) {
            return Text.get("feedback.orgSendingAddress.slugIsMailbox", wanted + "@" + base());
        }
        return claimedByAnother(org, wanted + "@" + base(), reserved)
                ? Text.get("feedback.orgSendingAddress.taken", wanted + "@" + base()) : null;
    }

    /**
     * {@code domains} (an organization's allowed sending domains) plus the base domain when the organization has
     * an alias there: its own address is never taken away by a narrowed allow-list, and {@link #fromProblem}
     * keeps every other mailbox on that domain out of reach.
     */
    public List<String> withAliasDomain(final Organization org, final List<String> domains) {
        if (aliasOf(org) == null || domains.contains(base())) {
            return domains;
        }
        return Stream.concat(domains.stream(), Stream.of(base())).sorted().toList();
    }

    /**
     * A composer's From, refused (growl, null) when it is a base-domain mailbox that is not {@code org}'s; null
     * stays null (the composer already growled). The page-side twin of {@link #fromProblem}.
     */
    public String checked(final Organization org, final String composed) {
        final String problem = (composed == null) ? null : fromProblem(org, composed);
        if (problem != null) {
            PageFeedback.error(problem);
            return null;
        }
        return composed;
    }

    /** {@link #checked} for the organization that owns a trip. */
    public String checkedForTrip(final Trip trip, final String composed) {
        return checked(ownerOf(trip), composed);
    }

    /** The reserved mailboxes: the fixed list plus the account's own forwarding routes on the base domain. */
    public Set<String> reservedLocalParts() {
        return Stream.concat(RESERVED_LOCAL_PARTS.stream(), routedLocalParts.get().stream())
                .map(local -> local.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    // ------------------------------------------------------------------ inbound forwarding

    /**
     * Every address on the base domain that should be forwarded, to the Contact Email of the organization it
     * belongs to: each alias, and a custom From on the base domain. An organization without a usable contact, or
     * whose contact is itself on the base domain (a forward to ourselves would loop), has no route; a reserved
     * mailbox and a second claim on one address are skipped. Sorted by address, organizations visited by id, so
     * the same organizations always produce the same map. What {@code mail.MailRoutes} writes for the receiving
     * side.
     */
    public Map<String, Route> inboundRoutes(final List<Organization> orgs) {
        final Map<String, Route> routes = new TreeMap<>();
        final Set<String> reserved = reservedLocalParts();
        orgs.stream()
                .sorted(Comparator.comparing(org -> org.getId().getValue()))
                .forEach(org -> addRoutes(routes, org, reserved));
        return routes;
    }

    /** One forwarding route: the organization the address belongs to, and where its mail goes. */
    public record Route(String orgId, String target) {
    }

    private void addRoutes(final Map<String, Route> routes, final Organization org, final Set<String> reserved) {
        final String target = bare(org.getContactEmail());
        if (target == null || domainOf(target).equals(base())) {
            return;
        }
        final String custom = bare(org.getMailFrom());
        Stream.of(aliasOf(org, reserved), custom != null && domainOf(custom).equals(base()) ? custom : null)
                .filter(address -> address != null && !reserved.contains(localOf(address)))
                .forEach(address -> routes.putIfAbsent(address, new Route(org.getId().getValue(), target)));
    }

    // ------------------------------------------------------------------ saves (pages)

    /**
     * Whether {@code orgs}' caller chooses this organization's sending address: its Email Admins and site admins
     * ({@link OrgSaveScope#SENDING_ADDRESS}). What the Email tab enables the choice by, and what its Save asks.
     */
    public boolean mayChoose(final OrgCommands orgs, final String orgId) {
        return orgs != null && OrgSaveScope.SENDING_ADDRESS.allows(orgs, orgId);
    }

    /**
     * The Email tab's sending-address save: the Email Admin's choice among contact, alias and no-reply ("" =
     * automatic), or a site admin's custom From composed from the three composer fields. Refused (growl + false)
     * for a caller who is no Email Admin of the organization, for an unknown choice, for {@code custom} from
     * anyone but a site admin, for a contact choice SES cannot send as, and for a custom address
     * {@link #customProblem} names.
     * A choice of its own rather than an argument of {@code saveOrgMailDomains}: the address is the Email
     * Admin's call, where the Email tab's domain default is an Org Web Dev's.
     *
     * <p>The tab posts its choice on every Save, so the STORED choice coming back means "leave it alone": it
     * succeeds without a sendability check and writes nothing, or somebody saving the tab for its domains
     * would be refused over a Contact Email that lapsed, or lose a site admin's custom From. Only a site admin's
     * Custom is composed again, since that is how they edit the address. Any other choice clears the custom From,
     * so its route on the base domain, and its name, are released on the next reconcile.
     */
    public boolean saveSendingChoice(final OrgCommands orgs, final String orgId, final String mode,
            final String name, final String local, final String domain) {
        final Organization fresh = orgs.freshOrg(orgId);
        if (fresh == null || !mayChoose(orgs, orgId)) {
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgSendingAddress.adminsOnly"));
        }
        final String wanted = (mode == null) ? "" : mode.trim();
        if (!wanted.isEmpty() && !MODES.contains(wanted)) {
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgSendingAddress.unknownChoice", wanted));
        }
        final boolean siteAdmin = orgs.caller().isSiteAdmin();
        if (wanted.equals(modeOf(fresh)) && !(siteAdmin && CUSTOM.equals(wanted))) {
            return true;
        }
        if (CUSTOM.equals(wanted)) {
            if (!siteAdmin) {
                return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                        Text.get("feedback.orgSendingAddress.customSiteAdminOnly"));
            }
            final String composed = composeCustom(fresh, name, local, domain);
            if (composed == null) {
                return false;
            }
            fresh.setMailFrom(composed);
        } else if (CONTACT.equals(wanted) && !isContactSendable(fresh)) {
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgSendingAddress.contactNotSendable"));
        } else {
            fresh.setMailFrom(null);
        }
        fresh.setMailFromMode(wanted.isEmpty() ? null : wanted);
        return OrgSaveScope.SENDING_ADDRESS.save(orgs, fresh);
    }

    /**
     * A site admin's exact-address allow-list save ({@link Organization#getMailAddresses}): each entry must be a
     * well-formed address; blank lines are dropped and the rest lowercased. Site admins only, like the domain
     * allow-list.
     */
    public boolean saveMailAddresses(final OrgCommands orgs, final String orgId, final String text) {
        final Organization fresh = orgs.freshOrg(orgId);
        if (fresh == null || !orgs.caller().isSiteAdmin()) {
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgSendingAddress.siteAdminOnly"));
        }
        final List<String> entries = Stream.of((text == null ? "" : text).split("[,\\s]+"))
                .filter(entry -> !entry.isBlank())
                .toList();
        final List<String> bad = entries.stream().filter(entry -> !EmailAddresses.isValid(entry)).toList();
        if (!bad.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.shared.unableToSave"),
                    Text.get("feedback.orgSendingAddress.badAddresses", String.join(", ", bad)));
        }
        fresh.setMailAddresses(entries.isEmpty() ? null : lowered(entries).stream().distinct().sorted().toList());
        return orgs.saveOrganization(fresh);
    }

    /** The exact-address allow-list as one line per address, the site admin's editor seed. */
    public String storedMailAddresses(final String orgId) {
        final Organization org = find(orgId);
        return (org == null || org.getMailAddresses() == null) ? "" : String.join("\n", org.getMailAddresses());
    }

    private String composeCustom(final Organization org, final String name, final String local,
            final String domain) {
        final String address = ((local == null) ? "" : local.trim()) + "@"
                + ((domain == null) ? "" : domain.trim().toLowerCase(Locale.ROOT));
        final String problem = customProblem(org, address);
        if (problem != null) {
            PageFeedback.refuse(Text.get("feedback.shared.unableToSave"), problem);
            return null;
        }
        return named(name == null || name.isBlank() ? org.getName() : name, bare(address));
    }

    // ------------------------------------------------------------------ plumbing

    private String chosenAddress(final Organization org, final String mode) {
        if (mode == null) {
            return null;
        }
        final String bare = switch (mode) {
            case CONTACT -> isContactSendable(org) ? bare(org.getContactEmail()) : null;
            case ALIAS -> aliasOf(org);
            case NOREPLY -> noReplyAddress();
            case CUSTOM -> bare(customAddress(org));
            default -> null;
        };
        if (bare == null) {
            return null;
        }
        return CUSTOM.equals(mode) ? customAddress(org) : named(org.getName(), bare);
    }

    private String automaticAddress(final Organization org) {
        if (isContactSendable(org)) {
            return named(org.getName(), bare(org.getContactEmail()));
        }
        final String alias = aliasOf(org);
        return alias == null ? null : named(org.getName(), alias);
    }

    /** The stored custom From while it is still verified and the organization's to use, else null. */
    private String customAddress(final Organization org) {
        final String stored = org.getMailFrom();
        final String address = bare(stored);
        if (address == null || !isVerified(address) || claimedByAnother(org, address, reservedLocalParts())) {
            return null;
        }
        return stored.trim();
    }

    /** Whether another organization's alias or custom From is {@code address}; {@code reserved} is read once. */
    private boolean claimedByAnother(final Organization org, final String address, final Set<String> reserved) {
        final String mine = (org == null || org.getId() == null) ? "" : org.getId().getValue();
        return organizations.get().stream()
                .filter(other -> other.getId() != null && !other.getId().getValue().equals(mine))
                .anyMatch(other -> address.equals(aliasOf(other, reserved))
                        || address.equals(bare(other.getMailFrom())));
    }

    /** "On {base} you can send as X, no-reply@{base}" -- the refusal's list of what IS allowed. */
    private String ownChoices(final Organization org) {
        return Stream.of(aliasOf(org), noReplyAddress(), bare(org.getMailFrom()))
                .filter(address -> address != null && domainOf(address).equals(base()))
                .distinct()
                .collect(Collectors.joining(", "));
    }

    private static String named(final String name, final String address) {
        final String phrase = EmailAddresses.phrase(name == null ? "" : name.replaceAll("[<>]", " "));
        return phrase.isEmpty() ? address : phrase + " <" + address + ">";
    }

    private boolean isVerified(final String address) {
        return verifiedDomains.get().contains(domainOf(address)) || verifiedAddresses.get().contains(address);
    }

    private boolean isBaseVerified() {
        return verifiedDomains.get().contains(base());
    }

    private String base() {
        final String configured = baseDomain.get();
        return configured == null ? "" : configured.trim().toLowerCase(Locale.ROOT);
    }

    private Organization find(final String orgId) {
        if (orgId == null || orgId.isBlank()) {
            return null;
        }
        return organizations.get().stream()
                .filter(org -> org.getId() != null && orgId.equals(org.getId().getValue()))
                .findFirst()
                .orElse(null);
    }

    private Organization ownerOf(final Trip trip) {
        return (trip == null) ? null : find(trip.getOrgId());
    }

    /** The lowercased bare address inside a From or contact value, or null when it is not a usable address. */
    static String bare(final String value) {
        final String address = EmailAddresses.normalize(MailAddressCommands.addressOf(value));
        return address == null ? null : address.toLowerCase(Locale.ROOT);
    }

    private static String domainOf(final String address) {
        return MailAddressCommands.domainOf(address);
    }

    private static String localOf(final String address) {
        return MailAddressCommands.localOf(address).toLowerCase(Locale.ROOT);
    }

    private static List<String> lowered(final List<String> values) {
        return (values == null) ? List.of() : values.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .toList();
    }

    private static List<String> configuredSharedDomains() {
        return MailAddressCommands.sharedDomains(new ConfigCommands());
    }

    /** Test seam: the shared sending domains. */
    void setSharedDomains(final Supplier<List<String>> source) {
        this.sharedDomains = source;
    }

    private static String configuredBaseDomain() {
        return new ConfigCommands().getString(KnownSettings.SITE_ORGSITES_BASE_DOMAIN);
    }

    private static List<Organization> storedOrganizations() {
        return DAO.getInstance().getOrganizations(Cached.YES);
    }

    /** The account's static forwarding names, from the inbound sync's status row (memoized there). */
    private static Set<String> staticForwardingNames() {
        return MailRoutes.getInstance().staticLocalParts();
    }
}
