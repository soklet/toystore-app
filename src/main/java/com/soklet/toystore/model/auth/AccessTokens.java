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

package com.soklet.toystore.model.auth;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.revetsec.jose.Jwks;
import com.revetsec.jose.JwksParseResult;
import com.revetsec.jose.JwksPublisher;
import com.revetsec.jose.JwsAlgorithm;
import com.revetsec.jose.JwsSigner;
import com.revetsec.jose.JwtClaimsSet;
import com.revetsec.jose.JwtSigningHeader;
import com.revetsec.jose.JwtType;
import com.revetsec.jose.PublishedJwk;
import com.revetsec.jose.StaticJwksSource;
import com.revetsec.oauth.AccessTokenValidationResult;
import com.revetsec.oauth.BearerTokenResult;
import com.revetsec.oauth.JwtAccessTokenValidator;
import com.revetsec.oauth.VerifiedAccessToken;
import com.soklet.toystore.Configuration;
import org.jspecify.annotations.NonNull;

import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** The demo's self-issued access token profile for HTTP, SSE and MCP. */
@Singleton
public final class AccessTokens {
	private static final String ISSUER = "urn:soklet:toy-store";
	private static final JwtSigningHeader HEADER = JwtSigningHeader.withType(JwtType.ACCESS_TOKEN).build();
	private static final Set<String> KNOWN_SCOPES = Arrays.stream(Scope.values())
			.map(Scope::getWireValue).collect(Collectors.toUnmodifiableSet());

	private final JwsSigner signer;
	private final Map<Audience, JwtAccessTokenValidator> validators;

	@Inject
	public AccessTokens(@NonNull Configuration configuration) {
		KeyPair keys = configuration.getKeyPair();
		this.signer = JwsSigner.fromEd25519KeyPair(keys.getPrivate(), keys.getPublic());

		PublishedJwk key = PublishedJwk.withPublicKey(keys.getPublic()).algorithm(JwsAlgorithm.ED25519).build();
		String jwksJson = JwksPublisher.fromKeys(List.of(key)).toJson();
		if (!(Jwks.fromJsonResult(jwksJson) instanceof JwksParseResult.Succeeded parsed)
				|| parsed.getJwks().getKeys().size() != 1)
			throw new IllegalStateException("Could not load the Toy Store verification key");

		StaticJwksSource keySource = StaticJwksSource.fromJwks(parsed.getJwks());
		Map<Audience, JwtAccessTokenValidator> validators = new EnumMap<>(Audience.class);
		for (Audience audience : Audience.values()) {
			validators.put(audience, JwtAccessTokenValidator.withIssuer(ISSUER)
					.jwksSource(keySource)
					.expectedAudiences(Set.of(audience.getWireValue()))
					.allowedAlgorithms(Set.of(JwsAlgorithm.ED25519))
					.requiredClaims(Set.of("scope"))
					.clockSkew(Duration.ZERO)
					.build());
		}
		this.validators = Map.copyOf(validators);
	}

	@NonNull
	public String issue(@NonNull UUID accountId, @NonNull Instant issuedAt, @NonNull Instant expiresAt,
										 @NonNull Audience audience, @NonNull Set<@NonNull Scope> scopes) {
		String scope = scopes.stream().map(Scope::getWireValue).sorted().collect(Collectors.joining(" "));
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.issuer(ISSUER)
				.subject(accountId.toString())
				.audiences(List.of(audience.getWireValue()))
				.issuedAt(issuedAt)
				.expiresAt(expiresAt)
				.jwtId(UUID.randomUUID().toString())
				.claim("client_id", "toy-store-demo")
				.claim("scope", scope)
				.build();

		return this.signer.fromHeaderAndClaims(HEADER, claims);
	}

	@NonNull
	public Optional<VerifiedAccessToken> validate(@NonNull BearerTokenResult credential, @NonNull Audience audience) {
		if (!(credential instanceof BearerTokenResult.Present present))
			return Optional.empty();

		if (this.validators.get(audience).validateResult(present.getToken())
				instanceof AccessTokenValidationResult.Succeeded succeeded) {
			VerifiedAccessToken token = succeeded.getAccessToken();
			// Each demo credential is issued for exactly one listener.
			if (token.getAudiences().equals(List.of(audience.getWireValue()))
					&& KNOWN_SCOPES.containsAll(token.getScopes()))
				return Optional.of(token);
		}

		return Optional.empty();
	}

	public enum Audience {
		API("api"),
		SSE("sse"),
		MCP("mcp");

		@NonNull
		private final String wireValue;

		Audience(@NonNull String wireValue) {
			this.wireValue = wireValue;
		}

		@NonNull
		public String getWireValue() {
			return this.wireValue;
		}
	}

	public enum Scope {
		API_READ("api:read"),
		API_WRITE("api:write"),
		SSE_HANDSHAKE("sse:handshake"),
		MCP_READ("mcp:read");

		@NonNull
		private final String wireValue;

		Scope(@NonNull String wireValue) {
			this.wireValue = wireValue;
		}

		@NonNull
		public String getWireValue() {
			return this.wireValue;
		}
	}
}
