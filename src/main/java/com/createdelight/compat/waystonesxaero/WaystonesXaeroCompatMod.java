package com.createdelight.compat.waystonesxaero;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;

@Mod(WaystonesXaeroCompatMod.MOD_ID)
public class WaystonesXaeroCompatMod {
    public static final String MOD_ID = "waystones_xaero_compat";

    public WaystonesXaeroCompatMod() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, WaystonesXaeroCompatConfig.CLIENT_SPEC);

        if (FMLEnvironment.dist == Dist.CLIENT) {
            MinecraftForge.EVENT_BUS.register(new WaystoneWaypointClientSync());
        }
    }
}
