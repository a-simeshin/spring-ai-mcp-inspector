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

package io.inspector.mcp.core.timeline;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import io.inspector.mcp.core.protocol.ProtocolRevision;
import io.inspector.mcp.core.protocol.ProtocolRevision.CompatibilityResult;

public final class McpTrafficRecorder {

	private static final Logger LOG = LoggerFactory.getLogger(McpTrafficRecorder.class);

	/** MDC key where the correlation ID is stored. */
	static final String MDC_CORRELATION_ID = "mcp.correlationId";

	/** Maximum number of pending request→response correlations before eviction. */
	static final int MAX_PENDING_CORRELATIONS = 1000;

	/**
	 * Default cap on the stored body of one recorded frame, in UTF-8 bytes (the
	 * {@code spring.ai.mcp.inspector.timeline.max-body-bytes} default).
	 */
	public static final long DEFAULT_MAX_BODY_BYTES = 64L * 1024;

	private final TimelineService timelineService;

	/**
	 * Maximum stored body size in UTF-8 bytes; frames above it are stored as a
	 * character-boundary prefix plus a truncation marker. Resolved once at construction
	 * so recording threads always see one consistent cap.
	 */
	private final long maxBodyBytes;

	/**
	 * Pending request→response correlations, ordered by insertion. When the map exceeds
	 * {@link #MAX_PENDING_CORRELATIONS} the eldest entry is evicted automatically via
	 * {@link LinkedHashMap#removeEldestEntry}.
	 */
	private final LinkedHashMap<CorrelationKey, PendingCorrelation> requestCorrelations;

	/**
	 * Pending progress-token → correlation mappings, session-scoped and TTL-free (cleared
	 * on response/close).
	 */
	private final ConcurrentHashMap<String, String> progressCorrelations = new ConcurrentHashMap<>();

	/**
	 * Guards all access to {@link #requestCorrelations}, which is a non-thread-safe
	 * {@link LinkedHashMap}.
	 */
	private final Object pendingLock = new Object();

	/**
	 * Creates a new traffic recorder with the default body-size cap.
	 * @param timelineService the backing store (must not be {@code null})
	 */
	public McpTrafficRecorder(final TimelineService timelineService) {
		this(timelineService, DEFAULT_MAX_BODY_BYTES);
	}

	/**
	 * Creates a new traffic recorder with a body-size cap.
	 * @param timelineService the backing store (must not be {@code null})
	 * @param maxBodyBytes maximum stored body size in UTF-8 bytes; values {@code <= 0}
	 * fall back to {@link #DEFAULT_MAX_BODY_BYTES} with a warning
	 */
	public McpTrafficRecorder(final TimelineService timelineService, final long maxBodyBytes) {
		if (timelineService == null) {
			throw new IllegalArgumentException("timelineService must not be null");
		}
		if (maxBodyBytes <= 0) {
			LOG.warn(
					"spring.ai.mcp.inspector.timeline.max-body-bytes={} is not positive; using the default of {} bytes",
					maxBodyBytes, DEFAULT_MAX_BODY_BYTES);
			this.maxBodyBytes = DEFAULT_MAX_BODY_BYTES;
		}
		else {
			this.maxBodyBytes = maxBodyBytes;
		}
		this.timelineService = timelineService;
		this.requestCorrelations = new LinkedHashMap<>() {
			@Override
			protected boolean removeEldestEntry(final Map.Entry<CorrelationKey, PendingCorrelation> eldest) {
				if (size() > MAX_PENDING_CORRELATIONS) {
					evictProgress(eldest.getKey(), eldest.getValue());
					return true;
				}
				return false;
			}
		};
	}

