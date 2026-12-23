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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.slf4j.MDC;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

/** Unit tests for {@link McpTrafficRecorder}. */
class McpTrafficRecorderTests {

	private final JsonMapper mapper = new JsonMapper();

	private BoundedTimelineService timelineService;

	private McpTrafficRecorder recorder;

	@BeforeEach
	void setUp() {
		this.timelineService = new BoundedTimelineService();
		this.recorder = new McpTrafficRecorder(this.timelineService);
	}

	private JSONRPCMessage deserialize(final JsonNode frame) throws Exception {
		return McpSchema.deserializeJsonRpcMessage(
				new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(this.mapper), frame.toString());
	}

	@Nested
	@DisplayName("constructor")
	class Constructor {

		@Test
		@DisplayName("rejects null TimelineService")
		void rejectsNullTimelineService() {
			assertThatThrownBy(() -> new McpTrafficRecorder(null)).isInstanceOf(IllegalArgumentException.class);
		}

	}

	@Nested
	@DisplayName("maxBodyBytes")
	class MaxBodyBytes {

		@Test
		@DisplayName("stores a frame at the cap intact and a frame one byte over truncated")
		void storesFrameAtCapIntactAndOneByteOverTruncated() throws Exception {
			// given
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/call");
			rawFrame.putObject("params").put("data", "x".repeat(100));
			final int frameBytes = rawFrame.toString().getBytes(StandardCharsets.UTF_8).length;

			// when: the cap equals the frame size exactly
			final BoundedTimelineService exactCap = new BoundedTimelineService();
			new McpTrafficRecorder(exactCap, frameBytes).recordOutbound("s-1",
					McpTrafficRecorderTests.this.deserialize(rawFrame), rawFrame);

			// then: intact, no truncation metadata
			final List<TimelineEvent> intactEvents = exactCap.query(TimelineQuery.all());
			assertThat(intactEvents).hasSize(1);
			final TimelineEvent intact = intactEvents.get(0);
			assertThat(intact.truncated()).isFalse();
			assertThat(intact.originalBodyBytes()).isNull();
			assertThat(intact.payload()).isEqualTo(rawFrame);

			// when: the cap is one byte smaller
			final BoundedTimelineService overCap = new BoundedTimelineService();
			new McpTrafficRecorder(overCap, frameBytes - 1).recordOutbound("s-1",
					McpTrafficRecorderTests.this.deserialize(rawFrame), rawFrame);

			// then: truncated with the original size preserved and the classification
			// kept
			final List<TimelineEvent> truncatedEvents = overCap.query(TimelineQuery.all());
			assertThat(truncatedEvents).hasSize(1);
			final TimelineEvent truncated = truncatedEvents.get(0);
			assertThat(truncated.truncated()).isTrue();
			assertThat(truncated.originalBodyBytes()).isEqualTo(frameBytes);
			assertThat(truncated.type()).isEqualTo(TimelineEventType.MCP_JSONRPC_REQUEST);
			assertThat(truncated.sessionId()).isEqualTo("s-1");
			assertThat(truncated.payload().get("method").asText()).isEqualTo("tools/call");
			assertThat(truncated.payload().get("params").has("data")).isFalse();
			final String preview = truncated.payload().get(McpTrafficRecorder.BODY_PREVIEW_FIELD).asText();
			final String marker = "…[truncated: prefix " + (frameBytes - 1) + " of " + frameBytes + " bytes]";
			assertThat(preview).isEqualTo(rawFrame.toString().substring(0, frameBytes - 1) + marker);
		}

		@Test
		@DisplayName("truncates an oversized request to classification members plus the capped preview")
		void truncatesOversizedRequestToClassificationPlusPreview() throws Exception {
			// given
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 1024);
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 7)
				.put("method", "tools/call");
			rawFrame.putObject("params").put("name", "weather").put("data", "x".repeat(4096));
			final String json = rawFrame.toString();
			final int originalBytes = json.getBytes(StandardCharsets.UTF_8).length;
			assertThat(originalBytes).isGreaterThan(1024);

			// when
			capped.recordOutbound("s-1", McpTrafficRecorderTests.this.deserialize(rawFrame), rawFrame);

