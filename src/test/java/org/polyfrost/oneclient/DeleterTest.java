package org.polyfrost.oneclient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeleterTest {
    @Test
    void swapsOnlyOnceTheOldFileIsGone(@TempDir Path dir) throws Exception {
        Process game = new ProcessBuilder("sleep", "1").start();
        Path old = Files.writeString(dir.resolve("old.jar"), "old");
        Path staged = Files.writeString(dir.resolve("staged"), "new");
        Path dest = dir.resolve("mods/new.jar");
        Path locked = Files.createDirectories(dir.resolve("locked.jar"));
        Files.writeString(locked.resolve("x"), "x");
        Path blockedStaged = Files.writeString(dir.resolve("blocked"), "blocked");
        Path blockedDest = dir.resolve("mods/blocked.jar");
        Path removeOnly = Files.writeString(dir.resolve("gone.jar"), "gone");

        Deleter.main(new String[]{
            String.valueOf(game.pid()), dir.resolve("deleter.log").toString(),
            old.toString(), staged.toString(), dest.toString(),
            locked.toString(), blockedStaged.toString(), blockedDest.toString(),
            removeOnly.toString(), "-", "-",
        });

        assertFalse(game.isAlive());
        assertFalse(Files.exists(old));
        assertEquals("new", Files.readString(dest));
        assertTrue(Files.exists(blockedStaged));
        assertFalse(Files.exists(blockedDest));
        assertFalse(Files.exists(removeOnly));
    }
}
