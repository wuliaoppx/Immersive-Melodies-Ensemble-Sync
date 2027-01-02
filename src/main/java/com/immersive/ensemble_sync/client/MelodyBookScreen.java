package com.immersive.ensemble_sync.client;

import com.immersive.ensemble_sync.client.ClientMusicPreferences.Kind;
import com.immersive.ensemble_sync.client.ClientMusicPreferences.Rule;
import com.immersive.ensemble_sync.client.mixin.EntryAccess;
import com.immersive.ensemble_sync.client.mixin.ScreenAccess;
import com.immersive.ensemble_sync.client.mixin.ScreenErrorAccess;
import immersive_melodies.client.gui.ImmersiveMelodiesScreen;
import immersive_melodies.client.gui.widget.MelodyListWidget;
import immersive_melodies.client.gui.widget.TexturedButtonWidget;
import immersive_melodies.item.InstrumentItem;
import com.mojang.logging.LogUtils;
import immersive_melodies.resources.ClientMelodyManager;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

class MelodyBookScreen extends ImmersiveMelodiesScreen {
    // 颜色常量必须带 0xFF alpha 前缀，否则 Font 只在 alpha 为 0 时补不透明，文字会以低不透明度绘制
    private static final int INK = 0xFF402E24, RED = 0xFF863923, GREEN = 0xFF21593B, DIM = 0xFF66523F;
    private static final int SONG = 11, PERSON = 23, OPTION = 14;
    private static final int UPLOAD_OFFSET = 39;
    private enum Spread { UPLOAD, MUSIC, FILTERS }
    /** 滑条宽度与最小滑块高度：与原版选择列表的 6px 条宽一致；位置见 BookLayout.scrollbarX/gutter。 */
    private static final int SCROLLBAR_WIDTH = 6;
    private static final int MIN_THUMB_HEIGHT = 12;
    private static final int TURN_MS = 440;
    private record Tune(ResourceLocation id, String title, String uploader, Runnable action) {}
    private record Option(Rule rule, String name) {}
    private final List<TexturedButtonWidget> tools = new ArrayList<>();
    private final List<Tune> catalog = new ArrayList<>();
    private final List<Tune> songs = new ArrayList<>();
    private final List<Component> tooltip = new ArrayList<>();
    private final Map<Rule, String> known = new LinkedHashMap<>();
    private List<Option> options = List.of(), blocked = List.of();
    private List<ClientStateCache.Entry> nearby = List.of();
    private List<MelodyListWidget.MelodyEntry> tracks = List.of();
    private final int[] scroll = new int[5];
    private final double[] remainder = new double[5];
    private BookLayout book;
    private EditBox query, filterQuery, fileQuery;
    private UploadLibrary library;
    private Spread spread = Spread.MUSIC, previousSpread = Spread.MUSIC;
    private Object hoverKey;
    private long hoverStart;
    private boolean hovering;
    private Kind kind = Kind.SONG;
    private boolean showingTracks;
    private long turnStarted = -1;
    private int catalogSize;
    private int draggingColumn = -1;
    private int dragGrabOffset;
    /** 工具栏漂移只在进程内告警一次，用静态标记跨多个乐谱屏实例保持。 */
    private static boolean toolbarMismatchLogged;

    private static String text(String key, Object... args) {
        return Component.translatable("screen.immersive_melodies_ensemble_sync." + key, args).getString();
    }

    private static String category(Kind kind) {
        return text(kind.name().toLowerCase(Locale.ROOT));
    }

    private ScreenAccess access() {
        return (ScreenAccess) (Object) this;
    }

    /** 可选错误访问器可能未应用成功，先做可用性检查，避免渲染期因缺少实现而崩溃。 */
    private ScreenErrorAccess errorAccess() {
        return this instanceof ScreenErrorAccess error ? error : null;
    }

    @Override
    protected void init() {
        book = BookLayout.fit(width, height);
        turnStarted = -1;
        draggingColumn = -1;
        if (library == null) library = new UploadLibrary(minecraft.gameDirectory.toPath());
        query = searchBox(query, 0);
        filterQuery = searchBox(filterQuery, 2);
        fileQuery = searchBox(fileQuery, 4);
        clamp(4, library.visible().size(), SONG);
        super.init();
        refreshPeople();
        if (spread == Spread.FILTERS) loadOptions();
    }

    private EditBox searchBox(EditBox previous, int column) {
        EditBox field = new EditBox(font, book.start(false) + 3, book.search() + 2,
                book.contentWidth() - (column == 0 ? 55 : 36), 11, Component.literal(text("search")));
        field.setMaxLength(128);
        field.setBordered(false);
        field.setTextShadow(false);
        field.setTextColor(INK);
        // 构造期先赋值再绑定 responder：避免 setValue 在字段引用尚未赋值时回调用到旧搜索框
        if (previous != null) {
            field.setValue(previous.getValue());
        }
        field.setResponder(value -> {
            scroll[column] = 0;
            if (column == 0) selectSongs();
            else if (column == 2) searchOptions();
            else library.search(value);
        });
        return field;
    }

    @Override
    public void setSearch(String value) {
        if (query != null) query.setValue(value);
        if (spread == Spread.UPLOAD) turn(Spread.MUSIC);
    }

