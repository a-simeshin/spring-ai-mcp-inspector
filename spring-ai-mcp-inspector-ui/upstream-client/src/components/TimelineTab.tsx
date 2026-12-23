import { TabsContent } from "@/components/ui/tabs";
import { useEffect, useState, useCallback, useRef, useMemo } from "react";
import { useKeepAlive } from "@/lib/hooks/useKeepAlive";
// [spring-ai-mcp-inspector PATCH] SEP-2322 input_required chain threading
// for the Timeline (#253): client-side grouping of the server-recorded pairs.
import {
  isInputRequiredStoredResult,
  threadInputRequiredChains,
  summarizeChain,
  ChainSourceEvent,
} from "@/lib/timelineChains";
import {
  LeakInfo,
  LeakMatchType,
  capLeakText,
  onTimelineScrollTo,
  parseLeakAnnotation,
} from "@/lib/leakAnnotations";
// [spring-ai-mcp-inspector PATCH] Common Spring AI 2.0 pitfalls hint panel
// reachable from the Timeline view (t_406cfdce).
import { SpringAiPitfallsPanel } from "./SpringAiPitfallsPanel";
// [spring-ai-mcp-inspector PATCH] Tool Health click-through filter (#370):
// narrows the rendered list to the selected tool's calls; the panel itself
// is a separate component fed by the tool-health REST endpoint.
import { filterEventsByTool } from "@/lib/toolHealth";
import { ToolHealthPanel } from "./ToolHealthPanel";
// [spring-ai-mcp-inspector PATCH] Transport-switch hint copy (issue #250):
// the timeline entry shows the same verbatim S1/S2 strings as the sidebar
// alert, plain text without a button.
import {
  CONNECT_HINT_STRONG_TEXT,
  CONNECT_HINT_WEAK_TEXT,
} from "@/lib/connectionErrors";

// [spring-ai-mcp-inspector PATCH] New TimelineTab — MCP event timeline panel (#112).
// [spring-ai-mcp-inspector PATCH] Protocol-version negotiation badge on initialize
// response rows (#129, #130). Renders _protocolNegotiation enrichment from
// McpTrafficRecorder as a severity-colored badge and expanded detail block.
// [spring-ai-mcp-inspector PATCH] Error highlighting for CallToolResult frames
// with isError=true (#184). Renders the row with a distinct error color, a
// "tool error" badge, and the server error text in the tooltip and expanded row.
// [spring-ai-mcp-inspector PATCH] Exception-leak badge on error tool-result
// rows (#251). Renders the _leak enrichment from ExceptionLeakDetector next to
// the tool-error badge with three visually distinct styles (EXACT / NORMALIZED /
// PARTIAL); the badge jumps to the correlated APP_LOG row in this timeline.

type TimelineEventType =
  | "MCP_JSONRPC_REQUEST"
  | "MCP_JSONRPC_RESPONSE"
  | "MCP_JSONRPC_NOTIFICATION"
  | "MCP_STREAM_EVENT"
  // [spring-ai-mcp-inspector PATCH] Failed connect attempts recorded by the
  // proxy connect-failure path (issue #250); mirrors
  // io.inspector.mcp.core.timeline.TimelineEventType.MCP_CONNECT_FAILED.
  | "MCP_CONNECT_FAILED"
  // [spring-ai-mcp-inspector PATCH] Terminal upstream transport errors
  // recorded by the proxy on a live session (issue #426); mirrors
  // io.inspector.mcp.core.timeline.TimelineEventType.MCP_SESSION_ERROR.
  | "MCP_SESSION_ERROR"
  | "APP_LOG"
  | "KEEP_ALIVE";

// Mirrors io.inspector.mcp.core.timeline.TimelineEvent as serialized by the REST
// API: flat metadata plus the raw JSON-RPC frame (MCP events) or a log-fields
// object (APP_LOG events) under `payload`.
interface TimelineEvent {
  id: string;
  correlationId: string | null;
  sessionId: string | null;
  type: TimelineEventType;
  timestamp: string;
  payload: Record<string, unknown> | null;
  // [spring-ai-mcp-inspector PATCH] Stored-body cap metadata (#326): true on
  // events whose recorded frame exceeded inspector.timeline.max-body-bytes;
  // absent or null on legacy and untruncated events.
  truncated?: boolean | null;
  originalBodyBytes?: number | null;
}

// Shape of the _protocolNegotiation enrichment attached by McpTrafficRecorder.
// Mirrors io.inspector.mcp.core.protocol.ProtocolRevision.CompatibilityResult.
interface ProtocolNegotiation {
  requested: string;
  negotiated: string;
  severity: "OK" | "DOWNGRADE" | "INCOMPATIBLE" | "UNKNOWN";
  affectedMethods: string[];
  summary: string;
}

const EVENT_COLORS: Record<TimelineEventType, string> = {
  MCP_JSONRPC_REQUEST: "text-blue-400 border-l-blue-500",
  MCP_JSONRPC_RESPONSE: "text-green-400 border-l-green-500",
  MCP_JSONRPC_NOTIFICATION: "text-yellow-400 border-l-yellow-500",
  MCP_STREAM_EVENT: "text-purple-400 border-l-purple-500",
  // [spring-ai-mcp-inspector PATCH] Amber for connect failures (issue #250):
  // distinct from request blue / response green / notification yellow.
  MCP_CONNECT_FAILED: "text-amber-400 border-l-amber-500",
  // [spring-ai-mcp-inspector PATCH] Red for session errors (issue #426):
  // the same red family as tool errors; the typed message lives in the title.
  MCP_SESSION_ERROR: "text-red-400 border-l-red-500",
  APP_LOG: "text-gray-400 border-l-gray-500",
  KEEP_ALIVE: "text-cyan-400 border-l-cyan-500",
};

