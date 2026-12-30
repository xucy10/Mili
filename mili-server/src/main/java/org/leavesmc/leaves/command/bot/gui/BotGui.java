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

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.world.entity.LivingEntity;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.leavesmc.leaves.bot.BotCreateState;
import org.leavesmc.leaves.bot.BotList;
import org.leavesmc.leaves.bot.BotUtil;
import org.leavesmc.leaves.bot.ServerBot;
import org.leavesmc.leaves.bot.agent.Actions;
import org.leavesmc.leaves.bot.agent.configs.AbstractBotConfig;
import org.leavesmc.leaves.bot.agent.actions.AbstractBotAction;
import org.leavesmc.leaves.bot.agent.actions.ServerLookAction;
import org.leavesmc.leaves.bot.agent.actions.ServerMoveAction;
import org.leavesmc.leaves.bot.agent.actions.ServerRotationAction;
import org.leavesmc.leaves.bot.agent.actions.ServerUseItemToAction;
import org.leavesmc.leaves.command.bot.gui.BotGuiHolder.Page;
import org.leavesmc.leaves.entity.bot.action.MoveAction.MoveDirection;
import org.leavesmc.leaves.event.bot.BotCreateEvent;
import org.leavesmc.leaves.event.bot.BotRemoveEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import static net.kyori.adventure.text.Component.join;
import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.JoinConfiguration.spaces;

/**
 * {@code /bot gui} screens: bot list, per-bot actions/config, move direction, rotation and the
 * manual save/load browser.
 *
 * <p>Every operation that touches a bot state is submitted through that bot's own entity
 * scheduler, so clicking from another region thread never touches the bot directly. Text input
 * (create name / config value) is captured from chat and replayed on the player's own thread.
 */
public final class BotGui {

    private static final Component TITLE_MAIN = text("Mili - Bot Manager", NamedTextColor.DARK_AQUA);
    private static final Component TITLE_ACTIONS = text("Mili - Bot Actions", NamedTextColor.DARK_AQUA);
    private static final Component TITLE_MOVE = text("Mili - Move Direction", NamedTextColor.DARK_AQUA);
    private static final Component TITLE_ROTATION = text("Mili - Rotation", NamedTextColor.DARK_AQUA);
    private static final Component TITLE_CONFIG = text("Mili - Bot Config", NamedTextColor.DARK_AQUA);
    private static final Component TITLE_LOAD = text("Mili - Load Saved Bot", NamedTextColor.DARK_AQUA);

    private static final int BOT_SLOTS = 45;
    private static final long INPUT_TIMEOUT_MS = 120_000L;

    private enum InputKind {
        /** type a name to create a bot */
        NAME,
        /** type a value for one of the bot's configs */
        CONFIG
    }

    private record InputRequest(InputKind kind, @Nullable UUID target,
                                @Nullable AbstractBotConfig<?, ?> config, long deadline) {
    }

    /** players currently expected to type something in chat: uuid -> request */
    private static final Map<UUID, InputRequest> INPUTS = new HashMap<>();

    private BotGui() {
    }

    // ---------------------------------------------------------------------------------------------
    // opening
    // ---------------------------------------------------------------------------------------------

    public static void openMain(@NotNull Player player) {
        show(player, Page.MAIN, null, 0);
    }

    public static void openActions(@NotNull Player player, @NotNull ServerBot bot, int index) {
        show(player, Page.BOT_ACTIONS, bot.getUUID(), index);
    }

    public static void openMoveDirection(@NotNull Player player, @NotNull ServerBot bot) {
        show(player, Page.MOVE_DIRECTION, bot.getUUID(), 0);
    }

    public static void openRotation(@NotNull Player player, @NotNull ServerBot bot) {
        show(player, Page.ROTATION, bot.getUUID(), 0);
    }

    public static void openConfig(@NotNull Player player, @NotNull ServerBot bot) {
        show(player, Page.CONFIG, bot.getUUID(), 0);
    }

    public static void openLoadSaved(@NotNull Player player) {
        show(player, Page.LOAD_SAVED, null, 0);
    }

