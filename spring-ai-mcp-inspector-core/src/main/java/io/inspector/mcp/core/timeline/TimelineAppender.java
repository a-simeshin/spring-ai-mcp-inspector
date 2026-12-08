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

import java.io.PrintStream;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;

/**
 * Logback appender that forwards {@link ILoggingEvent log events} to the
 * {@link TimelineService} as {@link TimelineEventType#APP_LOG} events.
 *
 * <p>
 * Reads the {@code mcp.correlationId} from the event's MDC and uses it to link the log
 * entry to the originating MCP request. When no correlation id is present the event is
 * still captured with a {@code null} correlationId.
 *
 * <p>
 * This appender is meant to be wrapped in a Logback {@code AsyncAppender} for
 * non-blocking behaviour (see
 * {@link #createAsyncAppender(ch.qos.logback.classic.AsyncAppender, int)}).
 *
 * @author Artem Simeshin
 */
public final class TimelineAppender extends AppenderBase<ILoggingEvent> {

	/** MDC key used to store the correlation id. */
	public static final String MDC_CORRELATION_ID = "mcp.correlationId";

	private final TimelineService timelineService;

	/**
	 * Byte cap applied to the formatted message of a forwarded log event (issue #472). A
	 * library logging an unbounded exception during a proxied session must not land the
	 * full text in the timeline ring: the same budget family as the recorder path
	 * ({@code spring.ai.mcp.inspector.timeline.max-body-bytes}) bounds it here.
	 */
	private final long maxBodyBytes;

	/**
	 * One-shot guard: first swallow writes a warning to the original stderr (captured at
	 * construction time, before any {@link SystemErrOutSink} may have replaced it),
	 * subsequent ones stay silent. Using the raw {@code FileDescriptor.err} is
	 * incompatible with Surefire forked JVMs (same root cause as the old
	 * {@code repointConsole}).
	 */
	private static final AtomicBoolean STALLED_WARNED = new AtomicBoolean();

	private final PrintStream originalErr;

	/**
	 * Creates a new appender that forwards events to the given service.
	 * @param timelineService the target timeline service (must not be {@code null})
	 */
	public TimelineAppender(final TimelineService timelineService) {
		this(timelineService, McpTrafficRecorder.DEFAULT_MAX_BODY_BYTES);
	}

	/**
	 * Creates a new appender that forwards events to the given service, bounding the
	 * message and the throwable text with the given byte cap.
	 * @param timelineService the target timeline service (must not be {@code null})
	 * @param maxBodyBytes maximum stored message size in UTF-8 bytes; the throwable text
	 * gets twice this budget (a full stack trace is routinely larger than the message it
	 * belongs to)
	 */
	public TimelineAppender(final TimelineService timelineService, final long maxBodyBytes) {
		this.timelineService = timelineService;
		this.maxBodyBytes = maxBodyBytes;
		this.originalErr = System.err;
	}

	@Override
	protected void append(final ILoggingEvent event) {
		if (event == null) {
			return;
		}
		final Map<String, String> mdc = event.getMDCPropertyMap();
		final String correlationId = (mdc != null) ? mdc.get(MDC_CORRELATION_ID) : null;
		final String throwableStr = extractThrowable(event.getThrowableProxy());
		final String level = (event.getLevel() != null) ? event.getLevel().toString() : "";
		final String loggerName = (event.getLoggerName() != null) ? event.getLoggerName() : "";
		final String threadName = (event.getThreadName() != null) ? event.getThreadName() : "";
		// Both stored members go through the recorder's byte budget (issue
		// #472). The throwable text gets twice the message budget: a full stack
		// trace is routinely larger than the message it belongs to, and the top
		// of the trace (which the leak detector matches on) stays inside the
		// kept prefix.
		final String message = BoundedCountingWriter
			.boundedText((event.getFormattedMessage() != null) ? event.getFormattedMessage() : "", this.maxBodyBytes);
		final String boundedThrowable = BoundedCountingWriter.boundedText(throwableStr, 2 * this.maxBodyBytes);
		final TimelineEvent timelineEvent = TimelineEvent.createLogEvent(correlationId, level, loggerName, threadName,
				message, boundedThrowable);
		try {
			this.timelineService.append(timelineEvent);
		}
		catch (final RuntimeException ex) {
			// An appender failure must never break the host application's logging.
			if (STALLED_WARNED.compareAndSet(false, true)) {
				// One-shot signal: the appender is silently dropping events.
				// Write to the original stderr captured at construction time, not to
				// FileDescriptor.err (the raw descriptor is incompatible with
				// Surefire forked JVMs.
				this.originalErr.println("[TimelineAppender] timeline append failed; suppressing further warnings");
			}
		}
	}

	private static String extractThrowable(final IThrowableProxy proxy) {
		if (proxy == null) {
			return null;
		}
		return ThrowableProxyUtil.asString(proxy);
	}

}
