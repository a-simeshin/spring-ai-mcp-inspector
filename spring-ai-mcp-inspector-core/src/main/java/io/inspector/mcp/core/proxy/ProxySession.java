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

package io.inspector.mcp.core.proxy;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

/**
 * A single inspector-proxy session: pairs a browser-facing SSE/HTTP channel with an
 * upstream {@link McpClientTransport} that talks to the target MCP server.
 *
 * <p>
 * The session is a pure JSON-RPC frame relay. Two unicast sinks shuttle frames between
 * the two halves:
 *
 * <ul>
 * <li>{@link #browserToTarget}: frames the browser POSTs in are pushed here; a subscriber
 * forwards each to {@link McpClientTransport#sendMessage(JSONRPCMessage)}.</li>
 * <li>{@link #targetToBrowser}: the handler registered on
 * {@link McpClientTransport#connect(java.util.function.Function)} emits every inbound
 * message here; the SSE endpoint streams it to the browser.</li>
 * </ul>
 *
 * <p>
 * {@code browserToTarget} uses {@link Sinks.Many#unicast()} because exactly one
 * subscriber consumes it (the {@link McpProxy#start(ProxySession)} pump that forwards
 * each frame to {@link McpClientTransport#sendMessage(JSONRPCMessage)}).
 *
 * <p>
 * {@code targetToBrowser} uses
 * {@link reactor.core.publisher.Sinks.MulticastReplaySpec#limit(int)} — a bounded-replay
 * multicast sink — because the Streamable-HTTP transport needs two concurrent
 * subscribers:
 *
 * <ul>
 * <li>the long-lived {@code GET /mcp} SSE stream that pushes server-originated frames to
 * the browser, and</li>
 * <li>per-request {@code POST /mcp} awaiters that subscribe with an {@code id}-matching
 * filter to capture the JSON-RPC response that the upstream MCP server emits in reply to
 * a request frame.</li>
 * </ul>
 *
 * <p>
 * The replay buffer (256 frames) means a late {@code POST} subscriber still sees a frame
 * that already arrived from the upstream before the controller had time to subscribe. For
 * the SSE proxy (single subscriber on {@code /sse}) the multi-subscriber sink is a strict
 * superset of the previous unicast contract.
 *
 * <p>
 * Calls to {@link Sinks#tryEmitNext(Object)} are idempotent on failure — the result is
 * logged but not surfaced to the producer.
 *
 * <p>
 * The session is closed via {@link #close()} which:
 *
 * <ol>
 * <li>marks the session closed (idempotent via {@link AtomicBoolean}),</li>
 * <li>fires {@link #closeSignal()} so every browser-facing stream terminates,</li>
 * <li>completes both sinks so subscribers tear down,</li>
 * <li>calls {@code closeGracefully()} on the upstream transport.</li>
 * </ol>
 *
 * @author Artem Simeshin
 */
public final class ProxySession {

	private static final Logger LOG = LoggerFactory.getLogger(ProxySession.class);

	/**
	 * Upper bound on the upstream {@code closeGracefully()} wait — see {@link #close()}.
	 */
	private static final Duration UPSTREAM_CLOSE_TIMEOUT = Duration.ofSeconds(5);

	/**
	 * Bound on the {@code FAIL_NON_SERIALIZED} retry spin in
	 * {@link #emitFromBrowser(JsonNode)} and {@link #tryEmitAnswerFrame(JsonNode)}. The
	 * contended critical section is a CAS (the browserToTarget subscriber off-loads the
	 * actual send), so the spin resolves in microseconds; the bound only stops a
	 * pathological holder from pinning a non-blocking thread.
	 */
	private static final Duration EMIT_SPIN_BUDGET = Duration.ofSeconds(1);

	/**
	 * Replay limit both stacks build the {@code targetToBrowser} sink with
	 * ({@code Sinks.many().replay().limit(...)}): the WebMVC and WebFlux controllers
	 * derive the sink's replay buffer from it, and the per-session consumed-answer
	 * bookkeeping is bounded by the same value. A consumed-answer marker only has to
	 * outlive its frame's stay in the replay buffer, because only buffered frames can be
	 * offered to a later awaiter a second time. Equal capacities alone do not prove that,
	 * so the marker is tied to the frame's replay entry: it is removed when the frame's
	 * publication index leaves the window (see
	 * {@link #evictAnswerFramesOutOfReplayWindow()}), which follows the sink's own
	 * eviction order exactly.
	 */
	public static final int REPLAY_BUFFER_LIMIT = 256;

	/**
	 * Bound on the pending-delivery backlog between {@link #emitFromTarget(JsonNode)}
	 * acceptance and the sink append. Delivery runs outside {@link #answerFrameLock}, so
	 * a stalled browser write parks the drainer while further frames keep arriving:
	 * without an explicit cap the backlog would retain frames for as long as the stall
	 * lasts. At the bound the frame is terminally rejected exactly like an emission into
	 * a cancelled or completed sink: the caller reports rejection and the matched awaiter
	 * runs into the streamable-request timeout. Already-queued frames keep their
	 * publication order, and shutdown stays independent of the backlog: {@link #close()}
	 * clears the queue without waiting for it to drain. Sized to one replay window: a
	 * backlog beyond {@link #REPLAY_BUFFER_LIMIT} frames can never be replayed to a late
	 * awaiter once appended, so holding more buys nothing.
	 */
	public static final int PENDING_DELIVERY_LIMIT = REPLAY_BUFFER_LIMIT;

