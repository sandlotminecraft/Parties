package com.alessiodp.parties.bukkit.addons.external.hooks;

import org.bukkit.OfflinePlayer;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Sandlot: answers main-thread PlaceholderAPI requests without waiting on Parties' database pool.
 * <p>
 * Stale-while-revalidate with a single-flight refresh per (player, identifier): {@link #get} returns the last
 * computed value (or {@code ""} before the first one) and, when that value is missing or older than
 * {@code freshNanos}, hands one refresh to a dedicated daemon thread named {@value #THREAD_NAME}.
 * The refresh must never run on Parties' own database pool: {@code compute} joins that pool, and a join from
 * the pool's single thread would deadlock it.
 */
final class PlaceholderCache {
	static final String THREAD_NAME = "Parties-PAPI";
	static final String LOGGER_NAME = "Parties";
	private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
	private static final long NEVER = Long.MIN_VALUE;
	private static final Logger LOGGER = Logger.getLogger(LOGGER_NAME);

	private final BiFunction<OfflinePlayer, String, String> compute;
	private final long freshNanos;
	private final LongSupplier clock;
	private final ConcurrentHashMap<UUID, ConcurrentHashMap<String, Entry>> entries = new ConcurrentHashMap<>();
	private final Set<Key> inFlight = ConcurrentHashMap.newKeySet();
	private final ExecutorService executor;
	// Written only by the single refresh thread
	private long lastWarnAt = NEVER;
	private int suppressedWarnings;
	private volatile boolean closed;

	PlaceholderCache(BiFunction<OfflinePlayer, String, String> compute, long freshNanos, LongSupplier clock) {
		this.compute = compute;
		this.freshNanos = freshNanos;
		this.clock = clock;
		this.executor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, THREAD_NAME);
			thread.setDaemon(true); // never holds up a server stop
			return thread;
		});
	}

	/**
	 * Main thread. Never waits: returns the cached value, or {@code ""} when there is none yet, and schedules a
	 * refresh when the value is missing or stale.
	 */
	String get(OfflinePlayer player, String identifier) {
		if (closed)
			return "";
		UUID uuid = player.getUniqueId();
		ConcurrentHashMap<String, Entry> perPlayer = entries.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>());
		Entry entry = perPlayer.get(identifier);
		if (entry == null) {
			schedule(player, new Key(uuid, identifier), perPlayer);
			return "";
		}
		if (clock.getAsLong() - entry.computedAt >= freshNanos)
			schedule(player, new Key(uuid, identifier), perPlayer);
		return entry.value;
	}

	/** On quit: drops the player's entries; a refresh still running for them discards its result. */
	void forget(UUID player) {
		entries.remove(player);
	}

	/** On Parties disable: stops the refresh thread and clears every entry. */
	void shutdown() {
		closed = true;
		executor.shutdownNow();
		entries.clear();
		inFlight.clear();
	}

	/** Visible for tests: whether a refresh of the key is scheduled or running. */
	boolean isRefreshing(UUID player, String identifier) {
		return inFlight.contains(new Key(player, identifier));
	}

	/** Visible for tests: whether the key has a stored value. */
	boolean isCached(UUID player, String identifier) {
		ConcurrentHashMap<String, Entry> perPlayer = entries.get(player);
		return perPlayer != null && perPlayer.containsKey(identifier);
	}

	private void schedule(OfflinePlayer player, Key key, ConcurrentHashMap<String, Entry> perPlayer) {
		if (!inFlight.add(key))
			return; // single flight: this key is already queued or running
		try {
			executor.execute(() -> refresh(player, key, perPlayer));
		} catch (RejectedExecutionException ex) {
			inFlight.remove(key); // shut down meanwhile
		}
	}

	private void refresh(OfflinePlayer player, Key key, ConcurrentHashMap<String, Entry> perPlayer) {
		try {
			long startedAt = clock.getAsLong();
			String value = compute.apply(player, key.identifier);
			if (entries.get(key.player) == perPlayer) // forgotten meanwhile: drop the result
				perPlayer.put(key.identifier, new Entry(value, startedAt));
		} catch (RuntimeException ex) {
			warn(key.identifier, ex); // keep the previous value; the next get retries
		} finally {
			inFlight.remove(key);
		}
	}

	private void warn(String identifier, RuntimeException ex) {
		long now = clock.getAsLong();
		if (lastWarnAt != NEVER && now - lastWarnAt < WARN_INTERVAL_NANOS) {
			suppressedWarnings++;
			return;
		}
		lastWarnAt = now;
		int suppressed = suppressedWarnings;
		suppressedWarnings = 0;
		LOGGER.log(Level.WARNING, String.format("[Parties] Refreshing placeholder '%s' off the main thread failed, keeping the previous value (%d similar failures suppressed in the last minute)",
				identifier, suppressed), ex);
	}

	private static final class Entry {
		private final String value; // null for an identifier that formats to null
		private final long computedAt;

		private Entry(String value, long computedAt) {
			this.value = value;
			this.computedAt = computedAt;
		}
	}

	private static final class Key {
		private final UUID player;
		private final String identifier;

		private Key(UUID player, String identifier) {
			this.player = player;
			this.identifier = identifier;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof Key)) return false;
			Key other = (Key) o;
			return player.equals(other.player) && identifier.equals(other.identifier);
		}

		@Override
		public int hashCode() {
			return Objects.hash(player, identifier);
		}
	}
}
