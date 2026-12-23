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

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link BoundedCountingWriter}: the shared bounding mechanism of the
 * timeline subsystem (recorder, log appender, stdio sink, client capture, proxy log
 * summaries).
 *
 * @author Artem Simeshin
 */
class BoundedCountingWriterTests {

	@Test
	void countsBytesWithoutMaterializingFullText() throws IOException {
		final BoundedCountingWriter out = new BoundedCountingWriter(64);
		out.write("x".repeat(1000));
		out.close();
		assertThat(out.isOverBudget()).isTrue();
		assertThat(out.keptText()).isEqualTo("x".repeat(64));
		assertThat(out.keptBytes()).isEqualTo(64);
		assertThat(out.totalBytes()).isEqualTo(1000);
	}

	@Test
	void keepsWholeCodePointsOnCharacterBoundaries() {
		final BoundedCountingWriter out = new BoundedCountingWriter(6);
		// Each emoji is 4 UTF-8 bytes: the second one would end at byte 8, beyond
		// the budget of 6, so only the first whole emoji is kept (a split surrogate
		// pair is never half-kept).
		out.write("\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00");
		out.close();
		assertThat(out.keptText()).isEqualTo("\uD83D\uDE00");
		assertThat(out.keptBytes()).isEqualTo(4);
		assertThat(out.totalBytes()).isEqualTo(12);
	}

	@Test
	void countsUnpairedSurrogateAsCesu8Width() {
		final BoundedCountingWriter out = new BoundedCountingWriter(4);
		out.write("a\uDC80b");
		out.close();
		// a (1) + unpaired low surrogate (CESU-8 width 3) = 4 kept; b lands beyond
		// the budget and is only counted.
		assertThat(out.keptText()).isEqualTo("a\uDC80");
		assertThat(out.keptBytes()).isEqualTo(4);
		assertThat(out.totalBytes()).isEqualTo(5);
	}

	@Test
	void countsMultiByteWidthsPerUtf8Table() {
		final BoundedCountingWriter out = new BoundedCountingWriter(16);
		out.write("a\u00E9\u20AC\uD83D\uDE00z");
		out.close();
		assertThat(out.totalBytes()).isEqualTo(1 + 2 + 3 + 4 + 1);
		assertThat(out.isOverBudget()).isFalse();
		assertThat(out.keptText()).isEqualTo("a\u00E9\u20AC\uD83D\uDE00z");
	}

	@Test
	void writeIntAndCharArrayOverloadsFeedTheSameCounter() throws IOException {
		final BoundedCountingWriter single = new BoundedCountingWriter(16);
		single.write('a');
		single.write("b\u00E9".toCharArray(), 0, 2);
		single.close();
		assertThat(single.totalBytes()).isEqualTo(4);
		assertThat(single.keptText()).isEqualTo("ab\u00E9");
	}

	@Test
	void boundedTextReturnsTextUnchangedWhenItFits() {
		assertThat(BoundedCountingWriter.boundedText("short", 64)).isEqualTo("short");
		assertThat(BoundedCountingWriter.boundedText(null, 64)).isNull();
	}

	@Test
	void boundedTextReturnsPrefixPlusMarkerWhenOverBudget() {
		final String bounded = BoundedCountingWriter.boundedText("m".repeat(100), 40);
		assertThat(bounded).isEqualTo("m".repeat(40) + BoundedCountingWriter.truncationMarker(40, 100));
		// The bound is byte-accurate: the kept prefix encodes to exactly maxBytes.
		assertThat(bounded.getBytes(StandardCharsets.UTF_8).length)
			.isEqualTo(40 + BoundedCountingWriter.truncationMarker(40, 100).getBytes(StandardCharsets.UTF_8).length);
	}

	@Test
	void truncationMarkerQuotesKeptAndOriginalByteCounts() {
		assertThat(BoundedCountingWriter.truncationMarker(64, 1024)).isEqualTo("…[truncated: prefix 64 of 1024 bytes]");
	}

	@Test
	void utf8ByteWidthFollowsTheStandardTable() {
		assertThat(BoundedCountingWriter.utf8ByteWidth('a')).isEqualTo(1);
		assertThat(BoundedCountingWriter.utf8ByteWidth(0xE9)).isEqualTo(2);
		assertThat(BoundedCountingWriter.utf8ByteWidth(0x20AC)).isEqualTo(3);
		assertThat(BoundedCountingWriter.utf8ByteWidth(0x1F600)).isEqualTo(4);
	}

}
