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
import java.util.List;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link TimelineAutoConfiguration}. */
class TimelineAutoConfigurationTests {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(TimelineAutoConfiguration.class));

	@Nested
	@DisplayName("timeline.enabled=true")
	class Enabled {

		@Test
		@DisplayName("creates TimelineService and McpTrafficRecorder beans")
		void createsServiceAndRecorder() {
			TimelineAutoConfigurationTests.this.runner
				.withPropertyValues("spring.ai.mcp.inspector.timeline.enabled=true",
						"spring.ai.mcp.inspector.timeline.logs-enabled=false",
						"spring.ai.mcp.inspector.timeline.stdio-capture-enabled=false")
				.run((context) -> {
					assertThat(context).hasSingleBean(TimelineService.class);
					assertThat(context).hasSingleBean(McpTrafficRecorder.class);
					assertThat(context.getBean(McpTrafficRecorder.class)).isNotNull();
				});
		}

		@Test
		@DisplayName("wires the configured max-body-bytes cap into the recorder")
		void wiresMaxBodyBytesCapIntoRecorder() {
			final JsonMapper mapper = new JsonMapper();
			TimelineAutoConfigurationTests.this.runner
				.withPropertyValues("spring.ai.mcp.inspector.timeline.enabled=true",
						"spring.ai.mcp.inspector.timeline.logs-enabled=false",
						"spring.ai.mcp.inspector.timeline.stdio-capture-enabled=false",
						"spring.ai.mcp.inspector.timeline.max-body-bytes=2048")
				.run((context) -> {
					final McpTrafficRecorder recorder = context.getBean(McpTrafficRecorder.class);
					final TimelineService store = context.getBean(TimelineService.class);
					final ObjectNode rawFrame = mapper.createObjectNode()
						.put("jsonrpc", "2.0")
						.put("id", 1)
						.put("method", "tools/call");
					rawFrame.putObject("params").put("name", "weather").put("data", "x".repeat(4096));
					final int frameBytes = rawFrame.toString().getBytes(StandardCharsets.UTF_8).length;
					recorder.recordOutbound("s-1", new McpSchema.JSONRPCRequest("2.0", "tools/call", 1, null),
							rawFrame);

					final List<TimelineEvent> events = store.query(TimelineQuery.all());
					assertThat(events).hasSize(1);
					final TimelineEvent event = events.get(0);
					assertThat(event.truncated()).isTrue();
					assertThat(event.originalBodyBytes()).isEqualTo(frameBytes);
					assertThat(event.payload().get(McpTrafficRecorder.BODY_PREVIEW_FIELD).asText())
						.endsWith("…[truncated: prefix 2048 of " + frameBytes + " bytes]");
					assertThat(event.payload().get("method").asText()).isEqualTo("tools/call");
				});
		}

	}

	@Nested
	@DisplayName("timeline disabled")
	class Disabled {

		@Test
		@DisplayName("creates no timeline beans when the flag is unset")
		void noBeansWhenUnset() {
			TimelineAutoConfigurationTests.this.runner
				.run((context) -> assertThat(context).doesNotHaveBean(McpTrafficRecorder.class)
					.doesNotHaveBean(TimelineService.class));
		}

		@Test
		@DisplayName("creates no timeline beans when the flag is false")
		void noBeansWhenFalse() {
			TimelineAutoConfigurationTests.this.runner
				.withPropertyValues("spring.ai.mcp.inspector.timeline.enabled=false")
				.run((context) -> assertThat(context).doesNotHaveBean(McpTrafficRecorder.class)
					.doesNotHaveBean(TimelineService.class));
		}

	}

	@Nested
	@DisplayName("client capture")
	class ClientCapture {

		@Test
		@DisplayName("creates recorder, registry and post-processor beans when client-capture-enabled=true")
		void createsClientCaptureBeans() {
			TimelineAutoConfigurationTests.this.runner
				.withPropertyValues("spring.ai.mcp.inspector.timeline.enabled=true",
						"spring.ai.mcp.inspector.timeline.client-capture-enabled=true",
						"spring.ai.mcp.inspector.timeline.logs-enabled=false",
						"spring.ai.mcp.inspector.timeline.stdio-capture-enabled=false")
				.run((context) -> {
					assertThat(context).hasSingleBean(McpClientTrafficRecorder.class);
					assertThat(context).hasSingleBean(ClientConnectionRegistry.class);
					assertThat(context).hasSingleBean(RecordingTransportPostProcessor.class);
					assertThat(context).hasSingleBean(ClientHandlerScanner.class);
					assertThat(context).hasSingleBean(ClientDesyncDetector.class);
				});
		}

		@Test
		@DisplayName("creates no client capture beans when the flag is off")
		void noClientCaptureBeansWhenOff() {
			TimelineAutoConfigurationTests.this.runner
				.withPropertyValues("spring.ai.mcp.inspector.timeline.enabled=true",
						"spring.ai.mcp.inspector.timeline.logs-enabled=false")
				.run((context) -> assertThat(context).doesNotHaveBean(McpClientTrafficRecorder.class)
					.doesNotHaveBean(ClientConnectionRegistry.class)
					.doesNotHaveBean(RecordingTransportPostProcessor.class)
					.doesNotHaveBean(ClientHandlerScanner.class)
					.doesNotHaveBean(ClientDesyncDetector.class));
		}

		@Test
		@DisplayName("no BeanPostProcessorChecker WARN when client-capture-enabled=true")
		void noBeanPostProcessorCheckerWarn() {
			final ListAppender<ILoggingEvent> appender = new ListAppender<>();
			appender.start();
			final Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
			rootLogger.addAppender(appender);
			try {
				TimelineAutoConfigurationTests.this.runner
					.withPropertyValues("spring.ai.mcp.inspector.timeline.enabled=true",
							"spring.ai.mcp.inspector.timeline.client-capture-enabled=true",
							"spring.ai.mcp.inspector.timeline.logs-enabled=false",
							"spring.ai.mcp.inspector.timeline.stdio-capture-enabled=false")
					.run((context) -> {
						assertThat(context).hasSingleBean(McpClientTrafficRecorder.class);
						assertThat(context).hasSingleBean(RecordingTransportPostProcessor.class);
						// The BPP must not trigger eager instantiation of the recorder
						// (and its dependencies) during registerBeanPostProcessors.
						final List<ILoggingEvent> warnOrHigher = appender.list.stream()
							.filter((event) -> event.getLevel().isGreaterOrEqual(Level.WARN))
							.toList();
						assertThat(warnOrHigher)
							.noneMatch((event) -> event.getFormattedMessage().contains("BeanPostProcessorChecker"));
					});
			}
			finally {
				rootLogger.detachAppender(appender);
				appender.stop();
			}
		}

	}

}
