// [spring-ai-mcp-inspector PATCH] owner-session isolation, auth-profile, D3
// structured error banner tests, plus status-text and Reset session button
// tests, plus structured per-phase timeout banner tests.
// jsdom lacks MediaQueryList; useTheme calls window.matchMedia on mount.

import { fireEvent, render, screen } from "@testing-library/react";
import "@testing-library/jest-dom";
import Sidebar from "../Sidebar";
import { TooltipProvider } from "@/components/ui/tooltip";
import { DEFAULT_INSPECTOR_CONFIG } from "@/lib/constants";
import { parseConnectFailureResponse } from "@/lib/connectionErrors";
import type { ConnectFailure, ProxyErrorDto } from "@/lib/connectionErrors";
import { LoggingLevel } from "@modelcontextprotocol/sdk/types.js";
// [spring-ai-mcp-inspector PATCH] Saved connections (#121).
import type { SavedConnection } from "@/lib/types/savedConnection";

// [spring-ai-mcp-inspector PATCH] Shared toast mock so the issue #329 tests
// can assert the toast description and the dismiss-across-retries lifecycle.
const mockToast = jest.fn();
const mockToastDismiss = jest.fn();
jest.mock("@/lib/hooks/useToast", () => ({
  useToast: () => ({ toast: mockToast }),
}));

beforeEach(() => {
  mockToast.mockReset();
  mockToastDismiss.mockReset();
  mockToast.mockImplementation(() => ({ dismiss: mockToastDismiss }));
});

beforeAll(() => {
  window.matchMedia =
    window.matchMedia ||
    ((query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }));
});

const baseProps = {
  connectionStatus: "disconnected" as const,
  connectionError: null,
  authError: null,
  transportType: "streamable-http" as const,
  setTransportType: jest.fn(),
  command: "",
  setCommand: jest.fn(),
  args: "",
  setArgs: jest.fn(),
  sseUrl: "http://localhost:9999/mcp",
  setSseUrl: jest.fn(),
  env: {},
  setEnv: jest.fn(),
  customHeaders: [],
  setCustomHeaders: jest.fn(),
  oauthClientId: "",
  setOauthClientId: jest.fn(),
  oauthClientSecret: "",
  setOauthClientSecret: jest.fn(),
  oauthScope: "",
  setOauthScope: jest.fn(),
  onConnect: jest.fn(),
  onDisconnect: jest.fn(),
  onResetSession: jest.fn(),
  logLevel: "debug" as LoggingLevel,
  sendLogLevelRequest: jest.fn(),
  loggingSupported: false,
  config: DEFAULT_INSPECTOR_CONFIG,
  setConfig: jest.fn(),
  connectionType: "proxy" as const,
  setConnectionType: jest.fn(),
  serverImplementation: null,
  // [spring-ai-mcp-inspector PATCH] Saved connections (#121).
  savedConnections: [],
  activeConnectionId: undefined,
  onSaveConnection: jest.fn() as (name: string) => SavedConnection,
  onDeleteConnection: jest.fn(),
  onSelectConnection: jest.fn(),
};

