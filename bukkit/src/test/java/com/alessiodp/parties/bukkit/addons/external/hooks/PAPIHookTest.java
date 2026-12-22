package com.alessiodp.parties.bukkit.addons.external.hooks;

import com.alessiodp.parties.common.PartiesPlugin;
import com.alessiodp.parties.common.parties.PartyManager;
import com.alessiodp.parties.common.parties.objects.PartyImpl;
import com.alessiodp.parties.common.players.PlayerManager;
import com.alessiodp.parties.common.players.objects.PartyPlayerImpl;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class PAPIHookTest {
	private static final String ID = "name";
	private static final String UNKNOWN = "no_such_placeholder";

	private final UUID uuid = UUID.randomUUID();
	private final UUID partyId = UUID.randomUUID();
	private final Set<Thread> lookupThreads = ConcurrentHashMap.newKeySet();
	private MockedStatic<Bukkit> bukkit;
	private PartiesPlugin plugin;
	private PlayerManager playerManager;
	private OfflinePlayer player;
	private PAPIHook hook;

	@BeforeEach
	public void setUp() {
		bukkit = mockStatic(Bukkit.class);

		plugin = mock(PartiesPlugin.class);
		playerManager = mock(PlayerManager.class);
		PartyManager partyManager = mock(PartyManager.class);
		PartyPlayerImpl partyPlayer = mock(PartyPlayerImpl.class);
		PartyImpl party = mock(PartyImpl.class);
		when(plugin.getPlayerManager()).thenReturn(playerManager);
		when(plugin.getPartyManager()).thenReturn(partyManager);
		when(playerManager.getPlayer(uuid)).thenAnswer(invocation -> {
			lookupThreads.add(Thread.currentThread());
			return partyPlayer;
		});
		when(partyPlayer.getPartyId()).thenReturn(partyId);
		when(partyManager.getParty(partyId)).thenReturn(party);
		when(party.getName()).thenReturn("Reds");

		player = mock(OfflinePlayer.class);
		when(player.getUniqueId()).thenReturn(uuid);
		hook = new PAPIHook(plugin);
	}

	@AfterEach
	public void tearDown() {
		hook.shutdownCache();
		bukkit.close();
	}

	@Test
	public void testOffMainComputesDirectly() {
		bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);

		assertEquals("Reds", hook.onRequest(player, ID));
		assertTrue(lookupThreads.contains(Thread.currentThread()), "computed on the calling thread");
		assertFalse(hook.cache.isCached(uuid, ID));
		assertFalse(hook.cache.isRefreshing(uuid, ID));
	}

	@Test
	public void testOnMainServesFromTheCache() throws InterruptedException {
		bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);

		assertEquals("", hook.onRequest(player, ID)); // no entry yet; nothing computed on main
		verify(playerManager, timeout(5000)).getPlayer(uuid);
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!hook.cache.isCached(uuid, ID) && System.nanoTime() < deadline)
			Thread.sleep(1);

		assertEquals("Reds", hook.onRequest(player, ID));
		assertFalse(lookupThreads.contains(Thread.currentThread()), "never computed on main");
		assertEquals(PlaceholderCache.THREAD_NAME, lookupThreads.iterator().next().getName());
	}

	@Test
	public void testUnknownIdentifierReturnsNullWithoutTouchingTheCache() {
		bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
		assertNull(hook.onRequest(player, UNKNOWN));
		bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
		assertNull(hook.onRequest(player, UNKNOWN));

		assertFalse(hook.cache.isCached(uuid, UNKNOWN));
		assertFalse(hook.cache.isRefreshing(uuid, UNKNOWN));
		verifyNoInteractions(plugin);
	}

	@Test
	public void testNullPlayerReturnsNull() {
		bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
		assertNull(hook.onRequest(null, ID));
		verifyNoInteractions(plugin);
	}

	@Test
	public void testForgetDropsThePlayersEntries() throws InterruptedException {
		bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
		hook.onRequest(player, ID);
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!hook.cache.isCached(uuid, ID) && System.nanoTime() < deadline)
			Thread.sleep(1);
		assertTrue(hook.cache.isCached(uuid, ID));

		hook.forget(uuid);
		assertFalse(hook.cache.isCached(uuid, ID));
	}
}