    @Override
    public void refreshPage() {
        super.refreshPage();
        tools.clear();
        catalog.clear();
        tracks = List.of();
        int lists = 0;
        // 必须在 setX 之前记录原始偏移，否则比对到的是变换后的新坐标，必然误报漂移
        java.util.List<Integer> rawToolOffsets = new ArrayList<>();
        for (var widget : children()) {
            if (widget instanceof TexturedButtonWidget button) {
                rawToolOffsets.add(button.getX() - width / 2);
                button.setX(book.toolX(button.getX() - width / 2));
                button.setY(book.footer());
                tools.add(button);
            } else if (widget instanceof MelodyListWidget list) {
                if (lists++ == 0) {
                    for (var row : list.children()) {
                        EntryAccess entry = (EntryAccess) row;
                        if (entry.ensembleSync$action() != null) {
                            ResourceLocation id = entry.ensembleSync$id();
                            String title = ClientStateCache.melodyComponent(id, ClientStateCache.melodyDisplayName(id)).getString();
                            catalog.add(new Tune(id, title, ClientStateCache.uploader(id), entry.ensembleSync$action()));
                        }
                    }
                } else tracks = List.copyOf(list.children());
            }
        }
        showingTracks = lists > 1;
        catalogSize = ClientMelodyManager.getMelodiesList().size();
        // 工具栏按钮靠上游固定偏移识别；漂移时记录一次告警而非静默错位，避免排查无据
        if (!tools.isEmpty() && !rawToolOffsets.contains(UPLOAD_OFFSET)) {
            if (!toolbarMismatchLogged) {
                toolbarMismatchLogged = true;
                LogUtils.getLogger().warn("Missing upload button in toolbar offsets {}", rawToolOffsets);
            }
        }
        selectSongs();
        installSearch(false);
        known.clear();
        if (spread == Spread.FILTERS) loadOptions();
    }

    private void installSearch(boolean focus) {
        clearWidgets();
        EditBox field = switch (spread) {
            case MUSIC -> query;
            case FILTERS -> filterQuery;
            case UPLOAD -> fileQuery;
        };
        addWidget(field);
        // 常规刷新不抢焦点；仅切页/首次打开时聚集到搜索框，避免点击音轨后按键跑偏
        if (focus) {
            setFocused(field);
        }
    }

    private void selectSongs() {
        songs.clear();
        String filter = query.getValue().strip().toLowerCase(Locale.ROOT);
        for (Tune tune : catalog) {
            if (ClientMusicPreferences.favoritesOnly() && !ClientMusicPreferences.favorite(tune.id())) continue;
            boolean byPlayer = filter.startsWith("@") && !tune.uploader().isEmpty()
                    && tune.uploader().startsWith(filter.substring(1));
            if (byPlayer || matches(tune.title(), tune.id().toString(), filter)) songs.add(tune);
        }
        songs.sort(Comparator.comparing((Tune tune) -> !ClientMusicPreferences.favorite(tune.id()))
                .thenComparing(tune -> tune.uploader().isEmpty())
                .thenComparing(Tune::uploader, String.CASE_INSENSITIVE_ORDER));
        clamp(0, songs.size(), SONG);
    }

    private static boolean matches(String name, String id, String filter) {
        return name.toLowerCase(Locale.ROOT).contains(filter) || id.toLowerCase(Locale.ROOT).contains(filter);
    }

    private void refreshPeople() {
        nearby = ClientStateCache.snapshot();
        if (!showingTracks) clamp(1, nearby.size(), PERSON);
    }

    @Override
    public void tick() {
        super.tick();
        if (ClientMelodyManager.getMelodiesList().size() != catalogSize) refreshPage();
        if (minecraft.player != null && minecraft.player.tickCount % 5 == 0) {
            refreshPeople();
            if (spread == Spread.FILTERS && kind == Kind.PERFORMER) loadOptions();
        }
    }

    private void loadOptions() {
        if (known.isEmpty()) loadBaseOptions();
        loadNearbyOptions();
        searchOptions();
        updateRules();
    }

    private void loadBaseOptions() {
        known.clear();
        for (Tune tune : catalog) {
            String source = tune.uploader().isEmpty() ? "" : "  @" + tune.uploader();
            known.put(new Rule(Kind.SONG, tune.id().toString()), tune.title() + source);
        }
        for (var item : BuiltInRegistries.ITEM) {
            if (item instanceof InstrumentItem) known.put(new Rule(Kind.INSTRUMENT,
                    BuiltInRegistries.ITEM.getKey(item).toString()), item.getDescription().getString());
        }
        for (var type : BuiltInRegistries.ENTITY_TYPE) {
            if (type.getCategory() != MobCategory.MISC || type == EntityType.PLAYER || type == EntityType.VILLAGER
                    || type == EntityType.WANDERING_TRADER || type == EntityType.ARMOR_STAND) {
                known.put(new Rule(Kind.MOB, BuiltInRegistries.ENTITY_TYPE.getKey(type).toString()), type.getDescription().getString());
            }
        }
    }

    private void loadNearbyOptions() {
        // 按当前 nearby 集合重建 PERFORMER 段：已离开范围的演奏者不再保留为可勾选项
        known.entrySet().removeIf(entry -> entry.getKey().kind() == Kind.PERFORMER);
        for (var entry : nearby) {
            Entity entity = entry.entity();
            if (entity == null) {
                continue;
            }
            known.put(new Rule(Kind.PERFORMER, entity.getStringUUID()), entry.state().name());
            known.put(new Rule(Kind.MOB, BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString()),
                    entity.getType().getDescription().getString());
        }
    }

