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

package com.soklet.toystore.resource;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.soklet.HttpMethod;
import com.soklet.MarshaledResponse;
import com.soklet.MarshaledResponseBody;
import com.soklet.Request;
import com.soklet.SokletSimulator;
import com.soklet.SseRequestResult;
import com.soklet.toystore.App;
import com.soklet.toystore.Configuration;
import com.soklet.toystore.CurrentContext;
import com.soklet.toystore.model.api.request.AccountAuthenticateRequest;
import com.soklet.toystore.model.auth.AccessTokens.Audience;
import com.soklet.toystore.model.auth.AccessTokens.Scope;
import com.soklet.toystore.service.AccountService;
import com.soklet.toystore.service.AccountService.AuthenticatedAccount;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.annotation.concurrent.ThreadSafe;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.soklet.toystore.TestMarshaledResponses.responseBodyAsString;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class IndexResourceTests {
	@Test
	public void indexPageRestrictsScriptExecutionAndFraming() throws IOException {
		MarshaledResponse response = new IndexResource().indexPage();
		Assertions.assertEquals(200, response.getStatusCode());
		Assertions.assertEquals(List.of(
				"script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"),
				response.getHeaders().get("Content-Security-Policy"));
	}

	@Test
	public void bearerDenialsDistinguishCredentialsScopesAndRoles() {
		App app = new App(new Configuration("local"));
		String customerToken = authenticate(app, "customer@soklet.com", "customer-password").accessToken();
		AuthenticatedAccount admin = authenticate(app, "admin@soklet.com", "administrator-password");
		AccountService accountService = app.getInjector().getInstance(AccountService.class);
		String readOnlyToken = accountService.issueAccessToken(admin.account(), Duration.ofMinutes(1),
				Audience.API, Set.of(Scope.API_READ));
		String writeOnlyToken = accountService.issueAccessToken(admin.account(), Duration.ofMinutes(1),
				Audience.API, Set.of(Scope.API_WRITE));
		Logger lifecycleLogger = (Logger) LoggerFactory.getLogger("com.soklet.toystore.LifecycleObserver");
		ListAppender<ILoggingEvent> events = new ListAppender<>();
		events.start();
		lifecycleLogger.addAppender(events);

		try {
			SokletSimulator.run(app.createSimulatorConfig(), simulator -> {
				for (Request unauthorized : List.of(
						Request.withPath(HttpMethod.GET, "/metrics")
								.queryParameters(Map.of("sse-access-token", List.of("secret-sentinel"))).build(),
						Request.withPath(HttpMethod.GET, "/metrics")
								.headers(Map.of("Authorization", List.of("Bearer invalid-token"))).build())) {
					MarshaledResponse response = simulator.performHttpRequest(unauthorized).getMarshaledResponse();
					Assertions.assertEquals(401, response.getStatusCode());
					Assertions.assertEquals(List.of("Bearer"), response.getHeaders().get("WWW-Authenticate"));
				}

				MarshaledResponse scopeDeniedOnRead = simulator.performHttpRequest(
						Request.withPath(HttpMethod.GET, "/metrics")
								.headers(Map.of("Authorization", List.of("Bearer " + writeOnlyToken))).build())
						.getMarshaledResponse();
				Assertions.assertEquals(403, scopeDeniedOnRead.getStatusCode());
				Assertions.assertEquals(List.of("Bearer error=\"insufficient_scope\", scope=\"api:read\""),
						scopeDeniedOnRead.getHeaders().get("WWW-Authenticate"));

				MarshaledResponse scopeDeniedOnWrite = simulator.performHttpRequest(
						Request.withPath(HttpMethod.POST, "/accounts/mcp-access-token")
								.headers(Map.of("Authorization", List.of("Bearer " + readOnlyToken))).build())
						.getMarshaledResponse();
				Assertions.assertEquals(403, scopeDeniedOnWrite.getStatusCode());
				Assertions.assertEquals(List.of("Bearer error=\"insufficient_scope\", scope=\"api:write\""),
						scopeDeniedOnWrite.getHeaders().get("WWW-Authenticate"));

				MarshaledResponse roleDenied = simulator.performHttpRequest(
						Request.withPath(HttpMethod.GET, "/metrics")
								.headers(Map.of("Authorization", List.of("Bearer " + customerToken))).build())
						.getMarshaledResponse();
				Assertions.assertEquals(403, roleDenied.getStatusCode());
				Assertions.assertFalse(roleDenied.getHeaders().containsKey("WWW-Authenticate"));

				int authorizedStatus = simulator.performHttpRequest(
						Request.withPath(HttpMethod.GET, "/metrics")
								.headers(Map.of("Authorization", List.of("Bearer " + readOnlyToken))).build())
						.getMarshaledResponse().getStatusCode();
				Assertions.assertTrue(authorizedStatus == 200 || authorizedStatus == 204);

				Request publicRequest = Request.withPath(HttpMethod.POST, "/accounts/authenticate")
						.headers(Map.of("Accept-Language", List.of("de-DE")))
						.body("{}".getBytes(StandardCharsets.UTF_8)).build();
				MarshaledResponse anonymous = simulator.performHttpRequest(publicRequest).getMarshaledResponse();
				MarshaledResponse optionalCredential = simulator.performHttpRequest(publicRequest.copy()
						.headers(Map.of("Accept-Language", List.of("de-DE"),
								"Authorization", List.of("Bearer " + readOnlyToken))).finish()).getMarshaledResponse();
				Assertions.assertEquals(422, anonymous.getStatusCode());
				Assertions.assertEquals(anonymous.getStatusCode(), optionalCredential.getStatusCode());
				Assertions.assertEquals(responseBodyAsString(anonymous), responseBodyAsString(optionalCredential));
				Assertions.assertFalse(optionalCredential.getHeaders().containsKey("WWW-Authenticate"));

				SseRequestResult.RequestFailed sseFailure = Assertions.assertInstanceOf(SseRequestResult.RequestFailed.class,
						simulator.performSseRequest(Request.withPath(HttpMethod.GET, "/toys/event-source").build()));
				MarshaledResponse sseResponse = sseFailure.getHttpRequestResult().getMarshaledResponse();
				Assertions.assertEquals(401, sseResponse.getStatusCode());
				Assertions.assertFalse(sseResponse.getHeaders().containsKey("WWW-Authenticate"));
			});
		} finally {
			lifecycleLogger.detachAppender(events);
			events.stop();
		}
		Assertions.assertTrue(events.list.stream().anyMatch(event ->
				event.getFormattedMessage().equals("Request authorization denied (HTTP 401)")
					&& event.getThrowableProxy() == null));
		Assertions.assertFalse(events.list.stream().anyMatch(event ->
				event.getThrowableProxy() != null
					&& (event.getThrowableProxy().getClassName().contains("AuthenticationException")
						|| event.getThrowableProxy().getClassName().contains("AuthorizationException")
						|| event.getThrowableProxy().getClassName().contains("InsufficientApiScopeException"))));
		Assertions.assertTrue(events.list.stream().noneMatch(event ->
				event.getFormattedMessage().contains("secret-sentinel")));
	}

	private AuthenticatedAccount authenticate(App app, String emailAddress, String password) {
		AccountService accountService = app.getInjector().getInstance(AccountService.class);
		return CurrentContext.with(Locale.US, ZoneId.of("UTC")).build().run(() ->
				accountService.authenticateAccount(new AccountAuthenticateRequest(emailAddress, password)));
	}

	@Test
	public void staticFileUsesStaticFilesHelper() throws IOException {
		IndexResource indexResource = new IndexResource();

		MarshaledResponse cssResponse = indexResource.staticFile(Request.fromPath(HttpMethod.GET, "/static/css/demo.css"), "css/demo.css");
		Assertions.assertEquals(200, cssResponse.getStatusCode());
		Assertions.assertEquals(List.of("text/css; charset=UTF-8"), cssResponse.getHeaders().get("Content-Type"));
		Assertions.assertEquals(List.of("bytes"), cssResponse.getHeaders().get("Accept-Ranges"));
		Assertions.assertTrue(cssResponse.getHeaders().containsKey("ETag"));
		Assertions.assertTrue(cssResponse.getHeaders().containsKey("Last-Modified"));
		MarshaledResponseBody.SecureFile body = Assertions.assertInstanceOf(
				MarshaledResponseBody.SecureFile.class, cssResponse.getBody().orElseThrow());
		byte[] expected = Files.readAllBytes(Path.of("web/static/css/demo.css"));
		Assertions.assertEquals(0L, body.getOffset());
		Assertions.assertEquals((long) expected.length, body.getCount());
		try (SeekableByteChannel channel = body.openChannel()) {
			channel.position(body.getOffset());
			ByteBuffer actual = ByteBuffer.allocate(Math.toIntExact(body.getCount()));
			while (actual.hasRemaining())
				Assertions.assertTrue(channel.read(actual) > 0, "The approved static body must be complete.");
			Assertions.assertArrayEquals(expected, actual.array());
		}

		MarshaledResponse missingResponse = indexResource.staticFile(Request.fromPath(HttpMethod.GET, "/static/missing.css"), "missing.css");
		Assertions.assertEquals(404, missingResponse.getStatusCode());
	}
}
