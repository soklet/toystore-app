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

package com.soklet.toystore.oauth;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.revetsec.SealingKey;
import com.revetsec.StateSealer;
import com.revetsec.oauth.BearerTokenResult;
import com.revetsec.oauth.ProtectedResourceMetadata;
import com.revetsec.oauth.server.OAuthAuthorizationDecision;
import com.revetsec.oauth.server.OAuthAuthorizationServer;
import com.revetsec.oauth.server.OAuthIssuerAccessTokenResult;
import com.revetsec.oauth.server.OAuthIssuerKeyProvider;
import com.revetsec.oauth.server.OAuthIssuerKeySnapshot;
import com.revetsec.oauth.server.OAuthIssuerSigningKey;
import com.revetsec.oauth.server.OAuthServerClientAuthentication;
import com.revetsec.oauth.server.OAuthServerClientRegistration;
import com.revetsec.oauth.server.OAuthStoreCommitStatus;
import com.soklet.Request;
import com.soklet.toystore.Configuration;
import com.soklet.toystore.model.auth.AccessTokens.Scope;
import com.soklet.toystore.service.AccountService;
import com.soklet.toystore.service.AccountService.AccessTokenEvaluation;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** The local demo issuer. Its signing keys and grants belong to this app instance. */
@Singleton
public final class ToyStoreOAuthIssuer {
	public static final String CLIENT_ID = "toy-store-mcp";
	public static final String RESOURCE_METADATA_PATH = "/.well-known/oauth-protected-resource/mcp";

	private final URI origin;
	private final URI resource;
	private final URI resourceMetadataUri;
	private final String resourceMetadata;
	private final OAuthAuthorizationServer server;
	private final AccountService accounts;
	private final Set<String> establishedSubjects = new HashSet<>();

	@Inject
	public ToyStoreOAuthIssuer(Configuration configuration, AccountService accounts) {
		this.accounts = accounts;
		URI issuer = configuration.getOAuthIssuerOrigin();
		if (issuer.getHost() == null || issuer.getRawUserInfo() != null
				|| !(isHttp(issuer) || "https".equalsIgnoreCase(issuer.getScheme()))
				|| issuer.getRawQuery() != null || issuer.getRawFragment() != null
				|| !Set.of("", "/").contains(issuer.getRawPath()))
			throw new IllegalArgumentException("TOYSTORE_OAUTH_ISSUER must be an HTTP or HTTPS origin");
		this.origin = URI.create(issuer.getScheme() + "://" + issuer.getRawAuthority());
		this.resource = configuration.getOAuthResourceUri();
		if (!"/mcp".equals(this.resource.getRawPath()))
			throw new IllegalArgumentException("TOYSTORE_OAUTH_RESOURCE must identify the /mcp endpoint");

		String scope = Scope.MCP_READ.getWireValue();
		Map<String, Set<String>> resources = Map.of(this.resource.toString(), Set.of(scope));
		this.resourceMetadataUri = this.origin.resolve(RESOURCE_METADATA_PATH);
		this.resourceMetadata = ProtectedResourceMetadata.withResource(this.resource)
				.authorizationServers(List.of(this.origin.toString()))
				.scopesSupported(List.of(scope))
				.allowInsecureLoopback(usesHttpLoopback() || isHttp(this.resource))
				.build().toJson();

		URI redirect = configuration.getOAuthClientRedirectUri();
		OAuthServerClientRegistration nativeClient = OAuthServerClientRegistration.withClientId(CLIENT_ID)
				.clientName("Toy Store MCP client")
				.redirectUris(List.of(redirect))
				.authentication(OAuthServerClientAuthentication.publicClientInstance())
				.allowedScopesByResource(resources)
				.refreshTokenPermitted(true)
				.configurationVersion("1")
				.build();

		Clock clock = Clock.systemUTC();
		this.server = OAuthAuthorizationServer.withIssuer(this.origin.toString())
				.authorizationEndpoint(this.origin.resolve("/oauth/authorize"))
				.tokenEndpoint(this.origin.resolve("/oauth/token"))
				.jwksEndpoint(this.origin.resolve("/oauth/jwks"))
				.revocationEndpoint(this.origin.resolve("/oauth/revoke"))
				.clientRepository((id, budget) -> CLIENT_ID.equals(id) ? Optional.of(nativeClient) : Optional.empty())
				.store(new ToyStoreOAuthStore(4096, 16_777_216L))
				.stateSealer(freshSealer())
				.signingKeys(freshSigningKeys(clock))
				.resources(resources)
				.grantPolicy((context, budget) -> accounts.findAccountById(UUID.fromString(context.getSubject())).isPresent()
						? OAuthAuthorizationDecision.withSubject(context.getSubject())
								.authorizedScopesByResource(context.getAuthorizedScopesByResource())
								.refreshTokenPermitted(context.isRefreshTokenPermitted()).build()
						: OAuthAuthorizationDecision.deniedInstance())
				.clock(clock)
				.clockSkew(Duration.ZERO)
				.publicMetadataHttpCacheMaxAge(Duration.ZERO)
				.accessTokenLifetime(configuration.getMcpAccessTokenExpiration())
				.refreshTokensEnabled(true)
				.allowInsecureLoopback(usesHttpLoopback() || isHttp(this.resource))
				.allowNativeLoopbackRedirects(true)
				.allowLocalhostRedirects(isHttp(redirect) && "localhost".equalsIgnoreCase(redirect.getHost()))
				.build();
		if (this.server.initializeFreshIssuer().getStatus() != OAuthStoreCommitStatus.COMMITTED)
			throw new IllegalStateException("Could not initialize the Toy Store OAuth issuer");
		this.server.warmUp();
	}

