// [spring-ai-mcp-inspector PATCH] SEP-2322 (spec revision 2026-07-28) unit
// tests for the Timeline chain threading (#253): input_required round-trips
// (original tools/call, input_required result, re-send, final result) must
// share one chain id anchored at the ORIGINAL call's pair correlation id,
// while unrelated traffic stays untouched.
import {
  isInputRequiredStoredResult,
  threadInputRequiredChains,
  summarizeChain,
  ChainSourceEvent,
} from "../timelineChains";
import { isInputRequiredResult } from "../inputRequired";

let nextEventId = 0;

const request = (
  correlationId: string,
  timestamp: string,
  options: {
    requestState?: string;
    name?: string;
    sessionId?: string | null;
  } = {},
): ChainSourceEvent => ({
  id: `e${(nextEventId += 1)}`,
  correlationId,
  sessionId: options.sessionId ?? null,
  type: "MCP_JSONRPC_REQUEST",
  timestamp,
  payload: {
    jsonrpc: "2.0",
    id: nextEventId,
    method: "tools/call",
    params: {
      name: options.name ?? "book_seat",
      arguments: { seat: "12A" },
      ...(options.requestState === undefined
        ? {}
        : { requestState: options.requestState }),
    },
  },
});

const response = (
  correlationId: string,
  timestamp: string,
  options: {
    result?: Record<string, unknown>;
    error?: Record<string, unknown>;
    sessionId?: string | null;
  } = {},
): ChainSourceEvent => ({
  id: `e${(nextEventId += 1)}`,
  correlationId,
  sessionId: options.sessionId ?? null,
  type: "MCP_JSONRPC_RESPONSE",
  timestamp,
  payload: {
    jsonrpc: "2.0",
    id: nextEventId,
    ...(options.error ? { error: options.error } : { result: options.result ?? {} }),
  },
});

const inputRequiredResult = (requestState?: string) => ({
  resultType: "input_required",
  ...(requestState === undefined
    ? {}
    : {
        inputRequests: {
          "req-1": { method: "elicitation/create", params: { message: "Which seat?" } },
        },
        requestState,
      }),
});

const finalResult = () => ({
  content: [{ type: "text", text: "Booked." }],
});

