package com.createdelight.compat.waystonesxaero;

import net.minecraftforge.common.ForgeConfigSpec;

public final class WaystonesXaeroCompatConfig {
    public static final ForgeConfigSpec CLIENT_SPEC;

    private static final ForgeConfigSpec.IntValue WAYPOINT_Y_OFFSET;
    private static final ForgeConfigSpec.IntValue FULL_SAVE_COOLDOWN_SECONDS;
    private static final ForgeConfigSpec.BooleanValue FULL_SAVE_ONLY_ON_DIM_SWITCH_AND_LOGOUT;
    private static final ForgeConfigSpec.IntValue CRASH_PROTECTION_AUTO_FLUSH_SECONDS;
    private static final ForgeConfigSpec.BooleanValue AUTO_DELETION_ENABLED;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        builder.translation("config.waystones_xaero_compat.category.sync").push("sync");

        WAYPOINT_Y_OFFSET = builder
            .translation("config.waystones_xaero_compat.sync.waypoint_y_offset")
                .comment("Vertical offset applied to generated Xaero waypoints.")
                .defineInRange("waypointYOffset", 2, -128, 320);

        FULL_SAVE_COOLDOWN_SECONDS = builder
            .translation("config.waystones_xaero_compat.sync.full_save_cooldown_seconds")
            .comment("Minimum seconds between full Xaero saveAllWorlds flushes during normal sync.")
            .defineInRange("fullSaveCooldownSeconds", 15, 1, 300);

        FULL_SAVE_ONLY_ON_DIM_SWITCH_AND_LOGOUT = builder
            .translation("config.waystones_xaero_compat.sync.full_save_only_on_dimension_switch_and_logout")
            .comment("If true, full saveAllWorlds runs only when switching dimensions or leaving the world.")
            .define("fullSaveOnlyOnDimensionSwitchAndLogout", true);

        CRASH_PROTECTION_AUTO_FLUSH_SECONDS = builder
            .translation("config.waystones_xaero_compat.sync.crash_protection_auto_flush_seconds")
            .comment("Crash-protection autosave interval in seconds. 0 disables periodic forced saveAllWorlds.")
            .defineInRange("crashProtectionAutoFlushSeconds", 0, 0, 300);

        AUTO_DELETION_ENABLED = builder
            .translation("config.waystones_xaero_compat.sync.auto_deletion_enabled")
            .comment("If true, remove Xaero waypoints after player break events confirm the linked waystone was destroyed.")
            .define("autoDeletionEnabled", true);

        builder.pop();

        CLIENT_SPEC = builder.build();
    }

    private WaystonesXaeroCompatConfig() {
    }

    public static int getWaypointYOffset() {
        return WAYPOINT_Y_OFFSET.get();
    }

    public static long getFullSaveCooldownMillis() {
        return 1000L * FULL_SAVE_COOLDOWN_SECONDS.get();
    }

    public static boolean isFullSaveOnlyOnDimensionSwitchAndLogout() {
        return FULL_SAVE_ONLY_ON_DIM_SWITCH_AND_LOGOUT.get();
    }

    public static long getCrashProtectionAutoFlushIntervalMillis() {
        return 1000L * CRASH_PROTECTION_AUTO_FLUSH_SECONDS.get();
    }

    public static boolean isAutoDeletionEnabled() {
        return AUTO_DELETION_ENABLED.get();
    }
}
