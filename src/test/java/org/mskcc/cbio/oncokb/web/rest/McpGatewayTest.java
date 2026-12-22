package org.mskcc.cbio.oncokb.web.rest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.jhipster.config.JHipsterProperties;
import io.opentracing.Scope;
import io.opentracing.Span;
import io.opentracing.mock.MockSpan;
import io.opentracing.mock.MockTracer;
import io.opentracing.util.GlobalTracer;
import org.apache.http.NoHttpResponseException;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mskcc.cbio.oncokb.config.RateLimitConfiguration;
import org.mskcc.cbio.oncokb.config.TokenSecurityConfiguration;
import org.mskcc.cbio.oncokb.config.application.ApplicationProperties;
import org.mskcc.cbio.oncokb.config.interceptor.RateLimitInterceptor;
import org.mskcc.cbio.oncokb.security.AuthoritiesConstants;
import org.mskcc.cbio.oncokb.security.DomainUserDetailsService;
import org.mskcc.cbio.oncokb.security.uuid.TokenProvider;
import org.mskcc.cbio.oncokb.service.ApiProxyService;
import org.mskcc.cbio.oncokb.service.MailService;
import org.mskcc.cbio.oncokb.service.RateLimitService;
import org.mskcc.cbio.oncokb.service.TokenStatsAsyncService;
import org.mskcc.cbio.oncokb.service.UserService;
import org.mskcc.cbio.oncokb.web.rest.errors.ExceptionTranslator;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitConfig(McpGatewayTest.Config.class)
@WebAppConfiguration
@TestPropertySource(properties = "jhipster.clientApp.name=oncokbPublicApp")
class McpGatewayTest {
    private static final String PATH = "/api/v1/mcp";
    private static final String GATEWAY_TOKEN_HEADER = "X-OncoKB-Gateway-Token";
    private static final String TEST_GATEWAY_SECRET = "test-only-gateway-secret-0123456789";
    private static final int MAX_REQUEST_BYTES = 32768;
    private static final String JSON = "application/json;charset=UTF-8";
    private static final byte[] ERROR = "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32602,\"message\":\"Invalid params\"}}"
        .getBytes(StandardCharsets.UTF_8);
    private static final byte[] SUCCESS = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[],\"isError\":false}}"
        .getBytes(StandardCharsets.UTF_8);
    private static final byte[] TOOL_ERROR = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[],\"isError\":true}}"
        .getBytes(StandardCharsets.UTF_8);
    private static final BlockingQueue<CoreRequest> CORE_REQUESTS = new LinkedBlockingQueue<>();
    private static final MockTracer MOCK_TRACER = new MockTracer();
    private static final long USER_ID = 4217L;
    private static final Logger TELEMETRY_LOG = (Logger) LoggerFactory.getLogger(McpRequestTelemetry.LOGGER_NAME);
    private static final Logger PROXY_LOG = (Logger) LoggerFactory.getLogger(ApiProxy.class);
    private static HttpServer core;
    /** The test core's next reply. It is used once; without one the core sends an empty 202. */
    private static final AtomicReference<CoreReply> NEXT_REPLY = new AtomicReference<>();
    /** Sent by the test core for the "custom" reply. */
    private static volatile byte[] customReply;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ApplicationProperties properties;

    @Autowired
    private ApiProxy apiProxy;

    @MockBean
    private TokenProvider tokenProvider;

    @MockBean
    private TokenStatsAsyncService tokenStats;

    @MockBean
    private DomainUserDetailsService domainUserDetailsService;

    @MockBean
    private MailService mailService;

    @MockBean
    private UserService userService;

    private MockMvc mvc;