	/**
	 * Records an outbound (browser → target) JSON-RPC message.
	 *
	 * <p>
	 * For requests with an {@code id}, a UUID correlation ID is generated and stored for
	 * response matching. For notifications (no {@code id}), a correlation ID is generated
	 * per-event.
	 * @param sessionId the proxy session identifier (may be {@code null})
	 * @param message the typed JSON-RPC message to record (must not be {@code null})
	 * @param rawFrame the raw JSON frame as received (may be {@code null})
	 */
	public void recordOutbound(final String sessionId, final JSONRPCMessage message, final JsonNode rawFrame) {
		if (message == null) {
			return;
		}
		if (message instanceof JSONRPCRequest request) {
			final Object id = request.id();
			final String correlationId = UUID.randomUUID().toString();
			final String requestedProtocolVersion = requestedProtocolVersionOf(rawFrame);
			if (id != null) {
				storePending(new CorrelationKey(sessionId, id), correlationId, progressTokenOf(rawFrame),
						requestedProtocolVersion);
			}
			final StoredFrame stored = storedFrameOf(rawFrame);
			final TimelineEvent event = new TimelineEvent(UUID.randomUUID().toString(), correlationId, sessionId,
					TimelineEventType.MCP_JSONRPC_REQUEST, Instant.now(), stored.payload(), stored.truncated(),
					stored.originalBodyBytes());
			appendWithMdc(correlationId, event);
		}
		else if (message instanceof JSONRPCNotification) {
			final String correlationId = UUID.randomUUID().toString();
			final StoredFrame stored = storedFrameOf(rawFrame);
			final TimelineEvent event = new TimelineEvent(UUID.randomUUID().toString(), correlationId, sessionId,
					TimelineEventType.MCP_JSONRPC_NOTIFICATION, Instant.now(), stored.payload(), stored.truncated(),
					stored.originalBodyBytes());
			appendWithMdc(correlationId, event);
		}
		else {
			LOG.debug("traffic: unexpected outbound message type: {}", message.getClass().getSimpleName());
		}
	}

	/**
	 * Records an inbound (target → browser) JSON-RPC message.
	 *
	 * <p>
	 * For responses, the correlation ID is recovered from the stored mapping by the
	 * JSON-RPC message ID, then cleaned up.
	 * @param sessionId the proxy session identifier (may be {@code null})
	 * @param message the typed JSON-RPC message to record (must not be {@code null})
	 * @param rawFrame the raw JSON frame as serialised for the browser (may be
	 * {@code null})
	 */
	public void recordInbound(final String sessionId, final JSONRPCMessage message, final JsonNode rawFrame) {
		if (message == null) {
			return;
		}
		if (message instanceof JSONRPCResponse response) {
			final Object id = response.id();
			final CorrelationKey key = (id != null) ? new CorrelationKey(sessionId, id) : null;
			final PendingCorrelation pending;
			synchronized (this.pendingLock) {
				pending = (key != null) ? this.requestCorrelations.remove(key) : null;
			}
			if (pending != null) {
				evictProgress(key, pending);
			}
			final String correlationId = (pending != null) ? pending.correlationId() : null;
			if (correlationId == null) {
				// No matching request recorded (e.g. server-initiated response),
				// or the event was evicted. Fallback to a fresh ID.
				LOG.debug("traffic: no correlation for response id={}", id);
			}
			final String effectiveCorrelationId = (correlationId != null) ? correlationId
					: UUID.randomUUID().toString();
			final JsonNode enrichedFrame = (pending != null && pending.requestedProtocolVersion() != null
					&& rawFrame instanceof ObjectNode objFrame)
							? enrichProtocolNegotiation(objFrame, pending.requestedProtocolVersion()) : rawFrame;
			final StoredFrame stored = storedFrameOf(enrichedFrame);
			final TimelineEvent event = new TimelineEvent(UUID.randomUUID().toString(), effectiveCorrelationId,
					sessionId, TimelineEventType.MCP_JSONRPC_RESPONSE, Instant.now(), stored.payload(),
					stored.truncated(), stored.originalBodyBytes());
			appendWithMdc(effectiveCorrelationId, event);
		}
		else if (message instanceof JSONRPCNotification notification) {
			// Server-initiated progress frames are the streaming events of an in-flight
			// call: route them through recordStreamEvent with the originating call's
			// correlation when the progress token matches. Any other notification is a
			// plain MCP_JSONRPC_NOTIFICATION.
			if ("notifications/progress".equals(notification.method())) {
				final String token = progressTokenOf(rawFrame);
				final String correlationId = (token != null) ? lookupProgressCorrelation(sessionId, token) : null;
				recordStreamEvent(sessionId, correlationId, rawFrame);
				return;
			}
			final String correlationId = UUID.randomUUID().toString();
			final StoredFrame stored = storedFrameOf(rawFrame);
			final TimelineEvent event = new TimelineEvent(UUID.randomUUID().toString(), correlationId, sessionId,
					TimelineEventType.MCP_JSONRPC_NOTIFICATION, Instant.now(), stored.payload(), stored.truncated(),
					stored.originalBodyBytes());
			appendWithMdc(correlationId, event);
		}
		else {
			LOG.debug("traffic: unexpected inbound message type: {}", message.getClass().getSimpleName());
		}
	}

