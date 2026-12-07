/*
 * Copyright 2022-2026 Revetware LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.soklet.toystore;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.google.inject.AbstractModule;
import com.google.inject.Injector;
import com.google.inject.Provider;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.assistedinject.FactoryModuleBuilder;
import com.lokalized.LocaleMatcher;
import com.lokalized.LocalizedStringLoader;
import com.lokalized.Strings;
import com.pyranid.Database;
import com.pyranid.DatabaseType;
import com.pyranid.InstanceProvider;
import com.pyranid.StatementContext;
import com.pyranid.StatementLog;
import com.pyranid.StatementLogger;
import com.pyranid.TransactionOutcome;
import com.pyranid.TransactionResult;
import com.revetsec.oauth.BearerChallenge;
import com.revetsec.oauth.BearerError;
import com.revetsec.oauth.BearerToken;
import com.revetsec.oauth.BearerTokenResult;
import com.revetsec.password.Argon2idParameters;
import com.revetsec.password.PasswordHasher;
import com.revetsec.password.PasswordWorkGate;
import com.revetsec.oauth.server.OAuthServerException;
import com.revetsec.soklet.SokletBearer;
import com.soklet.CorsAuthorizer;
import com.soklet.HttpMethod;
import com.soklet.LifecycleObserver;
import com.soklet.LogEvent;
import com.soklet.LogEventType;
import com.soklet.MarshaledResponse;
import com.soklet.McpAdmissionController;
import com.soklet.McpAdmissionDecision;
import com.soklet.McpAdmissionIdentity;
import com.soklet.McpCompleteResult;
import com.soklet.McpEndpointRegistry;
import com.soklet.McpJsonObject;
import com.soklet.McpJsonRpcError;
import com.soklet.McpJsonRpcException;
import com.soklet.McpJsonString;
import com.soklet.McpLocalizer;
import com.soklet.McpOperationType;
import com.soklet.McpOperationResult;
import com.soklet.McpAdmissionRejection;
import com.soklet.McpServer;
import com.soklet.McpSessionConfig;
import com.soklet.McpSessionTransportAdmissionDecision;
import com.soklet.McpSubscriptionAuthorizer;
import com.soklet.McpTextContent;
import com.soklet.McpToolOutput;
import com.soklet.Request;
import com.soklet.RequestBodyMarshaler;
import com.soklet.RequestInterceptor;
import com.soklet.ResourceMethod;
import com.soklet.Response;
import com.soklet.ResponseMarshaler;
import com.soklet.ServerType;
import com.soklet.ShutdownResult;
import com.soklet.SimulatorConfig;
import com.soklet.HttpServer;
import com.soklet.SokletConfig;
import com.soklet.SseConnection;
import com.soklet.SseServer;
import com.soklet.StreamTermination;
import com.soklet.exception.BadRequestException;
import com.soklet.exception.IllegalQueryParameterException;
import com.soklet.exception.IllegalRequestBodyException;
import com.soklet.toystore.annotation.AuthorizationRequired;
import com.soklet.toystore.annotation.SuppressRequestLogging;
import com.soklet.toystore.exception.ApplicationException;
import com.soklet.toystore.exception.AuthenticationException;
import com.soklet.toystore.exception.AuthorizationException;
import com.soklet.toystore.exception.NotFoundException;
import com.soklet.toystore.mock.MockCreditCardProcessor;
import com.soklet.toystore.mock.MockErrorReporter;
import com.soklet.toystore.mock.MockSecretsManager;
import com.soklet.toystore.mcp.ToyStoreMcpEndpoint;
import com.soklet.toystore.mcp.ToyStoreMcpLocalizationContextProvider;
import com.soklet.toystore.mcp.ToyStoreMcpSkills;
import com.soklet.toystore.model.api.response.AccountResponse.AccountResponseFactory;
import com.soklet.toystore.model.api.response.ErrorResponse;
import com.soklet.toystore.model.api.response.PurchaseResponse.PurchaseResponseFactory;
import com.soklet.toystore.model.api.response.ToyResponse.ToyResponseFactory;
import com.soklet.toystore.model.auth.AccessTokens.Audience;
import com.soklet.toystore.model.auth.AccessTokens.Scope;
import com.soklet.toystore.oauth.ToyStoreOAuthIssuer;
import com.soklet.toystore.model.db.Account;
import com.soklet.toystore.model.db.Role.RoleId;
import com.soklet.toystore.service.AccountService;
import com.soklet.toystore.service.AccountService.AccessTokenEvaluation;
import com.soklet.toystore.util.CreditCardProcessor;
import com.soklet.toystore.util.ErrorReporter;
import com.soklet.toystore.util.SecretsManager;
import com.soklet.toystore.util.SensitiveValueRedactor;
import org.hsqldb.jdbc.JDBCDataSource;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import javax.annotation.concurrent.ThreadSafe;
import java.io.IOException;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class AppModule extends AbstractModule {
	@NonNull
	private final Configuration configuration;
	@Nullable
	private volatile SseServer configuredSseServer;

	public AppModule(@NonNull Configuration configuration) {
		requireNonNull(configuration);
		this.configuration = configuration;
	}

	@NonNull
	@Provides
	@Singleton
	public Configuration provideConfiguration() {
		return this.configuration;
	}

	@NonNull
	@Provides
	@Singleton
	public SokletConfig provideSokletConfig(@NonNull Injector injector,
																		@NonNull Configuration configuration,
																		@NonNull Database database,
																					@NonNull AccountService accountService,
																					@NonNull SensitiveValueRedactor sensitiveValueRedactor,
																			@NonNull Strings strings,
																		@NonNull Gson gson,
																		@NonNull ErrorReporter errorReporter) {
		ApplicationConfigComponents components = createApplicationConfigComponents(
				injector, configuration, database,
				accountService, sensitiveValueRedactor, strings, gson,
				errorReporter);
		HttpServer httpServer = HttpServer.withPort(configuration.getPort())
				.host(configuration.getHttpServerHost()).build();
		SseServer sseServer = SseServer.withPort(
				configuration.getServerSentEventPort())
				.host(configuration.getServerSentEventServerHost()).build();
		this.configuredSseServer = sseServer;
		McpServer.Builder mcpServerBuilder = McpServer
				.withPort(configuration.getMcpServerPort())
				.host(configuration.getMcpServerHost())
				.allowedHosts(configuration.getMcpServerAllowedHosts())
				.endpointRegistry(components.mcpEndpointRegistry())
				.sessionConfig(components.mcpSessionConfig())
				.admissionController(components.mcpAdmissionController());
		configureMcpServerBuilder(mcpServerBuilder, strings);
		McpServer mcpServer = mcpServerBuilder.build();

		return SokletConfig.withHttpServer(httpServer)
				.sseServer(sseServer)
				.mcpServer(mcpServer)
				.lifecycleObserver(components.lifecycleObserver())
				.requestInterceptor(components.requestInterceptor())
				.requestBodyMarshaler(components.requestBodyMarshaler())
				.responseMarshaler(components.responseMarshaler())
				.corsAuthorizer(components.corsAuthorizer())
				.instanceProvider(components.instanceProvider())
				.build();
	}

	@NonNull
	SimulatorConfig provideSimulatorSokletConfig(@NonNull Injector injector,
			@NonNull Configuration configuration,
			SimulatorConfig.@NonNull Builder builder) {
		requireNonNull(injector);
		requireNonNull(configuration);
		requireNonNull(builder);

		Strings strings = injector.getInstance(Strings.class);
		ApplicationConfigComponents components = createApplicationConfigComponents(
				injector, configuration,
				injector.getInstance(Database.class),
				injector.getInstance(AccountService.class),
				injector.getInstance(SensitiveValueRedactor.class),
				strings,
				injector.getInstance(Gson.class),
				injector.getInstance(ErrorReporter.class));

		return builder.httpServer()
				.sseServer(sseServer -> this.configuredSseServer = sseServer)
				.configureMcpServer(mcpServerBuilder -> {
					mcpServerBuilder
							.port(configuration.getMcpServerPort())
							.endpointRegistry(components.mcpEndpointRegistry())
							.sessionConfig(components.mcpSessionConfig())
							.admissionController(
									components.mcpAdmissionController());
					configureMcpServerBuilder(mcpServerBuilder, strings);
				})
				.lifecycleObserver(components.lifecycleObserver())
				.requestInterceptor(components.requestInterceptor())
				.requestBodyMarshaler(components.requestBodyMarshaler())
				.responseMarshaler(components.responseMarshaler())
				.corsAuthorizer(components.corsAuthorizer())
				.instanceProvider(components.instanceProvider())
				.build();
	}

	@NonNull
	private ApplicationConfigComponents createApplicationConfigComponents(
			@NonNull Injector injector,
			@NonNull Configuration configuration, @NonNull Database database,
			@NonNull AccountService accountService,
			@NonNull SensitiveValueRedactor sensitiveValueRedactor,
			@NonNull Strings strings, @NonNull Gson gson,
			@NonNull ErrorReporter errorReporter) {
		requireNonNull(injector);
		requireNonNull(configuration);
		requireNonNull(database);
		requireNonNull(accountService);
		requireNonNull(sensitiveValueRedactor);
		requireNonNull(strings);
		requireNonNull(gson);
		requireNonNull(errorReporter);

		McpEndpointRegistry mcpEndpointRegistry = McpEndpointRegistry.fromClasses(
				ToyStoreMcpEndpoint.class)
				.withSkillGroups(ToyStoreMcpEndpoint.class,
						List.of(ToyStoreMcpSkills.catalogGuideGroup()));
		ToyStoreOAuthIssuer oauthIssuer = injector.getInstance(ToyStoreOAuthIssuer.class);
		McpAdmissionController mcpAdmissionController = context -> admitMcpRequest(
				accountService, oauthIssuer, context.getRequest(), (identity, expiresAt) -> McpAdmissionDecision.accepted(identity),
				McpAdmissionDecision::rejected);
		McpSessionConfig mcpSessionConfig = McpSessionConfig.withOwnerKeyResolver(identity ->
				identity.getAuthorizationPartitionKey().orElseThrow())
				.transportAdmissionController((context, features) -> admitMcpRequest(
						accountService, oauthIssuer, context.getRequest(),
						(identity, expiresAt) -> McpSessionTransportAdmissionDecision.accepted(identity, expiresAt, Set.of()),
						McpSessionTransportAdmissionDecision::rejected))
				.build();
		LifecycleObserver lifecycleObserver = new LifecycleObserver() {
					@NonNull
					private final Logger logger = LoggerFactory.getLogger("com.soklet.toystore.LifecycleObserver");

					@Override
					public void didStartRequestHandling(@NonNull ServerType serverType,
																							@NonNull Request request,
																							@Nullable ResourceMethod resourceMethod) {
						if (shouldPerformRequestLogging(request, resourceMethod))
							logger.debug("Received {} {}", request.getHttpMethod(), request.getRawPath());
					}

					@Override
					public void didFinishRequestHandling(@NonNull ServerType serverType,
																							 @NonNull Request request,
																							 @Nullable ResourceMethod resourceMethod,
																							 @NonNull MarshaledResponse marshaledResponse,
																							 @NonNull Duration processingDuration,
																							 @NonNull List<Throwable> throwables) {
						if (shouldPerformRequestLogging(request, resourceMethod))
							logger.debug(format("Finished processing %s %s (HTTP %d) in %.2fms", request.getHttpMethod(),
									request.getRawPath(), marshaledResponse.getStatusCode(), processingDuration.toNanos() / 1000000.0));
					}

					@NonNull
					private Boolean shouldPerformRequestLogging(@NonNull Request request,
																											@Nullable ResourceMethod resourceMethod) {
						requireNonNull(request);

						// Special OPTIONS * requests are generally health checks and should not be logged
						if (request.getHttpMethod() == HttpMethod.OPTIONS && request.getPath().equals("*"))
							return false;

						// 404? Log it...
						if (resourceMethod == null)
							return true;

						// ...and log everything else, unless the Resource Method is decorated with our custom annotation
						return !resourceMethod.getMethod().isAnnotationPresent(SuppressRequestLogging.class);
					}

					@Override
					public void willStartSoklet() {
						logger.debug("Toystore app starting in {} environment...", configuration.getEnvironment());
					}

					@Override
					public void willStopSoklet() {
						logger.debug("Toystore app stopping...");
					}

					@Override
					public void didStopSoklet(@NonNull ShutdownResult result) {
						logger.debug("Toystore app stopped.");
					}

					@Override
					public void didStartHttpServer(@NonNull HttpServer httpServer) {
						logger.debug("Server started on port {}", configuration.getPort());
					}

					@Override
					public void didStartSseServer(@NonNull SseServer sseServer) {
						logger.debug("Server-Sent Event server started on port {}", configuration.getServerSentEventPort());
					}

					@Override
					public void didStartMcpServer(@NonNull McpServer mcpServer) {
						logger.debug("MCP server started on port {}", configuration.getMcpServerPort());
					}

					@Override
					public void didEstablishSseConnection(@NonNull SseConnection sseConnection) {
						CurrentContext currentContext = (CurrentContext) sseConnection.getClientContext().get();
						logger.debug("Server-Sent Event Connection ID {} established for {}. Context: {}",
								sseConnection.getRequest().getId(), sseConnection.getRequest().getPath(), currentContext);
					}

					@Override
					public void didTerminateSseConnection(@NonNull SseConnection sseConnection,
																										 @NonNull StreamTermination termination) {
						CurrentContext currentContext = (CurrentContext) sseConnection.getClientContext().get();
						logger.debug("Server-Sent Event Connection ID {} terminated for {} (reason: {}). Context: {}",
								sseConnection.getRequest().getId(), sseConnection.getRequest().getPath(), termination.getReason().name(),
								currentContext);
					}

					@Override
					public void didReceiveLogEvent(@NonNull LogEvent logEvent) {
						requireNonNull(logEvent);
						Throwable throwable = logEvent.getThrowable().orElse(null);
						// Expected authentication denials already have a response status in the
						// request log. Avoid a full stack trace for each rejected bearer token.
						if (logEvent.getLogEventType() == LogEventType.REQUEST_INTERCEPTOR_INTERCEPT_REQUEST_FAILED
								&& (throwable instanceof AuthenticationException
								|| throwable instanceof AuthorizationException)) {
							logger.debug("Request authorization denied (HTTP {})",
									throwable instanceof AuthenticationException ? 401 : 403);
							return;
						}
						logger.warn(logEvent.getMessage(), throwable);
					}
				};
		RequestInterceptor requestInterceptor = new RequestInterceptor() {
					@Override
					public void wrapRequest(@Nonnull ServerType serverType,
																	@NonNull Request request,
																	@NonNull Consumer<Request> requestProcessor) {
						requireNonNull(serverType);
						requireNonNull(request);
						requireNonNull(requestProcessor);

						// As soon as a request arrives wrap it in a "current context" scope.
						// Pick the best-matching locale and timezone based on information we have from the request (i.e. headers).
						// We will apply a new "current context" downstream with updated info if we authenticate an account for this request
						Localization localization = resolveLocalization(request);

						CurrentContext.withRequest(request)
								.locale(localization.locale())
								.timeZone(localization.timeZone())
								.build().run(() -> {
									requestProcessor.accept(request);
								});
					}

					@Override
					public void interceptRequest(@Nonnull ServerType serverType,
																			 @NonNull Request request,
																			 @Nullable ResourceMethod resourceMethod,
																			 @NonNull Function<Request, MarshaledResponse> responseGenerator,
																			 @NonNull Consumer<MarshaledResponse> responseWriter) {
						requireNonNull(serverType);
						requireNonNull(request);
						requireNonNull(responseGenerator);
						requireNonNull(responseWriter);

						AuthorizationRequired authorizationRequired = resourceMethod == null ? null
								: resourceMethod.getMethod().getAnnotation(AuthorizationRequired.class);

						// A browser EventSource uses a dedicated, short-lived query credential.
						// Only the SSE handshake accepts it. HTTP and MCP parse Authorization fields.
						Account account;
						if (resourceMethod != null && resourceMethod.isSseEventSource()) {
							List<String> tokens = request.getQueryParameters().getOrDefault("sse-access-token", List.of());
							BearerTokenResult credential = BearerToken.fromAuthorizationHeaderValuesResult(
									tokens.stream().map(token -> "Bearer " + token).toList());
							account = accountService.findAccountByAccessToken(
									credential, Audience.SSE, Set.of(Scope.SSE_HANDSHAKE)).orElse(null);
						} else {
							AccessTokenEvaluation evaluation = accountService.evaluateAccessToken(
									SokletBearer.bearerTokenResultFor(request), Audience.API,
									resolveRequiredApiScopes(request));
							if (authorizationRequired != null && evaluation instanceof AccessTokenEvaluation.InsufficientScope insufficient)
								throw new InsufficientApiScopeException(insufficient.requiredScopes());
							account = evaluation instanceof AccessTokenEvaluation.Authenticated authenticated
									? authenticated.account() : null;
						}

						if (authorizationRequired != null) {
							if (account == null)
								throw new AuthenticationException();

							Set<RoleId> requiredRoleIds = authorizationRequired.value() == null
									? Set.of() : Arrays.stream(authorizationRequired.value()).collect(Collectors.toSet());

							if (requiredRoleIds.size() > 0 && !requiredRoleIds.contains(account.roleId()))
								throw new AuthorizationException();
						}

						// Finalize localization: if we have an account, use its settings to override request data
						Localization localization = resolveLocalization(request, account);

						CurrentContext currentContext = CurrentContext.withRequest(request, resourceMethod)
								.locale(localization.locale())
								.timeZone(localization.timeZone())
								.account(account)
								.build();

						currentContext.run(() -> {
							// Soklet generates a response inside the transaction. Its throwable
							// handler marks the transaction rollback-only when it handles an error.
							TransactionOutcome<MarshaledResponse> outcome = database.transactionWithOutcome(
									() -> Optional.of(responseGenerator.apply(request)));

							outcome.getFailure().ifPresent(failure -> {
								if (outcome.getResult() != TransactionResult.COMMITTED)
									throw failure;

								// A cleanup or post-commit failure cannot undo the committed write.
								errorReporter.reportError(format("Transaction committed with a completion failure (request ID %s)",
										request.getId()), failure);
							});

							MarshaledResponse response = outcome.getAttemptedValue().orElseThrow();
							if (outcome.getResult() != TransactionResult.COMMITTED
									&& (outcome.getResult() != TransactionResult.ROLLED_BACK || response.getStatusCode() < 400))
								throw new IllegalStateException("Transaction did not commit: " + outcome.getResult());

							responseWriter.accept(response);
						});
					}

					@NonNull
					private Set<Scope> resolveRequiredApiScopes(@NonNull Request request) {
						requireNonNull(request);

						return switch (request.getHttpMethod()) {
							case GET, HEAD, OPTIONS -> Set.of(Scope.API_READ);
							case POST, PUT, PATCH, DELETE -> Set.of(Scope.API_WRITE);
							default -> Set.of(Scope.API_WRITE);
						};
					}

					@NonNull
					private Localization resolveLocalization(@NonNull Request request) {
						requireNonNull(request);
						return resolveLocalization(request, null);
					}

					@NonNull
					private Localization resolveLocalization(@NonNull Request request,
																									 @Nullable Account account) {
						requireNonNull(request);
						return new Localization(resolveLocale(request, account), resolveTimeZone(request, account));
					}

					@NonNull
					private Locale resolveLocale(@NonNull Request request,
																			 @Nullable Account account) {
						requireNonNull(request);

						// If there's an account, use its locale.
						// If there's a request, use its best-matching locale.
						// Otherwise, fall back to system default.
						return Optional.ofNullable(account)
								.map(Account::locale)
								.or(() -> request.getLocales().stream().findFirst())
								.orElse(Configuration.getDefaultLocale());
					}

					@NonNull
					private ZoneId resolveTimeZone(@NonNull Request request,
																				 @Nullable Account account) {
						requireNonNull(request);

						// If there's an account, use its time zone.
						// If there's a request, use its time zone.
						// Otherwise, fall back to system default.
						return Optional.ofNullable(account)
								.map(Account::timeZone)
								.or(() -> resolveTimeZoneHeader(request))
								.orElse(Configuration.getDefaultTimeZone());
					}

					@NonNull
					private Optional<ZoneId> resolveTimeZoneHeader(@NonNull Request request) {
						requireNonNull(request);

						// Pull from RFC 7808 Time-Zone header
						String timeZoneHeader = request.getHeader("Time-Zone").orElse(null);

						if (timeZoneHeader != null) {
							try {
								return Optional.of(ZoneId.of(timeZoneHeader));
							} catch (Exception ignored) {
								// Illegal timezone specified
							}
						}

						return Optional.empty();
					}
				};
		RequestBodyMarshaler requestBodyMarshaler = new RequestBodyMarshaler() {
					@NonNull
					private final Logger logger = LoggerFactory.getLogger("com.soklet.toystore.RequestBodyMarshaler");

					@Nullable
					@Override
					public Optional<Object> marshalRequestBody(@NonNull Request request,
																										 @NonNull ResourceMethod resourceMethod,
																										 @NonNull Parameter parameter,
																										 @NonNull Type requestBodyType) {
						requireNonNull(request);
						requireNonNull(requestBodyType);

						String requestBodyAsString = request.getBodyAsString().orElse(null);

						if (requestBodyAsString == null)
							return Optional.empty();

						// Bound pre-validation logging work and never log a partial sensitive value.
						if (logger.isDebugEnabled() && requestBodyAsString.length() <= 8_192)
							logger.debug("Request body:\n{}", sensitiveValueRedactor.performRedactions(requestBodyAsString, parameter.getType()));

						// Use Gson to turn the request body JSON into a Java type
						try {
							return Optional.ofNullable(gson.fromJson(requestBodyAsString, requestBodyType));
						} catch (JsonParseException | java.time.DateTimeException e) {
							throw new IllegalRequestBodyException("Malformed JSON", e);
						}
					}
				};
		ResponseMarshaler responseMarshaler = ResponseMarshaler
				.withCharset(StandardCharsets.UTF_8)
						.resourceMethodHandler((@NonNull Request request,
																		@NonNull Response response,
																		@NonNull ResourceMethod resourceMethod) -> {
							// Use Gson to turn response objects into JSON to go over the wire
							Object bodyObject = response.getBody().orElse(null);
							byte[] body = bodyObject == null ? null : gson.toJson(bodyObject).getBytes(StandardCharsets.UTF_8);

							// Ensure content type header is set
							Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
							headers.putAll(response.getHeaders());
							headers.put("Content-Type", List.of("application/json;charset=UTF-8"));

							MarshaledResponse.Builder builder = MarshaledResponse.withStatusCode(response.getStatusCode())
									.headers(headers)
									.cookies(response.getCookies());

							return body == null
									? builder.build()
									: builder.body(body).build();
						})
						.notFoundHandler((@NonNull Request request) -> {
							// Use Gson to turn the error response into JSON
							ErrorResponse errorResponse = ErrorResponse.withSummary(strings.get("The resource you requested was not found.")).build();
							byte[] body = gson.toJson(errorResponse).getBytes(StandardCharsets.UTF_8);

							Map<String, List<String>> headers = new HashMap<>();
							headers.put("Content-Type", List.of("application/json;charset=UTF-8"));

							return MarshaledResponse.withStatusCode(404)
									.headers(headers)
									.body(body)
									.build();
						})
						.throwableHandler((@NonNull Request request,
															 @NonNull Throwable throwable,
															 @Nullable ResourceMethod resourceMethod) -> {
							// A handled failure becomes a response, so mark the surrounding transaction explicitly.
							database.currentTransaction().ifPresent(transaction -> transaction.setRollbackOnly(true));

							// Collect error information for display to client
							int statusCode;
							Map<String, List<String>> headers = new HashMap<>();
							List<String> generalErrors = new ArrayList<>();
							Map<String, List<String>> fieldErrors = new LinkedHashMap<>();
							Map<String, Object> metadata = new LinkedHashMap<>();

							// Unwrap CompletionExceptions
							if (throwable instanceof CompletionException) {
								Throwable cause = throwable.getCause();
								if (cause != null)
									throwable = cause;
							}

							switch (throwable) {
								case IllegalQueryParameterException ex -> {
									statusCode = 400;
									generalErrors.add(strings.get("Illegal value '{{parameterValue}}' specified for query parameter '{{parameterName}}'.",
											Map.of(
													"parameterValue", ex.getQueryParameterValue().orElse(strings.get("[not provided]")),
													"parameterName", ex.getQueryParameterName()
											)
									));
								}

								case BadRequestException ignored -> {
									statusCode = 400;
									generalErrors.add(strings.get("Your request was improperly formatted."));
								}

								case AuthenticationException ignored -> {
									statusCode = 401;
									generalErrors.add(strings.get("You must be authenticated to perform this action."));
									if (resourceMethod != null && !resourceMethod.isSseEventSource())
										headers.put("WWW-Authenticate", List.of("Bearer"));
								}

								case AuthorizationException failure -> {
									statusCode = 403;
									generalErrors.add(strings.get("You are not authorized to perform this action."));
									if (failure instanceof InsufficientApiScopeException insufficient)
										headers.put("WWW-Authenticate", List.of(insufficientScopeChallenge(insufficient.requiredScopes)));
								}

								case NotFoundException ignored -> {
									statusCode = 404;
									generalErrors.add(strings.get("The resource you requested was not found."));
								}

								case ApplicationException applicationException -> {
									statusCode = applicationException.getStatusCode();
									generalErrors.addAll(applicationException.getGeneralErrors());
									fieldErrors.putAll(applicationException.getFieldErrors());
									metadata.putAll(applicationException.getMetadata());
								}

								default -> {
									statusCode = 500;
									generalErrors.add(strings.get("An unexpected error occurred."));
									errorReporter.reportError(format("Unexpected error handling %s %s (request ID %s)",
											request.getHttpMethod(), request.getRawPath(), request.getId()), throwable);
								}
							}

							// Combine all the error messages into one field for easy access by clients
							Set<String> fieldErrorsSummary = new LinkedHashSet<>();

							for (List<String> fieldErrorValues : fieldErrors.values())
								fieldErrorsSummary.addAll(fieldErrorValues);

							String summary = format("%s %s",
									generalErrors.stream().collect(Collectors.joining(" ")),
									fieldErrorsSummary.stream().collect(Collectors.joining(" "))
							).trim();

							// Ensure there is always a summary
							if (summary.length() == 0)
								summary = strings.get("An unexpected error occurred.");

							// Collect all the error information into an object for transport over the wire
							ErrorResponse errorResponse = ErrorResponse.withSummary(summary)
									.generalErrors(generalErrors)
									.fieldErrors(fieldErrors)
									.metadata(metadata)
									.build();

							// Use Gson to turn the error response into JSON
							byte[] body = gson.toJson(errorResponse).getBytes(StandardCharsets.UTF_8);

							headers.put("Content-Type", List.of("application/json;charset=UTF-8"));

							return MarshaledResponse.withStatusCode(statusCode)
									.headers(headers)
									.body(body)
									.build();
						}).build();

		return new ApplicationConfigComponents(mcpEndpointRegistry,
				mcpAdmissionController, mcpSessionConfig,
				lifecycleObserver, requestInterceptor, requestBodyMarshaler,
				responseMarshaler,
				// Permit CORS for only the specified origins
				CorsAuthorizer.fromWhitelistedOrigins(
						configuration.getCorsWhitelistedOrigins()),
				// Use Google Guice when Soklet needs to vend instances
				injector::getInstance);
	}

	// JSON-RPC requests and session cleanup verify the same MCP bearer and account.
	private static <T> @NonNull T admitMcpRequest(@NonNull AccountService accountService,
			@NonNull ToyStoreOAuthIssuer oauthIssuer, @NonNull Request request,
			@NonNull BiFunction<McpAdmissionIdentity, Instant, T> accept, @NonNull Function<McpAdmissionRejection, T> reject) {
		BearerTokenResult credential = SokletBearer.bearerTokenResultFor(request);
		AccessTokenEvaluation evaluation = accountService.evaluateAccessToken(credential, Audience.MCP, Set.of(Scope.MCP_READ));
		if (evaluation instanceof AccessTokenEvaluation.AuthenticationFailed && credential instanceof BearerTokenResult.Present) {
			try {
				evaluation = oauthIssuer.evaluateAccessToken(request, credential);
			} catch (OAuthServerException unavailable) {
				return reject.apply(McpAdmissionRejection.withStatusCodeAndError(503,
						McpJsonRpcError.fromApplication(-31900, "Token validation is temporarily unavailable.")).build());
			}
		}
		return switch (evaluation) {
			case AccessTokenEvaluation.AuthenticationFailed ignored -> reject.apply(
					McpAdmissionRejection.withStatusCodeAndError(401,
									McpJsonRpcError.fromApplication(-31901, "Sorry, we could not authenticate you."))
								.addHeader("WWW-Authenticate", mcpChallenge(oauthIssuer, null)).build());
			case AccessTokenEvaluation.InsufficientScope ignored -> reject.apply(
					McpAdmissionRejection.withStatusCodeAndError(403,
									McpJsonRpcError.fromApplication(-31903, "Sorry, you are not authorized to perform this action."))
								.addHeader("WWW-Authenticate", mcpChallenge(oauthIssuer, BearerError.INSUFFICIENT_SCOPE)).build());
			case AccessTokenEvaluation.Authenticated authenticated -> {
				Account account = authenticated.account();
				String partitionKey = "account:" + account.accountId();
				yield accept.apply(McpAdmissionIdentity.withRateLimitPartitionKey(partitionKey)
						.authorizationPartitionKey(partitionKey).principal(account).build(), authenticated.expiresAt());
			}
		};
	}

	private static String mcpChallenge(ToyStoreOAuthIssuer issuer, @Nullable BearerError error) {
		BearerChallenge.Builder challenge = BearerChallenge.builder()
				.resourceMetadata(issuer.resourceMetadataUri())
				.allowInsecureLoopback(issuer.usesHttpLoopback())
				.scopes(List.of(Scope.MCP_READ.getWireValue()));
		if (error != null)
			challenge.error(error);
		return challenge.build().getHeaderValue();
	}

	private void configureMcpServerBuilder(
			McpServer.@NonNull Builder mcpServerBuilder,
			@NonNull Strings strings) {
		requireNonNull(mcpServerBuilder);
		requireNonNull(strings);

		mcpServerBuilder
				.corsAuthorizer(CorsAuthorizer.fromWhitelistedOrigins(
						this.configuration.getCorsWhitelistedOrigins()))
				// Catalog localization enables subscription support in Soklet, but
				// this request/response example does not grant live MCP subscriptions.
				.subscriptionAuthorizer(McpSubscriptionAuthorizer.denyAllInstance())
				.handlerInterceptor((context, features, continuation) -> {
					Account account = context.getAdmissionIdentity()
							.getPrincipal()
							.filter(Account.class::isInstance)
							.map(Account.class::cast)
							.orElseThrow(() -> new IllegalStateException(
									"An admitted Toy Store account is required."));
					CurrentContext currentContext = CurrentContext
							.withRequest(context.getRequest())
							.locale(account.locale())
							.timeZone(account.timeZone())
							.account(account)
							.build();

					try {
						return currentContext.run(() -> {
							try {
								return withMcpToolSummary(
										continuation.proceed());
							} catch (NotFoundException exception) {
								if (context.getOperationType()
										== McpOperationType.TOOLS_CALL)
									return McpCompleteResult.fromToolErrorText(
											strings.get("Toy not found."));
								throw exception;
							} catch (McpJsonRpcException exception) {
								if (context.getOperationType()
										== McpOperationType.TOOLS_CALL)
									return McpCompleteResult.fromToolErrorText(
											exception.getError().getMessage());
								throw exception;
							} catch (RuntimeException exception) {
								throw exception;
							} catch (Exception exception) {
								throw new CompletionException(exception);
							}
						});
					} catch (CompletionException exception) {
						if (exception.getCause() instanceof Exception cause)
							throw cause;
						throw exception;
					}
				})
				.skillVariantSelector(ToyStoreMcpSkills.catalogGuideSelector(strings))
				.localizer(McpLocalizer.withFallbackLocale(Locale.US,
						new ToyStoreMcpLocalizationContextProvider(strings))
						.build());
	}

	private record ApplicationConfigComponents(
			@NonNull McpEndpointRegistry mcpEndpointRegistry,
			@NonNull McpAdmissionController mcpAdmissionController,
			@NonNull McpSessionConfig mcpSessionConfig,
			@NonNull LifecycleObserver lifecycleObserver,
			@NonNull RequestInterceptor requestInterceptor,
			@NonNull RequestBodyMarshaler requestBodyMarshaler,
			@NonNull ResponseMarshaler responseMarshaler,
			@NonNull CorsAuthorizer corsAuthorizer,
			com.soklet.@NonNull InstanceProvider instanceProvider) {
		private ApplicationConfigComponents {
			requireNonNull(mcpEndpointRegistry);
			requireNonNull(mcpAdmissionController);
			requireNonNull(mcpSessionConfig);
			requireNonNull(lifecycleObserver);
			requireNonNull(requestInterceptor);
			requireNonNull(requestBodyMarshaler);
			requireNonNull(responseMarshaler);
			requireNonNull(corsAuthorizer);
			requireNonNull(instanceProvider);
		}
	}

	@NonNull
	private McpOperationResult withMcpToolSummary(
			@NonNull McpOperationResult result) {
		requireNonNull(result);
		if (!(result instanceof McpCompleteResult completeResult)
				|| !(completeResult.getPayload() instanceof McpToolOutput output)
				|| !output.getContent().isEmpty())
			return result;

		var structuredContent = output.getStructuredContent().orElse(null);
		if (!(structuredContent instanceof McpJsonObject object)
				|| !(object.find("summary").orElse(null)
				instanceof McpJsonString summary))
			return result;

		return completeResult.toBuilder()
				.payload(output.toBuilder()
						.content(java.util.List.of(McpTextContent.fromText(summary.getValue())))
						.build())
				.build();
	}

	@NonNull
	private static String insufficientScopeChallenge(@NonNull Set<@NonNull Scope> requiredScopes) {
		return BearerChallenge.builder()
				.error(BearerError.INSUFFICIENT_SCOPE)
				.scopes(requiredScopes.stream().map(Scope::getWireValue).sorted().toList())
				.build()
				.getHeaderValue();
	}

	private static final class InsufficientApiScopeException extends AuthorizationException {
		private final @NonNull Set<@NonNull Scope> requiredScopes;

		private InsufficientApiScopeException(@NonNull Set<@NonNull Scope> requiredScopes) {
			this.requiredScopes = Set.copyOf(requiredScopes);
		}
	}

	// Explicitly provide this so it can be injected directly, e.g. to ToyService for broadcasting Server-Sent Events
	@NonNull
	@Provides
	@Singleton
	public SseServer provideSseServer() {
		SseServer sseServer = this.configuredSseServer;
		if (sseServer == null)
			throw new IllegalStateException(
					"Soklet configuration must be created before SseServer injection.");
		return sseServer;
	}

	// What context is bound to the current execution scope?
	@NonNull
	@Provides
	public CurrentContext provideCurrentContext() {
		return CurrentContext.get();
	}

	// Provides a way to talk to a relational database
	@NonNull
	@Provides
	@Singleton
	public Database provideDatabase(@NonNull Injector injector) {
		requireNonNull(injector);

		// Example in-memory datasource for HSQLDB.
		// Each App instance gets its own isolated database to support parallel test execution in the same JVM instance
		JDBCDataSource dataSource = new JDBCDataSource();
		dataSource.setUrl(format("jdbc:hsqldb:mem:%s", UUID.randomUUID()));
		dataSource.setUser("sa");
		dataSource.setPassword("");

		// Use Pyranid to simplify JDBC operations
		return Database.with(dataSource, DatabaseType.GENERIC)
				// Use Google Guice when Pyranid needs to vend instances
				.instanceProvider(new InstanceProvider() {
					@Override
					@NonNull
					public <T> T provide(@NonNull StatementContext<T> statementContext,
															 @NonNull Class<T> instanceType) {
						return injector.getInstance(instanceType);
					}
				})
				.statementLogger(new StatementLogger() {
					@NonNull
					private final Logger logger = LoggerFactory.getLogger("com.soklet.toystore.StatementLogger");

					@Override
					public void log(@NonNull StatementLog statementLog) {
						if (logger.isTraceEnabled())
							logger.trace("SQL took {}ms:\n{}\nParameters: {}", format("%.2f", statementLog.getTotalDuration().toNanos() / 1000000.0),
									statementLog.getStatementContext().getStatement().getSql().stripIndent().trim(),
									statementLog.getStatementContext().getParameters());
					}
				})
				.build();
	}

	// Provides context-aware localization
	@NonNull
	@Provides
	@Singleton
	public Strings provideStrings(@NonNull Provider<CurrentContext> currentContextProvider) {
		requireNonNull(currentContextProvider);

		return Strings.withFallbackLocale(Locale.forLanguageTag("en-US"))
				.localizedStringSupplier(() -> LocalizedStringLoader.loadFromFilesystem(Paths.get("strings")))
				.localeSupplier((LocaleMatcher localeMatcher) -> {
					// Using the current context's preferred locale as a hint, pick the best-matching strings file
					Locale locale = currentContextProvider.get().getLocale();
					return localeMatcher.bestMatchFor(locale);
				})
				.build();
	}

	@NonNull
	@Provides
	@Singleton
	public PasswordHasher providePasswordHasher() {
		// This demo runs one App per JVM. Bound simultaneous work to 128 MiB.
		return PasswordHasher.withArgon2id(Argon2idParameters.fromCosts(65_536, 3, 4))
				.workGate(PasswordWorkGate.fromInMemoryLimits(2, 131_072))
				.build();
	}

	@NonNull
	@Provides
	@Singleton
	public SecretsManager provideSecretsManager(@NonNull Configuration configuration) {
		requireNonNull(configuration);

		SecretsManager secretsManager = null;

		switch (configuration.getSecretsManagerType()) {
			case MOCK -> secretsManager = new MockSecretsManager();
			case REAL ->
					throw new IllegalStateException(format("Need to create a real %s implementation", SecretsManager.class.getSimpleName()));
		}

		return secretsManager;
	}

	@NonNull
	@Provides
	@Singleton
	public CreditCardProcessor provideCreditCardProcessor(@NonNull Configuration configuration) {
		requireNonNull(configuration);

		CreditCardProcessor creditCardProcessor = null;

		switch (configuration.getCreditCardProcessorType()) {
			case MOCK -> creditCardProcessor = new MockCreditCardProcessor();
			case REAL ->
					throw new IllegalStateException(format("Need to create a real %s implementation", CreditCardProcessor.class.getSimpleName()));
		}

		return creditCardProcessor;
	}

	@NonNull
	@Provides
	@Singleton
	public ErrorReporter provideErrorReporter(@NonNull Configuration configuration) {
		requireNonNull(configuration);

		ErrorReporter errorReporter = null;

		switch (configuration.getErrorReporterType()) {
			case MOCK -> errorReporter = new MockErrorReporter();
			case REAL ->
					throw new IllegalStateException(format("Need to create a real %s implementation", ErrorReporter.class.getSimpleName()));
		}

		return errorReporter;
	}

	// Supports "complex" types to/from JSON: Locale, ZoneId, Instant, YearMonth
	@NonNull
	@Provides
	@Singleton
	public Gson provideGson() {
		GsonBuilder gsonBuilder = new GsonBuilder()
				.setPrettyPrinting()
				.disableHtmlEscaping()
				// Support `Locale` type for handling locales
				.registerTypeAdapter(Locale.class, new TypeAdapter<Locale>() {
					@Override
					public void write(@NonNull JsonWriter jsonWriter,
														@NonNull Locale locale) throws IOException {
						jsonWriter.value(locale.toLanguageTag());
					}

					@Override
					@NonNull
					public Locale read(@NonNull JsonReader jsonReader) throws IOException {
						return Locale.forLanguageTag(jsonReader.nextString());
					}
				})
				// Support `ZoneId` type for handling timezones
				.registerTypeHierarchyAdapter(ZoneId.class, new TypeAdapter<ZoneId>() {
					@Override
					public void write(@NonNull JsonWriter jsonWriter,
														@NonNull ZoneId zoneId) throws IOException {
						jsonWriter.value(zoneId.getId());
					}

					@Override
					@Nullable
					public ZoneId read(@NonNull JsonReader jsonReader) throws IOException {
						return ZoneId.of(jsonReader.nextString());
					}
				})
				// Support `Currency` type for handling ISO currency codes
				.registerTypeAdapter(Currency.class, new TypeAdapter<Currency>() {
					@Override
					public void write(@NonNull JsonWriter jsonWriter,
														@NonNull Currency currency) throws IOException {
						jsonWriter.value(currency.getCurrencyCode());
					}

					@Override
					@Nullable
					public Currency read(@NonNull JsonReader jsonReader) throws IOException {
						String code = jsonReader.nextString();
						try {
							return Currency.getInstance(code);
						} catch (IllegalArgumentException ignored) {
							return null;
						}
					}
				})
				// Use ISO formatting for Instants
				.registerTypeAdapter(Instant.class, new TypeAdapter<Instant>() {
					@Override
					public void write(@NonNull JsonWriter jsonWriter,
														@NonNull Instant instant) throws IOException {
						jsonWriter.value(instant.toString());
					}

					@Override
					@Nullable
					public Instant read(@NonNull JsonReader jsonReader) throws IOException {
						return Instant.parse(jsonReader.nextString());
					}
				})
				// Use ISO formatting for YearMonths
				.registerTypeAdapter(YearMonth.class, new TypeAdapter<YearMonth>() {
					@Override
					public void write(@NonNull JsonWriter jsonWriter,
														@NonNull YearMonth yearMonth) throws IOException {
						jsonWriter.value(yearMonth.toString());
					}

					@Override
					@Nullable
					public YearMonth read(@NonNull JsonReader jsonReader) throws IOException {
						return YearMonth.parse(jsonReader.nextString());
					}
				});

		return gsonBuilder.create();
	}

	@Override
	protected void configure() {
		// Tells Guice to set up assisted injection for factories
		// See https://github.com/google/guice/wiki/AssistedInject
		install(new FactoryModuleBuilder().build(AccountResponseFactory.class));
		install(new FactoryModuleBuilder().build(ToyResponseFactory.class));
		install(new FactoryModuleBuilder().build(PurchaseResponseFactory.class));
	}

	// Tuple to hold localization information
	private record Localization(@NonNull Locale locale,
															@NonNull ZoneId timeZone) {
		public Localization {
			requireNonNull(locale);
			requireNonNull(timeZone);
		}
	}
}
