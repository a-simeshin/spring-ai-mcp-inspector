/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.inspector.mcp.core.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

import io.inspector.mcp.core.proxy.ProxyConnectionBudgets;
import io.inspector.mcp.core.timeline.McpTrafficRecorder;

/**
 * Configuration properties for the Spring AI MCP Inspector.
 *
 * <p>
 * Bound to the {@code spring.ai.mcp.inspector} prefix.
 *
 * <h2>Note on {@code path} resolution in annotations</h2>
 *
 * <p>
 * The {@code path} property feeds two kinds of consumers:
 *
 * <ul>
 * <li>Programmatic mount points (resource handlers, filter URL patterns, CORS mappings,
 * the reactive {@code RouterFunction}) read it directly via {@link #getPath()} /
 * {@link #getProxyPath()} at bean-construction time.</li>
 * <li>Spring-MVC {@code @RequestMapping} / {@code @GetMapping} annotations use SpEL
 * placeholders of the form {@code "${spring.ai.mcp.inspector.path}/api"}. Spring resolves
 * these placeholders against the {@code Environment} at handler-mapping registration
 * time, <strong>not</strong> against the bound {@code McpInspectorProperties} bean.</li>
 * </ul>
 *
 * <p>
 * Practical consequence for tests: setting the property via {@code @TestPropertySource}
 * or {@code @SpringBootTest(properties=...)} works, but {@code @DynamicPropertySource}
 * registers too late for {@code @RequestMapping} placeholders to pick up the override.
 *
 * @author Artem Simeshin
 */
@ConfigurationProperties(prefix = "spring.ai.mcp.inspector")
public class McpInspectorProperties {

	/** Whether the inspector is enabled. Defaults to {@code true}. */
	private boolean enabled = true;

	/**
	 * Base path where the inspector UI / API is mounted. Must start with {@code /} and
	 * must not end with a trailing slash. The companion proxy backend is mounted under
	 * {@link #getProxyPath()} (derived as {@code path + "-api"}).
	 */
	private String path = "/mcp-inspector";

	/**
	 * Whether bearer-token auth on the inspector API is enabled. Defaults to
	 * {@code true}.
	 */
	private boolean authEnabled = true;

	/**
	 * Static auth token. When {@code null} or empty, the inspector lazily generates a
	 * 32-byte hex token on first access (see InspectorAuthTokenProvider).
	 */
	private String authToken;

	/** Origins allowed by the inspector CORS / origin-check filter. Empty by default. */
	private List<String> allowedOrigins = new ArrayList<>();

	/** Tunable timeouts for the proxy backend and server→UI request bridge. */
	@NestedConfigurationProperty
	private Timeouts timeouts = new Timeouts();

	/** Context-shutdown behaviour. */
	@NestedConfigurationProperty
	private Shutdown shutdown = new Shutdown();

	/** Timeline configuration. */
	@NestedConfigurationProperty
	private Timeline timeline = new Timeline();

	/**
	 * Proxy relay behaviour. Bound under {@code spring.ai.mcp.inspector.proxy}.
	 */
	private Proxy proxy = new Proxy();

	/**
	 * Whether upstream liveness probing is enabled for proxied sessions (any transport).
	 * Defaults to {@code true}.
	 */
	private boolean upstreamLivenessProbeEnabled = true;

	public boolean isEnabled() {
		return this.enabled;
	}

	public void setEnabled(final boolean enabled) {
		this.enabled = enabled;
	}

	public String getPath() {
		return this.path;
	}

	public void setPath(final String path) {
		if (path == null || path.isBlank()) {
			throw new IllegalArgumentException("spring.ai.mcp.inspector.path must not be blank");
		}
		if (!path.startsWith("/")) {
			throw new IllegalArgumentException("spring.ai.mcp.inspector.path must start with '/': " + path);
		}
		if (path.length() > 1 && path.endsWith("/")) {
			throw new IllegalArgumentException("spring.ai.mcp.inspector.path must not end with '/': " + path);
		}
		this.path = path;
	}

	/**
	 * Returns the path prefix the proxy backend is mounted under. Derived as
	 * {@code path + "-api"} — e.g. when {@code path == "/mcp-inspector"} this returns
	 * {@code "/mcp-inspector-api"}.
	 * @return the proxy path (never {@code null})
	 */
	public String getProxyPath() {
		return this.path + "-api";
	}

	public boolean isAuthEnabled() {
		return this.authEnabled;
	}