			// then: the stored body preview is the 1024-byte prefix plus the exact marker
			// and the classification members survive independently of the preview
			final List<TimelineEvent> events = store.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			final TimelineEvent event = events.get(0);
			assertThat(event.truncated()).isTrue();
			assertThat(event.originalBodyBytes()).isEqualTo(originalBytes);
			assertThat(event.payload().isObject()).isTrue();
			assertThat(event.payload().get("method").asText()).isEqualTo("tools/call");
			assertThat(event.payload().path("params").path("name").asText()).isEqualTo("weather");
			final String marker = "…[truncated: prefix 1024 of " + originalBytes + " bytes]";
			assertThat(event.payload().get(McpTrafficRecorder.BODY_PREVIEW_FIELD).asText())
				.isEqualTo(json.substring(0, 1024) + marker);
			assertThat(capped.pendingCorrelations()).isEqualTo(1);
		}

		@Test
		@DisplayName("cuts an oversized frame at a code point boundary")
		void cutsOversizedFrameAtCodePointBoundary() throws Exception {
			// given: the cap lands inside the first emoji of the data run
			final BoundedTimelineService store = new BoundedTimelineService();
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/call");
			rawFrame.putObject("params").put("data", "x".repeat(1000) + "😀😀😀😀😀");
			final String json = rawFrame.toString();
			final int emojiStartBytes = json.substring(0, json.indexOf("😀")).getBytes(StandardCharsets.UTF_8).length;
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, emojiStartBytes + 5);

			// when
			capped.recordOutbound("s-1", McpTrafficRecorderTests.this.deserialize(rawFrame), rawFrame);

			// then: the kept prefix keeps whole code points only and quotes the original
			// size
			final TimelineEvent event = store.query(TimelineQuery.all()).get(0);
			assertThat(event.truncated()).isTrue();
			assertThat(event.originalBodyBytes()).isEqualTo(json.getBytes(StandardCharsets.UTF_8).length);
			final String stored = event.payload().get(McpTrafficRecorder.BODY_PREVIEW_FIELD).asText();
			final String prefix = stored.substring(0, stored.indexOf("…[truncated: prefix "));
			assertThat(json.startsWith(prefix)).isTrue();
			assertThat(prefix.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(emojiStartBytes + 5);
			assertThat(prefix.endsWith("😀")).isTrue();
			assertThat(Character.isHighSurrogate(prefix.charAt(prefix.length() - 1))).isFalse();
			assertThat(stored).endsWith(" of " + event.originalBodyBytes() + " bytes]");
		}

		@Test
		@DisplayName("keeps request/response pairing for truncated frames")
		void keepsRequestResponsePairingForTruncatedFrames() throws Exception {
			// given
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 512);
			final ObjectNode request = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 9)
				.put("method", "tools/call");
			request.putObject("params").put("data", "x".repeat(4096));
			final ObjectNode response = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 9)
				.put("result", "y".repeat(4096));

			// when
			capped.recordOutbound("s-9", McpTrafficRecorderTests.this.deserialize(request), request);
			capped.recordInbound("s-9", McpTrafficRecorderTests.this.deserialize(response), response);

			// then: both oversized events keep their correlation and session
			final List<TimelineEvent> events = store.query(TimelineQuery.all());
			assertThat(events).hasSize(2);
			final TimelineEvent requestEvent = events.stream()
				.filter((candidate) -> candidate.type() == TimelineEventType.MCP_JSONRPC_REQUEST)
				.findFirst()
				.orElseThrow();
			final TimelineEvent responseEvent = events.stream()
				.filter((candidate) -> candidate.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(requestEvent.truncated()).isTrue();
			assertThat(responseEvent.truncated()).isTrue();
			assertThat(requestEvent.payload().get("method").asText()).isEqualTo("tools/call");
			assertThat(responseEvent.payload().has(McpTrafficRecorder.BODY_PREVIEW_FIELD)).isTrue();
			assertThat(requestEvent.correlationId()).isNotNull();
			assertThat(responseEvent.correlationId()).isEqualTo(requestEvent.correlationId());
			assertThat(responseEvent.sessionId()).isEqualTo("s-9");
			assertThat(capped.pendingCorrelations()).isEqualTo(0);
		}

		@Test
		@DisplayName("falls back to the default cap with a warning when the value is not positive")
		void fallsBackToDefaultCapWithWarningWhenNotPositive() throws Exception {
			// given
			final Logger log = (Logger) org.slf4j.LoggerFactory.getLogger(McpTrafficRecorder.class);
			final ListAppender<ILoggingEvent> appender = new ListAppender<>();
			appender.start();
			log.addAppender(appender);
			try {
				new McpTrafficRecorder(new BoundedTimelineService(), 0);
				new McpTrafficRecorder(new BoundedTimelineService(), -5);
			}
			finally {
				log.detachAppender(appender);
			}
			assertThat(appender.list).hasSize(2);
			assertThat(appender.list).allSatisfy((event) -> {
				assertThat(event.getLevel()).isEqualTo(Level.WARN);
				assertThat(event.getFormattedMessage()).contains("max-body-bytes").contains("65536");
			});
			assertThat(appender.list.get(0).getFormattedMessage()).contains("max-body-bytes=0");
			assertThat(appender.list.get(1).getFormattedMessage()).contains("max-body-bytes=-5");

			// when: a frame bigger than the 64 KiB default is recorded
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder fallback = new McpTrafficRecorder(store, 0);
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/call");
			rawFrame.putObject("params").put("data", "x".repeat(70000));
			final int originalBytes = rawFrame.toString().getBytes(StandardCharsets.UTF_8).length;
			fallback.recordOutbound("s-1", McpTrafficRecorderTests.this.deserialize(rawFrame), rawFrame);

			// then: the default cap applies
			final TimelineEvent event = store.query(TimelineQuery.all()).get(0);
			assertThat(event.truncated()).isTrue();
			assertThat(event.originalBodyBytes()).isEqualTo(originalBytes);
			assertThat(event.payload().get(McpTrafficRecorder.BODY_PREVIEW_FIELD).asText())
				.contains("prefix 65536 of " + originalBytes + " bytes]");
		}

		@Test
		@DisplayName("preserves the classification members of oversized frames at an explicitly small cap")
		void preservesClassificationMembersOfOversizedFrames() throws Exception {
			// given: a 64-byte cap, so every frame below is truncated
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 64);
			final ObjectNode request = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 21)
				.put("method", "tools/call");
			request.putObject("params")
				.put("name", "weather")
				.put("requestState", "rs-9")
				.put("arguments", "a".repeat(500));
			final ObjectNode response = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 21);
			final ObjectNode result = response.putObject("result");
			result.putArray("content").addObject().put("type", "text").put("text", "r".repeat(500));
			result.put("isError", true);
			result.put("requestState", "rs-10");
			result.put("resultType", "input_required");

			// when
			capped.recordOutbound("s-cap", McpTrafficRecorderTests.this.deserialize(request), request);
			capped.recordInbound("s-cap", McpTrafficRecorderTests.this.deserialize(response), response);

			// then: the request classification (method, tool name, request state)
			// survives
			final List<TimelineEvent> events = store.query(TimelineQuery.all());
			final TimelineEvent requestEvent = events.stream()
				.filter((candidate) -> candidate.type() == TimelineEventType.MCP_JSONRPC_REQUEST)
				.findFirst()
				.orElseThrow();
			assertThat(requestEvent.truncated()).isTrue();
			assertThat(requestEvent.payload().get("method").asText()).isEqualTo("tools/call");
			assertThat(requestEvent.payload().path("params").path("name").asText()).isEqualTo("weather");
			assertThat(requestEvent.payload().path("params").path("requestState").asText()).isEqualTo("rs-9");
			assertThat(requestEvent.payload().path("params").has("arguments")).isFalse();

			// and the response classification (isError, request state, result type)
			// survives
			final TimelineEvent responseEvent = events.stream()
				.filter((candidate) -> candidate.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(responseEvent.truncated()).isTrue();
			final JsonNode storedResult = responseEvent.payload().get("result");
			assertThat(storedResult.isObject()).isTrue();
			assertThat(storedResult.get("isError").isBoolean()).isTrue();
			assertThat(storedResult.get("isError").asBoolean()).isTrue();
			assertThat(storedResult.get("requestState").asText()).isEqualTo("rs-10");
			assertThat(storedResult.get("resultType").asText()).isEqualTo("input_required");
			assertThat(storedResult.has("content")).isFalse();
		}

		@Test
		@DisplayName("oversized error members keep their object shape with a per-member bound")
		void oversizedErrorMemberKeepsObjectShapeAndBound() throws Exception {
			// given
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 64);
			final ObjectNode response = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 22);
			final ObjectNode error = response.putObject("error");
			error.put("code", -32603);
			error.put("message", "m".repeat(2000));
			error.putObject("data").put("detail", "d".repeat(2000));

			// when
			capped.recordInbound("s-cap", McpTrafficRecorderTests.this.deserialize(response), response);

			// then: the error stays an object (consumers read its presence), the code
			// survives intact, and message/data are bounded copies with their own markers
			final TimelineEvent event = store.query(TimelineQuery.all()).get(0);
			final JsonNode storedError = event.payload().get("error");
			assertThat(storedError.isObject()).isTrue();
			assertThat(storedError.get("code").asInt()).isEqualTo(-32603);
			assertThat(storedError.get("message").asText())
				.isEqualTo("\"" + "m".repeat(1023) + "…[truncated: prefix 1024 of 2002 bytes]");
			assertThat(storedError.get("data").asText()).contains("…[truncated: prefix 1024 of ");
		}

		@Test
		@DisplayName("display copies carry their own bound, independent of the body cap")
		void metadataCopiesCarryTheirOwnBound() throws Exception {
			// given: a small body cap and an error message far beyond the metadata
			// bound
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 64);
			final ObjectNode response = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 23);
			response.putObject("error").put("code", -32603).put("message", "e".repeat(2000));

			// when
			capped.recordInbound("s-cap", McpTrafficRecorderTests.this.deserialize(response), response);

			// then: the display copy is a 1024-byte prefix plus the marker, pinning the
			// metadata bound semantics (prefix fits the bound, the marker sits outside
			// it); display text never becomes an equality key, so a bounded copy is
			// safe here
			final TimelineEvent event = store.query(TimelineQuery.all()).get(0);
			final JsonNode storedMessage = event.payload().path("error").path("message");
			assertThat(storedMessage.isTextual()).isTrue();
			assertThat(storedMessage.asText())
				.isEqualTo("\"" + "e".repeat(1023) + "…[truncated: prefix 1024 of 2002 bytes]");
		}

		@Test
		@DisplayName("identity members beyond the metadata bound store explicit nulls on both sides of the pair")
		void identityMembersBeyondTheBoundStoreExplicitNull() throws Exception {
			// given: a 64-byte cap; the re-send echoes an over-bound requestState and
			// the input_required answer carries an over-bound one of its own
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 64);
			final ObjectNode request = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 24)
				.put("method", "tools/call");
			request.putObject("params").put("name", "n".repeat(2000)).put("requestState", "s".repeat(2000));
			final ObjectNode response = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 24);
			final ObjectNode result = response.putObject("result");
			result.putArray("content").addObject().put("type", "text").put("text", "r".repeat(500));
			result.put("resultType", "input_required");
			result.put("requestState", "r".repeat(2000));
			result.put("isError", false);

			// when
			capped.recordOutbound("s-cap", McpTrafficRecorderTests.this.deserialize(request), request);
			capped.recordInbound("s-cap", McpTrafficRecorderTests.this.deserialize(response), response);

			// then: every over-bound identity member is an explicit JSON null on the
			// stored frame, never a display string, so the consumer sees the join key
			// as unavailable instead of conflating distinct states over a prefix; the
			// small classification members around them stay exact
			final List<TimelineEvent> events = store.query(TimelineQuery.all());
			final TimelineEvent requestEvent = events.stream()
				.filter((candidate) -> candidate.type() == TimelineEventType.MCP_JSONRPC_REQUEST)
				.findFirst()
				.orElseThrow();
			assertThat(requestEvent.payload().path("params").path("name").isNull()).isTrue();
			assertThat(requestEvent.payload().path("params").path("requestState").isNull()).isTrue();
			final TimelineEvent responseEvent = events.stream()
				.filter((candidate) -> candidate.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(responseEvent.payload().path("result").path("requestState").isNull()).isTrue();
			assertThat(responseEvent.payload().path("result").path("resultType").asText()).isEqualTo("input_required");
			assertThat(responseEvent.payload().path("result").path("isError").isBoolean()).isTrue();
		}

		@Test
		@DisplayName("an oversized frame that is not a JSON object stays a preview text node")
		void truncatedNonObjectFrameStaysPreviewTextNode() {
			// given: a raw frame that never was an object, so no classification exists
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 64);
			final McpSchema.JSONRPCResponse orphan = mock(McpSchema.JSONRPCResponse.class);
			given(orphan.id()).willReturn(24);

			// when
			capped.recordInbound("s-cap", orphan, JsonNodeFactory.instance.textNode("z".repeat(500)));

			// then: preview text node alone, with truncated=true marking the unavailable
			// classification
			final TimelineEvent event = store.query(TimelineQuery.all()).get(0);
			assertThat(event.truncated()).isTrue();
			assertThat(event.originalBodyBytes()).isEqualTo(502);
			assertThat(event.payload().isTextual()).isTrue();
			assertThat(event.payload().asText())
				.isEqualTo("\"" + "z".repeat(63) + "…[truncated: prefix 64 of 502 bytes]");
		}

	}

	@Nested
	@DisplayName("recordOutbound")
	class RecordOutbound {

		@Test
		@DisplayName("records a JSON-RPC request event")
		void recordsRequest() throws Exception {
			// given
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 7)
				.put("method", "tools/list");
			final JSONRPCMessage typed = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					rawFrame.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", typed, rawFrame);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			final TimelineEvent event = events.get(0);
			assertThat(event.type()).isEqualTo(TimelineEventType.MCP_JSONRPC_REQUEST);
			assertThat(event.sessionId()).isEqualTo("s-1");
			assertThat(event.correlationId()).isNotNull();
			assertThat(event.payload()).isEqualTo(rawFrame);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(1);
		}

		@Test
		@DisplayName("records a notification event")
		void recordsNotification() throws Exception {
			// given
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("method", "notifications/initialized");
			final JSONRPCMessage typed = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					rawFrame.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", typed, rawFrame);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			final TimelineEvent event = events.get(0);
			assertThat(event.type()).isEqualTo(TimelineEventType.MCP_JSONRPC_NOTIFICATION);
			assertThat(event.correlationId()).isNotNull();
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(0);
		}

		@Test
		@DisplayName("ignores null message")
		void ignoresNullMessage() throws Exception {
			// when
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", null, null);

			// then
			assertThat(McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all())).isEmpty();
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(0);
		}

		@Test
		@DisplayName("sets MDC correlationId")
		void setsMdcCorrelationId() throws Exception {
			// given
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/list");
			final JSONRPCMessage typed = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					rawFrame.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", typed, rawFrame);

			// then: MDC should NOT be set after the method returns because
			// MDCCloseable auto-closes
			assertThat(MDC.get(McpTrafficRecorder.MDC_CORRELATION_ID)).isNull();
			// but the event has the correlationId
			final TimelineEvent event = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all()).get(0);
			assertThat(event.correlationId()).isNotEmpty();
		}

	}

	@Nested
	@DisplayName("recordInbound")
	class RecordInbound {

		@Test
		@DisplayName("records a response with matching correlationId")
		void recordsResponseWithMatchingCorrelation() throws Exception {
			// given: first record a request
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 42)
				.put("method", "tools/call");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);
			final String requestCorrelationId = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all())
				.get(0)
				.correlationId();

			// when: record the matching response
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 42)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode().put("ok", true));
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(2);
			// events are newest-first, so response is first
			final TimelineEvent responseEvent = events.get(0);
			assertThat(responseEvent.type()).isEqualTo(TimelineEventType.MCP_JSONRPC_RESPONSE);
			assertThat(responseEvent.correlationId()).isEqualTo(requestCorrelationId);
			// pending correlation cleaned up
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(0);
		}

		@Test
		@DisplayName("records response with fresh correlationId when no request recorded")
		void recordsResponseWithoutMatchingRequest() throws Exception {
			// given: a response without a prior request
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 99)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode().put("ok", true));
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			assertThat(events.get(0).type()).isEqualTo(TimelineEventType.MCP_JSONRPC_RESPONSE);
			assertThat(events.get(0).correlationId()).isNotNull();
		}

		@Test
		@DisplayName("records inbound notification")
		void recordsInboundNotification() throws Exception {
			// given
			final ObjectNode rawFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("method", "notifications/tools/list_changed");
			final JSONRPCMessage typed = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					rawFrame.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", typed, rawFrame);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			assertThat(events.get(0).type()).isEqualTo(TimelineEventType.MCP_JSONRPC_NOTIFICATION);
		}

	}

	@Nested
	@DisplayName("recordStreamEvent")
	class RecordStreamEvent {

		@Test
		@DisplayName("records a stream event")
		void recordsStreamEvent() throws Exception {
			// given
			final JsonNode payload = McpTrafficRecorderTests.this.mapper.createObjectNode().put("chunk", true);

			// when
			McpTrafficRecorderTests.this.recorder.recordStreamEvent("s-1", payload);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			final TimelineEvent event = events.get(0);
			assertThat(event.type()).isEqualTo(TimelineEventType.MCP_STREAM_EVENT);
			assertThat(event.payload()).isEqualTo(payload);
		}

		@Test
		@DisplayName("records stream event with null payload")
		void recordsStreamEventWithNullPayload() throws Exception {
			// when
			McpTrafficRecorderTests.this.recorder.recordStreamEvent("s-1", null);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			assertThat(events.get(0).payload()).isNull();
		}

	}

	@Nested
	@DisplayName("request/response correlation")
	class RequestResponseCorrelation {

		@Test
		@DisplayName("multiple requests keep separate correlations")
		void multipleRequestsKeepSeparateCorrelations() throws Exception {
			// given
			final ObjectNode req1 = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/list");
			final ObjectNode req2 = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.put("method", "resources/list");
			final JSONRPCMessage t1 = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					req1.toString());
			final JSONRPCMessage t2 = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					req2.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", t1, req1);
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", t2, req2);

			// then: 2 pending correlations
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(2);

			// record both responses (in reverse order)
			final ObjectNode res2 = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode());
			final JSONRPCMessage rt2 = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					res2.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", rt2, res2);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(1);

			final ObjectNode res1 = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode());
			final JSONRPCMessage rt1 = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					res1.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", rt1, res1);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(0);

			// request 1 and response 1 share correlation
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent req1Event = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_REQUEST)
				.filter((e) -> {
					final JsonNode p = e.payload();
					return p != null && p.get("id") != null && p.get("id").asInt() == 1;
				})
				.findFirst()
				.orElseThrow();
			final TimelineEvent res1Event = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.filter((e) -> {
					final JsonNode p = e.payload();
					return p != null && p.get("id") != null && p.get("id").asInt() == 1;
				})
				.findFirst()
				.orElseThrow();
			assertThat(res1Event.correlationId()).isEqualTo(req1Event.correlationId());

			final TimelineEvent req2Event = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_REQUEST)
				.filter((e) -> {
					final JsonNode p = e.payload();
					return p != null && p.get("id") != null && p.get("id").asInt() == 2;
				})
				.findFirst()
				.orElseThrow();
			final TimelineEvent res2Event = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.filter((e) -> {
					final JsonNode p = e.payload();
					return p != null && p.get("id") != null && p.get("id").asInt() == 2;
				})
				.findFirst()
				.orElseThrow();
			assertThat(res2Event.correlationId()).isEqualTo(req2Event.correlationId());

			// different requests have different correlations
			assertThat(req2Event.correlationId()).isNotEqualTo(req1Event.correlationId());
		}

		@Test
		@DisplayName("same JSON-RPC id in different sessions are correlated independently")
		void sameIdAcrossSessionsIsIndependent() throws Exception {
			// given - two sessions each issue a request with id=1
			final ObjectNode frame1 = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/list");
			final JSONRPCMessage typed1 = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					frame1.toString());

			final ObjectNode frame2 = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "resources/list");
			final JSONRPCMessage typed2 = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					frame2.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordOutbound("session-a", typed1, frame1);
			McpTrafficRecorderTests.this.recorder.recordOutbound("session-b", typed2, frame2);

			// then - both pending, no collision
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(2);

			// record a response for session-a
			final ObjectNode resA = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode());
			final JSONRPCMessage resTypedA = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resA.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("session-a", resTypedA, resA);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(1);

			// record a response for session-b
			final ObjectNode resB = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode());
			final JSONRPCMessage resTypedB = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resB.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("session-b", resTypedB, resB);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(0);

			// verify: session-a request/response share correlation
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent reqA = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_REQUEST)
				.filter((e) -> "session-a".equals(e.sessionId()))
				.findFirst()
				.orElseThrow();
			final TimelineEvent resAevent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.filter((e) -> "session-a".equals(e.sessionId()))
				.findFirst()
				.orElseThrow();
			assertThat(resAevent.correlationId()).as("session-a pair").isEqualTo(reqA.correlationId());

			// session-b request/response share correlation
			final TimelineEvent reqB = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_REQUEST)
				.filter((e) -> "session-b".equals(e.sessionId()))
				.findFirst()
				.orElseThrow();
			final TimelineEvent resBevent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.filter((e) -> "session-b".equals(e.sessionId()))
				.findFirst()
				.orElseThrow();
			assertThat(resBevent.correlationId()).as("session-b pair").isEqualTo(reqB.correlationId());

			// the two sessions have different correlations
			assertThat(resAevent.correlationId()).as("correlations differ between sessions")
				.isNotEqualTo(resBevent.correlationId());
		}

	}

	@Nested
	@DisplayName("clearSession")
	class ClearSession {

		@Test
		@DisplayName("ignores null sessionId")
		void ignoresNullSessionId() {
			// when
			McpTrafficRecorderTests.this.recorder.clearSession(null);

			// then: no exception
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isZero();
		}

		@Test
		@DisplayName("removes pending correlations for the given session")
		void removesPendingForSession() throws Exception {
			// given: record a request in session-a
			final ObjectNode req = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/list");
			final JSONRPCMessage typed = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					req.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("session-a", typed, req);
			McpTrafficRecorderTests.this.recorder.recordOutbound("session-b", typed, req);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(2);

			// when
			McpTrafficRecorderTests.this.recorder.clearSession("session-a");

			// then: only session-b remains
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(1);
		}

	}

	@Nested
	@DisplayName("recordStreamEvent with correlation")
	class RecordStreamEventWithCorrelation {

		@Test
		@DisplayName("preserves the originating correlation id")
		void preservesOriginatingCorrelation() throws Exception {
			// given
			final JsonNode payload = McpTrafficRecorderTests.this.mapper.createObjectNode().put("chunk", true);
			final String originatingCorrelationId = UUID.randomUUID().toString();

			// when
			McpTrafficRecorderTests.this.recorder.recordStreamEvent("s-1", originatingCorrelationId, payload);

			// then
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			assertThat(events.get(0).correlationId()).isEqualTo(originatingCorrelationId);
		}

	}

	@Nested
	@DisplayName("MDC preservation")
	class MdcPreservation {

		@Test
		@DisplayName("restores prior MDC correlationId after outbound request")
		void restoresPriorMdcAfterOutbound() throws Exception {
			// given
			MDC.put(McpTrafficRecorder.MDC_CORRELATION_ID, "outer-context");
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "tools/list");
			final JSONRPCMessage typed = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());

			try {
				// when
				McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", typed, reqFrame);

				// then: MDC is restored
				assertThat(MDC.get(McpTrafficRecorder.MDC_CORRELATION_ID)).isEqualTo("outer-context");
			}
			finally {
				MDC.remove(McpTrafficRecorder.MDC_CORRELATION_ID);
			}
		}

		@Test
		@DisplayName("restores prior MDC correlationId after inbound response")
		void restoresPriorMdcAfterInbound() throws Exception {
			// given: record a request first
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 42)
				.put("method", "tools/call");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			MDC.put(McpTrafficRecorder.MDC_CORRELATION_ID, "outer-context");
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 42)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode().put("ok", true));
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());

			try {
				// when
				McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

				// then: MDC is restored
				assertThat(MDC.get(McpTrafficRecorder.MDC_CORRELATION_ID)).isEqualTo("outer-context");
			}
			finally {
				MDC.remove(McpTrafficRecorder.MDC_CORRELATION_ID);
			}
		}

		@Test
		@DisplayName("restores prior MDC when the timeline throws on append")
		void restoresPriorMdcWhenAppendThrows() {
			final TimelineService failing = mock(TimelineService.class);
			willThrow(new IllegalStateException("sink down")).given(failing)
				.append(ArgumentMatchers.any(TimelineEvent.class));
			final McpTrafficRecorder throwingRecorder = new McpTrafficRecorder(failing);

			// given: a prior MDC value and a request the recorder will try to append
			MDC.put(McpTrafficRecorder.MDC_CORRELATION_ID, "outer-context");
			try {
				// when: append throws; the recorder must still hand the thread back
				// with the prior correlation in place
				assertThatThrownBy(() -> throwingRecorder.recordStreamEvent("s-1",
						McpTrafficRecorderTests.this.mapper.createObjectNode().put("chunk", true)))
					.isInstanceOf(IllegalStateException.class)
					.hasMessage("sink down");

				// then
				assertThat(MDC.get(McpTrafficRecorder.MDC_CORRELATION_ID)).isEqualTo("outer-context");
			}
			finally {
				MDC.remove(McpTrafficRecorder.MDC_CORRELATION_ID);
			}
		}

		@Test
		@DisplayName("clears MDC on failure when there was no prior value")
		void clearsMdcWhenAppendThrowsWithoutPrior() {
			final TimelineService failing = mock(TimelineService.class);
			willThrow(new IllegalStateException("sink down")).given(failing)
				.append(ArgumentMatchers.any(TimelineEvent.class));
			final McpTrafficRecorder throwingRecorder = new McpTrafficRecorder(failing);

			MDC.remove(McpTrafficRecorder.MDC_CORRELATION_ID);
			// when
			assertThatThrownBy(() -> throwingRecorder.recordStreamEvent("s-1",
					McpTrafficRecorderTests.this.mapper.createObjectNode().put("chunk", true)))
				.isInstanceOf(IllegalStateException.class);

			// then: the recorder's own correlation id must not leak
			assertThat(MDC.get(McpTrafficRecorder.MDC_CORRELATION_ID)).isNull();
		}

	}

	@Nested
	@DisplayName("pending bound under concurrency")
	class PendingBoundConcurrency {

		@Test
		@DisplayName("never exceeds MAX_PENDING_CORRELATIONS under concurrent inserts")
		void concurrentStoresNeverExceedBound() throws Exception {
			// given: N writers each inserting unique requests past the bound,
			// released simultaneously by a barrier so they race in storePending
			final int threads = 8;
			final int perThread = 250;
			final ExecutorService pool = Executors.newFixedThreadPool(threads);
			final CountDownLatch ready = new CountDownLatch(threads);
			final CountDownLatch go = new CountDownLatch(1);
			final AtomicInteger maxSeen = new AtomicInteger();
			final List<Throwable> failures = new ArrayList<>();
			try {
				final List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
				for (int t = 0; t < threads; t++) {
					final int tid = t;
					futures.add(pool.submit(() -> {
						try {
							ready.countDown();
							go.await();
							for (int i = 0; i < perThread; i++) {
								final ObjectNode frame = McpTrafficRecorderTests.this.mapper.createObjectNode()
									.put("jsonrpc", "2.0")
									.put("id", tid * 100_000 + i)
									.put("method", "tools/list");
								McpTrafficRecorderTests.this.recorder.recordOutbound("s-race",
										McpTrafficRecorderTests.this.deserialize(frame), frame);
								final int seen = McpTrafficRecorderTests.this.recorder.pendingCorrelations();
								maxSeen.accumulateAndGet(seen, Math::max);
							}
						}
						catch (final Throwable ex) {
							synchronized (failures) {
								failures.add(ex);
							}
						}
					}));
				}
				assertThat(ready.await(10, TimeUnit.SECONDS)).as("writers ready").isTrue();
				// when
				go.countDown();
				for (final java.util.concurrent.Future<?> future : futures) {
					future.get(30, TimeUnit.SECONDS);
				}
			}
			finally {
				pool.shutdownNow();
			}
			assertThat(failures).isEmpty();

			// then: the invariant is the observed maximum, not the final size
			assertThat(maxSeen.get()).as("pending map peak size must never exceed the bound")
				.isLessThanOrEqualTo(McpTrafficRecorder.MAX_PENDING_CORRELATIONS);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations())
				.isLessThanOrEqualTo(McpTrafficRecorder.MAX_PENDING_CORRELATIONS);
		}

	}

	@Nested
	@DisplayName("inbound progress notification")
	class InboundProgressNotification {

		@Test
		@DisplayName("routes notifications/progress through recordStreamEvent")
		void routesProgressNotification() throws Exception {
			// given: a request with a progress token
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 10)
				.put("method", "tools/call");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when: an inbound progress notification
			final ObjectNode progressFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("method", "notifications/progress");
			final JSONRPCMessage progressTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					progressFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", progressTyped, progressFrame);

			// then: it's recorded as a stream event, not a notification
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent progressEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_STREAM_EVENT)
				.findFirst()
				.orElseThrow();
			assertThat(progressEvent).isNotNull();
		}

		@Test
		@DisplayName("progress notification reuses the originating request correlation")
		void progressNotificationReusesCorrelation() throws Exception {
			// given: an outbound request carrying params._meta.progressToken
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 11)
				.put("method", "tools/call");
			reqFrame.putObject("params").putObject("_meta").put("progressToken", "tok-1");
			final JSONRPCMessage reqTyped = deserialize(reqFrame);
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);
			final String requestCorrelation = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all())
				.get(0)
				.correlationId();

			// when: an inbound progress notification with the same token
			final ObjectNode progressFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("method", "notifications/progress");
			progressFrame.putObject("params").put("progressToken", "tok-1");
			final JSONRPCMessage progressTyped = deserialize(progressFrame);
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", progressTyped, progressFrame);

			// then: the stream event shares the request's correlation
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent streamEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_STREAM_EVENT)
				.findFirst()
				.orElseThrow();
			assertThat(streamEvent.correlationId()).isEqualTo(requestCorrelation);
		}

		@Test
		@DisplayName("unknown progress token falls back to a fresh correlation")
		void unknownProgressTokenFallsBack() throws Exception {
			// given: no matching request recorded
			final ObjectNode progressFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("method", "notifications/progress");
			progressFrame.putObject("params").put("progressToken", "tok-unknown");
			final JSONRPCMessage progressTyped = deserialize(progressFrame);

			// when
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", progressTyped, progressFrame);

			// then: still recorded as a stream event with a generated correlation
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			assertThat(events.get(0).type()).isEqualTo(TimelineEventType.MCP_STREAM_EVENT);
			assertThat(events.get(0).correlationId()).isNotNull();
		}

		@Test
		@DisplayName("non-scalar progress token is ignored")
		void nonScalarProgressTokenIsIgnored() throws Exception {
			// given: progressToken is an object, not a value node
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 12)
				.put("method", "tools/call");
			reqFrame.putObject("params").putObject("_meta").putObject("progressToken").put("nested", true);
			final JSONRPCMessage reqTyped = deserialize(reqFrame);

			// when
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// then: request still pending and correlated, token simply not registered
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(1);
		}

		@Test
		@DisplayName("outbound request without an id is still recorded")
		void outboundRequestWithoutIdIsRecorded() throws Exception {
			// given: a JSONRPCRequest whose id is null cannot exist via the typed
			// deserialiser, so exercise the null-session key normalisation instead
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 13)
				.put("method", "tools/list");
			final JSONRPCMessage reqTyped = deserialize(reqFrame);

			// when: null sessionId normalises to the empty key
			McpTrafficRecorderTests.this.recorder.recordOutbound(null, reqTyped, reqFrame);

			// then
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isEqualTo(1);

			// and the matching response with a null session finds it
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 13)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode());
			final JSONRPCMessage resTyped = deserialize(resFrame);
			McpTrafficRecorderTests.this.recorder.recordInbound(null, resTyped, resFrame);
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isZero();
		}

		@Test
		@DisplayName("response with null id gets a fresh correlation")
		void responseWithNullIdGetsFreshCorrelation() {
			// given: the typed JSONRPCResponse with a null id cannot be deserialised
			// (SDK validation rejects it), so mock the record interface
			final McpSchema.JSONRPCResponse nullIdResponse = mock(McpSchema.JSONRPCResponse.class);
			given(nullIdResponse.id()).willReturn(null);

			// when
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", nullIdResponse, null);

			// then: recorded as a response, no pending entry touched
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			assertThat(events).hasSize(1);
			assertThat(events.get(0).type()).isEqualTo(TimelineEventType.MCP_JSONRPC_RESPONSE);
			assertThat(events.get(0).correlationId()).isNotNull();
		}

		@Test
		@DisplayName("unexpected outbound and inbound message types are ignored")
		void unexpectedMessageTypesAreIgnored() throws Exception {
			// given
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 14)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode());
			final JSONRPCMessage resTyped = deserialize(resFrame);
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 15)
				.put("method", "tools/list");
			final JSONRPCMessage reqTyped = deserialize(reqFrame);

			// when: a response outbound and a request inbound: neither is expected
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", resTyped, resFrame);
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", reqTyped, reqFrame);

			// then: both fall through to the unexpected-type branch; nothing recorded
			assertThat(McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all())).isEmpty();
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations()).isZero();
		}

		@Test
		@DisplayName("pending correlations are bounded at MAX_PENDING_CORRELATIONS")
		void pendingCorrelationsAreBounded() throws Exception {
			// given/when: send more requests than the bound, all unanswered
			for (int i = 0; i < McpTrafficRecorder.MAX_PENDING_CORRELATIONS + 5; i++) {
				final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
					.put("jsonrpc", "2.0")
					.put("id", 100_000 + i)
					.put("method", "tools/list");
				McpTrafficRecorderTests.this.recorder.recordOutbound("s-bulk", deserialize(reqFrame), reqFrame);
			}

			// then: map never exceeds the bound
			assertThat(McpTrafficRecorderTests.this.recorder.pendingCorrelations())
				.isLessThanOrEqualTo(McpTrafficRecorder.MAX_PENDING_CORRELATIONS);
		}

	}

	@Nested
	@DisplayName("BoundedTimelineService")
	class BoundedTimelineServiceTests {

		@Test
		@DisplayName("drops oldest events when ring buffer is full")
		void dropsOldestWhenFull() {
			// given: fill the buffer with events
			final BoundedTimelineService bts = new BoundedTimelineService();
			final String sessionId = "s-1";
			for (int i = 0; i < BoundedTimelineService.MAX_EVENTS + 10; i++) {
				bts.append(new TimelineEvent(UUID.randomUUID().toString(), "corr-" + i, sessionId,
						TimelineEventType.MCP_JSONRPC_REQUEST, Instant.now(), null));
			}

			// then: only max events remain
			assertThat(bts.size()).isEqualTo(BoundedTimelineService.MAX_EVENTS);
		}

		@Test
		@DisplayName("query filters by correlationId")
		void queryByCorrelationId() {
			final TimelineService svc = new BoundedTimelineService();
			final String corrId = "my-correlation";
			svc.append(new TimelineEvent("1", "other-correlation", null, TimelineEventType.MCP_JSONRPC_REQUEST,
					Instant.now(), null));
			svc.append(
					new TimelineEvent("2", corrId, null, TimelineEventType.MCP_JSONRPC_RESPONSE, Instant.now(), null));

			final List<TimelineEvent> results = svc.query(TimelineQuery.byCorrelationId(corrId));
			assertThat(results).hasSize(1);
			assertThat(results.get(0).correlationId()).isEqualTo(corrId);
		}

		@Test
		@DisplayName("clear removes all events")
		void clearRemovesAll() {
			final TimelineService svc = new BoundedTimelineService();
			svc.append(new TimelineEvent("1", "c", null, TimelineEventType.MCP_JSONRPC_REQUEST, Instant.now(), null));
			svc.clear();

			assertThat(svc.query(TimelineQuery.all())).isEmpty();
		}

	}

	@Nested
	@DisplayName("protocol version negotiation enrichment")
	class ProtocolNegotiationEnrichment {

		@Test
		@DisplayName("enriches initialize response with _protocolNegotiation on downgrade")
		void enrichesInitializeResponseWithNegotiation() throws Exception {
			// given: an initialize request with a newer protocol version
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize");
			reqFrame.putObject("params").put("protocolVersion", "2026-07-28");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when: the server responds with an older version (downgrade)
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 1);
			resFrame.putObject("result").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: the response event payload is enriched
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			final JsonNode negotiation = responseEvent.payload().get("_protocolNegotiation");
			assertThat(negotiation).as("_protocolNegotiation present").isNotNull();
			assertThat(negotiation.get("requested").asText()).isEqualTo("2026-07-28");
			assertThat(negotiation.get("negotiated").asText()).isEqualTo("2025-11-25");
			assertThat(negotiation.get("severity").asText()).isEqualTo("DOWNGRADE");
			assertThat(negotiation.get("summary").asText()).contains("2026-07-28").contains("2025-11-25");
		}

		@Test
		@DisplayName("enriches with OK severity on matching versions")
		void enrichesWithOkOnMatchingVersions() throws Exception {
			// given: matching protocol versions
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.put("method", "initialize");
			reqFrame.putObject("params").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 2);
			resFrame.putObject("result").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: OK enrichment with silent-positive badge data
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			final JsonNode negotiation = responseEvent.payload().get("_protocolNegotiation");
			assertThat(negotiation).isNotNull();
			assertThat(negotiation.get("severity").asText()).isEqualTo("OK");
		}

		@Test
		@DisplayName("enriches with INCOMPATIBLE severity and affected methods")
		void enrichesWithIncompatibleAndAffectedMethods() throws Exception {
			// given: client requests older, server negotiates newer
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 3)
				.put("method", "initialize");
			reqFrame.putObject("params").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when: server negotiates 2026-07-28 (removed methods)
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 3);
			resFrame.putObject("result").put("protocolVersion", "2026-07-28");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: INCOMPATIBLE with affected methods listed
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			final JsonNode negotiation = responseEvent.payload().get("_protocolNegotiation");
			assertThat(negotiation).isNotNull();
			assertThat(negotiation.get("severity").asText()).isEqualTo("INCOMPATIBLE");
			final JsonNode affected = negotiation.get("affectedMethods");
			assertThat(affected.isArray()).isTrue();
			assertThat(affected.size()).isGreaterThan(0);
			assertThat(negotiation.get("summary").asText()).contains("MethodNotFound");
		}

		@Test
		@DisplayName("does not enrich non-initialize responses")
		void doesNotEnrichNonInitializeResponses() throws Exception {
			// given: a tools/list request (no protocolVersion param)
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 4)
				.put("method", "tools/list");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 4)
				.set("result", McpTrafficRecorderTests.this.mapper.createObjectNode().put("ok", true));
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: no _protocolNegotiation enrichment
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(responseEvent.payload().get("_protocolNegotiation")).isNull();
		}

		@Test
		@DisplayName("does not enrich tools/call response even with protocolVersion fields")
		void doesNotEnrichToolsCallWithProtocolVersionField() throws Exception {
			// given: a tools/call request with params.protocolVersion (regression: the
			// enrichment must check method=initialize, not just the presence of the
			// field)
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 5)
				.put("method", "tools/call");
			reqFrame.putObject("params").put("protocolVersion", "2026-07-28");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when: response with result.protocolVersion
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 5);
			resFrame.putObject("result").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: no _protocolNegotiation enrichment (non-initialize method)
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(responseEvent.payload().get("_protocolNegotiation")).isNull();
		}

		@Test
		@DisplayName("enriches with UNKNOWN severity for unrecognised versions")
		void enrichesWithUnknownForUnrecognisedVersions() throws Exception {
			// given: an initialize request with an unknown protocol version
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 6)
				.put("method", "initialize");
			reqFrame.putObject("params").put("protocolVersion", "2099-01-01");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when: server responds with another unknown version
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 6);
			resFrame.putObject("result").put("protocolVersion", "2099-01-01");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: UNKNOWN severity
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			final JsonNode negotiation = responseEvent.payload().get("_protocolNegotiation");
			assertThat(negotiation).as("_protocolNegotiation present").isNotNull();
			assertThat(negotiation.get("severity").asText()).isEqualTo("UNKNOWN");
			assertThat(negotiation.get("summary").asText()).contains("Both revisions are unknown");
		}

		@Test
		@DisplayName("enriches with DOWNGRADE severity for a legacy negotiated revision")
		void enrichesWithDowngradeForLegacyNegotiation() throws Exception {
			// given: a current client requesting 2025-11-25
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 7)
				.put("method", "initialize");
			reqFrame.putObject("params").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when: a legacy server negotiates 2024-11-05 (issue #79 AC #2: the
			// demo's SSE flavour does exactly this)
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 7);
			resFrame.putObject("result").put("protocolVersion", "2024-11-05");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: DOWNGRADE severity
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			final JsonNode negotiation = responseEvent.payload().get("_protocolNegotiation");
			assertThat(negotiation).as("_protocolNegotiation present").isNotNull();
			assertThat(negotiation.get("severity").asText()).isEqualTo("DOWNGRADE");
		}

		@Test
		@DisplayName("does not enrich when no matching request was recorded")
		void doesNotEnrichWithoutMatchingRequest() throws Exception {
			// given: a response without a prior request
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 99);
			resFrame.putObject("result").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());

			// when
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: no enrichment, no crash
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(responseEvent.payload().get("_protocolNegotiation")).isNull();
		}

		@Test
		@DisplayName("does not mutate the original frame passed to recordInbound")
		void doesNotMutateOriginalFrame() throws Exception {
			// given: an initialize request with a newer protocol version
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 10)
				.put("method", "initialize");
			reqFrame.putObject("params").put("protocolVersion", "2026-07-28");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordOutbound("s-1", reqTyped, reqFrame);

			// when: the server responds with an older version (downgrade)
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 10);
			resFrame.putObject("result").put("protocolVersion", "2025-11-25");
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			McpTrafficRecorderTests.this.recorder.recordInbound("s-1", resTyped, resFrame);

			// then: the forwarded frame (resFrame) is NOT mutated by enrichment
			assertThat(resFrame.get("_protocolNegotiation")).as("forwarded frame must not carry _protocolNegotiation")
				.isNull();
			// the timeline event payload IS enriched (deep copy)
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(responseEvent.payload().get("_protocolNegotiation")).isNotNull();
		}

	}

	@Nested
	@DisplayName("tool health over the cap")
	class ToolHealthOverCap {

		private static final Instant BASE = Instant.parse("2026-11-15T12:00:00Z");

		@Test
		@DisplayName("counts and classifies oversized calls correctly at an explicitly small cap")
		void countsAndClassifiesOversizedCallsAtSmallCap() throws Exception {
			// given: a 64-byte cap, so every recorded frame below is truncated; four
			// calls to the same oversized tool: success, tool-level failure, JSON-RPC
			// error, and one request without any response
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 64);
			final Set<String> seenCorrelations = new HashSet<>();
			final List<String> correlations = new ArrayList<>();

			recordPair(store, capped, 31, "big", false, seenCorrelations, correlations);
			recordPair(store, capped, 32, "big", true, seenCorrelations, correlations);
			recordJsonRpcErrorPair(store, capped, 33, "big", seenCorrelations, correlations);
			// the last call is never answered
			final ObjectNode lastRequest = oversizedRequest(34, "big");
			capped.recordOutbound("s-cap", McpTrafficRecorderTests.this.deserialize(lastRequest), lastRequest);
			collectNewCorrelation(store, seenCorrelations, correlations);

			// when: rebuild the event list newest-first with explicit timestamps so the
			// aggregation order is deterministic (pairs 100 ms apart, answers 50 ms late)
			final List<TimelineEvent> events = new ArrayList<>();
			events.add(
					rewrapped(store, correlations.get(3), TimelineEventType.MCP_JSONRPC_REQUEST, BASE.plusMillis(300)));
			events.add(rewrapped(store, correlations.get(2), TimelineEventType.MCP_JSONRPC_RESPONSE,
					BASE.plusMillis(250)));
			events.add(
					rewrapped(store, correlations.get(2), TimelineEventType.MCP_JSONRPC_REQUEST, BASE.plusMillis(200)));
			events.add(rewrapped(store, correlations.get(1), TimelineEventType.MCP_JSONRPC_RESPONSE,
					BASE.plusMillis(150)));
			events.add(
					rewrapped(store, correlations.get(1), TimelineEventType.MCP_JSONRPC_REQUEST, BASE.plusMillis(100)));
			events.add(
					rewrapped(store, correlations.get(0), TimelineEventType.MCP_JSONRPC_RESPONSE, BASE.plusMillis(50)));
			events.add(rewrapped(store, correlations.get(0), TimelineEventType.MCP_JSONRPC_REQUEST, BASE));
			final List<ToolHealthStat> stats = ToolHealthAggregator.computeToolHealth(events);

			// then: the oversized calls are counted and classified over the cap: none of
			// them disappears from the aggregate and no answered failure counts as
			// success
			assertThat(stats).hasSize(1);
			final ToolHealthStat stat = stats.get(0);
			assertThat(stat.method()).isEqualTo("big");
			assertThat(stat.calls()).isEqualTo(4);
			assertThat(stat.errors()).isEqualTo(3);
			assertThat(stat.noResponse()).isEqualTo(1);
			assertThat(stat.errorRate()).isEqualTo(0.75);
			assertThat(stat.p50Ms()).isEqualTo(50);
			assertThat(stat.p95Ms()).isEqualTo(50);
			assertThat(stat.lastIsError()).isTrue();
			assertThat(stat.lastCallAt()).isEqualTo(BASE.plusMillis(300).toEpochMilli());
		}

		@Test
		@DisplayName("unavailable identities are not grouped by their truncated text")
		void unavailableIdentityIsNotGroupedByTruncatedText() throws Exception {
			// given: a 64-byte cap and three calls: two tools whose names exceed the
			// metadata bound (distinct values over one shared prefix) and one whose
			// name fits; the stored frames carry explicit nulls for the over-bound
			// names
			final BoundedTimelineService store = new BoundedTimelineService();
			final McpTrafficRecorder capped = new McpTrafficRecorder(store, 64);
			final Set<String> seenCorrelations = new HashSet<>();
			final List<String> correlations = new ArrayList<>();

			recordPair(store, capped, 41, "a".repeat(1100), false, seenCorrelations, correlations);
			recordPair(store, capped, 42, "a".repeat(1099) + "b", false, seenCorrelations, correlations);
			recordPair(store, capped, 43, "small", false, seenCorrelations, correlations);

			// when: rebuild the event list newest-first with explicit timestamps
			final List<TimelineEvent> events = new ArrayList<>();
			events.add(rewrapped(store, correlations.get(2), TimelineEventType.MCP_JSONRPC_RESPONSE,
					BASE.plusMillis(300)));
			events.add(
					rewrapped(store, correlations.get(2), TimelineEventType.MCP_JSONRPC_REQUEST, BASE.plusMillis(250)));
			events.add(rewrapped(store, correlations.get(1), TimelineEventType.MCP_JSONRPC_RESPONSE,
					BASE.plusMillis(200)));
			events.add(
					rewrapped(store, correlations.get(1), TimelineEventType.MCP_JSONRPC_REQUEST, BASE.plusMillis(150)));
			events.add(rewrapped(store, correlations.get(0), TimelineEventType.MCP_JSONRPC_RESPONSE,
					BASE.plusMillis(100)));
			events
				.add(rewrapped(store, correlations.get(0), TimelineEventType.MCP_JSONRPC_REQUEST, BASE.plusMillis(50)));
			final List<ToolHealthStat> stats = ToolHealthAggregator.computeToolHealth(events);

			// then: the two over-bound identities land in the explicit unknown bucket,
			// never under their truncated text (the old bounded copy would have
			// conflated these two distinct tools over the shared prefix), and the
			// fitting name keeps its own exact entry
			assertThat(stats).hasSize(2);
			assertThat(stats).extracting(ToolHealthStat::method).containsExactly("small", "unknown");
			final ToolHealthStat unknown = stats.stream()
				.filter((candidate) -> ToolHealthAggregator.UNKNOWN_TOOL.equals(candidate.method()))
				.findFirst()
				.orElseThrow();
			assertThat(unknown.calls()).isEqualTo(2);
			assertThat(unknown.errors()).isZero();
			assertThat(unknown.noResponse()).isZero();
		}

		private void recordPair(final BoundedTimelineService store, final McpTrafficRecorder capped, final int id,
				final String tool, final boolean isError, final Set<String> seen, final List<String> correlations)
				throws Exception {
			final ObjectNode request = oversizedRequest(id, tool);
			capped.recordOutbound("s-cap", McpTrafficRecorderTests.this.deserialize(request), request);
			final ObjectNode response = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", id);
			final ObjectNode result = response.putObject("result");
			result.putArray("content").addObject().put("type", "text").put("text", "r".repeat(500));
			result.put("isError", isError);
			capped.recordInbound("s-cap", McpTrafficRecorderTests.this.deserialize(response), response);
			collectNewCorrelation(store, seen, correlations);
		}

		private void recordJsonRpcErrorPair(final BoundedTimelineService store, final McpTrafficRecorder capped,
				final int id, final String tool, final Set<String> seen, final List<String> correlations)
				throws Exception {
			final ObjectNode request = oversizedRequest(id, tool);
			capped.recordOutbound("s-cap", McpTrafficRecorderTests.this.deserialize(request), request);
			final ObjectNode response = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", id);
			response.putObject("error").put("code", -32603).put("message", "e".repeat(500));
			capped.recordInbound("s-cap", McpTrafficRecorderTests.this.deserialize(response), response);
			collectNewCorrelation(store, seen, correlations);
		}

		private ObjectNode oversizedRequest(final int id, final String tool) {
			final ObjectNode request = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", id)
				.put("method", "tools/call");
			request.putObject("params").put("name", tool).put("data", "x".repeat(500));
			return request;
		}

		private void collectNewCorrelation(final BoundedTimelineService store, final Set<String> seen,
				final List<String> correlations) {
			final String fresh = store.query(TimelineQuery.all())
				.stream()
				.map(TimelineEvent::correlationId)
				.filter((candidate) -> candidate != null && !seen.contains(candidate))
				.findFirst()
				.orElseThrow();
			seen.add(fresh);
			correlations.add(fresh);
		}

		private TimelineEvent rewrapped(final BoundedTimelineService store, final String correlationId,
				final TimelineEventType type, final Instant timestamp) {
			final TimelineEvent source = store.query(TimelineQuery.all())
				.stream()
				.filter((candidate) -> candidate.type() == type && correlationId.equals(candidate.correlationId()))
				.findFirst()
				.orElseThrow();
			return new TimelineEvent(source.id(), source.correlationId(), source.sessionId(), source.type(), timestamp,
					source.payload(), source.truncated(), source.originalBodyBytes());
		}

	}

	@Nested
	@DisplayName("protocol negotiation cap ordering (issue #472)")
	class ProtocolNegotiationCapOrdering {

		@Test
		@DisplayName("an oversized initialize response is capped before the deep copy: original bytes are the wire frame")
		void oversizedInitializeResponseCountsWireFrameBytes() throws Exception {
			// given: an initialize request with a newer protocol version
			final ObjectNode reqFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 21)
				.put("method", "initialize");
			reqFrame.putObject("params").put("protocolVersion", "2026-07-28");
			final JSONRPCMessage reqTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					reqFrame.toString());
			final McpTrafficRecorder capped = new McpTrafficRecorder(McpTrafficRecorderTests.this.timelineService,
					1024);
			capped.recordOutbound("s-1", reqTyped, reqFrame);

			// when: the server responds with an over-cap result
			final ObjectNode resFrame = McpTrafficRecorderTests.this.mapper.createObjectNode()
				.put("jsonrpc", "2.0")
				.put("id", 21);
			final ObjectNode result = resFrame.putObject("result");
			result.put("protocolVersion", "2025-11-25");
			result.put("filler", "f".repeat(4000));
			final JSONRPCMessage resTyped = McpSchema.deserializeJsonRpcMessage(
					new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(McpTrafficRecorderTests.this.mapper),
					resFrame.toString());
			capped.recordInbound("s-1", resTyped, resFrame);

			// then: the event is truncated, carries no enrichment (the over-cap
			// frame is not enriched, tracked as #470), and the original byte count
			// is the WIRE frame's, not the enriched text's
			final List<TimelineEvent> events = McpTrafficRecorderTests.this.timelineService.query(TimelineQuery.all());
			final TimelineEvent responseEvent = events.stream()
				.filter((e) -> e.type() == TimelineEventType.MCP_JSONRPC_RESPONSE)
				.findFirst()
				.orElseThrow();
			assertThat(responseEvent.truncated()).isTrue();
			assertThat(responseEvent.payload().get("_protocolNegotiation")).isNull();
			assertThat(responseEvent.originalBodyBytes())
				.isEqualTo(resFrame.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
		}

	}

}
