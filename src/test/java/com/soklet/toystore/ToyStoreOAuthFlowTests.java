/*
 * Copyright 2026 Revetware LLC.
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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.soklet.HttpMethod;
import com.soklet.MarshaledResponse;
import com.soklet.McpSimulationResponse;
import com.soklet.McpStreamTerminationReason;
import com.soklet.Request;
import com.soklet.ResponseCookie;
import com.soklet.Simulator;
import com.soklet.SokletSimulator;
import com.soklet.toystore.model.api.request.AccountAuthenticateRequest;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.soklet.toystore.TestMarshaledResponses.responseBodyAsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToyStoreOAuthFlowTests {
	private static final String HTTP_AUTHORITY = "127.0.0.1:8080";
	private static final String MCP_AUTHORITY = "127.0.0.1:8082";
	private static final String HTTP_ORIGIN = "http://" + HTTP_AUTHORITY;
	private static final String MCP_RESOURCE = "http://" + MCP_AUTHORITY + "/mcp";
	private static final String RESOURCE_METADATA = "/.well-known/oauth-protected-resource/mcp";
	private static final String REDIRECT = "http://127.0.0.1:9443/oauth/callback";
	private static final String CLIENT = "toy-store-mcp";
	private static final String EMAIL = "customer@soklet.com";
	private static final String PASSWORD = "customer-password";
	private static final String VERIFIER = "toy-store-test-verifier-0123456789-ABCDEFGHIJKLMNOPQRSTUVWXYZ";
	private static final String STATE = "toy-store-oauth-test-state";
	private static final String MCP_VERSION = "2025-11-25";
	private static final Duration MCP_WAIT = Duration.ofSeconds(5);
	private static final Pattern INPUT = Pattern.compile("<input\\b[^>]*>");
	private static final Pattern TICKET = Pattern.compile("\\bvalue=\"([A-Za-z0-9_-]+)\"");
	private static final String INITIALIZE = """
			{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
			"capabilities":{},"clientInfo":{"name":"toy-store-oauth-test","version":"1"}}}
			""";

	@Test
	@Timeout(30)
	void publicClientDiscoversAuthorizesAndRevokesMcpAccess() throws Exception {
		App app = new App(new Configuration("local", Map.of()));
		String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
				MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));
		List<String> credentials = new ArrayList<>(List.of(PASSWORD, VERIFIER));
		Logger applicationLogger = (Logger) LoggerFactory.getLogger("com.soklet.toystore");
		ListAppender<ILoggingEvent> events = new ListAppender<>();
		events.start();
		applicationLogger.addAppender(events);
		try {
			SokletSimulator.run(app.createSimulatorConfig(), simulator -> {
				var anonymous = mcp(simulator, null, null, INITIALIZE);
				assertEquals(401, anonymous.getStatusCode());
				String bearerChallenge = anonymous.getHeaders().get("WWW-Authenticate").getFirst();
				assertTrue(bearerChallenge.startsWith("Bearer "));
				assertTrue(bearerChallenge.contains("resource_metadata=\"" + HTTP_ORIGIN + RESOURCE_METADATA + "\""));

				JsonObject resource = json(http(simulator, HttpMethod.GET, RESOURCE_METADATA, Map.of(), null), 200);
				assertEquals(MCP_RESOURCE, resource.get("resource").getAsString());
				assertEquals(HTTP_ORIGIN, resource.getAsJsonArray("authorization_servers").get(0).getAsString());
				assertEquals("mcp:read", resource.getAsJsonArray("scopes_supported").get(0).getAsString());

				JsonObject issuer = json(http(simulator, HttpMethod.GET, "/.well-known/oauth-authorization-server", Map.of(), null), 200);
				assertEquals(HTTP_ORIGIN, issuer.get("issuer").getAsString());
				assertEquals(HTTP_ORIGIN + "/oauth/authorize", issuer.get("authorization_endpoint").getAsString());
				assertEquals(HTTP_ORIGIN + "/oauth/token", issuer.get("token_endpoint").getAsString());
				assertEquals(HTTP_ORIGIN + "/oauth/revoke", issuer.get("revocation_endpoint").getAsString());
				assertTrue(issuer.getAsJsonArray("code_challenge_methods_supported").asList().stream()
						.anyMatch(method -> method.getAsString().equals("S256")));

				var authorizationFields = new LinkedHashMap<>(Map.of(
						"response_type", "code", "client_id", CLIENT, "redirect_uri", "http://127.0.0.1:9443/other",
						"resource", MCP_RESOURCE, "scope", "mcp:read", "state", STATE,
						"code_challenge", challenge, "code_challenge_method", "S256"));
				var invalidRedirect = http(simulator, HttpMethod.GET, "/oauth/authorize?" + form(authorizationFields), Map.of(), null);
				assertEquals(400, invalidRedirect.getStatusCode());
				assertFalse(invalidRedirect.getHeaders().containsKey("Location"));

				authorizationFields.put("redirect_uri", REDIRECT);
				var authorization = http(simulator, HttpMethod.GET, "/oauth/authorize?" + form(authorizationFields), Map.of(), null);
				assertEquals(200, authorization.getStatusCode());
				assertTrue(header(authorization, "Content-Type").startsWith("text/html"));
				assertTrue(header(authorization, "Cache-Control").contains("no-store"));
				var browser = authorization.getCookies().stream()
						.filter(cookie -> cookie.getName().equals("toystore_oauth_browser")).findFirst().orElseThrow();
				assertTrue(browser.getHttpOnly());
				assertEquals(ResponseCookie.SameSite.STRICT, browser.getSameSite().orElseThrow());
				assertEquals("/oauth/authorize", browser.getPath().orElseThrow());
				String browserNonce = browser.getValue().orElseThrow();
				String html = responseBodyAsString(authorization);
				String interaction = hiddenInput(html, "interaction");
				String csrf = hiddenInput(html, "csrf");
				credentials.addAll(List.of(browserNonce, interaction, csrf));
				assertFalse(html.contains(PASSWORD));
				assertTrue(html.contains(REDIRECT));

				var consent = Map.of("interaction", interaction, "csrf", csrf, "email", EMAIL,
						"password", PASSWORD, "decision", "approve");
				String browserCookie = browser.getName() + "=" + browserNonce;
				assertEquals(403, postForm(simulator, "/oauth/authorize",
						Map.of("Origin", List.of(HTTP_ORIGIN)), consent).getStatusCode());
				assertEquals(403, postForm(simulator, "/oauth/authorize",
						Map.of("Origin", List.of("http://localhost:8080"), "Cookie", List.of(browserCookie)),
						consent).getStatusCode());
				var approval = postForm(simulator, "/oauth/authorize",
						Map.of("Origin", List.of(HTTP_ORIGIN), "Cookie", List.of(browserCookie)), consent);
				assertEquals(303, approval.getStatusCode());
				assertEquals("no-referrer", header(approval, "Referrer-Policy"));
				URI callback = URI.create(header(approval, "Location"));
				assertEquals("http", callback.getScheme());
				assertEquals("127.0.0.1:9443", callback.getRawAuthority());
				assertEquals("/oauth/callback", callback.getRawPath());
				Map<String, String> callbackParameters = parameters(callback.getRawQuery());
				assertEquals(STATE, callbackParameters.get("state"));
				String code = callbackParameters.get("code");
				assertTrue(code != null && !code.isBlank(), "Authorization should return a code");
				credentials.add(code);

				var tokenResponse = postForm(simulator, "/oauth/token", Map.of(), Map.of(
						"grant_type", "authorization_code", "client_id", CLIENT,
						"redirect_uri", REDIRECT, "resource", MCP_RESOURCE, "code", code, "code_verifier", VERIFIER));
				JsonObject token = json(tokenResponse, 200);
				assertEquals("Bearer", token.get("token_type").getAsString());
				assertTrue(header(tokenResponse, "Cache-Control").contains("no-store"));
				String accessToken = token.get("access_token").getAsString();
				String refreshToken = token.get("refresh_token").getAsString();
				assertFalse(accessToken.isBlank());
				assertFalse(refreshToken.isBlank());
				credentials.addAll(List.of(accessToken, refreshToken));
				assertEquals(401, http(simulator, HttpMethod.GET, "/metrics",
						Map.of("Authorization", List.of("Bearer " + accessToken)), null).getStatusCode());

				var initialized = mcp(simulator, accessToken, null, INITIALIZE);
				assertEquals(200, initialized.getStatusCode());
				assertEquals(MCP_VERSION, mcpResult(initialized).get("protocolVersion").getAsString());
				String sessionId = initialized.getHeaders().get("Mcp-Session-Id").getFirst();
				assertEquals(202, mcp(simulator, accessToken, sessionId,
						"{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").getStatusCode());
				var tools = mcp(simulator, accessToken, sessionId,
						"{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
				assertEquals(200, tools.getStatusCode());
				assertTrue(mcpResult(tools).getAsJsonArray("tools").asList().stream()
						.anyMatch(tool -> tool.getAsJsonObject().get("name").getAsString().equals("list_toys")));

				var refreshed = json(postForm(simulator, "/oauth/token", Map.of(), Map.of(
						"grant_type", "refresh_token", "client_id", CLIENT,
						"resource", MCP_RESOURCE, "refresh_token", refreshToken)), 200);
				String renewedAccessToken = refreshed.get("access_token").getAsString();
				String rotatedRefreshToken = refreshed.get("refresh_token").getAsString();
				assertFalse(renewedAccessToken.isBlank() || renewedAccessToken.equals(accessToken));
				assertFalse(rotatedRefreshToken.isBlank() || rotatedRefreshToken.equals(refreshToken));
				credentials.addAll(List.of(renewedAccessToken, rotatedRefreshToken));
				assertEquals(200, mcp(simulator, renewedAccessToken, null, INITIALIZE).getStatusCode());

				var revoked = postForm(simulator, "/oauth/revoke", Map.of(),
						Map.of("client_id", CLIENT, "token", renewedAccessToken, "token_type_hint", "access_token"));
				assertEquals(200, revoked.getStatusCode());
				assertEquals(401, mcp(simulator, renewedAccessToken, null, INITIALIZE).getStatusCode());

				// Existing demo tokens still admit MCP requests after the OAuth grant is revoked.
				String loginBody = app.getInjector().getInstance(Gson.class).toJson(new AccountAuthenticateRequest(EMAIL, PASSWORD));
				var login = http(simulator, HttpMethod.POST, "/accounts/authenticate",
						Map.of("Content-Type", List.of("application/json")), loginBody);
				String demoApiToken = json(login, 200).get("authenticationToken").getAsString();
				var demoTokenResponse = http(simulator, HttpMethod.POST, "/accounts/mcp-access-token",
						Map.of("Authorization", List.of("Bearer " + demoApiToken)), null);
				String demoMcpToken = json(demoTokenResponse, 200).get("accessToken").getAsString();
				credentials.addAll(List.of(demoApiToken, demoMcpToken));
				assertEquals(200, mcp(simulator, demoMcpToken, null, INITIALIZE).getStatusCode());
			});
		} finally {
			applicationLogger.detachAppender(events);
			events.stop();
		}
		assertTrue(events.list.stream().noneMatch(event -> credentials.stream()
				.anyMatch(credential -> event.getFormattedMessage().contains(credential))), "OAuth flow logged a credential");
	}

	private static MarshaledResponse postForm(Simulator simulator, String path,
			Map<String, List<String>> headers, Map<String, String> fields) {
		var formHeaders = new LinkedHashMap<>(headers);
		formHeaders.put("Content-Type", List.of("application/x-www-form-urlencoded"));
		return http(simulator, HttpMethod.POST, path, formHeaders, form(fields));
	}

	private static MarshaledResponse http(Simulator simulator, HttpMethod method, String path,
			Map<String, List<String>> fields, @Nullable String body) {
		var headers = new LinkedHashMap<>(fields);
		headers.put("Host", List.of(HTTP_AUTHORITY));
		var request = Request.withRawUrl(method, path).headers(headers);
		if (body != null)
			request.body(body.getBytes(StandardCharsets.UTF_8));
		return simulator.performHttpRequest(request.build()).getMarshaledResponse();
	}

	private static McpSimulationResponse mcp(Simulator simulator, @Nullable String token,
			@Nullable String sessionId, String body) {
		Map<String, List<String>> headers = new LinkedHashMap<>(Map.of(
				"Host", List.of(MCP_AUTHORITY), "Accept", List.of("application/json, text/event-stream"),
				"Content-Type", List.of("application/json")));
		if (token != null)
			headers.put("Authorization", List.of("Bearer " + token));
		if (sessionId != null) {
			headers.put("Mcp-Session-Id", List.of(sessionId));
			headers.put("MCP-Protocol-Version", List.of(MCP_VERSION));
		}
		var request = Request.withPath(HttpMethod.POST, "/mcp").headers(headers)
				.body(body.getBytes(StandardCharsets.UTF_8)).build();
		try (var exchange = simulator.startMcpRequest(request)) {
			var response = exchange.awaitResponse(MCP_WAIT).orElseThrow();
			assertEquals(McpStreamTerminationReason.COMPLETED, exchange.awaitCompletion(MCP_WAIT).orElseThrow().getReason());
			return response;
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new AssertionError(interrupted);
		}
	}

	private static JsonObject mcpResult(McpSimulationResponse response) {
		String body = new String(response.getBody().orElseThrow(), StandardCharsets.UTF_8);
		return JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("result");
	}

	private static JsonObject json(MarshaledResponse response, int status) {
		assertEquals(status, response.getStatusCode());
		assertTrue(header(response, "Content-Type").startsWith("application/json"));
		return JsonParser.parseString(responseBodyAsString(response)).getAsJsonObject();
	}

	private static String header(MarshaledResponse response, String name) {
		var values = response.getHeaders().getOrDefault(name, List.of());
		assertEquals(1, values.size(), () -> "Expected exactly one " + name + " header");
		return values.getFirst();
	}

	private static String hiddenInput(String html, String name) {
		var inputs = INPUT.matcher(html);
		while (inputs.find()) {
			String input = inputs.group();
			if (input.contains("type=\"hidden\"") && input.contains("name=\"" + name + "\"")) {
				var value = TICKET.matcher(input);
				assertTrue(value.find(), () -> "Missing value for " + name);
				return value.group(1);
			}
		}
		throw new AssertionError("Missing hidden input " + name);
	}

	private static String form(Map<String, String> fields) {
		return fields.entrySet().stream()
				.map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
						+ URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
				.collect(Collectors.joining("&"));
	}

	private static Map<String, String> parameters(String query) {
		Map<String, String> parameters = new LinkedHashMap<>();
		for (String pair : query.split("&")) {
			String[] entry = pair.split("=", 2);
			parameters.put(URLDecoder.decode(entry[0], StandardCharsets.UTF_8),
					URLDecoder.decode(entry[1], StandardCharsets.UTF_8));
		}
		return parameters;
	}
}
