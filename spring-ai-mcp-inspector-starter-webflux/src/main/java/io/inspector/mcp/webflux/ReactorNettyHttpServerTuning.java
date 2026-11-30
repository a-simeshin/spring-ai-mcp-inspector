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

/**
 * Default tuning for the Reactor Netty HTTP server that hosts the reactive inspector,
 * including the MCP proxy.
 *
 * <p>
 * The webflux proxy answers back-to-back requests on a single keep-alive connection: the
 * browser/UI client pipelines the next request as soon as the previous response arrives,
 * while the proxy's upstream relays complete the previous {@code HttpServerOperations}
 * asynchronously on other threads. On Reactor Netty 1.3.9, when the next keep-alive
 * request arrives before the previous operations are terminated, the server buffers it
 * ("Buffering keep-alive request, previous ops not yet terminated") and dispatches it
 * only from the previous operations' terminated event. When that completion event is
 * delayed by concurrent work on the event loop, the buffered request is stranded and the
 * peer waits until its own request timeout (intermittent {@code HttpTimeoutException}
 * hangs, this project's issue #434). Upstream fixes 1.3.6 #4189 and 1.3.8 #4347/#4421
 * cover sibling branches of the same state machine, but not this one. Enabling
 * {@code reactor.netty.http.server.lastFlushWhenNoRead} makes the next request terminate
 * the stale operations inline, so the buffered-request state cannot strand.
 *
 * <p>
 * The tuning only fills the default: an explicit
 * {@code -Dreactor.netty.http.server.lastFlushWhenNoRead=...} set by the host application
 * wins.
 *
 * @author Artem Simeshin
 */
public final class ReactorNettyHttpServerTuning {

	/**
	 * Reactor Netty system property that terminates the previous server operations inline
	 * when the next keep-alive request is read.
	 */
	public static final String LAST_FLUSH_WHEN_NO_READ_PROPERTY = "reactor.netty.http.server.lastFlushWhenNoRead";

	private ReactorNettyHttpServerTuning() {
	}

	/**
	 * Applies the default server tuning, unless the host application has already set the
	 * property explicitly. Must run before the first Reactor Netty HTTP server starts on
	 * this JVM: the property is read once, when Reactor Netty initializes its HTTP server
	 * traffic handler.
	 */
	public static void apply() {
		if (System.getProperty(LAST_FLUSH_WHEN_NO_READ_PROPERTY) == null) {
			System.setProperty(LAST_FLUSH_WHEN_NO_READ_PROPERTY, "true");
		}
	}

}
