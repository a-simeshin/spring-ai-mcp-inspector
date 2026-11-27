import { useState, useCallback, useEffect, useRef } from "react";
import {
  Play,
  ChevronDown,
  ChevronRight,
  CircleHelp,
  Bug,
  Github,
  Eye,
  EyeOff,
  RotateCcw,
  Settings,
  HelpCircle,
  RefreshCw,
  RefreshCwOff,
  Copy,
  CheckCheck,
  Server,
  AlertTriangle,
  Lock,
  ArrowRightLeft,
} from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import {
  LoggingLevel,
  LoggingLevelSchema,
} from "@modelcontextprotocol/sdk/types.js";
import { InspectorConfig } from "@/lib/configurationTypes";
import { ConnectionStatus } from "@/lib/constants";
import {
  humanReadableReason,
  humanReadablePhase,
  formatBudgetBreakdown,
  connectFailureDetail,
  type ConnectFailure,
} from "@/lib/connectionErrors";
import useTheme from "../lib/hooks/useTheme";
// Vendored: upstream imports version from monorepo root package.json
// (../../../package.json). In our vendored layout we point at the client's
// own package.json (one level up from src/components/).
import { version } from "../../package.json";
import {
  Tooltip,
  TooltipTrigger,
  TooltipContent,
} from "@/components/ui/tooltip";
import CustomHeaders from "./CustomHeaders";
import { CustomHeaders as CustomHeadersType } from "@/lib/types/customHeaders";
import { useToast } from "../lib/hooks/useToast";
import IconDisplay, { WithIcons } from "./IconDisplay";
// [spring-ai-mcp-inspector PATCH] Saved connections (#121).
import type { SavedConnection } from "@/lib/types/savedConnection";
import { Bookmark, Trash2, Plus } from "lucide-react";
// [spring-ai-mcp-inspector PATCH] validateServerUrl for client-side URL format validation (see NOTICE.d/url-validation.txt).
import { validateRedirectUrl, validateServerUrl } from "@/utils/urlValidation";
// [spring-ai-mcp-inspector PATCH] Named auth profiles + D3 error banner
// (issue #54).
import AuthProfiles from "./AuthProfiles";
import { AuthProfileSummary } from "@/lib/auth-profiles";
import { ProxyErrorDto } from "@/lib/connectionErrors";
// [spring-ai-mcp-inspector PATCH] Transport-switch hint copy (issue #250):
// rendered verbatim from the shared constants so the sidebar alert and the
// timeline entry stay in sync.
import {
  CONNECT_HINT_STRONG_TEXT,
  CONNECT_HINT_WEAK_TEXT,
  CONNECT_HINT_UPSTREAM_REF_LABEL,
  CONNECT_HINT_UPSTREAM_REF_URL,
  CONNECT_HINT_LOCAL_REF_LABEL,
  CONNECT_HINT_LOCAL_REF_URL,
} from "@/lib/connectionErrors";
// [spring-ai-mcp-inspector PATCH] Version badge in the connect zone showing
// the negotiated protocol revision (see NOTICE.d/version-badge.txt).
import VersionBadge from "./VersionBadge";
import type { InitializeSnapshot } from "@/lib/protocolRevision";

interface SidebarProps {
  connectionStatus: ConnectionStatus;
  connectionError: ConnectFailure | null;
  // [spring-ai-mcp-inspector PATCH] Keep-alive observability props
  // (#235, t_3925eae7).
  keepAliveLastPingAt?: string | null;
  keepAliveIsStale?: boolean;
  keepAliveObserved?: boolean;
  transportType: "stdio" | "sse" | "streamable-http";
  setTransportType: (type: "stdio" | "sse" | "streamable-http") => void;
  command: string;
  setCommand: (command: string) => void;
  args: string;
  setArgs: (args: string) => void;
  sseUrl: string;
  setSseUrl: (url: string) => void;
  env: Record<string, string>;
  setEnv: (env: Record<string, string>) => void;
  // Custom headers support
  customHeaders: CustomHeadersType;
  setCustomHeaders: (headers: CustomHeadersType) => void;
  oauthClientId: string;
  setOauthClientId: (id: string) => void;
  oauthClientSecret: string;
  setOauthClientSecret: (secret: string) => void;
  oauthScope: string;
  setOauthScope: (scope: string) => void;
  // [spring-ai-mcp-inspector PATCH] Named auth profiles (issue #54).
  profiles?: AuthProfileSummary[];
  onProfilesChange?: (profiles: AuthProfileSummary[]) => void;
  activeProfileId?: string | null;
  onActiveProfileChange?: (profileId: string | null) => void;
  /** D3 structured error DTO surfaced by the proxy (issue #54). */
  // D3 authorization DTO (issue #54): the server answered and refused.
  // Distinct from connectionError, which means the server was never reached.
  authError?: ProxyErrorDto | null;
  // [spring-ai-mcp-inspector PATCH] issue #269 rework: URL validation state
  // is owned by App so the empty-state canvas CTA shares this exact state.
  urlError: string | null;
  setUrlError: (error: string | null) => void;
  urlTouched: boolean;
  setUrlTouched: (touched: boolean) => void;
  onConnect: () => void;
  // [spring-ai-mcp-inspector PATCH] Transport-switch hint (issue #250):
  // flips the transport selector to SSE and reconnects with the same URL;
  // owned by App so the reconnect runs after the selector switched.
  onSwitchToSse?: () => void;
  onDisconnect: () => Promise<void>;
  onResetSession: () => void;
  logLevel: LoggingLevel;
  sendLogLevelRequest: (level: LoggingLevel) => void;
  loggingSupported: boolean;
  config: InspectorConfig;
  setConfig: (config: InspectorConfig) => void;
  connectionType: "direct" | "proxy";
  setConnectionType: (type: "direct" | "proxy") => void;
  // [spring-ai-mcp-inspector PATCH] Optional connection timeout in seconds.
  // Empty string = proxy default (30s). Applies to all transport types;
  // for stdio the budget covers spawn + initialize.
  connectionTimeout: string;
  setConnectionTimeout: (value: string) => void;
  // [spring-ai-mcp-inspector PATCH] Connection timeout validation state is
  // owned by App (shared connect handler); surfaced here for the field
  // highlight and the Connect disable condition.
  timeoutError: string | null;
  validateConnectionTimeout: () => void;
  serverImplementation?:
    | (WithIcons & { name?: string; version?: string; websiteUrl?: string })
    | null;
  // [spring-ai-mcp-inspector PATCH] Observed initialize handshake for the
  // VersionBadge (see NOTICE.d/version-badge.txt).
  initializeSnapshot?: InitializeSnapshot | null;
  // [spring-ai-mcp-inspector PATCH] Saved connections (#121).
  savedConnections: SavedConnection[];
  activeConnectionId?: string;
  onSaveConnection: (name: string) => SavedConnection | undefined;
  onDeleteConnection: (id: string) => void;
  onSelectConnection: (connection: SavedConnection) => void;
  // [spring-ai-mcp-inspector PATCH] Stale auth-profile bindings (issue #267):
  // saved connections bound to a profile name the server no longer has.
  // Rendered as a warning banner, not a toast, with one-click fix actions.
  staleAuthProfileBindings?: SavedConnection[];
  onUnlinkAuthProfile?: (connectionId: string) => void;
  onOpenAuthSettings?: () => void;
}