	/** Web-app session identifier. Random UUID by default. */
	private final String sessionId;

	/** Upstream transport to the target MCP server (SSE / Streamable / Stdio). */
	private final McpClientTransport targetTransport;

	/**
	 * Frames from browser → target. Subscriber forwards to
	 * {@link McpClientTransport#sendMessage(JSONRPCMessage)}.
	 */
	private final Sinks.Many<JsonNode> browserToTarget;

	/**
	 * Frames from target → browser. SSE endpoint streams these out as
	 * {@code event: message data: <json>} blocks.
	 */
	private final Sinks.Many<JsonNode> targetToBrowser;

	/** Optional MCP session id captured from the upstream transport's response. */
	private volatile String upstreamSessionId;

	/** Upstream target URI resolved at open time, for D5-redacted error DTO urls. */
	private volatile URI targetUri;

	/**
	 * True once this session's initialize response was augmented with a proxy-injected
	 * {@code capabilities.tasks} capability. Only such sessions get their
	 * {@code tasks/get}, {@code tasks/list} and {@code tasks/cancel} requests answered
	 * locally by the proxy: a session whose upstream advertised its own tasks capability
	 * keeps the plain relay, so third-party task servers are never hijacked by the local
	 * task registry. See the proxy controllers' interception paths.
	 */
	private volatile boolean tasksInterceptionEnabled;

	/**
	 * Owning browser-session id of the bound auth profile; {@code null} when the session
	 * carries no profile.
	 */
	private volatile String ownerId;

	/**
	 * Bound auth-profile id; {@code null} when the session carries no profile.
	 */
	private volatile String profileId;

	/**
	 * Live {@code Authorization} header value read by the upstream transport's request
	 * customizer; updated by the OAuth2 one-retry path after a token refresh so the
	 * retried call carries the fresh token without rebuilding the transport.
	 */
	private final AtomicReference<String> authorizationRef;

	/**
	 * Set once the legacy-session WARN has been logged for this session; guards against
	 * log flooding when the same unbound session is accessed repeatedly.
	 */
	private final AtomicBoolean legacyAccessWarned = new AtomicBoolean();

	/**
	 * Atomically marks the legacy-session WARN as logged for this session.
	 * @return {@code true} on the first call (caller should log), {@code false} on
	 * repeats
	 */
	public boolean markLegacyAccessWarned() {
		return this.legacyAccessWarned.compareAndSet(false, true);
	}

	/**
	 * Binds the session to an owner-scoped auth profile (D8). Called by the proxy
	 * controllers before the proxy pumps start; the registry uses the binding to clear
	 * the profile when the session closes.
	 * @param ownerId the owning browser-session id
	 * @param profileId the bound profile id
	 */
	public void bindProfile(final String ownerId, final String profileId) {
		this.ownerId = ownerId;
		this.profileId = profileId;
	}

	/**
	 * Returns the owning browser-session id of the bound auth profile.
	 * @return the owner id, or {@code null} when no profile is bound
	 */
	public String ownerId() {
		return this.ownerId;
	}

	/**
	 * Returns the bound auth-profile id.
	 * @return the bound profile id, or {@code null} when no profile is bound
	 */
	public String profileId() {
		return this.profileId;
	}

	/**
	 * Returns the live authorization header reference updated on token refresh.
	 * @return the reference (never {@code null})
	 */
	public AtomicReference<String> authorizationRef() {
		return this.authorizationRef;
	}

	/** Updated on every frame routed in either direction. */
	private volatile Instant lastActivity;

	private final AtomicBoolean closed = new AtomicBoolean(false);

	/**
	 * Set once the upstream transport has terminated (connect / inbound error or
	 * exception-handler callback). Guards a single terminal emission on
	 * {@link #targetToBrowser} and lets the reaper evict dead sessions promptly.
	 */
	private final AtomicBoolean upstreamTerminated = new AtomicBoolean(false);

	/**
	 * Fired by {@link #close()}. Lock-free, hence never lost — see
	 * {@link #closeSignal()}.
	 */
	private final CompletableFuture<Void> closeFuture = new CompletableFuture<>();

	private final Mono<Void> closeSignal;

	/**
	 * IDs of active liveness-probe requests that must not be forwarded to the browser.
	 */
	private final Set<String> probeIds = ConcurrentHashMap.newKeySet();

	/** Monotonic counter for generating unique probe request IDs. */
	private static final AtomicLong PROBE_ID_SEQ = new AtomicLong(0);

