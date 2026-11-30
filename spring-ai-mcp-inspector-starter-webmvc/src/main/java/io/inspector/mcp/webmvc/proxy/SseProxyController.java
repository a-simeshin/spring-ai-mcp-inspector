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

package io.inspector.mcp.webmvc.proxy;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import io.modelcontextprotocol.spec.McpClientTransport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.inspector.mcp.core.auth.AuthHeaders;
import io.inspector.mcp.core.auth.AuthProfile;
import io.inspector.mcp.core.auth.AuthProfileStore;
import io.inspector.mcp.core.auth.OAuth2AuthCodeTokenExchanger;
import io.inspector.mcp.core.auth.OAuth2ClientCredentialsTokenManager;
import io.inspector.mcp.core.config.McpInspectorProperties;
import io.inspector.mcp.core.keepalive.KeepAliveTracker;
import io.inspector.mcp.core.keepalive.PingDetectingClientTransport;
import io.inspector.mcp.core.proxy.CustomHeaderNames;
import io.inspector.mcp.core.proxy.InvalidProxyRequestException;
import io.inspector.mcp.core.proxy.LegacySessionAccessWarner;
import io.inspector.mcp.core.proxy.McpProxy;
import io.inspector.mcp.core.proxy.ProxyConnectFailure;
import io.inspector.mcp.core.proxy.ProxyConnectFailureException;
import io.inspector.mcp.core.proxy.ProxyConnectTimeoutException;
import io.inspector.mcp.core.proxy.ProxyConnectionBudgets;
import io.inspector.mcp.core.proxy.ProxyConnectionBudgets.ProxyConnectionBudgetException;
import io.inspector.mcp.core.proxy.ProxyErrorDto;
import io.inspector.mcp.core.proxy.ProxyErrorFallback;
import io.inspector.mcp.core.proxy.ProxyErrorMapper;
import io.inspector.mcp.core.proxy.ProxyReconnectPolicy;
import io.inspector.mcp.core.proxy.ProxySession;
import io.inspector.mcp.core.proxy.ProxySessionRegistry;
import io.inspector.mcp.core.proxy.ProxyTargetResolver;
import io.inspector.mcp.core.proxy.ProxyTransportFactory;
import io.inspector.mcp.core.proxy.TransportKind;
import io.inspector.mcp.webmvc.InspectorServerPortHolder;
import io.inspector.mcp.webmvc.auth.ServletSessionOwnerResolver;
import io.inspector.mcp.webmvc.sse.InspectorSseEmitterRegistry;

/**
 * Upstream-compatible proxy endpoints for SSE-style sessions.
 *
 * <p>
 * Two routes:
 *
 * <ul>
 * <li>{@code GET /mcp-inspector-api/sse} — opens a server-sent-events stream that bridges
 * the browser to the target transport (SSE, Streamable-HTTP <em>or</em> stdio when
 * {@code transportType=stdio}).</li>
 * <li>{@code POST /mcp-inspector-api/message?sessionId=...} — pushes a single JSON-RPC
 * frame from the browser into the session's {@code browserToTarget} sink.</li>
 * <li>{@code GET /mcp-inspector-api/stdio} — convenience alias for opening a stdio target
 * (upstream exposes it on a separate path).</li>
 * </ul>
 *
 * <p>
 * The SSE response opens with an {@code event: endpoint} prologue that tells the
 * browser-side {@code SSEClientTransport} where to POST messages. Subsequent frames from
 * the target are streamed as {@code event: message}.
 *
 * <p>
 * A target that cannot be brought up is answered before the stream starts: the handler
 * throws {@link ProxyConnectFailureException} and the {@link #connectFailure} advice maps
 * it onto the same structured {@code MCP_CONNECT_FAILED} JSON body the streamable
 * controller serves. A plain {@code ResponseStatusException} would delegate to Boot's
 * {@code /error} dispatch, whose default {@code include-message=never} drops the message
 * from both the status line and the body - exactly what this advice exists to avoid. A
 * malformed {@code x-custom-auth-headers} payload is answered the same way: the handler
 * throws {@code ResponseStatusException(400)} and the {@link #statusException} advice
 * maps it onto the same explicit {@code error} JSON body the streamable controller serves
 * for the same client bug.
 *
 * @author Artem Simeshin
 */
@RestController
@RequestMapping("${spring.ai.mcp.inspector.path:/mcp-inspector}-api")
public class SseProxyController {

	private static final Logger LOG = LoggerFactory.getLogger(SseProxyController.class);

	/**
	 * Error code of the structured connect-failure payload (mirrors
	 * {@code StreamableHttpProxyController#connectFailureResponse}).
	 */
	private static final String ERROR_CODE_MCP_CONNECT_FAILED = "MCP_CONNECT_FAILED";

	/**
	 * SSE event name used to broadcast a keep-alive ping timestamp to the UI.
	 */
	private static final String KEEPALIVE_PING_EVENT = "mcp:keepalive-ping";

	private final ProxySessionRegistry registry;

	private final ProxyTransportFactory transportFactory;

	private final McpProxy mcpProxy;

	private final JsonMapper objectMapper;

	private final McpInspectorProperties properties;

	private final InspectorServerPortHolder portHolder;

	private final ServletSessionOwnerResolver sessionOwnerResolver;

	private final AuthProfileStore authProfileStore;

