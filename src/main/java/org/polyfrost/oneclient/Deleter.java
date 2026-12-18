package org.polyfrost.oneclient;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class Deleter {
    static final String DIR = ".bundleupdater";
    static final String STAGING = "staging";
    static final String LIST = "pending.txt";
    private static final int TRIES = 4;
    private static final String NONE = "-";

    record Pending(String expect, String want) {
    }

    interface Step {
        void run() throws IOException;
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        long pid = Long.parseLong(args[0]);
        Path game = Path.of(args[1]);
        Path log = game.resolve(DIR).resolve("deleter.log");
        Path list = game.resolve(DIR).resolve(LIST);
        ProcessHandle.of(pid).ifPresent(running -> {
            log(log, "Waiting for game process " + pid + " to exit");
            running.onExit().join();
        });

        Map<String, Pending> left = read(list);
        finish(game, left, path -> !left.equals(read(list)), TRIES, line -> log(log, line), () -> write(list, left));
        log(log, "Done");
    }

    static void finish(Path game, Map<String, Pending> left, Predicate<Path> locked, int tries, Consumer<String> log, Step saved)
        throws InterruptedException {
        Set<Path> prepared = new HashSet<>();
        try {
            boolean modsReady = prepare(game, left, locked, prepared, log);
            List<String> order = left.keySet().stream().filter(path -> modsReady || !inMods(path))
                .sorted(Comparator.comparingInt(path -> rank(left.get(path)))).toList();
            for (String path : order) {
                Pending next = left.get(path);
                if (next == null) continue;
                boolean waits = waits(left, path, next);
                String what = (next.want() == null ? "delete " : "write ") + path;
                for (int attempt = 1; ; attempt++) {
                    try {
                        boolean ours = settle(game, path, next, waits ? file -> true : locked, prepared);
                        log.accept(ours ? "Did " + what : "Did not " + what + ": it was changed by hand");
                        left.remove(path);
                        if (!ours && next.want() != null) left.values().removeIf(p -> next.want().equals(p.expect()));
                        saved.run();
                        break;
                    } catch (IOException e) {
                        if (waits || attempt >= tries) {
                            log.accept("Gave up trying to " + what + ": " + e);
                            break;
                        }
                        log.accept("Could not " + what + " (" + e + "), trying again in " + attempt + "s");
                        Thread.sleep(1000L * attempt);
                    }
                }
            }
        } finally {
            prepared.forEach(Deleter::deleteQuietly);
        }
    }

    private static boolean prepare(Path game, Map<String, Pending> left, Predicate<Path> locked, Set<Path> prepared, Consumer<String> log) {
        try {
            for (Map.Entry<String, Pending> entry : left.entrySet()) {
                Pending next = entry.getValue();
                Path file = game.resolve(entry.getKey());
                if (!inMods(entry.getKey()) || next.want() == null || locked.test(file)) continue;
                String disk = sha1(file);
                if (Objects.equals(disk, next.want()) || !Objects.equals(disk, next.expect())) continue;
                Path temp = temp(file);
                prepared.add(temp);
                Files.createDirectories(file.getParent());
                Files.copy(staged(game, next.want()), temp, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException e) {
            log.accept("Could not copy every new file into mods, so mods stays as it is: " + e);
            prepared.forEach(Deleter::deleteQuietly);
            prepared.clear();
            return false;
        }
    }

    private static boolean inMods(String path) {
        return path.startsWith("mods/");
    }

    private static Path temp(Path file) {
        return file.resolveSibling(file.getFileName() + ".oneclient-tmp");
    }

    private static Path staged(Path game, String sha1) {
        return game.resolve(DIR).resolve(STAGING).resolve(sha1);
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }

    private static int rank(Pending next) {
        return next.want() == null ? 2 : next.expect() == null ? 0 : 1;
    }

    static boolean waits(Map<String, Pending> left, String path, Pending next) {
        Path folder = Path.of(path).getParent();
        return left.entrySet().stream().anyMatch(e -> e.getValue().want() != null && rank(e.getValue()) < rank(next)
            && Objects.equals(Path.of(e.getKey()).getParent(), folder));
    }

    static boolean settle(Path game, String path, Pending next, Predicate<Path> locked, Set<Path> prepared) throws IOException {
        Path file = game.resolve(path);
        String disk = sha1(file);
        if (Objects.equals(disk, next.want())) return true;
        if (!Objects.equals(disk, next.expect())) return false;
        if (locked.test(file)) throw new IOException("has to wait");
        if (next.want() == null) {
            Files.delete(file);
            return true;
        }
        Files.createDirectories(file.getParent());
        Path temp = temp(file);
        try {
            if (!prepared.contains(temp) || !Files.exists(temp)) Files.copy(staged(game, next.want()), temp, StandardCopyOption.REPLACE_EXISTING);
            move(temp, file);
        } finally {
            Files.deleteIfExists(temp);
        }
        return true;
    }

    static void write(Path list, Map<String, Pending> pending) throws IOException {
        StringBuilder lines = new StringBuilder();
        pending.forEach((path, p) -> lines.append(p.expect() == null ? NONE : p.expect()).append(' ')
            .append(p.want() == null ? NONE : p.want()).append(' ').append(path).append('\n'));
        Path temp = list.resolveSibling(LIST + ".tmp");
        Files.writeString(temp, lines);
        move(temp, list);
    }

    static Map<String, Pending> read(Path list) {
        Map<String, Pending> pending = new TreeMap<>();
        try {
            for (String line : Files.readAllLines(list)) {
                String[] parts = line.split(" ", 3);
                pending.put(parts[2], new Pending(parts[0].equals(NONE) ? null : parts[0], parts[1].equals(NONE) ? null : parts[1]));
            }
        } catch (IOException e) {
            return new TreeMap<>();
        }
        return pending;
    }

    static void move(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static String sha1(Path path) throws IOException {
        if (!Files.exists(path)) return null;
        MessageDigest digest = digest();
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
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