	/**
	 * Serializes emissions into {@code targetToBrowser} with the consumed-answer
	 * bookkeeping, so a frame's publication index is assigned in exactly the order the
	 * replay sink appends frames (the sink itself only serializes via CAS, which does not
	 * order the bookkeeping). Guards {@link #publishedAnswerFrames},
	 * {@link #publishedAnswerFrameCount}, {@link #consumedAnswerFrames},
	 * {@link #pendingAnswerFrameDeliveries} and {@link #answerFrameDeliveryInProgress}.
	 * No delivery callback ever runs while it is held: the sink's subscribers write to
	 * the browser synchronously, and that write must not delay this lock's other users
	 * (the per-request awaiters, {@link #close()}).
	 */
	private final Object answerFrameLock = new Object();

	/**
	 * Frames accepted through {@link #emitFromTarget(JsonNode)} but not yet appended to
	 * the {@code targetToBrowser} sink, in publication order. Deliveries are handed off
	 * to this queue under {@link #answerFrameLock} and drained by a single thread, which
	 * keeps the sink's delivery callbacks (on WebMVC the SSE subscriber's synchronous
	 * {@code SseEmitter.send}, on WebFlux the stream writer) outside the lock. The queue
	 * is bounded by {@link #PENDING_DELIVERY_LIMIT}: a backlog forms while a delivery
	 * callback stalls, and frames arriving beyond the bound are terminally rejected
	 * instead of retained. {@link #close()} clears whatever is queued so shutdown never
	 * waits for a stalled delivery.
	 */
	private final ArrayDeque<JsonNode> pendingAnswerFrameDeliveries = new ArrayDeque<>();

	/**
	 * Whether a thread is currently draining {@link #pendingAnswerFrameDeliveries}.
	 * Guarded by {@link #answerFrameLock}.
	 */
	private boolean answerFrameDeliveryInProgress;

	/**
	 * Test-only seam, never set in production: run by the ordinary exit of
	 * {@link #drainAnswerFrameDeliveries(JsonNode)} right after the drainer released its
	 * ownership and before the exit completes. A test parks the exiting drainer here to
	 * race a successor claim into the handoff window, which no external thread can
	 * otherwise reach. The test sets it before starting any emission on that session and
	 * never clears it afterwards (sessions are test-local).
	 */
	Runnable answerFrameDrainerReleaseProbe;

	/**
	 * Frames routed into the {@code targetToBrowser} replay sink, keyed by frame
	 * identity, mapped to the frame's index in the total order of successful
	 * publications. Swept on every publication and consumption so it never holds more
	 * than {@link #REPLAY_BUFFER_LIMIT} entries: only frames whose index is still inside
	 * the replay window remain, mirroring exactly what the sink can replay.
	 */
	private final Map<Object, Long> publishedAnswerFrames = new IdentityHashMap<>();

	/**
	 * Number of frames successfully published into the sink; drives the window boundary.
	 */
	private long publishedAnswerFrameCount;

	/**
	 * Upstream answer frames already handed to a per-request POST awaiter, keyed by
	 * identity (two structurally identical upstream answers must stay independently
	 * consumable). A marker's lifetime is tied to its frame's replay entry: the marker is
	 * removed by {@link #evictAnswerFramesOutOfReplayWindow()} exactly when the frame's
	 * publication index leaves the replay window, so a frame that is still available for
	 * replay cannot be delivered twice regardless of the order in which awaiters consume
	 * frames (issue #271).
	 */
	private final Set<Object> consumedAnswerFrames = Collections.newSetFromMap(new IdentityHashMap<>());

	private final io.inspector.mcp.core.keepalive.KeepAliveTracker keepAliveTracker;

	public ProxySession(final String sessionId, final McpClientTransport targetTransport,
			final Sinks.Many<JsonNode> browserToTarget, final Sinks.Many<JsonNode> targetToBrowser) {
		this(sessionId, targetTransport, browserToTarget, targetToBrowser, new AtomicReference<>(), null);
	}

	/**
	 * Creates a session whose live {@code Authorization} reference is shared with the
	 * upstream transport's request customizer (D9): the OAuth2 one-retry path refreshes
	 * the token through the same reference the transport reads, so a retried call carries
	 * the fresh token without rebuilding the transport.
	 * @param sessionId the proxy session identifier
	 * @param targetTransport the upstream client transport
	 * @param browserToTarget the browser→target sink
	 * @param targetToBrowser the target→browser sink
	 * @param authorizationRef the shared live authorization reference (never
	 * {@code null})
	 */
	public ProxySession(final String sessionId, final McpClientTransport targetTransport,
			final Sinks.Many<JsonNode> browserToTarget, final Sinks.Many<JsonNode> targetToBrowser,
			final AtomicReference<String> authorizationRef) {
		this(sessionId, targetTransport, browserToTarget, targetToBrowser, authorizationRef, null);
	}

	/**
	 * Full constructor carrying the keep-alive tracker tapping the target transport.
	 * @param sessionId the proxy-side session identifier
	 * @param targetTransport the transport toward the target MCP server; when a tracker
	 * is given this is expected to be a ping-detecting decoration so inbound pings reach
	 * the tracker
	 * @param browserToTarget inbound frames from the browser
	 * @param targetToBrowser frames from the target server
	 * @param keepAliveTracker per-session keep-alive tracker; may be {@code null} when
	 * this session is not keep-alive tracked
	 */
	public ProxySession(final String sessionId, final McpClientTransport targetTransport,
			final Sinks.Many<JsonNode> browserToTarget, final Sinks.Many<JsonNode> targetToBrowser,
			final io.inspector.mcp.core.keepalive.KeepAliveTracker keepAliveTracker) {
		this(sessionId, targetTransport, browserToTarget, targetToBrowser, null, keepAliveTracker);
	}

