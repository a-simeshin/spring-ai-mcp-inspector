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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Captures {@link System#out} and {@link System#err} output that bypasses Logback (e.g.
 * stderr from streamable HTTP, direct {@code System.out.println} calls) and forwards it
 * to the {@link TimelineService} as {@link TimelineEventType#APP_LOG} events.
 *
 * <p>
 * The sink works by replacing the standard output streams with wrappers that capture each
 * line of output and emit a timeline event. Original streams are restored on
 * {@link #close()}.
 *
 * <p>
 * <strong>Thread safety:</strong> the underlying stream replacement is safe; individual
 * line capture is best-effort under concurrent writes.
 *
 * @author Artem Simeshin
 */
public final class SystemErrOutSink implements AutoCloseable {

	/** Logger name used for System.out events. */
	public static final String STDOUT_LOGGER = "System.out";

	/** Logger name used for System.err events. */
	public static final String STDERR_LOGGER = "System.err";

	private final TimelineService timelineService;

	private final PrintStream originalOut;

	private final PrintStream originalErr;

	private final DetachedConsoleStreams detachedStreams;

	/**
	 * Byte cap for one retained stdio line chunk (issue #472). A child process that
	 * streams console output without a newline must not grow the retained buffer: the cap
	 * bounds what CaptureStream holds between emissions, using the same budget family as
	 * the recorder path ({@code spring.ai.mcp.inspector.timeline.max-body-bytes}).
	 */
	private final long maxChunkBytes;

	private volatile boolean closed;

	/**
	 * One-shot guard: first swallow writes a warning to raw stderr, subsequent ones stay
	 * silent.
	 */
	private static final AtomicBoolean STALLED_WARNED = new AtomicBoolean();

	/**
	 * Creates a sink that captures {@code System.out} and {@code System.err}. Logback
	 * console appenders are detached to the raw standard-stream descriptors first, so
	 * logged lines reach the timeline exactly once (via {@link TimelineAppender}) and
	 * only genuine direct-to-console writes show up as sink-captured APP_LOG events.
	 * @param timelineService the target timeline service
	 */
	public SystemErrOutSink(final TimelineService timelineService) {
		this(timelineService, McpTrafficRecorder.DEFAULT_MAX_BODY_BYTES);
	}

	/**
	 * Creates a sink that captures {@code System.out} and {@code System.err}, holding at
	 * most the given number of UTF-8 bytes per line chunk before emitting.
	 * @param timelineService the target timeline service
	 * @param maxChunkBytes maximum retained chunk size in UTF-8 bytes
	 */
	public SystemErrOutSink(final TimelineService timelineService, final long maxChunkBytes) {
		this.timelineService = timelineService;
		this.maxChunkBytes = maxChunkBytes;
		this.originalOut = System.out;
		this.originalErr = System.err;
		this.detachedStreams = DetachedConsoleStreams.detach();
		System.setOut(new CaptureStream(this.originalOut, STDOUT_LOGGER, "INFO"));
		System.setErr(new CaptureStream(this.originalErr, STDERR_LOGGER, "WARN"));
	}

	@Override
	public void close() {
		if (this.closed) {
			return;
		}
		this.closed = true;
		System.setOut(this.originalOut);
		System.setErr(this.originalErr);
		this.detachedStreams.restore();
	}

	/**
	 * Returns {@code true} if the sink has been closed.
	 * @return close state
	 */
	public boolean isClosed() {
		return this.closed;
	}

	private final class CaptureStream extends PrintStream {

		private final PrintStream original;

		private final String loggerName;

		private final String level;

		private final StringBuilder lineBuffer;

		// Decode at most one UTF-8 sequence at a time, retaining incomplete bytes across
		// writes.
		private final ByteBuffer pendingBytes = ByteBuffer.allocate(4);

		private final CharBuffer decodedChars = CharBuffer.allocate(4);

		private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
			.onMalformedInput(CodingErrorAction.REPLACE);

		/**
		 * UTF-8 bytes retained in {@code lineBuffer} for the current chunk.
		 */
		private long chunkBytes;

		/**
		 * UTF-8 bytes seen for the current line, retained or already emitted as earlier
		 * chunks.
		 */
		private long lineBytes;

		CaptureStream(final PrintStream original, final String loggerName, final String level) {
			super(new ByteArrayOutputStream(0), true, StandardCharsets.UTF_8);
			this.original = original;
			this.loggerName = loggerName;
			this.level = level;
			this.lineBuffer = new StringBuilder();
		}

		@Override
		public void write(final int b) {
			this.original.write(b);
			synchronized (this.lineBuffer) {
				captureByte(b & 0xFF);
			}
		}

		@Override
		public void write(final byte[] buf, final int off, final int len) {
			this.original.write(buf, off, len);
			synchronized (this.lineBuffer) {
				for (int i = off; i < off + len; i++) {
					captureByte(buf[i] & 0xFF);
				}
			}
		}

		@Override
		public void println(final String x) {
			this.original.println(x);
			synchronized (this.lineBuffer) {
				if (this.pendingBytes.position() > 0) {
					decodePending(true);
					this.decoder.reset();
				}
				final String text = String.valueOf(x);
				for (int i = 0; i < text.length();) {
					final int codePoint = text.codePointAt(i);
					i += Character.charCount(codePoint);
					// PrintStream encodes an unpaired UTF-16 surrogate as '?'.
					appendCappedChar((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
							? '?' : codePoint);
				}
				completeLine();
			}
		}

		private void captureByte(final int value) {
			if (value < 0x80 && this.pendingBytes.position() == 0) {
				appendCappedChar(value);
				return;
			}
			this.pendingBytes.put((byte) value);
			decodePending(false);
		}

		private void decodePending(final boolean endOfInput) {
			this.pendingBytes.flip();
			this.decoder.decode(this.pendingBytes, this.decodedChars, endOfInput);
			this.pendingBytes.compact();
			this.decodedChars.flip();
			while (this.decodedChars.hasRemaining()) {
				final int codePoint = Character.codePointAt(this.decodedChars, 0);
				this.decodedChars.position(this.decodedChars.position() + Character.charCount(codePoint));
				appendCappedChar(codePoint);
			}
			this.decodedChars.clear();
		}

		private void appendCappedChar(final int codePoint) {
			if (codePoint == '\n') {
				completeLine();
				return;
			}
			final int width = BoundedCountingWriter.utf8ByteWidth(codePoint);
			final long budget = SystemErrOutSink.this.maxChunkBytes;
			this.lineBytes += width;
			if (width > budget - this.chunkBytes) {
				emitChunk();
			}
			if (width <= budget) {
				this.lineBuffer.appendCodePoint(codePoint);
				this.chunkBytes += width;
			}
		}

		/**
		 * Emits the retained chunk so the buffer never grows past the cap. The marker
		 * quotes the chunk's byte count and states that the line continues, so a long
		 * line reaches the timeline as consecutive bounded chunks.
		 */
		private void emitChunk() {
			if (this.lineBuffer.length() > 0) {
				emitLine(this.lineBuffer.toString() + "…[truncated: chunk " + this.chunkBytes
						+ " bytes shown; line continues]");
				this.lineBuffer.setLength(0);
			}
			this.chunkBytes = 0;
		}

		/**
		 * Emits the line at a newline. When the line overflowed the cap, the final chunk
		 * carries the recorder's truncation marker with the original line size, so the
		 * stored event follows the same marker plus original-size convention as every
		 * other bounded member (issue #472).
		 */
		private void completeLine() {
			if (this.lineBytes > SystemErrOutSink.this.maxChunkBytes) {
				emitLine(this.lineBuffer.toString()
						+ BoundedCountingWriter.truncationMarker(this.chunkBytes, this.lineBytes));
			}
			else {
				emitLine(this.lineBuffer.toString());
			}
			this.lineBuffer.setLength(0);
			this.chunkBytes = 0;
			this.lineBytes = 0;
		}

		private void emitLine(final String line) {
			if (!SystemErrOutSink.this.closed && !line.isEmpty()) {
				// Capture failures must never propagate into ordinary logging: a
				// throwing TimelineService used to make System.out.println throw too.
				// The original output above is already flushed at this point.
				try {
					final String safeLevel = (this.level != null) ? this.level : "";
					final String safeLogger = (this.loggerName != null) ? this.loggerName : "";
					SystemErrOutSink.this.timelineService.append(TimelineEvent.createLogEvent(null, safeLevel,
							safeLogger, Thread.currentThread().getName(), line, null));
				}
				catch (final RuntimeException ex) {
					// Best-effort: a failing timeline must not take the console down.
					if (STALLED_WARNED.compareAndSet(false, true)) {
						// One-shot signal: the sink is silently dropping events.
						// Write to the original stderr captured at detach time, not to
						// FileDescriptor.err (the raw descriptor is incompatible with
						// Surefire forked JVMs (same root cause as the old
						// repointConsole).
						SystemErrOutSink.this.originalErr
							.println("[SystemErrOutSink] timeline append failed; suppressing further warnings");
					}
				}
			}
		}

	}

}