	/**
	 * Records a stream event (e.g. an SSE chunk from a streamable-HTTP transport) with a
	 * fresh correlation id.
	 * @param sessionId the proxy session identifier (may be {@code null})
	 * @param payload the stream event payload (may be {@code null})
	 */
	public void recordStreamEvent(final String sessionId, final JsonNode payload) {
		recordStreamEvent(sessionId, null, payload);
	}

	/**
	 * Records a stream event, preserving the correlation of the originating call when
	 * known so the frame links to its request/response pair on the timeline.
	 * @param sessionId the proxy session identifier (may be {@code null})
	 * @param originatingCorrelationId correlation id of the in-flight call this frame
	 * belongs to, or {@code null} to generate a fresh one
	 * @param payload the stream event payload (may be {@code null})
	 */
	public void recordStreamEvent(final String sessionId, final String originatingCorrelationId,
			final JsonNode payload) {
		final String correlationId = (originatingCorrelationId != null) ? originatingCorrelationId
				: UUID.randomUUID().toString();
		final StoredFrame stored = storedFrameOf(payload);
		final TimelineEvent event = new TimelineEvent(UUID.randomUUID().toString(), correlationId, sessionId,
				TimelineEventType.MCP_STREAM_EVENT, Instant.now(), stored.payload(), stored.truncated(),
				stored.originalBodyBytes());
		appendWithMdc(correlationId, event);
	}

	/**
	 * Records a failed connect attempt (issue #250): appended by the proxy right after
	 * the failure was classified and the optional SSE probe ran. Recorder-absent
	 * configurations simply never call this.
	 * @param sessionId the proxy session identifier of the failed attempt (may be
	 * {@code null})
	 * @param reason the wire reason of the classified failure
	 * @param hintKind the hint kind attached to the {@code MCP_CONNECT_FAILED} payload,
	 * or {@code null}
	 * @param probedPaths the request paths the SSE probe touched (empty when it did not
	 * run)
	 * @param probeOutcome the probe outcome ({@code alive}, {@code dead}, {@code
	 * timeout} or {@code not_run})
	 * @param url the target URL the connect attempted
	 */
	public void recordConnectFailed(final String sessionId, final String reason, final String hintKind,
			final List<String> probedPaths, final String probeOutcome, final String url) {
		final String correlationId = UUID.randomUUID().toString();
		final ObjectNode payload = JsonNodeFactory.instance.objectNode();
		payload.put("reason", reason);
		payload.put("hintKind", hintKind);
		final ArrayNode paths = payload.putArray("probedPaths");
		probedPaths.forEach(paths::add);
		payload.put("probeOutcome", probeOutcome);
		payload.put("url", url);
		final TimelineEvent event = new TimelineEvent(UUID.randomUUID().toString(), correlationId, sessionId,
				TimelineEventType.MCP_CONNECT_FAILED, Instant.now(), payload);
		appendWithMdc(correlationId, event);
	}