const EVENT_BG: Record<TimelineEventType, string> = {
  MCP_JSONRPC_REQUEST: "bg-blue-950/30",
  MCP_JSONRPC_RESPONSE: "bg-green-950/30",
  MCP_JSONRPC_NOTIFICATION: "bg-yellow-950/30",
  MCP_STREAM_EVENT: "bg-purple-950/30",
  // [spring-ai-mcp-inspector PATCH] Amber for connect failures (issue #250).
  MCP_CONNECT_FAILED: "bg-amber-950/30",
  // [spring-ai-mcp-inspector PATCH] Red for session errors (issue #426).
  MCP_SESSION_ERROR: "bg-red-950/30",
  APP_LOG: "bg-gray-950/30",
  KEEP_ALIVE: "bg-cyan-950/30",
};

// Error colors for CallToolResult frames with isError=true (#184).
const ERROR_COLOR = "text-red-400 border-l-red-500";
const ERROR_BG = "bg-red-950/30";

// Badge color per severity, per the decision record (t_9315a78c).
const SEVERITY_BADGE: Record<ProtocolNegotiation["severity"], { text: string; color: string }> = {
  OK: { text: "", color: "bg-gray-700 text-gray-300" },
  DOWNGRADE: { text: "v (downgrade)", color: "bg-amber-800 text-amber-200" },
  INCOMPATIBLE: { text: "! (incompatible)", color: "bg-red-800 text-red-200" },
  UNKNOWN: { text: "? (unknown)", color: "bg-gray-700 text-gray-400 border border-gray-500" },
};

// [spring-ai-mcp-inspector PATCH] Leak badge style per match tier (#251): the
// three tiers must stay visually distinct at a glance (U2): EXACT is solid red
// (the strongest claim), NORMALIZED is solid amber, PARTIAL is dashed gray.
const LEAK_BADGE: Record<LeakMatchType, { text: string; color: string }> = {
  EXACT: { text: "leak: exact", color: "bg-red-950 text-red-300 border border-red-500" },
  NORMALIZED: { text: "leak: normalized", color: "bg-amber-950 text-amber-300 border border-amber-500" },
  PARTIAL: { text: "leak: partial", color: "bg-gray-800 text-gray-300 border border-dashed border-gray-500" },
};

function formatTimestamp(ts: string): string {
  const d = new Date(ts);
  return d.toLocaleTimeString("en-US", { hour12: false }) + "." + String(d.getMilliseconds()).padStart(3, "0");
}

// Extracts the _protocolNegotiation enrichment from a response payload, if present.
function protocolNegotiationOf(payload: Record<string, unknown>): ProtocolNegotiation | null {
  const raw = payload["_protocolNegotiation"];
  if (!raw || typeof raw !== "object") return null;
  const obj = raw as Record<string, unknown>;
  const severity = obj["severity"];
  if (typeof severity !== "string") return null;
  const requested = obj["requested"];
  const negotiated = obj["negotiated"];
  const summary = obj["summary"];
  if (typeof requested !== "string" || typeof negotiated !== "string" || typeof summary !== "string") {
    return null;
  }
  const affectedMethods = Array.isArray(obj["affectedMethods"])
    ? (obj["affectedMethods"] as unknown[]).filter((m): m is string => typeof m === "string")
    : [];
  return {
    requested,
    negotiated,
    severity: severity as ProtocolNegotiation["severity"],
    affectedMethods,
    summary,
  };
}

// [spring-ai-mcp-inspector PATCH] SEP-2322: detects an input_required
// CallToolResult frame (result.resultType === "input_required" with at least
// one of inputRequests / requestState), reusing the client layer's detector.
// Stored Timeline frames additionally accept the stored-body cap's null
// requestState sentinel (#326); the live validator keeps rejecting it.
function isInputRequiredFrame(payload: Record<string, unknown>): boolean {
  return isInputRequiredStoredResult(payload["result"]);
}

// Detects whether a JSON-RPC response payload is a CallToolResult with isError=true.
// The shape is { jsonrpc, id, result: { content: [...], isError: true } }.
function isCallToolError(payload: Record<string, unknown>): boolean {
  const result = payload["result"];
  if (!result || typeof result !== "object") return false;
  const obj = result as Record<string, unknown>;
  return obj["isError"] === true;
}

// Extracts the first text content block from a CallToolResult error payload,
// for use as the badge tooltip.
function errorTextOf(payload: Record<string, unknown>): string | null {
  const result = payload["result"];
  if (!result || typeof result !== "object") return null;
  const obj = result as Record<string, unknown>;
  const content = obj["content"];
  if (!Array.isArray(content)) return null;
  for (const block of content) {
    if (block && typeof block === "object") {
      const b = block as Record<string, unknown>;
      if (b["type"] === "text" && typeof b["text"] === "string") {
        return b["text"];
      }
    }
  }
  return null;
}

// [spring-ai-mcp-inspector PATCH] Stored-body cap (#326): resolve what the
// recorder kept for a truncated event. The preview text is the bodyPreview
// member on object frames, or the whole (string) payload for frames that
// were not JSON objects. Only the terminal marker the recorder appends at
// the very end of the preview (…[truncated: prefix X of N bytes]) carries
// the kept prefix length: a frame body may quote marker-like text, and that
// quoted text must not change the badge numbers. The UTF-8 byte length of
// the stored text stays the defensive fallback when the terminal marker is
// absent.
const TRUNCATION_MARKER_RE = /…\[truncated: prefix (\d+) of (\d+) bytes\]$/;

function truncatedPreviewOf(event: TimelineEvent): {
  text: string;
  prefixBytes: number;
  originalBytes: number | null;
} | null {
  if (event.truncated !== true) return null;
  const raw: unknown = event.payload;
  let text: string | null = null;
  if (typeof raw === "string") {
    text = raw;
  } else if (
    raw !== null &&
    typeof raw === "object" &&
    typeof (raw as Record<string, unknown>)["bodyPreview"] === "string"
  ) {
    text = (raw as Record<string, unknown>)["bodyPreview"] as string;
  }
  if (text === null) return null;
  const marker = TRUNCATION_MARKER_RE.exec(text);
  const prefixBytes = marker
    ? Number(marker[1])
    : new TextEncoder().encode(text).length;
  const originalBytes =
    typeof event.originalBodyBytes === "number"
      ? event.originalBodyBytes
      : marker
        ? Number(marker[2])
        : null;
  return { text, prefixBytes, originalBytes };
}

