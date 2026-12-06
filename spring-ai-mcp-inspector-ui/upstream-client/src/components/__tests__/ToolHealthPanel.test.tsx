// [spring-ai-mcp-inspector PATCH] Tool Health panel tests (#370): wire
// contract, sorting anchors, click-through callback, the empty / disabled /
// error states mirroring the ClientsTab handling, the out-of-order
// completion pins for the poll staleness guard (stale successes, bodies,
// failures, 404 and non-OK responses), the slow-response pin (responses
// consistently slower than the interval still apply in start order), the
// 404 poll-stop pin observed over fake timers and the unmount cleanup pin.
import { render, screen, waitFor, fireEvent, cleanup, act } from "@testing-library/react";
import "@testing-library/jest-dom";
import { ToolHealthPanel } from "../ToolHealthPanel";
import { ToolHealthStat } from "@/lib/toolHealth";

const STAT_ECHO: ToolHealthStat = {
  method: "echo",
  calls: 4,
  errors: 1,
  noResponse: 0,
  errorRate: 0.25,
  p50Ms: 40,
  p95Ms: 120,
  lastIsError: false,
  lastCallAt: 1767261600000,
};

const STAT_ERROR_TOOL: ToolHealthStat = {
  method: "errorTool",
  calls: 2,
  errors: 2,
  noResponse: 1,
  errorRate: 1,
  p50Ms: 5,
  p95Ms: 9,
  lastIsError: true,
  lastCallAt: 1767261601000,
};

const STAT_SLOW_ECHO: ToolHealthStat = {
  method: "slowEcho",
  calls: 1,
  errors: 0,
  noResponse: 0,
  errorRate: 0,
  p50Ms: 500,
  p95Ms: 500,
  lastIsError: false,
  lastCallAt: 1767261602000,
};

const mockFetch = (body: ToolHealthStat[] | { status: number }) => {
  const fetchMock =
    typeof body === "object" && "status" in body
      ? jest.fn().mockResolvedValue({ ok: false, status: body.status })
      : jest.fn().mockResolvedValue({ ok: true, status: 200, json: async () => body });
  (global as unknown as { fetch: jest.Mock }).fetch = fetchMock;
  return fetchMock;
};

beforeEach(() => {
  (window as unknown as { __MCP_INSPECTOR_BOOTSTRAP?: Record<string, string> }).__MCP_INSPECTOR_BOOTSTRAP =
    { inspectorPath: "/mcp-inspector", authToken: "token-1" };
});

afterEach(() => {
  cleanup();
  jest.restoreAllMocks();
  jest.useRealTimers();
});

