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

package com.soklet.toystore;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.soklet.toystore.mock.MockSecretsManager;
import com.soklet.toystore.util.CreditCardProcessor;
import com.soklet.toystore.util.ErrorReporter;
import com.soklet.toystore.util.SecretsManager;
import org.jspecify.annotations.NonNull;

import javax.annotation.concurrent.ThreadSafe;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.EncodedKeySpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Encapsulates system-wide configuration.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class Configuration {
	@NonNull
	private static final Locale DEFAULT_LOCALE;
	@NonNull
	private static final ZoneId DEFAULT_TIME_ZONE;
	@NonNull
	private static final Gson GSON;

	static {
		DEFAULT_LOCALE = Locale.US;
		DEFAULT_TIME_ZONE = ZoneId.of("UTC");
		GSON = new GsonBuilder().disableHtmlEscaping().create();
	}

	@NonNull
	private final String environment;
	@NonNull
	private final Boolean runningInDocker;
	@NonNull
	private final Boolean stopOnKeypress;
	@NonNull
	private final Integer port;
	@NonNull
	private final Integer serverSentEventPort;
	@NonNull
	private final Integer mcpServerPort;
	@NonNull
	private final String httpServerHost;
	@NonNull
	private final String serverSentEventServerHost;
	@NonNull
	private final String mcpServerHost;
	@NonNull
	private final Set<@NonNull String> mcpServerAllowedHosts;
	@NonNull
	private final URI oauthIssuerOrigin;
	@NonNull
	private final URI oauthResourceUri;
	@NonNull
	private final URI oauthClientRedirectUri;
	@NonNull
	private final Duration accessTokenExpiration;
	@NonNull
	private final Duration sseAccessTokenExpiration;
	@NonNull
	private final Duration mcpAccessTokenExpiration;
	@NonNull
	private final KeyPair keyPair;
	private final SecretsManager.@NonNull Type secretsManagerType;
	private final CreditCardProcessor.@NonNull Type creditCardProcessorType;
	private final ErrorReporter.@NonNull Type errorReporterType;
	@NonNull
	private final Set<@NonNull String> corsWhitelistedOrigins;

	public Configuration(@NonNull String environment) {
		this(environment, System.getenv());
	}

	Configuration(@NonNull String environment,
			@NonNull Map<@NonNull String, @NonNull String> environmentVariables) {
		requireNonNull(environment);
		requireNonNull(environmentVariables);

		ConfigFile configFile = loadConfigFileForEnvironment(environment);

		this.environment = environment;
		this.runningInDocker = "true".equalsIgnoreCase(environmentVariables.get("TOYSTORE_RUNNING_IN_DOCKER"));
		this.stopOnKeypress = !this.runningInDocker;
		this.port = requireNonNull(configFile.port());
		this.serverSentEventPort = requireNonNull(configFile.serverSentEventPort());
		this.mcpServerPort = requireNonNull(configFile.mcpServerPort());
		String defaultListenerHost = this.runningInDocker ? "0.0.0.0" : "127.0.0.1";
		this.httpServerHost = listenerHost(environmentVariables, "TOYSTORE_HTTP_HOST", defaultListenerHost);
		this.serverSentEventServerHost = listenerHost(environmentVariables, "TOYSTORE_SSE_HOST", defaultListenerHost);
		this.mcpServerHost = listenerHost(environmentVariables, "TOYSTORE_MCP_HOST", defaultListenerHost);
		Set<String> allowedHosts = new LinkedHashSet<>();
		for (String value : environmentVariables.getOrDefault("TOYSTORE_MCP_ALLOWED_HOSTS",
				"localhost,127.0.0.1").split(",", -1)) {
			String host = value.trim();
			if (host.isEmpty())
				throw new IllegalArgumentException("TOYSTORE_MCP_ALLOWED_HOSTS must contain nonempty hostnames or IP literals");
			allowedHosts.add(host);
		}
		this.mcpServerAllowedHosts = Set.copyOf(allowedHosts);
		this.oauthIssuerOrigin = URI.create(environmentVariables.getOrDefault("TOYSTORE_OAUTH_ISSUER",
				"http://127.0.0.1:" + this.port));
		this.oauthResourceUri = URI.create(environmentVariables.getOrDefault("TOYSTORE_OAUTH_RESOURCE",
				"http://127.0.0.1:" + this.mcpServerPort + "/mcp"));
		this.oauthClientRedirectUri = URI.create(environmentVariables.getOrDefault("TOYSTORE_OAUTH_REDIRECT_URI",
				"http://127.0.0.1/oauth/callback"));
		this.accessTokenExpiration = Duration.ofSeconds(configFile.accessTokenExpirationInSeconds());
		this.sseAccessTokenExpiration = Duration.ofSeconds(configFile.sseAccessTokenExpirationInSeconds());
		this.mcpAccessTokenExpiration = Duration.ofSeconds(configFile.mcpAccessTokenExpirationInSeconds());
		this.corsWhitelistedOrigins = configFile.corsWhitelistedOrigins() == null ? Set.of() : configFile.corsWhitelistedOrigins();
		this.secretsManagerType = configFile.secretsManager.type();
		this.creditCardProcessorType = configFile.creditCardProcessor.type();
		this.errorReporterType = configFile.errorReporter.type();
		this.keyPair = loadKeyPair(configFile);

		// Initialize Logback if not done already
		if (System.getProperty("logback.configurationFile") == null)
			System.setProperty("logback.configurationFile", format("config/%s/logback.xml", environment));
	}

	@NonNull
	private static String listenerHost(@NonNull Map<@NonNull String, @NonNull String> environmentVariables,
			@NonNull String variableName, @NonNull String defaultHost) {
		String host = environmentVariables.getOrDefault(variableName, defaultHost).trim();
		if (host.isEmpty())
			throw new IllegalArgumentException(format("%s must not be blank", variableName));
		return host;
	}

	@NonNull
	private KeyPair loadKeyPair(@NonNull ConfigFile configFile) {
		requireNonNull(configFile);

		String algorithm = configFile.keyPair().algorithm();
		String encodedPublicKey = configFile.keyPair().publicKey();
		String encodedPrivateKey = null;

		// Use the appropriate SecretsManager to pull data
		switch (configFile.secretsManager().type()) {
			case MOCK -> encodedPrivateKey = new MockSecretsManager().getKeypairPrivateKey();
			case REAL ->
					throw new UnsupportedOperationException(format("TODO: pull from a real %s implementation", SecretsManager.class.getSimpleName()));
		}

		// Keypair generation is documented at https://www.soklet.com/docs/toystore-app#generating-keypairs
		try {
			KeyFactory keyFactory = KeyFactory.getInstance(algorithm);

			EncodedKeySpec publicKeySpec = new X509EncodedKeySpec(Base64.getDecoder().decode(encodedPublicKey));
			PublicKey publicKey = keyFactory.generatePublic(publicKeySpec);

			EncodedKeySpec privateKeySpec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encodedPrivateKey));
			PrivateKey privateKey = keyFactory.generatePrivate(privateKeySpec);

			return new KeyPair(publicKey, privateKey);
		} catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
			throw new RuntimeException(e);
		}
	}

	@NonNull
	private ConfigFile loadConfigFileForEnvironment(@NonNull String environment) {
		Path configFile = Path.of(format("config/%s/settings.json", environment));

		if (!Files.isRegularFile(configFile))
			throw new IllegalArgumentException(format("Config file not found at %s", configFile.toAbsolutePath()));

		try {
			return GSON.fromJson(Files.readString(configFile, StandardCharsets.UTF_8), ConfigFile.class);
		} catch (IOException e) {
			throw new UncheckedIOException(format("Error reading from %s", configFile.toAbsolutePath()), e);
		}
	}

	// Record that maps to the config/{environment}/settings.json file format
	private record ConfigFile(
			@NonNull Integer port,
			@NonNull Integer serverSentEventPort,
			@NonNull Integer mcpServerPort,
			@NonNull Set<@NonNull String> corsWhitelistedOrigins,
			@NonNull Integer accessTokenExpirationInSeconds,
			@NonNull Integer sseAccessTokenExpirationInSeconds,
			@NonNull Integer mcpAccessTokenExpirationInSeconds,
			@NonNull ConfigKeyPair keyPair,
			@NonNull ConfigSecretsManager secretsManager,
			@NonNull ConfigCreditCardProcessor creditCardProcessor,
			@NonNull ConfigErrorReporter errorReporter
	) {
		public ConfigFile {
			requireNonNull(port);
			requireNonNull(serverSentEventPort);
			requireNonNull(mcpServerPort);
			requireNonNull(corsWhitelistedOrigins);
			requireNonNull(accessTokenExpirationInSeconds);
			requireNonNull(sseAccessTokenExpirationInSeconds);
			requireNonNull(mcpAccessTokenExpirationInSeconds);
			requireNonNull(keyPair);
			requireNonNull(secretsManager);
			requireNonNull(creditCardProcessor);
			requireNonNull(errorReporter);
		}

		private record ConfigKeyPair(
				@NonNull String algorithm,
				@NonNull String publicKey
		) {
			public ConfigKeyPair {
				requireNonNull(algorithm);
				requireNonNull(publicKey);
			}
		}

		private record ConfigSecretsManager(
				SecretsManager.@NonNull Type type
		) {
			public ConfigSecretsManager {
				requireNonNull(type);
			}
		}

		private record ConfigCreditCardProcessor(
				CreditCardProcessor.@NonNull Type type
		) {
			public ConfigCreditCardProcessor {
				requireNonNull(type);
			}
		}

		private record ConfigErrorReporter(
				ErrorReporter.@NonNull Type type
		) {
			public ConfigErrorReporter {
				requireNonNull(type);
			}
		}
	}

	@NonNull
	public static Locale getDefaultLocale() {
		return DEFAULT_LOCALE;
	}

	@NonNull
	public static ZoneId getDefaultTimeZone() {
		return DEFAULT_TIME_ZONE;
	}

	@NonNull
	public String getEnvironment() {
		return this.environment;
	}

	@NonNull
	public Boolean getRunningInDocker() {
		return this.runningInDocker;
	}

	@NonNull
	public Boolean getStopOnKeypress() {
		return this.stopOnKeypress;
	}

	@NonNull
	public Integer getPort() {
		return this.port;
	}

	@NonNull
	public Integer getServerSentEventPort() {
		return this.serverSentEventPort;
	}

	@NonNull
	public Integer getMcpServerPort() {
		return this.mcpServerPort;
	}

	/** HTTP listener bind address; loopback natively, all container interfaces in Docker. */
	@NonNull
	public String getHttpServerHost() {
		return this.httpServerHost;
	}

	/** SSE listener bind address; loopback natively, all container interfaces in Docker. */
	@NonNull
	public String getServerSentEventServerHost() {
		return this.serverSentEventServerHost;
	}

	/**
	 * MCP listener bind address: loopback natively, all container interfaces in
	 * Docker, unless explicitly overridden by {@code TOYSTORE_MCP_HOST}.
	 */
	@NonNull
	public String getMcpServerHost() {
		return this.mcpServerHost;
	}

	/**
	 * Explicit MCP Host allowlist, without ports. Request authorities whose host
	 * is explicitly allowlisted may use any valid port or omit it. Automatically
	 * allowed loopback aliases retain the transport's listener-port rule.
	 */
	@NonNull
	public Set<@NonNull String> getMcpServerAllowedHosts() {
		return this.mcpServerAllowedHosts;
	}

	@NonNull
	public URI getOAuthIssuerOrigin() {
		return this.oauthIssuerOrigin;
	}

	@NonNull
	public URI getOAuthResourceUri() {
		return this.oauthResourceUri;
	}

	@NonNull
	public URI getOAuthClientRedirectUri() {
		return this.oauthClientRedirectUri;
	}

	@NonNull
	public Duration getAccessTokenExpiration() {
		return this.accessTokenExpiration;
	}

	@NonNull
	public Duration getSseAccessTokenExpiration() {
		return this.sseAccessTokenExpiration;
	}

	@NonNull
	public Duration getMcpAccessTokenExpiration() {
		return this.mcpAccessTokenExpiration;
	}

	@NonNull
	public KeyPair getKeyPair() {
		return this.keyPair;
	}

	public SecretsManager.@NonNull Type getSecretsManagerType() {
		return this.secretsManagerType;
	}

	public CreditCardProcessor.@NonNull Type getCreditCardProcessorType() {
		return this.creditCardProcessorType;
	}

	public ErrorReporter.@NonNull Type getErrorReporterType() {
		return this.errorReporterType;
	}

	@NonNull
	public Set<@NonNull String> getCorsWhitelistedOrigins() {
		return this.corsWhitelistedOrigins;
	}
}
