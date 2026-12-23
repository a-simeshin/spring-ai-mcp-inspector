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

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import io.inspector.mcp.core.config.McpInspectorProperties;

/**
 * Auto-configuration for the timeline event capturing subsystem.
 *
 * <p>
 * Registers the {@link BoundedTimelineService}, the {@link McpTrafficRecorder} consumed
 * by the proxy, the {@link TimelineAppender} (wrapped in a Logback
 * {@link AsyncAppender}), and the {@link SystemErrOutSink} when the corresponding feature
 * flags are enabled.
 *
 * <p>
 * This configuration is imported by both the WebMVC and WebFlux starter
 * auto-configuration classes.
 *
 * @author Artem Simeshin
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(McpInspectorProperties.class)
public class TimelineAutoConfiguration {

	private final McpInspectorProperties properties;

	public TimelineAutoConfiguration(final McpInspectorProperties properties) {
		this.properties = properties;
	}

	/**
	 * The shared timeline service backed by a bounded ring buffer.
	 * @return a new {@link BoundedTimelineService}
	 */
	@Bean
	@ConditionalOnMissingBean(TimelineService.class)
	public BoundedTimelineService mcpInspectorTimelineService() {
		return new BoundedTimelineService(this.properties.getTimeline().getCapacity());
	}

	/**
	 * The shared traffic recorder wired into the proxy when the timeline is enabled and
	 * traffic recording is not switched off. Absent (proxy runs without recording) when
	 * {@code spring.ai.mcp.inspector.timeline.enabled} is unset or {@code false}, or when
	 * {@code spring.ai.mcp.inspector.timeline.traffic-enabled=false}; the proxy falls
	 * back to the no-recorder constructor in that case.
	 * @param timelineService the timeline service to append events to
	 * @return a new {@link McpTrafficRecorder}
	 */
	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "traffic-enabled", havingValue = "true",
			matchIfMissing = true)
	public McpTrafficRecorder mcpInspectorMcpTrafficRecorder(final TimelineService timelineService) {
		return new McpTrafficRecorder(timelineService, this.properties.getTimeline().getMaxBodyBytes());
	}

	/**
	 * The exception-leak detector. Absent when
	 * {@code spring.ai.mcp.inspector.timeline.leak-detector.enabled=false}; the timeline
	 * query endpoints then return events without the {@code _leak} annotation and nothing
	 * else changes (issue #251).
	 * @return a new {@link ExceptionLeakDetector}
	 */
	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline.leak-detector", name = "enabled",
			havingValue = "true", matchIfMissing = true)
	public ExceptionLeakDetector mcpInspectorExceptionLeakDetector() {
		return new ExceptionLeakDetector();
	}

	/**
	 * The client-side connection registry tracking every wrapped client transport (name,
	 * transport type, sanitized target, state and message counters). Absent when client
	 * capture is switched off (default).
	 * @return a new {@link ClientConnectionRegistry}
	 */
	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "client-capture-enabled",
			havingValue = "true")
	public ClientConnectionRegistry mcpInspectorClientConnectionRegistry() {
		return new ClientConnectionRegistry();
	}

	/**
	 * The client-side traffic recorder that captures outgoing MCP client traffic into the
	 * timeline. Absent when client capture is switched off (default). When present, a
	 * {@link RecordingTransportPostProcessor} wraps every {@code NamedClientMcpTransport}
	 * bean with a {@link RecordingMcpClientTransport} decorator.
	 * @param timelineService the timeline service to append events to
	 * @param handlerScanner the scanner providing the {@code @Mcp*} handler bindings for
	 * {@code consumedBy} enrichment
	 * @return a new {@link McpClientTrafficRecorder}
	 */
	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "client-capture-enabled",
			havingValue = "true")
	public McpClientTrafficRecorder mcpInspectorMcpClientTrafficRecorder(final TimelineService timelineService,
			final ClientHandlerScanner handlerScanner) {
		return new McpClientTrafficRecorder(timelineService, handlerScanner);
	}

	/**
	 * Scans the context for {@code @McpSampling}, {@code @McpElicitation},
	 * {@code @McpLogging} and {@code @McpProgress} handler beans, providing the
	 * {@code (clientName, kind) &rarr; beanName#method} mapping used for
	 * {@code consumedBy} enrichment and desync diagnostics. Absent when client capture is
	 * switched off (default).
	 * @return a new {@link ClientHandlerScanner}
	 */
	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "client-capture-enabled",
			havingValue = "true")
	public ClientHandlerScanner mcpInspectorClientHandlerScanner() {
		return new ClientHandlerScanner();
	}

	/**
	 * Runs the handler-client desync diagnostics once after all singletons are
	 * instantiated: WARN logs plus timeline events with
	 * {@code endpoint=client-diagnostics}. Absent when client capture is switched off
	 * (default).
	 * @param handlerScanner the handler binding scanner
	 * @param connectionRegistry the registry carrying the configured clients
	 * @param timelineService the timeline to append diagnostics events to
	 * @return a new {@link ClientDesyncDetector}
	 */
	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "client-capture-enabled",
			havingValue = "true")
	public ClientDesyncDetector mcpInspectorClientDesyncDetector(final ClientHandlerScanner handlerScanner,
			final ClientConnectionRegistry connectionRegistry, final TimelineService timelineService) {
		return new ClientDesyncDetector(handlerScanner, connectionRegistry, timelineService);
	}

	/**
	 * Bean post-processor that wraps {@code NamedClientMcpTransport} beans with recording
	 * decorators. Static so it is registered before regular bean instantiation; the
	 * recorder and the registry are resolved lazily on the first wrap via
	 * {@link ObjectProvider} to avoid eager instantiation during
	 * registerBeanPostProcessors.
	 * @param trafficRecorderProvider the provider for the client traffic recorder
	 * @param connectionRegistryProvider the provider for the client connection registry
	 * @return a new {@link RecordingTransportPostProcessor}
	 */
	@Bean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "client-capture-enabled",
			havingValue = "true")
	public static RecordingTransportPostProcessor mcpInspectorRecordingTransportPostProcessor(
			final ObjectProvider<McpClientTrafficRecorder> trafficRecorderProvider,
			final ObjectProvider<ClientConnectionRegistry> connectionRegistryProvider) {
		return new RecordingTransportPostProcessor(trafficRecorderProvider, connectionRegistryProvider);
	}

	/**
	 * Registers the {@link TimelineAppender} with Logback's root logger, wrapped in an
	 * {@link AsyncAppender} for non-blocking behaviour.
	 * @param timelineService the timeline service to forward events to
	 * @return the async appender (for introspection; the appender is already registered)
	 */
	@Bean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "logs-enabled", havingValue = "true",
			matchIfMissing = true)
	public AsyncAppender mcpInspectorTimelineAsyncAppender(final TimelineService timelineService) {
		final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		final McpInspectorProperties.Timeline timelineConfig = this.properties.getTimeline();

		// Create the delegate appender; its message and throwable text use the
		// same byte budget as the recorder path (issue #472).
		final TimelineAppender delegate = new TimelineAppender(timelineService, timelineConfig.getMaxBodyBytes());
		delegate.setContext(context);
		delegate.setName("timeline");
		delegate.start();

		// Wrap in the async appender
		final AsyncAppender asyncAppender = new AsyncAppender();
		asyncAppender.setContext(context);
		asyncAppender.setName("timeline-async");
		asyncAppender.addAppender(delegate);
		asyncAppender.setQueueSize(timelineConfig.getAppenderQueueSize());
		asyncAppender.setDiscardingThreshold(timelineConfig.isAppenderDiscardingPolicy() ? 0 : -1);
		asyncAppender.setNeverBlock(timelineConfig.isAppenderDiscardingPolicy());
		asyncAppender.start();

		// Attach to the root logger so all loggers are captured
		final Logger rootLogger = context.getLogger(Logger.ROOT_LOGGER_NAME);
		rootLogger.addAppender(asyncAppender);

		return asyncAppender;
	}

	/**
	 * Captures {@code System.out} and {@code System.err} output that bypasses the Logback
	 * pipeline.
	 * @param timelineService the timeline service to forward events to
	 * @return the system stream sink
	 */
	@Bean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector.timeline", name = "stdio-capture-enabled",
			havingValue = "true", matchIfMissing = true)
	public SystemErrOutSink mcpInspectorSystemErrOutSink(final TimelineService timelineService) {
		// The retained stdio chunk uses the same byte budget as the recorder path
		// (issue #472).
		return new SystemErrOutSink(timelineService, this.properties.getTimeline().getMaxBodyBytes());
	}

}