// [spring-ai-mcp-inspector PATCH] Keep-alive indicator component for the
// Connection pane. Shows "Last keep-alive: Xs ago" with a ticking counter,
// or a neutral "no keep-alive observed" state. Shows a warning banner when
// the connection appears stale (#235, t_3925eae7).
function KeepAliveIndicator({
  lastPingAt,
  isStale,
  observed,
}: {
  lastPingAt?: string | null;
  isStale?: boolean;
  observed?: boolean;
}) {
  const [secondsAgo, setSecondsAgo] = useState<number | null>(null);

  useEffect(() => {
    if (!lastPingAt) {
      setSecondsAgo(null);
      return;
    }
    const update = () => {
      const pingTime = new Date(lastPingAt).getTime();
      const now = Date.now();
      const diff = Math.max(0, Math.floor((now - pingTime) / 1000));
      setSecondsAgo(diff);
    };
    update();
    const interval = setInterval(update, 1000);
    return () => clearInterval(interval);
  }, [lastPingAt]);

  // [spring-ai-mcp-inspector PATCH] The banner renders in both branches: the
  // server flags staleness also when not a single ping arrived for 90s since
  // connect (#235), so a silent drop must not hide behind "no keep-alive
  // observed".
  const staleBanner = isStale ? (
    <div
      data-testid="keep-alive-stale-banner"
      className="mt-2 p-2 bg-yellow-50 dark:bg-yellow-900/20 border border-yellow-200 dark:border-yellow-800 rounded text-xs text-yellow-800 dark:text-yellow-200"
    >
      <div className="flex items-start gap-1">
        <AlertTriangle className="w-3.5 h-3.5 flex-shrink-0 mt-0.5" />
        <div>
          <strong>Connection may be dead.</strong> No keep-alive pings
          received for longer than 2x the estimated interval (or 90s when no
          interval is known yet). This usually happens when a load balancer or
          proxy (e.g. ALB, nginx) closes idle connections (typically after
          60s).
        </div>
      </div>
    </div>
  ) : null;

  if (!observed) {
    return (
      <div
        data-testid="keep-alive-indicator"
        className="text-xs text-gray-500 dark:text-gray-400 text-center mb-2"
      >
        no keep-alive observed
        {staleBanner}
      </div>
    );
  }

  return (
    <div data-testid="keep-alive-indicator" className="mb-2">
      <div className="text-xs text-gray-600 dark:text-gray-300 text-center">
        Last keep-alive: {secondsAgo !== null ? `${secondsAgo}s ago` : "..."}
      </div>
      {staleBanner}
    </div>
  );
}

