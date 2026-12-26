package com.plugin.afkdummy.entity;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.plugin.afkdummy.util.SkinUtil;
import com.plugin.afkdummy.util.DebugLogger;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.logging.Level;

/**
 * Wraps a NMS {@link ServerPlayer} to create a fake player entity that behaves
 * identically to a real player for chunk loading and mob spawning mechanics.
 * <p>
 * The dummy player is injected directly into {@link ServerLevel} and {@link net.minecraft.server.level.ChunkMap}
 * (bypassing {@link net.minecraft.server.players.PlayerList}) so third-party plugins never
 * confuse fake players with real online players.
 * Supports multiple dummies per owner with unique session UUIDs.
 * </p>
 */
public class DummyPlayer {

    private final UUID sessionId;
    private final ServerPlayer handle;
    private final UUID ownerUUID;
    private final String ownerName;
    private Location spawnLocation;
    private final Plugin plugin;
    private String customName;
    private String skinName;

    /** The spoofed network connection, retained for lifecycle cleanup. */
    private final Connection connection;

    /** The authentication cookie used during placeNewPlayer. */
    private final CommonListenerCookie cookie;

    private volatile boolean spawned = false;

    /**
     * Creates a new DummyPlayer with full customization support.
     */
    public DummyPlayer(UUID ownerUUID, String ownerName, Location location, UUID sessionId,
                       String customName, String skinName, Plugin plugin) {
        this.sessionId = sessionId != null ? sessionId : UUID.randomUUID();
        this.ownerUUID = ownerUUID;
        this.ownerName = ownerName;
        this.spawnLocation = location.clone();
        this.plugin = plugin;
        this.customName = customName;
        this.skinName = skinName;

        MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
        ServerLevel level = ((CraftWorld) location.getWorld()).getHandle();
        // Create GameProfile with unique UUID, exact username, and dedicated mutable PropertyMap
        // (avoids sharing AuthLib's global PropertyMap.EMPTY singleton)
        UUID dummyUUID = generateDummyUUID(ownerUUID, this.sessionId);
        String dummyProfileName = generateProfileName(customName != null ? customName : ownerName);
        com.mojang.authlib.properties.PropertyMap profileProperties =
                new com.mojang.authlib.properties.PropertyMap(com.google.common.collect.HashMultimap.create());
        GameProfile profile = new GameProfile(dummyUUID, dummyProfileName, profileProperties);

        // Create ClientInformation with default settings
        ClientInformation clientInfo = ClientInformation.createDefault();

        // Create the ServerPlayer entity
        this.handle = new ServerPlayer(server, level, profile, clientInfo);

        // Pre-set position and rotation (including head and body yaw)
        handle.setPos(location.getX(), location.getY(), location.getZ());
        handle.setRot(location.getYaw(), location.getPitch());
        handle.setYHeadRot(location.getYaw());
        handle.setYBodyRot(location.getYaw());
        handle.setOldPosAndRot();

        // Set up spoofed network connection using cross-version factory (compatible with 26.1 - 26.4.1)
        this.connection = createSpoofedConnection();
        this.cookie = CommonListenerCookie.createInitial(profile, false);
        setupMockPacketListener(server);

        // Tag with standard NPC metadata for compatibility with voicechat, anticheats, and auth plugins
        applyNpcMetadata();

        // Load skin asynchronously (custom skin if specified, else owner's skin)
        if (skinName != null && !skinName.trim().isEmpty()) {
            loadCustomSkin(skinName.trim());
        } else {
            loadOwnerSkin();
        }
    }

    public DummyPlayer(UUID ownerUUID, String ownerName, Location location, UUID sessionId, Plugin plugin) {
        this(ownerUUID, ownerName, location, sessionId, null, null, plugin);
    }

    public DummyPlayer(UUID ownerUUID, String ownerName, Location location, Plugin plugin) {
        this(ownerUUID, ownerName, location, UUID.randomUUID(), null, null, plugin);
    }

