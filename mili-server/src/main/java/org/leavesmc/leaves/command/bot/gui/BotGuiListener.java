/*
 * This file is part of Leaves (https://github.com/LeavesMC/Leaves)
 *
 * Leaves is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Leaves is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Leaves. If not, see <https://www.gnu.org/licenses/>.
 */

package org.leavesmc.leaves.command.bot.gui;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.leavesmc.leaves.plugin.MinecraftInternalPlugin;

/**
 * Routes {@code /bot gui} clicks and captures chat input used for bot creation.
 */
public final class BotGuiListener implements Listener {

    private static volatile boolean registered = false;

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        Bukkit.getPluginManager().registerEvents(new BotGuiListener(), MinecraftInternalPlugin.INSTANCE);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClick(final InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof BotGuiHolder holder)) {
            return;
        }
        // The screen is decorative: cancel every click while it is open so items cannot be
        // shifted out of the GUI or dragged around, then only react to clicks inside the top view.
        event.setCancelled(true);
        if (event.getClickedInventory() == null
                || !(event.getClickedInventory().getHolder() instanceof BotGuiHolder)) {
            return;
        }
        if (event.getWhoClicked() instanceof Player player) {
            BotGui.route(player, holder, event.getSlot());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onAsyncChat(final AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        if (!BotGui.isAwaitingInput(player.getUniqueId())) {
            return;
        }
        // Only intercept while the player is answering a prompt (bot name or config value).
        event.setCancelled(true);
        BotGui.consumeInput(player, event.getMessage());
    }
}
