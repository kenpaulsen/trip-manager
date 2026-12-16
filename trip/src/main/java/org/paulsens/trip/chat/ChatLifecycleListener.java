package org.paulsens.trip.chat;

import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import lombok.extern.slf4j.Slf4j;
import org.paulsens.trip.action.BankVerifyMail;
import org.paulsens.trip.action.ChatPhotos;
import org.paulsens.trip.action.MediaEvents;
import org.paulsens.trip.action.PhotoChatCommands;
import org.paulsens.trip.mail.MailRoutes;
import org.paulsens.trip.reminder.ReminderSweep;
import org.paulsens.trip.reminder.TriggeredSend;
import org.paulsens.trip.schedule.JobHandlers;
import org.paulsens.trip.schedule.JobTicker;

/**
 * Starts and stops the job ticker with the webapp ({@code schedule/JobTicker}, {@code docs/scheduler.md}), and
 * names the handlers it may run: the chat digest's daily run, and the trip messages' quarter-hour sweep and
 * waiting sends ({@code reminder/ReminderSweep}, {@code reminder/TriggeredSend}, {@code docs/reminders.md}).
 * They are registered here, and not from a listener of their own, because the listener order lives in the
 * deployed {@code web.xml} and this listener is already placed after the bootstrap. It also hosts the startup
 * reconcile of the inbound mail forwarding routes ({@code mail/MailRoutes}), for the same reason: a route
 * change made while no server was running (a deploy, a row written by hand) is put right without waiting
 * for the next organization save.
 *
 * <p>Declared by hand in {@code web.xml}, not annotated: {@code metadata-complete="true"} means
 * {@code @WebListener} is ignored outright, which fails silently — the listener simply never runs and nobody ever
 * receives a digest.
 *
 * <p>Startup must not be able to break the app. The ticker is a background convenience; if it cannot start, the
 * site still serves chat, so the failure is logged and swallowed rather than allowed to abort context
 * initialisation. Starting it reads no table: the ticker makes sure of its recurring jobs on its own ticks, so
 * a store that is slow or missing at startup costs a minute, not every digest until the next restart.
 */
@Slf4j
public class ChatLifecycleListener implements ServletContextListener {

    @Override
    public void contextInitialized(final ServletContextEvent event) {
        try {
            // The handlers need the DAO, which is why this listener sits after the bootstrap in web.xml.
            JobTicker.start(new JobHandlers().register(ChatDigestRun.create()).register(ReminderSweep.create())
                    .register(TriggeredSend.create()).register(BankVerifyMail.create()));
        } catch (final RuntimeException ex) {
            log.error("Unable to start the job ticker; chat digests, scheduled trip messages and bank verification "
                    + "mail will not be sent", ex);
        }
        // In the background and single-flight like every other reconcile (inline only in local mode). Never throws:
        // a reconcile logs and remembers its own failure, and a spawn that cannot start is logged where it fails.
        MailRoutes.getInstance().requestReconcile();
        // A removed chat photo takes its comment thread with it, whichever path removed it (message
        // moderation or the admin media page) — both fire the REMOVED media event.
        MediaEvents.onPrefix(ChatPhotos.KEY_PREFIX, PhotoChatCommands::onMediaChange);
    }

    @Override
    public void contextDestroyed(final ServletContextEvent event) {
        try {
            JobTicker.stop();
        } catch (final RuntimeException ex) {
            log.warn("Unable to stop the job ticker cleanly", ex);
        }
    }
}