	private final OAuth2ClientCredentialsTokenManager ccTokenManager;

	private final OAuth2AuthCodeTokenExchanger authCodeExchanger;

	private final InspectorSseEmitterRegistry emitterRegistry;

	public SseProxyController(final ProxySessionRegistry registry, final ProxyTransportFactory transportFactory,
			final McpProxy mcpProxy, final JsonMapper objectMapper, final McpInspectorProperties properties) {
		this(registry, transportFactory, mcpProxy, objectMapper, properties, null, null, null, null, null, null);
	}

	/**
	 * Backward-compatible constructor without keep-alive broadcasting.
	 * @param registry the proxy session registry
	 * @param transportFactory the proxy transport factory
	 * @param mcpProxy the MCP proxy relay
	 * @param objectMapper the JSON object mapper
	 * @param properties the inspector properties
	 * @param portHolder the server port holder
	 */
	public SseProxyController(final ProxySessionRegistry registry, final ProxyTransportFactory transportFactory,
			final McpProxy mcpProxy, final JsonMapper objectMapper, final McpInspectorProperties properties,
			final InspectorServerPortHolder portHolder) {
		this(registry, transportFactory, mcpProxy, objectMapper, properties, portHolder, null, null, null, null, null);
	}

	/**
	 * Full constructor with the D8/D9 wiring: the session-owner resolver (owner id from
	 * the signed cookie) and the owner-scoped auth-profile store + OAuth2 managers used
	 * to resolve the bound profile into transport headers.
	 * @param registry the proxy session registry
	 * @param transportFactory the transport factory
	 * @param mcpProxy the proxy pump
	 * @param objectMapper the JSON mapper
	 * @param properties the inspector properties
	 * @param portHolder the loopback port holder
	 * @param sessionOwnerResolver the signed-cookie owner resolver
	 * @param authProfileStore the owner-scoped profile store
	 * @param ccTokenManager the client-credentials token manager
	 * @param authCodeExchanger the auth-code exchanger
	 */
	public SseProxyController(final ProxySessionRegistry registry, final ProxyTransportFactory transportFactory,
			final McpProxy mcpProxy, final JsonMapper objectMapper, final McpInspectorProperties properties,
			final InspectorServerPortHolder portHolder, final ServletSessionOwnerResolver sessionOwnerResolver,
			final AuthProfileStore authProfileStore, final OAuth2ClientCredentialsTokenManager ccTokenManager,
			final OAuth2AuthCodeTokenExchanger authCodeExchanger) {
		this(registry, transportFactory, mcpProxy, objectMapper, properties, portHolder, null, sessionOwnerResolver,
				authProfileStore, ccTokenManager, authCodeExchanger);
	}

	/**
	 * Primary constructor: wires per-session keep-alive tracking so the UI can follow
	 * pings on the proxy path (the default UI connection mode).
	 * @param registry the proxy session registry
	 * @param transportFactory the proxy transport factory
	 * @param mcpProxy the MCP proxy relay
	 * @param objectMapper the JSON object mapper
	 * @param properties the inspector properties
	 * @param portHolder the server port holder
	 * @param emitterRegistry the SSE emitter registry used to broadcast
	 * {@code mcp:keepalive-ping} events to UI subscribers
	 */
	public SseProxyController(final ProxySessionRegistry registry, final ProxyTransportFactory transportFactory,
			final McpProxy mcpProxy, final JsonMapper objectMapper, final McpInspectorProperties properties,
			final InspectorServerPortHolder portHolder, final InspectorSseEmitterRegistry emitterRegistry) {
		this(registry, transportFactory, mcpProxy, objectMapper, properties, portHolder, emitterRegistry, null, null,
				null, null);
	}

	/**
	 * Full constructor with the D8/D9 wiring: the session-owner resolver (owner id from
	 * the signed cookie) and the owner-scoped auth-profile store + OAuth2 managers used
	 * to resolve the bound profile into transport headers; wires per-session keep-alive
	 * tracking so the UI can follow pings on the proxy path (the default UI connection
	 * mode).
	 * @param registry the proxy session registry
	 * @param transportFactory the transport factory
	 * @param mcpProxy the proxy pump
	 * @param objectMapper the JSON mapper
	 * @param properties the inspector properties
	 * @param portHolder the loopback port holder
	 * @param emitterRegistry the SSE emitter registry used to broadcast
	 * {@code mcp:keepalive-ping} events to UI subscribers
	 * @param sessionOwnerResolver the signed-cookie owner resolver
	 * @param authProfileStore the owner-scoped profile store
	 * @param ccTokenManager the client-credentials token manager
	 * @param authCodeExchanger the auth-code exchanger
	 */
	@Autowired
	public SseProxyController(final ProxySessionRegistry registry, final ProxyTransportFactory transportFactory,
			final McpProxy mcpProxy, final JsonMapper objectMapper, final McpInspectorProperties properties,
			final InspectorServerPortHolder portHolder, final InspectorSseEmitterRegistry emitterRegistry,
			final ServletSessionOwnerResolver sessionOwnerResolver, final AuthProfileStore authProfileStore,
			final OAuth2ClientCredentialsTokenManager ccTokenManager,
			final OAuth2AuthCodeTokenExchanger authCodeExchanger) {
		this.registry = registry;
		this.transportFactory = transportFactory;
		this.mcpProxy = mcpProxy;
		this.objectMapper = (objectMapper != null) ? objectMapper : new JsonMapper();
		this.properties = properties;
		this.portHolder = portHolder;
		this.sessionOwnerResolver = sessionOwnerResolver;
		this.authProfileStore = authProfileStore;
		this.ccTokenManager = ccTokenManager;
		this.authCodeExchanger = authCodeExchanger;
		this.emitterRegistry = emitterRegistry;
	}

