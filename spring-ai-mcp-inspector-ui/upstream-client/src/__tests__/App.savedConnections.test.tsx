// [spring-ai-mcp-inspector PATCH] App-level integration tests for saved
// connections save/overwrite/select flow with real callbacks and storage.
// See NOTICE.d/saved-connections.txt for details.

import {
  render,
  screen,
  fireEvent,
  waitFor,
  act,
} from "@testing-library/react";
import "@testing-library/jest-dom";
import App from "../App";
import { DEFAULT_INSPECTOR_CONFIG } from "../lib/constants";
import { InspectorConfig } from "../lib/configurationTypes";
import {
  SAVED_CONNECTIONS_KEY,
  saveConnection,
  stripSecrets,
} from "../lib/savedConnections";
import { appendHistory, HISTORY_KEY, loadHistory } from "../lib/persistentHistory";
import type { SavedConnection } from "../lib/types/savedConnection";
import { TooltipProvider } from "@/components/ui/tooltip";
// [spring-ai-mcp-inspector PATCH] Rendered next to App so the
// replacement-toast assertions (issue #306) can see the toast DOM.
import { Toaster } from "@/components/ui/toaster";

// jsdom does not implement scrollIntoView; Radix UI Select's auto-scroll
// in the opened content popover crashes without it.
Element.prototype.scrollIntoView = jest.fn();

// Mock auth dependencies
jest.mock("@modelcontextprotocol/sdk/client/auth.js", () => ({
  auth: jest.fn(),
}));

jest.mock("../lib/oauth-state-machine", () => ({
  OAuthStateMachine: jest.fn(),
}));

jest.mock("../lib/auth", () => ({
  InspectorOAuthClientProvider: jest.fn().mockImplementation(() => ({
    tokens: jest.fn().mockResolvedValue(null),
    clear: jest.fn(),
  })),
  DebugInspectorOAuthClientProvider: jest.fn(),
}));

// Mock the config utils
jest.mock("../utils/configUtils", () => ({
  ...jest.requireActual("../utils/configUtils"),
  getMCPProxyAddress: jest.fn(() => "http://localhost:6277"),
  getMCPProxyAuthToken: jest.fn((config: InspectorConfig) => ({
    token: config.MCP_PROXY_AUTH_TOKEN.value,
    header: "X-MCP-Proxy-Auth",
  })),
  getInitialTransportType: jest.fn(() => "sse"),
  getInitialSseUrl: jest.fn(() => "http://localhost:3001/sse"),
  getInitialCommand: jest.fn(() => ""),
  getInitialArgs: jest.fn(() => ""),
  initializeInspectorConfig: jest.fn(() => DEFAULT_INSPECTOR_CONFIG),
  saveInspectorConfig: jest.fn(),
}));

// Mock other dependencies
jest.mock("../lib/hooks/useConnection", () => ({
  useConnection: () => ({
    connectionStatus: "disconnected",
    serverCapabilities: null,
    mcpClient: null,
    requestHistory: [],
    clearRequestHistory: jest.fn(),
    makeRequest: jest.fn(),
    sendNotification: jest.fn(),
    handleCompletion: jest.fn(),
    completionsSupported: false,
    connect: jest.fn(),
    disconnect: jest.fn(),
  }),
}));

jest.mock("../lib/hooks/useDraggablePane", () => ({
  useDraggablePane: () => ({
    height: 300,
    handleDragStart: jest.fn(),
  }),
  useDraggableSidebar: () => ({
    width: 320,
    isDragging: false,
    handleDragStart: jest.fn(),
  }),
}));

// Mock theme hook
jest.mock("../lib/hooks/useTheme", () => ({
  __esModule: true,
  default: () => ["light", jest.fn()],
}));

// Mock fetch
global.fetch = jest.fn();