	/**
	 * Full constructor: shares the live {@code Authorization} reference with the upstream
	 * transport's request customizer (D9): the OAuth2 one-retry path refreshes the token
	 * through the same reference the transport reads, so a retried call carries the fresh
	 * token without rebuilding the transport; when a tracker is given the target
	 * transport is expected to be a ping-detecting decoration so inbound pings reach the
	 * tracker.
	 * @param sessionId the proxy session identifier
	 * @param targetTransport the upstream client transport
	 * @param browserToTarget the browser→target sink
	 * @param targetToBrowser the target→browser sink
	 * @param authorizationRef the shared live authorization reference (never
	 * {@code null})
	 * @param keepAliveTracker per-session keep-alive tracker; may be {@code null} when
	 * this session is not keep-alive tracked
	 */
	public ProxySession(final String sessionId, final McpClientTransport targetTransport,
			final Sinks.Many<JsonNode> browserToTarget, final Sinks.Many<JsonNode> targetToBrowser,
			final AtomicReference<String> authorizationRef,
			final io.inspector.mcp.core.keepalive.KeepAliveTracker keepAliveTracker) {
		this.sessionId = sessionId;
		this.targetTransport = targetTransport;
		this.browserToTarget = browserToTarget;
		this.targetToBrowser = targetToBrowser;
		this.authorizationRef = (authorizationRef != null) ? authorizationRef : new AtomicReference<>();
		this.keepAliveTracker = keepAliveTracker;
		this.lastActivity = Instant.now();
		// suppressCancel: one subscriber going away (a browser tab closing its SSE
		// stream) must not cancel — and so terminate — the future every other
		// subscriber is waiting on.
		this.closeSignal = Mono.fromFuture(() -> this.closeFuture, true);
	}

	public String sessionId() {
		return this.sessionId;
	}

	public McpClientTransport targetTransport() {
		return this.targetTransport;
	}

	/**
	 * The keep-alive tracker tapped into this session's target transport, when keep-alive
	 * tracking is enabled for this session.
	 * @return the tracker, or {@code null} when the session is not tracked
	 */
	public io.inspector.mcp.core.keepalive.KeepAliveTracker keepAliveTracker() {
		return this.keepAliveTracker;
	}

	public Sinks.Many<JsonNode> browserToTarget() {
		return this.browserToTarget;
	}

	public Sinks.Many<JsonNode> targetToBrowser() {
		return this.targetToBrowser;
	}

	public String upstreamSessionId() {
		return this.upstreamSessionId;
	}

	public void upstreamSessionId(final String value) {
		this.upstreamSessionId = value;
	}

	/**
	 * Whether the proxy answers task-protocol methods ({@code tasks/get},
	 * {@code tasks/list}, {@code tasks/cancel}) locally for this session.
	 * @return {@code true} only after {@link #enableTasksInterception()} was set on this
	 * session
	 */
	public boolean isTasksInterceptionEnabled() {
		return this.tasksInterceptionEnabled;
	}

	/**
	 * Marks this session as one whose {@code capabilities.tasks} was injected by the
	 * proxy (the upstream did not advertise its own), making the proxy the task authority
	 * for the session. Idempotent.
	 */
	public void enableTasksInterception() {
		this.tasksInterceptionEnabled = true;
	}

	public URI targetUri() {
		return this.targetUri;
	}

	public void targetUri(final URI value) {
		this.targetUri = value;
	}

	public Instant lastActivity() {
		return this.lastActivity;
	}

	/** Records that a frame was just relayed; called by the proxy controllers. */
	public void touch() {
		this.lastActivity = Instant.now();
	}

	/**
	 * Pushes a browser-originated frame into the {@code browserToTarget} sink, safe to
	 * call from any number of threads at once.
	 *
	 * <p>
	 * Concurrent {@code POST}s on one session are legal MCP traffic (the browser fires
	 * parallel {@code tools/call} requests), but the raw
	 * {@link Sinks.Many#tryEmitNext(Object)} returns {@code FAIL_NON_SERIALIZED} the
	 * moment another thread owns the sink's CAS, which used to surface to the browser as
	 * an HTTP 500. This method retries that concurrency signal instead of failing.
	 * @param frame the JSON-RPC frame the browser posted (never {@code null})
	 * @return {@code true} when the frame was accepted; {@code false} on a terminal
	 * (non-concurrency) emit failure such as a cancelled or completed sink
	 */
	public boolean emitFromBrowser(final JsonNode frame) {
		// FAIL_NON_SERIALIZED means another thread currently owns the sink's CAS: the
		// frame was NOT emitted, so retrying is safe (no duplication). The contended
		// critical section is a queue offer (the relay pump off-loads the actual
		// upstream send), so the spin resolves in nanoseconds; the deadline only stops
		// a pathological holder from pinning a non-blocking Netty event-loop thread.
		// Every other result is terminal: a cancelled or completed sink (session
		// closed) reports the frame as rejected, and the caller answers 5xx/404.
		Sinks.EmitResult result = this.browserToTarget.tryEmitNext(frame);
		final long deadline = System.nanoTime() + EMIT_SPIN_BUDGET.toNanos();
		while (result == Sinks.EmitResult.FAIL_NON_SERIALIZED && System.nanoTime() < deadline) {
			Thread.onSpinWait();
			result = this.browserToTarget.tryEmitNext(frame);
		}
		if (!result.isSuccess()) {
			LOG.debug("proxy[{}] browser frame rejected: {}", this.sessionId, result.name());
		}
		return result.isSuccess();
	}