    private void searchOptions() {
        String filter = filterQuery.getValue().strip().toLowerCase(Locale.ROOT);
        options = known.entrySet().stream().filter(entry -> entry.getKey().kind() == kind)
                .filter(entry -> matches(entry.getValue(), entry.getKey().id(), filter))
                .map(entry -> new Option(entry.getKey(), entry.getValue())).toList();
        clamp(2, options.size(), OPTION);
    }

    private void updateRules() {
        blocked = ClientMusicPreferences.rules().entrySet().stream()
                .map(entry -> {
                    Rule rule = entry.getKey();
                    String label = known.getOrDefault(rule, entry.getValue());
                    return new Option(rule, ClientStateCache.displayText(label,
                            rule.kind() == Kind.PERFORMER ? "performer" : "unknown_song"));
                }).toList();
        clamp(3, blocked.size(), OPTION);
    }

    private void clamp(int column, int size, int step) {
        scroll[column] = Math.clamp(scroll[column], 0, Math.max(0, size - book.capacity(step)));
    }

    private boolean over(double mouseX, double mouseY, int x, int y, int w, int h) {
        return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
    }

    private void turn(Spread target) {
        previousSpread = spread;
        spread = target;
        if (target == Spread.UPLOAD) refreshFiles();
        draggingColumn = -1;
        if (spread == Spread.FILTERS) loadOptions();
        installSearch(true);
        turnStarted = Util.getMillis();
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        renderTransparentBackground(graphics);
        int left = book.left(), top = book.top(), center = book.spine(), bottom = top + book.height();
        graphics.fill(left - 6, top - 6, center + book.pageWidth() + 6, bottom + 7, 0xff261b15);
        graphics.fill(left - 5, top - 5, center + book.pageWidth() + 5, bottom + 5, 0xff753d26);
        graphics.fill(left - 4, top - 4, center + book.pageWidth() + 4, top - 3, 0xffc3895e);
        tooltip.clear();
        hovering = false;
        float progress = turnStarted < 0 ? 1 : Math.clamp((Util.getMillis() - turnStarted) / (float) TURN_MS, 0, 1);
        if (progress >= 1) turnStarted = -1;
        boolean turning = turnStarted >= 0;
        int pointer = turning ? -1000 : mouseX;
        boolean forward = spread.ordinal() > previousSpread.ordinal();
        page(graphics, false, turning && forward ? previousSpread : spread, pointer, mouseY, delta);
        page(graphics, true, turning && !forward ? previousSpread : spread, pointer, mouseY, delta);
        if (turning) {
            float angle = (float) (Math.PI * progress * progress * (3 - 2 * progress));
            boolean right = (progress < 0.5f) == forward;
            float scale = Math.abs((float) Math.cos(angle));
            if (scale > 0.005f) {
                graphics.flush();
                var pose = graphics.pose();
                pose.pushPose();
                pose.translate(center, top + book.height() / 2f, 0);
                pose.scale(scale, 1 + 0.045f * (float) Math.sin(angle), 1);
                pose.translate(-center, -top - book.height() / 2f, 0);
                page(graphics, right, progress < 0.5f ? previousSpread : spread, -1000, mouseY, delta);
                int edge = right ? center : left;
                graphics.fill(edge, top, edge + book.pageWidth(), bottom, ((int) (Math.sin(angle) * 65) << 24) | 0x402d1c);
                graphics.flush();
                pose.popPose();
            }
        }
        graphics.fill(center - 1, top, center + 1, bottom, 0xff4e3021);
        for (int index = 0; index < 9; index++) {
            int pos = top + (2 * index + 1) * book.height() / 18;
            graphics.fill(center - 5, pos - 1, center + 5, pos + 2, 0xff432d20);
            graphics.fill(center - 4, pos, center + 4, pos + 1, 0xffbe9862);
        }
        int ribbon = center + book.pageWidth() - book.inset() - 6;
        graphics.fill(ribbon, top - 6, ribbon + 10, top + 18, 0xff8c3324);
        for (int index = 0; index < 5; index++) {
            graphics.fill(ribbon + index, top + 18, ribbon + index + 1, top + 23 - index, 0xff8c3324);
            graphics.fill(ribbon + 9 - index, top + 18, ribbon + 10 - index, top + 23 - index, 0xff8c3324);
        }
        if (!hovering) hoverKey = null;
        ScreenErrorAccess errorAccessor = errorAccess();
        Component error = errorAccessor == null ? null : errorAccessor.ensembleSync$error();
        if (errorAccessor != null && error != null && System.currentTimeMillis() - errorAccessor.ensembleSync$lastError() < 5000) {
            String clipped = fit(error.getString(), book.pageWidth() * 2 - 16);
            graphics.drawCenteredString(font, Component.literal(clipped), center, Math.max(0, top - 16), 0xffff5555);
            if (!clipped.equals(error.getString())) {
                tooltip.add(Component.literal(error.getString()));
            }
        }
        EnsembleHud.drawFeedback(graphics, font, center, Math.max(0, top - 40));
        if (!tooltip.isEmpty()) graphics.renderComponentTooltip(font, tooltip, mouseX, mouseY);
    }

