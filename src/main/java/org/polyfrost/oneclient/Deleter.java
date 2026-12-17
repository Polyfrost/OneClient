package org.polyfrost.oneclient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;

public final class Deleter {
    private static final int TRIES = 4;
    private static final String NONE = "-";

    private interface Step {
        void run() throws IOException;
    }

    public static void main(String[] args) throws InterruptedException {
        long pid = Long.parseLong(args[0]);
        Path log = Path.of(args[1]);
        ProcessHandle.of(pid).ifPresent(game -> {
            log(log, "Waiting for game process " + pid + " to exit");
            game.onExit().join();
        });

        for (int i = 2; i + 2 < args.length; i += 3) {
            String delete = args[i];
            String staged = args[i + 1];
            String dest = args[i + 2];
            if (!delete.equals(NONE) && !retry(log, "delete " + delete, () -> Files.deleteIfExists(Path.of(delete)))) {
                continue;
            }
            if (!staged.equals(NONE) && Files.exists(Path.of(staged))) {
                retry(log, "move " + staged + " to " + dest, () -> {
                    Files.createDirectories(Path.of(dest).getParent());
                    Files.move(Path.of(staged), Path.of(dest), StandardCopyOption.REPLACE_EXISTING);
                });
            }
        }
        log(log, "Done");
    }

    private static boolean retry(Path log, String what, Step step) throws InterruptedException {
        for (int tries = 1; ; tries++) {
            try {
                step.run();
                log(log, "Did " + what);
                return true;
            } catch (IOException e) {
                if (tries >= TRIES) {
                    log(log, "Gave up trying to " + what + ": " + e);
                    return false;
                }
                log(log, "Could not " + what + " (" + e + "), trying again in " + tries + "s");
                Thread.sleep(1000L * tries);
            }
        }
    }

    private static void log(Path log, String line) {
        System.out.println(line);
        try {
            Files.writeString(log, LocalTime.now() + " " + line + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }
}