	public OAuthAuthorizationServer server() {
		return this.server;
	}

	public URI origin() {
		return this.origin;
	}

	public URI resourceMetadataUri() {
		return this.resourceMetadataUri;
	}

	public String resourceMetadata() {
		return this.resourceMetadata;
	}

	public boolean usesHttpLoopback() {
		return isHttp(this.origin);
	}

	public boolean matchesIssuerHost(Request request) {
		return matchesHost(request, this.origin);
	}

	public synchronized void establishSubject(String subject) {
		if (!this.establishedSubjects.contains(subject)) {
			this.server.establishNewSubject(subject);
			this.establishedSubjects.add(subject);
		}
	}

	public AccessTokenEvaluation evaluateAccessToken(Request request, BearerTokenResult credential) {
		if (!matchesHost(request, this.resource) || !(credential instanceof BearerTokenResult.Present present))
			return new AccessTokenEvaluation.AuthenticationFailed();

		if (this.server.validateAccessTokenResult(present.getToken(), this.resource.toString())
				instanceof OAuthIssuerAccessTokenResult.Succeeded success)
			return this.accounts.evaluateVerifiedAccessToken(success.getAccessToken(), Set.of(Scope.MCP_READ));

		return new AccessTokenEvaluation.AuthenticationFailed();
	}

	private static boolean matchesHost(Request request, URI uri) {
		List<String> hosts = request.getHeaders().getOrDefault("Host", List.of());
		return hosts.size() == 1 && uri.getRawAuthority().equalsIgnoreCase(hosts.getFirst());
	}

	private static boolean isHttp(URI uri) {
		return "http".equalsIgnoreCase(uri.getScheme());
	}

	private static OAuthIssuerKeyProvider freshSigningKeys(Clock clock) {
		try {
			var generator = KeyPairGenerator.getInstance("RSA");
			generator.initialize(2048);
			var pair = generator.generateKeyPair();
			var signingKey = OAuthIssuerSigningKey.fromRsaKeyPair(UUID.randomUUID().toString(),
					pair.getPrivate(), pair.getPublic());
			return OAuthIssuerKeyProvider.fromSnapshot(OAuthIssuerKeySnapshot.withActiveKey(signingKey)
					.generation(UUID.randomUUID().toString()).publishedAt(clock.instant()).build());
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("Could not create the Toy Store OAuth signing key", e);
		}
	}

	private static StateSealer freshSealer() {
		byte[] key = new byte[32];
		new SecureRandom().nextBytes(key);
		return StateSealer.withActiveKey(SealingKey.fromBase64("toy-store-oauth",
				Base64.getEncoder().encodeToString(key))).build();
	}
}