// [spring-ai-mcp-inspector PATCH] Timeline byte-cap parity (issue #472): the
// server bounds every stored timeline member, but an APP_LOG row label and the
// plain JSON view used to render unbounded client-held text verbatim. Clamp
// rendered strings to the recorder's preview budget (the timeline
// max-body-bytes default, 64 KiB) on a UTF-8 character boundary, before render
// and before any clipboard copy, with the same truncation marker the recorder
// writes into bodyPreview.
const TIMELINE_RENDER_MAX_BYTES = 65536;

function clampTimelineText(
  text: string,
  maxBytes: number = TIMELINE_RENDER_MAX_BYTES,
): string {
  let total = 0;
  let kept = 0;
  let end = 0;
  for (let i = 0; i < text.length; ) {
    const codePoint = text.codePointAt(i) ?? 0;
    const width =
      codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
    total += width;
    if (total <= maxBytes) {
      kept = total;
      end = i + (codePoint > 0xffff ? 2 : 1);
    }
    i += codePoint > 0xffff ? 2 : 1;
  }
  if (end === text.length) {
    return text;
  }
  return `${text.slice(0, end)}…[truncated: prefix ${kept} of ${total} bytes]`;
}

// [spring-ai-mcp-inspector PATCH] Timeline byte-cap parity (issue #472): the
// plain JSON view clamps APP_LOG message/throwable members and bare string
// payloads (a truncated non-object frame degrades to a preview string) before
// render and before any clipboard copy. Everything else was already capped by
// the recorder path on the server.
function timelinePayloadText(payload: Record<string, unknown>): string {
  const value = payload as unknown;
  if (typeof value === "string") {
    return clampTimelineText(value);
  }
  const message = payload["message"];
  const throwable = payload["throwable"];
  if (typeof message !== "string" && typeof throwable !== "string") {
    return JSON.stringify(payload, null, 2);
  }
  const clamped: Record<string, unknown> = { ...payload };
  if (typeof message === "string") {
    clamped["message"] = clampTimelineText(message);
  }
  if (typeof throwable === "string") {
    clamped["throwable"] = clampTimelineText(throwable);
  }
  return JSON.stringify(clamped, null, 2);
}

function ProtocolBadge({ negotiation }: { negotiation: ProtocolNegotiation }) {
  const badge = SEVERITY_BADGE[negotiation.severity] ?? SEVERITY_BADGE.OK;
  const label = badge.text ? `protocol: ${negotiation.negotiated} ${badge.text}` : `protocol: ${negotiation.negotiated}`;
  return (
    <span className={`shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono ${badge.color}`}>
      {label}
    </span>
  );
}

function ProtocolNegotiationBlock({ negotiation }: { negotiation: ProtocolNegotiation }) {
  // Silent-positive: OK severity does not render the expanded block.
  if (negotiation.severity === "OK") return null;
  return (
    <div className="mt-1 p-2 border border-gray-700 rounded text-[11px] bg-gray-900/50">
      <div className="font-semibold text-gray-300 mb-1">Protocol negotiation:</div>
      <div className="font-mono text-gray-400">
        <div>requested: {negotiation.requested} (client)</div>
        <div>negotiated: {negotiation.negotiated} (server)</div>
        <div>severity: {negotiation.severity}</div>
        {negotiation.affectedMethods.length > 0 && (
          <div>affected: {negotiation.affectedMethods.join(", ")}</div>
        )}
        <div className="mt-1 text-gray-500">{negotiation.summary}</div>
        <div className="mt-1">
          <a
            href="https://github.com/a-simeshin/spring-ai-mcp-inspector/issues/129"
            target="_blank"
            rel="noopener noreferrer"
            className="text-blue-400 hover:text-blue-300 underline"
            onClick={(e) => e.stopPropagation()}
          >
            See compatibility matrix: issue #129
          </a>
        </div>
      </div>
    </div>
  );
}

// [spring-ai-mcp-inspector PATCH] Expanded error detail for CallToolResult
// isError=true rows (#184): the server-side error message rendered prominently
// above the raw JSON dump, so the validator text is visible without hovering.
function ToolErrorBlock({ text }: { text: string | null }) {
  return (
    <div className="mb-1 p-2 border border-red-800 rounded bg-red-950/40 text-red-300">
      <div className="font-semibold text-red-200 mb-1">Tool error:</div>
      <div data-testid="timeline-tool-error-message">
        {text ?? "CallToolResult returned isError=true"}
      </div>
    </div>
  );
}

// [spring-ai-mcp-inspector PATCH] Leak badge on error tool-result rows (#251):
// clickable, jumps to the correlated APP_LOG row. The tooltip carries the tier
// and the log message, capped at 200 chars so long payloads never bloat it.
function LeakBadge({ leak, onJumpToLog }: { leak: LeakInfo; onJumpToLog: (eventId: string) => void }) {
  const badge = LEAK_BADGE[leak.matchType] ?? LEAK_BADGE.PARTIAL;
  const title = capLeakText(
    `Error text leaked a logged exception (match: ${leak.matchType.toLowerCase()}${leak.verbatim ? ", verbatim" : ""}). ` +
      `Click to jump to the log entry. ${leak.logMessage}`,
  );
  return (
    <button
      type="button"
      data-testid={`timeline-leak-badge-${leak.matchType.toLowerCase()}`}
      className={`shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono cursor-pointer ${badge.color}`}
      title={title}
      onClick={(e) => {
        // The row toggles its expanded state on click; the badge click is a jump.
        e.stopPropagation();
        onJumpToLog(leak.logEventId);
      }}
    >
      {badge.text}
    </button>
  );
}