	/**
	 * Pushes a target-originated frame into the {@code targetToBrowser} sink, safe to
	 * call from any number of threads at once.
	 *
	 * <p>
	 * Symmetric inbound twin of {@link #emitFromBrowser(JsonNode)}: responses to
	 * concurrent requests arrive from the upstream transport on different threads.
	 * Publication and delivery are two serialized stages: the frame is queued under
	 * {@link #answerFrameLock} in publication order together with its replay-ledger
	 * entry, and a single drainer thread then appends it to the sink and sweeps the
	 * ledger without holding the lock. This keeps the sink's delivery callbacks (the
	 * subscribers write to the browser synchronously inside
	 * {@link Sinks.Many#tryEmitNext(Object)}) out of {@link #answerFrameLock}, so a slow
	 * or wedged delivery cannot stall the per-request awaiters, other emitters, or the
	 * lock-free close signal (see {@link #closeSignal()}). A raw
	 * {@link Sinks.Many#tryEmitNext(Object)} that loses the sink's CAS returns
	 * {@code FAIL_NON_SERIALIZED} (which used to DROP the frame, leaving the matched
	 * per-request awaiter to run into the streamable-request timeout); with a single
	 * drainer this cannot arise from this path, so the spin is kept only as a defensive
	 * fallback. The frame was not emitted on that result, so retrying is safe (no
	 * duplication).
	 * @param frame the JSON-RPC frame received from the upstream (never {@code null})
	 * @return {@code true} when the frame was accepted; {@code false} on a terminal
	 * (non-concurrency) emit failure such as a cancelled or completed sink, or when the
	 * pending-delivery backlog is already at {@link #PENDING_DELIVERY_LIMIT} (overflow
	 * drops the frame instead of retaining it). When a concurrent drainer delivers the
	 * frame, the caller reports {@code true} once the frame was accepted for delivery in
	 * publication order; a later terminal failure is rolled back from the ledger and
	 * logged by the drainer.
	 */
	public boolean emitFromTarget(final JsonNode frame) {
		synchronized (this.answerFrameLock) {
			if (this.pendingAnswerFrameDeliveries.size() >= PENDING_DELIVERY_LIMIT) {
				// Terminal overflow: the delivery backlog is at its bound, which only
				// happens while a delivery callback stalls. The frame is dropped with
				// the same terminal semantics as an emission into a cancelled or
				// completed sink; already-queued frames keep their order.
				LOG.debug("proxy[{}] target frame rejected: pending delivery backlog at bound {}", this.sessionId,
						PENDING_DELIVERY_LIMIT);
				return false;
			}
			// The queue fixes publication order: the drainer appends to the sink strictly
			// in this order, so sink-append order equals the ledger index order that the
			// replay-window bookkeeping relies on.
			this.pendingAnswerFrameDeliveries.addLast(frame);
			if (this.answerFrameDeliveryInProgress) {
				// A concurrent drainer delivers this frame right after the one it is
				// emitting; report acceptance, its own terminal result is logged there.
				return true;
			}
			this.answerFrameDeliveryInProgress = true;
		}
		return drainAnswerFrameDeliveries(frame);
	}

