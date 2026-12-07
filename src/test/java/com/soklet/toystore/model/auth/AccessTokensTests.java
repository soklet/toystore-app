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

import com.revetsec.oauth.BearerToken;
import com.soklet.toystore.Configuration;
import com.soklet.toystore.model.auth.AccessTokens.Audience;
import com.soklet.toystore.model.auth.AccessTokens.Scope;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccessTokensTests {
	@Test
	void acceptsOnlyAValidCredentialForTheRequestedAudience() {
		AccessTokens accessTokens = new AccessTokens(new Configuration("local"));
		Instant now = Instant.now();
		UUID accountId = UUID.randomUUID();
		String compact = accessTokens.issue(accountId, now, now.plusSeconds(60),
				Audience.SSE, Set.of(Scope.SSE_HANDSHAKE));
		String header = "Bearer " + compact;

		var credential = BearerToken.fromAuthorizationHeaderValuesResult(List.of(header));
		var verified = accessTokens.validate(credential, Audience.SSE).orElseThrow();
		assertEquals(accountId.toString(), verified.getSubject().orElseThrow());
		assertEquals(Set.of("sse:handshake"), verified.getScopes());
		assertTrue(accessTokens.validate(credential, Audience.API).isEmpty());
		assertTrue(accessTokens.validate(credential, Audience.MCP).isEmpty());

		var duplicate = BearerToken.fromAuthorizationHeaderValuesResult(List.of(header, header));
		assertTrue(accessTokens.validate(duplicate, Audience.SSE).isEmpty());

		var malformed = BearerToken.fromAuthorizationHeaderValuesResult(List.of("Bearer invalid.jwt"));
		assertTrue(accessTokens.validate(malformed, Audience.SSE).isEmpty());
	}
}
