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

import com.soklet.Request;
import org.jspecify.annotations.NonNull;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Bounded input for the issuer's own sign-in and consent form. */
record ToyStoreOAuthForm(@NonNull String interaction, @NonNull String csrf,
		@NonNull String email, @NonNull String password, boolean approved) {
	static final int MAXIMUM_EMAIL_LENGTH = 320;
	static final int MAXIMUM_PASSWORD_LENGTH = 1024;
	private static final int MAXIMUM_BODY_BYTES = 16 * 1024;
	private static final Set<String> FIELD_NAMES = Set.of("interaction", "csrf", "email", "password", "decision");
	private static final Pattern TICKET = Pattern.compile("[A-Za-z0-9_-]{43}");
	private static final Pattern CONTENT_TYPE = Pattern.compile(
			"application/x-www-form-urlencoded(?:[ \\t]*;[ \\t]*charset=UTF-8)?", Pattern.CASE_INSENSITIVE);

	static @NonNull ToyStoreOAuthForm read(@NonNull Request request) {
		List<String> contentTypes = request.getHeaders().getOrDefault("Content-Type", List.of());
		byte[] body = request.getBody().orElseThrow(ToyStoreOAuthForm::invalidInput);
		if (request.isContentTooLarge() || body.length == 0 || body.length > MAXIMUM_BODY_BYTES
				|| request.getRawQuery().isPresent() || request.getHeaders().containsKey("Content-Encoding")
				|| contentTypes.size() != 1 || !CONTENT_TYPE.matcher(contentTypes.getFirst()).matches())
			throw invalidInput();

		for (Map.Entry<String, List<String>> field : request.getFormParameters().entrySet()) {
			if (!FIELD_NAMES.contains(field.getKey()) || field.getValue().size() != 1
					|| field.getValue().getFirst().chars().anyMatch(Character::isISOControl))
				throw invalidInput();
		}

		String interaction = request.getFormParameter("interaction").orElse("");
		String csrf = request.getFormParameter("csrf").orElse("");
		String email = request.getFormParameter("email").orElse("");
		String password = request.getFormParameter("password").orElse("");
		String decision = request.getFormParameter("decision").orElse("");
		if (!isTicket(interaction) || !isTicket(csrf) || email.length() > MAXIMUM_EMAIL_LENGTH
				|| password.length() > MAXIMUM_PASSWORD_LENGTH
				|| !(decision.equals("approve") || decision.equals("deny")))
			throw invalidInput();

		return new ToyStoreOAuthForm(interaction, csrf, email, password, decision.equals("approve"));
	}

	static boolean isTicket(@NonNull String value) {
		return TICKET.matcher(value).matches();
	}

	private static @NonNull IllegalArgumentException invalidInput() {
		return new IllegalArgumentException("Invalid OAuth consent form.");
	}

	@Override
	public String toString() {
		return "ToyStoreOAuthForm[redacted]";
	}
}
