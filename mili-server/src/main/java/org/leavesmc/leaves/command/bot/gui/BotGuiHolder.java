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

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Marks an inventory as one of the {@code /bot gui} screens.
 */
public final class BotGuiHolder implements InventoryHolder {

    public enum Page {
        /** bot list + create/load buttons */
        MAIN,
        /** per-bot actions */
        BOT_ACTIONS,
        /** move direction picker */
        MOVE_DIRECTION,
        /** rotation presets */
        ROTATION,
        /** per-bot config list */
        CONFIG,
        /** manually saved bots */
        LOAD_SAVED
    }

    private final Page page;
    @Nullable
    private final UUID target;
    private final int index;
    private Inventory inventory;

    public BotGuiHolder(@NotNull Page page, @Nullable UUID target, int index) {
        this.page = page;
        this.target = target;
        this.index = index;
    }

    public @NotNull Page getPage() {
        return this.page;
    }

    public @Nullable UUID getTarget() {
        return this.target;
    }

    public int getIndex() {
        return this.index;
    }

    void bind(@NotNull Inventory inventory) {
        this.inventory = inventory;
    }

    @Override
    public @NotNull Inventory getInventory() {
        return this.inventory;
    }
}