// [spring-ai-mcp-inspector PATCH] Expanded leak detail (#251): the matched log
// metadata above the raw JSON dump. The log message is line-clamped and the
// block never renders raw stack traces (only the engine-capped first line).
function LeakDetailBlock({ leak, onJumpToLog }: { leak: LeakInfo; onJumpToLog: (eventId: string) => void }) {
  return (
    <div className="mb-1 p-2 border border-amber-700 rounded bg-amber-950/40 text-amber-200">
      <div className="font-semibold text-amber-100 mb-1">
        Exception leak (match: {leak.matchType.toLowerCase()}
        {leak.verbatim ? ", verbatim" : ""}):
      </div>
      <div className="font-mono text-amber-200/90">
        <div>logged at: {leak.logTimestamp}</div>
        {leak.logThrowableClass && <div>exception: {leak.logThrowableClass}</div>}
        <div
          data-testid="timeline-leak-log-message"
          className="whitespace-pre-wrap break-words line-clamp-2"
          title={capLeakText(leak.logMessage)}
        >
          {leak.logMessage}
        </div>
        {leak.droppedCandidates > 0 && (
          <div className="opacity-70">
            +{leak.droppedCandidates} more matching log{" "}
            {leak.droppedCandidates === 1 ? "entry" : "entries"} in the window
          </div>
        )}
        <div className="mt-1">
          <button
            type="button"
            data-testid="timeline-leak-jump-link"
            className="underline text-amber-300 cursor-pointer"
            onClick={(e) => {
              e.stopPropagation();
              onJumpToLog(leak.logEventId);
            }}
          >
            Jump to log entry
          </button>
        </div>
      </div>
    </div>
  );
}

// [spring-ai-mcp-inspector PATCH] Truncated-body badge (#326): the chip next
// to the event type marking a frame whose stored body was capped; the
// tooltip carries the original byte size and the kept prefix length.
function TruncatedBadge({
  prefixBytes,
  originalBytes,
  testId,
}: {
  prefixBytes: number;
  originalBytes: number | null;
  testId?: string;
}) {
  const title =
    originalBytes != null
      ? `original size: ${originalBytes} bytes, showing first ${prefixBytes}`
      : `original size: unknown, showing first ${prefixBytes} bytes`;
  return (
    <span
      data-testid={testId ?? "timeline-truncated-badge"}
      className="shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono bg-orange-800 text-orange-200"
      title={title}
    >
      truncated
    </span>
  );
}

// [spring-ai-mcp-inspector PATCH] Truncated body viewer (#326): the stored
// body of a capped frame is a bare prefix plus the truncation marker, not
// valid JSON, so it renders as plain text (never parsed or pretty-printed)
// with a copy button that copies exactly the stored prefix. The text wraps
// (break-all) inside the already height-bounded detail area, so a full
// 64 KiB prefix cannot blow the row layout.
function TruncatedBodyBlock({
  text,
  prefixBytes,
  originalBytes,
}: {
  text: string;
  prefixBytes: number;
  originalBytes: number | null;
}) {
  const [copied, setCopied] = useState(false);
  return (
    <div className="mb-1" data-testid="timeline-truncated-body">
      <div className="flex items-center gap-2 whitespace-normal">
        <span className="font-semibold text-orange-300">
          Truncated body
          {originalBytes != null
            ? ` (original ${originalBytes} bytes, showing first ${prefixBytes})`
            : ` (showing first ${prefixBytes} bytes)`}
          :
        </span>
        <button
          type="button"
          data-testid="timeline-truncated-copy"
          className="px-1.5 py-0.5 rounded text-[10px] font-mono cursor-pointer bg-gray-700 text-gray-200 hover:bg-gray-600"
          onClick={(e) => {
            e.stopPropagation();
            // navigator.clipboard.writeText resolves asynchronously: the
            // copied state is set only after the promise resolves, and a
            // rejected write (permission denied) must not report success.
            navigator.clipboard
              .writeText(text)
              .then(() => setCopied(true))
              .catch(() => setCopied(false));
          }}
        >
          {copied ? "copied" : "copy"}
        </button>
      </div>
      <div
        data-testid="timeline-truncated-body-text"
        className="whitespace-pre-wrap break-all border border-gray-700 rounded p-2 bg-gray-950/60 text-gray-300"
      >
        {text}
      </div>
    </div>
  );
}

