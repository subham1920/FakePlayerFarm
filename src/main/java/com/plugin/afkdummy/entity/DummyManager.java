package com.plugin.afkdummy.entity;

import com.plugin.afkdummy.AFKDummyPlugin;
import com.plugin.afkdummy.config.ConfigManager;
import com.plugin.afkdummy.storage.DummyData;
import com.plugin.afkdummy.storage.StorageManager;
import com.plugin.afkdummy.util.DebugLogger;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Central manager for all active dummy player sessions.
 * <p>
 * Handles the complete lifecycle of dummy players including spawning, tracking,
 * expiration cleanup, persistence, and server restart recovery. Supports multiple
 * dummies per player up to the configured limit.
 * </p>
 */
public class DummyManager {

    private final AFKDummyPlugin plugin;
    private final ConfigManager config;
    private final StorageManager storage;
    /** Map of Session ID -> DummySession */
    private final Map<UUID, DummySession> activeSessions;
    private BukkitTask cleanupTask;
    private BukkitTask debugTask;

    /**
     * Constructs a new DummyManager.
     *
     * @param plugin  the owning plugin instance
     * @param config  the configuration manager
     * @param storage the storage manager
     */
    public DummyManager(AFKDummyPlugin plugin, ConfigManager config, StorageManager storage) {
        this.plugin = plugin;
        this.config = config;
        this.storage = storage;
        this.activeSessions = new ConcurrentHashMap<>();
    }

    /**
     * Starts the periodic cleanup task that checks for expired sessions.
     */
    public void startCleanupTask() {
        stopCleanupTask();
        long intervalTicks = config.getCleanupIntervalSeconds() * 20L;
        cleanupTask = Bukkit.getScheduler().runTaskTimer(plugin, this::cleanupExpired, intervalTicks, intervalTicks);
        plugin.getLogger().info("Cleanup task started (interval: " + config.getCleanupIntervalSeconds() + "s)");

        // Run diagnostics debug task every 10 seconds (200 ticks)
        debugTask = Bukkit.getScheduler().runTaskTimer(plugin, this::runDiagnostics, 200L, 200L);
    }

    /**
     * Stops the periodic cleanup task.
     */
    public void stopCleanupTask() {
        if (cleanupTask != null) {
            cleanupTask.cancel();
            cleanupTask = null;
        }
        if (debugTask != null) {
            debugTask.cancel();
            debugTask = null;
        }
    }

    /**
     * Restarts the cleanup task with updated configuration intervals.
     */
    public void restartCleanupTask() {
        if (cleanupTask != null) {
            cleanupTask.cancel();
        }
        long intervalTicks = config.getCleanupIntervalSeconds() * 20L;
        cleanupTask = Bukkit.getScheduler().runTaskTimer(plugin, this::cleanupExpired, intervalTicks, intervalTicks);
        plugin.getLogger().info("Cleanup task rescheduled (interval: " + config.getCleanupIntervalSeconds() + "s)");
    }