describe("threadInputRequiredChains (SEP-2322 Timeline correlation)", () => {
  it("threads a single-round round-trip into one chain anchored at the original call", () => {
    const threaded = threadInputRequiredChains([
      request("corr-1", "2026-11-02T10:00:00.000Z"),
      response("corr-1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("S1"),
      }),
      request("corr-2", "2026-11-02T10:00:05.000Z", { requestState: "S1" }),
      response("corr-2", "2026-11-02T10:00:06.000Z", { result: finalResult() }),
    ]);
    expect(threaded.map((event) => event.chainId)).toEqual([
      "corr-1",
      "corr-1",
      "corr-1",
      "corr-1",
    ]);
  });

  it("threads a multi-round chain (3 rounds) onto the original pair id", () => {
    const threaded = threadInputRequiredChains([
      request("p1", "2026-11-02T10:00:00.000Z"),
      response("p1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("S1"),
      }),
      request("p2", "2026-11-02T10:00:05.000Z", { requestState: "S1" }),
      response("p2", "2026-11-02T10:00:06.000Z", {
        result: inputRequiredResult("S2"),
      }),
      request("p3", "2026-11-02T10:00:10.000Z", { requestState: "S2" }),
      response("p3", "2026-11-02T10:00:11.000Z", { result: finalResult() }),
    ]);
    const chainIds = new Set(threaded.map((event) => event.chainId));
    expect(chainIds).toEqual(new Set(["p1"]));
    const summary = summarizeChain(threaded);
    expect(summary).toEqual({
      rounds: 3,
      toolName: "book_seat",
      state: "completed",
    });
  });

  it("threads a multi-round chain whose stored frames are capped", () => {
    // Frames over the stored-body cap keep the classification members the
    // threading reads (params.name, params.requestState, result.resultType,
    // result.requestState, result.inputRequests) plus a bodyPreview member;
    // the big fields are gone from the stored payload.
    const cappedRequest = (
      correlationId: string,
      timestamp: string,
      requestState?: string,
    ): ChainSourceEvent => ({
      id: correlationId,
      correlationId,
      sessionId: null,
      type: "MCP_JSONRPC_REQUEST",
      timestamp,
      payload: {
        jsonrpc: "2.0",
        method: "tools/call",
        params: {
          name: "book_seat",
          ...(requestState === undefined ? {} : { requestState }),
        },
        bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
      },
    });
    const cappedResponse = (
      correlationId: string,
      timestamp: string,
      result: Record<string, unknown>,
    ): ChainSourceEvent => ({
      id: correlationId,
      correlationId,
      sessionId: null,
      type: "MCP_JSONRPC_RESPONSE",
      timestamp,
      payload: {
        jsonrpc: "2.0",
        result,
        bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
      },
    });
    const threaded = threadInputRequiredChains([
      cappedRequest("cp1", "2026-11-02T10:00:00.000Z"),
      cappedResponse("cp1", "2026-11-02T10:00:01.000Z", inputRequiredResult("S1")),
      cappedRequest("cp2", "2026-11-02T10:00:05.000Z", "S1"),
      cappedResponse("cp2", "2026-11-02T10:00:06.000Z", inputRequiredResult("S2")),
      cappedRequest("cp3", "2026-11-02T10:00:10.000Z", "S2"),
      // the final capped answer carries no classification members at all
      cappedResponse("cp3", "2026-11-02T10:00:11.000Z", {}),
    ]);
    const chainIds = new Set(threaded.map((event) => event.chainId));
    expect(chainIds).toEqual(new Set(["cp1"]));
    const summary = summarizeChain(threaded);
    expect(summary).toEqual({
      rounds: 3,
      toolName: "book_seat",
      state: "completed",
    });
  });

  it("does not join capped frames whose stored identity members are explicit null", () => {
    // The recorder stores requestState and params.name beyond the metadata
    // bound as explicit null (never as bounded display text): distinct chains
    // whose states were lost must not thread through truncation markers, and
    // an ordinary chain with fitting states still threads.
    const cappedStored = (
      correlationId: string,
      timestamp: string,
      kind: "request" | "response",
    ): ChainSourceEvent => ({
      id: correlationId,
      correlationId,
      sessionId: null,
      type: kind === "request" ? "MCP_JSONRPC_REQUEST" : "MCP_JSONRPC_RESPONSE",
      timestamp,
      payload:
        kind === "request"
          ? {
              jsonrpc: "2.0",
              method: "tools/call",
              params: { name: null, requestState: null },
              bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
            }
          : {
              jsonrpc: "2.0",
              result: {
                resultType: "input_required",
                inputRequests: {
                  "req-1": { method: "elicitation/create", params: { message: "Which seat?" } },
                },
                requestState: null,
              },
              bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
            },
    });
    const threaded = threadInputRequiredChains([
      cappedStored("cx1", "2026-11-02T10:00:00.000Z", "request"),
      cappedStored("cx1", "2026-11-02T10:00:01.000Z", "response"),
      cappedStored("cx2", "2026-11-02T10:00:02.000Z", "request"),
      cappedStored("cx2", "2026-11-02T10:00:03.000Z", "response"),
      request("po1", "2026-11-02T10:00:04.000Z"),
      response("po1", "2026-11-02T10:00:05.000Z", { result: inputRequiredResult("S9") }),
      request("po2", "2026-11-02T10:00:06.000Z", { requestState: "S9" }),
      response("po2", "2026-11-02T10:00:07.000Z", { result: finalResult() }),
    ]);
    // the capped pairs stay ungrouped: identity unavailable, nothing to join on
    const cappedIds = threaded
      .filter((event) => event.correlationId.startsWith("cx"))
      .map((event) => event.chainId);
    expect(cappedIds).toEqual([null, null, null, null]);
    const cappedSummary = summarizeChain(threaded.filter((event) => event.correlationId === "cx1"));
    // an unavailable state still reads as awaiting-input, never as completed
    expect(cappedSummary.state).toBe("awaiting-input");
    // the ordinary fitting chain threads exactly as before
    const ordinaryIds = new Set(
      threaded.filter((event) => event.correlationId.startsWith("po")).map((event) => event.chainId),
    );
    expect(ordinaryIds).toEqual(new Set(["po1"]));
  });

  it("reports an error state for a capped JSON-RPC error answer", () => {
    // The capped stored frame keeps the error member as an object; its
    // presence must still mark the chain as failed.
    const cappedErrorAnswer: ChainSourceEvent = {
      id: "ce2",
      correlationId: "ce2",
      sessionId: null,
      type: "MCP_JSONRPC_RESPONSE",
      timestamp: "2026-11-02T10:00:06.000Z",
      payload: {
        jsonrpc: "2.0",
        error: { code: -32602, message: "requestState mismatch" },
        bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
      },
    };
    const chain = (
      threadInputRequiredChains([
        {
          id: "ce1",
          correlationId: "ce1",
          sessionId: null,
          type: "MCP_JSONRPC_REQUEST",
          timestamp: "2026-11-02T10:00:00.000Z",
          payload: {
            jsonrpc: "2.0",
            method: "tools/call",
            params: { name: "book_seat" },
            bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
          },
        },
        {
          id: "ce1r",
          correlationId: "ce1",
          sessionId: null,
          type: "MCP_JSONRPC_RESPONSE",
          timestamp: "2026-11-02T10:00:01.000Z",
          payload: {
            jsonrpc: "2.0",
            result: inputRequiredResult("SE"),
            bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
          },
        },
        {
          id: "ce2q",
          correlationId: "ce2",
          sessionId: null,
          type: "MCP_JSONRPC_REQUEST",
          timestamp: "2026-11-02T10:00:05.000Z",
          payload: {
            jsonrpc: "2.0",
            method: "tools/call",
            params: { name: "book_seat", requestState: "SE" },
            bodyPreview: '{"jsonrpc":"2.0",…[truncated: prefix 64 of 6000 bytes]}',
          },
        },
        cappedErrorAnswer,
      ]).filter((event) => event.chainId !== null) as ChainSourceEvent[]
    ).slice();
    expect(summarizeChain(chain)).toEqual({
      rounds: 2,
      toolName: "book_seat",
      state: "error",
    });
  });

  it("keeps interleaved chains with distinct requestStates disjoint", () => {
    const threaded = threadInputRequiredChains([
      request("a1", "2026-11-02T10:00:00.000Z"),
      request("b1", "2026-11-02T10:00:00.500Z", { name: "other_tool" }),
      response("a1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("SA"),
      }),
      response("b1", "2026-11-02T10:00:01.500Z", {
        result: inputRequiredResult("SB"),
      }),
      request("a2", "2026-11-02T10:00:05.000Z", { requestState: "SA" }),
      request("b2", "2026-11-02T10:00:05.500Z", {
        requestState: "SB",
        name: "other_tool",
      }),
      response("a2", "2026-11-02T10:00:06.000Z", { result: finalResult() }),
      response("b2", "2026-11-02T10:00:06.500Z", { result: finalResult() }),
    ]);
    expect(threaded.map((event) => event.chainId)).toEqual([
      "a1",
      "b1",
      "a1",
      "b1",
      "a1",
      "b1",
      "a1",
      "b1",
    ]);
  });

  it("does not join a round that carries no requestState (graceful degradation)", () => {
    const threaded = threadInputRequiredChains([
      request("p1", "2026-11-02T10:00:00.000Z"),
      response("p1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult(undefined),
      }),
      request("p2", "2026-11-02T10:00:05.000Z"),
      response("p2", "2026-11-02T10:00:06.000Z", { result: finalResult() }),
    ]);
    expect(threaded.every((event) => event.chainId === null)).toBe(true);
  });

  it("leaves unrelated JSON-RPC traffic untouched", () => {
    const threaded = threadInputRequiredChains([
      {
        id: "n1",
        correlationId: "ping",
        sessionId: null,
        type: "MCP_JSONRPC_REQUEST",
        timestamp: "2026-11-02T10:00:00.000Z",
        payload: { jsonrpc: "2.0", id: 1, method: "ping", params: {} },
      },
      {
        id: "n2",
        correlationId: "ping",
        sessionId: null,
        type: "MCP_JSONRPC_RESPONSE",
        timestamp: "2026-11-02T10:00:00.100Z",
        payload: { jsonrpc: "2.0", id: 1, result: {} },
      },
      {
        id: "n3",
        correlationId: null,
        sessionId: null,
        type: "MCP_JSONRPC_NOTIFICATION",
        timestamp: "2026-11-02T10:00:00.200Z",
        payload: { jsonrpc: "2.0", method: "notifications/initialized" },
      },
    ]);
    expect(threaded.every((event) => event.chainId === null)).toBe(true);
  });

  it("is order-agnostic: works on the API's newest-first list", () => {
    const events = [
      request("corr-1", "2026-11-02T10:00:00.000Z"),
      response("corr-1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("S1"),
      }),
      request("corr-2", "2026-11-02T10:00:05.000Z", { requestState: "S1" }),
      response("corr-2", "2026-11-02T10:00:06.000Z", { result: finalResult() }),
    ];
    const threaded = threadInputRequiredChains([...events].reverse());
    expect(threaded.map((event) => event.chainId)).toEqual([
      "corr-1",
      "corr-1",
      "corr-1",
      "corr-1",
    ]);
  });

  it("folds stream events sharing a pair correlation into the chain", () => {
    const threaded = threadInputRequiredChains([
      request("p1", "2026-11-02T10:00:00.000Z"),
      response("p1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("S1"),
      }),
      {
        id: "s1",
        correlationId: "p1",
        sessionId: null,
        type: "MCP_STREAM_EVENT",
        timestamp: "2026-11-02T10:00:01.500Z",
        payload: { jsonrpc: "2.0", method: "notifications/progress" },
      },
      request("p2", "2026-11-02T10:00:05.000Z", { requestState: "S1" }),
      response("p2", "2026-11-02T10:00:06.000Z", { result: finalResult() }),
    ]);
    const streamEvent = threaded.find((event) => event.id === "s1");
    expect(streamEvent?.chainId).toBe("p1");
  });

  it("never joins a re-send earlier than the input_required answer", () => {
    // A previous chain re-used the same opaque state string; the resend that
    // PRECEDES the answer must not be attached to it.
    const threaded = threadInputRequiredChains([
      request("old-send", "2026-11-02T09:00:00.000Z", { requestState: "S1" }),
      response("old-send", "2026-11-02T09:00:01.000Z", { result: finalResult() }),
      request("p1", "2026-11-02T10:00:00.000Z"),
      response("p1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("S1"),
      }),
    ]);
    const byCorrelation = new Map(
      threaded.map((event) => [event.correlationId, event.chainId]),
    );
    expect(byCorrelation.get("old-send")).toBeNull();
    expect(byCorrelation.get("p1")).toBeNull();
  });

  it("scopes the join to one session", () => {
    const threaded = threadInputRequiredChains([
      request("s1a", "2026-11-02T10:00:00.000Z", { sessionId: "sess-1" }),
      response("s1a", "2026-11-02T10:00:01.000Z", {
        sessionId: "sess-1",
        result: inputRequiredResult("S1"),
      }),
      request("s2b", "2026-11-02T10:00:02.000Z", {
        requestState: "S1",
        sessionId: "sess-2",
      }),
      request("s1b", "2026-11-02T10:00:03.000Z", {
        requestState: "S1",
        sessionId: "sess-1",
      }),
    ]);
    const byCorrelation = new Map(
      threaded.map((event) => [event.correlationId, event.chainId]),
    );
    expect(byCorrelation.get("s2b")).toBeNull();
    expect(byCorrelation.get("s1b")).toBe("s1a");
    expect(byCorrelation.get("s1a")).toBe("s1a");
  });
});

