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
import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Provider;
import com.google.inject.matcher.Matchers;
import com.pyranid.Database;
import com.pyranid.TransactionResult;
import com.google.inject.Singleton;
import com.soklet.HttpMethod;
import com.soklet.MarshaledResponse;
import com.soklet.Request;
import com.soklet.ResourceMethod;
import com.soklet.ResourcePathDeclaration;
import com.soklet.Response;
import com.soklet.SokletConfig;
import com.soklet.Simulator;
import com.soklet.SokletSimulator;
import com.soklet.SseEvent;
import com.soklet.SseRequestResult;
import com.soklet.SseRequestResult.HandshakeAccepted;
import com.soklet.SseRequestResult.HandshakeRejected;
import com.soklet.SseRequestResult.RequestFailed;
import com.soklet.SseRequestResult.TerminatedDuringEstablishment;
import com.soklet.toystore.App;
import com.soklet.toystore.Configuration;
import com.soklet.toystore.CurrentContext;
import com.soklet.toystore.model.api.request.AccountAuthenticateRequest;
import com.soklet.toystore.model.api.request.ToyCreateRequest;
import com.soklet.toystore.model.api.request.ToyUpdateRequest;
import com.soklet.toystore.model.api.response.ErrorResponse;
import com.soklet.toystore.model.api.response.PurchaseResponse;
import com.soklet.toystore.model.api.response.PurchaseResponse.PurchaseResponseFactory;
import com.soklet.toystore.model.api.response.PurchaseResponse.PurchaseResponseHolder;
import com.soklet.toystore.model.db.Purchase;
import com.soklet.toystore.model.api.response.ToyResponse;
import com.soklet.toystore.model.api.response.ToyResponse.ToyResponseHolder;
import com.soklet.toystore.model.api.response.ToyResponse.ToysResponseHolder;
import com.soklet.toystore.resource.AccountResource.SseAccessTokenResponseHolder;
import com.soklet.toystore.service.AccountService;
import com.soklet.toystore.service.ToyService;
import com.soklet.toystore.util.Formatter;
import com.soklet.toystore.util.CreditCardProcessor;
import com.soklet.toystore.util.CreditCardProcessor.CreditCardPaymentFailureReason;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.annotation.concurrent.ThreadSafe;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.soklet.toystore.TestMarshaledResponses.responseBodyAsString;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class ToyResourceTests {
	@Test
	@Timeout(60)
	public void purchaseResponseFollowsTheDatabaseOutcome() {
		AtomicBoolean failNextResponse = new AtomicBoolean(true);
		AtomicInteger rowsSeenBeforeFailure = new AtomicInteger();
		List<TransactionResult> transactionResults = new ArrayList<>();
		App app = new App(new Configuration("local"), new AbstractModule() {
			@Provides
			@Singleton
			PurchaseResponseFactory purchaseResponses(Database database,
					Provider<CurrentContext> currentContext, Formatter formatter) {
				return purchase -> {
					if (failNextResponse.compareAndSet(true, false)) {
						rowsSeenBeforeFailure.set(database.query("SELECT * FROM purchase")
								.fetchList(Purchase.class).size());
						database.currentTransaction().orElseThrow()
								.addPostTransactionOperation(transactionResults::add);
						throw new IllegalStateException("Test response failure after the purchase write");
					}
					// The same factory formats the SSE event after the transaction ends.
					database.currentTransaction().ifPresent(transaction ->
							transaction.addPostTransactionOperation(result -> {
								transactionResults.add(result);
								throw new IllegalStateException("Test failure in a post-commit operation");
							}));
					return new PurchaseResponse(currentContext, formatter, purchase);
				};
			}
		});
		Gson gson = app.getInjector().getInstance(Gson.class);
		Database database = app.getInjector().getInstance(Database.class);
		List<SseEvent> events = new ArrayList<>();
		SokletSimulator.run(app.createSimulatorConfig(), simulator -> {
			String token = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			String sseToken = acquireSseAccessToken(simulator, gson, token);
			performSseHandshake(simulator, sseToken, Map.of())
					.registerEventConsumer(events::add);
			ToyResponseHolder toy = createToy(simulator, gson, token, "Rollback toy",
					BigDecimal.ONE, Currency.getInstance("USD"));
			events.clear(); // Ignore the successful toy-created transaction.
			Request purchase = Request.withPath(HttpMethod.POST, "/toys/" + toy.toy().getToyId() + "/purchase")
					.headers(Map.of("Authorization", List.of("Bearer " + token)))
					.body("{\"creditCardNumber\":\"4111111111111111\",\"creditCardExpiration\":\"2099-12\"}"
							.getBytes(StandardCharsets.UTF_8)).build();
			MarshaledResponse failed = simulator.performHttpRequest(purchase).getMarshaledResponse();
			Assertions.assertEquals(500, failed.getStatusCode());
			Assertions.assertEquals(1, rowsSeenBeforeFailure.get(), "The failure must occur after a real purchase write");
			Assertions.assertAll(
					() -> Assertions.assertEquals(0, database.query("SELECT * FROM purchase").fetchList(Purchase.class).size()),
					() -> Assertions.assertEquals(List.of(TransactionResult.ROLLED_BACK), transactionResults),
					() -> Assertions.assertTrue(events.isEmpty(), "A rolled-back purchase must not emit its post-commit SSE event"));
			MarshaledResponse succeeded = simulator.performHttpRequest(purchase).getMarshaledResponse();
			Assertions.assertEquals(200, succeeded.getStatusCode());
			Assertions.assertEquals(List.of(TransactionResult.ROLLED_BACK, TransactionResult.COMMITTED), transactionResults);
			Assertions.assertEquals(1, database.query("SELECT * FROM purchase").fetchList(Purchase.class).size());
			Assertions.assertEquals(1, events.size());
			Assertions.assertEquals("toy-purchased", events.getFirst().getEvent().orElseThrow());
		});
	}

	@Test
	public void invalidInputHasClientErrorResponses() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);
		SokletSimulator.run(app.createSimulatorConfig(), simulator -> {
			String token = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			var headers = Map.of("Authorization", List.of("Bearer " + token));
			for (ToyCreateRequest invalid : List.of(
					new ToyCreateRequest(" \u00a0", BigDecimal.ONE, Currency.getInstance("USD")),
					new ToyCreateRequest("x".repeat(257), BigDecimal.ONE, Currency.getInstance("USD")),
					new ToyCreateRequest("Too expensive", new BigDecimal("100000000"), Currency.getInstance("USD")))) {
				var response = simulator.performHttpRequest(Request.withPath(HttpMethod.POST, "/toys")
						.headers(headers).body(gson.toJson(invalid).getBytes(StandardCharsets.UTF_8)).build()).getMarshaledResponse();
				Assertions.assertEquals(422, response.getStatusCode());
			}
			var response = simulator.performHttpRequest(Request.withPath(HttpMethod.POST, "/toys/00000000-0000-0000-0000-000000000001/purchase")
					.headers(headers).body("{\"creditCardExpiration\":\"invalid\"}".getBytes(StandardCharsets.UTF_8)).build()).getMarshaledResponse();
			Assertions.assertEquals(400, response.getStatusCode());
			var toy = createToy(simulator, gson, token,
					"Purchased toy", BigDecimal.ONE, Currency.getInstance("USD")).toy();
			String purchaseJson = "{\"creditCardNumber\":\"4111111111111111\",\"creditCardExpiration\":\"2099-12\"}";
			var purchased = simulator.performHttpRequest(Request.withPath(HttpMethod.POST, "/toys/" + toy.getToyId() + "/purchase")
					.headers(headers).body(purchaseJson.getBytes(StandardCharsets.UTF_8)).build()).getMarshaledResponse();
			Assertions.assertEquals(200, purchased.getStatusCode());
			var deleted = simulator.performHttpRequest(Request.withPath(HttpMethod.DELETE, "/toys/" + toy.getToyId())
					.headers(headers).build()).getMarshaledResponse();
			Assertions.assertEquals(409, deleted.getStatusCode());
		});
	}

	@Test
	public void jsonMarshalerReplacesAnExistingContentTypeOfAnyCase() throws Exception {
		App app = new App(new Configuration("local"));
		var marshaler = app.getInjector().getInstance(SokletConfig.class).getResponseMarshaler();
		var method = ResourceMethod.fromComponents(HttpMethod.GET, ResourcePathDeclaration.fromPath("/toys"),
				ToyResource.class.getMethod("findToys", String.class), false);
		Response response = Response.withStatusCode(201)
				.headers(Map.of("content-type", List.of("text/plain"), "X-Values", List.of("first", "second")))
				.body(Map.of("name", "Toy")).build();
		var marshaled = marshaler.forResourceMethod(Request.withPath(HttpMethod.GET, "/toys").build(), response, method);

		Assertions.assertEquals(List.of("application/json;charset=UTF-8"), marshaled.getHeaders().get("Content-Type"));
		Assertions.assertEquals(List.of("first", "second"), marshaled.getHeaders().get("X-Values"));
		Assertions.assertEquals(201, marshaled.getStatusCode());
		Assertions.assertEquals(Map.of("name", "Toy"), app.getInjector().getInstance(Gson.class)
				.fromJson(responseBodyAsString(marshaled), Map.class));
	}

	@Test
	public void toyAndPurchasePricesRespectCurrencyMinorUnits() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);
		SokletSimulator.run(app.createSimulatorConfig(), simulator -> {
			String token = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			var headers = Map.of("Authorization", List.of("Bearer " + token), "Accept-Language", List.of("en-US"));
			var toy = createToy(simulator, gson, token, "Kuwaiti toy", new BigDecimal("1.2340"), Currency.getInstance("KWD")).toy();
			Assertions.assertEquals(new BigDecimal("1.234"), toy.getPrice());
			Assertions.assertTrue(toy.getPriceDescription().endsWith("1.234"), toy.getPriceDescription());

			String path = "/toys/" + toy.getToyId();
			var purchase = simulator.performHttpRequest(Request.withPath(HttpMethod.POST, path + "/purchase")
					.headers(headers).body(gson.toJson(Map.of("creditCardNumber", "4111111111111111",
							"creditCardExpiration", "2099-12")).getBytes(StandardCharsets.UTF_8)).build()).getMarshaledResponse();
			Assertions.assertEquals(200, purchase.getStatusCode());
			var purchased = gson.fromJson(responseBodyAsString(purchase), PurchaseResponseHolder.class).purchase();
			Assertions.assertEquals(toy.getPrice(), purchased.getPrice());
			Assertions.assertEquals(toy.getPriceDescription(), purchased.getPriceDescription());

			var update = new ToyUpdateRequest(null, toy.getName(), new BigDecimal("1.2345"), Currency.getInstance("CLF"));
			var updated = simulator.performHttpRequest(Request.withPath(HttpMethod.PUT, path).headers(headers)
					.body(gson.toJson(update).getBytes(StandardCharsets.UTF_8)).build()).getMarshaledResponse();
			Assertions.assertEquals(200, updated.getStatusCode());
			var chileanToy = gson.fromJson(responseBodyAsString(updated), ToyResponseHolder.class).toy();
			Assertions.assertEquals(new BigDecimal("1.2345"), chileanToy.getPrice());
			Assertions.assertTrue(chileanToy.getPriceDescription().endsWith("1.2345"), chileanToy.getPriceDescription());

			var invalidCreate = new ToyCreateRequest("Invalid USD price", new BigDecimal("0.005"), Currency.getInstance("USD"));
			var invalidUpdate = new ToyUpdateRequest(null, toy.getName(), new BigDecimal("1.5"), Currency.getInstance("JPY"));
			for (Request invalid : List.of(
					Request.withPath(HttpMethod.POST, "/toys").headers(headers)
							.body(gson.toJson(invalidCreate).getBytes(StandardCharsets.UTF_8)).build(),
					Request.withPath(HttpMethod.PUT, path).headers(headers)
							.body(gson.toJson(invalidUpdate).getBytes(StandardCharsets.UTF_8)).build())) {
				var rejected = simulator.performHttpRequest(invalid).getMarshaledResponse();
				Assertions.assertEquals(422, rejected.getStatusCode());
				Assertions.assertTrue(gson.fromJson(responseBodyAsString(rejected), ErrorResponse.class).getFieldErrors().containsKey("price"));
			}
			var persisted = app.getInjector().getInstance(ToyService.class).findToyById(toy.getToyId()).orElseThrow();
			Assertions.assertEquals(chileanToy.getPrice(), persisted.price());
			Assertions.assertEquals("CLF", persisted.currency().getCurrencyCode());

			var japaneseToy = createToy(simulator, gson, token, "Japanese toy", new BigDecimal("20.00"), Currency.getInstance("JPY")).toy();
			Assertions.assertEquals(new BigDecimal("20"), japaneseToy.getPrice());
			Assertions.assertTrue(japaneseToy.getPriceDescription().endsWith("20"), japaneseToy.getPriceDescription());
		});
	}

	@Test
	public void testCreateToy() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);

		SokletSimulator.run(app.createSimulatorConfig(), (simulator -> {
			// Get an auth token so we can provide to API calls
			String accessToken = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			Request malformedAuthorizationRequest = Request.withPath(
					HttpMethod.GET, "/toys/export.ndjson")
					.headers(Map.of("Authorization",
							List.of("Bearer" + accessToken)))
					.build();
			MarshaledResponse malformedAuthorizationResponse = simulator
					.performHttpRequest(malformedAuthorizationRequest)
					.getMarshaledResponse();
			Assertions.assertEquals(401,
					malformedAuthorizationResponse.getStatusCode(),
					"A Bearer credential without the required separator was accepted");

			// Create a toy by calling the API
			String name = "Example Toy";
			BigDecimal price = BigDecimal.valueOf(24.99);
			Currency currency = Currency.getInstance("GBP");

			String requestBodyJson = gson.toJson(new ToyCreateRequest(name, price, currency));

			Request request = Request.withPath(HttpMethod.POST, "/toys")
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			MarshaledResponse marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Bad status code");

			String responseBody = responseBodyAsString(marshaledResponse);
			ToyResponseHolder response = gson.fromJson(responseBody, ToyResponseHolder.class);

			// Verify that the toy was created and looks like we expect
			Assertions.assertEquals(name, response.toy().getName(), "Name doesn't match");
			Assertions.assertEquals(price, response.toy().getPrice(), "Price doesn't match");
			Assertions.assertEquals(currency.getCurrencyCode(), response.toy().getCurrencyCode(), "Currency doesn't match");

			// Try to create the same toy again and verify that the backend prevents it
			request = Request.withPath(HttpMethod.POST, "/toys")
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(422, marshaledResponse.getStatusCode().intValue(), "Bad status code");

			responseBody = responseBodyAsString(marshaledResponse);
			ErrorResponse errorResponse = gson.fromJson(responseBody, ErrorResponse.class);

			Assertions.assertTrue(errorResponse.getFieldErrors().keySet().contains("name"),
					"Error response was missing a 'name' field error message");
		}));
	}

	@Test
	public void testSearchToysByLiteralCaseInsensitivePrefix() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);

		SokletSimulator.run(app.createSimulatorConfig(), simulator -> {
			String token = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			for (String name : List.of("Kit_Train", "Kit%Plane", "Kitten", "Model Kit_Train", "Model Kit%Plane"))
				createToy(simulator, gson, token, name, BigDecimal.TEN, Currency.getInstance("USD"));

			for (var example : Map.of("kIT_", "Kit_Train", "kIT%", "Kit%Plane").entrySet()) {
				Request request = Request.withPath(HttpMethod.GET, "/toys")
						.queryParameters(Map.of("query", List.of(example.getKey())))
						.headers(Map.of("Authorization", List.of("Bearer " + token)))
						.build();
				MarshaledResponse response = simulator.performHttpRequest(request).getMarshaledResponse();
				Assertions.assertEquals(200, response.getStatusCode());
				ToysResponseHolder result = gson.fromJson(responseBodyAsString(response), ToysResponseHolder.class);
				Assertions.assertEquals(List.of(example.getValue()), result.toys().stream().map(ToyResponse::getName).toList());
			}
		});
	}

	@Test
	public void testExportToysStreamingNdjson() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);

		SokletSimulator.run(app.createSimulatorConfig(), (simulator -> {
			String accessToken = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			String namePrefix = format("Streaming Export Toy %s", UUID.randomUUID());
			String firstToyName = format("%s A", namePrefix);
			String secondToyName = format("%s B", namePrefix);

			createToy(simulator, gson, accessToken, firstToyName, BigDecimal.valueOf(12.34), Currency.getInstance("USD"));
			createToy(simulator, gson, accessToken, secondToyName, BigDecimal.valueOf(56.78), Currency.getInstance("USD"));

			Request request = Request.withPath(HttpMethod.GET, "/toys/export.ndjson")
					.queryParameters(Map.of("query", List.of(namePrefix)))
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.build();

			MarshaledResponse marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Bad status code");
			Assertions.assertEquals(List.of("application/x-ndjson; charset=UTF-8"),
					marshaledResponse.getHeaders().get("Content-Type"), "Wrong content type");

			String responseBody = responseBodyAsString(marshaledResponse);
			List<ToyResponse> toys = responseBody.lines()
					.filter(line -> !line.isBlank())
					.map(line -> gson.fromJson(line, ToyResponse.class))
					.toList();

			Assertions.assertEquals(2, toys.size(), "Wrong number of exported toys");
			Assertions.assertTrue(toys.stream().anyMatch(toy -> firstToyName.equals(toy.getName())),
					"Missing first exported toy");
			Assertions.assertTrue(toys.stream().anyMatch(toy -> secondToyName.equals(toy.getName())),
					"Missing second exported toy");
		}));
	}

	@Test
	@Timeout(30)
	public void updateReturnsNotFoundWhenDeleteCommitsBeforeTheWrite() throws Exception {
		var updateEntered = new CountDownLatch(1);
		var deleteFinished = new CountDownLatch(1);
		var updateMethod = ToyService.class.getMethod("updateToy", ToyUpdateRequest.class);
		App app = new App(new Configuration("local"), new AbstractModule() {
			@Override
			protected void configure() {
				bindInterceptor(Matchers.subclassesOf(ToyService.class), Matchers.only(updateMethod), call -> {
					updateEntered.countDown();
					Assertions.assertTrue(deleteFinished.await(10, TimeUnit.SECONDS));
					return call.proceed();
				});
			}
		});

		Gson gson = app.getInjector().getInstance(Gson.class);
		SokletSimulator.run(app.createSimulatorConfig(), simulator -> {
			String token = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			var headers = Map.of("Authorization", List.of("Bearer " + token));
			var toy = createToy(simulator, gson, token, "Concurrent toy", BigDecimal.TEN, Currency.getInstance("USD")).toy();
			String path = "/toys/" + toy.getToyId();
			var update = new ToyUpdateRequest(null, "Updated name", BigDecimal.ONE, Currency.getInstance("USD"));
			Request put = Request.withPath(HttpMethod.PUT, path).headers(headers)
					.body(gson.toJson(update).getBytes(StandardCharsets.UTF_8)).build();
			var pending = CompletableFuture.supplyAsync(() -> simulator.performHttpRequest(put).getMarshaledResponse());
			try {
				Assertions.assertTrue(updateEntered.await(10, TimeUnit.SECONDS));
				var deleted = simulator.performHttpRequest(Request.withPath(HttpMethod.DELETE, path).headers(headers).build());
				Assertions.assertEquals(204, deleted.getMarshaledResponse().getStatusCode());
			} finally {
				deleteFinished.countDown();
			}
			Assertions.assertEquals(404, pending.get(10, TimeUnit.SECONDS).getStatusCode());
		});
	}

	@Test
	public void testUpdateToyValidationAndUniqueness() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);

		SokletSimulator.run(app.createSimulatorConfig(), (simulator -> {
			String accessToken = acquireAccessToken(app, "admin@soklet.com", "administrator-password");

			ToyResponseHolder toyA = createToy(simulator, gson, accessToken, "Update Toy A", BigDecimal.valueOf(9.99),
					Currency.getInstance("USD"));
			ToyResponseHolder toyB = createToy(simulator, gson, accessToken, "Update Toy B", BigDecimal.valueOf(19.99),
					Currency.getInstance("USD"));

			ToyUpdateRequest duplicateUpdateRequest = new ToyUpdateRequest(null, toyB.toy().getName(), BigDecimal.valueOf(9.99),
					Currency.getInstance("USD"));

			Request updateRequest = Request.withPath(HttpMethod.PUT, format("/toys/%s", toyA.toy().getToyId()))
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(gson.toJson(duplicateUpdateRequest).getBytes(StandardCharsets.UTF_8))
					.build();

			MarshaledResponse marshaledResponse = simulator.performHttpRequest(updateRequest).getMarshaledResponse();

			Assertions.assertEquals(422, marshaledResponse.getStatusCode().intValue(), "Duplicate toy name was allowed");

			String responseBody = responseBodyAsString(marshaledResponse);
			ErrorResponse errorResponse = gson.fromJson(responseBody, ErrorResponse.class);

			Assertions.assertTrue(errorResponse.getFieldErrors().containsKey("name"),
					"Error response was missing a 'name' field error message");

			ToyUpdateRequest invalidUpdateRequest = new ToyUpdateRequest(null, "Update Toy A", BigDecimal.valueOf(-5),
					Currency.getInstance("USD"));

			updateRequest = Request.withPath(HttpMethod.PUT, format("/toys/%s", toyA.toy().getToyId()))
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(gson.toJson(invalidUpdateRequest).getBytes(StandardCharsets.UTF_8))
					.build();

			marshaledResponse = simulator.performHttpRequest(updateRequest).getMarshaledResponse();

			Assertions.assertEquals(422, marshaledResponse.getStatusCode().intValue(), "Negative toy price was allowed");

			responseBody = responseBodyAsString(marshaledResponse);
			errorResponse = gson.fromJson(responseBody, ErrorResponse.class);

			Assertions.assertTrue(errorResponse.getFieldErrors().containsKey("price"),
					"Error response was missing a 'price' field error message");
		}));
	}

	@Test
	public void testPurchaseToyWithDeclinedCreditCard() {
		// Run the entire app, but use a special credit card processor that declines in certain scenarios.
		// Our app is using Guice for Dependency Injection, which enables these kinds of "surgical" overrides.
		// See https://github.com/google/guice/wiki/GettingStarted for details.
		App app = new App(new Configuration("local"), new AbstractModule() {
			@NonNull
			@Provides
			@Singleton
			public CreditCardProcessor provideCreditCardProcessor() {
				// Our custom processor for testing decline scenarios
				return new CreditCardProcessor() {
					@NonNull
					@Override
					public String makePayment(@NonNull String creditCardNumber,
																		@NonNull BigDecimal amount,
																		@NonNull Currency currency) throws CreditCardPaymentException {
						// Anything over USD$100 exceeds this card's limit
						if (amount.compareTo(BigDecimal.valueOf(100)) > 0 && currency.getCurrencyCode().equals("USD"))
							throw new CreditCardPaymentException(CreditCardPaymentFailureReason.DECLINED);

						return format("fake-%s", UUID.randomUUID());
					}
				};
			}

			@Override
			protected void configure() {
				// Guice module configuration; nothing to do
			}
		});

		Gson gson = app.getInjector().getInstance(Gson.class);

		SokletSimulator.run(app.createSimulatorConfig(), (simulator -> {
			// Get an auth token so we can provide to API calls
			String accessToken = acquireAccessToken(app, "admin@soklet.com", "administrator-password");

			// Create an expensive toy by calling the API
			String name = "Expensive Toy";
			BigDecimal price = BigDecimal.valueOf(150.00);
			Currency currency = Currency.getInstance("USD");

			String requestBodyJson = gson.toJson(new ToyCreateRequest(name, price, currency));

			Request request = Request.withPath(HttpMethod.POST, "/toys")
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			MarshaledResponse marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Expensive toy creation failed");

			String responseBody = responseBodyAsString(marshaledResponse);
			ToyResponseHolder expensiveToyResponse = gson.fromJson(responseBody, ToyResponseHolder.class);

			// Keep a handle to the expensive toy so we can try to purchase it
			UUID expensiveToyId = expensiveToyResponse.toy().getToyId();

			// Now, try to purchase the expensive toy and verify that the backend indicates a CC decline
			request = Request.withPath(HttpMethod.POST, format("/toys/%s/purchase", expensiveToyId))
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(gson.toJson(Map.of(
							"creditCardNumber", "4111111111111111",
							"creditCardExpiration", "2030-01"
					)).getBytes(StandardCharsets.UTF_8))
					.build();

			marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(422, marshaledResponse.getStatusCode().intValue(), "Expensive toy purchase did not fail as expected");

			responseBody = responseBodyAsString(marshaledResponse);
			ErrorResponse errorResponse = gson.fromJson(responseBody, ErrorResponse.class);

			// Ensure the metadata returned in the API response says that the card was declined
			Assertions.assertTrue(Objects.equals(CreditCardPaymentFailureReason.DECLINED.name(), errorResponse.getMetadata().get("failureReason")),
					"Expensive toy error response was missing 'declined' metadata");

			// Now, we create a cheap toy and verify that we don't get declined.
			// First, create a toy by calling the API
			name = "Cheap Toy";
			price = BigDecimal.valueOf(1.99);
			currency = Currency.getInstance("USD");

			requestBodyJson = gson.toJson(new ToyCreateRequest(name, price, currency));

			request = Request.withPath(HttpMethod.POST, "/toys")
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Cheap toy creation failed");

			responseBody = responseBodyAsString(marshaledResponse);
			ToyResponseHolder cheapToyResponse = gson.fromJson(responseBody, ToyResponseHolder.class);

			// Keep a handle to the cheap toy so we can try to purchase it
			UUID cheapToyId = cheapToyResponse.toy().getToyId();

			// Now, try to purchase the cheap toy and verify that we don't get declined
			request = Request.withPath(HttpMethod.POST, format("/toys/%s/purchase", cheapToyId))
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(gson.toJson(Map.of(
							"creditCardNumber", "4111111111111111",
							"creditCardExpiration", "2030-01"
					)).getBytes(StandardCharsets.UTF_8))
					.build();

			marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

			Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Cheap toy purchase did not succeed");

			responseBody = responseBodyAsString(marshaledResponse);
			PurchaseResponseHolder purchaseResponseHolder = gson.fromJson(responseBody, PurchaseResponseHolder.class);

			Assertions.assertEquals(price, purchaseResponseHolder.purchase().getPrice(), "Cheap toy purchase amount mismatch");
			Assertions.assertEquals(currency.getCurrencyCode(), purchaseResponseHolder.purchase().getCurrencyCode(), "Cheap toy purchase currency mismatch");

			ToyService toyService = app.getInjector().getInstance(ToyService.class);
			Assertions.assertTrue(toyService.findPurchaseById(purchaseResponseHolder.purchase().getPurchaseId()).isPresent(),
					"Purchase ID was not found in the database");
		}));
	}

	@NonNull
	private String acquireAccessToken(@NonNull App app,
																				 @NonNull String emailAddress,
																				 @NonNull String password) {
		requireNonNull(app);
		requireNonNull(emailAddress);
		requireNonNull(password);

		AccountService accountService = app.getInjector().getInstance(AccountService.class);

		return CurrentContext.with(Locale.US, ZoneId.of("America/New_York")).build().run(() ->
				accountService.authenticateAccount(new AccountAuthenticateRequest(emailAddress, password))
						.accessToken());
	}

	@NonNull
	private ToyResponseHolder createToy(@NonNull Simulator simulator,
																			@NonNull Gson gson,
																			@NonNull String accessToken,
																			@NonNull String name,
																			@NonNull BigDecimal price,
																			@NonNull Currency currency) {
		requireNonNull(simulator);
		requireNonNull(gson);
		requireNonNull(accessToken);
		requireNonNull(name);
		requireNonNull(price);
		requireNonNull(currency);

		String requestBodyJson = gson.toJson(new ToyCreateRequest(name, price, currency));

		Request request = Request.withPath(HttpMethod.POST, "/toys")
				.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
				.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
				.build();

		MarshaledResponse marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

		Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Toy creation failed");

		String responseBody = responseBodyAsString(marshaledResponse);
		ToyResponseHolder response = gson.fromJson(responseBody, ToyResponseHolder.class);

		Assertions.assertNotNull(response, "Missing toy response");

		return response;
	}

	@Test
	public void testLocalizationFromRequestHeaders() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);

		SokletSimulator.run(app.createSimulatorConfig(), (simulator -> {
			String accessToken = acquireAccessToken(app, "admin@soklet.com", "administrator-password");

			String requestBodyJson = gson.toJson(new ToyCreateRequest("Localized Toy", BigDecimal.valueOf(12.34), Currency.getInstance("USD")));

			Request createRequest = Request.withPath(HttpMethod.POST, "/toys")
					.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			simulator.performHttpRequest(createRequest);

			Request usRequest = Request.withPath(HttpMethod.GET, "/toys")
					.headers(Map.of(
							"Accept-Language", List.of("en-US"),
							"Time-Zone", List.of("America/New_York")
					))
					.build();

			MarshaledResponse usResponse = simulator.performHttpRequest(usRequest).getMarshaledResponse();
			Assertions.assertEquals(200, usResponse.getStatusCode().intValue(), "Bad status code");

			String usBody = responseBodyAsString(usResponse);
			ToyResponse usToy = extractFirstToy(gson, usBody);
			String usPriceDescription = usToy.getPriceDescription();
			String usCreatedAtDescription = usToy.getCreatedAtDescription();

			Request deRequest = Request.withPath(HttpMethod.GET, "/toys")
					.headers(Map.of(
							"Accept-Language", List.of("de-DE"),
							"Time-Zone", List.of("Europe/Berlin")
					))
					.build();

			MarshaledResponse deResponse = simulator.performHttpRequest(deRequest).getMarshaledResponse();
			Assertions.assertEquals(200, deResponse.getStatusCode().intValue(), "Bad status code");

			String deBody = responseBodyAsString(deResponse);
			ToyResponse deToy = extractFirstToy(gson, deBody);
			String dePriceDescription = deToy.getPriceDescription();
			String deCreatedAtDescription = deToy.getCreatedAtDescription();

			Assertions.assertTrue(usPriceDescription.contains("."), "Expected US price to use '.' decimal separator");
			Assertions.assertTrue(dePriceDescription.contains(","), "Expected DE price to use ',' decimal separator");
			Assertions.assertNotEquals(usCreatedAtDescription, deCreatedAtDescription, "Expected time zone to affect createdAtDescription");
		}));
	}

	@Test
	public void testSseBroadcastLocalizationPerAccount() {
		App app = new App(new Configuration("local"));
		Gson gson = app.getInjector().getInstance(Gson.class);

		List<SseEvent> adminEvents = new ArrayList<>();
		List<SseEvent> employeeEvents = new ArrayList<>();

		SokletSimulator.run(app.createSimulatorConfig(), (simulator -> {
			String adminAccessToken = acquireAccessToken(app, "admin@soklet.com", "administrator-password");
			String employeeAccessToken = acquireAccessToken(app, "employee@soklet.com", "employee-password");

			String adminSseAccessToken = acquireSseAccessToken(simulator, gson, adminAccessToken);
			String employeeSseAccessToken = acquireSseAccessToken(simulator, gson, employeeAccessToken);

			HandshakeAccepted adminHandshake = performSseHandshake(simulator, adminSseAccessToken,
					Map.of(
							"Accept-Language", List.of("de-DE"),
							"Time-Zone", List.of("Europe/Berlin")
					));

			HandshakeAccepted employeeHandshake = performSseHandshake(simulator, employeeSseAccessToken,
					Map.of(
							"Accept-Language", List.of("en-US"),
							"Time-Zone", List.of("America/New_York")
					));

			adminHandshake.registerEventConsumer(adminEvents::add);
			employeeHandshake.registerEventConsumer(employeeEvents::add);

			String requestBodyJson = gson.toJson(new ToyCreateRequest("Sse Toy", BigDecimal.valueOf(12.34), Currency.getInstance("USD")));

			Request createRequest = Request.withPath(HttpMethod.POST, "/toys")
					.headers(Map.of("Authorization", List.of("Bearer " + adminAccessToken)))
					.body(requestBodyJson.getBytes(StandardCharsets.UTF_8))
					.build();

			simulator.performHttpRequest(createRequest);
		}));

		Assertions.assertEquals(1, adminEvents.size(), "Wrong number of admin SSE events");
		Assertions.assertEquals(1, employeeEvents.size(), "Wrong number of employee SSE events");
		Assertions.assertEquals("toy-created", adminEvents.get(0).getEvent().orElse(null), "Unexpected admin SSE event type");
		Assertions.assertEquals("toy-created", employeeEvents.get(0).getEvent().orElse(null), "Unexpected employee SSE event type");

		String adminPriceDescription = extractToyFromSseEvent(gson, adminEvents.get(0)).getPriceDescription();
		String employeePriceDescription = extractToyFromSseEvent(gson, employeeEvents.get(0)).getPriceDescription();

		Assertions.assertTrue(adminPriceDescription.contains("."), "Expected admin price to use '.' decimal separator");
		Assertions.assertTrue(employeePriceDescription.contains(","), "Expected employee price to use ',' decimal separator");
		Assertions.assertNotEquals(adminPriceDescription, employeePriceDescription, "Expected locale-specific price formatting");
	}

	@NonNull
	private String acquireSseAccessToken(@NonNull Simulator simulator,
																						@NonNull Gson gson,
																						@NonNull String accessToken) {
		requireNonNull(simulator);
		requireNonNull(gson);
		requireNonNull(accessToken);

		Request request = Request.withPath(HttpMethod.POST, "/accounts/sse-access-token")
				.headers(Map.of("Authorization", List.of("Bearer " + accessToken)))
				.build();

		MarshaledResponse marshaledResponse = simulator.performHttpRequest(request).getMarshaledResponse();

		Assertions.assertEquals(200, marshaledResponse.getStatusCode().intValue(), "Bad status code");

		String responseBody = responseBodyAsString(marshaledResponse);
		SseAccessTokenResponseHolder response = gson.fromJson(responseBody, SseAccessTokenResponseHolder.class);

		Assertions.assertNotNull(response, "Missing SSE access token response");

		return response.accessToken();
	}

	@NonNull
	private HandshakeAccepted performSseHandshake(@NonNull Simulator simulator,
																								@NonNull String sseAccessToken,
																								@NonNull Map<String, List<String>> headers) {
		requireNonNull(simulator);
		requireNonNull(sseAccessToken);
		requireNonNull(headers);

		Request request = Request.withPath(HttpMethod.GET, "/toys/event-source")
				.queryParameters(Map.of("sse-access-token", List.of(sseAccessToken)))
				.headers(headers)
				.build();

		SseRequestResult requestResult = simulator.performSseRequest(request);

		if (requestResult instanceof HandshakeAccepted handshakeAccepted)
			return handshakeAccepted;
		if (requestResult instanceof HandshakeRejected handshakeRejected)
			Assertions.fail("SSE handshake rejected: " + handshakeRejected);
		if (requestResult instanceof TerminatedDuringEstablishment ended)
			Assertions.fail("SSE connection terminated during establishment with " + ended.getStreamTermination().getReason());
		if (requestResult instanceof RequestFailed requestFailed)
			Assertions.fail("SSE request failed: " + requestFailed);

		throw new IllegalStateException(format("Unexpected SSE result: %s", requestResult.getClass()));
	}

	@NonNull
	private ToyResponse extractFirstToy(@NonNull Gson gson,
																			@NonNull String responseBody) {
		requireNonNull(gson);
		requireNonNull(responseBody);

		ToysResponseHolder response = gson.fromJson(responseBody, ToysResponseHolder.class);

		Assertions.assertNotNull(response, "Missing toys response");
		Assertions.assertTrue(response.toys().size() > 0, "No toys in response");

		return response.toys().get(0);
	}

	@NonNull
	private ToyResponse extractToyFromSseEvent(@NonNull Gson gson,
																						@NonNull SseEvent event) {
		requireNonNull(gson);
		requireNonNull(event);

		String data = event.getData().orElse(null);

		if (data == null)
			throw new AssertionError("Missing SSE data");

		ToySseEventPayload payload = gson.fromJson(data, ToySseEventPayload.class);

		Assertions.assertNotNull(payload, "Missing toy SSE payload");

		return payload.toy();
	}

	private record ToySseEventPayload(
			@NonNull ToyResponse toy
	) {
		private ToySseEventPayload {
			requireNonNull(toy);
		}
	}
}