    private void page(GuiGraphics graphics, boolean right, Spread side, int mouseX, int mouseY, float delta) {
        boolean filters = side == Spread.FILTERS;
        boolean upload = side == Spread.UPLOAD;
        int x = book.start(right), width = book.contentWidth(), start = right ? book.spine() : book.left();
        graphics.blit(BACKGROUND_TEXTURE, start, book.top(), book.pageWidth(), book.height(), 0f, 0f, 192, 215, 256, 256);
        String title = text(switch (side) {
            case UPLOAD -> right ? "upload" : "local_files";
            case FILTERS -> right ? "blocked" : "filters";
            case MUSIC -> !right ? "songs" : showingTracks ? "tracks" : "ensemble";
        });
        int head = book.header(), mid = x + width / 2;
        int space = font.width(title) / 2 + 7;
        for (int line = 0; line < 5; line++) {
            int pos = head + 2 * line;
            if (mid - space > x) graphics.fill(x, pos, mid - space, pos + 1, 0x837a5033);
            if (mid + space < x + width - 11) graphics.fill(mid + space, pos, x + width - 11, pos + 1, 0x837a5033);
        }
        graphics.drawString(font, title, mid - font.width(title) / 2, head, RED, false);
        int search = book.search();
        graphics.fill(x, search + 12, x + width, search + 13, 0x76715538);
        if (!right) {
            EditBox field = upload ? fileQuery : filters ? filterQuery : query;
            graphics.fill(x, search - 1, x + width, search + 12, 0x134f341c);
            if (field.getValue().isEmpty()) {
                graphics.drawString(font, fit(text("search"), field.getWidth() - 4), x + 5, search + 2, DIM, false);
            }
            field.render(graphics, mouseX, mouseY, delta);
            String total = Integer.toString(upload ? library.visible().size() : filters ? options.size() : songs.size());
            graphics.drawString(font, total, x + width - (filters || upload ? 3 : 19) - font.width(total), search + 2, DIM, false);
            if (!filters && !upload) {
                boolean only = ClientMusicPreferences.favoritesOnly();
                label(graphics, only ? "★" : "☆", x + width - 16, search - 1, 16, 14, only ? RED : DIM, mouseX, mouseY);
                if (over(mouseX, mouseY, x + width - 16, search - 1, 16, 14)) {
                    tooltip.add(Component.translatable("screen.immersive_melodies_ensemble_sync.favorite_only"));
                    tooltip.add(Component.translatable("screen.immersive_melodies_ensemble_sync.favorite"));
                }
            }
        } else if (upload) {
            drawUpload(graphics, mouseX, mouseY);
            return;
        } else if (filters) {
            graphics.drawString(font, text("count_rules", blocked.size()), x + 1, search + 2, INK, false);
            boolean active = ClientMusicPreferences.enabled();
            label(graphics, text(active ? "enabled" : "disabled"), x + width / 2, search - 1, width / 2, 14,
                    active ? GREEN : RED, mouseX, mouseY);
        } else if (showingTracks) {
            ResourceLocation id = access().ensembleSync$selected();
            if (id != null) line(graphics, "track-title", over(mouseX, mouseY, x, search, width, 13),
                    ClientStateCache.melodyComponent(id, ClientStateCache.melodyDisplayName(id)).getString(), x, search + 2, width, DIM);
        } else {
            graphics.drawString(font, text("nearby", nearby.size()), x + 1, search + 2, DIM, false);
            String range = text("range", ClientConfig.SYNC_RANGE.get());
            graphics.drawString(font, range, x + width - font.width(range), search + 2, DIM, false);
        }
        if (upload) {
            drawFiles(graphics, mouseX, mouseY);
            return;
        }
        if (filters) drawOptions(graphics, right, mouseX, mouseY);
        else if (right) drawPeople(graphics, mouseX, mouseY);
        else drawSongs(graphics, mouseX, mouseY);
        if (!filters && !right) {
            for (var button : tools) button.render(graphics, mouseX, mouseY, delta);
        } else if (filters && !right) {
            int slot = width / Kind.values().length;
            for (Kind tab : Kind.values()) {
                int tabX = x + tab.ordinal() * slot;
                if (kind == tab) graphics.fill(tabX, book.footer(), tabX + slot, book.footer() + 15, 0xffeac982);
                label(graphics, category(tab), tabX, book.footer(), slot, 15, RED, mouseX, mouseY);
            }
        } else {
            int split = width * 2 / 5;
            label(graphics, text(filters ? "back" : "open"), x, book.footer(), split, 16, RED, mouseX, mouseY);
            label(graphics, text(filters ? "filter_clear" : "follow_nearest"), x + split, book.footer(),
                    width - split, 16, filters ? RED : GREEN, mouseX, mouseY);
        }
    }

    private void label(GuiGraphics graphics, String title, int x, int y, int width, int height, int color, int mouseX, int mouseY) {
        String clipped = fit(title, width - 2);
        if (over(mouseX, mouseY, x, y, width, height)) {
            graphics.fill(x, y, x + width, y + height, 0x3aa16926);
            if (!title.equals(clipped)) tooltip.add(Component.literal(title));
        }
        graphics.drawString(font, clipped, x + (width - font.width(clipped)) / 2, y + (height - 8) / 2, color, false);
    }