    /**
     * Spawns a new AFK dummy at the given location for the specified duration with optional custom name and skin.
     *
     * @param owner       the player requesting the dummy
     * @param location    the spawn location
     * @param durationMs  how long the dummy should remain active (in milliseconds)
     * @param customName  optional custom display name
     * @param skinName    optional custom skin username
     * @return the created DummySession, or null if spawning failed
     */
    public DummySession spawnDummy(Player owner, Location location, long durationMs, String customName, String skinName) {
        if (location == null || location.getWorld() == null) {
            owner.sendMessage("§c§l✕ §cInvalid location: World is not loaded.");
            return null;
        }

        UUID ownerUUID = owner.getUniqueId();
        String ownerName = owner.getName();

        // Validate per-player limit
        int currentCount = getActiveCountByOwner(ownerUUID);
        int maxAllowed = config.getMaxDummiesPerPlayer();
        if (currentCount >= maxAllowed) {
            owner.sendMessage("§c§l✕ §cYou have reached your maximum dummy limit ("
                    + currentCount + "/" + maxAllowed + ")!");
            return null;
        }

        // Validate server-wide limit
        if (activeSessions.size() >= config.getMaxServerWideDummies()) {
            owner.sendMessage("§c§l✕ §cServer-wide dummy limit reached ("
                    + config.getMaxServerWideDummies() + "). Try again later.");
            return null;
        }

        try {
            // Generate unique session ID
            UUID sessionId = UUID.randomUUID();

            // Create the dummy player entity with custom name & skin
            DummyPlayer dummyPlayer = new DummyPlayer(ownerUUID, ownerName, location, sessionId, customName, skinName, plugin);

            // Create the session and pre-register it so PlayerSpawnLocationEvent finds it during placeNewPlayer()
            long expirationTimestamp = System.currentTimeMillis() + durationMs;
            DummySession session = new DummySession(sessionId, dummyPlayer, ownerUUID, ownerName, expirationTimestamp);
            activeSessions.put(sessionId, session);

            try {
                // Spawn it into the world
                dummyPlayer.spawn();
            } catch (Exception e) {
                activeSessions.remove(sessionId);
                throw e;
            }

            // Persist to storage
            DummyData data = new DummyData(
                    sessionId, ownerUUID, ownerName, dummyPlayer.getEntityId(),
                    location.getWorld().getName(),
                    location.getX(), location.getY(), location.getZ(),
                    location.getYaw(), location.getPitch(),
                    expirationTimestamp,
                    customName, skinName
            );
            storage.addEntry(data);

            plugin.getLogger().info("Spawned dummy for " + ownerName + " [Session: " + sessionId
                    + "] (duration: " + com.plugin.afkdummy.util.TimeUtil.formatDurationLong(durationMs) + ")");
            DebugLogger.log(String.format("Spawned dummy for owner: %s, Session: %s, loc: %s(%d, %d, %d)",
                    ownerName, sessionId, location.getWorld().getName(), location.getBlockX(), location.getBlockY(), location.getBlockZ()));

            return session;

        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to spawn dummy for " + ownerName, e);
            owner.sendMessage("§c§l✕ §cAn error occurred while spawning your dummy. Please contact an admin.");
            return null;
        }
    }

    /**
     * Spawns a new AFK dummy at the given location for the specified duration.
     */
    public DummySession spawnDummy(Player owner, Location location, long durationMs) {
        return spawnDummy(owner, location, durationMs, null, null);
    }

    /**
     * Safely despawns a dummy by session ID.
     *
     * @param sessionId the session ID of the dummy
     * @return true if a dummy was found and despawned
     */
    public boolean despawnDummy(UUID sessionId) {
        if (sessionId == null) {
            return false;
        }
        DummySession session = activeSessions.remove(sessionId);
        if (session == null) {
            return false;
        }

        if (plugin.getInputManager() != null) {
            plugin.getInputManager().cancelForSession(sessionId);
        }
        session.despawn();
        storage.removeEntry(sessionId);

        plugin.getLogger().info("Despawned dummy for " + session.getOwnerName() + " (session: " + sessionId + ")");
        DebugLogger.log(String.format("Despawned dummy for owner: %s, Session: %s", session.getOwnerName(), sessionId));
        return true;
    }

