// [spring-ai-mcp-inspector PATCH] owner-session isolation, auth-profile and
// structured connect-failure contract tests, plus local tests for the
// structured connect-failure contract parser
// (see NOTICE.d/restricted-header-reason.txt)
import {
  ConnectFailedError,
  CONNECT_FAILED_ERROR_CODE,
  connectionFailureFromError,
  connectFailureDetail,
  humanReadableReason,
  isConnectFailedError,
  isHttp401Error,
  parseConnectFailureResponse,
  humanReadablePhase,
  formatBudgetBreakdown,
  type ConnectFailure,
} from "../connectionErrors";
import { McpError, ErrorCode } from "@modelcontextprotocol/sdk/types.js";

/** Minimal Response-shaped object; the parser only touches clone().json(). */
const responseWithBody = (body: unknown): Response => {
  const clone = () => ({ json: async () => body });
  return { clone } as unknown as Response;
};

const refusedFailure: ConnectFailure = {
  code: CONNECT_FAILED_ERROR_CODE,
  reason: "connection_refused",
  message: "Connection refused",
  retryable: true,
};

describe("parseConnectFailureResponse", () => {
  it("parses a valid MCP_CONNECT_FAILED body", async () => {
    const failure = await parseConnectFailureResponse(
      responseWithBody({
        error: {
          code: "MCP_CONNECT_FAILED",
          reason: "connection_refused",
          message: "Connection refused: connect",
          retryable: true,
        },
      }),
    );

    expect(failure).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "connection_refused",
      message: "Connection refused: connect",
      retryable: true,
    });
  });

  it("returns null for non-JSON bodies", async () => {
    const failure = await parseConnectFailureResponse(
      responseWithBody("not json"),
    );
    expect(failure).toBeNull();
  });

  it("returns null for bodies without the error contract", async () => {
    expect(
      await parseConnectFailureResponse(responseWithBody({ status: 502 })),
    ).toBeNull();
    expect(
      await parseConnectFailureResponse(
        responseWithBody({ error: { code: "SOMETHING_ELSE" } }),
      ),
    ).toBeNull();
  });

  it("parses a body with the invalid_request reason (restricted header name)", async () => {
    const failure = await parseConnectFailureResponse(
      responseWithBody({
        error: {
          code: "MCP_CONNECT_FAILED",
          reason: "invalid_request",
          message:
            "custom header 'host' is not allowed by the JDK HTTP client: restricted header name: \"host\"",
          retryable: true,
        },
      }),
    );

    expect(failure).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "invalid_request",
      message:
        "custom header 'host' is not allowed by the JDK HTTP client: restricted header name: \"host\"",
      retryable: true,
    });
  });

  it("returns null for unknown reasons", async () => {
    expect(
      await parseConnectFailureResponse(
        responseWithBody({
          error: { code: "MCP_CONNECT_FAILED", reason: "bogus" },
        }),
      ),
    ).toBeNull();
  });

  it("applies defaults for missing message/retryable", async () => {
    const failure = await parseConnectFailureResponse(
      responseWithBody({
        error: { code: "MCP_CONNECT_FAILED", reason: "timeout" },
      }),
    );

    expect(failure).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "timeout",
      message: "Failed to connect to the MCP server",
      retryable: true,
    });
  });

  // Byte-for-byte wire shape the proxy sends on a per-phase budget overrun:
  // ProxyConnectionBudgets.timeoutBody (spring-ai-mcp-inspector-core), with
  // the fixture values from ProxyConnectionBudgetsTests. The server never
  // sends a connection_timeout code (asserted there), so these tests prove
  // the structured-banner inputs on the real contract.
  it("parses the proxy timeout payload: MCP_CONNECT_FAILED with reason timeout and phase numbers", async () => {
    const failure = await parseConnectFailureResponse(
      responseWithBody({
        error: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          phase: "connect",
          elapsedMs: 1234,
          budgetMs: 1000,
          message: "connect phase timed out after 1234ms of 1000ms budget",
          retryable: true,
        },
      }),
    );

    expect(failure).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "timeout",
      message: "connect phase timed out after 1234ms of 1000ms budget",
      retryable: true,
      phase: "connect",
      elapsedMs: 1234,
      budgetMs: 1000,
    });
  });

  it("parses the proxy timeout payload for the initialize phase", async () => {
    const failure = await parseConnectFailureResponse(
      responseWithBody({
        error: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          phase: "initialize",
          elapsedMs: 15234,
          budgetMs: 30000,
          message: "initialize timed out after 15234ms of 30000ms budget",
          retryable: true,
        },
      }),
    );

    expect(failure).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "timeout",
      message: "initialize timed out after 15234ms of 30000ms budget",
      retryable: true,
      phase: "initialize",
      elapsedMs: 15234,
      budgetMs: 30000,
    });
  });

  it("still accepts the connection_timeout code as a future-proofing alias, not the wire contract", async () => {
    const failure = await parseConnectFailureResponse(
      responseWithBody({
        error: {
          code: "connection_timeout",
          phase: "initialize",
          elapsedMs: 15234,
          budgetMs: 30000,
          message: "connection initialize timed out after 15234ms of 30000ms budget",
          retryable: true,
        },
      }),
    );

    expect(failure).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "timeout",
      message: "connection initialize timed out after 15234ms of 30000ms budget",
      retryable: true,
      phase: "initialize",
      elapsedMs: 15234,
      budgetMs: 30000,
    });
  });
});

