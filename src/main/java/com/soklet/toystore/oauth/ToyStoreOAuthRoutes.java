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
import com.revetsec.BrowserBinding;
import com.revetsec.oauth.server.OAuthAuthorizationDecision;
import com.revetsec.oauth.server.OAuthAuthorizationResult;
import com.revetsec.oauth.server.OAuthRevocationResult;
import com.revetsec.oauth.server.OAuthServerException;
import com.revetsec.oauth.server.OAuthServerInteraction;
import com.revetsec.oauth.server.OAuthServerResponse;
import com.revetsec.oauth.server.OAuthTokenResult;
import com.revetsec.soklet.SokletOAuthAuthorizationServer;
import com.revetsec.soklet.SokletRequestResult;
import com.soklet.MarshaledResponse;
import com.soklet.Request;
import com.soklet.ResponseCookie;
import com.soklet.annotation.GET;
import com.soklet.annotation.HEAD;
import com.soklet.annotation.POST;
import com.soklet.exception.BadRequestException;
import com.soklet.toystore.annotation.SuppressRequestLogging;
import com.soklet.toystore.exception.ApplicationException;
import com.soklet.toystore.model.api.request.AccountAuthenticateRequest;
import com.soklet.toystore.model.db.Account;
import com.soklet.toystore.service.AccountService;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.util.Objects.requireNonNull;

/** The authorization server's HTTP endpoints and browser consent screen. */
@Singleton
public final class ToyStoreOAuthRoutes {
	private static final String AUTHORIZATION_PATH = "/oauth/authorize";
	private static final String BROWSER_COOKIE = "toystore_oauth_browser";
	private static final int MAXIMUM_PENDING = 128;
	private static final Duration INTERACTION_LIFETIME = Duration.ofMinutes(5);
	private static final String DOCUMENT_POLICY = "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action ";

	private final ToyStoreOAuthIssuer issuer;
	private final AccountService accountService;
	private final String expectedOrigin;
	private final SecureRandom random = new SecureRandom();
	private final Map<String, Pending> pending = new HashMap<>();

	@Inject
	public ToyStoreOAuthRoutes(@NonNull ToyStoreOAuthIssuer issuer, @NonNull AccountService accountService) {
		this.issuer = requireNonNull(issuer);
		this.accountService = requireNonNull(accountService);
		this.expectedOrigin = browserOrigin(issuer.origin());
	}

	@GET("/.well-known/oauth-authorization-server")
	@HEAD("/.well-known/oauth-authorization-server")
	public @NonNull MarshaledResponse metadata(@NonNull Request request) {
		if (!this.issuer.matchesIssuerHost(request))
			return denied();

		return SokletOAuthAuthorizationServer.responseFor(
				this.issuer.server().metadataResponse(request.getHttpMethod().name()));
	}

	@GET(ToyStoreOAuthIssuer.RESOURCE_METADATA_PATH)
	public @NonNull MarshaledResponse resourceMetadata(@NonNull Request request) {
		if (!this.issuer.matchesIssuerHost(request))
			return denied();

		return response(200, this.issuer.resourceMetadata(), "application/json", DOCUMENT_POLICY + "'none'");
	}

	@GET("/oauth/jwks")
	@HEAD("/oauth/jwks")
	public @NonNull MarshaledResponse jwks(@NonNull Request request) {
		if (!this.issuer.matchesIssuerHost(request))
			return denied();

		try {
			return SokletOAuthAuthorizationServer.responseFor(this.issuer.server().jwksResponse(request.getHttpMethod().name()));
		} catch (OAuthServerException failure) {
			return issuerFailure(failure);
		}
	}

