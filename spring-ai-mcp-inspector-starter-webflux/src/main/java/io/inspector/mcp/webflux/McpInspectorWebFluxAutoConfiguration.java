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

package io.inspector.mcp.webflux;

import java.util.List;

import io.modelcontextprotocol.spec.McpServerTransportProviderBase;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.reactive.config.CorsRegistry;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import tools.jackson.databind.json.JsonMapper;

import io.inspector.mcp.core.auth.AuthProfilePrefillProvider;
import io.inspector.mcp.core.auth.AuthProfileProperties;
import io.inspector.mcp.core.auth.AuthProfileStore;
import io.inspector.mcp.core.auth.InspectorAuthTokenProvider;
import io.inspector.mcp.core.auth.OAuth2AuthCodeTokenExchanger;
import io.inspector.mcp.core.auth.OAuth2ClientCredentialsTokenManager;
import io.inspector.mcp.core.auth.OwnerTokenCodec;
import io.inspector.mcp.core.auth.TokenEvictor;
import io.inspector.mcp.core.bootstrap.BootstrapHtmlRenderer;
import io.inspector.mcp.core.bootstrap.InspectorBootstrapAssembler;
import io.inspector.mcp.core.bootstrap.InspectorBootstrapCustomizer;
import io.inspector.mcp.core.client.ExternalStdioClientFactory;
import io.inspector.mcp.core.client.LoopbackMcpClientFactory;
import io.inspector.mcp.core.config.McpInspectorProperties;
import io.inspector.mcp.core.oauth.InspectorOAuthClient;
import io.inspector.mcp.core.proxy.McpProxy;
import io.inspector.mcp.core.proxy.ProxySessionRegistry;
import io.inspector.mcp.core.proxy.ProxyTransportFactory;
import io.inspector.mcp.core.proxy.ProxyUpstreamProber;
import io.inspector.mcp.core.shutdown.McpServerTransportDrain;
import io.inspector.mcp.core.task.TaskService;
import io.inspector.mcp.core.timeline.ClientConnectionRegistry;
import io.inspector.mcp.core.timeline.ExceptionLeakDetector;
import io.inspector.mcp.core.timeline.McpTrafficRecorder;
import io.inspector.mcp.core.timeline.TimelineService;
import io.inspector.mcp.core.transport.TransportDetector;
import io.inspector.mcp.webflux.auth.AuthProfileHandler;
import io.inspector.mcp.webflux.auth.ReactiveSessionOwnerResolver;
import io.inspector.mcp.webflux.filter.InspectorAuthWebFilter;
import io.inspector.mcp.webflux.proxy.ProxyAuthWebFilter;
import io.inspector.mcp.webflux.proxy.ProxyHandler;
import io.inspector.mcp.webflux.proxy.SandboxProxyHandler;
import io.inspector.mcp.webflux.router.ClientConnectionsHandler;
import io.inspector.mcp.webflux.router.InspectorHandler;
import io.inspector.mcp.webflux.router.InspectorRouterConfig;
import io.inspector.mcp.webflux.router.KeepAliveEventRegistry;
import io.inspector.mcp.webflux.router.TimelineHandler;