describe("Sidebar connect-failure alert", () => {
  type SidebarTestProps = Partial<
    Omit<typeof baseProps, "connectionError" | "connectionStatus">
  > & {
    connectionError?: ConnectFailure | null;
    connectionStatus?: string;
  };
  const renderSidebar = (props: SidebarTestProps = {}) =>
    render(
      <TooltipProvider>
        <Sidebar {...baseProps} {...props} />
      </TooltipProvider>,
    );

  it("renders nothing when there is no connection error", () => {
    renderSidebar();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("renders a role=alert with the failure cause exactly once (issue #329)", () => {
    // Exact wire shape for a dead URL through the proxy: MCP_CONNECT_FAILED /
    // connection_refused with the generic classified message from
    // ProxyConnectFailure.classify.
    renderSidebar({
      connectionError: {
        code: "MCP_CONNECT_FAILED",
        reason: "connection_refused",
        message: "connection to the MCP server was refused",
        retryable: true,
      },
    });

    const alert = screen.getByRole("alert");
    expect(alert).toHaveTextContent("Connection refused");
    expect((alert.textContent?.match(/Connection refused/g) ?? []).length).toBe(
      1,
    );
    // The classified proxy message restates the label; rendering it would
    // duplicate the refusal cause.
    expect(alert).not.toHaveTextContent(
      "connection to the MCP server was refused",
    );
    expect(screen.getByTestId("retry-connect-button")).toBeInTheDocument();
  });

  it("renders a DNS reason for dns failures", () => {
    renderSidebar({
      connectionError: {
        code: "MCP_CONNECT_FAILED",
        reason: "dns",
        message: "Unknown host: nowhere.example",
        retryable: true,
      },
    });

    expect(screen.getByRole("alert")).toHaveTextContent(
      "Cannot resolve host",
    );
  });

  it("re-triggers connect when Retry is clicked", () => {
    const onConnect = jest.fn();
    renderSidebar({
      onConnect,
      connectionError: {
        code: "MCP_CONNECT_FAILED",
        reason: "timeout",
        message: "Connection timed out after 5000ms",
        retryable: true,
      },
    });

    fireEvent.click(screen.getByTestId("retry-connect-button"));
    expect(onConnect).toHaveBeenCalledTimes(1);
  });

  it("renders a dedicated amber unauthorized banner for 401", () => {
    renderSidebar({
      connectionError: {
        code: "MCP_CONNECT_FAILED",
        reason: "unauthorized",
        message: "Server rejected token: invalid",
        retryable: true,
      },
    });

    const alert = screen.getByRole("alert");
    expect(alert).toHaveTextContent("Authentication Required");
    expect(alert).toHaveTextContent("X-MCP-Inspector-Auth");
    expect(alert).toHaveTextContent("server log or configuration");
    expect(alert).toHaveTextContent("invalid");
    // Still has a Retry button
    expect(screen.getByTestId("retry-connect-button")).toBeInTheDocument();
  });

  describe("structured timeout banner", () => {
    it("renders phase name and budget breakdown for structured timeout", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          message: "connection initialize timed out after 15234ms of 30000ms budget",
          retryable: true,
          phase: "initialize",
          elapsedMs: 15234,
          budgetMs: 30000,
        },
      });

      const alert = screen.getByRole("alert");
      expect(alert).toHaveTextContent("Connection timed out");
      expect(alert).toHaveTextContent("MCP initialize");
      expect(alert).toHaveTextContent("15.2s of 30.0s");
    });

    it("renders connect phase timeout correctly", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          message: "connection connect timed out after 5432ms of 10000ms budget",
          retryable: true,
          phase: "connect",
          elapsedMs: 5432,
          budgetMs: 10000,
        },
      });

      const alert = screen.getByRole("alert");
      expect(alert).toHaveTextContent("Transport connect");
      expect(alert).toHaveTextContent("5.4s of 10.0s");
    });

    it("renders timeout without phase data as generic timeout banner", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          message: "connection to the MCP server timed out",
          retryable: true,
        },
      });

      const alert = screen.getByRole("alert");
      expect(alert).toHaveTextContent("Failed to connect to the MCP server");
      expect(alert).toHaveTextContent("POST /mcp request timed out");
      // The classified proxy message restates the label (issue #329).
      expect(alert).not.toHaveTextContent(
        "connection to the MCP server timed out",
      );
      // No phase-specific content
      expect(alert).not.toHaveTextContent("Transport connect");
      expect(alert).not.toHaveTextContent("MCP initialize");
    });

    it("renders the structured banner for the real proxy timeout payload end-to-end", async () => {
      // Byte-for-byte wire shape from ProxyConnectionBudgetsTests
      // (ProxyConnectionBudgets.timeoutBody): the timeout arrives as
      // MCP_CONNECT_FAILED with reason "timeout" plus phase numbers, not as
      // a separate connection_timeout code. Parsed here and fed to the
      // sidebar the same way useConnection does.
      const response = {
        clone: () => ({
          json: async () => ({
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
        }),
      } as unknown as Response;

      const failure = await parseConnectFailureResponse(response);
      expect(failure?.phase).toBe("connect");
      expect(failure?.elapsedMs).toBe(1234);
      expect(failure?.budgetMs).toBe(1000);

      renderSidebar({ connectionError: failure });
      const alert = screen.getByRole("alert");
      expect(alert).toHaveTextContent("Connection timed out");
      expect(alert).toHaveTextContent("Transport connect");
      expect(alert).toHaveTextContent("1.2s of 1.0s");
    });

    it("still shows the Retry button alongside the timeout detail", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          message: "Timed out",
          retryable: true,
          phase: "initialize",
          elapsedMs: 15000,
          budgetMs: 30000,
        },
      });

      // Retry button still present
      expect(screen.getByTestId("retry-connect-button")).toBeInTheDocument();
      fireEvent.click(screen.getByTestId("retry-connect-button"));
      expect(baseProps.onConnect).toHaveBeenCalled();
    });
  });

  describe("sidebar status text (connectionStatus === error)", () => {
    const statusTextProps = { connectionStatus: "error" as const };

    it('shows "proxy token is correct" for unauthorized', () => {
      renderSidebar({
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "unauthorized",
          message: "Server rejected token",
          retryable: true,
        },
      });
      expect(screen.getByText(/proxy token is correct/i)).toBeInTheDocument();
    });

    it("does NOT mention token for connection_refused", () => {
      renderSidebar({
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "connection_refused",
          message: "Connection refused",
          retryable: true,
        },
      });
      expect(screen.getByText(/URL is reachable/i)).toBeInTheDocument();
      expect(screen.queryByText(/proxy token/i)).not.toBeInTheDocument();
    });

    it("does NOT mention token for dns", () => {
      renderSidebar({
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "dns",
          message: "Unknown host",
          retryable: true,
        },
      });
      expect(screen.getByText(/URL is reachable/i)).toBeInTheDocument();
      expect(screen.queryByText(/proxy token/i)).not.toBeInTheDocument();
    });

    it("does NOT mention token for timeout", () => {
      renderSidebar({
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          message: "Timed out",
          retryable: true,
        },
      });
      expect(screen.getByText(/not responding/i)).toBeInTheDocument();
      expect(screen.queryByText(/proxy token/i)).not.toBeInTheDocument();
    });

    it("does NOT mention token for unknown", () => {
      renderSidebar({
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "unknown",
          message: "Something went wrong",
          retryable: true,
        },
      });
      expect(screen.getByText(/MCP server is running/i)).toBeInTheDocument();
      expect(screen.queryByText(/proxy token/i)).not.toBeInTheDocument();
    });

    // [spring-ai-mcp-inspector PATCH] Reset session button tests.
    it("shows Reset session button for timeout errors", () => {
      renderSidebar({
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          message: "Connection timed out after 5000ms",
          retryable: true,
        },
      });

      expect(screen.getByTestId("reset-session-button")).toBeInTheDocument();
      expect(screen.getByTestId("retry-connect-button")).toBeInTheDocument();
    });

    it("does not show Reset session button for non-timeout errors", () => {
      renderSidebar({
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "connection_refused",
          message: "Connection refused: connect ECONNREFUSED",
          retryable: true,
        },
      });

      expect(
        screen.queryByTestId("reset-session-button"),
      ).not.toBeInTheDocument();
      expect(screen.getByTestId("retry-connect-button")).toBeInTheDocument();
    });

    it("calls onResetSession when Reset session is clicked", () => {
      const onResetSession = jest.fn();
      renderSidebar({
        onResetSession,
        ...statusTextProps,
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "timeout",
          message: "Connection timed out after 5000ms",
          retryable: true,
        },
      });

      fireEvent.click(screen.getByTestId("reset-session-button"));
      expect(onResetSession).toHaveBeenCalledTimes(1);
    });
  });

  // [spring-ai-mcp-inspector PATCH] Issue #329: the connect-failure surfaces
  // show the refusal cause once, and a new connect attempt replaces or
  // dismisses the previous failure toast (PR #166 lifecycle, pinned here).
  describe("issue #329: cause dedupe and toast lifecycle", () => {
    it("keeps the message for unknown, which has no label", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "unknown",
          message: "Failed to fetch",
          retryable: true,
        },
      });

      expect(screen.getByRole("alert")).toHaveTextContent("Failed to fetch");
    });

    it("keeps the value-safe rejection detail for invalid_request", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "invalid_request",
          message: "Restricted custom header name: x-debug",
          retryable: false,
        },
      });

      const alert = screen.getByRole("alert");
      expect(alert).toHaveTextContent(
        "Server rejected the request: check the custom headers",
      );
      expect(alert).toHaveTextContent("Restricted custom header name: x-debug");
    });

    it("shows the single cause in the toast description", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "connection_refused",
          message: "connection to the MCP server was refused",
          retryable: true,
        },
      });

      expect(mockToast).toHaveBeenCalledTimes(1);
      expect(mockToast.mock.calls[0][0]).toEqual(
        expect.objectContaining({
          title: "Connection Failed",
          description: "Connection refused",
        }),
      );
    });

    it("keeps detail in the toast description for unknown", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "unknown",
          message: "Failed to fetch",
          retryable: true,
        },
      });

      expect(mockToast.mock.calls[0][0]).toEqual(
        expect.objectContaining({ description: "Failed to fetch" }),
      );
    });

    it("does not repeat the generic unknown sentence in the alert (issue #454)", () => {
      // Wire shape for an unclassified proxy failure: ProxyConnectFailure
      // sends reason=unknown with the lowercase sentence, and the alert
      // heading already states the same fact capitalized.
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "unknown",
          message: "failed to connect to the MCP server",
          retryable: true,
        },
      });

      const alert = screen.getByRole("alert");
      expect(alert).toHaveTextContent("Failed to connect to the MCP server");
      // Case-sensitive needle: the lowercase detail sentence must be gone,
      // only the heading occurrence remains.
      expect(alert).not.toHaveTextContent(
        "failed to connect to the MCP server",
      );
    });

    it("drops the duplicated sentence from the toast description for generic unknown (issue #454)", () => {
      renderSidebar({
        connectionError: {
          code: "MCP_CONNECT_FAILED",
          reason: "unknown",
          message: "failed to connect to the MCP server",
          retryable: true,
        },
      });

      expect(mockToast).toHaveBeenCalledTimes(1);
      // No label and no detail for a generic unknown: the description is
      // empty instead of repeating the toast title's cause.
      expect(mockToast.mock.calls[0][0]).toEqual(
        expect.objectContaining({ description: "" }),
      );
    });

    it("dismisses the failure toast when the error clears (new Connect)", () => {
      // connect() clears connectionError at the start of a new attempt
      // (useConnection), and that clear must dismiss the previous failure
      // toast instead of leaving it on screen across retries.
      const failure: ConnectFailure = {
        code: "MCP_CONNECT_FAILED",
        reason: "connection_refused",
        message: "connection to the MCP server was refused",
        retryable: true,
      };
      const view = render(
        <TooltipProvider>
          <Sidebar {...baseProps} connectionError={failure} />
        </TooltipProvider>,
      );
      expect(mockToast).toHaveBeenCalledTimes(1);

      view.rerender(
        <TooltipProvider>
          <Sidebar {...baseProps} connectionError={null} />
        </TooltipProvider>,
      );

      expect(mockToastDismiss).toHaveBeenCalledTimes(1);
    });

    it("replaces the previous toast when a new connect fails with a different cause", () => {
      const view = render(
        <TooltipProvider>
          <Sidebar
            {...baseProps}
            connectionError={{
              code: "MCP_CONNECT_FAILED",
              reason: "connection_refused",
              message: "connection to the MCP server was refused",
              retryable: true,
            }}
          />
        </TooltipProvider>,
      );
      view.rerender(
        <TooltipProvider>
          <Sidebar
            {...baseProps}
            connectionError={{
              code: "MCP_CONNECT_FAILED",
              reason: "dns",
              message: "could not resolve the MCP server host name",
              retryable: true,
            }}
          />
        </TooltipProvider>,
      );

      // One dismiss for the first toast, then a fresh toast for the new
      // failure: consecutive failures never stack.
      expect(mockToastDismiss).toHaveBeenCalledTimes(1);
      expect(mockToast).toHaveBeenCalledTimes(2);
      expect(mockToast.mock.calls[1][0]).toEqual(
        expect.objectContaining({ description: "Cannot resolve host" }),
      );
    });
  });
});

