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

import ch.qos.logback.classic.spi.ClassPackagingData;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;

/**
 * Streams Logback's throwable text into the timeline byte counter without a trace-sized
 * builder or cache of rendered frames.
 *
 * @author Artem Simeshin
 */
final class BoundedThrowableText {

	private BoundedThrowableText() {
	}

	static String of(final IThrowableProxy proxy, final long maxBytes) {
		if (proxy == null) {
			return null;
		}
		final BoundedCountingWriter out = new BoundedCountingWriter(maxBytes);
		writeTrace(out, proxy, "", 0);
		out.close();
		return out.keptText()
				+ (out.isOverBudget() ? BoundedCountingWriter.truncationMarker(out.keptBytes(), out.totalBytes()) : "");
	}

	private static void writeTrace(final BoundedCountingWriter out, final IThrowableProxy initial, final String caption,
			final int indent) {
		String label = caption;
		for (IThrowableProxy proxy = initial; proxy != null; proxy = proxy.getCause()) {
			writeHeader(out, proxy, label, indent);
			writeFrames(out, proxy, indent + 1);
			writeSuppressed(out, proxy.getSuppressed(), indent + 1);
			label = "Caused by: ";
		}
	}

	private static void writeSuppressed(final BoundedCountingWriter out, final IThrowableProxy[] suppressed,
			final int indent) {
		if (suppressed != null) {
			for (final IThrowableProxy child : suppressed) {
				writeTrace(out, child, "Suppressed: ", indent);
			}
		}
	}

	private static void writeHeader(final BoundedCountingWriter out, final IThrowableProxy proxy, final String label,
			final int indent) {
		writeIndent(out, indent);
		out.write(label);
		final boolean cyclic = proxy.isCyclic();
		if (cyclic) {
			out.write("[CIRCULAR REFERENCE: ");
		}
		final String override = proxy.getOverridingMessage();
		if (override != null) {
			out.write(override);
		}
		else {
			out.write(String.valueOf(proxy.getClassName()));
			out.write(": ");
			out.write(String.valueOf(proxy.getMessage()));
		}
		if (cyclic) {
			out.write(']');
		}
		out.write(System.lineSeparator());
	}

	private static void writeFrames(final BoundedCountingWriter out, final IThrowableProxy proxy, final int indent) {
		final StackTraceElementProxy[] frames = proxy.getStackTraceElementProxyArray();
		final int common = proxy.getCommonFrames();
		for (int i = 0; i < frames.length - common; i++) {
			writeIndent(out, indent);
			out.write("at ");
			writeFrame(out, frames[i].getStackTraceElement());
			writePackaging(out, frames[i].getClassPackagingData());
			out.write(System.lineSeparator());
		}
		if (common > 0) {
			writeIndent(out, indent);
			out.write("... ");
			writeDecimal(out, common);
			out.write(" common frames omitted");
			out.write(System.lineSeparator());
		}
	}

	private static void writeFrame(final BoundedCountingWriter out, final StackTraceElement frame) {
		if (frame.getClassLoaderName() != null || frame.getModuleName() != null) {
			// The JDK owns loader/module elision for VM frames. Format just this one
			// frame,
			// without populating Logback's lazy rendered-string cache for the entire
			// stack.
			out.write(frame.toString());
			return;
		}
		out.write(frame.getClassName());
		out.write('.');
		out.write(frame.getMethodName());
		out.write('(');
		writeSource(out, frame);
		out.write(')');
	}

	private static void writeSource(final BoundedCountingWriter out, final StackTraceElement frame) {
		if (frame.isNativeMethod()) {
			out.write("Native Method");
			return;
		}
		final String fileName = frame.getFileName();
		if (fileName == null) {
			out.write("Unknown Source");
			return;
		}
		out.write(fileName);
		if (frame.getLineNumber() >= 0) {
			out.write(':');
			writeDecimal(out, frame.getLineNumber());
		}
	}

	private static void writePackaging(final BoundedCountingWriter out, final ClassPackagingData data) {
		if (data != null) {
			out.write(data.isExact() ? " [" : " ~[");
			out.write(String.valueOf(data.getCodeLocation()));
			out.write(':');
			out.write(String.valueOf(data.getVersion()));
			out.write(']');
		}
	}

	private static void writeIndent(final BoundedCountingWriter out, final int indent) {
		for (int i = 0; i < indent; i++) {
			out.write('\t');
		}
	}

	private static void writeDecimal(final BoundedCountingWriter out, final int nonnegative) {
		if (nonnegative >= 10) {
			writeDecimal(out, nonnegative / 10);
		}
		out.write('0' + nonnegative % 10);
	}

}
