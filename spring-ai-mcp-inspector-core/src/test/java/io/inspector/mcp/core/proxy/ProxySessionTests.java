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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.modelcontextprotocol.spec.McpClientTransport;
import io.qameta.allure.Description;
import io.qameta.allure.Epic;
import io.qameta.allure.Feature;
import io.qameta.allure.Severity;
import io.qameta.allure.SeverityLevel;
import io.qameta.allure.Story;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Unit tests for {@link ProxySession}. */
@Epic("MCP Inspector Core")
@Feature("Proxy session lifecycle")
class ProxySessionTests {

	private McpClientTransport transport;

	private Sinks.Many<JsonNode> browserToTarget;

	private Sinks.Many<JsonNode> targetToBrowser;

	private final ObjectMapper mapper = new ObjectMapper();

	private ProxySession newSession() {
		this.transport = mock(McpClientTransport.class);
		given(this.transport.closeGracefully()).willReturn(Mono.empty());
		this.browserToTarget = Sinks.many().unicast().onBackpressureBuffer();
		this.targetToBrowser = Sinks.many().replay().limit(8);
		return new ProxySession("s-1", this.transport, this.browserToTarget, this.targetToBrowser);
	}

	@Nested
	@DisplayName("constructor / accessors")
	class Accessors {

		@Test
		@Story("Wiring")
		@Severity(SeverityLevel.NORMAL)
		@Description("the session exposes the id, transport and both sinks supplied at construction")
		void constructor_exposesSuppliedCollaborators() {
			// given / when
			final ProxySession session = newSession();

			// then
			assertThat(session.sessionId()).isEqualTo("s-1");
			assertThat(session.targetTransport()).isSameAs(ProxySessionTests.this.transport);
			assertThat(session.browserToTarget()).isSameAs(ProxySessionTests.this.browserToTarget);
			assertThat(session.targetToBrowser()).isSameAs(ProxySessionTests.this.targetToBrowser);
			assertThat(session.lastActivity()).isNotNull();
			assertThat(session.isClosed()).isFalse();
		}

	}

	@Nested
	@DisplayName("touch()")
	class Touch {

		@Test
		@Story("Activity tracking")
		@Severity(SeverityLevel.NORMAL)
		@Description("touch() advances lastActivity to a later instant")
		void touch_advancesLastActivity() throws InterruptedException {
			// given
			final ProxySession session = newSession();
			final Instant before = session.lastActivity();
			Thread.sleep(5);

			// when
			session.touch();

			// then
			assertThat(session.lastActivity()).isAfterOrEqualTo(before);
		}

	}

	@Nested
	@DisplayName("upstreamSessionId()")
	class UpstreamSessionId {

		@Test
		@Story("Captured session id")
		@Severity(SeverityLevel.NORMAL)
		@Description("upstreamSessionId getter reflects the last value set")
		void upstreamSessionId_setThenGet_returnsLatestValue() {
			// given
			final ProxySession session = newSession();
			assertThat(session.upstreamSessionId()).isNull();

			// when
			session.upstreamSessionId("mcp-session-123");

			// then
			assertThat(session.upstreamSessionId()).isEqualTo("mcp-session-123");
		}

	}

	@Nested
	@DisplayName("emitFromBrowser()")
	class EmitFromBrowser {

		@Test
		@Story("Concurrent frame emit")
		@Severity(SeverityLevel.CRITICAL)
		@Description("concurrent browser frames emitted from parallel threads are all accepted, "
				+ "none is dropped with FAIL_NON_SERIALIZED")
		void emitFromBrowser_concurrentThreads_allFramesAccepted() throws Exception {
			// given
			// 32 parallel POSTs on one session, as the concurrency probe (issue #237)
			// and any tab firing overlapping requests produce in practice. Raw
			// tryEmitNext() on the unicast sink answers FAIL_NON_SERIALIZED to every
			// thread that loses the sink's CAS; the session must not lose frames to it.
			final int threads = 32;
			final ProxySession session = newSession();
			final ExecutorService pool = Executors.newFixedThreadPool(threads);
			final AtomicInteger rejected = new AtomicInteger();
			final List<CompletableFuture<Void>> jobs = new ArrayList<>(threads);
			final CountDownLatch ready = new CountDownLatch(threads);
			final CountDownLatch start = new CountDownLatch(1);
			try {
				for (int i = 0; i < threads; i++) {
					final int idx = i;
					jobs.add(CompletableFuture.runAsync(() -> {
						ready.countDown();
						try {
							start.await();
						}
						catch (final InterruptedException ex) {
							Thread.currentThread().interrupt();
							return;
						}
						final ObjectNode frame = ProxySessionTests.this.mapper.createObjectNode();
						frame.put("jsonrpc", "2.0");
						frame.put("method", "tools/call");
						frame.put("id", 1000 + idx);
						if (!session.emitFromBrowser(frame)) {
							rejected.incrementAndGet();
						}
					}, pool));
				}
				assertThat(ready.await(5, TimeUnit.SECONDS)).as("all emitters ready").isTrue();

				// when
				start.countDown();
				CompletableFuture.allOf(jobs.toArray(new CompletableFuture[0])).get(10, TimeUnit.SECONDS);

				// then
				assertThat(rejected.get()).as("no frame may be rejected when %d threads emit concurrently", threads)
					.isZero();
				StepVerifier.create(ProxySessionTests.this.browserToTarget.asFlux().take(threads))
					.expectNextCount(threads)
					.verifyComplete();
			}
			finally {
				pool.shutdownNow();
				pool.awaitTermination(2, TimeUnit.SECONDS);
			}
		}

