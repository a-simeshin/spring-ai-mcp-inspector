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

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.util.concurrent.TimeoutException;

import io.modelcontextprotocol.spec.McpTransportException;

/**
 * Classified outcome of a failed connection attempt to an upstream MCP server.
 *
 * <p>
 * The proxy controllers previously collapsed every connect failure into a flat message
 * and lost the cause. This record keeps the two facts the browser actually needs - a
 * machine-readable {@link Reason} and a human-readable message - and lets the HTTP layer
 * map the reason onto a status code (504 for {@link Reason#TIMEOUT}, 502 otherwise) and a
 * structured {@code MCP_CONNECT_FAILED} JSON payload.
 *
 * @author Artem Simeshin
 * @param reason the machine-readable failure category (never {@code null})
 * @param message the human-readable failure description (never {@code null})
 */
public record ProxyConnectFailure(Reason reason, String message) {

	/**
	 * Whether retrying the same request can plausibly succeed. Only an
	 * {@link Reason#INVALID_REQUEST} failure answers {@code false}: the proxy rejected
	 * the request itself (restricted header name, illegal value, unsupported
	 * transportType), so an identical retry fails identically.
	 * @return {@code true} unless the failure is an invalid request
	 */
	public boolean retryable() {
		return this.reason != Reason.INVALID_REQUEST;
	}

	/**
	 * Machine-readable failure category. Serialized verbatim as the {@code reason} field
	 * of the {@code MCP_CONNECT_FAILED} error payload.
	 */
	public enum Reason {

		/** The upstream server accepted the connection but did not answer in time. */
		TIMEOUT("timeout"),

		/** The upstream server refused the connection (nothing listens on the port). */
		CONNECTION_REFUSED("connection_refused"),

		/** The upstream host name could not be resolved. */
		DNS("dns"),

		/**
		 * The request was rejected before any network I/O (restricted custom header name,
		 * illegal header value).
		 */
		INVALID_REQUEST("invalid_request"),

		/** The upstream server responded with 404 Not Found. */
		NOT_FOUND("not_found"),

		/** Any other failure that cannot be classified. */
		UNKNOWN("unknown");

		private final String wire;

		Reason(final String wire) {
			this.wire = wire;
		}

		/**
		 * The wire representation of this reason.
		 * @return the wire representation used in the HTTP error payload
		 */
		public String wire() {
			return this.wire;
		}

	}

	/**
	 * Classifies an arbitrary connect-time exception by walking its cause chain and
	 * matching the first recognizable network failure. Never throws and never returns
	 * {@code null} - everything unrecognized maps to {@link Reason#UNKNOWN}.
	 * @param error the exception observed while connecting to the upstream (must not be
	 * {@code null})
	 * @return the classified failure with a reason-specific human-readable message
	 */
	public static ProxyConnectFailure classify(final Throwable error) {
		Throwable current = error;
		while (current != null) {
			// The DNS check MUST run before the invalid-request check:
			// java.nio.channels.UnresolvedAddressException extends
			// IllegalArgumentException, so a broader IAE match here would
			// reclassify a bare UAE as invalid_request and let a foreign IAE
			// (e.g. NumberFormatException) push its raw message to the browser.
			if (current instanceof UnknownHostException || current instanceof UnresolvedAddressException) {
				return new ProxyConnectFailure(Reason.DNS, "could not resolve the MCP server host name");
			}
			if (current instanceof InvalidProxyRequestException) {
				// Rejection issued by this proxy before any network I/O (restricted
				// custom header name, illegal value, unsupported transportType). The
				// message was built value-safe, so it can travel to the browser;
				// without this branch the controllers would collapse it into the
				// generic "failed to connect" message.
				final String message = (current.getMessage() != null) ? current.getMessage()
						: "the MCP server request was rejected: " + current.getClass().getSimpleName();
				return new ProxyConnectFailure(Reason.INVALID_REQUEST, message);
			}
			if (current instanceof ConnectException) {
				// The MCP SDK (StreamableHttpClientTransport) wraps DNS failures
				// into ConnectException before the proxy sees the cause chain.
				// The Java HTTP client surfaces unresolved hosts as
				// UnresolvedAddressException (NIO path), while classic socket
				// code surfaces them as UnknownHostException. Descend into the
				// ConnectException cause chain to check for either DNS marker;
				// only if none is found do we classify as connection refused.
				Throwable cause = current.getCause();
				while (cause != null) {
					if (cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) {
						return new ProxyConnectFailure(Reason.DNS, "could not resolve the MCP server host name");
					}
					cause = cause.getCause();
				}
				return new ProxyConnectFailure(Reason.CONNECTION_REFUSED, "connection to the MCP server was refused");
			}
			if (current instanceof SocketTimeoutException || current instanceof HttpTimeoutException
					|| current instanceof TimeoutException) {
				return new ProxyConnectFailure(Reason.TIMEOUT, "connection to the MCP server timed out");
			}
			if (current instanceof McpTransportException && current.getMessage() != null
					&& current.getMessage().contains("Server Not Found")) {
				return new ProxyConnectFailure(Reason.NOT_FOUND, "server responded with 404: check the URL");
			}
			current = current.getCause();
		}
		return new ProxyConnectFailure(Reason.UNKNOWN, "failed to connect to the MCP server");
	}

	/**
	 * Message signature the MCP Java SDK puts on the typed SSE size-cap
	 * {@code McpTransportException} (both the per-line and the accumulated-event bound
	 * name "the maximum allowed size" plus the byte count, verified against the mcp-core
	 * 2.1.0 sources on this head ({@code ResponseBodyHandlers$SseEventParser} and
	 * {@code $Utf8LineDecoder} throw the typed error) and pinned by
	 * {@code UpstreamSseSizeCapTests}).
	 */
	private static final String SSE_SIZE_CAP_SIGNATURE = "exceeds the maximum allowed size";

	/**
	 * Detects the SDK's typed SSE size-cap error (issue #426) anywhere in the cause chain
	 * and returns its verbatim message. {@link ProxyConnectFailure#classify}
	 * intentionally maps this error to {@link Reason#UNKNOWN}: the capped stream dies but
	 * the session's request/response POST path may stay alive, so the session must not be
	 * torn down - the error is surfaced on the timeline instead.
	 * @param error the exception surfaced by the session transport (may be {@code null})
	 * @return the message of the first {@code McpTransportException} carrying the size
	 * cap signature, or {@code null} when the error is not one
	 */
	public static String upstreamSseSizeCapMessage(final Throwable error) {
		Throwable current = error;
		while (current != null) {
			if (current instanceof McpTransportException && current.getMessage() != null
					&& current.getMessage().contains(SSE_SIZE_CAP_SIGNATURE)) {
				return current.getMessage();
			}
			current = current.getCause();
		}
		return null;
	}

}
