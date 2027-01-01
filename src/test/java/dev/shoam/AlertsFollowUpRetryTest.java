package dev.shoam;

import com.google.gson.JsonParser;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.*;

class AlertsFollowUpRetryTest {
    @Test void preservesSupplementaryCharactersAtLimits() {
        String emoji = "\uD83D\uDE00";
        assertEquals(List.of("abc", emoji + "xy"), Alerts.chunkPlainText("abc" + emoji + "xy", 4));
        assertEquals("abc...", Alerts.trimToLength("abc" + emoji + "xyz", 7));
    }

    @Test void onlyConfiguredMentionIdsAreAllowed() {
        assertEquals(Map.of("parse", List.of(), "users", List.of("12"), "roles", List.of("34")),
                Alerts.buildAllowedMentions("<@12> <@!12> <@&34>"));
        assertEquals(List.of("everyone"), Alerts.buildAllowedMentions("@here").get("parse"));
    }

    @Test
    void oversizedAlertsAreTruncatedAndShareAByteBudget() throws Exception {
        var f = new Fixture(204);
        f.alerts.publish(record("x".repeat(600_000), new RuntimeException("y".repeat(600_000))));
        f.advance(2000);
        assertTrue(f.http.body(0).contains("x".repeat(4000)));
        assertFalse(f.http.body(0).contains("y".repeat(16_385)));
        assertEquals(0L, field(f.alerts.sendQueue, "queuedBytes"));
        for (int i = 0; i < 513; i++) f.log("large" + i, Level.WARNING, "x".repeat(20_000));
        assertTrue(f.alerts.sendQueue.drainDropped() > 0);
        assertTrue((long) field(f.alerts.sendQueue, "queuedBytes") <= 16 * 1024 * 1024);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void asyncBridgePairsCopiesInEitherOrderWithoutDroppingRepeatedJulMessages(boolean julFirst) throws Exception {
        var f = new Fixture(204);
        set(f.alerts, "paperJulBridgeInstalled", true);
        set(f.alerts, "asyncLoggers", true);
        LogRecord jul = record("same warning", null);
        LogEvent forwarded = Log4jLogEvent.newBuilder().setLoggerName(jul.getLoggerName())
                .setLevel(org.apache.logging.log4j.Level.WARN).setMessage(new SimpleMessage(jul.getMessage()))
                .setThreadId(Thread.currentThread().threadId()).setTimeMillis(jul.getMillis() + 1).build();
        try (var async = Executors.newSingleThreadExecutor()) {
            if (julFirst) f.alerts.publish(jul);
            async.submit(() -> {
                f.appendLog4j(forwarded);
                return null;
            }).get(5, TimeUnit.SECONDS);
            if (!julFirst) f.alerts.publish(jul);
        }
        f.alerts.publish(jul);
        f.advance(2000);
        assertTrue(f.http.body(0).contains("2 WARN"));
        assertTrue(f.http.body(0).contains("×2"));
    }

    @Test
    void failedFirstFollowUpResumesWithoutResendingPrimary() {
        var f = new Fixture(400, 400, 204, 503, 204);
        f.trace("short trace");
        f.steps(4);
        f.advance(1999);
        assertEquals(4, f.http.requests.size());
        f.advance(1);
        assertSame(f.http.requests.get(3), f.http.requests.get(4));
        f.assertDone();
    }

    @Test
    void laterChunkFailurePreservesEarlierChunksAndOrder() {
        var f = new Fixture(400, 400, 204, 204, 503, 204);
        f.trace("a".repeat(1992) + "tail");
        f.steps(5);
        f.advance(2000);
        assertSame(f.http.requests.get(4), f.http.requests.get(5));
        assertTrue(f.http.body(3).contains("a".repeat(100)));
        assertTrue(f.http.body(5).contains("tail"));
        f.assertDone();
    }

    @ParameterizedTest
    @ValueSource(strings = {"408", "429", "503", "network", "timeout", "connect-timeout", "wrapped-timeout"})
    void transientFollowUpFailureStopsAllRequestsAndUsesBackoff(String failure) {
        Object response = switch (failure) {
            case "network" -> new SocketException("connection reset");
            case "timeout" -> new java.net.http.HttpTimeoutException("request timed out");
            case "connect-timeout" -> new java.net.http.HttpConnectTimeoutException("connect timed out");
            case "wrapped-timeout" -> new IOException(new java.net.http.HttpTimeoutException("request timed out"));
            default -> Integer.valueOf(failure);
        };
        var f = new Fixture(400, 400, 204, response, response, 204, 204);
        f.trace("trace");
        f.log("other", Level.WARNING, "other warning");
        f.steps(4);
        f.advance(failure.equals("429") ? 2249 : 1999);
        assertEquals(4, f.http.requests.size());
        f.advance(1);
        f.advance(failure.equals("429") ? 2249 : 3999);
        assertEquals(5, f.http.requests.size());
        f.advance(1);
        assertSame(f.http.requests.get(3), f.http.requests.get(5));
        f.advance(1000);
        assertTrue(f.http.body(6).contains("other warning"));
        f.assertDone();
    }

    @Test
    void rejectedFollowUpIsDroppedWithoutRenderingFallbackOrReplayingPrimary() {
        var f = new Fixture(400, 400, 204, 400);
        f.trace("trace");
        f.steps(4);
        f.assertDone();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404})
    void unusableWebhookDoesNotRetryTheSameAlert(int status) {
        var f = new Fixture(status);
        f.trace("trace");
        f.advance(2000);
        f.assertDone();
    }