		@Test
		@Story("Concurrent frame emit")
		@Severity(SeverityLevel.NORMAL)
		@Description("a frame emitted after close() is reported as rejected, not silently swallowed")
		void emitFromBrowser_afterClose_returnsFalse() {
			// given
			final ProxySession session = newSession();
			session.close();

			// when
			final boolean accepted = session.emitFromBrowser(newSessionFrame());

			// then
			assertThat(accepted).as("emit after close must be rejected").isFalse();
		}

		private static ObjectNode newSessionFrame() {
			final ObjectMapper mapper = new ObjectMapper();
			final ObjectNode frame = mapper.createObjectNode();
			frame.put("jsonrpc", "2.0");
			frame.put("method", "tools/call");
			frame.put("id", 1);
			return frame;
		}

	}

	@Nested
	@DisplayName("close()")
	class Close {

		@Test
		@Story("Teardown")
		@Severity(SeverityLevel.CRITICAL)
		@Description("close() marks the session closed, completes both sinks and closes the transport")
		void close_completesSinksAndClosesTransport() {
			// given
			final ProxySession session = newSession();

			// when
			session.close();

			// then
			assertThat(session.isClosed()).isTrue();
			verify(ProxySessionTests.this.transport).closeGracefully();
			StepVerifier.create(ProxySessionTests.this.browserToTarget.asFlux()).verifyComplete();
			StepVerifier.create(ProxySessionTests.this.targetToBrowser.asFlux()).verifyComplete();
		}

		@Test
		@Story("Teardown")
		@Severity(SeverityLevel.CRITICAL)
		@Description("close() from a Reactor non-blocking thread hands the upstream close to a worker "
				+ "instead of running it on the caller")
		void close_onNonBlockingThread_movesTheUpstreamCloseOffTheCallingThread() throws Exception {
			// given
			// The reactive proxy handler calls close() straight from a Netty event loop,
			// which Reactor marks non-blocking; Schedulers.single() gives us an
			// equivalent thread here. block() on such a thread throws
			// IllegalStateException the moment it would wait, and close() used to
			// swallow that — every reactive teardown took the exception path, silently,
			// and the upstream close was left to finish on whatever thread happened to
			// carry it. Asserting the subscribing thread is what keeps that from coming
			// back: Mono.block() subscribes before it checks the thread, so a test that
			// only asserts "closeGracefully() was subscribed" passes against the defect.
			final CountDownLatch subscribed = new CountDownLatch(1);
			final AtomicReference<String> subscriberThread = new AtomicReference<>();
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.<Void>empty().doOnSubscribe((s) -> {
				subscriberThread.set(Thread.currentThread().getName());
				subscribed.countDown();
			}));
			final ProxySession session = new ProxySession("s-nb", transport,
					Sinks.many().unicast().onBackpressureBuffer(), Sinks.many().replay().limit(8));

			// when
			Mono.fromRunnable(session::close).subscribeOn(Schedulers.single()).block(Duration.ofSeconds(5));

			// then
			assertThat(subscribed.await(5, TimeUnit.SECONDS))
				.as("upstream closeGracefully() must be subscribed, not dropped")
				.isTrue();
			assertThat(subscriberThread.get())
				.as("the upstream close must run on a blocking-capable worker, not on the non-blocking caller")
				.startsWith("boundedElastic-");
			assertThat(session.isClosed()).isTrue();
		}

		@Test
		@Story("Idempotency")
		@Severity(SeverityLevel.CRITICAL)
		@Description("close() is idempotent — a second invocation does no work and the transport is closed only once")
		void close_calledTwice_isIdempotent() {
			// given
			final ProxySession session = newSession();

			// when
			session.close();
			session.close();

			// then
			assertThat(session.isClosed()).isTrue();
			verify(ProxySessionTests.this.transport, times(1)).closeGracefully();
		}