// [spring-ai-mcp-inspector PATCH] D3 structured error banner tests (issue #54):
// regression tests for the authError state rendering in the Sidebar.
describe("Sidebar D3 auth error banner", () => {
  const mockDto: ProxyErrorDto = {
    status: 401,
    code: "unauthorized",
    reason: "The MCP server rejected the request as unauthenticated.",
    guidance: "Verify the token/API key.",
    url: "https://server:8443/mcp",
  };

  type SidebarTestProps = Partial<
    Omit<typeof baseProps, "connectionError" | "authError">
  > & {
    connectionError?: ConnectFailure | null;
    authError?: ProxyErrorDto | null;
  };

  const renderSidebar = (props: SidebarTestProps = {}) =>
    render(
      <TooltipProvider>
        <Sidebar {...baseProps} {...props} />
      </TooltipProvider>,
    );

  it("renders the D3 banner when authError is provided", () => {
    renderSidebar({ authError: mockDto });

    const banner = screen.getByTestId("connection-error-dto");
    expect(banner).toBeInTheDocument();
    expect(banner).toHaveTextContent("401 unauthorized");
    expect(banner).toHaveTextContent(
      "The MCP server rejected the request as unauthenticated.",
    );
    expect(banner).toHaveTextContent("Verify the token/API key.");
    expect(banner).toHaveTextContent("https://server:8443/mcp");
  });

  it("does not render the D3 banner when authError is null", () => {
    renderSidebar({ authError: null });

    expect(
      screen.queryByTestId("connection-error-dto"),
    ).not.toBeInTheDocument();
  });

  it("does not render the D3 banner when authError is undefined", () => {
    renderSidebar();

    expect(
      screen.queryByTestId("connection-error-dto"),
    ).not.toBeInTheDocument();
  });

  it("renders a D3 banner without url when the DTO has no url", () => {
    const dtoWithoutUrl: ProxyErrorDto = {
      status: 403,
      code: "forbidden",
      reason: "Access denied",
      guidance: "Check your permissions.",
    };

    renderSidebar({ authError: dtoWithoutUrl });

    const banner = screen.getByTestId("connection-error-dto");
    expect(banner).toHaveTextContent("403 forbidden");
    expect(banner).toHaveTextContent("Access denied");
    expect(banner).toHaveTextContent("Check your permissions.");
    expect(banner).not.toHaveTextContent("URL:");
  });

  it("renders the D3 banner alongside the connection error amber banner when both are present", () => {
    renderSidebar({
      authError: mockDto,
      connectionError: {
        code: "MCP_CONNECT_FAILED",
        reason: "unauthorized",
        message: "Fork server 401",
        retryable: true,
      },
    });

    expect(screen.getByTestId("connection-error-dto")).toBeInTheDocument();
    const alerts = screen.getAllByRole("alert");
    expect(alerts.length).toBe(2);
    expect(alerts[0]).toHaveTextContent("Authentication Required");
  });
});