    private String fit(String value, int width) {
        return font.width(value) <= width ? value : font.plainSubstrByWidth(value, Math.max(0, width - font.width("…"))) + "…";
    }

    private void line(GuiGraphics graphics, Object key, boolean hovered, String title, int left, int top, int width, int color) {
        if (width <= 0) return;
        int overflow = font.width(title) - width;
        if (!hovered || overflow <= 0) {
            graphics.drawString(font, fit(title, width), left, top, color, false);
            return;
        }
        hovering = true;
        long now = Util.getMillis();
        if (!key.equals(hoverKey)) {
            hoverKey = key;
            hoverStart = now;
        }
        long duration = overflow * 30L;
        long phase = (now - hoverStart) % (duration + 1250);
        int offset = (int) Math.clamp((phase - 250) / 30, 0, overflow);
        graphics.enableScissor(left, top - 1, left + width, top + 10);
        graphics.drawString(font, title, left - offset, top, color, false);
        graphics.disableScissor();
    }

    private void refreshFiles() {
        library.refresh(fileQuery.getValue());
        clamp(4, library.visible().size(), SONG);
    }

    private void drawFiles(GuiGraphics graphics, int mouseX, int mouseY) {
        int left = book.start(false), width = book.contentWidth();
        List<UploadLibrary.FileEntry> files = library.visible();
        if (files.isEmpty()) {
            String key = library.failed() ? "read_error" : fileQuery.getValue().isBlank() ? "empty_folder" : "no_results";
            label(graphics, text(key), left, book.rows(), width, 24, DIM, mouseX, mouseY);
        }
        int count = Math.min(book.capacity(SONG), files.size() - scroll[4]);
        for (int row = 0; row < count; row++) {
            var file = files.get(row + scroll[4]);
            int top = book.rows() + row * SONG;
            boolean hover = over(mouseX, mouseY, left, top, width, SONG);
            boolean selected = file.equals(library.selected());
            if (hover || selected) graphics.fill(left, top, left + width, top + SONG, selected ? 0xffebca84 : 0x23a26921);
            graphics.drawString(font, selected ? "♪" : Integer.toString(row + scroll[4] + 1), left + 3, top + 1, DIM, false);
            line(graphics, file, hover, file.relative(), left + 25, top + 1, width - 27, selected ? RED : INK);
        }
        scrollbar(graphics, false, 4, SONG, files.size());
        int middle = width / 2;
        uploadButton(graphics, left, middle, 224, text("refresh"), true, mouseX, mouseY);
        uploadButton(graphics, left + middle, width - middle, 240, text("folder"), true, mouseX, mouseY);
    }

    private void uploadButton(GuiGraphics graphics, int left, int width, int textureX, String title, boolean active, int mouseX, int mouseY) {
        int top = book.footer();
        if (active && over(mouseX, mouseY, left, top, width, 16)) graphics.fill(left, top, left + width, top + 16, 0x3aa16926);
        String caption = fit(title, width - 21);
        int start = left + (width - font.width(caption) - 19) / 2;
        graphics.blit(BACKGROUND_TEXTURE, start, top, textureX, 48, 16, 16);
        if (!active) graphics.fill(start, top, start + 16, top + 16, 0x99e1e1e1);
        graphics.drawString(font, caption, start + 19, top + 4, !active ? DIM : textureX == 208 ? GREEN : RED, false);
    }

    private void drawUpload(GuiGraphics graphics, int mouseX, int mouseY) {
        int left = book.start(true), width = book.contentWidth(), center = left + width / 2;
        int middle = book.rows() + book.listHeight() / 2;
        var file = library.selected();
        graphics.drawString(font, text(file == null ? "formats" : "selection"), left + 1, book.search() + 2, DIM, false);
        String format = file == null ? "MIDI / ABC" : file.format().equals("MID") ? "MIDI" : file.format();
        graphics.drawString(font, format, left + width - font.width(format), book.search() + 2, RED, false);
        for (int line = 0; line < 5; line++) {
            int row = middle - 28 + line * 3;
            graphics.fill(left + 10, row, center - 23, row + 1, 0x507a5033);
            graphics.fill(center + 23, row, left + width - 10, row + 1, 0x507a5033);
        }
        graphics.blit(BACKGROUND_TEXTURE, center - 16, middle - 38, 32, 32, 208f, 16f, 16, 16, 256, 256);
        String name = file == null ? text("choose_file") : file.name();
        boolean hover = over(mouseX, mouseY, left, middle - 4, width, 16);
        int inset = Math.max(0, (width - font.width(name)) / 2);
        line(graphics, "selection", hover, name, left + inset, middle, width - inset, INK);
        String hint = text("drop");
        graphics.drawString(font, hint, center - font.width(hint) / 2, middle + 19, DIM, false);
        int split = width / 2;
        uploadButton(graphics, left, split, 208, text("upload"), file != null, mouseX, mouseY);
        label(graphics, text("return_music"), left + split, book.footer(), width - split, 16, RED, mouseX, mouseY);
    }