	public void setAuthEnabled(final boolean authEnabled) {
		this.authEnabled = authEnabled;
	}

	public String getAuthToken() {
		return this.authToken;
	}

	public void setAuthToken(final String authToken) {
		this.authToken = authToken;
	}

	public List<String> getAllowedOrigins() {
		return this.allowedOrigins;
	}

	public void setAllowedOrigins(final List<String> allowedOrigins) {
		this.allowedOrigins = (allowedOrigins != null) ? allowedOrigins : new ArrayList<>();
	}

	/**
	 * Returns the Ant-style URL patterns covering every mount point the inspector claims
	 * — the UI/API base path, the proxy backend, and the two fixed OAuth callback routes.
	 *
	 * <p>
	 * Intended to be handed to a host application's Spring Security configuration so the
	 * inspector can be authorized (or exempted from CSRF) as a single unit, without the
	 * host having to restate paths that move with {@link #getPath()}.
	 *
	 * <p>
	 * This is <strong>not</strong> a configuration property: the name deliberately omits
	 * the {@code get} prefix so Boot's JavaBean binder does not expose it under
	 * {@code spring.ai.mcp.inspector.security-path-patterns}.
	 * @return an immutable list of Ant patterns (never {@code null} or empty)
	 */
	public List<String> securityPathPatterns() {
		return List.of(this.path + "/**", getProxyPath() + "/**", "/oauth/callback", "/oauth/callback/debug");
	}

	public Timeouts getTimeouts() {
		return this.timeouts;
	}

	public void setTimeouts(final Timeouts timeouts) {
		this.timeouts = (timeouts != null) ? timeouts : new Timeouts();
	}

	public Shutdown getShutdown() {
		return this.shutdown;
	}

	public void setShutdown(final Shutdown shutdown) {
		this.shutdown = (shutdown != null) ? shutdown : new Shutdown();
	}

	public Timeline getTimeline() {
		return this.timeline;
	}

	public void setTimeline(final Timeline timeline) {
		this.timeline = (timeline != null) ? timeline : new Timeline();
	}

	public Proxy getProxy() {
		return this.proxy;
	}

	public void setProxy(final Proxy proxy) {
		this.proxy = (proxy != null) ? proxy : new Proxy();
	}

	public boolean isUpstreamLivenessProbeEnabled() {
		return this.upstreamLivenessProbeEnabled;
	}

	public void setUpstreamLivenessProbeEnabled(final boolean upstreamLivenessProbeEnabled) {
		this.upstreamLivenessProbeEnabled = upstreamLivenessProbeEnabled;
	}

	/**
	 * Context-shutdown behaviour. Bound under {@code spring.ai.mcp.inspector.shutdown}.
	 */
	public static class Shutdown {

		/**
		 * Whether to close the host application's MCP server transport provider on
		 * {@code ContextClosedEvent} instead of leaving it to bean destruction.
		 *
		 * <p>
		 * Defaults to {@code true}. A live MCP session pins an inbound request open, and
		 * spring-ai releases it only during bean destruction — after Boot's graceful
		 * shutdown phase has already waited out
		 * {@code spring.lifecycle.timeout-per-shutdown-phase} in full. Closing it first
		 * removes that wait.
		 *
		 * <p>
		 * The cost of {@code true}: an MCP tool call still streaming its response when
		 * shutdown starts is cut short, where today it would get the graceful window. Set
		 * this to {@code false} to keep the old behaviour.
		 */
		private boolean closeMcpServerTransports = true;

		public boolean isCloseMcpServerTransports() {
			return this.closeMcpServerTransports;
		}

		public void setCloseMcpServerTransports(final boolean closeMcpServerTransports) {
			this.closeMcpServerTransports = closeMcpServerTransports;
		}

	}

	/**
	 * Proxy relay tuning. Bound under {@code spring.ai.mcp.inspector.proxy}.
	 */
	public static class Proxy {

		/**
		 * How many spare keep-alive connections the proxy opens to the upstream at
		 * session open, using concurrent JSON-RPC pings, before the handshake gate
		 * releases the browser's frames. {@code 0} disables the warm-up.
		 *
		 * <p>
		 * Defaults to {@code 10}. Measured on issue #325: on a WebFlux MCP server a
		 * synchronous tool blocks its event loop for the tool's whole duration, and the
		 * server's TCP acceptor shares those loops, so upstream POST connects arriving
		 * after the first tool started are accepted only as loops free up, one accept
		 * wave per tool duration. Frames trickled that way then ride one keep-alive
		 * connection, pinning the burst to a single event loop (the strictly serial
		 * ladder the concurrent-call IT caught). Ten 2-second calls measured 8.2s locally
		 * and 14-20s on a two-core runner; warming connections ahead of the burst lets
		 * every call reuse a loop-spread pooled connection with no new accepts and drops
		 * the same burst to about 6s. The count should cover the typical parallel tool
		 * fan-out of one browser session.
		 */
		private int upstreamWarmConnections = 10;