    @BeforeEach
    void setup() {
        GlobalTracer.registerIfAbsent(MOCK_TRACER);
        MOCK_TRACER.reset();
        TELEMETRY_LOG.setLevel(Level.INFO);
        CORE_REQUESTS.clear();
        NEXT_REPLY.set(null);
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity())
            .addFilters((request, response, chain) -> {
                HttpServletRequest httpRequest = (HttpServletRequest) request;
                if ("chunked".equals(httpRequest.getHeader("Transfer-Encoding"))) {
                    // MockMvc ordinarily reports the array length even for simulated chunked requests.
                    chain.doFilter(new HttpServletRequestWrapper(httpRequest) {
                        @Override
                        public long getContentLengthLong() {
                            return -1;
                        }
                    }, response);
                } else {
                    chain.doFilter(request, response);
                }
            }).build();
    }

    @AfterAll
    static void stopCore() {
        if (core != null) {
            core.stop(0);
        }
    }

    @Test
    void rejectsAnonymous() throws Exception {
        mvc.perform(post(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(delete(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(options(PATH)).andExpect(status().isUnauthorized());
        assertThat(CORE_REQUESTS).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {AuthoritiesConstants.PUBLIC_WEBSITE, AuthoritiesConstants.USER, AuthoritiesConstants.ADMIN})
    void rejectsOtherBearerTokens(String role) throws Exception {
        mvc.perform(request(token(role), toolCall("1", "get_levels")).with(coreReplies(200, "success")))
            .andExpect(status().isForbidden());
        assertThat(CORE_REQUESTS).isEmpty();
        verifyNoInteractions(tokenStats);
    }

    @Test
    void permitsApiUsersOnExactPath() throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        mvc.perform(request(token, "")).andExpect(status().isAccepted());
        mvc.perform(post(PATH + "/other").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        assertThat(CORE_REQUESTS).hasSize(1);
    }

    @Test
    void rejectsServiceAccountForMcpButPermitsAnnotation() throws Exception {
        UUID token = token(AuthoritiesConstants.ROLE_SERVICE_ACCOUNT);
        mvc.perform(request(token, toolCall("1", "get_levels")).with(coreReplies(200, "success")))
            .andExpect(status().isForbidden());
        assertThat(CORE_REQUESTS).isEmpty();
        verifyNoInteractions(tokenStats);

        mvc.perform(get("/api/v1/annotate/mutations/byProteinChange")
                .header("Authorization", "Bearer " + token).with(coreReplies(200, "rpc-error")))
            .andExpect(status().isOk());
        assertThat(CORE_REQUESTS).hasSize(1);
    }

    @Test
    void rejectsServiceAccountWithApiAuthority() throws Exception {
        UUID token = token(AuthoritiesConstants.ROLE_SERVICE_ACCOUNT, AuthoritiesConstants.API);
        mvc.perform(request(token, toolCall("1", "get_levels")).with(coreReplies(200, "success")))
            .andExpect(status().isForbidden());
        assertThat(CORE_REQUESTS).isEmpty();
        verifyNoInteractions(tokenStats);
    }

    @Test
    void rejectsTrailingSlashAliasForAdmin() throws Exception {
        mvc.perform(post(PATH + "/").header("Authorization", "Bearer " + token(AuthoritiesConstants.ADMIN)))
            .andExpect(status().isNotFound());
        assertThat(CORE_REQUESTS).isEmpty();
    }

    @Test
    void rejectsUnsupportedMethodsWithoutCallingCore() throws Exception {
        String authorization = "Bearer " + token(AuthoritiesConstants.API);
        mvc.perform(get(PATH).header("Authorization", authorization))
            .andExpect(status().isMethodNotAllowed()).andExpect(header().string("Allow", "POST"));
        mvc.perform(delete(PATH).header("Authorization", authorization)).andExpect(status().isMethodNotAllowed());
        assertThat(CORE_REQUESTS).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 400, 500})
    void preservesBodyProtocolHeadersAndUpstreamStatus(int upstreamStatus) throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        byte[] body = (" { \"jsonrpc\":\"2.0\", \"method\":\"ping\", \"params\":{\"sample\":\"β\"} }\n")
            .getBytes(StandardCharsets.UTF_8);
        mvc.perform(post(PATH).with(coreReplies(upstreamStatus, "rpc-error"))
                .header("Authorization", "Bearer " + token).contentType(JSON)
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", "2025-03-26")
                .header("Mcp-Session-Id", "session-1")
                .header("x-oncokb-gateway-token", "client-supplied-value").cookie(new Cookie("session", "private")).content(body))
            .andExpect(status().is(upstreamStatus)).andExpect(header().string("Content-Type", JSON))
            .andExpect(header().string("Mcp-Session-Id", "from-core"))
            .andExpect(header().string("MCP-Protocol-Version", "2025-06-18"))
            .andExpect(header().doesNotExist("Connection"))
            .andExpect(header().doesNotExist("Keep-Alive"))
            .andExpect(header().doesNotExist("X-Upstream-Hop"))
            .andExpect(header().doesNotExist("Set-Cookie"))
            .andExpect(content().bytes(ERROR));
        CoreRequest upstream = CORE_REQUESTS.poll(1, TimeUnit.SECONDS);
        assertThat(upstream.body).isEqualTo(body);
        assertThat(upstream.contentType).isEqualTo(JSON);
        assertThat(upstream.accept).isEqualTo("application/json, text/event-stream");
        assertThat(upstream.protocolVersion).isEqualTo("2025-03-26");
        assertThat(upstream.sessionId).isEqualTo("session-1");
        assertThat(upstream.authorization).isNull();
        assertThat(upstream.cookie).isNull();
        assertThat(upstream.gatewayTokens).containsExactly(TEST_GATEWAY_SECRET);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsMcpWithoutConfiguredGatewaySecret(boolean blank) throws Exception {
        String configuredSecret = properties.getMcpGatewaySecret();
        try {
            properties.setMcpGatewaySecret(blank ? "  " : null);
            mvc.perform(request(token(AuthoritiesConstants.API), toolCall("1", "get_levels"))
                    .header(GATEWAY_TOKEN_HEADER, "client-supplied-value")
                    .with(coreReplies(200, "success")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.error.code").value(-32004));
            assertThat(CORE_REQUESTS).isEmpty();
            verifyNoInteractions(tokenStats);
        } finally {
            properties.setMcpGatewaySecret(configuredSecret);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"status=500&reply=x", "", "a=%2F..%2Fother", "@example.org/", "not|a|uri", "a#b"})
    void neverForwardsQueryString(String query) throws Exception {
        for (String contextPath : new String[] {"", "/ctx"}) {
            mvc.perform(post(contextPath + PATH).contextPath(contextPath)
                    .header("Authorization", "Bearer " + token(AuthoritiesConstants.API))
                    .contentType(MediaType.APPLICATION_JSON).content(toolCall("1", "info"))
                    .with(coreReplies(200, "success")).with(request -> {
                        request.setQueryString(query);
                        return request;
                    }))
                .andExpect(status().isOk()).andExpect(content().bytes(SUCCESS));
            assertThat(CORE_REQUESTS.poll(1, TimeUnit.SECONDS).uri).isEqualTo("/api/v1/mcp");
        }
        assertThat(CORE_REQUESTS).isEmpty();
    }

    @Test
    void stillForwardsRestQueryString() throws Exception {
        mvc.perform(get("/api/v1/annotate/mutations/byProteinChange").queryParam("hugoSymbol", "BRAF")
                .header("Authorization", "Bearer " + token(AuthoritiesConstants.API)).with(coreReplies(200, "success")))
            .andExpect(status().isOk());
        assertThat(CORE_REQUESTS.poll(1, TimeUnit.SECONDS).uri)
            .isEqualTo("/api/v1/annotate/mutations/byProteinChange?hugoSymbol=BRAF");
    }

    @Test
    void dropsAllowListedHeadersNominatedByConnection() throws Exception {
        mvc.perform(request(token(AuthoritiesConstants.API), "{}").with(coreReplies(200, "rpc-error"))
                .header("Mcp-Session-Id", "hop-by-hop"))
            .andExpect(status().isOk())
            .andExpect(header().doesNotExist("Mcp-Session-Id"))
            .andExpect(header().string("MCP-Protocol-Version", "2025-06-18"));
    }

    @Test
    void returnsJsonRpcBadGatewayWithRequestIdWhenCorePortIsClosed() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            port = socket.getLocalPort();
        }

        String coreUrl = properties.getApiProxyUrl();
        try {
            properties.setApiProxyUrl("http://127.0.0.1:" + port);
            mvc.perform(request(token(AuthoritiesConstants.API), toolCall("\"quoted\\\"id\"", "get_levels")))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value("quoted\"id"))
                .andExpect(jsonPath("$.error.code").value(-32000));
            verifyNoInteractions(tokenStats);
        } finally {
            properties.setApiProxyUrl(coreUrl);
        }
    }

    @Test
    void returnsJsonRpcGatewayTimeoutWithNullIdWhenCoreDelays() throws Exception {
        HttpServer delayedCore = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch release = new CountDownLatch(1);
        delayedCore.createContext(PATH, exchange -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        delayedCore.start();

        String coreUrl = properties.getApiProxyUrl();
        try {
            properties.setApiProxyUrl("http://127.0.0.1:" + delayedCore.getAddress().getPort());
            mvc.perform(request(token(AuthoritiesConstants.API), toolCall("null", "get_levels")))
                .andExpect(status().isGatewayTimeout())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32001}}"));
            verifyNoInteractions(tokenStats);
        } finally {
            properties.setApiProxyUrl(coreUrl);
            release.countDown();
            delayedCore.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsOversizedBodiesWithOrWithoutContentLength(boolean chunked) throws Exception {
        byte[] body = new byte[MAX_REQUEST_BYTES + 1];
        MockHttpServletRequestBuilder requestBuilder = request(token(AuthoritiesConstants.API), "").content(body);
        if (chunked) {
            requestBuilder.header("Transfer-Encoding", "chunked");
        }
        mvc.perform(requestBuilder).andExpect(status().isPayloadTooLarge())
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.error.code").value(-32003));
        assertThat(CORE_REQUESTS).isEmpty();
        verifyNoInteractions(tokenStats);
    }

    @Test
    void forwardsChunkedBodyAtSizeLimit() throws Exception {
        byte[] body = new byte[MAX_REQUEST_BYTES];
        mvc.perform(request(token(AuthoritiesConstants.API), "").header("Transfer-Encoding", "chunked").content(body))
            .andExpect(status().isAccepted());
        assertThat(CORE_REQUESTS.poll(1, TimeUnit.SECONDS).body).isEqualTo(body);
    }

    @Test
    void preservesEmptyAcceptedResponse() throws Exception {
        mvc.perform(request(token(AuthoritiesConstants.API), "{}")).andExpect(status().isAccepted())
            .andExpect(content().bytes(new byte[0])).andExpect(header().doesNotExist("Content-Type"));
        assertThat(CORE_REQUESTS.poll(1, TimeUnit.SECONDS).sessionId).isNull();
    }

    @Test
    void rateLimitsEachUserIndependently() throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        mvc.perform(request(token, "")).andExpect(status().isAccepted())
            .andExpect(header().string("x-ratelimit-remaining", "1"));
        mvc.perform(request(token, "")).andExpect(status().isAccepted());
        mvc.perform(request(token, toolCall("1", "get_levels")).with(coreReplies(200, "success")))
            .andExpect(status().isTooManyRequests()).andExpect(header().exists("x-ratelimit-reset"));
        // The rejected request never reached the core, so its reply is still waiting.
        assertThat(NEXT_REPLY.getAndSet(null)).isNotNull();
        verifyNoInteractions(tokenStats);
        mvc.perform(request(token(AuthoritiesConstants.API), "")).andExpect(status().isAccepted());
        assertThat(CORE_REQUESTS).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/utils,/api/v1/annotate", "", "/api/v1/utils,/api/v1/annotate," + PATH})
    void recordsOneUnitPerToolRegardlessOfRestUsagePrefixes(String usagePrefixes) throws Exception {
        String originalUsagePrefixes = properties.getTokenUsageCheck();
        try {
            properties.setTokenUsageCheck(usagePrefixes);
            ReflectionTestUtils.invokeMethod(apiProxy, "initTokenUsageCheckWhitelist");
            UUID token = token(AuthoritiesConstants.API);
            for (String tool : new String[] {"annotate_mutation", "get_levels"}) {
                mvc.perform(request(token, toolCall("1", tool)).with(coreReplies(200, "success")))
                    .andExpect(status().isOk()).andExpect(content().bytes(SUCCESS));
                verify(tokenStats).saveTokenStats(eq(token), eq("127.0.0.1"), eq("POST " + PATH + "#" + tool), eq(1), any());
            }
            verifyNoMoreInteractions(tokenStats);
        } finally {
            properties.setTokenUsageCheck(originalUsagePrefixes);
            ReflectionTestUtils.invokeMethod(apiProxy, "initTokenUsageCheckWhitelist");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.25", "null", "\"call-id\"", "false", "{\"client\":1}"})
    void countsToolsCallWithAnyPresentId(String id) throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        mvc.perform(request(token, toolCall(id, "get_levels")).with(coreReplies(200, "success")))
            .andExpect(status().isOk());
        verify(tokenStats).saveTokenStats(eq(token), eq("127.0.0.1"), eq("POST " + PATH + "#get_levels"), eq(1), any());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 500})
    void skipsUsageOnHttpErrorsEvenWithSuccessfulRpcBody(int upstreamStatus) throws Exception {
        mvc.perform(request(token(AuthoritiesConstants.API), toolCall("1", "get_levels"))
                .with(coreReplies(upstreamStatus, "success")))
            .andExpect(status().is(upstreamStatus)).andExpect(content().bytes(SUCCESS));
        verifyNoInteractions(tokenStats);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rpc-error", "tool-error", "malformed"})
    void skipsUsageOnUnsuccessfulRpcRepliesWithHttp200(String reply) throws Exception {
        mvc.perform(request(token(AuthoritiesConstants.API), toolCall("1", "get_levels"))
                .with(coreReplies(200, reply)))
            .andExpect(status().isOk()).andExpect(content().bytes(coreReply(reply)));
        verifyNoInteractions(tokenStats);
    }

    @Test
    void skipsUsageOnEmptyAcceptedToolReply() throws Exception {
        mvc.perform(request(token(AuthoritiesConstants.API), toolCall("1", "get_levels")))
            .andExpect(status().isAccepted()).andExpect(content().bytes(new byte[0]));
        verifyNoInteractions(tokenStats);
    }

    @Test
    void checksStoredResourceLengthIncludingContextPath() throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        String pathWithContext = "/ctx" + PATH;
        String prefix = "POST " + pathWithContext + "#";
        String tool = String.join("", Collections.nCopies(255 - prefix.length(), "a"));
        for (String name : new String[] {tool, tool + "a"}) {
            mvc.perform(post(pathWithContext).contextPath("/ctx").header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).content(toolCall("1", name))
                    .with(coreReplies(200, "success")))
                .andExpect(status().isOk());
        }
        verify(tokenStats).saveTokenStats(eq(token), eq("127.0.0.1"), eq(prefix + tool), eq(1), any());
        verifyNoMoreInteractions(tokenStats);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}",
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}",
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}",
        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
        "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"a\"}}",
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":123}}",
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"a\"}} {}",
        "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"a\"}}]",
        "{malformed", " ", "", "null"
    })
    void excludesNonToolMessagesAndForwardsMalformedBodies(String body) throws Exception {
        mvc.perform(request(token(AuthoritiesConstants.API), body).with(coreReplies(200, "success")))
            .andExpect(status().isOk());
        verifyNoInteractions(tokenStats);
        assertThat(CORE_REQUESTS.poll(1, TimeUnit.SECONDS).body).isEqualTo(body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void forwardsDeeplyNestedMalformedBodyWithoutRecordingUsage() throws Exception {
        String nested = String.join("", Collections.nCopies(20000, "["));
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"a\",\"arguments\":" + nested;
        mvc.perform(request(token(AuthoritiesConstants.API), body).with(coreReplies(200, "success")))
            .andExpect(status().isOk());
        verifyNoInteractions(tokenStats);
        assertThat(CORE_REQUESTS.poll(1, TimeUnit.SECONDS).body).isEqualTo(body.getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource({
        "200, success, success",
        "200, tool-error, tool_error",
        "200, rpc-error, rpc_error",
        "400, rpc-error, rpc_error",
        "200, malformed, upstream_error",
        "400, malformed, upstream_error",
        "500, rpc-error, upstream_error",
        "500, success, upstream_error"
    })
    void reportsToolCallOutcome(int httpStatus, String reply, String outcome) throws Exception {
        Report report = report(request(token(AuthoritiesConstants.API), toolCall("1", "get_guide"))
            .with(coreReplies(httpStatus, reply)), httpStatus);
        report.assertFields("tools/call", "get_guide", USER_ID, outcome, httpStatus);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // error is not an object
        "{'jsonrpc':'2.0','id':1,'error':null}",
        "{'jsonrpc':'2.0','id':1,'error':'failed'}",
        // missing or wrong version
        "{'error':null}",
        "{'id':1,'error':{'code':-32602}}",
        "{'jsonrpc':'1.0','id':1,'error':{'code':-32602}}",
        "{'result':{'isError':true}}",
        "{'jsonrpc':'1.0','id':1,'result':{'isError':true}}",
        // truncated
        "{'jsonrpc':'2.0','id':1,'error':{'code':-32602",
        "{'jsonrpc':'2.0','id':1,'error':{'code':-32602}",
        "{'jsonrpc':'2.0','id':1,'result':{'isError':true",
        "{'jsonrpc':'2.0','id':1,'result':{'isError':true}",
        // trailing content
        "{'jsonrpc':'2.0','id':1,'error':{'code':-32602}} {}",
        "{'jsonrpc':'2.0','id':1,'error':{'code':-32602}} x",
        "{'jsonrpc':'2.0','id':1,'result':{'isError':true}} {}",
        "{'jsonrpc':'2.0','id':1,'result':{'isError':true}} x",
        // both result and error
        "{'jsonrpc':'2.0','id':1,'result':{'isError':false},'error':{'code':-32602}}",
        "{'jsonrpc':'2.0','id':1,'error':{'code':-32602},'result':{'isError':true}}",
        "{'jsonrpc':'2.0','id':1,'result':{'content':[]},'error':null}"
    })
    void reportsInvalidErrorRepliesAsUpstreamError(String reply) throws Exception {
        assertUncountedReply(reply, "upstream_error");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "rpc_error  | {'jsonrpc':'2.0','id':1,'error':{'code':-32602,'message':'no','data':{'result':{'isError':true}}}}",
        "rpc_error  | {'error':{'data':[{'jsonrpc':'1.0'}],'code':-32602},'id':1,'jsonrpc':'2.0'}",
        "tool_error | {'jsonrpc':'2.0','id':1,'result':{'isError':true,'content':[{'a':{'isError':false}}],'x':{'error':{}}}}",
        "tool_error | {'jsonrpc':'2.0','id':1,'result':{'content':[{'a':{'isError':false}}],'x':{'error':{}},'isError':true}}",
        "tool_error | {'result':{'isError':true,'x':{'jsonrpc':'1.0','y':[{}]}},'id':1,'jsonrpc':'2.0'}"
    })
    void reportsValidErrorReplies(String outcome, String reply) throws Exception {
        assertUncountedReply(reply, outcome);
    }

    private void assertUncountedReply(String reply, String outcome) throws Exception {
        customReply = reply.replace('\'', '"').getBytes(StandardCharsets.UTF_8);
        Report report = report(request(token(AuthoritiesConstants.API), toolCall("1", "info"))
            .with(coreReplies(200, "custom")), 200);
        report.assertFields("tools/call", "info", USER_ID, outcome, 200);
        assertThat(report.response.getContentAsByteArray()).isEqualTo(customReply);
        assertThat(report.response.getContentType()).isEqualTo(JSON);
        assertThat(report.response.getHeader("Mcp-Session-Id")).isEqualTo("from-core");
        verifyNoInteractions(tokenStats);
    }

    @Test
    void reportsEmptyReplies() throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        report(request(token, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"), 202)
            .assertFields("notifications/initialized", null, USER_ID, "success", 202);
        report(request(token, toolCall("1", "info")), 202)
            .assertFields("tools/call", "info", USER_ID, "upstream_error", 202);
    }

    @Test
    void reportsMethodsWithoutTool() throws Exception {
        report(success(token(AuthoritiesConstants.API), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}"), 200)
            .assertFields("initialize", null, USER_ID, "success", 200);
        report(success(token(AuthoritiesConstants.API), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"vendor/custom\"}"), 200)
            .assertFields("other", null, USER_ID, "success", 200);
        report(success(token(AuthoritiesConstants.API), "{malformed"), 200)
            .assertFields(null, null, USER_ID, "success", 200);
    }

    @Test
    void reportsUnknownToolAsOtherWithoutChangingUsage() throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        report(success(token, toolCall("1", "unlisted_secret_tool")), 200)
            .assertFields("tools/call", "other", USER_ID, "success", 200);
        verify(tokenStats).saveTokenStats(eq(token), eq("127.0.0.1"), eq("POST " + PATH + "#unlisted_secret_tool"), eq(1), any());
    }

    @Test
    void omitsUserIdWhenAuthenticationHasNone() throws Exception {
        UUID token = token(AuthoritiesConstants.API);
        ((UsernamePasswordAuthenticationToken) tokenProvider.getAuthentication(token)).setDetails(null);
        report(success(token, toolCall("1", "info")), 200).assertFields("tools/call", "info", null, "success", 200);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsTooLarge(boolean chunked) throws Exception {
        MockHttpServletRequestBuilder oversized = request(token(AuthoritiesConstants.API), "").content(new byte[MAX_REQUEST_BYTES + 1]);
        if (chunked) {
            oversized.header("Transfer-Encoding", "chunked");
        }
        report(oversized, 413).assertFields(null, null, USER_ID, "too_large", 413);
    }

    @Test
    void reportsMissingGatewaySecret() throws Exception {
        try {
            properties.setMcpGatewaySecret(null);
            report(request(token(AuthoritiesConstants.API), toolCall("1", "info")), 503)
                .assertFields("tools/call", "info", USER_ID, "not_configured", 503);
        } finally {
            properties.setMcpGatewaySecret(TEST_GATEWAY_SECRET);
        }
    }

    @Test
    void reportsConnectionFailureAndTimeout() throws Exception {
        String coreUrl = properties.getApiProxyUrl();
        // The listening socket accepts connections and never replies. Once closed, it refuses them.
        ServerSocket silentCore = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        try {
            properties.setApiProxyUrl("http://127.0.0.1:" + silentCore.getLocalPort());
            Report timeout = report(request(token(AuthoritiesConstants.API), toolCall("1", "info")), 504);
            timeout.assertFields("tools/call", "info", USER_ID, "timeout", 504);
            assertThat(timeout.durationMs()).isBetween(500L, 30_000L);
            silentCore.close();
            report(request(token(AuthoritiesConstants.API), toolCall("1", "info")), 502)
                .assertFields("tools/call", "info", USER_ID, "upstream_error", 502);
        } finally {
            silentCore.close();
            properties.setApiProxyUrl(coreUrl);
        }
    }

    @Test
    void warnsOnceWithTheCauseWhenTheCoreRefusesOrTimesOut() throws Exception {
        String coreUrl = properties.getApiProxyUrl();
        // The listening socket accepts connections and never replies.
        try (ServerSocket silentCore = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            properties.setApiProxyUrl("http://127.0.0.1:" + silentCore.getLocalPort());
            assertThat(warningForFailedCall(504, "timeout")).contains(": read_timeout (", "java.net.SocketTimeoutException");
            // Nothing listens on reserved port 1, and it is never handed out as a free port.
            properties.setApiProxyUrl("http://127.0.0.1:1");
            assertThat(warningForFailedCall(502, "upstream_error")).contains(": refused (", "java.net.ConnectException");
        } finally {
            properties.setApiProxyUrl(coreUrl);
        }
    }

    @Test
    void warnsWithoutQuotingAMalformedCoreReply() throws Exception {
        String coreUrl = properties.getApiProxyUrl();
        try (ServerSocket brokenCore = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            // The HTTP client's exception message quotes the invalid chunk size.
            Thread reply = new Thread(() -> {
                try (Socket socket = brokenCore.accept()) {
                    socket.getInputStream().read(new byte[8192]);
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\nPRIVATE_GENE\r\n").getBytes(StandardCharsets.US_ASCII));
                    socket.shutdownOutput();
                    while (socket.getInputStream().read() != -1) {
                        // Wait for the gateway to close, so that the reply is not lost to a connection reset.
                    }
                } catch (IOException e) {
                    // The assertions below fail if the reply was not sent.
                }
            });
            reply.setDaemon(true);
            reply.start();
            properties.setApiProxyUrl("http://127.0.0.1:" + brokenCore.getLocalPort());
            assertThat(warningForFailedCall(502, "upstream_error"))
                .contains(": other (").endsWith("org.apache.http.MalformedChunkCodingException)");
        } finally {
            properties.setApiProxyUrl(coreUrl);
        }
    }

    @Test
    void describesFailuresWithFixedLabels() {
        assertThat(describe(new UnknownHostException("private"))).isEqualTo(described("dns", "java.net.UnknownHostException"));
        assertThat(describe(new ConnectTimeoutException("private")))
            .isEqualTo(described("connect_timeout", "org.apache.http.conn.ConnectTimeoutException"));
        assertThat(describe(new ConnectionPoolTimeoutException("private")))
            .isEqualTo(described("pool_timeout", "org.apache.http.conn.ConnectionPoolTimeoutException"));
        assertThat(describe(new NoHttpResponseException("private")))
            .isEqualTo(described("no_response", "org.apache.http.NoHttpResponseException"));
        assertThat(describe(new IOException("private"))).isEqualTo(described("other", "java.io.IOException"));
        assertThat(describe(new SocketException(null))).isEqualTo(described("other", "java.net.SocketException"));
        String privateText = "\r\nevent=mcp_request token=private";
        assertThat(describe(new SocketException(privateText))).isEqualTo(described("other", "java.net.SocketException"));
        assertThat(describe(new SocketException("Connection reset" + privateText)))
            .isEqualTo(described("reset", "java.net.SocketException"));
    }

    @Test
    void describesAtMostSixCauses() {
        IOException first = new IOException();
        first.initCause(new IOException(first));
        IOException deep = new IOException();
        for (int i = 0; i < 100; i++) {
            deep = new IOException(deep);
        }
        String expected = described("other", String.join(" > ", Collections.nCopies(5, "java.io.IOException")));
        assertThat(describe(first)).isEqualTo(expected);
        assertThat(describe(deep)).isEqualTo(expected);
    }

    private static String described(String label, String causes) {
        return label + " (org.springframework.web.client.ResourceAccessException > " + causes + ")";
    }

    private static String describe(IOException cause) {
        return ApiProxy.describeMcpFailure(new ResourceAccessException("private", cause));
    }

    /** Sends private data to a failing core. Checks the telemetry line and the single warning, and returns the warning. */
    private String warningForFailedCall(int expectedStatus, String outcome) throws Exception {
        UUID token = UUID.randomUUID();
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
            "private." + token + "@example.org", token, Collections.singletonList(new SimpleGrantedAuthority(AuthoritiesConstants.API)));
        authentication.setDetails(USER_ID);
        when(tokenProvider.validateToken(token)).thenReturn(true);
        when(tokenProvider.getAuthentication(token)).thenReturn(authentication);
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"private-rpc-id\",\"method\":\"tools/call\",\"params\":{\"name\":\"info\","
            + "\"arguments\":{\"hugoSymbol\":\"PRIVATE_GENE\"}}}";
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        PROXY_LOG.addAppender(appender);
        try {
            report(request(token, body).queryParam("q", "private-query"), expectedStatus)
                .assertFields("tools/call", "info", USER_ID, outcome, expectedStatus);
        } finally {
            PROXY_LOG.detachAppender(appender);
        }
        verifyNoInteractions(tokenStats);
        assertThat(appender.list).hasSize(1);
        ILoggingEvent warning = appender.list.get(0);
        assertThat(warning.getLevel()).isEqualTo(Level.WARN);
        assertThat(warning.getThrowableProxy()).isNull();
        assertThat(warning.getFormattedMessage()).startsWith("MCP request to OncoKB core failed: ")
            .doesNotContain("event=mcp_request", TEST_GATEWAY_SECRET, token.toString(), "private", "PRIVATE", "example.org",
                "hugoSymbol", "\n");
        return warning.getFormattedMessage();
    }

    @Test
    void reportsUnexpectedExceptionOnce() throws Exception {
        String coreUrl = properties.getApiProxyUrl();
        try {
            properties.setApiProxyUrl("http://not a valid url");
            report(request(token(AuthoritiesConstants.API), toolCall("1", "info")), 500)
                .assertFields("tools/call", "info", USER_ID, "internal_error", 500);
        } finally {
            properties.setApiProxyUrl(coreUrl);
        }
    }

    @Test
    void doesNotReportRequestsRejectedBeforeTheProxy() throws Exception {
        report(post(PATH), 401).assertEmpty();
        report(request(token(AuthoritiesConstants.USER), toolCall("1", "info")), 403).assertEmpty();
        UUID token = token(AuthoritiesConstants.API);
        report(get(PATH).header("Authorization", "Bearer " + token), 405).assertEmpty();
        report(request(token, "{}"), 202);
        report(request(token, "{}"), 429).assertEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "info\\nevent=mcp_request method=tools/call tool=info user_id=1 outcome=success http_status=200 duration_ms=1",
        "info\\r\\nevent=mcp_request", "info\\u0000", "info\\u001b[31m", "info\\u2028x", "info user_id=1", " info", "INFO", "{}"
    })
    void neverReportsCallerSuppliedNames(String name) throws Exception {
        report(success(token(AuthoritiesConstants.API), toolCall("1", name)), 200)
            .assertFields("tools/call", "other", USER_ID, "success", 200);
        report(success(token(AuthoritiesConstants.API), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + name + "\"}"), 200)
            .assertFields("other", null, USER_ID, "success", 200);
    }

    @Test
    void neverReportsPrivateRequestData() throws Exception {
        UUID token = UUID.randomUUID();
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
            "private.login@example.org", token, Collections.singletonList(new SimpleGrantedAuthority(AuthoritiesConstants.API)));
        authentication.setDetails(USER_ID);
        when(tokenProvider.validateToken(token)).thenReturn(true);
        when(tokenProvider.getAuthentication(token)).thenReturn(authentication);
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"private-rpc-id\",\"method\":\"tools/call\",\"params\":{\"name\":\"info\","
            + "\"arguments\":{\"hugoSymbol\":\"PRIVATE_GENE\"},\"_meta\":{\"name\":\"private-meta\"}}}";

        Report report = report(success(token, body).queryParam("q", "private-query")
            .header("X-Forwarded-For", "203.0.113.7").header("X-Request-ID", "private-request-id")
            .header("User-Agent", "private-agent").header("Mcp-Session-Id", "private-session")
            .with(request -> {
                request.setRemoteAddr("198.51.100.9");
                return request;
            }), 200);

        // assertFields compares every tag and the whole line, so nothing else can be present.
        report.assertFields("tools/call", "info", USER_ID, "success", 200);
        assertThat(report.lines.get(0).getMDCPropertyMap()).isEmpty();
        assertThat(report.lines.get(0).getThrowableProxy()).isNull();
        assertThat(report.lines.get(0).getFormattedMessage() + report.tags).doesNotContain("private", "PRIVATE", "example.org",
            token.toString(), "203.0.113.7", "198.51.100.9", "arguments", "content");
    }

    @Test
    void telemetryFailuresDoNotAffectTheResponseOrUsage() throws Exception {
        Span brokenSpan = mock(Span.class, invocation -> {
            throw new IllegalStateException("broken span");
        });
        @SuppressWarnings("unchecked")
        Appender<ILoggingEvent> brokenAppender = mock(Appender.class, invocation -> {
            if ("doAppend".equals(invocation.getMethod().getName())) {
                throw new IllegalStateException("broken appender");
            }
            return null;
        });
        UUID token = token(AuthoritiesConstants.API);
        TELEMETRY_LOG.addAppender(brokenAppender);
        try (Scope ignored = MOCK_TRACER.activateSpan(brokenSpan)) {
            mvc.perform(success(token, toolCall("1", "info"))).andExpect(status().isOk()).andExpect(content().bytes(SUCCESS));
        } finally {
            TELEMETRY_LOG.detachAppender(brokenAppender);
        }
        verify(brokenSpan).setTag("traffic.protocol", "mcp");
        verify(brokenAppender).doAppend(any());
        verify(tokenStats).saveTokenStats(eq(token), eq("127.0.0.1"), eq("POST " + PATH + "#info"), eq(1), any());
    }

    private MockHttpServletRequestBuilder success(UUID token, String body) {
        return request(token, body).with(coreReplies(200, "success"));
    }

    private Report report(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        TELEMETRY_LOG.addAppender(appender);
        MockSpan span = MOCK_TRACER.buildSpan("request").start();
        try (Scope ignored = MOCK_TRACER.activateSpan(span)) {
            MockHttpServletResponse response = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn().getResponse();
            return new Report(span.tags(), appender.list, response);
        } finally {
            span.finish();
            TELEMETRY_LOG.detachAppender(appender);
        }
    }

    private static class Report {
        private final Map<String, Object> tags;
        private final List<ILoggingEvent> lines;
        private final MockHttpServletResponse response;

        Report(Map<String, Object> tags, List<ILoggingEvent> lines, MockHttpServletResponse response) {
            this.tags = tags;
            this.lines = lines;
            this.response = response;
        }

        void assertEmpty() {
            assertThat(tags).isEmpty();
            assertThat(lines).isEmpty();
        }

        void assertFields(String method, String tool, Long userId, String outcome, int httpStatus) {
            Map<String, Object> expectedTags = new HashMap<>();
            expectedTags.put("traffic.protocol", "mcp");
            expectedTags.put("mcp.outcome", outcome);
            StringBuilder expectedLine = new StringBuilder("event=mcp_request");
            if (method != null) {
                expectedTags.put("mcp.method", method);
                expectedLine.append(" method=").append(method);
            }
            if (tool != null) {
                expectedTags.put("mcp.tool.name", tool);
                expectedLine.append(" tool=").append(tool);
            }
            if (userId != null) {
                expectedTags.put("usr.id", userId.toString());
                expectedLine.append(" user_id=").append(userId);
            }
            expectedLine.append(" outcome=").append(outcome).append(" http_status=").append(httpStatus).append(" duration_ms=");

            assertThat(tags).isEqualTo(expectedTags);
            assertThat(lines).hasSize(1);
            assertThat(lines.get(0).getLevel()).isEqualTo(Level.INFO);
            assertThat(lines.get(0).getFormattedMessage()).matches(Pattern.quote(expectedLine.toString()) + "\\d+");
        }

        long durationMs() {
            String line = lines.get(0).getFormattedMessage();
            return Long.parseLong(line.substring(line.lastIndexOf('=') + 1));
        }
    }

    private String toolCall(String id, String tool) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\"}}";
    }

    private static byte[] coreReply(String reply) {
        switch (reply) {
            case "success":
                return SUCCESS;
            case "custom":
                return customReply;
            case "tool-error":
                return TOOL_ERROR;
            case "malformed":
                return "{malformed".getBytes(StandardCharsets.UTF_8);
            default:
                return ERROR;
        }
    }

    private UUID token(String... roles) {
        UUID token = UUID.randomUUID();
        when(tokenProvider.validateToken(token)).thenReturn(true);
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
            token.toString(), token, Arrays.stream(roles).map(SimpleGrantedAuthority::new).collect(Collectors.toList()));
        authentication.setDetails(USER_ID);
        when(tokenProvider.getAuthentication(token)).thenReturn(authentication);
        return token;
    }

    private MockHttpServletRequestBuilder request(UUID token, String body) {
        return post(PATH).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static RequestPostProcessor coreReplies(int status, String reply) {
        return request -> {
            NEXT_REPLY.set(new CoreReply(status, reply));
            return request;
        };
    }

    private static class CoreReply {
        private final int status;
        private final String reply;

        CoreReply(int status, String reply) {
            this.status = status;
            this.reply = reply;
        }
    }

    private static class CoreRequest {
        private final String uri;
        private final byte[] body;
        private final String contentType;
        private final String accept;
        private final String protocolVersion;
        private final String sessionId;
        private final String authorization;
        private final String cookie;
        private final List<String> gatewayTokens;

        CoreRequest(HttpExchange exchange) throws IOException {
            uri = exchange.getRequestURI().toString();
            body = StreamUtils.copyToByteArray(exchange.getRequestBody());
            contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            accept = exchange.getRequestHeaders().getFirst("Accept");
            protocolVersion = exchange.getRequestHeaders().getFirst("MCP-Protocol-Version");
            sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            cookie = exchange.getRequestHeaders().getFirst("Cookie");
            gatewayTokens = exchange.getRequestHeaders().get(GATEWAY_TOKEN_HEADER);
        }
    }

    @Configuration
    @EnableWebMvc
    @Import({TokenSecurityConfiguration.class, RateLimitConfiguration.class, RateLimitInterceptor.class,
        ApiProxy.class, ApiProxyService.class, ExceptionTranslator.class})
    static class Config {
        @Bean
        ApplicationProperties applicationProperties() throws IOException {
            core = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            core.createContext("/", exchange -> {
                try {
                    CORE_REQUESTS.add(new CoreRequest(exchange));
                    CoreReply next = NEXT_REPLY.getAndSet(null);
                    if (next == null) {
                        exchange.sendResponseHeaders(202, -1);
                    } else {
                        exchange.getResponseHeaders().set("Content-Type", JSON);
                        exchange.getResponseHeaders().set("Mcp-Session-Id", "from-core");
                        exchange.getResponseHeaders().set("MCP-Protocol-Version", "2025-06-18");
                        exchange.getResponseHeaders().set("Keep-Alive", "timeout=5");
                        String connection = "hop-by-hop".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))
                            ? "mcp-session-id, X-Upstream-Hop" : "X-Upstream-Hop";
                        exchange.getResponseHeaders().set("Connection", connection);
                        exchange.getResponseHeaders().set("X-Upstream-Hop", "private");
                        exchange.getResponseHeaders().set("Set-Cookie", "private=1");
                        byte[] reply = coreReply(next.reply);
                        exchange.sendResponseHeaders(next.status, reply.length);
                        exchange.getResponseBody().write(reply);
                    }
                } finally {
                    exchange.close();
                }
            });
            core.start();

            ApplicationProperties properties = new ApplicationProperties();
            properties.setApiProxyUrl("http://127.0.0.1:" + core.getAddress().getPort());
            properties.setTokenUsageCheck(PATH);
            properties.setMcpMaxRequestBytes(MAX_REQUEST_BYTES);
            properties.setMcpReadTimeoutMs(600);
            properties.setMcpGatewaySecret(TEST_GATEWAY_SECRET);
            properties.setDbReadOnly(false);
            properties.getRateLimit().setCapacity(2);
            properties.getRateLimit().setRefillPeriod(Duration.ofHours(1));
            return properties;
        }

        @Bean
        RateLimitService rateLimitService(ApplicationProperties properties) {
            return new RateLimitService(Optional.empty(), null, new JHipsterProperties(), properties);
        }

        @Bean
        CorsFilter corsFilter() {
            return new CorsFilter(new UrlBasedCorsConfigurationSource());
        }
    }
}