    private boolean clickUpload(double mouseX, double mouseY, boolean right) {
        int left = book.start(right), width = book.contentWidth();
        if (!over(mouseX, mouseY, left, book.top(), width, book.height())) return false;
        if (over(mouseX, mouseY, left, book.footer(), width, 16)) {
            boolean first = mouseX < left + width / 2;
            if (!right) {
                if (first) refreshFiles();
                else library.openFolder();
            } else if (!first) {
                turn(Spread.MUSIC);
            } else if (library.selected() != null) {
                onFilesDrop(List.of(library.selected().path()));
            }
            return true;
        }
        if (right) return true;
        if (over(mouseX, mouseY, left, book.search() - 1, width, 14)) return super.mouseClicked(mouseX, mouseY, 0);
        int row = book.rowAt(mouseY, SONG);
        if (row >= 0 && row + scroll[4] < library.visible().size()) library.select(row + scroll[4]);
        return true;
    }

    @Override
    public void onFilesDrop(List<Path> paths) {
        if (turnStarted < 0) super.onFilesDrop(paths);
    }

    private void drawSongs(GuiGraphics graphics, int mouseX, int mouseY) {
        int x = book.start(false), width = book.contentWidth();
        if (songs.isEmpty()) label(graphics, text("no_results"), x, book.rows(), width, 24, DIM, mouseX, mouseY);
        int count = Math.min(book.capacity(SONG), songs.size() - scroll[0]);
        for (int index = 0; index < count; index++) {
            int y = book.rows() + index * SONG;
            Tune tune = songs.get(scroll[0] + index);
            boolean selected = tune.id().equals(access().ensembleSync$selected());
            boolean hovered = over(mouseX, mouseY, x, y, width, SONG);
            if (selected || hovered) graphics.fill(x, y, x + width - 2, y + SONG, selected ? 0xffebca84 : 0x23a26921);
            if (selected) graphics.fill(x, y, x + 2, y + SONG, 0xff993c20);
            String prefix = selected ? "♪" : Integer.toString(scroll[0] + index + 1);
            graphics.drawString(font, fit(prefix, 22), x + 3, y + 1, DIM, false);
            int sourceWidth = 0;
            if (!tune.uploader().isEmpty()) {
                String player = "@" + tune.uploader();
                sourceWidth = Math.min(width / 3, font.width(player));
                line(graphics, tune.id(), hovered, player, x + width - 18 - sourceWidth, y + 1, sourceWidth, DIM);
                sourceWidth += 5;
            }
            line(graphics, tune.id(), hovered, tune.title(), x + 25, y + 1, width - 43 - sourceWidth, selected ? RED : INK);
            boolean starred = ClientMusicPreferences.favorite(tune.id());
            graphics.drawString(font, starred ? "★" : "☆", x + width - 14, y + 1, starred ? 0xFFA76400 : 0xFF837568, false);
        }
        scrollbar(graphics, false, 0, SONG, songs.size());
    }

    private void drawPeople(GuiGraphics graphics, int mouseX, int mouseY) {
        int x = book.start(true), width = book.contentWidth();
        if (showingTracks) {
            clamp(1, tracks.size(), OPTION);
            for (int index = 0; index < Math.min(book.capacity(OPTION), tracks.size() - scroll[1]); index++) {
                var track = tracks.get(index + scroll[1]).getNarration();
                int y = book.rows() + index * OPTION;
                boolean off = track.getStyle().isStrikethrough();
                label(graphics, (off ? "□ " : "✓ ") + track.getString(), x, y, width - 3, OPTION, off ? DIM : GREEN, mouseX, mouseY);
                if (over(mouseX, mouseY, x, y, width - 3, OPTION)) {
                    tooltip.add(Component.translatable(off
                            ? "screen.immersive_melodies_ensemble_sync.track_disabled"
                            : "screen.immersive_melodies_ensemble_sync.track_enabled"));
                }
            }
            scrollbar(graphics, true, 1, OPTION, tracks.size());
            return;
        }
        if (nearby.isEmpty()) label(graphics, text("empty"), x, book.rows(), width, 24, DIM, mouseX, mouseY);
        for (int index = 0; index < Math.min(book.capacity(PERSON), nearby.size() - scroll[1]); index++) {
            var entry = nearby.get(index + scroll[1]);
            var state = entry.state();
            int y = book.rows() + index * PERSON;
            Item instrument = BuiltInRegistries.ITEM.get(state.instrument());
            // 标记口径与音频过滤同源：优先进度条目曲目（effectiveMelodyOf），
            // 切歌窗口期内以实际发声曲目为准，进度追上后与扫描状态一致
            boolean muted = ClientMusicPreferences.muted(entry.entity(), instrument,
                    ClientStateCache.effectiveMelodyOf(entry.entity()));
            boolean hover = over(mouseX, mouseY, x, y, width, PERSON);
            if (hover) graphics.fill(x, y, x + width - 3, y + PERSON, 0x30a57228);
            if (entry.entity() instanceof AbstractClientPlayer player) {
                PlayerFaceRenderer.draw(graphics, player.getSkin(), x + 1, y + 3, 16);
            } else if (instrument != null) {
                graphics.renderItem(instrument.getDefaultInstance(), x + 1, y + 3);
            } else {
                graphics.renderItem(ItemStack.EMPTY, x + 1, y + 3);
            }
            String status = muted ? text("muted") : ClientStateCache.statusText(state).getString();
            String distance = ClientStateCache.distanceText(entry);
            String title = ClientStateCache.instrumentName(state).getString() + " · " + ClientStateCache.melodyName(state).getString();
            status = fit(status, width / 2 - 4);
            line(graphics, state.entityId(), hover, state.name(), x + 21, y + 2, width - 28 - font.width(status), INK);
            graphics.drawString(font, status, x + width - 4 - font.width(status), y + 2, muted ? RED : state.playing() ? GREEN : DIM, false);
            line(graphics, state.entityId(), hover, title, x + 21, y + 12, width - 28 - font.width(distance), DIM);
            graphics.drawString(font, distance, x + width - 4 - font.width(distance), y + 12, DIM, false);
            graphics.fill(x, y + PERSON - 1, x + width - 3, y + PERSON, 0x32634128);
        }
        scrollbar(graphics, true, 1, PERSON, nearby.size());
    }