		public int getUpstreamWarmConnections() {
			return this.upstreamWarmConnections;
		}

		public void setUpstreamWarmConnections(final int upstreamWarmConnections) {
			this.upstreamWarmConnections = upstreamWarmConnections;
		}

	}

	/**
	 * Tunable timeouts for the proxy backend. All values accept Spring's relaxed
	 * {@link Duration} syntax — e.g. {@code 30s}, {@code 2m}, {@code 500ms} — and fall
	 * back to upstream-compatible defaults when unset.
	 *
	 * <p>
	 * Bound under {@code spring.ai.mcp.inspector.timeouts}.
	 */
	public static class Timeouts {

		/**
		 * Interval between upstream liveness probes for proxied sessions. Default 10s.
		 */
		private Duration upstreamProbeInterval = Duration.ofSeconds(10);

		/**
		 * How long a probe answer stays filtered from the browser stream. Default 5s.
		 */
		private Duration upstreamProbeTimeout = Duration.ofSeconds(5);

		/**
		 * How long a proxied session may relay no traffic in either direction before the
		 * first probe is sent. Default 15s.
		 */
		private Duration upstreamProbeIdleThreshold = Duration.ofSeconds(15);

		/**
		 * Inactivity budget for a proxied SSE / streamable-HTTP browser session (servlet
		 * stack only; the reactive stack keeps the stream open for the lifetime of its
		 * publisher). Generous because MCP servers may idle for minutes. Default 30m.
		 */
		private Duration sseSession = Duration.ofMinutes(30);

		/**
		 * Per-request wall-clock budget for awaiting the matching JSON-RPC response from
		 * an upstream streamable-HTTP server before returning {@code 504}. Default 30s.
		 */
		private Duration streamableRequest = Duration.ofSeconds(30);

		/**
		 * Wall-clock budget for a single outbound SSE transport call (the handshake
		 * {@code GET} response and the acceptance of a message {@code POST}). The SDK
		 * never times out a silent upstream on its own, so without this a relayed frame
		 * to a dead-but-connected server would pin the browser stream open until the
		 * session timeout. Default 10s.
		 */
		private Duration sseRequest = Duration.ofSeconds(10);

		/** Connect timeout for the outbound {@code /fetch} HTTP client. Default 10s. */
		private Duration fetchConnect = Duration.ofSeconds(10);

		/** Per-request timeout for outbound {@code /fetch} calls. Default 30s. */
		private Duration fetchRequest = Duration.ofSeconds(30);

		/**
		 * How long a server→UI request (sampling / elicitation / roots) waits for the
		 * browser to answer before the proxied tool call fails. Default 120s.
		 */
		private Duration serverRequest = Duration.ofSeconds(120);

		/**
		 * Inactivity budget after which the session reaper evicts a proxy session that
		 * has seen no traffic. Sessions whose upstream transport has already terminated
		 * are reaped immediately regardless of this value. Default 30m, matching
		 * {@link #sseSession}.
		 */
		private Duration sessionReaper = Duration.ofMinutes(30);

		/**
		 * Wall-clock budget for the SSE preflight probe the proxy sends before the real
		 * SSE handshake connect. Generous servers that take a moment to answer the probe
		 * still connect; only a probe that never answers fails. Default 10s.
		 */
		private Duration ssePreflight = Duration.ofSeconds(10);

		/**
		 * Per-phase budget applied to the proxy session bring-up: the
		 * {@link io.inspector.mcp.core.proxy.McpProxy} start and the first JSON-RPC
		 * {@code initialize} handshake. Default 30s, matching upstream
		 * {@code modelcontextprotocol/inspector} PR #2362.
		 *
		 * <p>
		 * The two phase timers start nearly together ({@code start} is subscribed
		 * asynchronously), so the phases can overlap; the budget is not a shared total
		 * deadline. Overridable per connect attempt via the {@code connectionTimeout}
		 * query parameter (whole seconds, 1..600) on the proxy endpoints.
		 *
		 * <p>
		 * For a new streamable session this budget, not {@link #streamableRequest},
		 * bounds the wait for the first POST (the {@code initialize} handshake);
		 * {@code streamableRequest} keeps bounding the later frames of an existing
		 * session. Configured values are range-checked like the parameter: a null or
		 * non-positive duration, or one above the shared 600 s cap, is rejected when
		 * bound.
		 */
		private Duration connection = Duration.ofSeconds(30);

