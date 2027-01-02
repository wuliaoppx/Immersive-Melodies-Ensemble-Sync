package com.immersive.ensemble_sync.client;

import net.minecraft.ChatFormatting;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ClientStateCache} 纯函数测试：格式化、状态文案/颜色、曲名推导、合奏领奏计算。 */
class ClientStateCacheTest {

    private static PlayerMusicState state(int entityId, long startTime, boolean playing,
                                          boolean paused, boolean hasStartTime,
                                          boolean inEnsemble, int ensembleSize) {
        return new PlayerMusicState(
                entityId,
                "玩家" + entityId,
                ResourceLocation.fromNamespaceAndPath("immersive_melodies", "guitar"),
                ResourceLocation.fromNamespaceAndPath("immersive_melodies", "test_song"),
                "Test Song",
                playing,
                paused,
                hasStartTime,
                startTime,
                inEnsemble,
                ensembleSize);
    }

    private static ClientStateCache.EntityState entry(PlayerMusicState s) {
        return new ClientStateCache.EntityState(s, null);
    }

    // ---------- formatElapsed ----------

    @ParameterizedTest(name = "ticks {0} 应格式化为 {1}")
    @CsvSource({
            "0, 0:00",
            "19, 0:00",
            "20, 0:01",
            "600, 0:30",
            "1199, 0:59",
            "1200, 1:00",
            "3600, 3:00",
            "72000, 60:00",
            "72600, 60:30",
    })
    void 演奏时长格式化(long ticks, String expected) {
        assertEquals(expected, ClientStateCache.formatElapsed(ticks));
    }

    @Test
    void 负刻时长按零处理() {
        assertEquals("0:00", ClientStateCache.formatElapsed(-1));
        assertEquals("0:00", ClientStateCache.formatElapsed(-1200));
    }

    // ---------- distanceText ----------

    @Test
    void 距离格式化() {
        PlayerMusicState s = state(1, 0, false, false, false, false, 0);
        assertEquals("0m", ClientStateCache.distanceText(new ClientStateCache.Entry(s, null, 0)));
        assertEquals("12m", ClientStateCache.distanceText(new ClientStateCache.Entry(s, null, 12.4)));
        assertEquals("13m", ClientStateCache.distanceText(new ClientStateCache.Entry(s, null, 12.6)));
    }

    @Test
    void 无穷距离显示问号() {
        PlayerMusicState s = state(1, 0, false, false, false, false, 0);
        assertEquals("?", ClientStateCache.distanceText(
                new ClientStateCache.Entry(s, null, Double.POSITIVE_INFINITY)));
        assertEquals("?", ClientStateCache.distanceText(
                new ClientStateCache.Entry(s, null, Double.NaN)));
    }

    // ---------- statusText / statusColor ----------

    @Test
    void 演奏中状态文案与颜色() {
        PlayerMusicState solo = state(1, 100, true, false, true, false, 1);
        assertEquals("status.immersive_melodies_ensemble_sync.playing",
                ClientStateCache.statusText(solo).getString());
        assertEquals(ChatFormatting.GREEN, ClientStateCache.statusColor(solo));

        PlayerMusicState ensemble = state(2, 100, true, false, true, true, 3);
        // 合奏状态带有成员数参数，getString 无法翻译时返回键名；这里只校验键稳定性
        assertTrue(ClientStateCache.statusText(ensemble).getString()
                .contains("status.immersive_melodies_ensemble_sync.ensemble"));
        assertEquals(ChatFormatting.AQUA, ClientStateCache.statusColor(ensemble));
    }

    @Test
    void 已暂停与仅选曲的区分() {
        // 曾播放后暂停：paused 且存在 START_TIME
        PlayerMusicState paused = state(1, 100, false, true, true, false, 0);
        assertEquals("status.immersive_melodies_ensemble_sync.paused",
                ClientStateCache.statusText(paused).getString());
        assertEquals(ChatFormatting.YELLOW, ClientStateCache.statusColor(paused));

        // 仅选曲未播放：paused 为真但无 START_TIME，应显示“仅选择”
        PlayerMusicState selected = state(1, 0, false, true, false, false, 0);
        assertEquals("status.immersive_melodies_ensemble_sync.selected",
                ClientStateCache.statusText(selected).getString());
        assertEquals(ChatFormatting.GRAY, ClientStateCache.statusColor(selected));
    }

    @Test
    void 未暂停的非演奏状态显示仅选择() {
        PlayerMusicState selected = state(1, 0, false, false, false, false, 0);
        assertEquals("status.immersive_melodies_ensemble_sync.selected",
                ClientStateCache.statusText(selected).getString());
        assertEquals(ChatFormatting.GRAY, ClientStateCache.statusColor(selected));
    }

