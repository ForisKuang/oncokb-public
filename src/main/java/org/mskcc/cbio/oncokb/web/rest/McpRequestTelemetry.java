package org.mskcc.cbio.oncokb.web.rest;

import io.opentracing.Span;
import io.opentracing.util.GlobalTracer;
import org.mskcc.cbio.oncokb.security.SecurityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Reports one MCP request as tags on the active span and one log line.
 * <p>
 * Only allowlisted names, fixed outcomes and numbers may be reported. Never add logins, emails, tokens, addresses,
 * request IDs, arguments, bodies or caller-supplied names. Reporting failures never affect the request.
 */
final class McpRequestTelemetry {
    /** Set to INFO explicitly in logback-spring.xml. The Datadog parsing rule in the README matches this name. */
    static final String LOGGER_NAME = "oncokb.mcp.request";

    enum Outcome {
        SUCCESS("success"),
        TOOL_ERROR("tool_error"),
        RPC_ERROR("rpc_error"),
        UPSTREAM_ERROR("upstream_error"),
        TIMEOUT("timeout"),
        TOO_LARGE("too_large"),
        NOT_CONFIGURED("not_configured"),
        INTERNAL_ERROR("internal_error");

        private final String value;

        Outcome(String value) {
            this.value = value;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(LOGGER_NAME);
    private static final String OTHER = "other";

    private static final Set<String> KNOWN_METHODS = setOf(
        "initialize",
        "notifications/initialized",
        "notifications/cancelled",
        "ping",
        "tools/list",
        "tools/call",
        "resources/list",
        "resources/templates/list",
        "resources/read",
        "prompts/list",
        "prompts/get"
    );

    /** Tools registered by the core's McpToolRegistry. A tool missing here is reported as "other". */
    private static final Set<String> KNOWN_TOOLS = setOf(
        "annotate_mutations_byProteinChange",
        "annotate_mutations_byGenomicChange",
        "annotate_mutations_byHGVSg",
        "annotate_mutations_byHGVSc",
        "annotate_copyNumberAlterations",
        "annotate_structuralVariants",
        "annotate_germline_mutations_byGenomicChange",
        "annotate_germline_mutations_byHGVSg",
        "annotate_germline_mutations_byHGVSc",
        "get_guide",
        "info",
        "levels",
        "levels_sensitive",
        "levels_resistance",
        "levels_prognostic",
        "levels_diagnostic",
        "utils_cancerGeneList",
        "utils_allCuratedGenes"
    );

    private final long startNanos = System.nanoTime();
    private String method;
    private String tool;
    private String userId;
    private Outcome outcome = Outcome.INTERNAL_ERROR;

    /** Null names are left out of the report. */
    void message(String rawMethod, String rawTool) {
        method = allowlisted(KNOWN_METHODS, rawMethod);
        tool = allowlisted(KNOWN_TOOLS, rawTool);
    }

    void outcome(Outcome value) {
        outcome = value;
    }

    void complete(int httpStatus) {
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        // Authentication already loaded the user, so this does not query the database.
        swallowFailures(() -> userId = SecurityUtils.getCurrentUserId().map(String::valueOf).orElse(null));
        swallowFailures(this::tagActiveSpan);
        swallowFailures(() -> LOG.info(logLine(httpStatus, durationMs)));
    }

    private void tagActiveSpan() {
        // The Datadog Java agent registers its tracer here. Without the agent this is a no-op span or null.
        Span span = GlobalTracer.get().activeSpan();
        if (span == null) {
            return;
        }
        span.setTag("traffic.protocol", "mcp");
        span.setTag("mcp.outcome", outcome.value);
        if (method != null) {
            span.setTag("mcp.method", method);
        }
        if (tool != null) {
            span.setTag("mcp.tool.name", tool);
        }
        if (userId != null) {
            span.setTag("usr.id", userId);
        }
    }

    private String logLine(int httpStatus, long durationMs) {
        return "event=mcp_request"
            + (method == null ? "" : " method=" + method)
            + (tool == null ? "" : " tool=" + tool)
            + (userId == null ? "" : " user_id=" + userId)
            + " outcome=" + outcome.value
            + " http_status=" + httpStatus
            + " duration_ms=" + durationMs;
    }

    private static void swallowFailures(Runnable report) {
        try {
            report.run();
        } catch (RuntimeException | LinkageError e) {
            // Telemetry must not affect the MCP response.
        }
    }

    private static String allowlisted(Set<String> known, String raw) {
        if (raw == null) {
            return null;
        }
        return known.contains(raw) ? raw : OTHER;
    }

    private static Set<String> setOf(String... values) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
    }
}