		public Duration getSseSession() {
			return this.sseSession;
		}

		public void setSseSession(final Duration sseSession) {
			this.sseSession = sseSession;
		}

		public Duration getStreamableRequest() {
			return this.streamableRequest;
		}

		public void setStreamableRequest(final Duration streamableRequest) {
			this.streamableRequest = streamableRequest;
		}

		public Duration getSseRequest() {
			return this.sseRequest;
		}

		public void setSseRequest(final Duration sseRequest) {
			this.sseRequest = sseRequest;
		}

		public Duration getFetchConnect() {
			return this.fetchConnect;
		}

		public void setFetchConnect(final Duration fetchConnect) {
			this.fetchConnect = fetchConnect;
		}

		public Duration getFetchRequest() {
			return this.fetchRequest;
		}

		public void setFetchRequest(final Duration fetchRequest) {
			this.fetchRequest = fetchRequest;
		}

		public Duration getServerRequest() {
			return this.serverRequest;
		}

		public void setServerRequest(final Duration serverRequest) {
			this.serverRequest = serverRequest;
		}

		public Duration getSessionReaper() {
			return this.sessionReaper;
		}

		public void setSessionReaper(final Duration sessionReaper) {
			this.sessionReaper = sessionReaper;
		}

		public Duration getSsePreflight() {
			return this.ssePreflight;
		}

		public void setSsePreflight(final Duration ssePreflight) {
			this.ssePreflight = ssePreflight;
		}

		public Duration getConnection() {
			return this.connection;
		}

		public void setConnection(final Duration connection) {
			if (connection == null || connection.isNegative() || connection.isZero()
					|| connection.compareTo(Duration.ofSeconds(ProxyConnectionBudgets.MAX_SECONDS)) > 0) {
				throw new IllegalArgumentException("timeouts.connection must be a positive duration of at most "
						+ ProxyConnectionBudgets.MAX_SECONDS + " seconds, got " + connection);
			}
			this.connection = connection;
		}

		public Duration getUpstreamProbeInterval() {
			return this.upstreamProbeInterval;
		}

		public void setUpstreamProbeInterval(final Duration upstreamProbeInterval) {
			this.upstreamProbeInterval = upstreamProbeInterval;
		}

		public Duration getUpstreamProbeTimeout() {
			return this.upstreamProbeTimeout;
		}

		public void setUpstreamProbeTimeout(final Duration upstreamProbeTimeout) {
			this.upstreamProbeTimeout = upstreamProbeTimeout;
		}

		public Duration getUpstreamProbeIdleThreshold() {
			return this.upstreamProbeIdleThreshold;
		}

		public void setUpstreamProbeIdleThreshold(final Duration upstreamProbeIdleThreshold) {
			this.upstreamProbeIdleThreshold = upstreamProbeIdleThreshold;
		}

	}

	/**
	 * Timeline/event-recording configuration. Bound under
	 * {@code spring.ai.mcp.inspector.timeline}.
	 */
	public static class Timeline {

		/**
		 * Whether the timeline feature is enabled overall. Defaults to {@code false}
		 * (opt-in).
		 */
		private boolean enabled = false;

		/**
		 * Whether in-JVM MCP traffic recording is enabled. When {@code true} (the
		 * default), a {@code McpTrafficRecorder} bean exists and the proxy captures every
		 * JSON-RPC request, response, notification, and stream event into the
		 * {@code TimelineService}. Set to {@code false} to skip creating and wiring the
		 * recorder entirely; only has an effect while {@link #enabled} is {@code true}.
		 */
		private boolean trafficEnabled = true;

		/**
		 * Whether client-side MCP traffic capture is enabled. When true, a
		 * McpClientTrafficRecorder bean, a ClientConnectionRegistry bean and a
		 * RecordingTransportPostProcessor are created, wrapping every
		 * NamedClientMcpTransport bean with a recording decorator that captures outgoing
		 * client traffic into the timeline. Defaults to false (opt-in). Only has an
		 * effect while enabled is true.
		 */
		private boolean clientCaptureEnabled = false;

