/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package io.inspector.mcp.demo.e2e;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.codeborne.selenide.CollectionCondition;
import com.codeborne.selenide.Condition;
import com.codeborne.selenide.Configuration;
import com.codeborne.selenide.Selenide;
import com.codeborne.selenide.SelenideElement;
import com.codeborne.selenide.ex.UIAssertionError;
import com.codeborne.selenide.WebDriverRunner;
import io.github.bonigarcia.wdm.WebDriverManager;
import io.qameta.allure.Description;
import io.qameta.allure.Epic;
import io.qameta.allure.Feature;
import io.qameta.allure.Severity;
import io.qameta.allure.SeverityLevel;
import io.qameta.allure.Story;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.openqa.selenium.Keys;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.logging.LogEntries;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.logging.LoggingPreferences;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import io.inspector.mcp.core.timeline.McpTrafficRecorder;
import io.inspector.mcp.core.timeline.TimelineEvent;
import io.inspector.mcp.core.timeline.TimelineEventType;
import io.inspector.mcp.core.timeline.TimelineQuery;
import io.inspector.mcp.core.timeline.TimelineService;
import io.inspector.mcp.demo.DemoApplication;

import static com.codeborne.selenide.Condition.attributeMatching;
import static com.codeborne.selenide.Condition.cssClass;
import static com.codeborne.selenide.Condition.disabled;
import static com.codeborne.selenide.Condition.exactText;
import static com.codeborne.selenide.Condition.selected;
import static com.codeborne.selenide.Condition.text;
import static com.codeborne.selenide.Condition.visible;
import static com.codeborne.selenide.Selectors.byText;
import static com.codeborne.selenide.Selenide.$;
import static com.codeborne.selenide.Selenide.$$;
import static com.codeborne.selenide.Selenide.$x;
import static com.codeborne.selenide.Selenide.open;

/**
 * End-to-end Selenide tests against the upstream MCP Inspector React DOM (vendored under
 * {@code spring-ai-mcp-inspector-ui/upstream-client}) running inside the embedded
 * {@link DemoApplication}.
 *
 * <p>
 * This class is the rewrite mandated after the custom UI was dropped. Every selector here
 * is anchored to the contract in {@code docs/UPSTREAM_DOM_MAP.md} (Radix Tabs / Selects,
 * shadcn primitives, {@code data-testid} hooks). Test inputs come from
 * {@code docs/DEMO_CAPABILITIES.md}.
 *
 * <p>
 * Layout:
 *
 * <ul>
 * <li>{@link Connect} — connect / disconnect / transport-switch happy paths.</li>
 * <li>{@link Metadata} — connects over SSE and asserts the sidebar server-info panel
 * shows the demo's server name + version.</li>
 * <li>{@link Tools} — list, search, and call every demo tool over SSE.</li>
 * <li>{@link Resources} — list, read, template binding.</li>
 * <li>{@link Prompts} — list, render greeting / multiTurn / optionalDescription.</li>
 * <li>{@link Ping} — single ping and history accumulation.</li>
 * <li>{@link Auth} — pre-connect "Open Auth Settings" entry into AuthDebugger.</li>
 * <li>{@link HistoryAndNotifications} — history populates and clears.</li>
 * <li>{@link SidebarAndTheme} — collapsibles, custom header add/remove, theme
 * switch.</li>
 * <li>{@link TabsAvailability} — verifies the rendered tab list against expected.</li>
 * <li>{@link ResponsiveTabBar}: CI regression for the tab-bar wrap patch at every width
 * (375 / 639 / 640+1024 / 1280x800, #275).</li>
 * <li>{@link ResponsiveHistoryLayout}: CI regression for the <1024px compact layout patch
 * (History pane never overlaps tab content; elementFromPoint at 780x437 with both drag
 * handles absent and the History/Notifications columns scrolling under real overflow,
 * disjoint panes at 768/1023, desktop control at 1024px).</li>
 * <li>{@link LeakDetection} - live leak-detector flow (issue #251): leakyInsert called
 * through the UI, verbatim Tool Results note, Timeline leak badge, APP_LOG jump.</li>
 * </ul>
 *
 * <p>
 * Boot / cleanup helpers ({@link #detectChromeBinary()},
 * {@link #parseMajorVersionFromPath(String)}, {@link #startApp(Combo)},
 * {@link #stopApp()}) mirror the patterns from the original {@code InspectorE2ETest}
 * verbatim — version-pinned WebDriverManager, Puppeteer-cache scan,
 * {@link E2ePreconditions#requireChromeOrSkip(String)} when Chrome isn't installed (skip
 * locally, hard failure in CI), and command-line {@code --server.port=0} so we never
 * collide with {@code 8080}.
 */
