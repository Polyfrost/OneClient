package org.polyfrost.oneclient;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.polyfrost.oneclient.Planner.Tracked;
import org.polyfrost.oneclient.api.BundleService.Choice;
import org.polyfrost.oneclient.api.BundleService.FileView;
import org.polyfrost.oneclient.api.BundleService.Notice.Kind;
import org.polyfrost.oneclient.api.BundleService.Snapshot;
import org.polyfrost.oneclient.api.BundleService.UpdateMode;
import org.polyfrost.oneclient.api.BundleService.UserUpdate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            exchange.getRequestBody().readAllBytes();
            hits.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
            byte[] body = routes.get(path);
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
        BundleUpdater updater = new BundleUpdater(game, game.resolve("config/bundleupdater.json"), MC, base);
        assertTrue(updater.load());
        return updater;
    }

    private BundleUpdater run(boolean force) throws Exception {
        BundleUpdater updater = updater();
        updater.run(force);
        return updater;
    }

    private static byte[] jar(String id, String version) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("fabric.mod.json"));
            zip.write(("{\"id\":\"" + id + "\",\"version\":\"" + version + "\"}").getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private static String sha1(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
    }

    private record Shipped(String path, String id, byte[] bytes, boolean serve, String project, boolean named) {
        Shipped(String path, String id, byte[] bytes, boolean serve) {
            this(path, id, bytes, serve, null, true);
        }
    }

    private static Shipped mod(String name, byte[] bytes) {
        return new Shipped("mods/" + name + ".jar", name, bytes, true);
    }

    private void publish(String archiveName, Shipped... files) throws Exception {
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
            entry.addProperty("enabled", true);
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
        JsonObject index = new JsonObject();
        index.addProperty("name", BUNDLE);
        index.addProperty("category", "Performance");
        index.addProperty("enabled", true);
        index.add("files", entries);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("modrinth.index.json"));
            zip.write(index.toString().getBytes(StandardCharsets.UTF_8));
        }
        byte[] archive = bytes.toByteArray();
        routes.put("/archives/" + archiveName, archive);

        JsonObject bundleRef = new JsonObject();
        bundleRef.addProperty("path", "/archives/" + archiveName);
        bundleRef.addProperty("sha1", sha1(archive));
        JsonArray fabric = new JsonArray();
        fabric.add(bundleRef);
        JsonObject loaders = new JsonObject();
        loaders.add("fabric", fabric);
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
        publish("one.mrpack", mod("sodium", jar("sodium", "0.6.0")));
        Files.createDirectories(game.resolve("mods"));
        Files.write(mods("my-sodium.jar"), jar("sodium", "0.7.0"));

        run(true);
        assertFalse(Files.exists(mods("sodium.jar")));
        assertTrue(Files.exists(mods("my-sodium.jar")));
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
        assertEquals(Choice.ENABLED, updater.state.choices.get(BUNDLE).get("e:ext:a"));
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

    private void setMode(UpdateMode mode) throws IOException {
        JsonObject config = new JsonObject();
        config.addProperty("metaUrl", base);
        config.addProperty("updateMode", mode.name());
        Files.writeString(game.resolve("config/bundleupdater.json"), config.toString());
    }

    private byte[] serveUserUpdate(byte[] installed) throws Exception {
        byte[] newer = jar("mine", "2");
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

        BundleUpdater updater = run(false);
        assertEquals(List.of("2"), updater.snapshot(false).userUpdates().stream().map(UserUpdate::toVersion).toList());

        Files.write(mods("mine.jar"), jar("mine", "1-changed"));
        assertEquals(List.of(), updater().snapshot(false).userUpdates(), "a jar that changed drops its update");
    }
}
