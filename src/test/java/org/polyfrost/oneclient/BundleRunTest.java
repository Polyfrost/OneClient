package org.polyfrost.oneclient;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.loader.api.Version;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.polyfrost.oneclient.Deleter.Pending;
import org.polyfrost.oneclient.Planner.Tracked;
import org.polyfrost.oneclient.api.BundleService.Choice;
import org.polyfrost.oneclient.api.BundleService.Dependent;
import org.polyfrost.oneclient.api.BundleService.FileView;
import org.polyfrost.oneclient.api.BundleService.Leaving;
import org.polyfrost.oneclient.api.BundleService.Notice;
import org.polyfrost.oneclient.api.BundleService.Notice.Kind;
import org.polyfrost.oneclient.api.BundleService.Snapshot;
import org.polyfrost.oneclient.api.BundleService.UpdateMode;
import org.polyfrost.oneclient.api.BundleService.UserUpdate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BundleRunTest {
    private static final String MC = "1.21.1";
    private static final String BUNDLE = "Test Bundle";
    private static final String CATALOG = "/oneclient/bundles/stable/metadata.json";

    @TempDir
    Path game;
    private HttpServer server;
    private String base;
    private final Map<String, byte[]> routes = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    private volatile String etag = "\"v1\"";
    private final Map<String, Runnable> duringDownload = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            exchange.getRequestBody().readAllBytes();
            hits.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
            byte[] body = routes.get(path);
            duringDownload.getOrDefault(path, () -> { }).run();
            if (path.equals(CATALOG) && body != null) {
                if (etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                    exchange.sendResponseHeaders(304, -1);
                    exchange.close();
                    return;
                }
                exchange.getResponseHeaders().set("ETag", etag);
            }
            if (body == null && path.startsWith("/v2/version_files")) body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
            if (body != null) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        JsonObject config = new JsonObject();
        config.addProperty("metaUrl", base);
        Files.createDirectories(game.resolve("config"));
        Files.writeString(game.resolve("config/bundleupdater.json"), config.toString());
        Files.createDirectories(game.resolve(".bundleupdater"));
        Files.writeString(game.resolve(".bundleupdater/state.json"), "{\"onboarded\":true}");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private BundleUpdater updater() {
        return updater(MC);
    }

    private BundleUpdater updater(String mc) {
        BundleUpdater updater = new BundleUpdater(game, game.resolve("config/bundleupdater.json"), mc, base);
        assertTrue(updater.load());
        return updater;
    }

    private BundleUpdater run(boolean force) throws Exception {
        BundleUpdater updater = updater();
        updater.run(force);
        return updater;
    }

    private static byte[] jar(String id, String version) throws IOException {
        return jar(id, version, "");
    }

    private static byte[] jar(String id, String version, String extra, byte[]... nested) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            StringBuilder jars = new StringBuilder();
            for (int i = 0; i < nested.length; i++) {
                zip.putNextEntry(new ZipEntry("META-INF/jars/" + i + ".jar"));
                zip.write(nested[i]);
                jars.append(i == 0 ? "" : ",").append("{\"file\":\"META-INF/jars/").append(i).append(".jar\"}");
            }
            zip.putNextEntry(new ZipEntry("fabric.mod.json"));
            zip.write(("{\"id\":\"" + id + "\",\"version\":\"" + version + "\"" + extra + ",\"jars\":[" + jars + "]}").getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private static String depends(String... ids) {
        return Stream.of(ids).map(id -> "\"" + id + "\":\"*\"").collect(Collectors.joining(",", ",\"depends\":{", "}"));
    }

    private static String sha1(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
    }

    private record Shipped(String path, String id, byte[] bytes, boolean serve, String project, boolean named, boolean enabled) {
        Shipped(String path, String id, byte[] bytes, boolean serve) {
            this(path, id, bytes, serve, null, true);
        }

        Shipped(String path, String id, byte[] bytes, boolean serve, String project, boolean named) {
            this(path, id, bytes, serve, project, named, true);
        }
    }

    private static Shipped mod(String name, byte[] bytes) {
        return new Shipped("mods/" + name + ".jar", name, bytes, true);
    }

    private void publish(String archiveName, Shipped... files) throws Exception {
        publish(Map.of(archiveName, BUNDLE), files);
    }

    private void publish(Map<String, String> bundlesByArchive, Shipped... files) throws Exception {
        JsonArray entries = new JsonArray();
        for (Shipped file : files) {
            String url = base + "/files/" + sha1(file.bytes());
            if (file.serve()) routes.put("/files/" + sha1(file.bytes()), file.bytes());
            JsonObject entry = new JsonObject();
            entry.addProperty("path", file.path());
            JsonObject hashes = new JsonObject();
            hashes.addProperty("sha1", sha1(file.bytes()));
            entry.add("hashes", hashes);
            JsonArray downloads = new JsonArray();
            downloads.add(url);
            if (file.project() != null) downloads.add("https://cdn.modrinth.com/data/" + file.project() + "/versions/v/" + file.id() + ".jar");
            entry.add("downloads", downloads);
            entry.addProperty("fileSize", file.bytes().length);
            entry.addProperty("enabled", file.enabled());
            entry.addProperty("id", file.id());
            if (file.named()) {
                JsonObject overrides = new JsonObject();
                overrides.addProperty("name", file.id() + " name");
                JsonArray authors = new JsonArray();
                authors.add("Someone");
                overrides.add("authors", authors);
                entry.add("overrides", overrides);
            }
            entries.add(entry);
        }
        JsonArray fabric = new JsonArray();
        for (Map.Entry<String, String> bundle : bundlesByArchive.entrySet()) {
            JsonObject index = new JsonObject();
            index.addProperty("name", bundle.getValue());
            index.addProperty("category", "Performance");
            index.addProperty("enabled", true);
            index.add("files", entries);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("modrinth.index.json"));
                zip.write(index.toString().getBytes(StandardCharsets.UTF_8));
            }
            byte[] archive = bytes.toByteArray();
            routes.put("/archives/" + bundle.getKey(), archive);

            JsonObject bundleRef = new JsonObject();
            bundleRef.addProperty("path", "/archives/" + bundle.getKey());
            bundleRef.addProperty("sha1", sha1(archive));
            fabric.add(bundleRef);
        }
        JsonObject loaders = new JsonObject();
        loaders.add(UserModUpdater.LOADER, fabric);
        JsonObject versions = new JsonObject();
        versions.add(MC, loaders);
        JsonObject catalog = new JsonObject();
        catalog.add("versions", versions);
        routes.put(CATALOG, catalog.toString().getBytes(StandardCharsets.UTF_8));
    }

    private Path mods(String name) {
        return game.resolve("mods").resolve(name);
    }

    private int hits(String path) {
        AtomicInteger count = hits.get(path);
        return count == null ? 0 : count.get();
    }

    @Test
    void aFailedDownloadAppliesNothing() throws Exception {
        byte[] a = jar("a", "1"), b = jar("b", "1"), old = jar("old", "1");
        publish("one.mrpack", mod("a", a), new Shipped("mods/b.jar", "b", b, false));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("old.jar"), old);
        State seeded = new State();
        seeded.onboarded = true;
        seeded.files.put("mods/old.jar", new Tracked(BUNDLE, "e:ext:old", sha1(old)));
        Files.createDirectories(game.resolve(".bundleupdater"));
        Files.writeString(game.resolve(".bundleupdater/state.json"), new Gson().toJson(seeded));

        BundleUpdater updater = run(true);
        assertFalse(Files.exists(mods("a.jar")), "nothing installs while another file failed");
        assertTrue(Files.exists(mods("old.jar")), "nothing is removed either");
        assertEquals(List.of("mods/old.jar"), List.copyOf(updater.state.files.keySet()));

        routes.put("/files/" + sha1(b), b);
        updater = run(true);
        assertTrue(Files.exists(mods("a.jar")));
        assertTrue(Files.exists(mods("b.jar")));
        assertFalse(Files.exists(mods("old.jar")));
    }

    @Test
    void theCatalogIsKeptOnlyOnceEveryArchiveLoads() throws Exception {
        byte[] a = jar("a", "1"), x = jar("x", "1");
        publish("one.mrpack", mod("a", a));
        run(true);
        assertEquals("\"v1\"", Files.readString(game.resolve(".bundleupdater/metadata.etag")));

        publish("two.mrpack", mod("a", a), mod("x", x));
        byte[] archive = routes.remove("/archives/two.mrpack");
        etag = "\"v2\"";
        BundleUpdater updater = run(true);
        assertEquals("\"v1\"", Files.readString(game.resolve(".bundleupdater/metadata.etag")), "a failed archive keeps the old ETag");
        assertFalse(Files.exists(mods("x.jar")));
        assertTrue(Files.exists(mods("a.jar")), "the previous catalog stays in use");
        assertEquals(1, updater.state.files.size());

        routes.put("/archives/two.mrpack", archive);
        run(true);
        assertEquals("\"v2\"", Files.readString(game.resolve(".bundleupdater/metadata.etag")));
        assertTrue(Files.exists(mods("x.jar")));
    }

    @Test
    void theCatalogIsCheckedAtMostEveryFifteenMinutesUnlessForced() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        run(false);
        assertEquals(1, hits(CATALOG));
        BundleUpdater updater = run(false);
        assertEquals(1, hits(CATALOG), "a check under 15 minutes ago is not repeated");
        assertEquals(1, updater.snapshot(false).bundles().size(), "the cached catalog still loads");
        run(true);
        assertEquals(2, hits(CATALOG), "checking now skips the throttle");
    }

    @Test
    void anOlderCopyTheUserAddedIsSwitchedOff() throws Exception {
        publish("one.mrpack", mod("sodium", jar("sodium", "0.6.0")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("my-sodium.jar"), jar("sodium", "0.5.0"));

        run(true);
        assertTrue(Files.exists(mods("sodium.jar")));
        assertFalse(Files.exists(mods("my-sodium.jar")));
        assertTrue(Files.exists(mods("my-sodium.jar.disabled")));
    }

    @Test
    void aSameOrNewerCopyTheUserAddedWins() throws Exception {
        byte[] shipped = jar("sodium", "0.6.0");
        publish("one.mrpack", mod("sodium", shipped));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("my-sodium.jar"), jar("sodium", "0.7.0"));

        run(true);
        assertFalse(Files.exists(mods("sodium.jar")));
        assertTrue(Files.exists(mods("my-sodium.jar")));
        run(false);
        assertEquals(1, hits("/files/" + sha1(shipped)), "the losing jar is not downloaded again on every launch");
    }

    private void serveVersions(byte[] shipped, byte[] mine, String minePublished) throws Exception {
        routes.put("/v2/version_files", ("{\"" + sha1(shipped) + "\":{\"id\":\"shipped\",\"project_id\":\"SOD\",\"version_number\":\"1\","
            + "\"date_published\":\"2025-03-01T00:00:00Z\"},\"" + sha1(mine) + "\":{\"id\":\"mine\",\"project_id\":\"SOD\",\"version_number\":\"2\","
            + "\"date_published\":\"" + minePublished + "\"}}").getBytes(StandardCharsets.UTF_8));
    }

    private byte[] publishSodium() throws Exception {
        byte[] shipped = jar("sodium", "0.6.0");
        publish("one.mrpack", new Shipped("mods/sodium-0.6.0.jar", "sodium", shipped, true, "SOD", true));
        Files.createDirectories(game.resolve("mods"));
        return shipped;
    }

    @Test
    void aNewerModrinthCopyWinsWithoutDownloadingTheBundles() throws Exception {
        byte[] shipped = publishSodium(), mine = jar("sodium", "0.7.0");
        serveVersions(shipped, mine, "2025-06-01T00:00:00Z");
        Files.write(mods("sodium-0.7.0.jar"), mine);

        BundleUpdater updater = run(true);
        assertArrayEquals(mine, Files.readAllBytes(mods("sodium-0.7.0.jar")));
        assertFalse(Files.exists(mods("sodium-0.6.0.jar")));
        assertEquals(Map.of(), updater.state.files);
        assertEquals(0, hits("/files/" + sha1(shipped)));

        updater.config.bundles.put(BUNDLE, false);
        updater.run(false);
        assertTrue(Files.exists(mods("sodium-0.7.0.jar")), "switching the bundle off leaves the user's jar");
    }

    @Test
    void anOlderModrinthCopyIsSwitchedOffNotDeleted() throws Exception {
        byte[] mine = jar("sodium", "0.5.0");
        serveVersions(publishSodium(), mine, "2025-01-01T00:00:00Z");
        Files.write(mods("sodium-0.5.0.jar"), mine);

        run(true);
        assertTrue(Files.exists(mods("sodium-0.6.0.jar")));
        assertFalse(Files.exists(mods("sodium-0.5.0.jar")));
        assertArrayEquals(mine, Files.readAllBytes(mods("sodium-0.5.0.jar.disabled")));
    }

    @Test
    void theUsersOwnVersionIsLeftAloneBeforeOnboarding() throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] mine = jar("sodium", "0.5.0");
        serveVersions(publishSodium(), mine, "2025-01-01T00:00:00Z");
        Files.write(mods("sodium-0.5.0.jar"), mine);

        assertEquals(Map.of(), run(true).state.files);
        assertArrayEquals(mine, Files.readAllBytes(mods("sodium-0.5.0.jar")));
        assertFalse(Files.exists(mods("sodium-0.6.0.jar")));
    }

    @Test
    void aSwapSavedByAnOlderVersionCompletesOnce() throws Exception {
        byte[] a = jar("a", "1"), old = jar("a", "0");
        publish("one.mrpack", mod("a", a));
        run(true);
        Path staged = game.resolve(".bundleupdater/staging/next");
        String files = ",\"files\":{\"mods/a.jar\":{\"bundle\":\"" + BUNDLE + "\",\"key\":\"e:ext:a\",\"sha1\":\"" + sha1(a) + "\"}}";
        for (String hash : List.of("", ",\"sha1\":\"" + sha1(old) + "\"")) {
            String swap = "{\"delete\":\"mods/a.jar\",\"stagedFrom\":\"" + staged + "\",\"moveTo\":\"mods/a.jar\"" + hash + "}";
            seedDeferred(swap, files);
            Files.write(mods("a.jar"), a);
            BundleUpdater updater = run(false);
            assertArrayEquals(a, Files.readAllBytes(mods("a.jar")), "already finished after the exit");
            assertEquals(Map.of(), updater.state.choices);
            assertEquals(Map.of(), updater.state.pending);

            seedDeferred(swap, files);
            Files.createDirectories(staged.getParent());
            Files.write(staged, a);
            Files.write(mods("a.jar"), old);
            updater = run(false);
            assertArrayEquals(a, Files.readAllBytes(mods("a.jar")), "an unfinished swap still completes");
            assertEquals(Map.of(), updater.state.choices);
            Files.deleteIfExists(staged);
        }
    }

    @Test
    void aRenameSavedByAnOlderVersionCompletes() throws Exception {
        byte[] a = jar("a", "1"), mine = jar("mine", "1");
        publish("one.mrpack", mod("a", a));
        run(true);
        Path copy = game.resolve(".bundleupdater/staging/" + sha1(a) + ".rename");
        String files = ",\"choices\":{\"" + BUNDLE + "\":{\"e:ext:a\":\"DISABLED\"}},\"files\":{\"mods/a.jar.disabled\":{\"bundle\":\"" + BUNDLE
            + "\",\"key\":\"e:ext:a\",\"sha1\":\"" + sha1(a) + "\"}}";
        String rename = "{\"delete\":\"mods/a.jar\",\"stagedFrom\":\"" + copy + "\",\"moveTo\":\"mods/a.jar.disabled\"}";
        Files.createDirectories(copy.getParent());
        Files.write(copy, a);
        seedDeferred(rename, files);
        BundleUpdater updater = run(false);
        assertFalse(Files.exists(mods("a.jar")));
        assertArrayEquals(a, Files.readAllBytes(mods("a.jar.disabled")));
        assertEquals(Set.of("mods/a.jar.disabled"), updater.state.files.keySet());

        Files.delete(mods("a.jar.disabled"));
        Files.write(mods("a.jar"), a);
        Files.write(mods("a.jar.disabled"), mine);
        Files.write(copy, a);
        seedDeferred(rename, files);
        run(false);
        assertArrayEquals(a, Files.readAllBytes(mods("a.jar")), "the only copy stays when the new name is taken");
        assertArrayEquals(mine, Files.readAllBytes(mods("a.jar.disabled")));
    }

    private BundleUpdater locked(String... names) {
        BundleUpdater updater = updater();
        Set<Path> held = Stream.of(names).map(this::mods).collect(Collectors.toSet());
        updater.locked = held::contains;
        return updater;
    }

    private void exit(BundleUpdater updater, Predicate<Path> stillLocked) throws Exception {
        Path list = game.resolve(".bundleupdater").resolve(Deleter.LIST);
        Map<String, Pending> left = new TreeMap<>(updater.state.pending);
        Deleter.write(list, left);
        updater.state.pending.clear();
        try {
            Deleter.finish(game, left, stillLocked, 1, line -> { }, () -> Deleter.write(list, left));
        } catch (Killed ignored) {
        }
    }

    private static final class Killed extends RuntimeException {
    }

    private Map<String, String> contents() throws Exception {
        Map<String, String> found = new TreeMap<>();
        if (!Files.isDirectory(game.resolve("mods"))) return found;
        try (Stream<Path> files = Files.list(game.resolve("mods"))) {
            for (Path file : files.toList()) found.put(file.getFileName().toString(), sha1(Files.readAllBytes(file)));
        }
        return found;
    }

    private void choose(BundleUpdater updater, Choice choice) throws Exception {
        updater.choose(BUNDLE, "e:ext:a", choice);
        updater.run(false);
    }

    @Test
    void aLockedModSwitchedOffAndOnAgainStaysOn() throws Exception {
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a));
        run(true);
        BundleUpdater updater = locked("a.jar");
        updater.run(false);
        choose(updater, Choice.DISABLED);
        assertTrue(Files.exists(mods("a.jar")), "still in use");
        assertEquals(Choice.DISABLED, updater.snapshot(false).bundles().get(0).files().get(0).choice());
        choose(updater, Choice.ENABLED);
        assertEquals(Map.of(), updater.state.pending);
        assertEquals(Map.of("a.jar", sha1(a)), contents());
        assertEquals(Set.of("mods/a.jar"), updater.state.files.keySet());
    }

    @Test
    void aBundleSwitchedBackOnKeepsItsLockedJarWithoutDownloading() throws Exception {
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a));
        run(true);
        BundleUpdater updater = locked("a.jar");
        updater.config.bundles.put(BUNDLE, false);
        updater.run(false);
        assertEquals(Map.of("mods/a.jar", new Pending(sha1(a), null)), updater.state.pending);
        routes.remove("/files/" + sha1(a));
        updater.config.bundles.put(BUNDLE, true);
        updater.run(false);
        assertEquals(Map.of(), updater.state.pending);
        assertEquals(Set.of("mods/a.jar"), updater.state.files.keySet());
        assertEquals(Map.of("a.jar", sha1(a)), contents());
    }

    @Test
    void anOlderLockedCopyUnderTheBundlesFileNameIsKeptAsDisabled() throws Exception {
        byte[] shipped = jar("a", "2"), mine = jar("a", "1");
        publish("one.mrpack", mod("a", shipped));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("a.jar"), mine);
        BundleUpdater updater = locked("a.jar");
        updater.run(true);
        updater.run(false);
        exit(updater, path -> false);
        assertEquals(Map.of("a.jar", sha1(shipped), "a.jar.disabled", sha1(mine)), contents());
        updater = run(false);
        assertEquals(Set.of("mods/a.jar"), updater.state.files.keySet());
        assertEquals(Map.of(), updater.state.choices);
    }

    @Test
    void aFileTheUserChangedAfterTheGameClosedStays() throws Exception {
        byte[] a = jar("a", "1"), mine = jar("a", "9");
        publish("one.mrpack", mod("a", a));
        run(true);
        BundleUpdater updater = locked("a.jar");
        choose(updater, Choice.DISABLED);
        exit(updater, path -> false);
        Files.move(mods("a.jar.disabled"), mods("a.jar"));
        updater = run(false);
        assertEquals(Map.of("a.jar", sha1(a)), contents(), "switched back on by hand");

        updater = locked("a.jar");
        choose(updater, Choice.REMOVED);
        updater.state.pending.clear();
        Files.write(mods("a.jar"), mine);
        run(false);
        assertEquals(Map.of("a.jar", sha1(mine)), contents());
    }

    @Test
    void losingTheStagedFilesNeitherDeletesNorBlocksAnything() throws Exception {
        byte[] a = jar("a", "1"), a2 = jar("a", "2");
        publish("one.mrpack", mod("a", a));
        run(true);
        publish("two.mrpack", mod("a", a2));
        etag = "\"v2\"";
        BundleUpdater updater = locked("a.jar");
        updater.run(true);
        assertEquals(Map.of("a.jar", sha1(a)), contents());
        updater.state.pending.clear();
        Files.delete(game.resolve(".bundleupdater/staging/" + sha1(a2)));
        updater = run(false);
        assertEquals(Map.of(), updater.state.pending);
        assertEquals(sha1(a2), contents().get("a.jar"));
        assertEquals(Map.of(), updater.state.choices);
    }

    @Test
    void turningAModBackOnLeavesTheJarTheUserPutThere() throws Exception {
        byte[] a = jar("a", "1"), mine = jar("a", "1", ",\"mine\":1");
        publish("one.mrpack", mod("a", a));
        run(true);
        publish("two.mrpack", mod("a", a), mod("b", jar("b", "1")));
        etag = "\"v2\"";
        BundleUpdater updater = updater();
        updater.locked = path -> true;
        updater.run(true);
        updater.choose(BUNDLE, "e:ext:a", Choice.REMOVED);
        updater.run(false);
        Files.write(mods("a.jar"), mine);
        updater.choose(BUNDLE, "e:ext:a", Choice.ENABLED);
        updater.run(false);
        assertEquals(Set.of("mods/b.jar"), updater.state.files.keySet());

        updater = run(false);
        assertArrayEquals(mine, Files.readAllBytes(mods("a.jar")));
        assertEquals(Map.of(), updater.state.pending);
    }

    private void publishSome(Random random) throws Exception {
        List<Shipped> files = new ArrayList<>();
        for (String id : List.of("a", "b", "c")) {
            if (random.nextInt(5) == 0) continue;
            String version = String.valueOf(1 + random.nextInt(3));
            String name = random.nextBoolean() ? id : id + "-" + version;
            files.add(new Shipped("mods/" + name + ".jar", id, jar(id, version), true));
        }
        files.add(mod("always", jar("always", "1")));
        publish("random.mrpack", files.toArray(Shipped[]::new));
        etag = "\"" + sha1(routes.get(CATALOG)) + "\"";
    }

    private interface Step {
        void run(BundleUpdater updater) throws Exception;
    }

    private List<Step> steps(Random random) {
        List<Step> steps = new ArrayList<>();
        for (int i = random.nextInt(5); i > 0; i--) {
            String key = "e:ext:" + List.of("a", "b", "c").get(random.nextInt(3));
            Choice choice = Choice.values()[random.nextInt(3)];
            boolean on = random.nextBoolean();
            int pick = random.nextInt(1000);
            switch (random.nextInt(6)) {
                case 0 -> steps.add(updater -> updater.config.bundles.put(BUNDLE, on));
                case 1 -> steps.add(updater -> {
                    List<String> jars = contents().keySet().stream()
                        .filter(name -> name.startsWith("mine") && name.endsWith(".jar") && updater.exists("mods/" + name)).toList();
                    if (jars.isEmpty()) return;
                    try {
                        updater.disable(List.of("mods/" + jars.get(pick % jars.size())));
                    } catch (FileAlreadyExistsException ignored) {
                    }
                });
                default -> steps.add(updater -> updater.choose(BUNDLE, key, choice));
            }
        }
        return steps;
    }

    private List<Map<String, String>> whole;

    private void runWhole(BundleUpdater updater, boolean force, String at) throws Exception {
        updater.run(force);
        if (updater.state.pending.keySet().stream().noneMatch(path -> path.startsWith("mods/"))) whole.add(contents());
        else assertEquals(whole.get(whole.size() - 1), contents(), at + ": a run that waits leaves mods as the last whole run did");
    }

    private BundleUpdater play(List<Step> steps, boolean runEachStep, boolean locks, boolean everything, String at) throws Exception {
        BundleUpdater updater = updater();
        whole = new ArrayList<>(List.of(contents()));
        if (locks) {
            Set<Path> held = new HashSet<>();
            for (String name : contents().keySet()) held.add(mods(name));
            updater.locked = path -> everything || held.contains(path);
        }
        runWhole(updater, true, at);
        for (Step step : steps) {
            step.run(updater);
            updater.save();
            updater.saveConfig();
            if (runEachStep) runWhole(updater, false, at);
        }
        runWhole(updater, false, at);
        return updater;
    }

    private void sameFolderWithAndWithoutLocks(Path root, long seed) throws Exception {
        Random random = new Random(seed);
        Path free = root.resolve("free" + seed), held = root.resolve("held" + seed);
        for (Path instance : List.of(free, held)) {
            Files.createDirectories(instance.resolve("mods"));
            Files.createDirectories(instance.resolve(".bundleupdater"));
            Files.createDirectories(instance.resolve("config"));
            Files.copy(root.resolve("config/bundleupdater.json"), instance.resolve("config/bundleupdater.json"));
            Files.copy(root.resolve(".bundleupdater/state.json"), instance.resolve(".bundleupdater/state.json"));
        }
        Set<String> mine = new HashSet<>();
        publishSome(random);
        for (int launch = 0; launch < 7; launch++) {
            String at = "seed " + seed + " launch " + launch;
            if (random.nextInt(3) == 0) publishSome(random);
            List<Step> steps = steps(random);
            int helper = launch == 6 ? 3 : random.nextInt(5);
            if (helper == 0) steps = steps.subList(0, random.nextInt(steps.size() + 1));
            game = free;
            boolean runEachStep = random.nextInt(3) > 0;
            play(steps, runEachStep, false, false, at);
            Map<String, String> wanted = contents();

            game = held;
            BundleUpdater session = play(steps, runEachStep, true, random.nextInt(4) == 0, at);
            if (helper == 0) {
                session.state.pending.clear();
                assertTrue(whole.contains(contents()), at + ": killed, mods is the session's start or a whole run's result");
            } else if (helper == 1) {
                int[] left = {random.nextInt(4)};
                exit(session, path -> {
                    if (left[0]-- == 0) throw new Killed();
                    return false;
                });
            } else if (helper == 2) {
                int every = 2 + random.nextInt(2);
                exit(session, path -> Math.floorMod(path.getFileName().toString().hashCode(), every) == 0);
            } else {
                exit(session, path -> false);
                assertEquals(wanted, contents(), at);
            }
            Map<String, String> actual = contents();
            assertTrue(wanted.values().containsAll(mine), at + " kept the user's files");
            assertTrue(actual.values().containsAll(mine), at + " kept the user's files while locked");

            for (int edits = random.nextInt(3); edits > 0; edits--) {
                List<String> names = new ArrayList<>(new TreeSet<>(Stream.of("a.jar", "a.jar.disabled", "b-2.jar", "c.jar", "mine.jar", "mine2.jar").toList()));
                names.addAll(wanted.keySet());
                String name = names.get(random.nextInt(names.size()));
                String other = names.get(random.nextInt(names.size()));
                String there = wanted.get(name);
                boolean same = there != null && there.equals(actual.get(name));
                switch (random.nextInt(4)) {
                    case 0 -> {
                        if (!same) continue;
                        for (Path instance : List.of(free, held)) Files.delete(instance.resolve("mods").resolve(name));
                        wanted.remove(name);
                        actual.remove(name);
                        if (!wanted.containsValue(there)) mine.remove(there);
                    }
                    case 1 -> {
                        if (!same || wanted.containsKey(other) || actual.containsKey(other)) continue;
                        for (Path instance : List.of(free, held)) {
                            Files.move(instance.resolve("mods").resolve(name), instance.resolve("mods").resolve(other));
                        }
                        wanted.remove(name);
                        actual.remove(name);
                        wanted.put(other, there);
                        actual.put(other, there);
                    }
                    default -> {
                        if (there != null && !there.equals(actual.get(name)) && actual.containsValue(there)) continue;
                        String id = List.of("a", "b", "c", "mine").get(random.nextInt(4));
                        byte[] bytes = jar(id, String.valueOf(random.nextInt(5)), ",\"unique\":" + random.nextLong());
                        for (Path instance : List.of(free, held)) Files.write(instance.resolve("mods").resolve(name), bytes);
                        wanted.put(name, sha1(bytes));
                        actual.put(name, sha1(bytes));
                        mine.add(sha1(bytes));
                        mine.retainAll(wanted.values());
                    }
                }
            }
        }
        Map<String, State> ends = new HashMap<>();
        for (Path instance : List.of(free, held)) {
            game = instance;
            ends.put(instance.getFileName().toString(), run(false).state);
        }
        State a = ends.get("free" + seed), b = ends.get("held" + seed);
        game = free;
        Map<String, String> wanted = contents();
        game = held;
        assertEquals(wanted, contents(), "seed " + seed + " at the end");
        assertEquals(a.files, b.files, "seed " + seed);
        assertEquals(a.choices, b.choices, "seed " + seed);
        assertEquals(Map.of(), b.pending, "seed " + seed);
    }

    @Test
    void lockedFilesEndUpLikeUnlockedOnes() throws Exception {
        Path root = game;
        for (long seed = 0; seed < Long.getLong("oneclient.seeds", 60); seed++) sameFolderWithAndWithoutLocks(root, seed);
    }

    private void seedDeferred(String entry) throws IOException {
        seedDeferred(entry, "");
    }

    private void seedDeferred(String entry, String more) throws IOException {
        Files.writeString(game.resolve(".bundleupdater/state.json"), "{\"onboarded\":true" + more + ",\"deferred\":[" + entry + "]}");
    }

    @Test
    void aLateDeleteLeavesAJarTheUserPutThere() throws Exception {
        byte[] old = jar("old", "1"), mine = jar("old", "2");
        publish("one.mrpack", mod("a", jar("a", "1")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("old.jar"), mine);
        seedDeferred("{\"delete\":\"mods/old.jar\",\"sha1\":\"" + sha1(old) + "\"}");
        assertEquals(Map.of(), run(true).state.pending);
        assertArrayEquals(mine, Files.readAllBytes(mods("old.jar")));

        seedDeferred("{\"delete\":\"mods/old.jar\",\"sha1\":\"" + sha1(mine) + "\"}");
        run(true);
        assertFalse(Files.exists(mods("old.jar")), "the jar that was meant still goes");
    }

    @Test
    void aLateDeleteSavedWithoutAHashStillRuns() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("old.jar"), jar("old", "1"));
        seedDeferred("{\"delete\":\"mods/old.jar\"}");
        BundleUpdater updater = run(true);
        assertTrue(updater.state.onboarded);
        assertEquals(Map.of(), updater.state.pending);
        assertFalse(Files.readString(game.resolve(".bundleupdater/state.json")).contains("deferred"));
        assertFalse(Files.exists(mods("old.jar")));
    }

    @Test
    void aNewJarWaitsForALockedRemoval() throws Exception {
        publish("one.mrpack", mod("old", jar("old", "1")), mod("same", jar("same", "1")));
        run(true);
        publish("two.mrpack", mod("new", jar("new", "1", ",\"breaks\":{\"old\":\"*\"}")), mod("same", jar("same", "1")));
        etag = "\"v2\"";
        BundleUpdater updater = locked("old.jar", "same.jar");
        updater.run(true);
        assertEquals(Set.of("old.jar", "same.jar"), contents().keySet(), "killed now, the old set still starts");
        updater = locked("old.jar", "same.jar");
        updater.run(false);
        assertEquals(Set.of("old.jar", "same.jar"), contents().keySet(), "and after the next launch");
        exit(updater, path -> false);
        assertEquals(Set.of("new.jar", "same.jar"), contents().keySet());
    }

    private static String noise(int length) {
        Random random = new Random(length);
        StringBuilder text = new StringBuilder();
        while (text.length() < length) text.append(Long.toHexString(random.nextLong()));
        return text.toString();
    }

    @Test
    void aKilledGameNeverLeavesABigNewJarBesideTheOldJarItBreaks() throws Exception {
        byte[] mine = jar("waypoints", "0.8.1"), waypoints = jar("waypoints", "0.9.2");
        byte[] plus = jar("plus", "2.7.4", ",\"breaks\":{\"waypoints\":\"<0.9.0\"},\"pad\":\"" + noise(40000) + "\"");
        publish("one.mrpack", mod("plus", plus), new Shipped("mods/waypoints-0.9.2.jar", "waypoints", waypoints, true));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("waypoints-0.8.1.jar"), mine);
        BundleUpdater updater = locked("waypoints-0.8.1.jar");
        updater.run(true);
        assertEquals(Map.of("waypoints-0.8.1.jar", sha1(mine)), contents(), "killed now, the old set still starts");
        exit(updater, path -> false);
        assertEquals(Map.of("plus.jar", sha1(plus), "waypoints-0.9.2.jar", sha1(waypoints), "waypoints-0.8.1.jar.disabled", sha1(mine)),
            contents());
    }

    private Map<String, String> aLockedRemovalThenALaterRun(byte[] a, byte[] b) throws Exception {
        publish("one.mrpack", mod("a", a), mod("b", b));
        choose(run(true), Choice.DISABLED);
        Map<String, String> start = contents();
        assertEquals(Set.of("a.jar.disabled", "b.jar"), start.keySet());
        BundleUpdater updater = locked("b.jar");
        updater.choose(BUNDLE, "e:ext:b", Choice.REMOVED);
        updater.run(false);
        assertEquals(start, contents(), "the locked removal waits");
        choose(updater, Choice.ENABLED);
        return start;
    }

    @Test
    void queuedModsChangesStillReachTheExitHelperWhenTheRunFails() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        run(true);
        BundleUpdater updater = updater();
        updater.locked = path -> {
            throw new UncheckedIOException(new IOException("busy"));
        };
        updater.choose(BUNDLE, "e:ext:a", Choice.DISABLED);
        assertThrows(UncheckedIOException.class, () -> updater.run(false));
        assertEquals(Set.of("mods/a.jar", "mods/a.jar.disabled"), updater.state.pending.keySet());
        assertTrue(updater.exitHookAdded, "the exit helper still gets the queue");
    }

    @Test
    void aLaterRunInTheSameSessionWaitsWithTheEarlierOne() throws Exception {
        byte[] a = jar("a", "1"), b = jar("b", "1");
        Map<String, String> start = aLockedRemovalThenALaterRun(a, b);
        assertEquals(start, contents(), "killed now, neither run is half done");
        BundleUpdater updater = updater();
        exit(updater, path -> false);
        assertEquals(Map.of("a.jar", sha1(a)), contents());
    }

    @Test
    void theNextLaunchChangesNothingWhileAnOldJarIsStillLocked() throws Exception {
        byte[] a = jar("a", "1"), b = jar("b", "1");
        Map<String, String> start = aLockedRemovalThenALaterRun(a, b);
        BundleUpdater updater = locked("b.jar");
        updater.run(false);
        assertEquals(start, contents(), "the next launch holds the old jar again");
        assertEquals(Set.of("mods/a.jar", "mods/a.jar.disabled", "mods/b.jar"), updater.state.pending.keySet());

        updater = run(false);
        assertEquals(Map.of("a.jar", sha1(a)), contents(), "a launch with nothing locked does it all");
        assertEquals(Map.of(), updater.state.pending);
    }

    @Test
    void aFailedSwapOntoTheSameNameKeepsTheOldJar() throws Exception {
        byte[] a = jar("a", "1"), a2 = jar("a", "2");
        publish("one.mrpack", mod("a", a));
        run(true);
        publish("two.mrpack", mod("a", a2));
        etag = "\"v2\"";
        BundleUpdater updater = locked("a.jar");
        updater.run(true);
        updater.state.pending.clear();
        assertEquals(Map.of("a.jar", sha1(a)), contents());

        updater = run(true);
        assertEquals(Map.of("a.jar", sha1(a2)), contents());
        assertEquals(Map.of(), updater.state.choices);
    }

    @Test
    void anOlderCopyUnderTheBundlesFileNameIsSwitchedOff() throws Exception {
        byte[] shipped = jar("sodium", "0.6.0"), mine = jar("sodium", "0.5.0");
        publish("one.mrpack", mod("sodium", shipped));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("sodium.jar"), mine);

        BundleUpdater updater = run(true);
        assertArrayEquals(shipped, Files.readAllBytes(mods("sodium.jar")));
        assertArrayEquals(mine, Files.readAllBytes(mods("sodium.jar.disabled")));
        assertEquals(Set.of("mods/sodium.jar"), updater.state.files.keySet());
    }

    @Test
    void aNewerOrForeignJarUnderTheBundlesFileNameStays() throws Exception {
        byte[] shipped = jar("sodium", "0.6.0"), other = jar("other", "1");
        publish("one.mrpack", mod("sodium", shipped));
        Files.createDirectories(game.resolve("mods"));
        for (byte[] mine : List.of(jar("sodium", "0.7.0"), other)) {
            Files.write(mods("sodium.jar"), mine);
            BundleUpdater updater = run(true);
            assertArrayEquals(mine, Files.readAllBytes(mods("sodium.jar")));
            assertFalse(Files.exists(mods("sodium.jar.disabled")));
            assertEquals(Map.of(), updater.state.files);
        }
        run(false);
        assertEquals(1, hits("/files/" + sha1(shipped)), "the losing jar is not downloaded again on every launch");
    }

    private Path shaderpack() throws IOException {
        Path pack = game.resolve("shaderpacks/pack.zip");
        Files.createDirectories(pack.getParent());
        return pack;
    }

    @Test
    void aShaderpackThePlayerAlreadyHadSurvivesTheBundleGoingOff() throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] shipped = "shaders".getBytes(StandardCharsets.UTF_8);
        publish("one.mrpack", new Shipped("shaderpacks/pack.zip", "pack", shipped, true), mod("a", jar("a", "1")));
        Path pack = shaderpack();
        Files.write(pack, shipped);

        BundleUpdater updater = run(true);
        updater.config.bundles.put(BUNDLE, false);
        updater.state.onboarded = true;
        updater.run(false);
        assertArrayEquals(shipped, Files.readAllBytes(pack), "declining the bundle at onboarding keeps it");

        updater.config.bundles.put(BUNDLE, true);
        updater.run(false);
        assertTrue(Files.exists(mods("a.jar")));
        updater.config.bundles.put(BUNDLE, false);
        updater.run(false);
        assertFalse(Files.exists(mods("a.jar")));
        assertArrayEquals(shipped, Files.readAllBytes(pack), "switching the bundle off later keeps it");
    }

    @Test
    void thePlayersOwnCopyOfANewShaderpackVersionStaysTheirs() throws Exception {
        byte[] one = "shaders 1".getBytes(StandardCharsets.UTF_8), two = "shaders 2".getBytes(StandardCharsets.UTF_8);
        publish("one.mrpack", new Shipped("shaderpacks/pack-1.zip", "pack", one, true));
        run(true);
        Path mine = game.resolve("shaderpacks/pack-2.zip");
        Files.write(mine, two);

        publish("two.mrpack", new Shipped("shaderpacks/pack-2.zip", "pack", two, true));
        etag = "\"v2\"";
        BundleUpdater updater = run(true);
        assertArrayEquals(two, Files.readAllBytes(mine));
        assertFalse(updater.state.files.containsKey("shaderpacks/pack-2.zip"), "the update does not claim the player's copy");

        updater.config.bundles.put(BUNDLE, false);
        updater.run(false);
        assertArrayEquals(two, Files.readAllBytes(mine), "switching the bundle off keeps it");
    }

    @Test
    void aDifferentFileUnderAShaderpacksNameStaysQuietly() throws Exception {
        byte[] shipped = "shaders".getBytes(StandardCharsets.UTF_8), mine = "mine".getBytes(StandardCharsets.UTF_8);
        publish("one.mrpack", new Shipped("shaderpacks/pack.zip", "pack", shipped, true));
        Path pack = shaderpack();
        Files.write(pack, mine);

        BundleUpdater updater = run(true);
        assertArrayEquals(mine, Files.readAllBytes(pack));
        assertEquals(Map.of(), updater.state.files);

        List<String> logged = new CopyOnWriteArrayList<>();
        Logger logger = (Logger) LogManager.getLogger("BundleUpdater");
        AbstractAppender appender = new AbstractAppender("capture", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                logged.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel("BundleUpdater", Level.ALL);
        try {
            updater.run(false);
            run(false);
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
        assertEquals(List.of(), logged.stream().filter(line -> line.contains("pack.zip")).toList());
        assertArrayEquals(mine, Files.readAllBytes(pack));
        assertEquals(Map.of(), updater.state.files);
        assertEquals(0, hits("/files/" + sha1(shipped)));
    }

    @Test
    void oneClientsOwnDependenciesStayWhenTheirBundleIsSwitchedOff() throws Exception {
        publish("one.mrpack", mod("lib", jar("lib", "1")), mod("a", jar("a", "1")));
        BundleUpdater updater = run(true);
        updater.drainNotices();
        updater.ownDependencies = Set.of("lib");
        updater.config.bundles.put(BUNDLE, false);
        updater.run(false);
        assertTrue(Files.exists(mods("lib.jar")));
        assertFalse(Files.exists(mods("a.jar")));
        assertEquals(Map.of(), updater.state.files);
        assertEquals(List.of(List.of("mods/a.jar")),
            updater.drainNotices().stream().filter(n -> n.kind() == Kind.REMOVED).map(Notice::files).toList());

        updater.config.bundles.put(BUNDLE, true);
        updater.run(false);
        assertEquals(Set.of("mods/lib.jar", "mods/a.jar"), updater.state.files.keySet(), "the bundle takes it back");
    }

    @Test
    void aVersionMissingFromTheCatalogRemovesNothing() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        Map<String, Tracked> files = run(true).state.files;

        BundleUpdater other = updater("1.21");
        other.run(true);
        assertTrue(Files.exists(mods("a.jar")));
        assertEquals(files, other.state.files);
    }

    @Test
    void switchingAFileOffNeverOverwritesAnotherFile() throws Exception {
        byte[] a = jar("a", "1"), other = jar("a", "0");
        publish("one.mrpack", mod("a", a));
        BundleUpdater updater = run(true);
        Files.write(mods("a.jar.disabled"), other);
        Planner.choose(updater.state.choices, BUNDLE, "e:ext:a", Choice.DISABLED);
        updater.run(false);
        assertArrayEquals(a, Files.readAllBytes(mods("a.jar")));
        assertArrayEquals(other, Files.readAllBytes(mods("a.jar.disabled")));

        Files.write(mods("a.jar.disabled"), a);
        updater.run(false);
        assertFalse(Files.exists(mods("a.jar")), "an identical leftover is not in the way");
        assertTrue(Files.exists(mods("a.jar.disabled")));
    }

    @Test
    void aUserUpdateNeverOverwritesAnotherFile() throws Exception {
        byte[] mine = userJar(), other = jar("other", "1");
        serveUserUpdate(mine);
        Files.write(mods("mine-2.jar"), other);
        BundleUpdater updater = run(true);
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertArrayEquals(mine, Files.readAllBytes(mods("mine.jar")));
        assertArrayEquals(other, Files.readAllBytes(mods("mine-2.jar")));
        assertTrue(updater.drainNotices().stream().anyMatch(n -> n.kind() == Kind.FAILED && n.files().equals(List.of("mods/mine.jar"))));
    }

    @Test
    void aJarTheRunSwitchedOffIsOfferedItsUpdateUnderItsNewName() throws Exception {
        byte[] mine = jar("mine", "1");
        publish("one.mrpack", mod("bundled", jar("mine", "1.5")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("mine.jar"), mine);
        serveUserUpdate(mine);

        BundleUpdater updater = run(true);
        assertTrue(Files.exists(mods("mine.jar.disabled")));
        assertEquals(List.of("mods/mine.jar.disabled"), updater.state.userUpdates.stream().map(UserUpdate::path).toList());
    }

    @Test
    void aUserUpdateIsDroppedOnceItsJarChanged() throws Exception {
        byte[] mine = userJar(), replaced = jar("mine", "3");
        serveUserUpdate(mine);

        BundleUpdater updater = run(true);
        Files.write(mods("mine.jar"), replaced);
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertArrayEquals(replaced, Files.readAllBytes(mods("mine.jar")));
        assertFalse(Files.exists(mods("mine-2.jar")));
        assertEquals(List.of(), updater.state.userUpdates);

        Files.write(mods("mine.jar"), mine);
        updater = run(true);
        Files.delete(mods("mine.jar"));
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertFalse(Files.exists(mods("mine-2.jar")), "a deleted mod does not come back");

        Files.write(mods("mine.jar"), mine);
        updater = run(true);
        Files.move(mods("mine.jar"), mods("mine.jar.disabled"));
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertFalse(Files.exists(mods("mine-2.jar")), "a mod switched off does not come back on");
    }

    private void writeDuringDownload(String route, String name, byte[] bytes) {
        duringDownload.put(route, () -> {
            try {
                if (bytes == null) Files.delete(mods(name));
                else Files.write(mods(name), bytes);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private void changedDuringTheDownload(byte[] replacement, Choice choice, Set<String> installed, Shipped... next) throws Exception {
        Shipped same = mod("same", jar("same", "1"));
        publish("one.mrpack", mod("a", jar("a", "1")), same);
        run(true);
        publish("two.mrpack", Stream.concat(Stream.of(same), Stream.of(next)).toArray(Shipped[]::new));
        etag = "\"v2\"";
        writeDuringDownload("/files/" + sha1(next[next.length - 1].bytes()), "a.jar", replacement);
        BundleUpdater updater = updater();
        if (choice != null) updater.choose(BUNDLE, "e:ext:a", choice);
        updater.run(true);

        Map<String, String> wanted = new TreeMap<>(Map.of("same.jar", sha1(same.bytes())));
        if (replacement != null) wanted.put("a.jar", sha1(replacement));
        assertEquals(wanted, contents());

        updater = run(false);
        assertEquals(installed, contents().keySet(), "after the next check");
        if (replacement != null) assertEquals(sha1(replacement), contents().get("a.jar"), "after the next check");
        assertFalse(updater.state.files.containsKey("mods/a.jar"), "the jar is the player's now");
    }

    @Test
    void anUpdateLeavesAJarReplacedDuringTheDownload() throws Exception {
        changedDuringTheDownload(jar("a", "9"), null, Set.of("same.jar", "a.jar"), mod("a", jar("a", "2")));
    }

    @Test
    void anUpdateUnderANewNameLeavesAJarReplacedDuringTheDownload() throws Exception {
        changedDuringTheDownload(jar("a", "9"), null, Set.of("same.jar", "a.jar"), new Shipped("mods/a-2.jar", "a", jar("a", "2"), true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "a-2"})
    void anUpdateDoesNotBringBackAJarDeletedDuringTheDownload(String name) throws Exception {
        changedDuringTheDownload(null, null, Set.of("same.jar"), new Shipped("mods/" + name + ".jar", "a", jar("a", "2"), true));
    }

    @Test
    void aRemovalLeavesAJarReplacedDuringTheDownload() throws Exception {
        changedDuringTheDownload(jar("a", "9"), null, Set.of("same.jar", "a.jar", "b.jar"), mod("b", jar("b", "1")));
    }

    @Test
    void switchingOffLeavesAJarReplacedDuringTheDownload() throws Exception {
        changedDuringTheDownload(jar("a", "9"), Choice.DISABLED, Set.of("same.jar", "a.jar", "b.jar"), mod("a", jar("a", "1")), mod("b", jar("b", "1")));
    }

    @Test
    void aModIsNotInstalledWhenTheModItNeedsWasDeletedDuringTheDownload() throws Exception {
        changedDuringTheDownload(null, null, Set.of("same.jar"), mod("a", jar("a", "2")), mod("b", jar("b", "1", depends("a"))));
    }

    @Test
    void aModWaitsWhenAnOlderCopyOfTheModItNeedsAppearsDuringTheDownload() throws Exception {
        byte[] a = jar("a", "2", "", jar("lib", "1")), b = jar("b", "1", depends("lib")), mine = jar("a", "1");
        publish("one.mrpack", mod("a", a), mod("b", b));
        Files.createDirectories(game.resolve("mods"));
        writeDuringDownload("/files/" + sha1(b), "mine.jar", mine);
        run(true);
        assertEquals(Map.of("mine.jar", sha1(mine)), contents());
        run(false);
        assertEquals(Map.of("a.jar", sha1(a), "b.jar", sha1(b), "mine.jar.disabled", sha1(mine)), contents());
    }

    @Test
    void anUpdateThePlayerAlreadyDownloadedReplacesTheOldJar() throws Exception {
        byte[] a2 = jar("a", "2");
        publish("one.mrpack", mod("a", jar("a", "1")));
        run(true);
        publish("two.mrpack", new Shipped("mods/a-2.jar", "a", a2, true));
        etag = "\"v2\"";
        Files.write(mods("a-2.jar"), a2);
        assertEquals(Set.of("mods/a-2.jar"), run(true).state.files.keySet());
        assertEquals(Map.of("a-2.jar", sha1(a2)), contents());
    }

    @Test
    void aJarThatAppearsDuringTheDownloadIsNotSwitchedOffUntilTheNextCheck() throws Exception {
        byte[] shipped = jar("a", "2"), mine = jar("a", "1");
        publish("one.mrpack", mod("a", shipped));
        Files.createDirectories(game.resolve("mods"));
        writeDuringDownload("/files/" + sha1(shipped), "a.jar", mine);
        run(true);
        assertEquals(Map.of("a.jar", sha1(mine)), contents());
        run(false);
        assertEquals(Map.of("a.jar", sha1(shipped), "a.jar.disabled", sha1(mine)), contents());
    }

    @Test
    void anOlderCopyStaysOnWhenAnotherFileHasTheBundlesName() throws Exception {
        byte[] shipped = jar("a", "2"), mine = jar("a", "1"), other = jar("other", "1");
        publish("one.mrpack", mod("a", shipped));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("mine.jar"), mine);
        Files.write(mods("a.jar"), other);
        run(true);
        assertEquals(Map.of("mine.jar", sha1(mine), "a.jar", sha1(other)), contents());
    }

    @Test
    void anEditedShaderpackIsKeptWithoutDownloadingItsUpdateAgain() throws Exception {
        byte[] two = "shaders 2".getBytes(StandardCharsets.UTF_8), mine = "mine".getBytes(StandardCharsets.UTF_8);
        publish("one.mrpack", new Shipped("shaderpacks/pack.zip", "pack", "shaders 1".getBytes(StandardCharsets.UTF_8), true));
        run(true);
        Files.write(shaderpack(), mine);
        publish("two.mrpack", new Shipped("shaderpacks/pack.zip", "pack", two, true));
        etag = "\"v2\"";
        run(true);
        run(false);
        assertArrayEquals(mine, Files.readAllBytes(shaderpack()));
        assertEquals(1, hits("/files/" + sha1(two)));
    }

    @Test
    void aJarWhoseBundleEntryGetsANewKeyStays() throws Exception {
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a));
        run(true);
        publish("two.mrpack", new Shipped("mods/a.jar", "renamed", a, true));
        etag = "\"v2\"";
        assertEquals(Map.of("mods/a.jar", new Tracked(BUNDLE, "e:ext:renamed", sha1(a))), run(true).state.files);
        assertEquals(Map.of("a.jar", sha1(a)), contents());
    }

    @Test
    void aUserUpdateLeavesAJarReplacedDuringTheDownload() throws Exception {
        byte[] mine = userJar(), replaced = jar("mine", "3");
        serveUserUpdate(mine);
        BundleUpdater updater = run(true);
        writeDuringDownload("/files/mine-2", "mine.jar", replaced);
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertArrayEquals(replaced, Files.readAllBytes(mods("mine.jar")));
        assertFalse(Files.exists(mods("mine-2.jar")));
    }

    @Test
    void aJarRenamedByHandIsFollowed() throws Exception {
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a));
        run(true);
        Files.move(mods("a.jar"), mods("renamed.jar"));

        BundleUpdater updater = run(false);
        assertFalse(Files.exists(mods("a.jar")), "not installed a second time");
        assertEquals(Map.of("mods/renamed.jar", new Tracked(BUNDLE, "e:ext:a", sha1(a))), updater.state.files);
    }

    @Test
    void aJarReplacedByHandBecomesTheUsers() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        run(true);
        byte[] mine = jar("a", "2");
        Files.write(mods("a.jar"), mine);

        BundleUpdater updater = run(false);
        assertArrayEquals(mine, Files.readAllBytes(mods("a.jar")));
        assertEquals(Map.of(), updater.state.files);
        assertEquals(Choice.DISABLED, updater.state.choices.get(BUNDLE).get("e:ext:a"));
        run(false);
        assertArrayEquals(mine, Files.readAllBytes(mods("a.jar")), "the bundle copy does not come back");
    }

    @Test
    void aJarDeletedByHandIsSwitchedOffAndComesBackOnWhenPutBack() throws Exception {
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a));
        run(true);
        Files.delete(mods("a.jar"));

        BundleUpdater updater = run(false);
        assertFalse(Files.exists(mods("a.jar")));
        assertFalse(Files.exists(mods("a.jar.disabled")));
        assertEquals(Choice.DISABLED, updater.state.choices.get(BUNDLE).get("e:ext:a"));
        assertFalse(updater.snapshot(false).bundles().get(0).files().get(0).installed());

        Files.write(mods("a.jar"), a);
        updater = run(false);
        assertEquals(Map.of("mods/a.jar", new Tracked(BUNDLE, "e:ext:a", sha1(a))), updater.state.files);
        assertEquals(Map.of(), updater.state.choices);
    }

    @Test
    void aModIsHeldBackWhileTheModItNeedsIsSwitchedOff() throws Exception {
        byte[] sodium = jar("sodium", "1"), addon = jar("addon", "1", depends("sodium"));
        publish("one.mrpack", new Shipped("mods/sodium.jar", "sodium", sodium, true, "SODIUM", true),
            new Shipped("mods/addon.jar", "addon", addon, true, "ADDON", true), mod("a", jar("a", "1")));
        BundleUpdater updater = updater();
        updater.choose(BUNDLE, "m:modrinth:SODIUM", Choice.DISABLED);
        updater.run(true);
        assertEquals(Set.of("a.jar"), contents().keySet());
        assertTrue(updater.drainNotices().stream().anyMatch(n -> n.kind() == Kind.FAILED && n.message().contains("addon")));

        updater.choose(BUNDLE, "m:modrinth:SODIUM", Choice.ENABLED);
        updater.run(false);
        assertEquals(Set.of("a.jar", "addon.jar", "sodium.jar"), contents().keySet());
    }

    @Test
    void aModNeedingAHeldBackModIsHeldBackToo() throws Exception {
        byte[] lib = jar("lib", "1"), mid = jar("mid", "1", depends("lib")), top = jar("top", "1", depends("mid"));
        publish("one.mrpack", new Shipped("mods/lib.jar", "lib", lib, true, "LIB", true),
            new Shipped("mods/mid.jar", "mid", mid, true, "MID", true),
            new Shipped("mods/top.jar", "top", top, true, "TOP", true), mod("a", jar("a", "1")));
        BundleUpdater updater = updater();
        updater.choose(BUNDLE, "m:modrinth:LIB", Choice.DISABLED);
        updater.run(true);
        assertEquals(Set.of("a.jar"), contents().keySet());
    }

    @Test
    void aBundleEmptiedByHandDoesNotTakeOnNewMods() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        run(true);
        Files.delete(mods("a.jar"));
        run(false);
        publish("two.mrpack", mod("a", jar("a", "1")), mod("b", jar("b", "1")));
        etag = "\"v2\"";
        run(true);
        run(false);
        assertEquals(Set.of(), contents().keySet());
    }

    @Test
    void aUserUpdateSharingALibraryWithABlockedOneStillWaits() throws Exception {
        byte[] mine = serveUpdateNeeding("LIB");
        byte[] other = jar("other", "1"), otherNext = jar("other", "2");
        Files.write(mods("other.jar"), other);
        BundleUpdater updater = onLoader("0.19.5");
        updater.run(true);
        updater.state.userUpdates = List.of(updater.state.userUpdates.get(0),
            new UserUpdate(sha1(other), "mods/other.jar", "modrinth", "O", "Other", "1", "2", "o2"));
        routes.put("/v2/version/o2", version("O", otherNext, "2025-06-01T00:00:00Z", needs("LIB")).getBytes(StandardCharsets.UTF_8));
        serveProject("LIB", version("LIB", jar("lib", "1", loader("\">=0.20.1\"")), "2025-01-01T00:00:00Z", needs()));
        updater.applyUserUpdates(List.of(sha1(mine), sha1(other)));
        assertEquals(Set.of("a.jar", "mine.jar", "other.jar"), contents().keySet());
    }

    @Test
    void theSnapshotCarriesTheCatalogsDisplayFields() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        Snapshot snapshot = run(true).snapshot(false);
        assertEquals("Performance", snapshot.bundles().get(0).category());
        FileView file = snapshot.bundles().get(0).files().get(0);
        assertEquals("a name", file.name());
        assertEquals(List.of("Someone"), file.authors());
        assertNull(file.icon());
        assertTrue(file.installed());
        assertEquals(Choice.ENABLED, file.choice());
    }

    private static List<String> paths(Leaving leaving) {
        return leaving.dependents().stream().map(Dependent::path).toList();
    }

    @Test
    void whatNeedsAModIsFoundThroughEveryEnabledJar() throws Exception {
        publish("one.mrpack",
            mod("lib", jar("lib", "1", ",\"provides\":[\"lib-alias\"]", jar("inner", "1", "", jar("deepest", "1")))),
            mod("direct", jar("direct", "1", ",\"name\":\"Direct Mod\"" + depends("lib", "minecraft"))),
            mod("alone", jar("alone", "1", depends("minecraft"))));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("transitive.jar"), jar("transitive", "1", depends("direct")));
        Files.write(mods("alias.jar"), jar("alias", "1", depends("lib-alias")));
        Files.write(mods("nested.jar"), jar("nested", "1", depends("deepest")));
        Files.write(mods("off.jar.disabled"), jar("off", "1", depends("lib")));
        BundleUpdater updater = run(true);

        Leaving leaving = updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED);
        assertEquals(1, leaving.mods());
        assertEquals(Set.of("mods/direct.jar", "mods/transitive.jar", "mods/alias.jar", "mods/nested.jar"), Set.copyOf(paths(leaving)));
        assertTrue(leaving.dependents().contains(new Dependent("mods/direct.jar", "Direct Mod")));
        assertEquals(List.of(), updater.leaving(BUNDLE, "e:ext:alone", Choice.DISABLED).dependents());
        assertEquals(Map.of(), updater.state.choices, "only asking changes nothing");
        assertEquals(Map.of(), updater.state.typeOptOuts);

        leaving = updater.leaving(BUNDLE, null, Choice.DISABLED);
        assertEquals(3, leaving.mods());
        assertEquals(Set.of("mods/transitive.jar", "mods/alias.jar", "mods/nested.jar"), Set.copyOf(paths(leaving)), "the bundle's own mods go with it");
        updater.ownDependencies = Set.of("lib", "direct");
        assertEquals(List.of(), updater.leaving(BUNDLE, null, Choice.DISABLED).dependents(), "jars OneClient keeps still serve the others");

        Files.write(mods("second.jar"), jar("inner", "1", ",\"provides\":[\"lib\",\"lib-alias\",\"deepest\"]"));
        assertEquals(List.of(), updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED).dependents(), "another enabled jar provides it too");
    }

    @Test
    void deletingAModTakesItFromABundleThatKeepsItOn() throws Exception {
        publish(Map.of("one.mrpack", BUNDLE, "other.mrpack", "Other Bundle"), mod("lib", jar("lib", "1")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("mine.jar"), jar("mine", "1", depends("lib")));
        BundleUpdater updater = run(true);
        updater.state.choices.put("Other Bundle", new TreeMap<>(Map.of("e:ext:lib", Choice.ENABLED)));

        assertEquals(new Leaving(0, List.of()), updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED), "the other bundle keeps it on");
        assertEquals(List.of("mods/mine.jar"), paths(updater.leaving(null, "e:ext:lib", Choice.DISABLED)), "unless it goes off everywhere");
        Leaving leaving = updater.leaving(BUNDLE, "e:ext:lib", Choice.REMOVED);
        assertEquals(1, leaving.mods());
        assertEquals(List.of("mods/mine.jar"), paths(leaving));

        updater.choose(BUNDLE, "e:ext:lib", Choice.REMOVED);
        updater.run(false);
        assertEquals(Set.of("mine.jar"), contents().keySet());
    }

    @Test
    void whatNeedsAModIgnoresHiddenJars() throws Exception {
        publish("one.mrpack", mod("lib", jar("lib", "1")));
        BundleUpdater updater = run(true);
        Files.write(mods(".needs-lib.jar"), jar("hidden", "1", depends("lib")));
        assertEquals(List.of(), updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED).dependents());

        Files.write(mods("mine.jar"), jar("mine", "1", depends("lib")));
        Files.write(mods(".lib-backup.jar"), jar("lib", "2"));
        assertEquals(List.of("mods/mine.jar"), paths(updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED)));
    }

    @Test
    void aHiddenCopyDoesNotReplaceABundledMod() throws Exception {
        byte[] shipped = publishSodium();
        for (byte[] hidden : List.of(shipped, jar("sodium", "0.5.0"), jar("sodium", "0.7.0"))) {
            for (String published : List.of("2025-01-01T00:00:00Z", "2025-06-01T00:00:00Z")) {
                Files.writeString(game.resolve(".bundleupdater/state.json"), "{\"onboarded\":true}");
                Files.deleteIfExists(mods("sodium-0.6.0.jar"));
                Files.write(mods(".backup.jar"), hidden);
                if (hidden != shipped) serveVersions(shipped, hidden, published);
                BundleUpdater updater = run(true);
                assertEquals(Map.of(".backup.jar", sha1(hidden), "sodium-0.6.0.jar", sha1(shipped)), contents());
                assertEquals(Set.of("mods/sodium-0.6.0.jar"), updater.state.files.keySet());
            }
        }
    }

    @Test
    void aHiddenCopySurvivesDeletingTheBundledMod() throws Exception {
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a));
        BundleUpdater updater = run(true);
        Files.write(mods(".backup.jar"), a);
        for (int i = 0; i < 3; i++) {
            choose(updater, Choice.REMOVED);
            assertEquals(Set.of(".backup.jar"), contents().keySet());
            assertEquals(Map.of(BUNDLE, Map.of("e:ext:a", Choice.REMOVED)), updater.state.choices);
        }
    }

    @Test
    void nothingChangesWhileTheLoaderIsTooOld() throws Exception {
        byte[] old = jar("a", "1"), off = jar("off", "1", loader("\">=0.20.1\""));
        publish("one.mrpack", mod("a", old), new Shipped("mods/off.jar", "off", off, true, null, true, false));
        BundleUpdater updater = onLoader("0.19.5");
        updater.run(true);
        assertEquals(Set.of("a.jar"), contents().keySet(), "a mod that is off does not count");

        publish("two.mrpack", mod("a", jar("a", "2", loader("[\"<0.10\",\">=0.20.1\"]"))), mod("b", jar("b", "1")));
        etag = "\"v2\"";
        updater = onLoader("0.19.5");
        updater.run(true);
        assertEquals(Map.of("a.jar", sha1(old)), contents());
        assertTrue(updater.drainNotices().stream()
            .anyMatch(n -> n.kind() == Kind.FAILED && n.message().contains("0.19.5") && n.message().contains(">=0.20.1")));

        updater = onLoader("0.20.1");
        updater.run(false);
        assertEquals(Set.of("a.jar", "b.jar"), contents().keySet());
        assertEquals(List.of(), updater.drainNotices().stream().filter(n -> n.kind() == Kind.FAILED).toList());
    }

    @Test
    void aModIsNotSwitchedOnWhileTheLoaderIsTooOld() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1", loader("\">=0.20\""))));
        run(true);
        BundleUpdater updater = onLoader("0.19.5");
        updater.choose(BUNDLE, "e:ext:a", Choice.DISABLED);
        updater.run(false);
        assertEquals(Set.of("a.jar.disabled"), contents().keySet());
        updater.choose(BUNDLE, "e:ext:a", Choice.ENABLED);
        updater.run(false);
        assertEquals(Set.of("a.jar.disabled"), contents().keySet());
    }

    @Test
    void aUserUpdateWaitsForANewerLoader() throws Exception {
        byte[] mine = userJar();
        serveUserUpdate(mine, jar("mine", "2", loader("\">=0.20\"")));
        BundleUpdater updater = onLoader("0.19.5");
        updater.run(true);
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertArrayEquals(mine, Files.readAllBytes(mods("mine.jar")));
        assertEquals(1, updater.state.userUpdates.size(), "still offered later");
        assertTrue(updater.drainNotices().stream().anyMatch(n -> n.kind() == Kind.FAILED && n.message().contains(">=0.20")));
    }

    @Test
    void aUserUpdateWaitsWhileTheModItNeedsIsSwitchedOff() throws Exception {
        byte[] mine = userJar();
        serveUserUpdate(mine, jar("mine", "2", depends("a")));
        BundleUpdater updater = run(true);
        updater.choose(BUNDLE, "e:ext:a", Choice.DISABLED);
        updater.run(false);
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertArrayEquals(mine, Files.readAllBytes(mods("mine.jar")));
        assertTrue(updater.drainNotices().stream().anyMatch(n -> n.kind() == Kind.FAILED && n.message().contains("needs a")));
    }

    @Test
    void aUserUpdateShippingTheModItNeedsGoesIn() throws Exception {
        byte[] mine = userJar();
        byte[] newer = serveUserUpdate(mine, jar("mine", "2", depends("mine-base"), jar("mine-base", "2")));
        BundleUpdater updater = run(true);
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertEquals(0, updater.state.userUpdates.size());
        assertArrayEquals(newer, Files.readAllBytes(mods("mine-2.jar")));
    }

    @Test
    void oneLauncherBundleInstancesAreLeftToTheLauncher() throws Exception {
        Path mods = game.resolve("mods");
        assertTrue(BundleUpdater.launcherManagesBundles("launcher", false, mods));
        assertFalse(BundleUpdater.launcherManagesBundles("", true, mods));
        assertFalse(BundleUpdater.launcherManagesBundles(null, true, mods), "no instance file");

        Files.createDirectories(game);
        Files.writeString(game.resolve(".instance.json"), "{\"name\":\"Pack\",\"kind\":\"modded\"}");
        assertFalse(BundleUpdater.launcherManagesBundles(null, true, mods));
        Files.writeString(game.resolve(".instance.json"), "{\"kind\":\"modded\",\"takes_bundles\":true}");
        assertTrue(BundleUpdater.launcherManagesBundles(null, true, mods));
        Files.writeString(game.resolve(".instance.json"), "{\"name\":\"OneClient 1.21.11\"}");
        assertTrue(BundleUpdater.launcherManagesBundles(null, true, mods));
        assertFalse(BundleUpdater.launcherManagesBundles(null, false, mods), "a copied instance in another launcher");
        assertFalse(BundleUpdater.launcherManagesBundles("", true, mods), "a launcher that sends the flag decides");
    }

    private BundleUpdater onLoader(String version) throws Exception {
        BundleUpdater updater = updater();
        updater.loaderVersion = Version.parse(version);
        return updater;
    }

    private static String loader(String range) {
        return ",\"depends\":{\"fabricloader\":" + range + "}";
    }

    @Test
    void hidingABundledModSwitchesItOff() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        run(true);
        Files.move(mods("a.jar"), mods(".a.jar"));
        BundleUpdater updater = run(false);
        assertEquals(Set.of(".a.jar"), contents().keySet());
        assertEquals(Map.of(BUNDLE, Map.of("e:ext:a", Choice.DISABLED)), updater.state.choices);
        assertEquals(Map.of(), updater.state.files);
    }

    @Test
    void whatNeedsAModIsFoundInQueuedJars() throws Exception {
        byte[] lib = jar("lib", "1"), old = jar("user", "1"), next = jar("user", "2", depends("lib"));
        publish("one.mrpack", mod("lib", lib), mod("user", old));
        run(true);
        publish("two.mrpack", mod("lib", lib), mod("user", next));
        etag = "\"v2\"";
        BundleUpdater updater = locked("lib.jar", "user.jar");
        updater.run(true);
        assertEquals(sha1(old), contents().get("user.jar"), "the new one is only queued");
        assertEquals(List.of("mods/user.jar"), paths(updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED)));

        updater.choose(BUNDLE, "e:ext:user", Choice.DISABLED);
        updater.run(false);
        assertTrue(Files.exists(mods("user.jar")));
        assertEquals(List.of(), updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED).dependents(), "queued to go off");
        updater.choose(BUNDLE, "e:ext:lib", Choice.DISABLED);
        updater.run(false);
        assertEquals(new Leaving(0, List.of()), updater.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED), "already off");
        updater.state.pending.clear();
    }

    @Test
    void disablingEverythingTakesBundledAndOwnModsOff() throws Exception {
        publish("one.mrpack", mod("lib", jar("lib", "1")), mod("a", jar("a", "1", depends("lib"))));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("mine.jar"), jar("mine", "1", depends("a")));
        BundleServiceImpl service = new BundleServiceImpl(updater());
        service.start().get(30, TimeUnit.SECONDS);

        Leaving leaving = service.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED).get(30, TimeUnit.SECONDS);
        assertEquals(List.of("mods/a.jar", "mods/mine.jar"), paths(leaving));
        service.setFileChoice(BUNDLE, "e:ext:lib", Choice.DISABLED, paths(leaving));
        assertEquals(new Leaving(0, List.of()), service.leaving(BUNDLE, "e:ext:lib", Choice.DISABLED).get(30, TimeUnit.SECONDS), "asking waits for the change before it");
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertEquals(Set.of("lib.jar.disabled", "a.jar.disabled", "mine.jar.disabled"), contents().keySet());
    }

    @Test
    void disablingEverythingHoldsWhenAnotherBundleShipsTheMod() throws Exception {
        publish(Map.of("one.mrpack", BUNDLE, "other.mrpack", "Other Bundle"),
            mod("lib", jar("lib", "1")), mod("dep", jar("dep", "1", depends("lib"))));
        BundleUpdater updater = run(true);
        String owner = updater.state.files.get("mods/dep.jar").bundle();
        String other = owner.equals(BUNDLE) ? "Other Bundle" : BUNDLE;
        updater.config.bundles.put(owner, false);
        updater.saveConfig();
        updater.run(false);
        Leaving leaving = updater.leaving(other, "e:ext:lib", Choice.DISABLED);
        assertEquals(List.of("mods/dep.jar"), paths(leaving));
        updater.disable(paths(leaving));
        updater.choose(other, "e:ext:lib", Choice.DISABLED);
        updater.run(false);
        assertEquals(Set.of("lib.jar.disabled", "dep.jar.disabled"), contents().keySet());

        updater.choose(other, "e:ext:dep", Choice.ENABLED);
        updater.run(false);
        assertEquals(Set.of("lib.jar.disabled", "dep.jar.disabled"), contents().keySet(), "dep waits while the mod it needs is off");
        updater.choose(other, "e:ext:lib", Choice.ENABLED);
        updater.run(false);
        assertEquals(Set.of("lib.jar", "dep.jar"), contents().keySet());
        assertEquals(Map.of(), updater.state.choices);
    }

    @Test
    void disablingEverythingStopsWhenOneCannotGoOff() throws Exception {
        publish("one.mrpack", mod("lib", jar("lib", "1")), mod("a", jar("a", "1", depends("lib"))));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("mine.jar"), jar("mine", "1", depends("lib")));
        run(true);
        Files.write(mods("a.jar.disabled"), jar("other", "1"));
        Set<String> before = contents().keySet();
        BundleServiceImpl service = new BundleServiceImpl(updater());
        service.start().get(30, TimeUnit.SECONDS);
        service.setFileChoice(BUNDLE, "e:ext:lib", Choice.DISABLED, List.of("mods/mine.jar", "mods/a.jar"));
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertEquals(before, contents().keySet());
        assertTrue(service.drainNotices().stream().anyMatch(n -> n.kind() == Kind.FAILED));
    }

    @Test
    void aModSwitchedOffAndOnLeavesWithItsBundle() throws Exception {
        publish("one.mrpack", mod("lib", jar("lib", "1")), mod("a", jar("a", "1", depends("lib"))));
        BundleUpdater updater = run(true);
        choose(updater, Choice.DISABLED);
        updater.choose(BUNDLE, "e:ext:a", Choice.ENABLED);
        assertEquals(Choice.ENABLED, view(updater.snapshot(false), "e:ext:a").choice(), "on before the run that renames it");
        updater.run(false);
        assertEquals(Map.of(), updater.state.choices);
        assertEquals(Set.of("lib.jar", "a.jar"), contents().keySet());
        updater.config.bundles.put(BUNDLE, false);
        updater.run(false);
        assertEquals(Set.of(), contents().keySet());
    }

    private void setMode(UpdateMode mode) throws IOException {
        JsonObject config = new JsonObject();
        config.addProperty("metaUrl", base);
        config.addProperty("updateMode", mode.name());
        Files.writeString(game.resolve("config/bundleupdater.json"), config.toString());
    }

    private byte[] serveUserUpdate(byte[] installed) throws Exception {
        return serveUserUpdate(installed, jar("mine", "2"));
    }

    private byte[] serveUserUpdate(byte[] installed, byte[] newer) throws Exception {
        String hash = sha1(installed);
        routes.put("/v2/version_files", ("{\"" + hash + "\":{\"id\":\"v1\",\"project_id\":\"P\",\"version_number\":\"1\","
            + "\"date_published\":\"2025-01-01T00:00:00Z\"}}").getBytes(StandardCharsets.UTF_8));
        routes.put("/v2/version_files/update", ("{\"" + hash + "\":{\"id\":\"v2\",\"project_id\":\"P\",\"version_number\":\"2\","
            + "\"date_published\":\"2025-06-01T00:00:00Z\"}}").getBytes(StandardCharsets.UTF_8));
        routes.put("/v2/projects", "[{\"id\":\"P\",\"title\":\"Mine\"}]".getBytes(StandardCharsets.UTF_8));
        routes.put("/v2/version/v2", ("{\"files\":[{\"hashes\":{\"sha1\":\"" + sha1(newer) + "\"},\"url\":\"" + base
            + "/files/mine-2\",\"filename\":\"mine-2.jar\",\"primary\":true}]}").getBytes(StandardCharsets.UTF_8));
        routes.put("/files/mine-2", newer);
        return newer;
    }

    private byte[] userJar() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        byte[] mine = jar("mine", "1");
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("mine.jar"), mine);
        return mine;
    }

    @Test
    void automaticUserUpdatesApplyInTheRun() throws Exception {
        byte[] newer = serveUserUpdate(userJar());
        setMode(UpdateMode.AUTOMATIC);
        BundleUpdater updater = run(true);
        assertFalse(Files.exists(mods("mine.jar")));
        assertArrayEquals(newer, Files.readAllBytes(mods("mine-2.jar")));
        assertEquals(List.of(), updater.snapshot(false).userUpdates());
    }

    @Test
    void aHiddenJarIsNotUpdated() throws Exception {
        byte[] mine = userJar();
        serveUserUpdate(mine);
        setMode(UpdateMode.AUTOMATIC);
        Files.move(mods("mine.jar"), mods(".mine.jar"));
        Files.write(mods(".mine.jar.disabled"), mine);
        BundleUpdater updater = run(true);
        assertEquals(Set.of(".mine.jar", ".mine.jar.disabled", "a.jar"), contents().keySet());
        assertEquals(List.of(), updater.snapshot(false).userUpdates());
    }

    private static String needs(String... projects) {
        return Stream.of(projects).map(p -> "{\"project_id\":\"" + p + "\",\"dependency_type\":\"required\"}")
            .collect(Collectors.joining(",", "\"dependencies\":[", "]"));
    }

    private String version(String project, byte[] bytes, String published, String extra) throws Exception {
        String name = project.toLowerCase() + ".jar";
        routes.put("/files/" + sha1(bytes), bytes);
        return "{\"id\":\"" + project + "-" + sha1(bytes) + "\",\"project_id\":\"" + project + "\",\"version_type\":\"release\","
            + "\"date_published\":\"" + published + "\"," + extra + ",\"files\":[{\"hashes\":{\"sha1\":\"" + sha1(bytes) + "\"},\"url\":\""
            + base + "/files/" + sha1(bytes) + "\",\"filename\":\"" + name + "\",\"primary\":true}]}";
    }

    private void serveProject(String project, String... versions) {
        routes.put("/v2/project/" + project + "/version", ("[" + String.join(",", versions) + "]").getBytes(StandardCharsets.UTF_8));
    }

    private byte[] serveUpdateNeeding(String... projects) throws Exception {
        byte[] mine = userJar();
        byte[] newer = serveUserUpdate(mine);
        routes.put("/v2/version/v2", version("P", newer, "2025-06-01T00:00:00Z", needs(projects)).getBytes(StandardCharsets.UTF_8));
        return mine;
    }

    private void serveInstalled(String... entries) {
        routes.put("/v2/version_files", ("{" + String.join(",", entries) + "}").getBytes(StandardCharsets.UTF_8));
    }

    private static String installed(byte[] jar, String project, String... needs) throws Exception {
        return "\"" + sha1(jar) + "\":{\"id\":\"" + project + "1\",\"project_id\":\"" + project + "\",\"version_number\":\"1\","
            + "\"date_published\":\"2025-01-01T00:00:00Z\"," + needs(needs) + "}";
    }

    private BundleUpdater applyUpdate(byte[] mine) throws Exception {
        BundleUpdater updater = run(true);
        updater.drainNotices();
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertFalse(Files.exists(mods("mine.jar")));
        assertTrue(Files.exists(mods("p.jar")), "the update itself always applies");
        return updater;
    }

    @Test
    void aUserUpdateBringsTheDependenciesItNewlyNeeds() throws Exception {
        byte[] mine = serveUpdateNeeding("LIB");
        byte[] lib = jar("lib", "2"), deep = jar("deep", "1");
        serveProject("LIB", version("LIB", jar("lib", "1"), "2025-01-01T00:00:00Z", needs()),
            version("LIB", lib, "2025-03-01T00:00:00Z", needs("DEEP", "P")),
            version("LIB", jar("lib", "3"), "2025-04-01T00:00:00Z", needs()).replace("\"release\"", "\"beta\""));
        serveProject("DEEP", version("DEEP", deep, "2025-01-01T00:00:00Z", needs("LIB")));

        BundleUpdater updater = applyUpdate(mine);
        assertArrayEquals(lib, Files.readAllBytes(mods("lib.jar")), "the newest release wins");
        assertArrayEquals(deep, Files.readAllBytes(mods("deep.jar")));
        assertEquals(Set.of("mods/a.jar"), updater.state.files.keySet(), "they are the user's, not a bundle's");
        assertEquals(List.of(List.of("mods/deep.jar", "mods/lib.jar")),
            updater.drainNotices().stream().filter(n -> n.kind() == Kind.INSTALLED).map(Notice::files).toList());
    }

    @Test
    void aUserUpdateWaitsWhenADependencyNeedsANewerLoader() throws Exception {
        byte[] mine = serveUpdateNeeding("LIB");
        serveProject("LIB", version("LIB", jar("lib", "1", loader("\">=0.20.1\"")), "2025-01-01T00:00:00Z", needs()));
        BundleUpdater updater = onLoader("0.19.5");
        updater.run(true);
        updater.applyUserUpdates(List.of(sha1(mine)));
        assertEquals(Set.of("a.jar", "mine.jar"), contents().keySet());
        assertEquals(1, updater.state.userUpdates.size());
        assertTrue(updater.drainNotices().stream().anyMatch(n -> n.kind() == Kind.FAILED && n.message().contains(">=0.20.1")));
    }

    @Test
    void aPinnedDependencyVersionIsUsed() throws Exception {
        byte[] mine = serveUpdateNeeding("LIB"), lib = jar("lib", "1");
        routes.put("/v2/version/v2", new String(routes.get("/v2/version/v2"), StandardCharsets.UTF_8)
            .replace("\"project_id\":\"LIB\"", "\"project_id\":\"LIB\",\"version_id\":\"pin\"").getBytes(StandardCharsets.UTF_8));
        routes.put("/v2/version/pin", version("LIB", lib, "2025-01-01T00:00:00Z", needs()).getBytes(StandardCharsets.UTF_8));
        applyUpdate(mine);
        assertArrayEquals(lib, Files.readAllBytes(mods("lib.jar")));
    }

    @Test
    void aFailedDependencyDoesNotStopTheUpdateOrTheOthers() throws Exception {
        byte[] mine = serveUpdateNeeding("GONE", "BAD", "LIB");
        byte[] bad = jar("bad", "1");
        serveProject("BAD", version("BAD", bad, "2025-01-01T00:00:00Z", needs()));
        routes.put("/files/" + sha1(bad), "tampered".getBytes(StandardCharsets.UTF_8));
        serveProject("LIB", version("LIB", jar("lib", "1"), "2025-01-01T00:00:00Z", needs()));
        applyUpdate(mine);
        assertFalse(Files.exists(mods("bad.jar")));
        assertTrue(Files.exists(mods("lib.jar")));
    }

    @Test
    void aDependencyTheUserSwitchedOffOrDeletedStaysThatWay() throws Exception {
        byte[] mine = serveUpdateNeeding("OFF", "LOCAL", "DELETED");
        byte[] off = jar("off", "1");
        for (String project : List.of("OFF", "LOCAL", "DELETED")) {
            serveProject(project, version(project, jar(project.toLowerCase(), "2"), "2025-05-01T00:00:00Z", needs()));
        }
        Files.write(mods("my-off.jar.disabled"), off);
        Files.write(mods("my-local.jar.disabled"), jar("local", "1"));
        serveInstalled(installed(mine, "P", "DELETED"), installed(off, "OFF"));

        applyUpdate(mine);
        assertFalse(Files.exists(mods("off.jar")));
        assertFalse(Files.exists(mods("local.jar")), "a copy Modrinth does not know counts too");
        assertFalse(Files.exists(mods("deleted.jar")), "the installed version already needed it, so the user took it out");
    }

    @Test
    void aHiddenCopyDoesNotCountAsADependency() throws Exception {
        byte[] mine = serveUpdateNeeding("LIB", "LOCAL"), lib = jar("lib", "1");
        for (String project : List.of("LIB", "LOCAL")) {
            serveProject(project, version(project, jar(project.toLowerCase(), "2"), "2025-05-01T00:00:00Z", needs()));
        }
        Files.write(mods(".lib.jar"), lib);
        Files.write(mods(".local.jar"), jar("local", "1"));
        serveInstalled(installed(mine, "P"), installed(lib, "LIB"));

        applyUpdate(mine);
        assertTrue(Files.exists(mods("lib.jar")));
        assertTrue(Files.exists(mods("local.jar")));
    }

    @Test
    void aBundleModTheUserRemovedIsNotBroughtBackAsADependency() throws Exception {
        byte[] mine = serveUpdateNeeding("LIB"), lib = jar("lib", "1");
        publish("one.mrpack", new Shipped("mods/lib-1.jar", "lib", lib, true, "LIB", true));
        serveProject("LIB", version("LIB", lib, "2025-01-01T00:00:00Z", needs()));
        BundleUpdater updater = updater();
        Planner.choose(updater.state.choices, BUNDLE, "m:modrinth:LIB", Choice.REMOVED);
        updater.save();
        applyUpdate(mine);
        assertFalse(Files.exists(mods("lib.jar")));
        assertFalse(Files.exists(mods("lib-1.jar")));
    }

    @Test
    void promptedUserUpdatesWaitInTheSnapshot() throws Exception {
        serveUserUpdate(userJar());
        BundleUpdater updater = run(true);
        assertTrue(Files.exists(mods("mine.jar")));
        assertEquals(List.of("2"), updater.snapshot(false).userUpdates().stream().map(UserUpdate::toVersion).toList());

        String hash = updater.snapshot(false).userUpdates().get(0).hash();
        updater.declineUserUpdates(List.of(hash));
        assertEquals(Map.of(hash, "v2"), updater.state.declinedUpdates);
        assertEquals(List.of(), updater.snapshot(false).userUpdates());
    }

    @Test
    void skippedUserUpdatesAreCheckedButNotApplied() throws Exception {
        serveUserUpdate(userJar());
        setMode(UpdateMode.SKIP);
        BundleUpdater updater = run(true);
        assertTrue(Files.exists(mods("mine.jar")));
        assertFalse(Files.exists(mods("mine-2.jar")));
        assertEquals(1, updater.snapshot(false).userUpdates().size());

        updater.applyUserUpdates(List.of(updater.snapshot(false).userUpdates().get(0).hash()));
        assertFalse(Files.exists(mods("mine.jar")));
        assertTrue(Files.exists(mods("mine-2.jar")));
    }

    @Test
    void aFileSwitchedOffInTheServiceEndsUpDisabledOnDisk() throws Exception {
        publish("one.mrpack", mod("a", jar("a", "1")));
        BundleServiceImpl service = new BundleServiceImpl(updater());
        List<Snapshot> seen = new CopyOnWriteArrayList<>();
        service.addListener(() -> seen.add(service.snapshot()));
        service.start().get(30, TimeUnit.SECONDS);
        assertTrue(Files.exists(mods("a.jar")));
        assertTrue(service.snapshot().restartNeeded());

        service.setFileChoice(BUNDLE, "e:ext:a", Choice.DISABLED);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!Files.exists(mods("a.jar.disabled")) && System.nanoTime() < deadline) Thread.sleep(20);
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertFalse(Files.exists(mods("a.jar")));
        assertTrue(Files.exists(mods("a.jar.disabled")), "the change is applied by the run that follows it");
        assertEquals(Choice.DISABLED, service.snapshot().bundles().get(0).files().get(0).choice());
        assertFalse(service.snapshot().busy());
        assertTrue(seen.stream().anyMatch(Snapshot::busy));
        assertTrue(service.drainNotices().stream().anyMatch(n -> n.kind() == Kind.RESTART_NEEDED));
    }

    private FileView view(Snapshot snapshot, String key) {
        return snapshot.bundles().get(0).files().stream().filter(f -> f.key().equals(key)).findFirst().orElseThrow();
    }

    private void serveProjects() {
        routes.put("/v2/projects", ("[{\"id\":\"P1\",\"title\":\"Fetched\",\"description\":\"From Modrinth\","
            + "\"icon_url\":\"https://cdn.modrinth.com/p1.png\",\"team\":\"T1\"},"
            + "{\"id\":\"P2\",\"title\":\"Other\",\"description\":\"Second\",\"team\":\"T2\"}]").getBytes(StandardCharsets.UTF_8));
        routes.put("/v2/teams", ("[[{\"team_id\":\"T1\",\"role\":\"Member\",\"user\":{\"username\":\"bob\"}},"
            + "{\"team_id\":\"T1\",\"role\":\"Owner\",\"user\":{\"username\":\"alice\"}}]]").getBytes(StandardCharsets.UTF_8));
    }

    private void publishModrinthFiles() throws Exception {
        publish("one.mrpack",
            new Shipped("mods/p1.jar", "p1", jar("p1", "1"), true, "P1", false),
            new Shipped("mods/p2.jar", "p2", jar("p2", "1"), true, "P2", true),
            new Shipped("mods/plain-1.0.jar", "plain", jar("plain", "1"), true, null, false));
    }

    @Test
    void modrinthFilesTakeDisplayInfoFromModrinthAndArchiveOverridesWin() throws Exception {
        serveProjects();
        publishModrinthFiles();
        Snapshot snapshot = run(true).snapshot(false);

        FileView p1 = view(snapshot, "m:modrinth:P1");
        assertEquals("Fetched", p1.name());
        assertEquals("From Modrinth", p1.description());
        assertEquals("https://cdn.modrinth.com/p1.png", p1.icon());
        assertEquals(List.of("alice", "bob"), p1.authors(), "the owner comes first");

        FileView p2 = view(snapshot, "m:modrinth:P2");
        assertEquals("p2 name", p2.name());
        assertEquals(List.of("Someone"), p2.authors());
        assertEquals("Second", p2.description(), "fields the archive leaves out still come from Modrinth");

        assertEquals("plain-1.0", view(snapshot, "e:ext:plain").name());
    }

    @Test
    void displayInfoIsCachedAndRefreshedWithTheCatalogCheck() throws Exception {
        serveProjects();
        publishModrinthFiles();
        run(true);
        assertEquals(1, hits("/v2/projects"));

        run(false);
        assertEquals(1, hits("/v2/projects"), "not asked again inside the check interval");

        routes.remove("/v2/projects");
        routes.remove("/v2/teams");
        BundleUpdater updater = run(true);
        assertTrue(hits("/v2/projects") > 1);
        assertEquals("Fetched", view(updater.snapshot(false), "m:modrinth:P1").name(), "a failed fetch keeps the cache read from disk");
    }

    @Test
    void nothingNewInstallsBeforeOnboarding() throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a), mod("b", jar("b", "1")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("a.jar"), a);

        BundleUpdater updater = run(true);
        assertFalse(Files.exists(mods("b.jar")), "a new file waits for onboarding");
        assertEquals(List.of("mods/a.jar"), List.copyOf(updater.state.files.keySet()), "a file already there is tracked");
        assertFalse(updater.state.onboarded);

        byte[] a2 = jar("a", "2");
        publish("two.mrpack", mod("a", a2), mod("b", jar("b", "1")));
        etag = "\"v2\"";
        updater = run(true);
        assertArrayEquals(a2, Files.readAllBytes(mods("a.jar")), "tracked files still update");
        assertFalse(Files.exists(mods("b.jar")));
        assertFalse(updater.state.onboarded, "files tracked before onboarding do not count as an older install");

        BundleServiceImpl service = new BundleServiceImpl(updater());
        service.start().get(30, TimeUnit.SECONDS);
        assertFalse(Files.exists(mods("b.jar")));
        service.markOnboarded();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!Files.exists(mods("b.jar")) && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(Files.exists(mods("b.jar")), "the run after onboarding installs");
    }

    @Test
    void aModpackInstallSkipsOnboardingAndKeepsItsSwitchedOffMods() throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] a = jar("a", "1"), b = jar("b", "1"), c = jar("c", "1"), extra = jar("extra", "1");
        publish("one.mrpack", mod("a", a), mod("b", b), mod("c", c), new Shipped("mods/extra.jar", "extra", extra, true, null, true, false));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("a.jar"), a);
        Files.write(mods("b.jar.disabled"), b);

        BundleUpdater updater = run(true);
        assertTrue(updater.state.onboarded);
        assertEquals(Map.of("a.jar", sha1(a), "b.jar.disabled", sha1(b), "c.jar", sha1(c)), contents());
        assertEquals(Set.of("mods/a.jar", "mods/b.jar.disabled", "mods/c.jar"), updater.state.files.keySet());
        assertEquals(List.of(), updater.snapshot(false).optionalOffers());
    }

    @Test
    void aBundleTurnedOffBeforeFinishingOnboardingIsNotTurnedIntoAModpackInstall() throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] a = jar("a", "1");
        publish("one.mrpack", mod("a", a));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("a.jar"), a);

        BundleUpdater updater = updater();
        updater.config.bundles.put(BUNDLE, false);
        updater.run(true);
        assertFalse(updater.state.onboarded);
        assertEquals(false, updater.config.bundles.get(BUNDLE));
    }

    private BundleUpdater declineAtOnboarding(boolean irisNeedsSodium) throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] sodium = jar("sodium", "1");
        byte[] iris = jar("iris", "1", irisNeedsSodium ? depends("sodium") : "");
        publish("one.mrpack", mod("sodium", sodium), mod("other", jar("other", "1")), new Shipped("mods/iris.jar", "iris", iris, true, null, true, false));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("sodium-mine.jar"), sodium);
        Files.write(mods("iris-mine.jar"), iris);

        BundleUpdater updater = updater();
        BundleServiceImpl service = new BundleServiceImpl(updater);
        service.start().get(30, TimeUnit.SECONDS);
        assertFalse(updater.state.onboarded);
        assertEquals(List.of("mods/sodium-mine.jar"), List.copyOf(updater.state.files.keySet()), "the exact copy is adopted, the optional one is not");

        service.setBundleEnabled(BUNDLE, false);
        service.markOnboarded();
        service.checkNow().get(30, TimeUnit.SECONDS);
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertTrue(Files.exists(mods("iris-mine.jar")));
        return updater;
    }

    @Test
    void decliningABundleAtOnboardingKeepsTheJarsSomethingStillNeeds() throws Exception {
        BundleUpdater updater = declineAtOnboarding(true);
        assertTrue(Files.exists(mods("sodium-mine.jar")), "Iris still needs Sodium");
        assertEquals(Map.of(), updater.state.files);
        assertEquals(false, updater.config.bundles.get(BUNDLE));

        updater.run(true);
        assertTrue(Files.exists(mods("sodium-mine.jar")));
        assertEquals(Map.of(), updater.state.files, "the declined bundle does not adopt it again");
    }

    @Test
    void decliningABundleAtOnboardingStillRemovesJarsNothingNeeds() throws Exception {
        BundleUpdater updater = declineAtOnboarding(false);
        assertFalse(Files.exists(mods("sodium-mine.jar")));
        assertEquals(Map.of(), updater.state.files);
    }

    @Test
    void decliningEveryBundleThatShipsALibraryAtOnboardingKeepsItForTheUsersMod() throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] lib = jar("lib", "1");
        publish(Map.of("one.mrpack", BUNDLE, "other.mrpack", "Other Bundle"), mod("lib", lib), mod("other", jar("other", "1")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("lib.jar"), lib);
        Files.write(mods("mine.jar"), jar("mine", "1", depends("lib")));

        BundleUpdater updater = updater();
        BundleServiceImpl service = new BundleServiceImpl(updater);
        service.start().get(30, TimeUnit.SECONDS);
        assertFalse(updater.state.onboarded);
        String owner = updater.state.files.get("mods/lib.jar").bundle();
        String other = owner.equals(BUNDLE) ? "Other Bundle" : BUNDLE;

        service.setBundleEnabled(owner, false);
        service.setBundleEnabled(other, false);
        service.markOnboarded();
        service.checkNow().get(30, TimeUnit.SECONDS);
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertTrue(Files.exists(mods("lib.jar")), "the user's mod still needs it");
        assertTrue(Files.exists(mods("mine.jar")));
        assertEquals(Map.of(), updater.state.files);
    }

    private BundleUpdater offered;

    private BundleServiceImpl libraryTheUsersModNeeds() throws Exception {
        Files.delete(game.resolve(".bundleupdater/state.json"));
        byte[] lib = jar("lib", "1");
        publish("one.mrpack", mod("lib", lib), mod("other", jar("other", "1")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("lib.jar"), lib);
        Files.write(mods("mine.jar"), jar("mine", "1", depends("lib")));
        offered = updater();
        BundleServiceImpl service = new BundleServiceImpl(offered);
        service.start().get(30, TimeUnit.SECONDS);
        assertFalse(offered.state.onboarded);
        assertEquals(Set.of("mods/lib.jar"), offered.state.files.keySet());
        return service;
    }

    @Test
    void decliningABundleOfferLeavesABundleThatIsOnAlone() throws Exception {
        BundleServiceImpl service = libraryTheUsersModNeeds();
        BundleUpdater updater = offered;
        service.markOnboarded();

        service.answerBundleOffer(BUNDLE, false);
        service.checkNow().get(30, TimeUnit.SECONDS);
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertEquals(true, updater.config.bundles.get(BUNDLE), "only the manager turns a bundle off");
        assertTrue(updater.state.answeredBundles.contains(BUNDLE));
        assertTrue(Files.exists(mods("lib.jar")), "the user's mod still needs it");
        assertEquals(Set.of("mods/lib.jar", "mods/other.jar"), updater.state.files.keySet());
    }

    @Test
    void decliningAnOfferedBundleAtOnboardingKeepsTheJarsSomethingStillNeeds() throws Exception {
        BundleServiceImpl service = libraryTheUsersModNeeds();
        BundleUpdater updater = offered;

        service.answerBundleOffer(BUNDLE, false);
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertEquals(true, updater.config.bundles.get(BUNDLE), "the answer alone does not turn it off");
        assertTrue(Files.exists(mods("lib.jar")));

        service.setBundleEnabled(BUNDLE, false);
        service.markOnboarded();
        service.checkNow().get(30, TimeUnit.SECONDS);
        service.checkNow().get(30, TimeUnit.SECONDS);
        assertEquals(false, updater.config.bundles.get(BUNDLE));
        assertTrue(updater.state.answeredBundles.contains(BUNDLE));
        assertTrue(Files.exists(mods("lib.jar")), "the user's mod still needs it");
        assertTrue(Files.exists(mods("mine.jar")));
        assertEquals(Map.of(), updater.state.files);
    }

    @Test
    void anInstallFromBeforeOnboardingExistedCountsAsOnboarded() throws Exception {
        byte[] old = jar("old", "1");
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("old.jar"), old);
        Files.writeString(game.resolve(".bundleupdater/state.json"),
            "{\"files\":{\"mods/old.jar\":{\"bundle\":\"" + BUNDLE + "\",\"key\":\"e:ext:old\",\"sha1\":\"" + sha1(old) + "\"}}}");
        publish("one.mrpack", mod("a", jar("a", "1")));

        BundleUpdater updater = run(true);
        assertTrue(updater.state.onboarded);
        assertTrue(Files.exists(mods("a.jar")));
    }

    @Test
    void pendingUserUpdatesSurviveARestart() throws Exception {
        serveUserUpdate(userJar());
        run(true);
        routes.remove("/v2/version_files/update");

        BundleServiceImpl service = new BundleServiceImpl(updater());
        assertEquals(List.of(), service.snapshot().userUpdates(), "nothing is offered before the jars are checked");
        service.start().join();
        assertEquals(List.of("2"), service.snapshot().userUpdates().stream().map(UserUpdate::toVersion).toList());

        Files.write(mods("mine.jar"), jar("mine", "1-changed"));
        service = new BundleServiceImpl(updater());
        service.start().join();
        assertEquals(List.of(), service.snapshot().userUpdates(), "a jar that changed drops its update");
    }
}