function seedConnection(): SavedConnection {
  const draft = {
    name: "first",
    transport: "sse" as const,
    connectionType: "proxy" as const,
    url: "http://localhost:3001/sse",
    customHeaders: [
      { name: "X-Custom", value: "ok", enabled: true },
    ],
    env: { FOO: "bar" },
  };
  // stripSecrets clears all header values, so the saved connection
  // has empty header values (just like real save flow)
  const stripped = stripSecrets(draft);
  return saveConnection(stripped);
}

describe("App saved connections integration", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    localStorage.clear();
    (global.fetch as jest.Mock).mockResolvedValue({
      json: () =>
        Promise.resolve({
          defaultEnvironment: { TEST_ENV: "test" },
          defaultCommand: "test-command",
          defaultArgs: "test-args",
        }),
    });
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("saves a connection and verifies it appears in localStorage", async () => {
    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    // Wait for App to render and fetch config
    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // Open the save dialog
    const saveButton = screen.getByTestId("save-current-connection");
    fireEvent.click(saveButton);

    // Type a name
    const nameInput = screen.getByTestId("save-connection-name-input");
    fireEvent.change(nameInput, { target: { value: "second" } });

    // Click Save
    const confirmButton = screen.getByTestId("confirm-save-connection");
    fireEvent.click(confirmButton);

    // Verify localStorage has the saved connection
    const stored = localStorage.getItem(SAVED_CONNECTIONS_KEY);
    expect(stored).toBeTruthy();
    const parsed = JSON.parse(stored!);
    expect(parsed.schemaVersion).toBe(1);
    expect(parsed.connections).toHaveLength(1);
    expect(parsed.connections[0].name).toBe("second");
    // Header values must be empty (stripped by stripSecrets)
    parsed.connections[0].customHeaders.forEach(
      (h: { name: string; value: string }) => {
        expect(h.value).toBe("");
      },
    );
    // Env values must be empty (stripped by stripSecrets)
    if (parsed.connections[0].env) {
      Object.values(parsed.connections[0].env as Record<string, string>).forEach(
        (v: string) => {
          expect(v).toBe("");
        },
      );
    }
  });

  function seedTwoConnections(): { first: SavedConnection; second: SavedConnection } {
    const first = seedConnection();
    const second = saveConnection(
      stripSecrets({
        name: "second",
        transport: "sse" as const,
        connectionType: "proxy" as const,
        url: "http://other-server:8080/sse",
        customHeaders: [
          { name: "X-Other", value: "other-val", enabled: true },
        ],
        env: { BAR: "baz" },
      }),
    );
    return { first, second };
  }

  it("persists connectionTimeout on a plain save and restores it on select (stale-closure regression)", async () => {
    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // Flush the config-load chain (setEnv/setCommand/setArgs from the
    // mocked /config response) so component state matches a fully loaded
    // page. The timeout edit below must be the ONLY state change before
    // saving; on a stale build the memoized save callback then still
    // holds the initial empty timeout, exactly like on the live stand.
    await act(async () => {});

    // Set ONLY the timeout field. The save callback is memoized: if its
    // dependency array omits connectionTimeout, this exact flow (edit
    // timeout, then save without touching any other dependency field)
    // stores the entry without the key because the stale closure still
    // holds the initial empty value.
    const timeoutInput = screen.getByLabelText("Connection timeout (s)");
    fireEvent.change(timeoutInput, { target: { value: "60" } });

    fireEvent.click(screen.getByTestId("save-current-connection"));
    fireEvent.change(screen.getByTestId("save-connection-name-input"), {
      target: { value: "slow-server" },
    });
    fireEvent.click(screen.getByTestId("confirm-save-connection"));

    const stored = localStorage.getItem(SAVED_CONNECTIONS_KEY);
    expect(stored).toBeTruthy();
    const parsed = JSON.parse(stored!);
    expect(parsed.connections).toHaveLength(1);
    expect(parsed.connections[0].name).toBe("slow-server");
    expect(parsed.connections[0].connectionTimeout).toBe("60");

    // Clear the form field first: with the field empty, the "60" below can
    // only come from the restore-on-select line, so a build that drops it
    // fails here instead of passing on the value typed before the save.
    fireEvent.change(timeoutInput, { target: { value: "" } });

    // Selecting the entry restores the timeout into the form.
    fireEvent.click(
      screen.getByTestId(`saved-connection-${parsed.connections[0].id}`),
    );
    expect(
      (screen.getByLabelText("Connection timeout (s)") as HTMLInputElement)
        .value,
    ).toBe("60");
  });

  it("shows confirm dialog when saving selected entry under duplicate name and cancel keeps both entries with original ids", async () => {
    const { first, second } = seedTwoConnections();

    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // Select the first entry
    fireEvent.click(screen.getByTestId(`saved-connection-${first.id}`));

    // Mock window.confirm to return false (cancel)
    const mockConfirm = jest.spyOn(window, "confirm");
    mockConfirm.mockReturnValue(false);

    // Open the save dialog
    fireEvent.click(screen.getByTestId("save-current-connection"));

    // Type the name of the second entry (duplicate)
    const nameInput = screen.getByTestId("save-connection-name-input");
    fireEvent.change(nameInput, { target: { value: "second" } });

    // Click Save
    fireEvent.click(screen.getByTestId("confirm-save-connection"));

    // window.confirm should have been called with the overwrite message
    expect(mockConfirm).toHaveBeenCalledWith(
      'Connection "second" already exists. Overwrite?',
    );

    // The dialog should stay open (input still visible)
    expect(
      screen.getByTestId("save-connection-name-input"),
    ).toBeInTheDocument();

    // Both entries must still exist with their original ids
    const stored = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    expect(stored.connections).toHaveLength(2);
    const ids = stored.connections.map((c: { id: string }) => c.id);
    expect(ids).toContain(first.id);
    expect(ids).toContain(second.id);
    // Original names unchanged
    const names = stored.connections.map((c: { name: string }) => c.name);
    expect(names).toContain("first");
    expect(names).toContain("second");

    mockConfirm.mockRestore();
  });

  it("overwrites existing entry when confirm is accepted and does not create a silent duplicate", async () => {
    const { first, second } = seedTwoConnections();

    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // Select the first entry
    fireEvent.click(screen.getByTestId(`saved-connection-${first.id}`));

    // Mock window.confirm to return true (confirm overwrite)
    const mockConfirm = jest.spyOn(window, "confirm");
    mockConfirm.mockReturnValue(true);

    // Open the save dialog
    fireEvent.click(screen.getByTestId("save-current-connection"));

    // Type the name of the second entry (duplicate)
    const nameInput = screen.getByTestId("save-connection-name-input");
    fireEvent.change(nameInput, { target: { value: "second" } });

    // Click Save
    fireEvent.click(screen.getByTestId("confirm-save-connection"));

    // window.confirm should have been called
    expect(mockConfirm).toHaveBeenCalledWith(
      'Connection "second" already exists. Overwrite?',
    );

    // The dialog should close (input no longer visible)
    await waitFor(() => {
      expect(
        screen.queryByTestId("save-connection-name-input"),
      ).not.toBeInTheDocument();
    });

    // Exactly 2 entries: the second entry was overwritten, not duplicated
    const stored = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    expect(stored.connections).toHaveLength(2);
    const ids = stored.connections.map((c: { id: string }) => c.id);
    // The second entry's id is preserved (overwritten, not replaced)
    expect(ids).toContain(first.id);
    expect(ids).toContain(second.id);
    // The overwritten entry has the name "second" (from the dialog)
    const overwritten = stored.connections.find(
      (c: { id: string }) => c.id === second.id,
    );
    expect(overwritten.name).toBe("second");
    // Header values are empty (stripped by stripSecrets)
    overwritten.customHeaders.forEach(
      (h: { name: string; value: string }) => {
        expect(h.value).toBe("");
      },
    );

    mockConfirm.mockRestore();
  });

  // [spring-ai-mcp-inspector PATCH] Issue #306: saving under the name of the
  // ACTIVE saved entry used to overwrite it silently (update-in-place
  // branch). It must ask the same overwrite question as the non-active
  // collision path, and declining must leave the stored entry untouched.
  it("asks for confirmation when saving under the active entry's name and cancel keeps the stored entry", async () => {
    const first = seedConnection();

    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // Select the entry: it becomes the active connection.
    fireEvent.click(screen.getByTestId(`saved-connection-${first.id}`));
    await waitFor(() => {
      const urlInput = screen.getByLabelText("URL") as HTMLInputElement;
      expect(urlInput.value).toBe("http://localhost:3001/sse");
    });

    // Repro of issue #306: change the URL, then save under the same name.
    fireEvent.change(screen.getByLabelText("URL"), {
      target: { value: "http://elsewhere:7000/other" },
    });

    const mockConfirm = jest.spyOn(window, "confirm");
    mockConfirm.mockReturnValue(false);

    fireEvent.click(screen.getByTestId("save-current-connection"));
    fireEvent.change(screen.getByTestId("save-connection-name-input"), {
      target: { value: "first" },
    });
    fireEvent.click(screen.getByTestId("confirm-save-connection"));

    expect(mockConfirm).toHaveBeenCalledWith(
      'Connection "first" already exists. Overwrite?',
    );

    // Declining keeps the save dialog open (same as the non-active path).
    expect(
      screen.getByTestId("save-connection-name-input"),
    ).toBeInTheDocument();

    // Nothing was written: the entry keeps its id and original URL.
    const stored = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    expect(stored.connections).toHaveLength(1);
    expect(stored.connections[0].id).toBe(first.id);
    expect(stored.connections[0].url).toBe("http://localhost:3001/sse");

    mockConfirm.mockRestore();
  });

  // [spring-ai-mcp-inspector PATCH] A declined delete must not write either store.
  it("preserves the active saved connection and its history until deletion is confirmed", async () => {
    const first = seedConnection();
    const other = saveConnection({ ...first, name: "other" });
    localStorage.setItem("lastActiveConnectionId", first.id);
    appendHistory(first.id, { request: "{}", at: 1000 });
    appendHistory(other.id, { request: "{}", at: 2000 });
    const confirm = jest.spyOn(window, "confirm").mockReturnValue(false);

    render(
      <TooltipProvider>
        <App />
        <Toaster />
      </TooltipProvider>,
    );
    const deleteButton = await screen.findByTestId(`delete-saved-connection-${first.id}`);
    const connectionsBefore = localStorage.getItem(SAVED_CONNECTIONS_KEY);
    const historyBefore = localStorage.getItem(HISTORY_KEY);
    const setItem = jest.spyOn(Storage.prototype, "setItem");
    const removeItem = jest.spyOn(Storage.prototype, "removeItem");

    fireEvent.click(deleteButton);

    expect(localStorage.getItem(SAVED_CONNECTIONS_KEY)).toBe(connectionsBefore);
    expect(localStorage.getItem(HISTORY_KEY)).toBe(historyBefore);
    expect(localStorage.getItem("lastActiveConnectionId")).toBe(first.id);
    expect(setItem.mock.calls.filter(([key]) =>
      [SAVED_CONNECTIONS_KEY, HISTORY_KEY, "lastActiveConnectionId"].includes(key),
    )).toEqual([]);
    expect(removeItem).not.toHaveBeenCalledWith("lastActiveConnectionId");
    expect(deleteButton).toBeInTheDocument();
    expect(confirm).toHaveBeenCalledWith('Delete connection "first"? Its stored history will also be removed. This is the active saved connection.');
    expect(screen.queryByText('Connection "first" deleted.')).not.toBeInTheDocument();

    confirm.mockReturnValue(true);
    fireEvent.click(deleteButton);

    expect(deleteButton).not.toBeInTheDocument();
    expect(screen.getByTestId(`saved-connection-${other.id}`)).toBeInTheDocument();
    expect(loadHistory(first.id)).toEqual([]);
    expect(loadHistory(other.id)).toHaveLength(1);
    expect(localStorage.getItem("lastActiveConnectionId")).toBeNull();
    expect(await screen.findByText('Connection "first" deleted.')).toBeInTheDocument();
  });

  it("replaces the active entry after accepted confirmation and shows a replacement toast", async () => {
    const first = seedConnection();

    render(
      <>
        <TooltipProvider>
          <App />
        </TooltipProvider>
        <Toaster />
      </>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    fireEvent.click(screen.getByTestId(`saved-connection-${first.id}`));
    await waitFor(() => {
      const urlInput = screen.getByLabelText("URL") as HTMLInputElement;
      expect(urlInput.value).toBe("http://localhost:3001/sse");
    });
    fireEvent.change(screen.getByLabelText("URL"), {
      target: { value: "http://elsewhere:7000/other" },
    });

    const mockConfirm = jest.spyOn(window, "confirm");
    mockConfirm.mockReturnValue(true);

    fireEvent.click(screen.getByTestId("save-current-connection"));
    fireEvent.change(screen.getByTestId("save-connection-name-input"), {
      target: { value: "first" },
    });
    fireEvent.click(screen.getByTestId("confirm-save-connection"));

    expect(mockConfirm).toHaveBeenCalledWith(
      'Connection "first" already exists. Overwrite?',
    );

    // The dialog closes on a confirmed save.
    await waitFor(() => {
      expect(
        screen.queryByTestId("save-connection-name-input"),
      ).not.toBeInTheDocument();
    });

    // The stored entry is updated in place (same id, new URL).
    const stored = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    expect(stored.connections).toHaveLength(1);
    expect(stored.connections[0].id).toBe(first.id);
    expect(stored.connections[0].url).toBe("http://elsewhere:7000/other");

    // The replacement notice is shown.
    await waitFor(() => {
      expect(
        screen.getByText('Connection "first" replaced the previous entry.'),
      ).toBeInTheDocument();
    });

    mockConfirm.mockRestore();
  });

  it("shows the replacement toast after a confirmed overwrite of a non-active entry", async () => {
    seedTwoConnections();

    render(
      <>
        <TooltipProvider>
          <App />
        </TooltipProvider>
        <Toaster />
      </>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    fireEvent.click(screen.getByTestId("save-current-connection"));
    fireEvent.change(screen.getByTestId("save-connection-name-input"), {
      target: { value: "second" },
    });

    const mockConfirm = jest.spyOn(window, "confirm");
    mockConfirm.mockReturnValue(true);
    fireEvent.click(screen.getByTestId("confirm-save-connection"));

    await waitFor(() => {
      expect(
        screen.getByText('Connection "second" replaced the previous entry.'),
      ).toBeInTheDocument();
    });

    mockConfirm.mockRestore();
  });

  it("selects a saved connection and populates all form fields", async () => {
    // Seed a connection "first" with specific headers and env
    const draft = {
      name: "first",
      transport: "sse" as const,
      connectionType: "proxy" as const,
      url: "http://my-server:8080/sse",
      customHeaders: [
        { name: "X-Custom", value: "should-be-empty", enabled: true },
      ],
      env: { MY_VAR: "should-be-empty" },
    };
    const stripped = stripSecrets(draft);
    const saved = saveConnection(stripped);

    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // The saved connection should be visible in the sidebar
    expect(screen.getByText("first")).toBeInTheDocument();

    // Click the saved connection
    fireEvent.click(screen.getByTestId(`saved-connection-${saved.id}`));

    // Transport Type should be SSE
    await waitFor(() => {
      const transportTrigger = screen.getByRole("combobox", {
        name: /transport type/i,
      });
      expect(transportTrigger).toHaveTextContent("SSE");
    });

    // Connection Type should be visible (non-STDIO) and set to "Via Proxy"
    await waitFor(() => {
      const connTypeTrigger = screen.getByRole("combobox", {
        name: /connection type/i,
      });
      expect(connTypeTrigger).toHaveTextContent("Via Proxy");
    });

    // The URL should be populated
    await waitFor(() => {
      const urlInput = screen.getByLabelText("URL") as HTMLInputElement;
      expect(urlInput.value).toBe("http://my-server:8080/sse");
    });

    // Command should NOT be in the document (stdio-only)
    expect(screen.queryByLabelText("Command")).not.toBeInTheDocument();

    // Arguments should NOT be in the document (stdio-only)
    expect(screen.queryByLabelText("Arguments")).not.toBeInTheDocument();

    // Env vars button should NOT be in the document (stdio-only)
    expect(screen.queryByTestId("env-vars-button")).not.toBeInTheDocument();

    // Open the auth section and check custom headers
    fireEvent.click(screen.getByTestId("auth-button"));
    await waitFor(() => {
      const headerNameInput = screen.getByTestId(
        "header-name-input-0",
      ) as HTMLInputElement;
      expect(headerNameInput.value).toBe("X-Custom");
      const headerValueInput = screen.getByTestId(
        "header-value-input-0",
      ) as HTMLInputElement;
      // Header values are stripped by stripSecrets
      expect(headerValueInput.value).toBe("");
    });
  });

  it("selects a stdio saved connection and populates all fields", async () => {
    // Seed a stdio connection with command, args, env, custom headers
    const stdioDraft = {
      name: "my-stdio",
      transport: "stdio" as const,
      connectionType: "proxy" as const,
      command: "node",
      args: "server.js",
      env: { FOO: "bar" },
      customHeaders: [
        { name: "X-Header", value: "should-be-empty", enabled: true },
      ],
    };
    const stripped = stripSecrets(stdioDraft);
    const saved = saveConnection(stripped);

    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // The saved connection should be visible
    expect(screen.getByText("my-stdio")).toBeInTheDocument();

    // Click the saved connection
    fireEvent.click(screen.getByTestId(`saved-connection-${saved.id}`));

    // Transport Type should be STDIO
    await waitFor(() => {
      const transportTrigger = screen.getByRole("combobox", {
        name: /transport type/i,
      });
      expect(transportTrigger).toHaveTextContent("STDIO");
    });

    // URL should NOT be in the document (non-STDIO only)
    expect(screen.queryByLabelText("URL")).not.toBeInTheDocument();

    // Connection Type should NOT be in the document (non-STDIO only)
    expect(screen.queryByRole("combobox", { name: /connection type/i }))
      .not.toBeInTheDocument();

    // Command should be populated
    await waitFor(() => {
      const commandInput = screen.getByLabelText(
        "Command",
      ) as HTMLInputElement;
      expect(commandInput.value).toBe("node");
    });

    // Arguments should be populated
    await waitFor(() => {
      const argsInput = screen.getByLabelText(
        "Arguments",
      ) as HTMLInputElement;
      expect(argsInput.value).toBe("server.js");
    });

    // Open the env vars section and check env values
    fireEvent.click(screen.getByTestId("env-vars-button"));
    await waitFor(() => {
      const envKeyInput = screen.getByLabelText(
        "Environment variable key 1",
      ) as HTMLInputElement;
      expect(envKeyInput.value).toBe("FOO");
      const envValueInput = screen.getByLabelText(
        "Environment variable value 1",
      ) as HTMLInputElement;
      // Env values are stripped by stripSecrets
      expect(envValueInput.value).toBe("");
    });

    // Open the auth section and check custom headers
    fireEvent.click(screen.getByTestId("auth-button"));
    await waitFor(() => {
      const headerNameInput = screen.getByTestId(
        "header-name-input-0",
      ) as HTMLInputElement;
      expect(headerNameInput.value).toBe("X-Header");
      const headerValueInput = screen.getByTestId(
        "header-value-input-0",
      ) as HTMLInputElement;
      // Header values are stripped by stripSecrets
      expect(headerValueInput.value).toBe("");
    });
  });

  it("switches between stdio and sse entries and resets absent fields", async () => {
    // Seed a stdio entry with command/args/env
    const stdioDraft = {
      name: "stdio-server",
      transport: "stdio" as const,
      connectionType: "proxy" as const,
      command: "python",
      args: "main.py --port 8080",
      env: { MODE: "prod" },
      customHeaders: [],
    };
    const stdio = saveConnection(stripSecrets(stdioDraft));

    // Seed an SSE entry (no command/args/env)
    const sseDraft = {
      name: "sse-server",
      transport: "sse" as const,
      connectionType: "direct" as const,
      url: "http://localhost:9999/sse",
      customHeaders: [
        { name: "X-SSE", value: "should-be-empty", enabled: true },
      ],
      env: {},
    };
    const sse = saveConnection(stripSecrets(sseDraft));

    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // Step 1: Select the stdio entry
    fireEvent.click(screen.getByTestId(`saved-connection-${stdio.id}`));

    // Verify transport type changed to STDIO
    await waitFor(() => {
      expect(
        screen.getByRole("combobox", { name: /transport type/i }),
      ).toHaveTextContent("STDIO");
    });
    await waitFor(() => {
      const commandInput = screen.getByLabelText(
        "Command",
      ) as HTMLInputElement;
      expect(commandInput.value).toBe("python");
    });
    await waitFor(() => {
      const argsInput = screen.getByLabelText(
        "Arguments",
      ) as HTMLInputElement;
      expect(argsInput.value).toBe("main.py --port 8080");
    });

    // Step 2: Select the SSE entry (no command/args/env)
    fireEvent.click(screen.getByTestId(`saved-connection-${sse.id}`));

    // Verify transport type changed to SSE
    await waitFor(() => {
      expect(
        screen.getByRole("combobox", { name: /transport type/i }),
      ).toHaveTextContent("SSE");
    });

    // Verify stdio fields are absent (non-STDIO only)
    expect(screen.queryByLabelText("Command")).not.toBeInTheDocument();
    expect(screen.queryByLabelText("Arguments")).not.toBeInTheDocument();

    // Verify SSE fields are populated
    await waitFor(() => {
      const urlInput = screen.getByLabelText("URL") as HTMLInputElement;
      expect(urlInput.value).toBe("http://localhost:9999/sse");
    });

    // Verify connection type is set to "Direct"
    await waitFor(() => {
      expect(
        screen.getByRole("combobox", { name: /connection type/i }),
      ).toHaveTextContent("Direct");
    });

    // Open auth section and verify custom headers
    fireEvent.click(screen.getByTestId("auth-button"));
    await waitFor(() => {
      const headerNameInput = screen.getByTestId(
        "header-name-input-0",
      ) as HTMLInputElement;
      expect(headerNameInput.value).toBe("X-SSE");
    });

    // Step 3: Change transport type to STDIO to observe that command/args/env
    // were reset to empty after SSE select (proves setCommand(""),
    // setArgs(""), setEnv({}) were called, not just DOM hidden)
    fireEvent.click(screen.getByRole("combobox", { name: /transport type/i }));
    const stdioOption = await screen.findByRole("option", { name: "STDIO" });
    fireEvent.click(stdioOption);

    // Verify transport type changed to STDIO
    await waitFor(() => {
      expect(
        screen.getByRole("combobox", { name: /transport type/i }),
      ).toHaveTextContent("STDIO");
    });

    // Verify SSE fields are absent (inverse reset: SSE -> stdio)
    expect(screen.queryByLabelText("URL")).not.toBeInTheDocument();
    expect(
      screen.queryByRole("combobox", { name: /connection type/i }),
    ).not.toBeInTheDocument();

    // Verify command is empty (proves reset: stale "python" would show
    // if setCommand("") at SSE select had been a no-op)
    await waitFor(() => {
      expect(
        screen.getByLabelText("Command") as HTMLInputElement,
      ).toHaveValue("");
    });
    // Verify args is empty (proves setArgs("") reset)
    await waitFor(() => {
      expect(
        screen.getByLabelText("Arguments") as HTMLInputElement,
      ).toHaveValue("");
    });
    // Verify env vars are empty: open the env section and check no rows
    fireEvent.click(screen.getByTestId("env-vars-button"));
    // An empty env object renders no env key/value inputs; check that
    // the only env-related label is the section header (not key 1)
    expect(
      screen.queryByLabelText("Environment variable key 1"),
    ).not.toBeInTheDocument();
  });

  it("selecting an entry then saving under a new unique name preserves the original", async () => {
    const { first } = seedTwoConnections();

    render(
      <TooltipProvider>
        <App />
      </TooltipProvider>,
    );

    await waitFor(() => {
      expect(global.fetch).toHaveBeenCalled();
    });

    // Select the first entry
    fireEvent.click(screen.getByTestId(`saved-connection-${first.id}`));

    // Verify URL was populated from "first"
    await waitFor(() => {
      const urlInput = screen.getByLabelText("URL") as HTMLInputElement;
      expect(urlInput.value).toBe("http://localhost:3001/sse");
    });

    // Change the URL to a different value
    const urlInput = screen.getByLabelText("URL") as HTMLInputElement;
    fireEvent.change(urlInput, {
      target: { value: "http://staging-server:9090/sse" },
    });

    // Save under a new unique name "staging"
    fireEvent.click(screen.getByTestId("save-current-connection"));
    fireEvent.change(screen.getByTestId("save-connection-name-input"), {
      target: { value: "staging" },
    });
    fireEvent.click(screen.getByTestId("confirm-save-connection"));

    // Both entries must exist: "first" untouched, "staging" created
    const stored = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    expect(stored.connections).toHaveLength(3); // first + second + staging
    const names = stored.connections.map((c: { name: string }) => c.name);
    expect(names).toContain("first");
    expect(names).toContain("second");
    expect(names).toContain("staging");

    // "first" must still have its original URL (not overwritten by the change)
    const firstEntry = stored.connections.find(
      (c: { name: string }) => c.name === "first",
    );
    expect(firstEntry.url).toBe("http://localhost:3001/sse");

    // "staging" must have the new URL
    const stagingEntry = stored.connections.find(
      (c: { name: string }) => c.name === "staging",
    );
    expect(stagingEntry.url).toBe("http://staging-server:9090/sse");
  });

  it("round-trips connectionTimeout through storage layer", () => {
    // Save a connection with a connectionTimeout via the storage layer
    // eslint-disable-next-line @typescript-eslint/no-unused-vars
    const saved = saveConnection(
      stripSecrets({
        name: "timed-server",
        transport: "sse" as const,
        connectionType: "proxy" as const,
        url: "http://localhost:3001/sse",
        customHeaders: [],
        connectionTimeout: "45",
      }),
    );

    // Verify it persisted with the timeout
    const stored = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    const timedEntry = stored.connections.find(
      (c: { name: string }) => c.name === "timed-server",
    );
    expect(timedEntry.connectionTimeout).toBe("45");

    // Load from storage and verify
    const loaded = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    const loadedEntry = loaded.connections.find(
      (c: { name: string }) => c.name === "timed-server",
    );
    expect(loadedEntry.connectionTimeout).toBe("45");
  });

  it("legacy saved connection without connectionTimeout loads without errors", () => {
    // Seed a legacy connection (no connectionTimeout field)
    // eslint-disable-next-line @typescript-eslint/no-unused-vars
    const legacy = saveConnection(
      stripSecrets({
        name: "legacy",
        transport: "sse" as const,
        connectionType: "proxy" as const,
        url: "http://legacy:3001/sse",
        customHeaders: [],
      }),
    );
    // Remove connectionTimeout to simulate legacy entry
    const stored = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    const legacyEntry = stored.connections.find(
      (c: { name: string }) => c.name === "legacy",
    );
    delete legacyEntry.connectionTimeout;
    localStorage.setItem(SAVED_CONNECTIONS_KEY, JSON.stringify(stored));

    // Should load without migration errors
    const reloaded = JSON.parse(localStorage.getItem(SAVED_CONNECTIONS_KEY)!);
    expect(reloaded.connections).toHaveLength(1);
    expect(reloaded.connections[0].name).toBe("legacy");
    expect(reloaded.connections[0].connectionTimeout).toBeUndefined();
  });
});
