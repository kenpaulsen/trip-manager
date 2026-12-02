package org.paulsens.trip.util;

import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.testng.Assert;
import org.testng.annotations.Test;

/** Two captures on one logger, one inside the other: each sees the lines, and closing the inner keeps the outer. */
public class LogCaptureTest {

    private static final Logger LOG = LogManager.getLogger(LogCaptureTest.class);

    @Test
    public void aNestedCaptureOnTheSameLoggerLeavesTheOuterOneWorking() {
        try (LogCapture outer = LogCapture.of(LogCaptureTest.class)) {
            try (LogCapture inner = LogCapture.of(LogCaptureTest.class)) {
                LOG.warn("inside");
                Assert.assertEquals(inner.lines().size(), 1, "the inner capture was added, not refused by name");
            }
            LOG.warn("after");
            Assert.assertEquals(outer.lines().stream().map(LogCapture.Line::message).toList(),
                    List.of("inside", "after"), "closing the inner did not remove the outer");
        }
    }
}
