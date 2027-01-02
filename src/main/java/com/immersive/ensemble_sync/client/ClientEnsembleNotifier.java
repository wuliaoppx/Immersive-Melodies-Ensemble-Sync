package com.immersive.ensemble_sync.client;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ClientEnsembleNotifier {
    /** 合奏组成员变化需连续保持的刻数（0.5 秒），短于该时长的抖动不提交通知。 */
    private static final int MEMBERSHIP_STABLE_TICKS = 10;
    /** 待确认集合的最长等待刻数；成员持续小幅变化时到点强制提交一次最新集合，避免无限期不通知。 */
    private static final int PENDING_MAX_WAIT_TICKS = 60;

    private static Object lastLevel;
    private static Map<ResourceLocation, Set<Integer>> previousGroups = new HashMap<>();
    private static Map<Integer, String> previousNames = new HashMap<>();
    private static Map<ResourceLocation, String> previousMelodyNames = new HashMap<>();

    /** 待确认的成员集合及其已保持的刻数，稳定后才与 previousGroups 比较并提交。 */
    private static Map<ResourceLocation, Set<Integer>> pendingGroups = new HashMap<>();
    private static int pendingStableTicks;
    private static int pendingWaitTicks;

    private ClientEnsembleNotifier() {
    }

    public static void tick(Minecraft mc, List<ClientStateCache.EntityState> states) {
        if (mc.level == null || mc.player == null) {
            reset();
            return;
        }
        if (mc.level != lastLevel) {
            lastLevel = mc.level;
            previousGroups = new HashMap<>();
            previousNames = new HashMap<>();
            previousMelodyNames = new HashMap<>();
            pendingGroups = new HashMap<>();
            pendingStableTicks = 0;
            pendingWaitTicks = 0;
        }

        int self = mc.player.getId();
        Map<ResourceLocation, Set<Integer>> currentGroups = new HashMap<>();
        Map<Integer, String> currentNames = new HashMap<>();
        Map<ResourceLocation, String> currentMelodyNames = new HashMap<>();

        for (ClientStateCache.EntityState entry : states) {
            PlayerMusicState state = entry.state();
            currentNames.put(state.entityId(), state.name());
            currentMelodyNames.putIfAbsent(state.melody(), state.melodyName());
            if (state.playing() && state.inEnsemble()) {
                currentGroups.computeIfAbsent(state.melody(), key -> new HashSet<>()).add(state.entityId());
            }
        }

        // 成员稳定窗口：集合发生变化时重新计时，持续 MEMBERSHIP_STABLE_TICKS 刻一致后才提交通知；
        // 观察到变化的那一刻记 1，第十一刻采样才提交；持续变化到上限时强制提交最新集合。
        if (!currentGroups.equals(pendingGroups)) {
            pendingGroups = currentGroups;
            pendingStableTicks = 0;
            pendingWaitTicks++;
        } else {
            pendingStableTicks++;
            pendingWaitTicks++;
        }
        boolean stableEnough = pendingStableTicks >= MEMBERSHIP_STABLE_TICKS;
        boolean forced = pendingWaitTicks >= PENDING_MAX_WAIT_TICKS;
        if (!stableEnough && !forced) {
            return;
        }
        // 已提交集合与当前集合相同则只刷新名称快照，不重做排序与 diff
        if (currentGroups.equals(previousGroups) && !forced) {
            previousNames = currentNames;
            previousMelodyNames = currentMelodyNames;
            pendingStableTicks = 0;
            pendingWaitTicks = 0;
            return;
        }

        Set<ResourceLocation> melodies = new HashSet<>(previousGroups.keySet());
        melodies.addAll(currentGroups.keySet());
        List<ResourceLocation> sortedMelodies = new ArrayList<>(melodies);
        sortedMelodies.sort(Comparator.comparing(ResourceLocation::toString));

        for (ResourceLocation melody : sortedMelodies) {
            Set<Integer> previous = previousGroups.getOrDefault(melody, Set.of());
            Set<Integer> current = currentGroups.getOrDefault(melody, Set.of());
            if (previous.equals(current) || !ClientConfig.ENSEMBLE_CHAT_NOTIFICATIONS.get()) continue;
            boolean involved = current.contains(self) || previous.contains(self);
            String change;
            if (current.isEmpty()) {
                change = text("ended");
            } else if (previous.isEmpty()) {
                change = text("started", current.size());
            } else {
                List<Integer> joined = current.stream().filter(id -> !previous.contains(id)).toList();
                List<Integer> left = previous.stream().filter(id -> !current.contains(id)).toList();
                if (joined.contains(self) || left.contains(self)) {
                    change = text(joined.contains(self) ? "joined" : "left", text("you"), current.size());
                } else if (joined.size() + left.size() == 1) {
                    String name = joined.isEmpty() ? previousNames.get(left.getFirst()) : currentNames.get(joined.getFirst());
                    change = text(joined.isEmpty() ? "left" : "joined",
                            ClientStateCache.displayText(name, "performer"), current.size());
                } else {
                    change = text("changed", joined.size(), left.size(), current.size());
                }
            }
            String name = currentMelodyNames.getOrDefault(melody, previousMelodyNames.get(melody));
            EnsembleHud.ensemble(mc, change, melody, name, involved);
        }

        // 提交时保存防御性副本，后续原地修改不会污染已提交状态
        previousGroups = deepCopyGroups(currentGroups);
        previousNames = new HashMap<>(currentNames);
        previousMelodyNames = new HashMap<>(currentMelodyNames);
        pendingStableTicks = 0;
        pendingWaitTicks = 0;
    }

    private static Map<ResourceLocation, Set<Integer>> deepCopyGroups(Map<ResourceLocation, Set<Integer>> groups) {
        Map<ResourceLocation, Set<Integer>> copy = new HashMap<>();
        for (Map.Entry<ResourceLocation, Set<Integer>> entry : groups.entrySet()) {
            copy.put(entry.getKey(), new HashSet<>(entry.getValue()));
        }
        return copy;
    }

    private static void reset() {
        if (lastLevel != null) {
            lastLevel = null;
            previousGroups = new HashMap<>();
            previousNames = new HashMap<>();
            previousMelodyNames = new HashMap<>();
            pendingGroups = new HashMap<>();
            pendingStableTicks = 0;
            pendingWaitTicks = 0;
        }
    }

    private static String text(String key, Object... args) {
        return Component.translatable("hud.immersive_melodies_ensemble_sync." + key, args).getString();
    }
}
