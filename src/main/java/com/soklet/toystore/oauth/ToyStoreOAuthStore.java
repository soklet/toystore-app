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

import com.revetsec.StoreAdmission;
import com.revetsec.StoreCommitTiming;
import com.revetsec.StoreTemporalCondition;
import com.revetsec.StoreTimeObservation;
import com.revetsec.oauth.server.OAuthAuthorizationServerStore;
import com.revetsec.oauth.server.OAuthStoreCommitReceipt;
import com.revetsec.oauth.server.OAuthStoreCommitStatus;
import com.revetsec.oauth.server.OAuthStoreEntry;
import com.revetsec.oauth.server.OAuthStoreKey;
import com.revetsec.oauth.server.OAuthStoreReadResult;
import com.revetsec.oauth.server.OAuthStoreTransaction;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static java.util.Objects.requireNonNull;

/** Process-local issuer store adapted from the Revetsec self-issued example. */
final class ToyStoreOAuthStore implements OAuthAuthorizationServerStore {
	private static final Duration MAXIMUM_BUDGET = Duration.ofSeconds(30);
	private static final Duration CLOCK_UNCERTAINTY = Duration.ofMillis(250);

	private final ReentrantLock lock = new ReentrantLock();
	private final int capacity;
	private final long maximumBytes;
	// All mutable state is guarded by the store lock.
	private Map<OAuthStoreKey, OAuthStoreEntry> entries = new LinkedHashMap<>();
	private Set<String> activatedScopes = new HashSet<>();
	@Nullable
	private SecureRandom random;
	@Nullable
	private StoreAdmission admission;
	@Nullable
	private String clockGeneration;
	@Nullable
	private Instant anchor;
	private long anchorNanos;
	private long lastNanos;
	private boolean continuityLost;

	ToyStoreOAuthStore(int capacity, long maximumBytes) {
		if (capacity < 2 || capacity > 4096 || maximumBytes < 1024 || maximumBytes > 16_777_216)
			throw unavailable();
		this.capacity = capacity;
		this.maximumBytes = maximumBytes;
	}

	@Override
	@NonNull
	public OAuthStoreReadResult read(@NonNull OAuthStoreKey key, @NonNull Duration budget) {
		requireNonNull(key);
		long startedAt = System.nanoTime();
		long budgetNanos = budgetNanos(budget);
		if (!acquire(budgetNanos))
			return OAuthStoreReadResult.Unavailable.get();
		try {
			if (expired(startedAt, budgetNanos) || missingRoot(key))
				return OAuthStoreReadResult.Unavailable.get();
			StoreTimeObservation observation = observe();
			if (expired(startedAt, budgetNanos))
				return OAuthStoreReadResult.Unavailable.get();
			return OAuthStoreReadResult.Available.fromObservation(key, this.entries.get(key), observation);
		} catch (RuntimeException failure) {
			return OAuthStoreReadResult.Unavailable.get();
		} finally {
			this.lock.unlock();
		}
	}

	@Override
	@NonNull
	public OAuthStoreCommitReceipt commit(@NonNull OAuthStoreTransaction transaction, @NonNull Duration budget) {
		requireNonNull(transaction);
		long startedAt = System.nanoTime();
		long budgetNanos = budgetNanos(budget);
		if (!acquire(budgetNanos))
			return refuse(OAuthStoreCommitStatus.UNAVAILABLE);
		try {
			if (expired(startedAt, budgetNanos) || missingRoot(transaction.getConditions().getFirst().getKey()))
				return refuse(OAuthStoreCommitStatus.UNAVAILABLE);
			StoreAdmission current = operationalAdmission();
			if (!sameAdmission(current, transaction.getExpectedAdmission()))
				return refuse(OAuthStoreCommitStatus.FENCED);
			for (OAuthStoreTransaction.Condition condition : transaction.getConditions()) {
				OAuthStoreEntry existing = this.entries.get(condition.getKey());
				Optional<String> version = Optional.ofNullable(existing).map(OAuthStoreEntry::getVersion);
				if (!condition.getExpectedVersion().equals(version))
					return refuse(OAuthStoreCommitStatus.CONFLICT);
			}

			OAuthStoreCommitReceipt committed;
			if (transaction.getPurpose() == OAuthStoreTransaction.Purpose.FENCE_ONLY) {
				committed = OAuthStoreCommitReceipt.fromFenceAdmission(current);
			} else {
				StoreTemporalCondition condition = transaction.getTemporalCondition().orElseThrow();
				if (!Objects.equals(this.clockGeneration, condition.getClockGeneration()))
					return refuse(OAuthStoreCommitStatus.FENCED);
				if (!(observe() instanceof StoreTimeObservation.Healthy validated))
					return refuse(OAuthStoreCommitStatus.TIME_UNAVAILABLE);
				Instant observedAt = validated.getObservedAt();
				if (observedAt.isBefore(condition.getNotBeforeInclusive()))
					return refuse(OAuthStoreCommitStatus.TIME_BEFORE_FLOOR);
				Instant ceiling = condition.getValidBeforeExclusive().orElse(null);
				if (ceiling != null && !observedAt.isBefore(ceiling))
					return refuse(OAuthStoreCommitStatus.TIME_EXPIRED);
				committed = OAuthStoreCommitReceipt.fromCommittedTiming(StoreCommitTiming.fromTimes(validated, null));
			}
			if (transaction.getMutations().isEmpty())
				return expired(startedAt, budgetNanos) ? refuse(OAuthStoreCommitStatus.UNAVAILABLE) : committed;

			Map<OAuthStoreKey, OAuthStoreEntry> next = new LinkedHashMap<>(this.entries);
			Set<String> nextActivatedScopes = new HashSet<>(this.activatedScopes);
			for (OAuthStoreTransaction.Mutation mutation : transaction.getMutations()) {
				OAuthStoreKey key = mutation.getKey();
				if (mutation.getKind() == OAuthStoreTransaction.Mutation.Kind.REMOVE) {
					if (permanent(key))
						return refuse(OAuthStoreCommitStatus.CONFLICT);
					next.remove(key);
				} else {
					next.put(key, mutation.getEntry().orElseThrow());
					if (key.getKind() == OAuthStoreKey.Kind.ISSUER_STATE)
						nextActivatedScopes.add(scope(key));
				}
			}
			if (next.size() > this.capacity || chargedBytes(next) > this.maximumBytes)
				return refuse(OAuthStoreCommitStatus.CAPACITY);
			if (expired(startedAt, budgetNanos))
				return refuse(OAuthStoreCommitStatus.UNAVAILABLE);

			this.entries = next;
			this.activatedScopes = nextActivatedScopes;
			return committed;
		} catch (RuntimeException failure) {
			return refuse(OAuthStoreCommitStatus.UNAVAILABLE);
		} finally {
			this.lock.unlock();
		}
	}

