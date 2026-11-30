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

package io.inspector.mcp.webflux;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit pins for {@link ReactorNettyHttpServerTuning}: the reactive inspector must boot
 * its Reactor Netty server with {@code lastFlushWhenNoRead} enabled by default (issue
 * #434: the pipelined keep-alive request can strand until the peer times out otherwise)
 * and must not override an explicit host-application value. The wiring promise is pinned
 * as well: the {@link McpInspectorWebFluxAutoConfiguration} constructor applies the same
 * default, so every deployment that boots the reactive inspector gets it without calling
 * this class directly.
 *
 * @author Artem Simeshin
 */
class ReactorNettyHttpServerTuningTests {

	@BeforeEach
	void clearProperty() {
		System.clearProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY);
	}

	@AfterEach
	void restoreDefaults() {
		System.clearProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY);
	}

	@Test
	void applySetsLastFlushWhenNoReadWhenAbsent() {
		assertThat(System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY)).isNull();

		ReactorNettyHttpServerTuning.apply();

		assertThat(System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY)).isEqualTo("true");
	}

	@Test
	void applyPreservesExplicitHostValue() {
		System.setProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY, "false");

		ReactorNettyHttpServerTuning.apply();

		assertThat(System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY))
			.isEqualTo("false");
	}

	@Test
	void applyIsIdempotentAcrossContextRefreshes() {
		ReactorNettyHttpServerTuning.apply();
		final String firstValue = System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY);

		ReactorNettyHttpServerTuning.apply();

		assertThat(System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY))
			.isEqualTo(firstValue);
	}

	@Test
	void constructorAppliesDefaultTuningWhenPropertyAbsent() {
		assertThat(System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY)).isNull();

		new McpInspectorWebFluxAutoConfiguration();

		assertThat(System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY)).isEqualTo("true");
	}

	@Test
	void constructorPreservesExplicitHostValue() {
		System.setProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY, "false");

		new McpInspectorWebFluxAutoConfiguration();

		assertThat(System.getProperty(ReactorNettyHttpServerTuning.LAST_FLUSH_WHEN_NO_READ_PROPERTY))
			.isEqualTo("false");
	}

}