	@GET(AUTHORIZATION_PATH)
	@SuppressRequestLogging
	public @NonNull MarshaledResponse authorize(@NonNull Request request) {
		if (!this.issuer.matchesIssuerHost(request))
			return denied();

		try {
			BrowserBinding binding = BrowserBinding.fresh();
			var read = SokletOAuthAuthorizationServer.beginAuthorizationResultFor(this.issuer.server(), request, binding);
			if (!(read instanceof SokletRequestResult.Completed<OAuthAuthorizationResult> completed))
				return oversized();
			if (!(completed.getResult() instanceof OAuthAuthorizationResult.InteractionRequired required))
				return authorizationResponse(completed.getResult(), false);

			OAuthServerInteraction interaction = required.getInteraction();
			String ticket = randomTicket();
			String browser = randomTicket();
			String csrf = randomTicket();
			if (!remember(ticket, new Pending(browser, csrf, binding, interaction.getInteractionValue(), System.nanoTime())))
				return unavailable();

			return consentPage(interaction, ticket, csrf).copy()
					.cookies(List.of(browserCookie(browser, INTERACTION_LIFETIME))).finish();
		} catch (OAuthServerException failure) {
			return issuerFailure(failure);
		}
	}

	@POST(AUTHORIZATION_PATH)
	@SuppressRequestLogging
	public @NonNull MarshaledResponse authorizeDecision(@NonNull Request request) {
		if (!this.issuer.matchesIssuerHost(request)
				|| !request.getHeaders().getOrDefault("Origin", List.of()).equals(List.of(this.expectedOrigin)))
			return denied();

		ToyStoreOAuthForm form;
		String browser = readBrowserCookie(request);
		if (browser == null)
			return denied();
		try {
			form = ToyStoreOAuthForm.read(request);
		} catch (BadRequestException | IllegalArgumentException invalidForm) {
			return denied();
		}

		Pending selected = claim(form, browser);
		if (selected == null)
			return denied();

		MarshaledResponse response = completeAuthorization(selected, form);
		return response.copy().cookies(List.of(browserCookie("", Duration.ZERO))).finish();
	}

	@POST("/oauth/token")
	@SuppressRequestLogging
	public @NonNull MarshaledResponse token(@NonNull Request request) {
		if (!this.issuer.matchesIssuerHost(request))
			return denied();

		try {
			var read = SokletOAuthAuthorizationServer.tokenResultFor(this.issuer.server(), request);
			if (!(read instanceof SokletRequestResult.Completed<OAuthTokenResult> completed))
				return oversized();
			return SokletOAuthAuthorizationServer.responseFor(switch (completed.getResult()) {
				case OAuthTokenResult.Succeeded success -> success.getResponse();
				case OAuthTokenResult.Rejected rejection -> rejection.getResponse();
			});
		} catch (OAuthServerException failure) {
			return issuerFailure(failure);
		}
	}

	@POST("/oauth/revoke")
	@SuppressRequestLogging
	public @NonNull MarshaledResponse revoke(@NonNull Request request) {
		if (!this.issuer.matchesIssuerHost(request))
			return denied();

		try {
			var read = SokletOAuthAuthorizationServer.revocationResultFor(this.issuer.server(), request);
			if (!(read instanceof SokletRequestResult.Completed<OAuthRevocationResult> completed))
				return oversized();
			return SokletOAuthAuthorizationServer.responseFor(switch (completed.getResult()) {
				case OAuthRevocationResult.Succeeded success -> success.getResponse();
				case OAuthRevocationResult.Rejected rejection -> rejection.getResponse();
			});
		} catch (OAuthServerException failure) {
			return issuerFailure(failure);
		}
	}

	private @NonNull MarshaledResponse completeAuthorization(Pending selected, ToyStoreOAuthForm form) {
		try {
			OAuthAuthorizationResult checked = this.issuer.server()
					.resumeAuthorizationResult(selected.handle(), selected.binding());
			if (!(checked instanceof OAuthAuthorizationResult.InteractionRequired required))
				return authorizationResponse(checked, true);

			OAuthAuthorizationDecision decision = OAuthAuthorizationDecision.deniedInstance();
			if (form.approved()) {
				Account account = this.accountService.verifyAccountCredentials(
						new AccountAuthenticateRequest(form.email(), form.password()));
				String subject = account.accountId().toString();
				this.issuer.establishSubject(subject);
				decision = OAuthAuthorizationDecision.withSubject(subject)
						.authorizedScopesByResource(required.getInteraction().getRequestedScopesByResource())
						.refreshTokenPermitted(true)
						.build();
			}

			return authorizationResponse(this.issuer.server()
					.completeAuthorizationResult(selected.handle(), selected.binding(), decision), true);
		} catch (ApplicationException authentication) {
			return authentication.getStatusCode() >= 500 ? unavailable()
					: fixed(401, "Sign-in failed. Restart authorization in the client.");
		} catch (OAuthServerException failure) {
			return issuerFailure(failure);
		}
	}