    private static void show(@NotNull Player player, @NotNull Page page, @Nullable UUID target, int index) {
        Inventory inventory = build(page, target, index);
        runOnPlayer(player, viewer -> viewer.openInventory(inventory));
    }

    // ---------------------------------------------------------------------------------------------
    // building
    // ---------------------------------------------------------------------------------------------

    private static @NotNull Inventory build(@NotNull Page page, @Nullable UUID target, int index) {
        ServerBot bot = target == null ? null : BotList.INSTANCE.getBot(target);
        return switch (page) {
            case MAIN -> buildMain(index);
            case BOT_ACTIONS -> buildActions(bot, index);
            case MOVE_DIRECTION -> buildMoveDirection(bot);
            case ROTATION -> buildRotation(bot);
            case CONFIG -> buildConfig(bot);
            case LOAD_SAVED -> buildLoadSaved();
        };
    }

    private static @NotNull Inventory buildMain(int index) {
        List<ServerBot> bots = new ArrayList<>(BotList.INSTANCE.bots);
        int pageCount = Math.max(1, (bots.size() + BOT_SLOTS - 1) / BOT_SLOTS);
        index = Math.clamp(index, 0, pageCount - 1);

        BotGuiHolder holder = new BotGuiHolder(Page.MAIN, null, index);
        Inventory inventory = Bukkit.createInventory(holder, 54, TITLE_MAIN);
        holder.bind(inventory);
        fillFrame(inventory);

        int offset = index * BOT_SLOTS;
        for (int slot = 0; slot < BOT_SLOTS && offset + slot < bots.size(); slot++) {
            inventory.setItem(slot, botHead(bots.get(offset + slot)));
        }

        inventory.setItem(45, button(Material.ARROW, text("Previous page", NamedTextColor.GRAY),
                List.of(grayLore("Page " + (index + 1) + "/" + pageCount))));
        inventory.setItem(46, button(Material.BOOK, text("Load a saved bot", NamedTextColor.GREEN),
                List.of(grayLore("Pick a manually saved bot"))));
        inventory.setItem(49, button(Material.NETHER_STAR, text("Create a new bot", NamedTextColor.GREEN),
                List.of(grayLore("Click, then type the name in chat"))));
        inventory.setItem(53, button(Material.ARROW, text("Next page", NamedTextColor.GRAY),
                List.of(grayLore("Page " + (index + 1) + "/" + pageCount))));
        return inventory;
    }

    private static @NotNull Inventory buildActions(@Nullable ServerBot bot, int index) {
        List<AbstractBotAction<?>> actions = new ArrayList<>(Actions.getAll());
        actions.sort(Comparator.comparing(AbstractBotAction::getName));
        int actionSlots = 36;
        int pageCount = Math.max(1, (actions.size() + actionSlots - 1) / actionSlots);
        index = Math.clamp(index, 0, pageCount - 1);

        BotGuiHolder holder = new BotGuiHolder(Page.BOT_ACTIONS, bot == null ? null : bot.getUUID(), index);
        Inventory inventory = Bukkit.createInventory(holder, 54, TITLE_ACTIONS);
        holder.bind(inventory);
        fillFrame(inventory);

        inventory.setItem(0, button(Material.BARRIER, text("Back to bot list", NamedTextColor.GRAY), List.of()));
        if (bot != null) {
            inventory.setItem(1, botInfoPaper(bot));
        } else {
            inventory.setItem(1, button(Material.PAPER, text("Missing bot", NamedTextColor.RED), List.of()));
        }
        for (int slot = 2; slot <= 7; slot++) {
            inventory.setItem(slot, filler());
        }

        int offset = index * actionSlots;
        for (int slot = 9; slot <= 44 && offset + (slot - 9) < actions.size(); slot++) {
            inventory.setItem(slot, actionButton(actions.get(offset + (slot - 9))));
        }

        inventory.setItem(45, button(Material.REDSTONE_BLOCK, text("Stop all actions", NamedTextColor.RED), List.of()));
        inventory.setItem(46, button(Material.ENDER_PEARL, text("Teleport to this bot", NamedTextColor.GREEN),
                List.of(grayLore("Brings you to the bot"))));
        inventory.setItem(47, button(Material.WRITABLE_BOOK, text("Bot config", NamedTextColor.AQUA),
                List.of(grayLore("Toggle per-bot settings"))));
        inventory.setItem(48, button(Material.CHEST, text("Save & remove", NamedTextColor.YELLOW),
                List.of(grayLore("Stores the bot and removes it"))));
        inventory.setItem(49, button(Material.BARRIER, text("Remove this bot", NamedTextColor.RED), List.of()));
        inventory.setItem(53, button(Material.CLOCK, text("Refresh", NamedTextColor.GRAY), List.of()));
        return inventory;
    }