	/**
	 * Delivers every queued frame in publication order, appends it to the replay sink
	 * without holding {@link #answerFrameLock}, and keeps the replay ledger consistent
	 * with what the sink actually contains. Runs on the single drainer thread claimed by
	 * {@link #emitFromTarget(JsonNode)}.
	 * <p>
	 * Ownership handoff is atomic: the empty-queue observation and the release of the
	 * drainer flag happen in one critical section, so a producer accepted in between
	 * either extends the current drain (its frame is polled before the empty check) or
	 * sees no drainer and claims the queue itself. An accepted frame can never strand
	 * between the check and the release. A delivery that throws (a subscriber
	 * implementation that lets the browser write fail out of {@code onNext}) does not end
	 * the drain: the failure is logged, the ledger entry stays (the frame may already be
	 * inside the replay buffer, and rolling it back could let a still replayable frame be
	 * offered twice), and the remaining accepted frames are still delivered. Only a fatal
	 * exit (an {@link Error} from the callback or the bookkeeping) leaves the loop, and
	 * the fatal cleanup runs only when the exiting invocation still owns the drainer: the
	 * ordinary exit drops ownership in the same critical section as the release and
	 * touches no shared state afterwards, so a successor that claimed the drain behind a
	 * normal handoff keeps its flag and its accepted queue. The fatal path drops whatever
	 * stayed queued so nothing strands behind a dead drainer; queued frames hold no
	 * ledger entries yet (publication happens at poll time), so clearing them matches the
	 * ledger with the sink.
	 * @param ownFrame the frame of the calling emitter whose acceptance is reported
	 * @return whether {@code ownFrame} was accepted; {@code true} when close() dropped it
	 * from the queue before delivery
	 */
	private boolean drainAnswerFrameDeliveries(final JsonNode ownFrame) {
		boolean ownFrameAccepted = true;
		// Whether THIS invocation still owns the drainer: claimed in
		// emitFromTarget(JsonNode), dropped together with the flag at the
		// empty-queue release. Only an invocation that still owns the drainer at
		// exit may run the fatal cleanup.
		boolean ownsDrainer = true;
		try {
			while (true) {
				final JsonNode pending;
				synchronized (this.answerFrameLock) {
					pending = this.pendingAnswerFrameDeliveries.pollFirst();
					if (pending == null) {
						// Empty observation and ownership release are ONE critical
						// section:
						// any frame accepted after this point sees the flag false and
						// claims the drain itself, so no accepted frame can strand
						// between the check and the release. Ownership is dropped with
						// the flag: past this handoff a successor can own the drain,
						// and the ordinary exit performs no shared cleanup anymore.
						this.answerFrameDeliveryInProgress = false;
						ownsDrainer = false;
						break;
					}
					// Publish BEFORE delivering: once appended, the frame is visible to
					// subscribers, so its replay-ledger entry must already exist for any
					// consumer racing the delivery (issue #271 bookkeeping).
					this.publishedAnswerFrameCount++;
					this.publishedAnswerFrames.put(pending, this.publishedAnswerFrameCount);
				}
				try {
					// Deliver OUTSIDE the lock: the subscriber's onNext is a synchronous
					// write to the browser and must never run while the ledger lock is
					// held.
					final Sinks.EmitResult result = tryEmitAnswerFrame(pending);
					final boolean accepted = result.isSuccess();
					synchronized (this.answerFrameLock) {
						if (accepted) {
							// The frame is inside the sink's replay buffer now; sweep the
							// consumed markers whose frames just left the window.
							evictAnswerFramesOutOfReplayWindow();
						}
						else {
							// Terminal rejection (cancelled or completed sink): undo the
							// publication so the ledger matches the frames actually
							// inside
							// the sink, then sweep against the corrected boundary.
							this.publishedAnswerFrames.remove(pending);
							this.publishedAnswerFrameCount--;
							evictAnswerFramesOutOfReplayWindow();
							LOG.debug("proxy[{}] target frame rejected: {}", this.sessionId, result.name());
						}
						if (pending == ownFrame) {
							ownFrameAccepted = accepted;
						}
					}
				}
				catch (final RuntimeException ex) {
					// The delivery callback threw mid-write. The frame may already be
					// inside the sink's replay buffer, so its ledger entry stays (undoing
					// it could let a still replayable frame be offered twice); keep
					// draining: frames accepted before this one are still delivered, and
					// the atomic empty check releases ownership only when the queue is
					// really empty.
					synchronized (this.answerFrameLock) {
						evictAnswerFramesOutOfReplayWindow();
					}
					LOG.debug("proxy[{}] target frame delivery failed: {}", this.sessionId, ex.toString());
				}
			}
			// Test-only seam (never set in production): parks the exiting drainer
			// after the ownership release and before the fatal-exit safety net, so a
			// test can claim the drain behind this exit and prove the successor's
			// ownership survives the predecessor's exit path.
			if (this.answerFrameDrainerReleaseProbe != null) {
				this.answerFrameDrainerReleaseProbe.run();
			}
		}
		finally {
			// Fatal-exit safety net only (an Error from the delivery callback or the
			// bookkeeping): an invocation that exits exceptionally still owns the
			// drainer, because the ordinary exit dropped ownership in the same
			// critical section as the release, so releasing here can never clobber
			// a successor. The fatal path drops whatever stayed queued so nothing
			// strands behind a dead drainer; queued frames hold no ledger entries
			// yet (publication happens at poll time), so clearing them matches the
			// ledger with the sink.
			if (ownsDrainer) {
				synchronized (this.answerFrameLock) {
					this.answerFrameDeliveryInProgress = false;
					LOG.debug("proxy[{}] drainer died, dropping {} frames still queued", this.sessionId,
							this.pendingAnswerFrameDeliveries.size());
					this.pendingAnswerFrameDeliveries.clear();
				}
			}
		}
		return ownFrameAccepted;
	}