	@NonNull
	private StoreAdmission operationalAdmission() {
		StoreAdmission current = this.admission;
		if (current == null) {
			current = StoreAdmission.fromIdentifiers(identity(), identity());
			this.clockGeneration = identity();
			this.admission = current;
		}
		return current;
	}

	@NonNull
	private StoreTimeObservation observe() {
		StoreAdmission current = operationalAdmission();
		Instant established = this.anchor;
		if (established == null && !this.continuityLost) {
			long before = System.nanoTime();
			Instant captured = Instant.now();
			long after = System.nanoTime();
			long bracket = after - before;
			if (bracket < 0 || bracket > CLOCK_UNCERTAINTY.toNanos() || !supported(captured)) {
				this.continuityLost = true;
			} else {
				this.anchor = captured;
				this.anchorNanos = after;
				this.lastNanos = after;
				established = captured;
			}
		}
		if (established == null || this.continuityLost)
			return StoreTimeObservation.Unavailable.fromAdmission(current);
		try {
			long now = System.nanoTime();
			long elapsed = Math.subtractExact(now, this.anchorNanos);
			long sinceLast = Math.subtractExact(now, this.lastNanos);
			if (elapsed < 0 || sinceLast < 0)
				throw unavailable();
			this.lastNanos = now;
			Instant point = established.plusNanos(elapsed);
			if (!supported(point))
				throw unavailable();
			return StoreTimeObservation.Healthy.fromObservation(current, requireNonNull(this.clockGeneration), point, CLOCK_UNCERTAINTY);
		} catch (RuntimeException failure) {
			this.continuityLost = true;
			return StoreTimeObservation.Unavailable.fromAdmission(current);
		}
	}

	@NonNull
	private String identity() {
		SecureRandom source = this.random;
		if (source == null) {
			source = new SecureRandom();
			this.random = source;
		}
		byte[] bytes = new byte[32];
		source.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private boolean missingRoot(@NonNull OAuthStoreKey key) {
		String namespace = scope(key);
		boolean containsData = false;
		for (OAuthStoreKey present : this.entries.keySet()) {
			if (scope(present).equals(namespace)) {
				if (present.getKind() == OAuthStoreKey.Kind.ISSUER_STATE)
					return false;
				containsData = true;
			}
		}
		return containsData || this.activatedScopes.contains(namespace);
	}

	private boolean acquire(long nanos) {
		if (nanos <= 0 || Thread.currentThread().isInterrupted())
			return false;
		try {
			return this.lock.tryLock(nanos, TimeUnit.NANOSECONDS);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private static long budgetNanos(@NonNull Duration budget) {
		requireNonNull(budget);
		if (budget.isNegative() || budget.isZero())
			return 0;
		return budget.compareTo(MAXIMUM_BUDGET) >= 0 ? MAXIMUM_BUDGET.toNanos() : budget.toNanos();
	}

	private static boolean expired(long startedAt, long budget) {
		long elapsed = System.nanoTime() - startedAt;
		return Thread.currentThread().isInterrupted() || elapsed < 0 || elapsed >= budget;
	}

	private static boolean supported(@NonNull Instant time) {
		return time.getEpochSecond() >= 0 && time.getEpochSecond() <= 253_402_300_799L;
	}

	private static boolean sameAdmission(@NonNull StoreAdmission expected, @NonNull StoreAdmission actual) {
		return expected.getAuthorityId().equals(actual.getAuthorityId())
				&& expected.getRecoveryGeneration().equals(actual.getRecoveryGeneration());
	}

	@NonNull
	private static String scope(@NonNull OAuthStoreKey key) {
		return key.getStorageKey().split(":")[3];
	}

	private static boolean permanent(@NonNull OAuthStoreKey key) {
		return key.getKind() == OAuthStoreKey.Kind.ISSUER_STATE || key.getKind() == OAuthStoreKey.Kind.SUBJECT_STATE;
	}

	private static long chargedBytes(@NonNull Map<OAuthStoreKey, OAuthStoreEntry> entries) {
		long used = 0;
		for (OAuthStoreEntry entry : entries.values())
			used += entry.getKey().getStorageKey().length() + entry.getVersion().length() + entry.toSealedForm().length() + 128L;
		return used;
	}

	@NonNull
	private static OAuthStoreCommitReceipt refuse(@NonNull OAuthStoreCommitStatus status) {
		return OAuthStoreCommitReceipt.fromRefusal(status);
	}

	@NonNull
	private static IllegalStateException unavailable() {
		return new IllegalStateException("Local issuer store unavailable.");
	}
}