    private static @NotNull Inventory buildMoveDirection(@Nullable ServerBot bot) {
        BotGuiHolder holder = new BotGuiHolder(Page.MOVE_DIRECTION, bot == null ? null : bot.getUUID(), 0);
        Inventory inventory = Bukkit.createInventory(holder, 54, TITLE_MOVE);
        holder.bind(inventory);
        fillFrame(inventory);

        inventory.setItem(0, button(Material.BARRIER, text("Back", NamedTextColor.GRAY), List.of()));

        int slot = 2;
        for (MoveDirection direction : MoveDirection.values()) {
            inventory.setItem(slot, button(Material.PAPER, text(capitalize(direction.name), NamedTextColor.AQUA),
                    List.of(grayLore("Set move direction"))));
            slot += 2;
        }
        return inventory;
    }

    private record RotationPreset(String label, float yaw, float pitch) {
        static final int FACE_ME = 0;
        static final int NORTH = 1;
        static final int EAST = 2;
        static final int SOUTH = 3;
        static final int WEST = 4;
        static final int UP = 5;
        static final int DOWN = 6;
    }

    private static @NotNull Inventory buildRotation(@Nullable ServerBot bot) {
        BotGuiHolder holder = new BotGuiHolder(Page.ROTATION, bot == null ? null : bot.getUUID(), 0);
        Inventory inventory = Bukkit.createInventory(holder, 54, TITLE_ROTATION);
        holder.bind(inventory);
        fillFrame(inventory);

        inventory.setItem(0, button(Material.BARRIER, text("Back", NamedTextColor.GRAY), List.of()));

        List<RotationPreset> presets = List.of(
                new RotationPreset("Face me", Float.NaN, 0.0F),
                new RotationPreset("North (-Z)", 180.0F, 0.0F),
                new RotationPreset("East (+X)", -90.0F, 0.0F),
                new RotationPreset("South (+Z)", 0.0F, 0.0F),
                new RotationPreset("West (-X)", 90.0F, 0.0F),
                new RotationPreset("Look up", Float.NaN, -60.0F),
                new RotationPreset("Look down", Float.NaN, 60.0F)
        );

        int slot = 2;
        for (RotationPreset preset : presets) {
            String yawText = Float.isNaN(preset.yaw()) ? "current" : String.valueOf(preset.yaw());
            inventory.setItem(slot, button(Material.COMPASS, text(preset.label(), NamedTextColor.AQUA),
                    List.of(grayLore(String.format(java.util.Locale.US, "yaw=%s pitch=%.0f", yawText, preset.pitch())))));
            slot++;
        }
        return inventory;
    }

    private static @NotNull Inventory buildConfig(@Nullable ServerBot bot) {
        BotGuiHolder holder = new BotGuiHolder(Page.CONFIG, bot == null ? null : bot.getUUID(), 0);
        Inventory inventory = Bukkit.createInventory(holder, 54, TITLE_CONFIG);
        holder.bind(inventory);
        fillFrame(inventory);

        inventory.setItem(0, button(Material.BARRIER, text("Back", NamedTextColor.GRAY), List.of()));
        if (bot == null) {
            inventory.setItem(1, button(Material.PAPER, text("Missing bot", NamedTextColor.RED), List.of()));
            return inventory;
        }

        Collection<AbstractBotConfig<?, ?>> configs = bot.getAllConfigs();
        List<AbstractBotConfig<?, ?>> sorted = new ArrayList<>(configs);
        sorted.sort(Comparator.comparing(AbstractBotConfig::getName));

        int slot = 9;
        for (AbstractBotConfig<?, ?> config : sorted) {
            if (slot >= 54) {
                break;
            }
            AbstractBotConfig<?, ?> perBot = bot.getConfig(config);
            inventory.setItem(slot, button(Material.REPEATER, text(config.getName(), NamedTextColor.AQUA), List.of(
                    grayLore("Current: " + String.valueOf(perBot.getValue())),
                    grayLore("Click, then type the new value in chat")
            )));
            slot++;
        }
        return inventory;
    }

