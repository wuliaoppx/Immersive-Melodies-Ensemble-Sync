package com.immersive.ensemble_sync.client;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * 仅客户端使用的配置。
 */
public final class ClientConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.IntValue SYNC_RANGE = BUILDER
            .comment("Maximum distance (in blocks) for viewing and following nearby players and mobs.")
            .defineInRange("syncRange", 48, 8, 256);

    public static final ModConfigSpec.BooleanValue SYNC_TRACKS = BUILDER
            .comment("Whether to sync the target's enabled tracks when following another player or mob. "
                    + "This changes and persists your saved track settings for that melody.")
            .define("syncTracks", true);

    public static final ModConfigSpec.BooleanValue FORCE_DISABLE_AUTO_SYNC = BUILDER
            .comment("Whether to force-disable vanilla autoSynchronize (latest starter wins) and use this mod's "
                    + "same-melody earliest-starter alignment. When disabled, this mod stops interfering and "
                    + "vanilla autoSynchronize applies.")
            .define("forceDisableAutoSync", true);

    public static final ModConfigSpec.BooleanValue ENSEMBLE_CHAT_NOTIFICATIONS = BUILDER
            .comment("Whether to announce ensemble start, end, and members joining or leaving above the hotbar. "
                    + "When disabled, ensembles are still tracked silently and changes made while disabled are not replayed when re-enabled.")
            .define("ensembleChatNotifications", true);

    public static final ModConfigSpec SPEC = BUILDER.build();

    private ClientConfig() {
    }
}