	private int loopbackPort() {
		return (this.portHolder != null) ? this.portHolder.port() : 8080;
	}

	private McpInspectorProperties.Timeouts resolveTimeouts() {
		return (this.properties != null) ? this.properties.getTimeouts() : new McpInspectorProperties.Timeouts();
	}

	/**
	 * Opens an SSE stream and creates a new proxy session backed by a target MCP
	 * transport.
	 *
	 * <p>
	 * Query params:
	 *
	 * <ul>
	 * <li>{@code transportType}: {@code sse} | {@code streamable-http} |
	 * {@code stdio}</li>
	 * <li>{@code url}: target URL for sse/streamable</li>
	 * <li>{@code command}, {@code args}, {@code env}: stdio target</li>
	 * </ul>
	 * @param transportType the transport type ({@code sse}, {@code streamable-http}, or
	 * {@code stdio})
	 * @param url the target URL for SSE or streamable-HTTP transports
	 * @param command the executable for stdio transport
	 * @param args the arguments for stdio transport
	 * @param env the environment variables for stdio transport as JSON
	 * @param connectionTimeout optional per-phase budget as raw query-parameter text
	 * (whole seconds); when absent the configured default (30s) applies
	 * @param request the current request, read for its context path
	 * @return the {@link SseEmitter} for the opened session
	 */
	@GetMapping(path = "/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter openSse(
			@RequestParam(value = "transportType", required = false, defaultValue = "sse") final String transportType,
			@RequestParam(value = "url", required = false) final String url,
			@RequestParam(value = "command", required = false) final String command,
			@RequestParam(value = "args", required = false) final String args,
			@RequestParam(value = "env", required = false) final String env,
			@RequestParam(value = "connectionTimeout", required = false) final String connectionTimeout,
			final HttpServletRequest request) {
		return openSse(transportType, url, command, args, env, null, connectionTimeout, request);
	}