    private static @NotNull Inventory buildLoadSaved() {
        BotGuiHolder holder = new BotGuiHolder(Page.LOAD_SAVED, null, 0);
        Inventory inventory = Bukkit.createInventory(holder, 54, TITLE_LOAD);
        holder.bind(inventory);
        fillFrame(inventory);

        inventory.setItem(0, button(Material.BARRIER, text("Back", NamedTextColor.GRAY), List.of()));

        List<String> names = new ArrayList<>(BotList.INSTANCE.getManualSavedBotList().keySet());
        names.sort(String::compareToIgnoreCase);
        int slot = 1;
        for (String name : names) {
            if (slot >= 54) {
                break;
            }
            boolean online = BotList.INSTANCE.getBotByName(name) != null;
            inventory.setItem(slot, button(Material.PLAYER_HEAD, text(name, online ? NamedTextColor.GRAY : NamedTextColor.GREEN),
                    List.of(grayLore(online ? "Already online" : "Click to load"))));
            slot++;
        }
        if (names.isEmpty()) {
            inventory.setItem(22, button(Material.BARRIER, text("No saved bots", NamedTextColor.GRAY),
                    List.of(grayLore("Use \"Save & remove\" on a bot first"))));
        }
        return inventory;
    }

    // ---------------------------------------------------------------------------------------------
    // item helpers
    // ---------------------------------------------------------------------------------------------

    private static @NotNull ItemStack botHead(@NotNull ServerBot bot) {
        Location location = bot.getLocation();
        ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof SkullMeta skull) {
            skull.setOwningPlayer(bot.getBukkitEntity());
            skull.displayName(text(bot.displayName, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
            skull.lore(List.of(
                    text("World: ", NamedTextColor.GRAY).append(text(location.getWorld().getName(), NamedTextColor.WHITE)),
                    text(String.format(java.util.Locale.US, "XYZ: %.1f / %.1f / %.1f",
                            location.getX(), location.getY(), location.getZ()), NamedTextColor.GRAY),
                    text(String.format(java.util.Locale.US, "Health: %.1f", bot.getHealth()), NamedTextColor.GRAY),
                    text("Actions: " + bot.getBotActions().size(), NamedTextColor.GRAY),
                    text("Click to manage", NamedTextColor.YELLOW)
            ));
            stack.setItemMeta(skull);
        }
        return stack;
    }

    private static @NotNull ItemStack botInfoPaper(@NotNull ServerBot bot) {
        Location location = bot.getLocation();
        ItemStack stack = new ItemStack(Material.PAPER);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(text(bot.displayName, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                text("World: ", NamedTextColor.GRAY).append(text(location.getWorld().getName(), NamedTextColor.WHITE)),
                text(String.format(java.util.Locale.US, "XYZ: %.1f / %.1f / %.1f",
                        location.getX(), location.getY(), location.getZ()), NamedTextColor.GRAY),
                text(String.format(java.util.Locale.US, "Health: %.1f / %.1f", bot.getHealth(), bot.getMaxHealth()), NamedTextColor.GRAY),
                text("Actions: " + bot.getBotActions().size(), NamedTextColor.GRAY)
        ));
        stack.setItemMeta(meta);
        return stack;
    }

    private static @NotNull ItemStack actionButton(@NotNull AbstractBotAction<?> action) {
        String name = action.getName();
        Material material = switch (name) {
            case "attack" -> Material.IRON_SWORD;
            case "break" -> Material.IRON_PICKAXE;
            case "drop" -> Material.HOPPER;
            case "fish" -> Material.FISHING_ROD;
            case "jump" -> Material.RABBIT_FOOT;
            case "look" -> Material.ENDER_EYE;
            case "mount" -> Material.SADDLE;
            case "move" -> Material.MINECART;
            case "rotation" -> Material.COMPASS;
            case "sneak" -> Material.GOLDEN_BOOTS;
            case "swap" -> Material.SHEARS;
            case "swim" -> Material.WATER_BUCKET;
            default -> Material.STICK;
        };
        String hint = switch (name) {
            case "move" -> "Opens the direction picker";
            case "rotation" -> "Opens the rotation picker";
            case "look" -> "Makes the bot face you";
            default -> "Run this action";
        };
        return button(material, text(capitalize(name), NamedTextColor.AQUA), List.of(grayLore(hint)));
    }

    private static @NotNull ItemStack filler() {
        return button(Material.GRAY_STAINED_GLASS_PANE, text(" "), List.of());
    }

    private static void fillFrame(@NotNull Inventory inventory) {
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (slot % 9 == 8) {
                inventory.setItem(slot, filler());
            }
        }
    }

