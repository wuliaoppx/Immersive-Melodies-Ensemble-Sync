package com.immersive.ensemble_sync.client;

import com.immersive.ensemble_sync.EnsembleSync;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;

import java.util.List;

/**
 * 客户端游戏总线事件：驱动纯客户端跟随的每刻更新。
 * 本模组不注册任何快捷键，所有交互都在原版乐器选曲界面的合奏侧栏中完成。
 */
@EventBusSubscriber(modid = EnsembleSync.MODID, value = Dist.CLIENT)
public final class ClientGameEvents {
    private ClientGameEvents() {
    }

    @SubscribeEvent
    public static void onRenderGui(RenderGuiEvent.Post event) {
        EnsembleHud.render(Minecraft.getInstance(), event.getGuiGraphics());
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        // 先应用原版 autoSynchronize 覆盖，保证随后计算的实体状态与当前配置语义一致
        ClientEnsembleAligner.applyAutoSyncOverride();
        EnsembleHud.tick(mc);
        ClientFollower.tick(mc);
        // 每刻只扫描一次实体状态，供对齐与通知共享，避免重复遍历全部实体
        List<ClientStateCache.EntityState> states = ClientStateCache.effectiveStatesIncludingSelf();
        ClientEnsembleAligner.tick(mc, states);
        ClientEnsembleNotifier.tick(mc, states);
    }
}