describe("summarizeChain (chain rendering facts)", () => {
  const chainOf = (...events: ChainSourceEvent[]) =>
    threadInputRequiredChains(events).filter(
      (event) => event.chainId !== null,
    ) as ChainSourceEvent[];

  it("reports awaiting-input while the last answer still needs input", () => {
    const chain = chainOf(
      request("p1", "2026-11-02T10:00:00.000Z"),
      response("p1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("S1"),
      }),
      request("p2", "2026-11-02T10:00:05.000Z", { requestState: "S1" }),
      response("p2", "2026-11-02T10:00:06.000Z", {
        result: inputRequiredResult("S2"),
      }),
    );
    expect(summarizeChain(chain)).toEqual({
      rounds: 2,
      toolName: "book_seat",
      state: "awaiting-input",
    });
  });

  it("reports error when the last answer is a JSON-RPC error", () => {
    const chain = chainOf(
      request("p1", "2026-11-02T10:00:00.000Z"),
      response("p1", "2026-11-02T10:00:01.000Z", {
        result: inputRequiredResult("S1"),
      }),
      request("p2", "2026-11-02T10:00:05.000Z", { requestState: "S1" }),
      response("p2", "2026-11-02T10:00:06.000Z", {
        error: { code: -32602, message: "requestState mismatch" },
      }),
    );
    expect(summarizeChain(chain)).toEqual({
      rounds: 2,
      toolName: "book_seat",
      state: "error",
    });
  });
});

