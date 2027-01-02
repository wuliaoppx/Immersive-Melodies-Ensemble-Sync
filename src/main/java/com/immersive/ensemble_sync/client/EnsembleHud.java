package com.immersive.ensemble_sync.client;

import immersive_melodies.client.gui.ImmersiveMelodiesScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

final class EnsembleHud {
    private enum Priority { NEARBY, SELF, FOLLOW }
    private record Notice(String heading, String detail, ResourceLocation melody, Priority priority, boolean error) {}
    private static final int DISPLAY_TICKS = 70;
    private static final int NEARBY_COOLDOWN = 40;
    private static Notice notice;
    private static ClientLevel level;
    private static int remaining;

    private EnsembleHud() {}

    static void tick(Minecraft mc) {
        if (notice == null) return;
        boolean disabled = notice.priority() != Priority.FOLLOW && !ClientConfig.ENSEMBLE_CHAT_NOTIFICATIONS.get();
        if (level != mc.level || mc.player == null || disabled || (!mc.isPaused() && --remaining <= 0)) {
            notice = null;
            level = null;
        }
    }

    static void ensemble(Minecraft mc, String heading, ResourceLocation melody, String name, boolean involved) {
        Priority priority = involved ? Priority.SELF : Priority.NEARBY;
        if (notice != null && (notice.priority().compareTo(priority) > 0
                || priority == Priority.NEARBY && remaining > DISPLAY_TICKS - NEARBY_COOLDOWN)) return;
        show(mc, new Notice(heading, name, melody, priority, false));
    }

    static void follow(Minecraft mc, String message, boolean error) {
        String heading = Component.translatable("hud.immersive_melodies_ensemble_sync.follow").getString();
        show(mc, new Notice(heading, message, null, Priority.FOLLOW, error));
    }

    private static void show(Minecraft mc, Notice next) {
        if (next.equals(notice)) return;
        level = mc.level;
        notice = next;
        remaining = DISPLAY_TICKS;
    }

    static void render(Minecraft mc, GuiGraphics graphics) {
        if (notice == null || mc.level != level || mc.player == null || mc.options.hideGui || mc.screen != null) return;
        draw(graphics, mc.font, graphics.guiWidth() / 2, graphics.guiHeight() - Math.max(72,
                Math.max(mc.gui.leftHeight, mc.gui.rightHeight) + 18) - 38);
    }

    static void drawFeedback(GuiGraphics graphics, Font font, int center, int top) {
        if (notice != null && notice.priority() == Priority.FOLLOW && notice.error()) draw(graphics, font, center, top);
    }

    private static void draw(GuiGraphics graphics, Font font, int center, int top) {
        if (notice == null) return;
        String detail = notice.detail();
        if (notice.melody() != null) {
            String title = ClientStateCache.melodyDisplayName(notice.melody());
            String unknown = Component.translatable("screen.immersive_melodies_ensemble_sync.unknown_song").getString();
            if (title.equals(unknown) && detail != null) title = detail;
            detail = ClientStateCache.melodyComponent(notice.melody(), title).getString();
        }
        int width = Math.min(graphics.guiWidth() - 12, Math.clamp(Math.max(font.width(detail), font.width(notice.heading())) + 46, 166, 244));
        int left = center - width / 2;
        int right = left + width;
        int bottom = top + 38;
        var paper = ImmersiveMelodiesScreen.BACKGROUND_TEXTURE;
        graphics.fill(left + 2, top + 2, right - 2, bottom, 0xff58341f);
        graphics.blit(paper, left, top, width, 12, 0f, 0f, 192, 12, 256, 256);
        graphics.blit(paper, left, top + 12, width, 16, 0f, 60f, 192, 16, 256, 256);
        graphics.blit(paper, left, top + 28, width, 10, 0f, 201f, 192, 12, 256, 256);
        graphics.fill(left + 9, top, left + 25, bottom - 3, 0xff863923);
        graphics.fill(left + 10, top, left + 11, bottom - 3, 0xffc38d55);
        graphics.fill(left + 23, top, left + 24, bottom - 3, 0xffc38d55);
        graphics.blit(paper, left + 9, top + 10, 208, 16, 16, 16);
        int start = left + 30;
        String heading = fit(font, notice.heading(), width - 42);
        graphics.drawString(font, heading, start, top + 7, notice.error() ? 0xff983521 : 0xff235939, false);
        int staff = start + font.width(heading) + 6;
        if (staff < right - 12) {
            for (int line = 0; line < 5; line++) {
                int row = top + 7 + line * 2;
                graphics.fill(staff, row, right - 12, row + 1, 0x667a5033);
            }
        }
        graphics.drawString(font, fit(font, detail, width - 42), start, top + 19, 0xff402e24, false);
    }

    private static String fit(Font font, String value, int width) {
        return font.width(value) <= width ? value : font.plainSubstrByWidth(value, width - font.width("…")) + "…";
    }
}