		@Test
		@Story("Defensive teardown")
		@Severity(SeverityLevel.NORMAL)
		@Description("close() swallows a transport closeGracefully failure and still marks the session closed")
		void close_whenTransportCloseFails_swallowsErrorAndStillCloses() {
			// given
			final McpClientTransport failing = mock(McpClientTransport.class);
			given(failing.closeGracefully()).willReturn(Mono.error(new RuntimeException("close boom")));
			final ProxySession session = new ProxySession("s-2", failing, Sinks.many().unicast().onBackpressureBuffer(),
					Sinks.many().replay().limit(8));

			// when
			session.close();

			// then
			assertThat(session.isClosed()).isTrue();
			verify(failing).closeGracefully();
		}

	}

	@Nested
	@DisplayName("failUpstream()")
	class FailUpstream {

		@Test
		@Story("Error propagation")
		@Severity(SeverityLevel.CRITICAL)
		@Description("failUpstream(error) errors the targetToBrowser sink with the supplied throwable "
				+ "and sets isUpstreamTerminated() to true")
		void failUpstream_withError_errorsSinkAndSetsTerminatedFlag() {
			// given
			final ProxySession session = newSession();
			final RuntimeException cause = new RuntimeException("upstream gone");

			// when
			session.failUpstream(cause);

			// then
			assertThat(session.isUpstreamTerminated()).isTrue();
			StepVerifier.create(ProxySessionTests.this.targetToBrowser.asFlux())
				.expectErrorMatches(
						(err) -> err instanceof RuntimeException && "upstream gone".equals(err.getMessage()))
				.verify();
		}

		@Test
		@Story("Null completes sink")
		@Severity(SeverityLevel.CRITICAL)
		@Description("failUpstream(null) completes the targetToBrowser sink gracefully "
				+ "and sets isUpstreamTerminated() to true")
		void failUpstream_withNull_completesSinkAndSetsTerminatedFlag() {
			// given
			final ProxySession session = newSession();

			// when
			session.failUpstream(null);

			// then
			assertThat(session.isUpstreamTerminated()).isTrue();
			StepVerifier.create(ProxySessionTests.this.targetToBrowser.asFlux()).verifyComplete();
		}

		@Test
		@Story("Idempotency")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a second failUpstream() call is a no-op: the flag stays true and the sink is signalled only once")
		void failUpstream_calledTwice_isIdempotent() {
			// given
			final ProxySession session = newSession();
			final RuntimeException first = new RuntimeException("first");
			final RuntimeException second = new RuntimeException("second");

			// when
			session.failUpstream(first);
			session.failUpstream(second); // must be a no-op

			// then
			assertThat(session.isUpstreamTerminated()).isTrue();
			// the sink was errored by the first call; the flux sees exactly one terminal
			// signal
			StepVerifier.create(ProxySessionTests.this.targetToBrowser.asFlux())
				.expectErrorMatches((err) -> "first".equals(err.getMessage()))
				.verify();
		}

		@Test
		@Story("isUpstreamTerminated initial state")
		@Severity(SeverityLevel.NORMAL)
		@Description("isUpstreamTerminated() returns false on a freshly constructed session")
		void isUpstreamTerminated_initiallyFalse() {
			// given / when
			final ProxySession session = newSession();

			// then
			assertThat(session.isUpstreamTerminated()).isFalse();
		}

	}

	@Nested
	@DisplayName("tryConsumeAnswerFrame()")
	class ConsumeAnswerFrame {

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("the first awaiter consumes a frame once; a second consumer of the same frame is refused")
		void tryConsumeAnswerFrame_firstConsumerWins_repeatedConsumerRefused() {
			// given
			final ProxySession session = newSession();
			final JsonNode answer = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);

			// when / then
			assertThat(session.tryConsumeAnswerFrame(answer)).isTrue();
			assertThat(session.tryConsumeAnswerFrame(answer)).isFalse();
		}

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a structurally identical but distinct frame instance stays consumable")
		void tryConsumeAnswerFrame_distinctInstanceStaysConsumable() {
			// given
			final ProxySession session = newSession();
			final JsonNode first = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);
			final JsonNode second = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);

			// when / then: identity, not structural equality, decides
			assertThat(session.tryConsumeAnswerFrame(first)).isTrue();
			assertThat(session.tryConsumeAnswerFrame(second)).isTrue();
		}

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.NORMAL)
		@Description("a consumed frame's marker is evicted exactly when the frame leaves the replay "
				+ "window in publication order, not when other frames are consumed")
		void tryConsumeAnswerFrame_markerEvictedWhenFrameLeavesReplayWindow_boundsMemory() {
			// given: a session whose targetToBrowser sink is built with the shared replay
			// limit, exactly as both proxy stacks build it; publication goes through
			// emitFromTarget, the only path that routes upstream frames into the sink
			final int limit = ProxySession.REPLAY_BUFFER_LIMIT;
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(limit);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession("s-marker-lifetime", transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			final List<JsonNode> frames = new ArrayList<>(limit);
			for (int i = 0; i < limit; i++) {
				final JsonNode frame = ProxySessionTests.this.mapper.createObjectNode().put("i", i);
				frames.add(frame);
				assertThat(session.emitFromTarget(frame)).as("frame %d emitted", i).isTrue();
			}

			// when: the two oldest frames are consumed while still inside the window,
			// then one more publication pushes exactly the first one out of the window
			assertThat(session.tryConsumeAnswerFrame(frames.get(0))).isTrue();
			assertThat(session.tryConsumeAnswerFrame(frames.get(1))).isTrue();
			final JsonNode overflow = ProxySessionTests.this.mapper.createObjectNode().put("i", limit);
			assertThat(session.emitFromTarget(overflow)).as("overflow frame emitted").isTrue();

			// then: the marker left the window together with its frame, so the frame is
			// consumable again; a frame still inside the window stays consumed
			assertThat(session.tryConsumeAnswerFrame(frames.get(0)))
				.as("the frame that left the replay window must have been evicted from the consumed set")
				.isTrue();
			assertThat(session.tryConsumeAnswerFrame(frames.get(1)))
				.as("a frame still inside the replay window stays consumed")
				.isFalse();
			session.close();
		}

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.NORMAL)
		@Description("closing the session clears the consumed answers")
		void tryConsumeAnswerFrame_clearedOnClose() {
			// given
			final ProxySession session = newSession();
			final JsonNode answer = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);
			assertThat(session.tryConsumeAnswerFrame(answer)).isTrue();

			// when
			session.close();

			// then
			assertThat(session.tryConsumeAnswerFrame(answer)).isTrue();
		}

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("frames still inside the replay window are never consumed twice, regardless of "
				+ "the order in which awaiters consume them")
		void tryConsumeAnswerFrame_windowFramesNeverConsumedTwice_regardlessOfConsumptionOrder() {
			// given: the shared replay limit; every frame published through
			// emitFromTarget
			final int limit = ProxySession.REPLAY_BUFFER_LIMIT;
			final int total = limit + 64;
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(limit);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession("s-replay-bound", transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			final List<JsonNode> frames = new ArrayList<>(total);
			for (int i = 0; i < total; i++) {
				final JsonNode frame = ProxySessionTests.this.mapper.createObjectNode().put("i", i);
				frames.add(frame);
				assertThat(session.emitFromTarget(frame)).as("frame %d emitted", i).isTrue();
			}

			// when: a POST awaiter consumes every buffered frame NEWEST first, the
			// opposite
			// of publication order, so this scenario must not assume that ordering
			// (the replay sink delivers exactly the frames still inside the window)
			for (int i = total - 1; i >= total - limit; i--) {
				assertThat(session.tryConsumeAnswerFrame(frames.get(i)))
					.as("frame %d delivered by the replay buffer", i)
					.isTrue();
			}

			// then: every frame still inside the replay window is never consumed twice
			for (int i = total - limit; i < total; i++) {
				assertThat(session.tryConsumeAnswerFrame(frames.get(i)))
					.as("frame %d is still inside the replay window", i)
					.isFalse();
			}
			session.close();
		}

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a frame still available for replay is not delivered twice even when later "
				+ "consumptions overflow the marker set in a different order than publication")
		void tryConsumeAnswerFrame_windowFrameNeverDeliveredTwice_consumptionOrderMustNotMatter() {
			// given: the shared replay limit; an older frame and then the victim frame
			// published inside the window
			final int limit = ProxySession.REPLAY_BUFFER_LIMIT;
			final int olderCount = limit - 6;
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(limit);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession("s-no-double-delivery", transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			final List<JsonNode> older = new ArrayList<>(olderCount);
			for (int i = 0; i < olderCount; i++) {
				final JsonNode frame = ProxySessionTests.this.mapper.createObjectNode().put("i", i);
				older.add(frame);
				assertThat(session.emitFromTarget(frame)).as("older frame %d emitted", i).isTrue();
			}
			final JsonNode victim = ProxySessionTests.this.mapper.createObjectNode().put("id", "victim");
			assertThat(session.emitFromTarget(victim)).as("victim frame emitted").isTrue();

			// when: the victim (newest) is consumed first and an older in-window frame
			// second, deliberately different from publication order; then limit-1 further
			// frames are published and consumed by their own awaiters as they arrive.
			// Consumed-marker eviction in consumption order would evict the victim's
			// marker here, while the victim is still inside the replay window.
			assertThat(session.tryConsumeAnswerFrame(victim)).isTrue();
			assertThat(session.tryConsumeAnswerFrame(older.get(0))).isTrue();
			for (int i = 0; i < limit - 1; i++) {
				final JsonNode frame = ProxySessionTests.this.mapper.createObjectNode().put("i", olderCount + 1 + i);
				assertThat(session.emitFromTarget(frame)).as("flood frame %d emitted", i).isTrue();
				assertThat(session.tryConsumeAnswerFrame(frame)).isTrue();
			}

			// then: the victim was published before exactly limit-1 frames, so it is
			// still
			// inside the replay window and must stay consumed
			assertThat(session.tryConsumeAnswerFrame(victim))
				.as("a frame still available for replay must not be delivered twice")
				.isFalse();
			// and eviction follows publication order, not consumption order: the older
			// frame left the window (published first) and is consumable again although it
			// was consumed last
			assertThat(session.tryConsumeAnswerFrame(older.get(0)))
				.as("the frame that left the replay window must be evicted from the consumed set")
				.isTrue();
			session.close();
		}

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a delayed POST awaiter subscribing over the replay buffer never receives a "
				+ "frame an earlier awaiter already delivered while that frame is still inside the window")
		void tryConsumeAnswerFrame_delayedAwaiterSkipsConsumedFrameInsideReplayWindow() {
			// given: the shared replay limit; an older frame and then the victim frame,
			// both still inside the window
			final int limit = ProxySession.REPLAY_BUFFER_LIMIT;
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(limit);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession("s-delayed-awaiter", transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			final JsonNode older = ProxySessionTests.this.mapper.createObjectNode().put("id", 7);
			assertThat(session.emitFromTarget(older)).isTrue();
			final JsonNode victim = ProxySessionTests.this.mapper.createObjectNode().put("id", 42);
			assertThat(session.emitFromTarget(victim)).isTrue();

			// when: two POST awaiters subscribe after publication (delayed subscription)
			// through the real filter pipeline both stacks build (id match + consume) and
			// consume in the opposite of publication order: the victim first, the older
			// frame second
			final JsonNode firstDelivery = session.targetToBrowser()
				.asFlux()
				.filter((frame) -> matchesNumericId(frame, 42) && session.tryConsumeAnswerFrame(frame))
				.next()
				.blockOptional(Duration.ofSeconds(1))
				.orElseThrow();
			assertThat(firstDelivery).isSameAs(victim);
			final JsonNode secondDelivery = session.targetToBrowser()
				.asFlux()
				.filter((frame) -> matchesNumericId(frame, 7) && session.tryConsumeAnswerFrame(frame))
				.next()
				.blockOptional(Duration.ofSeconds(1))
				.orElseThrow();
			assertThat(secondDelivery).isSameAs(older);

			// and limit-1 further frames are published and consumed by their own
			// awaiters:
			// consumed-marker eviction in consumption order would evict the victim's
			// marker here, while the victim is still inside the replay window
			for (int i = 0; i < limit - 1; i++) {
				final JsonNode frame = ProxySessionTests.this.mapper.createObjectNode().put("i", i);
				assertThat(session.emitFromTarget(frame)).as("flood frame %d emitted", i).isTrue();
				assertThat(session.tryConsumeAnswerFrame(frame)).isTrue();
			}

			// then: a third delayed awaiter for the victim's id must not receive the
			// victim again: it is still inside the replay window and was already
			// delivered
			final Optional<JsonNode> redelivered = session.targetToBrowser()
				.asFlux()
				.filter((frame) -> matchesNumericId(frame, 42) && session.tryConsumeAnswerFrame(frame))
				.next()
				.take(Duration.ofMillis(250))
				.blockOptional();
			assertThat(redelivered).as("a frame still available for replay must not be delivered twice").isEmpty();
			session.close();
		}

		private static boolean matchesNumericId(final JsonNode frame, final int expected) {
			final JsonNode id = frame.get("id");
			return (id != null) && id.canConvertToInt() && (id.intValue() == expected);
		}

	}

	@Nested
	@DisplayName("close() progress under a stalled delivery callback")
	class CloseSignalProgress {

		@Test
		@Story("Session shutdown")
		@Severity(SeverityLevel.CRITICAL)
		@Description("the lock-free close signal completes while the WebMVC-shaped delivery "
				+ "callback (synchronous SseEmitter.send) is still parked in memory")
		void closeSignal_completesWhileWebMvcShapedDeliveryCallbackIsParked() throws Exception {
			this.runParkedDeliveryShutdownProbe("s-close-signal-mvc", false);
		}

		@Test
		@Story("Session shutdown")
		@Severity(SeverityLevel.CRITICAL)
		@Description("the lock-free close signal completes while the WebFlux-shaped delivery "
				+ "callback (stream writer on the emitting thread) is still parked in memory")
		void closeSignal_completesWhileWebFluxShapedDeliveryCallbackIsParked() throws Exception {
			this.runParkedDeliveryShutdownProbe("s-close-signal-flux", true);
		}

		/**
		 * Pins the shutdown invariant: progress of the close signal must not depend on a
		 * delivery callback. Both proxy stacks deliver upstream frames through subscriber
		 * callbacks that run synchronously inside {@code targetToBrowser.tryEmitNext} on
		 * the emitting thread (WebMVC: {@code StreamableHttpProxyController.sendEvent}
		 * writes to the servlet response; WebFlux: {@code ProxyHandler} maps the frame
		 * and writes the stream), so a slow client parks the emitting thread
		 * mid-delivery. The controlled in-memory callback below parks the same way, and
		 * the close signal must still complete while the delivery stays parked.
		 */
		private void runParkedDeliveryShutdownProbe(final String sessionId, final boolean webFluxShape)
				throws Exception {
			// given: the shared replay limit, exactly as both proxy stacks build the
			// sink, and a browser-facing subscriber whose in-memory delivery parks
			final int limit = ProxySession.REPLAY_BUFFER_LIMIT;
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(limit);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession(sessionId, transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			final CountDownLatch deliveryEntered = new CountDownLatch(1);
			final CountDownLatch releaseDelivery = new CountDownLatch(1);
			session.targetToBrowser().asFlux().subscribe((frame) -> {
				if (webFluxShape) {
					// the WebFlux writer serialises the frame before the write
					ProxySessionTests.this.mapper.writeValueAsString(frame);
				}
				deliveryEntered.countDown();
				try {
					releaseDelivery.await(10, TimeUnit.SECONDS);
				}
				catch (final InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			});
			final JsonNode answer = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);
			final AtomicBoolean accepted = new AtomicBoolean();
			final Thread emitter = new Thread(() -> accepted.set(session.emitFromTarget(answer)));
			emitter.start();
			assertThat(deliveryEntered.await(5, TimeUnit.SECONDS))
				.as("the emitting thread must be parked inside the delivery callback")
				.isTrue();

			// when: the session closes while the delivery callback is still parked
			final Thread closer = new Thread(session::close);
			closer.start();

			// then: the close signal completes independently of the parked delivery;
			// with answerFrameLock held across tryEmitNext it never completed here
			assertThat(session.closeSignal().block(Duration.ofSeconds(2))).isNull();
			assertThat(releaseDelivery.getCount())
				.as("the delivery callback is still parked while the close signal fired")
				.isEqualTo(1);

			// and after the gate opens, the emission completes normally
			releaseDelivery.countDown();
			emitter.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(emitter.isAlive()).as("the emitting thread finished").isFalse();
			assertThat(accepted.get()).as("the frame was accepted").isTrue();
			closer.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(closer.isAlive()).as("the close call finished").isFalse();
			assertThat(session.isClosed()).isTrue();
		}

	}

	@Nested
	@DisplayName("drainer ownership handoff")
	class AnswerDeliveryHandoff {

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a frame accepted behind a stalled drainer is delivered after that drainer "
				+ "exits on a throwing delivery callback, with no future arrival claiming the queue")
		void emitFromTarget_frameAcceptedBehindStalledDrainer_isDeliveredWhenDeliveryThrows() throws Exception {
			// given: the shared replay limit, exactly as both proxy stacks build the
			// sink, and a raw Subscriber-shaped delivery callback whose first write
			// parks and then throws out of onNext: only this shape reaches the sink's
			// emit path (LambdaSubscriber and BaseSubscriber route the failure to
			// onError instead), and it is the exceptional exit the ownership handoff
			// must survive
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(ProxySession.REPLAY_BUFFER_LIMIT);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession("s-delivery-handoff", transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			final JsonNode first = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);
			final JsonNode second = ProxySessionTests.this.mapper.createObjectNode().put("id", 2);
			final CountDownLatch deliveryEntered = new CountDownLatch(1);
			final CountDownLatch releaseDelivery = new CountDownLatch(1);
			session.targetToBrowser().asFlux().subscribe(new Subscriber<JsonNode>() {

				@Override
				public void onSubscribe(final Subscription s) {
					s.request(Long.MAX_VALUE);
				}

				@Override
				public void onNext(final JsonNode frame) {
					if (frame == first) {
						deliveryEntered.countDown();
						try {
							releaseDelivery.await(10, TimeUnit.SECONDS);
						}
						catch (final InterruptedException ex) {
							Thread.currentThread().interrupt();
						}
						// the wedged browser write blows up out of onNext
						throw new IllegalStateException("wedged browser write");
					}
				}

				@Override
				public void onError(final Throwable t) {
					// the raw shape propagates the throw instead; nothing expected here
				}

				@Override
				public void onComplete() {
					// nothing expected here
				}
			});

			// when: the first frame parks the emitting thread inside the delivery
			// callback and a second frame is accepted behind it while the flag still
			// advertises that drainer
			final AtomicBoolean firstAccepted = new AtomicBoolean();
			final AtomicReference<Throwable> firstFailure = new AtomicReference<>();
			final Thread emitter = new Thread(() -> {
				try {
					firstAccepted.set(session.emitFromTarget(first));
				}
				catch (final RuntimeException ex) {
					firstFailure.set(ex);
				}
			});
			emitter.start();
			assertThat(deliveryEntered.await(5, TimeUnit.SECONDS))
				.as("the emitting thread must be parked inside the delivery callback")
				.isTrue();
			final AtomicBoolean secondAccepted = new AtomicBoolean();
			final Thread producer = new Thread(() -> secondAccepted.set(session.emitFromTarget(second)));
			producer.start();
			producer.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(producer.isAlive()).as("the producer finished").isFalse();
			assertThat(secondAccepted.get()).as("the frame was accepted behind the stalled drainer").isTrue();

			releaseDelivery.countDown();
			emitter.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(emitter.isAlive()).as("the emitting thread finished").isFalse();
			assertThat(firstFailure.get()).as("a throwing delivery must not end the drain or reach the emitter")
				.isNull();
			assertThat(firstAccepted.get()).as("the first frame was accepted").isTrue();

			// then: the accepted frame is delivered with no further emission claiming
			// the queue; a drainer that exits exceptionally between observing the
			// empty queue and releasing its ownership used to strand exactly such a
			// frame, and the matched request ran into its timeout
			final Optional<JsonNode> delivered = session.targetToBrowser()
				.asFlux()
				.filter((frame) -> frame.get("id").intValue() == 2)
				.next()
				.blockOptional(Duration.ofSeconds(2));
			assertThat(delivered).as("an accepted frame must complete without future arrivals").isPresent();
			assertThat(delivered.get()).isSameAs(second);
			session.close();
		}

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a successor that claims the drain behind a predecessor's ordinary exit "
				+ "keeps its ownership and its accepted frames: the predecessor's exit path "
				+ "performs no shared cleanup after the ownership release")
		void emitFromTarget_successorClaimingBehindNormalHandoff_keepsOwnershipAndAcceptedFrames() throws Exception {
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(ProxySession.REPLAY_BUFFER_LIMIT);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession("s-handoff-ownership", transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			// the release probe parks a drainer after its ownership release; no
			// external thread can reach that window otherwise
			final CountDownLatch releaseProbeEntered = new CountDownLatch(1);
			final CountDownLatch releaseProbeGo = new CountDownLatch(1);
			final CountDownLatch successorDeliveryEntered = new CountDownLatch(1);
			final CountDownLatch successorDeliveryRelease = new CountDownLatch(1);
			session.answerFrameDrainerReleaseProbe = () -> {
				releaseProbeEntered.countDown();
				try {
					releaseProbeGo.await(10, TimeUnit.SECONDS);
				}
				catch (final InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			};
			final List<Integer> delivered = new CopyOnWriteArrayList<>();
			session.targetToBrowser().asFlux().subscribe(new Subscriber<JsonNode>() {

				@Override
				public void onSubscribe(final Subscription s) {
					s.request(Long.MAX_VALUE);
				}

				@Override
				public void onNext(final JsonNode frame) {
					final int id = frame.get("id").intValue();
					delivered.add(id);
					if (id == 2) {
						// park the successor's drainer mid-delivery so frames accepted
						// behind it are still queued when the predecessor's exit
						// completes
						successorDeliveryEntered.countDown();
						try {
							successorDeliveryRelease.await(10, TimeUnit.SECONDS);
						}
						catch (final InterruptedException ex) {
							Thread.currentThread().interrupt();
						}
					}
				}

				@Override
				public void onError(final Throwable t) {
					// nothing expected here
				}

				@Override
				public void onComplete() {
					// nothing expected here
				}
			});
			final JsonNode first = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);
			final JsonNode second = ProxySessionTests.this.mapper.createObjectNode().put("id", 2);
			final JsonNode third = ProxySessionTests.this.mapper.createObjectNode().put("id", 3);
			final JsonNode fourth = ProxySessionTests.this.mapper.createObjectNode().put("id", 4);

			// when: the predecessor drains its own frame to an empty queue; the probe
			// parks it after the ownership release, with the exit not yet complete
			final AtomicBoolean firstAccepted = new AtomicBoolean();
			final Thread predecessor = new Thread(() -> firstAccepted.set(session.emitFromTarget(first)));
			predecessor.start();
			assertThat(releaseProbeEntered.await(5, TimeUnit.SECONDS))
				.as("the predecessor must be parked after its ownership release")
				.isTrue();

			// a successor claims the released drain and parks mid-delivery
			final AtomicBoolean secondAccepted = new AtomicBoolean();
			final Thread successor = new Thread(() -> secondAccepted.set(session.emitFromTarget(second)));
			successor.start();
			assertThat(successorDeliveryEntered.await(5, TimeUnit.SECONDS))
				.as("the successor must have claimed the drain and be parked in delivery")
				.isTrue();

			// frames accepted behind the parked successor stay queued while the
			// predecessor is still inside its exit path
			assertThat(session.emitFromTarget(third)).as("third frame accepted").isTrue();
			assertThat(session.emitFromTarget(fourth)).as("fourth frame accepted").isTrue();

			// the predecessor finishes its exit with a successor already owning the drain
			releaseProbeGo.countDown();
			predecessor.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(predecessor.isAlive()).as("the predecessor finished").isFalse();
			assertThat(firstAccepted.get()).as("the predecessor's frame was accepted").isTrue();

			// the successor drains its own frame and everything accepted behind it
			successorDeliveryRelease.countDown();
			successor.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(successor.isAlive()).as("the successor finished").isFalse();
			assertThat(secondAccepted.get()).as("the successor's frame was accepted").isTrue();

			// then: a predecessor's exit that resets the flag or clears the queue while
			// a successor owns the drain used to discard exactly these queued frames
			assertThat(delivered).as("every accepted frame delivered exactly once")
				.containsExactlyInAnyOrder(1, 2, 3, 4);
			assertThat(delivered).doesNotHaveDuplicates();
			session.close();
		}

	}

	@Nested
	@DisplayName("bounded pending-delivery backlog")
	class PendingDeliveryBacklog {

		@Test
		@Story("Replayed answer consumption")
		@Severity(SeverityLevel.CRITICAL)
		@Description("with the drainer parked in a stalled delivery, the pending backlog is capped at "
				+ "PENDING_DELIVERY_LIMIT frames: frames beyond the bound get the terminal rejection while "
				+ "already-accepted frames keep their ordered delivery")
		void emitFromTarget_backlogAtBound_overflowsTerminallyAndAcceptedFramesKeepOrderedDelivery() throws Exception {
			// given: the shared replay limit and a delivery callback that parks the
			// single drainer on the first frame, exactly the stall that grows the
			// pending-delivery backlog
			final Sinks.Many<JsonNode> targetToBrowser = Sinks.many().replay().limit(ProxySession.REPLAY_BUFFER_LIMIT);
			final McpClientTransport transport = mock(McpClientTransport.class);
			given(transport.closeGracefully()).willReturn(Mono.empty());
			final ProxySession session = new ProxySession("s-delivery-backlog", transport,
					Sinks.many().unicast().onBackpressureBuffer(), targetToBrowser);
			final CountDownLatch deliveryEntered = new CountDownLatch(1);
			final CountDownLatch releaseDelivery = new CountDownLatch(1);
			final List<JsonNode> delivered = new ArrayList<>();
			session.targetToBrowser().asFlux().subscribe((frame) -> {
				delivered.add(frame);
				if (delivered.size() == 1) {
					deliveryEntered.countDown();
					try {
						releaseDelivery.await(10, TimeUnit.SECONDS);
					}
					catch (final InterruptedException ex) {
						Thread.currentThread().interrupt();
					}
				}
			});
			final JsonNode first = ProxySessionTests.this.mapper.createObjectNode().put("id", 1);
			final AtomicBoolean firstAccepted = new AtomicBoolean();
			final Thread emitter = new Thread(() -> firstAccepted.set(session.emitFromTarget(first)));
			emitter.start();
			assertThat(deliveryEntered.await(5, TimeUnit.SECONDS))
				.as("the emitting thread must be parked inside the delivery callback")
				.isTrue();

			// when: more frames than the bound arrive while the drainer is parked
			final int bound = ProxySession.PENDING_DELIVERY_LIMIT;
			final AtomicInteger acceptedByProducer = new AtomicInteger();
			final List<JsonNode> rejected = new ArrayList<>();
			final Thread producer = new Thread(() -> {
				for (int i = 0; i < bound + 4; i++) {
					final JsonNode frame = ProxySessionTests.this.mapper.createObjectNode().put("id", i + 2);
					if (session.emitFromTarget(frame)) {
						acceptedByProducer.incrementAndGet();
					}
					else {
						rejected.add(frame);
					}
				}
			});
			producer.start();
			producer.join(TimeUnit.SECONDS.toMillis(10));
			assertThat(producer.isAlive()).as("the producer finished").isFalse();

			// then: exactly one bound's worth of frames stays queued; the frames beyond
			// the bound are terminally rejected, the same semantics as an emission into
			// a cancelled or completed sink
			assertThat(acceptedByProducer.get()).as("the backlog must be capped at %d frames", bound).isEqualTo(bound);
			assertThat(rejected).as("the frames beyond the bound were rejected").hasSize(4);

			// and after the gate opens every accepted frame is delivered in publication
			// order and none of the rejected ones appears
			releaseDelivery.countDown();
			emitter.join(TimeUnit.SECONDS.toMillis(5));
			assertThat(emitter.isAlive()).as("the emitting thread finished").isFalse();
			assertThat(firstAccepted.get()).as("the first frame was accepted").isTrue();
			assertThat(delivered).as("first frame + every accepted frame").hasSize(bound + 1);
			assertThat(delivered.get(0)).isSameAs(first);
			for (int i = 1; i < delivered.size(); i++) {
				assertThat(delivered.get(i).get("id").intValue()).as("publication order at position %d", i)
					.isEqualTo(i + 1);
			}
			session.close();
			assertThat(session.isClosed()).isTrue();
		}

	}

}