    private void drawOptions(GuiGraphics graphics, boolean right, int mouseX, int mouseY) {
        int x = book.start(right), width = book.contentWidth(), column = right ? 3 : 2;
        List<Option> entries = right ? blocked : options;
        if (entries.isEmpty()) label(graphics, text(right ? "none" : "no_results"), x, book.rows(), width, 24, DIM, mouseX, mouseY);
        for (int row = 0; row < Math.min(book.capacity(OPTION), entries.size() - scroll[column]); row++) {
            Option entry = entries.get(row + scroll[column]);
            int y = book.rows() + row * OPTION;
            boolean hover = over(mouseX, mouseY, x, y, width, OPTION);
            boolean selected = !right && ClientMusicPreferences.contains(entry.rule());
            if (hover || selected) graphics.fill(x, y, x + width - 3, y + OPTION, selected ? 0xffebca84 : 0x30a57228);
            String title = right ? category(entry.rule().kind()) + " · " + entry.name() : entry.name();
            line(graphics, entry.rule(), hover, title, x + 2, y + 3, width - 21, INK);
            graphics.drawString(font, right ? "×" : selected ? "✓" : "+", x + width - 14, y + 3, RED, false);
            graphics.fill(x, y + OPTION - 1, x + width - 3, y + OPTION, 0x24634128);
        }
        scrollbar(graphics, right, column, OPTION, entries.size());
    }

    /** 计算滑块矩形 [top, height]；无滚动需求时返回 null。绘制、命中与拖动共用同一几何。 */
    private int[] thumbRect(int column, int step, int size) {
        int count = book.capacity(step);
        if (size <= count) {
            return null;
        }
        int height = count * step;
        // 最小滑块高不能超过轨道高：极小窗口下 count*step 可能小于 MIN_THUMB_HEIGHT，
        // 否则滑块会高过轨道且拖动行程为负值；封顶后 travel 至少为 0
        int thumb = Math.min(height, Math.max(MIN_THUMB_HEIGHT, height * count / size));
        int top = book.rows() + (height - thumb) * scroll[column] / (size - count);
        return new int[]{top, thumb};
    }

    private void scrollbar(GuiGraphics graphics, boolean right, int column, int step, int size) {
        int[] rect = thumbRect(column, step, size);
        if (rect == null) return;
        int count = book.capacity(step);
        int height = count * step;
        int x = book.scrollbarX(right);
        graphics.fill(x, book.rows(), x + SCROLLBAR_WIDTH, book.rows() + height, 0x35705032);
        graphics.fill(x, rect[0], x + SCROLLBAR_WIDTH, rect[0] + rect[1], 0xff906e4a);
    }

    private int scrollbarColumn(double mouseX, double mouseY) {
        boolean right = mouseX >= book.spine();
        // 命中带只覆盖内容区右侧的留白沟槽（滑条本身 6px + 两侧各 1px）
        int x = book.scrollbarX(right) - 1;
        if (mouseX < x || mouseX > x + SCROLLBAR_WIDTH + 2 || mouseY < book.rows() || mouseY >= book.rows() + book.listHeight()) return -1;
        if (spread == Spread.UPLOAD) return right ? -1 : 4;
        if (spread == Spread.FILTERS) return right ? 3 : 2;
        return right ? 1 : 0;
    }

    // 仅在指针位于滑块本体（含上下 2px 容差）时响应拖动；轨道区与外扩带归各列行点击。
    // 拖动区已移至内容区之外的留白沟槽，不会吞行尾文字、星标与增删标记。
    private boolean overThumb(int column, double mouseY) {
        int[] rect = thumbRect(column, scrollbarStep(column), scrollbarSize(column));
        if (rect == null) return false;
        return mouseY >= rect[0] - 2 && mouseY <= rect[0] + rect[1] + 2;
    }

    private int scrollbarStep(int column) {
        if (spread == Spread.FILTERS) return OPTION;
        return column == 1 && showingTracks ? OPTION : column == 1 ? PERSON : SONG;
    }

    private int scrollbarSize(int column) {
        if (column == 4) return library.visible().size();
        if (spread == Spread.FILTERS) return column == 3 ? blocked.size() : options.size();
        return column == 0 ? songs.size() : showingTracks ? tracks.size() : nearby.size();
    }

