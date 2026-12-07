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

package com.soklet.toystore.service;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.lokalized.Strings;
import com.pyranid.Database;
import com.revetsec.oauth.BearerTokenResult;
import com.revetsec.oauth.VerifiedAccessToken;
import com.revetsec.password.PasswordHashResult;
import com.revetsec.password.PasswordHasher;
import com.revetsec.password.PasswordVerificationResult;
import com.soklet.toystore.Configuration;
import com.soklet.toystore.exception.ApplicationException;
import com.soklet.toystore.exception.ApplicationException.ErrorCollector;
import com.soklet.toystore.model.api.request.AccountAuthenticateRequest;
import com.soklet.toystore.model.auth.AccessTokens;
import com.soklet.toystore.model.auth.AccessTokens.Audience;
import com.soklet.toystore.model.auth.AccessTokens.Scope;
import com.soklet.toystore.model.db.Account;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.soklet.toystore.util.Normalizer.normalizeEmailAddress;
import static com.soklet.toystore.util.Normalizer.trimAggressivelyToNull;
import static com.soklet.toystore.util.Validator.isValidEmailAddress;
import static java.util.Objects.requireNonNull;

/**
 * Business logic for accounts.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@Singleton
public class AccountService {
	public sealed interface AccessTokenEvaluation {
		record Authenticated(@NonNull Account account, @NonNull Instant expiresAt)
				implements AccessTokenEvaluation {
			public Authenticated {
				requireNonNull(account);
				requireNonNull(expiresAt);
			}
		}

		record AuthenticationFailed() implements AccessTokenEvaluation {}

		record InsufficientScope(
				@NonNull Set<@NonNull Scope> requiredScopes)
				implements AccessTokenEvaluation {
			public InsufficientScope {
				requiredScopes = Set.copyOf(requireNonNull(requiredScopes));
			}
		}
	}

	@NonNull
	private final Configuration configuration;
	@NonNull
	private final PasswordHasher passwordHasher;
	@NonNull
	private final AccessTokens accessTokens;
	@NonNull
	private final String unknownAccountPasswordHash;
	@NonNull
	private final Database database;
	@NonNull
	private final Strings strings;

	@Inject
	public AccountService(@NonNull Configuration configuration,
												@NonNull PasswordHasher passwordHasher,
												@NonNull AccessTokens accessTokens,
												@NonNull Database database,
												@NonNull Strings strings) {
		requireNonNull(configuration);
		requireNonNull(passwordHasher);
		requireNonNull(accessTokens);
		requireNonNull(database);
		requireNonNull(strings);

		this.configuration = configuration;
		this.passwordHasher = passwordHasher;
		this.accessTokens = accessTokens;
		this.unknownAccountPasswordHash = hashPassword(UUID.randomUUID().toString());
		this.database = database;
		this.strings = strings;
	}

	@NonNull
	public Optional<Account> findAccountById(@Nullable UUID accountId) {
		if (accountId == null)
			return Optional.empty();

		return getDatabase().query("""
						SELECT *
						FROM account
						WHERE account_id=:accountId
						""")
				.bind("accountId", accountId)
				.fetchObject(Account.class);
	}

	public record AuthenticatedAccount(@NonNull Account account, @NonNull String accessToken) {
		public AuthenticatedAccount {
			requireNonNull(account);
			requireNonNull(accessToken);
		}

		@Override
		public String toString() {
			return "AuthenticatedAccount[accountId=" + account.accountId() + ", accessToken=[REDACTED]]";
		}
	}

	@NonNull
	public final String hashPassword(@NonNull String password) {
		char[] characters = password.toCharArray();
		try {
			if (this.passwordHasher.hashResult(characters) instanceof PasswordHashResult.Succeeded succeeded)
				return succeeded.getPasswordHash().getStoredForm();
			throw new IllegalStateException("Could not hash a Toy Store demo password");
		} finally {
			Arrays.fill(characters, '\0');
		}
	}

	@NonNull
	public AuthenticatedAccount authenticateAccount(@NonNull AccountAuthenticateRequest request) {
		Account account = verifyAccountCredentials(request);
		String accessToken = issueAccessToken(account, getConfiguration().getAccessTokenExpiration(),
				Audience.API, Set.of(Scope.API_READ, Scope.API_WRITE));
		return new AuthenticatedAccount(account, accessToken);
	}

	@NonNull
	public Account verifyAccountCredentials(@NonNull AccountAuthenticateRequest request) {
		requireNonNull(request);

		String emailAddress = trimAggressivelyToNull(request.emailAddress());
		String password = trimAggressivelyToNull(request.password());
		ErrorCollector errorCollector = new ErrorCollector();

		if (emailAddress == null)
			errorCollector.addFieldError("emailAddress", getStrings().get("Email address is required."));
		else if (!isValidEmailAddress(emailAddress))
			errorCollector.addFieldError("emailAddress", getStrings().get("Email address is invalid."));

		if (password == null)
			errorCollector.addFieldError("password", getStrings().get("Password is required."));

		if (errorCollector.hasErrors())
			throw ApplicationException.fromStatusCodeAndErrors(422, errorCollector);

		String normalizedEmailAddress = normalizeEmailAddress(emailAddress).orElseThrow();

		Account account = getDatabase().query("""
						SELECT *
						FROM account
						WHERE email_address=:emailAddress
						""")
				.bind("emailAddress", normalizedEmailAddress)
				.fetchObject(Account.class)
				.orElse(null);

		// Unknown accounts pay the same verification cost as a wrong password.
		char[] characters = password.toCharArray();
		PasswordVerificationResult verification;
		try {
			verification = this.passwordHasher.verifyResult(characters,
					account == null ? this.unknownAccountPasswordHash : account.passwordHash());
		} finally {
			Arrays.fill(characters, '\0');
		}

		if (verification instanceof PasswordVerificationResult.Unavailable)
			throw ApplicationException.withStatusCodeAndGeneralError(503,
					getStrings().get("An unexpected error occurred.")).build();

		if (account == null || !(verification instanceof PasswordVerificationResult.Matched))
			throw ApplicationException.withStatusCode(401)
					.generalError(getStrings().get("Sorry, we could not authenticate you."))
					.build();

		return account;
	}

	@NonNull
	public String issueAccessToken(@NonNull Account account,
																	 @NonNull Duration expiration,
																	 @NonNull Audience audience,
																	 @NonNull Set<@NonNull Scope> scopes) {
		Instant issuedAt = Instant.now();
		return this.accessTokens.issue(account.accountId(), issuedAt, issuedAt.plus(expiration), audience, scopes);
	}

	@NonNull
	public Optional<Account> findAccountByAccessToken(@NonNull BearerTokenResult credential,
																			@NonNull Audience expectedAudience,
																			@NonNull Set<@NonNull Scope> requiredScopes) {
		return switch (evaluateAccessToken(credential, expectedAudience, requiredScopes)) {
			case AccessTokenEvaluation.Authenticated authenticated -> Optional.of(authenticated.account());
			case AccessTokenEvaluation.AuthenticationFailed ignored -> Optional.empty();
			case AccessTokenEvaluation.InsufficientScope ignored -> Optional.empty();
		};
	}

	@NonNull
	public AccessTokenEvaluation evaluateAccessToken(
			@NonNull BearerTokenResult credential,
			@NonNull Audience expectedAudience,
			@NonNull Set<@NonNull Scope> requiredScopes) {
		return this.accessTokens.validate(credential, expectedAudience)
				.map(token -> evaluateVerifiedAccessToken(token, requiredScopes))
				.orElseGet(AccessTokenEvaluation.AuthenticationFailed::new);
	}

	@NonNull
	public AccessTokenEvaluation evaluateVerifiedAccessToken(@NonNull VerifiedAccessToken token,
			@NonNull Set<@NonNull Scope> requiredScopes) {
		String subject = token.getSubject().orElse(null);
		Instant expiresAt = token.getExpiresAt().orElse(null);
		if (subject == null || expiresAt == null)
			return new AccessTokenEvaluation.AuthenticationFailed();

		UUID accountId;
		try {
			accountId = UUID.fromString(subject);
		} catch (IllegalArgumentException e) {
			return new AccessTokenEvaluation.AuthenticationFailed();
		}

		Account account = findAccountById(accountId).orElse(null);
		if (account == null)
			return new AccessTokenEvaluation.AuthenticationFailed();

		if (!requiredScopes.stream().map(Scope::getWireValue).allMatch(token.getScopes()::contains))
			return new AccessTokenEvaluation.InsufficientScope(requiredScopes);

		return new AccessTokenEvaluation.Authenticated(account, expiresAt);
	}

	@NonNull
	private Configuration getConfiguration() {
		return this.configuration;
	}

	@NonNull
	private Database getDatabase() {
		return this.database;
	}

	@NonNull
	private Strings getStrings() {
		return this.strings;
	}
}