	/**
	 * Appends one frame to the {@code targetToBrowser} sink, retrying the sink's
	 * concurrency signal exactly like the previous inline emission did.
	 * @param frame the frame to append
	 * @return the final emit result after the defensive spin budget
	 */
	private Sinks.EmitResult tryEmitAnswerFrame(final JsonNode frame) {
		Sinks.EmitResult result = this.targetToBrowser.tryEmitNext(frame);
		final long deadline = System.nanoTime() + EMIT_SPIN_BUDGET.toNanos();
		while (result == Sinks.EmitResult.FAIL_NON_SERIALIZED && System.nanoTime() < deadline) {
			Thread.onSpinWait();
			result = this.targetToBrowser.tryEmitNext(frame);
		}
		return result;
	}

	public boolean isClosed() {
		return this.closed.get();
	}

	/**
	 * Returns {@code true} once the upstream transport has signalled terminal failure
	 * (its {@code connect()} Mono errored, an inbound frame errored, or its
	 * exception-handler fired). Used by the session reaper to evict dead sessions.
	 * @return {@code true} if the upstream transport has terminated
	 */
	public boolean isUpstreamTerminated() {
		return this.upstreamTerminated.get();
	}

	/**
	 * Propagates an upstream-transport terminal failure to the browser side. Idempotent —
	 * only the first call fails the {@link #targetToBrowser} sink; subsequent calls are
	 * no-ops. After this call {@link #isUpstreamTerminated()} returns {@code true}, so
	 * the reaper can evict the session.
	 *
	 * <p>
	 * Failing the {@code targetToBrowser} sink makes both the long-lived SSE backchannel
	 * subscriber and every per-request POST awaiter fail fast instead of blocking to the
	 * streamable-request timeout.
	 * @param error the terminal error from the upstream transport (may be {@code null},
	 * in which case the sink is completed rather than errored)
	 */
	/**
	 * Completes as soon as {@link #close()} is called, and immediately on subscribe if
	 * the session is already closed. Every long-lived browser-facing stream ends itself
	 * with {@code takeUntilOther(session.closeSignal())}.
	 *
	 * <p>
	 * It exists because completing the sinks is <em>not</em> a reliable way to end those
	 * streams. Both sinks are wrapped in Reactor's {@code SinkManySerialized}, whose emit
	 * methods return {@code FAIL_NON_SERIALIZED} the moment another thread owns the sink;
	 * the {@code targetToBrowser} subscriber serialises JSON and writes it to the
	 * browser's socket inside {@code tryEmitNext} on the emitting thread, so a session
	 * relaying frames when {@code SIGTERM} arrives loses the race often (measured: 176 of
	 * 200 completions dropped). Retrying with {@code emitComplete(busyLooping(...))} lost
	 * far fewer but still lost some — and paid for it with an uninterruptible spin on
	 * whatever thread called {@code close()}, which on webflux is the Netty event loop.
	 *
	 * <p>
	 * A {@link CompletableFuture} contends with nothing, so termination no longer depends
	 * on winning a lock the emitting thread happens to hold.
	 * @return a {@link Mono} that completes when this session closes
	 */
	public Mono<Void> closeSignal() {
		return this.closeSignal;
	}

	/**
	 * Registers a probe request ID so that the proxy's inbound handler can recognise the
	 * matching response and skip forwarding it to the browser.
	 * @param id the JSON-RPC request id of the probe
	 */
	public void registerProbeId(final String id) {
		this.probeIds.add(id);
	}

	/**
	 * Returns {@code true} if the given JSON-RPC id belongs to an internal liveness probe
	 * whose response must not be forwarded to the browser.
	 * @param id the JSON-RPC request/response id to check
	 * @return {@code true} if this is a probe id
	 */
	public boolean isProbeId(final String id) {
		return this.probeIds.contains(id);
	}

	/**
	 * Removes a previously registered probe ID from the set. Called after the matching
	 * probe response has been filtered out, preventing unbounded growth of the set.
	 * @param id the probe id to remove
	 */
	public void removeProbeId(final String id) {
		this.probeIds.remove(id);
	}

	/**
	 * Removes all registered probe IDs from the set. Called when the session closes or
	 * when a probe times out, preventing unbounded growth of the set.
	 */
	public void clearProbeIds() {
		this.probeIds.clear();
	}

	/**
	 * Number of probe IDs currently awaiting an answer. Exposed for leak assertions in
	 * tests.
	 * @return the size of the probe-id set
	 */
	public int probeIdCount() {
		return this.probeIds.size();
	}

	/**
	 * Generates the next unique probe request ID. The ID is automatically registered so
	 * its response will be filtered from the browser stream.
	 * @return a unique string probe ID (mcpi-probe-N)
	 */
	public String nextProbeId() {
		// Use string IDs with a prefix to avoid collision with normal MCP request IDs
		final String id = "mcpi-probe-" + PROBE_ID_SEQ.incrementAndGet();
		this.probeIds.add(id);
		return id;
	}