	/**
	 * Appends {@code event} to the timeline with {@code correlationId} in the MDC, then
	 * restores the prior MDC value. Restoration happens in a {@code finally} block: a
	 * throwing {@link TimelineService} must never leak the recorder's correlation into
	 * the calling thread's MDC, and must not hide it either.
	 * @param correlationId the correlation id to expose in the MDC during the append
	 * @param event the timeline event to append
	 */
	private void appendWithMdc(final String correlationId, final TimelineEvent event) {
		final String priorMdc = MDC.get(MDC_CORRELATION_ID);
		MDC.put(MDC_CORRELATION_ID, correlationId);
		try {
			this.timelineService.append(event);
		}
		finally {
			if (priorMdc != null) {
				MDC.put(MDC_CORRELATION_ID, priorMdc);
			}
			else {
				MDC.remove(MDC_CORRELATION_ID);
			}
		}
	}

	/**
	 * Returns the number of pending request→response correlations awaiting their matching
	 * response. Exposed for testing.
	 * @return the number of pending correlations
	 */
	public int pendingCorrelations() {
		synchronized (this.pendingLock) {
			return this.requestCorrelations.size();
		}
	}

	/**
	 * Stores a pending request correlation, keeping the map bounded. An
	 * {@link LinkedHashMap#removeEldestEntry} override on the map itself handles
	 * oldest-first eviction atomically when the map exceeds capacity, so no separate scan
	 * is needed.
	 * @param key the session-scoped request key
	 * @param correlationId the generated correlation id
	 * @param progressToken the request's progress token text, may be {@code null}
	 * @param requestedProtocolVersion the protocol version the client requested in the
	 * initialize params, or {@code null} for non-initialize requests
	 */
	private void storePending(final CorrelationKey key, final String correlationId, final String progressToken,
			final String requestedProtocolVersion) {
		final PendingCorrelation value = new PendingCorrelation(correlationId, progressToken, requestedProtocolVersion);
		synchronized (this.pendingLock) {
			this.requestCorrelations.put(key, value);
		}
		if (progressToken != null) {
			this.progressCorrelations.put(keyOf(key.sessionId(), progressToken), correlationId);
		}
	}

	private void evictProgress(final CorrelationKey key, final PendingCorrelation value) {
		if (value.progressToken() != null) {
			// best-effort: a stale token lookup simply falls back to a fresh id
			this.progressCorrelations.remove(keyOf(key.sessionId(), value.progressToken()));
		}
	}

	/**
	 * Drops every pending correlation recorded for {@code sessionId}. Invoked by the
	 * proxy when a session closes so abandoned requests leave no residue.
	 * @param sessionId the closed proxy session identifier (may be {@code null})
	 */
	public void clearSession(final String sessionId) {
		if (sessionId == null) {
			return;
		}
		synchronized (this.pendingLock) {
			this.requestCorrelations.keySet().removeIf((key) -> key.sessionId().equals(sessionId));
		}
		this.progressCorrelations.keySet().removeIf((token) -> token.startsWith(sessionId + "\u0000"));
	}

	/**
	 * Extracts {@code params._meta.progressToken} as a normalised string from a raw
	 * JSON-RPC frame.
	 * @param frame the raw frame (may be {@code null})
	 * @return the token text, or {@code null} when absent or non-scalar
	 */
	private static String progressTokenOf(final JsonNode frame) {
		if (frame == null) {
			return null;
		}
		// Outbound requests carry the token in params._meta.progressToken; the
		// notifications/progress frame carries it directly at params.progressToken.
		JsonNode token = frame.path("params").path("_meta").path("progressToken");
		if (!token.isValueNode()) {
			token = frame.path("params").path("progressToken");
		}
		if (!token.isValueNode()) {
			return null;
		}
		return token.asText();
	}

