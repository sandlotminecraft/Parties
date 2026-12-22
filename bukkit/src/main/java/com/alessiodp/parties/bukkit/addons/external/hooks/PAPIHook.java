package com.alessiodp.parties.bukkit.addons.external.hooks;

import com.alessiodp.parties.common.PartiesPlugin;
import com.alessiodp.parties.common.addons.internal.PartiesPlaceholder;
import com.alessiodp.parties.common.parties.objects.PartyImpl;
import com.alessiodp.parties.common.players.objects.PartyPlayerImpl;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import me.clip.placeholderapi.PlaceholderAPI;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public class PAPIHook extends PlaceholderExpansion {
	// Sandlot: how long a main-thread answer is served before it is refreshed in the background (hard-coded, no config key)
	static final long FRESH_NANOS = TimeUnit.SECONDS.toNanos(5);
	
	@NotNull private final PartiesPlugin plugin;
	final PlaceholderCache cache;
	
	public PAPIHook(@NotNull PartiesPlugin plugin) {
		this.plugin = plugin;
		this.cache = new PlaceholderCache(this::compute, FRESH_NANOS, System::nanoTime);
	}
	
	@Override
	public boolean canRegister() {
		return true;
	}
	
	@Override
	public @NotNull String getName() {
		return plugin.getPluginName();
	}
	
	@Override
	public @NotNull String getIdentifier() {
		return "parties";
	}
	
	@Override
	public @NotNull String getAuthor() {
		return "AlessioDP";
	}
	
	@Override
	public @NotNull String getVersion() {
		return plugin.getVersion();
	}
	
	@Override
	public boolean persist(){
		return true;
	}
	
	@Override
	public @NotNull List<String> getPlaceholders() {
		List<String> ret = new ArrayList<>();
		for (PartiesPlaceholder placeholder : PartiesPlaceholder.values()) {
			ret.add("%" + getIdentifier() + "_" + placeholder.getSyntax() + "%");
		}
		return ret;
	}
	
	public String parsePlaceholders(OfflinePlayer player, String msg) {
		return PlaceholderAPI.setPlaceholders(player, msg);
	}
	
	@Override
	public String onRequest(OfflinePlayer offlinePlayer, @NotNull String identifier) {
		if (offlinePlayer == null || PartiesPlaceholder.getPlaceholder(identifier) == null)
			return null; // Unknown placeholder: no work
		// Sandlot: the main thread never waits on Parties' database pool; it is served from the cache
		return Bukkit.isPrimaryThread() ? cache.get(offlinePlayer, identifier) : compute(offlinePlayer, identifier);
	}
	
	/** Sandlot: forget a player's cached placeholders (on quit). */
	public void forget(UUID player) {
		cache.forget(player);
	}
	
	/** Sandlot: stop the cache's refresh thread (on Parties disable). */
	public void shutdownCache() {
		cache.shutdown();
	}
	
	// Upstream's onRequest body, unchanged: may wait on Parties' database pool
	String compute(OfflinePlayer offlinePlayer, String identifier) {
		if (offlinePlayer != null) {
			PartyPlayerImpl partyPlayer = plugin.getPlayerManager().getPlayer(offlinePlayer.getUniqueId());
			PartyImpl party = plugin.getPartyManager().getParty(partyPlayer.getPartyId());
			
			PartiesPlaceholder placeholder = PartiesPlaceholder.getPlaceholder(identifier);
			
			return placeholder != null ? placeholder.formatPlaceholder(partyPlayer, party, identifier) : null;
		}
		return null;
	}
}
