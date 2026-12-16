package org.paulsens.trip.action;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.config.KnownSettings;
import org.paulsens.trip.model.Trip;
import org.paulsens.trip.model.TripReminder;

/**
 * What day it is for trip reminders ({@code docs/reminders.md}). ONE answer, asked by the Communications page
 * (is a message due, is it missed, may it be sent now) and by the sweep (what is due now), so the two
 * can never disagree for part of a day.
 *
 * <p>The zone is the {@code reminders.zone} setting. A value that is not a zone id falls back to the setting's
 * own default, which is what the Settings page promises; it used to fall back to UTC, which moved the send hour
 * and the day boundary by eight hours without telling anyone.
 */
@Slf4j
public final class ReminderClock {

    private ReminderClock() {
    }

    public static ZoneId zone(final ConfigCommands config) {
        try {
            return ZoneId.of(config.getString(KnownSettings.REMINDERS_ZONE));
        } catch (final RuntimeException ex) {
            log.warn("Bad reminders.zone; using the default {}", KnownSettings.REMINDERS_ZONE.getDefaultValue());
            return ZoneId.of(KnownSettings.REMINDERS_ZONE.getDefaultValue());
        }
    }

    public static LocalDate today(final ConfigCommands config, final Instant now) {
        return LocalDate.ofInstant(now, zone(config));
    }

    /** The hour of the day (in {@link #zone}) the daily run sends: the {@code reminders.hour} setting. */
    public static int runHour(final ConfigCommands config) {
        return config.getInt(KnownSettings.REMINDERS_HOUR, 0, 23);
    }

    /**
     * How many days after its send date a dated message may still go out by itself, when that date never ran (the
     * server was down, the switch was off, it was approved late). Older than this it is "Missed" and waits for the
     * facilitator's Send now: a balance reminder that arrives a week late, unannounced, is the confusion this
     * feature exists to prevent.
     */
    public static final int CATCH_UP_DAYS = 1;

    /** The time of day a message with none of its own goes out: {@link #runHour} o'clock. */
    public static LocalTime runTime(final ConfigCommands config) {
        return LocalTime.of(runHour(config), 0);
    }

    /**
     * The moment a DATED message goes out on this trip: its own time and zone, or the site's for a row stored
     * before a message had them. Null when the trip lacks the date it counts from.
     */
    public static Instant momentOf(final ConfigCommands config, final Trip trip, final TripReminder reminder) {
        return reminder.sendAt(trip, runTime(config), zone(config));
    }

    /** What day it is at {@code now} where this message's day is counted: its own zone, else the site's. */
    public static LocalDate dayFor(final ConfigCommands config, final TripReminder reminder, final Instant now) {
        return LocalDate.ofInstant(now, reminder.zoneOr(zone(config)));
    }

    /**
     * Whether a dated message whose date never ran is past sending by itself at {@code now}: its send date is
     * more than {@link #CATCH_UP_DAYS} behind.
     */
    public static boolean isPastCatchUp(final ConfigCommands config, final TripReminder reminder,
            final LocalDate sendDate, final Instant now) {
        return sendDate.isBefore(dayFor(config, reminder, now).minusDays(CATCH_UP_DAYS));
    }

    /** Whether today's run is still to come at {@code now}; at the run hour itself it has started. */
    public static boolean isBeforeTodaysRun(final ConfigCommands config, final Instant now) {
        return now.atZone(zone(config)).getHour() < runHour(config);
    }
}