describe("ToolHealthPanel", () => {
  it("renders one row per tool with calls, errors, rate, percentiles and last flag", async () => {
    mockFetch([STAT_ECHO, STAT_ERROR_TOOL, STAT_SLOW_ECHO]);
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);

    await waitFor(() => expect(screen.getByTestId("tool-health-row-echo")).toBeInTheDocument());
    expect(screen.getByTestId("tool-health-table")).toBeInTheDocument();
    const echoRow = screen.getByTestId("tool-health-row-echo");
    expect(echoRow).toHaveTextContent("echo");
    expect(echoRow).toHaveTextContent("4");
    expect(echoRow).toHaveTextContent("25%");
    expect(echoRow).toHaveTextContent("40 ms");
    expect(echoRow).toHaveTextContent("120 ms");
    expect(echoRow).toHaveTextContent("ok");
    expect(screen.getByTestId("tool-health-row-errorTool")).toHaveTextContent("error");
  });
  it("pins the errors cell tooltip to the no-response count", async () => {
    mockFetch([STAT_ECHO, STAT_ERROR_TOOL]);
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);
    await waitFor(() => expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument());

    const errorToolErrorsCell = screen
      .getByTestId("tool-health-row-errorTool")
      .querySelector("td:nth-child(3)");
    expect(errorToolErrorsCell).toHaveAttribute(
      "title",
      "1 of them got no response in the recorded window",
    );
    // A tool whose calls were all answered carries no tooltip on the errors cell.
    const echoErrorsCell = screen
      .getByTestId("tool-health-row-echo")
      .querySelector("td:nth-child(3)");
    expect(echoErrorsCell).not.toHaveAttribute("title");
  });

  it("sends the bootstrap auth header and hits the deployed API path", async () => {
    const fetchMock = mockFetch([]);
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);
    await waitFor(() => expect(fetchMock).toHaveBeenCalled());
    expect(String(fetchMock.mock.calls[0][0])).toBe("/mcp-inspector/api/timeline/tool-health");
    const init = fetchMock.mock.calls[0][1] as { headers: Record<string, string> };
    expect(init.headers["X-MCP-Inspector-Auth"]).toBe("token-1");
  });

  it("sorts by error rate descending by default and re-sorts on header clicks", async () => {
    mockFetch([STAT_ECHO, STAT_ERROR_TOOL, STAT_SLOW_ECHO]);
    const { container } = render(<ToolHealthPanel onFilterTool={jest.fn()} />);
    await waitFor(() => expect(screen.getByTestId("tool-health-table")).toBeInTheDocument());

    const rowOrder = () =>
      Array.from(container.querySelectorAll("tbody tr")).map(
        (row) => row.getAttribute("data-testid") ?? "",
      );
    // Default: worst error rate first.
    expect(rowOrder()).toEqual([
      "tool-health-row-errorTool",
      "tool-health-row-echo",
      "tool-health-row-slowEcho",
    ]);

    // Click p95: slowest first, descending on the first click.
    fireEvent.click(screen.getByTestId("tool-health-sort-p95"));
    expect(rowOrder()).toEqual([
      "tool-health-row-slowEcho",
      "tool-health-row-echo",
      "tool-health-row-errorTool",
    ]);

    // Second click on the same header toggles to ascending.
    fireEvent.click(screen.getByTestId("tool-health-sort-p95"));
    expect(rowOrder()).toEqual([
      "tool-health-row-errorTool",
      "tool-health-row-echo",
      "tool-health-row-slowEcho",
    ]);
  });

  it("reports the clicked tool through onFilterTool", async () => {
    mockFetch([STAT_ECHO, STAT_ERROR_TOOL]);
    const onFilterTool = jest.fn();
    render(<ToolHealthPanel onFilterTool={onFilterTool} />);
    await waitFor(() => expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument());
    fireEvent.click(screen.getByTestId("tool-health-row-errorTool"));
    expect(onFilterTool).toHaveBeenCalledWith("errorTool");
  });

  it("renders the empty state when no tools were called", async () => {
    mockFetch([]);
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);
    await waitFor(() => expect(screen.getByTestId("tool-health-empty")).toBeInTheDocument());
  });

  it("renders the disabled state on 404 and stops polling (timeline subsystem off)", async () => {
    const fetchMock = mockFetch({ status: 404 });
    jest.useFakeTimers();
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);
    await waitFor(() => expect(screen.getByTestId("tool-health-disabled")).toBeInTheDocument());
    // The poll stops after the 404: no further probes fire even across two
    // more 3s interval ticks (a real-time 0ms window could never observe the
    // interval, so the stop is asserted over fake timers).
    await act(async () => {
      jest.advanceTimersByTime(6000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("renders an explicit error state on other non-OK responses", async () => {
    mockFetch({ status: 500 });
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);
    await waitFor(() => expect(screen.getByTestId("tool-health-error")).toBeInTheDocument());
    expect(screen.getByRole("alert")).toHaveTextContent("HTTP 500");
  });

  it("stops polling after unmount", async () => {
    const fetchMock = mockFetch([STAT_ECHO]);
    jest.useFakeTimers();
    const { unmount } = render(<ToolHealthPanel onFilterTool={jest.fn()} />);
    await waitFor(() => expect(screen.getByTestId("tool-health-row-echo")).toBeInTheDocument());
    expect(fetchMock).toHaveBeenCalledTimes(1);

    // The effect cleanup cleared the interval: no further probes fire after
    // the panel is gone, even across two more 3s interval ticks.
    unmount();
    await act(async () => {
      jest.advanceTimersByTime(6000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("keeps the newest snapshot when an older poll completes out of order", async () => {
    // The 3s interval fires a second poll while the first request is still in
    // flight. When the slower older response lands after the newer snapshot
    // already rendered, it must not overwrite the panel state.
    jest.useFakeTimers();
    let resolveStale: (value: unknown) => void = () => {};
    const fetchMock = jest
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveStale = resolve;
          }),
      )
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => [STAT_ERROR_TOOL] });
    (global as unknown as { fetch: jest.Mock }).fetch = fetchMock;
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);

    // The first poll hangs; the interval tick starts a second, newer poll.
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument());
    expect(fetchMock).toHaveBeenCalledTimes(2);

    // The stale first response completes last with an older snapshot: dropped.
    await act(async () => {
      resolveStale({ ok: true, status: 200, json: async () => [] });
    });
    expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument();
    expect(screen.queryByTestId("tool-health-empty")).not.toBeInTheDocument();
  });

  it("drops a stale poll body that resolves after a newer snapshot rendered", async () => {
    // Delayed-body variant of the overlap: the first response's headers
    // arrive while it is still the latest request (its seq check passes),
    // but its json() body stays pending across the next poll. Releasing that
    // body after the newer snapshot already rendered must not overwrite it.
    jest.useFakeTimers();
    let resolveStaleBody: (value: ToolHealthStat[]) => void = () => {};
    const fetchMock = jest
      .fn()
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        json: () =>
          new Promise<ToolHealthStat[]>((resolve) => {
            resolveStaleBody = resolve;
          }),
      })
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => [STAT_ERROR_TOOL] });
    (global as unknown as { fetch: jest.Mock }).fetch = fetchMock;
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);

    // Flush microtasks: the first poll's headers land and pass the in-flight
    // check; its json() body is still pending, so the empty state shows.
    await act(async () => {});
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId("tool-health-empty")).toBeInTheDocument();

    // The interval tick starts a newer poll, which completes and renders.
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument());
    expect(fetchMock).toHaveBeenCalledTimes(2);

    // The stale body completes last with an older snapshot: dropped.
    await act(async () => {
      resolveStaleBody([]);
    });
    expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument();
    expect(screen.queryByTestId("tool-health-empty")).not.toBeInTheDocument();
  });

  it("ignores a stale poll failure once a newer poll already succeeded", async () => {
    // Same overlap, failure side: a late network error from a superseded
    // request must not surface after the newer snapshot has rendered.
    jest.useFakeTimers();
    let rejectStale: (reason?: unknown) => void = () => {};
    const fetchMock = jest
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((_resolve, reject) => {
            rejectStale = reject;
          }),
      )
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => [STAT_ECHO] });
    (global as unknown as { fetch: jest.Mock }).fetch = fetchMock;
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);

    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-echo")).toBeInTheDocument());
    expect(screen.queryByTestId("tool-health-error")).not.toBeInTheDocument();

    await act(async () => {
      rejectStale(new TypeError("stale request failed late"));
    });
    expect(screen.queryByTestId("tool-health-error")).not.toBeInTheDocument();
    expect(screen.getByTestId("tool-health-row-echo")).toBeInTheDocument();
  });

  it("drops a stale 404 that resolves after a newer snapshot rendered", async () => {
    // The 404 stop sits behind the same response-arrival guard as every
    // other stale write: a superseded poll answering 404 last must neither
    // flip the panel into the disabled state nor stop the newer poll.
    jest.useFakeTimers();
    let resolveStale: (value: unknown) => void = () => {};
    const fetchMock = jest
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveStale = resolve;
          }),
      )
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => [STAT_ERROR_TOOL] })
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => [STAT_ERROR_TOOL] });
    (global as unknown as { fetch: jest.Mock }).fetch = fetchMock;
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);

    // The first poll hangs; the interval tick starts a second, newer poll.
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument());
    expect(fetchMock).toHaveBeenCalledTimes(2);

    // The stale first response completes last with a 404: dropped before
    // any state write.
    await act(async () => {
      resolveStale({ ok: false, status: 404 });
    });
    expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument();
    expect(screen.queryByTestId("tool-health-disabled")).not.toBeInTheDocument();

    // The poll was not stopped: the next tick fires a third request.
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument();
    expect(screen.queryByTestId("tool-health-disabled")).not.toBeInTheDocument();
  });

  it("drops a stale non-OK response that resolves after a newer snapshot rendered", async () => {
    // Same overlap with an HTTP 500: the superseded failure must not flash
    // the older error banner over the newer table.
    jest.useFakeTimers();
    let resolveStale: (value: unknown) => void = () => {};
    const fetchMock = jest
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveStale = resolve;
          }),
      )
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => [STAT_ERROR_TOOL] })
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => [STAT_ERROR_TOOL] });
    (global as unknown as { fetch: jest.Mock }).fetch = fetchMock;
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);

    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument());
    expect(fetchMock).toHaveBeenCalledTimes(2);

    await act(async () => {
      resolveStale({ ok: false, status: 500 });
    });
    expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument();
    expect(screen.queryByTestId("tool-health-error")).not.toBeInTheDocument();

    // The poll was not stopped: the next tick fires a third request.
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(screen.queryByTestId("tool-health-error")).not.toBeInTheDocument();
    expect(screen.getByTestId("tool-health-row-errorTool")).toBeInTheDocument();
  });

  it("applies slow responses that consistently take longer than the poll interval", async () => {
    // Every response takes longer than POLL_MS, so each one is already
    // superseded as the latest started poll by the time it lands. The guard
    // rejects responses older than the last applied result, not the latest
    // started request: each response must still update the panel in start
    // order instead of leaving it empty forever.
    jest.useFakeTimers();
    let responses = 0;
    const fetchMock = jest.fn().mockImplementation(
      () =>
        new Promise((resolve) => {
          setTimeout(() => {
            responses += 1;
            resolve({
              ok: true,
              status: 200,
              json: async () => [{ ...STAT_ECHO, method: `slowTool${responses}`, calls: responses }],
            });
          }, 3500);
        }),
    );
    (global as unknown as { fetch: jest.Mock }).fetch = fetchMock;
    render(<ToolHealthPanel onFilterTool={jest.fn()} />);

    // Poll 1 starts at t=0, the interval fires poll 2 at t=3, poll 1 lands at
    // t=3.5 with poll 2 still in flight: its snapshot must render anyway.
    await act(async () => {
      jest.advanceTimersByTime(4000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(2);
    await waitFor(() => expect(screen.getByTestId("tool-health-row-slowTool1")).toBeInTheDocument());

    // Poll 3 fires at t=6 and poll 2 lands at t=6.5; poll 4 at t=9, poll 3 at
    // t=9.5; poll 5 at t=12, poll 4 at t=12.5. Every response still applies
    // in start order: the row it carries replaces the previous one.
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-slowTool2")).toBeInTheDocument());
    expect(screen.queryByTestId("tool-health-row-slowTool1")).not.toBeInTheDocument();
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-slowTool3")).toBeInTheDocument());
    await act(async () => {
      jest.advanceTimersByTime(3000);
    });
    await waitFor(() => expect(screen.getByTestId("tool-health-row-slowTool4")).toBeInTheDocument());
    expect(screen.queryByTestId("tool-health-empty")).not.toBeInTheDocument();
    expect(screen.queryByTestId("tool-health-error")).not.toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(5);
  });
});