describe("isInputRequiredStoredResult (stored-frame sentinel)", () => {
  const nullStateSentinel = {
    resultType: "input_required",
    inputRequests: { "req-1": { method: "elicitation/create" } },
    requestState: null,
  };

  it("accepts a stored frame whose requestState was lost to the cap", () => {
    expect(isInputRequiredStoredResult(nullStateSentinel)).toBe(true);
  });

  it("accepts an ordinary stored frame with exact identity members", () => {
    expect(
      isInputRequiredStoredResult({
        resultType: "input_required",
        inputRequests: { "req-1": { method: "elicitation/create" } },
        requestState: "S1",
      }),
    ).toBe(true);
  });

  it("rejects shapes that are not actionable input_required frames", () => {
    expect(
      isInputRequiredStoredResult({
        resultType: "input_required",
        requestState: null,
      }),
    ).toBe(false);
    expect(isInputRequiredStoredResult(finalResult())).toBe(false);
    expect(isInputRequiredStoredResult(null)).toBe(false);
  });

  it("keeps the live guard strict on the sentinel shape", () => {
    // The same shape is a stored-only sentinel: the live SEP-2322 validator
    // that App.tsx and the retry controller run on raw replies rejects it.
    expect(isInputRequiredResult(nullStateSentinel)).toBe(false);
  });
});