describe("ConnectFailedError", () => {
  it("carries the structured failure fields", () => {
    const error = new ConnectFailedError(refusedFailure);

    expect(isConnectFailedError(error)).toBe(true);
    expect(error.code).toBe("MCP_CONNECT_FAILED");
    expect(error.reason).toBe("connection_refused");
    expect(error.retryable).toBe(true);
    expect(error.message).toBe("Connection refused");
  });

  it("carries timeout detail fields when provided", () => {
    const timeoutFailure: ConnectFailure = {
      code: CONNECT_FAILED_ERROR_CODE,
      reason: "timeout",
      message: "Timed out during initialize",
      retryable: true,
      phase: "initialize",
      elapsedMs: 15234,
      budgetMs: 30000,
    };
    const error = new ConnectFailedError(timeoutFailure);

    expect(error.phase).toBe("initialize");
    expect(error.elapsedMs).toBe(15234);
    expect(error.budgetMs).toBe(30000);
  });

  it("rejects cross-type errors", () => {
    expect(isConnectFailedError(new Error("Connection refused"))).toBe(false);
    expect(isConnectFailedError(null)).toBe(false);
  });
});

describe("connectionFailureFromError", () => {
  it("keeps structured failures as-is", () => {
    expect(connectionFailureFromError(new ConnectFailedError(refusedFailure))).toEqual(
      refusedFailure,
    );
  });

  it("preserves timeout phase detail from ConnectFailedError", () => {
    const timeoutFailure: ConnectFailure = {
      code: CONNECT_FAILED_ERROR_CODE,
      reason: "timeout",
      message: "Timed out",
      retryable: true,
      phase: "connect",
      elapsedMs: 5432,
      budgetMs: 10000,
    };
    expect(connectionFailureFromError(new ConnectFailedError(timeoutFailure))).toEqual(
      timeoutFailure,
    );
  });

  it("maps generic errors to unknown reason with their message", () => {
    expect(
      connectionFailureFromError(new Error("Failed to fetch")),
    ).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "unknown",
      message: "Failed to fetch",
      retryable: true,
    });
  });

  it("stringifies non-Error throwables", () => {
    expect(connectionFailureFromError("boom")).toEqual({
      code: "MCP_CONNECT_FAILED",
      reason: "unknown",
      message: "boom",
      retryable: true,
    });
  });
});

describe("humanReadableReason", () => {
  it("maps every reason to a human-readable label", () => {
    expect(humanReadableReason("timeout")).toBe("POST /mcp request timed out");
    expect(humanReadableReason("connection_refused")).toBe("Connection refused");
    expect(humanReadableReason("dns")).toBe("Cannot resolve host");
    expect(humanReadableReason("invalid_request")).toBe(
      "Server rejected the request: check the custom headers",
    );
    expect(humanReadableReason("unauthorized")).toBe("Authentication required");
    expect(humanReadableReason("not_found")).toBe("Server responded 404: check the URL path");
    expect(humanReadableReason("unknown")).toBe("");
  });
});

