package org.paulsens.trip.action;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Named;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.AdminDocKind;
import org.paulsens.trip.model.Organization;
import org.paulsens.trip.model.PaymentProcessorConfig;
import org.paulsens.trip.model.WaiverDocument;
import org.paulsens.trip.model.store.PickupLocation;
import org.paulsens.trip.model.store.StoreAccounts;
import org.paulsens.trip.model.store.StoreSettings;
import org.paulsens.trip.model.store.TaxCategory;
import org.paulsens.trip.model.store.TaxLevel;
import org.paulsens.trip.model.store.TaxMode;
import org.paulsens.trip.store.StoreIds;
import org.paulsens.trip.store.TaxRates;
import org.paulsens.trip.util.EmailAddresses;
import org.paulsens.trip.util.Util;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * A store's own settings as its Store Admin changes them ({@code docs/store.md}, "StoreSettingsCommands"),
 * exposed as {@code #{storeSettings}}: the open switch, the general form, the pickup locations with their sales
 * tax, the tax switch, and the two store policies' starting texts.
 *
 * <p><b>Every write is one change on a FRESH read.</b> The row is read uncached inside the command, ONE field
 * or one list entry is changed (the general form copies only the fields it owns), and the row is put back at the
 * version just read. So a form that was open for an hour cannot put back an old tax rate or reopen a closed
 * store, and two admins changing different things never undo each other; the versioned put only refuses a write
 * that raced another in the same moment.
 *
 * <p><b>Who.</b> {@code StoreAccess.canManageStore}, asked by every method: a site administrator or the
 * organization's Store Admin, and only while the store is available. Nobody else reads the settings here.
 *
 * <p>Each write is audited in the organization's trail ({@code settings}), with the old and the new value of a
 * tax rate, the tax switch and the open switch, and tells {@code StoreAccess} to forget what this request worked
 * out about the store being open. A command answers false after saying why through {@link PageFeedback}; a true
 * answer says nothing.
 */
@Slf4j
@Named("storeSettings")
@ApplicationScoped
public class StoreSettingsCommands {

    static final int MAX_NAME = 80;
    static final int MAX_INTRO = 20_000;
    static final int MAX_CATEGORIES = 30;
    static final int MAX_CATEGORY = 40;
    static final int MAX_NOTIFY = 10;
    static final int MAX_ACCOUNT = 100;
    static final int MAX_ADDRESS = 300;
    static final int MAX_INSTRUCTIONS = 500;
    static final int MAX_JURISDICTION = 120;
    static final int MAX_LEVELS = 6;
    static final int MAX_LEVEL_LABEL = 40;
    static final int MAX_SELLER_PHONE = 40;
    /** The longest address a mail system must accept (RFC 5321's path limit, less its brackets). */
    static final int MAX_EMAIL = 254;

    /** What {@link #taxableChoice} answers and {@link #setTaxable} takes. */
    public static final String TAX_DEFAULT = "DEFAULT";
    public static final String TAX_TAXED = "TAXED";
    public static final String TAX_EXEMPT = "EXEMPT";

    /** What {@link #openProblemCodes} answers, in the order {@link #openProblems} lists the sentences. */
    public static final String NO_PROCESSOR = "NO_PROCESSOR";
    public static final String NO_PICKUP = "NO_PICKUP";
    public static final String NO_TERMS = "NO_TERMS";
    public static final String NO_REFUND_POLICY = "NO_REFUND_POLICY";
    public static final String NO_SELLER_ADDRESS = "NO_SELLER_ADDRESS";

    /** The request memo of the processor menu's choices, before the org id. */
    private static final String PROCESSORS_MEMO = "storeSettings.processors:";

    private static final Pattern LINES = Pattern.compile("[\\r\\n]+");
    private static final Pattern LIST_SEPARATORS = Pattern.compile("[\\r\\n,;]+");
    /** What may stand between a typed tax level's label and its percent ("State 6.25", "City: 2%"). */
    private static final String LEVEL_SEPARATORS = " \t:=";
    private static final List<String> ZONE_PREFIXES =
            List.of("America/", "Pacific/", "Europe/", "Asia/", "Australia/", "Africa/", "Atlantic/");

    private final Supplier<Caller> callerSource;
    private final StoreAccess access;
    private final WaiverCommands waivers;
    private final Supplier<AuditCommands> auditSource;

    public StoreSettingsCommands() {
        this(Caller::bound);
    }

    /** Test and REST seam: the caller every gate is asked for. */
    public StoreSettingsCommands(final Supplier<Caller> callerSource) {
        this.callerSource = callerSource;
        this.access = new StoreAccess(callerSource);
        this.waivers = new WaiverCommands(callerSource);
        this.auditSource = AuditCommands::new;
    }

    // ------------------------------------------------------------------ reads

    /**
     * The settings for the settings page, read uncached; the blank settings of a store that has saved none; null
     * unless the caller manages the store. The page resolves it per request and its inputs bind into it;
     * {@link #save} then copies the general fields onto a fresh read.
     */
    public StoreSettings forEdit(final String orgId) {
        return access.canManageStore(orgId) ? read(orgId) : null;
    }

    /**
     * Why the store cannot be opened, as whole sentences: no payment processor, no pickup location, no seller
     * address, a policy not published. Empty when it is ready, and for a caller who does not manage it.
     */
    public List<String> openProblems(final String orgId) {
        return openProblemList(orgId).stream().map(OpenProblem::sentence).toList();
    }

    /**
     * {@link #openProblems} as stable codes, one per sentence and in the same order ({@value #NO_PROCESSOR},
     * {@value #NO_PICKUP}, {@value #NO_TERMS}, {@value #NO_REFUND_POLICY}, {@value #NO_SELLER_ADDRESS}), so the
     * page can point each problem at the section that fixes it without comparing sentences. Both lists are read
     * from the ONE list of problems ({@link #openProblemsOf}), so they cannot disagree.
     */
    public List<String> openProblemCodes(final String orgId) {
        return openProblemList(orgId).stream().map(OpenProblem::code).toList();
    }

    private List<OpenProblem> openProblemList(final String orgId) {
        return access.canManageStore(orgId) ? openProblemsOf(orgId, read(orgId)) : List.of();
    }

    /** One thing that keeps the store from opening: the code a page branches on and the sentence a person reads. */
    private record OpenProblem(String code, String sentence) {
    }

    /**
     * What the store's "paid through" menu offers beside "the organization's default": the organization's
     * ENABLED payment processor configs, by label, read from the organization's own partition, plus the config
     * the store's settings NAME NOW even when it has since been turned off. Without that one the menu could not
     * show the store's current value, and saving the form would quietly put the store on the organization's
     * default. It is listed with its label saying it is not enabled (a display copy; the stored row is not
     * touched), and choosing it changes nothing: the store stays closed until a config that works is chosen.
     */
    public List<PaymentProcessorConfig> processorChoices(final String orgId) {
        if (!access.canManageStore(orgId)) {
            return List.of();
        }
        return RequestMemo.get(PROCESSORS_MEMO + orgId.trim(), () -> processorsOf(orgId.trim()));
    }

    private static List<PaymentProcessorConfig> processorsOf(final String orgId) {
        final String stored = read(orgId).getProcessorConfigId();
        return DAO.getInstance().getPaymentProcessorConfigs(Organization.Id.from(orgId), Cached.YES).stream()
                .filter(config -> config.isEnabled() || config.getId().getValue().equals(stored))
                .map(StoreSettingsCommands::asChoice)
                .sorted(Comparator.comparing(PaymentProcessorConfig::getLabel,
                        Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
    }

    /** A config as the menu lists it: itself when enabled, else a copy whose label says it is not enabled. */
    private static PaymentProcessorConfig asChoice(final PaymentProcessorConfig config) {
        if (config.isEnabled()) {
            return config;
        }
        return PaymentProcessorConfig.builder()
                .id(config.getId())
                .orgId(config.getOrgId())
                .label(Text.get("feedback.storeSettings.processorNotEnabled", config.getLabel()))
                .type(config.getType())
                .mode(config.getMode())
                .enabled(false)
                .build();
    }

    /** The zones the store's time zone menu offers, sorted, UTC included. */
    public List<String> timeZones() {
        return ZoneId.getAvailableZoneIds().stream().filter(StoreSettingsCommands::offered).sorted().toList();
    }

    private static boolean offered(final String zone) {
        return "UTC".equals(zone) || ZONE_PREFIXES.stream().anyMatch(zone::startsWith);
    }

    // ------------------------------------------------------------------ the general form

    /**
     * Saves the general form: the store's name, intro, time zone, categories, notify addresses, processor,
     * account names and the seller's address, email and phone, copied from {@code edited} onto a FRESH read.
     * Nothing else {@code edited} holds is looked at: the switches and the pickup locations have their own
     * commands.
     */
    public boolean save(final StoreSettings edited) {
        final StoreSettings fresh = (edited == null) ? null : forWrite(edited.getOrgId());
        if (fresh == null) {
            return false;
        }
        final List<String> categories = cleanList(edited.getCategories(), false);
        final List<String> notify = cleanList(edited.getNotifyEmails(), true);
        final String intro = RichTextHtml.clean(edited.getIntroHtml());
        final String problem = generalProblem(fresh, edited, categories, notify, intro);
        if (problem != null) {
            return PageFeedback.refuse(Text.get("feedback.shared.notSaved"), problem);
        }
        final String changed = generalChanges(fresh, edited);
        fresh.setName(Util.trimToNull(edited.getName()));
        fresh.setIntroHtml(Util.trimToNull(intro));
        fresh.setTimeZone(Util.trimToNull(edited.getTimeZone()));
        fresh.setCategories(categories);
        fresh.setNotifyEmails(notify);
        fresh.setProcessorConfigId(Util.trimToNull(edited.getProcessorConfigId()));
        fresh.setAccounts(accountsOf(edited.getAccounts()));
        fresh.setSellerAddress(edited.getSellerAddress());
        fresh.setSellerEmail(edited.getSellerEmail());
        fresh.setSellerPhone(edited.getSellerPhone());
        return store(fresh, "Store settings saved" + changed);
    }

    /** The categories as the text a form edits, one per line. */
    public String categoriesText(final StoreSettings settings) {
        return settings == null ? "" : String.join("\n", settings.getCategories());
    }

    /** Puts the categories typed one per line (or separated by commas) onto the edited copy, before {@link #save}. */
    public boolean setCategoriesText(final StoreSettings settings, final String text) {
        if (settings != null) {
            settings.setCategories(split(text));
        }
        return settings != null;
    }

    /** The notify addresses as the text a form edits, one per line. */
    public String notifyText(final StoreSettings settings) {
        return settings == null ? "" : String.join("\n", settings.getNotifyEmails());
    }

    /** Puts the addresses typed one per line (or separated by commas) onto the edited copy, before {@link #save}. */
    public boolean setNotifyText(final StoreSettings settings, final String text) {
        if (settings != null) {
            settings.setNotifyEmails(split(text));
        }
        return settings != null;
    }

    private String generalProblem(final StoreSettings fresh, final StoreSettings edited,
            final List<String> categories, final List<String> notify, final String intro) {
        if (tooLong(edited.getName(), MAX_NAME)) {
            return Text.get("feedback.storeSettings.nameTooLong", MAX_NAME);
        }
        if (intro != null && intro.length() > MAX_INTRO) {
            return Text.get("feedback.storeSettings.introTooLong", MAX_INTRO);
        }
        final String zone = Util.trimToNull(edited.getTimeZone());
        if (zone != null && !ZoneId.getAvailableZoneIds().contains(zone)) {
            return Text.get("feedback.storeSettings.zoneUnknown");
        }
        if (categories.size() > MAX_CATEGORIES || categories.stream().anyMatch(one -> one.length() > MAX_CATEGORY)) {
            return Text.get("feedback.storeSettings.categoriesTooMany", MAX_CATEGORIES, MAX_CATEGORY);
        }
        final String badAddress = notify.stream().filter(one -> !EmailAddresses.isValid(one)).findFirst()
                .orElse(null);
        if (badAddress != null) {
            return Text.get("feedback.storeSettings.notifyInvalid", badAddress);
        }
        if (notify.size() > MAX_NOTIFY) {
            return Text.get("feedback.storeSettings.notifyTooMany", MAX_NOTIFY);
        }
        final String processor = Util.trimToNull(edited.getProcessorConfigId());
        // The config the store already names is kept as it is, whatever became of it (turned off, even
        // deleted): only a CHANGE has to be one of the choices. Saving a name must never move the money.
        if (processor != null && !processor.equals(fresh.getProcessorConfigId())
                && processorChoices(fresh.getOrgId()).stream()
                        .noneMatch(config -> config.isEnabled() && processor.equals(config.getId().getValue()))) {
            return Text.get("feedback.storeSettings.processorUnknown");
        }
        final String seller = sellerProblem(edited);
        return seller != null ? seller : accountsProblem(edited.getAccounts());
    }

    /**
     * Why the seller's identity cannot be saved, or null. A blank field is fine here: the address is required to
     * OPEN the store ({@link #openProblems}), not to save a form half filled in.
     */
    private static String sellerProblem(final StoreSettings edited) {
        if (tooLong(edited.getSellerAddress(), MAX_ADDRESS)) {
            return Text.get("feedback.storeSettings.sellerAddressTooLong", MAX_ADDRESS);
        }
        final String email = Util.trimToNull(edited.getSellerEmail());
        if (email != null && (email.length() > MAX_EMAIL || !EmailAddresses.isValid(email))) {
            return Text.get("feedback.storeSettings.notifyInvalid", email);
        }
        return tooLong(edited.getSellerPhone(), MAX_SELLER_PHONE)
                ? Text.get("feedback.storeSettings.sellerPhoneTooLong", MAX_SELLER_PHONE) : null;
    }

    private static String accountsProblem(final StoreAccounts accounts) {
        final boolean tooLong = accounts != null && (tooLong(accounts.getClearing(), MAX_ACCOUNT)
                || tooLong(accounts.getSales(), MAX_ACCOUNT) || tooLong(accounts.getSalesTaxPayable(), MAX_ACCOUNT)
                || tooLong(accounts.getRefunds(), MAX_ACCOUNT));
        return tooLong ? Text.get("feedback.storeSettings.accountTooLong", MAX_ACCOUNT) : null;
    }

    /** A copy through the builder, so a blanked account name reads as its default again. */
    private static StoreAccounts accountsOf(final StoreAccounts typed) {
        return typed == null ? new StoreAccounts() : StoreAccounts.builder().clearing(typed.getClearing())
                .sales(typed.getSales()).salesTaxPayable(typed.getSalesTaxPayable()).refunds(typed.getRefunds())
                .build();
    }

    /** The audit line's tail: the two general fields whose change moves money or time, old and new. */
    private static String generalChanges(final StoreSettings was, final StoreSettings now) {
        final String zone = Util.trimToNull(now.getTimeZone());
        final String processor = Util.trimToNull(now.getProcessorConfigId());
        final List<String> notes = new ArrayList<>();
        if (!Objects.equals(was.getTimeZone(), zone)) {
            notes.add("time zone " + was.getTimeZone() + " -> " + zone);
        }
        if (!Objects.equals(was.getProcessorConfigId(), processor)) {
            notes.add("processor " + was.getProcessorConfigId() + " -> " + processor);
        }
        return notes.isEmpty() ? "" : ": " + String.join("; ", notes);
    }

    // ------------------------------------------------------------------ the two switches

    /**
     * Opens or closes the store: the Store Admin's own switch. Opening is refused while {@link #openProblems} has
     * one; closing always works, and closes the storefront and checkout at once.
     */
    public boolean setEnabled(final String orgId, final boolean on) {
        final StoreSettings fresh = forWrite(orgId);
        if (fresh == null) {
            return false;
        }
        if (fresh.isEnabled() == on) {
            return true;
        }
        final List<OpenProblem> problems = on ? openProblemsOf(fresh.getOrgId(), fresh) : List.of();
        if (!problems.isEmpty()) {
            return PageFeedback.refuse(Text.get("feedback.storeSettings.notOpened"), problems.get(0).sentence());
        }
        fresh.setEnabled(on);
        return store(fresh, on ? "Store OPENED (was closed)" : "Store CLOSED (was open)");
    }

    /**
     * Turns sales tax collection on (each pickup location's own rate is then charged) or off (no tax line
     * anywhere). Orders already placed keep what they were charged.
     */
    public boolean setCollectsTax(final String orgId, final boolean on) {
        final StoreSettings fresh = forWrite(orgId);
        if (fresh == null) {
            return false;
        }
        if (fresh.isCollectsTax() == on && fresh.taxModeInForce() == (on ? TaxMode.MANUAL : TaxMode.NONE)) {
            return true;
        }
        final String was = fresh.isCollectsTax() ? "ON" : "OFF";
        fresh.setCollectsTax(on);
        fresh.setTaxMode(on ? TaxMode.MANUAL : TaxMode.NONE);
        return store(fresh, "Sales tax collection turned " + (on ? "ON" : "OFF") + " (was " + was + ")");
    }

    // ------------------------------------------------------------------ pickup locations

    /**
     * A copy of one pickup location for its edit form (retired ones included), or a new blank one for a blank
     * id; null for an unknown id and for a caller who does not manage the store.
     */
    public PickupLocation pickupForEdit(final String orgId, final String pickupId) {
        if (!access.canManageStore(orgId)) {
            return null;
        }
        return (pickupId == null || pickupId.isBlank()) ? new PickupLocation() : read(orgId).pickup(pickupId.trim());
    }

    /**
     * Adds a pickup location (blank id) or replaces the one with its id. Whether it is retired is never taken
     * from the form: {@link #retirePickup} and {@link #restorePickup} decide that.
     */
    public boolean savePickup(final String orgId, final PickupLocation location) {
        final StoreSettings fresh = (location == null) ? null : forWrite(orgId);
        if (fresh == null) {
            return false;
        }
        final String problem = pickupProblem(location);
        if (problem != null) {
            return PageFeedback.refuse(Text.get("feedback.shared.notSaved"), problem);
        }
        final String id = Util.trimToNull(location.getId());
        final PickupLocation stored = fresh.pickup(id);
        if (id != null && stored == null) {
            return PageFeedback.refuse(Text.get("feedback.storeSettings.pickupGone"));
        }
        final PickupLocation saved = PickupLocation.builder()
                .id(stored == null ? newPickupId(fresh) : stored.getId())
                .name(location.getName())
                .address(location.getAddress())
                .instructions(location.getInstructions())
                .jurisdictionLabel(location.getJurisdictionLabel())
                .ratePpm(location.getRatePpm())
                .levels(location.getLevels())
                .taxableOverrides(location.getTaxableOverrides())
                .retired(stored != null && stored.isRetired())
                .build();
        MoneyForms.putAt(fresh.getPickupLocations(), stored, saved);
        return store(fresh, pickupLine(stored, saved));
    }

    /** Stops offering a pickup location at checkout. Orders that chose it keep their own copy of it. */
    public boolean retirePickup(final String orgId, final String pickupId) {
        return setRetired(orgId, pickupId, true);
    }

    /** Offers a retired pickup location at checkout again. */
    public boolean restorePickup(final String orgId, final String pickupId) {
        return setRetired(orgId, pickupId, false);
    }

    private boolean setRetired(final String orgId, final String pickupId, final boolean retired) {
        final StoreSettings fresh = forWrite(orgId);
        if (fresh == null) {
            return false;
        }
        final PickupLocation location = fresh.pickup(pickupId);
        if (location == null) {
            return PageFeedback.refuse(Text.get("feedback.storeSettings.pickupGone"));
        }
        if (location.isRetired() == retired) {
            return true;
        }
        if (retired && fresh.isEnabled() && fresh.getOpenPickups().size() == 1) {
            // An open store with nowhere to pick up could take no order; closing it is the admin's own decision.
            return PageFeedback.refuse(Text.get("feedback.storeSettings.lastPickup"));
        }
        location.setRetired(retired);
        return store(fresh, "Pickup location '" + location.getName() + "' " + (retired ? "retired" : "restored"));
    }

    /**
     * A location's combined rate as the percent its form shows, with no trailing zeros: 82500 parts per million
     * is 8.25, 83750 is 8.375 ({@code TaxRates}).
     */
    public BigDecimal ratePercent(final PickupLocation location) {
        return location == null ? BigDecimal.ZERO : TaxRates.percent(location.getRatePpm());
    }

    /**
     * Puts a typed percent onto the edited location, before {@link #savePickup}. A rate is stored in parts per
     * million, so a percent may carry up to four decimals (8.375, 6.3125); a finer one, a negative one and one
     * over 25% are refused with a sentence rather than rounded or clipped: the store must never charge a rate
     * nobody entered. Blank is 0.
     */
    public boolean setRatePercent(final PickupLocation location, final BigDecimal percent) {
        final Integer ppm = TaxRates.ppm(percent == null ? BigDecimal.ZERO : percent);
        if (location == null || ppm == null) {
            return PageFeedback.refuse(Text.get("feedback.storeSettings.rateInvalid"));
        }
        location.setRatePpm(ppm);
        return true;
    }

    /** A location's breakdown by level as the text its form edits: one "State 6.25" per line. */
    public String levelsText(final PickupLocation location) {
        if (location == null) {
            return "";
        }
        return String.join("\n", location.getLevels().stream()
                .map(level -> level.getLabel() + " " + TaxRates.percentText(level.getPpm())).toList());
    }

    /**
     * Puts the typed breakdown onto the edited location, before {@link #savePickup}: one level per line, a label
     * and its percent ("State 6.25"). Blank clears it. A line that is not that, or a percent {@code TaxRates}
     * refuses (finer than four decimals, over 25), is refused with a sentence.
     */
    public boolean setLevelsText(final PickupLocation location, final String text) {
        final List<TaxLevel> levels = new ArrayList<>();
        for (final String line : LINES.split(text == null ? "" : text)) {
            final TaxLevel level = line.isBlank() ? null : levelOf(line.trim());
            if (!line.isBlank() && level == null) {
                return PageFeedback.refuse(Text.get("feedback.storeSettings.levelInvalid", MAX_LEVELS));
            }
            if (level != null) {
                levels.add(level);
            }
        }
        if (location != null) {
            location.setLevels(levels);
        }
        return location != null;
    }

    /**
     * One typed tax level: a label, a separator, then its percent ("State 6.25", "City: 2%"); null for a line
     * that is not that. Read by hand from the END of the line, not with a pattern: the label is free text, and
     * a pattern with a lazy label ahead of a repeated separator backtracks badly on a long hostile line.
     */
    private static TaxLevel levelOf(final String line) {
        final String text = withoutPercentSign(line);
        final int numberAt = rateStart(text);
        final String number = text.substring(numberAt);
        final String before = text.substring(0, numberAt);
        if (!isPlainNumber(number) || before.isEmpty()
                || LEVEL_SEPARATORS.indexOf(before.charAt(before.length() - 1)) < 0) {
            return null;
        }
        final String label = withoutTrailingSeparators(before).trim();
        final Integer ppm = TaxRates.ppm(new BigDecimal(number.replace(',', '.')));
        return (ppm == null || label.isEmpty()) ? null : new TaxLevel(label, ppm);
    }

    private static String withoutPercentSign(final String line) {
        final String text = line.stripTrailing();
        return text.endsWith("%") ? text.substring(0, text.length() - 1).stripTrailing() : text;
    }

    /** Where the trailing run of digits and decimal marks begins; the length when the line ends in none. */
    private static int rateStart(final String text) {
        int at = text.length();
        while (at > 0 && (isAsciiDigit(text.charAt(at - 1)) || text.charAt(at - 1) == '.'
                || text.charAt(at - 1) == ',')) {
            at--;
        }
        return at;
    }

    /** Digits with at most one decimal mark (a point or a comma) that has a digit on each side. */
    private static boolean isPlainNumber(final String number) {
        final int mark = Math.max(number.indexOf('.'), number.indexOf(','));
        final String digits = mark < 0 ? number : number.substring(0, mark) + number.substring(mark + 1);
        return !digits.isEmpty() && mark != 0 && mark != number.length() - 1
                && digits.chars().allMatch(StoreSettingsCommands::isAsciiDigit);
    }

    private static boolean isAsciiDigit(final int ch) {
        return ch >= '0' && ch <= '9';
    }

    private static String withoutTrailingSeparators(final String before) {
        int end = before.length();
        while (end > 0 && LEVEL_SEPARATORS.indexOf(before.charAt(end - 1)) >= 0) {
            end--;
        }
        return before.substring(0, end);
    }

    /**
     * How a location treats a tax category: {@value #TAX_DEFAULT} (the category's own rule), {@value #TAX_TAXED}
     * or {@value #TAX_EXEMPT}.
     */
    public String taxableChoice(final PickupLocation location, final String category) {
        final TaxCategory asked = MoneyForms.parse(TaxCategory.class, category);
        final Boolean own = (location == null || asked == null) ? null : location.getTaxableOverrides().get(asked);
        if (own == null) {
            return TAX_DEFAULT;
        }
        return own ? TAX_TAXED : TAX_EXEMPT;
    }

    /**
     * Every tax category's {@link #taxableChoice} at a location, keyed by the category's name: what the pickup
     * dialog's menus bind to. Built from {@link TaxCategory} itself, so a category added there gets its menu AND
     * is saved by {@link #setTaxableAll}, with nothing to list by hand on the page. A plain map of strings, so the
     * dialog may keep it in its view.
     */
    public Map<String, String> taxableChoices(final PickupLocation location) {
        final Map<String, String> choices = new HashMap<>();
        for (final TaxCategory category : TaxCategory.values()) {
            choices.put(category.name(), taxableChoice(location, category.name()));
        }
        return choices;
    }

    /**
     * {@link #setTaxable} for every tax category from a {@link #taxableChoices} map; a category the map does not
     * name goes back to the usual rule. False, changing nothing, without a location or a map.
     */
    public boolean setTaxableAll(final PickupLocation location, final Map<String, String> choices) {
        if (location == null || choices == null) {
            return false;
        }
        for (final TaxCategory category : TaxCategory.values()) {
            setTaxable(location, category.name(), choices.get(category.name()));
        }
        return true;
    }

    /** Whether a category is taxed when a location says nothing about it: the label beside "Default". */
    public boolean taxedByDefault(final String category) {
        final TaxCategory asked = MoneyForms.parse(TaxCategory.class, category);
        return asked != null && asked.taxableByDefault();
    }

    /** Puts one category's treatment onto the edited location, before {@link #savePickup}. */
    public boolean setTaxable(final PickupLocation location, final String category, final String choice) {
        final TaxCategory asked = MoneyForms.parse(TaxCategory.class, category);
        if (location == null || asked == null) {
            return false;
        }
        if (TAX_TAXED.equals(choice) || TAX_EXEMPT.equals(choice)) {
            location.getTaxableOverrides().put(asked, TAX_TAXED.equals(choice));
        } else {
            location.getTaxableOverrides().remove(asked);
        }
        return true;
    }

    private static String pickupProblem(final PickupLocation location) {
        if (location.getName() == null || location.getName().isBlank()) {
            return Text.get("feedback.storeSettings.pickupNameNeeded");
        }
        if (tooLong(location.getName(), MAX_NAME) || tooLong(location.getAddress(), MAX_ADDRESS)
                || tooLong(location.getInstructions(), MAX_INSTRUCTIONS)
                || tooLong(location.getJurisdictionLabel(), MAX_JURISDICTION)) {
            return Text.get("feedback.storeSettings.pickupTextTooLong");
        }
        if (location.getRatePpm() < 0 || location.getRatePpm() > TaxRates.MAX_PPM) {
            return Text.get("feedback.storeSettings.rateInvalid");
        }
        final List<TaxLevel> levels = location.getLevels();
        if (levels.size() > MAX_LEVELS || levels.stream().anyMatch(level -> level.getLabel() == null
                || level.getLabel().length() > MAX_LEVEL_LABEL)) {
            return Text.get("feedback.storeSettings.levelInvalid", MAX_LEVELS);
        }
        final int sum = levels.stream().mapToInt(TaxLevel::getPpm).sum();
        return (!levels.isEmpty() && sum != location.getRatePpm())
                ? Text.get("feedback.storeSettings.levelsSum", TaxRates.percentText(sum),
                        TaxRates.percentText(location.getRatePpm()))
                : null;
    }

    /** The audit line of a saved location: a changed rate always names the old and the new one. */
    private static String pickupLine(final PickupLocation was, final PickupLocation now) {
        if (was == null) {
            return "Pickup location '" + now.getName() + "' added at tax rate " + auditRate(now.getRatePpm());
        }
        final String rate = (was.getRatePpm() == now.getRatePpm()) ? ""
                : ": tax rate " + auditRate(was.getRatePpm()) + " -> " + auditRate(now.getRatePpm());
        return "Pickup location '" + now.getName() + "' saved" + rate;
    }

    /** A rate in the audit trail, which is fixed English: "8.375%". */
    private static String auditRate(final int ratePpm) {
        return TaxRates.percentText(ratePpm) + "%";
    }

    private static String newPickupId(final StoreSettings settings) {
        String id = StoreIds.newId();
        while (settings.pickup(id) != null) {
            id = StoreIds.newId();
        }
        return id;
    }

    // ------------------------------------------------------------------ policies

    /** The two store policies' kind names, in the order the settings page lists them. */
    public List<String> policyKinds() {
        return List.of(AdminDocKind.STORE_TERMS.name(), AdminDocKind.STORE_REFUND.name());
    }

    /** A store policy's fixed title ("Terms of Sale", "Refund Policy"); blank for any other kind. */
    public String policyTitle(final String kind) {
        final AdminDocKind asked = storeKind(kind);
        return asked == null ? "" : waivers.policyTitle(asked);
    }

    /**
     * The organization's live document of a store policy kind, for the settings page's editor, or null when it
     * has none yet (and for a caller who may not manage it). It is edited and published through
     * {@code waiver.saveFromPage(orgId, id, kind, '', bodyHtml, note)}, whose gate admits the store's managers
     * for these two kinds.
     */
    public WaiverDocument policyDocument(final String orgId, final String kind) {
        final AdminDocKind asked = storeKind(kind);
        return asked == null ? null : waivers.policyDocument(orgId, asked);
    }

    /**
     * The platform's starting text for a store policy, in the reader's language, as HTML an admin edits before
     * publishing: short and plain, with bracketed blanks to fill in (the organization's name, its state, the
     * return window). Blank for any other kind. A starting point only; the organization's counsel decides.
     */
    public String defaultPolicyText(final String kind) {
        final AdminDocKind asked = storeKind(kind);
        if (asked == null) {
            return "";
        }
        return Text.get(asked == AdminDocKind.STORE_TERMS ? "feedback.storeSettings.defaultTerms"
                : "feedback.storeSettings.defaultRefund");
    }

    private static AdminDocKind storeKind(final String kind) {
        final AdminDocKind asked = AdminDocKind.named(kind);
        return (asked != null && asked.isStorePolicy()) ? asked : null;
    }

    // ------------------------------------------------------------------ plumbing

    /**
     * THE list of what keeps a store from opening, each with its code and its sentence, in the order both
     * {@link #openProblems} and {@link #openProblemCodes} answer it. Each sentence is read by its whole key.
     */
    private List<OpenProblem> openProblemsOf(final String orgId, final StoreSettings settings) {
        final List<OpenProblem> found = new ArrayList<>();
        if (access.processorConfig(orgId) == null) {
            found.add(new OpenProblem(NO_PROCESSOR, Text.get("feedback.storeSettings.open.noProcessor")));
        }
        if (settings.getOpenPickups().isEmpty()) {
            found.add(new OpenProblem(NO_PICKUP, Text.get("feedback.storeSettings.open.noPickup")));
        }
        if (waivers.publishedPolicy(orgId, AdminDocKind.STORE_TERMS).isEmpty()) {
            found.add(new OpenProblem(NO_TERMS, Text.get("feedback.storeSettings.open.noTerms")));
        }
        if (waivers.publishedPolicy(orgId, AdminDocKind.STORE_REFUND).isEmpty()) {
            found.add(new OpenProblem(NO_REFUND_POLICY, Text.get("feedback.storeSettings.open.noRefundPolicy")));
        }
        // A buyer must be shown who the seller is, with an address, before paying (California and other states).
        if (settings.getSellerAddress() == null) {
            found.add(new OpenProblem(NO_SELLER_ADDRESS,
                    Text.get("feedback.storeSettings.open.noSellerAddress")));
        }
        return found;
    }

    /** The stored settings, read uncached; the blank settings of a store that has saved none. */
    private static StoreSettings read(final String orgId) {
        final String id = orgId.trim();
        return DAO.getInstance().getStoreSettings(id, Cached.NO).orElseGet(() -> StoreSettings.blank(id));
    }

    /** The fresh row a write changes; null after saying why (the caller does not manage this store). */
    private StoreSettings forWrite(final String orgId) {
        if (!access.canManageStore(orgId)) {
            PageFeedback.error(Text.get("feedback.storeSettings.notAllowed"));
            return null;
        }
        return read(orgId);
    }

    /** The one versioned put: stamps who and when, saves, forgets this request's "is it open", audits. */
    private boolean store(final StoreSettings row, final String auditLine) {
        row.setUpdatedBy(callerSource.get().personId());
        row.setUpdated(LocalDateTime.now(ZoneOffset.UTC));
        try {
            if (!Boolean.TRUE.equals(DAO.getInstance().saveStoreSettings(row))) {
                return PageFeedback.refuse(Text.get("feedback.storeSettings.notSaved"));
            }
        } catch (final ConditionalCheckFailedException ex) {
            return PageFeedback.refuse(Text.get("feedback.shared.savedBySomeoneElse"));
        } catch (final IllegalArgumentException ex) {
            log.warn("Store settings of {} not saved: {}", row.getOrgId(), ex.getMessage());
            return PageFeedback.refuse(Text.get("feedback.storeSettings.tooLarge"));
        } catch (final IOException | RuntimeException ex) {
            log.error("Saving the store settings of {} failed", row.getOrgId(), ex);
            return PageFeedback.refuse(Text.get("feedback.storeSettings.notSaved"));
        }
        access.settingsChanged(row.getOrgId());
        // The processor menu lists the config the store names: after a save it may name another.
        RequestMemo.forget(RequestMemo.facesRequestMap(), PROCESSORS_MEMO + row.getOrgId());
        auditSource.get().store(row.getOrgId(), "settings", true, auditLine);
        return true;
    }

    /** A typed list as stored: trimmed, blanks dropped, each once whatever its case; addresses in lowercase. */
    private static List<String> cleanList(final List<String> typed, final boolean lowercase) {
        final Map<String, String> kept = new LinkedHashMap<>();
        for (final String one : typed == null ? List.<String>of() : typed) {
            final String clean = (one == null) ? "" : one.trim();
            if (!clean.isEmpty()) {
                kept.putIfAbsent(clean.toLowerCase(Locale.ROOT), lowercase ? clean.toLowerCase(Locale.ROOT) : clean);
            }
        }
        return new ArrayList<>(kept.values());
    }

    private static List<String> split(final String text) {
        final List<String> pieces = new ArrayList<>();
        for (final String piece : LIST_SEPARATORS.split(text == null ? "" : text)) {
            if (!piece.isBlank()) {
                pieces.add(piece.trim());
            }
        }
        return pieces;
    }

    private static boolean tooLong(final String text, final int max) {
        return text != null && text.trim().length() > max;
    }
}