	/**
	 * Extracts {@code params.protocolVersion} from a raw JSON-RPC request frame. Only the
	 * {@code initialize} method carries this field, so a non-null result identifies an
	 * initialize request.
	 * @param frame the raw frame (may be {@code null})
	 * @return the protocol version text, or {@code null} when absent or non-scalar
	 */
	private static String requestedProtocolVersionOf(final JsonNode frame) {
		if (frame == null) {
			return null;
		}
		if (!"initialize".equals(frame.path("method").asText())) {
			return null;
		}
		final JsonNode version = frame.path("params").path("protocolVersion");
		return version.isValueNode() ? version.asText() : null;
	}

	/**
	 * Enriches a deep copy of a raw JSON-RPC response frame with a synthetic
	 * {@code _protocolNegotiation} key when the response carries a negotiated protocol
	 * version. The enrichment is additive and cannot collide with real JSON-RPC fields
	 * (which never use the {@code _} prefix). The original frame is never mutated: the
	 * caller forwards the same {@code ObjectNode} to the browser, and the MCP SDK
	 * validates responses with a strict schema that rejects unknown fields.
	 * @param responseFrame the raw response frame (must be an {@code ObjectNode})
	 * @param requestedVersion the protocol version the client requested
	 * @return a deep copy enriched when applicable, or the original when enrichment does
	 * not apply
	 */
	private static ObjectNode enrichProtocolNegotiation(final ObjectNode responseFrame, final String requestedVersion) {
		final JsonNode resultNode = responseFrame.get("result");
		if (resultNode == null || !resultNode.isObject()) {
			return responseFrame;
		}
		final JsonNode negotiatedNode = resultNode.get("protocolVersion");
		if (negotiatedNode == null || !negotiatedNode.isValueNode()) {
			return responseFrame;
		}
		final String negotiatedVersion = negotiatedNode.asText();
		final CompatibilityResult compatibility = ProtocolRevision.check(requestedVersion, negotiatedVersion);
		final ObjectNode copy = responseFrame.deepCopy();
		final ObjectNode negotiation = JsonNodeFactory.instance.objectNode();
		negotiation.put("requested", requestedVersion);
		negotiation.put("negotiated", negotiatedVersion);
		negotiation.put("severity", compatibility.severity().name());
		final var affectedArray = negotiation.putArray("affectedMethods");
		for (final String method : compatibility.affectedMethods()) {
			affectedArray.add(method);
		}
		negotiation.put("summary", compatibility.summary());
		copy.set("_protocolNegotiation", negotiation);
		return copy;
	}

	/**
	 * Looks up the correlation registered for a progress token; falls back to the
	 * per-session map when no session id is known.
	 * @param sessionId the proxy session identifier (may be {@code null})
	 * @param token the progress token text
	 * @return the originating correlation id, or {@code null} when unknown
	 */
	private String lookupProgressCorrelation(final String sessionId, final String token) {
		final String key = (sessionId != null) ? keyOf(sessionId, token) : null;
		if (key != null) {
			final String found = this.progressCorrelations.get(key);
			if (found != null) {
				return found;
			}
		}
		return this.progressCorrelations.get(keyOf("", token));
	}

	private static String keyOf(final String sessionId, final String token) {
		// NUL separator keeps (s,"a\0b") distinct from ("s\0a","b")
		return sessionId + "\u0000" + token;
	}