	/**
	 * Marks an upstream answer frame as consumed by a per-request POST awaiter and
	 * reports whether this caller may use it. Only the first consumer of a frame is
	 * admitted, and the marker lives exactly as long as the frame can still be replayed
	 * from the {@code targetToBrowser} buffer, so a late awaiter skips buffered frames an
	 * earlier awaiter already delivered no matter in which order the awaiters ran (issue
	 * #271: a client reusing a JSON-RPC id within one session would otherwise instantly
	 * receive the earlier request's answer from the replay buffer instead of waiting for
	 * its own fresh one).
	 * @param frame the inbound frame an awaiter is about to hand to its caller
	 * @return {@code true} if this caller may use the frame; {@code false} when the frame
	 * was already consumed
	 */
	public boolean tryConsumeAnswerFrame(final JsonNode frame) {
		synchronized (this.answerFrameLock) {
			if (!this.publishedAnswerFrames.containsKey(frame)) {
				// Not routed through the sink (possible only off the proxy paths, e.g.
				// direct unit tests): such a frame can never be replayed, so register it
				// at the newest index and let the regular window sweep age it out.
				this.publishedAnswerFrames.put(frame, this.publishedAnswerFrameCount);
			}
			final boolean firstConsumer = this.consumedAnswerFrames.add(frame);
			evictAnswerFramesOutOfReplayWindow();
			return firstConsumer;
		}
	}

	/**
	 * Drops every answer frame whose publication index has left the replay window,
	 * together with its consumed marker. A frame is replayable exactly while its index is
	 * greater than the boundary (the sink keeps the most recent
	 * {@link #REPLAY_BUFFER_LIMIT} publications, and indexes are assigned in sink append
	 * order under {@link #answerFrameLock}), so this is what ties a consumed marker's
	 * lifetime to the frame's replay entry: a marker survives every publication and
	 * consumption while its frame may still be offered to another awaiter, and is removed
	 * the moment the sink can no longer replay it. Both structures stay bounded by the
	 * replay limit.
	 */
	private void evictAnswerFramesOutOfReplayWindow() {
		final long boundary = this.publishedAnswerFrameCount - REPLAY_BUFFER_LIMIT;
		if (boundary > 0) {
			this.publishedAnswerFrames.entrySet().removeIf((entry) -> {
				if (entry.getValue() <= boundary) {
					this.consumedAnswerFrames.remove(entry.getKey());
					return true;
				}
				return false;
			});
		}
	}

	public void failUpstream(final Throwable error) {
		if (!this.upstreamTerminated.compareAndSet(false, true)) {
			return;
		}
		try {
			if (error != null) {
				this.targetToBrowser.tryEmitError(error);
			}
			else {
				this.targetToBrowser.tryEmitComplete();
			}
		}
		catch (final Exception ignored) {
			// tryEmitError / tryEmitComplete never throw; defensive only
		}
	}

	/**
	 * Tears the session down. Safe to call from multiple threads — only the first
	 * invocation does work; subsequent calls are no-ops.
	 */
	public void close() {
		if (!this.closed.compareAndSet(false, true)) {
			return;
		}
		// Clear any pending probe IDs so they do not leak past this session.
		this.probeIds.clear();
		// Same for the consumed answer frames, their publication ledger and the frames
		// still waiting for delivery: the session object is the only holder, so clearing
		// here is what releases them. The lock is callback-free, so this never waits on
		// an in-flight delivery: a draining thread parks outside the lock.
		synchronized (this.answerFrameLock) {
			this.publishedAnswerFrames.clear();
			this.consumedAnswerFrames.clear();
			this.pendingAnswerFrameDeliveries.clear();
		}
		// First, and lock-free: this is what actually ends the browser-facing streams.
		this.closeFuture.complete(null);
		try {
			this.browserToTarget.tryEmitComplete();
		}
		catch (final Exception ignored) {
			// tryEmitComplete never throws; defensive only
		}
		try {
			this.targetToBrowser.tryEmitComplete();
		}
		catch (final Exception ignored) {
			// tryEmitComplete never throws; defensive only
		}
		final Mono<Void> upstreamClose = this.targetTransport.closeGracefully();
		if (Schedulers.isInNonBlockingThread()) {
			// On the reactive stack close() arrives straight from a Netty event loop —
			// ProxyHandler.deleteMcp calls it inline, as do the SSE termination hooks.
			// Reactor refuses to block such a thread: block() throws
			// IllegalStateException the moment it would park, so the upstream transport
			// was never closed at all and every proxied session stayed open on the target
			// server. Hand the close to a worker and let the DELETE answer immediately;
			// the timeout keeps a wedged upstream from pinning that worker forever.
			upstreamClose.timeout(UPSTREAM_CLOSE_TIMEOUT)
				.subscribeOn(Schedulers.boundedElastic())
				.subscribe((ignored) -> {
				}, (ex) -> LOG.debug("proxy[{}] upstream close failed: {}", this.sessionId, ex.toString()));
			return;
		}
		try {
			// Bounded: close() also runs on the context-shutdown thread, serially for
			// every open session. An unbounded block there lets one wedged upstream
			// (dead remote server, hung stdio child) hang shutdown forever.
			upstreamClose.block(UPSTREAM_CLOSE_TIMEOUT);
		}
		catch (final Exception ex) {
			// Best-effort shutdown, but never silent: a swallowed exception here is
			// exactly what hid the event-loop bug above for as long as it lasted.
			LOG.debug("proxy[{}] upstream close failed: {}", this.sessionId, ex.toString());
		}
	}

}