    /**
     * Despawns all dummies owned by a specific player.
     *
     * @param ownerUUID the owner's UUID
     * @return count of despawned dummies
     */
    public int despawnAllForOwner(UUID ownerUUID) {
        if (ownerUUID == null) {
            return 0;
        }
        List<DummySession> userSessions = getSessionsByOwner(ownerUUID);
        int removed = 0;
        for (DummySession session : userSessions) {
            if (despawnDummy(session.getSessionId())) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Finds the nearest session in the list relative to a reference location (falls back to first session).
     */
    public DummySession findNearestSession(List<DummySession> sessions, Location reference) {
        if (sessions == null || sessions.isEmpty()) {
            return null;
        }
        DummySession nearest = null;
        double minDistanceSq = Double.MAX_VALUE;
        for (DummySession session : sessions) {
            Location loc = session.getLocation();
            if (reference != null && reference.getWorld() != null
                    && loc != null && loc.getWorld() != null && loc.getWorld().equals(reference.getWorld())) {
                double distSq = loc.distanceSquared(reference);
                if (distSq < minDistanceSq) {
                    minDistanceSq = distSq;
                    nearest = session;
                }
            } else if (nearest == null) {
                nearest = session;
            }
        }
        return nearest;
    }

    /**
     * Despawns the dummy owned by the player that is closest to the player's current location.
     *
     * @param player the player requesting despawn
     * @return true if a dummy was despawned
     */
    public boolean despawnNearest(Player player) {
        if (player == null) {
            return false;
        }
        DummySession nearest = findNearestSession(getSessionsByOwner(player.getUniqueId()), player.getLocation());
        return nearest != null && despawnDummy(nearest.getSessionId());
    }

    /**
     * Teleports a specific dummy session to a new location.
     * Keeps the remaining duration intact and updates persistent storage.
     *
     * @param sessionId   the unique session ID
     * @param newLocation the destination Location
     * @return true if the dummy was successfully relocated
     */
    public boolean teleportDummy(UUID sessionId, Location newLocation) {
        if (sessionId == null || newLocation == null || newLocation.getWorld() == null) {
            return false;
        }

        DummySession session = activeSessions.get(sessionId);
        if (session == null || !session.isSpawned()) {
            return false;
        }

        try {
            DummyPlayer dp = session.getDummyPlayer();
            dp.teleport(newLocation);
            storage.updateLocation(sessionId, newLocation);

            // Schedule multi-tick verification timeline (T0, T+1, T+2, T+5, T+10, T+20, T+40)
            DebugLogger.scheduleTeleportVerification(
                    plugin,
                    sessionId,
                    session.getOwnerName(),
                    newLocation,
                    () -> dp.getHandle() != null && dp.getHandle().level() != null ? new Location(
                            dp.getHandle().level().getWorld(),
                            dp.getHandle().getX(), dp.getHandle().getY(), dp.getHandle().getZ(),
                            dp.getHandle().getYRot(), dp.getHandle().getXRot()
                    ) : null,
                    () -> dp.getBukkitPlayer() != null ? dp.getBukkitPlayer().getLocation() : null,
                    () -> storage.getBySession(sessionId).map(com.plugin.afkdummy.storage.DummyData::toLocation).orElse(null)
            );

            plugin.getLogger().info(String.format("Teleported AFK dummy for %s (session %s) to %s, %s",
                    session.getOwnerName(), sessionId, newLocation.getWorld().getName(),
                    String.format("%.1f, %.1f, %.1f", newLocation.getX(), newLocation.getY(), newLocation.getZ())));
            return true;
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to teleport dummy for session " + sessionId, e);
            DebugLogger.log("ERROR: Teleport dummy failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Teleports the nearest active dummy owned by the player (or their only dummy) to their current location.
     *
     * @param player the player requesting the teleport
     * @return true if a dummy was relocated
     */
    public boolean teleportNearestForOwner(Player player) {
        if (player == null) {
            return false;
        }
        DummySession target = findNearestSession(getSessionsByOwner(player.getUniqueId()), player.getLocation());
        return target != null && teleportDummy(target.getSessionId(), player.getLocation());
    }

    /**
     * Despawns ALL active dummy players. Called during server shutdown.
     */
    public void despawnAll() {
        plugin.getLogger().info("Despawning all active dummies (" + activeSessions.size() + " total)...");

        for (Map.Entry<UUID, DummySession> entry : activeSessions.entrySet()) {
            try {
                entry.getValue().despawn();
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING,
                        "Error despawning dummy for " + entry.getValue().getOwnerName(), e);
            }
        }

        activeSessions.clear();
    }

    /**
     * Respawns dummies from persistent storage after a server restart.
     */
    public void respawnFromStorage() {
        List<DummyData> entries = storage.getAllEntries();
        if (entries.isEmpty()) {
            plugin.getLogger().info("No dummy sessions to restore from storage.");
            return;
        }

        plugin.getLogger().info("Attempting to restore " + entries.size() + " dummy session(s)...");

        int restored = 0;
        int expired = 0;
        int failed = 0;

        for (DummyData data : entries) {
            UUID sessionId = data.getSessionId();
            UUID ownerUUID = data.getOwnerUUID();
            if (ownerUUID == null) {
                plugin.getLogger().warning("Corrupt dummy entry (missing owner UUID) for session " + sessionId + ". Purging.");
                storage.removeEntry(sessionId, false);
                failed++;
                continue;
            }

            // Check if the session has expired
            if (data.isExpired()) {
                storage.removeEntry(sessionId, false);
                expired++;
                continue;
            }

            // Check if the world exists
            Location location = data.toLocation();
            if (location == null || location.getWorld() == null) {
                plugin.getLogger().warning("World '" + data.getWorldName()
                        + "' not found for dummy owned by " + data.getOwnerName()
                        + ". Purging entry.");
                storage.removeEntry(sessionId, false);
                failed++;
                continue;
            }

            // Check server-wide limit
            if (activeSessions.size() >= config.getMaxServerWideDummies()) {
                plugin.getLogger().warning("Server dummy limit reached. Cannot restore dummy for "
                        + data.getOwnerName());
                failed++;
                continue;
            }

            // Check per-player limit
            if (getActiveCountByOwner(ownerUUID) >= config.getMaxDummiesPerPlayer()) {
                plugin.getLogger().warning("Per-player limit exceeded for " + data.getOwnerName()
                        + ". Cannot restore dummy.");
                failed++;
                continue;
            }

            try {
                // Create and pre-register dummy with preserved session ID and custom name/skin
                DummyPlayer dummyPlayer = new DummyPlayer(
                        ownerUUID, data.getOwnerName(), location, sessionId,
                        data.getCustomName(), data.getSkinName(), plugin);

                DummySession session = new DummySession(
                        sessionId, dummyPlayer, ownerUUID, data.getOwnerName(),
                        data.getExpirationTimestamp());

                activeSessions.put(sessionId, session);

                try {
                    dummyPlayer.spawn();
                    // Update the entity ID in storage
                    data.setDummyEntityId(dummyPlayer.getEntityId());
                    restored++;
                    plugin.getLogger().info("Restored dummy for " + data.getOwnerName()
                            + " [Session: " + sessionId + "] (remaining: " + session.getFormattedTimeRemaining() + ")");
                } catch (Exception spawnEx) {
                    activeSessions.remove(sessionId);
                    throw spawnEx;
                }

            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING,
                        "Failed to restore dummy for " + data.getOwnerName(), e);
                storage.removeEntry(sessionId, false);
                failed++;
            }
        }

        if (restored > 0 || expired > 0 || failed > 0) {
            storage.saveAsync();
        }

        plugin.getLogger().info("Dummy restoration complete. Restored: " + restored
                + ", Expired: " + expired + ", Failed: " + failed);
    }

    /**
     * Changes the skin of a specific dummy session.
     */
    public boolean setDummySkin(UUID sessionId, String skinPlayerName) {
        DummySession session = activeSessions.get(sessionId);
        if (session == null || !session.isSpawned()) {
            return false;
        }
        session.getDummyPlayer().setSkinByName(skinPlayerName);
        storage.updateSkinName(sessionId, skinPlayerName);
        return true;
    }

    /**
     * Changes the skin of the player's active dummy (or nearest).
     */
    public boolean setDummySkinForOwner(Player player, String skinPlayerName) {
        if (player == null) {
            return false;
        }
        DummySession target = findNearestSession(getSessionsByOwner(player.getUniqueId()), player.getLocation());
        return target != null && setDummySkin(target.getSessionId(), skinPlayerName);
    }

    /**
     * Changes the visual name of a specific dummy session.
     */
    public boolean setDummyName(UUID sessionId, String customName) {
        DummySession session = activeSessions.get(sessionId);
        if (session == null || !session.isSpawned()) {
            return false;
        }
        session.getDummyPlayer().setCustomDisplayName(customName);
        storage.updateCustomName(sessionId, customName);
        return true;
    }

    /**
     * Changes the visual name of the player's active dummy (or nearest).
     */
    public boolean setDummyNameForOwner(Player player, String customName) {
        if (player == null) {
            return false;
        }
        DummySession target = findNearestSession(getSessionsByOwner(player.getUniqueId()), player.getLocation());
        return target != null && setDummyName(target.getSessionId(), customName);
    }

    /**
     * Checks for and removes expired sessions.
     */
    private void cleanupExpired() {
        Iterator<Map.Entry<UUID, DummySession>> iterator = activeSessions.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, DummySession> entry = iterator.next();
            DummySession session = entry.getValue();

            if (session.isExpired()) {
                if (plugin.getInputManager() != null) {
                    plugin.getInputManager().cancelForSession(entry.getKey());
                }
                session.despawn();
                iterator.remove();
                storage.removeEntry(entry.getKey());

                plugin.getLogger().info("Session expired for " + session.getOwnerName()
                        + " [Session: " + entry.getKey() + "]. Dummy despawned.");

                Player owner = Bukkit.getPlayer(session.getOwnerUUID());
                if (owner != null && owner.isOnline()) {
                    owner.sendMessage("§e§l⏰ §eOne of your AFK dummy sessions has expired and was despawned.");
                }
            }
        }
    }

    /**
     * Handles sending spawn packets to a newly joined player for all active dummies.
     */
    public void handlePlayerJoin(Player player) {
        for (DummySession session : activeSessions.values()) {
            if (session.isSpawned()) {
                session.getDummyPlayer().sendSpawnPacketsTo(player);
            }
        }
    }

    /**
     * Handles a world being unloaded — despawns any dummies in that world.
     */
    public void handleWorldUnload(String worldName) {
        Iterator<Map.Entry<UUID, DummySession>> iterator = activeSessions.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, DummySession> entry = iterator.next();
            DummySession session = entry.getValue();
            Location loc = session.getLocation();

            if (loc != null && loc.getWorld() != null
                    && loc.getWorld().getName().equals(worldName)) {
                plugin.getLogger().warning("World '" + worldName
                        + "' unloading — despawning dummy for " + session.getOwnerName());
                if (plugin.getInputManager() != null) {
                    plugin.getInputManager().cancelForSession(entry.getKey());
                }
                session.despawn();
                iterator.remove();
                storage.removeEntry(entry.getKey());
            }
        }
    }

    // ========================================================================
    // Query Methods
    // ========================================================================

    /**
     * Gets all active sessions for a specific player.
     *
     * @param ownerUUID the player's UUID
     * @return list of active sessions for this player
     */
    public List<DummySession> getSessionsByOwner(UUID ownerUUID) {
        return activeSessions.values().stream()
                .filter(s -> s.getOwnerUUID().equals(ownerUUID))
                .toList();
    }

    /**
     * Gets the number of active dummies for a specific owner.
     *
     * @param ownerUUID the player's UUID
     * @return count of active sessions for this owner
     */
    public int getActiveCountByOwner(UUID ownerUUID) {
        return (int) activeSessions.values().stream()
                .filter(s -> s.getOwnerUUID().equals(ownerUUID))
                .count();
    }

    /**
     * Checks if a player has at least one active dummy.
     *
     * @param ownerUUID the player's UUID
     * @return true if the player has >= 1 active dummy
     */
    public boolean hasActiveDummy(UUID ownerUUID) {
        return getActiveCountByOwner(ownerUUID) > 0;
    }

    /**
     * Checks if a player is allowed to spawn more dummies.
     *
     * @param ownerUUID the player's UUID
     * @return true if below the configured per-player limit
     */
    public boolean canSpawnMore(UUID ownerUUID) {
        return getActiveCountByOwner(ownerUUID) < config.getMaxDummiesPerPlayer();
    }

    /**
     * Gets a specific session by its unique session ID.
     *
     * @param sessionId the session ID
     * @return an Optional containing the session if active
     */
    public Optional<DummySession> getSession(UUID sessionId) {
        return Optional.ofNullable(activeSessions.get(sessionId));
    }

    /**
     * Gets the first active session for a specific player (convenience method).
     *
     * @param ownerUUID the player's UUID
     * @return an Optional containing a session if active
     */
    public Optional<DummySession> getFirstSessionByOwner(UUID ownerUUID) {
        return activeSessions.values().stream()
                .filter(s -> s.getOwnerUUID().equals(ownerUUID))
                .findFirst();
    }

    /**
     * Gets the total number of active dummy sessions server-wide.
     *
     * @return the count of active sessions
     */
    public int getActiveCount() {
        return activeSessions.size();
    }

    /**
     * Returns an unmodifiable view of all active sessions.
     *
     * @return map of session ID to session
     */
    public Map<UUID, DummySession> getAllSessions() {
        return Collections.unmodifiableMap(activeSessions);
    }

    /**
     * Checks if a given Bukkit entity ID belongs to any managed dummy.
     *
     * @param entityId the entity ID to check
     * @return true if the entity is a managed dummy
     */
    public boolean isDummyEntity(int entityId) {
        return activeSessions.values().stream()
                .anyMatch(s -> s.getDummyPlayer() != null && s.getDummyPlayer().getEntityId() == entityId);
    }

    /**
     * Finds the session associated with a specific entity ID.
     *
     * @param entityId the entity ID to look up
     * @return an Optional containing the session if found
     */
    public Optional<DummySession> getSessionByEntityId(int entityId) {
        return activeSessions.values().stream()
                .filter(s -> s.getDummyPlayer() != null && s.getDummyPlayer().getEntityId() == entityId)
                .findFirst();
    }

    /**
     * Checks if a given Bukkit Player entity is one of our dummies.
     *
     * @param player the Player to check
     * @return true if this player is a managed dummy
     */
    public boolean isDummyPlayer(Player player) {
        if (player == null) return false;
        return activeSessions.values().stream()
                .anyMatch(s -> s.getDummyPlayer() != null
                        && s.getDummyPlayer().getBukkitPlayer() != null
                        && s.getDummyPlayer().getBukkitPlayer().equals(player));
    }

    /**
     * Finds the session for a given Bukkit Player entity.
     *
     * @param player the Player to look up
     * @return an Optional containing the session if found
     */
    public Optional<DummySession> getSessionByPlayer(Player player) {
        if (player == null) return Optional.empty();
        return activeSessions.values().stream()
                .filter(s -> s.getDummyPlayer() != null
                        && s.getDummyPlayer().getBukkitPlayer() != null
                        && s.getDummyPlayer().getBukkitPlayer().equals(player))
                .findFirst();
    }

    /**
     * Runs natural mob spawning diagnostics for all active dummies and writes to debug.log.
     */
    private void runDiagnostics() {
        if (activeSessions.isEmpty()) {
            return;
        }
        DebugLogger.log("=== Active Dummy Diagnostics Cycle ===");
        for (DummySession session : activeSessions.values()) {
            try {
                Player dummyBukkit = session.getDummyPlayer().getBukkitPlayer();
                Location loc = session.getLocation();
                if (loc == null || loc.getWorld() == null) {
                    DebugLogger.log(String.format("Dummy [%s]: ERROR - Spawn location or world is null!", session.getOwnerName()));
                    continue;
                }

                org.bukkit.World world = loc.getWorld();
                int chunkX = loc.getBlockX() >> 4;
                int chunkZ = loc.getBlockZ() >> 4;
                boolean chunkLoaded = world.isChunkLoaded(chunkX, chunkZ);
                boolean affectsSpawning = dummyBukkit.getAffectsSpawning();
                String gameMode = dummyBukkit.getGameMode().name();
                boolean doMobSpawning = Boolean.TRUE.equals(world.getGameRuleValue(org.bukkit.GameRules.SPAWN_MOBS));

                boolean inPlayerList = org.bukkit.Bukkit.getServer().getOnlinePlayers().stream()
                        .anyMatch(p -> p.getUniqueId().equals(dummyBukkit.getUniqueId()));

                int monsterCount = world.getNearbyEntities(loc, 32, 32, 32,
                        e -> e instanceof org.bukkit.entity.Monster).size();

                long realPlayersNearby = world.getNearbyEntities(loc, 128, 128, 128,
                        e -> e instanceof Player && !isDummyPlayer((Player) e)).size();

                DebugLogger.log(String.format(
                        "Dummy [%s (Session: %s)]: Pos=%s(%.4f, %.4f, %.4f, yaw=%.2f, pitch=%.2f) | InPlayerList=%b | ChunkLoaded=%b | affectsSpawning=%b | GameMode=%s | doMobSpawning=%b | NearbyMonsters(32m)=%d | RealPlayersNearby(128m)=%d | EntityValid=%b",
                        session.getOwnerName(), session.getSessionId(),
                        world.getName(), loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), loc.getPitch(),
                        inPlayerList,
                        chunkLoaded,
                        affectsSpawning,
                        gameMode,
                        doMobSpawning,
                        monsterCount,
                        realPlayersNearby,
                        dummyBukkit.isValid()
                ));
            } catch (Exception e) {
                DebugLogger.log(String.format("Dummy [%s]: Exception in diagnostics: %s", session.getOwnerName(), e.getMessage()));
            }
        }
    }