	/**
	 * Resolves the payload state to store for {@code rawFrame}: the frame itself when its
	 * UTF-8 encoding fits {@link #maxBodyBytes}, otherwise a text node holding a
	 * character-boundary prefix plus the {@code …[truncated: prefix X of N bytes]}
	 * marker. Frames at or below the cap are stored exactly as received.
	 * @param rawFrame the raw frame (may be {@code null})
	 * @return the stored payload state (never {@code null})
	 */
	private StoredFrame storedFrameOf(final JsonNode rawFrame) {
		if (rawFrame == null) {
			return StoredFrame.NULL_FRAME;
		}
		final byte[] frameBytes = rawFrame.toString().getBytes(StandardCharsets.UTF_8);
		if (frameBytes.length <= this.maxBodyBytes) {
			return new StoredFrame(rawFrame, false, null);
		}
		// Round-trip through UTF-8 so the prefix and the marker quote sizes of the
		// exact text that gets stored (lone surrogates are replaced, not measured).
		final String json = new String(frameBytes, StandardCharsets.UTF_8);
		final String prefix = utf8PrefixOf(json, this.maxBodyBytes);
		final long prefixBytes = prefix.getBytes(StandardCharsets.UTF_8).length;
		final String marker = "…[truncated: prefix " + prefixBytes + " of " + frameBytes.length + " bytes]";
		return new StoredFrame(JsonNodeFactory.instance.stringNode(prefix + marker), true, (long) frameBytes.length);
	}

	/**
	 * Returns the longest prefix of {@code text} whose UTF-8 encoding is at most
	 * {@code maxBytes} bytes, cutting at code-point boundaries so surrogate pairs and
	 * multi-byte characters are never split.
	 * @param text the full text (never {@code null})
	 * @param maxBytes the maximum number of UTF-8 bytes to keep
	 * @return the prefix (never {@code null})
	 */
	private static String utf8PrefixOf(final String text, final long maxBytes) {
		long bytes = 0;
		int index = 0;
		while (index < text.length()) {
			final int codePoint = text.codePointAt(index);
			final int width = utf8ByteWidth(codePoint);
			if (bytes + width > maxBytes) {
				break;
			}
			bytes += width;
			index += Character.charCount(codePoint);
		}
		return text.substring(0, index);
	}

	/**
	 * Returns the number of UTF-8 bytes {@code codePoint} encodes. Surrogate code points
	 * report their CESU-8 width of {@code 3}, which only ever over-counts malformed input
	 * and keeps the prefix on the safe side of the cap.
	 * @param codePoint the code point to measure
	 * @return {@code 1}, {@code 2}, {@code 3} or {@code 4}
	 */
	private static int utf8ByteWidth(final int codePoint) {
		if (codePoint < 0x80) {
			return 1;
		}
		if (codePoint < 0x800) {
			return 2;
		}
		if (codePoint < 0x10000) {
			return 3;
		}
		return 4;
	}

	/**
	 * A session-scoped correlation key. Uses {@code (sessionId, requestId)} so that two
	 * proxy sessions with the same JSON-RPC id do not collide.
	 *
	 * @param sessionId the proxy session identifier, normalised to empty when
	 * {@code null}
	 * @param requestId the JSON-RPC message id
	 */
	record CorrelationKey(String sessionId, Object requestId) {

		CorrelationKey {
			// Normalise null sessionId to empty string so the map key is consistent
			sessionId = (sessionId != null) ? sessionId : "";
		}

	}

	/**
	 * A pending request correlation with the bookkeeping needed for bounded storage.
	 *
	 * @param correlationId the generated correlation id
	 * @param progressToken the request's {@code params._meta.progressToken} text, may be
	 * {@code null}
	 * @param requestedProtocolVersion the protocol version the client requested in the
	 * initialize params, or {@code null} for non-initialize requests
	 */
	record PendingCorrelation(String correlationId, String progressToken, String requestedProtocolVersion) {

	}

	/**
	 * The payload state resolved for a raw frame before it is stored.
	 *
	 * @param payload the node to store (the frame itself, or the truncated prefix text)
	 * @param truncated whether {@code payload} is a truncation prefix
	 * @param originalBodyBytes the UTF-8 size of the original frame in bytes, set only
	 * when {@code truncated}
	 */
	private record StoredFrame(JsonNode payload, boolean truncated, Long originalBodyBytes) {

		static final StoredFrame NULL_FRAME = new StoredFrame(null, false, null);

	}

}