    private static @NotNull Component grayLore(@NotNull String value) {
        return text(value, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false);
    }

    private static @NotNull String capitalize(@NotNull String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (String part : name.split("_")) {
            if (part.isEmpty()) {
                continue;
            }
            out.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1)).append(' ');
        }
        return out.toString().trim();
    }

    private static @NotNull ItemStack button(@NotNull Material material, @NotNull Component name, @NotNull List<Component> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(name.decoration(TextDecoration.ITALIC, false));
        meta.lore(lore.stream().map(line -> line.decoration(TextDecoration.ITALIC, false)).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    // ---------------------------------------------------------------------------------------------
    // chat input
    // ---------------------------------------------------------------------------------------------

    public static boolean isAwaitingInput(@NotNull UUID uuid) {
        InputRequest request = INPUTS.get(uuid);
        if (request == null) {
            return false;
        }
        if (System.currentTimeMillis() > request.deadline()) {
            INPUTS.remove(uuid);
            return false;
        }
        return true;
    }

    /** Creates are typed as a plain name; config edits are typed as a value. */
    public static void requestName(@NotNull Player player) {
        INPUTS.put(player.getUniqueId(),
                new InputRequest(InputKind.NAME, null, null, System.currentTimeMillis() + INPUT_TIMEOUT_MS));
        player.closeInventory();
        player.sendMessage(join(spaces(),
                text("[Bot]", NamedTextColor.DARK_AQUA),
                text("Type the new bot's name in chat.", NamedTextColor.GREEN),
                text("(4-16 chars: a-z A-Z 0-9 _)", NamedTextColor.GRAY)));
    }

    public static void requestConfigValue(@NotNull Player player, @NotNull ServerBot bot, @NotNull AbstractBotConfig<?, ?> config) {
        INPUTS.put(player.getUniqueId(),
                new InputRequest(InputKind.CONFIG, bot.getUUID(), config, System.currentTimeMillis() + INPUT_TIMEOUT_MS));
        player.closeInventory();
        player.sendMessage(join(spaces(),
                text("[Bot]", NamedTextColor.DARK_AQUA),
                text("Type a new value for ", NamedTextColor.GREEN),
                text(config.getName(), NamedTextColor.AQUA),
                text(" (current: " + config.getValue() + ")", NamedTextColor.GRAY)));
    }

    public static void consumeInput(@NotNull Player player, @NotNull String raw) {
        InputRequest request = INPUTS.remove(player.getUniqueId());
        if (request == null || System.currentTimeMillis() > request.deadline()) {
            return;
        }
        if (request.kind() == InputKind.NAME) {
            consumeName(player, raw.trim());
        } else {
            consumeConfigValue(player, request, raw.trim());
        }
    }

    private static void consumeName(@NotNull Player player, @NotNull String name) {
        String fullName = BotUtil.getFullName(name);
        if (!BotUtil.isCreateLegal(fullName)) {
            player.sendMessage(join(spaces(),
                    text("[Bot]", NamedTextColor.DARK_AQUA),
                    text("Invalid name, already taken, blacklisted, or the limit was reached.", NamedTextColor.RED)));
            return;
        }

        runOnPlayer(player, p -> {
            BotCreateState.builder(name, p.getLocation())
                    .createReason(BotCreateEvent.CreateReason.COMMAND)
                    .creator(p)
                    .spawnWithSkin(null);
            p.sendMessage(join(spaces(),
                    text("[Bot]", NamedTextColor.DARK_AQUA),
                    text("Creating ", NamedTextColor.GRAY),
                    text(fullName, NamedTextColor.AQUA)));
        });
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void consumeConfigValue(@NotNull Player player, @NotNull InputRequest request, @NotNull String raw) {
        ServerBot bot = request.target() == null ? null : BotList.INSTANCE.getBot(request.target());
        AbstractBotConfig<?, ?> config = request.config();
        if (bot == null || config == null) {
            player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                    text("That bot is gone; nothing was changed.", NamedTextColor.RED)));
            return;
        }

        Object parsed;
        try {
            parsed = parseValue(config.getValue(), raw);
        } catch (RuntimeException e) {
            player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                    text("Cannot read \"" + raw + "\" (" + e.getMessage() + ")", NamedTextColor.RED)));
            return;
        }

        runOnBot(bot, b -> {
            AbstractBotConfig perBot = config;
            try {
                perBot.setValue(parsed);
                player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                        text("Set ", NamedTextColor.GRAY), text(config.getName(), NamedTextColor.AQUA),
                        text(" = ", NamedTextColor.GRAY), text(String.valueOf(parsed), NamedTextColor.GREEN)));
            } catch (CommandSyntaxException | IllegalArgumentException e) {
                player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                        text("Could not set " + config.getName() + ": " + e.getMessage(), NamedTextColor.RED)));
            }
        });
    }

    /** Mirrors the argument types used by each config: bool / int / double / enum / string. */
    private static @NotNull Object parseValue(@NotNull Object current, @NotNull String raw) {
        String value = raw.trim();
        if (current instanceof Boolean) {
            return Boolean.parseBoolean(value);
        }
        if (current instanceof Integer) {
            return Integer.parseInt(value);
        }
        if (current instanceof Double) {
            return Double.parseDouble(value);
        }
        if (current instanceof Enum<?> constant) {
            Class<?> type = constant.getDeclaringClass();
            for (Object candidate : type.getEnumConstants()) {
                if (((Enum<?>) candidate).name().equalsIgnoreCase(value)) {
                    return candidate;
                }
            }
            throw new IllegalArgumentException("expected one of " + java.util.Arrays.toString(type.getEnumConstants()));
        }
        return value;
    }

    // ---------------------------------------------------------------------------------------------
    // click routing
    // ---------------------------------------------------------------------------------------------

    public static void route(@NotNull Player player, @NotNull BotGuiHolder holder, int slot) {
        ServerBot bot = holder.getTarget() == null ? null : BotList.INSTANCE.getBot(holder.getTarget());
        switch (holder.getPage()) {
            case MAIN -> {
                if (slot >= 0 && slot < BOT_SLOTS) {
                    List<ServerBot> bots = new ArrayList<>(BotList.INSTANCE.bots);
                    int index = holder.getIndex() * BOT_SLOTS + slot;
                    if (index < bots.size()) {
                        openActions(player, bots.get(index), 0);
                    }
                } else if (slot == 45) {
                    openMainPage(player, holder.getIndex() - 1);
                } else if (slot == 53) {
                    openMainPage(player, holder.getIndex() + 1);
                } else if (slot == 46) {
                    openLoadSaved(player);
                } else if (slot == 49) {
                    requestName(player);
                }
            }
            case BOT_ACTIONS -> {
                if (bot == null) {
                    openMain(player);
                    return;
                }
                if (slot == 0) {
                    openMain(player);
                } else if (slot == 45) {
                    runOnBot(bot, b -> b.getBukkitEntity().stopAllActions());
                    player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                            text("Stopped all actions of ", NamedTextColor.GRAY), text(bot.displayName, NamedTextColor.AQUA)));
                    openActions(player, bot, holder.getIndex());
                } else if (slot == 46) {
                    Location location = bot.getBukkitEntity().getLocation();
                    player.teleportAsync(location, TeleportCause.PLUGIN);
                    player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                            text("Teleported to ", NamedTextColor.GRAY), text(bot.displayName, NamedTextColor.AQUA)));
                } else if (slot == 47) {
                    openConfig(player, bot);
                } else if (slot == 48) {
                    runOnBot(bot, b -> BotList.INSTANCE.removeBot(
                            b, BotRemoveEvent.RemoveReason.COMMAND, player, true, false));
                    player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                            text("Saved & removed ", NamedTextColor.GRAY), text(bot.displayName, NamedTextColor.AQUA)));
                    openMain(player);
                } else if (slot == 49) {
                    runOnBot(bot, b -> BotList.INSTANCE.removeBot(
                            b, BotRemoveEvent.RemoveReason.COMMAND, player, false, false));
                    player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                            text("Removed ", NamedTextColor.GRAY), text(bot.displayName, NamedTextColor.AQUA)));
                    openMain(player);
                } else if (slot == 53) {
                    openActions(player, bot, holder.getIndex());
                } else if (slot >= 9 && slot <= 44) {
                    routeAction(player, bot, holder.getIndex(), slot - 9);
                }
            }
            case MOVE_DIRECTION -> {
                if (bot == null) {
                    openMain(player);
                    return;
                }
                if (slot == 0) {
                    openActions(player, bot, 0);
                    return;
                }
                MoveDirection[] directions = MoveDirection.values();
                int pick = (slot - 2) / 2;
                if (pick >= 0 && pick < directions.length) {
                    ServerMoveAction action = new ServerMoveAction();
                    action.setDirection(directions[pick]);
                    runAction(player, bot, action);
                    openActions(player, bot, 0);
                }
            }
            case ROTATION -> {
                if (bot == null) {
                    openMain(player);
                    return;
                }
                if (slot == 0) {
                    openActions(player, bot, 0);
                    return;
                }
                int pick = slot - 2;
                if (pick < RotationPreset.FACE_ME || pick > RotationPreset.DOWN) {
                    return;
                }
                float yaw = player.getLocation().getYaw();
                float pitch = 0.0F;
                switch (pick) {
                    case RotationPreset.NORTH -> yaw = 180.0F;
                    case RotationPreset.EAST -> yaw = -90.0F;
                    case RotationPreset.SOUTH -> yaw = 0.0F;
                    case RotationPreset.WEST -> yaw = 90.0F;
                    case RotationPreset.UP -> pitch = -60.0F;
                    case RotationPreset.DOWN -> pitch = 60.0F;
                    default -> {
                    }
                }
                ServerRotationAction action = new ServerRotationAction();
                action.setYaw(yaw);
                action.setPitch(pitch);
                runAction(player, bot, action);
                openActions(player, bot, 0);
            }
            case CONFIG -> {
                if (bot == null) {
                    openMain(player);
                    return;
                }
                if (slot == 0) {
                    openActions(player, bot, 0);
                    return;
                }
                if (slot < 9) {
                    return;
                }
                AbstractBotConfig<?, ?> config = configAtSlot(bot, slot);
                if (config != null) {
                    requestConfigValue(player, bot, config);
                }
            }
            case LOAD_SAVED -> {
                if (slot == 0) {
                    openMain(player);
                    return;
                }
                if (slot < 1 || slot >= 54) {
                    return;
                }
                String name = savedNameAtSlot(slot);
                if (name != null) {
                    loadSaved(player, name);
                }
            }
        }
    }

    private static @Nullable AbstractBotConfig<?, ?> configAtSlot(@NotNull ServerBot bot, int slot) {
        List<AbstractBotConfig<?, ?>> sorted = new ArrayList<>(bot.getAllConfigs());
        sorted.sort(Comparator.comparing(AbstractBotConfig::getName));
        int index = slot - 9;
        return index >= 0 && index < sorted.size() ? sorted.get(index) : null;
    }

    private static @Nullable String savedNameAtSlot(int slot) {
        List<String> names = new ArrayList<>(BotList.INSTANCE.getManualSavedBotList().keySet());
        names.sort(String::compareToIgnoreCase);
        int index = slot - 1;
        return index >= 0 && index < names.size() ? names.get(index) : null;
    }

    private static void loadSaved(@NotNull Player player, @NotNull String name) {
        if (BotList.INSTANCE.getBotByName(name) != null) {
            player.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                    text("A bot named " + name + " is already online.", NamedTextColor.RED)));
            return;
        }
        runOnPlayer(player, p -> {
            ServerBot loaded = BotList.INSTANCE.loadNewManualSavedBot(name);
            p.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                    text(loaded == null ? "Failed to load " : "Loaded ", loaded == null ? NamedTextColor.RED : NamedTextColor.GREEN),
                    text(name, NamedTextColor.AQUA)));
        });
        openMain(player);
    }

    private static void openMainPage(@NotNull Player player, int index) {
        List<ServerBot> bots = new ArrayList<>(BotList.INSTANCE.bots);
        int pageCount = Math.max(1, (bots.size() + BOT_SLOTS - 1) / BOT_SLOTS);
        show(player, Page.MAIN, null, Math.clamp(index, 0, pageCount - 1));
    }

    private static void routeAction(@NotNull Player player, @NotNull ServerBot bot, int pageIndex, int localSlot) {
        List<AbstractBotAction<?>> actions = new ArrayList<>(Actions.getAll());
        actions.sort(Comparator.comparing(AbstractBotAction::getName));
        int global = pageIndex * 36 + localSlot;
        if (global < 0 || global >= actions.size()) {
            return;
        }
        String name = actions.get(global).getName();

        if (name.equals("move")) {
            openMoveDirection(player, bot);
            return;
        }
        if (name.equals("rotation")) {
            openRotation(player, bot);
            return;
        }
        if (name.equals("look")) {
            ServerLookAction action = new ServerLookAction();
            if (player instanceof org.bukkit.craftbukkit.entity.CraftPlayer craftPlayer) {
                action.setTarget(craftPlayer.getHandle());
            }
            runAction(player, bot, action);
            return;
        }

        AbstractBotAction<?> action = switch (name) {
            // creator is null for this action, so instantiate it directly
            case "use_to" -> new ServerUseItemToAction();
            default -> Objects.requireNonNull(Actions.getForName(name)).create();
        };
        runAction(player, bot, action);
    }

    private static void runAction(@NotNull Player actor, @NotNull ServerBot bot, @NotNull AbstractBotAction<?> action) {
        runOnBot(bot, b -> {
            boolean added = b.addBotAction(action, actor);
            actor.sendMessage(join(spaces(), text("[Bot]", NamedTextColor.DARK_AQUA),
                    text(added ? "Issued " : "Failed to issue ", added ? NamedTextColor.GREEN : NamedTextColor.RED),
                    text(action.getName(), NamedTextColor.AQUA),
                    text(" to ", NamedTextColor.GRAY),
                    text(b.displayName, NamedTextColor.AQUA)));
        });
    }

    // ---------------------------------------------------------------------------------------------
    // scheduling helpers
    // ---------------------------------------------------------------------------------------------

    private static void runOnBot(@NotNull ServerBot bot, @NotNull Consumer<ServerBot> operation) {
        bot.getBukkitEntity().taskScheduler.schedule(
                (LivingEntity entity) -> {
                    if (!bot.isRemoved()) {
                        operation.accept(bot);
                    }
                },
                null,
                1L
        );
    }

    private static void runOnPlayer(@NotNull Player player, @NotNull Consumer<Player> operation) {
        // Bukkit's Player interface has no getBukkitEntity(); go through the Craft implementation,
        // matching how the rest of the codebase reaches an entity scheduler.
        ((org.bukkit.craftbukkit.entity.CraftPlayer) player).taskScheduler.schedule(
                (LivingEntity entity) -> {
                    if (entity instanceof Player living) {
                        operation.accept(living);
                    }
                },
                null,
                1L
        );
    }

}