    /**
     * Searches world player registries and server PlayerList to detect duplicate or leaked dummy entities.
     */
    public List<String> checkForDuplicates() {
        List<String> reports = new ArrayList<>();
        try {
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            Map<UUID, Integer> uuidCounts = new HashMap<>();
            Map<Integer, Integer> idCounts = new HashMap<>();

            for (net.minecraft.server.level.ServerLevel level : server.getAllLevels()) {
                for (ServerPlayer sp : level.players()) {
                    uuidCounts.put(sp.getUUID(), uuidCounts.getOrDefault(sp.getUUID(), 0) + 1);
                    idCounts.put(sp.getId(), idCounts.getOrDefault(sp.getId(), 0) + 1);
                }
            }

            for (Map.Entry<UUID, DummySession> entry : activeSessions.entrySet()) {
                UUID sessionId = entry.getKey();
                DummySession session = entry.getValue();
                DummyPlayer dp = session.getDummyPlayer();
                if (dp == null || dp.getHandle() == null) continue;

                UUID entityUUID = dp.getHandle().getUUID();
                int entityId = dp.getEntityId();
                int countByUUID = uuidCounts.getOrDefault(entityUUID, 0);
                int countById = idCounts.getOrDefault(entityId, 0);

                if (countByUUID > 1 || countById > 1) {
                    reports.add(String.format("DUPLICATE ENTITY DETECTED: session=%s owner=%s UUID_copies=%d ID_copies=%d loc=%s",
                            sessionId, session.getOwnerName(), countByUUID, countById, dp.getLocation()));
                }
                if (server.getPlayerList().getPlayers().contains(dp.getHandle())) {
                    reports.add(String.format("PLAYERLIST LEAK DETECTED: session=%s owner=%s is in PlayerList.players",
                            sessionId, session.getOwnerName()));
                }
            }
        } catch (Throwable t) {
            DebugLogger.log("Warning in duplicate check: " + t.getMessage());
        }
        return reports;
    }
}