describe("connectFailureDetail (issue #329)", () => {
  it("returns null for classified reasons whose message restates the label", () => {
    // Exact wire messages from ProxyConnectFailure.classify on the server:
    // each one restates the humanReadableReason label, so rendering both
    // duplicates the cause.
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "connection_refused",
        message: "connection to the MCP server was refused",
        retryable: true,
      }),
    ).toBeNull();
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "dns",
        message: "could not resolve the MCP server host name",
        retryable: true,
      }),
    ).toBeNull();
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "timeout",
        message: "connection to the MCP server timed out",
        retryable: true,
      }),
    ).toBeNull();
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "not_found",
        message: "server responded with 404: check the URL",
        retryable: true,
      }),
    ).toBeNull();
  });

  it("keeps the raw message for unknown, which has no label", () => {
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "unknown",
        message: "Failed to fetch",
        retryable: true,
      }),
    ).toBe("Failed to fetch");
  });

  it("drops the generic unknown message that restates the alert title (issue #454)", () => {
    // ProxyConnectFailure sends the lowercase sentence for reason=unknown;
    // the parser fallback is the capitalized variant. Both merely restate
    // the alert heading, so either spelling yields a null detail.
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "unknown",
        message: "failed to connect to the MCP server",
        retryable: true,
      }),
    ).toBeNull();
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "unknown",
        message: "Failed to connect to the MCP server",
        retryable: true,
      }),
    ).toBeNull();
  });

  it("keeps the value-safe rejection detail for invalid_request", () => {
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "invalid_request",
        message: "Restricted custom header name: x-debug",
        retryable: false,
      }),
    ).toBe("Restricted custom header name: x-debug");
  });

  it("returns null when there is no message to add", () => {
    expect(
      connectFailureDetail({
        code: CONNECT_FAILED_ERROR_CODE,
        reason: "unknown",
        message: "",
        retryable: true,
      }),
    ).toBeNull();
  });
});

describe("humanReadablePhase", () => {
  it("maps connect phase to Transport connect", () => {
    expect(humanReadablePhase("connect")).toBe("Transport connect");
  });

  it("maps initialize phase to MCP initialize", () => {
    expect(humanReadablePhase("initialize")).toBe("MCP initialize");
  });

  it("falls back to the raw value for unknown phases", () => {
    expect(humanReadablePhase("dns")).toBe("dns");
    expect(humanReadablePhase("")).toBe("");
  });
});

describe("formatBudgetBreakdown", () => {
  it("formats seconds from ms values", () => {
    expect(formatBudgetBreakdown(15234, 30000)).toBe("15.2s of 30.0s");
  });

  it("shows <1s for values under 1000", () => {
    expect(formatBudgetBreakdown(500, 30000)).toBe("<1s of 30.0s");
    expect(formatBudgetBreakdown(30000, 500)).toBe("30.0s of <1s");
  });

  it("shows <1s for zero ms", () => {
    expect(formatBudgetBreakdown(0, 0)).toBe("<1s of <1s");
  });
});

describe("isHttp401Error", () => {
  class SdkError extends Error {
    code: number;
    constructor(code: number) {
      super(`Error ${code}`);
      this.code = code;
    }
  }

  it("detects objects with numeric code === 401", () => {
    expect(isHttp401Error(new SdkError(401))).toBe(true);
  });

  it("rejects objects with other status codes", () => {
    expect(isHttp401Error(new SdkError(403))).toBe(false);
    expect(isHttp401Error(new SdkError(500))).toBe(false);
  });

  it("returns false for non-object, null, and strings", () => {
    expect(isHttp401Error(null)).toBe(false);
    expect(isHttp401Error("401")).toBe(false);
    expect(isHttp401Error(undefined)).toBe(false);
  });
});

describe("connectionFailureFromError - unauthorized detection", () => {
  it("maps SDK-level errors with code 401 to unauthorized reason", () => {
    const sdk401 = new Error("HTTP 401 Unauthorized");
    (sdk401 as unknown as Record<string, unknown>).code = 401;
    const failure = connectionFailureFromError(sdk401);
    expect(failure.reason).toBe("unauthorized");
    expect(failure.message).toBe("HTTP 401 Unauthorized");
  });

  it("keeps the generic unknown reason for non-401 errors", () => {
    const failure = connectionFailureFromError(new Error("Failed to fetch"));
    expect(failure.reason).toBe("unknown");
  });

  it("keep structured ConnectFailedError as-is regardless of reason", () => {
    const unauthorized: ConnectFailure = {
      code: CONNECT_FAILED_ERROR_CODE,
      reason: "unauthorized",
      message: "Custom 401 message",
      retryable: true,
    };
    expect(connectionFailureFromError(new ConnectFailedError(unauthorized))).toEqual(unauthorized);
  });
});

describe("connectionFailureFromError -32001 timeout", () => {
  it("maps McpError with code -32001 to timeout reason", () => {
    const timeoutError = new McpError(ErrorCode.RequestTimeout, "Request timed out");
    const failure = connectionFailureFromError(timeoutError);
    expect(failure.reason).toBe("timeout");
    expect(failure.message).toContain("Request timed out");
    expect(failure.retryable).toBe(true);
  });

  it("keeps unknown reason for other McpError codes", () => {
    const otherError = new McpError(ErrorCode.InternalError, "Internal error");
    const failure = connectionFailureFromError(otherError);
    expect(failure.reason).toBe("unknown");
  });
});