	private static @NonNull MarshaledResponse authorizationResponse(OAuthAuthorizationResult result,
			boolean fromConsentForm) {
		OAuthServerResponse response = switch (result) {
			case OAuthAuthorizationResult.Completed completed -> completed.getResponse();
			case OAuthAuthorizationResult.Denied denial -> denial.getResponse();
			case OAuthAuthorizationResult.Rejected rejection -> rejection.getResponse();
			case OAuthAuthorizationResult.InteractionRequired ignored ->
					throw new IllegalStateException("OAuth interaction requires a consent form.");
		};
		var redirect = response.getLocationWithCredentials();
		// A CSP host-source cannot name an IPv6 literal. A link from a new document is
		// outside the previous document's form-action policy and sends no referrer.
		if (fromConsentForm && redirect.isPresent() && isIpv6(redirect.get()))
			return page("Return to the application", """
					<p>Return to the application to finish authorization.</p>
					<p><a rel="noreferrer" href="%s">Return to the application</a></p>
					""".formatted(escapeHtml(redirect.get().toASCIIString())), "'none'");

		return SokletOAuthAuthorizationServer.responseFor(response).copy()
				.headers(headers -> headers.put("Referrer-Policy", List.of("no-referrer"))).finish();
	}

	private static @NonNull MarshaledResponse consentPage(OAuthServerInteraction interaction, String ticket, String csrf) {
		URI redirect = interaction.getRedirectUri();
		String formAction = "'self'" + (isIpv6(redirect) ? "" : " " + browserOrigin(redirect));
		return page("Authorize Toy Store access", """
				<p>Application: %s</p>
				<p>Return destination: %s</p>
				<p>Requested access: %s</p>
				<p>Approval allows the application to renew its access until the grant expires or is revoked.</p>
				<form method="post" action="%s" accept-charset="UTF-8">
					<input type="hidden" name="interaction" value="%s">
					<input type="hidden" name="csrf" value="%s">
					<p><label>Email <input type="email" name="email" autocomplete="username" maxlength="%d" required></label></p>
					<p><label>Password <input type="password" name="password" autocomplete="current-password" maxlength="%d" required></label></p>
					<button type="submit" name="decision" value="approve">Sign in and approve</button>
					<button type="submit" name="decision" value="deny" formnovalidate>Deny</button>
				</form>
				""".formatted(escapeHtml(interaction.getClientName().orElse(interaction.getClientId())),
				escapeHtml(redirect.toASCIIString()), escapeHtml(interaction.getRequestedScopesByResource().toString()),
				AUTHORIZATION_PATH, ticket, csrf, ToyStoreOAuthForm.MAXIMUM_EMAIL_LENGTH,
				ToyStoreOAuthForm.MAXIMUM_PASSWORD_LENGTH), formAction).copy()
				// A no-referrer policy can turn a browser's form POST Origin into "null".
				.headers(headers -> headers.put("Referrer-Policy", List.of("same-origin"))).finish();
	}

	private synchronized boolean remember(String ticket, Pending value) {
		long now = System.nanoTime();
		this.pending.values().removeIf(candidate -> candidate.isExpired(now));
		return this.pending.size() < MAXIMUM_PENDING && this.pending.putIfAbsent(ticket, value) == null;
	}

