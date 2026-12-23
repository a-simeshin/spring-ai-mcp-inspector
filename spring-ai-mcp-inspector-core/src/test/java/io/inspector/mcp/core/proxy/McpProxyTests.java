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

import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.management.ThreadMXBean;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.client.transport.HttpRequestSnapshot;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpTransportException;
import io.qameta.allure.Description;
import io.qameta.allure.Epic;
import io.qameta.allure.Feature;
import io.qameta.allure.Severity;
import io.qameta.allure.SeverityLevel;
import io.qameta.allure.Story;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import io.inspector.mcp.core.auth.AuthProfileStore;
import io.inspector.mcp.core.auth.OAuth2ClientCredentialsTokenManager;
import io.inspector.mcp.core.auth.OAuth2GrantMode;
import io.inspector.mcp.core.auth.OAuth2Profile;
import io.inspector.mcp.core.timeline.BoundedTimelineService;
import io.inspector.mcp.core.timeline.McpTrafficRecorder;
import io.inspector.mcp.core.timeline.TimelineEvent;
import io.inspector.mcp.core.timeline.TimelineEventType;
import io.inspector.mcp.core.timeline.TimelineQuery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/** Unit tests for {@link McpProxy}. */
@Epic("MCP Inspector Core")
@Feature("MCP JSON-RPC frame relay")
class McpProxyTests {

	private final JsonMapper mapper = new JsonMapper();

	private McpProxy proxy;

	private McpClientTransport transport;

	private Sinks.Many<JsonNode> browserToTarget;

	private Sinks.Many<JsonNode> targetToBrowser;

	private ProxySession session;

	@BeforeEach
	void setUp() {
		this.proxy = new McpProxy(this.mapper);
		this.transport = mock(McpClientTransport.class);
		given(this.transport.closeGracefully()).willReturn(Mono.empty());
		this.browserToTarget = Sinks.many().unicast().onBackpressureBuffer();
		this.targetToBrowser = Sinks.many().replay().limit(64);
		this.session = new ProxySession("s-1", this.transport, this.browserToTarget, this.targetToBrowser);
	}

	@Nested
	@DisplayName("recordLocalExchange() records locally answered frames")
	class RecordLocalExchange {

		@Test
		@Story("Locally answered frames hit the traffic timeline")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a locally answered request/response pair is recorded as a correlated request and response in the traffic timeline")
		void recordLocalExchange_emitsCorrelatedRequestAndResponse() throws Exception {
			// given
			final BoundedTimelineService timeline = new BoundedTimelineService(16);
			final McpTrafficRecorder recorder = new McpTrafficRecorder(timeline);
			final McpProxy localProxy = new McpProxy(McpProxyTests.this.mapper, recorder);
			final JsonNode request = McpProxyTests.this.mapper
				.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tasks/get\",\"params\":{\"taskId\":\"t-1\"}}");
			final JsonNode response = McpProxyTests.this.mapper
				.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"taskId\":\"t-1\",\"status\":\"working\"}}");

			// when
			localProxy.recordLocalExchange(McpProxyTests.this.session, request, response);

