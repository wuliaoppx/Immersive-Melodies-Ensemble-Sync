package com.immersive.ensemble_sync.client;

import immersive_melodies.Config;
import immersive_melodies.client.MelodyProgress;
import immersive_melodies.client.MelodyProgressManager;
import immersive_melodies.item.InstrumentItem;
import immersive_melodies.resources.ClientMelodyManager;
import com.mojang.logging.LogUtils;
import immersive_melodies.resources.Melody;
import immersive_melodies.resources.MelodyDescriptor;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 纯客户端状态扫描与展示辅助：
 * 直接读取客户端已加载的玩家与生物实体手持物品组件，并按曲目对演奏中的实体进行合奏分组。
 * 开启 {@code forceDisableAutoSync} 时，把同曲目合奏组的有效起始刻统一为组内最早开始者的
 * 起始刻（与实际本地对齐逻辑一致）；关闭时本模组不干预对齐，改为读取原版同步后的实际
 * 本地播放状态，使界面显示与原版 autoSynchronize 的行为一致。
 *
 * 逐实体扫描当前客户端已加载的实体；每刻的合奏对齐与通知共享同一次 {@link #effectiveStatesIncludingSelf()} 结果。
 */
public final class ClientStateCache {
    /** 原版 MelodyProgress#getStartTime 为包级可见，通过反射读取同步后的有效起始刻。 */
    private static final Method PROGRESS_GET_START_TIME = findProgressGetStartTime();
    /** 原版 MelodyProgressManager#progress，用于在 autoSynchronize 被关闭时补做已移除实体的清理。 */
    private static final Field PROGRESS_MAP = findProgressMap();
    private static final Field CLIENT_MELODIES = findClientMelodies();
    /** 候选基准需连续保持该游戏刻数后才接管；仅每刻主扫描推进，界面快照不推进。 */
    private static final int LEADER_CACHE_TICKS = 5;
    private static final Map<ResourceLocation, Long> LEADER_STARTS = new HashMap<>();
    /** 待接管候选的起始刻；候选变化时重置计数，避免轮换候选累计误接管。 */
    private static final Map<ResourceLocation, Long> LEADER_CANDIDATES = new HashMap<>();
    private static final Map<ResourceLocation, Integer> LEADER_STABLE_TICKS = new HashMap<>();
    private static final Pattern UUID_TEXT = Pattern.compile("(?i)[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}");
    private static boolean reflectionFailureLogged;
    private static int lastSyncedRange;

    private ClientStateCache() {
    }

    private static Method findProgressGetStartTime() {
        try {
            Method method = MelodyProgress.class.getDeclaredMethod("getStartTime");
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException | RuntimeException error) {
            logReflectionFailureOnce("MelodyProgress#getStartTime", error);
            return null;
        }
    }

    private static Field findProgressMap() {
        try {
            Field field = MelodyProgressManager.class.getDeclaredField("progress");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException error) {
            logReflectionFailureOnce("MelodyProgressManager#progress", error);
            return null;
        }
    }

    private static Field findClientMelodies() {
        try {
            Field field = ClientMelodyManager.class.getDeclaredField("melodies");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException error) {
            logReflectionFailureOnce("ClientMelodyManager#melodies", error);
            return null;
        }
    }

    /** 反射失败只记录第一次，避免刷屏；功能仍按回退路径继续。 */
    private static synchronized void logReflectionFailureOnce(String member, Throwable error) {
        if (!reflectionFailureLogged) {
            reflectionFailureLogged = true;
            LogUtils.getLogger().warn("Ensemble Sync: reflection to {} failed: {}", member, error.getClass().getSimpleName());
        }
    }

    /**
     * 返回客户端已加载曲目的音轨数量，曲目尚未加载或反射失败时返回 -1。
     * 直接读取已加载映射，不调用 {@code ClientMelodyManager.getMelody}，避免额外发送 MelodyRequest 网络包。
     */
    public static int loadedMelodyTrackCount(ResourceLocation melody) {
        Melody loaded = loadedMelody(melody);
        return loaded == null || loaded.getTracks() == null ? -1 : loaded.getTracks().size();
    }

    private static Melody loadedMelody(ResourceLocation melody) {
        if (CLIENT_MELODIES == null) return null;
        try {
            if (CLIENT_MELODIES.get(null) instanceof Map<?, ?> map && map.get(melody) instanceof Melody loaded) {
                return loaded;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            logReflectionFailureOnce("ClientMelodyManager#melodies#get", error);
        }
        return null;
    }

    /**
     * 清理 MelodyProgressManager 中已移除或不属于当前客户端世界的进度条目。
     * 原版清理逻辑写在 {@code MelodyProgressManager#sync} 中，而该方法在 autoSynchronize 关闭时会直接返回，
     * 导致本模组（以及手动关闭原版同步的玩家）创建的进度条目永远不会被回收。
     */
    public static void purgeStaleProgress(ClientLevel level) {
        if (PROGRESS_MAP == null || level == null) {
            return;
        }
        try {
            Object raw = PROGRESS_MAP.get(MelodyProgressManager.INSTANCE);
            if (!(raw instanceof Map<?, ?> map)) {
                return;
            }
            // 上游 0.8.6 的映射键已核对为 Entity 且可修改；先收集确凿失效的键再逐个移除，
            // 绝不因类型变化误删全部条目。清理条件与上游 sync 一致：实体已移除，或不在当前世界。
            // 若键不是 Entity 且映射内不存在任何 Entity 键（上游键类型漂移），整体跳过并只记录一次，
            // 让“无变化”可观察，而不是悄悄失效或误删。
            List<Object> stale = new ArrayList<>();
            boolean sawEntityKey = false;
            for (Object key : map.keySet()) {
                if (key instanceof Entity entity) {
                    sawEntityKey = true;
                    if (entity.isRemoved() || entity.level() != level) {
                        stale.add(key);
                    }
                }
            }
            if (!sawEntityKey && !map.isEmpty()) {
                logReflectionFailureOnce("MelodyProgressManager#progress(key type)", new IllegalStateException("unexpected key type"));
                return;
            }
            for (Object key : stale) {
                map.remove(key);
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            logReflectionFailureOnce("MelodyProgressManager#progress(remove)", error);
        }
    }

    /**
     * 扫描附近玩家与生物（不含自己）并返回按距离排序的列表。
     */
    public static List<Entry> snapshot() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        LocalPlayer self = mc.player;
        if (level == null || self == null) {
            return List.of();
        }

        List<Entry> entries = new ArrayList<>();
        // 界面快照不推进粘性候选计数（advanceLeader=false）：候选稳定性只按游戏刻计
        for (EntityState entityState : effectiveStatesIncludingSelf(level, self, false)) {
            PlayerMusicState state = entityState.state();
            if (state.entityId() == self.getId()) {
                continue;
            }
            Entity entity = entityState.entity();
            double distance = entity == null ? Double.POSITIVE_INFINITY : Math.sqrt(self.distanceToSqr(entity));
            entries.add(new Entry(state, entity, distance));
        }
        entries.sort(Comparator.comparingDouble(Entry::distance).thenComparingInt(e -> e.state().entityId()));
        return entries;
    }

    /**
     * 返回范围内所有玩家与生物（包含自己）的有效演奏状态，用于 UI 展示和本地合奏对齐。
     * 同曲目且正在演奏的实体视为一个合奏组，取组内最早 START_TIME（并列取最小实体 ID）作为对齐起始刻。
     */
    public static List<EntityState> effectiveStatesIncludingSelf() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        LocalPlayer self = mc.player;
        if (level == null || self == null) {
            return List.of();
        }
        // 每刻主扫描推进候选计数（advanceLeader=true）；仅此入口按刻推进
        return effectiveStatesIncludingSelf(level, self, true);
    }

    private static List<EntityState> effectiveStatesIncludingSelf(ClientLevel level, LocalPlayer self,
                                                                    boolean advanceLeader) {
        int rangeValue = ClientConfig.SYNC_RANGE.get();
        invalidateLeaderCacheForRange(rangeValue);
        double range = rangeValue;
        double rangeSq = range * range;
        boolean alignToEarliest = ClientConfig.FORCE_DISABLE_AUTO_SYNC.get();
        Minecraft mc = Minecraft.getInstance();

        List<EntityState> states = new ArrayList<>();
        // 与原版 sync 一致：玩家与手持乐器的生物都参与合奏（entitiesForRendering 覆盖客户端追踪的全部实体）
        for (Entity entity : level.entitiesForRendering()) {
            if (!(entity instanceof LivingEntity living)) {
                continue;
            }
            if (self.distanceToSqr(living) > rangeSq) {
                continue;
            }
            // 关闭强制关闭原版 autoSynchronize 时，按原版同步后的本地进度展示，避免界面与实际听到的播放不符
            PlayerMusicState state = effectiveStateOf(mc, living, alignToEarliest);
            if (state == null) {
                continue;
            }
            states.add(new EntityState(state, living));
        }

        Map<ResourceLocation, List<EntityState>> playingGroups = new HashMap<>();
        for (EntityState entry : states) {
            if (entry.state().playing()) {
                playingGroups.computeIfAbsent(entry.state().melody(), key -> new ArrayList<>()).add(entry);
            }
        }

        // 对齐基准（最早开始者）只从相机可听距离内的实体中选取，避免被根本听不到的远距离实体带偏本地时间线；
        // 合奏组的成员数量仍统计 syncRange 内全部可见实体，供侧栏与通知使用。
        Entity camera = mc.getCameraEntity();
        int maxAudibleDistance = Config.getInstance().maxAudibleDistance;
        // 粘性基准：组内最早开始者跨越可听阈值或相机切换时，保留旧基准直到该组解散，
        // 避免所有人时间线因边界抖动而跳变；组消失后下次重出现再重新选取。
        Map<ResourceLocation, GroupAlignment> alignments = new HashMap<>();
        LEADER_STARTS.keySet().retainAll(playingGroups.keySet());
        LEADER_CANDIDATES.keySet().retainAll(playingGroups.keySet());
        LEADER_STABLE_TICKS.keySet().retainAll(playingGroups.keySet());
        for (Map.Entry<ResourceLocation, List<EntityState>> entry : playingGroups.entrySet()) {
            List<EntityState> audibleMembers = new ArrayList<>();
            for (EntityState member : entry.getValue()) {
                if (camera != null && member.entity() != null
                        && camera.distanceTo(member.entity()) < maxAudibleDistance) {
                    audibleMembers.add(member);
                }
            }
            long freshLeader = audibleMembers.isEmpty() ? Long.MAX_VALUE : earliestStartTime(audibleMembers);
            Long sticky = LEADER_STARTS.get(entry.getKey());
            long leader = (sticky != null && freshLeader != Long.MAX_VALUE) ? sticky : freshLeader;
            if (freshLeader != Long.MAX_VALUE && sticky != null && leader != freshLeader) {
                // 候选身份变化时重置计数：只有同一候选连续保持满 LEADER_CACHE_TICKS 刻才接管，
                // 轮换候选（成员在阈值边缘来回）不得累计计数误触发接管。
                // 界面快照（advanceLeader=false）只读不推进：不改候选、不计数、不接管。
                if (advanceLeader) {
                    Long candidate = LEADER_CANDIDATES.get(entry.getKey());
                    int ticks = (candidate != null && candidate == freshLeader)
                            ? LEADER_STABLE_TICKS.getOrDefault(entry.getKey(), 0) + 1 : 1;
                    LEADER_CANDIDATES.put(entry.getKey(), freshLeader);
                    if (ticks >= LEADER_CACHE_TICKS) {
                        leader = freshLeader;
                        LEADER_CANDIDATES.remove(entry.getKey());
                        LEADER_STABLE_TICKS.remove(entry.getKey());
                    } else {
                        LEADER_STABLE_TICKS.put(entry.getKey(), ticks);
                    }
                }
            } else {
                // 无候选竞争（无粘性基准或候选与基准相同）：清掉残留候选计数
                LEADER_CANDIDATES.remove(entry.getKey());
                LEADER_STABLE_TICKS.remove(entry.getKey());
                if (sticky == null && freshLeader != Long.MAX_VALUE) {
                    leader = freshLeader;
                }
            }
            if (leader != Long.MAX_VALUE) {
                LEADER_STARTS.put(entry.getKey(), leader);
            }
            alignments.put(entry.getKey(), new GroupAlignment(leader, entry.getValue().size()));
        }

        List<EntityState> result = new ArrayList<>(states.size());
        for (EntityState entry : states) {
            PlayerMusicState state = entry.state();
            if (state.playing()) {
                GroupAlignment alignment = alignments.get(state.melody());
                if (alignment != null) {
                    boolean useLeader = alignToEarliest && alignment.leaderStart() != Long.MAX_VALUE;
                    state = new PlayerMusicState(
                            state.entityId(),
                            state.name(),
                            state.instrument(),
                            state.melody(),
                            state.melodyName(),
                            state.playing(),
                            state.paused(),
                            state.hasStartTime(),
                            useLeader ? alignment.leaderStart() : state.startTime(),
                            alignment.count() >= 2,
                            alignment.count()
                    );
                }
            }
            result.add(new EntityState(state, entry.entity()));
        }
        return result;
    }

    /**
     * 返回单个实体按当前配置计算后的有效演奏状态（含原版 autoSynchronize 覆盖结果）。
     * 供跟随逻辑实时检查目标曲目与播放/暂停状态，避免直接读取物品组件与原版覆盖结果不一致。
     * 注意：与全量扫描不同，这里不套用合奏组最早开始刻，也不做合奏分组；
     * 返回的 startTime 是单实体本地有效时刻，调用方禁止把它当作合奏对齐时刻使用。
     */
    public static PlayerMusicState effectiveStateOf(LivingEntity entity) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || entity == null || entity.isRemoved()
                || entity.level() != mc.level) {
            return null;
        }
        return effectiveStateOf(mc, entity, ClientConfig.FORCE_DISABLE_AUTO_SYNC.get());
    }

    private static PlayerMusicState effectiveStateOf(Minecraft mc, LivingEntity entity, boolean alignToEarliest) {
        PlayerMusicState state = buildLocalState(entity);
        if (state == null) {
            return null;
        }
        if (!alignToEarliest && state.playing()) {
            state = applyActualProgress(mc, entity, state);
        }
        return state;
    }

    /** 读取原进度映射中已有的条目，不新建（getProgress 带 computeIfAbsent 副作用，此处必须避免）。 */
    private static MelodyProgress existingProgress(Entity entity) {
        if (PROGRESS_MAP == null) {
            return null;
        }
        try {
            Object raw = PROGRESS_MAP.get(MelodyProgressManager.INSTANCE);
            if (raw instanceof Map<?, ?> map) {
                Object value = map.get(entity);
                return value instanceof MelodyProgress progress ? progress : null;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            logReflectionFailureOnce("MelodyProgressManager#progress(get)", error);
        }
        return null;
    }

    /** 当前正在演奏的曲目；已有进度时返回其有效播放曲目，否则回退到物品组件。供音频过滤取数用。 */
    public static ResourceLocation effectiveMelodyOf(Entity entity) {
        if (entity == null) {
            return null;
        }
        MelodyProgress progress = existingProgress(entity);
        if (progress != null) {
            ResourceLocation melody = progress.getCurrentlyPlaying();
            if (melody != null && !melody.getPath().isEmpty()) {
                return melody;
            }
        }
        if (entity instanceof LivingEntity living) {
            ItemStack stack = findMelodyInstrument(living);
            return stack == null ? null : stack.get(InstrumentItem.MELODY);
        }
        return null;
    }

    /**
     * 读取原版 MelodyProgressManager 中该实体当前实际生效的曲目与起始刻。
     * 原版 autoSynchronize 会用附近更晚开始者的曲目和起始刻覆盖本地进度，这里镜像同样的结果。
     * 只读已有条目：条目缺失时回退本地状态，不为一个仅查看状态的实体新建进度。
     */
    private static PlayerMusicState applyActualProgress(Minecraft mc, Entity entity, PlayerMusicState state) {
        Entity camera = mc.getCameraEntity();
        if (camera == null || camera.distanceTo(entity) >= Config.getInstance().maxAudibleDistance) {
            return state;
        }
        MelodyProgress progress = existingProgress(entity);
        if (progress == null) {
            return state;
        }
        ResourceLocation effectiveMelody = progress.getCurrentlyPlaying();
        if (effectiveMelody == null || effectiveMelody.getPath().isEmpty()) {
            return state;
        }
        Long effectiveStart = readProgressStartTime(progress);
        if (effectiveStart == null) {
            return state;
        }
        if (effectiveMelody.equals(state.melody()) && effectiveStart == state.startTime()) {
            return state;
        }
        return new PlayerMusicState(
                state.entityId(),
                state.name(),
                state.instrument(),
                effectiveMelody,
                melodyDisplayName(effectiveMelody),
                state.playing(),
                state.paused(),
                state.hasStartTime(),
                effectiveStart,
                state.inEnsemble(),
                state.ensembleSize()
        );
    }

    private static Long readProgressStartTime(MelodyProgress progress) {
        if (PROGRESS_GET_START_TIME == null) {
            return null;
        }
        try {
            Object value = PROGRESS_GET_START_TIME.invoke(progress);
            return value instanceof Long startTime ? startTime : null;
        } catch (ReflectiveOperationException | RuntimeException error) {
            logReflectionFailureOnce("MelodyProgress#getStartTime(invoke)", error);
            return null;
        }
    }

    /**
     * 从（玩家或生物）手持物品的组件构造原始演奏状态。
     */
    public static PlayerMusicState buildLocalState(LivingEntity entity) {
        ItemStack stack = findMelodyInstrument(entity);
        if (stack == null) {
            return null;
        }
        InstrumentItem instrument = (InstrumentItem) stack.getItem();
        ResourceLocation melody = stack.get(InstrumentItem.MELODY);
        if (melody == null) {
            return null;
        }
        Long startTime = stack.get(InstrumentItem.START_TIME);
        boolean paused = instrument.isPaused(stack);
        boolean playing = instrument.isPlaying(stack) && startTime != null;
        ResourceLocation instrumentId = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return new PlayerMusicState(
                entity.getId(),
                displayText(entity.getName().getString(), "performer"),
                instrumentId,
                melody,
                melodyDisplayName(melody),
                playing,
                paused,
                startTime != null,
                startTime == null ? 0L : startTime,
                false,
                0
        );
    }

    /**
     * 返回实体主手/副手中正在演奏的已选曲乐器，没有正在演奏的则退回第一件已选曲乐器。
     * 优先选择正在演奏的乐器，与原版 {@code InstrumentItem#inventoryClientTick} 的取用顺序保持一致。
     */
    public static ItemStack findMelodyInstrument(LivingEntity entity) {
        ItemStack fallback = null;
        for (ItemStack stack : entity.getHandSlots()) {
            if (stack.getItem() instanceof InstrumentItem instrument && stack.has(InstrumentItem.MELODY)) {
                if (instrument.isPlaying(stack) && stack.get(InstrumentItem.START_TIME) != null) {
                    return stack;
                }
                if (fallback == null) {
                    fallback = stack;
                }
            }
        }
        return fallback;
    }

    /** 同步范围变化时清理粘性领导缓存，避免按旧范围保留的基准继续生效。 */
    static void invalidateLeaderCacheForRange(int range) {
        if (lastSyncedRange == range) {
            return;
        }
        lastSyncedRange = range;
        LEADER_STARTS.clear();
        LEADER_CANDIDATES.clear();
        LEADER_STABLE_TICKS.clear();
    }

    /** 路径最后一段并只去除末尾的 .midi/.mid 后缀（不做任意位置子串替换）。 */
    private static String lastPathSegment(ResourceLocation melody) {
        String path = melody.getPath();
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        if (base.endsWith(".midi")) {
            base = base.substring(0, base.length() - 5);
        } else if (base.endsWith(".mid")) {
            base = base.substring(0, base.length() - 4);
        }
        return base;
    }

    static String displayText(String value, String fallbackKey) {
        if (value == null || value.isBlank() || UUID_TEXT.matcher(value).find()) {
            return Component.translatable("screen.immersive_melodies_ensemble_sync." + fallbackKey).getString();
        }
        return value;
    }

    static String uploader(ResourceLocation melody) {
        String path = melody.getPath();
        int slash = path.indexOf('/');
        if (!melody.getNamespace().equals("player") || slash <= 0) return "";
        return displayText(path.substring(0, slash), "performer");
    }

    public static String melodyDisplayName(ResourceLocation melody) {
        Map<ResourceLocation, MelodyDescriptor> list = ClientMelodyManager.getMelodiesList();
        MelodyDescriptor descriptor = list == null ? null : list.get(melody);
        String name = descriptor == null ? null : descriptor.getName();
        if (name != null && !name.isBlank() && !UUID_TEXT.matcher(name).find()) return name;
        Melody loaded = loadedMelody(melody);
        if (loaded != null && loaded != Melody.DEFAULT && loaded.getName() != null && !loaded.getName().isBlank()) {
            return displayText(loaded.getName(), "unknown_song");
        }
        String base = lastPathSegment(melody).replace('_', ' ');
        if (UUID_TEXT.matcher(base).find()) return displayText(null, "unknown_song");
        StringBuilder out = new StringBuilder(base.length());
        boolean capitalize = true;
        for (int index = 0; index < base.length(); index++) {
            char letter = base.charAt(index);
            out.append(capitalize ? Character.toUpperCase(letter) : letter);
            capitalize = Character.isWhitespace(letter);
        }
        return displayText(out.toString(), "unknown_song");
    }

    public static Component melodyName(PlayerMusicState state) {
        return melodyComponent(state.melody(), state.melodyName());
    }

    public static Component melodyComponent(ResourceLocation melody, String fallback) {
        String nameKey = lastPathSegment(melody);
        if (fallback == null || fallback.isBlank()) {
            fallback = nameKey;
        }
        fallback = displayText(fallback, "unknown_song");
        if (UUID_TEXT.matcher(nameKey).find()) return Component.literal(fallback);
        return Component.translatableWithFallback("immersive_melodies.melodies." + nameKey, fallback);
    }

    public static Component instrumentName(PlayerMusicState state) {
        ResourceLocation id = state.instrument();
        if (id == null) {
            return Component.literal("");
        }
        if (BuiltInRegistries.ITEM.containsKey(id)) {
            Item item = BuiltInRegistries.ITEM.get(id);
            if (item != null) {
                return item.getDescription();
            }
        }
        return Component.literal(id.getPath());
    }

    public static Component statusText(PlayerMusicState state) {
        if (state.playing()) {
            if (state.inEnsemble()) {
                return Component.translatable("status.immersive_melodies_ensemble_sync.ensemble", state.ensembleSize());
            }
            return Component.translatable("status.immersive_melodies_ensemble_sync.playing");
        }
        // 原版 isPaused 对“仅选曲未播放”也返回 true，需用是否存在 START_TIME 区分“已暂停”和“仅选择”
        if (state.paused() && state.hasStartTime()) {
            return Component.translatable("status.immersive_melodies_ensemble_sync.paused");
        }
        return Component.translatable("status.immersive_melodies_ensemble_sync.selected");
    }

    public static ChatFormatting statusColor(PlayerMusicState state) {
        if (state.playing()) {
            return state.inEnsemble() ? ChatFormatting.AQUA : ChatFormatting.GREEN;
        }
        if (state.paused() && state.hasStartTime()) {
            return ChatFormatting.YELLOW;
        }
        return ChatFormatting.GRAY;
    }

    public static String formatElapsed(long ticks) {
        long seconds = Math.max(0L, ticks) * 50L / 1000L;
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    public static String distanceText(Entry entry) {
        if (!Double.isFinite(entry.distance())) {
            return "?";
        }
        return Math.round(entry.distance()) + "m";
    }

    /**
     * 返回同曲目合奏组中最早的 START_TIME；起始刻相同时取实体 ID 最小者（不影响返回的起始刻值）。
     */
    static long earliestStartTime(List<EntityState> members) {
        long leaderStart = Long.MAX_VALUE;
        int leaderId = Integer.MAX_VALUE;
        for (EntityState member : members) {
            PlayerMusicState state = member.state();
            if (state.startTime() < leaderStart
                    || (state.startTime() == leaderStart && state.entityId() < leaderId)) {
                leaderStart = state.startTime();
                leaderId = state.entityId();
            }
        }
        return leaderStart;
    }

    private record GroupAlignment(long leaderStart, int count) {
    }

    public record EntityState(PlayerMusicState state, Entity entity) {
    }

    public record Entry(PlayerMusicState state, Entity entity, double distance) {
    }
}
