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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
		@Description("the consumed set is FIFO-bounded: the oldest entry becomes consumable again once "
				+ "evicted, the newest stays consumed")
		void tryConsumeAnswerFrame_fifoEviction_boundsMemory() {
			// given
			final ProxySession session = newSession();
			final JsonNode oldest = ProxySessionTests.this.mapper.createObjectNode().put("i", 0);
			assertThat(session.tryConsumeAnswerFrame(oldest)).isTrue();

			// when: overflow the bounded set
			JsonNode newest = null;
			for (int i = 1; i <= ProxySession.REPLAY_BUFFER_LIMIT; i++) {
				newest = ProxySessionTests.this.mapper.createObjectNode().put("i", i);
				assertThat(session.tryConsumeAnswerFrame(newest)).isTrue();
			}

			// then: the oldest entry was evicted (consumable again), the newest was not
			assertThat(session.tryConsumeAnswerFrame(oldest)).as("oldest entry evicted").isTrue();
			assertThat(session.tryConsumeAnswerFrame(newest)).as("newest entry still consumed").isFalse();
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
		@Severity(SeverityLevel.NORMAL)
		@Description("the consumed set holds at most the replay-limit entries: every frame still inside the "
				+ "replay window is never consumed twice, and a frame already out of the window is consumable again")
		void tryConsumeAnswerFrame_consumedSetBoundedByReplayLimit() {
			// given: a session whose targetToBrowser sink is built with the shared replay
			// limit, exactly as both proxy stacks build it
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
				assertThat(targetToBrowser.tryEmitNext(frame).isSuccess()).as("frame %d emitted", i).isTrue();
			}

			// when: a POST awaiter consumes every buffered frame, oldest first
			for (final JsonNode frame : frames) {
				assertThat(session.tryConsumeAnswerFrame(frame)).isTrue();
			}

			// then: every frame still inside the replay window is never consumed twice
			for (int i = total - limit; i < total; i++) {
				assertThat(session.tryConsumeAnswerFrame(frames.get(i)))
					.as("frame %d is still inside the replay window", i)
					.isFalse();
			}
			// and the consumed set held at most the replay-limit entries: the frame that
			// already left the window was evicted and is consumable again
			assertThat(session.tryConsumeAnswerFrame(frames.get(0)))
				.as("a frame out of the replay window must have been evicted from the consumed set")
				.isTrue();
			session.close();
		}

	}

}
