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

import java.io.Writer;

/**
 * Streaming writer that counts the UTF-8 bytes of the text written through it while
 * retaining only a character-boundary prefix of at most the configured byte budget:
 * counting never materializes the full text or a full byte array. Byte widths follow the
 * standard UTF-8 table; an unpaired surrogate counts as its CESU-8 width of {@code 3},
 * which only ever over-counts malformed input (a later encoding replaces it with a single
 * byte) and keeps the retained prefix on the safe side of the budget.
 *
 * <p>
 * This is the single bounding mechanism of the timeline subsystem: the recorder
 * ({@link McpTrafficRecorder}), the log appender, the stdio sink, the client-side
 * recorder and the proxy frame-log summaries all route their stored or logged text
 * through the same writer so every consumer sees one consistent byte-budget convention.
 *
 * @author Artem Simeshin
 */
public final class BoundedCountingWriter extends Writer {

	private final long maxBytes;

	private final StringBuilder kept = new StringBuilder();

	private long keptBytes;

	private long totalBytes;

	private int pendingHighSurrogate = -1;

	/**
	 * Creates a writer with the given UTF-8 byte budget for the retained prefix.
	 * @param maxBytes maximum retained prefix size in UTF-8 bytes
	 */
	public BoundedCountingWriter(final long maxBytes) {
		this.maxBytes = maxBytes;
	}

	/**
	 * Returns {@code text} unchanged when its UTF-8 size fits {@code maxBytes}, otherwise
	 * a character-boundary prefix plus the truncation marker, so a copied string carries
	 * the same bound and convention as a copied JSON member.
	 * @param text the text to bound, may be {@code null}
	 * @param maxBytes the bound in UTF-8 bytes
	 * @return the bounded text, or {@code null} when the input was {@code null}
	 */
	public static String boundedText(final String text, final long maxBytes) {
		if (text == null) {
			return null;
		}
		final BoundedCountingWriter out = new BoundedCountingWriter(maxBytes);
		out.write(text);
		out.close();
		if (!out.isOverBudget()) {
			return text;
		}
		return out.keptText() + truncationMarker(out.keptBytes(), out.totalBytes());
	}

	/**
	 * Builds the truncation marker appended to every bounded preview. It quotes the kept
	 * and the original UTF-8 byte counts of the canonical serialization; both are
	 * measured by the same conservative width table as the kept prefix itself.
	 * @param prefixBytes the UTF-8 byte count of the kept prefix
	 * @param totalBytes the UTF-8 byte count of the original text
	 * @return the marker (never {@code null})
	 */
	public static String truncationMarker(final long prefixBytes, final long totalBytes) {
		return "…[truncated: prefix " + prefixBytes + " of " + totalBytes + " bytes]";
	}

	/**
	 * Returns the number of UTF-8 bytes {@code codePoint} encodes. Surrogate code points
	 * report their CESU-8 width of {@code 3}, which only ever over-counts malformed input
	 * and keeps the prefix on the safe side of the cap.
	 * @param codePoint the code point to measure
	 * @return {@code 1}, {@code 2}, {@code 3} or {@code 4}
	 */
	public static int utf8ByteWidth(final int codePoint) {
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
	public boolean isOverBudget() {
		return this.totalBytes > this.maxBytes;
	}

	/**
	 * Returns the retained prefix text (never {@code null}).
	 * @return the characters that fit the budget, whole code points only
	 */
	public String keptText() {
		return this.kept.toString();
	}

	/**
	 * Returns the UTF-8 byte count of the retained prefix.
	 * @return the kept byte count
	 */
	public long keptBytes() {
		return this.keptBytes;
	}

	/**
	 * Returns the UTF-8 byte count of the entire text written, retained or not.
	 * @return the total byte count
	 */
	public long totalBytes() {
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