const Sidebar = ({
  connectionStatus,
  connectionError,
  keepAliveLastPingAt,
  keepAliveIsStale,
  keepAliveObserved,
  transportType,
  setTransportType,
  command,
  setCommand,
  args,
  setArgs,
  sseUrl,
  setSseUrl,
  env,
  setEnv,
  customHeaders,
  setCustomHeaders,
  oauthClientId,
  setOauthClientId,
  oauthClientSecret,
  setOauthClientSecret,
  oauthScope,
  setOauthScope,
  profiles,
  onProfilesChange,
  activeProfileId,
  onActiveProfileChange,
  authError,
  urlError,
  setUrlError,
  urlTouched,
  setUrlTouched,
  onConnect,
  onSwitchToSse,
  onDisconnect,
  onResetSession,
  logLevel,
  sendLogLevelRequest,
  loggingSupported,
  config,
  setConfig,
  connectionType,
  setConnectionType,
  connectionTimeout,
  setConnectionTimeout,
  timeoutError,
  validateConnectionTimeout,
  serverImplementation,
  // [spring-ai-mcp-inspector PATCH] VersionBadge handshake snapshot.
  initializeSnapshot,
  savedConnections,
  activeConnectionId,
  onSaveConnection,
  onDeleteConnection,
  onSelectConnection,
  staleAuthProfileBindings,
  onUnlinkAuthProfile,
  onOpenAuthSettings,
}: SidebarProps) => {
  const [theme, setTheme] = useTheme();
  const [showEnvVars, setShowEnvVars] = useState(false);
  const [showAuthConfig, setShowAuthConfig] = useState(false);
  const [showConfig, setShowConfig] = useState(false);
  const [shownEnvVars, setShownEnvVars] = useState<Set<string>>(new Set());
  const [showClientSecret, setShowClientSecret] = useState(false);
  const [copiedServerEntry, setCopiedServerEntry] = useState(false);
  const [copiedServerFile, setCopiedServerFile] = useState(false);
  // [spring-ai-mcp-inspector PATCH] issue #269 rework: urlError/urlTouched
  // moved up to App and arrive as props so the empty-state canvas CTA
  // validates and disables under the same condition; connection timeout
  // validation lives in App too, so timeoutError arrives as a prop.
  const { toast } = useToast();
  // [spring-ai-mcp-inspector PATCH] Saved connections (#121).
  const [showSavedConnections, setShowSavedConnections] = useState(true);
  const [saveName, setSaveName] = useState("");
  const [isSaving, setIsSaving] = useState(false);

  // [spring-ai-mcp-inspector PATCH] Show a toast notification when a
  // connection error occurs, and dismiss it when the error clears
  // (on retry or successful connect). The toast ensures the error is
  // immediately visible without scrolling, complementing the inline alert.
  // See NOTICE.d/connect-error-toast.txt.
  const dismissToastRef = useRef<(() => void) | null>(null);
  useEffect(() => {
    if (connectionError) {
      if (dismissToastRef.current) {
        dismissToastRef.current();
      }
      // [spring-ai-mcp-inspector PATCH] The toast shows the failure cause
      // once (issue #329): the raw message only when it adds detail beyond
      // the reason label (see connectFailureDetail).
      const failureLabel = humanReadableReason(connectionError.reason);
      const failureDetail = connectFailureDetail(connectionError);
      const { dismiss } = toast({
        title: "Connection Failed",
        description: [failureLabel, failureDetail].filter(Boolean).join(": "),
        variant: "destructive",
      });
      dismissToastRef.current = dismiss;
    } else {
      if (dismissToastRef.current) {
        dismissToastRef.current();
        dismissToastRef.current = null;
      }
    }
  }, [connectionError, toast]);

  const connectionTypeTip =
    "Connect to server directly (requires CORS config on server) or via MCP Inspector Proxy";
  // Reusable error reporter for copy actions
  const reportError = useCallback(
    (error: unknown) => {
      toast({
        title: "Error",
        description: `Failed to copy config: ${error instanceof Error ? error.message : String(error)}`,
        variant: "destructive",
      });
    },
    [toast],
  );

  // [spring-ai-mcp-inspector PATCH] URL validation handlers: validate on input and blur, show inline error.
  const handleUrlChange = useCallback(
    (value: string) => {
      setSseUrl(value);
      // On input: clear error when valid, set when still invalid (soft)
      const result = validateServerUrl(value);
      if (result.isValid) {
        setUrlError(null);
      } else if (urlTouched) {
        setUrlError(result.errorMessage);
      }
    },
    [setSseUrl, urlTouched, setUrlError],
  );

  const handleUrlBlur = useCallback(
    (value: string) => {
      setUrlTouched(true);
      const result = validateServerUrl(value);
      setUrlError(result.isValid ? null : result.errorMessage);
    },
    [setUrlTouched, setUrlError],
  );

  // Shared utility function to generate server config
  const generateServerConfig = useCallback(() => {
    if (transportType === "stdio") {
      return {
        command,
        args: args.trim() ? args.split(/\s+/) : [],
        env: { ...env },
      };
    }
    if (transportType === "sse") {
      return {
        type: "sse",
        url: sseUrl,
        note: "For SSE connections, add this URL directly in your MCP Client",
      };
    }
    if (transportType === "streamable-http") {
      return {
        type: "streamable-http",
        url: sseUrl,
        note: "For Streamable HTTP connections, add this URL directly in your MCP Client",
      };
    }
    return {};
  }, [transportType, command, args, env, sseUrl]);

  // Memoized config entry generator
  const generateMCPServerEntry = useCallback(() => {
    return JSON.stringify(generateServerConfig(), null, 4);
  }, [generateServerConfig]);

  // Memoized config file generator
  const generateMCPServerFile = useCallback(() => {
    return JSON.stringify(
      {
        mcpServers: {
          "default-server": generateServerConfig(),
        },
      },
      null,
      4,
    );
  }, [generateServerConfig]);

  // Memoized copy handlers
  const handleCopyServerEntry = useCallback(() => {
    try {
      const configJson = generateMCPServerEntry();
      navigator.clipboard
        .writeText(configJson)
        .then(() => {
          setCopiedServerEntry(true);

          toast({
            title: "Config entry copied",
            description:
              transportType === "stdio"
                ? "Server configuration has been copied to clipboard. Add this to your mcp.json inside the 'mcpServers' object with your preferred server name."
                : transportType === "streamable-http"
                  ? "Streamable HTTP URL has been copied. Use this URL directly in your MCP Client."
                  : "SSE URL has been copied. Use this URL directly in your MCP Client.",
          });

          setTimeout(() => {
            setCopiedServerEntry(false);
          }, 2000);
        })
        .catch((error) => {
          reportError(error);
        });
    } catch (error) {
      reportError(error);
    }
  }, [generateMCPServerEntry, transportType, toast, reportError]);

  const handleCopyServerFile = useCallback(() => {
    try {
      const configJson = generateMCPServerFile();
      navigator.clipboard
        .writeText(configJson)
        .then(() => {
          setCopiedServerFile(true);

          toast({
            title: "Servers file copied",
            description:
              "Servers configuration has been copied to clipboard. Add this to your mcp.json file. Current testing server will be added as 'default-server'",
          });

          setTimeout(() => {
            setCopiedServerFile(false);
          }, 2000);
        })
        .catch((error) => {
          reportError(error);
        });
    } catch (error) {
      reportError(error);
    }
  }, [generateMCPServerFile, toast, reportError]);

  return (
    // [spring-ai-mcp-inspector PATCH] demo E2E contract (#378): stable sidebar anchor, was selected by Tailwind classes .bg-card.border-r.
    <div data-testid="sidebar" className="bg-card border-r border-border flex flex-col h-full">
      <div className="flex items-center justify-between p-4 border-b border-gray-200 dark:border-border">
        <div className="flex items-center">
          <h1 className="ml-2 text-lg font-semibold">
            {`MCP Inspector v${version}`}
          </h1>
        </div>
      </div>

      {/* [spring-ai-mcp-inspector PATCH] Issue #269: stable anchor for the
          sidebar scroll area: the fold checks reset its scrollTop and
          probe its height (see NOTICE.d/connect-cta.txt). */}
      <div
        className="p-4 flex-1 overflow-auto"
        data-testid="sidebar-scroll-area"
      >
        <div className="space-y-4">
          <div className="space-y-2">
            <label
              className="text-sm font-medium"
              htmlFor="transport-type-select"
            >
              Transport Type
            </label>
            <Select
              value={transportType}
              onValueChange={(value: "stdio" | "sse" | "streamable-http") =>
                setTransportType(value)
              }
            >
              <SelectTrigger id="transport-type-select">
                <SelectValue placeholder="Select transport type" />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="stdio">STDIO</SelectItem>
                <SelectItem value="sse">SSE</SelectItem>
                <SelectItem value="streamable-http">Streamable HTTP</SelectItem>
              </SelectContent>
            </Select>
          </div>

          {/* [spring-ai-mcp-inspector PATCH] Stale auth-profile bindings
              (issue #267): a saved connection references a profile name the
              server no longer serves (restarted in-memory store, or a backend
              without the auth-profile API). Names are rendered as React text
              nodes, so any markup inside a stored name is escaped. */}
          {staleAuthProfileBindings && staleAuthProfileBindings.length > 0 && (
            <div className="space-y-2">
              {staleAuthProfileBindings.map((conn) => (
                <div
                  key={conn.id}
                  className="bg-amber-50 dark:bg-amber-950 border border-amber-300 dark:border-amber-800 text-amber-800 dark:text-amber-200 rounded-lg p-3"
                  data-testid={`stale-auth-binding-${conn.id}`}
                  role="status"
                >
                  <p className="text-xs">
                    Connection <span className="font-medium">{conn.name}</span>{" "}
                    is bound to auth profile{" "}
                    <span className="font-medium">{conn.authProfileName}</span>,
                    which is missing on this server.
                  </p>
                  <div className="flex flex-wrap gap-2 mt-2">
                    <Button
                      size="sm"
                      variant="outline"
                      className="h-7 text-xs"
                      onClick={() => onUnlinkAuthProfile?.(conn.id)}
                      data-testid={`stale-auth-binding-unlink-${conn.id}`}
                    >
                      Unlink profile
                    </Button>
                    <Button
                      size="sm"
                      variant="outline"
                      className="h-7 text-xs"
                      onClick={() => onOpenAuthSettings?.()}
                      data-testid="stale-auth-binding-open-settings"
                    >
                      Open Auth Settings
                    </Button>
                  </div>
                </div>
              ))}
            </div>
          )}

          {/* [spring-ai-mcp-inspector PATCH] Saved connections (#121). */}
          <div className="space-y-2">
            <Button
              variant="outline"
              onClick={() => setShowSavedConnections(!showSavedConnections)}
              className="flex items-center w-full"
              aria-expanded={showSavedConnections}
            >
              {showSavedConnections ? (
                <ChevronDown className="w-4 h-4 mr-2" />
              ) : (
                <ChevronRight className="w-4 h-4 mr-2" />
              )}
              <Bookmark className="w-4 h-4 mr-2" />
              Saved Connections
            </Button>
            {showSavedConnections && (
              <div className="space-y-2">
                {savedConnections.length === 0 ? (
                  <p className="text-xs text-muted-foreground px-1">
                    No saved connections yet.
                  </p>
                ) : (
                  <div className="space-y-1 max-h-48 overflow-y-auto">
                    {[...savedConnections]
                      .sort((a, b) => b.lastUsedAt - a.lastUsedAt)
                      .map((conn) => (
                        <div
                          key={conn.id}
                          className={`flex items-center gap-2 p-2 rounded cursor-pointer text-sm hover:bg-accent ${
                            activeConnectionId === conn.id
                              ? "bg-accent border border-border"
                              : "border border-transparent"
                          }`}
                          onClick={() => onSelectConnection(conn)}
                          data-testid={`saved-connection-${conn.id}`}
                        >
                          <div className="flex-1 min-w-0">
                            <div className="font-medium truncate">
                              {conn.name}
                            </div>
                            <div className="text-xs text-muted-foreground flex items-center gap-1">
                              <span className="px-1 rounded bg-muted text-[10px] uppercase">
                                {conn.transport === "streamable-http"
                                  ? "HTTP"
                                  : conn.transport.toUpperCase()}
                              </span>
                              {conn.lastUsedAt > 0 && (
                                <span>
                                  {new Date(
                                    conn.lastUsedAt,
                                  ).toLocaleDateString()}
                                </span>
                              )}
                            </div>
                          </div>
                          <Button
                            variant="ghost"
                            size="icon"
                            className="h-6 w-6 p-0 shrink-0 text-muted-foreground hover:text-destructive"
                            onClick={(e) => {
                              e.stopPropagation();
                              onDeleteConnection(conn.id);
                            }}
                            title="Delete saved connection"
                            data-testid={`delete-saved-connection-${conn.id}`}
                          >
                            <Trash2 className="h-3 w-3" />
                          </Button>
                        </div>
                      ))}
                  </div>
                )}
                {isSaving ? (
                  <div className="flex gap-2">
                    <Input
                      placeholder="Connection name"
                      value={saveName}
                      onChange={(e) => setSaveName(e.target.value)}
                      className="font-mono text-sm h-8"
                      autoFocus
                      data-testid="save-connection-name-input"
                      onKeyDown={(e) => {
                        if (e.key === "Enter" && saveName.trim()) {
                          const result = onSaveConnection(saveName.trim());
                          if (result) {
                            setSaveName("");
                            setIsSaving(false);
                          }
                        }
                        if (e.key === "Escape") {
                          setSaveName("");
                          setIsSaving(false);
                        }
                      }}
                    />
                    <Button
                      size="sm"
                      variant="default"
                      className="h-8"
                      disabled={!saveName.trim()}
                      onClick={() => {
                        if (saveName.trim()) {
                          const result = onSaveConnection(saveName.trim());
                          if (result) {
                            setSaveName("");
                            setIsSaving(false);
                          }
                        }
                      }}
                      data-testid="confirm-save-connection"
                    >
                      Save
                    </Button>
                    <Button
                      size="sm"
                      variant="ghost"
                      className="h-8"
                      onClick={() => {
                        setSaveName("");
                        setIsSaving(false);
                      }}
                    >
                      Cancel
                    </Button>
                  </div>
                ) : (
                  <Button
                    variant="outline"
                    size="sm"
                    className="w-full"
                    onClick={() => {
                      setSaveName("");
                      setIsSaving(true);
                    }}
                    data-testid="save-current-connection"
                  >
                    <Plus className="w-3 h-3 mr-2" />
                    Save Current
                  </Button>
                )}
                {/* [spring-ai-mcp-inspector PATCH] Warn that header and env
                    values are not persisted, only their names. Combined into
                    one <p>; text explains what IS stored vs what gets lost.
                    Check any enabled header name or env key presence, not
                    value: after restore, values are stripped empty and the
                    warning must still show. */}
                {(customHeaders.some(
                  (h) =>
                    h.enabled &&
                    h.name.trim() !== "",
                ) ||
                  (env && Object.keys(env).length > 0)) && (
                  <p className="text-xs text-amber-600 dark:text-amber-400 px-1">
                    Header and environment variable values are not saved, only
                    their names; re-enter them after restoring.
                  </p>
                )}
              </div>
            )}
          </div>
          {/* [spring-ai-mcp-inspector PATCH] Render connection failure
              alerts at the TOP of the config pane, above the URL/command
              inputs, so they are immediately visible without scrolling
              (see NOTICE.d/connect-error-alert.txt,
              NOTICE.d/connect-error-toast.txt and
              NOTICE.d/connect-timeout-banner.txt). Shows structured
              per-phase timeout info when available. */}
          {connectionError && (() => {
            // [spring-ai-mcp-inspector PATCH] Render the raw failure message
            // only when it adds detail beyond the reason label (issue #329):
            // for classified causes the proxy message is a generic
            // restatement, and showing both duplicated the refusal cause.
            const failureDetail = connectFailureDetail(connectionError);
            if (connectionError.reason === "unauthorized") {
              return (
                <div
                  role="alert"
                  data-testid="connect-error-alert"
                  className="bg-amber-50 dark:bg-amber-950 border border-amber-300 dark:border-amber-800 text-amber-800 dark:text-amber-200 rounded-lg p-3 mb-4"
                >
                  <div className="flex items-center gap-2 mb-1">
                    <Lock className="w-4 h-4 flex-shrink-0" />
                    <span className="text-sm font-medium">
                      Authentication Required
                    </span>
                  </div>
                  <p className="text-xs mb-2">
                    The inspector server requires authentication via the{" "}
                    <code className="text-xs bg-amber-100 dark:bg-amber-900 px-1 rounded">
                      X-MCP-Inspector-Auth
                    </code>{" "}
                    header. The auth token is generated at server start.
                    <br />
                    Find it in the server log or configuration, then add it as a
                    custom header in the Configuration panel below.
                    {connectionError.message && (
                      <>
                        <br />
                        {connectionError.message}
                      </>
                    )}
                  </p>
                  <Button
                    data-testid="retry-connect-button"
                    size="sm"
                    variant="outline"
                    className="w-full"
                    onClick={onConnect}
                  >
                    <RotateCcw className="w-4 h-4 mr-2" />
                    Retry
                  </Button>
                </div>
              );
            }
            if (
              connectionError.reason === "timeout" &&
              connectionError.phase
            ) {
              return (
                <div
                  role="alert"
                  data-testid="connect-error-alert"
                  className="bg-red-50 dark:bg-red-950 border border-red-300 dark:border-red-800 text-red-800 dark:text-red-200 rounded-lg p-3 mb-4"
                >
                  <div className="flex items-center gap-2 mb-1">
                    <AlertTriangle className="w-4 h-4 flex-shrink-0" />
                    <span className="text-sm font-medium">
                      Connection timed out
                    </span>
                  </div>
                  <p className="text-xs mb-2">
                    <span className="font-medium">
                      {humanReadablePhase(connectionError.phase)}
                    </span>
                    {" \u2014 "}
                    {connectionError.elapsedMs != null &&
                    connectionError.budgetMs != null
                      ? formatBudgetBreakdown(
                          connectionError.elapsedMs,
                          connectionError.budgetMs,
                        )
                      : ""}
                    {connectionError.message && (
                      <>
                        <br />
                        {connectionError.message}
                      </>
                    )}
                  </p>
                  {/* [spring-ai-mcp-inspector PATCH] No "Increase Connection
                      timeout" hint here: the connection-timeout input ships
                      in PR #241, so on this base there is no field to focus
                      and the hint would be a silent no-op (review finding F3
                      on #243). Re-add the focus hint together with that
                      field. */}
                  <div className="grid grid-cols-2 gap-2">
                    <Button
                      data-testid="retry-connect-button"
                      size="sm"
                      variant="outline"
                      onClick={onConnect}
                    >
                      <RotateCcw className="w-4 h-4 mr-2" />
                      Retry
                    </Button>
                    <Button
                      data-testid="reset-session-button"
                      size="sm"
                      variant="default"
                      onClick={onResetSession}
                    >
                      <RefreshCw className="w-4 h-4 mr-2" />
                      Reset session
                    </Button>
                  </div>
                </div>
              );
            }
            return (
              <div
                role="alert"
                data-testid="connect-error-alert"
                className="bg-red-50 dark:bg-red-950 border border-red-300 dark:border-red-800 text-red-800 dark:text-red-200 rounded-lg p-3 mb-4"
              >
                <div className="flex items-center gap-2 mb-1">
                  <AlertTriangle className="w-4 h-4 flex-shrink-0" />
                  <span className="text-sm font-medium">
                    Failed to connect to the MCP server
                  </span>
                </div>
                <p className="text-xs mb-2">
                  {humanReadableReason(connectionError.reason)}
                  {failureDetail && (
                    <>
                      <br />
                      {failureDetail}
                    </>
                  )}
                </p>
                {/* [spring-ai-mcp-inspector PATCH] Transport-switch hint
                    (issue #250): the strong hint adds the verbatim S1 copy,
                    the upstream/local refs links and a Switch to SSE button;
                    the weak hint adds the S2 paragraph only, without links or
                    a button. A failure without a hint keeps the legacy alert
                    byte-identical. */}
                {connectionError.hint?.kind === "sse_only" && (
                  <div
                    data-testid="connect-hint-strong"
                    className="text-amber-700 dark:text-amber-300"
                  >
                    <p className="text-xs mb-2">{CONNECT_HINT_STRONG_TEXT}</p>
                    <p className="text-xs mb-2">
                      Refs:{" "}
                      <a
                        href={CONNECT_HINT_UPSTREAM_REF_URL}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="underline"
                      >
                        {CONNECT_HINT_UPSTREAM_REF_LABEL}
                      </a>
                      {", "}
                      <a
                        href={CONNECT_HINT_LOCAL_REF_URL}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="underline"
                      >
                        {CONNECT_HINT_LOCAL_REF_LABEL}
                      </a>
                    </p>
                    <Button
                      data-testid="switch-to-sse-button"
                      size="sm"
                      variant="outline"
                      className="w-full"
                      onClick={onSwitchToSse}
                    >
                      <ArrowRightLeft className="w-4 h-4 mr-2" />
                      Switch to SSE
                    </Button>
                  </div>
                )}
                {connectionError.hint?.kind === "maybe_sse" && (
                  <div
                    data-testid="connect-hint-weak"
                    className="text-amber-700 dark:text-amber-300"
                  >
                    <p className="text-xs mb-2">{CONNECT_HINT_WEAK_TEXT}</p>
                  </div>
                )}
                {connectionError.reason === "timeout" ? (
                  <div className="grid grid-cols-2 gap-2">
                    <Button
                      data-testid="retry-connect-button"
                      size="sm"
                      variant="outline"
                      onClick={onConnect}
                    >
                      <RotateCcw className="w-4 h-4 mr-2" />
                      Retry
                    </Button>
                    <Button
                      data-testid="reset-session-button"
                      size="sm"
                      variant="default"
                      onClick={onResetSession}
                    >
                      <RefreshCw className="w-4 h-4 mr-2" />
                      Reset session
                    </Button>
                  </div>
                ) : (
                  <Button
                    data-testid="retry-connect-button"
                    size="sm"
                    variant="outline"
                    className="w-full"
                    onClick={onConnect}
                  >
                    <RotateCcw className="w-4 h-4 mr-2" />
                    Retry
                  </Button>
                )}
              </div>
            );
          })()}

          {transportType === "stdio" ? (
            <>
              <div className="space-y-2">
                <label className="text-sm font-medium" htmlFor="command-input">
                  Command
                </label>
                <Input
                  id="command-input"
                  placeholder="Command"
                  value={command}
                  onChange={(e) => setCommand(e.target.value)}
                  onBlur={(e) => setCommand(e.target.value.trim())}
                  className="font-mono"
                />
              </div>
              <div className="space-y-2">
                <label
                  className="text-sm font-medium"
                  htmlFor="arguments-input"
                >
                  Arguments
                </label>
                <Input
                  id="arguments-input"
                  placeholder="Arguments (space-separated)"
                  value={args}
                  onChange={(e) => setArgs(e.target.value)}
                  className="font-mono"
                />
              </div>
            </>
          ) : (
            <>
              <div className="space-y-2">
                <label className="text-sm font-medium" htmlFor="sse-url-input">
                  URL
                </label>
                {/* [spring-ai-mcp-inspector PATCH] URL validation: onChange/onBlur/className on both Input elements (see NOTICE.d/url-validation.txt). */}
                {sseUrl ? (
                  <Tooltip>
                    <TooltipTrigger asChild>
                      <Input
                        id="sse-url-input"
                        data-testid="sse-url-input"
                        placeholder="URL"
                        value={sseUrl}
                        onChange={(e) => handleUrlChange(e.target.value)}
                        onBlur={(e) => handleUrlBlur(e.target.value)}
                        className={`font-mono ${urlError ? "border-red-500 focus-visible:ring-red-500" : ""}`}
                      />
                    </TooltipTrigger>
                    <TooltipContent>{sseUrl}</TooltipContent>
                  </Tooltip>
                ) : (
                  <Input
                    id="sse-url-input"
                    data-testid="sse-url-input"
                    placeholder="URL"
                    value={sseUrl}
                    onChange={(e) => handleUrlChange(e.target.value)}
                    onBlur={(e) => handleUrlBlur(e.target.value)}
                    className={`font-mono ${urlError ? "border-red-500 focus-visible:ring-red-500" : ""}`}
                  />
                )}
                {/* [spring-ai-mcp-inspector PATCH] Render URL validation error below input; data-testid anchors the demo E2E regression IT (issue #433). */}
                {urlError && (
                  <p
                    className="text-xs text-red-500 mt-1"
                    role="alert"
                    data-testid="sidebar-url-error"
                  >
                    {urlError}
                  </p>
                )}
              </div>

              {/* Connection Type switch - only visible for non-STDIO transport types */}
              <Tooltip>
                <TooltipTrigger asChild>
                  <div className="space-y-2">
                    <label
                      className="text-sm font-medium"
                      htmlFor="connection-type-select"
                    >
                      Connection Type
                    </label>
                    <Select
                      value={connectionType}
                      onValueChange={(value: "direct" | "proxy") =>
                        setConnectionType(value)
                      }
                    >
                      <SelectTrigger id="connection-type-select">
                        <SelectValue placeholder="Select connection type" />
                      </SelectTrigger>
                      <SelectContent>
                        <SelectItem value="proxy">Via Proxy</SelectItem>
                        <SelectItem value="direct">Direct</SelectItem>
                      </SelectContent>
                    </Select>
                  </div>
                </TooltipTrigger>
                <TooltipContent>{connectionTypeTip}</TooltipContent>
              </Tooltip>
            </>
          )}

          {/* [spring-ai-mcp-inspector PATCH] Connection timeout field.
               Proxy connections only: the budget is applied by the proxy
               (stdio: spawn+initialize, SSE/HTTP: connect+initialize) and
               direct connections never build a proxy URL, so the field is
               hidden for them. Empty = proxy default (30s). Validation:
               whole seconds 1..600, matching ProxyConnectionBudgets. */}
          {connectionType === "proxy" && (
          <div className="space-y-2">
            <label className="text-sm font-medium" htmlFor="connection-timeout-input">
              Connection timeout (s)
            </label>
            <Input
              id="connection-timeout-input"
              type="number"
              min="1"
              max="600"
              step="1"
              placeholder="30 (default)"
              value={connectionTimeout}
              onChange={(e) => setConnectionTimeout(e.target.value)}
              onBlur={validateConnectionTimeout}
              className={`font-mono ${timeoutError ? "border-red-500 focus-visible:ring-red-500" : ""}`}
            />
            {timeoutError && (
              <p className="text-xs text-red-500 mt-1" role="alert">
                {timeoutError}
              </p>
            )}
          </div>
          )}

          {transportType === "stdio" && (
            <div className="space-y-2">
              <Button
                variant="outline"
                onClick={() => setShowEnvVars(!showEnvVars)}
                className="flex items-center w-full"
                data-testid="env-vars-button"
                aria-expanded={showEnvVars}
              >
                {showEnvVars ? (
                  <ChevronDown className="w-4 h-4 mr-2" />
                ) : (
                  <ChevronRight className="w-4 h-4 mr-2" />
                )}
                Environment Variables
              </Button>
              {showEnvVars && (
                <div className="space-y-2">
                  {Object.entries(env).map(([key, value], idx) => (
                    <div key={idx} className="space-y-2 pb-4">
                      <div className="flex gap-2">
                        <Input
                          aria-label={`Environment variable key ${idx + 1}`}
                          placeholder="Key"
                          value={key}
                          onChange={(e) => {
                            const newKey = e.target.value;
                            const newEnv = Object.entries(env).reduce(
                              (acc, [k, v]) => {
                                if (k === key) {
                                  acc[newKey] = value;
                                } else {
                                  acc[k] = v;
                                }
                                return acc;
                              },
                              {} as Record<string, string>,
                            );
                            setEnv(newEnv);
                            setShownEnvVars((prev) => {
                              const next = new Set(prev);
                              if (next.has(key)) {
                                next.delete(key);
                                next.add(newKey);
                              }
                              return next;
                            });
                          }}
                          className="font-mono"
                        />
                        <Button
                          variant="destructive"
                          size="icon"
                          className="h-9 w-9 p-0 shrink-0"
                          onClick={() => {
                            // eslint-disable-next-line @typescript-eslint/no-unused-vars
                            const { [key]: _removed, ...rest } = env;
                            setEnv(rest);
                          }}
                        >
                          ×
                        </Button>
                      </div>
                      <div className="flex gap-2">
                        <Input
                          aria-label={`Environment variable value ${idx + 1}`}
                          type={shownEnvVars.has(key) ? "text" : "password"}
                          placeholder="Value"
                          value={value}
                          onChange={(e) => {
                            const newEnv = { ...env };
                            newEnv[key] = e.target.value;
                            setEnv(newEnv);
                          }}
                          className="font-mono"
                        />
                        <Button
                          variant="outline"
                          size="icon"
                          className="h-9 w-9 p-0 shrink-0"
                          onClick={() => {
                            setShownEnvVars((prev) => {
                              const next = new Set(prev);
                              if (next.has(key)) {
                                next.delete(key);
                              } else {
                                next.add(key);
                              }
                              return next;
                            });
                          }}
                          aria-label={
                            shownEnvVars.has(key) ? "Hide value" : "Show value"
                          }
                          aria-pressed={shownEnvVars.has(key)}
                          title={
                            shownEnvVars.has(key) ? "Hide value" : "Show value"
                          }
                        >
                          {shownEnvVars.has(key) ? (
                            <Eye className="h-4 w-4" aria-hidden="true" />
                          ) : (
                            <EyeOff className="h-4 w-4" aria-hidden="true" />
                          )}
                        </Button>
                      </div>
                    </div>
                  ))}
                  <Button
                    variant="outline"
                    className="w-full mt-2"
                    onClick={() => {
                      const key = "";
                      const newEnv = { ...env };
                      newEnv[key] = "";
                      setEnv(newEnv);
                    }}
                  >
                    Add Environment Variable
                  </Button>
                </div>
              )}
            </div>
          )}

          {/* Always show both copy buttons for all transport types */}
          <div className="grid grid-cols-2 gap-2 mt-2">
            <Tooltip>
              <TooltipTrigger asChild>
                <Button
                  variant="outline"
                  size="sm"
                  onClick={handleCopyServerEntry}
                  className="w-full"
                >
                  {copiedServerEntry ? (
                    <CheckCheck className="h-4 w-4 mr-2" />
                  ) : (
                    <Copy className="h-4 w-4 mr-2" />
                  )}
                  Server Entry
                </Button>
              </TooltipTrigger>
              <TooltipContent>Copy Server Entry</TooltipContent>
            </Tooltip>
            <Tooltip>
              <TooltipTrigger asChild>
                <Button
                  variant="outline"
                  size="sm"
                  onClick={handleCopyServerFile}
                  className="w-full"
                >
                  {copiedServerFile ? (
                    <CheckCheck className="h-4 w-4 mr-2" />
                  ) : (
                    <Copy className="h-4 w-4 mr-2" />
                  )}
                  Servers File
                </Button>
              </TooltipTrigger>
              <TooltipContent>Copy Servers File</TooltipContent>
            </Tooltip>
          </div>

          {/* [spring-ai-mcp-inspector PATCH] Named auth profiles panel
              (issue #54): editor/selector for the four profile kinds, list /
              rename / delete, prefill selection, auth-code PKCE flow. */}
          {profiles && onProfilesChange && onActiveProfileChange && (
            <div className="space-y-2 p-3 rounded border">
              <AuthProfiles
                config={config}
                profiles={profiles}
                onProfilesChange={onProfilesChange}
                activeProfileId={activeProfileId ?? null}
                onActiveProfileChange={onActiveProfileChange}
                transportType={transportType}
              />
            </div>
          )}

          <div className="space-y-2">
            <Button
              variant="outline"
              onClick={() => setShowAuthConfig(!showAuthConfig)}
              className="flex items-center w-full"
              data-testid="auth-button"
              aria-expanded={showAuthConfig}
            >
              {showAuthConfig ? (
                <ChevronDown className="w-4 h-4 mr-2" />
              ) : (
                <ChevronRight className="w-4 h-4 mr-2" />
              )}
              Authentication
            </Button>
            {showAuthConfig && (
              <>
                {/* Custom Headers Section */}
                <div className="p-3 rounded border overflow-hidden">
                  <CustomHeaders
                    headers={customHeaders}
                    onChange={setCustomHeaders}
                  />
                </div>
                {transportType !== "stdio" && (
                  // OAuth Configuration
                  <div className="space-y-2 p-3  rounded border">
                    <h4 className="text-sm font-semibold flex items-center">
                      OAuth 2.0 Flow
                    </h4>
                    <div className="space-y-2">
                      <label className="text-sm font-medium">Client ID</label>
                      <Input
                        placeholder="Client ID"
                        onChange={(e) => setOauthClientId(e.target.value)}
                        value={oauthClientId}
                        data-testid="oauth-client-id-input"
                        className="font-mono"
                      />
                      <label className="text-sm font-medium">
                        Client Secret
                      </label>
                      <div className="flex gap-2">
                        <Input
                          type={showClientSecret ? "text" : "password"}
                          placeholder="Client Secret (optional)"
                          onChange={(e) => setOauthClientSecret(e.target.value)}
                          value={oauthClientSecret}
                          data-testid="oauth-client-secret-input"
                          className="font-mono"
                        />
                        <Button
                          variant="outline"
                          size="icon"
                          className="h-9 w-9 p-0 shrink-0"
                          onClick={() => setShowClientSecret(!showClientSecret)}
                          aria-label={
                            showClientSecret ? "Hide secret" : "Show secret"
                          }
                          aria-pressed={showClientSecret}
                          title={
                            showClientSecret ? "Hide secret" : "Show secret"
                          }
                        >
                          {showClientSecret ? (
                            <Eye className="h-4 w-4" aria-hidden="true" />
                          ) : (
                            <EyeOff className="h-4 w-4" aria-hidden="true" />
                          )}
                        </Button>
                      </div>
                      <label className="text-sm font-medium">
                        Redirect URL
                      </label>
                      <Input
                        readOnly
                        placeholder="Redirect URL"
                        value={window.location.origin + "/oauth/callback"}
                        className="font-mono"
                      />
                      <label className="text-sm font-medium">Scope</label>
                      <Input
                        placeholder="Scope (space-separated)"
                        onChange={(e) => setOauthScope(e.target.value)}
                        value={oauthScope}
                        data-testid="oauth-scope-input"
                        className="font-mono"
                      />
                    </div>
                  </div>
                )}
              </>
            )}
          </div>
          {/* Configuration */}
          <div className="space-y-2">
            <Button
              variant="outline"
              onClick={() => setShowConfig(!showConfig)}
              className="flex items-center w-full"
              data-testid="config-button"
              aria-expanded={showConfig}
            >
              {showConfig ? (
                <ChevronDown className="w-4 h-4 mr-2" />
              ) : (
                <ChevronRight className="w-4 h-4 mr-2" />
              )}
              <Settings className="w-4 h-4 mr-2" />
              Configuration
            </Button>
            {showConfig && (
              <div className="space-y-2">
                {Object.entries(config).map(([key, configItem]) => {
                  const configKey = key as keyof InspectorConfig;
                  return (
                    <div key={key} className="space-y-2">
                      <div className="flex items-center gap-1">
                        <label
                          className="text-sm font-medium text-green-600 break-all"
                          htmlFor={`${configKey}-input`}
                        >
                          {configItem.label}
                        </label>
                        <Tooltip>
                          <TooltipTrigger asChild>
                            <HelpCircle className="h-4 w-4 text-muted-foreground" />
                          </TooltipTrigger>
                          <TooltipContent>
                            {configItem.description}
                          </TooltipContent>
                        </Tooltip>
                      </div>
                      {typeof configItem.value === "number" ? (
                        <Input
                          id={`${configKey}-input`}
                          type="number"
                          data-testid={`${configKey}-input`}
                          value={configItem.value}
                          onChange={(e) => {
                            const newConfig = { ...config };
                            newConfig[configKey] = {
                              ...configItem,
                              value: Number(e.target.value),
                            };
                            setConfig(newConfig);
                          }}
                          className="font-mono"
                        />
                      ) : typeof configItem.value === "boolean" ? (
                        <Select
                          data-testid={`${configKey}-select`}
                          value={configItem.value.toString()}
                          onValueChange={(val) => {
                            const newConfig = { ...config };
                            newConfig[configKey] = {
                              ...configItem,
                              value: val === "true",
                            };
                            setConfig(newConfig);
                          }}
                        >
                          <SelectTrigger id={`${configKey}-input`}>
                            <SelectValue />
                          </SelectTrigger>
                          <SelectContent>
                            <SelectItem value="true">True</SelectItem>
                            <SelectItem value="false">False</SelectItem>
                          </SelectContent>
                        </Select>
                      ) : (
                        <Input
                          id={`${configKey}-input`}
                          data-testid={`${configKey}-input`}
                          value={configItem.value}
                          onChange={(e) => {
                            const newConfig = { ...config };
                            newConfig[configKey] = {
                              ...configItem,
                              value: e.target.value,
                            };
                            setConfig(newConfig);
                          }}
                          className="font-mono"
                        />
                      )}
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          {/* Connection error alert is rendered at the top of the config
              pane below (see NOTICE.d/connect-error-alert.txt). */}

          <div className="space-y-2">
            <div className="flex items-center justify-center space-x-2 mb-4">
              <div
                className={`w-2 h-2 rounded-full ${(() => {
                  switch (connectionStatus) {
                    case "connected":
                      return "bg-green-500";
                    case "error":
                      return "bg-red-500";
                    case "error-connecting-to-proxy":
                      return "bg-red-500";
                    default:
                      return "bg-gray-500";
                  }
                })()}`}
              />
              <span className="text-sm text-gray-600 dark:text-gray-400">
                {/* [spring-ai-mcp-inspector PATCH] Status text depends on error reason
                    instead of proxy token presence: unauthorized shows token hint,
                    connection_refused/dns show reachability hint, timeout shows
                    server-not-responding (see NOTICE.d/connect-error-alert.txt). */}
                {(() => {
                  switch (connectionStatus) {
                    case "connected":
                      return "Connected";
                    case "error": {
                      const reason = connectionError?.reason;
                      if (reason === "unauthorized") {
                        return "Connection Error - Check if your proxy token is correct";
                      }
                      if (reason === "connection_refused" || reason === "dns") {
                        return "Connection Error - Check if your MCP server is running and the URL is reachable";
                      }
                      if (reason === "timeout") {
                        return "Connection Error - The server is not responding";
                      }
                      return "Connection Error - Check if your MCP server is running";
                    }
                    case "error-connecting-to-proxy":
                      return "Error Connecting to MCP Inspector Proxy - Check Console logs";
                    default:
                      return "Disconnected";
                  }
                })()}
              </span>
            </div>
            {/* [spring-ai-mcp-inspector PATCH] Version badge: negotiated MCP
                protocol revision with compatibility notice, sourced from the
                client's own initialize handshake (works direct and via
                proxy, SSE and Streamable HTTP). */}
            {connectionStatus === "connected" && (
              <VersionBadge snapshot={initializeSnapshot ?? null} />
            )}

            {/* [spring-ai-mcp-inspector PATCH] D3 structured error banner
                (issue #54): exact code/reason/guidance/url from the proxy's
                `ProxyErrorDto` (SSE named `error` event / streamable body). */}
            {authError && (
              <div
                role="alert"
                data-testid="connection-error-dto"
                className="mb-4 rounded border border-red-300 bg-red-50 dark:bg-red-950 dark:border-red-800 p-3 text-xs space-y-1"
              >
                <div className="font-semibold text-red-700 dark:text-red-300">
                  {authError.status} {authError.code}
                </div>
                <div className="text-red-700 dark:text-red-300">
                  {authError.reason}
                </div>
                <div className="text-red-600 dark:text-red-400">
                  {authError.guidance}
                </div>
                {authError.url && (
                  <div className="break-all font-mono text-red-600 dark:text-red-400">
                    URL: {authError.url}
                  </div>
                )}
              </div>
            )}
            {/* [spring-ai-mcp-inspector PATCH] Keep-alive observability
                indicator and stale-connection warning banner (#235, t_3925eae7). */}
            {connectionStatus === "connected" && (
              <KeepAliveIndicator
                lastPingAt={keepAliveLastPingAt}
                isStale={keepAliveIsStale}
                observed={keepAliveObserved}
              />
            )}

            {connectionStatus === "connected" &&
              serverImplementation &&
              (() => {
                const websiteUrl = (
                  serverImplementation as { websiteUrl?: string }
                ).websiteUrl;
                let isValidWebsiteUrl = false;
                if (websiteUrl) {
                  try {
                    validateRedirectUrl(websiteUrl);
                    isValidWebsiteUrl = true;
                  } catch {
                    isValidWebsiteUrl = false;
                  }
                }
                const serverName = serverImplementation.name || "MCP Server";
                return (
                  <div className="bg-gray-50 dark:bg-gray-900 p-3 rounded-lg mb-4">
                    <div className="flex items-center gap-2 mb-1">
                      {(serverImplementation as WithIcons).icons &&
                      (serverImplementation as WithIcons).icons!.length > 0 ? (
                        <IconDisplay
                          icons={(serverImplementation as WithIcons).icons}
                          size="sm"
                        />
                      ) : (
                        <Server className="w-4 h-4 text-gray-500" />
                      )}
                      {websiteUrl && isValidWebsiteUrl ? (
                        <a
                          href={websiteUrl}
                          target="_blank"
                          rel="noopener noreferrer"
                          className="text-sm font-medium text-blue-600 dark:text-blue-400 hover:text-blue-700 dark:hover:text-blue-300 hover:underline transition-colors"
                        >
                          {serverName}
                        </a>
                      ) : (
                        <span className="text-sm font-medium text-gray-800 dark:text-gray-200">
                          {serverName}
                        </span>
                      )}
                    </div>
                    {websiteUrl && !isValidWebsiteUrl && (
                      <Tooltip>
                        <TooltipTrigger asChild>
                          <div className="flex items-center gap-1 text-yellow-600 dark:text-yellow-500 mb-1">
                            <AlertTriangle className="w-3.5 h-3.5 flex-shrink-0" />
                            <span className="text-xs font-normal">
                              Potentially malicious websiteURL field
                            </span>
                          </div>
                        </TooltipTrigger>
                        <TooltipContent>
                          <p className="max-w-xs break-all">{websiteUrl}</p>
                        </TooltipContent>
                      </Tooltip>
                    )}
                    {serverImplementation.version && (
                      <div className="text-xs text-gray-500 dark:text-gray-400">
                        Version: {serverImplementation.version}
                      </div>
                    )}
                  </div>
                );
              })()}

            {loggingSupported && connectionStatus === "connected" && (
              <div className="space-y-2">
                <label
                  className="text-sm font-medium"
                  htmlFor="logging-level-select"
                >
                  Logging Level
                </label>
                <Select
                  value={logLevel}
                  onValueChange={(value: LoggingLevel) =>
                    sendLogLevelRequest(value)
                  }
                >
                  <SelectTrigger id="logging-level-select">
                    <SelectValue placeholder="Select logging level" />
                  </SelectTrigger>
                  <SelectContent>
                    {Object.values(LoggingLevelSchema.enum).map((level) => (
                      <SelectItem key={level} value={level}>
                        {level}
                      </SelectItem>
                    ))}
                  </SelectContent>
                </Select>
              </div>
            )}
          </div>
        </div>
      </div>

      {/* [spring-ai-mcp-inspector PATCH] Issue #269: render the connect CTA
          buttons in a fixed region under the sidebar scroll area (a flex
          sibling of the scroll container, not sticky). A sticky overlay
          pinned over the scroll area intercepted clicks on sections
          scrolled underneath it (auth/config toggles under the bar in
          CI). As a flex region the Connect button stays inside the
          viewport at any section expansion and never covers content.
          Only the buttons live here: the status line, the connection
          error banner, the server card and the logging level stay in
          the scroll area above, so a tall error banner cannot squeeze
          the scroll area. The region gets a dedicated testid for the
          fold-visibility checks (InspectorUiIT#ConnectCtaArea). */}
      <div
        className="px-4 pb-4 pt-2 space-y-2"
        data-testid="sidebar-connect-region"
      >
        {connectionStatus === "connected" && (
          <div className="grid grid-cols-2 gap-4">
            <Button
              data-testid="connect-button"
              onClick={async () => {
                await onDisconnect();
                onConnect();
              }}
            >
              <RotateCcw className="w-4 h-4 mr-2" />
              {transportType === "stdio" ? "Restart" : "Reconnect"}
            </Button>
            <Button onClick={onDisconnect}>
              <RefreshCwOff className="w-4 h-4 mr-2" />
              Disconnect
            </Button>
          </div>
        )}
        {/* [spring-ai-mcp-inspector PATCH] Disable Connect when URL is invalid (non-STDIO transports). Block onConnect when invalid. */}
            {/* [spring-ai-mcp-inspector PATCH] Also block Connect when connection timeout is invalid (proxy connections only: direct never forwards the timeout, so a stale invalid persisted value must not silently lock Connect). */}
        {/* [spring-ai-mcp-inspector PATCH] issue #433: preventDefault on mousedown keeps focus in the URL field; otherwise the blur handler disables this button before the browser delivers the click, and the rejection toast never fires. */}
        {connectionStatus !== "connected" && (
          <Button
            className="w-full"
            data-testid="sidebar-connect-button"
            onClick={onConnect}
            onMouseDown={(e) => e.preventDefault()}
            disabled={
              (transportType !== "stdio" && !!urlError) ||
              (connectionType === "proxy" && !!timeoutError)
            }
          >
            <Play className="w-4 h-4 mr-2" />
            Connect
          </Button>
        )}

      </div>
      <div className="p-4 border-t">
        <div className="flex items-center justify-between">
          <Select
            value={theme}
            onValueChange={(value: string) =>
              setTheme(value as "system" | "light" | "dark")
            }
          >
            <SelectTrigger className="w-[100px]" id="theme-select">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="system">System</SelectItem>
              <SelectItem value="light">Light</SelectItem>
              <SelectItem value="dark">Dark</SelectItem>
            </SelectContent>
          </Select>

          <div className="flex items-center space-x-2">
            <Button variant="ghost" title="Inspector Documentation" asChild>
              <a
                href="https://modelcontextprotocol.io/docs/tools/inspector"
                target="_blank"
                rel="noopener noreferrer"
              >
                <CircleHelp className="w-4 h-4 text-foreground" />
              </a>
            </Button>
            <Button variant="ghost" title="Debugging Guide" asChild>
              <a
                href="https://modelcontextprotocol.io/docs/tools/debugging"
                target="_blank"
                rel="noopener noreferrer"
              >
                <Bug className="w-4 h-4 text-foreground" />
              </a>
            </Button>
            <Button
              variant="ghost"
              title="Report bugs or contribute on GitHub"
              asChild
            >
              <a
                href="https://github.com/modelcontextprotocol/inspector"
                target="_blank"
                rel="noopener noreferrer"
              >
                <Github className="w-4 h-4 text-foreground" />
              </a>
            </Button>
          </div>
        </div>
      </div>
    </div>
  );
};

export default Sidebar;
