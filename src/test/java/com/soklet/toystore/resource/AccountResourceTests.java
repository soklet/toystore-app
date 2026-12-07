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

import com.google.gson.Gson;
import com.soklet.HttpMethod;
import com.soklet.MarshaledResponse;
import com.soklet.Request;
import com.soklet.SokletSimulator;
import com.soklet.toystore.App;
import com.soklet.toystore.AppModule;
import com.soklet.toystore.Configuration;
import com.soklet.toystore.CurrentContext;
import com.soklet.toystore.model.api.request.AccountAuthenticateRequest;
import com.soklet.toystore.model.api.response.AccountResponse;
import com.soklet.toystore.model.db.Account;
import com.soklet.toystore.model.db.Role.RoleId;
import com.soklet.toystore.resource.AccountResource.AccountAuthenticateReponseHolder;
import com.soklet.toystore.resource.AccountResource.McpAccessTokenResponseHolder;
import com.soklet.toystore.resource.AccountResource.SseAccessTokenResponseHolder;
import com.soklet.toystore.service.AccountService.AuthenticatedAccount;
import com.soklet.toystore.util.Formatter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static com.soklet.toystore.TestMarshaledResponses.responseBodyAsString;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class AccountResourceTests {
	@Test
	public void credentialsAreRedactedFromDiagnosticsAndTokensAreSerializedForClients() {
		String passwordHash = "stored-password-hash-for-test";
		String token = "credential-for-test";
		Account account = new Account(UUID.randomUUID(), RoleId.CUSTOMER, "Customer", "customer@example.com",
				passwordHash, ZoneId.of("UTC"), Locale.US, Instant.EPOCH);
		var authenticated = new AuthenticatedAccount(account, token);
		var publicAccount = new AccountResponse(() -> CurrentContext.withAccount(account).build(), new Formatter(), account);
		var login = new AccountAuthenticateReponseHolder(token, publicAccount);
		var sse = new SseAccessTokenResponseHolder(token);
		var mcp = new McpAccessTokenResponseHolder(token);

		for (Object result : List.of(authenticated, login, sse, mcp)) {
			Assertions.assertFalse(result.toString().contains(token));
			Assertions.assertFalse(result.toString().contains(passwordHash));
		}

		Gson gson = new AppModule(new Configuration("local")).provideGson();
		var loginJson = gson.toJsonTree(login).getAsJsonObject();
		Assertions.assertEquals(token, loginJson.get("authenticationToken").getAsString());
		Assertions.assertEquals(account.accountId().toString(), loginJson.getAsJsonObject("account").get("accountId").getAsString());
		Assertions.assertFalse(loginJson.getAsJsonObject("account").has("passwordHash"));
		Assertions.assertEquals(token, gson.toJsonTree(sse).getAsJsonObject().get("accessToken").getAsString());
		Assertions.assertEquals(token, gson.toJsonTree(mcp).getAsJsonObject().get("accessToken").getAsString());
	}

	@Test
	public void testAuthenticate() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);

		SokletSimulator.run(app.createSimulatorConfig(), (simulator -> {
			// Correct email/password
			String requestBodyJson = gson.toJson(new AccountAuthenticateRequest("admin@soklet.com", "administrator-password"));

			Request request = Request.withPath(HttpMethod.POST, "/accounts/authenticate")
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			MarshaledResponse marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			String responseBody = responseBodyAsString(marshaledResponse);
			AccountAuthenticateReponseHolder response = gson.fromJson(responseBody, AccountAuthenticateReponseHolder.class);

			Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Bad status code");
			Assertions.assertEquals("admin@soklet.com", response.account().getEmailAddress().get(), "Email doesn't match");

			Request blankPassword = Request.withPath(HttpMethod.POST, "/accounts/authenticate")
					.body(gson.toJson(new AccountAuthenticateRequest("admin@soklet.com", " \u00a0"))
							.getBytes(StandardCharsets.UTF_8)).build();
			Assertions.assertEquals(422, simulator.performHttpRequest(blankPassword).getMarshaledResponse().getStatusCode());

			// Existing account with an incorrect password has the same public rejection.
			Request wrongPassword = Request.withPath(HttpMethod.POST, "/accounts/authenticate")
					.body(gson.toJson(new AccountAuthenticateRequest("admin@soklet.com", "wrong-password"))
							.getBytes(StandardCharsets.UTF_8)).build();
			Assertions.assertEquals(401, simulator.performHttpRequest(wrongPassword).getMarshaledResponse().getStatusCode());

			// Incorrect email/password
			requestBodyJson = gson.toJson(new AccountAuthenticateRequest("fake@soklet.com", "fake"));

			request = Request.withPath(HttpMethod.POST, "/accounts/authenticate")
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(401, marshaledResponse.getStatusCode().intValue(), "Bad status code");
		}));
	}
}
