package org.paulsens.trip.util;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

/**
 * What one class logged while a test ran, for tests that assert a line was (or was not) written. Open it with
 * try-with-resources around the call under test; the lines stay readable after it closes. The ONE copy: four tests
 * each wired the logging backend's own list appender by hand.
 */
public final class LogCapture implements AutoCloseable {

    /** One captured event: its level, its message with the arguments filled in, and what it threw (or null). */
    public record Line(Level level, String message, Throwable thrown) {
    }

    private final Logger logger;
    private final Collector collector;

    private LogCapture(final Logger logger) {
        this.logger = logger;
        this.collector = new Collector();
        collector.start();
        logger.addAppender(collector);
    }

    /** Starts capturing what {@code type}'s logger writes. */
    public static LogCapture of(final Class<?> type) {
        return new LogCapture(((LoggerContext) LogManager.getContext(false)).getLogger(type.getName()));
    }

    /** Everything captured so far, oldest first. */
    public List<Line> lines() {
        return List.copyOf(collector.lines);
    }

    @Override
    public void close() {
        logger.removeAppender(collector);
        collector.stop();
    }

    /** The appender: keeps a copy of each event, since Log4j reuses the event object it hands out. */
    private static final class Collector extends AbstractAppender {

        private final List<Line> lines = new CopyOnWriteArrayList<>();

        Collector() {
            super("LogCapture", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(final LogEvent event) {
            lines.add(new Line(event.getLevel(), event.getMessage().getFormattedMessage(), event.getThrown()));
        }
    }
}