function TimelineEventRow({
  event,
  onJumpToLog,
  rowRef,
}: {
  event: TimelineEvent;
  onJumpToLog: (eventId: string) => void;
  rowRef?: (el: HTMLDivElement | null) => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const type = event.type;
  const payload = event.payload ?? {};

  // [spring-ai-mcp-inspector PATCH] Protocol negotiation badge on initialize response rows.
  const negotiation = type === "MCP_JSONRPC_RESPONSE" ? protocolNegotiationOf(payload) : null;

  // [spring-ai-mcp-inspector PATCH] Error highlighting for CallToolResult isError=true (#184).
  const isError = type === "MCP_JSONRPC_RESPONSE" && isCallToolError(payload);
  const errorText = isError ? errorTextOf(payload) : null;

  // [spring-ai-mcp-inspector PATCH] SEP-2322: input_required badge (#253).
  const needsInput =
    type === "MCP_JSONRPC_RESPONSE" && isInputRequiredFrame(payload);
  // [spring-ai-mcp-inspector PATCH] Exception-leak annotation on error tool
  // results (#251): parsed defensively, so a malformed node renders as absent.
  const leak = isError ? parseLeakAnnotation(payload) : null;

  // [spring-ai-mcp-inspector PATCH] Stored-body cap (#326): a truncated
  // frame renders the truncation badge and the raw stored prefix (never
  // re-parsed as JSON) in the expanded row.
  const truncatedInfo = truncatedPreviewOf(event);

  // [spring-ai-mcp-inspector PATCH] Client-traffic provenance (#120): frames
  // captured from the configured MCP clients carry side=client, the client
  // name and the direction (from the client's perspective), so the inspector
  // can tell client traffic apart from proxied server traffic.
  const clientSide = payload["side"] === "client";
  const clientName =
    typeof payload["clientName"] === "string" ? payload["clientName"] : null;
  const direction =
    payload["direction"] === "in" || payload["direction"] === "out"
      ? payload["direction"]
      : null;

  // [spring-ai-mcp-inspector PATCH] Connect-failure rows (issue #250): the
  // collapsed title carries "MCP connect failed" with the classified reason
  // and, when a hint kind is present, the verbatim S1/S2 hint text (plain
  // text, no button). The payload fields come from
  // McpTrafficRecorder.recordConnectFailed.
  const connectFailedTitle =
    type === "MCP_CONNECT_FAILED"
      ? `MCP connect failed${
          typeof payload["reason"] === "string"
            ? ` (${payload["reason"]})`
            : ""
        }`
      : null;
  const connectFailedHintText =
    type === "MCP_CONNECT_FAILED"
      ? payload["hintKind"] === "sse_only"
        ? CONNECT_HINT_STRONG_TEXT
        : payload["hintKind"] === "maybe_sse"
          ? CONNECT_HINT_WEAK_TEXT
          : null
      : null;

  // [spring-ai-mcp-inspector PATCH] Session-error rows (issue #426): the
  // collapsed title carries "Upstream error" with the verbatim typed SDK
  // message. The payload fields come from
  // McpTrafficRecorder.recordSessionError.
  const sessionErrorTitle =
    type === "MCP_SESSION_ERROR"
      ? `Upstream error${
          typeof payload["message"] === "string" ? ` (${payload["message"]})` : ""
        }`
      : null;

  // [spring-ai-mcp-inspector PATCH] Session-error rows (issue #426 rework):
  // collapsed narrow (<768px) viewports cannot paint the full verbatim
  // title (the truncated flex child gets no usable width next to the fixed
  // timestamp and type cells), so they carry a short size-limit summary
  // parsed from the message; the verbatim text stays in the title attribute
  // and in the expanded block.
  const sessionErrorSummary =
    type === "MCP_SESSION_ERROR"
      ? (() => {
          const message =
            typeof payload["message"] === "string" ? payload["message"] : "";
          const bytes = message.match(/size of (\d+) bytes/);
          if (!bytes) {
            return "Session error";
          }
          const value = Number(bytes[1]);
          const mib = 1024 * 1024;
          const size =
            value >= mib && value % mib === 0
              ? `${value / mib} MiB`
              : `${value} bytes`;
          return `SSE ${size} cap hit`;
        })()
      : null;

  const colorClass = isError ? ERROR_COLOR : (EVENT_COLORS[type] || "text-gray-400");
  const bgClass = isError ? ERROR_BG : (EVENT_BG[type] || "bg-gray-950/30");

  const typeLabel = (type || "").replace("MCP_", "").replace("_", " ");
  // [spring-ai-mcp-inspector PATCH] byte-cap parity (#472): the APP_LOG
  // message is clamped before it reaches the row label (and any copy path).
  const label =
    (typeof payload.method === "string" && payload.method) ||
    (typeof payload.message === "string" && clampTimelineText(payload.message)) ||
    (typeof payload.logLevel === "string" && payload.logLevel) ||
    typeLabel;

  return (
    <div
      ref={rowRef}
      /* [spring-ai-mcp-inspector PATCH] demo E2E contract (#378): timeline-row anchor, was ancestor::div[contains(@class,'border-l-2')]. */
      data-testid="timeline-row"
      className={`border-l-2 pl-3 py-1.5 mb-1 rounded-r cursor-pointer hover:opacity-80 ${bgClass} ${colorClass}`}
      onClick={() => setExpanded(!expanded)}
    >
      <div className="flex items-center gap-2 text-xs">
        {/* [spring-ai-mcp-inspector PATCH] Row layout contract (issue #295): the
            timestamp renders HH:MM:SS.mmm and the type label renders up to
            JSONRPC NOTIFICATION; the old fixed w-14/w-20 cells were narrower
            than their content, so the timestamp painted over the type column and
            the label wrapped onto two lines. whitespace-nowrap plus enough width
            keeps both texts inside their cells; the demo E2E measures the painted
            text boxes (InspectorUiIT TimelineRowLayout, issue #295). */}
        <span
          data-testid="timeline-row-timestamp"
          className="font-mono opacity-70 shrink-0 w-24 whitespace-nowrap"
        >
          {formatTimestamp(event.timestamp)}
        </span>
        <span data-testid="timeline-row-type" className="font-semibold shrink-0 w-36 whitespace-nowrap">
          {typeLabel}
        </span>
        {/* [spring-ai-mcp-inspector PATCH] Connect-failure rows (issue #250):
            specialized collapsed title with the reason and hint text; other
            types keep the generic label. */}
        {connectFailedTitle ? (
          <span
            className="truncate min-w-0 flex-1"
            title={connectFailedHintText ?? connectFailedTitle}
          >
            {connectFailedTitle}
            {connectFailedHintText ? `. ${connectFailedHintText}` : ""}
          </span>
        ) : sessionErrorTitle ? (
          /* [spring-ai-mcp-inspector PATCH] Session-error collapsed title
              (issue #426 rework): desktop (>=768px) keeps the full verbatim
              message; below the md breakpoint the truncated flex child gets
              no usable width next to the fixed timestamp and type cells, so
              the summary moves to its own full-width line rendered after the
              title row. */
          <span
            data-testid="timeline-session-error-title-full"
            className="hidden md:inline truncate min-w-0 flex-1"
            title={sessionErrorTitle}
          >
            {sessionErrorTitle}
          </span>
        ) : (
          <span className="truncate min-w-0 flex-1">{label}</span>
        )}
        {/* [spring-ai-mcp-inspector PATCH] Client-traffic badge (#120):
            provenance of side=client frames, with the client name and the
            direction arrow (out = client sent it, in = client received it). */}
        {clientSide && (
          <span
            data-testid="timeline-side-badge"
            className="shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono bg-sky-800 text-sky-200"
            title={`Client-side MCP traffic (side=client)${
              clientName ? `, client: ${clientName}` : ""
            }${direction ? `, direction: ${direction}` : ""}`}
          >
            client{clientName ? `: ${clientName}` : ""}
            {direction ? (direction === "out" ? " →" : " ←") : ""}
          </span>
        )}
        {negotiation && <ProtocolBadge negotiation={negotiation} />}
        {isError && (
          <span
            data-testid="timeline-tool-error-badge"
            className="shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono bg-red-800 text-red-200"
            title={errorText ?? "CallToolResult returned isError=true"}
          >
            tool error
          </span>
        )}
        {/* [spring-ai-mcp-inspector PATCH] SEP-2322: input_required frames are
            actionable in the Input Required tab, so say so instead of looking
            like a truncated dead end. */}
        {needsInput && (
          <span
            data-testid="timeline-input-required-badge"
            className="shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono bg-amber-800 text-amber-200"
          >
            input required
          </span>
        )}
        {leak && <LeakBadge leak={leak} onJumpToLog={onJumpToLog} />}
        {/* [spring-ai-mcp-inspector PATCH] Truncated-body badge (#326): the
            inline chip renders from the md breakpoint up; below md the
            collapsed header has no usable width next to the fixed timestamp
            and type cells and the chip crops entirely, so it moves to its
            own line (see the narrow rendering after the header row). */}
        {truncatedInfo && (
          <span className="hidden md:inline">
            <TruncatedBadge
              prefixBytes={truncatedInfo.prefixBytes}
              originalBytes={truncatedInfo.originalBytes}
            />
          </span>
        )}
        {event.correlationId && (
          <span className="opacity-50 ml-auto shrink-0 font-mono text-[10px]">
            {event.correlationId.substring(0, 8)}
          </span>
        )}
      </div>
      {/* [spring-ai-mcp-inspector PATCH] Session-error narrow summary line
          (issue #426 rework): below the md breakpoint the collapsed row
          renders the short size-limit summary as its own full-width line
          (visible even at 375px, where the inline title has no usable
          width); the expanded row replaces it with the full verbatim
          message block. */}
      {sessionErrorSummary && !expanded && (
        <div
          data-testid="timeline-session-error-summary"
          className="md:hidden mt-1 text-[11px] font-mono opacity-90 break-words"
        >
          {sessionErrorSummary}
        </div>
      )}
      {/* [spring-ai-mcp-inspector PATCH] Truncation badge on narrow viewports
          (#326): below the md breakpoint the collapsed row renders the chip
          as its own full-width line, mirroring the session-error summary
          treatment; the expanded row replaces it with the stored-body block,
          which carries the same sizes in its heading. */}
      {truncatedInfo && !expanded && (
        <div className="md:hidden mt-1">
          <TruncatedBadge
            prefixBytes={truncatedInfo.prefixBytes}
            originalBytes={truncatedInfo.originalBytes}
            testId="timeline-truncated-badge-narrow"
          />
        </div>
      )}
      {expanded ? (
        <div className="mt-1 text-[11px] font-mono opacity-80 overflow-x-auto whitespace-pre-wrap max-h-40 overflow-y-auto">
          {negotiation && <ProtocolNegotiationBlock negotiation={negotiation} />}
          {isError && <ToolErrorBlock text={errorText} />}
          {leak && <LeakDetailBlock leak={leak} onJumpToLog={onJumpToLog} />}
          {/* [spring-ai-mcp-inspector PATCH] Connect-failure rows (issue #250):
              the hint as a readable paragraph, then the raw payload. */}
          {connectFailedTitle && (
            <div className="mb-1 whitespace-normal">
              {connectFailedTitle}
              {connectFailedHintText ? `. ${connectFailedHintText}` : ""}
            </div>
          )}
          {sessionErrorTitle && (
            <div className="mb-1 whitespace-normal">{sessionErrorTitle}</div>
          )}
          {truncatedInfo ? (
            <TruncatedBodyBlock
              text={truncatedInfo.text}
              prefixBytes={truncatedInfo.prefixBytes}
              originalBytes={truncatedInfo.originalBytes}
            />
          ) : Object.keys(payload).length > 0 ? (
            <div className="mb-1">{timelinePayloadText(payload)}</div>
          ) : (
            <div className="opacity-50">no payload</div>
          )}
        </div>
      ) : null}
    </div>
  );
}

// [spring-ai-mcp-inspector PATCH] SEP-2322 (#253): one input_required
// round-trip rendered as a single collapsed chain: the original tools/call,
// every input_required result, every re-send, and the final result share one
// chain id (see lib/timelineChains) and render as one expandable row instead
// of scattered dead-end frames. Members render chronologically (the API list
// itself is newest-first).
function ChainGroup({
  chainId,
  events,
  onJumpToLog,
}: {
  chainId: string;
  events: TimelineEvent[];
  onJumpToLog: (eventId: string) => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const summary = summarizeChain(events);
  const stateStyle =
    summary.state === "completed"
      ? "bg-green-800 text-green-200"
      : summary.state === "error"
        ? "bg-red-800 text-red-200"
        : "bg-amber-800 text-amber-200";
  return (
    <div
      data-testid="timeline-chain"
      className="border border-gray-700 rounded-r border-l-2 border-l-purple-500 pl-3 py-1.5 mb-1 bg-purple-950/30 text-purple-400"
    >
      <div
        data-testid="timeline-chain-header"
        className="flex items-center gap-2 text-xs cursor-pointer hover:opacity-80"
        onClick={() => setExpanded(!expanded)}
      >
        <span className="font-semibold shrink-0">
          tools/call chain{summary.toolName ? `: ${summary.toolName}` : ""}
        </span>
        <span
          data-testid="timeline-chain-rounds"
          className="shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono bg-gray-700 text-gray-300"
        >
          {summary.rounds} round{summary.rounds !== 1 ? "s" : ""}
        </span>
        <span
          data-testid="timeline-chain-state"
          className={`shrink-0 px-1.5 py-0.5 rounded text-[10px] font-mono ${stateStyle}`}
        >
          {summary.state === "awaiting-input"
            ? "awaiting input"
            : summary.state === "error"
              ? "error"
              : "final result"}
        </span>
        <span className="opacity-50 ml-auto shrink-0 font-mono text-[10px]">
          {chainId.substring(0, 8)}
        </span>
        <span className="shrink-0 text-[10px]">{expanded ? "▾" : "▸"}</span>
      </div>
      {expanded ? (
        <div className="mt-1 ml-2 border-l border-gray-700 pl-2">
          {[...events]
            .reverse()
            .map((event) => (
              <TimelineEventRow
                key={event.id}
                event={event}
                onJumpToLog={onJumpToLog}
              />
            ))}
        </div>
      ) : null}
    </div>
  );
}

// [spring-ai-mcp-inspector PATCH] Side of a timeline event (#120): frames
// captured from the configured MCP clients carry side=client; everything
// else is server-side traffic seen by the proxied server connection.
function sideOf(event: TimelineEvent): "client" | "server" {
  return event.payload?.["side"] === "client" ? "client" : "server";
}

// [spring-ai-mcp-inspector PATCH] TimelineTab — scrollable timeline of MCP events.
// [spring-ai-mcp-inspector PATCH] Keep-alive pings rendered as KEEP_ALIVE events (#235).
const TimelineTab = ({ sessionId }: { sessionId?: string | null }) => {
  const [events, setEvents] = useState<TimelineEvent[]>([]);
  const [fetchError, setFetchError] = useState<string | null>(null);
  const [autoRefresh, setAutoRefresh] = useState(true);
  // [spring-ai-mcp-inspector PATCH] Side filter (#120): which half of the
  // traffic the log shows; purely client-side, the server exposes no filter
  // parameter for it.
  const [sideFilter, setSideFilter] = useState<"all" | "client" | "server">("all");
  // [spring-ai-mcp-inspector PATCH] Tool Health click-through (#370): the
  // selected tool name narrows the list to that tool's calls; null = no
  // filter. Purely client-side over the loaded window, like the side filter.
  const [toolFilter, setToolFilter] = useState<string | null>(null);
  const pollingRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const keepAlive = useKeepAlive(sessionId ?? null);

  // [spring-ai-mcp-inspector PATCH] Side filter chips (#120): options derive
  // from the UNFILTERED event set (#142 lesson 4), so selecting a side never
  // removes the other side's chip from the bar.
  const availableSides = useMemo(() => {
    const sides = new Set<"client" | "server">();
    for (const event of events) {
      sides.add(sideOf(event));
    }
    return sides;
  }, [events]);

  // [spring-ai-mcp-inspector PATCH] Exception-leak jump (#251): row refs by
  // event id so a badge click (this tab) or a Tool Result pane link (other tab,
  // delivered through the leakAnnotations broker) can scroll the correlated
  // APP_LOG row into view. A jump that arrives before the row is rendered is
  // retried on every fetched page, then silently dropped when evicted.
  const rowRefs = useRef(new Map<string, HTMLDivElement>());
  const pendingJumpRef = useRef<string | null>(null);

  const registerRow = useCallback((id: string, el: HTMLDivElement | null) => {
    if (el) {
      rowRefs.current.set(id, el);
    } else {
      rowRefs.current.delete(id);
    }
  }, []);

  const scrollToEvent = useCallback((eventId: string) => {
    const el = rowRefs.current.get(eventId);
    if (el) {
      el.scrollIntoView({ behavior: "smooth", block: "center" });
      pendingJumpRef.current = null;
    } else {
      pendingJumpRef.current = eventId;
    }
  }, []);

  useEffect(() => onTimelineScrollTo(scrollToEvent), [scrollToEvent]);

  useEffect(() => {
    if (pendingJumpRef.current !== null && events.length > 0) {
      scrollToEvent(pendingJumpRef.current);
    }
  }, [events, scrollToEvent]);

  // [spring-ai-mcp-inspector PATCH] Timeline auth header (#316): a non-OK
  // timeline poll must not silently render an empty log; it surfaces an
  // explicit error banner, while a 200 with no events keeps the regular
  // empty state. The raw X-MCP-Inspector-Auth header itself is sourced
  // from the bootstrap payload below (as on the current base).
  const fetchTimeline = useCallback(async () => {
    // The API is mounted under the configured spring.ai.mcp.inspector.path; the
    // server advertises the deployed prefix through the bootstrap payload.
    // [spring-ai-mcp-inspector PATCH] The auth filter compares the
    // X-MCP-Inspector-Auth header against the server-generated bootstrap
    // token verbatim; Authorization/Bearer is not recognized (#235).
    const bootstrap = (window as unknown as {
      __MCP_INSPECTOR_BOOTSTRAP?: {
        inspectorPath?: string;
        authToken?: string;
      };
    }).__MCP_INSPECTOR_BOOTSTRAP;
    const headers: Record<string, string> = {};
    if (bootstrap?.authToken) {
      headers["X-MCP-Inspector-Auth"] = bootstrap.authToken;
    }
    const apiBase = (bootstrap?.inspectorPath || "/mcp-inspector").replace(/\/$/, "");
    try {
      const res = await fetch(`${apiBase}/api/timeline?limit=200`, { headers });
      if (res.ok) {
        const data = (await res.json()) as TimelineEvent[];
        setEvents(data);
        setFetchError(null);
      } else {
        setFetchError(`Timeline request failed: HTTP ${res.status}`);
      }
    } catch {
      setFetchError("Timeline request failed: network error");
    }
  }, []);

  // [spring-ai-mcp-inspector PATCH] Merge live keep-alive pings into the timeline
  // as KEEP_ALIVE events, deduplicated by timestamp (#235).
  useEffect(() => {
    if (keepAlive.recentPings.length === 0) return;
    setEvents((prev) => {
      const existingTimestamps = new Set(
        prev.filter((e) => e.type === "KEEP_ALIVE").map((e) => e.timestamp),
      );
      const newEvents: TimelineEvent[] = keepAlive.recentPings
        .filter((ts) => !existingTimestamps.has(ts))
        .map((ts) => ({
          id: `keepalive-${ts}`,
          correlationId: null,
          sessionId: sessionId ?? null,
          type: "KEEP_ALIVE" as const,
          timestamp: ts,
          payload: { method: "ping" },
        }));
      if (newEvents.length === 0) return prev;
      return [...prev, ...newEvents].sort(
        (a, b) => new Date(a.timestamp).getTime() - new Date(b.timestamp).getTime(),
      );
    });
  }, [keepAlive.recentPings, sessionId]);

  useEffect(() => {
    void fetchTimeline();
  }, [fetchTimeline]);

  useEffect(() => {
    if (autoRefresh) {
      pollingRef.current = setInterval(() => void fetchTimeline(), 3000);
    } else if (pollingRef.current) {
      clearInterval(pollingRef.current);
      pollingRef.current = null;
    }
    return () => {
      if (pollingRef.current) clearInterval(pollingRef.current);
    };
  }, [autoRefresh, fetchTimeline]);

  // [spring-ai-mcp-inspector PATCH] SEP-2322 (#253): thread input_required
  // round-trips into chains and render each chain once, at the position of
  // its newest event; standalone events render exactly as before.
  const renderItems = useMemo(() => {
    // [spring-ai-mcp-inspector PATCH] Side filter (#120): applied before chain
    // threading; an empty visible list renders the existing empty state.
    const visible =
      sideFilter === "all"
        ? events
        : events.filter((event) => sideOf(event) === sideFilter);
    // [spring-ai-mcp-inspector PATCH] Tool Health click-through (#370): the
    // selected tool narrows the window to its calls before chain threading.
    const toolVisible = toolFilter ? filterEventsByTool(visible, toolFilter) : visible;
    const threaded = threadInputRequiredChains(
      toolVisible as ChainSourceEvent[],
    ) as (TimelineEvent & { chainId: string | null })[];
    const items: (
      | { kind: "single"; event: TimelineEvent }
      | { kind: "chain"; chainId: string; events: TimelineEvent[] }
    )[] = [];
    const seenChains = new Set<string>();
    for (const event of threaded) {
      if (event.chainId === null) {
        items.push({ kind: "single", event });
        continue;
      }
      if (seenChains.has(event.chainId)) {
        continue;
      }
      seenChains.add(event.chainId);
      items.push({
        kind: "chain",
        chainId: event.chainId,
        events: threaded.filter((candidate) => candidate.chainId === event.chainId),
      });
    }
    return items;
  }, [events, sideFilter, toolFilter]);

  // [spring-ai-mcp-inspector PATCH] Pitfalls panel detector (#184): the
  // isError=true entry activates when the timeline holds a CallToolResult
  // response with isError=true.
  const hasIsErrorWarning = useMemo(
    () =>
      events.some(
        (event) =>
          event.type === "MCP_JSONRPC_RESPONSE" &&
          isCallToolError(event.payload ?? {}),
      ),
    [events],
  );

  return (
    <TabsContent value="timeline" className="h-96">
      <div className="bg-gray-900 text-gray-100 p-4 rounded-lg h-full font-mono text-sm overflow-auto flex flex-col">
        <div className="flex items-center justify-between mb-2 shrink-0">
          <span className="text-xs opacity-50">
            {events.length} event{events.length !== 1 ? "s" : ""}
          </span>
          <div className="flex items-center gap-2 shrink-0">
            {/* [spring-ai-mcp-inspector PATCH] Side filter chips (#120):
                client vs server traffic; options derive from the unfiltered
                event set, "all" is always available. */}
            <div
              className="flex items-center gap-1"
              data-testid="timeline-side-filter"
            >
              {(["all", "client", "server"] as const)
                .filter((side) => side === "all" || availableSides.has(side))
                .map((side) => (
                  <button
                    key={side}
                    type="button"
                    data-testid={`timeline-side-filter-${side}`}
                    className={`px-1.5 py-0.5 rounded text-[10px] font-mono cursor-pointer ${
                      sideFilter === side
                        ? "bg-gray-200 text-gray-900"
                        : "bg-gray-700 text-gray-300"
                    }`}
                    onClick={() => setSideFilter(side)}
                  >
                    {side}
                  </button>
                ))}
            </div>
            {/* [spring-ai-mcp-inspector PATCH] Tool Health click-through
                (#370): chip for the active tool filter, clears it. */}
            {toolFilter && (
              <button
                type="button"
                data-testid="timeline-tool-filter-clear"
                className="px-1.5 py-0.5 rounded text-[10px] font-mono cursor-pointer bg-blue-800 text-blue-200"
                title="Clear the tool filter applied from the Tool Health table"
                onClick={() => setToolFilter(null)}
              >
                tool: {toolFilter} ×
              </button>
            )}
            <label className="flex items-center gap-1 text-xs opacity-70 cursor-pointer">
              {/* [spring-ai-mcp-inspector PATCH] demo E2E anchor (issue #426
                  rework): the session-error IT freezes the poll before row
                  interaction, so arriving frames cannot shift the rows under
                  a click. */}
              <input
                type="checkbox"
                data-testid="timeline-auto-refresh-toggle"
                checked={autoRefresh}
                onChange={(e) => setAutoRefresh(e.target.checked)}
                className="w-3 h-3"
              />
              Auto-refresh (3s)
            </label>
          </div>
        </div>
        {/* [spring-ai-mcp-inspector PATCH] Pitfalls panel: hint reachable
            from the Timeline view. The isError=true entry activates when a
            tool-error row exists in this timeline (#184 detector). */}
        <SpringAiPitfallsPanel
          className="mb-2 shrink-0"
          hasIsErrorWarning={hasIsErrorWarning}
        />
        {/* [spring-ai-mcp-inspector PATCH] Tool Health table (#370): per-tool
            aggregates over the recorded traffic; row click filters this
            timeline to that tool's calls. */}
        <ToolHealthPanel className="mb-2 shrink-0" onFilterTool={setToolFilter} />
        <div className="flex-1 overflow-y-auto">
          {fetchError ? (
            // [spring-ai-mcp-inspector PATCH] Timeline error state (#316): a
            // failed poll must surface instead of rendering as an empty log.
            <div
              role="alert"
              className="border-l-4 border-red-500 bg-red-950/30 text-red-400 px-3 py-2 mt-4"
            >
              {fetchError}
            </div>
          ) : events.length === 0 ? (
            <div className="opacity-50 text-center mt-8">No timeline events yet</div>
          ) : (
            renderItems.map((item) =>
              item.kind === "chain" ? (
                <ChainGroup
                  key={`chain-${item.chainId}`}
                  chainId={item.chainId}
                  events={item.events}
                  onJumpToLog={scrollToEvent}
                />
              ) : (
                <TimelineEventRow
                  key={item.event.id}
                  event={item.event}
                  onJumpToLog={scrollToEvent}
                  rowRef={(el) => registerRow(item.event.id, el)}
                />
              ),
            )
          )}
        </div>
      </div>
    </TabsContent>
  );
};

export default TimelineTab;
