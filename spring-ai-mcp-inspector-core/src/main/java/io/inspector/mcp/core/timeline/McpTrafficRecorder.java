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
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.json.JsonMapper;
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

	/**
	 * Per-member bound for classification metadata copied out of an oversized frame
	 * ({@code method}, tool name, request states, result flags, error members), in UTF-8
	 * bytes. Each copied member carries its own size bound independently of the body
	 * preview; larger values are stored as a character-boundary prefix plus the
	 * truncation marker.
	 */
	public static final long MAX_METADATA_FIELD_BYTES = 1024;

	/**
	 * Payload member holding the bounded preview of an oversized frame's body: the kept
	 * prefix plus the truncation marker.
	 */
	public static final String BODY_PREVIEW_FIELD = "bodyPreview";

	/**
	 * Serializes nodes exactly like {@link JsonNode#toString()} (the shared mapper's
	 * compact writer), streamed into a {@link BoundedCountingWriter} so byte counting
	 * never materializes a payload-sized text or a full UTF-8 byte array. Immutable and
	 * safe to share across recording threads; each call gets its own generator.
	 */
	private static final ObjectWriter NODE_TEXT_WRITER = JsonMapper.shared().writer();

	private final TimelineService timelineService;

	/**
	 * Maximum kept body prefix per stored frame, in UTF-8 bytes; frames above it are
	 * stored truncated (bounded classification members plus a bounded preview, the cap
	 * covering the preview's kept prefix, not the marker or the metadata). Resolved once
	 * at construction so recording threads always see one consistent cap.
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
	 * Records a terminal upstream transport error on a live proxy session (issue #426):
	 * appended by the proxy when the session transport surfaces a typed error that does
	 * not tear the session down (the SDK SSE size-cap {@code McpTransportException}), so
	 * the timeline shows the failure on the affected session instead of a silent break.
	 * Recorder-absent configurations simply never call this.
	 * @param sessionId the proxy session identifier the error belongs to (may be
	 * {@code null})
	 * @param errorClass the stable machine-readable discriminator of the error class
	 * (e.g. {@code sse_size_cap})
	 * @param message the verbatim typed error message
	 */
	public void recordSessionError(final String sessionId, final String errorClass, final String message) {
		final String correlationId = UUID.randomUUID().toString();
		final ObjectNode payload = JsonNodeFactory.instance.objectNode();
		payload.put("errorClass", errorClass);
		payload.put("message", message);
		final TimelineEvent event = new TimelineEvent(UUID.randomUUID().toString(), correlationId, sessionId,
				TimelineEventType.MCP_SESSION_ERROR, Instant.now(), payload);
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
	 * Resolves the payload state to store for {@code rawFrame}. Frames whose canonical
	 * serialization ({@link JsonNode#toString()} output) fits {@link #maxBodyBytes} are
	 * stored exactly as received. An oversized frame is stored truncated:
	 * <ul>
	 * <li>the payload stays an object and keeps the classification members consumers read
	 * ({@code method}; {@code params.name} and {@code params.requestState}; the
	 * {@code result} members {@code resultType}, {@code inputRequests},
	 * {@code requestState}, {@code isError}; the JSON-RPC {@code error} member), each
	 * bounded by {@link #MAX_METADATA_FIELD_BYTES} independently of the preview; the
	 * identity members ({@code params.name} and the {@code requestState} members) degrade
	 * to an explicit JSON null beyond that bound, never to bounded display text, so
	 * consumers cannot read a truncation marker as an exact join key;</li>
	 * <li>{@link #BODY_PREVIEW_FIELD} carries the bounded preview: a character-boundary
	 * prefix of at most {@code maxBodyBytes} UTF-8 bytes plus the
	 * {@code …[truncated: prefix X of N bytes]} marker.</li>
	 * </ul>
	 * The cap therefore covers the kept body prefix; the marker and the copied metadata
	 * live outside it, each with its own pinned bound. An oversized frame that is not a
	 * JSON object has no classification to preserve and degrades to the preview text node
	 * alone. The event always carries the original byte count {@code N}. Byte counting
	 * streams the canonical text through a {@link BoundedCountingWriter}: no
	 * payload-sized text or byte array is materialized.
	 * @param rawFrame the raw frame (may be {@code null})
	 * @return the stored payload state (never {@code null})
	 */
	private StoredFrame storedFrameOf(final JsonNode rawFrame) {
		if (rawFrame == null) {
			return StoredFrame.NULL_FRAME;
		}
		final BoundedCountingWriter body = new BoundedCountingWriter(this.maxBodyBytes);
		NODE_TEXT_WRITER.writeValue(body, rawFrame);
		if (!body.isOverBudget()) {
			return new StoredFrame(rawFrame, false, null);
		}
		final String preview = body.keptText() + truncationMarker(body.keptBytes(), body.totalBytes());
		if (!rawFrame.isObject()) {
			// No classifiable shape: degrade to the preview text node alone. The
			// event still carries truncated=true, so consumers can tell that
			// classification is unavailable rather than absent because the call
			// succeeded.
			return new StoredFrame(JsonNodeFactory.instance.stringNode(preview), true, body.totalBytes());
		}
		final ObjectNode stored = classificationOf(rawFrame);
		stored.put(BODY_PREVIEW_FIELD, preview);
		return new StoredFrame(stored, true, body.totalBytes());
	}

	/**
	 * Copies the small classification members that consumers read off a stored frame
	 * ({@code method}; {@code params.name} and {@code params.requestState}; the
	 * {@code result} members {@code resultType}, {@code inputRequests},
	 * {@code requestState} and {@code isError}; and the JSON-RPC {@code error} member)
	 * into a fresh object, so tool health classification, the timeline tool filter and
	 * the multi-round chain grouping keep working over truncated frames. Every copied
	 * member is bounded by {@link #MAX_METADATA_FIELD_BYTES} independently of the body
	 * preview. Identity members ({@code params.name} and the {@code requestState}
	 * members) are equality keys on the consumer side (tool grouping, chain threading):
	 * beyond the bound they are stored as an explicit JSON null instead of bounded
	 * display text, which consumers would read as an exact key and conflate distinct
	 * identities over. Members the frame did not carry are not invented; a classification
	 * that stays absent therefore means the original frame lacked it, not that truncation
	 * dropped it.
	 * @param frame the oversized frame (an object, never {@code null})
	 * @return the classification skeleton (never {@code null})
	 */
	private ObjectNode classificationOf(final JsonNode frame) {
		final ObjectNode stored = JsonNodeFactory.instance.objectNode();
		copyField(stored, "method", frame.get("method"));
		final JsonNode params = frame.get("params");
		if (params != null && params.isObject()) {
			final ObjectNode paramsCopy = stored.putObject("params");
			copyIdentityField(paramsCopy, "name", params.get("name"));
			copyIdentityField(paramsCopy, "requestState", params.get("requestState"));
		}
		final JsonNode result = frame.get("result");
		if (result != null && result.isObject()) {
			final ObjectNode resultCopy = stored.putObject("result");
			copyField(resultCopy, "resultType", result.get("resultType"));
			copyField(resultCopy, "inputRequests", result.get("inputRequests"));
			copyIdentityField(resultCopy, "requestState", result.get("requestState"));
			copyField(resultCopy, "isError", result.get("isError"));
		}
		final JsonNode error = frame.get("error");
		if (error != null && !error.isNull()) {
			copyErrorMember(stored, error);
		}
		return stored;
	}

	/**
	 * Copies the JSON-RPC {@code error} member preserving its object shape: the member's
	 * presence classifies a response as failed, and both the aggregator and the UI read
	 * it as an object. {@code code}, {@code message} and {@code data} are copied with
	 * their own bound; a non-object error member is stored as one bounded copy of its
	 * value.
	 * @param target the stored skeleton (must not be {@code null})
	 * @param error the original error member (must not be {@code null})
	 */
	private void copyErrorMember(final ObjectNode target, final JsonNode error) {
		if (!error.isObject()) {
			copyField(target, "error", error);
			return;
		}
		final ObjectNode errorCopy = target.putObject("error");
		copyField(errorCopy, "code", error.get("code"));
		copyField(errorCopy, "message", error.get("message"));
		copyField(errorCopy, "data", error.get("data"));
	}

	/**
	 * Copies one member into the stored skeleton, keeping the value intact when its
	 * canonical serialization fits {@link #MAX_METADATA_FIELD_BYTES} and storing a
	 * character-boundary prefix plus the truncation marker otherwise. JSON null and
	 * absent members are skipped.
	 * @param target the stored skeleton (must not be {@code null})
	 * @param name the member name (never {@code null})
	 * @param value the original member ({@code null} skips the copy)
	 */
	private void copyField(final ObjectNode target, final String name, final JsonNode value) {
		if (value == null || value.isNull()) {
			return;
		}
		target.set(name, boundedCopyOf(value, MAX_METADATA_FIELD_BYTES));
	}

	/**
	 * Copies one identity member into the stored skeleton: the exact value when its
	 * canonical serialization fits {@link #MAX_METADATA_FIELD_BYTES}, an explicit JSON
	 * null otherwise. Identity members ({@code params.name}, {@code params.requestState},
	 * {@code result.requestState}) are equality keys on the consumers' side (tool
	 * grouping, chain threading join), so a bounded display copy would still be read as
	 * an exact key there and could conflate identities sharing a prefix; the explicit
	 * null marks the identity as unavailable instead. JSON null and absent members are
	 * skipped.
	 * @param target the stored skeleton (must not be {@code null})
	 * @param name the member name (never {@code null})
	 * @param value the original member ({@code null} skips the copy)
	 */
	private void copyIdentityField(final ObjectNode target, final String name, final JsonNode value) {
		if (value == null || value.isNull()) {
			return;
		}
		final BoundedCountingWriter out = new BoundedCountingWriter(MAX_METADATA_FIELD_BYTES);
		NODE_TEXT_WRITER.writeValue(out, value);
		if (out.isOverBudget()) {
			target.putNull(name);
		}
		else {
			target.set(name, value);
		}
	}

	/**
	 * Returns {@code value} unchanged when its canonical serialization fits
	 * {@code maxBytes}, otherwise a text node holding a character-boundary prefix plus
	 * the truncation marker, so copied metadata carries its own size bound.
	 * @param value the node to copy (never {@code null})
	 * @param maxBytes the bound in UTF-8 bytes
	 * @return the bounded copy (never {@code null})
	 */
	private JsonNode boundedCopyOf(final JsonNode value, final long maxBytes) {
		final BoundedCountingWriter out = new BoundedCountingWriter(maxBytes);
		NODE_TEXT_WRITER.writeValue(out, value);
		if (!out.isOverBudget()) {
			return value;
		}
		return JsonNodeFactory.instance
			.stringNode(out.keptText() + truncationMarker(out.keptBytes(), out.totalBytes()));
	}

	/**
	 * Builds the truncation marker appended to every bounded preview. It quotes the kept
	 * and the original UTF-8 byte counts of the canonical serialization; both are
	 * measured by the same conservative width table as the kept prefix itself.
	 * @param prefixBytes the UTF-8 byte count of the kept prefix
	 * @param totalBytes the UTF-8 byte count of the original text
	 * @return the marker (never {@code null})
	 */
	private static String truncationMarker(final long prefixBytes, final long totalBytes) {
		return "…[truncated: prefix " + prefixBytes + " of " + totalBytes + " bytes]";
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
	 * @param payload the node to store: the frame itself, the classification object with
	 * {@code bodyPreview}, or the preview text node alone for frames that are not JSON
	 * objects
	 * @param truncated whether {@code payload} is a bounded representation of an
	 * oversized frame
	 * @param originalBodyBytes the UTF-8 size of the original frame's canonical
	 * serialization in bytes, set only when {@code truncated}
	 */
	private record StoredFrame(JsonNode payload, boolean truncated, Long originalBodyBytes) {

		static final StoredFrame NULL_FRAME = new StoredFrame(null, false, null);

	}

	/**
	 * Streaming writer that counts the UTF-8 bytes of the text written through it while
	 * retaining only a character-boundary prefix of at most the configured byte budget:
	 * counting never materializes the full text or a full byte array. Byte widths follow
	 * the standard UTF-8 table; an unpaired surrogate counts as its CESU-8 width of
	 * {@code 3}, which only ever over-counts malformed input (a later encoding replaces
	 * it with a single byte) and keeps the retained prefix on the safe side of the
	 * budget.
	 */
	private static final class BoundedCountingWriter extends java.io.Writer {

		private final long maxBytes;

		private final StringBuilder kept = new StringBuilder();

		private long keptBytes;

		private long totalBytes;

		private int pendingHighSurrogate = -1;

		BoundedCountingWriter(final long maxBytes) {
			this.maxBytes = maxBytes;
		}

		@Override
		public void write(final int c) {
			writeChar((char) c);
		}

		@Override
		public void write(final char[] cbuf, final int off, final int len) {
			for (int i = off; i < off + len; i++) {
				writeChar(cbuf[i]);
			}
		}

		@Override
		public void write(final String str) {
			final int length = str.length();
			for (int i = 0; i < length; i++) {
				writeChar(str.charAt(i));
			}
		}

		@Override
		public void flush() {
			// In-memory only; nothing to flush.
		}

		@Override
		public void close() {
			// A high surrogate split from its pair by a chunk boundary ends here.
			if (this.pendingHighSurrogate != -1) {
				final int high = this.pendingHighSurrogate;
				this.pendingHighSurrogate = -1;
				countUnpaired(high);
			}
		}

		/**
		 * Returns whether anything beyond the budget was written, i.e. the text is larger
		 * than the budget and only a prefix was retained.
		 * @return {@code true} when the text exceeded the budget
		 */
		boolean isOverBudget() {
			return this.totalBytes > this.maxBytes;
		}

		/**
		 * Returns the retained prefix text (never {@code null}).
		 * @return the characters that fit the budget, whole code points only
		 */
		String keptText() {
			return this.kept.toString();
		}

		/**
		 * Returns the UTF-8 byte count of the retained prefix.
		 * @return the kept byte count
		 */
		long keptBytes() {
			return this.keptBytes;
		}

		/**
		 * Returns the UTF-8 byte count of the entire text written, retained or not.
		 * @return the total byte count
		 */
		long totalBytes() {
			return this.totalBytes;
		}

		private void writeChar(final char c) {
			if (this.pendingHighSurrogate != -1) {
				final int high = this.pendingHighSurrogate;
				this.pendingHighSurrogate = -1;
				if (Character.isLowSurrogate(c)) {
					countCodePoint(Character.toCodePoint((char) high, c));
					return;
				}
				countUnpaired(high);
			}
			if (Character.isHighSurrogate(c)) {
				this.pendingHighSurrogate = c;
				return;
			}
			if (Character.isLowSurrogate(c)) {
				countUnpaired(c);
				return;
			}
			countCodePoint(c);
		}

		private void countUnpaired(final int surrogate) {
			this.totalBytes += 3;
			keep(surrogate, 3);
		}

		private void countCodePoint(final int codePoint) {
			final int width = utf8ByteWidth(codePoint);
			this.totalBytes += width;
			keep(codePoint, width);
		}

		private void keep(final int codePoint, final int width) {
			// The decision must use the stream position (totalBytes, which counts every
			// byte written so far), not the kept sum: comparing against the kept sum
			// would
			// re-admit later narrow characters after a wide character crossed the budget,
			// producing a retained text that is no longer a prefix.
			if (this.totalBytes <= this.maxBytes) {
				this.kept.appendCodePoint(codePoint);
				this.keptBytes += width;
			}
		}

	}

}
