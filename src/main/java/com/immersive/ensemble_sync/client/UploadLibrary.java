package com.immersive.ensemble_sync.client;

import com.mojang.logging.LogUtils;
import net.minecraft.Util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class UploadLibrary {
    record FileEntry(Path path, String name, String relative, String format) {}

    private final Path directory;
    private List<FileEntry> files = List.of();
    private List<FileEntry> visible = List.of();
    private FileEntry selected;
    private boolean failed;

    UploadLibrary(Path gameDirectory) {
        directory = gameDirectory.resolve("immersive_melodies").toAbsolutePath().normalize();
    }

    void refresh(String query) {
        failed = false;
        try {
            Files.createDirectories(directory);
            try (var paths = Files.walk(directory)) {
                files = paths.filter(Files::isRegularFile).filter(UploadLibrary::supported)
                        .map(path -> new FileEntry(path, path.getFileName().toString(), directory.relativize(path).toString(),
                                extension(path).toUpperCase(Locale.ROOT)))
                        .sorted(Comparator.comparing(FileEntry::relative, String.CASE_INSENSITIVE_ORDER)).toList();
            }
        } catch (IOException | UncheckedIOException | SecurityException error) {
            LogUtils.getLogger().warn("Cannot read local melodies", error);
            failed = true;
            files = List.of();
        }
        search(query);
    }

    void search(String query) {
        String term = query.strip().toLowerCase(Locale.ROOT);
        visible = files.stream().filter(file -> file.relative().toLowerCase(Locale.ROOT).contains(term)).toList();
        if (selected != null && !visible.contains(selected)) selected = null;
    }

    private static String extension(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static boolean supported(Path path) {
        return switch (extension(path)) {
            case "mid", "midi", "abc" -> true;
            default -> false;
        };
    }

    void openFolder() {
        Util.getPlatform().openFile(directory.toFile());
    }

    boolean failed() { return failed; }
    List<FileEntry> visible() { return visible; }
    FileEntry selected() { return selected; }
    void select(int index) { selected = visible.get(index); }
}