    /**
     * Creates a spoofed {@link Connection} backed by an {@link EmbeddedChannel} with outbound release handler.
     */
    private Connection createSpoofedConnection() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ReferenceCountUtil.release(msg);
                    }
                },
                new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                        ReferenceCountUtil.release(msg);
                        promise.setSuccess();
                    }
                }
        ) {
            @Override
            public java.net.SocketAddress remoteAddress() {
                return new java.net.InetSocketAddress("127.0.0.1", 0);
            }

            @Override
            public java.net.SocketAddress localAddress() {
                return new java.net.InetSocketAddress("127.0.0.1", 0);
            }
        };

        Connection conn = new Connection(PacketFlow.SERVERBOUND);
        conn.channel = channel;
        conn.address = channel.remoteAddress();
        channel.pipeline().addLast("packet_handler", conn);

        return conn;
    }

    /**
     * Sets up the mock packet listener.
     */
    private void setupMockPacketListener(MinecraftServer server) {
        try {
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(
                    server, connection, handle, cookie) {
                @Override
                public void send(Packet<?> packet) {
                    // Outbound packets handled and released by channel pipeline
                }

                @Override
                public void disconnect(net.minecraft.network.chat.Component reason) {
                    // No-op: dummy cannot be disconnected via network
                }

                @Override
                public boolean isAcceptingMessages() {
                    return true;
                }
            };

            handle.connection = listener;
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE,
                    "Failed to set up mock packet listener for dummy player!", e);
            throw new IllegalStateException("Cannot create dummy player: network setup failed", e);
        }
    }

    /**
     * Loads a custom skin by player username.
     */
    private void loadCustomSkin(String username) {
        final String expectedSkin = username;
        SkinUtil.fetchSkinByNameAsync(username, (Property textures) -> {
            if (handle == null || handle.isRemoved()) {
                return;
            }
            if (!expectedSkin.equals(this.skinName)) {
                return;
            }
            if (textures != null) {
                SkinUtil.applySkin(handle.getGameProfile(), textures);
                if (spawned) {
                    resendPlayerInfoToAll();
                }
            } else {
                // Fallback to owner skin
                loadOwnerSkin();
            }
        }, plugin);
    }

    /**
     * Loads the owner's skin asynchronously and applies it to the GameProfile.
     */
    private void loadOwnerSkin() {
        final String expectedSkin = this.skinName;
        SkinUtil.fetchSkinAsync(ownerUUID, (Property textures) -> {
            if (handle == null || handle.isRemoved()) {
                return;
            }
            if (!java.util.Objects.equals(expectedSkin, this.skinName)) {
                return;
            }
            if (textures != null) {
                SkinUtil.applySkin(handle.getGameProfile(), textures);

                // If already spawned, re-send entity and player info packets to update skin in viewports
                if (spawned) {
                    resendPlayerInfoToAll();
                }
            }
        }, plugin);
    }

    /**
     * Changes the dummy's visual display name dynamically.
     */
    public void setCustomDisplayName(String newName) {
        String oldName = this.customName;
        this.customName = (newName != null && !newName.trim().isEmpty()) ? sanitizeRawName(newName) : null;

        if (handle != null && handle.getBukkitEntity() != null) {
            String formatted = getFormattedDisplayName();

            // 1. Update Adventure Player List Name (Tab List) & Bukkit Custom Name
            handle.getBukkitEntity().playerListName(net.kyori.adventure.text.Component.text(formatted));
            handle.getBukkitEntity().customName(net.kyori.adventure.text.Component.text(formatted));
            handle.getBukkitEntity().setCustomNameVisible(true);

            // 2. Update GameProfile Name on NMS ServerPlayer so 3D nametag renders correctly (clean name, zero trailing chars!)
            String newProfileName = generateProfileName(getRawName());
            updateGameProfileName(newProfileName);

            // 3. Update Scoreboard Team for in-world styling
            updateScoreboardTeam();

            // 4. Send client refresh packets
            resendPlayerInfoToAll();

            DebugLogger.trace("DummyPlayer.java:setCustomDisplayName",
                    String.format("Updated dummy name for %s: old=\"%s\" -> new=\"%s\" (profile=\"%s\", formatted=\"%s\")",
                            ownerName, oldName, this.customName, newProfileName, formatted));
        }
    }

    /**
     * Reflectively updates the GameProfile name on the NMS ServerPlayer entity.
     */
    private void updateGameProfileName(String newProfileName) {
        try {
            GameProfile current = handle.getGameProfile();
            com.google.common.collect.Multimap<String, Property> copied =
                    com.google.common.collect.HashMultimap.create(current.properties());
            GameProfile updated = new GameProfile(current.id(), newProfileName,
                    new com.mojang.authlib.properties.PropertyMap(copied));

            java.lang.reflect.Field gameProfileField = null;
            Class<?> clazz = net.minecraft.world.entity.player.Player.class;
            while (clazz != null && clazz != Object.class) {
                try {
                    gameProfileField = clazz.getDeclaredField("gameProfile");
                    break;
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }

            if (gameProfileField != null) {
                gameProfileField.setAccessible(true);
                gameProfileField.set(handle, updated);
            }
        } catch (Throwable t) {
            DebugLogger.log("Warning: Failed to update GameProfile name: " + t.getMessage());
        }
    }

    /**
     * Changes the dummy's skin dynamically to any player's skin by username.
     */
    public void setSkinByName(String newSkinUsername) {
        this.skinName = (newSkinUsername != null && !newSkinUsername.trim().isEmpty()) ? newSkinUsername.trim() : null;
        if (this.skinName != null) {
            loadCustomSkin(this.skinName);
        } else {
            loadOwnerSkin();
        }
    }

    public String getCustomName() {
        return customName;
    }

    public String getSkinName() {
        return skinName;
    }

    /**
     * Spawns the dummy player directly into the target {@link ServerLevel} and {@link net.minecraft.server.level.ChunkMap}
     * without registering in {@link net.minecraft.server.players.PlayerList}.
     * <p>
     * Bypassing {@code PlayerList.placeNewPlayer()} guarantees:
     * <ul>
     *   <li>No {@code PlayerJoinEvent} is fired (prevents fake join announcements and plugin hooks)</li>
     *   <li>No entry in {@code PlayerList.players}, {@code playersByName}, or {@code playersByUUID}
     *       (prevents name collisions, CMI/Spark/TAB confusion, and fake online player counts)</li>
     *   <li>Full chunk-loading tickets, random block ticks, and natural mob spawning via
     *       {@code handle.moonrise$setRealPlayer(true)} and {@code ServerLevel.addNewPlayer(handle)}</li>
     * </ul>
     * </p>
     */
    public void spawn() {
        if (spawned) {
            plugin.getLogger().warning("Attempted to spawn an already-spawned dummy for " + ownerName);
            return;
        }

        try {
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            ServerLevel level = ((CraftWorld) spawnLocation.getWorld()).getHandle();

            DebugLogger.lifecycle(sessionId.toString(), "SPAWN_START",
                    String.format("Spawning dummy for %s at %s", ownerName, formatLocation()));

            // Mark as a real player for Moonrise chunk loading & random block ticking,
            // while remaining completely isolated from PlayerList.
            handle.moonrise$setRealPlayer(true);
            handle.suppressTrackerForLogin = false;

            // Pre-set NMS position and rotation
            handle.setPos(spawnLocation.getX(), spawnLocation.getY(), spawnLocation.getZ());
            handle.setRot(spawnLocation.getYaw(), spawnLocation.getPitch());
            handle.setYHeadRot(spawnLocation.getYaw());
            handle.setYBodyRot(spawnLocation.getYaw());
            handle.setOldPosAndRot();

            // Configure player state before adding to level (use Bukkit API for 26.1-26.3+ compatibility)
            handle.setGameMode(GameType.SURVIVAL);
            handle.getBukkitEntity().setInvulnerable(true);
            handle.getBukkitEntity().setGravity(false);
            handle.getBukkitEntity().setSilent(true);
            handle.getBukkitEntity().setCollidable(false);
            handle.getBukkitEntity().setAffectsSpawning(true);

            // Enable all 7 player skin model parts (Hat, Jacket, Left/Right Sleeves, Left/Right Pants, Cape)
            handle.getEntityData().set(net.minecraft.world.entity.player.Player.DATA_PLAYER_MODE_CUSTOMISATION, (byte) 127);

            // Exclude dummy from sleep requirement so real players can sleep
            handle.getBukkitEntity().setSleepingIgnored(true);

            // Re-apply NPC metadata tags to Bukkit entity
            applyNpcMetadata();

            // Add directly to ServerLevel (registers in EntityLookup, ServerLevel.players, and ChunkMap/Moonrise)
            level.addNewPlayer(handle);

            // Reset connection teleport state to prevent pending unconfirmed teleport
            if (handle.connection != null) {
                handle.connection.resetPosition();
            }

            // Set clean display name & nametag using Adventure API (hidden from TAB via listed=false)
            String displayName = getFormattedDisplayName();
            handle.getBukkitEntity().playerListName(net.kyori.adventure.text.Component.text(displayName));
            handle.getBukkitEntity().customName(net.kyori.adventure.text.Component.text(displayName));
            handle.getBukkitEntity().setCustomNameVisible(true);

            // Update ChunkMap tracking to target location
            try {
                level.getChunkSource().chunkMap.move(handle);
            } catch (Throwable ignored) {}

            spawned = true;
            resendPlayerInfoToAll();

            DebugLogger.log(String.format("[REGISTRATION] dummy=%s profileUUID=%s profileName=%s entityId=%d PlayerList=%b BukkitOnline=%b ServerLevel=%b Connection=VirtualSpoofed reason=spawn",
                    sessionId, handle.getUUID(), handle.getGameProfile().name(), handle.getId(),
                    server.getPlayerList().getPlayers().contains(handle),
                    Bukkit.getOnlinePlayers().stream().anyMatch(p -> p.getUniqueId().equals(handle.getUUID())),
                    level.players().contains(handle)));

            plugin.getLogger().info("Spawned AFK dummy for " + ownerName
                    + " at " + formatLocation());
            DebugLogger.lifecycle(sessionId.toString(), "SPAWN_SUCCESS",
                    String.format("Successfully spawned dummy for %s at %s. EntityID: %d, UUID: %s",
                            ownerName, formatLocation(), handle.getId(), handle.getUUID()));

        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to spawn dummy for " + ownerName, e);
            DebugLogger.lifecycle(sessionId.toString(), "SPAWN_FAIL", "Reason: " + e.getMessage());
            throw new IllegalStateException("Dummy spawn failed", e);
        }
    }

    /**
     * Deletes any stale playerdata file for the given UUID left over from prior versions.
     */
    private void deletePlayerData(UUID uuid) {
        try {
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            java.io.File worldFolder = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR).toFile();
            java.io.File playerFile = new java.io.File(worldFolder, uuid + ".dat");
            if (playerFile.exists()) {
                if (playerFile.delete()) {
                    DebugLogger.storage("DELETE", playerFile.getAbsolutePath(), "Deleted temporary playerdata for " + uuid);
                }
            }
            java.io.File playerFileOld = new java.io.File(worldFolder, uuid + ".dat_old");
            if (playerFileOld.exists()) {
                playerFileOld.delete();
            }
        } catch (Exception e) {
            DebugLogger.log("Warning: Failed to clean playerdata for UUID " + uuid + ": " + e.getMessage());
        }
    }

    /**
     * Gets a collision-proof Scoreboard Team name dedicated to this dummy session.
     */
    private String getTeamName() {
        return "afk_" + sessionId.toString().replace("-", "").substring(0, 12);
    }

    /**
     * Updates or registers the Scoreboard Team to format the in-world nametag cleanly with [AFK] prefix.
     */
    private void updateScoreboardTeam() {
        try {
            String teamName = getTeamName();
            String currentScoreboardName = handle.getScoreboardName();

            // 1. Update MainScoreboard
            org.bukkit.scoreboard.Scoreboard scoreboard = Bukkit.getScoreboardManager().getMainScoreboard();
            org.bukkit.scoreboard.Team team = scoreboard.getTeam(teamName);
            if (team == null) {
                team = scoreboard.registerNewTeam(teamName);
            }
            for (String entry : new java.util.HashSet<>(team.getEntries())) {
                if (!entry.equals(currentScoreboardName)) {
                    team.removeEntry(entry);
                }
            }
            if (!team.hasEntry(currentScoreboardName)) {
                team.addEntry(currentScoreboardName);
            }
            team.prefix(net.kyori.adventure.text.Component.text("[AFK] ").color(net.kyori.adventure.text.format.NamedTextColor.GRAY));
            team.suffix(net.kyori.adventure.text.Component.empty());
            team.color(net.kyori.adventure.text.format.NamedTextColor.WHITE);

            // 2. Update every online player's individual active scoreboard (for servers with scoreboard plugins)
            for (Player player : Bukkit.getOnlinePlayers()) {
                try {
                    org.bukkit.scoreboard.Scoreboard pScoreboard = player.getScoreboard();
                    if (pScoreboard != null && pScoreboard != scoreboard) {
                        org.bukkit.scoreboard.Team pTeam = pScoreboard.getTeam(teamName);
                        if (pTeam == null) {
                            pTeam = pScoreboard.registerNewTeam(teamName);
                        }
                        for (String entry : new java.util.HashSet<>(pTeam.getEntries())) {
                            if (!entry.equals(currentScoreboardName)) {
                                pTeam.removeEntry(entry);
                            }
                        }
                        if (!pTeam.hasEntry(currentScoreboardName)) {
                            pTeam.addEntry(currentScoreboardName);
                        }
                        pTeam.prefix(net.kyori.adventure.text.Component.text("[AFK] ").color(net.kyori.adventure.text.format.NamedTextColor.GRAY));
                        pTeam.suffix(net.kyori.adventure.text.Component.empty());
                        pTeam.color(net.kyori.adventure.text.format.NamedTextColor.WHITE);
                    }
                } catch (Throwable ignored) {}
            }

            // 3. Update NMS Server Scoreboard and broadcast ClientboundSetPlayerTeamPacket directly
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            net.minecraft.world.scores.Scoreboard nmsScoreboard = server.getScoreboard();
            net.minecraft.world.scores.PlayerTeam nmsTeam = nmsScoreboard.getPlayerTeam(teamName);
            if (nmsTeam == null) {
                nmsTeam = nmsScoreboard.addPlayerTeam(teamName);
            }
            nmsTeam.setPlayerPrefix(net.minecraft.network.chat.Component.literal("[AFK] ").withStyle(net.minecraft.ChatFormatting.GRAY));
            java.util.List<String> staleNmsEntries = new java.util.ArrayList<>();
            for (String entry : new java.util.HashSet<>(nmsTeam.getPlayers())) {
                if (!entry.equals(currentScoreboardName)) {
                    nmsScoreboard.removePlayerFromTeam(entry, nmsTeam);
                    staleNmsEntries.add(entry);
                }
            }
            if (!nmsTeam.getPlayers().contains(currentScoreboardName)) {
                nmsScoreboard.addPlayerToTeam(currentScoreboardName, nmsTeam);
            }

            ClientboundSetPlayerTeamPacket addTeamPacket = ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(nmsTeam, true);
            ClientboundSetPlayerTeamPacket addPlayerPacket = ClientboundSetPlayerTeamPacket.createPlayerPacket(nmsTeam, currentScoreboardName, ClientboundSetPlayerTeamPacket.Action.ADD);

            for (Player player : Bukkit.getOnlinePlayers()) {
                if (isNPC(player)) continue;
                ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
                if (nmsPlayer.connection != null) {
                    nmsPlayer.connection.send(addTeamPacket);
                    for (String staleEntry : staleNmsEntries) {
                        nmsPlayer.connection.send(ClientboundSetPlayerTeamPacket.createPlayerPacket(nmsTeam, staleEntry, ClientboundSetPlayerTeamPacket.Action.REMOVE));
                    }
                    nmsPlayer.connection.send(addPlayerPacket);
                }
            }

        } catch (Throwable e) {
            DebugLogger.log("Warning: Failed to update scoreboard team for dummy: " + e.getMessage());
        }
    }

    /**
     * Removes the dummy's Scoreboard Team from main, per-player, and NMS scoreboards upon removal.
     */
    private void removeScoreboardTeam() {
        String teamName = getTeamName();
        try {
            org.bukkit.scoreboard.Scoreboard mainScoreboard = Bukkit.getScoreboardManager().getMainScoreboard();
            org.bukkit.scoreboard.Team mainTeam = mainScoreboard.getTeam(teamName);
            if (mainTeam != null) {
                mainTeam.unregister();
            }

            for (Player player : Bukkit.getOnlinePlayers()) {
                try {
                    org.bukkit.scoreboard.Scoreboard pScoreboard = player.getScoreboard();
                    if (pScoreboard != null && pScoreboard != mainScoreboard) {
                        org.bukkit.scoreboard.Team pTeam = pScoreboard.getTeam(teamName);
                        if (pTeam != null) {
                            pTeam.unregister();
                        }
                    }
                } catch (Throwable ignored) {}
            }

            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            net.minecraft.world.scores.Scoreboard nmsScoreboard = server.getScoreboard();
            net.minecraft.world.scores.PlayerTeam nmsTeam = nmsScoreboard.getPlayerTeam(teamName);
            if (nmsTeam != null) {
                ClientboundSetPlayerTeamPacket removeTeamPacket = ClientboundSetPlayerTeamPacket.createRemovePacket(nmsTeam);
                nmsScoreboard.removePlayerTeam(nmsTeam);
                for (Player player : Bukkit.getOnlinePlayers()) {
                    if (isNPC(player)) continue;
                    ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
                    if (nmsPlayer.connection != null) {
                        nmsPlayer.connection.send(removeTeamPacket);
                    }
                }
            }
        } catch (Throwable e) {
            DebugLogger.log("Warning: Failed to remove scoreboard team for dummy: " + e.getMessage());
        }
    }

    /**
     * Teleports the dummy to a new location authoritatively.
     * Updates internal spawnLocation, calls NMS moveTo, resets connection state, and moves ChunkMap tracking.
     *
     * @param newLocation the destination Location
     */
    public void teleport(Location newLocation) {
        if (!spawned || handle == null) {
            throw new IllegalStateException("Cannot teleport an unspawned dummy");
        }
        if (newLocation == null || newLocation.getWorld() == null) {
            throw new IllegalArgumentException("Target location and world cannot be null");
        }

        this.spawnLocation = newLocation.clone();

        ServerLevel targetLevel = ((CraftWorld) newLocation.getWorld()).getHandle();
        ServerLevel currentLevel = (ServerLevel) handle.level();

        DebugLogger.trace("DummyPlayer.java:teleport",
                String.format("Teleporting dummy %s from %s to %s",
                        ownerName, formatLocation(), formatLoc(newLocation)));

        if (!targetLevel.equals(currentLevel)) {
            // Cross-world teleport
            handle.teleportTo(targetLevel, newLocation.getX(), newLocation.getY(), newLocation.getZ(),
                    java.util.Set.of(), newLocation.getYaw(), newLocation.getPitch(), true);
            handle.setYHeadRot(newLocation.getYaw());
            handle.setYBodyRot(newLocation.getYaw());
            // Ensure players in the new world receive info/spawn packets cleanly
            resendPlayerInfoToAll();
        } else {
            // Same world authoritative moveTo
            handle.setPos(newLocation.getX(), newLocation.getY(), newLocation.getZ());
            handle.setRot(newLocation.getYaw(), newLocation.getPitch());
            handle.setYHeadRot(newLocation.getYaw());
            handle.setYBodyRot(newLocation.getYaw());
            handle.setOldPosAndRot();
        }

        // Reset connection awaitingTeleport to prevent unacknowledged packet snap-backs
        if (handle.connection != null) {
            handle.connection.resetPosition();
        }

        // Update ChunkMap tracking to the new chunk
        try {
            targetLevel.getChunkSource().chunkMap.move(handle);
        } catch (Throwable ignored) {}

        // Broadcast authoritative TeleportEntity packet to all tracking players in the destination world
        ClientboundTeleportEntityPacket tpPacket = ClientboundTeleportEntityPacket.teleport(
                handle.getId(),
                net.minecraft.world.entity.PositionMoveRotation.of(handle),
                java.util.Set.of(),
                handle.onGround()
        );

        byte headYawByte = (byte) ((newLocation.getYaw() * 256.0F) / 360.0F);
        byte pitchByte = (byte) ((newLocation.getPitch() * 256.0F) / 360.0F);
        ClientboundRotateHeadPacket headPacket = new ClientboundRotateHeadPacket(handle, headYawByte);
        ClientboundMoveEntityPacket.Rot rotPacket = new ClientboundMoveEntityPacket.Rot(handle.getId(), headYawByte, pitchByte, handle.onGround());

        for (Player p : newLocation.getWorld().getPlayers()) {
            if (isNPC(p)) continue;
            ServerPlayer nmsP = ((CraftPlayer) p).getHandle();
            if (nmsP.connection != null && !nmsP.getUUID().equals(handle.getUUID())) {
                nmsP.connection.send(tpPacket);
                nmsP.connection.send(headPacket);
                nmsP.connection.send(rotPacket);
            }
        }

        DebugLogger.trace("DummyPlayer.java:teleport",
                String.format("Teleport complete for %s (session %s) at %s",
                        ownerName, sessionId, formatLocation()));
    }

    private static String formatLoc(Location l) {
        if (l == null || l.getWorld() == null) return "null";
        return String.format("%s(%.1f, %.1f, %.1f)", l.getWorld().getName(), l.getX(), l.getY(), l.getZ());
    }

    /**
     * Re-sends player info (unlisted from TAB) and entity spawn packets to real players to refresh skin and model.
     */
    private void resendPlayerInfoToAll() {
        if (!spawned || handle == null) return;

        // 1. Remove entity from client viewport
        ClientboundRemoveEntitiesPacket removeEntitiesPacket = new ClientboundRemoveEntitiesPacket(handle.getId());

        // 2. Remove profile from client player-info cache (forces client to reload skin upon ADD_PLAYER)
        ClientboundPlayerInfoRemovePacket removeInfoPacket = new ClientboundPlayerInfoRemovePacket(java.util.List.of(handle.getUUID()));

        // 3. Add updated profile & skin properties with listed=false so the dummy renders in-world
        // without appearing in the TAB player list.
        ClientboundPlayerInfoUpdatePacket addInfoPacket =
                ClientboundPlayerInfoUpdatePacket.createSinglePlayerInitializing(handle, false);

        // 4. Re-spawn entity at updated coordinates
        ClientboundAddEntityPacket spawnPacket = new ClientboundAddEntityPacket(
                handle.getId(),
                handle.getUUID(),
                handle.getX(),
                handle.getY(),
                handle.getZ(),
                handle.getXRot(),
                handle.getYRot(),
                handle.getType(),
                0,
                Vec3.ZERO,
                handle.getYHeadRot()
        );

        // 5. Ensure 3D outer layers (Hat, Jacket, Sleeves, Pants, Cape) are packed
        handle.getEntityData().set(net.minecraft.world.entity.player.Player.DATA_PLAYER_MODE_CUSTOMISATION, (byte) 127);
        var nonDefault = handle.getEntityData().getNonDefaultValues();
        ClientboundSetEntityDataPacket metaPacket = (nonDefault != null && !nonDefault.isEmpty())
                ? new ClientboundSetEntityDataPacket(handle.getId(), nonDefault)
                : null;

        org.bukkit.World dummyWorld = spawnLocation != null ? spawnLocation.getWorld() : null;

        // Broadcast to all real online players (entity spawn only to players in the same world)
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (isNPC(player)) continue;
            ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
            if (nmsPlayer.connection != null) {
                nmsPlayer.connection.send(removeEntitiesPacket);
                nmsPlayer.connection.send(removeInfoPacket);
                nmsPlayer.connection.send(addInfoPacket);
                if (dummyWorld == null || dummyWorld.equals(player.getWorld())) {
                    nmsPlayer.connection.send(spawnPacket);
                    if (metaPacket != null) {
                        nmsPlayer.connection.send(metaPacket);
                    }
                }
            }
        }

        // 6. Update scoreboard team display
        updateScoreboardTeam();
    }

    /**
     * Cleanly removes the dummy from the server without firing PlayerQuitEvent or touching PlayerList.
     */
    public void remove() {
        if (!spawned) return;

        try {
            // Clean up scoreboard teams across all scoreboards
            removeScoreboardTeam();

            // Clean up any legacy temporary playerdata file if present
            deletePlayerData(handle.getUUID());

            // Remove entity and unlisted player info entry from all clients
            ClientboundRemoveEntitiesPacket removeEntitiesPacket = new ClientboundRemoveEntitiesPacket(handle.getId());
            ClientboundPlayerInfoRemovePacket removeInfoPacket = new ClientboundPlayerInfoRemovePacket(java.util.List.of(handle.getUUID()));
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (isNPC(player)) continue;
                ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
                if (nmsPlayer.connection != null) {
                    nmsPlayer.connection.send(removeEntitiesPacket);
                    nmsPlayer.connection.send(removeInfoPacket);
                }
            }

            // Remove directly from ServerLevel (unregisters EntityLookup, ServerLevel.players, ChunkMap, and Moonrise tickets)
            ServerLevel level = (ServerLevel) handle.level();
            level.removePlayerImmediately(handle, Entity.RemovalReason.DISCARDED);

            // Clean up any accidental PlayerList references just in case
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            server.getPlayerList().getPlayers().remove(handle);

            // Close spoofed Netty channel
            if (connection != null && connection.channel != null && connection.channel.isOpen()) {
                connection.channel.close();
            }

            spawned = false;
            DebugLogger.log(String.format("[UNREGISTRATION] dummy=%s profileUUID=%s profileName=%s entityId=%d reason=despawn",
                    sessionId, handle.getUUID(), handle.getGameProfile().name(), handle.getId()));
            plugin.getLogger().info("Removed AFK dummy for " + ownerName + " (session: " + sessionId + ")");
            DebugLogger.lifecycle(sessionId.toString(), "REMOVE", "Removed dummy for " + ownerName);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE,
                    "Error removing dummy for " + ownerName, e);

            try {
                server_fallbackRemove();
            } catch (Exception fallbackEx) {
                plugin.getLogger().log(Level.SEVERE,
                        "Fallback removal also failed for " + ownerName, fallbackEx);
            }
        }
    }

    /**
     * Emergency fallback removal in case normal removal throws.
     */
    private void server_fallbackRemove() {
        removeScoreboardTeam();
        deletePlayerData(handle.getUUID());

        MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
        server.getPlayerList().getPlayers().remove(handle);
        ServerLevel level = (ServerLevel) handle.level();
        level.removePlayerImmediately(handle, Entity.RemovalReason.DISCARDED);
        if (connection != null && connection.channel != null && connection.channel.isOpen()) {
            connection.channel.close();
        }
        spawned = false;
        plugin.getLogger().warning("Used fallback removal for dummy " + ownerName);
    }

    /**
     * Sends spawn packets to a specific real player (e.g. on join).
     */
    public void sendSpawnPacketsTo(Player player) {
        if (!spawned || handle == null || player == null || !player.isOnline() || isNPC(player)) return;

        ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
        if (nmsPlayer.connection == null) return;

        // Send Scoreboard Team packets first so the client associates the profile name with [AFK] prefix
        try {
            String teamName = getTeamName();
            String currentScoreboardName = handle.getScoreboardName();
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            net.minecraft.world.scores.Scoreboard nmsScoreboard = server.getScoreboard();
            net.minecraft.world.scores.PlayerTeam nmsTeam = nmsScoreboard.getPlayerTeam(teamName);
            if (nmsTeam != null) {
                nmsPlayer.connection.send(ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(nmsTeam, true));
                nmsPlayer.connection.send(ClientboundSetPlayerTeamPacket.createPlayerPacket(nmsTeam, currentScoreboardName, ClientboundSetPlayerTeamPacket.Action.ADD));
            }
        } catch (Throwable ignored) {}

        ClientboundPlayerInfoUpdatePacket infoPacket =
                ClientboundPlayerInfoUpdatePacket.createSinglePlayerInitializing(handle, false);
        nmsPlayer.connection.send(infoPacket);

        org.bukkit.World dummyWorld = spawnLocation != null ? spawnLocation.getWorld() : null;
        if (dummyWorld == null || dummyWorld.equals(player.getWorld())) {
            ClientboundAddEntityPacket spawnPacket = new ClientboundAddEntityPacket(
                    handle.getId(),
                    handle.getUUID(),
                    handle.getX(),
                    handle.getY(),
                    handle.getZ(),
                    handle.getXRot(),
                    handle.getYRot(),
                    handle.getType(),
                    0,
                    Vec3.ZERO,
                    handle.getYHeadRot()
            );

            nmsPlayer.connection.send(spawnPacket);

            var nonDefault = handle.getEntityData().getNonDefaultValues();
            if (nonDefault != null && !nonDefault.isEmpty()) {
                nmsPlayer.connection.send(new ClientboundSetEntityDataPacket(handle.getId(), nonDefault));
            }
        }
    }

    /**
     * Generates a unique, deterministic UUID for each dummy session.
     */
    private static UUID generateDummyUUID(UUID ownerUUID, UUID sessionId) {
        return UUID.nameUUIDFromBytes(("afkdummy:" + ownerUUID + ":" + sessionId).getBytes());
    }

    /**
     * Cleans and sanitizes a raw dummy name by stripping any existing AFK prefix.
     */
    public static String sanitizeRawName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "Dummy";
        }
        String trimmed = name.trim();
        while (trimmed.toUpperCase().startsWith("[AFK]") || trimmed.toUpperCase().startsWith("AFK_") || trimmed.toUpperCase().startsWith("AFK ")) {
            if (trimmed.toUpperCase().startsWith("[AFK]")) {
                trimmed = trimmed.substring(5).trim();
            } else if (trimmed.toUpperCase().startsWith("AFK_")) {
                trimmed = trimmed.substring(4).trim();
            } else if (trimmed.toUpperCase().startsWith("AFK ")) {
                trimmed = trimmed.substring(4).trim();
            }
        }
        if (trimmed.isEmpty()) {
            trimmed = "Dummy";
        }
        return trimmed;
    }

    /**
     * Formats the authoritative display name for TAB and nametag display: "[AFK] <cleanName>".
     */
    public static String formatDisplayName(String rawName) {
        String clean = sanitizeRawName(rawName);
        return "[AFK] " + clean;
    }

    /**
     * Gets this dummy's clean raw name (e.g. "Afkin" or "Steve" or ownerName).
     */
    public String getRawName() {
        return customName != null ? customName : ownerName;
    }

    /**
     * Gets this dummy's formatted display name (e.g. "[AFK] Afkin" or "[AFK] JustRyt").
     */
    public String getFormattedDisplayName() {
        return formatDisplayName(getRawName());
    }

    /**
     * Generates a valid alphanumeric GameProfile username (<= 16 chars) with zero trailing suffixes or extra characters.
     */
    public static String generateProfileName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "Dummy";
        }
        String clean = sanitizeRawName(name);
        String sanitized = clean.replaceAll("[^a-zA-Z0-9_]", "");
        if (sanitized.isEmpty()) {
            sanitized = "Dummy";
        }
        if (sanitized.length() > 16) {
            sanitized = sanitized.substring(0, 16);
        }
        return sanitized;
    }

    /**
     * Overload for backward compatibility.
     */
    public static String generateProfileName(String name, UUID sessionId) {
        return generateProfileName(name);
    }

    /**
     * Formats the dummy's location as a readable string.
     */
    private String formatLocation() {
        return String.format("%s (%.1f, %.1f, %.1f)",
                ((ServerLevel) handle.level()).getWorld().getName(),
                handle.getX(), handle.getY(), handle.getZ());
    }

    // ========================================================================
    // Accessors
    // ========================================================================

    /** @return the unique session ID */
    public UUID getSessionId() {
        return sessionId;
    }

    /** @return the underlying NMS ServerPlayer handle */
    public ServerPlayer getHandle() {
        return handle;
    }

    /** @return the UUID of the player who owns this dummy */
    public UUID getOwnerUUID() {
        return ownerUUID;
    }

    /** @return the display name of the owner */
    public String getOwnerName() {
        return ownerName;
    }

    /** @return the NMS entity ID */
    public int getEntityId() {
        return handle.getId();
    }

    /** @return true if the dummy is currently spawned in the world */
    public boolean isSpawned() {
        return spawned;
    }

    /** @return the dummy's current Location as a Bukkit Location */
    public Location getLocation() {
        return handle.getBukkitEntity().getLocation();
    }

    /** @return the Bukkit Player entity wrapping this dummy */
    public Player getBukkitPlayer() {
        return handle.getBukkitEntity();
    }

    /**
     * Tags the Bukkit Player entity with standard Bukkit NPC metadata.
     */
    private void applyNpcMetadata() {
        if (handle != null && handle.getBukkitEntity() != null && plugin != null) {
            try {
                FixedMetadataValue val = new FixedMetadataValue(plugin, true);
                handle.getBukkitEntity().setMetadata("NPC", val);
                handle.getBukkitEntity().setMetadata("afkdummy", val);
                handle.getBukkitEntity().setMetadata("afkdummy:fake_player", val);
            } catch (Throwable t) {
                DebugLogger.log("Warning: Failed to set NPC metadata: " + t.getMessage());
            }
        }
    }

    /**
     * Checks if a Bukkit Player entity is a fake player / NPC.
     *
     * @param player the Player to check
     * @return true if tagged with NPC metadata
     */
    public static boolean isNPC(Player player) {
        if (player == null) return false;
        return player.hasMetadata("NPC") || player.hasMetadata("afkdummy") || player.hasMetadata("afkdummy:fake_player");
    }
}
