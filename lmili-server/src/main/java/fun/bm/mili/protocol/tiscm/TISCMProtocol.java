package fun.bm.mili.protocol.tiscm;

import com.mojang.logging.LogUtils;
import fun.bm.mili.carpet.config.modules.GeneralCompatConfig;
import io.papermc.paper.ServerBuildInfo;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Contract;
import org.leavesmc.leaves.protocol.core.LeavesCustomPayload;
import org.leavesmc.leaves.protocol.core.LeavesProtocol;
import org.leavesmc.leaves.protocol.core.ProtocolHandler;
import org.leavesmc.leaves.protocol.core.ProtocolUtils;
import org.slf4j.Logger;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@LeavesProtocol.Register(namespace = TISCMProtocol.PROTOCOL_ID)
public class TISCMProtocol implements LeavesProtocol {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final String PROTOCOL_ID = "tiscm";
    private static final String PLATFORM_NAME = "mili";
    private static final String PLATFORM_VERSION = ServerBuildInfo.buildInfo().asString(ServerBuildInfo.StringRepresentation.VERSION_SIMPLE);
    private static final Map<String, EnumSet<S2CPacket>> CLIENT_SUPPORTED_PACKETS = new ConcurrentHashMap<>();

    @Contract("_ -> new")
    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(PROTOCOL_ID, path);
    }

    public static void broadcastMsptSample(long tickCounter, long nanosecond) {
        // Mili start - lmili-abi: 惰性维护（过期 presence / 到期 ticket 释放），
        // 挂在已有的每 global tick 采样路径上，避免额外调度线程。
        try {
            if (fun.bm.mili.lmili.api.abi.LmiliAbi.isAvailable()
                    && fun.bm.mili.lmili.api.abi.LmiliAbi.highPrivilege()
                            instanceof fun.bm.mili.lmili.abi.HighPrivilegeAbiImpl impl) {
                impl.evictStale(tickCounter);
            }
        } catch (Throwable ignored) {
        }
        // Mili end
        if (!GeneralCompatConfig.tiscmNetworkProtocol || !GeneralCompatConfig.syncServerMsptMetricsData) {
            return;
        }

        // Mili start - fix: this runs every global tick; MSPT_METRICS_SAMPLE is not a handshake
        // packet, so when no client registered support we can skip building the NBT/payload entirely
        if (CLIENT_SUPPORTED_PACKETS.isEmpty()) {
            return;
        }
        // Mili end - fix: skip payload allocation when nobody listens

        CompoundTag nbt = new CompoundTag();
        nbt.putInt("version", 2);
        nbt.putLong("millisecond", nanosecond / 1_000_000L);
        nbt.putLong("nanosecond", nanosecond);
        nbt.putString("type", "tick_server_method");

        TISCMPayload payload = new TISCMPayload(S2CPacket.MSPT_METRICS_SAMPLE.id, nbt);
        for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            if (supports(player, S2CPacket.MSPT_METRICS_SAMPLE)) {
                ProtocolUtils.sendPayloadPacket(player, payload);
            }
        }
    }

    @ProtocolHandler.PayloadReceiver(payload = TISCMPayload.class)
    public static void handlePayload(ServerPlayer player, TISCMPayload payload) {
        if (!GeneralCompatConfig.tiscmNetworkProtocol) {
            return;
        }

        Optional<C2SPacket> packetType = C2SPacket.fromId(payload.packetId());
        if (packetType.isEmpty()) {
            return;
        }

        switch (packetType.get()) {
            case HI -> handleHi(player, payload.nbt());
            case SUPPORTED_S2C_PACKETS -> handleSupportedS2CPackets(player, payload.nbt());
            // Mili start - lmili-abi client link packets
            case CLIENT_ANNOUNCE -> handleClientAnnounce(player, payload.nbt());
            case CLIENT_POSITION -> handleClientPosition(player, payload.nbt());
            // Mili end
            default -> {
            }
        }
    }

    @ProtocolHandler.PlayerLeave
    public static void onPlayerLeave(ServerPlayer player) {
        CLIENT_SUPPORTED_PACKETS.remove(player.getStringUUID());
        // Mili start - lmili-abi: 客户端下线时清除 presence
        try {
            fun.bm.mili.lmili.api.abi.LmiliAbi.highPrivilege().removePresence(player.getUUID());
        } catch (Throwable ignored) {
        }
        // Mili end
    }

    // Mili start - lmili-abi client link handlers

    /** 客户端握手：上报 ABI 版本 / 能力 / 初始位置。 */
    private static void handleClientAnnounce(ServerPlayer player, CompoundTag payload) {
        final String version = payload.getString("abi_version").orElse("");
        if (!fun.bm.mili.lmili.api.abi.LmiliAbi.VERSION.equals(version)) {
            LOGGER.debug("[lmili-abi] client {} announced unsupported abi version '{}'",
                    player.getScoreboardName(), version);
            return;
        }
        final java.util.List<String> rawCaps = new java.util.ArrayList<>();
        ListTag caps = payload.getListOrEmpty("capabilities");
        for (int i = 0; i < caps.size(); i++) {
            caps.getString(i).ifPresent(rawCaps::add);
        }
        final String dimension = payload.getString("dimension").orElse("minecraft:overworld");
        final double x = payload.getDouble("x").orElse(player.getX());
        final double y = payload.getDouble("y").orElse(player.getY());
        final double z = payload.getDouble("z").orElse(player.getZ());
        final long tick = payload.getLong("tick").orElse(0L);
        final fun.bm.mili.lmili.api.abi.ClientPresence presence =
                new fun.bm.mili.lmili.api.abi.ClientPresence(
                        player.getUUID(), version,
                        fun.bm.mili.lmili.api.abi.AbiCapability.parseAll(rawCaps),
                        dimension, x, y, z, tick);
        fun.bm.mili.lmili.api.abi.LmiliAbi.highPrivilege().updatePresence(presence);
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("[lmili-abi] client {} linked with capabilities {}",
                    player.getScoreboardName(), presence.capabilities());
        }
    }

    /** 客户端位置更新（可携带超前/渲染侧位置，供预测性调度使用）。 */
    private static void handleClientPosition(ServerPlayer player, CompoundTag payload) {
        final fun.bm.mili.lmili.api.abi.ClientPresence current =
                fun.bm.mili.lmili.api.abi.LmiliAbi.highPrivilege().presenceOf(player.getUUID()).orElse(null);
        if (current == null) return; // 未 announce 的客户端不处理
        final double x = payload.getDouble("x").orElse(current.x());
        final double y = payload.getDouble("y").orElse(current.y());
        final double z = payload.getDouble("z").orElse(current.z());
        final String dimension = payload.getString("dimension").orElse(current.dimension());
        final long tick = payload.getLong("tick").orElse(current.updatedTick());
        fun.bm.mili.lmili.api.abi.LmiliAbi.highPrivilege()
                .updatePresence(current.withPosition(x, y, z, tick));
    }

    // Mili end

    private static void handleHi(ServerPlayer player, CompoundTag payload) {
        String platformName = payload.getString("platform_name").orElse("Unknown");
        String platformVersion = payload.getString("platform_version").orElse("Unknown");
        LOGGER.info("Player {} connected with TISCM protocol support ({} @ {})", player.getScoreboardName(), platformName, platformVersion);

        send(player, S2CPacket.HELLO, nbt -> {
            nbt.putString("platform_name", PLATFORM_NAME);
            nbt.putString("platform_version", PLATFORM_VERSION);
        });
        send(player, S2CPacket.SUPPORTED_C2S_PACKETS, nbt -> nbt.put("supported_c2s_packets", stringList(List.of(
                C2SPacket.HI.id,
                C2SPacket.SUPPORTED_S2C_PACKETS.id,
                C2SPacket.CLIENT_ANNOUNCE.id,
                C2SPacket.CLIENT_POSITION.id
        ))));
    }

    private static void handleSupportedS2CPackets(ServerPlayer player, CompoundTag payload) {
        EnumSet<S2CPacket> packets = EnumSet.noneOf(S2CPacket.class);
        ListTag listTag = payload.getListOrEmpty("supported_s2c_packets");
        for (int i = 0; i < listTag.size(); i++) {
            S2CPacket.fromId(listTag.getString(i).orElse("")).ifPresent(packets::add);
        }
        CLIENT_SUPPORTED_PACKETS.put(player.getStringUUID(), packets);
    }

    private static void send(ServerPlayer player, S2CPacket packet, PayloadBuilder builder) {
        if (!supports(player, packet)) {
            return;
        }

        CompoundTag nbt = new CompoundTag();
        builder.accept(nbt);
        ProtocolUtils.sendPayloadPacket(player, new TISCMPayload(packet.id, nbt));
    }

    private static boolean supports(ServerPlayer player, S2CPacket packet) {
        if (packet.handshake) {
            return true;
        }

        EnumSet<S2CPacket> packets = CLIENT_SUPPORTED_PACKETS.get(player.getStringUUID());
        return packets != null && packets.contains(packet);
    }

    private static ListTag stringList(List<String> values) {
        ListTag list = new ListTag();
        for (String value : values) {
            list.add(StringTag.valueOf(value));
        }
        return list;
    }

    @Override
    public boolean isActive() {
        return GeneralCompatConfig.tiscmNetworkProtocol;
    }

    private interface PayloadBuilder {
        void accept(CompoundTag nbt);
    }

    public enum C2SPacket {
        HI("hi", true),
        SUPPORTED_S2C_PACKETS("supported_s2c_packets", true),
        SPEED_TEST_UPLOAD_PAYLOAD("speed_test_upload_payload", false),
        SPEED_TEST_PING("speed_test_ping", false),
        // Mili start - lmili-abi client link
        CLIENT_ANNOUNCE("client_announce", true),
        CLIENT_POSITION("client_position", false),
        // Mili end
        ;

        private static final Map<String, C2SPacket> BY_ID = Arrays.stream(values()).collect(Collectors.toMap(packet -> packet.id, packet -> packet));

        private final String id;
        private final boolean handshake;

        C2SPacket(String id, boolean handshake) {
            this.id = id;
            this.handshake = handshake;
        }

        public static Optional<C2SPacket> fromId(String id) {
            return Optional.ofNullable(BY_ID.get(id));
        }
    }

    public enum S2CPacket {
        HELLO("hello", true),
        SUPPORTED_C2S_PACKETS("supported_c2s_packets", true),
        MSPT_METRICS_SAMPLE("mspt_metrics_sample", false),
        SPEED_TEST_DOWNLOAD_PAYLOAD("speed_test_download_payload", false),
        SPEED_TEST_UPLOAD_REQUEST("speed_test_upload_request", false),
        SPEED_TEST_PING("speed_test_ping", false),
        SPEED_TEST_ABORT("speed_test_abort", false),
        // Mili start - lmili-abi server -> client preload request
        PRELOAD_CHUNK_REQUEST("preload_chunk_request", false),
        // Mili end
        ;

        private static final Map<String, S2CPacket> BY_ID = Arrays.stream(values()).collect(Collectors.toMap(packet -> packet.id, packet -> packet));

        private final String id;
        private final boolean handshake;

        S2CPacket(String id, boolean handshake) {
            this.id = id;
            this.handshake = handshake;
        }

        public static Optional<S2CPacket> fromId(String id) {
            return Optional.ofNullable(BY_ID.get(id));
        }
    }

    public record TISCMPayload(String packetId, CompoundTag nbt) implements LeavesCustomPayload {
        @ID
        private static final Identifier NETWORK_ID = TISCMProtocol.id("network/v1");

        @Codec
        private static final StreamCodec<RegistryFriendlyByteBuf, TISCMPayload> CODEC = StreamCodec.composite(
                ByteBufCodecs.STRING_UTF8,
                TISCMPayload::packetId,
                ByteBufCodecs.COMPOUND_TAG,
                TISCMPayload::nbt,
                TISCMPayload::new
        );
    }
}