    private void updateDraggedScroll(double mouseY) {
        if (draggingColumn < 0) return;
        int step = scrollbarStep(draggingColumn), size = scrollbarSize(draggingColumn), count = book.capacity(step);
        if (size <= count) return;
        int height = count * step;
        int[] rect = thumbRect(draggingColumn, step, size);
        int thumb = rect == null ? MIN_THUMB_HEIGHT : rect[1];
        int travel = Math.max(1, height - thumb);
        int desired = (int) mouseY - book.rows() - dragGrabOffset;
        scroll[draggingColumn] = Math.clamp(Math.round(desired * (size - count) / (float) travel), 0, size - count);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        if (turnStarted >= 0) return true;
        boolean right = mouseX >= book.spine();
        if (!over(mouseX, mouseY, book.start(right), book.rows(), book.contentWidth() + book.gutter(), book.listHeight())) return false;
        if (spread == Spread.UPLOAD && right) return false;
        int column = spread == Spread.UPLOAD ? 4 : (spread == Spread.FILTERS ? 2 : 0) + (right ? 1 : 0);
        int step = scrollbarStep(column), size = scrollbarSize(column);
        double delta = Math.abs(horizontal) > Math.abs(vertical) ? horizontal : vertical;
        remainder[column] += delta;
        int whole = (int) remainder[column];
        remainder[column] -= whole;
        scroll[column] -= whole;
        clamp(column, size, step);
        return true;
    }

    @Override
    public boolean keyPressed(int key, int scan, int modifiers) {
        if (turnStarted >= 0) return true;
        if (key == GLFW.GLFW_KEY_ESCAPE && spread != Spread.MUSIC) {
            turn(Spread.MUSIC);
            return true;
        }
        return super.keyPressed(key, scan, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (turnStarted >= 0) return true;
        if (button != 0) return false;
        int scrollbar = scrollbarColumn(mouseX, mouseY);
        if (scrollbar >= 0 && overThumb(scrollbar, mouseY)) {
            int[] rect = thumbRect(scrollbar, scrollbarStep(scrollbar), scrollbarSize(scrollbar));
            draggingColumn = scrollbar;
            dragGrabOffset = (int) mouseY - (rect == null ? book.rows() : rect[0]);
            return true;
        }
        boolean right = mouseX >= book.spine();
        int x = book.start(right), width = book.contentWidth();
        if (spread == Spread.UPLOAD) return clickUpload(mouseX, mouseY, right);
        boolean filtering = spread == Spread.FILTERS;
        if (!filtering && !right) {
            for (var tool : tools) {
                if (tool.isMouseOver(mouseX, mouseY)) {
                    int offset = tool.getX();
                    if (offset == book.toolX(UPLOAD_OFFSET)) {
                        turn(Spread.UPLOAD);
                        return true;
                    }
                    tool.onPress();
                    if (offset == book.toolX(-48)) scroll[1] = 0;
                    if (offset == book.toolX(19)) refreshPage();
                    return true;
                }
            }
        }
        if (!over(mouseX, mouseY, x, book.top(), width, book.height())) return false;
        if (over(mouseX, mouseY, x, book.footer(), width, 16)) {
            if (right) {
                if (mouseX < x + width * 2 / 5) turn(filtering ? Spread.MUSIC : Spread.FILTERS);
                else if (spread == Spread.FILTERS) {
                    ClientMusicPreferences.clearFilters();
                    updateRules();
                } else if (ClientActions.followNearest()) onClose();
            } else if (spread == Spread.FILTERS) {
                int tab = (int) (mouseX - x) / (width / Kind.values().length);
                if (tab < Kind.values().length) {
                    kind = Kind.values()[tab];
                    filterQuery.setValue("");
                    scroll[2] = 0;
                    searchOptions();
                }
            }
            return true;
        }
        if (over(mouseX, mouseY, x, book.search() - 1, width, 14)) {
            if (right && filtering && mouseX >= x + width / 2) ClientMusicPreferences.toggleEnabled();
            else if (!right && !filtering && mouseX >= x + width - 16) {
                ClientMusicPreferences.toggleFavoritesOnly();
                scroll[0] = 0;
                selectSongs();
            } else if (!right) return super.mouseClicked(mouseX, mouseY, button);
            return true;
        }
        int step = filtering || right && showingTracks ? OPTION : right ? PERSON : SONG;
        int index = book.rowAt(mouseY, step);
        if (index < 0) return true;
        if (spread == Spread.FILTERS) {
            List<Option> entries = right ? blocked : options;
            index += scroll[right ? 3 : 2];
            if (index < entries.size()) {
                Option entry = entries.get(index);
                ClientMusicPreferences.toggleRule(entry.rule(), entry.name());
                updateRules();
            }
        } else if (right) {
            index += scroll[1];
            if (showingTracks) {
                if (index < tracks.size()) tracks.get(index).mouseClicked(mouseX, mouseY, button);
            } else if (index < nearby.size() && ClientActions.follow(nearby.get(index).state())) onClose();
        } else if (index + scroll[0] < songs.size()) {
            Tune tune = songs.get(index + scroll[0]);
            if (mouseX >= x + width - 17) {
                ClientMusicPreferences.toggleFavorite(tune.id());
                scroll[0] = 0;
                selectSongs();
            } else tune.action().run();
        }
        return true;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (turnStarted >= 0) {
            return true;
        }
        if (button == 0 && draggingColumn >= 0) {
            updateDraggedScroll(mouseY);
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == 0 && draggingColumn >= 0) {
            draggingColumn = -1;
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }
}
