package com.alessiodp.parties.bukkit.addons.external;

import com.alessiodp.core.common.configuration.Constants;
import com.alessiodp.parties.bukkit.bootstrap.BukkitPartiesBootstrap;
import com.alessiodp.parties.common.PartiesPlugin;
import lombok.RequiredArgsConstructor;
import org.bukkit.Bukkit;

import com.alessiodp.parties.bukkit.addons.external.hooks.PAPIHook;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

@RequiredArgsConstructor
public class PlaceholderAPIHandler implements Listener {
	@NotNull private final PartiesPlugin plugin;
	private static final String ADDON_NAME = "PlaceholderAPI";
	private static boolean firstTime = true;
	private static boolean active;
	private static PAPIHook hook;
	
	public void init() {
		if (active) {
			// Already active, print hooked then return
			plugin.getLoggerManager().log(String.format(Constants.DEBUG_ADDON_HOOKED, ADDON_NAME), true);
			return;
		}
		
		if (firstTime) {
			firstTime = false; // Register PAPI only one time, this is called by server thread on startup (async not supported)
			if (Bukkit.getPluginManager().isPluginEnabled(ADDON_NAME)) {
				hook = new PAPIHook(plugin);
				
				if (hook.register()) {
					active = true;
					
					// Sandlot: the hook's main-thread cache forgets players on quit and stops its thread when Parties disables
					BukkitPartiesBootstrap bootstrap = (BukkitPartiesBootstrap) plugin.getBootstrap();
					bootstrap.getServer().getPluginManager().registerEvents(this, bootstrap);
					
					plugin.getLoggerManager().log(String.format(Constants.DEBUG_ADDON_HOOKED, ADDON_NAME), true);
				}
			}
		}
	}
	
	@EventHandler(priority = EventPriority.MONITOR)
	public void onPlayerQuit(PlayerQuitEvent event) {
		if (hook != null)
			hook.forget(event.getPlayer().getUniqueId());
	}
	
	@EventHandler(priority = EventPriority.MONITOR)
	public void onPluginDisable(PluginDisableEvent event) {
		// Bukkit fires this for Parties itself while it is disabling, before its listeners are unregistered
		if (hook != null && event.getPlugin() == plugin.getBootstrap())
			hook.shutdownCache();
	}
	
	public static String getPlaceholders(UUID uuid, String message) {
		String ret = message;
		if (active && hook != null)
			ret = hook.parsePlaceholders(Bukkit.getOfflinePlayer(uuid), message);
		return ret;
	}
	
	public static String formatRawPlaceholder(UUID uuid, String placeholder) {
		if (active && hook != null)
			return hook.parsePlaceholders(Bukkit.getOfflinePlayer(uuid), placeholder);
		return null;
	}
}
