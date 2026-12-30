package org.leavesmc.leaves.util;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.DyeColor;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Wool-hopper style experience counter, backing the Carpet TIS rule {@code hopperXpCounters}.
 *
 * <p>Mirrors {@link HopperCounter}'s shape: one sample per wool colour, holding the total absorbed
 * experience, the orb count and the start time. Unlike items, experience orbs never pass through a
 * container, so they are absorbed directly by the counter hook in HopperBlockEntity.
 */
public final class XpCounter {

    private static volatile boolean enabled = false;
    private static final Map<DyeColor, long[]> STATE = new EnumMap<>(DyeColor.class);

    private XpCounter() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(final boolean value) {
        enabled = value;
    }

    /** [totalXp, orbCount, startGameTime, startMillis] */
    public static void add(final MinecraftServer server, final DyeColor color, final int xp) {
        final long[] state = STATE.computeIfAbsent(color, c -> new long[4]);
        if (state[2] == 0L) {
            state[2] = server.overworld().getGameTime();
            state[3] = System.currentTimeMillis();
        }
        state[0] += xp;
        state[1]++;
    }

    public static void reset(final MinecraftServer server, final DyeColor color) {
        final long[] state = new long[4];
        state[2] = server.overworld().getGameTime();
        state[3] = System.currentTimeMillis();
        STATE.put(color, state);
    }

    public static void resetAll(final MinecraftServer server, final boolean fresh) {
        STATE.clear();
        if (!fresh) {
            final long gameTime = server.overworld().getGameTime();
            final long millis = System.currentTimeMillis();
            for (final DyeColor color : DyeColor.values()) {
                final long[] state = new long[4];
                state[2] = gameTime;
                state[3] = millis;
                STATE.put(color, state);
            }
        }
    }

    public static List<Component> format(final DyeColor color, final boolean realTime) {
        final long[] state = STATE.get(color);
        final Component coloredName = Component.text(color.getName(), TextColor.color(color.getTextColor()));
        if (state == null || state[2] == 0L) {
            return List.of(Component.text().append(coloredName, Component.text(" XP counter hasn't started yet")).build());
        }

        final long elapsedTicks = realTime
                ? Math.max((System.currentTimeMillis() - state[3]) / 50L, 1L)
                : Math.max(net.minecraft.server.MinecraftServer.getServer().overworld().getGameTime() - state[2], 1L);
        final double hours = elapsedTicks / 72000.0D;
        final long total = state[0];

        final List<Component> lines = new ArrayList<>();
        lines.add(Component.text().append(
                Component.text("XP for "), coloredName,
                Component.text(String.format(java.util.Locale.US, " (%.2f min), total: %d, (%.2f/h):",
                                elapsedTicks / 1200.0D, total, hours > 0.0D ? total / hours : 0.0D)))
                .build());
        lines.add(Component.text().append(
                Component.text("orbs: "), Component.text(Long.toString(state[1])))
                .color(NamedTextColor.GRAY).build());
        return lines;
    }

    public static List<Component> formatAll(final boolean realTime) {
        final List<Component> lines = new ArrayList<>();
        for (final DyeColor color : DyeColor.values()) {
            lines.addAll(format(color, realTime));
        }
        return lines;
    }
}