    @Test
    void rejectedPrimaryExhaustsPayloadFallbacksOnce() {
        var f = new Fixture(400, 400, 400);
        f.trace("trace");
        f.steps(3);
        f.assertDone();
    }

    @Test
    void aRateLimitedFollowUpExpiresOneHourAfterPrimaryDelivery() {
        var f = new Fixture(400, 400, 204, 429, 429, 204);
        f.trace("old alert");
        f.steps(4);
        f.advance(Duration.ofMinutes(59).toMillis());
        assertSame(f.http.requests.get(3), f.http.requests.get(4));
        f.log("new plugin", Level.WARNING, "new alert");
        f.advance(60_000);
        assertTrue(f.http.body(5).contains("new alert"));
        f.assertDone();
    }

    @Test
    void fallbackPlanResumesWithoutReturningToEmbedMode() {
        var f = new Fixture(400, 503, 204);
        f.trace("x".repeat(2500));
        f.steps(2);
        assertTrue(f.http.body(0).contains("\"embeds\""));
        assertFalse(f.http.body(1).contains("\"embeds\""));
        f.advance(2000);
        assertSame(f.http.requests.get(1), f.http.requests.get(2));
        f.assertDone();
    }

    @Test
    void primaryRejectionStillFallsBackThroughAttachmentAndPlainChunks() {
        var f = new Fixture(400, 400, 204, 204, 204, 204);
        f.trace("x".repeat(5000));
        f.steps(6);
        assertTrue(f.http.requests.get(0).headers().firstValue("Content-Type").orElseThrow().contains("multipart"));
        assertTrue(f.http.body(0).contains("\"embeds\""));
        assertTrue(f.http.requests.get(1).headers().firstValue("Content-Type").orElseThrow().contains("multipart"));
        assertFalse(f.http.body(1).contains("\"embeds\""));
        assertFalse(JsonParser.parseString(f.http.body(2)).getAsJsonObject().has("embeds"));
        f.assertDone();
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 5000})
    void primaryAttachmentRetriesAsOneRequest(int length) {
        var f = new Fixture(503, 204);
        f.trace("x".repeat(length));
        f.advance(2000);
        f.advance(2000);
        for (int i = 0; i < 2; i++) {
            assertTrue(f.http.requests.get(i).headers().firstValue("Content-Type").orElseThrow().contains("multipart"));
            assertTrue(f.http.body(i).contains("x".repeat(length)));
        }
        f.assertDone();
    }

    @Test
    void closedQueueDoesNotRetry() {
        var f = new Fixture(204, 503);
        f.log("first", Level.WARNING, "one");
        f.advance(2000);
        f.http.onSend = f.alerts::close;
        f.trace("trace");
        f.advance(2000);
        f.assertDone();
    }

    @Test
    void renderingIsSkippedWithoutFiltersAndReusedWhenTraceDeliveryIsEnabled() throws Exception {
        var noTrace = Fixture.configured(List.of(), false, 204);
        var thrown = new CountingException();
        noTrace.alerts.publish(record("message", thrown));
        noTrace.advance(2000);
        assertEquals(0, thrown.renders);
        assertFalse(noTrace.http.body(0).contains("ProbeFrame"));

        var withTrace = Fixture.configured(List.of("irrelevant pattern"), true, 204);
        withTrace.appendLog4j(thrown);
        withTrace.advance(2000);
        assertEquals(1, thrown.renders);
        assertTrue(withTrace.http.body(0).contains("ProbeFrame"));
    }

    @Test
    void stackFramesStillMatchIgnoreRulesWhenTraceDeliveryIsOff() throws Exception {
        var f = Fixture.configured(List.of("probeFrame\tMARKER"), false);
        var thrown = new CountingException();
        f.alerts.publish(record("message", thrown));
        f.appendLog4j(thrown);
        assertEquals(2, thrown.renders);
        f.assertDone();
    }

    @Test
    void concurrentPublishersCountRepeatsWithoutFillingTheQueue() throws Exception {
        var f = new Fixture(204);
        f.alerts.publish(record("oldest", null));
        try (var writers = Executors.newFixedThreadPool(4)) {
            List<CompletableFuture<Void>> tasks = new ArrayList<>();
            for (int worker = 0; worker < 4; worker++) {
                tasks.add(CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < 1375; i++) f.alerts.publish(record("burst", null));
                }, writers));
            }
            CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
        }
        assertEquals(0L, f.alerts.sendQueue.drainDropped());
        f.advance(2000);
        assertTrue(f.http.body(0).contains("5501 WARN"));
        assertTrue(f.http.body(0).contains("×5500"));
        assertTrue(f.http.body(0).contains("oldest"));
        f.assertDone();
    }

    @Test
    void distinctSourceFloodIsBoundedAndEvictsOldest() {
        var f = new Fixture(204);
        for (int i = 0; i <= 5000; i++) f.log("Plugin" + i, Level.WARNING, "burst");
        assertEquals(1, f.alerts.sendQueue.drainDropped());
        f.advance(2000);
        assertTrue(f.http.body(0).contains("[WARN] Plugin1\""));
    }

    @Test
    void perEventKeepsSeparateTracesAndPingsInArrivalOrder() throws Exception {
        var f = new Fixture(List.of(), true, true, new Object[]{204, 204, 204});
        for (String method : List.of("connect", "reconnect")) {
            var failure = new IOException("timeout");
            failure.setStackTrace(new StackTraceElement[]{new StackTraceElement("Client", method, "Client.java", 42)});
            var event = record("connection failed", failure);
            event.setLevel(Level.SEVERE);
            f.alerts.publish(event);
            if (method.equals("connect")) f.log("Other", Level.WARNING, "interleaved");
        }
        f.advance(0);
        f.advance(999);
        assertEquals(1, f.http.requests.size());
        f.advance(1);
        f.advance(1000);
        assertTrue(f.http.body(0).contains("Client.connect("));
        assertFalse(f.http.body(0).contains("Client.reconnect("));
        assertTrue(f.http.body(1).contains("interleaved"));
        assertFalse(JsonParser.parseString(f.http.body(1)).getAsJsonObject().has("content"));
        assertTrue(f.http.body(2).contains("Client.reconnect("));
        assertFalse(f.http.body(2).contains("Client.connect("));
        for (int i : List.of(0, 2)) assertTrue(f.http.body(i).contains("\"roles\":[\"34\"]"));
        assertEquals(0L, field(f.alerts.sendQueue, "queuedBytes"));
        f.assertDone();
    }

    @Test
    void perEventRetriesTheSameRequestBeforeSendingAnIdenticalRepeat() {
        var f = new Fixture(List.of(), false, true, new Object[]{limited(3), 503, 204, 204});
        f.trace("hidden trace");
        f.advance(0);
        f.trace("hidden trace");
        f.advance(3249);
        assertEquals(1, f.http.requests.size());
        f.advance(1);
        f.advance(1999);
        assertEquals(2, f.http.requests.size());
        f.advance(1);
        assertSame(f.http.requests.get(0), f.http.requests.get(1));
        assertSame(f.http.requests.get(0), f.http.requests.get(2));
        f.advance(1000);
        assertFalse(f.http.body(3).contains("hidden trace"));
        assertEquals(f.http.body(0), f.http.body(3));
        f.assertDone();
    }

    @Test
    void outageMergesInFlightAndQueuedPluginErrorsAndRecoversWithoutCatchUp() {
        var f = Fixture.configured(List.of(), false, new SocketException("offline"), 204, 204);
        f.log("DiscordSRV", Level.WARNING, "Reconnect failed");
        f.http.onSend = () -> f.log("DiscordSRV", Level.SEVERE, "DNS lookup failed");
        f.advance(2000);
        f.http.onSend = () -> {};
        for (int i = 0; i < 1800; i++) {
            f.log("DiscordSRV", Level.SEVERE, "DNS lookup failed");
            f.log("DiscordSRV", Level.SEVERE, "at DiscordSRV.jar//demo.Handler.run(Handler.java:" + i + ")");
        }
        f.log("Geyser-Spigot", Level.WARNING, "network down");
        f.advance(600_000);
        for (int i = 0; i < 100; i++) f.advance(0);
        f.advance(999);
        assertEquals(2, f.http.requests.size());
        var report = JsonParser.parseString(f.http.body(1)).getAsJsonObject();
        assertEquals("<@&34>", report.get("content").getAsString());
        assertTrue(f.http.body(1).contains("[ERROR] DiscordSRV"));
        assertTrue(f.http.body(1).contains("1801 ERROR · 1 WARN"));
        assertFalse(f.http.body(1).contains("Handler.java"));
        f.advance(1);
        assertTrue(f.http.body(2).contains("Geyser-Spigot"));
        assertFalse(f.http.body(2).contains("DiscordSRV"));
        f.assertDone();
    }

    @Test
    void rawFramesRespectTraceSettingAndNeverFloodTheDescription() {
        var f = new Fixture(204);
        f.log("Minecraft", Level.SEVERE, "[DiscordSRV] DNS timeout");
        f.log("DiscordSRV", Level.WARNING, "[JDA] Reconnecting");
        for (int i = 0; i < 2000; i++) {
            f.log("DiscordSRV", Level.SEVERE, "\tat java.base/java.util.concurrent.FutureTask.run(FutureTask.java:328)");
        }
        f.advance(2000);
        String payload = f.http.body(0);
        assertTrue(payload.contains("1 ERROR · 1 WARN · 2000 stack frames"));
        assertTrue(payload.contains("FutureTask.java"));
        assertTrue(payload.contains("multipart") || payload.contains("filename="));
        assertTrue(payload.length() < 20_000);
        f.assertDone();

        var off = Fixture.configured(List.of(), false);
        off.log("Minecraft", Level.SEVERE, "[DiscordSRV] at my.Handler.call(Handler.java:1)");
        off.log("DiscordSRV", Level.SEVERE, "... 4 more");
        off.assertDone();
    }

    @Test
    void firstDeadlineIsFixedAndCooldownDoesNotHoldOtherPluginsOrEscalation() {
        var f = new Fixture(204, 204, 204, 204);
        f.log("Alpha", Level.WARNING, "first");
        f.advance(1999);
        assertTrue(f.http.requests.isEmpty());
        f.log("alpha", Level.WARNING, "second");
        f.advance(1);
        assertTrue(f.http.body(0).contains("2 WARN"));
        f.log("Alpha", Level.WARNING, "repeat");
        f.log("Minecraft", Level.WARNING, "[Beta] independent");
        f.advance(2000);
        assertTrue(f.http.body(1).contains("[WARN] Beta"));
        f.log("Alpha", Level.SEVERE, "urgent");
        f.advance(1000);
        assertTrue(f.http.body(2).contains("1 ERROR · 1 WARN"));
        f.log("Alpha", Level.SEVERE, "still failing");
        f.advance(29_999);
        assertEquals(3, f.http.requests.size());
        f.advance(1);
        assertTrue(f.http.body(3).contains("still failing"));
        f.assertDone();
    }

    @Test
    void lateErrorSurvivesTheSampleLimit() {
        var f = new Fixture(204);
        for (int i = 0; i < 200; i++) f.log("Alpha", Level.WARNING, "warning " + i);
        f.log("Alpha", Level.SEVERE, "urgent");
        f.advance(2000);
        assertTrue(f.http.body(0).contains("1 ERROR · 200 WARN"));
        assertTrue(f.http.body(0).contains("urgent"));
        assertTrue(f.http.body(0).contains("195 more records"));
        f.assertDone();
    }

    @Test
    void depletedSuccessfulBucketAndFractionalRetryAfterApplyToEveryRequest() {
        var depleted = new Reply(204, Map.of("X-RateLimit-Remaining", List.of("0"),
                "X-RateLimit-Reset-After", List.of("3.25")), "");
        var limited = new Reply(429, Map.of("Retry-After", List.of("2")), "{\"retry_after\": 4.5}");
        var f = new Fixture(depleted, limited, 204);
        f.log("A", Level.WARNING, "a");
        f.log("B", Level.WARNING, "b");
        f.advance(2000);
        f.advance(3499);
        assertEquals(1, f.http.requests.size());
        f.advance(1);
        f.advance(4749);
        assertEquals(2, f.http.requests.size());
        f.advance(1);
        assertEquals(3, f.http.requests.size());
        f.assertDone();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void discordSrvOutageKeepsBothLevelsAndSpacesReportsAfterLongRateLimit(boolean traces) {
        var limit = new Reply(429, Map.of("Retry-After", List.of("600")), "");
        var f = Fixture.configured(List.of(), traces, limit, 204, 204);
        f.log("DiscordSRV", Level.SEVERE, "DNS failure 0");
        f.advance(2000);
        // Reproduce the incident's volume without copying server data into the test suite.
        for (int i = 1; i < 107; i++) f.log("DiscordSRV", Level.SEVERE, "DNS failure " + i);
        for (int i = 0; i < 1672; i++) {
            f.log("DiscordSRV", Level.SEVERE, "[JDA] at plugin.jar//example.Lookup.query(Lookup.java:42)");
        }
        for (int i = 0; i < 11; i++) f.log("DiscordSRV", Level.WARNING, "Retry scheduled");
        for (int i = 0; i < 77; i++) f.log("Geyser-Spigot", Level.WARNING, "Lookup failed");
        f.advance(600_000);
        assertEquals(1, f.http.requests.size());
        f.advance(250);
        String report = f.http.body(1);
        assertTrue(report.contains("107 ERROR · 11 WARN"));
        assertTrue(report.contains("Retry scheduled"));
        assertEquals(traces, report.contains("1672 stack frames"));
        assertEquals(traces, report.contains("Lookup.java"));
        f.advance(999);
        assertEquals(2, f.http.requests.size());
        f.advance(1);
        assertTrue(f.http.body(2).contains("77 WARN"));
        f.assertDone();
    }

    @Test
    void networkBackoffIsCappedAndResetsAfterRecovery() {
        var f = new Fixture(503, 503, 503, 503, 503, 503, 204, 503, 204);
        f.log("A", Level.WARNING, "first outage");
        f.advance(2000);
        for (int delay : new int[]{2, 4, 8, 16, 30, 30}) {
            int previous = f.http.requests.size();
            f.advance(delay * 1000L - 1);
            assertEquals(previous, f.http.requests.size());
            f.advance(1);
            assertEquals(previous + 1, f.http.requests.size());
        }
        f.log("B", Level.WARNING, "next outage");
        f.advance(2000);
        f.advance(2000);
        assertEquals(9, f.http.requests.size());
        f.assertDone();
    }

    @Test
    void repeatedRateLimitsAcrossTheIncidentTimelineDoNotExpireOrBurstTheBacklog() {
        // Successive gaps from the observed rate-limit log, simulated without network requests.
        int[] seconds = {1369, 925, 682, 1047};
        var f = new Fixture(new SocketException("offline"), limited(seconds[0]), limited(seconds[1]),
                limited(seconds[2]), limited(seconds[3]), 204, 204, 204);
        f.log("A", Level.WARNING, "early");
        f.log("B", Level.WARNING, "other plugin");
        f.log("C", Level.SEVERE, "separate issue");
        f.advance(2000);
        f.advance(747_000);
        f.log("A", Level.SEVERE, "later error");
        for (int delay : seconds) {
            int before = f.http.requests.size();
            f.advance(delay * 1000L + 249);
            assertEquals(before, f.http.requests.size());
            f.advance(1);
            assertEquals(before + 1, f.http.requests.size());
        }
        for (int i = 0; i < 20; i++) f.advance(0);
        assertEquals(6, f.http.requests.size());
        f.advance(1000);
        f.advance(1000);
        var reports = List.of(f.http.body(5), f.http.body(6), f.http.body(7));
        assertEquals(1, reports.stream().filter(r -> r.contains("early") && r.contains("later error")).count());
        assertEquals(1, reports.stream().filter(r -> r.contains("other plugin")).count());
        assertEquals(1, reports.stream().filter(r -> r.contains("separate issue")).count());
        f.assertDone();
    }

    private static Reply limited(int seconds) {
        return new Reply(429, Map.of("Retry-After", List.of(Integer.toString(seconds))), "");
    }

    @Test
    void twoSecondOldErrorSurvivesAnOfflineWarningsExpiry() {
        var f = new Fixture(new SocketException("offline"), 204, 204);
        f.log("DiscordSRV", Level.WARNING, "old warning");
        f.advance(2000);
        f.nanoTime.addAndGet(Duration.ofHours(2).minusSeconds(4).toNanos());
        f.log("DiscordSRV", Level.SEVERE, "fresh error");
        f.log("Control", Level.WARNING, "control");
        f.advance(2000);
        assertTrue(f.http.body(1).contains("[ERROR] DiscordSRV"));
        assertTrue(f.http.body(1).contains("fresh error"));
        assertEquals("<@&34>", JsonParser.parseString(f.http.body(1)).getAsJsonObject().get("content").getAsString());
        assertFalse(f.http.body(1).contains("old warning"));
        f.advance(1000);
        assertTrue(f.http.body(2).contains("control"));
        f.assertDone();
    }

    @Test
    void expiredErrorsAndFramesCannotPromoteOrPingForSurvivingWarnings() throws Exception {
        var f = new Fixture(204);
        f.logAt("2026-12-27T00:00:00Z", Level.SEVERE, "stale error");
        f.logAt("2026-12-27T00:00:00Z", Level.SEVERE, "at old.Handler.run(Handler.java:1)");
        f.logAt("2026-12-27T00:00:00Z", Level.WARNING, "repeated");
        f.nanoTime.addAndGet(Duration.ofHours(2).minusSeconds(2).toNanos());
        f.logAt("2026-12-27T01:59:58Z", Level.WARNING, "repeated");
        f.logAt("2026-12-27T01:59:59Z", Level.WARNING, "repeated");
        f.logAt("2026-12-27T01:59:59Z", Level.SEVERE, "at fresh.Handler.run(Handler.java:2)");
        f.advance(2000);
        assertEquals(1, f.http.requests.size());
        String report = f.http.body(0);
        for (String text : List.of("[WARN] alerts-test", "2 WARN", "1 stack frame", "fresh.Handler",
                "WARN ×2", "01:59:58.000 → 01:59:59.000")) assertTrue(report.contains(text), text);
        for (String text : List.of("stale error", "old.Handler", "ERROR", "\"content\"", "00:00:00.000"))
            assertFalse(report.contains(text), text);
        assertEquals(0L, field(f.alerts.sendQueue, "queuedBytes"));
        f.assertDone();
    }

    @Test
    void consecutiveRateLimitsExpireOnlyTheRecordsThatHaveReachedTwoHours() throws Exception {
        var f = new Fixture(limited(7198), limited(7198), 204);
        f.log("Same", Level.WARNING, "first warning");
        f.advance(2000);
        f.nanoTime.addAndGet(Duration.ofSeconds(7196).toNanos());
        f.log("Same", Level.SEVERE, "second error");
        f.advance(2249);
        assertEquals(1, f.http.requests.size());
        f.advance(1);
        assertTrue(f.http.body(1).contains("second error"));
        assertFalse(f.http.body(1).contains("first warning"));

        f.nanoTime.addAndGet(Duration.ofSeconds(7196).toNanos());
        f.log("Same", Level.WARNING, "third warning");
        f.advance(2249);
        assertEquals(2, f.http.requests.size());
        f.advance(1);
        assertTrue(f.http.body(2).contains("third warning"));
        assertFalse(f.http.body(2).contains("second error"));
        assertFalse(JsonParser.parseString(f.http.body(2)).getAsJsonObject().has("content"));
        assertEquals(0L, field(f.alerts.sendQueue, "queuedBytes"));
        f.assertDone();
    }

    @Test
    void publishingAtExpiryRetainsYoungerRecordsAndTheirGatherDeadline() {
        var f = new Fixture(204);
        f.log("Same", Level.SEVERE, "first");
        f.nanoTime.addAndGet(Duration.ofHours(2).minusSeconds(1).toNanos());
        f.log("Same", Level.WARNING, "second");
        f.nanoTime.addAndGet(Duration.ofSeconds(1).toNanos());
        f.log("Same", Level.WARNING, "third");
        assertEquals(1, f.alerts.sendQueue.drainExpired());
        f.advance(999);
        assertEquals(0, f.http.requests.size());
        f.advance(1);
        assertTrue(f.http.body(0).contains("second"));
        assertTrue(f.http.body(0).contains("third"));
        assertFalse(f.http.body(0).contains("first"));
        f.assertDone();
    }

    @Test
    void retryMergesConcurrentArrivalsWithoutInheritingAnExpiredDeadline() {
        var f = new Fixture(503, 204);
        f.log("Same", Level.WARNING, "stale");
        f.nanoTime.addAndGet(Duration.ofHours(2).minusSeconds(2).toNanos());
        f.http.onSend = () -> f.log("Same", Level.SEVERE, "during request");
        f.advance(0);
        f.http.onSend = () -> {};
        f.advance(2000);
        assertEquals(2, f.http.requests.size());
        assertTrue(f.http.body(1).contains("during request"));
        assertFalse(f.http.body(1).contains("stale"));
        f.assertDone();
    }

    @Test
    void preparedButUnacceptedFallbackIsRebuiltWhenOnlyPartOfItExpires() {
        var f = new Fixture(400, 503, 204);
        f.trace("expired trace");
        f.nanoTime.addAndGet(Duration.ofHours(2).minusSeconds(5).toNanos());
        f.log("alerts-test", Level.SEVERE, "fresh");
        f.advance(2000);
        f.advance(1000);
        assertTrue(f.http.body(1).contains("expired trace"));
        f.advance(2000);
        assertEquals(3, f.http.requests.size());
        assertTrue(f.http.body(2).contains("fresh"));
        assertFalse(f.http.body(2).contains("\"embeds\""));
        assertFalse(f.http.body(2).contains("expired trace"));
        f.assertDone();
    }

    @Test
    void fullyExpiredFallbackDoesNotForceNewEventsIntoPlainText() {
        var f = new Fixture(400, 400, 503, 204);
        f.log("Same", Level.WARNING, "expired warning");
        f.steps(3);
        f.nanoTime.set(Duration.ofHours(2).minusSeconds(2).toNanos());
        f.log("Same", Level.SEVERE, "fresh error");
        f.advance(2000);
        assertTrue(f.http.body(3).contains("\"embeds\""));
        assertTrue(f.http.body(3).contains("fresh error"));
        assertFalse(f.http.body(3).contains("expired warning"));
        f.assertDone();
    }

    @Test
    void identicalLargePayloadsShareStorageButKeepIndependentExpiryTimes() throws Exception {
        var f = new Fixture(204, 204);
        String text = "x".repeat(16_384);
        f.log("Same", Level.WARNING, text);
        f.nanoTime.set(Duration.ofHours(2).minusSeconds(2).toNanos());
        for (int i = 0; i < 1000; i++) f.log("Same", Level.WARNING, text);
        f.log("Control", Level.WARNING, "independent");
        f.log("Same", Level.SEVERE, "fresh error");
        assertEquals(0, f.alerts.sendQueue.drainDropped());
        f.advance(2000);
        assertTrue(f.http.body(0).contains("1 ERROR · 1000 WARN"));
        assertTrue(f.http.body(0).contains("fresh error"));
        f.advance(1000);
        assertTrue(f.http.body(1).contains("independent"));
        assertEquals(0L, field(f.alerts.sendQueue, "queuedBytes"));
        f.assertDone();
    }

    @Test
    void bytePressureEvictsOldestRecordsAcrossSources() throws Exception {
        var f = new Fixture(204, 204);
        String text = "x".repeat(16_384);
        f.log("A", Level.WARNING, "oldest");
        f.nanoTime.incrementAndGet();
        // Fill the budget until the first eviction. A is still the first source, but its
        // second record is newer than hundreds of B records.
        for (int i = 0; i < 500; i++) f.log("B", Level.WARNING, i + text);
        f.nanoTime.incrementAndGet();
        f.log("A", Level.SEVERE, "must survive");
        for (int i = 500; i < 550 && f.alerts.sendQueue.drainDropped() == 0; i++) {
            f.log("B", Level.WARNING, i + text);
        }
        f.advance(2000);
        assertTrue(f.http.body(0).contains("must survive"));
        assertFalse(f.http.body(0).contains("oldest"));
        f.advance(1000);
        assertTrue(f.http.body(1).contains("[WARN] B"));
        assertEquals(0L, field(f.alerts.sendQueue, "queuedBytes"));
        f.assertDone();
    }

    @Test
    void staleUnsentReportsStillExpireAfterTwoHours() {
        var f = new Fixture(204);
        f.log("Old", Level.SEVERE, "expired");
        f.nanoTime.addAndGet(Duration.ofHours(2).minusSeconds(2).toNanos());
        f.log("New", Level.WARNING, "fresh");
        f.advance(2000);
        assertTrue(f.http.body(0).contains("fresh"));
        f.assertDone();
    }

    @Test
    void summaryAndSingleAttachmentPreserveEarlyFrequentAndLateFailuresAcrossMidnight() {
        var f = Fixture.configured(List.of(), false, 204);
        f.logAt("2026-12-27T23:59:00Z", Level.WARNING, "Reconnect in 2s");
        f.logAt("2026-12-27T23:59:01Z", Level.SEVERE, "DNS unavailable");
        for (int i = 0; i < 44; i++) f.logAt("2026-12-27T23:59:03Z", Level.SEVERE, "Lookup timed out");
        for (int i = 0; i < 9; i++) f.logAt("2026-12-27T23:59:04Z", Level.WARNING, "Retry " + i);
        f.logAt("2026-12-27T23:59:09Z", Level.SEVERE, "All resolvers failed");
        f.logAt("2026-12-28T00:01:00Z", Level.WARNING, "Reconnect in 256s");
        f.logAt("2026-12-28T00:02:00Z", Level.SEVERE, "Channel unavailable");
        f.advance(2000);
        String payload = f.http.body(0);
        String preview = payload.substring(0, payload.indexOf("filename="));
        String file = payload.substring(payload.indexOf("Messages by severity"));
        for (String text : List.of("47 ERROR · 11 WARN", "DNS unavailable", "ERROR ×44",
                "Channel unavailable", "Reconnect in 2s", "Reconnect in 256s", "First → last seen (UTC)",
                "2026-12-27 | 23:59:00.000 → 2026-12-28 | 00:02:00.000")) {
            assertTrue(preview.contains(text), text);
        }
        assertTrue(file.contains("All resolvers failed"));
        for (int i = 0; i < 9; i++) assertTrue(file.contains("Retry " + i));
        assertFalse(file.contains("Stack Trace"));
        f.assertDone();
    }

    @Test
    void shortenedLongExamplesAndExceptionSummariesHaveFullDetailInTheSamePost() {
        var f = Fixture.configured(List.of(), false, 204);
        f.alerts.publish(record("x".repeat(500) + " message tail", new IOException("y".repeat(250) + " cause tail")));
        f.alerts.publish(record("other", null));
        f.advance(2000);
        String payload = f.http.body(0);
        String file = payload.substring(payload.indexOf("Messages by severity"));
        assertTrue(file.contains("message tail"));
        assertTrue(file.contains("cause tail"));
        assertFalse(file.contains("Stack Trace"));
        f.assertDone();
    }

    @Test
    void overCapacityDetailReportsWhatWasOmittedAndPreservesNewestAtEachLevel() {
        var f = new Fixture(204);
        for (int i = 0; i < 200; i++) f.log("A", Level.SEVERE, "Failure " + i);
        for (int i = 0; i < 200; i++) f.log("A", Level.WARNING, "Warning " + i);
        f.advance(2000);
        String payload = f.http.body(0);
        String preview = payload.substring(0, payload.indexOf("filename="));
        for (String text : List.of("200 ERROR · 200 WARN", "Failure 0", "Failure 199", "Warning 0", "Warning 199")) {
            assertTrue(preview.contains(text), text);
        }
        assertTrue(payload.contains("336 records beyond the sample limit"));
        f.assertDone();
    }

    @Test
    void rejectedDetailsFileDoesNotTriggerOneFollowUpPerRecord() {
        var f = new Fixture(400, 400, 204);
        for (int i = 0; i < 50; i++) f.log("A", Level.SEVERE, "failure " + i);
        f.steps(3);
        assertTrue(f.http.body(2).contains("See the server log"));
        f.assertDone();
    }

    @Test
    void slowRequestCannotAccumulateSendSlots() {
        var f = new Fixture(204, 204);
        f.http.onSend = () -> f.nanoTime.addAndGet(Duration.ofSeconds(15).toNanos());
        f.log("A", Level.WARNING, "a");
        f.log("B", Level.WARNING, "b");
        f.advance(2000);
        f.advance(999);
        assertEquals(1, f.http.requests.size());
        f.advance(1);
        f.assertDone();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://example.invalid/private-token", "https:/private-token",
            "https://example.invalid/private-token bad", "https://user:private-token@example.invalid",
            "https://example.invalid/#private-token", "https://example.invalid:70000/private-token"})
    void insecureOrInvalidWebhookErrorsOmitTheToken(String url) {
        var error = assertThrows(IllegalArgumentException.class, () -> Alerts.buildWebhookUri(url));
        assertFalse(error.getMessage().contains("private-token"));
        assertNull(error.getCause());
    }

    @Test
    void httpsProxyPreservesExistingQueryAndAddsWaitIfMissing() {
        assertEquals("https://example.invalid/path?foo=1&wait=true",
                Alerts.buildWebhookUri("https://example.invalid/path?foo=1").toString());
        assertEquals("https://example.invalid/path?wait=false",
                Alerts.buildWebhookUri("https://example.invalid/path?wait=false").toString());
    }

    private static LogRecord record(String message, Throwable thrown) {
        var record = new LogRecord(Level.WARNING, message);
        record.setLoggerName("alerts-test");
        record.setInstant(Instant.ofEpochMilli(1_700_000_000_000L));
        record.setThrown(thrown);
        return record;
    }

    private static final class CountingException extends RuntimeException {
        int renders;
        @Override public void printStackTrace(PrintWriter writer) {
            renders++;
            writer.println("  ProbeFrame    marker");
        }
    }

    private static final class Fixture {
        final Alerts alerts;
        final ScriptedClient http;
        final AtomicLong nanoTime = new AtomicLong();

        Fixture(Object... outcomes) {
            this(List.of(), true, false, outcomes);
        }

        static Fixture configured(List<String> ignore, boolean includeTrace, Object... outcomes) {
            return new Fixture(ignore, includeTrace, false, outcomes);
        }

        private Fixture(List<String> ignore, boolean includeTrace, boolean perEvent, Object[] outcomes) {
            http = new ScriptedClient(outcomes);
            alerts = new Alerts(URI.create("https://example.invalid/api/webhooks/test/token?wait=true"),
                    "<@&34>", ignore, Alerts.Severity.WARN, Alerts.Severity.ERROR, includeTrace, perEvent, http, nanoTime::get);
        }

        void log(String logger, Level level, String body) {
            LogRecord event = record(body, null);
            event.setLoggerName(logger);
            event.setLevel(level);
            alerts.publish(event);
        }

        void logAt(String time, Level level, String body) {
            LogRecord event = record(body, null);
            event.setInstant(Instant.parse(time));
            event.setLevel(level);
            alerts.publish(event);
        }

        void trace(String trace) {
            alerts.publish(record("test message", new RuntimeException("test exception") {
                @Override public void printStackTrace(PrintWriter writer) { writer.print(trace); }
            }));
        }

        void appendLog4j(Throwable thrown) throws Exception {
            appendLog4j(Log4jLogEvent.newBuilder().setLoggerName("alerts-test")
                    .setLevel(org.apache.logging.log4j.Level.WARN).setMessage(new SimpleMessage("message"))
                    .setThrown(thrown).build());
        }

        void appendLog4j(LogEvent event) throws Exception {
            Method method = Alerts.class.getDeclaredMethod("onLog4jEvent", LogEvent.class);
            method.setAccessible(true);
            method.invoke(alerts, event);
        }

        void advance(long millis) {
            nanoTime.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            alerts.processQueue();
        }

        void steps(int requests) {
            for (int i = 0; i < requests; i++) {
                advance(i == 0 ? 2000 : 1000);
                advance(0);
                assertEquals(i + 1, http.requests.size(), "Exactly one request per slot");
            }
        }

        void assertDone() {
            int sent = http.requests.size();
            advance(60_000);
            assertEquals(sent, http.requests.size());
            assertNull(alerts.sendQueue.pollReady(nanoTime.get()));
            http.assertFinished();
        }
    }

    private record Reply(int status, Map<String, List<String>> headers, String body) {}

    private static final class ScriptedClient extends HttpClient {
        final Queue<Object> outcomes;
        final List<HttpRequest> requests = new ArrayList<>();
        Runnable onSend = () -> { };

        ScriptedClient(Object... outcomes) { this.outcomes = new ArrayDeque<>(List.of(outcomes)); }

        @Override @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
            requests.add(request);
            onSend.run();
            Object outcome = outcomes.poll();
            if (outcome instanceof IOException error) throw error;
            if (outcome instanceof Reply reply) {
                return (HttpResponse<T>) new Response(reply.status, request, HttpHeaders.of(reply.headers, (k,v) -> true), reply.body);
            }
            if (!(outcome instanceof Integer status)) throw new AssertionError("Unexpected HTTP request");
            HttpHeaders headers = HttpHeaders.of(status == 429
                    ? Map.of("Retry-After", List.of("2"), "X-RateLimit-Reset-After", List.of("0.1"))
                    : Map.of(), (k, v) -> true);
            return (HttpResponse<T>) new Response(status, request, headers, "");
        }

        String body(int index) {
            var subscriber = HttpResponse.BodySubscribers.ofByteArray();
            requests.get(index).bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
                @Override public void onNext(ByteBuffer bytes) { subscriber.onNext(List.of(bytes)); }
                @Override public void onError(Throwable error) { subscriber.onError(error); }
                @Override public void onComplete() { subscriber.onComplete(); }
            });
            return new String(subscriber.getBody().toCompletableFuture().join(), StandardCharsets.UTF_8);
        }

        void assertFinished() { assertTrue(outcomes.isEmpty(), "Scripted responses left unused"); }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { throw new UnsupportedOperationException(); }
        @Override public SSLParameters sslParameters() { return new SSLParameters(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h,
                HttpResponse.PushPromiseHandler<T> p) { throw new UnsupportedOperationException(); }
    }

    private record Response(int statusCode, HttpRequest request, HttpHeaders headers, String body) implements HttpResponse<String> {
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
