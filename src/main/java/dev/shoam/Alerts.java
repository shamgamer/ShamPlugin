package dev.shoam;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.async.AsyncLoggerConfig;
import org.apache.logging.log4j.core.async.AsyncLoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public class Alerts extends Handler {
    private static final Logger LOGGER = Logger.getLogger(Alerts.class.getName());
    private static final Gson JSON = new Gson();

    private static final String SELF_LOGGER_NAME = Alerts.class.getName();
    private static final ThreadLocal<Boolean> IN_PUBLISH = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static final Pattern ANSI_ESCAPE = Pattern.compile("\u001B\\[[0-?]*[ -/]*[@-~]");
    private static final Pattern USER_MENTION = Pattern.compile("<@!?(\\d+)>");
    private static final Pattern ROLE_MENTION = Pattern.compile("<@&(\\d+)>");
    private static final Pattern WAIT_QUERY = Pattern.compile("(^|&)wait=");
    private static final String PAPER_JUL_BRIDGE = "org.bukkit.craftbukkit.util.ForwardLogHandler";
    private static final StackWalker LOG_CALL_STACK = StackWalker.getInstance();
    private static final long BRIDGE_MATCH_MILLIS = 25L;
    private static final int BRIDGE_MATCH_KEYS = 512;
    private static final int BRIDGE_MATCHES_PER_KEY = 16;

    private static final DateTimeFormatter HUMAN_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd | HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private static final int MESSAGE_CONTENT_MAX = 2000;
    private static final int MESSAGE_TEXT_CHUNK_MAX = 1900;
    private static final int EMBED_TITLE_MAX = 256;
    private static final int EMBED_DESCRIPTION_MAX = 4096;
    private static final int EMBED_FIELD_NAME_MAX = 256;
    private static final int EMBED_FIELD_VALUE_MAX = 1024;
    private static final int EMBED_FOOTER_MAX = 2048;
    private static final int EMBED_TOTAL_TEXT_MAX = 6000;
    private static final int MAX_SECTION_CHARS = 16 * 1024;

    private static final long POLL_INTERVAL_MS = 250L;
    private static final long MIN_REQUEST_INTERVAL_MS = 1_000L;
    private static final long RATE_LIMIT_MARGIN_MS = 250L;
    private static final long SEND_FAIL_WARN_COOLDOWN_MS = 15_000L;
    private static final long NETWORK_BACKOFF_BASE_MS = 2_000L;
    private static final long NETWORK_BACKOFF_MAX_MS = 30_000L;

    final AlertQueue sendQueue;
    private final URI webhookUri;
    private final String pingText;
    private final List<String> ignoreList;
    private final Severity alertLevel;
    private final Severity pingLevel;
    private final boolean includeStackTrace;
    private final ScheduledExecutorService senderExecutor;
    private final HttpClient http;
    private final LongSupplier nanoTime;

    // Only the sender touches the delivery cursor and monotonic request deadline.
    private Delivery delivery;
    private long nextRequestNanos;
    private long networkBackoffMs = NETWORK_BACKOFF_BASE_MS;
    private volatile long lastSendFailWarnMs = 0L;
    private volatile boolean closed = false;

    private volatile boolean paperJulBridgeInstalled;
    private volatile boolean asyncLoggers;
    private final Map<BridgeKey, ArrayDeque<BridgeCapture>> bridgeCaptures = new LinkedHashMap<>();
    private volatile LoggerContext log4jCtx = null;
    private volatile String log4jAppenderName = null;

    public enum Severity {
        INFO("info", "INFO", 0x3498DB),
        WARN("warn", "WARN", 0xF1C40F),
        ERROR("error", "ERROR", 0xE74C3C);

        private final String configValue;
        private final String label;
        private final int embedColor;

        Severity(String configValue, String label, int embedColor) {
            this.configValue = configValue;
            this.label = label;
            this.embedColor = embedColor;
        }

        public String getConfigValue() {
            return configValue;
        }

        public String getLabel() {
            return label;
        }

        public int getEmbedColor() {
            return embedColor;
        }

        public boolean includes(Severity other) {
            return other != null && other.ordinal() >= ordinal();
        }

        public static Severity fromConfig(String value) {
            if (value == null) return null;
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (Severity severity : values()) {
                if (severity.configValue.equals(normalized)) {
                    return severity;
                }
            }
            return null;
        }

        public static Severity fromJul(Level level) {
            if (level == null) return WARN;
            if (level.intValue() >= Level.SEVERE.intValue()) return ERROR;
            if (level.intValue() >= Level.WARNING.intValue()) return WARN;
            if (level.intValue() >= Level.INFO.intValue()) return INFO;
            return null;
        }

        public static Severity fromLog4j(org.apache.logging.log4j.Level level) {
            if (level == null) return WARN;
            if (level.isMoreSpecificThan(org.apache.logging.log4j.Level.ERROR)) return ERROR;
            if (level.isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)) return WARN;
            if (level.isMoreSpecificThan(org.apache.logging.log4j.Level.INFO)) return INFO;
            return null;
        }
    }

    public record WebhookInfo(String channelId, String guildId, String name) {
    }

    private enum RenderMode {
        EMBED,
        PLAIN_WITH_FILE,
        PLAIN_CHUNKS
    }

    static final class AlertMessage {
        final Severity severity;
        final String loggerName;
        final String body;
        final String exceptionSummary;
        final String stackTrace;
        final long timeMs;
        final long lastTimeMs;
        final String details;

        AlertMessage(Severity severity, String loggerName, String body, String exceptionSummary, String stackTrace,
                     long timeMs) {
            this(severity, loggerName, body, exceptionSummary, stackTrace, timeMs, timeMs, "");
        }

        AlertMessage(Severity severity, String loggerName, String body, String exceptionSummary, String stackTrace,
                     long timeMs, long lastTimeMs, String details) {
            this.severity = severity;
            this.loggerName = (loggerName == null || loggerName.isBlank()) ? "root" : loggerName;
            this.body = body == null ? "" : body;
            this.exceptionSummary = exceptionSummary == null ? "" : exceptionSummary;
            this.stackTrace = stackTrace == null ? "" : stackTrace;
            this.timeMs = timeMs > 0L ? timeMs : System.currentTimeMillis();
            this.lastTimeMs = Math.max(this.timeMs, lastTimeMs);
            this.details = details;
        }

        String timeRange() {
            String first = formatTime(timeMs);
            if (timeMs == lastTimeMs) return first;
            String last = formatTime(lastTimeMs);
            int timeStart = first.indexOf(" | ") + 3;
            return first + " → " + (first.regionMatches(0, last, 0, timeStart) ? last.substring(timeStart) : last);
        }
    }

    private static final class Delivery {
        final AlertQueue.Batch batch;
        final AlertMessage entry;
        WebhookRequestPlan plan;
        int nextRequest;
        long acceptedAt;

        Delivery(AlertQueue.Batch batch) {
            this.batch = batch;
            this.entry = batch.render();
        }
    }

    private record WebhookRequestPlan(PreparedWebhookRequest primaryRequest, List<PreparedWebhookRequest> followUpRequests) {
    }

    private record PreparedWebhookRequest(HttpRequest request, String logSummary) {
    }

    private static final class SendResult {
        final boolean success;
        final boolean retryable;
        final boolean payloadRejected;
        final long retryAfterMs;
        final String message;

        private SendResult(boolean success, boolean retryable, boolean payloadRejected, long retryAfterMs, String message) {
            this.success = success;
            this.retryable = retryable;
            this.payloadRejected = payloadRejected;
            this.retryAfterMs = retryAfterMs;
            this.message = message == null ? "" : message;
        }

        static SendResult success(long delayMs) {
            return new SendResult(true, false, false, delayMs, "");
        }

        static SendResult failure(boolean retryable, boolean payloadRejected, long retryAfterMs, String message) {
            return new SendResult(false, retryable, payloadRejected, retryAfterMs, message);
        }
    }

    private record OverflowSections(String messageOverflow, String stackTrace) {
        OverflowSections {
            messageOverflow = messageOverflow == null ? "" : messageOverflow;
            stackTrace = stackTrace == null ? "" : stackTrace;
        }

        boolean isEmpty() {
            return messageOverflow.isBlank() && stackTrace.isBlank();
        }

        String asAttachmentText(AlertMessage entry) {
            StringBuilder out = new StringBuilder();
            out.append("Severity: ").append(entry.severity.getLabel()).append('\n');
            out.append("Logger: ").append(entry.loggerName).append('\n');
            out.append("Time: ").append(entry.timeRange()).append(" UTC").append('\n');
            if (!entry.details.isEmpty()) out.append('\n').append(entry.details);
            if (!messageOverflow.isBlank()) {
                out.append('\n').append("Message Overflow").append('\n');
                out.append(messageOverflow.trim()).append('\n');
            }
            if (!stackTrace.isBlank()) {
                out.append('\n').append("Stack Trace").append('\n');
                out.append(stackTrace.trim()).append('\n');
            }
            return out.toString().trim();
        }
    }

    private record LimitedText(String shown, String remainder) {
    }

    private record EmbedBuildResult(Map<String, Object> embed, OverflowSections overflow) {
    }

    private record MultipartAttachment(String filename, byte[] bytes) {
    }

    private static final class Log4jForwardingAppender extends AbstractAppender {
        private final Alerts alerts;

        private Log4jForwardingAppender(String name, Alerts alerts) {
            super(name, null, null, true, Property.EMPTY_ARRAY);
            this.alerts = alerts;
        }

        @Override
        public void append(LogEvent event) {
            if (alerts != null) {
                alerts.onLog4jEvent(event);
            }
        }
    }

    public Alerts(String webhookUrl, String pingText, List<String> ignoreList, Severity alertLevel, Severity pingLevel, boolean includeStackTrace) {
        this(webhookUrl, pingText, ignoreList, alertLevel, pingLevel, includeStackTrace, false);
    }

    public Alerts(String webhookUrl, String pingText, List<String> ignoreList, Severity alertLevel, Severity pingLevel,
                  boolean includeStackTrace, boolean perEvent) {
        this(buildWebhookUri(webhookUrl), pingText, ignoreList, alertLevel, pingLevel, includeStackTrace, perEvent,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), System::nanoTime);
        senderExecutor.scheduleWithFixedDelay(this::processQueueSafely, 0L, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        installLog4jAppender();
    }

    Alerts(URI webhookUri, String pingText, List<String> ignoreList, Severity alertLevel, Severity pingLevel,
           boolean includeStackTrace, HttpClient http, LongSupplier nanoTime) {
        this(webhookUri, pingText, ignoreList, alertLevel, pingLevel, includeStackTrace, false, http, nanoTime);
    }

    Alerts(URI webhookUri, String pingText, List<String> ignoreList, Severity alertLevel, Severity pingLevel,
           boolean includeStackTrace, boolean perEvent, HttpClient http, LongSupplier nanoTime) {
        this.webhookUri = webhookUri;
        this.pingText = (pingText == null || pingText.trim().isEmpty()) ? "@everyone" : pingText.trim();
        this.alertLevel = Objects.requireNonNull(alertLevel, "alertLevel");
        this.pingLevel = pingLevel;
        this.includeStackTrace = includeStackTrace;

        setLevel(Level.ALL);

        List<String> effectiveIgnore = (ignoreList == null) ? Collections.emptyList() : new ArrayList<>(ignoreList);
        if (effectiveIgnore.isEmpty()) {
            this.ignoreList = Collections.emptyList();
        } else {
            List<String> cleaned = new ArrayList<>(effectiveIgnore.size());
            for (String pattern : effectiveIgnore) {
                if (pattern == null) continue;
                String trimmed = pattern.trim();
                if (!trimmed.isEmpty()) cleaned.add(trimmed);
            }
            this.ignoreList = cleaned.isEmpty() ? Collections.emptyList() : cleaned;
        }

        this.http = http;
        this.nanoTime = nanoTime;
        this.sendQueue = new AlertQueue(nanoTime, perEvent);
        this.nextRequestNanos = nanoTime.getAsLong();

        this.senderExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "Alerts-Sender-Thread");
            thread.setDaemon(true);
            return thread;
        });
    }

    void registerJulHandler(Logger root) {
        paperJulBridgeInstalled = Arrays.stream(root.getHandlers())
                .anyMatch(handler -> PAPER_JUL_BRIDGE.equals(handler.getClass().getName()));
        root.addHandler(this);
    }

    private boolean forwardedFromPaperJul(LogEvent event) {
        return paperJulBridgeInstalled && event.getThreadId() == Thread.currentThread().threadId()
                && LOG_CALL_STACK.walk(frames -> frames.anyMatch(frame ->
                PAPER_JUL_BRIDGE.equals(frame.getClassName()) && "publish".equals(frame.getMethodName())));
    }

    private record BridgeKey(long threadId, Severity severity, String logger, String body, String exception) {}
    private record BridgeCapture(boolean jul, long timeMs) {}

    private boolean duplicateBridgeCapture(BridgeKey key, boolean jul, long timeMs) {
        synchronized (bridgeCaptures) {
            var captures = bridgeCaptures.computeIfAbsent(key, ignored -> new ArrayDeque<>());
            for (var iterator = captures.iterator(); iterator.hasNext();) {
                BridgeCapture capture = iterator.next();
                if (capture.jul() != jul && Math.abs(capture.timeMs() - timeMs) <= BRIDGE_MATCH_MILLIS) {
                    iterator.remove();
                    if (captures.isEmpty()) bridgeCaptures.remove(key);
                    return true;
                }
            }
            if (captures.size() == BRIDGE_MATCHES_PER_KEY) captures.removeFirst();
            captures.addLast(new BridgeCapture(jul, timeMs));
            if (bridgeCaptures.size() > BRIDGE_MATCH_KEYS) bridgeCaptures.remove(bridgeCaptures.keySet().iterator().next());
            return false;
        }
    }

    public CompletableFuture<WebhookInfo> fetchWebhookInfo() {
        URI metadataUri = URI.create(webhookUri.getScheme() + "://" + webhookUri.getAuthority() + webhookUri.getRawPath());
        HttpRequest request = HttpRequest.newBuilder(metadataUri)
                .GET()
                .timeout(Duration.ofSeconds(10))
                .build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new IllegalStateException("Discord webhook HTTP " + response.statusCode());
                    }
                    try {
                        JsonElement parsed = JSON.fromJson(response.body(), JsonElement.class);
                        if (!(parsed instanceof JsonObject webhook)) {
                            throw new IllegalStateException("Invalid Discord webhook response: expected a JSON object");
                        }
                        return new WebhookInfo(text(webhook, "channel_id"), text(webhook, "guild_id"), text(webhook, "name"));
                    } catch (JsonSyntaxException e) {
                        throw new IllegalStateException("Invalid Discord webhook response", e);
                    }
                });
    }

    private static String text(JsonObject obj, String key) {
        JsonElement element = obj.get(key);
        return element != null && !element.isJsonNull() ? element.getAsString() : "";
    }

    @Override
    public void publish(LogRecord record) {
        if (closed || record == null) return;
        if (!isLoggable(record)) return;
        if (isSelfRecord(record)) return;
        if (Boolean.TRUE.equals(IN_PUBLISH.get())) return;

        IN_PUBLISH.set(Boolean.TRUE);
        try {
            Severity severity = Severity.fromJul(record.getLevel());
            if (!alertLevel.includes(severity)) return;
            capture(severity, record.getLoggerName(), safeFormatBodyRaw(record), record.getThrown(), record.getMillis(),
                    Thread.currentThread().threadId(), true);
        } catch (Throwable t) {
            try {
                LOGGER.log(Level.SEVERE, "[Alerts] publish() failed: " + t.getMessage(), t);
            } catch (Throwable ignored) {
            }
        } finally {
            IN_PUBLISH.set(Boolean.FALSE);
        }
    }

    @Override
    public void flush() {
        // nothing buffered
    }

    @Override
    public void close() throws SecurityException {
        synchronized (sendQueue) {
            if (closed) return;
            closed = true;
            sendQueue.close();
        }

        LOGGER.info("[Alerts] Closing Alerts handler...");

        try {
            senderExecutor.shutdown();
            if (!senderExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                senderExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            try {
                senderExecutor.shutdownNow();
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            try {
                senderExecutor.shutdownNow();
            } catch (Throwable ignored) {
            }
        }

        uninstallLog4jAppender();

        LOGGER.info("[Alerts] Alerts handler closed.");
    }

    private void onLog4jEvent(LogEvent event) {
        if (closed || event == null) return;
        if (Boolean.TRUE.equals(IN_PUBLISH.get())) return;

        Severity severity = Severity.fromLog4j(event.getLevel());
        if (!alertLevel.includes(severity)) return;

        String loggerName = event.getLoggerName();
        // Capture bridged records via JUL, where Log4j event filters cannot drop them.
        if (SELF_LOGGER_NAME.equals(loggerName) || forwardedFromPaperJul(event)) return;

        IN_PUBLISH.set(Boolean.TRUE);
        try {
            String bodyRaw = "";
            try {
                if (event.getMessage() != null) {
                    bodyRaw = event.getMessage().getFormattedMessage();
                }
            } catch (Throwable ignored) {
            }
            Throwable thrown = null;
            try {
                thrown = event.getThrown();
            } catch (Throwable ignored) {
            }
            capture(severity, loggerName, bodyRaw, thrown, event.getTimeMillis(), event.getThreadId(), false);
        } catch (Throwable t) {
            try {
                LOGGER.log(Level.FINE, "[Alerts] onLog4jEvent() failed: " + t.getMessage(), t);
            } catch (Throwable ignored) {
            }
        } finally {
            IN_PUBLISH.set(Boolean.FALSE);
        }
    }

    private void capture(Severity severity, String loggerName, String body, Throwable thrown, long timeMs,
                         long threadId, boolean jul) {
        String summary = buildExceptionSummary(thrown);
        String trace = includeStackTrace || !ignoreList.isEmpty() ? getStackTraceString(thrown) : "";
        String cleanBody = sanitizeForDiscord(body);
        String cleanSummary = sanitizeForDiscord(summary);
        String cleanTrace = sanitizeForDiscord(trace);
        if (!ignoreList.isEmpty()) {
            String raw = formatAlertText(severity, loggerName, body, timeMs, summary, trace);
            String cleanLogger = loggerName == null ? null : sanitizeForDiscord(loggerName);
            String clean = raw;
            if (!Objects.equals(cleanLogger, loggerName) || !Objects.equals(cleanBody, body)
                    || !Objects.equals(cleanSummary, summary) || !Objects.equals(cleanTrace, trace)) {
                clean = formatAlertText(severity, cleanLogger, cleanBody, timeMs, cleanSummary, cleanTrace);
            }
            if (shouldIgnoreStrings(raw, clean)) return;
        }
        // Bound both the bridge cache and queued payloads, including plain-text fallback chunks.
        loggerName = trimToLength(loggerName, 400);
        cleanBody = trimToLength(cleanBody, MAX_SECTION_CHARS);
        cleanSummary = trimToLength(cleanSummary, EMBED_FIELD_VALUE_MAX);
        cleanTrace = includeStackTrace ? trimToLength(cleanTrace, MAX_SECTION_CHARS) : "";
        // An async appender has no bridge frame. Match one copy from each capture path.
        if (paperJulBridgeInstalled && asyncLoggers && (jul || threadId != Thread.currentThread().threadId())
                && duplicateBridgeCapture(new BridgeKey(threadId, severity, loggerName, cleanBody, cleanSummary), jul, timeMs)) {
            return;
        }
        boolean frame = thrown == null && AlertQueue.isFrame(cleanBody);
        if (frame && !includeStackTrace) return;
        String source = AlertQueue.source(loggerName, cleanBody);
        sendQueue.offer(new AlertQueue.Payload(severity, source, cleanBody, cleanSummary, cleanTrace, frame),
                timeMs > 0 ? timeMs : System.currentTimeMillis());
    }

    private void installLog4jAppender() {
        try {
            LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
            Configuration config = ctx.getConfiguration();
            asyncLoggers = ctx instanceof AsyncLoggerContext || config.getRootLogger() instanceof AsyncLoggerConfig
                    || config.getLoggers().values().stream().anyMatch(AsyncLoggerConfig.class::isInstance);

            String name = "ShamWebhookAlerts-" + System.identityHashCode(this);
            Log4jForwardingAppender appender = new Log4jForwardingAppender(name, this);
            appender.start();

            log4jCtx = ctx;
            log4jAppenderName = name;
            config.addAppender(appender);
            org.apache.logging.log4j.Level minimumLevel = alertLevel == Severity.INFO
                    ? org.apache.logging.log4j.Level.INFO
                    : org.apache.logging.log4j.Level.WARN;

            config.getRootLogger().addAppender(appender, minimumLevel, null);
            for (LoggerConfig loggerConfig : config.getLoggers().values()) {
                if (!loggerConfig.isAdditive() && !loggerConfig.getAppenders().containsKey(name)) {
                    loggerConfig.addAppender(appender, minimumLevel, null);
                }
            }

            ctx.updateLoggers();

            LOGGER.info("[Alerts] Log4j2 capture enabled (" + minimumLevel.name() + "+).");
        } catch (Throwable t) {
            uninstallLog4jAppender();
            try {
                LOGGER.log(Level.FINE, "[Alerts] Log4j2 capture not available: " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
    }

    private void uninstallLog4jAppender() {
        try {
            LoggerContext ctx = log4jCtx;
            String name = log4jAppenderName;
            if (ctx == null || name == null) return;

            Configuration cfg = ctx.getConfiguration();
            try {
                cfg.getRootLogger().removeAppender(name);
            } catch (Throwable ignored) {
            }
            try {
                for (LoggerConfig loggerConfig : cfg.getLoggers().values()) {
                    try {
                        loggerConfig.removeAppender(name);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                Appender appender = cfg.getAppender(name);
                try {
                    cfg.getAppenders().remove(name);
                } catch (Throwable ignored) {
                }
                if (appender != null) {
                    try {
                        appender.stop();
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                ctx.updateLoggers();
            } catch (Throwable ignored) {
            }
        } finally {
            log4jCtx = null;
            log4jAppenderName = null;
        }
    }

    private void processQueueSafely() {
        try {
            processQueue();
        } catch (Throwable t) {
            LOGGER.log(Level.SEVERE, "[Alerts] Sender thread error: " + t.getMessage(), t);
        }
    }

    void processQueue() {
        long now = nanoTime.getAsLong();
        if (closed || now - nextRequestNanos < 0) return;
        long dropped = sendQueue.drainDropped();
        if (dropped > 0) LOGGER.warning("[Alerts] Queue capacity exceeded. Dropped " + dropped + " records.");

        // A prepared fallback can cross the expiry boundary while waiting to retry.
        // Rebuild it from the remaining records only while the primary is unconfirmed.
        if (delivery != null && delivery.nextRequest == 0 && delivery.batch.hasExpired(now)) {
            sendQueue.retry(delivery.batch);
            delivery = null;
        }
        if (delivery != null && delivery.nextRequest > 0 && now - delivery.acceptedAt >= TimeUnit.HOURS.toNanos(1)) {
            delivery = null;
            LOGGER.warning("[Alerts] Expired an unfinished Discord alert.");
        }
        if (delivery == null) {
            AlertQueue.Batch batch = sendQueue.pollReady(now);
            long expired = sendQueue.drainExpired();
            if (expired > 0) LOGGER.warning("[Alerts] Expired " + expired
                    + (expired == 1 ? " record" : " records") + " queued for two hours.");
            if (batch == null) return;
            delivery = new Delivery(batch);
        }

        // A tick can perform exactly one POST, even for format fallbacks and chunk retries.
        Delivery current = delivery;
        if (current.plan == null) {
            try {
                current.plan = buildRequestPlan(current.entry, current.batch.mode);
            } catch (RuntimeException e) {
                delivery = null;
                maybeLogSendFailure("Failed to prepare Discord alert: " + e.getClass().getSimpleName());
                return;
            }
        }
        boolean primary = current.nextRequest == 0;
        PreparedWebhookRequest request = primary ? current.plan.primaryRequest()
                : current.plan.followUpRequests().get(current.nextRequest - 1);
        if (closed) return;
        SendResult result = executeRequest(request);
        long finished = nanoTime.getAsLong();
        long delay = Math.max(MIN_REQUEST_INTERVAL_MS, result.retryAfterMs);
        if (result.retryable && result.retryAfterMs == 0) {
            delay = networkBackoffMs;
            networkBackoffMs = Math.min(2 * networkBackoffMs, NETWORK_BACKOFF_MAX_MS);
        } else if (result.success) {
            networkBackoffMs = NETWORK_BACKOFF_BASE_MS;
        }
        nextRequestNanos = finished + TimeUnit.MILLISECONDS.toNanos(delay);

        if (result.success) {
            if (primary) {
                current.acceptedAt = finished;
                sendQueue.sent(current.batch, finished);
            }
            if (++current.nextRequest > current.plan.followUpRequests().size()) delivery = null;
        } else if (primary && result.payloadRejected && current.batch.mode != RenderMode.PLAIN_CHUNKS) {
            current.batch.mode = current.batch.mode == RenderMode.EMBED ? RenderMode.PLAIN_WITH_FILE : RenderMode.PLAIN_CHUNKS;
            current.plan = null;
        } else {
            if (!result.retryable) {
                delivery = null;
            } else if (primary && !sendQueue.perEvent && current.batch.mode == RenderMode.EMBED) {
                // Keep counting reports during outages. Once Discord accepts a primary, freeze
                // its plan and only retry the exact unconfirmed continuation.
                sendQueue.retry(current.batch);
                delivery = null;
            }
            maybeLogSendFailure(result.message + (result.retryable ? ". Retrying in " + delay + " ms." : ""));
        }
    }

    private SendResult executeRequest(PreparedWebhookRequest prepared) {
        try {
            HttpResponse<String> response = http.send(prepared.request(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            long bucketDelay = resetDelayMillis(response.headers());
            if (status >= 200 && status < 300) {
                return SendResult.success(bucketDelay);
            }
            if (status == 429) {
                long retryAfterMs = readRetryAfterMillis(response.headers(), response.body());
                return SendResult.failure(true, false, Math.max(retryAfterMs, bucketDelay),
                        "Discord rate limited request (" + prepared.logSummary() + ")");
            }
            if (status == 408 || status >= 500) {
                return SendResult.failure(true, false, bucketDelay, "Discord webhook HTTP " + status + " for " + prepared.logSummary());
            }
            boolean payloadRejected = status == 400;
            String message = "Discord webhook HTTP " + status + " for " + prepared.logSummary();
            if (response.body() != null && !response.body().isBlank()) {
                message += " | " + summarizeForLog(response.body());
            }
            return SendResult.failure(false, payloadRejected, bucketDelay, message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SendResult.failure(false, false, 0L, "Discord webhook request interrupted.");
        } catch (IOException | RuntimeException t) {
            boolean networkIssue = isNetworkException(t);
            return SendResult.failure(networkIssue, false, 0L,
                    "Discord webhook request failed for " + prepared.logSummary() + ": " + t.getClass().getSimpleName());
        }
    }

    private WebhookRequestPlan buildRequestPlan(AlertMessage entry, RenderMode mode) {
        return switch (mode) {
            case EMBED -> buildEmbedPlan(entry);
            case PLAIN_WITH_FILE -> buildPlainPlan(entry, true);
            case PLAIN_CHUNKS -> buildPlainPlan(entry, false);
        };
    }

    private WebhookRequestPlan buildEmbedPlan(AlertMessage entry) {
        EmbedBuildResult embedBuild = buildEmbed(entry);
        boolean shouldPing = shouldPing(entry.severity);

        Map<String, Object> payload = new LinkedHashMap<>();
        String content = shouldPing ? trimToLength(pingText, MESSAGE_CONTENT_MAX) : "";
        if (!content.isEmpty()) {
            payload.put("content", content);
        }
        payload.put("allowed_mentions", buildAllowedMentions(content));
        payload.put("embeds", List.of(embedBuild.embed()));

        MultipartAttachment attachment = chooseOverflowAttachment(entry, embedBuild.overflow());
        if (attachment != null) {
            PreparedWebhookRequest primary = buildMultipartRequest(payload, attachment, "embed alert with attachment");
            return new WebhookRequestPlan(primary, List.of());
        }

        PreparedWebhookRequest primary = buildJsonRequest(payload, "embed alert");
        return new WebhookRequestPlan(primary, List.of());
    }

    private WebhookRequestPlan buildPlainPlan(AlertMessage entry, boolean allowAttachment) {
        String summary = buildPlainSummary(entry).replace("@everyone", "@\u200Beveryone").replace("@here", "@\u200Bhere");
        if (!allowAttachment && !entry.details.isEmpty()) {
            summary += "\nDiscord rejected the attachment. See the server log for the remaining details.";
        }
        String content = shouldPing(entry.severity) ? pingText : "";
        String combined = content.isBlank() ? summary : content + "\n\n" + summary;
        LimitedText splitSummary = splitForLimit(combined, MESSAGE_CONTENT_MAX);
        String mainBody = splitSummary.shown();
        String mainOverflow = splitSummary.remainder();

        OverflowSections overflow = new OverflowSections(mainOverflow, entry.stackTrace);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", mainBody);
        payload.put("allowed_mentions", buildAllowedMentions(content));

        MultipartAttachment attachment = allowAttachment ? chooseOverflowAttachment(entry, overflow) : null;
        if (attachment != null) {
            PreparedWebhookRequest primary = buildMultipartRequest(payload, attachment, "plain alert with attachment");
            return new WebhookRequestPlan(primary, List.of());
        }
        PreparedWebhookRequest primary = buildJsonRequest(payload, "plain alert");
        return new WebhookRequestPlan(primary, buildOverflowFollowUpRequests(overflow));
    }

    private EmbedBuildResult buildEmbed(AlertMessage entry) {
        String title = trimToLength("[" + entry.severity.getLabel() + "] " + entry.loggerName, EMBED_TITLE_MAX);
        boolean titleShowsLevel = title.contains("[" + entry.severity.getLabel() + "]");
        boolean titleShowsLogger = title.contains(entry.loggerName);

        List<Map<String, String>> fields = new ArrayList<>();
        if (!titleShowsLogger) {
            fields.add(embedField("Logger", trimToLength(entry.loggerName, 400)));
        }
        if (!titleShowsLevel) {
            fields.add(embedField("Level", entry.severity.getLabel()));
        }
        fields.add(embedField(entry.timeMs == entry.lastTimeMs ? "Time (UTC)" : "First → last seen (UTC)", entry.timeRange()));
        if (!entry.exceptionSummary.isBlank()) {
            fields.add(embedField("Exception", entry.exceptionSummary));
        }

        int fixedChars = title.length();
        for (Map<String, String> field : fields) {
            fixedChars += field.get("name").length();
            fixedChars += field.get("value").length();
        }

        String body = entry.body.isBlank() ? "(no message body)" : entry.body;
        int availableForDescription = Math.max(0, EMBED_TOTAL_TEXT_MAX - fixedChars);
        int descriptionLimit = Math.min(EMBED_DESCRIPTION_MAX, availableForDescription);
        LimitedText splitDescription = splitForLimit(body, descriptionLimit);
        String description = splitDescription.shown();
        String messageOverflow = splitDescription.remainder();

        String stackTrace = entry.stackTrace;
        boolean overflowPresent = !messageOverflow.isBlank() || !stackTrace.isBlank() || !entry.details.isEmpty();
        String footerText = "";
        if (overflowPresent) {
            footerText = trimToLength("Additional details attached as a text file.", EMBED_FOOTER_MAX);
            int textUsed = fixedChars + description.length() + footerText.length();
            if (textUsed > EMBED_TOTAL_TEXT_MAX) {
                int reduceBy = textUsed - EMBED_TOTAL_TEXT_MAX;
                LimitedText tightenedDescription = splitForLimit(description, Math.max(0, description.length() - reduceBy));
                description = tightenedDescription.shown();
                String tightenedOverflow = tightenedDescription.remainder();
                messageOverflow = tightenedOverflow.isBlank() ? messageOverflow : tightenedOverflow + "\n" + messageOverflow;
            }
        }

        Map<String, Object> embed = new LinkedHashMap<>();
        embed.put("title", title);
        embed.put("description", description);
        embed.put("color", entry.severity.getEmbedColor());
        embed.put("timestamp", Instant.ofEpochMilli(entry.timeMs).toString());
        embed.put("fields", fields);
        if (!footerText.isBlank()) {
            embed.put("footer", Map.of("text", footerText));
        }

        return new EmbedBuildResult(embed, new OverflowSections(messageOverflow, stackTrace));
    }

    private MultipartAttachment chooseOverflowAttachment(AlertMessage entry, OverflowSections overflow) {
        if (overflow.isEmpty() && entry.details.isEmpty()) return null;

        byte[] bytes = overflow.asAttachmentText(entry).getBytes(StandardCharsets.UTF_8);
        return new MultipartAttachment(buildAttachmentFilename(entry), bytes);
    }

    private List<PreparedWebhookRequest> buildOverflowFollowUpRequests(OverflowSections overflow) {
        if (overflow.isEmpty()) return Collections.emptyList();

        List<PreparedWebhookRequest> requests = new ArrayList<>();
        if (!overflow.messageOverflow().isBlank()) {
            List<String> chunks = chunkPlainText("Message overflow:\n" + overflow.messageOverflow(), MESSAGE_TEXT_CHUNK_MAX);
            appendChunkRequests(requests, chunks, "overflow message chunk");
        }

        if (!overflow.stackTrace().isBlank()) {
            List<String> chunks = chunkPlainText("Stack trace:\n" + overflow.stackTrace(), MESSAGE_TEXT_CHUNK_MAX);
            appendChunkRequests(requests, chunks, "overflow stack trace chunk");
        }
        return requests;
    }

    private void appendChunkRequests(List<PreparedWebhookRequest> requests, List<String> chunks, String logSummary) {
        for (String chunk : chunks) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("content", chunk);
            payload.put("allowed_mentions", Map.of("parse", List.of()));
            requests.add(buildJsonRequest(payload, logSummary));
        }
    }

    private PreparedWebhookRequest buildJsonRequest(Map<String, Object> payload, String logSummary) {
        String json = JSON.toJson(payload);
        HttpRequest request = HttpRequest.newBuilder(webhookUri)
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return new PreparedWebhookRequest(request, logSummary);
    }

    private PreparedWebhookRequest buildMultipartRequest(Map<String, Object> payload, MultipartAttachment attachment, String logSummary) {
        String boundary = "ShamPluginBoundary" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        writeMultipartPart(output, boundary, "payload_json", null, "application/json; charset=UTF-8",
                JSON.toJson(payload).getBytes(StandardCharsets.UTF_8));
        writeMultipartPart(output, boundary, "files[0]", attachment.filename(), "text/plain; charset=UTF-8",
                attachment.bytes());
        writeString(output, "--" + boundary + "--\r\n");

        HttpRequest request = HttpRequest.newBuilder(webhookUri)
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(output.toByteArray()))
                .build();
        return new PreparedWebhookRequest(request, logSummary);
    }

    private static void writeMultipartPart(ByteArrayOutputStream output, String boundary, String fieldName, String filename, String contentType, byte[] bytes) {
        writeString(output, "--" + boundary + "\r\n");
        String disposition = "Content-Disposition: form-data; name=\"" + fieldName + "\"";
        if (filename != null) {
            disposition += "; filename=\"" + filename + "\"";
        }
        writeString(output, disposition + "\r\n");
        if (contentType != null && !contentType.isBlank()) {
            writeString(output, "Content-Type: " + contentType + "\r\n");
        }
        writeString(output, "\r\n");
        output.writeBytes(bytes);
        writeString(output, "\r\n");
    }

    private static void writeString(ByteArrayOutputStream output, String value) {
        output.writeBytes(value.getBytes(StandardCharsets.UTF_8));
    }

    private boolean shouldPing(Severity severity) {
        return pingLevel != null && pingLevel.includes(severity) && !pingText.isBlank();
    }

    private boolean isSelfRecord(LogRecord record) {
        String loggerName = record.getLoggerName();
        if (SELF_LOGGER_NAME.equals(loggerName)) return true;
        String sourceClass = record.getSourceClassName();
        return SELF_LOGGER_NAME.equals(sourceClass);
    }

    private String safeFormatBodyRaw(LogRecord record) {
        try {
            return formatMessageBodyRaw(record);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String formatAlertText(Severity severity, String loggerName, String body, long timeMs,
                                   String summary, String trace) {
        StringBuilder sb = new StringBuilder();
        sb.append('[').append(severity.getLabel()).append(']').append(' ');
        sb.append('(').append(loggerName != null ? loggerName : "root").append(')');
        if (body != null && !body.isEmpty()) {
            sb.append(' ').append(body);
        }
        sb.append('\n').append("Time: ").append(formatTime(timeMs)).append(" UTC");

        if (!summary.isBlank()) {
            sb.append('\n').append("Exception: ").append(summary);
        }
        if (!trace.isBlank()) {
            sb.append('\n').append("Stack Trace:").append('\n').append(trace);
        }
        return sb.toString();
    }

    private String formatMessageBodyRaw(LogRecord record) {
        String message = record.getMessage();
        Object[] params = record.getParameters();

        if (message != null && params != null && params.length > 0) {
            try {
                message = MessageFormat.format(message, params);
            } catch (IllegalArgumentException ignored) {
                try {
                    message = String.format(message, params);
                } catch (Exception ignoredAgain) {
                }
            }
        }
        return message == null ? "" : message;
    }

    private String buildExceptionSummary(Throwable throwable) {
        if (throwable == null) return "";
        String message = throwable.getMessage();
        if (message == null || message.isBlank()) {
            return throwable.getClass().getName();
        }
        return throwable.getClass().getName() + ": " + message;
    }

    private String getStackTraceString(Throwable throwable) {
        if (throwable == null) return "";
        try {
            StringWriter sw = new StringWriter();
            throwable.printStackTrace(new PrintWriter(sw));
            return sw.toString();
        } catch (Exception e) {
            try {
                LOGGER.log(Level.WARNING, "[Alerts] Failed to extract stack trace: " + e.getMessage(), e);
            } catch (Throwable ignored) {
            }
            return "";
        }
    }

    private boolean shouldIgnoreStrings(String raw, String clean) {
        String normalized = normalizeForContains(clean);
        for (String pattern : ignoreList) {
            if (raw.contains(pattern) || clean.contains(pattern)) return true;
            String normalizedPattern = normalizeForContains(sanitizeForDiscord(pattern));
            if (!normalizedPattern.isEmpty() && normalized.contains(normalizedPattern)) return true;
        }
        return false;
    }

    private static String normalizeForContains(String input) {
        String lower = input.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(lower.length());
        boolean previousWhitespace = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean whitespace = Character.isWhitespace(c);
            if (!whitespace || !previousWhitespace) {
                out.append(whitespace ? ' ' : c);
            }
            previousWhitespace = whitespace;
        }
        return out.toString().trim();
    }

    private static String sanitizeForDiscord(String input) {
        if (input == null || input.isEmpty()) return "";
        String noAnsi = ANSI_ESCAPE.matcher(input).replaceAll("");
        StringBuilder out = null;
        for (int i = 0; i < noAnsi.length(); i++) {
            char c = noAnsi.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t' || (c >= 0x20 && c != 0x7F)) {
                if (out != null) out.append(c);
            } else if (out == null) {
                out = new StringBuilder(noAnsi.length()).append(noAnsi, 0, i);
            }
        }
        return out == null ? noAnsi : out.toString();
    }

    static Map<String, Object> buildAllowedMentions(String content) {
        return Map.of("parse", content.contains("@everyone") || content.contains("@here") ? List.of("everyone") : List.of(),
                "users", USER_MENTION.matcher(content).results().map(m -> m.group(1)).distinct().toList(),
                "roles", ROLE_MENTION.matcher(content).results().map(m -> m.group(1)).distinct().toList());
    }

    private static Map<String, String> embedField(String name, String value) {
        Map<String, String> field = new LinkedHashMap<>();
        field.put("name", trimToLength(name, EMBED_FIELD_NAME_MAX));
        field.put("value", trimToLength(value == null || value.isBlank() ? "-" : value, EMBED_FIELD_VALUE_MAX));
        return field;
    }

    private String buildPlainSummary(AlertMessage entry) {
        StringBuilder out = new StringBuilder();
        out.append('[').append(entry.severity.getLabel()).append(']').append(' ');
        out.append('(').append(entry.loggerName).append(')');
        if (!entry.body.isBlank()) {
            out.append(' ').append(entry.body);
        }
        out.append('\n').append("Time: ").append(entry.timeRange()).append(" UTC");
        if (!entry.exceptionSummary.isBlank()) {
            out.append('\n').append("Exception: ").append(entry.exceptionSummary);
        }
        return out.toString();
    }

    private static String formatTime(long timeMs) {
        return HUMAN_TIME_FORMAT.format(Instant.ofEpochMilli(timeMs > 0L ? timeMs : System.currentTimeMillis()));
    }

    private void maybeLogSendFailure(String message) {
        long now = System.currentTimeMillis();
        if (now - lastSendFailWarnMs > SEND_FAIL_WARN_COOLDOWN_MS) {
            lastSendFailWarnMs = now;
            try {
                LOGGER.warning("[Alerts] " + message);
            } catch (Throwable ignored) {
            }
        } else {
            try {
                LOGGER.fine("[Alerts] " + message);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isNetworkException(Throwable throwable) {
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth++ < 8) {
            if (current instanceof IOException
                    || current instanceof UnresolvedAddressException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static long resetDelayMillis(HttpHeaders headers) {
        if (!"0".equals(headers.firstValue("X-RateLimit-Remaining").orElse("").trim())) return 0;
        return resetAfterMillis(headers);
    }

    private static long resetAfterMillis(HttpHeaders headers) {
        double seconds = positiveSeconds(headers.firstValue("X-RateLimit-Reset-After").orElse(""));
        if (seconds <= 0) {
            double reset = positiveSeconds(headers.firstValue("X-RateLimit-Reset").orElse(""));
            seconds = reset - System.currentTimeMillis() / 1000.0;
        }
        return withMargin(seconds);
    }

    private static long readRetryAfterMillis(HttpHeaders headers, String body) {
        double seconds = positiveSeconds(headers.firstValue("Retry-After").orElse(""));
        if (body != null && !body.isBlank()) {
            try {
                JsonObject parsed = JSON.fromJson(body, JsonObject.class);
                if (parsed != null) seconds = Math.max(seconds, positiveSeconds(text(parsed, "retry_after")));
            } catch (RuntimeException ignored) {
                // A proxy may return HTML instead of a Discord error object.
            }
        }
        return seconds > 0 ? withMargin(seconds) : resetAfterMillis(headers);
    }

    private static long withMargin(double seconds) {
        return seconds > 0 ? (long) Math.ceil(seconds * 1000.0 + RATE_LIMIT_MARGIN_MS) : 0L;
    }

    private static double positiveSeconds(String value) {
        try {
            double seconds = Double.parseDouble(value);
            return Double.isFinite(seconds) && seconds > 0.0 ? seconds : 0.0;
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    private static int safeEnd(String text, int end) {
        return end > 0 && end < text.length() && Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))
                ? end - 1 : end;
    }

    static List<String> chunkPlainText(String text, int maxLen) {
        if (text == null || text.isBlank()) return Collections.emptyList();
        List<String> chunks = new ArrayList<>();
        int index = 0;
        while (index < text.length()) {
            int end = Math.min(text.length(), index + maxLen);
            if (end < text.length()) {
                int newline = text.lastIndexOf('\n', end);
                if (newline > index + 200) {
                    end = newline;
                }
            }
            end = safeEnd(text, end);
            if (end == index) end += 2; // A single supplementary character needs two units.
            String chunk = text.substring(index, end).trim();
            if (!chunk.isEmpty()) {
                chunks.add(chunk);
            }
            index = end;
            while (index < text.length() && Character.isWhitespace(text.charAt(index))) {
                index++;
            }
        }
        return chunks;
    }

    static String trimToLength(String input, int maxLen) {
        if (input == null) return "";
        if (maxLen <= 0) return "";
        String trimmed = input.trim();
        if (trimmed.length() <= maxLen) return trimmed;
        if (maxLen <= 3) return trimmed.substring(0, safeEnd(trimmed, maxLen));
        return trimmed.substring(0, safeEnd(trimmed, maxLen - 3)).trim() + "...";
    }

    private static LimitedText splitForLimit(String input, int maxLen) {
        if (input == null) {
            return new LimitedText("", "");
        }
        String normalized = input.trim();
        if (maxLen <= 0) {
            return new LimitedText("", normalized);
        }
        if (normalized.length() <= maxLen) {
            return new LimitedText(normalized, "");
        }

        int splitIndex = safeEnd(normalized, maxLen <= 3 ? maxLen : maxLen - 3);

        String head = normalized.substring(0, splitIndex).trim();
        String tail = normalized.substring(splitIndex).trim();

        String shown = maxLen <= 3 ? head : head + "...";
        return new LimitedText(shown, tail);
    }

    private String summarizeForLog(String text) {
        if (text == null) return "";
        int max = 200;
        return text.length() <= max ? text : text.substring(0, max) + "...(truncated)";
    }

    private String buildAttachmentFilename(AlertMessage entry) {
        String stamp = formatTime(entry.timeMs).replace(" | ", "_").replace(':', '-').replace('.', '-').replace(' ', '_');
        return "alert-" + entry.severity.getConfigValue() + "-" + stamp + ".txt";
    }

    static URI buildWebhookUri(String webhookUrl) {
        if (webhookUrl == null || webhookUrl.isBlank()) {
            throw new IllegalArgumentException("Webhook URL cannot be empty.");
        }
        String trimmed = webhookUrl.trim();
        try {
            URI uri = new URI(trimmed);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getPort() <= 65535
                    && uri.getRawUserInfo() == null && uri.getRawFragment() == null) {
                String query = uri.getRawQuery();
                if (query != null && WAIT_QUERY.matcher(query).find()) return uri;
                String separator = query == null ? "?" : query.isEmpty() ? "" : "&";
                return URI.create(trimmed + separator + "wait=true");
            }
        } catch (URISyntaxException ignored) {
            // URI parsing errors include the supplied webhook token.
        }
        throw new IllegalArgumentException("Webhook URL must be a valid HTTPS URL with a host, without credentials or a fragment.");
    }

    /** One bounded queue shared by grouped and per-event delivery. */
    static final class AlertQueue {
        private static final long MAX_AGE = Duration.ofHours(2).toNanos();
        private static final long GATHER = Duration.ofSeconds(2).toNanos();
        private static final long REPEAT = Duration.ofSeconds(30).toNanos();
        private static final int MAX_SOURCES = 5000;
        private static final long MAX_BYTES = 16 * 1024 * 1024;
        private static final int MAX_INLINE = 6;
        private static final int MAX_EXAMPLES = 64;
        private static final int INLINE_BODY = 420;
        private static final int INLINE_EXCEPTION = 180;
        private static final Pattern PREFIX = Pattern.compile("^\\[([\\w.-]{1,80})]\\s+");
        private static final Pattern FRAME = Pattern.compile(
                "^(?:at\\s+[^\\s(]+\\.[^.\\s(]+\\([^\\r\\n)]*\\)(?:\\s+~?\\[.*])?|\\.\\.\\. \\d+ (?:more|common frames omitted))$");

        private record Sent(long when, Severity severity) {}
        private final LongSupplier nanoTime;
        private final boolean perEvent;
        private final LinkedHashMap<String, Batch> pending = new LinkedHashMap<>();
        // Delivery rotates failed sources to the back. Expiry and capacity eviction must still
        // follow original arrival order, even for simultaneous records and retried batches.
        private final TreeMap<Long, Batch> byAge = new TreeMap<>();
        private long sequence;
        private final LinkedHashMap<String, Sent> recent = new LinkedHashMap<>();
        private long queuedBytes;
        private long dropped;
        private long expired;
        private boolean closed;

        private AlertQueue(LongSupplier nanoTime, boolean perEvent) {
            this.nanoTime = nanoTime;
            this.perEvent = perEvent;
        }

        // Prefer the plugin's actual logger. [JDA] and [WARN] are often sub-prefixes, not plugins.
        static String source(String logger, String body) {
            if (logger == null || logger.isBlank()) logger = "root";
            if (logger.equalsIgnoreCase("root") || logger.equalsIgnoreCase("global")
                    || logger.equalsIgnoreCase("Minecraft") || logger.equalsIgnoreCase("Server")
                    || logger.equals("org.bukkit.Bukkit") || logger.startsWith("net.minecraft.")) {
                var prefix = PREFIX.matcher(body);
                if (prefix.find()) return prefix.group(1);
            }
            return logger;
        }

        // Some plugins log each line of printStackTrace as a separate ERROR without a Throwable.
        static boolean isFrame(String body) {
            var prefix = PREFIX.matcher(body);
            int start = 0;
            while (prefix.region(start, body.length()).lookingAt()) start = prefix.end();
            return FRAME.matcher(body).region(start, body.length()).matches();
        }

        synchronized void offer(Payload payload, long timeMs) {
            if (closed) return;
            // Timestamp under the queue lock so concurrent captures are always in expiry order.
            long now = nanoTime.getAsLong();
            expirePending(now);
            String key = payload.loggerName.toLowerCase(Locale.ROOT);
            Batch batch = pending.computeIfAbsent(key, Batch::new);
            queuedBytes += batch.add(new Queued(sequence++, now, timeMs, payload));
            if (batch.records.size() == 1) byAge.put(batch.firstSequence(), batch);
            enforceLimits();
        }

        // The sender owns the detached batch. Log threads can keep publishing during HTTP I/O.
        synchronized Batch pollReady(long now) {
            expirePending(now);
            if (perEvent && !byAge.isEmpty()) {
                // Detach one record in global arrival order, bypassing only the grouping delays.
                Batch source = byAge.pollFirstEntry().getValue();
                Batch single = new Batch(source.key);
                single.add(source.records.getFirst());
                queuedBytes -= source.removeFirst();
                reindex(source);
                return single;
            }
            var iterator = pending.values().iterator();
            while (iterator.hasNext()) {
                Batch batch = iterator.next();
                if (now - batch.records.getFirst().queuedAt < GATHER) continue;
                Sent last = recent.get(batch.key);
                // A new error can bypass a warning's cooldown. A noisy plugin never blocks another.
                if (last != null && now - last.when < REPEAT && batch.severity().ordinal() <= last.severity.ordinal()) continue;
                iterator.remove();
                byAge.remove(batch.firstSequence());
                queuedBytes -= batch.bytes;
                return batch;
            }
            return null;
        }

        synchronized void sent(Batch batch, long now) {
            if (closed || perEvent) return;
            recent.putLast(batch.key, new Sent(now, batch.severity()));
            if (recent.size() > MAX_SOURCES) recent.pollFirstEntry();
        }

        synchronized void retry(Batch batch) {
            if (closed) return;
            long now = nanoTime.getAsLong();
            expirePending(now);
            expired += batch.expire(now);
            // A completely expired fallback must not pass its render mode to a new report.
            if (batch.records.isEmpty()) return;
            Batch newer = pending.remove(batch.key);
            if (newer != null) {
                byAge.remove(newer.firstSequence());
                queuedBytes -= newer.bytes;
                newer.records.forEach(batch::add);
            }
            pending.put(batch.key, batch);
            byAge.put(batch.firstSequence(), batch);
            queuedBytes += batch.bytes;
            enforceLimits();
        }

        private void expirePending(long now) {
            while (!byAge.isEmpty() && byAge.firstEntry().getValue().hasExpired(now)) {
                Batch batch = byAge.pollFirstEntry().getValue();
                long before = batch.bytes;
                expired += batch.expire(now);
                queuedBytes -= before - batch.bytes;
                reindex(batch);
            }
        }

        private void reindex(Batch batch) {
            if (batch.records.isEmpty()) pending.remove(batch.key);
            else byAge.put(batch.firstSequence(), batch);
        }

        private void enforceLimits() {
            while (pending.size() > MAX_SOURCES) {
                Batch oldest = byAge.pollFirstEntry().getValue();
                pending.remove(oldest.key);
                queuedBytes -= oldest.bytes;
                dropped += oldest.records.size();
            }
            while (queuedBytes > MAX_BYTES) {
                Batch oldest = byAge.pollFirstEntry().getValue();
                queuedBytes -= oldest.removeFirst();
                dropped++;
                reindex(oldest);
            }
        }

        synchronized long drainDropped() {
            long count = dropped;
            dropped = 0;
            return count;
        }

        synchronized long drainExpired() {
            long count = expired;
            expired = 0;
            return count;
        }

        synchronized void close() {
            closed = true;
            pending.clear();
            byAge.clear();
            recent.clear();
            queuedBytes = 0;
        }

        // Payloads match only if the entire trace matches. Each occurrence keeps its own
        // monotonic deadline and original wall time, even for identical log messages.
        private record Payload(Severity severity, String loggerName, String body, String exceptionSummary,
                               String stackTrace, boolean frame) {
            long sizeBytes() {
                return 192L + 2L * (loggerName.length() + body.length() + exceptionSummary.length() + stackTrace.length());
            }

            AlertMessage message(long timeMs) {
                return new AlertMessage(severity, loggerName, body, exceptionSummary, stackTrace, timeMs);
            }
        }

        private record Queued(long sequence, long queuedAt, long timeMs, Payload payload) {}

        static final class Batch {
            private static final long OCCURRENCE_BYTES = 64;
            private final String key;
            private final ArrayDeque<Queued> records = new ArrayDeque<>();
            private final Map<Payload, Queued> latest = new HashMap<>();
            private final int[] levels = new int[Severity.values().length];
            private long bytes;
            private RenderMode mode = RenderMode.EMBED;

            private Batch(String key) {
                this.key = key;
            }

            private long firstSequence() {
                return records.getFirst().sequence;
            }

            private long add(Queued record) {
                Queued prior = latest.get(record.payload);
                long size = OCCURRENCE_BYTES;
                if (prior == null) size += record.payload.sizeBytes();
                else record = new Queued(record.sequence, record.queuedAt, record.timeMs, prior.payload);
                latest.put(record.payload, record);
                records.addLast(record);
                if (!record.payload.frame) levels[record.payload.severity.ordinal()]++;
                bytes += size;
                return size;
            }

            private long removeFirst() {
                Queued record = records.removeFirst();
                if (!record.payload.frame) levels[record.payload.severity.ordinal()]--;
                long size = OCCURRENCE_BYTES;
                // FIFO removal releases the shared payload only with its final occurrence.
                if (latest.remove(record.payload, record)) size += record.payload.sizeBytes();
                bytes -= size;
                return size;
            }

            private boolean hasExpired(long now) {
                return !records.isEmpty() && now - records.getFirst().queuedAt >= MAX_AGE;
            }

            private int expire(long now) {
                int before = records.size();
                while (hasExpired(now)) removeFirst();
                return before - records.size();
            }

            private Severity severity() {
                if (levels[Severity.ERROR.ordinal()] > 0) return Severity.ERROR;
                if (levels[Severity.WARN.ordinal()] > 0) return Severity.WARN;
                if (levels[Severity.INFO.ordinal()] > 0) return Severity.INFO;
                return records.getFirst().payload.severity;
            }

            // Build summaries outside the queue lock, using only the surviving records.
            private AlertMessage render() {
                Queued first = records.getFirst();
                if (records.size() == 1 && !first.payload.frame) return first.payload.message(first.timeMs);
                Report report = new Report(first, severity());
                for (Queued record : records) report.add(record);
                return report.render();
            }
        }

        private static final class Example {
            final AlertMessage event;
            long count = 1;
            long lastTime;

            Example(AlertMessage event) {
                this.event = event;
                lastTime = event.timeMs;
            }
        }

        private static final class Report {
            private final String logger;
            private final Severity severity;
            private final Map<Severity, Long> counts = new EnumMap<>(Severity.class);
            private final List<Example> examples = new ArrayList<>();
            private final StringBuilder frames = new StringBuilder();
            private long firstTime;
            private long lastTime;
            private long frameCount;
            private long total;

            private Report(Queued first, Severity severity) {
                logger = first.payload.loggerName;
                firstTime = lastTime = first.timeMs;
                this.severity = severity;
            }

            private void add(Queued record) {
                total++;
                firstTime = Math.min(firstTime, record.timeMs);
                lastTime = Math.max(lastTime, record.timeMs);
                Payload event = record.payload;
                if (event.frame) {
                    frameCount++;
                    appendFrames(event.body);
                    return;
                }
                counts.merge(event.severity, 1L, Long::sum);
                sample(event, record.timeMs);
            }

            private void appendFrames(CharSequence text) {
                int left = MAX_SECTION_CHARS - frames.length();
                if (left <= 0) return;
                int length = Math.min(left - 1, text.length());
                if (length > 0 && Character.isHighSurrogate(text.charAt(length - 1))) length--;
                frames.append(text, 0, length).append('\n');
            }

            private void sample(Payload event, long timeMs) {
                int position = 0;
                for (Example example : examples) {
                    AlertMessage prior = example.event;
                    if (prior.severity == event.severity) {
                        if (prior.body.equals(event.body) && prior.exceptionSummary.equals(event.exceptionSummary)) {
                            example.count++;
                            example.lastTime = Math.max(example.lastTime, timeMs);
                            return;
                        }
                    }
                    if (prior.severity.ordinal() >= event.severity.ordinal()) position++;
                }
                // Keep examples sorted by severity. Rotate the latest slot at this level. For a
                // new level, reclaim a middle slot without losing the first or last issue at any level.
                if (examples.size() == MAX_EXAMPLES) {
                    int victim = position - 1;
                    if (position < 2 || examples.get(position - 2).event.severity != event.severity) {
                        victim = examples.size() - 2;
                        while (victim > 0 && examples.get(victim - 1).event.severity != examples.get(victim + 1).event.severity) {
                            victim--;
                        }
                    }
                    examples.remove(victim);
                    if (victim < position) position--;
                }
                examples.add(position, new Example(event.message(timeMs)));
            }

            private List<Example> preview() {
                if (examples.size() <= MAX_INLINE) return examples;
                // Include the start and latest development at each level, then the most frequent issues.
                var selected = new HashSet<Example>();
                for (Severity level : counts.keySet()) {
                    Example latest = null;
                    for (Example e : examples) {
                        if (e.event.severity != level) continue;
                        if (latest == null) selected.add(e);
                        if (latest == null || e.lastTime >= latest.lastTime) latest = e;
                    }
                    if (latest != null) selected.add(latest);
                }
                examples.stream().filter(e -> !selected.contains(e))
                        .sorted(Comparator.comparingLong((Example e) -> e.count).reversed())
                        .limit(MAX_INLINE - selected.size()).forEach(selected::add);
                return examples.stream().filter(selected::contains).toList();
            }

            private String details() {
                StringBuilder out = new StringBuilder("Messages by severity (UTC)\n");
                long omitted = total - frameCount;
                for (Example example : examples) {
                    AlertMessage event = example.event;
                    omitted -= example.count;
                    out.append('\n').append(event.severity.getLabel()).append(" ×").append(example.count)
                            .append("  ").append(formatTime(event.timeMs));
                    if (event.timeMs != example.lastTime) out.append(" → ").append(formatTime(example.lastTime));
                    out.append('\n').append(event.body).append('\n');
                    if (!event.exceptionSummary.isBlank()) out.append(event.exceptionSummary).append('\n');
                }
                if (omitted > 0) out.append('\n').append(omitted).append(" records beyond the sample limit.\n");
                return out.toString();
            }

            AlertMessage render() {
                StringJoiner summary = new StringJoiner(" · ");
                for (Severity level : List.of(Severity.ERROR, Severity.WARN, Severity.INFO)) {
                    if (counts.containsKey(level)) summary.add(counts.get(level) + " " + level.getLabel());
                }
                if (frameCount > 0) summary.add(frameCount + (frameCount == 1 ? " stack frame" : " stack frames"));
                StringBuilder body = new StringBuilder("**").append(summary).append("**");
                List<Example> preview = preview();
                boolean needsDetails = examples.size() > preview.size();
                StringBuilder traces = new StringBuilder();
                long remaining = total - frameCount;
                for (Example example : preview) {
                    AlertMessage event = example.event;
                    remaining -= example.count;
                    body.append("\n\n**").append(event.severity.getLabel());
                    if (example.count > 1) body.append(" ×").append(example.count);
                    needsDetails |= event.body.length() > INLINE_BODY || event.exceptionSummary.length() > INLINE_EXCEPTION;
                    body.append("** ").append(trimToLength(event.body, INLINE_BODY));
                    if (!event.exceptionSummary.isBlank()) {
                        body.append("\n").append(trimToLength(event.exceptionSummary, INLINE_EXCEPTION));
                    }
                }
                if (remaining > 0) body.append("\n\n").append(remaining).append(" more records grouped.");
                for (Example example : examples) {
                    AlertMessage event = example.event;
                    if (traces.length() >= MAX_SECTION_CHARS) break;
                    if (!event.stackTrace.isBlank()) {
                        traces.append(event.severity.getLabel()).append(": ").append(trimToLength(event.body, 200))
                                .append('\n').append(event.stackTrace).append("\n\n");
                    }
                }
                traces.append(frames);
                return new AlertMessage(severity, logger, body.toString(), "",
                        trimToLength(traces.toString(), MAX_SECTION_CHARS), firstTime,
                        lastTime, needsDetails ? details() : "");
            }
        }
    }
}
