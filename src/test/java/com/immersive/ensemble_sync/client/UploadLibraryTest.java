package com.immersive.ensemble_sync.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UploadLibraryTest {
    @Test
    void 文件格式与子目录搜索(@TempDir Path game) throws IOException {
        UploadLibrary library = new UploadLibrary(game);
        library.refresh("");
        Path root = game.resolve("immersive_melodies");
        Path nested = Files.createDirectories(root.resolve("Duet"));
        Files.createFile(root.resolve("a.MID"));
        Files.createFile(root.resolve("b.midi"));
        Files.createFile(root.resolve("unrelated.txt"));
        Files.createFile(nested.resolve("c.abc"));
        library.refresh("");
        assertFalse(library.failed());
        assertEquals(List.of("a.MID", "b.midi", "c.abc"), library.visible().stream().map(UploadLibrary.FileEntry::name).toList());
        library.search("duet");
        assertEquals(1, library.visible().size());
        library.select(0);
        assertEquals(nested.resolve("c.abc"), library.selected().path());
        library.search("b.midi");
        assertNull(library.selected());
    }

    @Test
    void 刷新后移除失效选择(@TempDir Path game) throws IOException {
        UploadLibrary library = new UploadLibrary(game);
        Path original = Files.createFile(Files.createDirectories(game.resolve("immersive_melodies")).resolve("first.mid"));
        library.refresh("");
        library.select(0);
        library.refresh("");
        assertEquals(original, library.selected().path());
        Files.move(original, original.resolveSibling("second.mid"));
        library.refresh("");
        assertNull(library.selected());
        assertEquals("second.mid", library.visible().getFirst().name());
    }
}
