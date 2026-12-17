package org.paulsens.trip.cache;

import com.github.fppt.jedismock.RedisServer;
import com.github.fppt.jedismock.server.ServiceOptions;
import java.io.IOException;
import java.net.InetAddress;

/**
 * Starts a jedis-mock server bound to the loopback address itself, never the wildcard.
 *
 * <p>jedis-mock's default binds every address on a random port, and Java sets SO_REUSEADDR on a server socket, so
 * on macOS another listener can already hold 127.0.0.1 on that same port. The client connects to 127.0.0.1 and
 * reaches the more specific listener instead: the full suite of 2026-12-17 failed with Lettuce reading an HTTP
 * reply ("Invalid first byte: 72 (H)"). A loopback bind makes the kernel pick a port no 127.0.0.1 listener holds.
 */
public final class LoopbackRedis {

    private LoopbackRedis() {
    }

    /** A plain mock server on a free loopback port. */
    public static RedisServer start() throws IOException {
        return RedisServer.newRedisServer(0, InetAddress.getLoopbackAddress()).start();
    }

    /** A mock server with {@code options} (a command interceptor) on a free loopback port. */
    public static RedisServer start(final ServiceOptions options) throws IOException {
        return RedisServer.newRedisServer(0, InetAddress.getLoopbackAddress()).setOptions(options).start();
    }
}