	/**
	 * {@code GET /sse} variant for a bound auth profile: the {@code profileId} query
	 * parameter selects the owner-scoped profile whose resolved headers are applied to
	 * every upstream request (D8).
	 * @param transportType the transport type ({@code sse}, {@code streamable-http}, or
	 * {@code stdio})
	 * @param url the target URL for SSE or streamable-HTTP transports
	 * @param command the executable for stdio transport
	 * @param args the arguments for stdio transport
	 * @param env the environment variables for stdio transport as JSON
	 * @param profileId the owner-scoped auth profile id, or {@code null}
	 * @param connectionTimeout optional per-phase budget as raw query-parameter text
	 * (whole seconds); when absent the configured default (30s) applies
	 * @param request the current request, read for its context path
	 * @return the {@link SseEmitter} for the opened session
	 */
	@GetMapping(path = "/sse", params = "profileId", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter openSse(
			@RequestParam(value = "transportType", required = false, defaultValue = "sse") final String transportType,
			@RequestParam(value = "url", required = false) final String url,
			@RequestParam(value = "command", required = false) final String command,
			@RequestParam(value = "args", required = false) final String args,
			@RequestParam(value = "env", required = false) final String env,
			@RequestParam(value = "profileId", required = false) final String profileId,
			@RequestParam(value = "connectionTimeout", required = false) final String connectionTimeout,
			final HttpServletRequest request) {
		// An invalid value propagates to the @ExceptionHandler below: the servlet stack
		// answers a real HTTP 400 with the structured JSON body, matching the reactive
		// stack's badRequest() on the same endpoints.
		final Duration connectionBudget = ProxyConnectionBudgets.parseOrDefault(connectionTimeout,
				resolveTimeouts().getConnection());
		final Map<String, String> customHeaders;
		try {
			customHeaders = inboundCustomHeaders(currentRequest());
		}
		catch (final IllegalArgumentException ex) {
			// 400 before any SSE stream is opened: a malformed payload must be a visible
			// client error, not a session that silently forwards no custom headers.
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
		}
		return openProxiedSession(transportType, url, command, args, env, profileId, customHeaders,
				contextPath(request), connectionBudget);
	}

	/**
	 * Convenience alias for stdio targets. Upstream exposes {@code GET /stdio} too.
	 * @param command the executable for stdio transport
	 * @param args the arguments for stdio transport
	 * @param env the environment variables for stdio transport as JSON
	 * @param connectionTimeout optional per-phase budget as raw query-parameter text
	 * (whole seconds); when absent the configured default (30s) applies
	 * @param request the current request, read for its context path
	 * @return the {@link SseEmitter} for the opened session
	 */
	@GetMapping(path = "/stdio", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter openStdio(@RequestParam("command") final String command,
			@RequestParam(value = "args", required = false) final String args,
			@RequestParam(value = "env", required = false) final String env,
			@RequestParam(value = "connectionTimeout", required = false) final String connectionTimeout,
			final HttpServletRequest request) {
		return openStdio(command, args, env, null, connectionTimeout, request);
	}

	/**
	 * {@code GET /stdio} variant for a bound auth profile (D8).
	 * @param command the executable for stdio transport
	 * @param args the arguments for stdio transport
	 * @param env the environment variables for stdio transport as JSON
	 * @param profileId the owner-scoped auth profile id, or {@code null}
	 * @param connectionTimeout optional per-phase budget as raw query-parameter text
	 * (whole seconds); when absent the configured default (30s) applies
	 * @param request the current request, read for its context path
	 * @return the {@link SseEmitter} for the opened session
	 */
	@GetMapping(path = "/stdio", params = "profileId", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter openStdio(@RequestParam("command") final String command,
			@RequestParam(value = "args", required = false) final String args,
			@RequestParam(value = "env", required = false) final String env,
			@RequestParam(value = "profileId", required = false) final String profileId,
			@RequestParam(value = "connectionTimeout", required = false) final String connectionTimeout,
			final HttpServletRequest request) {
		// An invalid value propagates to the @ExceptionHandler below: the servlet stack
		// answers a real HTTP 400 with the structured JSON body, matching the reactive
		// stack's badRequest() on the same endpoints.
		final Duration connectionBudget = ProxyConnectionBudgets.parseOrDefault(connectionTimeout,
				resolveTimeouts().getConnection());
		final Map<String, String> customHeaders;
		try {
			customHeaders = inboundCustomHeaders(currentRequest());
		}
		catch (final IllegalArgumentException ex) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
		}
		return openProxiedSession("stdio", null, command, args, env, profileId, customHeaders, contextPath(request),
				connectionBudget);
	}

	/**
	 * Posts a JSON-RPC frame from the browser into the session's {@code browserToTarget}
	 * sink, which forwards to the upstream transport.
	 * @param sessionId the proxy session identifier
	 * @param body the JSON-RPC frame to forward
	 * @return 202 on success, 404 if the session is unknown, 500 on emit failure
	 */
	@PostMapping(path = "/message", consumes = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<Void> postMessage(@RequestParam("sessionId") final String sessionId,
			@RequestBody final JsonNode body) {
		final ProxySession session = this.registry.get(sessionId);
		if (session == null || !isOwnerOf(session)) {
			return ResponseEntity.notFound().build();
		}
		if (!session.emitFromBrowser(body)) {
			LOG.warn("proxy[{}] /message emit failure", sessionId);
			return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
		}
		session.touch();
		return ResponseEntity.accepted().build();
	}

	// ---------------------------------------------------------------------
	// session bring-up
	// ---------------------------------------------------------------------

	/**
	 * Broadcasts a keep-alive ping timestamp to UI subscribers of the given proxy session
	 * as an SSE {@code mcp:keepalive-ping} event.
	 * @param sessionId the proxy session identifier
	 * @param at the ping timestamp in ISO-8601 form
	 */
	private void broadcastKeepAlivePing(final String sessionId, final String at) {
		if (this.emitterRegistry != null) {
			this.emitterRegistry.broadcast(sessionId, KEEPALIVE_PING_EVENT, Map.of("at", at));
		}
	}

	private static String contextPath(final HttpServletRequest request) {
		// A root-mounted application reports "" per the servlet spec; a container
		// reporting "/" instead would yield a protocol-relative "//..." prologue.
		final String contextPath = request.getContextPath();
		return "/".equals(contextPath) ? "" : contextPath;
	}

	private SseEmitter openProxiedSession(final String transportType, final String url, final String command,
			final String args, final String env, final String profileId, final Map<String, String> customHeaders,
			final String contextPath, final Duration connectionBudget) {
		final String sessionId = UUID.randomUUID().toString();
		final SseEmitter emitter = new SseEmitter(resolveTimeouts().getSseSession().toMillis());

		// D8: resolve the owner from the signed session cookie (mint on demand) and the
		// bound profile when a profileId is supplied. A foreign/unknown profileId is a
		// structured 400 — existence is not leaked.
		final String ownerId = resolveOwner();
		final AuthHeaders headers;
		if (profileId != null && !profileId.isBlank()) {
			if (this.authProfileStore == null || this.sessionOwnerResolver == null) {
				throw new IllegalStateException("auth-profile support is not wired");
			}
			final Optional<AuthProfile> profile = this.authProfileStore.resolve(ownerId, profileId);
			if (profile.isEmpty()) {
				return structuredErrorEmitter(emitter,
						new ProxyErrorDto(400, "bad_request", "Invalid or missing auth profile or session reference.",
								"Check the profile fields and profileId, then reconnect.", null));
			}
			headers = AuthHeaders.resolve(profile.get(), profileId, this.ccTokenManager, this.authCodeExchanger);
		}
		else {
			headers = null;
		}

		final AtomicReference<String> authorizationRef = new AtomicReference<>(
				(headers != null) ? headers.authorization() : null);
		final McpClientTransport target;
		final long connectStartNanos = System.nanoTime();
		try {
			target = buildTargetTransport(transportType, url, command, args, env, headers, customHeaders,
					authorizationRef);
		}
		catch (final Exception ex) {
			// Request-shape rejections (restricted custom header name, illegal value,
			// unsupported transportType) and connect timeouts fail the HTTP handshake
			// itself: classify() keeps the offending header name in the structured 502
			// body the browser can read. Every other build failure (auth, dead
			// upstream, unclassified) rides the SSE stream as a mapped error event so
			// spec-compliant EventSource clients keep the reconnect-stop contract.
			final ProxyConnectFailure failure = ProxyConnectFailure.classify(ex);
			if (failure.reason() == ProxyConnectFailure.Reason.INVALID_REQUEST
					|| failure.reason() == ProxyConnectFailure.Reason.TIMEOUT) {
				LOG.warn("proxy[{}] failed to build target transport ({}): {}", sessionId, failure.reason().wire(),
						ex.toString());
				throw new ProxyConnectFailureException(failure, ex);
			}
			LOG.warn("proxy[{}] failed to build target transport: {}", sessionId, ex.toString());
			// Same readable-error contract as every other terminal failure of this
			// stream: completeWithError would dispatch to Boot /error, whose JSON body
			// has no converter for the text/event-stream response.
			completeWithMappedError(emitter, ex, TransportKind.SSE, targetUri(transportType, url));
			return emitter;
		}

		// browserToTarget stays unicast (single consumer in McpProxy);
		// targetToBrowser is multicast-replay so the new Streamable-HTTP code can
		// attach per-request awaiters AND keep the long-lived GET /mcp SSE stream
		// working. For the SSE proxy this is a strict superset of the previous
		// unicast contract.
		final Sinks.Many<JsonNode> browserToTarget = Sinks.many().unicast().onBackpressureBuffer();
		final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(ProxySession.REPLAY_BUFFER_LIMIT);
		final KeepAliveTracker keepAliveTracker = new KeepAliveTracker();
		keepAliveTracker.setListener((at) -> broadcastKeepAlivePing(sessionId, at.toString()));
		final ProxySession session = new ProxySession(sessionId,
				new PingDetectingClientTransport(target, keepAliveTracker), browserToTarget, targetToBrowser,
				authorizationRef, keepAliveTracker);
		if (profileId != null && !profileId.isBlank()) {
			// One-time bind: rejected reuse / foreign ids close the handoff (D4/D8).
			if (!this.authProfileStore.bind(ownerId, profileId, sessionId)) {
				this.registry.removeAndClose(sessionId);
				return structuredErrorEmitter(emitter,
						new ProxyErrorDto(400, "bad_request", "Invalid or missing auth profile or session reference.",
								"Check the profile fields and profileId, then reconnect.", null));
			}
			session.bindProfile(ownerId, profileId);
		}
		this.registry.put(session);

		// SSE prologue — tells SSEClientTransport on the browser where to POST.
		// The value must carry the deployment prefix: the browser resolves it with
		// new URL(data, sseUrl), and a path-absolute value replaces the whole path,
		// so without the prefix every first client->server frame would 404.
		try {
			final String messageEndpoint = contextPath + this.properties.getProxyPath() + "/message?sessionId="
					+ sessionId;
			emitter.send(SseEmitter.event().name("endpoint").data(messageEndpoint));
		}
		catch (final IOException ex) {
			LOG.warn("proxy[{}] failed to send endpoint event: {}", sessionId, ex.toString());
			this.registry.removeAndClose(sessionId);
			emitter.completeWithError(ex);
			return emitter;
		}

		// target → browser pump. takeUntilOther completes the emitter off the session's
		// lock-free close signal: close() can fail to complete the sink itself whenever
		// another thread owns it at that instant, and a never-completed emitter is
		// exactly what makes Boot's graceful shutdown pay its full timeout.
		targetToBrowser.asFlux()
			.takeUntilOther(session.closeSignal())
			.subscribe((frame) -> sendMessageEvent(emitter, sessionId, frame), (err) -> {
				LOG.warn("proxy[{}] target stream errored: {}", sessionId, err.toString());
				// Surface the structured payload (connect-phase timeout carried via
				// failUpstream, or a classified transport failure) instead of a bare
				// stream abort the browser cannot read. Budget overruns keep the
				// proxy-error budget contract; other upstream failures map to the D3
				// error DTO.
				if (asConnectTimeout(err) != null) {
					sendErrorEvent(emitter, err);
					emitter.complete();
				}
				else {
					completeWithMappedError(emitter, err, TransportKind.SSE, targetUri(transportType, url));
				}
			}, () -> emitter.complete());

		emitter.onCompletion(() -> this.registry.removeAndClose(sessionId));
		emitter.onTimeout(() -> this.registry.removeAndClose(sessionId));
		emitter.onError((ex) -> this.registry.removeAndClose(sessionId));

		// Kick off the proxy. This call subscribes the browser->target pump
		// and registers the inbound handler on the target transport. The budget bounds
		// the bring-up; an overrun fails the session sink (so awaiters fail fast) and
		// is surfaced to the browser as a structured error event instead of a bare
		// stream abort the client cannot read.
		this.mcpProxy.start(session).timeout(connectionBudget).subscribe((ignored) -> {
		}, (err) -> {
			if (err instanceof java.util.concurrent.TimeoutException) {
				final long elapsedMs = (System.nanoTime() - connectStartNanos) / 1_000_000L;
				final ProxyConnectTimeoutException timeoutEx = new ProxyConnectTimeoutException(
						ProxyConnectTimeoutException.Phase.CONNECT, elapsedMs, connectionBudget.toMillis());
				LOG.warn("proxy[{}] connect phase timed out after {}ms of {}ms budget", sessionId, elapsedMs,
						connectionBudget.toMillis());
				session.failUpstream(timeoutEx);
				this.registry.removeAndClose(sessionId);
			}
			else {
				LOG.warn("proxy[{}] failed to start mcp proxy: {}", sessionId, err.toString());
				// D3: the structured error event must land BEFORE the session teardown,
				// because
				// removeAndClose fires the close signal, which completes the emitter, and
				// a completed emitter can no longer send the error frame (same ordering
				// rule the webflux handler documents).
				completeWithMappedError(emitter, err, TransportKind.SSE, targetUri(transportType, url));
				this.registry.removeAndClose(sessionId);
			}
		});

		return emitter;
	}

	/**
	 * Completes the emitter with the readable error contract. A mapper-classified failure
	 * rides a structured error event with the mapped DTO. A terminal failure the mapper
	 * cannot classify (null: no HTTP status) but the policy recognizes as an upstream
	 * death rides the same error event with the ProxyErrorFallback upstreamDeath DTO,
	 * followed by the terminal retry field so EventSource clients stop reconnecting. Any
	 * other unclassified failure ends the stream quietly: the response is already
	 * text/event-stream, so the raw completeWithError would dispatch to Boot's /error,
	 * whose JSON body has no converter for this media type
	 * (HttpMessageNotWritableException in the log) while the browser sees a silent cut
	 * either way.
	 * @param emitter the SSE emitter to complete
	 * @param err the transport failure
	 * @param kind the transport kind gating the mapping
	 * @param target the upstream target URI for the D5-redacted url field
	 */
	private void completeWithMappedError(final SseEmitter emitter, final Throwable err, final TransportKind kind,
			final URI target) {
		final boolean upstreamDead = ProxyReconnectPolicy.isUpstreamDeath(err);
		final ProxyErrorDto mapped = ProxyErrorMapper.map(err, kind);
		final ProxyErrorDto dto = (mapped != null) ? mapped
				: (upstreamDead ? ProxyErrorFallback.upstreamDeath() : null);
		try {
			if (dto != null) {
				// The error event is sent BEFORE the terminal retry field: the browser
				// observer processes frames sequentially and closes the transport on the
				// retry line, so a frame sent after it could be lost.
				final ProxyErrorDto withUrl = dto.withUrl(ProxyErrorDto.redactUrl(target));
				emitter.send(SseEmitter.event().name("error").data(this.objectMapper.writeValueAsString(withUrl)));
			}
			if (upstreamDead) {
				// Dead upstream: every browser reconnect would mint a doomed proxy
				// session every ~3s. The terminal SSE retry field tells spec-compliant
				// EventSource clients (native and the polyfill) to stop reconnecting.
				emitter.send(SseEmitter.event()
					.comment("upstream dead: reconnect suppressed")
					.reconnectTime(ProxyReconnectPolicy.TERMINAL_RECONNECT_MILLIS));
			}
			emitter.complete();
		}
		catch (final IOException ex) {
			emitter.completeWithError(ex);
		}
	}

	/**
	 * Emits a structured {@code error} event with the DTO body and completes the emitter
	 * normally (the handoff-rejection path).
	 * @param emitter the SSE emitter to complete
	 * @param dto the structured error DTO
	 * @return the completed emitter
	 */
	private SseEmitter structuredErrorEmitter(final SseEmitter emitter, final ProxyErrorDto dto) {
		try {
			emitter.send(SseEmitter.event().name("error").data(this.objectMapper.writeValueAsString(dto)));
		}
		catch (final IOException ex) {
			LOG.warn("proxy: failed to emit structured error event: {}", ex.toString());
		}
		emitter.complete();
		return emitter;
	}

	/**
	 * Resolves the request's session owner via the signed cookie (D8); re-mints on
	 * absent/forged/expired.
	 * @return the validated owner id
	 */
	private String resolveOwner() {
		if (this.sessionOwnerResolver == null) {
			return null;
		}
		return this.sessionOwnerResolver.resolve(currentRequest(), currentResponse());
	}

	/**
	 * Checks whether the current request's owner matches the session's bound owner.
	 * Sessions without a bound profile (no ownerId) remain accessible to all callers,
	 * matching the pre-auth-profile behaviour.
	 * @param session the session to check
	 * @return {@code true} when the caller owns the session or the session has no owner
	 */
	private boolean isOwnerOf(final ProxySession session) {
		final String sessionOwner = session.ownerId();
		if (sessionOwner == null) {
			LegacySessionAccessWarner.warnOnce(session);
			return true;
		}
		final String callerOwner = resolveOwner();
		return callerOwner != null && callerOwner.equals(sessionOwner);
	}

	private static HttpServletResponse currentResponse() {
		final var attrs = RequestContextHolder.getRequestAttributes();
		return (attrs instanceof ServletRequestAttributes sra) ? sra.getResponse() : null;
	}

	/**
	 * Resolves the upstream target URI for the D5-redacted {@code url} field of error
	 * DTOs. {@code null} for stdio targets (no URL to redact).
	 * @param transportType the transport type
	 * @param url the target URL
	 * @return the resolved target URI, or {@code null}
	 */
	private URI targetUri(final String transportType, final String url) {
		final String type = (transportType != null) ? transportType.toLowerCase() : "sse";
		return switch (type) {
			case "sse" -> ProxyTargetResolver.resolve(url, loopbackPort(), "/sse");
			case "streamable-http" -> ProxyTargetResolver.resolve(url, loopbackPort(), "/mcp");
			default -> null;
		};
	}

	/**
	 * Answers a rejected {@code connectionTimeout} value with a real HTTP 400 and the
	 * structured {@code MCP_CONNECT_FAILED} JSON body, matching the reactive stack's
	 * {@code badRequest()} on the same endpoints. Spring resolves the handler before the
	 * emitter return type commits the response, so the status code reaches the client.
	 * @param ex the validation failure raised while parsing the query parameter
	 * @return the 400 response entity
	 */
	@ExceptionHandler(ProxyConnectionBudgetException.class)
	public ResponseEntity<Object> handleInvalidConnectionTimeout(final ProxyConnectionBudgetException ex) {
		return ResponseEntity.badRequest()
			.contentType(MediaType.APPLICATION_JSON)
			.body(ProxyConnectionBudgets.invalidParameterBody(ex.rawValue(), ex.getMessage()));
	}

	/**
	 * Best-effort structured terminal error for a failed session bring-up: a
	 * {@code proxy-error} event with the JSON payload, falling back to the exception
	 * message when the payload cannot be serialized.
	 * @param emitter the browser-facing emitter
	 * @param err the failure that ended the bring-up
	 */
	private static void sendErrorEvent(final SseEmitter emitter, final Throwable err) {
		final ProxyConnectTimeoutException timeoutEx = asConnectTimeout(err);
		final Map<String, Object> payload = (timeoutEx != null) ? ProxyConnectionBudgets.timeoutBody(timeoutEx)
				: Map.of("error", Map.of("code", "MCP_CONNECT_FAILED", "reason", "unknown", "message",
						String.valueOf(err.getMessage()), "retryable", Boolean.TRUE));
		try {
			emitter.send(SseEmitter.event()
				.name("proxy-error")
				.data(JsonMapper.builder().build().writeValueAsString(payload)));
		}
		catch (final IOException ex) {
			LOG.warn("proxy: failed to send proxy-error event, falling back to error completion: {}", ex.toString());
			emitter.completeWithError(err);
		}
	}

	/**
	 * Unwraps a {@link ProxyConnectTimeoutException} carried by (or equal to) the given
	 * failure, if any.
	 * @param err the failure to inspect
	 * @return the connect-phase timeout, or {@code null} when the failure is something
	 * else
	 */
	private static ProxyConnectTimeoutException asConnectTimeout(final Throwable err) {
		Throwable current = err;
		while (current != null) {
			if (current instanceof ProxyConnectTimeoutException connectTimeout) {
				return connectTimeout;
			}
			current = current.getCause();
		}
		return null;
	}

	private void sendMessageEvent(final SseEmitter emitter, final String sessionId, final JsonNode frame) {
		try {
			emitter.send(SseEmitter.event().name("message").data(this.objectMapper.writeValueAsString(frame)));
		}
		catch (final IOException ex) {
			LOG.warn("proxy[{}] failed to send SSE message: {}", sessionId, ex.toString());
			emitter.completeWithError(ex);
		}
	}

	private McpClientTransport buildTargetTransport(final String transportType, final String url, final String command,
			final String args, final String env, final AuthHeaders headers, final Map<String, String> customHeaders,
			final AtomicReference<String> authorizationRef) throws Exception {
		final String type = (transportType != null) ? transportType.toLowerCase() : "sse";
		return switch (type) {
			case "sse" -> {
				final URI target = ProxyTargetResolver.resolve(url, loopbackPort(), "/sse");
				yield (headers != null) ? this.transportFactory.buildSseWithAuth(target, headers, authorizationRef)
						: openSseWithInboundHeaders(target, customHeaders);
			}
			case "streamable-http" -> {
				final URI target = ProxyTargetResolver.resolve(url, loopbackPort(), "/mcp");
				yield (headers != null)
						? this.transportFactory.openStreamableWithAuth(target, headers, authorizationRef)
						: openStreamableWithInboundHeaders(target, customHeaders);
			}
			case "stdio" -> {
				if (command == null || command.isBlank()) {
					throw new InvalidProxyRequestException(
							"missing required 'command' query parameter for stdio transport");
				}
				final List<String> argv = parseArgv(command, args);
				final Map<String, String> environment = parseEnv(env);
				yield this.transportFactory.openStdio(argv, environment);
			}
			default -> throw new InvalidProxyRequestException("unsupported transportType: " + transportType);
		};
	}

	/**
	 *
	 * Answers a failed session bring-up with the structured {@code MCP_CONNECT_FAILED}
	 * payload: 504 Gateway Timeout for {@link ProxyConnectFailure.Reason#TIMEOUT}, 502
	 * Bad Gateway for every other reason. The body is written by this controller itself
	 * (same contract as {@code StreamableHttpProxyController#connectFailureResponse})
	 * because the container error page a thrown status exception would delegate to drops
	 * the message on the wire (Boot's default
	 * {@code server.error.include-message=never}); the cause stays server-side in the
	 * log.
	 * @param ex the connect failure signalled by the session bring-up
	 * @return the HTTP response entity carrying the structured error body
	 */
	@ExceptionHandler(ProxyConnectFailureException.class)
	private ResponseEntity<Object> connectFailure(final ProxyConnectFailureException ex) {
		final ProxyConnectFailure failure = ex.failure();
		final HttpStatus status = (failure.reason() == ProxyConnectFailure.Reason.TIMEOUT) ? HttpStatus.GATEWAY_TIMEOUT
				: HttpStatus.BAD_GATEWAY;
		return ResponseEntity.status(status)
			.contentType(MediaType.APPLICATION_JSON)
			.body(Map.of("error", Map.of("code", ERROR_CODE_MCP_CONNECT_FAILED, "reason", failure.reason().wire(),
					"message", failure.message(), "retryable", failure.retryable())));
	}

	/**
	 * Opens an SSE transport forwarding the inbound {@code Authorization} header and the
	 * headers named by {@code x-custom-auth-headers} (legacy no-profile path); falls back
	 * to the single-arg overload when nothing needs forwarding.
	 * @param target the resolved target URI
	 * @param customHeaders the custom headers (named by {@code x-custom-auth-headers}) to
	 * forward upstream, may be empty
	 * @return a configured SSE transport
	 */
	private McpClientTransport openSseWithInboundHeaders(final URI target, final Map<String, String> customHeaders) {
		final String authorization = inboundAuthorization();
		final boolean noHeaders = authorization == null && customHeaders.isEmpty();
		return noHeaders ? this.transportFactory.buildSse(target)
				: this.transportFactory.buildSse(target, authorization, customHeaders);
	}

	/**
	 * Opens a streamable transport forwarding the inbound {@code Authorization} header
	 * and the headers named by {@code x-custom-auth-headers} (legacy no-profile path);
	 * falls back to the single-arg overload when nothing needs forwarding.
	 * @param target the resolved target URI
	 * @param customHeaders the custom headers (named by {@code x-custom-auth-headers}) to
	 * forward upstream, may be empty
	 * @return a configured streamable transport
	 */
	private McpClientTransport openStreamableWithInboundHeaders(final URI target,
			final Map<String, String> customHeaders) {
		final String authorization = inboundAuthorization();
		final boolean noHeaders = authorization == null && customHeaders.isEmpty();
		return noHeaders ? this.transportFactory.openStreamable(target)
				: this.transportFactory.openStreamable(target, authorization, customHeaders);
	}

	/**
	 * Maps the malformed-payload {@code 400}s onto the same explicit {@code error} JSON
	 * body the streamable and webflux endpoints serve. Without this advice Boot's
	 * {@code /error} dispatch answers with an empty body and the offending header shape
	 * never reaches the browser.
	 * @param ex the rejected request's status exception carrying the message
	 * @return the HTTP response entity carrying the explicit error body
	 */
	@ExceptionHandler(ResponseStatusException.class)
	private ResponseEntity<Object> statusException(final ResponseStatusException ex) {
		return ResponseEntity.status(ex.getStatusCode())
			.contentType(MediaType.APPLICATION_JSON)
			.body(Map.of("error", String.valueOf(ex.getReason())));
	}

	/**
	 * Reads the inbound {@code Authorization} header value, or {@code null} when absent.
	 * @return the forwarded {@code Authorization} value, or {@code null}
	 */
	private static String inboundAuthorization() {
		final HttpServletRequest request = currentRequest();
		return (request != null) ? request.getHeader("Authorization") : null;
	}

	/**
	 * Reads the custom headers named by the {@code x-custom-auth-headers} request header
	 * (a JSON array of header names, see {@link CustomHeaderNames}) and returns their
	 * inbound values, so they can be forwarded verbatim to the upstream MCP server.
	 * @param request the incoming request
	 * @return a map of custom header name → value (never {@code null})
	 * @throws IllegalArgumentException when the payload is present but malformed; the
	 * endpoints translate it into a 400 before any stream is opened
	 */
	private static Map<String, String> inboundCustomHeaders(final HttpServletRequest request) {
		return CustomHeaderNames.resolve((request != null) ? request.getHeader(CustomHeaderNames.HEADER) : null,
				(name) -> (request != null) ? request.getHeader(name) : null);
	}

	private static HttpServletRequest currentRequest() {
		final var attrs = RequestContextHolder.getRequestAttributes();
		return (attrs instanceof ServletRequestAttributes sra) ? sra.getRequest() : null;
	}

	/**
	 * Tokenize {@code command} into [exe, ...] and append shell-split {@code args}.
	 * @param command the executable command
	 * @param args optional whitespace-separated arguments
	 * @return the full argument vector
	 */
	private static List<String> parseArgv(final String command, final String args) {
		final List<String> argv = new java.util.ArrayList<>();
		argv.add(command.trim());
		if (args != null && !args.isBlank()) {
			// upstream uses shell-quote; we do a plain whitespace split — good enough
			// for the inspector "stdio target" form which accepts simple args.
			argv.addAll(Arrays.asList(args.trim().split("\\s+")));
		}
		return argv;
	}

	private Map<String, String> parseEnv(final String env) {
		if (env == null || env.isBlank()) {
			return Map.of();
		}
		try {
			final JsonNode node = this.objectMapper.readTree(env);
			final Map<String, String> out = new LinkedHashMap<>();
			node.properties().forEach((e) -> out.put(e.getKey(), e.getValue().asText()));
			return out;
		}
		catch (final Exception ex) {
			LOG.warn("proxy: ignoring malformed env JSON: {}", ex.toString());
			return new HashMap<>();
		}
	}

}
