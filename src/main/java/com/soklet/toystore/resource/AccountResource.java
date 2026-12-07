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

import com.google.inject.Inject;
import com.google.inject.Provider;
import com.soklet.annotation.POST;
import com.soklet.annotation.RequestBody;
import com.soklet.toystore.Configuration;
import com.soklet.toystore.CurrentContext;
import com.soklet.toystore.annotation.AuthorizationRequired;
import com.soklet.toystore.model.api.request.AccountAuthenticateRequest;
import com.soklet.toystore.model.api.response.AccountResponse;
import com.soklet.toystore.model.api.response.AccountResponse.AccountResponseFactory;
import com.soklet.toystore.model.auth.AccessTokens.Audience;
import com.soklet.toystore.model.auth.AccessTokens.Scope;
import com.soklet.toystore.model.db.Account;
import com.soklet.toystore.service.AccountService;
import com.soklet.toystore.service.AccountService.AuthenticatedAccount;
import org.jspecify.annotations.NonNull;

import javax.annotation.concurrent.ThreadSafe;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Contains Account-related Resource Methods.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class AccountResource {
	@NonNull
	private final AccountService accountService;
	@NonNull
	private final AccountResponseFactory accountResponseFactory;
	@NonNull
	private final Configuration configuration;
	@NonNull
	private final Provider<CurrentContext> currentContextProvider;

	@Inject
	public AccountResource(@NonNull AccountService accountService,
												 @NonNull AccountResponseFactory accountResponseFactory,
												 @NonNull Configuration configuration,
												 @NonNull Provider<CurrentContext> currentContextProvider) {
		requireNonNull(accountService);
		requireNonNull(accountResponseFactory);
		requireNonNull(configuration);
		requireNonNull(currentContextProvider);

		this.accountService = accountService;
		this.accountResponseFactory = accountResponseFactory;
		this.configuration = configuration;
		this.currentContextProvider = currentContextProvider;
	}

	@NonNull
	@POST("/accounts/authenticate")
	public AccountAuthenticateReponseHolder authenticate(@NonNull @RequestBody AccountAuthenticateRequest request) {
		requireNonNull(request);

		AuthenticatedAccount authentication = getAccountService().authenticateAccount(request);
		return new AccountAuthenticateReponseHolder(authentication.accessToken(),
				getAccountResponseFactory().create(authentication.account()));
	}

	public record AccountAuthenticateReponseHolder(
			@NonNull String authenticationToken,
			@NonNull AccountResponse account
	) {
		public AccountAuthenticateReponseHolder {
			requireNonNull(authenticationToken);
			requireNonNull(account);
		}

		@Override
		public String toString() {
			return "AccountAuthenticateReponseHolder[authenticationToken=[REDACTED], accountId=" + account.getAccountId() + "]";
		}
	}

	@NonNull
	@AuthorizationRequired
	@POST("/accounts/sse-access-token")
	public SseAccessTokenResponseHolder acquireSseAccessToken() {
		CurrentContext currentContext = getCurrentContext();
		Account account = currentContext.getAccount().get();
		String sseAccessToken = getAccountService().issueAccessToken(
				account,
				getConfiguration().getSseAccessTokenExpiration(),
				Audience.SSE,
				Set.of(Scope.SSE_HANDSHAKE)
		);

		return new SseAccessTokenResponseHolder(sseAccessToken);
	}

	public record SseAccessTokenResponseHolder(
			@NonNull String accessToken
	) {
		public SseAccessTokenResponseHolder {
			requireNonNull(accessToken);
		}

		@Override
		public String toString() {
			return "SseAccessTokenResponseHolder[accessToken=[REDACTED]]";
		}
	}

	@NonNull
	@AuthorizationRequired
	@POST("/accounts/mcp-access-token")
	public McpAccessTokenResponseHolder acquireMcpAccessToken() {
		CurrentContext currentContext = getCurrentContext();
		Account account = currentContext.getAccount().get();

		String mcpAccessToken = getAccountService().issueAccessToken(
				account,
				getConfiguration().getMcpAccessTokenExpiration(),
				Audience.MCP,
				Set.of(Scope.MCP_READ)
		);

		return new McpAccessTokenResponseHolder(mcpAccessToken);
	}

	public record McpAccessTokenResponseHolder(
			@NonNull String accessToken
	) {
		public McpAccessTokenResponseHolder {
			requireNonNull(accessToken);
		}

		@Override
		public String toString() {
			return "McpAccessTokenResponseHolder[accessToken=[REDACTED]]";
		}
	}

	@NonNull
	private AccountService getAccountService() {
		return this.accountService;
	}

	@NonNull
	private AccountResponseFactory getAccountResponseFactory() {
		return this.accountResponseFactory;
	}

	@NonNull
	private Configuration getConfiguration() {
		return this.configuration;
	}

	@NonNull
	private CurrentContext getCurrentContext() {
		return this.currentContextProvider.get();
	}
}