			// then: the timeline contract is newest-first, so the locally produced
			// response comes before the recorded request
			final List<TimelineEvent> events = timeline.query(TimelineQuery.all());
			assertThat(events).hasSize(2);
			assertThat(events.get(0).type()).isEqualTo(TimelineEventType.MCP_JSONRPC_RESPONSE);
			assertThat(events.get(0).sessionId()).isEqualTo("s-1");
			assertThat(events.get(0).payload()).isEqualTo(response);
			assertThat(events.get(1).type()).isEqualTo(TimelineEventType.MCP_JSONRPC_REQUEST);
			assertThat(events.get(1).payload()).isEqualTo(request);
			assertThat(events.get(0).correlationId()).isEqualTo(events.get(1).correlationId());
			// the local exchange must not leave a dangling pending correlation behind
			assertThat(recorder.pendingCorrelations()).isZero();
		}

		@Test
		@Story("Locally answered frames hit the traffic timeline")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a locally answered -32602 error envelope is recorded as a correlated response and leaves no pending correlation behind")
		void recordLocalExchange_correlatesErrorEnvelopeAndClearsPendingCorrelation() throws Exception {
			// given
			final BoundedTimelineService timeline = new BoundedTimelineService(16);
			final McpTrafficRecorder recorder = new McpTrafficRecorder(timeline);
			final McpProxy localProxy = new McpProxy(McpProxyTests.this.mapper, recorder);
			final JsonNode request = McpProxyTests.this.mapper.readTree(
					"{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tasks/get\",\"params\":{\"taskId\":\"t-missing\"}}");
			final JsonNode errorResponse = McpProxyTests.this.mapper.readTree(
					"{\"jsonrpc\":\"2.0\",\"id\":3,\"error\":{\"code\":-32602,\"message\":\"Task not found: t-missing\"}}");

			// when
			localProxy.recordLocalExchange(McpProxyTests.this.session, request, errorResponse);

			// then: the timeline contract is newest-first, so the locally produced
			// error envelope comes before the recorded request
			final List<TimelineEvent> events = timeline.query(TimelineQuery.all());
			assertThat(events).hasSize(2);
			assertThat(events.get(0).type()).isEqualTo(TimelineEventType.MCP_JSONRPC_RESPONSE);
			assertThat(events.get(0).payload()).isEqualTo(errorResponse);
			assertThat(events.get(1).type()).isEqualTo(TimelineEventType.MCP_JSONRPC_REQUEST);
			assertThat(events.get(1).payload()).isEqualTo(request);
			assertThat(events.get(0).correlationId()).isEqualTo(events.get(1).correlationId());
			// the error envelope must release the pending correlation of its request
			assertThat(recorder.pendingCorrelations()).isZero();
		}

		@Test
		@Story("Locally answered frames hit the traffic timeline")
		@Severity(SeverityLevel.NORMAL)
		@Description("recordLocalExchange without a configured recorder is a no-op")
		void recordLocalExchange_withoutRecorder_isNoop() throws Exception {
			// given: the default proxy from setUp has no traffic recorder
			final JsonNode request = McpProxyTests.this.mapper
				.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tasks/list\"}");
			final JsonNode response = McpProxyTests.this.mapper
				.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tasks\":[]}}");

			// when + then: must not throw
			McpProxyTests.this.proxy.recordLocalExchange(McpProxyTests.this.session, request, response);
		}

	}

	@Nested
	@DisplayName("start() — browser → target")
	class BrowserToTarget {

		@Test
		@Story("Relay browser frame to target")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a JSON frame pushed into browserToTarget is deserialized and forwarded to the target transport")
		void start_relaysBrowserFrameToTargetTransport() {
			// given
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final JsonNode frame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 7)
				.put("method", "tools/list");

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(frame);

			// then
			final ArgumentCaptor<JSONRPCMessage> captor = ArgumentCaptor.forClass(JSONRPCMessage.class);
			verify(McpProxyTests.this.transport, timeout(1000)).sendMessage(captor.capture());
			assertThat(captor.getValue()).isInstanceOf(McpSchema.JSONRPCRequest.class);
			final McpSchema.JSONRPCRequest request = (McpSchema.JSONRPCRequest) captor.getValue();
			assertThat(request.method()).isEqualTo("tools/list");
		}

		@Test
		@Story("Upstream send runs off the emitting thread")
		@Severity(SeverityLevel.CRITICAL)
		@Description("sendMessage is subscribed on boundedElastic, not on the thread that emitted the frame: on the "
				+ "reactive stack the emitter is the Netty event loop of the inbound POST and legacy transports block "
				+ "it for the whole upstream round trip (issue #356)")
		void start_whenFrameEmittedFromTestThread_sendRunsOffEmitterThread() throws InterruptedException {
			// given - sendMessage records the thread it executes on (the subscription
			// thread, same as the blocking HttpClient.send of the legacy transport)
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			final AtomicReference<String> sendThread = new AtomicReference<>();
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willAnswer((inv) -> Mono.<Void>fromRunnable(() -> sendThread.set(Thread.currentThread().getName())));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final String emitterThread = Thread.currentThread().getName();

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 7)
				.put("method", "tools/list"));

			// then - the send ran, and on a boundedElastic worker, not on the
			// emitting thread (RED before the fix: the send ran on the emitter)
			verify(McpProxyTests.this.transport, timeout(1000)).sendMessage(any());
			final long deadline = System.currentTimeMillis() + 1000;
			while (sendThread.get() == null && System.currentTimeMillis() < deadline) {
				Thread.sleep(10);
			}
			assertThat(sendThread.get()).isNotEqualTo(emitterThread).startsWith("boundedElastic");
		}

		@Test
		@Story("Malformed frame is dropped")
		@Severity(SeverityLevel.NORMAL)
		@Description("a malformed JSON-RPC frame is dropped and never reaches the target transport")
		void start_withMalformedFrame_doesNotForwardToTarget() {
			// given
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final JsonNode malformed = McpProxyTests.this.mapper.createObjectNode().put("totally", "not-json-rpc");

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(malformed);

			// then
			verify(McpProxyTests.this.transport, never()).sendMessage(any());
		}

		@Test
		@Story("sendMessage failure is contained")
		@Severity(SeverityLevel.NORMAL)
		@Description("a sendMessage failure is logged and the relay keeps forwarding subsequent frames")
		void start_whenSendMessageFails_continuesRelayingNextFrame() {
			// given
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willReturn(Mono.error(new RuntimeException("send failed")), Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when — two valid frames; the first send errors, the second must still be
			// relayed
			McpProxyTests.this.browserToTarget
				.tryEmitNext(McpProxyTests.this.mapper.createObjectNode().put("jsonrpc", "2.0").put("method", "ping"));
			McpProxyTests.this.browserToTarget.tryEmitNext(McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.put("method", "tools/list"));

			// then
			verify(McpProxyTests.this.transport, timeout(1000).times(2)).sendMessage(any());
		}

		@Test
		@Story("sendMessage failure is surfaced")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a sendMessage failure (e.g. connection refused) fails the session upstream so per-request awaiters and the SSE backchannel wake fast")
		void start_whenSendMessageFails_terminatesUpstream() throws InterruptedException {
			// given — the SDK masks sendMessage errors and re-surfaces them on the
			// pump as a wrapped completion failure
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			final java.util.concurrent.CompletionException connectError = new java.util.concurrent.CompletionException(
					new java.net.ConnectException("Connection refused"));
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.error(connectError));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize"));

			// then — the upstream failure is propagated to the browser side instead of
			// being swallowed until the streamable-request timeout
			verify(McpProxyTests.this.transport, timeout(1000)).sendMessage(any());
			// the send failure now surfaces from the boundedElastic worker the send
			// is subscribed on (issue #356), so poll instead of asserting
			// synchronously after the send's assembly
			final long terminationDeadline = System.currentTimeMillis() + 1000;
			while (!McpProxyTests.this.session.isUpstreamTerminated()
					&& System.currentTimeMillis() < terminationDeadline) {
				Thread.sleep(10);
			}
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isTrue();
			StepVerifier.create(McpProxyTests.this.targetToBrowser.asFlux())
				.expectError()
				.verify(Duration.ofSeconds(1));
		}

		@Test
		@Story("sendMessage failure is surfaced")
		@Severity(SeverityLevel.NORMAL)
		@Description("a proxy invalid_request rejection (restricted custom header name) fails the session: every "
				+ "further frame would fail the same customizer check, so the session is unusable")
		void start_whenSendFailsWithInvalidProxyRequest_terminatesUpstream() throws InterruptedException {
			// given: the factory's fail-fast rejection surfaces on the pump
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willReturn(Mono.error(new InvalidProxyRequestException(
						"custom header 'host' is not allowed by the JDK HTTP client: restricted header name")));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize"));

			// then: classified invalid_request, the session is torn down
			verify(McpProxyTests.this.transport, timeout(1000)).sendMessage(any());
			// the send failure now surfaces from the boundedElastic worker the send
			// is subscribed on (issue #356), so poll instead of asserting
			// synchronously after the send's assembly
			final long terminationDeadline = System.currentTimeMillis() + 1000;
			while (!McpProxyTests.this.session.isUpstreamTerminated()
					&& System.currentTimeMillis() < terminationDeadline) {
				Thread.sleep(10);
			}
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isTrue();
		}

		@Test
		@Story("sendMessage failure is contained")
		@Severity(SeverityLevel.NORMAL)
		@Description("a foreign IllegalArgumentException (NumberFormatException) does not stop the relay: the next "
				+ "frame is still forwarded, same as any other send failure")
		void start_whenSendFailsWithForeignIllegalArgument_keepsRelaying() {
			// given: a JDK parser blow-up is not a proxy rejection
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willReturn(Mono.error(new NumberFormatException("For input string: \"pw-123\"")), Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when: two valid frames; the first send errors, the second must relay
			McpProxyTests.this.browserToTarget
				.tryEmitNext(McpProxyTests.this.mapper.createObjectNode().put("jsonrpc", "2.0").put("method", "ping"));
			McpProxyTests.this.browserToTarget.tryEmitNext(McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.put("method", "tools/list"));

			// then: both frames were sent, the foreign IAE did not stop the relay
			// itself (the unconditional send-failure teardown is the D9/#89 behaviour
			// and applies to every error type alike; the classification only decides
			// the wire reason, which the classify unit tests pin separately)
			verify(McpProxyTests.this.transport, timeout(1000).times(2)).sendMessage(any());
		}

		@Test
		@Story("Handshake ordering")
		@Severity(SeverityLevel.CRITICAL)
		@Description("initialize and tools/list sent back-to-back must reach the transport in order: "
				+ "initialize first, then tools/list. The sends are recorded when their sendMessage "
				+ "Mono is subscribed (the actual send), not when the relay assembles the Mono: the "
				+ "pump builds the gated send Mono before the gate opens, so only subscription-time "
				+ "capture detects a gate that never opens")
		void start_handshakeGate_ordersInitializeBeforeNonHandshakeFrames() throws InterruptedException {
			// given - sendMessage records the frame when the returned Mono is
			// subscribed (the actual send), not at Mono assembly time
			final List<JSONRPCMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willAnswer((inv) -> Mono.<Void>fromRunnable(() -> sent.add(inv.getArgument(0))));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when: send initialize and tools/list back-to-back without waiting for a
			// response
			final JsonNode initFrame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize");
			final JsonNode toolsListFrame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.put("method", "tools/list");
			McpProxyTests.this.browserToTarget.tryEmitNext(initFrame);
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame);

			// then: both sends subscribed, initialize first, then tools/list
			final long deadline = System.currentTimeMillis() + 1000;
			while (sent.size() < 2 && System.currentTimeMillis() < deadline) {
				Thread.sleep(10);
			}
			assertThat(sent).hasSize(2);
			assertThat(sent.get(0)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("initialize"));
			assertThat(sent.get(1)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("tools/list"));
		}

		@Test
		@Story("Handshake ordering")
		@Severity(SeverityLevel.CRITICAL)
		@Description("while the initialize send is still in flight, the gate stays closed: the "
				+ "tools/list send subscribes only after the initialize send completes and opens the "
				+ "gate, so a gate that never opens (e.g. a no-op success path) leaves tools/list "
				+ "unsent instead of letting it through")
		void start_whenInitializeSendStillInFlight_toolsListSendSubscribesOnlyAfterGateOpens()
				throws InterruptedException {
			// given - the initialize send blocks in the transport until the test
			// releases the latch; the tools/list send records its subscription
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			final java.util.concurrent.CountDownLatch initSendLatch = new java.util.concurrent.CountDownLatch(1);
			final List<JSONRPCMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
			given(McpProxyTests.this.transport.sendMessage(any())).willAnswer((inv) -> {
				final JSONRPCMessage message = inv.getArgument(0);
				if (message instanceof McpSchema.JSONRPCRequest request
						&& McpSchema.METHOD_INITIALIZE.equals(request.method())) {
					return Mono.<Void>fromRunnable(() -> {
						try {
							initSendLatch.await();
						}
						catch (final InterruptedException interrupted) {
							Thread.currentThread().interrupt();
						}
					});
				}
				return Mono.<Void>fromRunnable(() -> sent.add(message));
			});
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(initFrame());
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then - while the initialize send is in flight the gate is closed and the
			// tools/list send has not subscribed (RED if the gate opens early)
			Thread.sleep(300);
			assertThat(sent).isEmpty();

			// releasing the initialize send completes it and opens the gate: now the
			// tools/list send subscribes (RED if the success path never opens the gate)
			initSendLatch.countDown();
			final long gateDeadline = System.currentTimeMillis() + 1000;
			while (sent.isEmpty() && System.currentTimeMillis() < gateDeadline) {
				Thread.sleep(10);
			}
			assertThat(sent).hasSize(1);
			assertThat(sent.get(0)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("tools/list"));
		}

		@Test
		@Story("Handshake gate release on error")
		@Severity(SeverityLevel.CRITICAL)
		@Description("when initialize sendMessage errors, the handshake gate is released with the error, "
				+ "and subsequent frames waiting on the gate fail fast instead of hanging forever")
		void start_whenInitializeErrors_releasesGateWaiters() throws InterruptedException {
			// given - initialize send fails
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willReturn(Mono.error(new RuntimeException("init failed")));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when: send initialize (which errors) and tools/list back-to-back
			McpProxyTests.this.browserToTarget.tryEmitNext(initFrame());
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then: initialize was sent, the gate was released with the error,
			// and the session is terminated. The termination surfaces from the
			// boundedElastic worker the send is subscribed on, so poll instead of
			// asserting synchronously after the send's invocation. The tools/list
			// frame waiting on the gate completed (via error) instead of hanging
			// forever.
			verify(McpProxyTests.this.transport, timeout(1000).atLeast(1)).sendMessage(any());
			final long terminationDeadline = System.currentTimeMillis() + 1000;
			while (!McpProxyTests.this.session.isUpstreamTerminated()
					&& System.currentTimeMillis() < terminationDeadline) {
				Thread.sleep(10);
			}
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isTrue();
			StepVerifier.create(McpProxyTests.this.targetToBrowser.asFlux())
				.expectError()
				.verify(Duration.ofSeconds(3));
		}

		@Test
		@Story("Handshake gate release on timeout")
		@Severity(SeverityLevel.CRITICAL)
		@Description("when initialize sendMessage never completes, the 1-minute timeout releases the "
				+ "handshake gate with an error, and subsequent frames do not hang forever")
		void start_whenInitializeTimesOut_releasesGateWaiters() {
			// given - initialize send never completes
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.never());

			// when + then: advance virtual time past the 1-minute timeout.
			// The timeout fires, releasing the gate with an error and failing the
			// session via onErrorResume. tools/list, blocked on the gate, completes
			// with the error instead of hanging forever.
			StepVerifier.withVirtualTime(() -> {
				McpProxyTests.this.proxy.start(McpProxyTests.this.session);
				McpProxyTests.this.browserToTarget.tryEmitNext(initFrame());
				McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());
				return McpProxyTests.this.targetToBrowser.asFlux();
			}).thenAwait(Duration.ofMinutes(1).plusSeconds(1)).expectError().verify();
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isTrue();
		}

		private static JsonNode initFrame() {
			return new JsonMapper().createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize");
		}

		private static JsonNode toolsListFrame() {
			return new JsonMapper().createObjectNode().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list");
		}

	}

	@Nested
	@DisplayName("start() - upstream warm-up")
	class WarmUp {

		@Test
		@Story("Handshake ordering")
		@Severity(SeverityLevel.CRITICAL)
		@Description("with the warm-up enabled, initialize first fires the configured number of "
				+ "warm-up pings and only then releases the gated tools/list send, so the burst rides "
				+ "loop-spread pooled connections instead of racing the upstream acceptor")
		void initialize_warmsUpstreamConnections_beforeReleasingNonHandshakeFrames() throws InterruptedException {
			// given - a proxy warming two spare upstream connections; sendMessage
			// records the frame when the returned Mono is subscribed (the actual send)
			final McpProxy warmProxy = new McpProxy(McpProxyTests.this.mapper, null, null, null, null, 2);
			final List<JSONRPCMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willAnswer((inv) -> Mono.<Void>fromRunnable(() -> sent.add(inv.getArgument(0))));
			warmProxy.start(McpProxyTests.this.session);

			// when: initialize, then a regular frame
			final JsonNode initFrame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize");
			McpProxyTests.this.browserToTarget.tryEmitNext(initFrame);
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then: initialize, two pings, tools/list - in that order
			final long deadline = System.currentTimeMillis() + 1000;
			while (sent.size() < 4 && System.currentTimeMillis() < deadline) {
				Thread.sleep(10);
			}
			assertThat(sent).hasSize(4);
			assertThat(sent.get(0)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("initialize"));
			assertThat(sent.get(1)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class, (req) -> {
				assertThat(req.method()).isEqualTo("ping");
				assertThat(McpProxyTests.this.session.isProbeId((String) req.id())).isTrue();
			});
			assertThat(sent.get(2)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class, (req) -> {
				assertThat(req.method()).isEqualTo("ping");
				assertThat(McpProxyTests.this.session.isProbeId((String) req.id())).isTrue();
			});
			assertThat(sent.get(3)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("tools/list"));
		}

		@Test
		@Story("Handshake ordering")
		@Severity(SeverityLevel.NORMAL)
		@Description("with the warm-up disabled (bare wiring default), initialize opens the gate "
				+ "directly and no ping frames are relayed to the transport")
		void initialize_skipsWarmUp_whenDisabled() throws InterruptedException {
			// given - the bare-wiring proxy warms nothing
			final List<JSONRPCMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willAnswer((inv) -> Mono.<Void>fromRunnable(() -> sent.add(inv.getArgument(0))));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when: initialize, then a regular frame
			final JsonNode initFrame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize");
			McpProxyTests.this.browserToTarget.tryEmitNext(initFrame);
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then: exactly initialize and tools/list are relayed, no pings
			final long deadline = System.currentTimeMillis() + 1000;
			while (sent.size() < 2 && System.currentTimeMillis() < deadline) {
				Thread.sleep(10);
			}
			assertThat(sent).hasSize(2);
			assertThat(sent.get(0)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("initialize"));
			assertThat(sent.get(1)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("tools/list"));
		}

		@Test
		@Story("Handshake ordering")
		@Severity(SeverityLevel.CRITICAL)
		@Description("when the warm-up pings never settle (an upstream that accepts and never answers), "
				+ "the cap opens the handshake gate and the held frame is dispatched anyway")
		void initialize_gateOpensAfterCap_whenWarmUpPingsNeverSettle() throws InterruptedException {
			// given - pings record the send and then hang forever
			final McpProxy warmProxy = new McpProxy(McpProxyTests.this.mapper, null, null, null, null, 2);
			final List<JSONRPCMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willAnswer((inv) -> {
				final JSONRPCMessage frame = inv.getArgument(0);
				if (frame instanceof McpSchema.JSONRPCRequest req && "ping".equals(req.method())) {
					return Mono.<Void>fromRunnable(() -> sent.add(frame)).then(Mono.never());
				}
				return Mono.<Void>fromRunnable(() -> sent.add(frame));
			});
			warmProxy.start(McpProxyTests.this.session);

			// when: initialize, then a regular frame held by the handshake gate
			final JsonNode initFrame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize");
			McpProxyTests.this.browserToTarget.tryEmitNext(initFrame);
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then: the cap opens the gate and the held tools/list is dispatched
			final long deadline = System.currentTimeMillis() + McpProxy.WARMUP_CONNECTIONS_CAP.toMillis() + 3000;
			// wait from the empty initial state too: frames are dispatched
			// asynchronously, so the list may still be empty on entry
			while ((sent.isEmpty() || !isToolsList(sent.get(sent.size() - 1)))
					&& System.currentTimeMillis() < deadline) {
				Thread.sleep(50);
			}
			assertThat(sent).as("handshake gate never opened: no frame dispatched within the deadline").isNotEmpty();
			assertThat(sent.get(sent.size() - 1)).isInstanceOfSatisfying(McpSchema.JSONRPCRequest.class,
					(req) -> assertThat(req.method()).isEqualTo("tools/list"));
		}

		@Test
		@Story("Handshake ordering")
		@Severity(SeverityLevel.CRITICAL)
		@Description("warm pings are dispatched like relayed frames: on a transport that blocks the "
				+ "subscribing thread, all configured pings subscribe concurrently instead of running "
				+ "back to back on the initialize-completion worker")
		void warmUpPings_dispatchConcurrently_onSubscriptionBlockingTransport() throws InterruptedException {
			// given - every ping send blocks at subscription until all pings subscribed
			final int warm = 3;
			final McpProxy warmProxy = new McpProxy(McpProxyTests.this.mapper, null, null, null, null, warm);
			final List<JSONRPCMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
			final CountDownLatch allPingsSubscribed = new CountDownLatch(warm);
			final AtomicInteger concurrentPings = new AtomicInteger();
			final AtomicInteger maxConcurrentPings = new AtomicInteger();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willAnswer((inv) -> {
				final JSONRPCMessage frame = inv.getArgument(0);
				return Mono.<Void>fromRunnable(() -> {
					sent.add(frame);
					if (!(frame instanceof McpSchema.JSONRPCRequest req) || !"ping".equals(req.method())) {
						return;
					}
					final int concurrent = concurrentPings.incrementAndGet();
					maxConcurrentPings.accumulateAndGet(concurrent, Math::max);
					allPingsSubscribed.countDown();
					try {
						// hold the send open until every ping has subscribed: with
						// serialized dispatch this await times out and the ping
						// completes alone
						assertThat(allPingsSubscribed.await(5, TimeUnit.SECONDS)).isTrue();
					}
					catch (final InterruptedException ex) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException("interrupted while waiting for concurrent pings", ex);
					}
					concurrentPings.decrementAndGet();
				});
			});
			warmProxy.start(McpProxyTests.this.session);

			// when: the session opens with initialize
			final JsonNode initFrame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize");
			McpProxyTests.this.browserToTarget.tryEmitNext(initFrame);

			// then: all pings subscribed concurrently before any of them completed
			assertThat(allPingsSubscribed.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(maxConcurrentPings.get()).isEqualTo(warm);
		}

		private static JsonNode toolsListFrame() {
			return new JsonMapper().createObjectNode().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list");
		}

		private static boolean isToolsList(final JSONRPCMessage message) {
			return message instanceof McpSchema.JSONRPCRequest req && "tools/list".equals(req.method());
		}

	}

	@Nested
	@DisplayName("start() — target → browser")
	class TargetToBrowser {

		@Test
		@Story("Relay target frame to browser")
		@Severity(SeverityLevel.CRITICAL)
		@Description("the connect handler converts an inbound typed frame to a JsonNode, "
				+ "emits it on targetToBrowser and touches the session")
		@SuppressWarnings("unchecked")
		void start_relaysTargetFrameToBrowserSinkAndTouches() {
			// given
			final ArgumentCaptor<Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>>> handlerCaptor = ArgumentCaptor
				.forClass(Function.class);
			given(McpProxyTests.this.transport.connect(handlerCaptor.capture())).willReturn(Mono.empty());
			final java.time.Instant before = McpProxyTests.this.session.lastActivity();

			// when
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler = handlerCaptor.getValue();
			final McpSchema.JSONRPCResponse inbound = new McpSchema.JSONRPCResponse("2.0", 7,
					McpProxyTests.this.mapper.createObjectNode().put("ok", true), null);
			final Mono<JSONRPCMessage> reply = handler.apply(Mono.just(inbound));

			// then — handler returns empty (proxy never originates a reply)
			StepVerifier.create(reply).verifyComplete();
			// and the inbound frame was emitted to the browser sink
			StepVerifier.create(McpProxyTests.this.targetToBrowser.asFlux().next())
				.assertNext((node) -> assertThat(node.get("id").asInt()).isEqualTo(7))
				.thenCancel()
				.verify(Duration.ofSeconds(1));
			assertThat(McpProxyTests.this.session.lastActivity()).isAfterOrEqualTo(before);
		}

		@Test
		@Story("Browser sink emit failure is contained")
		@Severity(SeverityLevel.NORMAL)
		@Description("when the browser sink is already complete, the connect handler logs the emit failure "
				+ "and still returns an empty reply")
		@SuppressWarnings("unchecked")
		void start_whenBrowserSinkComplete_handlerSwallowsEmitFailure() {
			// given — complete the browser sink so tryEmitNext reports a failure result
			McpProxyTests.this.targetToBrowser.tryEmitComplete();
			final ArgumentCaptor<Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>>> handlerCaptor = ArgumentCaptor
				.forClass(Function.class);
			given(McpProxyTests.this.transport.connect(handlerCaptor.capture())).willReturn(Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler = handlerCaptor.getValue();
			final McpSchema.JSONRPCResponse inbound = new McpSchema.JSONRPCResponse("2.0", 1,
					McpProxyTests.this.mapper.createObjectNode().put("ok", true), null);

			// when
			final Mono<JSONRPCMessage> reply = handler.apply(Mono.just(inbound));

			// then — the handler never originates a reply even when emission fails
			StepVerifier.create(reply).verifyComplete();
		}

		@Test
		@Story("Probe response is filtered")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a JSON-RPC response whose id is a registered probe id is removed from the probe set, "
				+ "never forwarded to the browser, and does not touch session activity")
		@SuppressWarnings("unchecked")
		void start_whenProbeResponse_filteredAndRemovedFromProbeSet() {
			// given
			final String probeId = McpProxyTests.this.session.nextProbeId();
			final ArgumentCaptor<Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>>> handlerCaptor = ArgumentCaptor
				.forClass(Function.class);
			given(McpProxyTests.this.transport.connect(handlerCaptor.capture())).willReturn(Mono.never());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler = handlerCaptor.getValue();
			final java.time.Instant before = McpProxyTests.this.session.lastActivity();
			final McpSchema.JSONRPCResponse probeResponse = new McpSchema.JSONRPCResponse("2.0", probeId,
					McpProxyTests.this.mapper.createObjectNode(), null);

			// when
			StepVerifier.create(handler.apply(Mono.just(probeResponse))).verifyComplete();

			// then: the probe id is gone (its removal cancels the answer deadline)
			assertThat(McpProxyTests.this.session.isProbeId(probeId)).isFalse();
			// and nothing reached the browser sink (subscribe after the fact: the
			// replay sink would still hold a frame if one had been emitted)
			StepVerifier.create(McpProxyTests.this.targetToBrowser.asFlux().next())
				.thenAwait(Duration.ofMillis(200))
				.thenCancel()
				.verify(Duration.ofSeconds(1));
			// and probe traffic does not count as activity
			assertThat(McpProxyTests.this.session.lastActivity()).isEqualTo(before);
		}

		@Test
		@Story("Negative-integer user response is NOT filtered")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a user frame with a negative integer id collides with nothing: probe ids are "
				+ "strings, so the response is relayed to the browser (no 504 for the POST awaiter)")
		@SuppressWarnings("unchecked")
		void start_whenNegativeIntegerIdUserResponse_relayedToBrowser() {
			// given
			final ArgumentCaptor<Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>>> handlerCaptor = ArgumentCaptor
				.forClass(Function.class);
			given(McpProxyTests.this.transport.connect(handlerCaptor.capture())).willReturn(Mono.never());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler = handlerCaptor.getValue();
			final McpSchema.JSONRPCResponse userResponse = new McpSchema.JSONRPCResponse("2.0", -1,
					McpProxyTests.this.mapper.createObjectNode().put("ok", true), null);

			// when
			StepVerifier.create(handler.apply(Mono.just(userResponse))).verifyComplete();

			// then: relayed verbatim; the probe filter only swallows mcpi-probe-* ids
			StepVerifier.create(McpProxyTests.this.targetToBrowser.asFlux().next())
				.assertNext((node) -> assertThat(node.get("id").asInt()).isEqualTo(-1))
				.thenCancel()
				.verify(Duration.ofSeconds(1));
		}

		@Test
		@Story("Per-frame handler completion keeps the session alive")
		@Severity(SeverityLevel.CRITICAL)
		@Description("the SDK invokes the connect handler once per inbound frame on a Mono that "
				+ "completes after that single frame (HttpClientSseClientTransport applies it as "
				+ "handler.apply(Mono.just(msg))), so the handler's completion is NOT an upstream "
				+ "disconnect signal: completing the targetToBrowser sink there would close the "
				+ "browser-facing stream after the first relayed frame on a live session. The sink "
				+ "must still accept a second frame afterwards")
		@SuppressWarnings("unchecked")
		void start_whenPerFrameHandlerCompletes_keepsSessionAlive() {
			// given
			final ArgumentCaptor<Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>>> handlerCaptor = ArgumentCaptor
				.forClass(Function.class);
			given(McpProxyTests.this.transport.connect(handlerCaptor.capture())).willReturn(Mono.never());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler = handlerCaptor.getValue();

			// when: the SDK hands two consecutive per-frame Monos (two relayed frames)
			final McpSchema.JSONRPCResponse first = new McpSchema.JSONRPCResponse("2.0", 1,
					McpProxyTests.this.mapper.createObjectNode().put("n", 1), null);
			final McpSchema.JSONRPCResponse second = new McpSchema.JSONRPCResponse("2.0", 2,
					McpProxyTests.this.mapper.createObjectNode().put("n", 2), null);
			StepVerifier.create(handler.apply(Mono.just(first))).verifyComplete();
			StepVerifier.create(handler.apply(Mono.just(second))).verifyComplete();

			// then: both frames relayed in order, session alive, sink still open
			StepVerifier.create(McpProxyTests.this.targetToBrowser.asFlux().take(2))
				.expectNextMatches((node) -> node.get("id").asInt() == 1)
				.expectNextMatches((node) -> node.get("id").asInt() == 2)
				.verifyComplete();
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isFalse();
		}

		@Test
		@Story("Inbound stream error fails upstream")
		@Severity(SeverityLevel.CRITICAL)
		@Description("an upstream disconnect that errors the inbound message stream is propagated "
				+ "via failUpstream")
		@SuppressWarnings("unchecked")
		void start_whenInboundStreamErrors_failsUpstream() {
			// given
			final ArgumentCaptor<Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>>> handlerCaptor = ArgumentCaptor
				.forClass(Function.class);
			given(McpProxyTests.this.transport.connect(handlerCaptor.capture())).willReturn(Mono.never());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler = handlerCaptor.getValue();

			// when
			final Mono<JSONRPCMessage> reply = handler
				.apply(Mono.error(new RuntimeException("upstream connection dropped")));
			StepVerifier.create(reply).expectError(RuntimeException.class).verify(Duration.ofSeconds(1));

			// then
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isTrue();
		}

	}

	@Nested
	@DisplayName("start() — connect wiring")
	class ConnectWiring {

		@Test
		@Story("Readiness signal")
		@Severity(SeverityLevel.NORMAL)
		@Description("start() returns the Mono produced by the transport's connect() call")
		void start_returnsConnectReadinessMono() {
			// given
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());

			// when
			final Mono<Void> started = McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// then
			StepVerifier.create(started).verifyComplete();
			verify(McpProxyTests.this.transport).connect(any());
		}

		@Test
		@Story("Connect success is not upstream death")
		@Severity(SeverityLevel.CRITICAL)
		@Description("per the McpClientTransport contract, connect() completes as soon as the client "
				+ "is set up (for the SSE transport that is the endpoint prologue): a successful connect "
				+ "must NOT fail the upstream")
		void start_whenConnectSucceeds_upstreamStaysAlive() {
			// given
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());

			// when
			McpProxyTests.this.proxy.start(McpProxyTests.this.session).block(Duration.ofSeconds(1));

			// then: the session must NOT be torn down just because connect() completed
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isFalse();
		}

		@Test
		@Story("Connect failure")
		@Severity(SeverityLevel.NORMAL)
		@Description("a connect() failure is surfaced through the returned Mono")
		void start_whenConnectFails_propagatesError() {
			// given
			given(McpProxyTests.this.transport.connect(any()))
				.willReturn(Mono.error(new IllegalStateException("connect failed")));

			// when
			final Mono<Void> started = McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// then
			StepVerifier.create(started)
				.expectErrorMatches(
						(err) -> err instanceof IllegalStateException && err.getMessage().equals("connect failed"))
				.verify(Duration.ofSeconds(1));
			// and the session is NOT terminated here: the SSE layer owns the
			// teardown (D3 error event first, then registry.removeAndClose), and a
			// failUpstream in start() would complete the browser sink before the
			// structured error event lands
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isFalse();
		}

	}

	@Nested
	@DisplayName("constructor")
	class Constructor {

		@Test
		@Story("Null JsonMapper fallback")
		@Severity(SeverityLevel.MINOR)
		@Description("a null JsonMapper falls back to a default instance and the proxy still wires connect()")
		void constructor_withNullMapper_stillWiresProxy() {
			// given
			final McpProxy nullMapperProxy = new McpProxy(null);
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());

			// when
			final Mono<Void> started = nullMapperProxy.start(McpProxyTests.this.session);

			// then
			StepVerifier.create(started).verifyComplete();
		}

	}

	@Nested
	@DisplayName("OAuth2 one-retry (D9)")
	class OAuth2OneRetry {

		private StubTokenServer tokenServer;

		private OAuth2ClientCredentialsTokenManager manager;

		private AuthProfileStore store;

		@BeforeEach
		void setUp() throws IOException {
			this.tokenServer = new StubTokenServer();
			this.tokenServer.start();
			this.manager = new OAuth2ClientCredentialsTokenManager(
					java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), null);
			this.store = new AuthProfileStore();
			McpProxyTests.this.proxy = new McpProxy(McpProxyTests.this.mapper, this.store, this.manager, null);
		}

		@AfterEach
		void tearDown() {
			this.tokenServer.stop();
		}

		@Test
		@Story("One-retry")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a 401 on a client-credentials session refreshes the token (client_credentials, never refresh_token) and re-sends ONCE")
		void sendMessage_401_refreshesTokenAndRetriesOnce() {
			// given - a session bound to a client-credentials profile with stored
			// credentials and a cached token
			bindClientCredentialsSession();
			this.tokenServer.respond(200, "{\"access_token\":\"tok-2\",\"expires_in\":3600,\"token_type\":\"Bearer\"}");
			final Throwable unauthorized = authz401();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.error(unauthorized))
				.willReturn(Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then - exactly two send attempts: the original and the retry with the
			// fresh token; the refresh re-exchanged stored client credentials (no
			// refresh_token grant) and the session survived
			awaitTrue(() -> "Bearer tok-2".equals(McpProxyTests.this.session.authorizationRef().get()),
					Duration.ofSeconds(3));
			verify(McpProxyTests.this.transport, timeout(3000).times(2)).sendMessage(any());
			final String refreshBody = this.tokenServer.requestBodies().get(1);
			assertThat(refreshBody).contains("grant_type=client_credentials");
			assertThat(refreshBody).doesNotContain("refresh_token");
			assertThat(this.tokenServer.requestCount()).isEqualTo(2);
			assertThat(McpProxyTests.this.session.authorizationRef().get()).isEqualTo("Bearer tok-2");
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isFalse();
		}

		@Test
		@Story("One-retry")
		@Severity(SeverityLevel.NORMAL)
		@Description("the re-send after the token refresh also subscribes on boundedElastic, not on the thread that "
				+ "emitted the frame (issue #356)")
		void sendMessage_retrySendAlsoRunsOffEmitterThread() {
			// given
			bindClientCredentialsSession();
			this.tokenServer.respond(200, "{\"access_token\":\"tok-2\",\"expires_in\":3600,\"token_type\":\"Bearer\"}");
			final Throwable unauthorized = authz401();
			final AtomicReference<String> retryThread = new AtomicReference<>();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.error(unauthorized))
				.willReturn(Mono.<Void>fromRunnable(() -> retryThread.set(Thread.currentThread().getName())));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final String emitterThread = Thread.currentThread().getName();

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then - two send attempts, and the re-send ran on boundedElastic,
			// not on the emitting thread
			verify(McpProxyTests.this.transport, timeout(3000).times(2)).sendMessage(any());
			awaitTrue(() -> retryThread.get() != null, Duration.ofSeconds(3));
			assertThat(retryThread.get()).isNotNull().isNotEqualTo(emitterThread).startsWith("boundedElastic");
		}

		@Test
		@Story("One-retry")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a second 401 after the refresh aborts: exactly one retry, then the session fails upstream")
		void sendMessage_second401_abortsAfterOneRetry() {
			// given
			bindClientCredentialsSession();
			this.tokenServer.respond(200, "{\"access_token\":\"tok-2\",\"expires_in\":3600,\"token_type\":\"Bearer\"}");
			final Throwable unauthorized = authz401();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.error(unauthorized));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then - one retry happened (two sends total), then the session failed
			// upstream instead of retrying again
			awaitTrue(() -> McpProxyTests.this.session.isUpstreamTerminated(), Duration.ofSeconds(3));
			verify(McpProxyTests.this.transport, timeout(3000).times(2)).sendMessage(any());
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isTrue();
		}

		@Test
		@Story("One-retry")
		@Severity(SeverityLevel.NORMAL)
		@Description("a non-auth transport failure is NOT retried")
		void sendMessage_plainFailure_isNotRetried() {
			// given
			bindClientCredentialsSession();
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willReturn(Mono.error(new IllegalStateException("boom")));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(toolsListFrame());

			// then - a single send attempt, no refresh, session failed upstream
			awaitTrue(() -> McpProxyTests.this.session.isUpstreamTerminated(), Duration.ofSeconds(3));
			verify(McpProxyTests.this.transport, timeout(3000)).sendMessage(any());
			assertThat(this.tokenServer.requestCount()).isEqualTo(1);
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isTrue();
		}

		private void bindClientCredentialsSession() {
			this.tokenServer.respond(200, "{\"access_token\":\"tok-1\",\"expires_in\":3600,\"token_type\":\"Bearer\"}");
			final OAuth2Profile cc = new OAuth2Profile("cc", OAuth2GrantMode.CLIENT_CREDENTIALS, this.tokenServer.url(),
					"client-1", "secret-1", "mcp.read mcp.write", null, null, null, null);
			final String profileId = this.store.register("owner-a", cc);
			this.manager.acquire(profileId, cc);
			McpProxyTests.this.session.bindProfile("owner-a", profileId);
		}

		private static McpHttpClientTransportAuthorizationException authz401() {
			final HttpRequestSnapshot snapshot = new HttpRequestSnapshot(URI.create("https://target/sse"), "POST",
					HttpHeaders.of(java.util.Map.of(), (name, value) -> true));
			final HttpResponse.ResponseInfo responseInfo = mock(HttpResponse.ResponseInfo.class);
			given(responseInfo.statusCode()).willReturn(401);
			return new McpHttpClientTransportAuthorizationException("Unauthorized", snapshot, responseInfo);
		}

		private static JsonNode toolsListFrame() {
			return new JsonMapper().createObjectNode().put("jsonrpc", "2.0").put("id", 7).put("method", "tools/list");
		}

		private static void awaitTrue(final java.util.function.BooleanSupplier condition, final Duration timeout) {
			final long deadline = System.nanoTime() + timeout.toNanos();
			while (System.nanoTime() < deadline && !condition.getAsBoolean()) {
				try {
					Thread.sleep(10);
				}
				catch (final InterruptedException ex) {
					Thread.currentThread().interrupt();
					break;
				}
			}
			assertThat(condition.getAsBoolean()).isTrue();
		}

	}

	@Nested
	@DisplayName("start() — upstream transport errors")
	class UpstreamTransportErrors {

		// Verbatim live fixture from the SDK (mcp-core 2.0.1, pinned by
		// UpstreamSseSizeCapTests): a safe string, no oversized payload anywhere.
		private static final String CAP_MESSAGE = "Inbound SSE event exceeds the maximum allowed size of 16777216 bytes";

		@Test
		@Story("Typed SSE size-cap error surfaces on the timeline")
		@Severity(SeverityLevel.CRITICAL)
		@Description("a typed SSE size-cap McpTransportException surfaced by the session transport is recorded "
				+ "as an MCP_SESSION_ERROR timeline event bound to the proxy session, and the live session is not torn down")
		void capError_isRecordedOnSessionTimelineWithoutTearingTheSessionDown() {
			// given
			final BoundedTimelineService timeline = new BoundedTimelineService(16);
			final McpTrafficRecorder recorder = new McpTrafficRecorder(timeline);
			final McpProxy capProxy = new McpProxy(McpProxyTests.this.mapper, recorder);
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			capProxy.start(McpProxyTests.this.session);
			final ArgumentCaptor<Consumer<Throwable>> handlerCaptor = ArgumentCaptor.forClass(Consumer.class);
			verify(McpProxyTests.this.transport).setExceptionHandler(handlerCaptor.capture());

			// when: the SDK surfaces the typed cap error through the exception handler
			handlerCaptor.getValue().accept(new McpTransportException(CAP_MESSAGE));

			// then: the timeline carries the typed error on the affected session
			final List<TimelineEvent> events = timeline.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			final TimelineEvent event = events.get(0);
			assertThat(event.type()).isEqualTo(TimelineEventType.MCP_SESSION_ERROR);
			assertThat(event.sessionId()).isEqualTo("s-1");
			assertThat(event.payload().get("errorClass").asString()).isEqualTo("sse_size_cap");
			assertThat(event.payload().get("message").asString()).isEqualTo(CAP_MESSAGE);
			// the capped stream dies but the request/response POST path stays alive:
			// the session must NOT be torn down by the recording
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isFalse();
		}

		@Test
		@Story("Typed SSE size-cap error surfaces on the timeline")
		@Severity(SeverityLevel.NORMAL)
		@Description("a foreign unknown transport error records no session error event")
		void foreignUnknownError_recordsNoSessionError() {
			// given
			final BoundedTimelineService timeline = new BoundedTimelineService(16);
			final McpTrafficRecorder recorder = new McpTrafficRecorder(timeline);
			final McpProxy foreignProxy = new McpProxy(McpProxyTests.this.mapper, recorder);
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			foreignProxy.start(McpProxyTests.this.session);
			final ArgumentCaptor<Consumer<Throwable>> handlerCaptor = ArgumentCaptor.forClass(Consumer.class);
			verify(McpProxyTests.this.transport).setExceptionHandler(handlerCaptor.capture());

			// when
			handlerCaptor.getValue().accept(new RuntimeException("boom"));

			// then
			assertThat(timeline.query(TimelineQuery.all())).isEmpty();
			assertThat(McpProxyTests.this.session.isUpstreamTerminated()).isFalse();
		}

		@Test
		@Story("Typed SSE size-cap error surfaces on the timeline")
		@Severity(SeverityLevel.MINOR)
		@Description("the cap error without a configured recorder is a no-op")
		void capError_withoutRecorder_isNoop() {
			// given: the default proxy from setUp has no traffic recorder
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final ArgumentCaptor<Consumer<Throwable>> handlerCaptor = ArgumentCaptor.forClass(Consumer.class);
			verify(McpProxyTests.this.transport).setExceptionHandler(handlerCaptor.capture());

			// when + then: must not throw
			handlerCaptor.getValue().accept(new McpTransportException(CAP_MESSAGE));
		}

	}

	static final class StubTokenServer {

		private final HttpServer server;

		private final List<String> requestBodies = new ArrayList<>();

		private final AtomicInteger requestCount = new AtomicInteger();

		private volatile int status = 200;

		private volatile String body = "{}";

		StubTokenServer() throws IOException {
			this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			this.server.createContext("/token", this::handle);
			this.server.setExecutor(null);
		}

		void start() {
			this.server.start();
		}

		void stop() {
			this.server.stop(0);
		}

		String url() {
			return "http://127.0.0.1:" + this.server.getAddress().getPort() + "/token";
		}

		void respond(final int status, final String body) {
			this.status = status;
			this.body = body;
		}

		int requestCount() {
			return this.requestCount.get();
		}

		List<String> requestBodies() {
			return this.requestBodies;
		}

		private void handle(final HttpExchange exchange) throws IOException {
			final String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			synchronized (this.requestBodies) {
				this.requestBodies.add(requestBody);
			}
			this.requestCount.incrementAndGet();
			final byte[] response = this.body.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(this.status, response.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(response);
			}
		}

	}

	@Nested
	@DisplayName("frame log summaries (issue #472)")
	class FrameLogSummaries {

		private Logger logbackLogger;

		private ListAppender<ILoggingEvent> logCapture;

		private Level originalLevel;

		@BeforeEach
		void captureProxyLogs() {
			this.logbackLogger = (Logger) LoggerFactory.getLogger(McpProxy.class);
			this.logCapture = new ListAppender<>();
			this.logCapture.start();
			this.logbackLogger.addAppender(this.logCapture);
			this.originalLevel = this.logbackLogger.getLevel();
			this.logbackLogger.setLevel(Level.DEBUG);
		}

		@AfterEach
		void releaseProxyLogs() {
			this.logbackLogger.detachAppender(this.logCapture);
			this.logbackLogger.setLevel(this.originalLevel);
		}

		@Test
		@Story("Proxy logs stay bounded")
		@Severity(SeverityLevel.NORMAL)
		@Description("a DEBUG relay line carries a frame summary (kind, method, id, byte size), never the full frame text")
		void debugRelayLogsCarryFrameSummaryNotFrameText() throws Exception {
			// given
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final ObjectNode frame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 7)
				.put("method", "tools/list");
			frame.putObject("params").put("filler", "f".repeat(5000));
			final int frameBytes = frame.toString().getBytes(StandardCharsets.UTF_8).length;

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(frame);

			// then: the relay log line quotes the summary, not the frame text
			awaitLogMessage("forwarding frame (awaiting gate)", 2000);
			final String logged = firstFormattedMessageContaining("forwarding frame (awaiting gate)");
			assertThat(logged).contains("request tools/list id=7 (" + frameBytes + " bytes)");
			assertThat(logged).doesNotContain("f".repeat(64));
		}

		@Test
		@Story("Proxy logs stay bounded")
		@Severity(SeverityLevel.NORMAL)
		@Description("a failed notification send logs the frame summary at WARN (which passes the default INFO level), never the full frame text")
		void notificationSendFailureLogsFrameSummaryNotFrameText() throws Exception {
			// given: every upstream send fails immediately with a non-timeout error
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willReturn(Mono.error(new IllegalStateException("boom")));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final ObjectNode frame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("method", "notifications/initialized");
			frame.putObject("params").put("filler", "f".repeat(5000));
			final int frameBytes = frame.toString().getBytes(StandardCharsets.UTF_8).length;

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(frame);

			// then: the WARN carries the summary, not the frame text
			awaitLogMessage("notification send failed", 2000);
			final String logged = firstFormattedMessageContaining("notification send failed");
			assertThat(logged).contains("notification notifications/initialized (" + frameBytes + " bytes)");
			assertThat(logged).doesNotContain("f".repeat(64));
		}

		@Test
		void frameSummary_largeIdentity_countsAllBytesWithoutConcatenatingIt() {
			// given: keep the JSON fixture constant to measure identity growth
			// independently
			final ObjectNode raw = McpProxyTests.this.mapper.createObjectNode().put("jsonrpc", "2.0");
			final String method = "a" + "😀".repeat(2048);
			final String id = "é".repeat(4096);
			// Both identities keep the same prefix; only the discarded suffix grows.
			final McpSchema.JSONRPCRequest small = new McpSchema.JSONRPCRequest("2.0", "a" + "😀".repeat(512),
					"é".repeat(256), null);
			final McpSchema.JSONRPCRequest large = new McpSchema.JSONRPCRequest("2.0", method, id, null);
			final int identityBytes = ("request " + method + " id=" + id).getBytes(StandardCharsets.UTF_8).length;
			final int rawBytes = raw.toString().getBytes(StandardCharsets.UTF_8).length;
			final ThreadMXBean allocations = (ThreadMXBean) ManagementFactory.getThreadMXBean();
			// when
			final long smallBytes = summaryAllocation(allocations, small, raw);
			final long largeBytes = summaryAllocation(allocations, large, raw);
			// then
			assertThat(largeBytes).as("allocated bytes (small identity: %d)", smallBytes).isLessThan(smallBytes + 4096);
			assertThat(summary(large, raw)).isEqualTo("request a" + "😀".repeat(253) + "…[truncated: prefix 1021 of "
					+ identityBytes + " bytes] (" + rawBytes + " bytes)");
		}

		private static long summaryAllocation(final ThreadMXBean allocations, final McpSchema.JSONRPCRequest request,
				final ObjectNode raw) {
			long minimum = Long.MAX_VALUE;
			for (int i = 0; i < 16; i++) {
				final long before = allocations.getCurrentThreadAllocatedBytes();
				summary(request, raw);
				minimum = Math.min(minimum, allocations.getCurrentThreadAllocatedBytes() - before);
			}
			return minimum;
		}

		private static String summary(final McpSchema.JSONRPCRequest request, final ObjectNode raw) {
			return ReflectionTestUtils.invokeMethod(McpProxy.class, "frameSummaryOf", request, raw);
		}

		@Test
		@Story("Proxy logs stay bounded")
		@Severity(SeverityLevel.NORMAL)
		@Description("a DEBUG relay line caps oversized identity members (method, string id) at the recorder metadata bound; the truncation marker preserves the original size")
		void oversizedRequestMethodAndIdAreCappedInRelayLogLine() throws Exception {
			// given
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any())).willReturn(Mono.empty());
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final String oversizedMethod = "tools/call/" + "m".repeat(70000);
			final String oversizedId = "i".repeat(70000);
			final ObjectNode frame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", oversizedId)
				.put("method", oversizedMethod);
			final int identityBytes = ("request " + oversizedMethod + " id=" + oversizedId)
				.getBytes(StandardCharsets.UTF_8).length;

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(frame);

			// then: the relay line stays bounded and the marker quotes the original size
			awaitLogMessage("forwarding frame (awaiting gate)", 2000);
			final String logged = firstFormattedMessageContaining("forwarding frame (awaiting gate)");
			assertThat(logged.length()).isLessThan(2000);
			assertThat(logged).contains("[truncated: prefix 1024 of " + identityBytes + " bytes]");
			assertThat(logged).doesNotContain(oversizedMethod);
			assertThat(logged).doesNotContain(oversizedId);
		}

		@Test
		@Story("Proxy logs stay bounded")
		@Severity(SeverityLevel.NORMAL)
		@Description("a failed notification send caps an oversized method in the WARN line (default INFO level) at the recorder metadata bound; the truncation marker preserves the original size")
		void oversizedNotificationMethodIsCappedInFailedSendWarnLine() throws Exception {
			// given: every upstream send fails immediately with a non-timeout error
			given(McpProxyTests.this.transport.connect(any())).willReturn(Mono.empty());
			given(McpProxyTests.this.transport.sendMessage(any()))
				.willReturn(Mono.error(new IllegalStateException("boom")));
			McpProxyTests.this.proxy.start(McpProxyTests.this.session);
			final String oversizedMethod = "notifications/oversized-" + "n".repeat(70000);
			final ObjectNode frame = McpProxyTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("method", oversizedMethod);
			final int identityBytes = ("notification " + oversizedMethod).getBytes(StandardCharsets.UTF_8).length;

			// when
			McpProxyTests.this.browserToTarget.tryEmitNext(frame);

			// then: the WARN line stays bounded and the marker quotes the original size
			awaitLogMessage("notification send failed", 2000);
			final String logged = firstFormattedMessageContaining("notification send failed");
			assertThat(logged.length()).isLessThan(2000);
			assertThat(logged).contains("[truncated: prefix 1024 of " + identityBytes + " bytes]");
			assertThat(logged).doesNotContain(oversizedMethod);
		}

		private void awaitLogMessage(final String fragment, final long timeoutMillis) throws InterruptedException {
			final long deadline = System.currentTimeMillis() + timeoutMillis;
			while (System.currentTimeMillis() < deadline) {
				if (firstFormattedMessageContaining(fragment) != null) {
					return;
				}
				Thread.sleep(20);
			}
		}

		private String firstFormattedMessageContaining(final String fragment) {
			return this.logCapture.list.stream()
				.map(ILoggingEvent::getFormattedMessage)
				.filter((message) -> message != null && message.contains(fragment))
				.findFirst()
				.orElse(null);
		}

	}

}