	private synchronized @Nullable Pending claim(ToyStoreOAuthForm form, String browser) {
		Pending selected = this.pending.get(form.interaction());
		if (selected == null)
			return null;
		if (selected.isExpired(System.nanoTime())) {
			this.pending.remove(form.interaction());
			return null;
		}
		if (!sameSecret(selected.browser(), browser) || !sameSecret(selected.csrf(), form.csrf()))
			return null;

		return this.pending.remove(form.interaction());
	}

	private static @Nullable String readBrowserCookie(Request request) {
		List<String> fields = request.getHeaders().getOrDefault("Cookie", List.of());
		if (fields.size() != 1 || fields.getFirst().length() > 4096)
			return null;

		String selected = null;
		for (String pair : fields.getFirst().split(";")) {
			String[] nameAndValue = pair.strip().split("=", 2);
			if (!nameAndValue[0].equals(BROWSER_COOKIE))
				continue;
			if (selected != null || nameAndValue.length != 2 || !ToyStoreOAuthForm.isTicket(nameAndValue[1]))
				return null;
			selected = nameAndValue[1];
		}
		return selected;
	}

	private @NonNull ResponseCookie browserCookie(String value, Duration age) {
		return ResponseCookie.with(BROWSER_COOKIE, value).path(AUTHORIZATION_PATH)
				.httpOnly(true).sameSite(ResponseCookie.SameSite.STRICT)
				.secure(!this.issuer.usesHttpLoopback()).maxAge(age).build();
	}

	private @NonNull String randomTicket() {
		byte[] bytes = new byte[32];
		this.random.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static boolean sameSecret(String expected, String supplied) {
		return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
				supplied.getBytes(StandardCharsets.US_ASCII));
	}

	private static boolean isIpv6(URI uri) {
		return uri.getHost() != null && uri.getHost().contains(":");
	}

	private static @NonNull String browserOrigin(URI uri) {
		int port = uri.getPort();
		boolean explicitPort = port >= 0 && !(port == 80 && uri.getScheme().equals("http"))
				&& !(port == 443 && uri.getScheme().equals("https"));
		return uri.getScheme() + "://" + uri.getHost() + (explicitPort ? ":" + port : "");
	}

	private @NonNull MarshaledResponse issuerFailure(OAuthServerException failure) {
		return SokletOAuthAuthorizationServer.responseFor(this.issuer.server().responseForFailure(failure));
	}

	private static @NonNull MarshaledResponse denied() {
		return fixed(403, "Request denied.");
	}

	private static @NonNull MarshaledResponse unavailable() {
		return fixed(503, "Authorization is temporarily unavailable.");
	}

	private static @NonNull MarshaledResponse oversized() {
		return fixed(413, "Request body exceeds the limit.");
	}

	private static @NonNull MarshaledResponse fixed(int status, String text) {
		return response(status, text, "text/plain; charset=UTF-8", DOCUMENT_POLICY + "'none'");
	}

	private static @NonNull MarshaledResponse page(String title, String content, String formAction) {
		return response(200, """
				<!doctype html>
				<html lang="en">
				<head><meta charset="utf-8"><title>%s</title></head>
				<body><main><h1>%s</h1>%s</main></body>
				</html>
				""".formatted(title, title, content), "text/html; charset=UTF-8", DOCUMENT_POLICY + formAction);
	}

	private static @NonNull MarshaledResponse response(int status, String body, String type, String csp) {
		return MarshaledResponse.withStatusCode(status)
				.headers(Map.of("Content-Type", List.of(type), "Cache-Control", List.of("no-store"),
						"Referrer-Policy", List.of("no-referrer"), "Content-Security-Policy", List.of(csp),
						"X-Content-Type-Options", List.of("nosniff")))
				.body(body.getBytes(StandardCharsets.UTF_8)).build();
	}

	private static @NonNull String escapeHtml(String value) {
		return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
				.replace("\"", "&quot;").replace("'", "&#39;");
	}

	private record Pending(String browser, String csrf, BrowserBinding binding, String handle, long startedAt) {
		boolean isExpired(long now) {
			return now - this.startedAt >= INTERACTION_LIFETIME.toNanos();
		}

		@Override
		public String toString() {
			return "Pending[redacted]";
		}
	}
}
