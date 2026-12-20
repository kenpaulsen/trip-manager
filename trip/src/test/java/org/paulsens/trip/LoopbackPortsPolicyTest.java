package org.paulsens.trip;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Every port a test harness picks is picked on loopback. A wildcard pick ({@code new ServerSocket(0)}, or jedis-mock's
 * {@code RedisServer.newRedisServer()} with no bind address) can hand back a port another process already holds on
 * 127.0.0.1, because macOS lets a wildcard socket share it (SO_REUSEADDR). The test then dials that other listener:
 * on 2026-12-17 the cache tests read "Invalid first byte: 72 (H)" from a local HTTP server and the push gate's full
 * suite failed for no code reason. The fixtures to use: {@code cache/LoopbackRedis}, and
 * {@code new ServerSocket(0, 1, InetAddress.getLoopbackAddress())}.
 */
public class LoopbackPortsPolicyTest {

    private static final Path TESTS = Path.of("src", "test", "java");

    /** A wildcard port pick: a port-0 server socket with no address, or a mock Valkey with none. */
    private static final Pattern WILDCARD = Pattern.compile(
            "new\\s+ServerSocket\\(\\s*0\\s*\\)|newRedisServer\\(\\s*(0\\s*)?\\)");

    @Test
    public void everyTestPortIsPickedOnLoopback() throws IOException {
        final List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(TESTS)) {
            for (final Path source : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                collect(source, offenders);
            }
        }
        // assertTrue, not assertEquals: TestNG's size-mismatch message never prints the offenders.
        Assert.assertTrue(offenders.isEmpty(), "Pick test ports on loopback (cache/LoopbackRedis, or "
                + "new ServerSocket(0, 1, InetAddress.getLoopbackAddress())): " + offenders);
    }

    @Test
    public void theRuleSeesWhatItBansAndNothingElse() {
        // Built, not written: a literal sample would trip this very scan.
        final String socket = "new ServerSocket(";
        final String redis = "RedisServer.newRedisServer(";
        Assert.assertTrue(wildcard("try (ServerSocket s = " + socket + "0)) {"));
        Assert.assertTrue(wildcard("server = " + redis + ").start();"));
        Assert.assertTrue(wildcard("server = " + redis + "0).start();"));
        Assert.assertFalse(wildcard("try (ServerSocket s = " + socket + "0, 1, InetAddress.getLoopbackAddress())) {"));
        Assert.assertFalse(wildcard("server = " + redis + "0, InetAddress.getLoopbackAddress()).start();"));
        Assert.assertFalse(wildcard("     * <p>{@code " + socket + "0)} is not good enough here"));
        Assert.assertFalse(wildcard("        // a " + socket + "0) picks on every address"));
    }

    private static void collect(final Path source, final List<String> offenders) throws IOException {
        final List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            if (wildcard(lines.get(i))) {
                offenders.add(source + ":" + (i + 1));
            }
        }
    }

    /** A code line holding a wildcard pick; a comment line may name one, as the harnesses' javadoc does. */
    private static boolean wildcard(final String line) {
        final String trimmed = line.trim();
        return !trimmed.startsWith("*") && !trimmed.startsWith("//") && WILDCARD.matcher(line).find();
    }
}
