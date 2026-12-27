package org.paulsens.trip.cache;

import com.github.fppt.jedismock.RedisServer;
import com.github.fppt.jedismock.datastructures.Slice;
import com.github.fppt.jedismock.operations.server.MockExecutor;
import com.github.fppt.jedismock.server.Response;
import com.github.fppt.jedismock.server.ServiceOptions;
import com.github.fppt.jedismock.storage.OperationExecutorState;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * {@link ValkeyCacheClient#getValueAndRenew}: what goes on the wire. jedis-mock has no {@code GETEX}, so the
 * interceptor stands in for it (a get, then an expire, inside the server) and records every command the CLIENT
 * sent, which is the point: one command for a read that renews, where a get and an expire were two awaited round
 * trips. The command itself against a real server is {@code ValkeyCacheClientIntegrationTest}.
 */
public class ValkeyGetAndRenewTest {

    private static final List<String> SENT = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean FAIL_GETEX = new AtomicBoolean();

    private RedisServer server;
    private ValkeyCacheClient client;

    @BeforeClass
    public void start() throws Exception {
        server = LoopbackRedis.start(ServiceOptions.withInterceptor(ValkeyGetAndRenewTest::intercept));
        System.setProperty("trip.valkey.uri", "redis://" + server.getHost() + ":" + server.getBindPort());
        client = new ValkeyCacheClient(CacheConfig.resolve());
    }

    @AfterClass(alwaysRun = true)
    public void stop() throws Exception {
        System.clearProperty("trip.valkey.uri");
        FAIL_GETEX.set(false);
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    @BeforeMethod
    public void reset() {
        FAIL_GETEX.set(false);
        SENT.clear();
    }

    private static Slice intercept(final OperationExecutorState state, final String name, final List<Slice> params) {
        if (!"getex".equalsIgnoreCase(name)) {
            if ("get".equalsIgnoreCase(name) || "expire".equalsIgnoreCase(name)) {
                SENT.add(name.toLowerCase(java.util.Locale.ROOT) + " " + params.get(0));
            }
            return MockExecutor.proceed(state, name, params);
        }
        SENT.add("getex " + String.join(" ", params.stream().map(Slice::toString).toList()));
        if (FAIL_GETEX.get()) {
            return Response.error("ERR getex disabled by test");
        }
        final Slice value = MockExecutor.proceed(state, "get", List.of(params.get(0)));
        MockExecutor.proceed(state, "expire", List.of(params.get(0), params.get(2)));
        return value;
    }

    @Test
    public void aHitAnswersTheValueInOneCommandThatCarriesTheNewTime() {
        Assert.assertTrue(client.putValue("renew:hit", "v", Duration.ofSeconds(30)));
        SENT.clear();

        Assert.assertEquals(client.getValueAndRenew("renew:hit", Duration.ofDays(90)).orElse(null), "v");

        Assert.assertEquals(SENT, List.of("getex renew:hit EX 7776000"), "no get and no expire beside it");
    }

    @Test
    public void aMissIsEmptyAndCreatesNothing() {
        Assert.assertEquals(client.getValueAndRenew("renew:none", Duration.ofDays(90)), Optional.empty());

        Assert.assertEquals(client.getValue("renew:none"), Optional.empty());
    }

    /** As {@code putValue}: no time given means the key's own is left alone, which is a plain read. */
    @Test
    public void noTimeToGiveIsAPlainRead() {
        Assert.assertTrue(client.putValue("renew:plain", "v", null));
        SENT.clear();

        Assert.assertEquals(client.getValueAndRenew("renew:plain", null).orElse(null), "v");
        Assert.assertEquals(client.getValueAndRenew("renew:plain", Duration.ZERO).orElse(null), "v");
        Assert.assertEquals(client.getValueAndRenew("renew:plain", Duration.ofSeconds(-1)).orElse(null), "v");

        Assert.assertEquals(SENT, List.of("get renew:plain", "get renew:plain", "get renew:plain"));
    }

    /** {@code EX 0} is an error to the server, and a time under a second must not become "no time". */
    @Test
    public void aTimeUnderASecondIsOneSecond() {
        Assert.assertTrue(client.putValue("renew:short", "v", null));
        SENT.clear();

        Assert.assertEquals(client.getValueAndRenew("renew:short", Duration.ofMillis(200)).orElse(null), "v");

        Assert.assertEquals(SENT, List.of("getex renew:short EX 1"));
    }

    /** A cache error is a miss, never an exception: the caller falls back to its source of truth. */
    @Test
    public void aServerErrorIsAMiss() {
        Assert.assertTrue(client.putValue("renew:err", "v", null));
        FAIL_GETEX.set(true);

        Assert.assertEquals(client.getValueAndRenew("renew:err", Duration.ofDays(90)), Optional.empty());
    }
}
