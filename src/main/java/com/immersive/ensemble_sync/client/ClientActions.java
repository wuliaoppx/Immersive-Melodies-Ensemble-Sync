package com.immersive.ensemble_sync.client;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * 客户端主线程入口：纯客户端合奏操作。
 * {@code follow(PlayerMusicState)} 直接接受已解析状态，避免二次全量扫描与重复竞态提示。
 */
public final class ClientActions {
    private ClientActions() {
    }

    /**
     * 跟随指定的玩家或生物。返回值表示本地跟随是否已启动。
     */
    public static boolean follow(int entityId) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return false;
        }

        PlayerMusicState target = null;
        for (ClientStateCache.Entry entry : ClientStateCache.snapshot()) {
            if (entry.state().entityId() == entityId) {
                target = entry.state();
                break;
            }
        }
        if (target == null) {
            message(mc, "message.immersive_melodies_ensemble_sync.follow.no_target", true);
            return false;
        }
        return follow(target);
    }

    /** 直接按已解析状态跟随，供 followNearest 避免二次全量快照。 */
    public static boolean follow(PlayerMusicState target) {
        if (target == null) {
            return false;
        }
        return ClientFollower.start(target, ClientConfig.SYNC_TRACKS.get());
    }

    /**
     * 跟随最近的正在演奏者；没有正在演奏者时退而跟随最近的有效玩家或生物。
     */
    public static boolean followNearest() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return false;
        }

        List<ClientStateCache.Entry> entries = ClientStateCache.snapshot();
        if (entries.isEmpty()) {
            message(mc, "message.immersive_melodies_ensemble_sync.follow.no_target", true);
            return false;
        }

        ClientStateCache.Entry chosen = entries.get(0);
        for (ClientStateCache.Entry entry : entries) {
            if (entry.state().playing()) {
                chosen = entry;
                break;
            }
        }
        return follow(chosen.state());
    }

    public static void message(Minecraft mc, String translationKey, boolean error, Object... args) {
        if (mc.player == null) {
            return;
        }
        Component message = Component.translatable(translationKey, args);
        EnsembleHud.follow(mc, message.getString(), error);
    }
}