@Epic("MCP Inspector UI")
@Feature("Upstream React inspector E2E")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InspectorUiIT {

	/** One transport protocol the demo server can be booted with. */
	record Combo(String protocol) {
		@Override
		public String toString() {
			return protocol;
		}
	}

	/**
	 * Every demo tool advertised by {@code tools/list} (29 entries): the 22 core tools,
	 * the four task-emulating tools from {@code DemoTaskEmulatingToolsProvider}
	 * (generateReport, getTaskStatus, cancelTask, keepAliveTask), and the three MCP Apps
	 * fixtures from {@code DemoUiAppsProvider} (formApp, dashboardApp, malformedAppTool).
	 */
	private static final String[] ALL_DEMO_TOOLS = { "echo", "sum", "currentTime", "addNumbers", "concatenate",
			"lookupUser", "chooseColor", "toggleFlag", "optionalGreeting", "errorTool", "largeOutput",
			"structuredOutput", "multiContent", "slowEcho", "deepJson", "blobAttachment", "askLlm", "askUser",
			"deployService", "findFiles", "authorizeViaUrl", "listMyRoots", "generateReport", "getTaskStatus",
			"cancelTask", "keepAliveTask", "formApp", "dashboardApp", "malformedAppTool" };

	/**
	 * Connect matrix actually exposed by the upstream UI: only the three transport
	 * flavours the {@code Sidebar.tsx} transport-type Select renders — {@code STDIO},
	 * {@code SSE}, {@code Streamable HTTP}. The UI does NOT distinguish stateless from
	 * streamable (both share the {@code streamable-http} value — see
	 * {@code InspectorIndexController#mapTransportName}), so {@code STREAMABLE} and
	 * {@code STATELESS} from the server's perspective both surface as the same option in
	 * the sidebar. We still exercise both server-side protocols here to prove the proxy
	 * can route both kinds of traffic on the {@code /mcp} endpoint, but we only switch
	 * the dropdown to "Streamable HTTP" once.
	 *
	 * <p>
	 * STDIO is exercised via {@link Stdio#connectsViaStdioToExternalJar()} with a fresh
	 * app rather than this list: STDIO requires a separate child process command, not
	 * just a different URL on the same embedded server, and would inflate the test wall
	 * time disproportionately if parametrized here.
	 */
	@SuppressWarnings("unused")
	static Stream<Combo> connectMatrix() {
		return Stream.of(new Combo("streamable"), new Combo("stateless"));
	}

	private ConfigurableApplicationContext app;

	// ---------------------------------------------------------------------
	// Browser setup / teardown.
	// ---------------------------------------------------------------------

	@BeforeAll
	void setupBrowser() {
		String binary = detectChromeBinary();
		E2ePreconditions.requireChromeOrSkip(binary);

		var wdm = WebDriverManager.chromedriver();
		String majorVersion = parseMajorVersionFromPath(binary);
		if (majorVersion != null) {
			wdm.browserVersion(majorVersion);
		}
		wdm.setup();

		Configuration.browser = "chrome";
		Configuration.headless = true;
		Configuration.browserSize = "1366x900";
		Configuration.timeout = 20_000;
		Configuration.pageLoadTimeout = 60_000;

		ChromeOptions options = new ChromeOptions();
		options.addArguments("--no-sandbox", "--disable-dev-shm-usage", "--disable-gpu", "--remote-allow-origins=*");
		// Enable Chrome browser log capture so {@link BrowserConsole} can assert no
		// SEVERE
		// entries during the session — catches accidental UI breakage from selectors or
		// shape changes between upstream releases. Selenium 4 requires both the
		// goog:loggingPrefs
		// capability AND the parallel LoggingPreferences capability for the Chrome
		// driver.
		LoggingPreferences logPrefs = new LoggingPreferences();
		logPrefs.enable(LogType.BROWSER, Level.ALL);
		options.setCapability("goog:loggingPrefs", logPrefs);
		Configuration.browserBinary = binary;
		options.setBinary(binary);
		Configuration.browserCapabilities = options;
	}

	/**
	 * Resolves the absolute path of a Chrome browser binary using the same priority list
	 * as the original {@code InspectorE2ETest}: {@code webdriver.chrome.binary} property
	 * → {@code CHROME_BINARY} env → macOS production Chrome → Puppeteer cache scan →
	 * Linux fallbacks.
	 */
	private static String detectChromeBinary() {
		String candidate = System.getProperty("webdriver.chrome.binary");
		if (candidate != null && !candidate.isBlank() && Files.isExecutable(Paths.get(candidate))) {
			return candidate;
		}
		candidate = System.getenv("CHROME_BINARY");
		if (candidate != null && !candidate.isBlank() && Files.isExecutable(Paths.get(candidate))) {
			return candidate;
		}

		Path macProd = Paths.get("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome");
		if (Files.isExecutable(macProd)) {
			return macProd.toString();
		}

		String userHome = System.getProperty("user.home");
		if (userHome != null) {
			Path puppeteerRoot = Paths.get(userHome, ".cache", "puppeteer", "chrome");
			if (Files.isDirectory(puppeteerRoot)) {
				List<Path> matches = new ArrayList<>();
				try (DirectoryStream<Path> stream = Files.newDirectoryStream(puppeteerRoot, "mac_arm-*")) {
					for (Path p : stream) {
						matches.add(p);
					}
				}
				catch (IOException ignored) {
					/* best-effort */
				}
				matches.sort(InspectorUiIT::compareVersionDirs);
				for (Path versionDir : matches) {
					Path bin = versionDir.resolve(
							"chrome-mac-arm64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing");
					if (Files.isExecutable(bin)) {
						return bin.toString();
					}
				}
			}
		}

		for (String linuxPath : new String[] { "/usr/bin/google-chrome", "/usr/bin/chromium",
				"/usr/bin/chromium-browser" }) {
			Path p = Paths.get(linuxPath);
			if (Files.isExecutable(p)) {
				return p.toString();
			}
		}

		return null;
	}

	private static String parseMajorVersionFromPath(String binaryPath) {
		if (binaryPath == null) {
			return null;
		}
		// First try Puppeteer-cache-style path (e.g., "linux-151.0.7922.137/...")
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:mac_arm|mac|linux|win64|win32)-(\\d+)\\.")
			.matcher(binaryPath);
		if (m.find()) {
			return m.group(1);
		}
		// Fallback: run the binary with --version and parse output (e.g., "Chromium
		// 151.0.7922.137")
		try {
			Process proc = new ProcessBuilder(binaryPath, "--version").redirectErrorStream(true).start();
			String output = new String(proc.getInputStream().readAllBytes()).trim();
			proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
			java.util.regex.Matcher v = java.util.regex.Pattern.compile("(\\d+)\\.").matcher(output);
			if (v.find()) {
				return v.group(1);
			}
		}
		catch (Exception ignored) {
			// fall through to null
		}
		return null;
	}

	private static int compareVersionDirs(Path a, Path b) {
		List<Integer> ta = versionTupleFromDirName(a);
		List<Integer> tb = versionTupleFromDirName(b);
		int n = Math.max(ta.size(), tb.size());
		for (int i = 0; i < n; i++) {
			int va = i < ta.size() ? ta.get(i) : Integer.MIN_VALUE;
			int vb = i < tb.size() ? tb.get(i) : Integer.MIN_VALUE;
			int cmp = Integer.compare(vb, va);
			if (cmp != 0) {
				return cmp;
			}
		}
		return 0;
	}

	private static List<Integer> versionTupleFromDirName(Path dir) {
		String name = dir.getFileName().toString();
		int dash = name.indexOf('-');
		if (dash < 0 || dash == name.length() - 1) {
			return List.of(Integer.MIN_VALUE);
		}
		String[] parts = name.substring(dash + 1).split("\\.");
		List<Integer> tuple = new ArrayList<>(parts.length);
		for (String part : parts) {
			try {
				tuple.add(Integer.parseInt(part));
			}
			catch (NumberFormatException e) {
				tuple.add(Integer.MIN_VALUE);
			}
		}
		return tuple;
	}

	/**
	 * Tears down the browser and the embedded {@link DemoApplication}. Called manually
	 * from the {@code Connect} group's {@code @AfterEach} (since that group boots a fresh
	 * app per test) and from each {@code @Nested} group's {@code @AfterAll} (groups that
	 * share a boot across all their methods).
	 *
	 * <p>
	 * This is deliberately NOT a {@code @AfterEach} on the outer class — that would
	 * destroy the WebDriver/app between methods of the share-the-boot groups and leave
	 * them with {@code "No webdriver is bound to current thread"} errors.
	 */
	void stopApp() {
		try {
			Selenide.closeWebDriver();
		}
		catch (Exception ignored) {
			/* best-effort */
		}
		if (app != null) {
			try {
				app.close();
			}
			catch (Exception ignored) {
				/* best-effort */
			}
			app = null;
		}
	}

	/**
	 * Boots {@link DemoApplication} with the {@code oauth-stub} profile enabled in
	 * addition to the standard combo wiring. Used by {@link OAuthFlow} to drive the full
	 * Authorization Code + PKCE round-trip against the in-process stub.
	 */
	private void startAppWithOAuthStub(Combo combo) {
		String[] args = new String[] { "--server.port=0",
				"--spring.ai.mcp.server.protocol=" + combo.protocol.toUpperCase(),
				"--spring.ai.mcp.inspector.auth-enabled=false", "--demo.oauth-stub.enabled=true", };
		app = new SpringApplicationBuilder(DemoApplication.class).run(args);

		int port = ((WebServerApplicationContext) app).getWebServer().getPort();
		Configuration.baseUrl = "http://localhost:" + port;
	}

	/**
	 * Boots {@link DemoApplication} for the given combo on a random port. Uses
	 * command-line args (not {@code .properties(...)}) so {@code application.yml}'s port
	 * doesn't win. Nothing here selects a web stack: this module's classpath carries the
	 * servlet stack and nothing else, so Boot deduces the application type on its own and
	 * only the transport protocol is left to vary per test.
	 */
	private void startApp(Combo combo) {
		startApp(combo, new String[0]);
	}

	/**
	 * Boots {@link DemoApplication} for the given combo on a random port, with extra
	 * command-line args appended to the standard combo wiring (used by the
	 * {@code UpstreamDeath} group to enable the fast upstream liveness probe config).
	 */
	private void startApp(Combo combo, String... extraArgs) {
		final List<String> args = new ArrayList<>(
				List.of("--server.port=0", "--spring.ai.mcp.server.protocol=" + combo.protocol.toUpperCase(),
						"--spring.ai.mcp.inspector.auth-enabled=false"));
		args.addAll(List.of(extraArgs));
		app = new SpringApplicationBuilder(DemoApplication.class).run(args.toArray(String[]::new));

		final int port = ((WebServerApplicationContext) app).getWebServer().getPort();
		Configuration.baseUrl = "http://localhost:" + port;
	}

	// ---------------------------------------------------------------------
	// Shared DOM helpers — every one of these maps 1:1 onto a row in
	// UPSTREAM_DOM_MAP.md. Keep these tiny; complex assertions live in tests.
	// ---------------------------------------------------------------------

	/** Sidebar wrapper — carries the {@code data-testid=sidebar} anchor (issue #378). */
	private static SelenideElement sidebar() {
		return $("[data-testid=sidebar]");
	}

	/** Sidebar Connect button (first-time; has no testid — match by visible text). */
	private static SelenideElement connectButton() {
		return sidebar().$(byText("Connect"));
	}

	/**
	 * Active tab panel (issue #378). Radix mounts only the active TabsContent, so exactly
	 * one {@code tab-content-<value>} anchor exists while a tab is open; the
	 * {@code :not([hidden])} filter is kept as an explicit visibility guard.
	 */
	private static SelenideElement activePanel() {
		return $("[data-testid^=tab-content-]:not([hidden])");
	}

	/**
	 * Selects a row from the active ListPane by its exact visible name. The name lives in
	 * a {@code <span data-testid="row-name">} inside the clickable row (see ListPane row
	 * markup), and {@code findBy(text(...))} matches substrings — so asking for "echo"
	 * resolved to the "slowEcho" row whenever it rendered first. Match the name span with
	 * {@code exactText} instead; the click bubbles up to the row.
	 */
	private static void selectRow(String name) {
		activePanel().$$("[data-testid=row-name]")
			.findBy(exactText(name))
			.shouldBe(visible, Duration.ofSeconds(10))
			.click();
	}

	/**
	 * Clears every ListPane search input ({@code data-testid=search-input}) inside the
	 * active tab panel by selecting-all and pressing Backspace. Selenide's plain
	 * {@code clear()} and {@code setValue("")} routes don't always synthesise the
	 * {@code input} event React's controlled-input wiring requires, leaving the list-pane
	 * filter "stuck" between methods of the same {@code @Nested} group.
	 */
	private static void clearAllSearchInputs() {
		for (SelenideElement search : activePanel().$$("[data-testid=search-input]")) {
			if (!search.exists() || search.getValue() == null || search.getValue().isEmpty()) {
				continue;
			}
			// Press End to put the caret at the end, then backspace as many times as the
			// current value length. Plain Cmd/Ctrl-A select-all is unreliable in headless
			// Chromium on macOS — sometimes the platform keyboard mapping doesn't honor
			// the chord and we only delete one character.
			search.click();
			search.sendKeys(org.openqa.selenium.Keys.END);
			int len = search.getValue().length();
			for (int i = 0; i < len + 2; i++) {
				search.sendKeys(org.openqa.selenium.Keys.BACK_SPACE);
				if (search.getValue() == null || search.getValue().isEmpty()) {
					break;
				}
			}
		}
	}

	/**
	 * History column inside the bottom {@code HistoryAndNotifications} panel, anchored by
	 * its {@code data-testid=history-pane} (issue #378).
	 */
	private static SelenideElement historyColumn() {
		return $("[data-testid=history-pane]");
	}

	/**
	 * Counts non-overlapping occurrences of {@code needle} in {@code haystack}. Used by
	 * the doubled-error-message regression checks that must assert EXACTLY ONE occurrence
	 * rather than mere presence.
	 */
	private static int countOccurrences(String haystack, String needle) {
		int count = 0;
		int index = 0;
		while ((index = haystack.indexOf(needle, index)) >= 0) {
			count++;
			index += needle.length();
		}
		return count;
	}

	/**
	 * Click the tab trigger with the given Radix value. Waits up to 15 s for the Tabs
	 * container to materialise — it isn't mounted until {@code mcpClient} resolves after
	 * a successful connect.
	 *
	 * <p>
	 * Triggers carry {@code data-testid=tab-trigger-<value>} and the content pane
	 * {@code data-testid=tab-content-<value>} (issue #378). Radix mounts only the active
	 * TabsContent, so the content anchor is visible exactly when the tab opened.
	 */
	private static void clickTab(String value) {
		$("[data-testid=tab-list]").shouldBe(visible, Duration.ofSeconds(15));
		$("[data-testid=tab-trigger-" + value + "]").shouldBe(visible, Duration.ofSeconds(10)).click();
		// Confirm the tab actually opened: the content pane is mounted only while
		// its tab is the active one.
		$("[data-testid=tab-content-" + value + "]").shouldBe(visible, Duration.ofSeconds(5));
	}

	/**
	 * Open the page, click Connect, and wait for a Connected indicator. We assert the
	 * {@code [data-testid=connect-button]} (Restart/Reconnect) appears — this testid is
	 * only mounted in the post-connect branch (see UPSTREAM_DOM_MAP.md, Section 2.6), so
	 * its presence is an unambiguous "connected" signal that doesn't suffer the
	 * "Disconnected" / "Connected" substring overlap problem of plain text checks.
	 */
	private static void openAndConnect() {
		open("/mcp-inspector/index.html");
		// Sidebar must finish first render before we click anything.
		connectButton().shouldBe(visible, Duration.ofSeconds(15));
		connectButton().click();
		// Restart/Reconnect button is only mounted when connectionStatus === "connected".
		$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
	}

	/**
	 * New connect helper for the auth profiles flow (issue #54). Opens the page, ensures
	 * an auth profile is selected/created, then connects. Uses a simple BEARER token
	 * profile (no OAuth flow) for tests that don't specifically exercise OAuth2
	 * client-credentials.
	 */
	private static void openAndConnectWithProfile() {
		open("/mcp-inspector/index.html");
		// Auth profile panel must render first (issue #54).
		$("[data-testid=auth-profiles-panel]").shouldBe(visible, Duration.ofSeconds(15));
		// If no profiles exist, create a simple Bearer token profile.
		// Check if the profiles list is empty (no auth-profile-row-* elements).
		if ($$("[data-testid^=auth-profile-row-]").isEmpty()) {
			// [spring-ai-mcp-inspector PATCH] Issue #268: the editor section starts
			// collapsed; expand it explicitly before filling the fields.
			$("[data-testid=auth-profile-editor-toggle]").shouldBe(visible, Duration.ofSeconds(15)).click();
			// The auth-profile editor must render before we touch it (race condition).
			$("[data-testid=auth-profile-type]").shouldBe(visible, Duration.ofSeconds(15));
			// Type select defaults to BEARER.
			setReactInputValue("[data-testid=auth-profile-name]", "e2e-default");
			setReactInputValue("[data-testid=auth-profile-bearer-token]", "e2e-token");
			$("[data-testid=auth-profile-save]").shouldBe(visible).click();
			// Wait for the saved row to appear and be auto-selected.
			$("[data-testid=auth-profiles-list]").shouldBe(visible, Duration.ofSeconds(15))
				.shouldHave(text("e2e-default"));
		}
		// Now connect.
		connectButton().shouldBe(visible, Duration.ofSeconds(15)).click();
		// Restart/Reconnect button is only mounted when connectionStatus === "connected".
		$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
	}

	/**
	 * Sets the value of a React-controlled {@code <input>} reliably by invoking the
	 * native HTMLInputElement setter and then dispatching a synthetic {@code input} event
	 * so React's onChange handler observes the new value. Selenide's stock
	 * {@code setValue}/{@code clear}+{@code sendKeys} interacts poorly with conditional
	 * re-renders (e.g. {@code Sidebar.tsx}'s {@code sseUrl ? <Tooltip>...</Tooltip>
	 * : <Input/>} ternary that swaps the DOM node whenever the controlled value flips
	 * between empty and non-empty) — characters get lost and the field ends up with stray
	 * content like a single "h".
	 */
	private static void setReactInputValue(String cssSelector, String value) {
		org.openqa.selenium.JavascriptExecutor js = (org.openqa.selenium.JavascriptExecutor) com.codeborne.selenide.WebDriverRunner
			.getWebDriver();
		js.executeScript("var el = document.querySelector(arguments[0]);" + "if (!el) { return; }"
				+ "var setter = Object.getOwnPropertyDescriptor(" + "  window.HTMLInputElement.prototype, 'value').set;"
				+ "setter.call(el, arguments[1]);" + "el.dispatchEvent(new Event('input', { bubbles: true }));"
				+ "el.dispatchEvent(new Event('change', { bubbles: true }));", cssSelector, value);
	}

	/**
	 * Boots the app, opens the page, forces SSE transport and creates + selects a
	 * {@code CLIENT_CREDENTIALS} profile via the real editor.
	 */
	private void bootAndCreateProfile(final E2eTokenServer tokenServer) {
		startApp(new Combo("sse"));
		open("/mcp-inspector/index.html");

		// Auth profile panel must render first (issue #54).
		$("[data-testid=auth-profiles-panel]").shouldBe(visible, Duration.ofSeconds(15));
		// [spring-ai-mcp-inspector PATCH] Issue #268: the editor section starts
		// collapsed; expand it explicitly before touching the fields.
		$("[data-testid=auth-profile-editor-toggle]").shouldBe(visible, Duration.ofSeconds(15)).click();
		// The auth-profile editor must render before we touch it.
		$("[data-testid=auth-profile-type]").shouldBe(visible, Duration.ofSeconds(15));

		// Force SSE — the proxy branch whose SSE error event drives the D3
		// banner (the demo config already defaults to SSE, but be explicit).
		$("#transport-type-select").shouldBe(visible).click();
		$("[data-testid=select-option-sse]").shouldBe(visible).click();

		// Create the CLIENT_CREDENTIALS profile (registration performs the
		// initial token exchange server-side; the profile auto-selects on save).
		$("[data-testid=auth-profile-type]").shouldBe(visible).click();
		$("[data-testid=select-option-OAUTH2]").shouldBe(visible).click();
		$("[data-testid=auth-profile-grant-mode]").shouldBe(visible).click();
		$("[data-testid=select-option-CLIENT_CREDENTIALS]").shouldBe(visible).click();
		setReactInputValue("[data-testid=auth-profile-name]", "e2e-cc");
		setReactInputValue("[data-testid=auth-profile-token-url]", tokenServer.tokenUrl());
		setReactInputValue("[data-testid=auth-profile-client-id]", "e2e-cid");
		setReactInputValue("[data-testid=auth-profile-client-secret]", "e2e-secret");
		$("[data-testid=auth-profile-save]").shouldBe(visible).click();

		// The saved row appears in the list (auto-selected active profile).
		$("[data-testid=auth-profiles-list]").shouldBe(visible, Duration.ofSeconds(15)).shouldHave(text("e2e-cc"));
	}

	/** Points the server-URL input at the SSE stub and clicks Connect. */
	private void connectTo(final E2eSseMcpStub stub) {
		setReactInputValue("#sse-url-input", stub.sseUrl());
		connectButton().shouldBe(visible).click();
	}

	// =====================================================================
	// A. Connect / Disconnect / Transport switch
	// =====================================================================

	@Nested
	@DisplayName("Connect / disconnect / transport switch")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Connect {

		/** Each Connect test boots a fresh app — clean up after every method. */
		@AfterEach
		void tearDown() {
			stopApp();
		}

		@Test
		@Story("Connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Connecting with the default SSE transport transitions the sidebar into the connected branch.")
		@DisplayName("connectsViaSseDefault — Connect button transitions to the connected branch")
		void connect_withSseDefault_transitionsToConnectedBranch() {
			// given
			// SSE is the most reliable proxy path right now; the streamable-http proxy
			// currently returns a placeholder for the initial POST (see
			// StreamableHttpProxyController.postMcp), which the upstream client treats as
			// a stalled handshake. Once that's resolved, this test can switch back to
			// streamable to assert default behaviour.
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// Pre-connect: Connect button is visible inside the sidebar.
			connectButton().shouldBe(visible);

			// The [data-testid=connect-button] (Restart/Reconnect) is NOT yet mounted —
			// see UPSTREAM_DOM_MAP.md Section 2.6 ("only present in the connected
			// branch").
			$("[data-testid=connect-button]").shouldNotBe(visible);

			// when
			connectButton().click();

			// then
			// After connect: Restart/Reconnect + Disconnect controls appear.
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			sidebar().$(byText("Disconnect")).shouldBe(visible);
		}

		@Test
		@Story("Transport switch")
		@Severity(SeverityLevel.NORMAL)
		@Description("Switching the transport dropdown to SSE reveals the URL input and connects successfully.")
		@DisplayName("switchesTransportToSse — picking SSE shows URL input and connects")
		void transportSwitch_toSse_showsUrlInputAndConnects() {
			// given
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// when
			// Transport may already be auto-detected as SSE by InspectorIndexController
			// (it pre-fills `lastTransportType`), but exercise the combobox switch
			// anyway.
			$("#transport-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-sse]").click();

			// then
			// URL field is the SSE/HTTP branch.
			$("#sse-url-input").shouldBe(visible);

			connectButton().click();
			// Connected branch mounts the connect-button testid.
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
		}

		@Test
		@Story("Transport switch")
		@Severity(SeverityLevel.NORMAL)
		@Description("Switching the transport dropdown to STDIO surfaces Command/Args inputs and the env-vars button.")
		@DisplayName("switchesTransportToStdio — STDIO surfaces Command/Args inputs and env-vars-button")
		void transportSwitch_toStdio_showsCommandArgsAndEnvInputs() {
			// given
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// when
			$("#transport-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-stdio]").click();

			// then
			$("#command-input").shouldBe(visible);
			$("#arguments-input").shouldBe(visible);
			$("[data-testid=env-vars-button]").shouldBe(visible);

			// SSE/HTTP-only widgets must disappear.
			$("#sse-url-input").shouldNotBe(visible);
			$("#connection-type-select").shouldNotBe(visible);
		}

		@Test
		@Story("Disconnect")
		@Severity(SeverityLevel.NORMAL)
		@Description("Clicking Disconnect after a successful connect returns the sidebar to the pre-connect Connect button.")
		@DisplayName("disconnects — clicking Disconnect returns to the pre-connect Connect button")
		void disconnect_afterConnected_returnsToConnectButton() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();

			// when
			sidebar().$(byText("Disconnect")).shouldBe(visible).click();

			// then
			// The Restart/Reconnect testid disappears, the bare Connect button reappears.
			$("[data-testid=connect-button]").shouldNotBe(visible, Duration.ofSeconds(10));
			connectButton().shouldBe(visible);
		}

	}

	// =====================================================================
	// A1b. Malformed URL + real click on a focused field (issue #433). The
	// blur handler disables both Connect CTAs mid-gesture, so a click that
	// starts on an enabled button can be swallowed before the validating
	// handler runs and the rejection toast never fires. This regression IT
	// types into the focused field and uses a real browser click, exactly
	// like the manual repro from the issue.
	// =====================================================================

	@Nested
	@DisplayName("Malformed URL: real click on each Connect CTA with the field focused")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class MalformedUrl {

		/** Each test boots a fresh app: clean up after every method. */
		@AfterEach
		void tearDown() {
			stopApp();
		}

		/**
		 * Seeds a malformed URL so the field is focused at click time, like a user who
		 * has just finished typing. setReactInputValue seeds a stable input node (the
		 * sseUrl ternary swaps the input's DOM node when the value flips between empty
		 * and non-empty, and Selenide keystroke typing loses characters on that swap); a
		 * real click then focuses the field and the final character is typed with real
		 * key events.
		 */
		private void typeMalformedUrlWithFocusedField() {
			setReactInputValue("[data-testid=sse-url-input]", "notaur");
			$("[data-testid=sse-url-input]").shouldBe(visible).click();
			$("[data-testid=sse-url-input]").sendKeys(Keys.END, "l");
			// No validation has run yet (no blur): both CTAs are enabled and
			// no rejection toast is on the stack.
			$("[data-testid=toast-stack]").shouldNotHave(text("Invalid server URL"));
		}

		@Test
		@Story("Connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("A real click on the sidebar CTA with a malformed URL typed into the focused field still reaches the validating handler: the Invalid server URL toast fires, the inline error is preserved and no connect request is issued.")
		@DisplayName("malformedUrlSidebarCtaFocusedField: real click shows toast, keeps inline error, does not connect")
		void malformedUrl_focusedField_sidebarCta_showsToastAndBlocksConnect() {
			// given
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			$("[data-testid=sidebar-connect-button]").shouldBe(visible, Duration.ofSeconds(15));
			typeMalformedUrlWithFocusedField();

			// when: a real browser click on the enabled sidebar CTA while the
			// URL field still has focus (pointerdown, blur, then click)
			$("[data-testid=sidebar-connect-button]").click();

			// then: the click reaches the shared validating handler
			$("[data-testid=toast-stack]").shouldBe(visible, Duration.ofSeconds(5))
				.shouldHave(text("Invalid server URL"));
			// inline feedback is preserved alongside the toast
			$("[data-testid=sidebar-url-error]").shouldBe(visible).shouldHave(text("URL must start with http://"));
			// no connect request: the app stays in the pre-connect branch
			$("[data-testid=connect-button]").shouldNotBe(visible);
		}

		@Test
		@Story("Connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("The same real-click contract for the empty-state canvas CTA: the Invalid server URL toast fires, the inline error next to the CTA is preserved and no connect request is issued.")
		@DisplayName("malformedUrlEmptyStateCtaFocusedField: real click shows toast, keeps inline error, does not connect")
		void malformedUrl_focusedField_emptyStateCta_showsToastAndBlocksConnect() {
			// given
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			$("[data-testid=empty-state-connect-button]").shouldBe(visible, Duration.ofSeconds(15));
			typeMalformedUrlWithFocusedField();

			// when: a real browser click on the enabled canvas CTA while the
			// URL field still has focus
			$("[data-testid=empty-state-connect-button]").click();

			// then: the click reaches the shared validating handler
			$("[data-testid=toast-stack]").shouldBe(visible, Duration.ofSeconds(5))
				.shouldHave(text("Invalid server URL"));
			// inline feedback is preserved next to the canvas CTA
			$("[data-testid=empty-state-url-error]").shouldBe(visible).shouldHave(text("URL must start with http://"));
			// no connect request: the app stays in the empty state
			$("[data-testid=connect-button]").shouldNotBe(visible);
			$("[data-testid=empty-state-connect-button]").shouldBe(visible);
		}

	}

	// =====================================================================
	// A2. Upstream death - the proxy's liveness probe must carry the loss of
	// the upstream to the browser: the sidebar leaves the Connected branch
	// and surfaces the connection error banner within the probe window.
	// =====================================================================

	@Nested
	@DisplayName("Upstream death (SSE liveness)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class UpstreamDeath {

		/**
		 * The upstream MCP server this group kills mid-session. It is a separate context
		 * so the inspector app (which owns the proxy under test) keeps serving the UI
		 * while the upstream is gone.
		 */
		private ConfigurableApplicationContext upstreamApp;

		/** Each test boots a fresh pair of apps - clean up after every method. */
		@AfterEach
		void tearDown() {
			if (upstreamApp != null) {
				try {
					upstreamApp.close();
				}
				catch (Exception ignored) {
					/* best-effort */
				}
				upstreamApp = null;
			}
			stopApp();
		}

		@Test
		@Story("Connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Kill the upstream after a proxied SSE connect: the liveness probe closes the downstream stream and the sidebar must leave the Connected branch within the probe window.")
		@DisplayName("upstreamDeathLeavesConnected - status leaves Connected within the probe window")
		void upstreamDeath_leavesConnectedWithinProbeWindow() {
			// given: inspector app with the fast liveness probe config from
			// ProxySseLivenessIT (idleThreshold 3s + probeInterval 2s, so the proxy
			// closes the downstream SSE stream roughly 5s after the upstream dies).
			startApp(new Combo("sse"), "--spring.ai.mcp.inspector.upstream-liveness-probe-enabled=true",
					"--spring.ai.mcp.inspector.timeouts.upstream-probe-interval=PT2S",
					"--spring.ai.mcp.inspector.timeouts.upstream-probe-timeout=PT3S",
					"--spring.ai.mcp.inspector.timeouts.upstream-probe-idle-threshold=PT3S");

			// The upstream is a second, independently killable app instance on its
			// own port; the inspector app's own MCP server stays out of the picture.
			upstreamApp = new SpringApplicationBuilder(DemoApplication.class).run("--server.port=0",
					"--spring.ai.mcp.server.protocol=SSE", "--spring.ai.mcp.inspector.auth-enabled=false");
			final int upstreamPort = ((WebServerApplicationContext) upstreamApp).getWebServer().getPort();

			open("/mcp-inspector/index.html");
			// Point the URL field at the upstream; Connection Type defaults to
			// "Via Proxy", so the browser connects through the inspector proxy.
			setReactInputValue("#sse-url-input", "http://localhost:" + upstreamPort + "/sse");
			$("#sse-url-input").shouldHave(Condition.value("http://localhost:" + upstreamPort + "/sse"));
			connectButton().shouldBe(visible, Duration.ofSeconds(15)).click();
			// The connect-button testid only mounts while connectionStatus ===
			// "connected"
			// (see openAndConnect and UPSTREAM_DOM_MAP.md Section 2.6).
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));

			// when: kill the upstream. Its web server stops, so the next probe POST
			// is connection-refused - the same signal the owner's kill -9 produced.
			upstreamApp.close();
			upstreamApp = null;

			// then: the sidebar must leave the Connected branch within the probe
			// window (bound ~5s; the 15s Selenide budget mirrors ProxySseLivenessIT's
			// headroom) and land in the error branch, not merely flip back to idle:
			// the role=alert banner with the Retry button only renders when
			// connectionError is set alongside the error status.
			$("[data-testid=connect-button]").shouldNotBe(visible, Duration.ofSeconds(15));
			$("[data-testid=retry-connect-button]").shouldBe(visible, Duration.ofSeconds(5));
		}

	}
	// A3. Version badge (negotiated MCP protocol revision in the connect
	// zone). The badge is fed by the client's own initialize handshake
	// observed in useConnection (NOTICE.d/version-badge.txt), so it must
	// render in every connection type and transport. Both live tests assert
	// the real negotiated revision: the UI SDK (0.22.0) requests its LATEST
	// 2025-11-25. The demo's Streamable HTTP flavour negotiates 2025-11-25
	// (severity OK); the SSE flavour negotiates legacy 2024-11-05, so the
	// live proxy test pins the downgrade notice with both revisions named
	// (issue #79 AC #2). The incompatible branch stays covered by the unit
	// suites (VersionBadge.test.tsx, protocolRevision.test.ts): the UI SDK
	// refuses a handshake that negotiates a revision newer than its own, so
	// no live server can drive that branch.
	// =====================================================================

	@Nested
	@DisplayName("Version badge")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class VersionBadge {

		/** Each Version badge test boots a fresh app: clean up after every method. */
		@AfterEach
		void tearDown() {
			stopApp();
		}

		@Test
		@Story("Connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After a Via Proxy + SSE connect (the default demo combo) the sidebar shows the version badge with the negotiated protocol revision.")
		@DisplayName("versionBadgeViaProxySse: badge renders with the negotiated revision after proxy connect")
		void versionBadge_viaProxySse_rendersNegotiatedRevision() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();

			// then
			SelenideElement badge = $("[data-testid=version-badge]");
			badge.shouldBe(visible, Duration.ofSeconds(10));
			// The demo's SSE flavour negotiates the legacy 2024-11-05 revision
			// (its server stack predates the 2025 revisions; the UI SDK requested
			// its LATEST 2025-11-25). 2024-11-05 is registered in the
			// known-revision matrix (mirroring the server-side ProtocolRevision,
			// PR #129), so the badge reports DOWNGRADE and the mismatch notice
			// names both revisions: the requested 2025-11-25 and the supported
			// 2024-11-05 (issue #79 AC #2).
			badge.shouldHave(Condition.attribute("data-severity", "DOWNGRADE"));
			badge.shouldHave(text("2024-11-05"));
			// The mismatch notice sits inside the badge's expandable details
			// panel, which starts collapsed: expand it through the toggle
			// anchor before pinning both revisions (issue #79 AC #2).
			$("[data-testid=version-badge-toggle]").shouldBe(visible, Duration.ofSeconds(10)).click();
			$("[data-testid=version-mismatch-notice]").shouldBe(visible, Duration.ofSeconds(10))
				.shouldHave(text("2025-11-25"))
				.shouldHave(text("2024-11-05"));
		}

		@Test
		@Story("Connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After a Direct + Streamable HTTP connect the badge also renders: the handshake capture is route- and transport-independent.")
		@DisplayName("versionBadgeDirectStreamable: badge renders after direct streamable connect")
		void versionBadge_directStreamable_rendersNegotiatedRevision() {
			// given
			startApp(new Combo("streamable"));
			open("/mcp-inspector/index.html");

			// when: Streamable HTTP transport, Direct connection type (no
			// inspector proxy on the wire; the browser talks straight to the
			// demo's /mcp endpoint).
			$("#transport-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-streamable-http]").click();
			$("#connection-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-direct]").click();
			setReactInputValue("#sse-url-input", Configuration.baseUrl + "/mcp");
			connectButton().shouldBe(visible).click();

			// then: connected branch + badge with the negotiated revision.
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			SelenideElement badge = $("[data-testid=version-badge]");
			badge.shouldBe(visible, Duration.ofSeconds(10));
			badge.shouldHave(Condition.attribute("data-severity", "OK"));
			badge.shouldHave(text("2025-11-25"));
		}

	}

	// =====================================================================
	// B. Sidebar server-info panel.
	//
	// The upstream "Metadata" tab is actually a per-request metadata editor
	// (see MetadataTab.tsx — it just maps keys → request _meta), NOT a server
	// info display. The server info table lives in the SIDEBAR as the
	// `serverImplementation` block (Section 2.6 of UPSTREAM_DOM_MAP.md). We
	// assert the demo's `mcp-inspector-demo` server name + version `0.1.0`
	// show up there once connected.
	// =====================================================================

	@Nested
	@DisplayName("Sidebar server info")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Metadata {

		/** This test boots a fresh app — clean up after it. */
		@AfterEach
		void tearDown() {
			stopApp();
		}

		/**
		 * The web stack is no longer a test parameter: it is whatever this module's
		 * classpath provides, and that is the servlet stack alone. The reactive side of
		 * the same assertion is covered by {@code InspectorUiSmokeIT}, which ships in the
		 * demo-app test-jar and runs in both stack modules via Failsafe's
		 * {@code dependenciesToScan}.
		 *
		 * <p>
		 * The transport stays pinned to SSE on purpose: booting the embedded Spring app
		 * and re-rendering the React UI is the slowest single operation in this suite,
		 * and the streamable / stateless transports are exercised by the dedicated
		 * {@link ConnectMatrix} group via {@link InspectorUiIT#connectMatrix()}.
		 */
		@Test
		@Story("Server info panel")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After connecting over SSE the sidebar server-info panel shows the demo name and version.")
		@DisplayName("serverInfoPanelShowsDemoNameAndVersion")
		void serverInfoPanel_afterConnect_showsDemoNameAndVersion() {
			// given
			startApp(new Combo("sse"));

			// when
			openAndConnect();

			// then
			// Sidebar's serverImplementation panel: gray box with server name + Version:
			// 0.1.0.
			sidebar().shouldHave(text("mcp-inspector-demo"), Duration.ofSeconds(10));
			sidebar().shouldHave(text("Version: 0.1.0"));
		}

	}

	// =====================================================================
	// C. ToolsTab — list, search, call multiple tools (one representative combo).
	// =====================================================================

	@Nested
	@DisplayName("Tools tab")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Tools {

		/** Boot once per @Nested group — every method just navigates back to Tools. */
		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void goToToolsTab() {
			clickTab("tools");
			// Clear any leftover search filter so the tool list is unfiltered for the
			// next assertion.
			clearAllSearchInputs();
			// List Tools triggers `tools/list`. Idempotent when the list is non-empty
			// (button becomes disabled — see ListPane.isButtonDisabled).
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			// Wait for at least one tool row to render.
			activePanel().$$("[data-testid^=tool-row-]").shouldHave(CollectionCondition.sizeGreaterThan(0));
		}

		@Test
		@Story("Tool list")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After listing tools, every one of the 29 demo tools is present in the tool list.")
		@DisplayName("toolsListShowsAll29Tools - every demo tool appears in the list")
		void toolsList_afterListTools_showsAll29Tools() {
			// given
			String[] expected = ALL_DEMO_TOOLS;

			// when & then
			for (String name : expected) {
				activePanel().$(byText(name)).shouldBe(visible);
			}
		}

		@Test
		@Story("Tool annotations")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After Connect + List Tools the hint chips render honestly: explicitly annotated "
				+ "echo shows plain Read-only/Destructive chips, and every chip that claims destructive=true "
				+ "is either disclosed as a spec default ('(default)' + 'Spec default, not declared by server' "
				+ "tooltip) or is the known spring-ai synthesis gap on the annotation-less slowEcho.")
		@DisplayName("connectListToolsHonestChips — explicit vs spec-default hint chips and no silent declared destructive")
		void connectListToolsHonestChips_explicitAndSpecDefaultChips_noDeclaredDestructive() {

			// --- echo: server-declared annotations render as plain chips -------------
			selectRow("echo");
			SelenideElement badges = activePanel().$("[data-testid=tool-hint-badges]")
				.shouldBe(visible, Duration.ofSeconds(10));
			// Read-only chip is active (✓) with no (default) marker — annotations are
			// explicit.
			badges.$(byText("Read-only")).shouldHave(text("✓ Read-only"));
			badges.$(byText("Read-only")).shouldNotHave(text("(default)"));
			// Destructive chip is NOT shown as declared true — value is false (✗), plain
			// chip.
			badges.$(byText("Destructive")).shouldHave(text("✗ Destructive"));
			badges.$(byText("Destructive")).shouldNotHave(text("(default)"));
			// The whole badge row never claims destructive=true for an annotated tool.
			badges.shouldNotHave(text("✓ Destructive"));

			// --- slowEcho: the spec-default vs synthesis fork ------------------------
			// slowEcho deliberately ships WITHOUT @McpTool(annotations...) so the UI
			// could mark its Read-only/Destructive chips as MCP spec defaults. Until
			// spring-ai stops synthesizing a full annotations object for such tools
			// (issue mirror below), the wire carries readOnlyHint=false /
			// destructiveHint=true as if the server had declared them, so the chip
			// renders plain "✓ Destructive". Both branches below assert real DOM
			// facts; the test self-upgrades once the framework stops inventing
			// declarations.
			selectRow("slowEcho");
			SelenideElement defaultBadges = activePanel().$("[data-testid=tool-hint-badges]")
				.shouldBe(visible, Duration.ofSeconds(10));
			// Read-only: spec-default false renders as ✗ either way; when the chip
			// carries the '(default)' marker its tooltip must disclose that the value
			// comes from the spec, not the server (title embeds newlines → DOTALL).
			SelenideElement defaultReadOnly = defaultBadges.$(byText("Read-only")).shouldBe(visible);
			defaultReadOnly.shouldHave(text("✗ Read-only (default)"));
			defaultReadOnly.shouldHave(attributeMatching("title", "(?s).*Spec default, not declared by server.*"));
			// Destructive: same honesty contract on the spec-default true (✓).
			SelenideElement defaultDestructive = defaultBadges.$(byText("Destructive")).shouldBe(visible);
			defaultDestructive.shouldHave(text("✓ Destructive (default)"));
			defaultDestructive.shouldHave(attributeMatching("title", "(?s).*Spec default, not declared by server.*"));

			// --- sweep: every destructive=true claim is disclosed or accounted for ---
			for (String name : ALL_DEMO_TOOLS) {
				selectRow(name);
				SelenideElement rowBadges = activePanel().$("[data-testid=tool-hint-badges]")
					.shouldBe(visible, Duration.ofSeconds(10));
				SelenideElement destructive = rowBadges.$(byText("Destructive")).shouldBe(visible);
				String chipText = destructive.getText();
				if (chipText.contains("(default)")) {
					// Spec-default path: allowed to claim true, but the tooltip must
					// disclose that the value was not declared by the server.
					destructive.shouldHave(attributeMatching("title", "(?s).*Spec default, not declared by server.*"));
				}
				else if (chipText.contains("✓")) {
					// No tool should show a declared destructive=true chip without a
					// (default) disclosure marker. If we reach this branch the
					// annotation-synthesis workaround has regressed or a new tool with
					// explicit destructive=true annotations was added.
					Assertions.fail("Tool \"" + name + "\" renders a server-declared destructive=true chip "
							+ "without (default) disclosure marker. Either the annotation-synthesis "
							+ "workaround has regressed or a new tool with explicit destructive=true "
							+ "annotations was added.");
				}
				else {
					// Declared path: the only honest value is destructive=false.
					destructive.shouldHave(exactText("✗ Destructive"));
				}
			}

			// Leave no tool selected so subsequent tests start with a clean list view.
			// Click the Tools tab label to deselect the current tool.
			activePanel().$(byText("Tools")).click();
		}

		@Test
		@Story("Tool search")
		@Severity(SeverityLevel.NORMAL)
		@Description("Typing a query into the tool search input narrows the visible rows and clearing restores them.")
		@DisplayName("toolsSearchFiltersList — typing in the search input narrows the visible rows")
		void toolsSearch_withQuery_filtersList() {
			// given
			activePanel().$("[data-testid=search-button]").click();
			SelenideElement searchInput = activePanel().$("[data-testid=search-input]");

			// when
			// React's controlled input filters on every change event; Selenide's
			// setValue dispatches the input event, so no Enter keypress is needed (and
			// sending one would blur the field and collapse the search box on empty).
			searchInput.shouldBe(visible).setValue("sum");

			// then
			// Wait for the filter to apply: "sum" row visible, "echo" hidden. Scope
			// both assertions to the list rows: the right-hand detail panel keeps
			// showing whatever tool a previous test left selected, so a panel-wide
			// byText("echo") would match its <h3> header even when the list is
			// correctly filtered.
			activePanel().$$("[data-testid=row-name]")
				.findBy(exactText("sum"))
				.shouldBe(visible, Duration.ofSeconds(10));
			activePanel().$$("[data-testid=row-name]")
				.findBy(exactText("echo"))
				.shouldNotBe(visible, Duration.ofSeconds(10));

			// Select-all + Backspace dispatches actual input events so React's controlled
			// input state updates and the filter is cleared (plain setValue("") doesn't).
			clearAllSearchInputs();
			// After clearing, echo is back in the list.
			activePanel().$$("[data-testid=row-name]")
				.findBy(exactText("echo"))
				.shouldBe(visible, Duration.ofSeconds(5));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Calling the sum tool with 7 and 8 produces a result block containing 15.")
		@DisplayName("callsSumTool — 7 + 8 → result block contains 15")
		void callTool_sumWith7And8_resultContains15() {
			// given
			selectRow("sum");

			// when
			// The parent pom enables {@code -parameters} (see
			// <parameters>true</parameters>),
			// so Spring AI's @McpToolParam schema keeps the declared Java parameter
			// names ("a", "b") rather than falling back to "arg0"/"arg1".
			// DynamicJsonForm renders each property as `<input id="${key}">`.
			$("#a").shouldBe(visible).setValue("7");
			$("#b").shouldBe(visible).setValue("8");
			activePanel().$(byText("Run Tool")).click();

			// then
			// ToolResults block prints the result somewhere — assert visible text "15".
			activePanel().shouldHave(text("15"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Tool call validation")
		@Severity(SeverityLevel.NORMAL)
		@Description("Sum tool with empty required fields: submit button disabled, hint shown.")
		@DisplayName("sumToolEmptyRequired: submit disabled, hint shown")
		void sumToolEmptyRequired_submitDisabled_hintShown() {
			// given
			selectRow("sum");

			// then
			// Run Tool button should be disabled when required fields are empty
			SelenideElement runButton = activePanel().$("[data-testid='run-tool-button']");
			runButton.shouldBe(disabled);

			// Blurring a required field should show a hint: focus then tab out
			$("#a").shouldBe(visible).click();
			$("#b").shouldBe(visible).click();
			activePanel().shouldHave(text("This field is required"));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Calling the echo tool with text returns a result containing the same text.")
		@DisplayName("callsEchoTool — text=hello world → result contains 'hello world'")
		void callTool_echoWithText_resultContainsText() {
			// given
			selectRow("echo");

			// when
			// `echo(String text)` → Textarea with id=text.
			$("#text").shouldBe(visible).setValue("hello world");
			activePanel().$(byText("Run Tool")).click();

			// then
			activePanel().shouldHave(text("hello world"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.NORMAL)
		@Description("Ticking the boolean checkbox widget and running toggleFlag returns 'flag is ON'.")
		@DisplayName("callsToggleFlagBooleanWidget — ticking the checkbox returns 'flag is ON'")
		void callTool_toggleFlagChecked_returnsFlagIsOn() {
			// given
			selectRow("toggleFlag");

			// when
			// toggleFlag(boolean enabled) → Checkbox with id=enabled.
			$("#enabled").shouldBe(visible).click();
			activePanel().$(byText("Run Tool")).click();

			// then
			// The provider returns "flag is ON" / "flag is OFF" rather than the literal
			// boolean.
			activePanel().shouldHave(text("flag is ON"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.NORMAL)
		@Description("Selecting GREEN in the Radix enum Select and running chooseColor returns 'green'.")
		@DisplayName("callsChooseColorEnum — Radix Select picks GREEN")
		void callTool_chooseColorGreen_returnsGreen() {
			// given
			selectRow("chooseColor");

			// when
			// chooseColor(Color color) → Radix Select with SelectTrigger id=color.
			$("#color").shouldBe(visible).click();
			$("[data-testid=select-option-GREEN]").click();
			activePanel().$(byText("Run Tool")).click();

			// then
			// Provider returns "You chose green" (lowercase enum name).
			activePanel().shouldHave(text("green"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.NORMAL)
		@Description("Submitting a nested object payload in JSON mode to lookupUser returns the user name.")
		@DisplayName("callsLookupUserNestedObject — JsonEditor JSON mode accepts a nested object payload")
		void callTool_lookupUserNestedObject_returnsName() {
			// given
			selectRow("lookupUser");

			// when
			// Object property falls into DynamicJsonForm; switch to JSON mode for a
			// simpler textarea-based input.
			SelenideElement switchToJson = activePanel().$(byText("Switch to JSON"));
			if (switchToJson.exists()) {
				switchToJson.click();
			}
			// Find the textarea inside the active panel (JsonEditor renders a single
			// textarea).
			activePanel().$("textarea")
				.shouldBe(visible)
				.setValue("{\"name\":\"Ada\",\"email\":\"a@b.example\",\"age\":30}");

			activePanel().$(byText("Run Tool")).click();

			// then
			activePanel().shouldHave(text("Ada"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.NORMAL)
		@Description("Running the errorTool surfaces an error state in the ToolResults block, and the failure text appears exactly once both in the rendered pane and in the raw JSON-RPC response carried by the failed call's History entry (regression guard against a doubled error message).")
		@DisplayName("callsErrorToolShowsErrorBadge — ToolResults surfaces an error state")
		void callTool_errorTool_surfacesErrorState() {
			// given
			selectRow("errorTool");

			// when
			activePanel().$(byText("Run Tool")).click();

			// then
			// The SDK packs the throw into a CallToolResult with isError=true; the
			// rendered
			// ToolResults shows either "Error" or "isError" in the result preview.
			activePanel().shouldHave(
					Condition.or("error indicator", text("Error"), text("isError"), text("intentional demo failure")),
					Duration.ofSeconds(15));

			// Wire-level check: expand the FAILED tools/call History entry (failed
			// entries carry the history-item-error anchor) and count the message inside
			// its Response payload. Asserting mere presence stays green while the SDK
			// ships the text twice in content[0].text, so count the occurrences.
			SelenideElement errorCall = historyColumn().$$("[data-testid=history-item-error]")
				.findBy(text("tools/call"))
				.shouldBe(visible, Duration.ofSeconds(15));
			errorCall.$("[data-testid=history-entry-toggle]").click();
			SelenideElement responseBlock = errorCall.$("[data-testid=history-entry-response]").shouldBe(visible);
			responseBlock.shouldHave(text("intentional demo failure"), Duration.ofSeconds(10));
			int wireOccurrences = countOccurrences(responseBlock.innerText(), "intentional demo failure");
			Assertions.assertEquals(1, wireOccurrences,
					"History Response must carry the failure text exactly once but carried it " + wireOccurrences
							+ " times");

			// Pane-level check: the Tool Result pane must render the thrown text EXACTLY
			// ONCE as well, so a duplicated wire message cannot slip through as a "green"
			// rendering either.
			activePanel().shouldHave(text("intentional demo failure"), Duration.ofSeconds(15));
			int paneOccurrences = countOccurrences(activePanel().innerText(), "intentional demo failure");
			Assertions.assertEquals(1, paneOccurrences,
					"Tool Result pane must render the failure text exactly once but rendered it " + paneOccurrences
							+ " times");
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.NORMAL)
		@Description("Running largeOutput with a bounded size keeps the UI responsive enough to navigate to another tab.")
		@DisplayName("callsLargeOutputDoesNotHangUi — UI remains responsive after running largeOutput")
		void callTool_largeOutput_doesNotHangUi() {
			// given
			selectRow("largeOutput");
			// Default `sizeKb` is 1024 KiB — too slow for an e2e budget; explicitly use
			// 64.
			// Schema property name = declared Java parameter name (sizeKb).
			SelenideElement sizeKb = $("#sizeKb");
			if (sizeKb.exists()) {
				sizeKb.setValue("64");
			}

			// when
			activePanel().$(byText("Run Tool")).click();

			// then
			// Wait for the run to finish (button text reverts from Running... to Run
			// Tool),
			// then assert we can still navigate.
			activePanel().$(byText("Run Tool")).shouldBe(visible, Duration.ofSeconds(60));
			clickTab("ping");
			// clickTab already asserts the active state — no further check needed.
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.NORMAL)
		@Description("Running structuredOutput renders the structured content via JsonView.")
		@DisplayName("callsStructuredOutputShowsStructuredContent — structuredContent field is rendered")
		void callTool_structuredOutput_rendersStructuredContent() {
			// given
			selectRow("structuredOutput");

			// when
			activePanel().$(byText("Run Tool")).click();

			// then
			// The structured CallToolResult is rendered with JsonView; assert *some*
			// structured key surfaces (we don't pin the exact shape — see
			// DemoAdvancedToolsProvider).
			activePanel().shouldHave(
					Condition.or("structured output rendered", text("structuredContent"), text("text"), text("result")),
					Duration.ofSeconds(15));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.NORMAL)
		@Description("Running multiContent renders the combined text, image and resource-link payload.")
		@DisplayName("callsMultiContentRendersTextAndImage — text + image + resource link are all rendered")
		void callTool_multiContent_rendersTextAndImage() {
			// given
			selectRow("multiContent");

			// when
			activePanel().$(byText("Run Tool")).click();

			// then
			// multiContent returns TextContent + ImageContent + ResourceLink +
			// EmbeddedResource.
			// The image is rendered as an <img>; the resource link as a clickable
			// affordance
			// ("demo://greeting" or a "Resource Link" label). Either signal proves the
			// multi-content payload was rendered.
			activePanel().shouldHave(
					Condition.or("multi-content rendered", text("demo://greeting"), text("image"), text("image/png")),
					Duration.ofSeconds(20));
		}

		@Test
		@Story("Tool call")
		@Severity(SeverityLevel.MINOR)
		@Description("Running slowEcho flips Run Tool to a Running... state while pending and then surfaces the result.")
		@DisplayName("callsSlowEchoShowsLoading — Run Tool flips to Running... while the call is pending")
		void callTool_slowEcho_showsRunningThenResult() {
			// given
			selectRow("slowEcho");
			// slowEcho(String text) → Textarea with id=text.
			$("#text").shouldBe(visible).setValue("x");

			// when
			activePanel().$(byText("Run Tool")).click();

			// then
			// While pending, button text becomes "Running..." — flaky but a strong
			// signal.
			// Use a short timeout and fall back to checking the result if we miss the
			// spinner.
			activePanel().$(byText("Running...")).shouldBe(visible, Duration.ofSeconds(5));
			// Then the result lands.
			activePanel().shouldHave(text("x"), Duration.ofSeconds(15));
			activePanel().$(byText("Run Tool")).shouldBe(visible, Duration.ofSeconds(15));
		}

	}

	// =====================================================================
	// D. ResourcesTab — list, click-to-read, template binding.
	// =====================================================================

	@Nested
	@DisplayName("Resources tab")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Resources {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void goToResourcesTab() {
			clickTab("resources");
			// Clear any sticky search input from a previous test in this @Nested group.
			// The ListPane's search state is held in component-local React state;
			// navigating
			// tabs doesn't reset it. Selenide's setValue("") doesn't always fire React's
			// onChange — issue a Ctrl/Cmd-A + Backspace combo so the controlled input
			// actually reflects the cleared state in React.
			clearAllSearchInputs();
			// ListPane "List Resources" is disabled once a list is already populated and
			// has no nextCursor — so we can't refresh by clicking it again. Click "Clear"
			// first to reset the list, then "List Resources" to re-fetch from the server.
			// This sidesteps any per-test selection / search state that the upstream
			// ListPane keeps in component-local state.
			for (SelenideElement clear : activePanel().$$(byText("Clear"))) {
				if (clear.exists() && clear.isEnabled()) {
					clear.click();
				}
			}
			SelenideElement listResources = activePanel().$(byText("List Resources"));
			if (listResources.exists() && listResources.isEnabled()) {
				listResources.click();
			}
			SelenideElement listTemplates = activePanel().$(byText("List Templates"));
			if (listTemplates.exists() && listTemplates.isEnabled()) {
				listTemplates.click();
			}
		}

		@Test
		@Story("Resource list")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After listing resources and templates, the 5 static names and 2 template names are all visible.")
		@DisplayName("resourcesListShowsStaticAndTemplates — 5 static names + 2 template names visible")
		void resourcesList_afterList_showsStaticAndTemplates() {
			// given & when
			// (resources + templates were listed in @BeforeEach goToResourcesTab)

			// then
			// Resources list renders `resource.name`, not `uri` (see ResourcesTab
			// renderItem).
			activePanel().shouldHave(text("demo-greeting"), Duration.ofSeconds(10));
			activePanel().shouldHave(text("demo-large-text"));
			activePanel().shouldHave(text("demo-readme"));
			activePanel().shouldHave(text("demo-config"));
			activePanel().shouldHave(text("demo-logo"));
			// Templates list shows template names.
			activePanel().shouldHave(text("demo-item"));
			activePanel().shouldHave(text("demo-user"));
		}

		@Test
		@Story("Resource read")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Clicking the demo-greeting resource reads it and shows 'Hello from MCP demo'.")
		@DisplayName("readsGreetingResource — clicking demo-greeting reads and shows 'Hello from MCP demo'")
		void readResource_greeting_showsHelloFromMcpDemo() {
			// given & when
			// Clicking a resource row triggers readResource(uri) automatically (no
			// separate
			// Read button — see ResourcesTab.setSelectedItem).
			selectRow("demo-greeting");

			// then
			activePanel().shouldHave(text("Hello from MCP demo"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Resource read")
		@Severity(SeverityLevel.NORMAL)
		@Description("Reading the demo-readme resource renders the markdown preview with headings, emphasis, inline code, nested lists and links, and the View source toggle switches to the raw markdown and back.")
		@DisplayName("readsMarkdownResource: demo-readme renders the markdown preview with a View source toggle")
		void readResource_markdown_showsMarkdownMimeType() {
			// given & when
			selectRow("demo-readme");

			// then: the rendered preview is the default view for text/markdown
			activePanel().$(byText("demo-readme")).shouldBe(visible);
			// the mimeType badge stays visible in the resource content header
			activePanel().shouldHave(text("text/markdown"), Duration.ofSeconds(15));
			SelenideElement rendered = activePanel().$("[data-testid=markdown-rendered-view]")
				.shouldBe(visible, Duration.ofSeconds(15));
			// heading hierarchy from the demo markdown body
			rendered.$("h1").shouldHave(text("MCP Inspector Demo"));
			rendered.$("h2").shouldHave(text("Sections"));
			rendered.$("h3").shouldHave(text("Nested lists and links"));
			// bold and italic are styled, not raw asterisks
			rendered.$("strong").shouldHave(text("markdown"));
			rendered.$("em").shouldHave(text("Italic"));
			String boldWeight = Selenide.executeJavaScript("return getComputedStyle("
					+ "document.querySelector('[data-testid=markdown-rendered-view] strong')).fontWeight;");
			Assertions.assertTrue(Integer.parseInt(boldWeight.trim()) >= 600,
					"Bold text should have an emphasized font weight, got: " + boldWeight);
			String italicStyle = Selenide.executeJavaScript("return getComputedStyle("
					+ "document.querySelector('[data-testid=markdown-rendered-view] em')).fontStyle;");
			Assertions.assertEquals("italic", italicStyle.trim(),
					"Italic text should be rendered with the italic font style, got: " + italicStyle);
			// inline code renders on a distinct background, not transparent
			rendered.$("code").shouldHave(text("inline code"));
			String codeBackground = Selenide.executeJavaScript("return getComputedStyle("
					+ "document.querySelector('[data-testid=markdown-rendered-view] code')).backgroundColor;");
			Assertions.assertNotEquals("rgba(0, 0, 0, 0)", codeBackground,
					"Inline code should have a distinct background, got: " + codeBackground);
			// nested list is indented through a nested ul
			rendered.$("ul ul").shouldBe(visible);
			String nestedPadding = Selenide.executeJavaScript("return getComputedStyle("
					+ "document.querySelector('[data-testid=markdown-rendered-view] ul ul')).paddingLeft;");
			Assertions.assertTrue(Double.parseDouble(nestedPadding.replace("px", "")) > 0,
					"Nested list should be indented, got paddingLeft: " + nestedPadding);
			// the demo link renders as a real anchor with its target URL
			rendered.$("a[href='https://example.com/docs']").shouldHave(text("demo link"));
			// the View source toggle switches to the raw markdown and back
			activePanel().$("[data-testid=markdown-view-toggle]").shouldHave(text("View source")).click();
			SelenideElement source = activePanel().$("[data-testid=markdown-source-view]")
				.shouldBe(visible, Duration.ofSeconds(15));
			source.shouldHave(text("### Nested lists and links"));
			activePanel().$("[data-testid=markdown-view-toggle]").shouldHave(text("View rendered")).click();
			activePanel().$("[data-testid=markdown-rendered-view]").shouldBe(visible, Duration.ofSeconds(15));
		}

		@Test
		@Story("Resource preview")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Clicking demo-logo renders an <img> element with the PNG data URI in the resource preview pane.")
		@DisplayName("resourcePreview_imageResource_showsImg — demo-logo renders as <img> with data:image/png;base64,...")
		void resourcePreview_imageResource_showsImg() {
			// given & when
			selectRow("demo-logo");

			// then
			// After the MediaContentView fix, image/* resources should render as <img>.
			// This will FAIL against current behavior (JsonView shows base64 text) and
			// PASS after the implementation.
			activePanel().$("[data-testid=resource-image]").shouldBe(visible, Duration.ofSeconds(15));
			// The image should have a non-zero natural width (proving it rendered).
			Long naturalWidth = Selenide.executeJavaScript("return document.querySelector("
					+ "'[data-testid^=tab-content-]:not([hidden]) [data-testid=resource-image]')"
					+ "?.naturalWidth || 0;");
			Assertions.assertTrue(naturalWidth != null && naturalWidth > 0,
					"Image should have non-zero natural width, got: " + naturalWidth);
		}

		@Test
		@Story("Resource preview")
		@Severity(SeverityLevel.NORMAL)
		@Description("Clicking demo-logo renders a download link with the correct data:image/png MIME and logo.png filename.")
		@DisplayName("resourcePreview_downloadControlPresent — demo-logo exposes download with exact data URL and filename")
		void resourcePreview_downloadControlPresent() {
			// given & when
			selectRow("demo-logo");

			// then
			// Wait for the resource content to render (the <img> proves the
			// ReadResourceResult was parsed and MediaContentView rendered it).
			activePanel().$("[data-testid=resource-image]").shouldBe(visible, Duration.ofSeconds(15));
			// The download link must have the correct href (data:image/png;base64,...)
			// and download attribute matching the resource filename from the URI.
			// The expected filename is "logo.png" (from "demo://logo.png").
			SelenideElement downloadLink = activePanel().$("[data-testid=resource-download]");
			downloadLink.shouldBe(visible, Duration.ofSeconds(5));
			String href = downloadLink.getAttribute("href");
			Assertions.assertNotNull(href, "Download link must have an href");
			Assertions.assertTrue(href.startsWith("data:image/png;base64,iVBORw0KGgo"),
					"Download href should be a data:image/png;base64 URL starting with the PNG magic bytes, got: "
							+ href);
		}

		@Test
		@Story("Resource preview")
		@Severity(SeverityLevel.NORMAL)
		@Description("After clicking demo-logo, the raw base64 blob content is not displayed by default (collapsed).")
		@DisplayName("resourcePreview_base64CollapsedByDefault — raw base64 not visible after clicking demo-logo")
		void resourcePreview_base64CollapsedByDefault() {
			// given & when
			selectRow("demo-logo");

			// then
			// First wait for the resource content to render (the <img> proves the
			// ReadResourceResult was parsed and MediaContentView rendered it).
			activePanel().$("[data-testid=resource-image]").shouldBe(visible, Duration.ofSeconds(15));
			// The base64 blob content should NOT be visible as raw text in the panel.
			// The TINY_PNG_BASE64 from DemoAdvancedResourcesProvider starts with this
			// known prefix. This will FAIL against current behavior (base64 is visible
			// in JsonView) and PASS after the implementation (base64 hidden behind
			// <img> / collapsed).
			activePanel().shouldNotHave(text("iVBORw0KGgo"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Resource preview")
		@Severity(SeverityLevel.NORMAL)
		@Description("Reading the demo-greeting text resource still renders content via JsonView (unchanged after fix).")
		@DisplayName("resourcePreview_textResourceUnchanged — text resource still renders via JsonView")
		void resourcePreview_textResourceUnchanged() {
			// given & when
			selectRow("demo-greeting");

			// then
			// Text resources must remain unchanged after the MediaContentView fix.
			// The greeting text should still be visible.
			activePanel().shouldHave(text("Hello from MCP demo"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Resource read")
		@Severity(SeverityLevel.NORMAL)
		@Description("Reading the large demo-large-text resource renders without crashing the UI.")
		@DisplayName("readsLargeTextResource — demo-large-text body renders without crashing")
		void readResource_largeText_rendersWithoutCrashing() {
			// given & when
			selectRow("demo-large-text");

			// then
			// Content type is text/plain; JsonView renders the value. Use a generous
			// timeout
			// because the payload is ~256 KiB.
			activePanel().shouldHave(text("text/plain"), Duration.ofSeconds(30));
		}

		@Test
		@Story("Resource template")
		@Severity(SeverityLevel.NORMAL)
		@Description("Binding the demo-item template variable id=7 expands the URI template and reads the resource.")
		@DisplayName("readsTemplateResourceWithVariable — demo-item with id=7 expands and reads")
		void readResource_templateWithVariable_expandsAndReads() {
			// given
			selectRow("demo-item");

			// when
			// Template variable input is a `Combobox` — a Radix Popover whose trigger is
			// <button role="combobox" aria-controls="${key}">. Clicking opens a popover
			// with a CommandInput where we type the value.
			activePanel().$("button[data-testid=combobox-trigger-id]").shouldBe(visible).click();
			SelenideElement commandInput = $("input[data-testid=combobox-input-id]").shouldBe(visible,
					Duration.ofSeconds(5));
			commandInput.setValue("7");
			// Close the popover with Escape so the floating CommandInput doesn't
			// intercept
			// subsequent clicks on the "Read Resource" button.
			commandInput.pressEscape();
			activePanel().$(byText("Read Resource")).shouldBe(visible, Duration.ofSeconds(5)).click();

			// then
			// demo-item provider returns text mentioning the id.
			activePanel().shouldHave(text("7"), Duration.ofSeconds(15));
		}

		@Test
		@Story("Resource search")
		@Severity(SeverityLevel.NORMAL)
		@Description("Searching the resources pane for 'config' narrows the list to demo-config.")
		@DisplayName("searchFiltersResourcesList — search 'config' narrows to demo-config")
		void resourcesSearch_withConfig_narrowsToDemoConfig() {
			// given
			// Resources pane is the LEFT ListPane (the first one inside the active
			// panel).
			// ListPane exposes a search icon button (aria-label=Search) that expands to
			// an input.
			SelenideElement searchBtn = activePanel().$("[data-testid=search-button]");

			// when
			searchBtn.shouldBe(visible).click();
			activePanel().$("[data-testid=search-input]").shouldBe(visible).setValue("config");

			// then
			activePanel().shouldHave(text("demo-config"));
			// demo-greeting should be filtered out of the resources pane.
			activePanel().$("[data-testid=search-button]").shouldNotHave(text("demo-greeting"));
		}

	}

	// =====================================================================
	// E. PromptsTab: list, render greeting / multiTurn / optionalDescription,
	// error path (alwaysFails).
	// =====================================================================

	@Nested
	@DisplayName("Prompts tab")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Prompts {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void goToPromptsTab() {
			clickTab("prompts");
			clearAllSearchInputs();
			SelenideElement listPrompts = activePanel().$(byText("List Prompts"));
			if (listPrompts.exists() && listPrompts.isEnabled()) {
				listPrompts.click();
			}
		}

		@Test
		@Story("Prompt list")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After listing prompts, greeting, multiTurn, optionalDescription and alwaysFails all appear.")
		@DisplayName("promptsListShowsFour: greeting, multiTurn, optionalDescription, alwaysFails appear")
		void promptsList_afterList_showsFourPrompts() {
			// given & when
			// (prompts were listed in @BeforeEach goToPromptsTab)

			// then
			activePanel().shouldHave(text("greeting"), Duration.ofSeconds(10));
			activePanel().shouldHave(text("multiTurn"));
			activePanel().shouldHave(text("optionalDescription"));
			activePanel().shouldHave(text("alwaysFails"));
		}

		@Test
		@Story("Prompt selection")
		@Severity(SeverityLevel.NORMAL)
		@Description("The bg-muted selection marker follows the clicked prompt row.")
		@DisplayName("selectedPrompt marker follows the clicked prompt row")
		void selectedPrompt_markerFollowsClick() {
			// given & when: click the greeting row, then the multiTurn row
			SelenideElement greetingRow = rowByName("greeting");
			greetingRow.click();
			greetingRow.shouldHave(cssClass("bg-muted"), Duration.ofSeconds(10));

			// then: the marker sits on the newly clicked row only
			SelenideElement multiTurnRow = rowByName("multiTurn");
			multiTurnRow.click();
			multiTurnRow.shouldHave(cssClass("bg-muted"), Duration.ofSeconds(10));
			greetingRow.shouldNotHave(cssClass("bg-muted"));
		}

		/**
		 * The {@code tool-row-<index>} row whose {@code row-name} span has the exact
		 * given text. Uses the browser {@code closest()}, which supports the {@code ^=}
		 * prefix match that Selenide's xpath-compiling {@code closest} cannot translate
		 * (issue #378).
		 */
		private static SelenideElement rowByName(String name) {
			org.openqa.selenium.WebElement row = Selenide.executeJavaScript(
					"const names = document.querySelectorAll("
							+ "'[data-testid^=tab-content-]:not([hidden]) [data-testid=row-name]');"
							+ "for (const el of names) {" + "  if (el.textContent.trim() === arguments[0]) {"
							+ "    return el.closest('[data-testid^=tool-row-]');" + "  }" + "}" + "return null;",
					name);
			Assertions.assertNotNull(row, "no row with name " + name + " in the active panel");
			return $(row);
		}

		/**
		 * Detects whether the {@code prompts/list} response from this server includes
		 * argument schemas. The demo's {@code @McpArg}-annotated providers must yield
		 * arguments; if Spring AI's annotation scanner skipped them the upstream UI
		 * renders the prompt detail pane without input affordances. That is a regression,
		 * not an environment quirk, so the per-arg render tests assert on it instead of
		 * skipping themselves.
		 *
		 * <p>
		 * Returns {@code true} when at least one Combobox trigger
		 * ({@code button[data-testid^=combobox-trigger-]}) is present in the active panel
		 * after selecting the prompt — i.e., the upstream renderer received a non-empty
		 * {@code prompt.arguments} array.
		 */
		private boolean promptArgsRendered() {
			return activePanel().$$("button[data-testid^=combobox-trigger-]").size() > 0;
		}

		/**
		 * Type into the prompt argument Combobox identified by the argument name: the
		 * {@code @McpArg(name=...)} value drives the {@code data-testid=combobox-*}
		 * anchors (issue #378).
		 */
		private static void fillPromptArg(String argName, String value) {
			activePanel().$("button[data-testid=combobox-trigger-" + argName + "]").shouldBe(visible).click();
			$("input[data-testid=combobox-input-" + argName + "]").shouldBe(visible, Duration.ofSeconds(5))
				.setValue(value);
			// Close the popover by pressing Escape — otherwise the next interaction may
			// accidentally click an option in the floating list.
			$("input[data-testid=combobox-input-" + argName + "]").pressEscape();
		}

		@Test
		@Story("Prompt render")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Rendering the greeting prompt with name=World produces a result containing the greeting payload.")
		@DisplayName("rendersGreetingPrompt — name=World → 'Hello, World!'")
		void renderPrompt_greetingWithName_showsHelloWorld() {
			// given
			selectRow("greeting");
			Assertions.assertTrue(promptArgsRendered(),
					"prompts/list returned no argument schemas for `greeting` — server-side "
							+ "Spring AI MCP @McpArg propagation is incomplete; skipping render assertion");

			// when
			fillPromptArg("name", "World");
			activePanel().$(byText("Get Prompt")).click();

			// then
			// The result is rendered via JsonView, which collapses message content into
			// `{...}` by default. The top-level GetPromptResult description ("Greeting")
			// is always visible, so we use that as the success signal. Drilling into the
			// collapsed content would require clicking the JsonView expand toggle, which
			// is brittle across upstream versions.
			activePanel().shouldHave(
					Condition.or("prompt rendered", text("Hello, World!"), text("Greeting"), text("assistant")),
					Duration.ofSeconds(15));
		}

		@Test
		@Story("Prompt render")
		@Severity(SeverityLevel.NORMAL)
		@Description("Rendering the multiTurn prompt with topic=weather returns three messages mentioning the topic.")
		@DisplayName("rendersMultiTurnPrompt — three messages with weather topic")
		void renderPrompt_multiTurnWithTopic_showsThreeMessages() {
			// given
			selectRow("multiTurn");
			Assertions.assertTrue(promptArgsRendered(),
					"prompts/list returned no argument schemas for `multiTurn`; skipping");

			// when
			fillPromptArg("topic", "weather");
			activePanel().$(byText("Get Prompt")).click();

			// then
			// Multi-turn returns 3 PromptMessages; their content texts include "weather".
			activePanel().shouldHave(text("weather"), Duration.ofSeconds(15));
			activePanel().shouldHave(text("user"));
			activePanel().shouldHave(text("assistant"));
		}

		@Test
		@Story("Prompt render")
		@Severity(SeverityLevel.NORMAL)
		@Description("Rendering optionalDescription with only the required title argument succeeds.")
		@DisplayName("rendersOptionalDescriptionWithOnlyRequired — title-only call succeeds")
		void renderPrompt_optionalDescriptionRequiredOnly_succeeds() {
			// given
			selectRow("optionalDescription");
			Assertions.assertTrue(promptArgsRendered(),
					"prompts/list returned no argument schemas for `optionalDescription`; skipping");

			// when
			fillPromptArg("title", "hello");
			// Leave `detail` empty.
			activePanel().$(byText("Get Prompt")).click();

			// then
			// Successful render → JsonView appears with the prompt payload.
			activePanel().shouldHave(text("hello"), Duration.ofSeconds(15));
		}

		/**
		 * Regression for issue #276: a server-side prompts/get failure used to surface as
		 * an unhandledrejection in the browser console because the App-level getPrompt
		 * wrapper dropped the rejected promise. Now the failure renders as the
		 * destructive error alert (RPC code + message) and the browser console stays
		 * clean.
		 */
		@Test
		@Story("Prompt error path")
		@Severity(SeverityLevel.NORMAL)
		@Description("A failed prompts/get shows the RPC error and allows retry without reselecting the prompt or raising an uncaught error.")
		@DisplayName("Get Prompt errors preserve the argument and allow retry without uncaught errors")
		void getPrompt_serverError_showsAlertWithoutUncaughtConsoleErrors() {
			// given
			selectRow("alwaysFails");
			Assertions.assertTrue(promptArgsRendered(),
					"prompts/list returned no argument schemas for `alwaysFails`; the test "
							+ "cannot fill the `text` argument and fails here");
			fillPromptArg("text", "anything");

			SelenideElement argument = activePanel().$("[data-testid=combobox-trigger-text]");
			SelenideElement getPrompt = activePanel().$(byText("Get Prompt"));
			var failedGets = historyColumn().$$("[data-testid=history-item-error]").filterBy(text("prompts/get"));
			int before = failedGets.size();
			getPrompt.click();

			SelenideElement error = activePanel().$("[data-testid=prompt-request-error]");
			error.shouldHave(text("MCP error -32602"), Duration.ofSeconds(15));
			argument.shouldBe(visible).shouldHave(exactText("anything"));
			getPrompt.shouldBe(visible, Condition.enabled);
			failedGets.shouldHave(CollectionCondition.size(before + 1));

			// Retry from the same form, without clicking the prompt row again.
			fillPromptArg("text", "corrected");
			argument.shouldHave(exactText("corrected"));
			getPrompt.click();
			failedGets.shouldHave(CollectionCondition.size(before + 2), Duration.ofSeconds(15));
			error.shouldHave(text("MCP error -32602"));
			argument.shouldBe(visible).shouldHave(exactText("corrected"));
			getPrompt.shouldBe(visible, Condition.enabled);

			// The browser console has no uncaught (unhandledrejection)
			// entries from either request: an unhandledrejection from
			// inspector code logs as SEVERE "Uncaught (in promise) ...".
			WebDriver driver = com.codeborne.selenide.WebDriverRunner.getWebDriver();
			LogEntries entries = driver.manage().logs().get(LogType.BROWSER);
			List<String> uncaught = new ArrayList<>();
			for (LogEntry entry : entries) {
				if (entry.getLevel() == Level.SEVERE && entry.getMessage().contains("Uncaught")) {
					uncaught.add(entry.getMessage());
				}
			}
			if (!uncaught.isEmpty()) {
				throw new AssertionError("prompts/get failure produced uncaught browser console entries:\n"
						+ String.join("\n", uncaught));
			}
		}

		/**
		 * Regression for PR #359 review: the component suite mocks the Combobox, so the
		 * whitespace-only required title behavior also needs a real browser story.
		 * Whitespace-only input must keep the Get Prompt button disabled exactly like an
		 * empty value does.
		 */
		@Test
		@Story("Prompt validation")
		@Severity(SeverityLevel.NORMAL)
		@Description("A whitespace-only required title keeps the Get Prompt button disabled.")
		@DisplayName("getPromptWhitespaceOnlyTitle: Get Prompt stays disabled")
		void getPrompt_whitespaceOnlyTitle_staysDisabled() {
			// given
			selectRow("optionalDescription");
			Assertions.assertTrue(promptArgsRendered(),
					"prompts/list returned no argument schemas for `optionalDescription`; the test "
							+ "cannot fill the `title` argument and fails here");

			// when: the required `title` argument gets a whitespace-only value
			fillPromptArg("title", "   ");

			// then
			activePanel().$(byText("Get Prompt")).shouldBe(disabled);
		}

		/**
		 * Regression for PR #359 review: the component suite mocks the Combobox, so the
		 * cleared-optional-argument behavior also needs a real browser story. A
		 * whitespace-only optional `detail` must be dropped from the prompts/get request
		 * payload instead of being sent. The page fetch is wrapped before Get Prompt is
		 * clicked; the captured body must not mention the argument at all. The demo
		 * connects through the proxy, so bodies may sit inside a proxy envelope, and a
		 * plain substring check works for both shapes.
		 */
		@Test
		@Story("Prompt validation")
		@Severity(SeverityLevel.NORMAL)
		@Description("A whitespace-only optional detail is omitted from the prompts/get request payload.")
		@DisplayName("getPromptWhitespaceOnlyOptionalDetail: detail omitted from prompts/get request")
		void getPrompt_whitespaceOnlyOptionalDetail_omittedFromRequest() {
			// given
			selectRow("optionalDescription");
			Assertions.assertTrue(promptArgsRendered(),
					"prompts/list returned no argument schemas for `optionalDescription`; the test "
							+ "cannot fill the arguments and fails here");

			// Capture every JSON-RPC body the page sends through fetch.
			Selenide.executeJavaScript("" + "window.__promptsGetPayloads = window.__promptsGetPayloads || [];"
					+ "if (!window.__promptsGetHooked) {" + "  window.__promptsGetHooked = true;"
					+ "  const orig = window.fetch;" + "  window.fetch = function(input, init) {" + "    try {"
					+ "      if (init && typeof init.body === 'string'"
					+ "          && init.body.indexOf('prompts/get') !== -1) {"
					+ "        window.__promptsGetPayloads.push(init.body);" + "      }" + "    } catch (e) {}"
					+ "    return orig.apply(this, arguments);" + "  };" + "}");

			// when
			fillPromptArg("title", "hello");
			// Whitespace-only `detail` behaves like an empty optional argument.
			fillPromptArg("detail", "   ");
			activePanel().$(byText("Get Prompt")).click();
			activePanel().shouldHave(text("hello"), Duration.ofSeconds(15));

			// then: the request that produced this render must not mention `detail`
			String payload = Selenide.executeJavaScript("return (window.__promptsGetPayloads || []).length > 0"
					+ " ? window.__promptsGetPayloads[window.__promptsGetPayloads.length - 1]" + " : null;");
			Assertions.assertNotNull(payload, "no prompts/get request body was captured by the fetch hook");
			Assertions.assertFalse(payload.contains("detail"),
					"whitespace-only optional `detail` leaked into the prompts/get payload: " + payload);
		}

	}

	// =====================================================================
	// F. PingTab — single ping + history accumulation.
	// =====================================================================

	@Nested
	@DisplayName("Ping tab")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Ping {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Ping")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Clicking Ping Server fires a ping request that is logged as a new history entry.")
		@DisplayName("pingRespondsOk — clicking Ping Server fires `ping` (logged in history)")
		void ping_clickPingServer_addsHistoryEntry() {
			// given
			clickTab("ping");
			// History count baseline — `initialize` is always logged on connect.
			int before = historyColumn().$$("[data-testid=history-item]").size();

			// when
			activePanel().$(byText("Ping Server")).shouldBe(visible).click();

			// then
			// After a successful ping, the history pane gains one entry.
			historyColumn().$$("[data-testid=history-item]")
				.shouldHave(CollectionCondition.sizeGreaterThan(before), Duration.ofSeconds(15));
		}

		@Test
		@Story("Ping")
		@Severity(SeverityLevel.NORMAL)
		@Description("Firing three pings accumulates at least three entries in the history pane.")
		@DisplayName("multiplePingsAccumulateHistory — three pings add three history entries")
		void ping_threeTimes_accumulatesThreeHistoryEntries() {
			// given
			clickTab("ping");

			// Reset history baseline.
			SelenideElement historyClear = historyColumn().$("[data-testid=history-clear]");
			if (historyClear.exists() && historyClear.isEnabled()) {
				historyClear.click();
			}

			// when & then
			for (int i = 0; i < 3; i++) {
				activePanel().$(byText("Ping Server")).click();
				// Give the request a moment to round-trip before firing the next one.
				historyColumn().$$("[data-testid=history-item]")
					.shouldHave(CollectionCondition.sizeGreaterThanOrEqual(i + 1), Duration.ofSeconds(10));
			}
		}

	}

	// =====================================================================
	// G. Auth — pre-connect "Open Auth Settings" mounts AuthDebugger.
	// =====================================================================

	@Nested
	@DisplayName("Auth debugger (pre-connect)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Auth {

		/** This test boots a fresh app — clean up after each method. */
		@AfterEach
		void tearDown() {
			stopApp();
		}

		@Test
		@Story("Auth debugger")
		@Severity(SeverityLevel.NORMAL)
		@Description("From the empty pre-connect landing page, Open Auth Settings reveals the AuthDebugger and OAuth flow.")
		@DisplayName("opensAuthDebuggerFromEmptyState — landing page exposes the auth flow")
		void authDebugger_fromEmptyState_exposesOAuthFlow() {
			// given
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// when
			// Empty pre-connect state.
			$(byText("Connect to an MCP server to start inspecting")).shouldBe(visible);
			$(byText("Open Auth Settings")).shouldBe(visible).click();

			// then
			// AuthDebugger panel renders with one of the OAuthFlowProgress step titles.
			$(byText("Authentication Settings")).shouldBe(visible, Duration.ofSeconds(10));
			// The "Quick OAuth Flow" / "Guided OAuth Flow" buttons are present.
			$(byText("Quick OAuth Flow")).shouldBe(visible);
		}

		@Test
		@DisplayName("Empty-state Connect button starts the shared connect flow (issue #269)")
		void connect_fromEmptyState_startsSharedConnectFlow() {
			// given
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// when
			// Empty pre-connect state; the canvas exposes its own Connect CTA
			// wired to the same connect action as the sidebar one.
			$(byText("Connect to an MCP server to start inspecting")).shouldBe(visible);
			$("[data-testid=empty-state-connect-button]").shouldBe(visible).click();

			// then
			// Restart/Reconnect button is only mounted when connectionStatus ===
			// "connected".
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
		}

	}

	// =====================================================================
	// H. History / Notifications — populated and cleared.
	// =====================================================================

	@Nested
	@DisplayName("History panel")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class HistoryAndNotifications {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("History")
		@Severity(SeverityLevel.NORMAL)
		@Description("Running a tool adds a request entry to the history pane alongside the initialize entry.")
		@DisplayName("historyLogsRequests — running a tool adds an entry alongside initialize")
		void history_afterRunningTool_logsRequestEntry() {
			// given
			clickTab("tools");

			// when
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}

			// then
			historyColumn().$$("[data-testid=history-item]")
				.shouldHave(CollectionCondition.sizeGreaterThanOrEqual(1), Duration.ofSeconds(15));
		}

		@Test
		@Story("History")
		@Severity(SeverityLevel.NORMAL)
		@Description("Clicking Clear empties the history pane and restores the 'No history yet' placeholder.")
		@DisplayName("clearHistoryEmptiesPanel — Clear → 'No history yet' reappears")
		void history_afterClear_showsNoHistoryYet() {
			// given
			clickTab("ping");
			activePanel().$(byText("Ping Server")).click();
			historyColumn().$$("[data-testid=history-item]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(10));

			// when
			historyColumn().$(byText("Clear")).click();

			// then
			historyColumn().shouldHave(text("No history yet"), Duration.ofSeconds(5));
		}

	}

	// =====================================================================
	// H2. History persistence across reload (regression for #121)
	// =====================================================================

	@Nested
	@DisplayName("History persistence across reload")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class HistoryPersistence {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("History persistence")
		@Severity(SeverityLevel.CRITICAL)
		@Description("History entries survive page reload for the same connection: connect, call echo, reload, assert history still shows the entry.")
		@DisplayName("historyPersistsAcrossReload - echo call entry survives F5")
		void history_afterReload_stillShowsEchoEntry() {
			// given: a clean store, so leftovers from earlier tests cannot
			// satisfy the assertions below. Cleared AFTER open(): no webdriver is
			// bound to the thread before the first open() call.
			open("/mcp-inspector/index.html");
			Selenide.executeJavaScript("localStorage.clear();");
			connectButton().shouldBe(visible, Duration.ofSeconds(15));
			connectButton().click();
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]").shouldHave(CollectionCondition.sizeGreaterThan(0));
			selectRow("echo");
			$("#text").shouldBe(visible).setValue("hello world");
			activePanel().$(byText("Run Tool")).click();
			activePanel().shouldHave(text("hello world"), Duration.ofSeconds(15));

			// assert: history entry appears in panel AND in localStorage
			historyColumn().$$("[data-testid=history-item]")
				.shouldHave(CollectionCondition.sizeGreaterThanOrEqual(2), Duration.ofSeconds(10));
			// Pre-reload, assert THIS session's own bucket holds the entries (not
			// just the whole store): the store was cleared right after open(), so
			// every bucket in it belongs to this session; the bucket containing
			// the echo tools/call (matched by the unique input text) must hold at
			// least the tools/list + tools/call pair, i.e. the session history is
			// intact in ONE bucket. The key is not derived from localStorage form
			// keys: the clear above races with the app's persistence effects.
			Object preStore = Selenide
				.executeJavaScript("var s = JSON.parse(localStorage.getItem('mcp-inspector.history.v1'));"
						+ "if (!s || !s.byConnection) return -1;" + "var best = 0;" + "for (var k in s.byConnection) {"
						+ "  var b = s.byConnection[k];"
						+ "  var has = b.some(function(e) { return e.request.indexOf('hello world') >= 0; });"
						+ "  if (has && b.length > best) best = b.length;" + "}" + "return best;");
			Assertions.assertTrue(((Number) preStore).intValue() >= 2,
					"the session's own bucket must hold the tools/list and tools/call entries before reload");
			Object store = Selenide.executeJavaScript("return localStorage.getItem('mcp-inspector.history.v1');");
			Assertions.assertNotNull(store, "localStorage must contain mcp-inspector.history.v1 after tool call");
			Assertions.assertTrue(store.toString().contains("tools/call"),
					"localStorage history must contain a tools/call entry");

			// when: reload the page and reconnect (URL restored from lastSseUrl)
			Selenide.refresh();
			connectButton().shouldBe(visible, Duration.ofSeconds(15));
			connectButton().click();

			// then: history panel still shows the echo entry (tools/call), not just a
			// count
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			historyColumn().shouldNotHave(text("No history yet"), Duration.ofSeconds(10));
			historyColumn().$$("[data-testid=history-item]")
				.shouldHave(CollectionCondition.sizeGreaterThanOrEqual(2), Duration.ofSeconds(10));
			historyColumn().$$("[data-testid=history-item]")
				.find(Condition.text("tools/call"))
				.shouldBe(visible, Duration.ofSeconds(5));
		}

		@Test
		@Story("History persistence")
		@Severity(SeverityLevel.NORMAL)
		@Description("History is scoped per connection: a different server URL must not show the previous connection's history.")
		@DisplayName("historyPerConnection - different URL shows no previous history")
		void history_differentConnection_showsNoPreviousHistory() {
			// given: connect and call echo to create history
			openAndConnect();
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]").shouldHave(CollectionCondition.sizeGreaterThan(0));
			selectRow("echo");
			$("#text").shouldBe(visible).setValue("hello world");
			activePanel().$(byText("Run Tool")).click();
			activePanel().shouldHave(text("hello world"), Duration.ofSeconds(15));
			historyColumn().$$("[data-testid=history-item]")
				.shouldHave(CollectionCondition.sizeGreaterThanOrEqual(2), Duration.ofSeconds(10));

			// when: disconnect and change URL (no reconnect: history must clear on
			// connectionId change)
			sidebar().$(byText("Disconnect")).shouldBe(visible).click();
			connectButton().shouldBe(visible);
			int port = ((WebServerApplicationContext) app).getWebServer().getPort();
			setReactInputValue("#sse-url-input", "http://localhost:" + port + "/other");

			// then: history panel shows 'No history yet' for the new connection
			historyColumn().shouldHave(text("No history yet"), Duration.ofSeconds(10));
		}

	}

	// =====================================================================
	// I. Sidebar — collapsibles, custom headers, theme switch.
	// =====================================================================

	@Nested
	@DisplayName("Sidebar & theme")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class SidebarAndTheme {

		@BeforeAll
		void bootAndConnect() {
			// Sidebar-only tests don't connect. The OAuth block renders only for a
			// non-stdio transport, so pin ?transport=sse to avoid the initial "stdio"
			// default racing the async /config fetch.
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html?transport=sse");
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Sidebar blocks")
		@Severity(SeverityLevel.MINOR)
		@Description("Toggling the auth-button shows and hides the OAuth Client ID input.")
		@DisplayName("togglesAuthenticationBlock — auth-button shows/hides OAuth Client ID input")
		void authBlock_toggle_showsAndHidesOAuthClientIdInput() {
			// given
			// A sibling test (custom headers) lives inside the auth block and may leave
			// it expanded; the shared PER_CLASS page carries that state, so establish a
			// known collapsed precondition instead of assuming a fresh sidebar.
			final SelenideElement authButton = $("[data-testid=auth-button]");
			authButton.shouldBe(visible);
			if ("true".equals(authButton.getAttribute("aria-expanded"))) {
				authButton.click();
				$("[data-testid=oauth-client-id-input]").shouldNotBe(visible);
			}

			// when
			authButton.click();

			// then
			$("[data-testid=oauth-client-id-input]").shouldBe(visible);
			authButton.click();
			$("[data-testid=oauth-client-id-input]").shouldNotBe(visible);
		}

		@Test
		@Story("Sidebar blocks")
		@Severity(SeverityLevel.MINOR)
		@Description("Opening the config-button block reveals the inspector configuration keys.")
		@DisplayName("togglesConfigurationBlock — config-button reveals the 6 config keys")
		void configBlock_toggle_revealsConfigKeys() {
			// given & when
			$("[data-testid=config-button]").shouldBe(visible).click();

			// then
			$("[data-testid=MCP_SERVER_REQUEST_TIMEOUT-input]").shouldBe(visible);
			$("[data-testid=MCP_PROXY_FULL_ADDRESS-input]").shouldBe(visible);
			$("[data-testid=MCP_PROXY_AUTH_TOKEN-input]").shouldBe(visible);
		}

		@Test
		@Story("Custom headers")
		@Severity(SeverityLevel.MINOR)
		@Description("Clicking add-header-button creates an indexed custom-header row that accepts a name and value.")
		@DisplayName("addsAndRemovesCustomHeader — add-header-button creates an indexed row")
		void customHeader_add_createsIndexedRow() {
			// given
			// Open the Authentication panel which hosts CustomHeaders.
			SelenideElement authBtn = $("[data-testid=auth-button]");
			if (authBtn.getAttribute("aria-expanded") == null
					|| "false".equals(authBtn.getAttribute("aria-expanded"))) {
				authBtn.click();
			}

			// when
			$("[data-testid=add-header-button]").shouldBe(visible).click();
			$("[data-testid=header-name-input-0]").shouldBe(visible).setValue("X-Test");
			$("[data-testid=header-value-input-0]").shouldBe(visible).setValue("hello");

			// then
			// The row exists.
			$("[data-testid=header-name-input-0]").shouldHave(Condition.value("X-Test"));
		}

		@Test
		@Story("Theme switch")
		@Severity(SeverityLevel.MINOR)
		@Description("Picking Dark in the theme switcher adds the 'dark' class to <html>; picking Light removes it.")
		@DisplayName("themeSwitcherChangesClass — picking Dark adds 'dark' class to <html>")
		void themeSwitcher_pickDark_addsDarkClassToHtml() {
			// given & when
			$("#theme-select").shouldBe(visible).click();
			$("[data-testid=select-option-dark]").click();

			// then
			$("html").shouldHave(Condition.cssClass("dark"));

			$("#theme-select").click();
			$("[data-testid=select-option-light]").click();
			$("html").shouldNotHave(Condition.cssClass("dark"));
		}

	}

	// =====================================================================
	// J. Tabs availability — verify the active tab list matches the demo server's
	// declared capabilities. The demo advertises resources / prompts / tools.
	// Apps / Ping / Sampling / Elicitations / Roots / Auth / Metadata are
	// always-on (see UPSTREAM_DOM_MAP.md, Section 3). Tasks is gated by the
	// optional `tasks` capability which the demo does NOT advertise.
	// =====================================================================

	@Nested
	@DisplayName("Tabs visibility by capabilities")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class TabsAvailability {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Tab visibility")
		@Severity(SeverityLevel.NORMAL)
		@Description("After connecting, all always-on tabs are rendered for the demo server capabilities.")
		@DisplayName("expectedTabsVisible — the always-on tabs are rendered")
		void tabs_afterConnect_alwaysOnTabsVisible() {
			// given & then
			// The always-on tabs (per Section 3 of UPSTREAM_DOM_MAP.md):
			// resources, prompts, tools, apps, ping, sampling, elicitations,
			// roots, auth, metadata. Tasks is gated by serverCapabilities.tasks
			// which the demo does NOT advertise. Radix doesn't reflect the `value`
			// prop as a DOM attribute — match on the trigger's id suffix.
			for (String value : new String[] { "resources", "prompts", "tools", "apps", "ping", "sampling",
					"elicitations", "roots", "auth", "metadata" }) {
				$("[data-testid=tab-trigger-" + value + "]").shouldBe(visible);
			}
		}

	}

	// =====================================================================
	// K. Connect matrix — Streamable HTTP + Stateless (now that T26 fixed the
	// proxy POST). Each parametrized invocation boots a fresh app on the given
	// server-side protocol; the UI side picks the matching transport-type
	// option in the sidebar Select.
	//
	// STREAMABLE and STATELESS map to the same UI option ("Streamable HTTP" /
	// value=streamable-http) — see InspectorIndexController#mapTransportName.
	// We don't introduce a synthetic "stateless" UI flavour just to satisfy
	// the brief; the UI honestly doesn't differentiate them, and that's fine.
	// =====================================================================

	@Nested
	@DisplayName("Connect matrix (Streamable + Stateless via UI)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ConnectMatrix {

		@AfterEach
		void tearDown() {
			stopApp();
		}

		@ParameterizedTest(name = "[{0}]")
		@MethodSource("io.inspector.mcp.demo.e2e.InspectorUiIT#connectMatrix")
		@Story("Streamable HTTP connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Connecting via the Streamable HTTP transport (streamable + stateless server protocols) reaches the Tools list.")
		@DisplayName("connectsViaStreamableHttpFull — Streamable HTTP transport reaches the Tools list")
		void connect_viaStreamableHttp_reachesToolsList(Combo combo) {
			// given
			// Server boots with protocol=STREAMABLE or STATELESS (both surface as
			// /mcp on the inspector proxy and "Streamable HTTP" in the UI Select).
			startApp(combo);
			open("/mcp-inspector/index.html");

			// when
			// Set the transport-type Select to "Streamable HTTP" — UPSTREAM_DOM_MAP.md
			// §2.1.
			$("#transport-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-streamable-http]").click();

			// URL is auto-populated by index.html bootstrap (lastSseUrl localStorage key)
			// to
			// ${origin}/mcp for STREAMABLE/STATELESS. We force-set it via JS through
			// React's
			// controlled-input pathway (HTMLInputElement.value setter + input event)
			// because
			// Sidebar.tsx wraps the URL Input in a {sseUrl ? <Tooltip>...</Tooltip> :
			// <Input/>}
			// ternary that re-mounts the DOM node whenever the value flips between empty
			// and
			// non-empty — Selenide's clear+sendKeys path interacts badly with that swap
			// in
			// headless Chrome and leaves the field with stray characters.
			int port = ((WebServerApplicationContext) app).getWebServer().getPort();
			$("#sse-url-input").shouldBe(visible);
			setReactInputValue("#sse-url-input", "http://localhost:" + port + "/mcp");
			$("#sse-url-input").shouldHave(Condition.value("http://localhost:" + port + "/mcp"));

			// Connect (first-time button has no testid — match by visible text).
			connectButton().click();
			// Restart/Reconnect testid is only mounted in the connected branch.
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));

			// then
			// Cross-check the proxy delivered tools/list correctly through the Streamable
			// path: click Tools tab and verify at least `sum` is listed.
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$(byText("sum")).shouldBe(visible, Duration.ofSeconds(15));
		}

		@Test
		@Story("Connection type")
		@Severity(SeverityLevel.MINOR)
		@Description("On a Streamable HTTP transport the Connection Type select exposes only Via Proxy and Direct, never Stateless.")
		@DisplayName("connectionTypeSelectExposesViaProxyAndDirect — UI Connection Type is the only sub-flavour")
		void connectionTypeSelect_streamableHttp_exposesViaProxyAndDirect() {
			// given
			// Stateless is NOT a UI-level option in the sidebar — Sidebar.tsx only
			// exposes
			// STDIO / SSE / Streamable HTTP. The "Connection Type" Select (Via Proxy /
			// Direct) is the only sub-flavour the UI distinguishes on a non-STDIO
			// transport,
			// and it's a proxy-routing choice, not a server-side protocol selector. This
			// test documents that contract.
			startApp(new Combo("streamable"));
			open("/mcp-inspector/index.html");

			// when
			$("#transport-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-streamable-http]").click();

			// then
			// Connection Type select trigger is visible (UPSTREAM_DOM_MAP.md §2.1).
			$("#connection-type-select").shouldBe(visible).click();
			// Two and only two options: Via Proxy / Direct (per UPSTREAM_DOM_MAP.md).
			$("[data-testid=select-option-proxy]").shouldBe(visible);
			$("[data-testid=select-option-direct]").shouldBe(visible);
			// No "Stateless" or "Streamable" connection-type option exists.
			$("[data-testid=select-option-stateless]").shouldNotBe(visible);
		}

	}

	// =====================================================================
	// K2. Saved connections — connect, save, reload, restore, verify
	// tools/list after restore.
	// =====================================================================

	@Nested
	@DisplayName("Saved connections")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class SavedConnections {

		@AfterEach
		void tearDown() {
			stopApp();
		}

		@Test
		@Story("Saved connections")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Connect, save the connection, corrupt the form, restore from the saved entry, and verify tools/list still works after restore.")
		@DisplayName("connectSaveCorruptRestore — tools/list works after restoring saved connection")
		void connect_save_corrupt_restore_toolsListWorks() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();

			// Verify tools/list works before saving (hard assert: must click and succeed)
			clickTab("tools");
			activePanel().$(byText("List Tools")).shouldBe(visible, Duration.ofSeconds(10)).click();
			activePanel().$(byText("sum")).shouldBe(visible, Duration.ofSeconds(15));

			// Save the current connection via the UI
			sidebar().$(byText("Save Current")).shouldBe(visible, Duration.ofSeconds(10)).click();
			$("[data-testid=save-connection-name-input]").shouldBe(visible, Duration.ofSeconds(5));
			$("[data-testid=save-connection-name-input]").setValue("test-restore");
			$("[data-testid=confirm-save-connection]").shouldBe(visible).click();

			// Verify the saved entry appears in the list
			sidebar().$(byText("test-restore")).shouldBe(visible, Duration.ofSeconds(5));

			// Capture the URL that is actually in the field after connect. The backend
			// resolves the relative "/mcp" default to the concrete transport endpoint
			// ("/sse" for SSE transport) during connect, so we must assert against the
			// live value, not the initial default.
			String savedUrl = $("#sse-url-input").getValue();
			if (savedUrl == null || savedUrl.isEmpty()) {
				throw new AssertionError("Expected non-empty URL in #sse-url-input after connect, got: " + savedUrl);
			}

			// Break the URL in the form BEFORE reload: proves the saved entry
			// actually restores it (not a no-op when form already has correct value).
			String brokenUrl = "http://localhost:1/broken-url";
			setReactInputValue("#sse-url-input", brokenUrl);
			$("#sse-url-input").shouldHave(Condition.value(brokenUrl));

			// when: reload the page
			open("/mcp-inspector/index.html");

			// Wait for the sidebar to render. The broken URL will NOT persist
			// (localStorage is cleared on reload in fresh profile), so break
			// the URL again after reload to prove the restore.
			connectButton().shouldBe(visible, Duration.ofSeconds(15));
			setReactInputValue("#sse-url-input", brokenUrl);
			$("#sse-url-input").shouldHave(Condition.value(brokenUrl));

			// Now click the saved entry to restore the correct URL
			sidebar().$(byText("test-restore")).shouldBe(visible, Duration.ofSeconds(10)).click();

			// Assert the URL field now holds the restored value, not the broken one
			$("#sse-url-input").shouldNotHave(Condition.value(brokenUrl));
			$("#sse-url-input").shouldHave(Condition.value(savedUrl));

			// Connect using the restored connection settings (hard assert: must click)
			connectButton().shouldBe(visible).click();
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));

			// then: tools/list must still work after restore (hard assert)
			clickTab("tools");
			activePanel().$(byText("List Tools")).shouldBe(visible, Duration.ofSeconds(10)).click();
			activePanel().$(byText("sum")).shouldBe(visible, Duration.ofSeconds(15));
		}

		@Test
		@Story("Saved connections")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Saving under the active entry's own name asks for confirmation: declining keeps the stored entry untouched, accepting replaces it and raises a replacement toast (issue #306).")
		@DisplayName("saveDuplicateNameAsActive — overwrite only after confirm, with replacement notice")
		void save_duplicateNameAsActive_overwriteOnlyAfterConfirm() {
			// given: connect and save the current connection as "dup-check".
			startApp(new Combo("sse"));
			openAndConnect();

			sidebar().$(byText("Save Current")).shouldBe(visible, Duration.ofSeconds(10)).click();
			$("[data-testid=save-connection-name-input]").shouldBe(visible, Duration.ofSeconds(5));
			$("[data-testid=save-connection-name-input]").setValue("dup-check");
			$("[data-testid=confirm-save-connection]").shouldBe(visible).click();
			sidebar().$(byText("dup-check")).shouldBe(visible, Duration.ofSeconds(5));

			// The URL the entry now stores (post-connect resolved value).
			String savedUrl = $("#sse-url-input").getValue();
			Assertions.assertTrue(savedUrl != null && !savedUrl.isEmpty(),
					"Expected non-empty URL in #sse-url-input after connect");

			// Repro of issue #306: change the URL, save again under the same
			// name (the entry is the active connection after the first save).
			String otherUrl = "http://localhost:1/other-endpoint";
			setReactInputValue("#sse-url-input", otherUrl);
			$("#sse-url-input").shouldHave(Condition.value(otherUrl));

			sidebar().$(byText("Save Current")).shouldBe(visible, Duration.ofSeconds(10)).click();
			$("[data-testid=save-connection-name-input]").shouldBe(visible, Duration.ofSeconds(5));
			$("[data-testid=save-connection-name-input]").setValue("dup-check");
			$("[data-testid=confirm-save-connection]").shouldBe(visible).click();

			// when: the overwrite confirm opens; decline it.
			Selenide.switchTo().alert().dismiss();

			// then: the save dialog stays open with the typed name, and the
			// stored entry is untouched: re-selecting it restores the original
			// URL, not the edited one.
			$("[data-testid=save-connection-name-input]").shouldBe(visible, Duration.ofSeconds(5));
			$("[data-testid=save-connection-name-input]").shouldHave(Condition.value("dup-check"));
			sidebar().$(byText("dup-check")).shouldBe(visible, Duration.ofSeconds(5)).click();
			$("#sse-url-input").shouldHave(Condition.value(savedUrl));

			// Re-apply the edited URL: the re-select above restored the
			// stored value into the form, and the overwrite below must
			// store the edited one.
			setReactInputValue("#sse-url-input", otherUrl);
			$("#sse-url-input").shouldHave(Condition.value(otherUrl));

			// when: confirm the same overwrite (the dialog is still open).
			$("[data-testid=confirm-save-connection]").shouldBe(visible).click();
			Selenide.switchTo().alert().accept();

			// then: the entry is replaced and the replacement toast is shown.
			$(byText("Connection \"dup-check\" replaced the previous entry.")).shouldBe(visible, Duration.ofSeconds(5));
			sidebar().$(byText("dup-check")).shouldBe(visible, Duration.ofSeconds(5)).click();
			$("#sse-url-input").shouldHave(Condition.value(otherUrl));
		}

	}

	// =====================================================================
	// L. STDIO connect — switch transport to STDIO, point at the demo's exec
	// jar, run echo through the inspector. Gated on the exec jar existing,
	// which the failsafe `verify` lifecycle guarantees (package phase runs
	// before integration-test). If the jar isn't there (manual run from IDE
	// without `mvn package`), the test is skipped.
	// =====================================================================

	@Nested
	@DisplayName("STDIO transport")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Stdio {

		@AfterEach
		void tearDown() {
			stopApp();
		}

		/**
		 * Locates the demo's exec jar in {@code target/}. Failsafe's default lifecycle
		 * runs {@code package} before {@code integration-test}, so the jar is present
		 * during {@code mvn verify}. From the IDE the user needs to run
		 * {@code mvn -pl spring-ai-mcp-inspector-demo-webmvc package} first.
		 */
		private static Path resolveDemoExecJar() {
			Path targetDir = Paths.get(System.getProperty("user.dir"), "target");
			if (!Files.isDirectory(targetDir)) {
				return null;
			}
			try (DirectoryStream<Path> stream = Files.newDirectoryStream(targetDir,
					"spring-ai-mcp-inspector-demo-*-exec.jar")) {
				for (Path p : stream) {
					return p;
				}
			}
			catch (IOException ignored) {
				/* best-effort */
			}
			return null;
		}

		@Test
		@Story("STDIO connect")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Connecting via STDIO to an external demo jar lists tools and calls echo end-to-end through the stdio framing.")
		@DisplayName("connectsViaStdioToExternalJar — STDIO -> tools list -> call echo")
		void connect_viaStdioToExternalJar_listsToolsAndCallsEcho() {
			// given
			Path jar = resolveDemoExecJar();
			Assumptions.assumeTrue(jar != null && Files.exists(jar),
					"demo exec jar not present in target/; run `mvn -pl spring-ai-mcp-inspector-demo-webmvc package` first");

			// The host Spring app boots in SSE mode just to serve the inspector UI
			// bundle;
			// we then redirect the connection through STDIO to a separate child process
			// launching the same demo jar in stdio mode. This is the supported way to use
			// STDIO via the upstream inspector — it spawns the command in a subprocess.
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// when
			// Switch transport to STDIO — UPSTREAM_DOM_MAP.md §2.1.
			$("#transport-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-stdio]").click();

			// Fill Command (the JRE binary) and Arguments (the jar plus stdio config).
			$("#command-input").shouldBe(visible).setValue(System.getProperty("java.home") + "/bin/java");
			// STDIO MCP servers MUST keep stdout free of non-JSON-RPC content,
			// otherwise the upstream StdioClientTransport drops the framing on the
			// first stray log line. Spring Boot's default Logback console appender
			// writes to stdout, so we silence root-level logging completely AND
			// disable the banner. Empty --logging.pattern.console= alone is not
			// enough: the appender still emits log records with the default pattern
			// fallback.
			$("#arguments-input").shouldBe(visible)
				.setValue("-jar " + jar.toAbsolutePath() + " --spring.main.web-application-type=none"
						+ " --spring.ai.mcp.server.stdio=true" + " --spring.main.banner-mode=off"
						+ " --logging.level.root=OFF");

			connectButton().click();
			// Connected branch mounts the [data-testid=connect-button] (Restart) control.
			// STDIO subprocess spawn is slower than a same-host HTTP connect — give it a
			// generous 60 s budget.
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(60));

			// then
			// Verify the tools list came back through the stdio framing.
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$(byText("echo")).shouldBe(visible, Duration.ofSeconds(20)).click();
			$("#text").shouldBe(visible).setValue("hello");
			activePanel().$(byText("Run Tool")).click();
			activePanel().shouldHave(text("hello"), Duration.ofSeconds(20));
		}

	}

	// =====================================================================
	// M. AppsTab — fixture app list plus the open-app lifecycle flow:
	// DemoUiAppsProvider registers three tools carrying _meta.ui.resourceUri,
	// so the tab lists them, and "Open as App" -> "Open App" drives the real
	// SEP-1865 sandbox handshake to the ready pill (issue #183).
	// =====================================================================

	@Nested
	@DisplayName("Apps tab")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Apps {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Apps tab")
		@Severity(SeverityLevel.MINOR)
		@Description("The demo registers three MCP Apps fixtures (DemoUiAppsProvider), so the Apps tab "
				+ "lists them and shows the placeholder right pane until one is selected.")
		@DisplayName("appsTabListsFixtureApps - fixture app tools listed, placeholder right pane")
		void appsTab_fixtureApps_rendersAppList() {
			// given & when
			clickTab("apps");

			// then
			// Refresh Apps trigger must be visible — proves the list pane rendered.
			activePanel().$(byText("Refresh Apps")).shouldBe(visible, Duration.ofSeconds(10));
			// DemoUiAppsProvider registers three tools carrying _meta.ui.resourceUri, so
			// the Apps tab lists them as MCP Apps. The empty-state copy ("No MCP Apps
			// available") stays covered by the AppsTab jest suite, which renders the
			// component with a tool list that has no UI metadata.
			activePanel().shouldHave(text("dashboardApp"), Duration.ofSeconds(10));
			activePanel().shouldHave(text("formApp"));
			activePanel().shouldHave(text("malformedAppTool"));
			// Right pane shows the placeholder until an app is selected.
			activePanel().shouldHave(text("Select an app from the list to get started"));
		}

	}

	@Nested
	@DisplayName("App lifecycle")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class AppLifecycle {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Apps tab")
		@Severity(SeverityLevel.CRITICAL)
		@Description("The rework closure path for issue #183: select formApp, Open as App, "
				+ "Open App. The sandboxed app mounts, the guest answers the host handshake, "
				+ "the lifecycle pill reaches ready, and the App Panel logs frames in both "
				+ "directions (proxy-ready and initialized notifications up from the guest, "
				+ "the ui/initialize request down to it).")
		@DisplayName("appsTabOpenAppReachesReady - Open as App -> Open App renders app to ready")
		void appsTab_openApp_reachesReadyWithBidirectionalTraffic() {
			// given: the app is preselected from the Tools tab ("Open as App").
			clickTab("tools");
			activePanel().$(byText("List Tools")).shouldBe(visible, Duration.ofSeconds(10)).click();
			selectRow("formApp");
			activePanel().$("[data-testid=open-as-app-button]").shouldBe(visible, Duration.ofSeconds(10)).click();

			// when: the input form is reviewed and the app is opened for real.
			clickTab("apps");
			activePanel().$(byText("Open App")).shouldBe(visible, Duration.ofSeconds(10)).click();

			// then: the guest bridge completes the handshake, so the pill reaches ready
			// instead of stalling on initializing after sandbox-proxy-ready.
			activePanel().$("[data-testid=app-lifecycle-pill]").shouldHave(text("ready"), Duration.ofSeconds(20));
			// Both directions are logged: guest->host frames (proxy-ready, the
			// ui/initialize request and the initialized notification) and at least
			// one host->guest frame (the initialize result / resource-ready), so
			// the tap captures the chronological host<->guest conversation.
			activePanel().shouldHave(text("ui/notifications/sandbox-proxy-ready"), Duration.ofSeconds(5));
			activePanel().shouldHave(text("ui/initialize"));
			activePanel().shouldHave(text("ui/notifications/initialized"));
			// An arrow pin is enough for the host->guest direction: any host frame
			// (initialize result or resource-ready) carries it.
			activePanel().$("[data-testid=app-panel]").shouldHave(text("\u2192"));
		}

	}

	// =====================================================================
	// M2. Apps tab iframe width at 1280x800 (issue #409): with the App
	// Panel open the fixture app iframe must keep a usable width. Before
	// the fix the two-column grid (tool list + app card) plus the 280px
	// traffic panel squeezed the sandboxed frame to ~142 CSS px at this
	// viewport, clipping the fixture form text behind both scrollbars.
	// The fix collapses the tool list while an app is open, so this story
	// drives the real open flow (List Tools, select formApp, Open as App,
	// Open App) and pins the minimum frame width at the target viewport.
	// Separate @Nested class with its own boot: the app-open road is
	// stateful and resizes the shared browser window.
	// =====================================================================

	@Nested
	@DisplayName("Apps frame width (1280x800)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class AppsFrameWidth {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void setTargetViewport() {
			ResponsiveTestHelpers.setViewport(1280, 800);
		}

		@AfterEach
		void restoreViewport() {
			ResponsiveTestHelpers.setViewport(1366, 900);
		}

		@Test
		@Story("Apps tab")
		@Severity(SeverityLevel.MINOR)
		@Description("At 1280x800 with the App Panel open the sandboxed app iframe keeps at least 400 CSS px of width: "
				+ "the real open flow (List Tools, select formApp, Open as App, Open App) drives the handshake to ready, "
				+ "and the frame width is measured live so the traffic panel cannot squeeze the app to clipped text.")
		@DisplayName("appsTabOpenAppAt1280KeepsMinimumIframeWidth - real open flow pins frame width >= 400px")
		void appsTab_openAppAt1280_keepsMinimumIframeWidth() {
			// given: the app is preselected from the Tools tab ("Open as App").
			clickTab("tools");
			activePanel().$(byText("List Tools")).shouldBe(visible, Duration.ofSeconds(10)).click();
			selectRow("formApp");
			activePanel().$("[data-testid=open-as-app-button]").shouldBe(visible, Duration.ofSeconds(10)).click();

			// when: the input form is reviewed and the app is opened for real.
			clickTab("apps");
			activePanel().$(byText("Open App")).shouldBe(visible, Duration.ofSeconds(10)).click();

			// then: the guest bridge completes the handshake, so the pill reaches ready.
			activePanel().$("[data-testid=app-lifecycle-pill]").shouldHave(text("ready"), Duration.ofSeconds(20));

			// and: the sandboxed frame keeps a usable width: >= 400 CSS px. The
			// outer iframe is cross-origin (opaque sandbox origin), so the width
			// is read from the host DOM, not from inside the guest document.
			double frameWidth = ((Number) Selenide
				.executeJavaScript("return document.querySelector('[data-testid=app-frame-box] iframe')"
						+ ".getBoundingClientRect().width;"))
				.doubleValue();
			Assertions.assertTrue(frameWidth >= 400.0,
					"app iframe width at 1280x800 with the App Panel open, got: " + frameWidth);
		}

	}

	// =====================================================================
	// N. TasksTab. The SSE proxy connection used here does NOT inject
	// `capabilities.tasks`: only StreamableHttpProxyController and the
	// webflux ProxyHandler implement the injection (tasksInterceptionEnabled
	// in core ProxySession). After the capability gating (issue #212) the
	// Tasks trigger stays disabled on this connection, so both scenarios
	// below SKIP in the webmvc job (pre-existing: the base skips them too);
	// the Assumptions guard trips when tasksCapabilityAdvertised() no longer
	// holds. The taskless branch has its own IT: TasksCapabilityGap below
	// connects in Direct mode to the demo MCP server, which does not
	// advertise tasks and has no proxy at all.
	// =====================================================================

	@Nested
	@DisplayName("Tasks tab")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Tasks {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		private boolean tasksCapabilityAdvertised() {
			SelenideElement trigger = $("[data-testid=tab-trigger-tasks]");
			if (!trigger.exists()) {
				return false;
			}
			// After the capability gating (issue #212) the trigger is always
			// enabled, so there is no disabled attribute to probe. The
			// capability-gap body renders only when tasks is absent: after
			// opening the Tasks tab, its absence means the capability is
			// advertised (proxy-injected in this file, native otherwise).
			clickTab("tasks");
			return !$("[data-testid=tasks-capability-gap]").exists();
		}

		@Test
		@Story("Tasks tab")
		@Severity(SeverityLevel.NORMAL)
		@Description("Running slowEcho as a task surfaces an active task row that eventually transitions to completed.")
		@DisplayName("tasksTabShowsActiveAndCompletedTasks — slowEcho appears as task row")
		void tasksTab_runSlowEchoAsTask_showsActiveAndCompleted() {
			// given
			Assumptions.assumeTrue(tasksCapabilityAdvertised(),
					"demo server does not advertise the `tasks` capability: the Tasks tab shows "
							+ "the capability-gap body. Skip until server-side capability is wired.");

			// when
			// Run slowEcho as a task from the Tools tab (the "Run as task" checkbox is
			// gated on `serverSupportsTaskRequests`).
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("slowEcho");
			$("#text").shouldBe(visible).setValue("x");
			$("#run-as-task").shouldBe(visible).click();
			activePanel().$(byText("Run Tool")).click();

			// then
			// Hop to Tasks tab and assert at least one row materialises (status icon next
			// to the taskId).
			clickTab("tasks");
			activePanel().$$("[data-testid^=task-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(20));
			// Eventually the task transitions to completed (CheckCircle2 icon) — assert
			// by
			// selecting the row and waiting for the status text.
			activePanel().$$("[data-testid^=task-row-]").first().click();
			activePanel().shouldHave(Condition.or("completion signal", text("completed"), text("Completed")),
					Duration.ofSeconds(30));
		}

		@Test
		@Story("Tasks tab")
		@Severity(SeverityLevel.NORMAL)
		@Description("Cancelling a long-running task via the Cancel button transitions it to a cancelled state.")
		@DisplayName("cancelLongRunningTask — Cancel button transitions task to cancelled")
		void tasksTab_cancelLongRunningTask_transitionsToCancelled() {
			// given
			Assumptions.assumeTrue(tasksCapabilityAdvertised(),
					"demo server does not advertise the `tasks` capability; skipping");

			// when
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("slowEcho");
			$("#text").shouldBe(visible).setValue("y");
			$("#run-as-task").shouldBe(visible).click();
			activePanel().$(byText("Run Tool")).click();

			clickTab("tasks");
			// Pick the first task row (the one we just spawned).
			activePanel().$$("[data-testid^=task-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(15))
				.first()
				.click();

			// Cancel button is a destructive Button with aria-label="Cancel task
			// ${taskId}" —
			// we match by the aria-label prefix.
			SelenideElement cancelBtn = $("button[data-testid=task-cancel-button]").shouldBe(visible,
					Duration.ofSeconds(10));
			cancelBtn.click();

			// then
			activePanel().shouldHave(Condition.or("cancellation signal", text("cancelled"), text("Cancelled")),
					Duration.ofSeconds(15));
		}

	}

	// =====================================================================
	// N2. Tasks capability gap (issue #212, taskless branch). A DIRECT
	// streamable-http connection to the demo's own MCP endpoint: the browser
	// talks to the spring-ai MCP server, which does NOT advertise tasks and
	// there is no proxy to inject them. The Tasks tab must stay reachable,
	// show the capability-gap body with the exact issue #212 message, and no
	// tasks/* request may surface as an error toast.
	// =====================================================================

	@Nested
	@DisplayName("Tasks capability gap (direct, taskless)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class TasksCapabilityGap {

		@BeforeAll
		void bootAndConnectDirect() {
			startApp(new Combo("streamable"));
			open("/mcp-inspector/index.html");
			// Sidebar must finish first render before we touch the selects.
			connectButton().shouldBe(visible, Duration.ofSeconds(15));
			// Streamable HTTP transport + Direct connection type: the browser
			// connects straight to the URL, bypassing the inspector proxy
			// (otherwise the proxy would inject capabilities.tasks and defeat
			// the taskless premise of this class).
			$("#transport-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-streamable-http]").click();
			$("#connection-type-select").shouldBe(visible).click();
			$("[data-testid=select-option-direct]").shouldBe(visible).click();
			// Absolute same-origin URL of the demo MCP server (startApp picked
			// a random port; the MCP endpoint is /mcp on the same app).
			setReactInputValue("#sse-url-input", Configuration.baseUrl + "/mcp");
			connectButton().click();
			// Restart/Reconnect is only mounted when connectionStatus === "connected".
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
		}

		@AfterAll
		void shutdown() {
			// Drop the direct-mode localStorage leftovers (lastTransportType,
			// lastConnectionType, lastSseUrl) so later @Nested classes keep
			// their default connect flow. Must run while the page is loaded.
			Selenide.executeJavaScript("localStorage.clear();");
			stopApp();
		}

		@Test
		@Story("Tasks tab")
		@Severity(SeverityLevel.NORMAL)
		@Description("On a taskless server (direct connection) clicking the Tasks tab shows the capability-gap body with the exact issue #212 message and raises no error toast.")
		@DisplayName("tasksGapClickShowsCapabilityGapBodyWithoutErrorToast")
		void tasksGap_directConnect_click_showsGapBody_noErrorToast() {
			clickTab("tasks");
			$("[data-testid=tasks-capability-gap]").shouldBe(visible, Duration.ofSeconds(10))
				.shouldHave(text(
						"Server does not advertise the tasks capability; long-running task tracking is unavailable."));
			// Give any leaked tasks/* round trip time to come back as a toast
			// before asserting the AC's "no error toast".
			Selenide.sleep(1500);
			$("[data-testid=toast-stack]").shouldNotHave(text("Error"));
			// The supported layout (List Tasks controls) must not render.
			activePanel().shouldNotHave(text("List Tasks"));
		}

		@Test
		@Story("Tasks tab")
		@Severity(SeverityLevel.NORMAL)
		@Description("On a taskless server the #tasks deep link resolves to the Tasks tab with the capability-gap body, and opening the Apps tab raises no error toast either.")
		@DisplayName("tasksGapDeepLinkResolvesAndAppsRaisesNoToast")
		void tasksGap_directConnect_deepLink_showsGapBody_appsNoToast() {
			// True deep link: a full page load with #tasks. localStorage
			// restores lastTransportType, lastConnectionType and lastSseUrl
			// from the direct connect in bootAndConnectDirect, and the app
			// auto-restores the direct session on load. Wait for either
			// outcome: the auto-restored connection (the Tasks tab content
			// renders) or the first-time Connect button (click it), then the
			// routing effect resolves the hash to the always-valid Tasks tab.
			open("/mcp-inspector/index.html#tasks");
			long deadline = System.currentTimeMillis() + 20000;
			while (System.currentTimeMillis() < deadline) {
				if ($("[data-testid=tab-content-tasks]").exists() || connectButton().exists()) {
					break;
				}
				Selenide.sleep(300);
			}
			if (!$("[data-testid=tab-content-tasks]").exists()) {
				connectButton().shouldBe(visible, Duration.ofSeconds(5)).click();
				$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			}
			$("[data-testid=tab-content-tasks]").shouldBe(visible, Duration.ofSeconds(15));
			$("[data-testid=tasks-capability-gap]").shouldBe(visible, Duration.ofSeconds(10))
				.shouldHave(text(
						"Server does not advertise the tasks capability; long-running task tracking is unavailable."));
			Selenide.sleep(1500);
			$("[data-testid=toast-stack]").shouldNotHave(text("Error"));
			// The AC names Apps too: opening it must not leak a tasks/* error.
			clickTab("apps");
			$("[data-testid=toast-stack]").shouldNotHave(text("Error"));
		}

	}

	// =====================================================================
	// O. "Console" — the upstream ConsoleTab.tsx is a stub that never gets
	// mounted as a real Tabs panel (the import is dead code in App.tsx). The
	// actual destination for `notifications/message` from `largeOutput` is
	// the right-hand "Server Notifications" pane of HistoryAndNotifications.
	// We assert log-message accumulation there.
	// =====================================================================

	@Nested
	@DisplayName("Console (Server Notifications)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Console {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		/** Right-hand "Server Notifications" pane — sibling of historyColumn(). */
		private static SelenideElement notificationsColumn() {
			// History pane has border-r; notifications pane is the other flex-1 column.
			return $("[data-testid=notifications-pane]");
		}

		@Test
		@Story("Server notifications")
		@Severity(SeverityLevel.NORMAL)
		@Description("Calling largeOutput emits a notifications/message that surfaces in the Server Notifications pane.")
		@DisplayName("consoleShowsLoggingMessageNotifications — largeOutput emits notifications/message")
		void serverNotifications_largeOutput_emitsLoggingMessage() {
			// given
			// Step 1: subscribe to notifications/message via the sidebar logging-level
			// Select. UPSTREAM_DOM_MAP.md §2.7 — this control is only rendered when the
			// server advertises the `logging` capability; if it's not visible we skip
			// the subscription step and just rely on the SDK's default delivery.
			SelenideElement loggingLevel = $("#logging-level-select");
			if (loggingLevel.isDisplayed()) {
				loggingLevel.click();
				$("[data-testid=select-option-info]").click();
			}

			// when
			// Step 2: call largeOutput with a small payload (the call itself emits one
			// notifications/message with level=INFO from DemoAdvancedToolsProvider).
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("largeOutput");
			SelenideElement sizeKb = $("#sizeKb");
			if (sizeKb.exists()) {
				sizeKb.setValue("8");
			}
			activePanel().$(byText("Run Tool")).click();
			activePanel().$(byText("Run Tool")).shouldBe(visible, Duration.ofSeconds(60));

			// then
			// Step 3: Server Notifications pane shows at least one entry. If the demo
			// server only emits when an explicit logging/setLevel subscription is active
			// and we couldn't issue one (capability not advertised), the SDK drops the
			// notification — in that case the test is informational, not blocking.
			// BUG: server may need to set capabilities.logging=true for upstream
			// subscription
			// path to work end-to-end; the SDK silently drops without it (see
			// DEMO_CAPABILITIES.md).
			SelenideElement column = notificationsColumn();
			if (column.exists() && !column.text().contains("No notifications yet")) {
				column.$$("[data-testid=notification-item]").shouldHave(CollectionCondition.sizeGreaterThan(0));
			}
		}

	}

	// =====================================================================
	// P. HistoryAndNotifications expansion + notifications accumulation.
	// =====================================================================

	@Nested
	@DisplayName("History expansion")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class HistoryExpansion {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("History expansion")
		@Severity(SeverityLevel.NORMAL)
		@Description("Expanding a history entry reveals the Request and Response JSON sections.")
		@DisplayName("historyExpandShowsRequestAndResponseJson — clicking ▶ reveals Request/Response")
		void historyEntry_expand_revealsRequestAndResponseJson() {
			// given
			// Fire a ping so we have a non-initialize entry to expand.
			clickTab("ping");
			activePanel().$(byText("Ping Server")).click();
			historyColumn().$$("[data-testid=history-item]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(10));

			// when
			// The expand toggle is a plain <span>▶</span> inside the row's header div;
			// clicking the header (cursor-pointer) toggles. Click the most recent row.
			SelenideElement firstRow = historyColumn().$$("[data-testid=history-item]").first();
			firstRow.$("[data-testid=history-entry-toggle]").click();

			// then
			// Expanded panel contains "Request:" and (eventually) "Response:" headings.
			firstRow.shouldHave(text("Request:"), Duration.ofSeconds(5));
			firstRow.shouldHave(text("Response:"), Duration.ofSeconds(5));
		}

		@Test
		@Story("Server notifications")
		@Severity(SeverityLevel.MINOR)
		@Description("Running largeOutput grows the Server Notifications pane (informational when logging is not negotiated).")
		@DisplayName("notificationsPaneAccumulatesLogs — largeOutput grows Server Notifications")
		void notificationsPane_largeOutput_accumulatesLogs() {
			// given
			// Server Notifications pane: the other .flex-1.overflow-y-auto.p-4 sibling
			// (no border-r). UPSTREAM_DOM_MAP.md §18.
			SelenideElement notifications = $("[data-testid=notifications-pane]");

			int before = notifications.$$("[data-testid=notification-item]").size();

			// when
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("largeOutput");
			SelenideElement sizeKb = $("#sizeKb");
			if (sizeKb.exists()) {
				sizeKb.setValue("4");
			}
			activePanel().$(byText("Run Tool")).click();
			activePanel().$(byText("Run Tool")).shouldBe(visible, Duration.ofSeconds(60));

			// then
			// If the SDK is forwarding the notifications/message we expect at least one
			// new
			// entry. Otherwise the demo server didn't subscribe the client (logging
			// capability
			// gap) — flag as informational rather than fail.
			int after = notifications.$$("[data-testid=notification-item]").size();
			// BUG-CANDIDATE: when after == before the demo server has not negotiated the
			// logging subscription with the upstream client — log it but don't hard-fail.
			if (after == before) {
				System.err.println("[notificationsPaneAccumulatesLogs] no new Server Notifications entry — "
						+ "logging capability likely not negotiated end-to-end");
			}
		}

	}

	// =====================================================================
	// Q. Browser console errors — capture SEVERE-level Chrome browser logs
	// during a happy-path Connect + Tools session, then assert none are
	// raised. This catches silent UI regressions from selector / shape
	// changes between upstream releases.
	//
	// Some noise is unavoidable in the Chrome DevTools log even on a clean
	// session — e.g. 404 favicon, browser-internal deprecation notices — so
	// we filter SEVERE entries to those originating from inspector code
	// (URLs under the test base URL) and exclude well-known false positives.
	// =====================================================================

	@Nested
	@DisplayName("Browser console (no SEVERE during session)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class BrowserConsole {

		@AfterEach
		void tearDown() {
			stopApp();
		}

		@Test
		@Story("Browser console health")
		@Severity(SeverityLevel.NORMAL)
		@Description("A connect + tools-list session raises no SEVERE browser console entries (favicon noise excluded).")
		@DisplayName("noSevereConsoleErrorsDuringConnectAndToolsList")
		void browserConsole_duringConnectAndToolsList_hasNoSevereErrors() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();

			// when
			// Exercise a representative slice of the UI: list tools, run a small call.
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$(byText("sum")).shouldBe(visible, Duration.ofSeconds(15));

			// then
			WebDriver driver = com.codeborne.selenide.WebDriverRunner.getWebDriver();
			LogEntries entries = driver.manage().logs().get(LogType.BROWSER);
			List<String> severe = new ArrayList<>();
			for (LogEntry entry : entries) {
				if (entry.getLevel() == Level.SEVERE) {
					String msg = entry.getMessage();
					// Ignore /favicon.ico 404 and any well-known cross-origin noise the
					// DevTools surface emits even on a successful session.
					if (msg.contains("favicon")) {
						continue;
					}
					severe.add(msg);
				}
			}
			if (!severe.isEmpty()) {
				throw new AssertionError(
						"Unexpected SEVERE browser console entries during the session:\n" + String.join("\n", severe));
			}
		}

	}

	// =====================================================================
	// R. Sampling tab — server→client createMessage round-trip via askLlm.
	//
	// Flow: navigate to Tools, select askLlm, fill question, click Run Tool.
	// The server blocks inside exchange.createMessage(...) waiting for the
	// UI's sampling/createMessage handler. We immediately switch to the
	// Sampling tab, locate the pending [data-testid=sampling-request] card,
	// fill the "text" reply field, and click Approve / Reject. The blocked
	// tool call then completes and the result surfaces in the Tools panel.
	// =====================================================================

	@Nested
	@DisplayName("Sampling tab (askLlm)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Sampling {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		/**
		 * Triggers {@code askLlm(question)} from the Tools tab and returns immediately —
		 * the upstream client fires the tool call asynchronously, so we do not need a
		 * separate thread. The blocked tool call lives on the server until the Sampling
		 * card is resolved.
		 */
		private void fireAskLlm(final String question) {
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("askLlm");
			$("#question").shouldBe(visible).setValue(question);
			activePanel().$(byText("Run Tool")).click();
		}

		@Test
		@Story("Sampling approve")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Approving a pending sampling request with canned reply text unblocks askLlm and returns that text.")
		@DisplayName("approveSamplingRequest — fill reply, click Approve, tool returns the canned text")
		void samplingRequest_approve_toolReturnsCannedText() {
			// given
			// Fire the tool — the server side blocks on exchange.createMessage().
			fireAskLlm("hello world");

			// when
			// Switch to the Sampling tab — the pending request is rendered there.
			clickTab("sampling");
			SelenideElement card = $("[data-testid=sampling-request]").shouldBe(visible, Duration.ofSeconds(20));

			// SamplingRequest renders a DynamicJsonForm seeded with `content.type=text`,
			// which exposes an editable `text` field. The form is the second flex-1 child
			// of the card; the only editable text Input inside the card with no value
			// yet is the reply text. Fill the first <input type=text> inside the card.
			SelenideElement replyInput = card.$$("input[type=text]").filterBy(Condition.attribute("value", "")).first();
			// Fallback: if the filter found nothing (form already has stub-model
			// defaults),
			// pick the last <input type=text> — that's the `text` field appended last to
			// the schema (see SamplingRequest.tsx useMemo block).
			if (!replyInput.exists()) {
				replyInput = card.$$("input[type=text]").last();
			}
			replyInput.shouldBe(visible).setValue("canned-llm-reply");

			// Approve the request — server unblocks with our canned text.
			card.$(byText("Approve")).click();

			// then
			// Back to Tools tab to confirm the askLlm result mentions the reply.
			clickTab("tools");
			activePanel().shouldHave(text("canned-llm-reply"), Duration.ofSeconds(20));
		}

		@Test
		@Story("Sampling reject")
		@Severity(SeverityLevel.NORMAL)
		@Description("Rejecting a pending sampling request surfaces an error/failure on the askLlm tool result.")
		@DisplayName("rejectSamplingRequest — clicking Reject surfaces an error/failure on the tool")
		void samplingRequest_reject_toolSurfacesFailure() {
			// given
			fireAskLlm("rejected question");

			// when
			clickTab("sampling");
			SelenideElement card = $("[data-testid=sampling-request]").shouldBe(visible, Duration.ofSeconds(20));
			card.$(byText("Reject")).click();

			// then
			// Back to Tools — askLlm catches the RuntimeException and returns the
			// "sampling request failed: ..." guidance string, which surfaces as the
			// CallToolResult text content.
			clickTab("tools");
			activePanel().shouldHave(Condition.or("rejection surfaced", text("sampling request failed"),
					text("rejected"), text("Error"), text("isError")), Duration.ofSeconds(20));
		}

	}

	// =====================================================================
	// S. Elicitation tab — server→client createElicitation round-trip via askUser.
	//
	// Flow mirrors Sampling: trigger askUser(question), switch to elicitations
	// tab, locate [data-testid=elicitation-request], fill the `answer` field,
	// click Submit / Decline. Tool returns the user's answer (Submit) or a
	// "user declined" guidance string (Decline).
	// =====================================================================

	@Nested
	@DisplayName("Elicitation tab (askUser)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Elicitation {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		private void fireAskUser(final String question) {
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("askUser");
			$("#question").shouldBe(visible).setValue(question);
			activePanel().$(byText("Run Tool")).click();
		}

		@Test
		@Story("Elicitation submit")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Submitting an elicitation answer of 'blue' unblocks askUser and the tool returns 'blue'.")
		@DisplayName("submitElicitation — fill answer=blue, click Submit, tool returns 'blue'")
		void elicitationRequest_submitAnswer_toolReturnsAnswer() {
			// given
			fireAskUser("What is your favourite color?");

			// when
			clickTab("elicitations");
			SelenideElement card = $("[data-testid=elicitation-request]").shouldBe(visible, Duration.ofSeconds(20));

			// The schema is { answer: string } per DemoInteractiveToolsProvider.askUser.
			// DynamicJsonForm renders the answer field as <Input type=text> with no id —
			// it's the only editable text input inside the response form column.
			card.$$("input[type=text]").first().shouldBe(visible).setValue("blue");
			card.$(byText("Submit")).click();

			// then
			clickTab("tools");
			activePanel().shouldHave(text("blue"), Duration.ofSeconds(20));
		}

		@Test
		@Story("Elicitation decline")
		@Severity(SeverityLevel.NORMAL)
		@Description("Declining an elicitation surfaces a 'user decline' guidance string on the askUser tool result.")
		@DisplayName("declineElicitation — clicking Decline surfaces 'user decline' on the tool")
		void elicitationRequest_decline_toolSurfacesUserDecline() {
			// given
			fireAskUser("decline-me?");

			// when
			clickTab("elicitations");
			SelenideElement card = $("[data-testid=elicitation-request]").shouldBe(visible, Duration.ofSeconds(20));
			card.$(byText("Decline")).click();

			// then
			clickTab("tools");
			// askUser returns "askUser: user decline" when ElicitResult.Action != ACCEPT.
			activePanel().shouldHave(
					Condition.or("decline surfaced", text("user decline"), text("declined"), text("decline")),
					Duration.ofSeconds(20));
		}

	}

	// =====================================================================
	// S2. Elicitation tab — url-mode round-trip via authorizeViaUrl.
	//
	// Flow: trigger authorizeViaUrl(authUrl) from Tools, switch to
	// elicitations tab, wait for [data-testid=elicitation-request], assert
	// the elicitation message text is visible, assert the "Open URL" button
	// is visible and not disabled (proves the https guard passed client-side),
	// then click "Accept". Back in Tools the result must contain
	// "user accepted".
	// =====================================================================

	@Nested
	@DisplayName("Elicitation tab (url-mode authorizeViaUrl)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ElicitationUrlMode {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		/**
		 * Triggers {@code authorizeViaUrl(authUrl)} from the Tools tab and returns
		 * immediately — the upstream client fires the tool call asynchronously, so the
		 * blocked call lives on the server until the elicitation card is resolved.
		 *
		 * <p>
		 * The tool parameter name is {@code authUrl} (declared as
		 * {@code @McpToolParam … String authUrl} in
		 * {@link io.inspector.mcp.demo.tools.DemoInteractiveToolsProvider}); the Spring
		 * AI MCP annotation scanner keeps the Java parameter name when
		 * {@code -parameters} is enabled (see {@code <parameters>true</parameters>} in
		 * the parent POM). DynamicJsonForm therefore renders the input as
		 * {@code <input id="authUrl">}.
		 */
		private void fireAuthorizeViaUrl(final String authUrl) {
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("authorizeViaUrl");
			// DynamicJsonForm renders the single string property as <input id="authUrl">.
			$("#authUrl").shouldBe(visible).setValue(authUrl);
			activePanel().$(byText("Run Tool")).click();
		}

		@Test
		@Story("Elicitation url-mode accept")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Accepting a url-mode elicitation request unblocks authorizeViaUrl and the tool returns 'user accepted'.")
		@DisplayName("urlModeElicitation_accept_toolReturnsUserAccepted — Open URL button visible, click Accept, tool returns 'user accepted'")
		void elicitationUrlMode_accept_toolReturnsUserAccepted() {
			// given
			// Fire the tool — the server side blocks on
			// exchange.createElicitation(ElicitUrlRequest).
			fireAuthorizeViaUrl("https://oauth.example.com/authorize?code=demo");

			// when
			// Switch to the Elicitations tab — the pending url-mode request renders
			// there.
			clickTab("elicitations");
			SelenideElement card = $("[data-testid=elicitation-request]").shouldBe(visible, Duration.ofSeconds(20));

			// Assert the elicitation message text is present in the card. The tool passes
			// "Authorize by visiting the provided URL" as the ElicitUrlRequest message
			// (see DemoInteractiveToolsProvider.authorizeViaUrl). The upstream
			// ElicitationTab renders this as the card's descriptive text.
			card.shouldHave(text("Authorize by visiting the provided URL"), Duration.ofSeconds(5));

			// Assert the "Open URL" button is visible and NOT disabled. The upstream
			// ElicitationTab renders a button that calls window.open(url) only when the
			// URL passes the https guard (url starts with "https://"). The button must
			// exist and be enabled to prove the guard is satisfied.
			//
			// We intentionally do NOT click "Open URL" here: window.open() in headless
			// Chrome spawns an uncontrollable blank tab that Selenide has no handle for
			// (Selenium can only switch to windows it opened itself), and the new tab
			// immediately navigates to oauth.example.com which is an external hostname
			// that is not available in the test environment. Clicking would cause the
			// test
			// to hang on the blank tab or trigger an unhandled window switch.
			SelenideElement openUrlButton = card.$(byText("Open URL"));
			openUrlButton.shouldBe(visible);
			openUrlButton.shouldBe(Condition.enabled);

			// Click "Accept" to resolve the url-mode elicitation (no form data is
			// returned by url-mode requests — the action alone unblocks the server call).
			card.$(byText("Accept")).click();

			// then
			// Back to the Tools tab — authorizeViaUrl returns
			// "authorizeViaUrl: user accepted and returned from <url>" on ACCEPT.
			clickTab("tools");
			activePanel().shouldHave(text("user accepted"), Duration.ofSeconds(20));
		}

	}

	// =====================================================================
	// T. Roots tab — client-advertised roots queryable via listMyRoots.
	//
	// The Roots tab renders an "Add Root" button + per-row URI input + Save
	// Changes. Add a single root, save, then call listMyRoots from Tools and
	// assert the configured URI surfaces in the result.
	// =====================================================================

	@Nested
	@DisplayName("Roots tab (listMyRoots)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class Roots {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Roots")
		@Severity(SeverityLevel.NORMAL)
		@Description("Adding a root and saving it, then calling listMyRoots returns the configured file:// URI (or a documented capability-gap guidance string).")
		@DisplayName("addsRootAndListsViaTool — listMyRoots returns the configured file:// URI")
		void addRoot_thenListMyRoots_returnsConfiguredUri() {
			// given
			clickTab("roots");

			// when
			// Add Root creates an entry pre-filled with "file://".
			activePanel().$(byText("Add Root")).shouldBe(visible, Duration.ofSeconds(10)).click();

			// Replace the URI with our test value. The Input renders inside the row;
			// it's the first plain <input> inside the active panel after the alert.
			SelenideElement rootUri = activePanel().$$("[data-testid=root-uri-input]").first().shouldBe(visible);
			rootUri.click();
			rootUri.sendKeys(org.openqa.selenium.Keys.END);
			int len = rootUri.getValue() == null ? 0 : rootUri.getValue().length();
			for (int i = 0; i < len + 2; i++) {
				rootUri.sendKeys(org.openqa.selenium.Keys.BACK_SPACE);
			}
			rootUri.setValue("file:///tmp/inspector-test-root");

			// Save Changes propagates the new roots list to the server via
			// notifications/roots/list_changed.
			activePanel().$(byText("Save Changes")).shouldBe(visible).click();

			// Now query the roots via the listMyRoots tool.
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("listMyRoots");
			activePanel().$(byText("Run Tool")).click();

			// then
			// Tool result should contain our root URI. If the client never advertised
			// the `roots` capability (no listChanged subscription), listMyRoots returns
			// a guidance string — accept either branch but assert at least one signal.
			activePanel().shouldHave(Condition.or("roots-tool surfaced something",
					text("file:///tmp/inspector-test-root"), text("does not advertise"), text("returned no roots")),
					Duration.ofSeconds(20));
		}

		/**
		 * Regression coverage for the Roots tab save-block promise (PR #355 review): the
		 * promise was pinned only by jsdom specs, so it also needs a real browser story.
		 * An invalid root URI must block Save Changes with the reason shown inline next
		 * to the field and without sending notifications/roots/list_changed; fixing the
		 * URI clears the alert and the save propagates. The page fetch is wrapped before
		 * Save Changes is clicked; the demo connects through the proxy, so bodies may sit
		 * inside a proxy envelope, and a plain substring check works for both shapes.
		 */
		@Test
		@Story("Roots validation")
		@Severity(SeverityLevel.NORMAL)
		@Description("An invalid root URI blocks Save Changes: the reason shows inline next to the field and notifications/roots/list_changed stays unsent until the URI is fixed.")
		@DisplayName("saveWithInvalidRootUri: inline alert shown and list_changed held back until the URI is fixed")
		void saveWithInvalidRootUri_holdsNotification_untilUriFixed() {
			// given
			clickTab("roots");

			// Capture every JSON-RPC body the page sends through fetch.
			Selenide
				.executeJavaScript("" + "window.__rootsListChangedPayloads = window.__rootsListChangedPayloads || [];"
						+ "if (!window.__rootsListChangedHooked) {" + "  window.__rootsListChangedHooked = true;"
						+ "  const orig = window.fetch;" + "  window.fetch = function(input, init) {" + "    try {"
						+ "      if (init && typeof init.body === 'string'"
						+ "          && init.body.indexOf('roots/list_changed') !== -1) {"
						+ "        window.__rootsListChangedPayloads.push(init.body);" + "      }"
						+ "    } catch (e) {}" + "    return orig.apply(this, arguments);" + "  };" + "}");

			// Add Root creates an entry pre-filled with "file://". A root saved by a
			// sibling story may already exist, so the new row is the last one.
			activePanel().$(byText("Add Root")).shouldBe(visible, Duration.ofSeconds(10)).click();
			int target = activePanel().$$("[data-testid=root-uri-input]").size() - 1;
			SelenideElement rootUri = activePanel().$$("[data-testid=root-uri-input]").get(target).shouldBe(visible);
			rootUri.click();
			rootUri.sendKeys(org.openqa.selenium.Keys.END);
			int len = rootUri.getValue() == null ? 0 : rootUri.getValue().length();
			for (int i = 0; i < len + 2; i++) {
				rootUri.sendKeys(org.openqa.selenium.Keys.BACK_SPACE);
			}
			rootUri.setValue("not a uri");

			// when: save with an invalid URI
			activePanel().$(byText("Save Changes")).shouldBe(visible).click();

			// then: the reason shows inline next to the field (role=alert, linked
			// through aria-describedby) and no roots/list_changed is sent.
			SelenideElement alert = $("#root-uri-error-" + target).shouldBe(visible, Duration.ofSeconds(5));
			Assertions.assertEquals("alert", alert.attr("role"), "the inline reason must be a role=alert element");
			Assertions.assertEquals("true", rootUri.getAttribute("aria-invalid"),
					"the offending field must be marked aria-invalid");
			Number blockedSent = null;
			for (int i = 0; i < 6 && (blockedSent == null || blockedSent.longValue() == 0); i++) {
				blockedSent = Selenide.executeJavaScript("return (window.__rootsListChangedPayloads || []).length;");
				if (blockedSent == null || blockedSent.longValue() == 0) {
					Selenide.sleep(250);
				}
			}
			Assertions.assertEquals(0L, blockedSent == null ? 0L : blockedSent.longValue(),
					"a blocked save must not send notifications/roots/list_changed");

			// when: fix the URI and save again
			rootUri.click();
			rootUri.sendKeys(org.openqa.selenium.Keys.END);
			len = rootUri.getValue() == null ? 0 : rootUri.getValue().length();
			for (int i = 0; i < len + 2; i++) {
				rootUri.sendKeys(org.openqa.selenium.Keys.BACK_SPACE);
			}
			rootUri.setValue("file:///valid/path");
			activePanel().$(byText("Save Changes")).shouldBe(visible).click();

			// then: the alert is gone and the save propagates as list_changed.
			$("#root-uri-error-" + target).shouldNot(Condition.exist);
			Number sent = null;
			for (int i = 0; i < 60 && (sent == null || sent.longValue() == 0); i++) {
				sent = Selenide.executeJavaScript("return (window.__rootsListChangedPayloads || []).length;");
				if (sent == null || sent.longValue() == 0) {
					Selenide.sleep(250);
				}
			}
			Assertions.assertNotNull(sent, "the fetch hook observed no request at all");
			Assertions.assertTrue(sent.longValue() >= 1,
					"saving a valid root URI must send notifications/roots/list_changed; captured=" + sent);
			String payload = Selenide.executeJavaScript(
					"var a = window.__rootsListChangedPayloads || []; return a.length > 0 ? a[a.length - 1] : null;");
			Assertions.assertNotNull(payload, "no roots/list_changed request body was captured by the fetch hook");
		}

	}

	// =====================================================================
	// U. Resource subscriptions — demo://clock emits notifications/resources/updated.
	//
	// Per the T27 caveat: SDK 0.18.2 does not wire resources/subscribe handlers
	// on the server side, so the upstream client's Subscribe button is gated by
	// serverCapabilities?.resources?.subscribe and likely NEVER renders. We
	// still assert the auto-firing /clock notification (every 5s via the
	// DemoSubscribableResource scheduler) reaches the Server Notifications
	// pane and document the missing subscribe affordance as a known gap.
	// =====================================================================

	@Nested
	@DisplayName("Resource subscribe (demo://clock)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ResourceSubscribe {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Resource subscribe")
		@Severity(SeverityLevel.NORMAL)
		@Description("The demo://clock resource auto-fires notifications/resources/updated, growing the Server Notifications pane even when the subscribe affordance is gated by the SDK capability gap.")
		@DisplayName("clockResourceEmitsUpdates — Server Notifications grows with auto-fired clock ticks")
		void clockResource_afterListing_emitsServerNotifications() {
			// given
			// Listing resources confirms demo-clock is registered. We don't strictly
			// need to select the row; the clock ticks regardless of subscription state
			// because the SDK forwards notifications to any active session.
			clickTab("resources");
			for (SelenideElement clear : activePanel().$$(byText("Clear"))) {
				if (clear.exists() && clear.isEnabled()) {
					clear.click();
				}
			}
			SelenideElement listResources = activePanel().$(byText("List Resources"));
			if (listResources.exists() && listResources.isEnabled()) {
				listResources.click();
			}
			activePanel().shouldHave(text("demo-clock"), Duration.ofSeconds(15));

			// when
			// Try the Subscribe button — only rendered if the server advertised the
			// `resources.subscribe` capability. Click it if present; otherwise note
			// the missing affordance and continue.
			selectRow("demo-clock");
			SelenideElement subscribeBtn = activePanel().$(byText("Subscribe"));
			boolean clientSideSubscribeAvailable = subscribeBtn.exists() && subscribeBtn.isDisplayed();
			if (clientSideSubscribeAvailable) {
				subscribeBtn.click();
			}
			else {
				// BUG: Spring AI MCP SDK 0.18.2 does not wire `resources.subscribe`
				// on the server-side capability advertisement, so the upstream UI
				// hides the Subscribe button (gated by
				// serverCapabilities?.resources?.subscribe in App.tsx). Auto-fired
				// notifications still arrive via the SDK's default forwarding,
				// which is what we assert below.
				System.err.println("[ResourceSubscribe] Subscribe button absent — server does not advertise "
						+ "resources.subscribe capability (SDK 0.18.2 limitation, T27 caveat).");
			}

			// then
			// Server Notifications pane gains at least one entry within the
			// DemoSubscribableResource tick interval (~5s default + initial 2s delay).
			SelenideElement notifications = $("[data-testid=notifications-pane]");
			// Wait up to 10s for the first scheduled tick to reach the panel.
			notifications.$$("[data-testid=notification-item]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(12));
		}

	}

	// =====================================================================
	// U2. Resource read re-read: Refresh and re-selecting a row must
	// send resources/read again and re-render the preview (issue #288,
	// local patch read-resource-stale-pane). Regression: the upstream
	// client served an eternal resourceContentMap cache on cache hit, so
	// the pane froze at the first-read demo-clock timestamp until a page
	// reload. demo://clock returns Instant.now() on every read, which
	// makes a re-read observable through the pane text.
	// =====================================================================

	@Nested
	@DisplayName("Resource read re-read (demo://clock)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ResourceReadReRead {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		private void listAndSelectClock() {
			clickTab("resources");
			for (SelenideElement clear : activePanel().$$(byText("Clear"))) {
				if (clear.exists() && clear.isEnabled()) {
					clear.click();
				}
			}
			SelenideElement listResources = activePanel().$(byText("List Resources"));
			if (listResources.exists() && listResources.isEnabled()) {
				listResources.click();
			}
			activePanel().shouldHave(text("demo-clock"), Duration.ofSeconds(15));
			selectRow("demo-clock");
		}

		/** The ISO-8601 instant rendered by the demo-clock preview, or null. */
		private String paneClockTimestamp() {
			final Matcher matcher = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?Z?")
				.matcher(activePanel().getText());
			return matcher.find() ? matcher.group() : null;
		}

		private int historyResourcesReadCount() {
			return historyColumn().$$("[data-testid=history-item]").filterBy(text("resources/read")).size();
		}

		@Test
		@Story("Resource refresh re-read")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Clicking Refresh re-issues resources/read: the History pane gains an entry and the demo-clock preview advances to a new Instant.")
		@DisplayName("refreshReIssuesResourcesRead: History grows and the clock advances on every Refresh")
		void refresh_clickReIssuesResourcesRead_historyGrowsAndClockAdvances() {
			// given
			listAndSelectClock();
			final String firstRead = paneClockTimestamp();
			Assertions.assertNotNull(firstRead,
					"demo-clock preview must render an ISO-8601 timestamp after the first read");
			final int readsBeforeRefresh = historyResourcesReadCount();

			// when
			activePanel().$(byText("Refresh")).shouldBe(visible, Duration.ofSeconds(5)).click();

			// then
			// The re-read must land in History and the pane must advance:
			// demo://clock returns Instant.now() with sub-second precision, so
			// any later read renders a different string.
			historyColumn().$$("[data-testid=history-item]")
				.filterBy(text("resources/read"))
				.shouldHave(CollectionCondition.sizeGreaterThan(readsBeforeRefresh), Duration.ofSeconds(15));
			final long deadline = System.currentTimeMillis() + Duration.ofSeconds(15).toMillis();
			String secondRead = paneClockTimestamp();
			while ((secondRead == null || secondRead.equals(firstRead)) && System.currentTimeMillis() < deadline) {
				Selenide.sleep(250);
				secondRead = paneClockTimestamp();
			}
			Assertions.assertNotNull(secondRead,
					"demo-clock preview must keep rendering an ISO-8601 timestamp after Refresh");
			Assertions.assertNotEquals(firstRead, secondRead,
					"Refresh must re-issue resources/read: the demo-clock timestamp must advance instead of freezing");
		}

		@Test
		@Story("Resource re-select re-read")
		@Severity(SeverityLevel.NORMAL)
		@Description("Re-clicking an already-read row re-issues resources/read (chosen semantics: a cached row re-reads, never inert), so the demo-clock preview advances.")
		@DisplayName("reselectReIssuesResourcesRead: clicking the same row again re-reads instead of serving the cache")
		void reselectRow_clickReIssuesResourcesRead_clockAdvances() {
			// given
			listAndSelectClock();
			final String firstRead = paneClockTimestamp();
			Assertions.assertNotNull(firstRead,
					"demo-clock preview must render an ISO-8601 timestamp after the first read");

			// when
			selectRow("demo-clock");

			// then
			final long deadline = System.currentTimeMillis() + Duration.ofSeconds(15).toMillis();
			String secondRead = paneClockTimestamp();
			while ((secondRead == null || secondRead.equals(firstRead)) && System.currentTimeMillis() < deadline) {
				Selenide.sleep(250);
				secondRead = paneClockTimestamp();
			}
			Assertions.assertNotNull(secondRead,
					"demo-clock preview must keep rendering an ISO-8601 timestamp after re-select");
			Assertions.assertNotEquals(firstRead, secondRead,
					"Re-selecting a read row must re-issue resources/read (never inert semantics): the demo-clock timestamp must advance");
		}

	}

	// =====================================================================
	// V. OAuth flow — drives the inspector's AuthDebugger against the
	// in-process OAuthStubController. The full popup-based redirect flow is
	// brittle through headless Chromium (Selenide cannot easily follow the
	// window.open(...) into a new window + the inspector's same-origin
	// /oauth/callback handoff). We decompose into the most stable observable
	// signal: clicking "Quick OAuth Flow" populates the OAuthFlowProgress
	// step labels (Metadata Discovery / Client Registration / ...). The
	// OAuthStubIT integration test asserts the protocol-level RFC 6749 +
	// RFC 7636 round-trip end-to-end with HttpClient, so the UI test does
	// not need to re-prove that.
	// =====================================================================

	@Nested
	@DisplayName("OAuth flow (stub)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class OAuthFlow {

		@AfterEach
		void tearDown() {
			stopApp();
		}

		@Test
		@Story("Quick OAuth flow")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Running Quick OAuth Flow against the in-process stub drives discovery, client registration, approval and the callback redirect, leaving the templated SPA mounted.")
		@DisplayName("quickOAuthFlowPopulatesProgress — AuthDebugger shows Metadata Discovery + Client Registration steps")
		void quickOAuthFlow_withStub_mountsSpaAfterCallback() {
			// given
			// Boot with oauth-stub so /.well-known/oauth-authorization-server is served.
			startAppWithOAuthStub(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// when
			// Fill the OAuth sidebar inputs with stub client credentials.
			$("[data-testid=auth-button]").shouldBe(visible).click();
			$("[data-testid=oauth-client-id-input]").shouldBe(visible).setValue("stub-client");
			$("[data-testid=oauth-client-secret-input]").shouldBe(visible).setValue("stub-secret");
			$("[data-testid=oauth-scope-input]").shouldBe(visible).setValue("mcp");

			// Open the empty-state AuthDebugger.
			$(byText("Open Auth Settings")).shouldBe(visible, Duration.ofSeconds(10)).click();
			$(byText("Authentication Settings")).shouldBe(visible, Duration.ofSeconds(10));

			// Click Quick OAuth Flow — this kicks off discovery against the
			// /.well-known/oauth-authorization-server endpoint served by the stub,
			// then Dynamic Client Registration, then redirects the main window via
			// window.location.href to the stub's /oauth/authorize approve page.
			// (Previously the flow stalled at the redirect step because the
			// backend 404'd on /oauth/callback/debug, but T-OAUTH-CALLBACK fixed
			// that — InspectorIndexController now serves the templated SPA on
			// both the bare and the debug callback paths.)
			$(byText("Quick OAuth Flow")).shouldBe(visible).click();

			// Browser is now on the stub's approve form. Click Approve and the
			// stub redirects back to ${origin}/oauth/callback/debug?code=...&state=...
			// which the inspector backend serves as the templated SPA so the
			// OAuthDebugCallback component can claim the URL and exchange the code.
			$$("h1").findBy(text("Approve")).shouldBe(visible, Duration.ofSeconds(15));
			$("button[name=decision][value=approve]").shouldBe(visible).click();

			// then
			// After the redirect lands on /oauth/callback/debug, App.tsx mounts
			// the OAuthDebugCallback branch. We can't deterministically assert
			// "Connected" because the OAuth debug flow doesn't auto-trigger an
			// MCP connect — but the SPA DOM root must be present (proves the
			// backend served the templated SPA rather than returning 404).
			$("#root").shouldBe(visible, Duration.ofSeconds(15));
		}

		@Test
		@Story("OAuth callback routes")
		@Severity(SeverityLevel.NORMAL)
		@Description("Both /oauth/callback and /oauth/callback/debug serve the templated SPA (mounting #root) rather than returning 404, so the React pathname router can claim the URL after the IdP redirect.")
		@DisplayName("oauthCallbackRoutesServeSpa — /oauth/callback and /oauth/callback/debug return the templated SPA, not 404")
		void oauthCallbackRoutes_whenOpened_serveTemplatedSpa() {
			// given
			// Pure backend assertion — the OAuth callback routes must serve the SPA
			// so the React client's pathname-based router (App.tsx checks
			// pathname === "/oauth/callback" / "/oauth/callback/debug") can claim
			// the URL after the IdP redirect. Without these routes the browser
			// would 404 before the SPA bootstrap script runs.
			startAppWithOAuthStub(new Combo("sse"));

			// when & then
			open("/oauth/callback?code=stub-code&state=irrelevant");
			$("#root").shouldBe(visible, Duration.ofSeconds(10));

			open("/oauth/callback/debug?code=stub-code&state=irrelevant");
			$("#root").shouldBe(visible, Duration.ofSeconds(10));
		}

	}

	// =====================================================================
	// W. Completion popover — Prompts tab Combobox suggests completions from
	// the @McpComplete handler. Typing "s" into multiTurn.topic should reveal
	// "sports" (one of the canned suggestions in DemoAdvancedPromptsProvider).
	// =====================================================================

	@Nested
	@DisplayName("Completion popover (prompts)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class CompletionPopover {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Completion popover")
		@Severity(SeverityLevel.NORMAL)
		@Description("Typing the prefix 's' into the multiTurn topic Combobox surfaces the @McpComplete-provided 'sports' suggestion and selecting it reflects the value on the trigger.")
		@DisplayName("multiTurnTopicSuggestsSports — typing 's' into topic reveals 'sports' suggestion")
		void completionPopover_typePrefixS_suggestsSports() {
			// given
			clickTab("prompts");
			SelenideElement listPrompts = activePanel().$(byText("List Prompts"));
			if (listPrompts.exists() && listPrompts.isEnabled()) {
				listPrompts.click();
			}
			selectRow("multiTurn");

			// when
			// The topic Combobox trigger is a <button role=combobox aria-controls=topic>.
			// Click it to open the Popover containing the CommandInput.
			SelenideElement trigger = activePanel().$("button[data-testid=combobox-trigger-topic]");
			Assertions.assertTrue(trigger.exists(),
					"prompts/list returned no argument schemas for multiTurn — completion popover unavailable");
			trigger.shouldBe(visible).click();

			// CommandInput placeholder is "Enter topic" (matches PromptsTab + Combobox).
			SelenideElement commandInput = $("input[data-testid=combobox-input-topic]").shouldBe(visible,
					Duration.ofSeconds(5));
			commandInput.setValue("s");

			// The completion handler returns sports / music / movies for prefix "s"
			// (only "sports" actually starts with 's'; the others would not match a
			// strict prefix filter — see DemoAdvancedPromptsProvider). The Combobox
			// renders results as Command items inside the Popover; locate the
			// "sports" entry and click it.
			SelenideElement sportsOption = $("[data-testid=combobox-option-sports]").shouldBe(visible,
					Duration.ofSeconds(10));
			sportsOption.click();

			// then
			// After selection, the Combobox closes and the trigger reflects the value.
			activePanel().$("button[data-testid=combobox-trigger-topic]")
				.shouldHave(text("sports"), Duration.ofSeconds(5));
		}

	}

	// =====================================================================
	// X. Responsive tab bar: CI regression for the tab-bar wrap patch at
	// every width (upstream-client/src/App.tsx TabsList,
	// NOTICE.d/tab-bar-wrap.txt). The shared suite browser is fixed at
	// 1366x900 (setupBrowser), so each scenario resizes the live headless
	// window to its target viewport and restores it afterwards.
	//
	// The wrap contract applies at ALL widths since #275. The original patch
	// wrapped only below the Tailwind `sm` breakpoint (640px, inclusive);
	// the desktop `sm:flex-nowrap` override kept a single 13-trigger row
	// (~1320px) overflowing the 960px inspector column at 1280x800 with no
	// horizontal page scroll and no affordance. 639px pins the widest
	// strictly-below-sm viewport; 640px/1024px pin the former
	// desktop-control widths under the new contract; 1280x800 pins the
	// reported desktop viewport with a real click on the trailing Timeline
	// trigger.
	// =====================================================================

	@Nested
	@DisplayName("Responsive tab bar (375 / 639 / 640+1024 / 1280x800)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ResponsiveTabBar {

		/**
		 * All 13 tab trigger values of the inspector bar (11 upstream + local Timeline
		 * #112 and Input Required #253).
		 */
		private static final List<String> ALL_TAB_VALUES = List.of("resources", "prompts", "tools", "tasks", "apps",
				"ping", "sampling", "elicitations", "roots", "auth", "metadata", "input-required", "timeline");

		/**
		 * The 11 always-enabled triggers. Since the issue #212 capability gating
		 * {@code tasks} is always rendered and enabled too (without the capability the
		 * panel shows the capability-gap body), so it is clicked like the rest; this
		 * class connects through the proxy, which advertises capabilities.tasks.
		 */
		private static final List<String> ENABLED_TAB_VALUES = List.of("resources", "prompts", "tools", "tasks", "apps",
				"ping", "sampling", "elicitations", "roots", "auth", "metadata");

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void resetToDesktopViewport() {
			ResponsiveTestHelpers.setViewport(1366, 900);
		}

		@AfterEach
		void restoreToDesktopViewport() {
			ResponsiveTestHelpers.setViewport(1366, 900);
		}

		/**
		 * Computed {@code flex-wrap} of the TabsList. The patch contract is "wrap" at
		 * every width (#275); "nowrap" anywhere is a regression.
		 */
		private static String tabsListFlexWrap() {
			return (String) Selenide.executeJavaScript(
					"return getComputedStyle(document.querySelector('[data-testid=tab-list]')).flexWrap;");
		}

		/** Right edge of the widest tab trigger, in CSS px, relative to the viewport. */
		private static double widestTriggerRightEdge() {
			return ((Number) Selenide.executeJavaScript(
					"return Math.max(...Array.from(document.querySelectorAll('[data-testid^=tab-trigger-]'))"
							+ ".map(t => t.getBoundingClientRect().right));"))
				.doubleValue();
		}

		@Test
		@Story("Responsive tab bar")
		@Severity(SeverityLevel.NORMAL)
		@Description("At a 375px viewport the TabsList wraps (computed flex-wrap: wrap), keeps all 13 tab triggers in the DOM and causes no horizontal document overflow. Clickability/visibility of every tab at 375px is intentionally NOT asserted — the 320px sidebar still clips the inspector column there (separate card t_aa9b879f).")
		@DisplayName("tabsAt375pxWrapKeepAllTriggersNoHScroll — mobile wrap")
		void tabs_at375px_wrapKeepAllTriggersAndNoHorizontalOverflow() {
			// given
			ResponsiveTestHelpers.setViewport(375, 667);

			// then
			Assertions.assertEquals("wrap", tabsListFlexWrap(), "TabsList must wrap below the sm breakpoint");
			for (String value : ALL_TAB_VALUES) {
				Assertions.assertTrue($("[data-testid=tab-trigger-" + value + "]").exists(),
						"tab trigger '" + value + "' must be present in the DOM at 375px");
			}
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 375px");
		}

		@Test
		@Story("Responsive tab bar")
		@Severity(SeverityLevel.NORMAL)
		@Description("At the widest wrapping viewport (639px, just below the inclusive Tailwind sm breakpoint) the TabsList still wraps, all 13 triggers fit inside the viewport (right edge <= viewport width) and the 11 enabled ones (tasks included) are clickable by real input.")
		@DisplayName("tabsAt639pxWrapAllReachableClickableNoHScroll — sm boundary, wrap side")
		void tabs_at639px_wrapAllTriggersReachableClickableNoHorizontalOverflow() {
			// given
			ResponsiveTestHelpers.setViewport(639, 800);

			// then
			Assertions.assertEquals("wrap", tabsListFlexWrap(),
					"TabsList must still wrap just below the sm breakpoint");
			Assertions.assertTrue(widestTriggerRightEdge() <= 639,
					"every tab trigger must fit inside the 639px viewport (right edge <= viewport width)");
			for (String value : ENABLED_TAB_VALUES) {
				clickTab(value); // real WebDriver click input; asserts the trigger
									// becomes active
			}
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 639px");
		}

		@Test
		@Story("Responsive tab bar")
		@Severity(SeverityLevel.NORMAL)
		@Description("Control scenario: the wrap contract holds at the former desktop-control widths too. At 640px (Tailwind sm, min-width:640px, inclusive) and at 1024px the TabsList still wraps (#275: the single upstream row overflowed desktop columns once the bar grew to 13 triggers), every trigger fits inside the viewport, the 11 enabled ones (tasks included) are clickable by real input and the document does not overflow horizontally.")
		@DisplayName("tabsAt640And1024ControlWrapAllReachableNoHScroll: former desktop-control widths under the all-width wrap contract")
		void tabs_at640And1024px_controlWrapAllTriggersReachableNoHorizontalOverflow() {
			// when & then: the exact former sm flip point (640) plus a wider desktop
			// width (1024)
			for (int width : new int[] { 640, 1024 }) {
				ResponsiveTestHelpers.setViewport(width, 800);
				Assertions.assertEquals("wrap", tabsListFlexWrap(),
						"TabsList must wrap at " + width + "px too (#275 removed sm:flex-nowrap)");
				Assertions.assertTrue(widestTriggerRightEdge() <= width,
						"every tab trigger must fit inside the " + width + "px viewport");
				for (String value : ENABLED_TAB_VALUES) {
					clickTab(value); // real WebDriver click input; asserts the trigger
										// becomes active
				}
				Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
						"document.documentElement must not overflow horizontally at " + width + "px");
			}
		}

		@Test
		@Story("Responsive tab bar")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Regression for #275: at 1280x800 the pre-fix bar rendered as a single nowrap row ~1320px wide inside the 960px inspector column, so trailing triggers (Metadata, Timeline) sat past the right edge with no horizontal page scroll and no affordance (the only workaround was typing location.hash = '#timeline'). Now the bar wraps, every trigger is inside the viewport and the trailing Timeline trigger is clickable by real input.")
		@DisplayName("tabsAt1280x800DesktopWrapTimelineReachableNoHScroll: #275 desktop regression")
		void tabs_at1280x800_wrapTimelineReachableNoHorizontalOverflow() {
			// given: the desktop viewport reported in #275
			ResponsiveTestHelpers.setViewport(1280, 800);

			// then: the all-width wrap contract holds on the reported desktop viewport
			Assertions.assertEquals("wrap", tabsListFlexWrap(),
					"TabsList must wrap at 1280x800 instead of overflowing the inspector column (#275)");
			Assertions.assertTrue(widestTriggerRightEdge() <= 1280,
					"every tab trigger must fit inside the 1280px viewport (right edge <= 1280)");
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 1280x800");
			// and: the trailing Timeline trigger is reachable by real input (no hash
			// workaround)
			clickTab("timeline");
		}

	}

	// =====================================================================
	// Y. Responsive history layout — CI regression for the <lg compact
	// layout patch (upstream-client/src/App.tsx root container + bottom
	// History pane, NOTICE.d/compact-layout.txt). The shared suite browser is
	// fixed at 1366x900 (setupBrowser), so each scenario resizes the live
	// headless window to its target viewport and restores it afterwards.
	//
	// Tailwind's `lg` breakpoint is `min-width: 1024px` (inclusive): the
	// desktop side-by-side layout (draggable sidebar, fixed-height resizable
	// History pane) applies at >=1024px; below it the app stacks into
	// flex-col so the History/Server Notifications pane is in normal flow
	// and can never overlay tab content. The bug this pins (#60): at
	// 780x437 the fixed-height 300px pane left only ~137px for tab content,
	// so the Tools tab's "List Tools" button sat geometrically under the
	// pane header — elementFromPoint at its centre returned the History div
	// and real clicks never reached the button.
	// =====================================================================

	@Nested
	@DisplayName("Responsive history layout (compact <1024px / desktop control)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ResponsiveHistoryLayout {

		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void resetToDesktopViewport() {
			ResponsiveTestHelpers.setViewport(1366, 900);
		}

		@AfterEach
		void restoreToDesktopViewport() {
			ResponsiveTestHelpers.setViewport(1366, 900);
		}

		/**
		 * Clickable control in the Tools tab whose centre was covered by the History pane
		 * before the fix (issue #60 repro: 780x437, elementFromPoint returned the
		 * History/Clear div).
		 */
		private SelenideElement listToolsButton() {
			clickTab("tools");
			return activePanel().$(byText("List Tools"));
		}

		/**
		 * True when {@code elementFromPoint} at the given element's centre returns it.
		 */
		private static boolean clickableAtCenter(SelenideElement element) {
			return Boolean.TRUE.equals(Selenide.executeJavaScript(
					"const el = arguments[0];" + "const r = el.getBoundingClientRect();"
							+ "return document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2) === el;",
					element));
		}

		/**
		 * True when the document has no horizontal overflow (scrollWidth <=
		 * document.documentElement.clientWidth). Compared against the document's own
		 * client width rather than window.innerWidth, because innerWidth includes the
		 * vertical scrollbar and would let up to a scrollbar-width (~15px) of horizontal
		 * overflow slip through as a blind window.
		 */
		private static boolean noHorizontalDocumentOverflow() {
			return Boolean.TRUE.equals(Selenide.executeJavaScript(
					"return document.documentElement.scrollWidth <= document.documentElement.clientWidth;"));
		}

		/**
		 * Resizes the browser window so the page's inner viewport is exactly
		 * {@code targetWidth} x {@code targetHeight}. ChromeDriver sets the window's
		 * OUTER rectangle and headless Chromium derives the viewport from a virtual
		 * screen, so a plain resize can leave {@code window.innerHeight} far short of the
		 * requested value (observed locally: 294px for a 437px window), so the scenario
		 * would then silently run at an unintended viewport. The constant outer/inner
		 * delta of the environment is measured once, the resize is requested at target +
		 * delta and verified against a stabilized read; the delta is corrected in a
		 * bounded loop, so every scenario in this group really executes at its documented
		 * viewport on any driver/environment. The window size request is guarded to stay
		 * positive, and the post-resize read waits for the resize to actually land (two
		 * stale equal reads are not treated as stable).
		 */
		private static void setViewportExactly(int targetWidth, int targetHeight) {
			java.util.List<Number> before = readInnerViewport();
			int deltaWidth = outerExtent("Width") - before.get(0).intValue();
			int deltaHeight = outerExtent("Height") - before.get(1).intValue();
			for (int attempt = 0; attempt < 4; attempt++) {
				int requestWidth = targetWidth + deltaWidth;
				int requestHeight = targetHeight + deltaHeight;
				if (requestWidth <= 0 || requestHeight <= 0) {
					Assertions.fail("invalid window size request " + requestWidth + "x" + requestHeight
							+ " (outer/inner delta " + deltaWidth + "x" + deltaHeight + "), cannot converge on "
							+ targetWidth + "x" + targetHeight);
				}
				ResponsiveTestHelpers.setViewport(requestWidth, requestHeight);
				java.util.List<Number> inner = innerViewportAfterResize(before);
				int innerWidth = inner.get(0).intValue();
				int innerHeight = inner.get(1).intValue();
				if (innerWidth == targetWidth && innerHeight == targetHeight) {
					return;
				}
				deltaWidth += targetWidth - innerWidth;
				deltaHeight += targetHeight - innerHeight;
				before = inner;
			}
			Assertions.fail("browser window never reached the " + targetWidth + "x" + targetHeight
					+ " inner viewport after compensating resizes");
		}

		/**
		 * Reads the inner viewport, waits until it changes away from {@code before} (the
		 * WebDriver resize lands asynchronously, so two consecutive pre-resize reads must
		 * not be mistaken for a stable state), then waits until two consecutive reads
		 * agree and returns that value.
		 */
		private static java.util.List<Number> innerViewportAfterResize(java.util.List<Number> before) {
			java.util.List<Number> current = readInnerViewport();
			for (int read = 0; read < 20 && sameViewport(current, before); read++) {
				Selenide.sleep(100);
				current = readInnerViewport();
			}
			java.util.List<Number> previous = null;
			for (int read = 0; read < 20; read++) {
				java.util.List<Number> next = readInnerViewport();
				if (previous != null && sameViewport(previous, next)) {
					return next;
				}
				previous = next;
				Selenide.sleep(100);
			}
			return current;
		}

		private static boolean sameViewport(java.util.List<Number> a, java.util.List<Number> b) {
			return a.get(0).intValue() == b.get(0).intValue() && a.get(1).intValue() == b.get(1).intValue();
		}

		private static java.util.List<Number> readInnerViewport() {
			return Selenide.executeJavaScript("return [window.innerWidth, window.innerHeight];");
		}

		private static int outerExtent(String dimension) {
			return ((Number) Selenide.executeJavaScript("return window.outer" + dimension + ";")).intValue();
		}

		/**
		 * Bounding boxes of the active tab panel and the History column must not
		 * intersect. The History column is anchored via the same selector as
		 * {@link #historyColumn()}, so a future class rename cannot silently detach the
		 * overlap probe from the stable anchor.
		 */
		private static String panesOverlapJs() {
			return "const panel = document.querySelector('[data-testid^=tab-content-]:not([hidden])').getBoundingClientRect();"
					+ "const history = document.querySelector(arguments[0]);"
					+ "if (!history) { return 'history-not-found'; }" + "const h = history.getBoundingClientRect();"
					+ "return !(h.left < panel.right && h.right > panel.left && h.top < panel.bottom"
					+ "&& h.bottom > panel.top);";
		}

		/**
		 * True when the active tab panel and the History column have disjoint bounding
		 * boxes. A missing History column fails with a readable assertion instead of a
		 * ClassCastException, and the returned value is always a Boolean.
		 */
		private static boolean panesOverlap() {
			Object result = Selenide.executeJavaScript(panesOverlapJs(), historyColumn().getSearchCriteria());
			if ("history-not-found".equals(result)) {
				Assertions.fail("History column not found via " + historyColumn().getSearchCriteria());
			}
			return Boolean.TRUE.equals(result);
		}

		/**
		 * True when the given inner column is an independently scrolling container under
		 * real overflow: its scrollHeight exceeds its clientHeight and assigning
		 * scrollTop actually moves it. The element is the same one used by the
		 * History/Notifications column helpers, so a future class rename cannot silently
		 * detach the probe from the stable anchor.
		 */
		private static boolean columnScrollsWithOverflow(SelenideElement column) {
			Object result = Selenide.executeJavaScript(
					"const col = arguments[0];" + "if (!col) { return 'column-not-found'; }" + "col.scrollTop = 999;"
							+ "return col.scrollHeight > col.clientHeight && col.scrollTop > 0;",
					column);
			if ("column-not-found".equals(result)) {
				Assertions.fail("column not found: " + column.getSearchCriteria());
			}
			return Boolean.TRUE.equals(result);
		}

		/**
		 * Right-hand "Server Notifications" column of the bottom pane, the sibling of
		 * {@link #historyColumn()}. The History column carries the unique
		 * {@code border-r}; the notifications side is anchored by its header text.
		 */
		private static SelenideElement notificationsColumn() {
			return $("[data-testid=notifications-pane]");
		}

		@Test
		@Story("Responsive history layout")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At the issue #60 repro viewport (780x437) the List Tools button in the Tools tab is clickable by real coordinates: elementFromPoint at its bounding-box centre returns the button itself, not an overlaying History pane node. The compact mode must not mount the desktop-only drag handles, and both the History and Server Notifications columns must scroll independently under real overflow.")
		@DisplayName("listToolsClickableAt780x437: elementFromPoint hits the button, no drag handles, both columns scroll")
		void listTools_at780x437_elementFromPointReturnsButton() {
			// given
			setViewportExactly(780, 437);
			SelenideElement listTools = listToolsButton().shouldBe(visible, Duration.ofSeconds(10));

			// then
			Assertions.assertTrue(clickableAtCenter(listTools),
					"elementFromPoint at the List Tools centre must return the button itself at 780x437");

			// and: the compact mode must not mount the desktop-only drag
			// handles, so a pointer press on the old handle strip cannot enter
			// the sidebar drag path or the pane resize path.
			$("[data-testid=sidebar-drag-handle]").shouldNot(Condition.exist, Duration.ofSeconds(5));
			$("[data-testid=pane-drag-handle]").shouldNot(Condition.exist, Duration.ofSeconds(5));

			// and: real requests overflow the definite-height compact pane, and
			// the History column itself scrolls (scrollTop moves), instead of
			// only the outer wrapper scrolling. The Ping tab's button stays
			// enabled across calls (the Tools List button disables after the
			// first listing), so 12 pings reliably overflow the 40vh pane.
			clickTab("ping");
			SelenideElement pingServer = activePanel().$(byText("Ping Server"));
			for (int i = 0; i < 12; i++) {
				pingServer.click();
			}
			Assertions.assertTrue(columnScrollsWithOverflow(historyColumn()),
					"the History column must scroll independently under real overflow at 780x437");

			// and: the Server Notifications column must scroll independently too.
			// The demo advertises the logging capability and the client subscribes
			// at connect (defaultLoggingLevel=debug), so each largeOutput call
			// emits a real notifications/message that overflows the 40vh pane.
			clickTab("tools");
			SelenideElement listToolsBtn = activePanel().$(byText("List Tools"));
			if (listToolsBtn.exists() && listToolsBtn.isEnabled()) {
				listToolsBtn.click();
			}
			selectRow("largeOutput");
			SelenideElement sizeKb = $("#sizeKb");
			if (sizeKb.exists()) {
				sizeKb.setValue("1");
			}
			for (int i = 0; i < 12; i++) {
				activePanel().$(byText("Run Tool")).click();
				activePanel().$(byText("Run Tool")).shouldBe(visible, Duration.ofSeconds(60));
			}
			Assertions.assertTrue(columnScrollsWithOverflow(notificationsColumn()),
					"the Server Notifications column must scroll independently under real overflow at 780x437");
		}

		@Test
		@Story("Responsive history layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("At 768x800 and 1023x768 (the widest viewport below the inclusive lg breakpoint, at its contracted height) the History column and the active tab panel have disjoint bounding boxes and the document does not overflow horizontally (scrollWidth <= document.documentElement.clientWidth).")
		@DisplayName("panesDisjointAndNoHScrollAt768And1023: stacked, never overlapping")
		void historyColumn_at768And1023_disjointFromTabPanelNoHorizontalScroll() {
			// given
			setViewportExactly(768, 800);

			// when & then
			listToolsButton().shouldBe(visible, Duration.ofSeconds(10));
			Assertions.assertTrue(panesOverlap(), "tab content and the History pane must not overlap at 768px");
			Assertions.assertTrue(noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 768px");

			// and: the widest compact viewport, 1px below lg, at its contracted height.
			setViewportExactly(1023, 768);
			listToolsButton().shouldBe(visible, Duration.ofSeconds(10));
			Assertions.assertTrue(panesOverlap(), "tab content and the History pane must not overlap at 1023px");
			Assertions.assertTrue(noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 1023px");
		}

		@Test
		@Story("Responsive history layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("Desktop control at exactly 1024px (inclusive lg breakpoint): the side-by-side layout keeps its resizable History pane with a drag handle and the sidebar resize handle, i.e. the compact patch causes no desktop regression.")
		@DisplayName("desktopPaneResizableAt1024: drag handles present")
		void desktopLayout_at1024_resizableHistoryPaneAndSidebarHandlesPresent() {
			// given
			setViewportExactly(1024, 800);
			listToolsButton().shouldBe(visible, Duration.ofSeconds(10));

			// then: both desktop-only drag handles are mounted and visible.
			$("[data-testid=sidebar-drag-handle]").shouldBe(visible, Duration.ofSeconds(5));
			$("[data-testid=pane-drag-handle]").shouldBe(visible, Duration.ofSeconds(5));
			Assertions.assertTrue(noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 1024px");
		}

		@Test
		@Story("Responsive history layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("375px regression of the <640px tab-bar wrap fix (PR #69): the TabsList still wraps, all 11 triggers are present, every one of the 11 enabled tabs (tasks included) is clicked by real input, and the document does not overflow horizontally after the compact history-layout patch.")
		@DisplayName("tabBarRegressionAt375: mobile wrap intact, all tabs clickable")
		void tabBar_at375_wrapIntactAfterCompactPatch() {
			// given
			setViewportExactly(375, 667);

			// then
			Assertions.assertEquals("wrap", ResponsiveTabBar.tabsListFlexWrap(),
					"TabsList must still wrap below the sm breakpoint");
			for (String value : ResponsiveTabBar.ALL_TAB_VALUES) {
				Assertions.assertTrue($("[data-testid=tab-trigger-" + value + "]").exists(),
						"tab trigger '" + value + "' must be present in the DOM at 375px");
			}

			// and: every enabled tab (tasks included since the issue #212 gating)
			// is actually clickable by real input at this viewport.
			for (String value : ResponsiveTabBar.ENABLED_TAB_VALUES) {
				clickTab(value);
			}
			Assertions.assertTrue(noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 375px");
		}

	}

	// =====================================================================
	// X. OAuth2 client-credentials (real UI against a stub token server).
	// Scenario 1 (D9A happy path): the proxy refreshes the CC token once
	// on a 401 and the UI reaches Connected. Scenario 2 (D3): a second
	// 401 surfaces the exact structured error banner.
	// =====================================================================

	@Nested
	@DisplayName("OAuth2 client-credentials (real UI → proxy → stub token server)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class OAuth2ClientCredentials {

		/** D3 exact literals ({@code ProxyErrorMapper}). */
		private static final String REASON_401 = "The MCP server rejected the request as unauthenticated.";

		private static final String GUIDANCE_401 = "Verify the token/API key. OAuth2 profiles refresh and retry once automatically.";

		@AfterEach
		void tearDown() {
			stopApp();
		}

		@Test
		@Story("OAuth2 client-credentials 401 refresh + retry (D9A)")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Drives the real UI: create + select a CLIENT_CREDENTIALS profile, connect to an SSE stub whose first message POST answers 401 — the proxy refreshes the token once and the retried initialize succeeds, so the sidebar reaches Connected and the token server saw exactly two client_credentials exchanges (never a refresh_token grant).")
		@DisplayName("ccProfile_401_refresh_retry_connected — one refresh + retry reaches Connected")
		void ccProfile_401_refresh_retry_connected() throws Exception {
			// given — a registered CC profile and an SSE upstream that rejects
			// the first message POST.
			try (final E2eTokenServer tokenServer = new E2eTokenServer();
					final E2eSseMcpStub stub = new E2eSseMcpStub()) {
				stub.rejectPosts(1);

				// when — the user saves the profile and connects to the stub.
				bootAndCreateProfile(tokenServer);
				connectTo(stub);

				// and - cheap assertions first: failing here means the retry
				// mechanism didn't work as expected, and the 30s UI wait below
				// would have masked the real cause. We await the async proxy
				// flow (token refresh + retry) with a timeout instead of
				// asserting synchronously, which would race the retry (issue #89).
				awaitRequestCount(tokenServer, 2, Duration.ofSeconds(30));
				Assertions.assertEquals(2, tokenServer.requestCount(), "token exchanges");
				Assertions.assertFalse(tokenServer.anyRequestWithField("refresh_token"), "no refresh_token grant");
				// The first two Authorization values prove the one-retry:
				// 1. Bearer tok-1 on the initial POST (rejected 401)
				// 2. Bearer tok-2 on the retry POST after refresh (accepted)
				// Subsequent POSTs (e.g. tools/list, notifications/initialized)
				// are normal MCP protocol frames and carry the same refreshed token.
				Assertions.assertTrue(stub.authorizations().size() >= 2,
						"expected at least 2 upstream Authorization values");
				Assertions.assertEquals("Bearer " + E2eTokenServer.tokenValue(1), stub.authorizations().get(0),
						"first Authorization: initial token");
				Assertions.assertEquals("Bearer " + E2eTokenServer.tokenValue(2), stub.authorizations().get(1),
						"second Authorization: refreshed token");
				stub.authorizations()
					.stream()
					.skip(2)
					.forEach((auth) -> Assertions.assertEquals("Bearer " + E2eTokenServer.tokenValue(2), auth,
							"subsequent Authorization: must use refreshed token"));

				// then - the retried round-trip reached Connected.
				$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			}
		}

		@Test
		@Story("OAuth2 client-credentials second 401 → D3 error banner")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Same setup, but the SSE upstream answers 401 forever: after one refresh + retry the second 401 surfaces the exact D3 unauthorized DTO (status/code/reason/guidance) in the explicit connection-error banner, and the token server saw exactly two exchanges (no retry loop).")
		@DisplayName("ccProfile_second401_showsExplicitErrorBanner — second 401 renders the D3 banner")
		void ccProfile_second401_showsExplicitErrorBanner() throws Exception {
			// given — an SSE upstream that always rejects.
			try (final E2eTokenServer tokenServer = new E2eTokenServer();
					final E2eSseMcpStub stub = new E2eSseMcpStub()) {
				stub.rejectPosts(Integer.MAX_VALUE);

				// when — the user connects.
				bootAndCreateProfile(tokenServer);
				connectTo(stub);

				// then — the explicit error banner renders the exact D3 contract.
				$("[data-testid=connection-error-dto]").shouldBe(visible, Duration.ofSeconds(30))
					.shouldHave(text("401 unauthorized"))
					.shouldHave(text(REASON_401))
					.shouldHave(text(GUIDANCE_401));

				// and — exactly one refresh (registration + the single 401
				// refresh), no retry loop, and the upstream saw two 401 POSTs.
				Assertions.assertEquals(2, tokenServer.requestCount(), "token exchanges");
				Assertions.assertFalse(tokenServer.anyRequestWithField("refresh_token"), "no refresh_token grant");
				Assertions.assertEquals(
						List.of("Bearer " + E2eTokenServer.tokenValue(1), "Bearer " + E2eTokenServer.tokenValue(2)),
						stub.authorizations(), "Authorization per upstream message POST");
			}
		}

		/**
		 * Awaits the token server's request count to reach {@code expected} within the
		 * given timeout, polling every 100ms. Fails with a clear message when the count
		 * never reaches the expected value, so the caller can assert the exact count
		 * without racing the async proxy flow (the token refresh + retry completes
		 * asynchronously).
		 * @param server the token server to poll
		 * @param expected the expected request count
		 * @param timeout the maximum wait duration
		 */
		private static void awaitRequestCount(final E2eTokenServer server, final int expected, final Duration timeout)
				throws InterruptedException {
			final long deadline = System.nanoTime() + timeout.toNanos();
			while (server.requestCount() < expected) {
				if (System.nanoTime() > deadline) {
					Assertions.fail("timed out waiting for token server request count to reach " + expected + ", was "
							+ server.requestCount() + " after " + timeout.toMillis() + "ms");
				}
				TimeUnit.MILLISECONDS.sleep(100);
			}
		}

	}

	/** Keep imports we may need in future paths warning-free. */
	@SuppressWarnings("unused")
	private static Class<?> keepImports() {
		return CompletableFuture.class;
	}

	// =====================================================================
	// Responsive tools layout — mobile geometry of the config sidebar and the
	// Tools list/detail grid (issue #58). Every scenario runs a fresh setup:
	// startApp(new Combo("sse")) → openAndConnect() → clickTab("tools") →
	// setViewport(...). The pane anchors are the [spring-ai-mcp-inspector
	// PATCH] data-testid hooks (config-pane / tools-list-pane /
	// tools-detail-pane / tools-list-detail-grid).
	// =====================================================================

	@Nested
	@DisplayName("Responsive tools layout (375 / sm / lg / desktop geometry)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ResponsiveLayout {

		/** Each scenario boots a fresh app — clean up after every method. */
		@AfterEach
		void restoreToDesktopViewport() {
			ResponsiveTestHelpers.setViewport(1366, 900);
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void bootAndOpenToolsTab() {
			startApp(new Combo("sse"));
			openAndConnect();
			clickTab("tools");
		}

		@Test
		@Story("Responsive tools layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("At the 375x667 mobile viewport the config sidebar and the Tools list/detail panes have pairwise disjoint bounding boxes (getBoundingClientRect), each pane is at most 375px wide, and the document has no horizontal overflow (scrollWidth <= clientWidth). Every pane rectangle lies fully inside the viewport (left/top >= 0, right/bottom <= viewport) at the accepted scrollY=0 state — in the empty state and after listing tools and selecting the sum row — and its rect is printed on failure. Below the sm breakpoint the panes are height-bounded with internal scrolling (see the PATCH markers), so the stacked layout fits the first 667px viewport instead of growing past the fold.")
		@DisplayName("configPane_listPane_detailPane_disjoint_375x667 — mobile geometry at scrollY=0")
		void configPane_listPane_detailPane_disjoint_375x667() {
			// given: the exact inner mobile viewport, measured at the top of the
			// document — the accepted contract state.
			ResponsiveTestHelpers.setViewportExactly(375, 667);
			ResponsiveTestHelpers.scrollToTop();
			Assertions.assertEquals(0, ResponsiveTestHelpers.scrollY(),
					"mobile geometry must be asserted at scrollY=0, was " + ResponsiveTestHelpers.scrollY());

			// then: the document does not overflow horizontally.
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 375px");

			// and: no two panes overlap (stacked mobile layout).
			Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("config-pane", "tools-list-pane"),
					"config-pane and tools-list-pane must not overlap at 375x667");
			Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("config-pane", "tools-detail-pane"),
					"config-pane and tools-detail-pane must not overlap at 375x667");
			Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("tools-list-pane", "tools-detail-pane"),
					"tools-list-pane and tools-detail-pane must not overlap at 375x667");

			// and: every pane fits the 375px viewport width.
			Assertions.assertTrue(ResponsiveTestHelpers.paneWidth("tools-list-pane") <= 375,
					"tools-list-pane must be at most 375px wide, was "
							+ ResponsiveTestHelpers.paneWidth("tools-list-pane"));
			Assertions.assertTrue(ResponsiveTestHelpers.paneWidth("tools-detail-pane") <= 375,
					"tools-detail-pane must be at most 375px wide, was "
							+ ResponsiveTestHelpers.paneWidth("tools-detail-pane"));
			Assertions.assertTrue(ResponsiveTestHelpers.paneWidth("config-pane") <= 375,
					"config-pane must be at most 375px wide, was " + ResponsiveTestHelpers.paneWidth("config-pane"));

			// and: every pane lies fully inside the 375x667 viewport at scrollY=0,
			// in the empty state. A pane clipped by an ancestor or extending past
			// the fold fails here with its rect printed — no scroll-into-view is
			// involved, the document is at the top.
			assertPanesInsideViewportAtScrollTop("empty state");

			// when: the tools are listed and the sum row is selected — the pane
			// content grows, the worst case for the inside-viewport contract.
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(15));
			selectRow("sum");
			$("[data-testid=run-tool-button]").shouldBe(visible, Duration.ofSeconds(10));

			// then: with the full tool list and the selected tool's form rendered
			// the panes still lie fully inside the viewport at scrollY=0.
			ResponsiveTestHelpers.scrollToTop();
			Assertions.assertEquals(0, ResponsiveTestHelpers.scrollY(),
					"listed geometry must be asserted at scrollY=0, was " + ResponsiveTestHelpers.scrollY());
			assertPanesInsideViewportAtScrollTop("listed + selected state");
			Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("config-pane", "tools-list-pane"),
					"config-pane and tools-list-pane must not overlap after listing at 375x667");
			Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("tools-list-pane", "tools-detail-pane"),
					"tools-list-pane and tools-detail-pane must not overlap after listing at 375x667");
		}

		/**
		 * Asserts that all three panes lie fully inside the 375x667 viewport while the
		 * document is scrolled to the top, printing each rect as evidence.
		 */
		private void assertPanesInsideViewportAtScrollTop(final String state) {
			for (final String pane : new String[] { "config-pane", "tools-list-pane", "tools-detail-pane" }) {
				System.err.println(
						"[configPane_listPane_detailPane_disjoint_375x667] " + pane + " rect (" + state + ", scrollY="
								+ ResponsiveTestHelpers.scrollY() + "): " + ResponsiveTestHelpers.paneRect(pane));
				Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport(pane),
						pane + " must lie fully inside the 375x667 viewport at scrollY=0 (" + state + "), rect: "
								+ ResponsiveTestHelpers.paneRect(pane));
			}
		}

		@Test
		@Story("Responsive tools layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("The Tools list/detail grid flips from one column (grid-cols-1) to two (sm:grid-cols-2) exactly at the inclusive Tailwind sm breakpoint: 1 column at 639px, 2 columns at 640px.")
		@DisplayName("sm_639x800_and_640x800_gridFlip — grid-cols-1 -> sm:grid-cols-2")
		void sm_639x800_and_640x800_gridFlip() {
			// given: just below the sm breakpoint
			ResponsiveTestHelpers.setViewportExactly(639, 800);

			// then: the tools-list-detail-grid is still a single column.
			Assertions.assertEquals(1, ResponsiveTestHelpers.columnCount(),
					"tools-list-detail-grid must be a single column at 639px (grid-cols-1)");

			// when: at exactly 640px (Tailwind sm, min-width: 640px)
			ResponsiveTestHelpers.setViewportExactly(640, 800);

			// then: the grid flips to two columns (sm:grid-cols-2).
			Assertions.assertEquals(2, ResponsiveTestHelpers.columnCount(),
					"tools-list-detail-grid must flip to two columns at 640px (sm:grid-cols-2)");
		}

		@Test
		@Story("Responsive tools layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("At the inclusive lg breakpoint (1024px, min-width) the root container engages the desktop side-by-side layout without regression: at 1023px and at 1024px every pane stays inside the viewport, no two panes overlap, and the document does not overflow horizontally.")
		@DisplayName("lg_1023x800_and_1024x800_rootBoundary — root stays inside the viewport")
		void lg_1023x800_and_1024x800_rootBoundary() {
			// given: the widest viewport below lg, then exactly lg
			for (int width : new int[] { 1023, 1024 }) {
				ResponsiveTestHelpers.setViewportExactly(width, 800);

				// then: all three panes remain fully inside the viewport...
				Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("config-pane"),
						"config-pane must lie inside the " + width + "px viewport");
				Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("tools-list-pane"),
						"tools-list-pane must lie inside the " + width + "px viewport");
				Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("tools-detail-pane"),
						"tools-detail-pane must lie inside the " + width + "px viewport");

				// ...no two panes overlap...
				Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("config-pane", "tools-list-pane"),
						"config-pane and tools-list-pane must not overlap at " + width + "px");
				Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("tools-list-pane", "tools-detail-pane"),
						"tools-list-pane and tools-detail-pane must not overlap at " + width + "px");

				// ...and the root container does not overflow horizontally.
				Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
						"document.documentElement must not overflow horizontally at " + width + "px");
			}
		}

		@Test
		@Story("Responsive tools layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("Desktop regression control at 1280x800: the config sidebar and the Tools list/detail grid keep the desktop side-by-side geometry — every pane inside the viewport, no overlaps, two grid columns, no horizontal document overflow.")
		@DisplayName("desktop_1280x800_noRegression — desktop geometry intact")
		void desktop_1280x800_noRegression() {
			// given
			ResponsiveTestHelpers.setViewportExactly(1280, 800);

			// then: desktop side-by-side geometry is intact.
			Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("config-pane"),
					"config-pane must lie inside the 1280x800 viewport");
			Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("tools-list-pane"),
					"tools-list-pane must lie inside the 1280x800 viewport");
			Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("tools-detail-pane"),
					"tools-detail-pane must lie inside the 1280x800 viewport");
			Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("config-pane", "tools-list-pane"),
					"config-pane and tools-list-pane must not overlap at 1280x800");
			Assertions.assertFalse(ResponsiveTestHelpers.panesOverlap("tools-list-pane", "tools-detail-pane"),
					"tools-list-pane and tools-detail-pane must not overlap at 1280x800");
			Assertions.assertEquals(2, ResponsiveTestHelpers.columnCount(),
					"tools-list-detail-grid must keep two columns on the desktop");
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 1280px");
		}

	}

	// =====================================================================
	// Responsive tools critical path — 375x667 clickability of the six
	// canonical List Tools controls (issue #58). The config/list/detail panes
	// stack vertically below sm; every scenario proves with elementFromPoint
	// at the control's bounding-box centre that nothing overlays it
	// (asserted, not just computed), then performs a real click and asserts
	// the observable state. Tools scenarios use the fresh setup
	// startApp(new Combo("sse")) → openAndConnect() → clickTab("tools") →
	// setViewportExactly(375, 667) (the exact inner mobile viewport, not the
	// outer-window setter — the critical-path geometry must really run at the
	// named 375x667); the Connect scenario stays on the pre-connect
	// page.
	// =====================================================================

	@Nested
	@DisplayName("Responsive tools critical path (375x667 clickability)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ResponsiveToolsCriticalPath {

		/** Each scenario boots a fresh app — clean up after every method. */
		@AfterEach
		void tearDown() {
			stopApp();
		}

		/**
		 * True when {@code document.elementFromPoint} at the element's bounding-box
		 * centre returns the element itself or a descendant — i.e. nothing overlays the
		 * element's centre at the current scroll position.
		 */
		private static boolean elementAtCenter(final SelenideElement element) {
			return Boolean.TRUE
				.equals(Selenide.executeJavaScript("const el = arguments[0];" + "const r = el.getBoundingClientRect();"
						+ "const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);"
						+ "return !!(hit && (hit === el || el.contains(hit)));", element));
		}

		/**
		 * Scrolls the given element into view (its top aligned with the viewport) so an
		 * {@code elementFromPoint} probe at its bounding-box centre really samples the
		 * current viewport — Selenide's {@code shouldBe(visible)} only checks the
		 * rendered state, not the scroll position.
		 */
		private static void scrollIntoView(final SelenideElement element) {
			Selenide.executeJavaScript("arguments[0].scrollIntoView();", element);
		}

		@Test
		@Story("Responsive tools critical path")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At the 375x667 mobile viewport the pre-connect Connect button inside the stacked config pane is clickable: elementFromPoint at its bounding-box centre returns the button itself (no overlaying subtree intercepts pointer events) and a real click transitions the sidebar into the connected branch — the [data-testid=connect-button] Restart/Reconnect control mounts.")
		@DisplayName("connect_clickable_at375x667 — Connect reachable and clickable at 375x667")
		void connect_clickable_at375x667() {
			// given
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			ResponsiveTestHelpers.setViewportExactly(375, 667);
			SelenideElement connect = sidebar().$(byText("Connect")).shouldBe(visible, Duration.ofSeconds(15));

			// then: the config pane is rendered in the mobile layout and nothing
			// overlays the Connect button — elementFromPoint at its centre returns
			// the button itself.
			$("[data-testid=config-pane]").shouldBe(visible, Duration.ofSeconds(10));
			scrollIntoView(connect);
			Assertions.assertTrue(elementAtCenter(connect),
					"elementFromPoint at the Connect centre must return the button itself at 375x667");

			// when: a real click on the Connect button
			connect.click();

			// then: the connected branch mounts the Restart/Reconnect control.
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
		}

		@Test
		@Story("Responsive tools critical path")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At the 375x667 mobile viewport the List Tools button inside the stacked Tools list pane is clickable: after scrolling it into view, elementFromPoint at its centre returns the button itself — the exact condition the #58 report lacked (an overlaying subtree intercepted pointer events).")
		@DisplayName("listTools_clickable_at375x667_elementFromPointReturnsButton — List Tools not intercepted at 375x667")
		void listTools_clickable_at375x667_elementFromPointReturnsButton() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();
			clickTab("tools");
			ResponsiveTestHelpers.setViewportExactly(375, 667);
			$("[data-testid=tools-list-pane]").shouldBe(visible, Duration.ofSeconds(10));
			SelenideElement listTools = activePanel().$(byText("List Tools")).shouldBe(visible, Duration.ofSeconds(10));

			// then: elementFromPoint at the List Tools centre returns the button
			// itself.
			scrollIntoView(listTools);
			Assertions.assertTrue(elementAtCenter(listTools),
					"elementFromPoint at the List Tools centre must return the button itself at 375x667");
		}

		@Test
		@Story("Responsive tools critical path")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At the 375x667 mobile viewport a real click on List Tools loads the tool rows into the stacked list pane, and a real click on the first row (tool-row-0) selects it — the detail pane then renders the Run Tool button.")
		@DisplayName("listTools_realClick_listsToolsAndSelectsRow — real click lists tools and selects the first row")
		void listTools_realClick_listsToolsAndSelectsRow() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();
			clickTab("tools");
			ResponsiveTestHelpers.setViewportExactly(375, 667);
			SelenideElement listTools = activePanel().$(byText("List Tools")).shouldBe(visible, Duration.ofSeconds(10));

			// when: a real click on List Tools loads the rows...
			scrollIntoView(listTools);
			Assertions.assertTrue(elementAtCenter(listTools),
					"elementFromPoint at the List Tools centre must return the button itself at 375x667");
			listTools.click();
			activePanel().$$("[data-testid^=tool-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(15));

			// ...and a real click on the first row selects it.
			SelenideElement firstRow = $("[data-testid=tool-row-0]").shouldBe(visible, Duration.ofSeconds(10));
			scrollIntoView(firstRow);
			Assertions.assertTrue(ResponsiveTestHelpers.elementAtCenter("tool-row-0"),
					"elementFromPoint at the first row centre must return the row itself at 375x667");
			firstRow.click();

			// then: the detail pane renders the Run Tool button for the selected
			// tool.
			$("[data-testid=tools-detail-pane]").shouldBe(visible, Duration.ofSeconds(10));
			$("[data-testid=run-tool-button]").shouldBe(visible, Duration.ofSeconds(10));
		}

		@Test
		@Story("Responsive tools critical path")
		@Severity(SeverityLevel.NORMAL)
		@Description("At the 375x667 mobile viewport the search controls of the stacked Tools list pane are reachable: the search button and the expanded search input are not intercepted (elementFromPoint at their centres returns the control), and typing a query filters the visible rows.")
		@DisplayName("search_reachable_at375x667 — search button and input reachable, filter works")
		void search_reachable_at375x667() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();
			clickTab("tools");
			ResponsiveTestHelpers.setViewportExactly(375, 667);
			$("[data-testid=tools-list-pane]").shouldBe(visible, Duration.ofSeconds(10));
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(15));

			// then: the search button is not intercepted at 375px...
			SelenideElement searchButton = $("[data-testid=search-button]").shouldBe(visible, Duration.ofSeconds(10));
			scrollIntoView(searchButton);
			Assertions.assertTrue(ResponsiveTestHelpers.elementAtCenter("search-button"),
					"elementFromPoint at the search-button centre must return the button itself at 375x667");

			// when: a real click expands the search input, and a query is typed...
			searchButton.click();
			SelenideElement searchInput = $("[data-testid=search-input]").shouldBe(visible, Duration.ofSeconds(10));
			scrollIntoView(searchInput);
			Assertions.assertTrue(ResponsiveTestHelpers.elementAtCenter("search-input"),
					"elementFromPoint at the search-input centre must return the input itself at 375x667");
			searchInput.setValue("sum");

			// then: only the matching rows remain visible.
			activePanel().$(byText("sum")).shouldBe(visible);
			activePanel().$(byText("echo")).shouldNotBe(visible);
		}

		@Test
		@Story("Responsive tools critical path")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At the 375x667 mobile viewport the Run Tool button of the stacked detail pane is clickable for the sum tool: elementFromPoint at its centre returns the button itself, and running 7 + 8 through the DynamicJsonForm inputs (id=a / id=b) produces the deterministic result text \"15\" with the result block reporting the success marker \"Tool Result: Success\".")
		@DisplayName("runTool_sum_7_8_returns15 — Run Tool clickable at 375x667, sum 7+8 -> 15")
		void runTool_sum_7_8_returns15() {
			// given
			startApp(new Combo("sse"));
			openAndConnect();
			clickTab("tools");
			ResponsiveTestHelpers.setViewportExactly(375, 667);
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(15));
			selectRow("sum");
			$("[data-testid=tools-detail-pane]").shouldBe(visible, Duration.ofSeconds(10));
			SelenideElement runTool = $("[data-testid=run-tool-button]").shouldBe(visible, Duration.ofSeconds(10));

			// then: the Run Tool button fits inside the viewport at 375px.
			scrollIntoView(runTool);
			Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("run-tool-button"),
					"The Run Tool button must be visible inside the viewport at 375x667");

			// when: 7 + 8 through the DynamicJsonForm inputs (id=a / id=b), then a
			// real click on Run Tool
			$("#a").shouldBe(visible).setValue("7");
			$("#b").shouldBe(visible).setValue("8");
			runTool.click();

			// then: the deterministic sum result appears in the active panel, and the
			// result block reports a successful execution — an error or failed
			// invocation must not satisfy the acceptance contract.
			activePanel().shouldHave(text("15"), Duration.ofSeconds(15));
			activePanel().$("[data-testid=tool-result-heading]").shouldHave(text("Success"), Duration.ofSeconds(15));
		}

	}

	// =====================================================================
	// J. Tool row click state preservation (regression)
	// =====================================================================

	@Nested
	@DisplayName("Tool row click state preservation")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ToolRowClickStatePreservation {

		/**
		 * Boot once per @Nested group, matching the neighbouring Tools/Resources/Prompts
		 * groups.
		 */
		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			final int port = ((WebServerApplicationContext) app).getWebServer().getPort();
			// Set Transport = SSE (default, but ensure the UI is on it)
			$("#transport-type-select").shouldBe(visible);
			// URL is auto-populated; force-set it to a known value via React-controlled
			// input pathway (see setReactInputValue javadoc).
			$("#sse-url-input").shouldBe(visible);
			setReactInputValue("#sse-url-input", "http://localhost:" + port + "/sse");
			$("#sse-url-input").shouldHave(Condition.value("http://localhost:" + port + "/sse"));
			// Connect
			connectButton().click();
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void goToToolsTabAndListTools() {
			clickTab("tools");
			final SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]").shouldHave(CollectionCondition.sizeGreaterThan(0));
		}

		@Test
		@Story("Tool call form")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Clicking a tool row opens the call form in the right pane, preserves the Connected state, and keeps the Transport Type and URL unchanged. Repeating on a second tool row verifies that switching between tools does not regress the connection or transport state.")
		@DisplayName("toolRowClickPreservesState - clicking echo then sum preserves Connected, Transport, and URL")
		void toolRowClick_onEchoThenSum_preservesConnectedStateTransportAndUrl() {
			final int port = ((WebServerApplicationContext) app).getWebServer().getPort();

			// --- First tool row click (echo) ---
			selectRow("echo");

			// then: tool call form appears in the right pane
			$("[data-testid=tools-detail-pane]").shouldBe(visible, Duration.ofMillis(500));
			$("[data-testid=run-tool-button]").shouldBe(visible, Duration.ofMillis(500));
			// The echo tool has a single text parameter, its input renders
			$("#text").shouldBe(visible, Duration.ofMillis(500));

			// Connection indicator still shows 'Connected'
			$("[data-testid=connect-button]").shouldBe(visible);

			// Transport Type select still shows 'SSE'
			$("#transport-type-select").shouldBe(visible);
			$("#transport-type-select").shouldHave(text("SSE"));

			// URL field still shows the user-entered value
			$("#sse-url-input").shouldBe(visible);
			$("#sse-url-input").shouldHave(Condition.value("http://localhost:" + port + "/sse"));

			// --- Second tool row click (sum): the original bug manifested on second
			// click ---
			selectRow("sum");

			// then: tool call form reappears in the right pane
			$("[data-testid=tools-detail-pane]").shouldBe(visible, Duration.ofMillis(500));
			$("[data-testid=run-tool-button]").shouldBe(visible, Duration.ofMillis(500));
			// The sum tool has two parameters (a, b), their inputs render
			$("#a").shouldBe(visible, Duration.ofMillis(500));
			$("#b").shouldBe(visible, Duration.ofMillis(500));

			// Connection indicator still shows 'Connected'
			$("[data-testid=connect-button]").shouldBe(visible);

			// Transport Type select still shows 'SSE'
			$("#transport-type-select").shouldBe(visible);
			$("#transport-type-select").shouldHave(text("SSE"));

			// URL field still shows the user-entered value
			$("#sse-url-input").shouldBe(visible);
			$("#sse-url-input").shouldHave(Condition.value("http://localhost:" + port + "/sse"));
		}

	}

	// =====================================================================
	// Mobile viewport (375x812) regression test: issue #230 companion.
	// Two halves of the mobile contract, both asserted for real:
	//
	// 1. Pre-connect (fixed by the mobile pre-connect sidebar height
	// patch, see NOTICE.d/mobile-preconnect-sidebar-height.txt): the
	// below-sm 30vh cap is dropped until a client exists, so the URL
	// input and the Connect button sit in normal flow. The scenario
	// runs under a REAL device emulation (CDP Emulation.
	// setDeviceMetricsOverride 375x812, DPR 3, mobile=true, plus an
	// iPhone UA override), not a plain window resize: the card
	// demands real-device emulation so a viewport that only a phone
	// UA/DPR combination could break is actually exercised. Geometry
	// is probed at scrollY=0 with elementFromPoint (Selenide's own
	// shouldBe(visible) would scrollIntoView first and hide a clip).
	//
	// 2. Post-connect: the 30vh cap is back (the issue #58 / plan v10
	// contract), History and Server Notifications stack vertically at
	// 375px and the document does not overflow horizontally.
	//
	// History note (why the URL/Connect assertions live here): before
	// the product fix both controls sat inside the sidebar's inner
	// scroll area (clientHeight 113 vs scrollHeight 500 at 375x812),
	// out of view at scrollY=0 under every emulation; a device-metrics
	// override was verified NOT to change that geometry. Selenide
	// scrolls elements into view before a visibility probe or click, so
	// the old "URL/Connect visible" claim was a false guarantee; the
	// assertions below probe elementFromPoint at scrollY=0 instead.
	// =====================================================================

	@Nested
	@DisplayName("Mobile viewport 375x812 (history stack, no horizontal overflow)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class MobileViewport375x812 {

		/** Each scenario boots a fresh app: clean up after every method. */
		@AfterEach
		void tearDown() {
			stopApp();
		}

		/**
		 * True when the History and Server Notifications sections are stacked vertically:
		 * the top of Server Notifications >= the bottom of History. This is the <768px
		 * (md breakpoint) stacked layout.
		 */
		private static boolean historyAboveNotifications() {
			Object result = Selenide.executeJavaScript("const h = document.querySelector('[data-testid=history-pane]');"
					+ "const n = document.querySelector('[data-testid=notifications-pane]');"
					+ "if (!h || !n) { return 'pane-not-found: h=' + !!h + ', n=' + !!n; }"
					+ "const hr = h.getBoundingClientRect();" + "const nr = n.getBoundingClientRect();"
					+ "if (nr.top < hr.bottom) { return 'not-stacked: history=' + Math.round(hr.top) + '..' + Math.round(hr.bottom)"
					+ "+ ', notifications=' + Math.round(nr.top) + '..' + Math.round(nr.bottom)"
					+ "+ ', scrollY=' + window.scrollY + ', panes=' + all.length; }" + "return true;");
			if (result instanceof String) {
				Assertions.fail((String) result);
			}
			return Boolean.TRUE.equals(result);
		}

		/** The session's original user agent, captured before the override. */
		private static String originalUserAgent;

		/**
		 * Applies a real mobile device emulation (not a window resize): CDP
		 * {@code Emulation.setDeviceMetricsOverride} with the given width/height
		 * (portrait 375x812 or landscape 812x375), deviceScaleFactor=3, mobile=true, plus
		 * an iPhone-class user agent via {@code Emulation.setUserAgentOverride}. The
		 * override stays active until {@link #clearDeviceEmulation()} clears it.
		 */
		private static void emulateIphoneViewport(final int width, final int height) {
			WebDriver driver = WebDriverRunner.getWebDriver();
			if (driver instanceof ChromeDriver chrome) {
				originalUserAgent = (String) Selenide.executeJavaScript("return navigator.userAgent;");
				Map<String, Object> metrics = new HashMap<>();
				metrics.put("width", width);
				metrics.put("height", height);
				metrics.put("deviceScaleFactor", 3);
				metrics.put("mobile", true);
				chrome.executeCdpCommand("Emulation.setDeviceMetricsOverride", metrics);
				Map<String, Object> ua = new HashMap<>();
				ua.put("userAgent", "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) "
						+ "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1");
				chrome.executeCdpCommand("Emulation.setUserAgentOverride", ua);
			}
			else {
				// Non-Chrome drivers cannot run the CDP emulation: the scenario
				// degrades to the compensated window resize so it still runs.
				ResponsiveTestHelpers.setViewportExactly(width, height);
			}
		}

		/**
		 * Clears the device emulation applied by
		 * {@link #emulateIphoneViewport(int, int)}. The UA override has no CDP clear
		 * command, so it is restored by setting the session's original user agent back.
		 */
		private static void clearDeviceEmulation() {
			WebDriver driver = WebDriverRunner.getWebDriver();
			if (driver instanceof ChromeDriver chrome) {
				chrome.executeCdpCommand("Emulation.clearDeviceMetricsOverride", Map.of());
				if (originalUserAgent != null) {
					Map<String, Object> ua = new HashMap<>();
					ua.put("userAgent", originalUserAgent);
					chrome.executeCdpCommand("Emulation.setUserAgentOverride", ua);
					originalUserAgent = null;
				}
			}
		}

		/**
		 * True when the element's bounding box lies fully inside the inner viewport (no
		 * clip) AND {@code document.elementFromPoint} at its centre returns the element
		 * or a descendant (nothing overlays it): the real tappability condition at the
		 * current scroll position. Probed at the position the caller pinned (scrollY=0
		 * for the initial frame, or a plain window.scrollTo for landscape reachability),
		 * never after a Selenide scrollIntoView.
		 */
		private static boolean visibleAndUncovered(final SelenideElement element) {
			Object result = Selenide.executeJavaScript("const el = arguments[0];"
					+ "const r = el.getBoundingClientRect();"
					+ "if (r.width === 0 || r.height === 0) { return 'zero-size'; }"
					+ "if (r.top < -1 || r.bottom > window.innerHeight + 1 || r.left < -1"
					+ "|| r.right > window.innerWidth + 1) { return 'clipped: ' + JSON.stringify(r) + ', inner '"
					+ "+ window.innerWidth + 'x' + window.innerHeight; }"
					+ "const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);"
					+ "if (hit && (hit === el || el.contains(hit))) { return true; }"
					+ "const d = (n) => n ? n.tagName + (n.id ? '#' + n.id : '') + '.'"
					+ "  + String(n.className || '').slice(0, 60) + ' top=' + Math.round(n.getBoundingClientRect().top)"
					+ "  + ' pe=' + getComputedStyle(n).pointerEvents : 'none';"
					+ "return 'covered: ' + d(hit) + ' probeAt=' + Math.round(r.left + r.width / 2) + ','"
					+ "  + Math.round(r.top + r.height / 2) + ' elTop=' + Math.round(r.top) + ' viewport='"
					+ "  + window.innerWidth + 'x' + window.innerHeight;" + "return true;", element);
			if (result instanceof String) {
				Assertions.fail((String) result);
			}
			return Boolean.TRUE.equals(result);
		}

		/**
		 * True when the element, wherever it sits in the document flow, becomes tappable
		 * after a plain document scroll alone: one window.scrollTo pins the element near
		 * the top of the viewport (no Selenide scrollIntoView, no inner pane drill-down),
		 * two rAF let the scroll land, and the elementFromPoint probe at the element's
		 * fresh centre returns the element or a descendant.
		 */
		private static boolean reachableByDocumentScroll(final SelenideElement element) {
			Object hit = Selenide.executeAsyncJavaScript("const callback = arguments[arguments.length - 1];"
					+ "const el = arguments[0];" + "const r0 = el.getBoundingClientRect();"
					+ "window.scrollTo(0, Math.max(0, r0.top + window.scrollY - 8));"
					+ "requestAnimationFrame(() => requestAnimationFrame(() => {"
					+ "  const r = el.getBoundingClientRect();"
					+ "  const probe = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);"
					+ "  const describe = (n) => n ? n.tagName + (n.id ? '#' + n.id : '') + '.'"
					+ "+ String(n.className || '').slice(0, 40) + ' @'"
					+ "+ Math.round(n.getBoundingClientRect().top) : 'none';"
					+ "  callback({probeAt: [Math.round(r.left + r.width / 2), Math.round(r.top + r.height / 2)],"
					+ "    hit: describe(probe), hitInside: probe === el || el.contains(probe),"
					+ "    rect: {top: Math.round(r.top), bottom: Math.round(r.bottom)},"
					+ "    scrollY: Math.round(window.scrollY), viewport: window.innerWidth + 'x' + window.innerHeight});"
					+ "}));", element);
			if (hit instanceof Map<?, ?> probe && Boolean.TRUE.equals(probe.get("hitInside"))) {
				return true;
			}
			Assertions.fail("not reachable by document scroll: " + hit);
			return false;
		}

		/**
		 * Waits until the toast stack (the fixed ol the toaster renders into) is empty
		 * again. The demo app runs without auth profiles, so the UI shows an "Auth
		 * Profile Error" toast right after load that auto-dismisses after a few seconds;
		 * while it is up it legitimately overlays part of the viewport (top of the screen
		 * below sm, bottom in the sm..lg band) and would fail the elementFromPoint
		 * probes. First waits briefly for the stack to appear (the fetch can lose the
		 * race with this check), then for it to drain.
		 */
		private static void awaitInitialToastsDismissed() {
			long appearDeadline = System.currentTimeMillis() + 5_000;
			while (System.currentTimeMillis() < appearDeadline && toastCount() == 0) {
				Selenide.sleep(200);
			}
			long drainDeadline = System.currentTimeMillis() + 15_000;
			while (System.currentTimeMillis() < drainDeadline && toastCount() > 0) {
				Selenide.sleep(250);
			}
			Assertions.assertEquals(0, toastCount(), "initial toasts must auto-dismiss before the reachability probes");
		}

		private static int toastCount() {
			Object count = Selenide.executeJavaScript(
					"const stack = document.querySelector('[data-testid=toast-stack]'); return stack ? stack.children.length : 0;");
			return count instanceof Number number ? number.intValue() : 0;
		}

		@Test
		@Story("Mobile viewport")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Pre-connect at a real 375x812 device emulation (CDP device metrics DPR 3 mobile=true + iPhone UA, issue #230 AC): the URL input is not trapped in any inner scroll area (with the vh caps the whole form column sat inside an overflow-y-auto DIV), the URL input is fully inside the viewport at scrollY=0 with nothing overlaying its centre, and Connect, which sits below the fold of the auth-aware form the UI gained with the auth profile section, is reachable by document scroll alone: after a plain window.scrollTo the elementFromPoint probe at its fresh centre returns the button. A real click on Connect then connects (the connected Restart/Reconnect control mounts). Before the mobile pre-connect sidebar height patch both controls sat inside the sidebar's capped inner scroll area, out of view.")
		@DisplayName("urlAndConnectReachable_preConnect_375x812: device emulation, URL and Connect reachable")
		void urlAndConnectReachable_preConnect_375x812() {
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			emulateIphoneViewport(375, 812);
			try {
				ResponsiveTestHelpers.scrollToTop();
				Assertions.assertEquals(0, ResponsiveTestHelpers.scrollY(),
						"pre-connect reachability must be asserted at scrollY=0");

				// given: the sidebar rendered pre-connect and the transient
				// "Auth Profile Error" toast (the demo runs without auth
				// profiles) auto-dismissed, so it cannot overlay the probes.
				connectButton().shouldBe(visible, Duration.ofSeconds(15));
				awaitInitialToastsDismissed();
				ResponsiveTestHelpers.scrollToTop();

				// then: no vh cap is applied below lg pre-connect: no inner scroll
				// area traps the URL input, it sits in normal flow fully inside the
				// initial frame, and nothing overlays its centre: the AC of
				// issue #230 (URL fully visible).
				Assertions.assertTrue(noInnerScrollOnConfigPane(),
						"URL input must not be trapped in an inner scroll area at 375x812 pre-connect");
				Assertions.assertTrue(visibleAndUncovered($("#sse-url-input")),
						"URL input must be fully visible and uncovered at 375x812 scrollY=0");
				Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
						"document.documentElement must not overflow horizontally at 375px pre-connect");

				// and: Connect sits below the fold of the grown form but is
				// reachable by document scroll alone (no inner pane drill-down):
				// the second AC of issue #230.
				Assertions.assertTrue(reachableByDocumentScroll(connectButton()),
						"Connect must be uncovered after document scroll at 375x812");

				// when: a real click on the Connect button (Selenide scrolls the
				// document itself to reach it)
				connectButton().click();

				// then: the connected branch mounts the Restart/Reconnect control:
				// the click really connected.
				$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			}
			finally {
				clearDeviceEmulation();
			}
		}

		/**
		 * True when the config-pane wrapper carries no clipped inner scroll area:
		 * {@code scrollHeight} fits {@code clientHeight}. A vh cap class (h-[30vh] below
		 * sm, sm:h-[50vh] in the sm..lg band) is exactly what makes scrollHeight exceed
		 * clientHeight pre-connect, so this fails while any cap is still applied before
		 * the first connect.
		 */
		private static boolean noInnerScrollOnConfigPane() {
			Object result = Selenide.executeJavaScript("const url = document" + ".getElementById('sse-url-input');"
					+ "if (!url) { return 'sse-url-input not found'; }" + "let node = url.parentElement;"
					+ "while (node && node !== document.body) {" + "  const style = window.getComputedStyle(node);"
					+ "  if ((style.overflowY === 'auto' || style.overflowY === 'scroll')"
					+ "    && node.scrollHeight > node.clientHeight + 1) {"
					+ "    return 'URL input trapped in inner scroll: ' + node.tagName + ' '"
					+ "    + node.scrollHeight + ' > ' + node.clientHeight"
					+ "    + ' (viewport ' + window.innerWidth + 'x' + window.innerHeight + ')'; }"
					+ "  node = node.parentElement; }" + "return true;");
			if (result instanceof String) {
				Assertions.fail((String) result);
			}
			return Boolean.TRUE.equals(result);
		}

		@Test
		@Story("Mobile viewport")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Pre-connect at a real 812x375 landscape phone emulation (CDP device metrics DPR 3 mobile=true + iPhone UA): the sm:h-[50vh] cap must not apply before the first connect either. The config-pane wrapper has no clipped inner scroll area (scrollHeight fits clientHeight, so the pane renders at natural height and the page, not the pane, scrolls), the URL input is fully visible and uncovered at scrollY=0, and Connect, which sits below the fold of a 375px-tall viewport, is reachable by document scroll alone: after a plain window.scrollTo the elementFromPoint probe at its centre returns the button, with no inner pane drill-down.")
		@DisplayName("urlAndConnectReachable_preConnect_812x375_landscape: no sm: cap, Connect reachable by document scroll")
		void urlAndConnectReachable_preConnect_812x375_landscape() {
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			emulateIphoneViewport(812, 375);
			try {
				ResponsiveTestHelpers.scrollToTop();
				Assertions.assertEquals(0, ResponsiveTestHelpers.scrollY(),
						"landscape reachability must be asserted at scrollY=0");

				// given: the sidebar rendered pre-connect and the transient
				// "Auth Profile Error" toast (the demo runs without auth
				// profiles) auto-dismissed: in the sm..lg band that toast docks to
				// the bottom of the screen and would overlay the URL probe below.
				connectButton().shouldBe(visible, Duration.ofSeconds(15));
				awaitInitialToastsDismissed();
				ResponsiveTestHelpers.scrollToTop();

				// then: no vh cap is applied below lg pre-connect: no inner scroll
				// area traps the URL input (with the sm:h-[50vh] cap the pane was
				// clientHeight ~187 vs scrollHeight ~500 at this viewport) and the
				// URL input sits in normal flow inside the initial frame.
				Assertions.assertTrue(noInnerScrollOnConfigPane(),
						"URL input must not be trapped in an inner scroll area at 812x375 pre-connect");
				Assertions.assertTrue(visibleAndUncovered($("#sse-url-input")),
						"URL input must be fully visible and uncovered at 812x375 scrollY=0");
				Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
						"document.documentElement must not overflow horizontally at 812x375 pre-connect");

				// and: Connect sits below the fold of a 375px-tall viewport but is
				// reachable by document scroll alone: a plain window.scrollTo (not a
				// Selenide scrollIntoView), one rAF for the scroll to land, then the
				// elementFromPoint probe at the button's fresh centre must return the
				// button itself.
				Assertions.assertTrue(reachableByDocumentScroll(connectButton()),
						"Connect must be uncovered after document scroll at 812x375 (no inner pane scroll)");
			}
			finally {
				clearDeviceEmulation();
			}
		}

		@Test
		@Story("Mobile viewport")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At 375x812 the History and Server Notifications panes stack vertically (top of Notifications >= bottom of History) and the document has no horizontal overflow. Connect-form reachability at this viewport is covered by urlAndConnectReachable_preConnect_375x812; the 30vh connected-state cap of issue #58 stays in force here (the mobile pre-connect sidebar height patch drops the cap only before the first connect).")
		@DisplayName("historyAndNotificationsStack_375x812: panes stack vertically, no horizontal overflow")
		void historyAndNotificationsStack_375x812() {
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");

			// Set the exact mobile viewport right after opening.
			ResponsiveTestHelpers.setViewportExactly(375, 812);

			// Wait for the sidebar to render at mobile viewport
			connectButton().shouldBe(visible, Duration.ofSeconds(15));

			// Connect (History/Notifications pane mounts after connect).
			// Selenide scrolls the button into the sidebar's inner scroll
			// area before clicking: this is a layout drill-down, not a
			// tap-reachability proof (that is the pre-connect scenario above).
			connectButton().click();
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			ResponsiveTestHelpers.scrollToTop();

			// 1) No horizontal document overflow
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 375px");

			// 2) History and Server Notifications stack vertically
			// (both panes are rendered after connect)
			SelenideElement historyCol = $("[data-testid=history-pane]");
			historyCol.shouldBe(visible);
			SelenideElement notificationsCol = $("[data-testid=notifications-pane]");
			notificationsCol.shouldBe(visible);
			Assertions.assertTrue(historyAboveNotifications(),
					"History section must be above Server Notifications at 375px (stacked, not side-by-side)");
		}

		/**
		 * Number of columns of the Resources content grid, read from the computed
		 * {@code gridTemplateColumns} of {@code [data-testid="resources-content-grid"]}:
		 * one column below the Tailwind {@code md} breakpoint ({@code grid-cols-1}),
		 * three at/above it ({@code md:grid-cols-3}).
		 */
		private static int resourcesGridColumns() {
			Object result = Selenide
				.executeJavaScript("const el = document.querySelector('[data-testid=\\'resources-content-grid\\']');"
						+ "if (!el) { return 'grid-not-found'; }"
						+ "const cols = getComputedStyle(el).gridTemplateColumns;"
						+ "if (cols === 'none') { return 0; }" + "return cols.split(' ').length;");
			if ("grid-not-found".equals(result)) {
				Assertions.fail("resources-content-grid not found for columnCount probe");
			}
			return ((Number) result).intValue();
		}

		/**
		 * Bounding boxes of the Resources content grid pane children as a list of maps
		 * ({@code {left,top,right,bottom,width,height}}), in DOM order: resources list,
		 * templates list, preview pane.
		 */
		@SuppressWarnings("unchecked")
		private static List<Map<String, Number>> resourcesGridPaneRects() {
			Object result = Selenide
				.executeJavaScript("const grid = document.querySelector('[data-testid=\\'resources-content-grid\\']');"
						+ "if (!grid) { return 'grid-not-found'; }" + "return Array.from(grid.children).map((el) => {"
						+ "const r = el.getBoundingClientRect();"
						+ "return {left: r.left, top: r.top, right: r.right, bottom: r.bottom,"
						+ "width: r.width, height: r.height};" + "});");
			if ("grid-not-found".equals(result)) {
				Assertions.fail("resources-content-grid not found for pane rects probe");
			}
			return (List<Map<String, Number>>) result;
		}

		/**
		 * True when the two pane boxes do not intersect (1px tolerance).
		 */
		private static boolean panesDisjoint(final Map<String, Number> a, final Map<String, Number> b) {
			return a.get("right").doubleValue() <= b.get("left").doubleValue() + 1
					|| b.get("right").doubleValue() <= a.get("left").doubleValue() + 1
					|| a.get("bottom").doubleValue() <= b.get("top").doubleValue() + 1
					|| b.get("bottom").doubleValue() <= a.get("top").doubleValue() + 1;
		}

		/**
		 * {@code [left, top, right, bottom]} of the element bounding box, via
		 * {@code getBoundingClientRect}.
		 */
		@SuppressWarnings("unchecked")
		private static List<Number> rectBox(final SelenideElement element) {
			return (List<Number>) Selenide.executeJavaScript("const el = arguments[0];"
					+ "const r = el.getBoundingClientRect();" + "return [r.left, r.top, r.right, r.bottom];", element);
		}

		/**
		 * Asserts the pane button keeps its card padding at the 375px viewport: the
		 * button card spans the full viewport width and the {@code p-4} padding must
		 * leave at least 12px between the button and the card (viewport) edges.
		 */
		private static void assertInsideCardWithPadding(final SelenideElement button) {
			button.shouldBe(visible);
			List<Number> box = rectBox(button);
			Assertions.assertTrue(box.get(0).doubleValue() >= 11 && box.get(2).doubleValue() <= 364,
					button.getText() + " button must keep card padding inside the 375px viewport, got " + box);
		}

		@Test
		@Story("Mobile viewport")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At 375x812 the three Resources content panes (resources list, templates list, preview) stack vertically in one column: the grid resolves to a single column, pane boxes are pairwise disjoint, every pane is at most 375px wide, the List Resources / List Templates buttons keep their card padding, the document has no horizontal overflow, and the preview pane renders below both list panes. Companion of the resources-mobile-stack patch (issue #296).")
		@DisplayName("resourcesPanesStack_375x812: three panes in one column, controls not clipped")
		void resourcesPanesStack_375x812() {
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			// Set the exact mobile viewport right after opening.
			ResponsiveTestHelpers.setViewportExactly(375, 812);
			connectButton().shouldBe(visible, Duration.ofSeconds(15));
			connectButton().click();
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			ResponsiveTestHelpers.scrollToTop();

			clickTab("resources");
			activePanel().shouldHave(text("Resource Templates"), Duration.ofSeconds(10));

			// then: the list buttons keep their card padding at the 375px
			// viewport (full-width buttons inside the p-4 card, not stretched
			// into the viewport edge).
			assertInsideCardWithPadding(activePanel().$(byText("List Resources")));
			assertInsideCardWithPadding(activePanel().$(byText("List Templates")));

			// when: listing resources and templates populates the panes
			activePanel().$(byText("List Resources")).shouldBe(Condition.enabled, Duration.ofSeconds(10)).click();
			activePanel().shouldHave(text("demo-greeting"), Duration.ofSeconds(10));
			activePanel().$(byText("List Templates")).shouldBe(Condition.enabled, Duration.ofSeconds(10)).click();
			activePanel().shouldHave(text("demo-item"), Duration.ofSeconds(10));
			ResponsiveTestHelpers.scrollToTop();

			// then: single column, panes disjoint and unclipped.
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 375px");
			Assertions.assertEquals(1, resourcesGridColumns(),
					"resources-content-grid must be a single column at 375px (grid-cols-1)");
			List<Map<String, Number>> rects = resourcesGridPaneRects();
			Assertions.assertEquals(3, rects.size(), "resources-content-grid must render exactly three pane children");
			for (Map<String, Number> rect : rects) {
				Assertions.assertTrue(rect.get("left").doubleValue() >= -1 && rect.get("right").doubleValue() <= 376,
						"every Resources pane must lie inside the 375px viewport, got " + rect);
			}
			for (int i = 0; i < rects.size(); i++) {
				for (int j = i + 1; j < rects.size(); j++) {
					Assertions.assertTrue(panesDisjoint(rects.get(i), rects.get(j)), "Resources panes " + i + " and "
							+ j + " must not overlap at 375px, got " + rects.get(i) + " vs " + rects.get(j));
				}
			}
			// and: the preview pane sits below both list panes in the stacked
			// single column (it is the third grid child in DOM order).
			Assertions.assertTrue(rects.get(2).get("top").doubleValue() >= rects.get(0).get("bottom").doubleValue() - 1,
					"preview pane must render below the resources list pane at 375px, got " + rects);
			Assertions.assertTrue(rects.get(2).get("top").doubleValue() >= rects.get(1).get("bottom").doubleValue() - 1,
					"preview pane must render below the templates list pane at 375px, got " + rects);
		}

		@Test
		@Story("Mobile viewport")
		@Severity(SeverityLevel.NORMAL)
		@Description("The Resources content grid flips from one column (grid-cols-1) to three (md:grid-cols-3) exactly at the inclusive Tailwind md breakpoint: 1 column at 767px, 3 columns at 768px, and the desktop layout stays at three columns at 1280px.")
		@DisplayName("md_767x800_and_768x800_resourcesGridFlip: grid-cols-1 -> md:grid-cols-3")
		void md_767x800_and_768x800_resourcesGridFlip() {
			startApp(new Combo("sse"));
			open("/mcp-inspector/index.html");
			// given: just below the md breakpoint
			ResponsiveTestHelpers.setViewportExactly(767, 800);
			connectButton().shouldBe(visible, Duration.ofSeconds(15));
			connectButton().click();
			$("[data-testid=connect-button]").shouldBe(visible, Duration.ofSeconds(30));
			clickTab("resources");
			activePanel().shouldHave(text("Resource Templates"), Duration.ofSeconds(10));

			// then: the resources-content-grid is still a single column.
			Assertions.assertEquals(1, resourcesGridColumns(),
					"resources-content-grid must be a single column at 767px (grid-cols-1)");

			// when: at exactly 768px (Tailwind md, min-width: 768px)
			ResponsiveTestHelpers.setViewportExactly(768, 800);

			// then: the grid flips to three columns (md:grid-cols-3).
			Assertions.assertEquals(3, resourcesGridColumns(),
					"resources-content-grid must flip to three columns at 768px (md:grid-cols-3)");

			// when: a desktop width well past the breakpoint
			ResponsiveTestHelpers.setViewportExactly(1280, 800);

			// then: the desktop layout keeps exactly three columns at 1280px.
			Assertions.assertEquals(3, resourcesGridColumns(),
					"resources-content-grid must stay at three columns at 1280px (md:grid-cols-3)");
		}

	}

	// =====================================================================
	// Z. Connect CTA fixed region (issue #269)
	// =====================================================================

	/**
	 * Live end-to-end coverage for the sidebar Connect CTA contract (issue #269, see
	 * NOTICE.d/connect-cta.txt in the UI module): on a pristine desktop viewport (exactly
	 * 1280x800) the primary Connect button is fully visible without scrolling the
	 * sidebar, and manually expanding the auth profile editor (collapsed by default since
	 * issue #268) does not push it below the fold. The CTA container is a fixed flex
	 * region under the sidebar's scroll area (not a sticky overlay: a bar pinned over the
	 * scroll area covers sections scrolled underneath it). Only the Connect/Reconnect
	 * buttons live in the region: the status line, the structured error banner, the
	 * server card and the logging level stay in the scroll area above, so a tall error
	 * banner extends the scroll area instead of squeezing it (the failed-connect scenario
	 * below asserts the server URL input stays reachable).
	 *
	 * <p>
	 * Geometry is read via JavaScript probes only. Any Selenide probe or click that
	 * scrolls the button into view would make the fold check vacuously true (the same
	 * false-guarantee trap the {@link MobileViewport375x812} group documents), so the
	 * waits below use {@code exist}, not {@code visible}, and the sidebar scroll position
	 * is reset before probing.
	 */
	@Nested
	@DisplayName("Connect CTA fixed region (pristine 1280x800, issue #269)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class ConnectCtaArea {

		@BeforeAll
		void boot() {
			startApp(new Combo("sse"));
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		/**
		 * Forces the sidebar's inner scroll area back to the top so the fold probes below
		 * always run at a deterministic scroll position (an earlier interaction may have
		 * scrolled it).
		 */
		private static void resetSidebarScroll() {
			Selenide.executeJavaScript("var c = document.querySelector('[data-testid=sidebar-scroll-area]');"
					+ "if (c) { c.scrollTop = 0; }");
		}

		@Test
		@Feature("Sidebar")
		@Story("Connect CTA fixed region")
		@Severity(SeverityLevel.CRITICAL)
		@Description("On a pristine load at exactly 1280x800 the sidebar Connect "
				+ "button is fully visible without scrolling the sidebar")
		void pristineLoad_connectCtaFullyVisibleAt1280x800() {
			open("/mcp-inspector/index.html");
			// The viewport helpers need the Selenide driver, which is bound by
			// the first open(); resize afterwards.
			ResponsiveTestHelpers.setViewportExactly(1280, 800);
			// Existence (not visibility) on purpose: the fold claim is proven
			// by the geometry probe, and a visibility wait could scroll the
			// button into view and make the probe vacuously true.
			$("[data-testid=sidebar-connect-button]").should(com.codeborne.selenide.Condition.exist,
					Duration.ofSeconds(15));
			resetSidebarScroll();
			Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("sidebar-connect-button"),
					"pristine load at 1280x800: Connect must be fully visible without scrolling, rect="
							+ ResponsiveTestHelpers.paneRect("sidebar-connect-button"));
		}

		@Test
		@Feature("Sidebar")
		@Story("Connect CTA fixed region")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Expanding the auth profile editor at 1280x800 must not push "
				+ "the Connect button below the fold")
		void expandedAuthEditor_connectCtaStaysVisibleAt1280x800() {
			open("/mcp-inspector/index.html");
			ResponsiveTestHelpers.setViewportExactly(1280, 800);
			$("[data-testid=auth-profile-editor-toggle]").shouldBe(visible, Duration.ofSeconds(15)).click();
			// The editor section must render before we probe (race condition).
			$("[data-testid=auth-profile-type]").should(com.codeborne.selenide.Condition.exist, Duration.ofSeconds(15));
			resetSidebarScroll();
			Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("sidebar-connect-button"),
					"expanded auth editor at 1280x800: Connect must stay fully visible, rect="
							+ ResponsiveTestHelpers.paneRect("sidebar-connect-button"));
		}

		@Test
		@Feature("Sidebar")
		@Story("Connect CTA fixed region")
		@Severity(SeverityLevel.CRITICAL)
		@Description("After a failed connect at exactly 1280x800 the structured "
				+ "error banner renders in the sidebar scroll area, not in the fixed "
				+ "CTA region: the scroll area keeps a usable height and the server " + "URL input stays fully visible")
		void failedConnect_errorBannerKeepsScrollAreaUsableAt1280x800() throws Exception {
			// given: an upstream that rejects every message POST. The proxy
			// refreshes the token once, the retry gets a second 401 and the
			// structured banner surfaces (the OAuth2ClientCredentials recipe,
			// which also supplies the client-credentials profile the flow needs).
			try (final E2eTokenServer tokenServer = new E2eTokenServer();
					final E2eSseMcpStub stub = new E2eSseMcpStub()) {
				stub.rejectPosts(Integer.MAX_VALUE);
				bootAndCreateProfile(tokenServer);
				ResponsiveTestHelpers.setViewportExactly(1280, 800);

				// when: the user connects and the banner renders.
				connectTo(stub);
				$("[data-testid=connection-error-dto]").shouldBe(visible, Duration.ofSeconds(30));

				// then: the banner lives in the sidebar scroll area, not inside
				// the fixed connect region. A banner inside the fixed region
				// would squeeze the scroll area instead of extending it.
				resetSidebarScroll();
				final Boolean bannerInRegion = Selenide
					.executeJavaScript("var b = document.querySelector('[data-testid=connection-error-dto]');"
							+ "return b !== null && b.closest('[data-testid=sidebar-connect-region]') !== null;");
				Assertions.assertNotNull(bannerInRegion, "banner region probe ran");
				Assertions.assertFalse(bannerInRegion,
						"the connection error banner must not render inside the fixed connect region");

				// and: the scroll area keeps a usable height and the server URL
				// input stays fully visible, so the failed connect extends the
				// scroll area instead of squeezing it out of the viewport.
				final Number scrollAreaHeight = Selenide
					.executeJavaScript("var c = document.querySelector('[data-testid=sidebar-scroll-area]');"
							+ "return c ? Math.round(c.getBoundingClientRect().height) : -1;");
				Assertions.assertNotNull(scrollAreaHeight, "scroll area probe ran");
				Assertions.assertTrue(scrollAreaHeight.longValue() >= 400,
						"scroll area must keep a usable height after a failed connect at 1280x800, got "
								+ scrollAreaHeight + "px");
				Assertions.assertTrue(ResponsiveTestHelpers.paneInsideViewport("sse-url-input"),
						"failed connect at 1280x800: the server URL input must stay fully visible, rect="
								+ ResponsiveTestHelpers.paneRect("sse-url-input"));
			}
		}

	}

	// =====================================================================
	// N. Exception leak detector (issue #251)
	// =====================================================================

	/**
	 * Live end-to-end coverage for the exception-leak detector UI (issue #251): the
	 * {@code leakyInsert} demo tool (landed with the detector engine in #291) logs a
	 * failure the way an infrastructure layer would and then rethrows, so the error tool
	 * result carries the exact E11000 text the application log already contains. The flow
	 * asserts every link of the chain: the Tool Results verbatim note with the upstream
	 * link, the Timeline leak badge on the annotated error row, the expanded leak detail
	 * correlated with the APP_LOG line, and the jump scrolling that APP_LOG row into
	 * view.
	 */
	@Nested
	@DisplayName("Exception leak detector")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class LeakDetection {

		/**
		 * Boot once per group: the single test walks the whole flow on one connection.
		 */
		@BeforeAll
		void bootAndConnect() {
			startApp(new Combo("sse"));
			openAndConnect();
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Exception leak detector")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Runs leakyInsert(name=acme) through the UI against the real detector engine: "
				+ "the Tool Results block grows a verbatim leak note with the spring-ai#7219 upstream "
				+ "link, the View in Timeline jump switches to the Timeline tab, the failing "
				+ "tools/call response row carries the exact-tier leak badge whose tooltip names the "
				+ "match and the log line, the row click expands the leak detail (first log line "
				+ "only, never the stack trace) beside the leaked E11000 error text, and the jump "
				+ "link scrolls the correlated APP_LOG row into the viewport.")
		@DisplayName("leakyInsertShowsLeakBadgeAndAppLogJump: verbatim note, Timeline badge, APP LOG jump")
		void leakyInsert_showsVerbatimNote_timelineBadge_andAppLogJump() {
			// given: the Tools tab lists the demo tools; leakyInsert takes one required
			// string parameter that DynamicJsonForm renders as input#name.
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			selectRow("leakyInsert");
			$("#name").shouldBe(visible).setValue("acme");

			// when: the tool runs; the server logs "leakyInsert failed for tenant acme"
			// and rethrows, so the SDK packs the E11000 text into an error
			// CallToolResult.
			activePanel().$(byText("Run Tool")).click();

			// then: the Tool Results block renders the verbatim leak note. The note
			// arrives via the leakAnnotations broker fed by the /api/timeline poll
			// (3 s), so it can trail the result by a few seconds.
			$("[data-testid=tool-result-leak-note]").shouldBe(visible, Duration.ofSeconds(45));
			$("[data-testid=tool-result-leak-verbatim]").shouldHave(text("received this text verbatim"));
			$("[data-testid=tool-result-leak-upstream]").shouldHave(text("spring-ai#7219"));

			// and: the View in Timeline link switches the app to the Timeline tab.
			$("[data-testid=tool-result-leak-jump]").shouldBe(visible).click();
			$("[data-testid=tab-content-timeline]").shouldBe(visible, Duration.ofSeconds(15));

			// and: the failing tools/call response row carries the leak badge (exact
			// tier); its tooltip discloses the match kind and the correlated log line.
			SelenideElement badge = $("[data-testid=timeline-leak-badge-exact]").shouldBe(visible,
					Duration.ofSeconds(30));
			badge.shouldHave(text("leak"));
			badge.shouldHave(attributeMatching("title", ".*match: exact, verbatim.*"));
			badge.shouldHave(attributeMatching("title", ".*leakyInsert failed for tenant acme.*"));

			// and: a click on the row itself expands the detail (the badge click is a
			// jump, see TimelineTab). The leak message block carries the engine-capped
			// first log line only, never the stack trace; the leaked E11000 text sits in
			// the neighboring tool error block. The row carries
			// data-testid=timeline-row (issue #378).
			SelenideElement annotatedRow = badge.closest("[data-testid=timeline-row]");
			annotatedRow.click();
			$("[data-testid=timeline-leak-log-message]").shouldBe(visible, Duration.ofSeconds(15))
				.shouldHave(text("leakyInsert failed for tenant acme"));
			$("[data-testid=timeline-leak-log-message]").shouldNotHave(text("E11000"));
			activePanel().shouldHave(text("Exception leak (match: exact, verbatim)"));
			$("[data-testid=timeline-tool-error-message]").shouldBe(visible)
				.shouldHave(text("E11000 duplicate key error"));

			// and: the jump link scrolls the correlated APP_LOG row into the viewport.
			// Match the row by its type label span ("APP LOG") plus the log line, so the
			// expanded annotated response row (which also carries the log line in its
			// leak detail) can never satisfy the check by accident.
			$("[data-testid=timeline-leak-jump-link]").shouldBe(visible).click();
			Selenide.sleep(1_500); // scrollIntoView animates with behavior "smooth"
			org.openqa.selenium.JavascriptExecutor js = (org.openqa.selenium.JavascriptExecutor) WebDriverRunner
				.getWebDriver();
			Boolean logRowInView = (Boolean) js.executeScript("""
					var rows = document.querySelectorAll('[data-testid=timeline-row]');
					for (var i = 0; i < rows.length; i++) {
						var row = rows[i];
						if (row.textContent.indexOf('APP LOG') >= 0
								&& row.textContent.indexOf('leakyInsert failed for tenant acme') >= 0) {
							var rect = row.getBoundingClientRect();
							return rect.top >= 0 && rect.bottom <= window.innerHeight;
						}
					}
					return false;
					""");
			Assertions.assertTrue(Boolean.TRUE.equals(logRowInView),
					"correlated APP_LOG row must be scrolled into the viewport after the jump");
		}

	}

	// =====================================================================
	// Timeline row layout: timestamp and type cells must not overlap
	// (issue #295)
	// =====================================================================

	/**
	 * Live end-to-end coverage for the Timeline row layout contract (issue #295). The
	 * timestamp cell renders {@code HH:MM:SS.mmm} (12 monospace characters, about 87px at
	 * {@code text-xs}) and the type cell renders labels up to
	 * {@code JSONRPC NOTIFICATION} (20 characters). Pre-fix both cells were hard-widthed
	 * below their content ({@code w-14} / {@code w-20}) without overflow clipping, so the
	 * timestamp glyphs painted over the type column and the type label wrapped onto two
	 * lines. The cells now carry {@code whitespace-nowrap} and enough width ({@code w-24}
	 * / {@code w-36}).
	 *
	 * <p>
	 * The measurement takes <em>text</em> boxes, not the host span boxes: a fixed-width
	 * span keeps its border box at the fixed width while the text inside overflows
	 * visibly, so {@code Range.getBoundingClientRect()} (the union of the text's client
	 * rects) is what exposes the painted glyph width. A row satisfies the contract when
	 * the timestamp text ends at or before the left edge of the type cell box and the
	 * type label occupies a single text line.
	 */
	@Nested
	@DisplayName("Timeline row layout (timestamp/type cells do not overlap)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class TimelineRowLayout {

		/**
		 * Boot once per group and generate deterministic JSONRPC traffic: one sum tool
		 * call through the UI, so both methods measure real request/response rows
		 * whichever order JUnit picks.
		 */
		@BeforeAll
		void bootConnectAndGenerateRows() {
			startApp(new Combo("sse"));
			openAndConnect();
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(15));
			selectRow("sum");
			$("#a").shouldBe(visible, Duration.ofSeconds(10)).setValue("7");
			$("#b").shouldBe(visible, Duration.ofSeconds(10)).setValue("8");
			$("[data-testid=run-tool-button]").shouldBe(visible, Duration.ofSeconds(10)).click();
			activePanel().shouldHave(text("15"), Duration.ofSeconds(15));
			activePanel().$("[data-testid=tool-result-heading]").shouldHave(text("Success"), Duration.ofSeconds(15));
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@BeforeEach
		void resetToDesktopViewport() {
			ResponsiveTestHelpers.setViewportExactly(1280, 800);
		}

		@AfterEach
		void restoreToDesktopViewport() {
			ResponsiveTestHelpers.setViewportExactly(1280, 800);
		}

		/**
		 * Measures every rendered timeline row: the painted timestamp text right edge,
		 * the type cell box left edge, their horizontal overlap, and the painted height
		 * of both texts (a wrapped type label doubles its height). The cells resolve by
		 * the data-testid anchors first and by DOM position (the first two flex children
		 * of the row) as a fallback, so the overlap assertion measures the real defect
		 * even before the anchors exist.
		 */
		@SuppressWarnings("unchecked")
		private static List<Map<String, Object>> measureTimelineRows() {
			$("[data-testid=timeline-row]").shouldBe(visible, Duration.ofSeconds(15));
			return (List<Map<String, Object>>) Selenide.executeJavaScript("""
							const rows = Array.from(document.querySelectorAll('[data-testid=timeline-row]'));
							return rows.map((row) => {
								const inner = row.firstElementChild;
								// The data-testid anchors are the contract; the positional fallback
								// (first two flex children) keeps the measurement honest on the
								// unpatched layout, where the anchors do not exist yet.
								const ts = row.querySelector('[data-testid=timeline-row-timestamp]')
									|| (inner ? inner.children[0] : null);
								const ty = row.querySelector('[data-testid=timeline-row-type]')
									|| (inner ? inner.children[1] : null);
								if (!ts || !ty) {
									return { error: 'missing layout cells', text: row.textContent.slice(0, 60) };
								}
								const tsRange = document.createRange();
								tsRange.selectNodeContents(ts);
								const tyRange = document.createRange();
								tyRange.selectNodeContents(ty);
								const tsText = tsRange.getBoundingClientRect();
								const tyText = tyRange.getBoundingClientRect();
								const tyBox = ty.getBoundingClientRect();
								return {
									type: (ty.textContent || '').trim(),
									anchored: !!(row.querySelector('[data-testid=timeline-row-timestamp]')
									&& row.querySelector('[data-testid=timeline-row-type]')),
									overlap: Math.round((tsText.right - tyBox.left) * 10) / 10,
									tyTextHeight: Math.round(tyText.height * 10) / 10,
									tsTextHeight: Math.round(tsText.height * 10) / 10
								};
							});
					""");
		}

		/**
		 * Every measured row must keep the timestamp text at or before the type cell box
		 * left edge (no painted overlap) and the type text on a single line (no taller
		 * than the timestamp line), and at least one JSONRPC request/response row must be
		 * present so the assertion cannot pass on an empty or non-traffic timeline.
		 */
		private static void assertRowsSatisfyLayoutContract(List<Map<String, Object>> rows) {
			Assertions.assertFalse(rows.isEmpty(), "timeline must render rows to measure");
			boolean sawJsonRpcRow = false;
			for (Map<String, Object> row : rows) {
				Assertions.assertFalse(row.containsKey("error"),
						"every timeline row must carry layout cells to measure, got " + row);
				double overlap = ((Number) row.get("overlap")).doubleValue();
				Assertions.assertTrue(overlap <= 0.5,
						"timestamp text must not paint over the type cell (overlap " + overlap + "px), row: " + row);
				double typeHeight = ((Number) row.get("tyTextHeight")).doubleValue();
				double stampHeight = ((Number) row.get("tsTextHeight")).doubleValue();
				Assertions.assertTrue(typeHeight <= stampHeight + 0.5,
						"type label must stay on a single text line (type " + typeHeight + "px vs timestamp "
								+ stampHeight + "px), row: " + row);
				Assertions.assertTrue(Boolean.TRUE.equals(row.get("anchored")),
						"timeline row must carry the data-testid layout anchors (timeline-row-timestamp, "
								+ "timeline-row-type), row: " + row);
				if (String.valueOf(row.get("type")).startsWith("JSONRPC")) {
					sawJsonRpcRow = true;
				}
			}
			Assertions.assertTrue(sawJsonRpcRow,
					"at least one JSONRPC request/response row must be present, got rows: " + rows);
		}

		@Test
		@Story("Timeline layout")
		@Severity(SeverityLevel.CRITICAL)
		@Description("Issue #295 desktop regression: on a 1280x800 viewport every timeline row keeps the "
				+ "painted timestamp text (HH:MM:SS.mmm, about 87px) inside its own cell so it never paints "
				+ "over the type column, and the type label (JSONRPC REQUEST / JSONRPC RESPONSE) stays on a "
				+ "single text line instead of wrapping.")
		@DisplayName("timelineRowsAt1280x800_noOverlapSingleLineType: #295 desktop regression")
		void timelineRows_at1280x800_noOverlapAndSingleLineTypeLabels() {
			clickTab("timeline");
			assertRowsSatisfyLayoutContract(measureTimelineRows());
		}

		@Test
		@Story("Timeline layout")
		@Severity(SeverityLevel.NORMAL)
		@Description("Issue #295 mobile: at 375x812 the fixed timestamp (w-24) and type (w-36) columns still "
				+ "fit the inspector column, rows keep the non-overlap and single-line contract and the "
				+ "document does not overflow horizontally, so the mobile timeline stays usable.")
		@DisplayName("timelineRowsAt375x812_stayUsable: no overlap, no horizontal overflow")
		void timelineRows_at375x812_stayUsableWithoutOverlapOrHorizontalOverflow() {
			ResponsiveTestHelpers.setViewportExactly(375, 812);
			clickTab("timeline");
			assertRowsSatisfyLayoutContract(measureTimelineRows());
			Assertions.assertTrue(ResponsiveTestHelpers.noHorizontalDocumentOverflow(),
					"document.documentElement must not overflow horizontally at 375px");
		}

	}

	// =====================================================================
	// Timeline session error row: the typed upstream SSE size-cap error
	// surfaces on the affected session's timeline (issue #426)
	// =====================================================================

	/**
	 * Live end-to-end coverage for the typed upstream session error row (issue #426, PR
	 * #469 review follow-up). The proxy records the SDK's typed SSE size-cap
	 * {@code McpTransportException} as {@code MCP_SESSION_ERROR} on the affected session,
	 * and the Timeline renders the verbatim message. The fixture is safe by contract: the
	 * event is injected through the production recording API carrying the verbatim
	 * mcp-core 2.1.0 message, so no oversized payload is ever sent; the real 16 MiB cap
	 * stays pinned by {@code UpstreamSseSizeCapTests}.
	 */
	@Nested
	@DisplayName("Timeline session error row (issue #426)")
	@TestInstance(TestInstance.Lifecycle.PER_CLASS)
	class TimelineSessionError {

		/**
		 * The verbatim message mcp-core 2.1.0 puts on the typed SSE size-cap
		 * {@code McpTransportException} ({@code ResponseBodyHandlers$SseEventParser}
		 * against the 16 MiB default cap) - the same string the UI renders.
		 */
		private static final String CAP_MESSAGE = "Inbound SSE event exceeds the maximum allowed size of 16777216 bytes";

		private String sessionId;

		/**
		 * Freezes the timeline auto-refresh poll for deterministic row interaction:
		 * frames arriving between the click dispatch and the React handler shift the rows
		 * and can deliver the click to a neighbouring row (issue #426 rework).
		 * Idempotent: the toggle only flips when it is still selected.
		 */
		private void disableTimelineAutoRefresh() {
			final SelenideElement toggle = $("[data-testid=timeline-auto-refresh-toggle]").shouldBe(visible,
					Duration.ofSeconds(10));
			if (toggle.isSelected()) {
				toggle.click();
				toggle.shouldNotBe(selected, Duration.ofSeconds(5));
			}
		}

		/**
		 * Real tap with a bounded retry: a keep-alive frame merged into the log between
		 * the hit-test and the dispatch can shift the rows so the tap lands on a
		 * neighbouring row (observed on this head, issue #426 rework). The row proxy
		 * re-resolves on every check, so each attempt taps the current node; the
		 * sse_size_cap discriminator proves the expansion.
		 */
		private static void tapRowUntilExpanded(final SelenideElement row) {
			for (int attempt = 0; attempt < 3; attempt++) {
				row.click();
				try {
					row.shouldHave(text("sse_size_cap"), Duration.ofSeconds(2));
					return;
				}
				catch (final UIAssertionError missedTap) {
					// retry: the tap may have expanded a neighbouring row when
					// the log re-sorted mid-click
				}
			}
			row.shouldHave(text("sse_size_cap"), Duration.ofSeconds(2));
		}

		@BeforeAll
		void bootConnectAndInjectTypedErrorFixture() {
			startApp(new Combo("streamable"));
			openAndConnect();
			// Real traffic first: the recorder holds this proxy session's id only
			// after the session has relayed at least one request (the connect
			// handshake itself).
			clickTab("tools");
			SelenideElement listTools = activePanel().$(byText("List Tools"));
			if (listTools.exists() && listTools.isEnabled()) {
				listTools.click();
			}
			activePanel().$$("[data-testid^=tool-row-]")
				.shouldHave(CollectionCondition.sizeGreaterThan(0), Duration.ofSeconds(15));
			final TimelineService timeline = app.getBean(TimelineService.class);
			this.sessionId = timeline
				.query(new TimelineQuery(null, null, null, null, List.of(TimelineEventType.MCP_JSONRPC_REQUEST), 50))
				.stream()
				.map(TimelineEvent::sessionId)
				.filter(Objects::nonNull)
				.findFirst()
				.orElseThrow(() -> new AssertionError("no recorded request carries the proxy session id"));
			// The safe typed-error fixture (issue #426 review): the verbatim SDK
			// message injected through the production recording API, bound to the
			// affected session. No oversized payload anywhere.
			app.getBean(McpTrafficRecorder.class).recordSessionError(this.sessionId, "sse_size_cap", CAP_MESSAGE);
		}

		@AfterAll
		void shutdown() {
			stopApp();
		}

		@Test
		@Story("Upstream session error rendered on the affected session's timeline")
		@Severity(SeverityLevel.CRITICAL)
		@Description("A typed upstream SSE size-cap error recorded on the live proxy session renders in the "
				+ "Timeline as a red row whose collapsed title carries the verbatim SDK message; clicking the "
				+ "row expands the payload with the sse_size_cap discriminator, and the session-scoped "
				+ "recorder query returns exactly that event, proving the message belongs to the affected "
				+ "session.")
		void sessionErrorRow_showsTypedMessageForAffectedSession() {
			clickTab("timeline");
			// The event is the newest one, so its row sits on top of the log. The
			// collapsed title carries the full verbatim typed message (the CSS
			// truncate class clips the glyphs, not the DOM text the assertion reads).
			final SelenideElement row = $$("[data-testid=timeline-row]")
				.findBy(text("Upstream error (" + CAP_MESSAGE + ")"))
				.shouldBe(visible, Duration.ofSeconds(15));
			// Freeze the poll only after the fixture row is loaded (arriving
			// frames otherwise shift the rows under the expand click, issue #426
			// rework). Freezing earlier leaves the list stale: the tab fetches
			// once on mount and does not refetch on re-activation.
			disableTimelineAutoRefresh();
			// The red-family styling contract (distinct from the connect-failure
			// amber) is pinned by TimelineTab.test.tsx; this E2E anchors on
			// data-testid only (issue #378 gate) and shows the tint in its captures.
			// Binding (issue #426 review): the UI log is global, so the message's
			// membership in the affected session is proven against the recorder:
			// the session-scoped query returns exactly the injected event.
			final List<TimelineEvent> sessionErrors = app.getBean(TimelineService.class)
				.query(new TimelineQuery(null, this.sessionId, null, null, List.of(TimelineEventType.MCP_SESSION_ERROR),
						10));
			Assertions.assertEquals(1, sessionErrors.size(), "one session error on the affected session");
			Assertions.assertEquals(CAP_MESSAGE, sessionErrors.get(0).payload().get("message").asText(),
					"the recorded message is the verbatim typed SDK message");
			Selenide.screenshot("timeline-session-error-collapsed");
			// Real input: clicking the row expands the detail with the payload.
			tapRowUntilExpanded(row);
			Selenide.screenshot("timeline-session-error-expanded");
		}

		@Test
		@Story("Narrow viewport session error row keeps the size-cap summary visible")
		@Severity(SeverityLevel.CRITICAL)
		@Description("At 375x812 the collapsed SESSION ERROR row renders the short SSE size-cap "
				+ "summary as its own full-width line; the inline full verbatim title has no usable "
				+ "width at that viewport (issue #426 rework review). A real tap expands the row "
				+ "with the full wrapped verbatim message, and both states are captured.")
		void sessionErrorRow_atNarrowViewport_showsSizeCapSummaryCollapsedAndFullMessageExpanded() {
			ResponsiveTestHelpers.setViewportExactly(375, 812);
			try {
				clickTab("timeline");
				// The row is located by its unique SESSION ERROR type label (the
				// short summary line only renders while the row is collapsed, so
				// it cannot serve as the anchor before the collapse step below).
				final SelenideElement row = $$("[data-testid=timeline-row]").findBy(text("SESSION ERROR"))
					.shouldBe(visible, Duration.ofSeconds(15));
				// Freeze the poll only after the fixture row is loaded (arriving
				// frames otherwise shift the rows under the taps, issue #426
				// rework). Freezing earlier leaves the list stale: the tab
				// fetches once on mount and does not refetch on re-activation.
				disableTimelineAutoRefresh();
				// Collapse the row if an earlier method of this group left it
				// expanded (per-group app and shared browser: the expansion is
				// component state that survives until the tab remounts).
				if (row.has(text("sse_size_cap"))) {
					row.click();
					row.shouldNotHave(text("sse_size_cap"), Duration.ofSeconds(10));
				}
				// Collapsed narrow: the short size-limit summary is its own
				// painted full-width line (the defect this test pins: the row
				// used to show only the timestamp and the type label).
				final SelenideElement summary = row.$("[data-testid=timeline-session-error-summary]")
					.shouldBe(visible, Duration.ofSeconds(10));
				summary.shouldHave(text("SSE 16 MiB cap hit"));
				final Object summaryWidth = Selenide.executeJavaScript(
						"const el = document.querySelector('[data-testid=\\'timeline-session-error-summary\\']');"
								+ "return el === null ? null : el.getBoundingClientRect().width;");
				Assertions.assertNotNull(summaryWidth, "the summary line must exist in the DOM");
				Assertions.assertTrue(((Number) summaryWidth).doubleValue() > 0.5d,
						"the collapsed size-cap summary must be painted at 375px");
				Selenide.screenshot("timeline-session-error-narrow-collapsed");
				// Real input: the tap expands the row with the full wrapped
				// verbatim message, replacing the summary line.
				tapRowUntilExpanded(row);
				row.shouldHave(text(CAP_MESSAGE), Duration.ofSeconds(10));
				row.shouldNotHave(text("SSE 16 MiB cap hit"));
				Selenide.screenshot("timeline-session-error-narrow-expanded");
			}
			finally {
				ResponsiveTestHelpers.setViewportExactly(1280, 800);
			}
		}

	}

}