/**
 * Reactive (WebFlux) auto-configuration for the Spring AI MCP Inspector.
 *
 * <p>
 * Activated when the host application is a reactive Spring Boot web app and
 * {@code spring.ai.mcp.inspector.enabled} is unset or {@code true}. Registers:
 *
 * <ul>
 * <li>{@link TransportDetector}, {@link LoopbackMcpClientFactory},
 * {@link ExternalStdioClientFactory}, {@link InspectorAuthTokenProvider} — core
 * beans.</li>
 * <li>{@link InspectorHandler} — reactive HTTP handler facade for the inspector API.</li>
 * <li>{@link InspectorRouterConfig} — functional endpoint registrations.</li>
 * <li>{@link InspectorAuthWebFilter} — reactive bearer-token guard.</li>
 * <li>CORS mappings for inspector paths.</li>
 * </ul>
 *
 * @author Artem Simeshin
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector", name = "enabled", havingValue = "true",
		matchIfMissing = true)
@EnableConfigurationProperties({ McpInspectorProperties.class, AuthProfileProperties.class })
@EnableScheduling
@Import(InspectorRouterConfig.class)
public class McpInspectorWebFluxAutoConfiguration {

	/**
	 * Applies the default Reactor Netty keep-alive tuning before any web server starts on
	 * this JVM (issue #434: back-to-back keep-alive requests through the reactive proxy
	 * can strand until the peer request timeout otherwise).
	 */
	public McpInspectorWebFluxAutoConfiguration() {
		ReactorNettyHttpServerTuning.apply();
	}

	/**
	 * Jackson 2 {@link JsonMapper} backing the inspector's proxy relay, bootstrap
	 * rendering and MCP {@code json-jackson2} bridge.
	 *
	 * <p>
	 * Spring Boot 4 auto-configures a Jackson 3 mapper by default and no longer exposes a
	 * {@code tools.jackson.databind.json.JsonMapper} bean, so provide one for the
	 * inspector internals unless the application already defines its own.
	 * @return a Jackson 2 object mapper
	 */
	@Bean
	@ConditionalOnMissingBean
	public JsonMapper mcpInspectorObjectMapper() {
		return new JsonMapper();
	}

	@Bean
	@ConditionalOnMissingBean
	public TransportDetector mcpInspectorTransportDetector(final Environment environment) {
		return new TransportDetector(environment);
	}

	@Bean
	@ConditionalOnMissingBean
	public LoopbackMcpClientFactory mcpInspectorLoopbackMcpClientFactory() {
		return new LoopbackMcpClientFactory();
	}

	@Bean
	@ConditionalOnMissingBean
	public ExternalStdioClientFactory mcpInspectorExternalStdioClientFactory(final JsonMapper objectMapper) {
		return new ExternalStdioClientFactory(objectMapper);
	}

	@Bean
	@ConditionalOnMissingBean
	public OwnerTokenCodec mcpInspectorOwnerTokenCodec() {
		return new OwnerTokenCodec();
	}

	@Bean
	@ConditionalOnMissingBean
	public ReactiveSessionOwnerResolver mcpInspectorReactiveSessionOwnerResolver(
			final OwnerTokenCodec ownerTokenCodec) {
		return new ReactiveSessionOwnerResolver(ownerTokenCodec);
	}

	@Bean
	@ConditionalOnMissingBean
	public AuthProfileStore mcpInspectorAuthProfileStore() {
		return new AuthProfileStore();
	}

	@Bean
	@ConditionalOnMissingBean
	public OAuth2ClientCredentialsTokenManager mcpInspectorTokenManager(final AuthProfileStore authProfileStore,
			final OAuth2AuthCodeTokenExchanger authCodeExchanger) {
		final OAuth2ClientCredentialsTokenManager manager = new OAuth2ClientCredentialsTokenManager();
		// D9A: the manager is wired as the store's TokenEvictor so every removal path
		// (delete/clear/clearBySession/removeExpired/update) drops the cached token AND
		// the stored credentials together with the profile. Composite: both the CC
		// manager and the auth-code exchanger evict tokens on profile removal.
		final TokenEvictor compositeEvictor = (profileId) -> {
			manager.evict(profileId);
			authCodeExchanger.evict(profileId);
		};
		authProfileStore.setTokenEvictor(compositeEvictor);
		// Generation guard: async token exchanges detect stale profile mutations.
		manager.setGenerationGuard(authProfileStore::currentGeneration);
		authCodeExchanger.setGenerationGuard(authProfileStore::currentGeneration);
		return manager;
	}

	@Bean
	@ConditionalOnMissingBean
	public OAuth2AuthCodeTokenExchanger mcpInspectorAuthCodeTokenExchanger() {
		return new OAuth2AuthCodeTokenExchanger();
	}

	@Bean
	@ConditionalOnMissingBean
	public AuthProfilePrefillProvider mcpInspectorAuthProfilePrefillProvider(final AuthProfileProperties properties) {
		return new AuthProfilePrefillProvider(properties);
	}

	@Bean
	@ConditionalOnMissingBean
	public AuthProfileHandler mcpInspectorAuthProfileHandler(final AuthProfileStore store,
			final AuthProfilePrefillProvider prefillProvider, final OAuth2ClientCredentialsTokenManager tokenManager,
			final OAuth2AuthCodeTokenExchanger exchanger, final ReactiveSessionOwnerResolver sessionOwnerResolver,
			final JsonMapper objectMapper) {
		return new AuthProfileHandler(store, prefillProvider, tokenManager, exchanger, sessionOwnerResolver,
				objectMapper);
	}

	@Bean
	@ConditionalOnMissingBean
	public InspectorAuthTokenProvider mcpInspectorAuthTokenProvider(final McpInspectorProperties properties) {
		return new InspectorAuthTokenProvider(properties);
	}

	@Bean
	@ConditionalOnMissingBean
	public InspectorBootstrapAssembler mcpInspectorBootstrapAssembler(final McpInspectorProperties properties,
			final InspectorAuthTokenProvider authTokenProvider, final TransportDetector transportDetector,
			final List<InspectorBootstrapCustomizer> customizers) {
		return new InspectorBootstrapAssembler(properties, authTokenProvider, transportDetector, customizers);
	}

	@Bean
	@ConditionalOnMissingBean
	public BootstrapHtmlRenderer mcpInspectorBootstrapHtmlRenderer(final JsonMapper objectMapper) {
		return new BootstrapHtmlRenderer(objectMapper);
	}

	@Bean
	@ConditionalOnMissingBean
	public InspectorOAuthClient mcpInspectorOAuthClient(final JsonMapper objectMapper) {
		return new InspectorOAuthClient(java.net.http.HttpClient.newHttpClient(), objectMapper);
	}

	/**
	 * Per-proxy-session keep-alive sinks and trackers shared by the proxy handlers
	 * (producers) and the inspector handler (streaming/polling consumers).
	 * @return the keep-alive event registry
	 */
	@Bean
	@ConditionalOnMissingBean
	public KeepAliveEventRegistry mcpInspectorKeepAliveEventRegistry() {
		return new KeepAliveEventRegistry();
	}

	@Bean
	@ConditionalOnMissingBean
	public InspectorHandler mcpInspectorHandler(final TransportDetector transportDetector,
			final LoopbackMcpClientFactory loopbackFactory, final ExternalStdioClientFactory externalStdioFactory,
			final InspectorAuthTokenProvider tokenProvider, final JsonMapper objectMapper,
			final InspectorOAuthClient oauthClient, final McpInspectorProperties properties,
			final InspectorBootstrapAssembler bootstrapAssembler, final BootstrapHtmlRenderer bootstrapHtmlRenderer,
			final KeepAliveEventRegistry keepAliveEvents) {
		return new InspectorHandler(transportDetector, loopbackFactory, externalStdioFactory, tokenProvider,
				objectMapper, oauthClient, properties, bootstrapAssembler, bootstrapHtmlRenderer, keepAliveEvents);
	}

	@Bean
	@ConditionalOnMissingBean
	public InspectorAuthWebFilter mcpInspectorAuthWebFilter(final McpInspectorProperties properties,
			final InspectorAuthTokenProvider tokenProvider, final ReactiveSessionOwnerResolver sessionOwnerResolver) {
		return new InspectorAuthWebFilter(properties, tokenProvider, Ordered.HIGHEST_PRECEDENCE + 100,
				sessionOwnerResolver);
	}

	@Bean
	@ConditionalOnMissingBean
	public ProxySessionRegistry mcpInspectorProxySessionRegistry(final McpInspectorProperties properties,
			final AuthProfileStore authProfileStore, final OAuth2AuthCodeTokenExchanger authCodeTokenExchanger) {
		final ProxySessionRegistry registry = new ProxySessionRegistry();
		registry.setInactivityBudget(properties.getTimeouts().getSessionReaper());
		// D4: session teardown clears the bound profile; the reaper sweeps expired
		// profiles.
		registry.setAuthProfileStore(authProfileStore);
		registry.setAuthCodeExchanger(authCodeTokenExchanger);
		return registry;
	}

	/**
	 * Closes the host's MCP server transport provider before Boot's graceful-shutdown
	 * phase starts waiting — see {@link McpServerTransportDrain} for why spring-ai's own
	 * teardown is too late. A no-op when the application runs no MCP server of its own,
	 * or when {@code spring.ai.mcp.inspector.shutdown.close-mcp-server-transports=false}.
	 *
	 * <p>
	 * The switch is read from the bound properties rather than gating the bean with
	 * {@code @ConditionalOnProperty}, so the accessor is the single source of truth
	 * instead of a field that quietly does nothing.
	 * @param providers the MCP server transport providers in this context, if any
	 * @param properties the inspector properties carrying the shutdown switch
	 * @return the shutdown listener
	 */
	@Bean
	@ConditionalOnMissingBean
	public McpServerTransportDrain mcpInspectorServerTransportDrain(
			final ObjectProvider<McpServerTransportProviderBase> providers, final McpInspectorProperties properties) {
		return new McpServerTransportDrain(providers, properties);
	}

	@Bean
	@ConditionalOnMissingBean
	public ProxyTransportFactory mcpInspectorProxyTransportFactory(final JsonMapper objectMapper,
			final McpInspectorProperties properties) {
		return new ProxyTransportFactory(objectMapper, properties.getTimeouts().getSseRequest(),
				properties.getTimeouts().getSsePreflight());
	}

	@Bean
	@ConditionalOnMissingBean
	public McpProxy mcpInspectorMcpProxy(final JsonMapper objectMapper, final AuthProfileStore authProfileStore,
			final OAuth2ClientCredentialsTokenManager tokenManager,
			final OAuth2AuthCodeTokenExchanger authCodeExchanger,
			final ObjectProvider<McpTrafficRecorder> trafficRecorder, final McpInspectorProperties properties) {
		return new McpProxy(objectMapper, authProfileStore, tokenManager, authCodeExchanger,
				trafficRecorder.getIfAvailable(), properties.getProxy().getUpstreamWarmConnections());
	}

	@Bean
	@ConditionalOnMissingBean
	public ProxyHandler mcpInspectorProxyHandler(final ProxySessionRegistry registry,
			final ProxyTransportFactory transportFactory, final McpProxy mcpProxy,
			final TransportDetector transportDetector, final JsonMapper objectMapper,
			final McpInspectorProperties properties, final ReactiveSessionOwnerResolver sessionOwnerResolver,
			final AuthProfileStore authProfileStore, final OAuth2ClientCredentialsTokenManager ccTokenManager,
			final OAuth2AuthCodeTokenExchanger authCodeExchanger, final ObjectProvider<TaskService> taskServiceProvider,
			final KeepAliveEventRegistry keepAliveEvents, final ObjectProvider<McpTrafficRecorder> trafficRecorder) {
		return new ProxyHandler(registry, transportFactory, mcpProxy, transportDetector, objectMapper, properties,
				sessionOwnerResolver, authProfileStore, ccTokenManager, authCodeExchanger,
				taskServiceProvider.getIfAvailable(), keepAliveEvents, trafficRecorder.getIfAvailable());
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "spring.ai.mcp.inspector", name = "upstream-liveness-probe-enabled",
			havingValue = "true", matchIfMissing = true)
	public ProxyUpstreamProber mcpInspectorProxyUpstreamProber(final ProxySessionRegistry registry,
			final McpInspectorProperties properties) {
		return new ProxyUpstreamProber(registry, properties.getTimeouts());
	}

	@Bean
	@ConditionalOnMissingBean
	public SandboxProxyHandler mcpInspectorSandboxProxyHandler() {
		return new SandboxProxyHandler();
	}

	@Bean
	@ConditionalOnMissingBean
	public ProxyAuthWebFilter mcpInspectorProxyAuthWebFilter(final McpInspectorProperties properties,
			final InspectorAuthTokenProvider tokenProvider) {
		return new ProxyAuthWebFilter(properties, tokenProvider);
	}

	/**
	 * Reactive handler for {@code GET ${path}/api/timeline}, mirroring the WebMVC
	 * {@code TimelineController}: active only when the timeline subsystem is enabled (the
	 * same {@code spring.ai.mcp.inspector.timeline.enabled} flag gates the
	 * {@link TimelineService} bean in the core auto-configuration). The exception-leak
	 * detector is optional: when its bean is absent (detector disabled) the endpoint
	 * serves events without {@code _leak} annotations.
	 * @param timelineService the shared timeline service
	 * @param leakDetector the optional exception-leak detector
	 * @return the timeline handler
	 */
	@Bean
	@ConditionalOnBean(TimelineService.class)
	public TimelineHandler mcpInspectorTimelineHandler(final TimelineService timelineService,
			final ObjectProvider<ExceptionLeakDetector> leakDetector) {
		return new TimelineHandler(timelineService, leakDetector.getIfAvailable());
	}

	/**
	 * Reactive handler for {@code GET ${path}/api/client-connections}, mirroring the
	 * WebMVC {@code ClientConnectionsController}: active only when client capture is
	 * enabled (the same {@code spring.ai.mcp.inspector.timeline.client-capture-enabled}
	 * flag gates the {@link ClientConnectionRegistry} bean in the core
	 * auto-configuration).
	 * @param connectionRegistry the client connection registry
	 * @return the client connections handler
	 */
	@Bean
	@ConditionalOnBean(ClientConnectionRegistry.class)
	public ClientConnectionsHandler mcpInspectorClientConnectionsHandler(
			final ClientConnectionRegistry connectionRegistry) {
		return new ClientConnectionsHandler(connectionRegistry);
	}

	@Bean
	public WebFluxConfigurer mcpInspectorCorsConfigurer(final McpInspectorProperties properties) {
		return new WebFluxConfigurer() {
			@Override
			public void addCorsMappings(final CorsRegistry registry) {
				if (properties.getAllowedOrigins() == null || properties.getAllowedOrigins().isEmpty()) {
					return;
				}
				registry.addMapping(properties.getPath() + "/**")
					.allowedOrigins(properties.getAllowedOrigins().toArray(new String[0]))
					.allowedMethods("GET", "POST", "DELETE")
					.allowedHeaders("*")
					.allowCredentials(false);
				registry.addMapping(properties.getProxyPath() + "/**")
					.allowedOrigins(properties.getAllowedOrigins().toArray(new String[0]))
					.allowedMethods("GET", "POST", "DELETE", "OPTIONS")
					.allowedHeaders("*")
					.exposedHeaders("mcp-session-id", "WWW-Authenticate")
					.allowCredentials(false);
			}
		};
	}

}