    @Test
    void 正在演奏时忽略暂停标记() {
        // playing 优先于 paused/hasStartTime 的分类
        PlayerMusicState playing = state(1, 100, true, true, false, false, 1);
        assertEquals(ChatFormatting.GREEN, ClientStateCache.statusColor(playing));
        assertFalse(ClientStateCache.statusText(playing).getString().contains("paused"));
    }

    // ---------- earliestStartTime ----------

    @Test
    void 领奏取组内最小起始刻() {
        PlayerMusicState a = state(3, 300, true, false, true, true, 3);
        PlayerMusicState b = state(1, 100, true, false, true, true, 3);
        PlayerMusicState c = state(2, 200, true, false, true, true, 3);
        assertEquals(100, ClientStateCache.earliestStartTime(List.of(entry(a), entry(b), entry(c))));
        assertEquals(100, ClientStateCache.earliestStartTime(List.of(entry(b), entry(a), entry(c))));
    }

    @Test
    void 单成员时领奏为自身起始刻() {
        PlayerMusicState a = state(5, 42, true, false, true, false, 1);
        assertEquals(42, ClientStateCache.earliestStartTime(List.of(entry(a))));
    }

    @Test
    void 起始刻相同时不影响返回值() {
        PlayerMusicState a = state(9, 100, true, false, true, true, 2);
        PlayerMusicState b = state(1, 100, true, false, true, true, 2);
        assertEquals(100, ClientStateCache.earliestStartTime(List.of(entry(a), entry(b))));
        assertEquals(100, ClientStateCache.earliestStartTime(List.of(entry(b), entry(a))));
    }

    @Test
    void 空组领奏为最大值() {
        assertEquals(Long.MAX_VALUE, ClientStateCache.earliestStartTime(List.of()));
    }

    @Test
    void 起始刻为零与负数时领奏最小值() {
        PlayerMusicState a = state(1, 0, true, false, true, true, 2);
        PlayerMusicState b = state(2, -50, true, false, true, true, 2);
        assertEquals(-50, ClientStateCache.earliestStartTime(List.of(entry(a), entry(b))));
    }

    // ---------- melodyDisplayName（无描述符时由路径推导） ----------

    @ParameterizedTest(name = "{0} 应推导为 {1}")
    @CsvSource({
            "immersive_melodies, my_favorite_song, My Favorite Song",
            "immersive_melodies, folder/sub/tune_name, Tune Name",
            "immersive_melodies, song.mid, Song",
            "immersive_melodies, song.midi, Song",
            "test_ns, a, A",
            "test_ns, hello_world.mid, Hello World",
    })
    void 由资源路径推导曲名(String namespace, String path, String expected) {
        ResourceLocation id = ResourceLocation.fromNamespaceAndPath(namespace, path);
        assertEquals(expected, ClientStateCache.melodyDisplayName(id));
    }

    @Test
    void 曲名推导保留数字与非字母字符() {
        // ResourceLocation 路径只允许小写字母，故用数字/下划线测“其余字符原样保留”
        ResourceLocation id = ResourceLocation.fromNamespaceAndPath("test_ns", "song2_final_v3");
        assertEquals("Song2 Final V3", ClientStateCache.melodyDisplayName(id));
    }

    @Test
    void 曲名推导只去末尾后缀() {
        // 路径中间出现 .mid 不应被裁剪，只有末尾后缀被去除
        ResourceLocation id = ResourceLocation.fromNamespaceAndPath("test_ns", "my.mid.song");
        assertEquals("My.mid.song", ClientStateCache.melodyDisplayName(id));
        ResourceLocation id2 = ResourceLocation.fromNamespaceAndPath("test_ns", "song.mid.mid");
        assertEquals("Song.mid", ClientStateCache.melodyDisplayName(id2));
    }

    @Test
    void 上传者只从玩家曲目解析() {
        assertEquals("alder", ClientStateCache.uploader(ResourceLocation.parse("player:alder/song")));
        assertEquals("", ClientStateCache.uploader(ResourceLocation.parse("test:alder/song")));
        assertEquals("", ClientStateCache.uploader(ResourceLocation.parse("player:song")));
    }

    @Test
    void 缺少曲名时隐藏上传标识() {
        String uuid = "0e2d8ff2-635e-4358-9467-ef09d611df07";
        ResourceLocation id = ResourceLocation.parse("player:alder/" + uuid);
        assertFalse(ClientStateCache.melodyDisplayName(id).contains(uuid));
        assertFalse(ClientStateCache.melodyComponent(id, uuid).getString().contains(uuid));
        assertFalse(ClientStateCache.displayText(uuid.replace("-", ""), "performer").contains("0e2d8ff2"));
        assertEquals("林间小调", ClientStateCache.melodyComponent(id, "林间小调").getString());
    }
}