		/**
		 * Whether Logback appender bridge is enabled. Defaults to {@code true} when
		 * {@link #enabled} is {@code true}.
		 */
		private boolean logsEnabled = true;

		/**
		 * Whether System.err/out capture is enabled. Defaults to {@code true} when
		 * {@link #enabled} is {@code true}.
		 */
		private boolean stdioCaptureEnabled = true;

		/**
		 * Maximum number of timeline events to retain in the ring buffer. Default
		 * {@code 1000}.
		 */
		private int capacity = 1000;

		/**
		 * Maximum kept body prefix of a recorded frame in UTF-8 bytes
		 * ({@code spring.ai.mcp.inspector.timeline.max-body-bytes}). Oversized frames are
		 * stored truncated: a character-boundary prefix of at most this size plus a
		 * truncation marker (the marker lives outside the cap), and the event carries the
		 * original byte count. Small classification members (method, tool name, request
		 * states, result flags, error members) are preserved separately, each capped at
		 * 1024 bytes. Default {@code 65536} (64 KiB). Values {@code <= 0} fall back to
		 * the default with a warning.
		 */
		private long maxBodyBytes = McpTrafficRecorder.DEFAULT_MAX_BODY_BYTES;

		/**
		 * Queue size for the async Logback appender. Default {@code 1024}.
		 */
		private int appenderQueueSize = 1024;

		/**
		 * Whether to discard events when the async appender queue is full ({@code true})
		 * or block the calling thread ({@code false}). Default {@code true}.
		 */
		private boolean appenderDiscardingPolicy = true;

		/**
		 * The exception-leak detector. When enabled (the default), the timeline query
		 * endpoints annotate error tool results with a {@code _leak} marker when the
		 * error text matches a windowed application-log exception (issue #251).
		 */
		private LeakDetector leakDetector = new LeakDetector();

		public boolean isEnabled() {
			return this.enabled;
		}

		public void setEnabled(final boolean enabled) {
			this.enabled = enabled;
		}

		public boolean isTrafficEnabled() {
			return this.trafficEnabled;
		}

		public void setTrafficEnabled(final boolean trafficEnabled) {
			this.trafficEnabled = trafficEnabled;
		}

		public boolean isClientCaptureEnabled() {
			return this.clientCaptureEnabled;
		}

		public void setClientCaptureEnabled(final boolean clientCaptureEnabled) {
			this.clientCaptureEnabled = clientCaptureEnabled;
		}

		public boolean isLogsEnabled() {
			return this.logsEnabled;
		}

		public void setLogsEnabled(final boolean logsEnabled) {
			this.logsEnabled = logsEnabled;
		}

		public boolean isStdioCaptureEnabled() {
			return this.stdioCaptureEnabled;
		}

		public void setStdioCaptureEnabled(final boolean stdioCaptureEnabled) {
			this.stdioCaptureEnabled = stdioCaptureEnabled;
		}

		public int getCapacity() {
			return this.capacity;
		}

		public void setCapacity(final int capacity) {
			this.capacity = capacity;
		}

		public long getMaxBodyBytes() {
			return this.maxBodyBytes;
		}

		public void setMaxBodyBytes(final long maxBodyBytes) {
			this.maxBodyBytes = maxBodyBytes;
		}

		public int getAppenderQueueSize() {
			return this.appenderQueueSize;
		}

		public void setAppenderQueueSize(final int appenderQueueSize) {
			this.appenderQueueSize = appenderQueueSize;
		}

		public boolean isAppenderDiscardingPolicy() {
			return this.appenderDiscardingPolicy;
		}

		public void setAppenderDiscardingPolicy(final boolean appenderDiscardingPolicy) {
			this.appenderDiscardingPolicy = appenderDiscardingPolicy;
		}

		public LeakDetector getLeakDetector() {
			return this.leakDetector;
		}

		public void setLeakDetector(final LeakDetector leakDetector) {
			this.leakDetector = leakDetector;
		}

		/**
		 * Exception-leak detector configuration. Bound under
		 * {@code spring.ai.mcp.inspector.timeline.leak-detector}.
		 */
		public static class LeakDetector {

			/**
			 * Whether the exception-leak detector is enabled. Default {@code true}: the
			 * detector is active whenever the timeline itself is enabled, and disabling
			 * it only skips the {@code _leak} annotation, never the timeline itself.
			 */
			private boolean enabled = true;

			public boolean isEnabled() {
				return this.enabled;
			}

			public void setEnabled(final boolean enabled) {
				this.enabled = enabled;
			}

		}

	}

}
