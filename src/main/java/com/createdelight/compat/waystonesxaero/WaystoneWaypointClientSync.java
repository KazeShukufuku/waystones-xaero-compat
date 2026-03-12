package com.createdelight.compat.waystonesxaero;

import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.registries.ForgeRegistries;
import org.slf4j.Logger;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WaystoneWaypointClientSync {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final Map<UUID, WaystoneSnapshot> syncedSnapshots = new HashMap<>();
    private final Map<UUID, WaystoneSnapshot> pendingWaystoneUpserts = new ConcurrentHashMap<>();
    private final List<WaystoneSnapshot> pendingUidlessWaystoneUpserts = Collections.synchronizedList(new ArrayList<>());
    // 记录已被玩家破坏的石碑位置
    private final Set<DestroyedWaypointLocation> playerDestroyedWaystones = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private ResourceKey<Level> lastKnownDimension;
    private boolean attemptedWaystonesEventHookRegistration;
    private boolean registeredWaystonesEventHooks;
    private boolean warnedMissingMod;
    private boolean warnedXaeroNotReady;
    private boolean warnedXaeroReflection;
    private boolean warnedUnexpectedSyncError;
    private long lastCrashProtectionFlushMs;

    public WaystoneWaypointClientSync() {
        LOGGER.info("Waystones-Xaero client sync bridge initialized");
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        ensureWaystonesEventHooksRegistered();

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null || minecraft.level == null) {
            return;
        }

        ResourceKey<Level> currentDimension = minecraft.level.dimension();
        ResourceKey<Level> previousDimension = lastKnownDimension;
        boolean dimensionChanged = previousDimension != null && !Objects.equals(previousDimension, currentDimension);
        lastKnownDimension = currentDimension;

        try {
            if (dimensionChanged) {
                LOGGER.info("Waystones-Xaero dimension switch detected: {} -> {}",
                        previousDimension.location(), currentDimension.location());
            }

            processPendingWaystoneUpserts(minecraft.player, currentDimension);
            processDestroyedWaystones(minecraft.player, currentDimension);
            runCrashProtectionAutoFlushIfDue();

            // On some clients Xaero session can finalize before LoggingOut handlers run.
            // Flush while paused so last-dimension edits are persisted before leaving world.
            if (minecraft.isPaused()) {
                XaeroReflection.flushAllWorldsNow(false, false);
            }

            if (dimensionChanged) {
                XaeroReflection.flushAllWorldsNow(false, false);
            }
        } catch (Throwable t) {
            if (t instanceof ClassNotFoundException || t instanceof NoClassDefFoundError) {
                warnMissingOnce(t);
                return;
            }
            warnUnexpectedSyncErrorOnce(t);
        }
    }

    @SubscribeEvent
    public void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        XaeroReflection.flushAllWorldsNow(true, false);
        XaeroReflection.clearSessionCaches();

        syncedSnapshots.clear();
        pendingWaystoneUpserts.clear();
        pendingUidlessWaystoneUpserts.clear();
        playerDestroyedWaystones.clear();
        lastKnownDimension = null;
        warnedMissingMod = false;
        warnedXaeroNotReady = false;
        warnedXaeroReflection = false;
        warnedUnexpectedSyncError = false;
        lastCrashProtectionFlushMs = 0L;
    }

    private void runCrashProtectionAutoFlushIfDue() {
        long intervalMs = WaystonesXaeroCompatConfig.getCrashProtectionAutoFlushIntervalMillis();
        if (intervalMs <= 0L) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastCrashProtectionFlushMs < intervalMs) {
            return;
        }

        // Crash-protection should bypass "only on dim switch/logout", but still obey cooldown.
        XaeroReflection.flushAllWorldsNow(true, true);
        lastCrashProtectionFlushMs = now;
    }

    /**
     * 监听玩家破坏方块事件，如果破坏的是石碑，立即标记以便删除对应的路径点
     */
    @SubscribeEvent
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event.getPlayer() == null) {
            return;
        }

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null || !event.getPlayer().getUUID().equals(minecraft.player.getUUID())) {
            return;
        }

        ResourceLocation blockId = ForgeRegistries.BLOCKS.getKey(event.getState().getBlock());
        if (blockId == null) {
            return;
        }

        String path = blockId.getPath();
        // 检查破坏的方块是否是石碑
        if (!path.contains("waystone") && !path.contains("sharestone")) {
            return;
        }

        // 记录已被破坏的石碑位置
        // 石碑是两格高的方块，玩家可能破坏底部（pos.getY()即为底部Y）
        // 也可能破坏顶部（pos.getY()-1才是底部Y），两种情况都记录
        BlockPos pos = event.getPos();
        ResourceKey<Level> dimension = event.getPlayer().level().dimension();
        int offset = WaystonesXaeroCompatConfig.getWaypointYOffset();
        playerDestroyedWaystones.add(new DestroyedWaypointLocation(pos.getX(), pos.getY() + offset,     pos.getZ(), dimension));
        playerDestroyedWaystones.add(new DestroyedWaypointLocation(pos.getX(), pos.getY() - 1 + offset, pos.getZ(), dimension));

        LOGGER.debug("Recorded destroyed waystone at {} in dimension {}", pos, dimension.location());
    }

    private void ensureWaystonesEventHooksRegistered() {
        if (registeredWaystonesEventHooks || attemptedWaystonesEventHookRegistration) {
            return;
        }

        try {
            WaystonesReflection.registerClientEventHooks(this);
            registeredWaystonesEventHooks = true;
            LOGGER.info("Waystones-Xaero registered Waystones event hooks");
        } catch (Throwable t) {
            if (t instanceof ClassNotFoundException || t instanceof NoClassDefFoundError) {
                warnMissingOnce(t);
                return;
            }
            warnUnexpectedSyncErrorOnce(t);
        }
    }

    void onKnownWaystonesEvent(Object event) {
        try {
            enqueueWaystones(WaystonesReflection.getKnownWaystones(event));
        } catch (Throwable t) {
            warnUnexpectedSyncErrorOnce(t);
        }
    }

    void onWaystoneUpdateReceivedEvent(Object event) {
        try {
            enqueueWaystone(WaystonesReflection.getUpdatedWaystone(event));
        } catch (Throwable t) {
            warnUnexpectedSyncErrorOnce(t);
        }
    }

    private void enqueueWaystones(Collection<?> waystones) throws Exception {
        if (waystones == null || waystones.isEmpty()) {
            return;
        }

        for (Object waystone : waystones) {
            enqueueWaystone(waystone);
        }
    }

    private void enqueueWaystone(Object waystone) throws Exception {
        if (waystone == null || !WaystonesReflection.isValidWaystone(waystone)) {
            return;
        }

        WaystoneSnapshot snapshot = createSnapshot(waystone);
        UUID uid = WaystonesReflection.getWaystoneUid(waystone);
        if (uid != null) {
            pendingWaystoneUpserts.put(uid, snapshot);
        } else {
            pendingUidlessWaystoneUpserts.add(snapshot);
        }
    }

    private WaystoneSnapshot createSnapshot(Object waystone) throws Exception {
        int x = WaystonesReflection.getX(waystone);
        int y = WaystonesReflection.getY(waystone);
        int z = WaystonesReflection.getZ(waystone);
        String name = normalizeWaystoneName(WaystonesReflection.getName(waystone), x, y, z);
        ResourceKey<Level> dimension = WaystonesReflection.getDimension(waystone);
        int waypointY = y + WaystonesXaeroCompatConfig.getWaypointYOffset();
        return new WaystoneSnapshot(name, x, waypointY, z, dimension);
    }

    private void processPendingWaystoneUpserts(LocalPlayer player, ResourceKey<Level> activeDimension) throws Exception {
        if ((pendingWaystoneUpserts.isEmpty() && pendingUidlessWaystoneUpserts.isEmpty()) || player == null) {
            return;
        }

        XaeroReflection.beginBatchUpdate();
        try {
            int upserted = 0;
            for (Map.Entry<UUID, WaystoneSnapshot> entry : new HashMap<>(pendingWaystoneUpserts).entrySet()) {
                UUID uid = entry.getKey();
                WaystoneSnapshot snapshot = entry.getValue();
                if (snapshot == null) {
                    continue;
                }

                SyncResult result = upsertPendingSnapshot(player, uid, snapshot, activeDimension);
                if (result == SyncResult.ADDED || result == SyncResult.UPDATED) {
                    upserted++;
                    pendingWaystoneUpserts.remove(uid, snapshot);
                    continue;
                }
                if (result == SyncResult.ALREADY_PRESENT) {
                    pendingWaystoneUpserts.remove(uid, snapshot);
                    continue;
                }

                if (result == SyncResult.DEFERRED) {
                    warnXaeroNotReadyOnce();
                    continue;
                }

                if (result == SyncResult.ERROR) {
                    warnXaeroReflectionOnce();
                }
            }

            synchronized (pendingUidlessWaystoneUpserts) {
                for (WaystoneSnapshot snapshot : new ArrayList<>(pendingUidlessWaystoneUpserts)) {
                    SyncResult result = upsertPendingSnapshot(player, null, snapshot, activeDimension);
                    if (result == SyncResult.ADDED || result == SyncResult.UPDATED || result == SyncResult.ALREADY_PRESENT) {
                        pendingUidlessWaystoneUpserts.remove(snapshot);
                        if (result != SyncResult.ALREADY_PRESENT) {
                            upserted++;
                        }
                        continue;
                    }
                    if (result == SyncResult.DEFERRED) {
                        warnXaeroNotReadyOnce();
                        continue;
                    }
                    if (result == SyncResult.ERROR) {
                        warnXaeroReflectionOnce();
                    }
                }
            }

            if (upserted > 0) {
                LOGGER.info("Synced Xaero waypoint(s) from Waystones events: {} upserted", upserted);
            }
        } finally {
            XaeroReflection.flushBatchUpdate();
        }
    }

    private SyncResult upsertPendingSnapshot(LocalPlayer player, UUID uid, WaystoneSnapshot snapshot,
                                             ResourceKey<Level> activeDimension) {
        if (snapshot == null) {
            return SyncResult.ALREADY_PRESENT;
        }

        if (Objects.equals(snapshot.dimension(), activeDimension)
                && !isLikelyWaystoneBlockPresent(player, snapshot.x(), snapshot.y() - WaystonesXaeroCompatConfig.getWaypointYOffset(), snapshot.z())) {
            return SyncResult.DEFERRED;
        }

        WaystoneSnapshot previous = uid != null ? syncedSnapshots.get(uid) : null;
        if (uid != null && Objects.equals(previous, snapshot)) {
            return SyncResult.ALREADY_PRESENT;
        }

        SyncResult result = XaeroReflection.ensureWaypoint(uid, previous, snapshot.name(), snapshot.x(), snapshot.y(), snapshot.z(),
                snapshot.dimension(), activeDimension);
        if ((result == SyncResult.ADDED || result == SyncResult.UPDATED) && uid != null) {
            syncedSnapshots.put(uid, snapshot);
        }
        return result;
    }

    private void processDestroyedWaystones(LocalPlayer player, ResourceKey<Level> activeDimension) throws Exception {
        if (!WaystonesXaeroCompatConfig.isAutoDeletionEnabled() || playerDestroyedWaystones.isEmpty()) {
            return;
        }

        XaeroReflection.beginBatchUpdate();
        try {
            int removed = 0;
            Set<DestroyedWaypointLocation> processedDestroyedLocations = new HashSet<>();
            for (Map.Entry<UUID, WaystoneSnapshot> entry : new HashMap<>(syncedSnapshots).entrySet()) {
                UUID uid = entry.getKey();
                WaystoneSnapshot snapshot = entry.getValue();
                if (snapshot == null) {
                    continue;
                }

                DestroyedWaypointLocation location = DestroyedWaypointLocation.fromSnapshot(snapshot);
                if (playerDestroyedWaystones.contains(location)) {
                    syncedSnapshots.remove(uid);

                    if (XaeroReflection.removeWaypoint(snapshot, activeDimension) == SyncResult.REMOVED) {
                        removed++;
                        LOGGER.info("Removed waypoint for destroyed waystone at {}:{}:{}:{}",
                                location.x(), location.y(), location.z(), location.dimension().location());
                    }
                    processedDestroyedLocations.add(location);
                }
            }

            for (DestroyedWaypointLocation location : new HashSet<>(playerDestroyedWaystones)) {
                if (processedDestroyedLocations.contains(location)) {
                    continue;
                }

                SyncResult fallbackRemoval = XaeroReflection.removeWaypointByCoordinates(
                        location.x(), location.y(), location.z(), location.dimension(), activeDimension);
                if (fallbackRemoval == SyncResult.REMOVED) {
                    removed++;
                    processedDestroyedLocations.add(location);
                    LOGGER.info("Removed waypoint by destroyed-location fallback at {}:{}:{}:{}",
                            location.x(), location.y(), location.z(), location.dimension().location());
                } else if (fallbackRemoval == SyncResult.ALREADY_PRESENT) {
                    processedDestroyedLocations.add(location);
                } else {
                    SyncResult bestYFallbackRemoval = XaeroReflection.removeWaypointByBestYAtXZ(
                            player, location.x(), location.y(), location.z(), location.dimension(), activeDimension);
                    if (bestYFallbackRemoval == SyncResult.REMOVED) {
                        removed++;
                        processedDestroyedLocations.add(location);
                        LOGGER.info("Removed waypoint by destroyed-location safe XZ fallback at {}:{}:*:{}",
                                location.x(), location.z(), location.dimension().location());
                    } else if (bestYFallbackRemoval == SyncResult.ALREADY_PRESENT) {
                        processedDestroyedLocations.add(location);
                    }
                }
            }

            playerDestroyedWaystones.removeAll(processedDestroyedLocations);

            if (removed > 0) {
                LOGGER.info("Synced Xaero waypoint removals from destroyed Waystones: {} removed", removed);
            }
        } finally {
            XaeroReflection.flushBatchUpdate();
        }
    }

    private static String initials(String name) {
        String compact = name.trim();
        if (compact.isEmpty()) {
            return "WS";
        }

        String[] parts = compact.split("\\s+");
        if (parts.length >= 2) {
            String a = parts[0].substring(0, 1).toUpperCase();
            String b = parts[1].substring(0, 1).toUpperCase();
            return a + b;
        }

        if (compact.length() == 1) {
            return compact.toUpperCase();
        }
        return compact.substring(0, 2).toUpperCase();
    }

    private static String normalizeWaystoneName(String name, int x, int y, int z) {
        if (name != null) {
            String trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return "Waystone " + x + "," + y + "," + z;
    }

    private static boolean isLikelyWaystoneBlockPresent(LocalPlayer player, int x, int y, int z) {
        if (player == null || player.level() == null) {
            return true;
        }

        BlockPos pos = new BlockPos(x, y, z);
        if (!player.level().hasChunkAt(pos)) {
            return true;
        }

        ResourceLocation blockId = ForgeRegistries.BLOCKS.getKey(player.level().getBlockState(pos).getBlock());
        if (blockId == null) {
            return false;
        }

        String path = blockId.getPath();
        return path.contains("waystone") || path.contains("sharestone");
    }

    private enum SyncResult {
        ADDED,
        UPDATED,
        REMOVED,
        ALREADY_PRESENT,
        DEFERRED,
        ERROR
    }

    private record WaystoneSnapshot(String name, int x, int y, int z, ResourceKey<Level> dimension) {
    }

    private record DestroyedWaypointLocation(int x, int y, int z, ResourceKey<Level> dimension) {
        private static DestroyedWaypointLocation fromSnapshot(WaystoneSnapshot snapshot) {
            return new DestroyedWaypointLocation(snapshot.x(), snapshot.y(), snapshot.z(), snapshot.dimension());
        }
    }

    private static final class WaystonesReflection {
        private static boolean initialized;
        private static boolean eventHooksInitialized;
        private static boolean eventHooksRegistered;
        private static Method getActivatedWaystones;
        private static Method getWaystoneUid;
        private static Method getName;
        private static Method getPos;
        private static Method getDimension;
        private static Method isValid;
        private static Method isGlobal;
        private static Method isOwner;
        private static Method getOwnerUid;
        private static Method balmGetEvents;
        private static Method balmEventsOnEvent;
        private static Method updateReceivedEventGetWaystone;
        private static Method knownWaystonesEventGetWaystones;
        private static Class<?> waystoneUpdateReceivedEventClass;
        private static Class<?> knownWaystonesEventClass;
        private static final Pattern BLOCK_POS_PATTERN = Pattern.compile("x\\s*=\\s*(-?\\d+)\\s*,\\s*y\\s*=\\s*(-?\\d+)\\s*,\\s*z\\s*=\\s*(-?\\d+)");

        private static void ensureInit() throws Exception {
            if (initialized) {
                return;
            }

            try {
                Class<?> playerWaystoneManagerClass = Class.forName("net.blay09.mods.waystones.core.PlayerWaystoneManager");
                getActivatedWaystones = playerWaystoneManagerClass.getMethod("getWaystones", Player.class);
            } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                Class<?> waystonesApiClass = Class.forName("net.blay09.mods.waystones.api.WaystonesAPI");
                getActivatedWaystones = waystonesApiClass.getMethod("getActivatedWaystones", Player.class);
            }

            Class<?> iWaystoneClass = Class.forName("net.blay09.mods.waystones.api.IWaystone");
            getWaystoneUid = iWaystoneClass.getMethod("getWaystoneUid");
            getName = iWaystoneClass.getMethod("getName");
            getPos = iWaystoneClass.getMethod("getPos");
            getDimension = iWaystoneClass.getMethod("getDimension");
            isValid = iWaystoneClass.getMethod("isValid");
            isGlobal = iWaystoneClass.getMethod("isGlobal");
            isOwner = iWaystoneClass.getMethod("isOwner", Player.class);
            getOwnerUid = iWaystoneClass.getMethod("getOwnerUid");

            initialized = true;
        }

        private static void ensureEventHookInit() throws Exception {
            if (eventHooksInitialized) {
                return;
            }

            Class<?> balmClass = Class.forName("net.blay09.mods.balm.api.Balm");
            Class<?> balmEventsClass = Class.forName("net.blay09.mods.balm.api.event.BalmEvents");
            waystoneUpdateReceivedEventClass = Class.forName("net.blay09.mods.waystones.api.WaystoneUpdateReceivedEvent");
            knownWaystonesEventClass = Class.forName("net.blay09.mods.waystones.api.KnownWaystonesEvent");

            balmGetEvents = balmClass.getMethod("getEvents");
            balmEventsOnEvent = balmEventsClass.getMethod("onEvent", Class.class, Consumer.class);
            updateReceivedEventGetWaystone = waystoneUpdateReceivedEventClass.getMethod("getWaystone");
            knownWaystonesEventGetWaystones = knownWaystonesEventClass.getMethod("getWaystones");

            eventHooksInitialized = true;
        }

        private static void registerClientEventHooks(WaystoneWaypointClientSync sync) throws Exception {
            ensureInit();
            ensureEventHookInit();
            if (eventHooksRegistered) {
                return;
            }

            Object events = balmGetEvents.invoke(null);
            if (events == null) {
                throw new IllegalStateException("Waystones Balm event bus unavailable");
            }

            Consumer<Object> updateConsumer = sync::onWaystoneUpdateReceivedEvent;
            Consumer<Object> knownConsumer = sync::onKnownWaystonesEvent;
            balmEventsOnEvent.invoke(events, waystoneUpdateReceivedEventClass, updateConsumer);
            balmEventsOnEvent.invoke(events, knownWaystonesEventClass, knownConsumer);
            eventHooksRegistered = true;
        }

        private static boolean isVisibleToPlayer(Object waystone, UUID playerUuid) throws Exception {
            ensureInit();
            if (playerUuid == null) {
                return true;
            }

            Object globalValue = isGlobal.invoke(waystone);
            if (globalValue instanceof Boolean && (Boolean) globalValue) {
                return true;
            }

            Object ownerValue = getOwnerUid.invoke(waystone);
            if (ownerValue instanceof UUID ownerUid) {
                return ownerUid.equals(playerUuid);
            }

            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft.player != null) {
                Object ownerCheck = isOwner.invoke(waystone, minecraft.player);
                if (ownerCheck instanceof Boolean && (Boolean) ownerCheck) {
                    return true;
                }
            }

            // No owner and not global means we should not sync it.
            return false;
        }

        @SuppressWarnings("unchecked")
        private static Collection<?> getActivatedWaystones(Player player) throws Exception {
            ensureInit();
            return (Collection<?>) getActivatedWaystones.invoke(null, player);
        }

        private static Object getUpdatedWaystone(Object event) throws Exception {
            ensureEventHookInit();
            return updateReceivedEventGetWaystone.invoke(event);
        }

        @SuppressWarnings("unchecked")
        private static Collection<?> getKnownWaystones(Object event) throws Exception {
            ensureEventHookInit();
            return (Collection<?>) knownWaystonesEventGetWaystones.invoke(event);
        }

        private static UUID getWaystoneUid(Object waystone) throws Exception {
            ensureInit();
            return (UUID) getWaystoneUid.invoke(waystone);
        }

        private static String getName(Object waystone) throws Exception {
            ensureInit();
            return (String) getName.invoke(waystone);
        }

        @SuppressWarnings("unchecked")
        private static ResourceKey<Level> getDimension(Object waystone) throws Exception {
            ensureInit();
            return (ResourceKey<Level>) getDimension.invoke(waystone);
        }

        private static boolean isValidWaystone(Object waystone) throws Exception {
            ensureInit();
            Object value = isValid.invoke(waystone);
            return value instanceof Boolean && (Boolean) value;
        }

        private static int getX(Object waystone) throws Exception {
            return getCoordinates(waystone)[0];
        }

        private static int getY(Object waystone) throws Exception {
            return getCoordinates(waystone)[1];
        }

        private static int getZ(Object waystone) throws Exception {
            return getCoordinates(waystone)[2];
        }

        private static int[] getCoordinates(Object waystone) throws Exception {
            ensureInit();
            Object pos = getPos.invoke(waystone);
            if (pos == null) {
                throw new IllegalStateException("Waystone position is null");
            }

            if (pos instanceof BlockPos blockPos) {
                return new int[]{blockPos.getX(), blockPos.getY(), blockPos.getZ()};
            }

            String text = String.valueOf(pos);
            Matcher matcher = BLOCK_POS_PATTERN.matcher(text);
            if (matcher.find()) {
                int x = Integer.parseInt(matcher.group(1));
                int y = Integer.parseInt(matcher.group(2));
                int z = Integer.parseInt(matcher.group(3));
                return new int[]{x, y, z};
            }

            throw new IllegalStateException("Unable to parse waystone position: " + text);
        }
    }

    private static final class XaeroReflection {
        private static boolean initialized;
        private static boolean batchingUpdates;
        private static final Set<Object> dirtyManagers = Collections.newSetFromMap(new IdentityHashMap<>());
        private static final Map<Object, Set<ResourceKey<Level>>> dirtyDimensionsByManager = new IdentityHashMap<>();
        private static final Set<Object> pendingFullSaveManagers = Collections.newSetFromMap(new IdentityHashMap<>());
        private static final Map<Object, Long> lastFullSaveMsByManager = new IdentityHashMap<>();

        private static Method getCurrentSession;
        private static Method getWaypointsManager;
        private static Method getWorldManagerIO;
        private static Method getWaypointMap;
        private static Method getWaypointsSetDirect;
        private static Method getDimensionDirectoryName;
        private static Method getCurrentContainerIDByDimension;
        private static Method getCurrentWorldIDByDimension;
        private static Method getCurrentWorld;
        private static Method addWorld;
        private static Method updateWaypoints;
        private static Method saveWorld;
        private static Method saveAllWorlds;
        private static Method getWorldFile;
        private static Method waypointWorldGetDimId;
        private static Method containerGetAllWorlds;
        private static Method getCurrentSet;
        private static Method setGetWaypoints;
        private static Method setAdd;
        private static Method setRemove;
        private static Constructor<?> waypointCtor;
        private static Method waypointGetX;
        private static Method waypointGetY;
        private static Method waypointGetZ;
        private static Method waypointGetName;
        private static Method waypointSetName;
        private static Method waypointSetInitials;

        private static void ensureInit() throws Exception {
            if (initialized) {
                return;
            }

            Class<?> sessionClass = Class.forName("xaero.common.XaeroMinimapSession");
            Class<?> waypointsManagerClass = Class.forName("xaero.common.minimap.waypoints.WaypointsManager");
            Class<?> waypointWorldClass = Class.forName("xaero.common.minimap.waypoints.WaypointWorld");
            Class<?> waypointSetClass = Class.forName("xaero.hud.minimap.waypoint.set.WaypointSet");
            Class<?> waypointClass = Class.forName("xaero.common.minimap.waypoints.Waypoint");
            Class<?> minimapWorldClass = Class.forName("xaero.hud.minimap.world.MinimapWorld");
            Class<?> minimapWorldManagerIOClass = Class.forName("xaero.hud.minimap.world.io.MinimapWorldManagerIO");

            getCurrentSession = sessionClass.getMethod("getCurrentSession");
            getWaypointsManager = sessionClass.getMethod("getWaypointsManager");
            getWorldManagerIO = waypointsManagerClass.getMethod("getWorldManagerIO");
            getWaypointMap = waypointsManagerClass.getMethod("getWaypointMap");
            getWaypointsSetDirect = waypointsManagerClass.getMethod("getWaypoints");

            getDimensionDirectoryName = waypointsManagerClass.getMethod("getDimensionDirectoryName", ResourceKey.class);
            getCurrentContainerIDByDimension = waypointsManagerClass.getMethod("getCurrentContainerID", String.class);
            getCurrentWorldIDByDimension = waypointsManagerClass.getMethod("getCurrentWorldID", String.class);
            getCurrentWorld = waypointsManagerClass.getMethod("getCurrentWorld", String.class, String.class);
            addWorld = waypointsManagerClass.getMethod("addWorld", String.class, String.class);
            updateWaypoints = waypointsManagerClass.getMethod("updateWaypoints");
            saveWorld = minimapWorldManagerIOClass.getMethod("saveWorld", minimapWorldClass);
            saveAllWorlds = minimapWorldManagerIOClass.getMethod("saveAllWorlds", Class.forName("xaero.hud.minimap.module.MinimapSession"));
            getWorldFile = minimapWorldManagerIOClass.getMethod("getWorldFile", minimapWorldClass);

            getCurrentSet = waypointWorldClass.getMethod("getCurrentSet");
            waypointWorldGetDimId = waypointWorldClass.getMethod("getDimId");
            Class<?> waypointWorldContainerClass = Class.forName("xaero.common.minimap.waypoints.WaypointWorldContainer");
            containerGetAllWorlds = waypointWorldContainerClass.getMethod("getAllWorlds");
            setGetWaypoints = waypointSetClass.getMethod("getWaypoints");
            setAdd = waypointSetClass.getMethod("add", waypointClass);
            setRemove = waypointSetClass.getMethod("remove", waypointClass);

            waypointCtor = waypointClass.getConstructor(int.class, int.class, int.class, String.class, String.class, int.class);
            waypointGetX = waypointClass.getMethod("getX");
            waypointGetY = waypointClass.getMethod("getY");
            waypointGetZ = waypointClass.getMethod("getZ");
            waypointGetName = waypointClass.getMethod("getName");
            waypointSetName = waypointClass.getMethod("setName", String.class);
            waypointSetInitials = waypointClass.getMethod("setInitials", String.class);

            initialized = true;
        }

        private static void beginBatchUpdate() {
            batchingUpdates = true;
            dirtyManagers.clear();
            dirtyDimensionsByManager.clear();
        }

        private static void flushBatchUpdate() {
            if (!batchingUpdates) {
                return;
            }

            try {
                for (Object manager : dirtyManagers) {
                    updateWaypoints.invoke(manager);
                    saveDirtyWorlds(manager);
                    flushFullSaveIfNeeded(manager, false, true);
                }
            } catch (Throwable t) {
                LOGGER.debug("Waystones-Xaero batched waypoint update failed", t);
            } finally {
                dirtyManagers.clear();
                dirtyDimensionsByManager.clear();
                batchingUpdates = false;
            }
        }

        private static void requestWaypointUpdate(Object manager, ResourceKey<Level> dimension) throws Exception {
            if (batchingUpdates) {
                dirtyManagers.add(manager);
                markDirtyDimension(manager, dimension);
                return;
            }
            updateWaypoints.invoke(manager);
            saveDimensionWorld(manager, dimension);
            flushFullSaveIfNeeded(manager, false, true);
        }

        private static void markDirtyDimension(Object manager, ResourceKey<Level> dimension) {
            if (manager == null || dimension == null) {
                return;
            }

            Set<ResourceKey<Level>> dimensions = dirtyDimensionsByManager.computeIfAbsent(manager, ignored -> new HashSet<>());
            dimensions.add(dimension);
        }

        private static void saveDirtyWorlds(Object manager) {
            Set<ResourceKey<Level>> dimensions = dirtyDimensionsByManager.get(manager);
            if (dimensions == null || dimensions.isEmpty()) {
                return;
            }

            for (ResourceKey<Level> dimension : dimensions) {
                try {
                    saveDimensionWorld(manager, dimension);
                } catch (Throwable t) {
                    LOGGER.debug("Waystones-Xaero world save failed for dimension {}", dimension != null ? dimension.location() : "<null>", t);
                }
            }
        }

        private static void saveDimensionWorld(Object manager, ResourceKey<Level> dimension) throws Exception {
            if (manager == null || dimension == null) {
                return;
            }

            Object world = resolveWaypointWorld(manager, dimension, false);
            if (world == null && isActiveClientDimension(dimension)) {
                // Fallback to current auto world for cases where Xaero has current set but no indexed world entry yet.
                world = resolveAutoWaypointWorld(manager);
            }
            if (world == null) {
                LOGGER.info("Waystones-Xaero skipped save for {}: Xaero target world is not loaded", dimension.location());
                return;
            }

            Object worldManagerIO = getWorldManagerIO.invoke(manager);
            if (worldManagerIO == null) {
                LOGGER.info("Waystones-Xaero skipped save for {}: worldManagerIO unavailable", dimension.location());
                return;
            }

            Path worldFile = null;
            try {
                Object worldFileObject = getWorldFile.invoke(worldManagerIO, world);
                if (worldFileObject instanceof Path) {
                    worldFile = (Path) worldFileObject;
                }
            } catch (Throwable t) {
                LOGGER.info("Waystones-Xaero could not resolve world file path for {}", dimension.location());
            }

            saveWorld.invoke(worldManagerIO, world);
            LOGGER.info("Waystones-Xaero persisted waypoints for {}{}",
                    dimension.location(), worldFile != null ? " -> " + worldFile : "");
            pendingFullSaveManagers.add(manager);
        }

        private static void flushFullSaveIfNeeded(Object manager, boolean force, boolean respectCooldownWhenForced) {
            if (manager == null || !pendingFullSaveManagers.contains(manager)) {
                return;
            }

            if (!force && WaystonesXaeroCompatConfig.isFullSaveOnlyOnDimensionSwitchAndLogout()) {
                return;
            }

            long now = System.currentTimeMillis();
            long last = lastFullSaveMsByManager.getOrDefault(manager, 0L);
            long cooldownMs = Math.max(1000L, WaystonesXaeroCompatConfig.getFullSaveCooldownMillis());
            if ((!force || respectCooldownWhenForced) && now - last < cooldownMs) {
                return;
            }

            try {
                Object worldManagerIO = getWorldManagerIO.invoke(manager);
                if (worldManagerIO == null) {
                    return;
                }

                saveAllWorlds.invoke(worldManagerIO, manager);
                lastFullSaveMsByManager.put(manager, now);
                pendingFullSaveManagers.remove(manager);
                LOGGER.info("Waystones-Xaero forced saveAllWorlds");
            } catch (Throwable t) {
                LOGGER.debug("Waystones-Xaero saveAllWorlds failed", t);
            }
        }

        private static void flushAllWorldsNow(boolean unconditional, boolean respectCooldownWhenForced) {
            try {
                ensureInit();
                Object session = getCurrentSession.invoke(null);
                if (session == null) {
                    return;
                }

                Object manager = getWaypointsManager.invoke(session);
                if (manager == null) {
                    return;
                }

                if (unconditional) {
                    pendingFullSaveManagers.add(manager);
                }
                flushFullSaveIfNeeded(manager, true, respectCooldownWhenForced);
            } catch (Throwable t) {
                LOGGER.debug("Waystones-Xaero final saveAllWorlds flush failed", t);
            }
        }

        private static void clearSessionCaches() {
            dirtyManagers.clear();
            dirtyDimensionsByManager.clear();
            pendingFullSaveManagers.clear();
            lastFullSaveMsByManager.clear();
            batchingUpdates = false;
        }

        private static boolean isActiveClientDimension(ResourceKey<Level> dimension) {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.level == null || dimension == null) {
                return false;
            }
            return Objects.equals(minecraft.level.dimension(), dimension);
        }

        private static SyncResult ensureWaypoint(UUID uid, WaystoneSnapshot previous, String name, int x, int y, int z,
                                                 ResourceKey<Level> dimension, ResourceKey<Level> currentDimension) {
            try {
                ensureInit();

                Object session = getCurrentSession.invoke(null);
                if (session == null) {
                    return SyncResult.DEFERRED;
                }

                Object manager = getWaypointsManager.invoke(session);
                if (manager == null) {
                    return SyncResult.DEFERRED;
                }

                boolean sameDimension = Objects.equals(dimension, currentDimension);
                Object directSet = sameDimension ? getWaypointsSetDirect.invoke(manager) : null;
                Object worldSet = resolveWaypointSetExisting(manager, dimension);
                if (!sameDimension && worldSet == null) {
                    LOGGER.info("Waystones-Xaero deferred cross-dimension update for {}: Xaero world not loaded", dimension.location());
                }

                Set<Object> targetSets = Collections.newSetFromMap(new IdentityHashMap<>());
                if (directSet != null) {
                    targetSets.add(directSet);
                }
                if (worldSet != null) {
                    targetSets.add(worldSet);
                }

                boolean attempted = false;
                boolean changed = false;
                boolean hadError = false;

                for (Object targetSet : targetSets) {
                    attempted = true;
                    removePreviousSnapshotIfChanged(manager, targetSet, previous, name, x, y, z, dimension);
                    SyncResult setResult = upsertWaypointInSet(manager, targetSet, uid, name, x, y, z, dimension);
                    if (setResult == SyncResult.ADDED || setResult == SyncResult.UPDATED) {
                        changed = true;
                    } else if (setResult == SyncResult.ERROR) {
                        hadError = true;
                    }
                }

                if (changed) {
                    return SyncResult.ADDED;
                }
                if (hadError) {
                    return SyncResult.ERROR;
                }
                return attempted ? SyncResult.ALREADY_PRESENT : SyncResult.DEFERRED;
            } catch (Throwable t) {
                LOGGER.debug("Waystones-Xaero waypoint reflection failed", t);
                return SyncResult.ERROR;
            }
        }

        private static void removePreviousSnapshotIfChanged(Object manager, Object waypointSet, WaystoneSnapshot previous, String name, int x, int y, int z, ResourceKey<Level> dimension) throws Exception {
            if (previous == null || waypointSet == null) {
                return;
            }

            boolean samePoint = previous.x() == x
                    && previous.y() == y
                    && previous.z() == z
                    && Objects.equals(previous.name(), name)
                    && Objects.equals(previous.dimension(), dimension);
            if (samePoint) {
                return;
            }

            removeWaypointInSet(manager, waypointSet, previous.name(), previous.x(), previous.y(), previous.z(), previous.dimension());
        }

        private static Object resolveAutoWaypointWorld(Object manager) throws Exception {
            String containerId = (String) getCurrentContainerIDByDimension.invoke(manager, (Object) null);
            String worldId = (String) getCurrentWorldIDByDimension.invoke(manager, (Object) null);
            if (containerId == null || worldId == null) {
                containerId = (String) getCurrentContainerIDByDimension.invoke(manager, "");
                worldId = (String) getCurrentWorldIDByDimension.invoke(manager, "");
            }
            if (containerId == null || worldId == null) {
                return null;
            }

            Object world = getCurrentWorld.invoke(manager, containerId, worldId);
            if (world == null) {
                world = addWorld.invoke(manager, containerId, worldId);
            }
            if (world == null) {
                return null;
            }

            return world;
        }

        private static Object resolveAutoWaypointSet(Object manager) throws Exception {
            Object world = resolveAutoWaypointWorld(manager);
            if (world == null) {
                return null;
            }

            return getCurrentSet.invoke(world);
        }

        private static Object resolveWaypointWorld(Object manager, ResourceKey<Level> dimension) throws Exception {
            return resolveWaypointWorld(manager, dimension, true);
        }

        private static Object resolveWaypointWorld(Object manager, ResourceKey<Level> dimension, boolean allowCreate) throws Exception {
            if (dimension == null) {
                return resolveAutoWaypointWorld(manager);
            }

            Object existing = findExistingWaypointWorldByDimension(manager, dimension);
            if (existing != null) {
                return existing;
            }

            if (!allowCreate) {
                return null;
            }

            String dimensionDirectory = (String) getDimensionDirectoryName.invoke(manager, dimension);
            if (dimensionDirectory == null || dimensionDirectory.isEmpty()) {
                return null;
            }
            String containerId = (String) getCurrentContainerIDByDimension.invoke(manager, dimensionDirectory);
            String worldId = (String) getCurrentWorldIDByDimension.invoke(manager, dimensionDirectory);
            if (containerId == null || worldId == null) {
                return null;
            }

            Object world = getCurrentWorld.invoke(manager, containerId, worldId);
            if (world == null && allowCreate) {
                world = addWorld.invoke(manager, containerId, worldId);
            }
            if (world == null) {
                return null;
            }

            return world;
        }

        @SuppressWarnings("unchecked")
        private static Object findExistingWaypointWorldByDimension(Object manager, ResourceKey<Level> dimension) throws Exception {
            if (manager == null || dimension == null) {
                return null;
            }

            Object waypointMapObject = getWaypointMap.invoke(manager);
            if (!(waypointMapObject instanceof Map<?, ?> waypointMap) || waypointMap.isEmpty()) {
                return null;
            }

            for (Object container : waypointMap.values()) {
                if (container == null) {
                    continue;
                }

                Object worldsObject = containerGetAllWorlds.invoke(container);
                if (!(worldsObject instanceof Iterable<?> worlds)) {
                    continue;
                }

                for (Object world : worlds) {
                    if (world == null) {
                        continue;
                    }

                    Object worldDim = waypointWorldGetDimId.invoke(world);
                    if (Objects.equals(worldDim, dimension)) {
                        return world;
                    }
                }
            }

            return null;
        }

        private static Object resolveWaypointSet(Object manager, ResourceKey<Level> dimension) throws Exception {
            Object world = resolveWaypointWorld(manager, dimension);
            if (world == null) {
                return null;
            }

            return getCurrentSet.invoke(world);
        }

        private static Object resolveWaypointSetExisting(Object manager, ResourceKey<Level> dimension) throws Exception {
            Object world = resolveWaypointWorld(manager, dimension, false);
            if (world == null) {
                return null;
            }

            return getCurrentSet.invoke(world);
        }

        private static SyncResult upsertWaypointInSet(Object manager, Object waypointSet, UUID uid, String name, int x, int y, int z,
                                                      ResourceKey<Level> dimension) throws Exception {
            if (waypointSet == null) {
                return SyncResult.DEFERRED;
            }

            Object existingWaypoint = findWaypointByCoordinates(waypointSet, x, y, z);
            List<Object> nearbyYOffsetWaypoints = findWaypointsByXZAndNearbyY(waypointSet, x, y, z);

            if (existingWaypoint != null) {
                String existingName = (String) waypointGetName.invoke(existingWaypoint);
                boolean changed = false;

                if (!Objects.equals(existingName, name)) {
                    waypointSetName.invoke(existingWaypoint, name);
                    waypointSetInitials.invoke(existingWaypoint, initials(name));
                    changed = true;
                }

                for (Object wp : nearbyYOffsetWaypoints) {
                    if (wp == existingWaypoint) {
                        continue;
                    }
                    setRemove.invoke(waypointSet, wp);
                    changed = true;
                }

                if (changed) {
                    requestWaypointUpdate(manager, dimension);
                    return SyncResult.UPDATED;
                }
                return SyncResult.ALREADY_PRESENT;
            }

            if (!nearbyYOffsetWaypoints.isEmpty()) {
                for (Object wp : nearbyYOffsetWaypoints) {
                    setRemove.invoke(waypointSet, wp);
                }
            }

            Object waypoint = waypointCtor.newInstance(x, y, z, name, initials(name), chooseColor(uid, x, y, z));
            setAdd.invoke(waypointSet, waypoint);
            requestWaypointUpdate(manager, dimension);
            return nearbyYOffsetWaypoints.isEmpty() ? SyncResult.ADDED : SyncResult.UPDATED;
        }

        private static SyncResult removeWaypoint(WaystoneSnapshot snapshot, ResourceKey<Level> currentDimension) {
            try {
                ensureInit();

                Object session = getCurrentSession.invoke(null);
                if (session == null) {
                    return SyncResult.DEFERRED;
                }

                Object manager = getWaypointsManager.invoke(session);
                if (manager == null) {
                    return SyncResult.DEFERRED;
                }

                boolean sameDimension = Objects.equals(snapshot.dimension(), currentDimension);
                Object directSet = sameDimension ? getWaypointsSetDirect.invoke(manager) : null;
                Object worldSet = resolveWaypointSetExisting(manager, snapshot.dimension());
                if (!sameDimension && worldSet == null) {
                    LOGGER.info("Waystones-Xaero deferred cross-dimension removal for {}: Xaero world not loaded", snapshot.dimension().location());
                }

                Set<Object> targetSets = Collections.newSetFromMap(new IdentityHashMap<>());
                if (directSet != null) {
                    targetSets.add(directSet);
                }
                if (worldSet != null) {
                    targetSets.add(worldSet);
                }

                boolean removed = false;
                boolean attempted = false;

                for (Object targetSet : targetSets) {
                    attempted = true;
                    removed = removeWaypointInSet(manager, targetSet, snapshot.name(), snapshot.x(), snapshot.y(), snapshot.z(), snapshot.dimension()) || removed;
                }

                if (removed) {
                    return SyncResult.REMOVED;
                }
                return attempted ? SyncResult.ALREADY_PRESENT : SyncResult.DEFERRED;
            } catch (Throwable t) {
                LOGGER.debug("Waystones-Xaero waypoint removal failed", t);
                return SyncResult.ERROR;
            }
        }

        private static SyncResult removeWaypointByCoordinates(int x, int y, int z,
                                                              ResourceKey<Level> dimension,
                                                              ResourceKey<Level> currentDimension) {
            try {
                ensureInit();

                Object session = getCurrentSession.invoke(null);
                if (session == null) {
                    return SyncResult.DEFERRED;
                }

                Object manager = getWaypointsManager.invoke(session);
                if (manager == null) {
                    return SyncResult.DEFERRED;
                }

                boolean sameDimension = Objects.equals(dimension, currentDimension);
                Object directSet = sameDimension ? getWaypointsSetDirect.invoke(manager) : null;
                Object worldSet = resolveWaypointSetExisting(manager, dimension);
                if (!sameDimension && worldSet == null) {
                    LOGGER.info("Waystones-Xaero deferred cross-dimension removal for {}: Xaero world not loaded", dimension.location());
                }

                Set<Object> targetSets = Collections.newSetFromMap(new IdentityHashMap<>());
                if (directSet != null) {
                    targetSets.add(directSet);
                }
                if (worldSet != null) {
                    targetSets.add(worldSet);
                }

                boolean removed = false;
                boolean attempted = false;

                for (Object targetSet : targetSets) {
                    attempted = true;
                    removed = removeWaypointInSetByCoordinates(manager, targetSet, x, y, z, dimension) || removed;
                }

                if (removed) {
                    return SyncResult.REMOVED;
                }
                return attempted ? SyncResult.ALREADY_PRESENT : SyncResult.DEFERRED;
            } catch (Throwable t) {
                LOGGER.debug("Waystones-Xaero coordinate fallback removal failed", t);
                return SyncResult.ERROR;
            }
        }

        private static SyncResult removeWaypointByBestYAtXZ(LocalPlayer player, int x, int expectedY, int z,
                                                            ResourceKey<Level> dimension,
                                                            ResourceKey<Level> currentDimension) {
            try {
                ensureInit();

                Object session = getCurrentSession.invoke(null);
                if (session == null) {
                    return SyncResult.DEFERRED;
                }

                Object manager = getWaypointsManager.invoke(session);
                if (manager == null) {
                    return SyncResult.DEFERRED;
                }

                boolean sameDimension = Objects.equals(dimension, currentDimension);
                Object directSet = sameDimension ? getWaypointsSetDirect.invoke(manager) : null;
                Object worldSet = resolveWaypointSetExisting(manager, dimension);
                if (!sameDimension && worldSet == null) {
                    LOGGER.info("Waystones-Xaero deferred cross-dimension removal for {}: Xaero world not loaded", dimension.location());
                }

                Set<Object> targetSets = Collections.newSetFromMap(new IdentityHashMap<>());
                if (directSet != null) {
                    targetSets.add(directSet);
                }
                if (worldSet != null) {
                    targetSets.add(worldSet);
                }

                boolean removed = false;
                boolean attempted = false;

                for (Object targetSet : targetSets) {
                    attempted = true;
                    removed = removeWaypointInSetByBestYAtXZ(manager, targetSet, player, x, expectedY, z, dimension) || removed;
                }

                if (removed) {
                    return SyncResult.REMOVED;
                }
                return attempted ? SyncResult.ALREADY_PRESENT : SyncResult.DEFERRED;
            } catch (Throwable t) {
                LOGGER.debug("Waystones-Xaero safe XZ fallback removal failed", t);
                return SyncResult.ERROR;
            }
        }

        private static boolean removeWaypointInSet(Object manager, Object waypointSet, String name, int x, int y, int z,
                                                   ResourceKey<Level> dimension) throws Exception {
            if (waypointSet == null) {
                return false;
            }

            Object waypoint = findWaypointByCoordinatesAndName(waypointSet, name, x, y, z);
            if (waypoint == null) {
                return false;
            }

            setRemove.invoke(waypointSet, waypoint);
            requestWaypointUpdate(manager, dimension);
            return true;
        }

        private static boolean removeWaypointInSetByCoordinates(Object manager, Object waypointSet, int x, int y, int z,
                                                                ResourceKey<Level> dimension) throws Exception {
            if (waypointSet == null) {
                return false;
            }

            Object waypoint = findWaypointByCoordinates(waypointSet, x, y, z);
            if (waypoint == null) {
                return false;
            }

            setRemove.invoke(waypointSet, waypoint);
            requestWaypointUpdate(manager, dimension);
            return true;
        }

        private static boolean removeWaypointInSetByBestYAtXZ(Object manager, Object waypointSet, LocalPlayer player,
                                                               int x, int expectedY, int z,
                                                               ResourceKey<Level> dimension) throws Exception {
            if (waypointSet == null) {
                return false;
            }

            Iterable<?> waypoints = (Iterable<?>) setGetWaypoints.invoke(waypointSet);
            if (waypoints == null) {
                return false;
            }

            int offset = WaystonesXaeroCompatConfig.getWaypointYOffset();
            Object bestCandidate = null;
            int bestDelta = Integer.MAX_VALUE;

            for (Object wp : waypoints) {
                int wx = (int) waypointGetX.invoke(wp);
                int wy = (int) waypointGetY.invoke(wp);
                int wz = (int) waypointGetZ.invoke(wp);
                if (wx != x || wz != z) {
                    continue;
                }

                // Safety: only consider stale entries whose inferred source waystone block is no longer present.
                int inferredWaystoneY = wy - offset;
                if (isLikelyWaystoneBlockPresent(player, x, inferredWaystoneY, z)) {
                    continue;
                }

                int delta = Math.abs(wy - expectedY);
                if (bestCandidate == null || delta < bestDelta) {
                    bestCandidate = wp;
                    bestDelta = delta;
                }
            }

            if (bestCandidate == null) {
                return false;
            }

            setRemove.invoke(waypointSet, bestCandidate);
            requestWaypointUpdate(manager, dimension);
            return true;
        }

        private static Object findWaypointByCoordinatesAndName(Object waypointSet, String name, int x, int y, int z) throws Exception {
            Iterable<?> waypoints = (Iterable<?>) setGetWaypoints.invoke(waypointSet);
            if (waypoints == null) {
                return null;
            }
            for (Object wp : waypoints) {
                int wx = (int) waypointGetX.invoke(wp);
                int wy = (int) waypointGetY.invoke(wp);
                int wz = (int) waypointGetZ.invoke(wp);
                String wn = (String) waypointGetName.invoke(wp);
                if (wx == x && wy == y && wz == z && Objects.equals(wn, name)) {
                    return wp;
                }
            }
            return null;
        }

        private static int chooseColor(UUID uid, int x, int y, int z) {
            // Prefer UID-only seed so a given waystone keeps a stable color across reloads and renames.
            int seed = uid != null ? uid.hashCode() : Objects.hash(x, y, z);
            return Math.floorMod(seed, 16);
        }

        private static Object findWaypointByCoordinates(Object waypointSet, int x, int y, int z) throws Exception {
            Iterable<?> waypoints = (Iterable<?>) setGetWaypoints.invoke(waypointSet);
            if (waypoints == null) {
                return null;
            }
            for (Object wp : waypoints) {
                int wx = (int) waypointGetX.invoke(wp);
                int wy = (int) waypointGetY.invoke(wp);
                int wz = (int) waypointGetZ.invoke(wp);
                if (wx == x && wy == y && wz == z) {
                    return wp;
                }
            }
            return null;
        }

        private static List<Object> findWaypointsByXZAndNearbyY(Object waypointSet, int x, int y, int z) throws Exception {
            List<Object> matches = new ArrayList<>();
            Iterable<?> waypoints = (Iterable<?>) setGetWaypoints.invoke(waypointSet);
            if (waypoints == null) {
                return matches;
            }
            for (Object wp : waypoints) {
                int wx = (int) waypointGetX.invoke(wp);
                int wy = (int) waypointGetY.invoke(wp);
                int wz = (int) waypointGetZ.invoke(wp);
                if (wx == x && wz == z && Math.abs(wy - y) <= 1) {
                    matches.add(wp);
                }
            }
            return matches;
        }
    }

    private void warnMissingOnce(Throwable t) {
        if (warnedMissingMod) {
            return;
        }
        warnedMissingMod = true;
        LOGGER.warn("Waystones or Xaero classes missing, sync disabled for current session", t);
    }

    private void warnXaeroNotReadyOnce() {
        if (warnedXaeroNotReady) {
            return;
        }
        warnedXaeroNotReady = true;
        LOGGER.info("Xaero waypoint data not ready yet; will retry Waystones sync automatically.");
    }

    private void warnXaeroReflectionOnce() {
        if (warnedXaeroReflection) {
            return;
        }
        warnedXaeroReflection = true;
        LOGGER.warn("Waystones-Xaero sync hit a Xaero reflection error; enable debug logs for stack traces.");
    }

    private void warnUnexpectedSyncErrorOnce(Throwable t) {
        if (warnedUnexpectedSyncError) {
            return;
        }
        warnedUnexpectedSyncError = true;
        LOGGER.warn("Waystones-Xaero sync tick failed with an unexpected error", t);
    }
}
