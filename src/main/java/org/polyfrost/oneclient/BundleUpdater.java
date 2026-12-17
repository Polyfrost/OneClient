package org.polyfrost.oneclient;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import org.polyfrost.oneclient.Planner.Bundle;
import org.polyfrost.oneclient.Planner.BundleFile;
import org.polyfrost.oneclient.Planner.Found;
import org.polyfrost.oneclient.Planner.Install;
import org.polyfrost.oneclient.Planner.Plan;
import org.polyfrost.oneclient.Planner.Rename;
import org.polyfrost.oneclient.Planner.Tracked;
import org.polyfrost.oneclient.ProjectInfo.Info;
import org.polyfrost.oneclient.State.Config;
import org.polyfrost.oneclient.State.Deferred;
import org.polyfrost.oneclient.UserModUpdater.Check;
import org.polyfrost.oneclient.UserModUpdater.Jar;
import org.polyfrost.oneclient.UserModUpdater.Staged;
import org.polyfrost.oneclient.api.BundleService;
import org.polyfrost.oneclient.api.BundleService.BundleView;
import org.polyfrost.oneclient.api.BundleService.Choice;
import org.polyfrost.oneclient.api.BundleService.FileRef;
import org.polyfrost.oneclient.api.BundleService.FileView;
import org.polyfrost.oneclient.api.BundleService.Notice;
import org.polyfrost.oneclient.api.BundleService.Notice.Kind;
import org.polyfrost.oneclient.api.BundleService.Snapshot;
import org.polyfrost.oneclient.api.BundleService.UpdateMode;
import org.polyfrost.oneclient.api.BundleService.UserUpdate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class BundleUpdater implements PreLaunchEntrypoint {
    private static final Logger LOG = LoggerFactory.getLogger("BundleUpdater");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Set<String> MERGED_OVERRIDES = Set.of("config/fabric_loader_dependencies.json");
    private static final String MODRINTH_CDN = "https://cdn.modrinth.com/data/";
    private static final String MODRINTH_API = "https://api.modrinth.com";
    static final String USER_AGENT = "Polyfrost/oneclient";
    private static final String DISABLED = Planner.DISABLED_SUFFIX;
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    private static final int HTTP_ATTEMPTS = 3;
    private static final int DOWNLOADS_AT_ONCE = 6;
    static final Duration CHECK_INTERVAL = Duration.ofMinutes(15);
    private static final Duration UNBUDGETED_CHECK = Duration.ofMinutes(2);
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private Path game;
    private Path dir;
    private Path statePath;
    private Path configPath;
    private String mcVersion;
    private String modrinthApi;
    private UserModUpdater userMods;
    Config config;
    State state;
    private List<Bundle> loaded = List.of();
    private final Map<String, Long> sizes = new HashMap<>();
    private Map<String, Info> projects = Map.of();
    private final List<Notice> notices = new ArrayList<>();
    private int changes;
    private boolean restartNoticed;
    private boolean exitHookAdded;

    public BundleUpdater() {
    }

    BundleUpdater(Path game, Path configPath, String mcVersion, String modrinthApi) {
        init(game, configPath, mcVersion, modrinthApi);
    }

    private void init(Path game, Path configPath, String mcVersion, String modrinthApi) {
        this.game = game.toAbsolutePath().normalize();
        this.dir = this.game.resolve(".bundleupdater");
        this.statePath = dir.resolve("state.json");
        this.configPath = configPath;
        this.mcVersion = mcVersion;
        this.modrinthApi = modrinthApi;
        this.userMods = new UserModUpdater(modrinthApi);
    }

    @Override
    public void onPreLaunch() {
        FabricLoader loader = FabricLoader.getInstance();
        String mc = loader.getModContainer("minecraft").orElseThrow().getMetadata().getVersion().getFriendlyString();
        init(loader.getGameDir(), loader.getConfigDir().resolve("bundleupdater.json"), mc, MODRINTH_API);
        if (!load()) return;
        BundleServiceImpl service = new BundleServiceImpl(this);
        BundleService.INSTANCE.set(service);
        service.start();
    }

    boolean load() {
        config = read(configPath, Config.class, Config::new);
        if (config.bundles == null) config.bundles = new TreeMap<>();
        if (config.updateMode == null) config.updateMode = UpdateMode.PROMPT;
        if (!config.enabled) return false;
        state = read(statePath, State.class, State::new);
        state.fill();
        if (!state.onboarded && !state.files.isEmpty() && !savedKey(statePath, "onboarded")) state.onboarded = true;
        state.userUpdates = state.userUpdates.stream().filter(this::stillPresent).toList();
        projects = ProjectInfo.read(dir.resolve("projects.json"));
        return true;
    }

    private static boolean savedKey(Path path, String key) {
        try {
            return JsonParser.parseString(Files.readString(path)).getAsJsonObject().has(key);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean stillPresent(UserUpdate update) {
        try {
            Path jar = resolve(update.path());
            return Files.exists(jar) && update.hash().equals(sha1(jar));
        } catch (IOException e) {
            return false;
        }
    }

    void run(boolean force) throws Exception {
        retryDeferred();
        boolean check = force || System.currentTimeMillis() - state.lastCheck >= CHECK_INTERVAL.toMillis();
        String base = config.metaUrl.replaceAll("/+$", "");
        boolean complete = loadCatalog(base, base + "/oneclient/bundles/" + config.channel + "/metadata.json", check);

        boolean configChanged = false;
        for (Bundle bundle : loaded) {
            configChanged |= config.bundles.putIfAbsent(bundle.name(), bundle.enabledByDefault()) == null;
        }
        if (configChanged) saveConfig();
        Planner.migrate(state, loaded);

        Set<String> keep = new HashSet<>();
        if (!complete) {
            Set<String> loadedNames = new HashSet<>();
            loaded.forEach(b -> loadedNames.add(b.name()));
            state.files.values().forEach(t -> {
                if (!loadedNames.contains(t.bundle())) keep.add(t.bundle());
            });
            state.overrides.keySet().forEach(name -> {
                if (!loadedNames.contains(name)) keep.add(name);
            });
        }

        Set<String> pending = pendingPaths();
        Map<String, String> mods = scanMods(pending);
        followHandEdits(mods, pending);

        Set<String> missing = new HashSet<>();
        for (String path : state.files.keySet()) {
            if (!pending.contains(path) && !Files.exists(resolve(path))) missing.add(path);
        }
        Planner.adopt(loaded, config.bundles, state.choices, state.files, missing, matchToModrinth(mods));

        Plan plan = Planner.plan(loaded, config.bundles, state.choices, keep, state.files, missing, state.typeOptOuts);
        for (String path : missing) state.files.remove(path);
        for (FileRef ref : plan.userRemoved()) Planner.choose(state.choices, ref.bundle(), ref.key(), Choice.DISABLED);
        save();

        if (apply(plan) && state.onboarded) {
            Map<String, List<byte[]>> mergeParts = new TreeMap<>();
            List<Bundle> taken = loaded.stream().filter(this::taken).toList();
            List<String> kept = new ArrayList<>();
            for (Bundle bundle : taken) syncOverrides(bundle, mergeParts, kept);
            if (!kept.isEmpty()) notice(Kind.KEPT_CONFIG_EDITS, null, kept);
            dropOverridesOf(taken, keep);
            writeMerged(mergeParts, complete);
            if (complete) pruneArchives();
        }

        if (check) {
            projects = ProjectInfo.refresh(modrinthApi, modrinthProjects(), projects, dir.resolve("projects.json"));
            checkUserMods(force);
        }
        if (WINDOWS && !state.deferred.isEmpty()) finishAfterExit();
        noticeRestart();
    }

    private List<String> modrinthProjects() {
        Set<String> ids = new LinkedHashSet<>();
        for (Bundle bundle : loaded) {
            for (BundleFile file : bundle.files()) {
                if (file.key().startsWith("m:modrinth:")) ids.add(file.key().substring("m:modrinth:".length()));
            }
        }
        return List.copyOf(ids);
    }

    private boolean taken(Bundle bundle) {
        return config.bundles.getOrDefault(bundle.name(), bundle.enabledByDefault());
    }

    private boolean loadCatalog(String base, String url, boolean check) throws IOException {
        Path cache = dir.resolve("metadata.json");
        Path etagPath = dir.resolve("metadata.etag");
        List<Bundle> fresh = null;
        boolean reached = false;
        if (check) {
            try {
                HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", USER_AGENT);
                if (Files.exists(cache) && Files.exists(etagPath)) request.header("If-None-Match", Files.readString(etagPath).strip());
                HttpResponse<byte[]> response = send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 200) {
                    JsonObject catalog = JsonParser.parseString(new String(response.body(), StandardCharsets.UTF_8)).getAsJsonObject();
                    fresh = new ArrayList<>();
                    if (loadArchives(base, catalog, fresh)) {
                        Files.createDirectories(dir);
                        writeAtomic(cache, response.body());
                        var etag = response.headers().firstValue("ETag");
                        if (etag.isPresent()) Files.writeString(etagPath, etag.get());
                        else Files.deleteIfExists(etagPath);
                        loaded = fresh;
                        state.lastCheck = System.currentTimeMillis();
                        return true;
                    }
                    LOG.warn("Bundle catalog incomplete; keeping the previous catalog until every bundle downloads");
                } else if (response.statusCode() == 304) {
                    reached = true;
                } else {
                    throw new IOException("HTTP " + response.statusCode());
                }
            } catch (IOException | RuntimeException | InterruptedException e) {
                LOG.warn("Could not fetch the bundle catalog; using the cached copy", e);
            }
        }
        if (!Files.exists(cache)) {
            loaded = fresh == null ? List.of() : fresh;
            return false;
        }
        List<Bundle> bundles = new ArrayList<>();
        boolean complete = loadArchives(base, JsonParser.parseString(Files.readString(cache)).getAsJsonObject(), bundles);
        loaded = bundles;
        if (reached && complete) state.lastCheck = System.currentTimeMillis();
        return complete;
    }

    private boolean loadArchives(String base, JsonObject catalog, List<Bundle> into) {
        boolean complete = true;
        for (JsonElement element : entriesFor(catalog, mcVersion)) {
            JsonObject entry = element.getAsJsonObject();
            String remotePath = entry.get("path").getAsString();
            try {
                Path archive = fetchArchive(base + remotePath, entry.get("sha1").getAsString());
                into.add(readBundle(archive, sizes));
            } catch (Exception e) {
                complete = false;
                LOG.warn("Could not load bundle {}", remotePath, e);
            }
        }
        return complete;
    }

    private static JsonArray entriesFor(JsonObject catalog, String mcVersion) {
        JsonObject versions = catalog.getAsJsonObject("versions");
        JsonObject loaders = versions == null ? null : versions.getAsJsonObject(mcVersion);
        JsonArray entries = loaders == null ? null : loaders.getAsJsonArray("fabric");
        return entries == null ? new JsonArray() : entries;
    }

    private Set<String> pendingPaths() {
        Set<String> pending = new HashSet<>();
        state.deferred.forEach(d -> {
            if (d.delete() != null) pending.add(d.delete());
            if (d.moveTo() != null) pending.add(d.moveTo());
        });
        return pending;
    }

    private Map<String, String> scanMods(Set<String> pending) throws IOException {
        Map<String, String> jars = new TreeMap<>();
        for (String rel : listMods(pending)) jars.put(rel, sha1(game.resolve(rel)));
        return jars;
    }

    private List<String> listMods(Set<String> pending) throws IOException {
        Path mods = game.resolve("mods");
        if (!Files.isDirectory(mods)) return List.of();
        try (Stream<Path> files = Files.list(mods)) {
            return files.filter(Files::isRegularFile)
                .map(jar -> "mods/" + jar.getFileName())
                .filter(rel -> (rel.endsWith(".jar") || rel.endsWith(".jar" + DISABLED)) && !pending.contains(rel))
                .toList();
        }
    }

    private void followHandEdits(Map<String, String> mods, Set<String> pending) throws IOException {
        Map<String, String> untracked = new HashMap<>();
        mods.forEach((path, sha1) -> {
            if (!state.files.containsKey(path)) untracked.putIfAbsent(sha1, path);
        });
        for (Map.Entry<String, Tracked> entry : new ArrayList<>(state.files.entrySet())) {
            String path = entry.getKey();
            Tracked tracked = entry.getValue();
            if (!path.startsWith("mods/") || pending.contains(path)) continue;
            String disk = mods.get(path);
            if (disk == null) {
                String moved = untracked.remove(tracked.sha1());
                if (moved == null) continue;
                LOG.info("Following {} renamed by hand to {}", path, moved);
                state.files.remove(path);
                state.files.put(moved, tracked);
                boolean off = moved.endsWith(DISABLED);
                if (off != path.endsWith(DISABLED)) {
                    Planner.choose(state.choices, tracked.bundle(), tracked.key(), off ? Choice.DISABLED : Choice.ENABLED);
                }
            } else if (!disk.equals(tracked.sha1())) {
                LOG.info("{} was replaced by hand; keeping the new file as your own and switching the bundle's off", path);
                state.files.remove(path);
                Planner.choose(state.choices, tracked.bundle(), tracked.key(), Choice.DISABLED);
            }
        }

        Set<String> trackedKeys = new HashSet<>();
        state.files.values().forEach(t -> trackedKeys.add(t.key()));
        for (Map.Entry<String, String> entry : untracked.entrySet()) {
            BundleFile match = null;
            String owner = null;
            boolean ownerTaken = false;
            for (Bundle bundle : loaded) {
                for (BundleFile file : bundle.files()) {
                    if (!file.sha1().equals(entry.getKey()) || trackedKeys.contains(file.key()) || !switchedOff(file.key())) continue;
                    if (match == null || (!ownerTaken && taken(bundle))) {
                        match = file;
                        owner = bundle.name();
                        ownerTaken = taken(bundle);
                    }
                }
            }
            if (match == null) continue;
            String path = entry.getValue();
            LOG.info("{} was put back by hand; switching it on", path);
            trackedKeys.add(match.key());
            state.files.put(path, new Tracked(owner, match.key(), match.sha1()));
            if (!path.endsWith(DISABLED)) Planner.choose(state.choices, owner, match.key(), Choice.ENABLED);
        }
        save();
    }

    private boolean switchedOff(String key) {
        return state.choices.values().stream().anyMatch(byKey -> {
            Choice choice = byKey.get(key);
            return choice == Choice.DISABLED || choice == Choice.REMOVED;
        });
    }

    private boolean apply(Plan plan) throws IOException, InterruptedException {
        List<Install> present = new ArrayList<>();
        List<Install> needed = new ArrayList<>();
        for (Install install : plan.installs()) {
            try {
                Path dest = resolve(install.target());
                if (install.replaces() != null) resolve(install.replaces());
                if (!install.target().equals(install.replaces()) && Files.exists(dest)) present.add(install);
                else if (install.replaces() != null || state.onboarded) needed.add(install);
            } catch (IOException e) {
                LOG.warn("Not installing {}", install.file().path(), e);
            }
        }
        Map<Install, Path> staged = downloadAll(needed);
        if (staged == null) return false;

        List<String> installed = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> removed = new ArrayList<>();

        for (Rename rename : plan.renames()) {
            try {
                rename(rename.from(), rename.to());
            } catch (IOException e) {
                LOG.warn("Could not rename {} to {}", rename.from(), rename.to(), e);
                continue;
            }
            state.files.put(rename.to(), state.files.remove(rename.from()));
            changes++;
            save();
        }

        for (Install install : present) {
            if (install.file().sha1().equals(sha1(resolve(install.target())))) {
                if (install.replaces() != null) swap(install.replaces(), null, null);
                track(install);
            } else {
                LOG.warn("Not installing {}: a different file is already there", install.target());
            }
        }

        Map<String, String> userModIds = null;
        for (Map.Entry<Install, Path> entry : staged.entrySet()) {
            Install install = entry.getKey();
            if (install.replaces() == null) {
                if (userModIds == null) userModIds = userModIds();
                if (!makeWay(install, entry.getValue(), userModIds)) continue;
            }
            try {
                swap(install.replaces(), entry.getValue(), install.target());
            } catch (IOException e) {
                LOG.warn("Could not install {}", install.target(), e);
                continue;
            }
            track(install);
            (install.replaces() == null ? installed : updated).add(install.target());
        }

        for (String path : plan.removals()) {
            try {
                swap(path, null, null);
            } catch (IOException e) {
                LOG.warn("Could not remove {}", path, e);
                continue;
            }
            state.files.remove(path);
            removed.add(path);
            changes++;
            save();
        }

        if (!installed.isEmpty()) notice(Kind.INSTALLED, null, installed);
        if (!updated.isEmpty()) notice(Kind.UPDATED, null, updated);
        if (!removed.isEmpty()) notice(Kind.REMOVED, null, removed);
        return true;
    }

    private Map<Install, Path> downloadAll(List<Install> installs) throws InterruptedException {
        Map<Install, Path> staged = new LinkedHashMap<>();
        if (installs.isEmpty()) return staged;
        List<Install> order = new ArrayList<>(installs);
        order.sort(Comparator.comparingLong((Install i) -> sizes.getOrDefault(i.file().sha1(), 0L)).reversed());
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(DOWNLOADS_AT_ONCE, order.size()));
        try {
            Map<String, Future<Path>> bySha = new HashMap<>();
            for (Install install : order) {
                BundleFile file = install.file();
                bySha.computeIfAbsent(file.sha1(), sha1 -> pool.submit(() -> download(file.urls(), sha1, dir.resolve("staging").resolve(sha1))));
            }
            List<String> failed = new ArrayList<>();
            for (Install install : order) {
                try {
                    staged.put(install, bySha.get(install.file().sha1()).get());
                } catch (ExecutionException e) {
                    LOG.warn("Could not download {}", install.file().path(), e.getCause());
                    failed.add(install.file().path());
                }
            }
            if (!failed.isEmpty()) {
                LOG.warn("Not every bundle file downloaded; nothing applied, trying again next time");
                notice(Kind.FAILED, "Could not download every bundle file; will try again", failed);
                return null;
            }
            return staged;
        } finally {
            pool.shutdownNow();
        }
    }

    private boolean makeWay(Install install, Path staged, Map<String, String> userModIds) {
        String path = install.file().path();
        if (!path.startsWith("mods/") || !path.endsWith(".jar")) return true;
        String[] bundled = modIdAndVersion(staged);
        if (bundled == null) return true;
        List<String> copies = new ArrayList<>();
        userModIds.forEach((jar, id) -> {
            if (id.equals(bundled[0])) copies.add(jar);
        });
        if (copies.isEmpty()) return true;
        for (String copy : copies) {
            String[] user = modIdAndVersion(game.resolve(copy));
            if (user == null || !older(user[1], bundled[1])) {
                LOG.info("Not installing {}: your own copy of mod {} is the same or newer", path, bundled[0]);
                return false;
            }
        }
        for (String copy : copies) {
            try {
                rename(copy, copy + DISABLED);
                userModIds.remove(copy);
                changes++;
                LOG.info("Switched off your older copy {} of mod {}", copy, bundled[0]);
            } catch (IOException e) {
                LOG.warn("Could not switch off {}", copy, e);
                return false;
            }
        }
        return true;
    }

    static boolean older(String version, String than) {
        try {
            return Version.parse(version).compareTo(Version.parse(than)) < 0;
        } catch (VersionParsingException e) {
            return false;
        }
    }

    private Map<String, String> userModIds() throws IOException {
        Map<String, String> ids = new HashMap<>();
        for (String jar : listMods(pendingPaths())) {
            if (!jar.endsWith(".jar") || state.files.containsKey(jar)) continue;
            String[] mod = modIdAndVersion(game.resolve(jar));
            if (mod != null) ids.put(jar, mod[0]);
        }
        return ids;
    }

    private static String[] modIdAndVersion(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("fabric.mod.json");
            if (entry == null) return null;
            try (InputStreamReader reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                return new String[]{json.get("id").getAsString(), json.has("version") ? json.get("version").getAsString() : ""};
            }
        } catch (Exception e) {
            return null;
        }
    }

    private void track(Install install) throws IOException {
        if (install.replaces() != null) state.files.remove(install.replaces());
        state.files.put(install.target(), new Tracked(install.bundle(), install.file().key(), install.file().sha1()));
        changes++;
        save();
    }

    private void rename(String from, String to) throws IOException {
        try {
            move(resolve(from), resolve(to));
        } catch (IOException e) {
            if (!WINDOWS) throw e;
            Path copy = dir.resolve("staging").resolve(sha1(resolve(from)) + ".rename");
            Files.createDirectories(copy.getParent());
            Files.copy(resolve(from), copy, StandardCopyOption.REPLACE_EXISTING);
            state.deferred.add(new Deferred(from, copy.toString(), to));
        }
    }

    private void swap(String delete, Path staged, String moveTo) throws IOException {
        boolean samePath = delete != null && delete.equals(moveTo);
        if (staged != null && !samePath) move(staged, resolve(moveTo));
        try {
            if (delete != null) Files.deleteIfExists(resolve(delete));
            if (staged != null && samePath) move(staged, resolve(moveTo));
        } catch (IOException e) {
            if (!WINDOWS) throw e;
            state.deferred.add(samePath ? new Deferred(delete, staged.toString(), moveTo) : new Deferred(delete, null, null));
        }
    }

    private void retryDeferred() throws IOException {
        List<Deferred> left = new ArrayList<>();
        for (Deferred d : state.deferred) {
            try {
                if (d.delete() != null) Files.deleteIfExists(resolve(d.delete()));
                if (d.stagedFrom() != null && Files.exists(Path.of(d.stagedFrom()))) {
                    move(Path.of(d.stagedFrom()), resolve(d.moveTo()));
                }
            } catch (IOException e) {
                left.add(d);
            }
        }
        state.deferred = left;
        save();
    }

    private void finishAfterExit() throws IOException {
        if (exitHookAdded) return;
        String jar;
        try {
            jar = Path.of(Deleter.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (Exception e) {
            throw new IOException("Could not locate the bundle updater jar", e);
        }
        exitHookAdded = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            List<String> command = new ArrayList<>(List.of(javaExecutable(), "-cp", jar, Deleter.class.getName(),
                String.valueOf(ProcessHandle.current().pid()), dir.resolve("deleter.log").toString()));
            try {
                for (Deferred d : List.copyOf(state.deferred)) {
                    command.add(d.delete() == null ? "-" : resolve(d.delete()).toString());
                    command.add(d.stagedFrom() == null ? "-" : d.stagedFrom());
                    command.add(d.moveTo() == null ? "-" : resolve(d.moveTo()).toString());
                }
                new ProcessBuilder(command)
                    .directory(game.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            } catch (IOException e) {
                LOG.warn("Could not start the bundle cleanup; it reruns next launch", e);
            }
        }));
    }

    private static String javaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        for (String name : WINDOWS ? List.of("javaw.exe", "java.exe") : List.of("java")) {
            if (Files.isRegularFile(bin.resolve(name))) return bin.resolve(name).toString();
        }
        return "java";
    }

    static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
        throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                HttpResponse<T> response = HTTP.send(request, handler);
                if (response.statusCode() < 500 || attempt == HTTP_ATTEMPTS) return response;
            } catch (IOException e) {
                if (attempt == HTTP_ATTEMPTS) throw e;
            }
            Thread.sleep(1000L << (attempt - 1));
        }
    }

    private List<Found> matchToModrinth(Map<String, String> mods) {
        Map<String, String> pathBySha = new HashMap<>();
        mods.forEach((path, sha1) -> {
            if (path.endsWith(".jar") && !state.files.containsKey(path)) pathBySha.put(sha1, path);
        });
        if (pathBySha.isEmpty()) return List.of();
        try {
            JsonObject body = new JsonObject();
            JsonArray hashes = new JsonArray();
            pathBySha.keySet().forEach(hashes::add);
            body.add("hashes", hashes);
            body.addProperty("algorithm", "sha1");
            HttpRequest request = HttpRequest.newBuilder(URI.create(modrinthApi + "/v2/version_files"))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", USER_AGENT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
            HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());

            List<Found> found = new ArrayList<>();
            JsonParser.parseString(response.body()).getAsJsonObject().entrySet().forEach(e -> {
                String path = pathBySha.get(e.getKey());
                String key = "m:modrinth:" + e.getValue().getAsJsonObject().get("project_id").getAsString();
                if (path != null && !switchedOff(key)) found.add(new Found(path, key, e.getKey()));
            });
            return found;
        } catch (Exception e) {
            LOG.warn("Could not match installed mods to Modrinth projects", e);
            return List.of();
        }
    }

    private void checkUserMods(boolean force) throws IOException {
        List<Jar> jars = new ArrayList<>();
        scanMods(pendingPaths()).forEach((path, sha1) -> {
            if (!state.files.containsKey(path)) jars.add(new Jar(path, sha1));
        });
        Check check = userMods.check(jars, mcVersion, state.declinedUpdates, state.userUpdates,
            force ? UNBUDGETED_CHECK : UserModUpdater.CHECK_BUDGET);
        state.userUpdates = check.updates();
        save();
        if (config.updateMode == UpdateMode.AUTOMATIC && !state.userUpdates.isEmpty()) {
            applyUserUpdates(state.userUpdates.stream().map(UserUpdate::hash).toList());
        }
    }

    void applyUserUpdates(List<String> hashes) throws IOException {
        List<String> updated = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<UserUpdate> left = new ArrayList<>();
        for (UserUpdate update : state.userUpdates) {
            if (!hashes.contains(update.hash())) {
                left.add(update);
                continue;
            }
            try {
                resolve(update.path());
                Staged staged = userMods.download(update, dir.resolve("staging"));
                String to = "mods/" + staged.fileName();
                resolve(to);
                swap(update.path(), staged.file(), to);
                updated.add(to);
                changes++;
            } catch (IOException | InterruptedException e) {
                LOG.warn("Could not update {}", update.path(), e);
                failed.add(update.path());
                left.add(update);
            }
        }
        state.userUpdates = List.copyOf(left);
        save();
        if (!updated.isEmpty()) notice(Kind.UPDATED, null, updated);
        if (!failed.isEmpty()) notice(Kind.FAILED, "Could not update every mod", failed);
        if (WINDOWS && !state.deferred.isEmpty()) finishAfterExit();
        noticeRestart();
    }

    void declineUserUpdates(List<String> hashes) throws IOException {
        for (UserUpdate update : state.userUpdates) {
            if (hashes.contains(update.hash())) state.declinedUpdates.put(update.hash(), update.toVersionId());
        }
        state.userUpdates = state.userUpdates.stream().filter(u -> !hashes.contains(u.hash())).toList();
        save();
    }

    private void notice(Kind kind, String message, List<String> files) {
        notices.add(new Notice(kind, message, List.copyOf(files)));
    }

    void failed(String message) {
        notice(Kind.FAILED, message, List.of());
    }

    private void noticeRestart() {
        if (changes > 0 && !restartNoticed) {
            restartNoticed = true;
            notice(Kind.RESTART_NEEDED, null, List.of());
        }
    }

    List<Notice> drainNotices() {
        List<Notice> drained = List.copyOf(notices);
        notices.clear();
        return drained;
    }

    Snapshot snapshot(boolean busy) {
        Map<String, String> installedAt = new HashMap<>();
        state.files.forEach((path, t) -> installedAt.putIfAbsent(t.key(), path));
        Map<FileRef, FileView> views = new LinkedHashMap<>();
        List<BundleView> bundles = new ArrayList<>();
        for (Bundle bundle : loaded) {
            List<FileView> files = new ArrayList<>();
            for (BundleFile file : bundle.files()) {
                Info info = file.key().startsWith("m:modrinth:") ? projects.get(file.key().substring("m:modrinth:".length())) : null;
                if (info == null) info = new Info(null, null, null, List.of());
                String name = file.name() != null ? file.name() : info.name() != null ? info.name() : fileName(file.path());
                FileView view = new FileView(bundle.name(), file.key(), file.path(), name,
                    file.description() != null ? file.description() : info.description(),
                    List.copyOf(file.authors().isEmpty() && info.authors() != null ? info.authors() : file.authors()),
                    file.icon() != null ? file.icon() : info.icon(), file.optional(), file.hidden(), file.advanced(),
                    choice(bundle, file, installedAt.get(file.key())), installedAt.containsKey(file.key()));
                files.add(view);
                views.putIfAbsent(new FileRef(bundle.name(), file.key()), view);
            }
            bundles.add(new BundleView(bundle.name(), bundle.category(), taken(bundle), false, bundle.enabledByDefault(), List.copyOf(files)));
        }
        List<FileView> optional = Planner.optionalOffers(loaded, config.bundles, state.choices, state.files, state.answeredOptional, state.typeOptOuts)
            .stream().map(views::get).toList();
        return new Snapshot(List.copyOf(bundles), Planner.bundleOffers(loaded, state.answeredBundles), optional,
            List.copyOf(state.userUpdates), config.updateMode, busy, changes > 0, state.lastCheck, state.onboarded);
    }

    private static String fileName(String path) {
        String name = Planner.basePath(path.substring(path.lastIndexOf('/') + 1));
        return name.endsWith(".jar") ? name.substring(0, name.length() - 4) : name;
    }

    private Choice choice(Bundle bundle, BundleFile file, String installedAt) {
        if (state.choices.values().stream().anyMatch(byKey -> byKey.get(file.key()) == Choice.REMOVED)) return Choice.REMOVED;
        Choice own = state.choices.getOrDefault(bundle.name(), Map.of()).get(file.key());
        if (own != null) return own;
        if (installedAt != null) return installedAt.endsWith(DISABLED) ? Choice.DISABLED : Choice.ENABLED;
        return file.enabled() ? Choice.ENABLED : Choice.DISABLED;
    }

    private void syncOverrides(Bundle bundle, Map<String, List<byte[]>> mergeParts, List<String> kept) throws IOException {
        Map<String, String> previous = state.overrides.getOrDefault(bundle.name(), Map.of());
        Map<String, String> next = new TreeMap<>();
        try (ZipFile zip = new ZipFile(bundle.archive().toFile())) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (entry.isDirectory() || !entry.getName().startsWith("overrides/")) continue;
                String rel = entry.getName().substring("overrides/".length());
                Path dest = resolve(rel);
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                if (MERGED_OVERRIDES.contains(rel)) {
                    mergeParts.computeIfAbsent(rel, k -> new ArrayList<>()).add(bytes);
                    continue;
                }
                String fresh = hex(digest().digest(bytes));
                String disk = Files.exists(dest) ? sha1(dest) : null;
                String base = previous.get(rel);
                if (disk == null || (disk.equals(base) && !disk.equals(fresh))) {
                    Files.createDirectories(dest.getParent());
                    writeAtomic(dest, bytes);
                    changes++;
                    next.put(rel, fresh);
                } else if (disk.equals(fresh)) {
                    next.put(rel, fresh);
                } else if (base != null) {
                    if (!fresh.equals(base)) {
                        LOG.info("Keeping your edited {} over the {} bundle's copy", rel, bundle.name());
                        kept.add(rel);
                    }
                    next.put(rel, base);
                }
            }
        }
        previous.forEach((rel, base) -> {
            if (!next.containsKey(rel)) deleteOverride(bundle.name(), rel, base);
        });
        state.overrides.put(bundle.name(), next);
        save();
    }

    private void writeMerged(Map<String, List<byte[]>> parts, boolean complete) throws IOException {
        for (Map.Entry<String, List<byte[]>> entry : parts.entrySet()) {
            String rel = entry.getKey();
            byte[] bytes = merge(entry.getValue());
            if (bytes == null) {
                LOG.warn("Could not merge the bundles' {}", rel);
                continue;
            }
            Path dest = resolve(rel);
            String fresh = hex(digest().digest(bytes));
            if (!Files.exists(dest) || !fresh.equals(sha1(dest))) {
                Files.createDirectories(dest.getParent());
                writeAtomic(dest, bytes);
                changes++;
            }
            state.merged.put(rel, fresh);
        }
        if (complete) {
            for (String rel : new ArrayList<>(state.merged.keySet())) {
                if (parts.containsKey(rel)) continue;
                Path dest = resolve(rel);
                if (Files.exists(dest) && state.merged.get(rel).equals(sha1(dest))) {
                    Files.delete(dest);
                    changes++;
                }
                state.merged.remove(rel);
            }
        }
        save();
    }

    static byte[] merge(List<byte[]> parts) {
        List<byte[]> distinct = new ArrayList<>();
        for (byte[] part : parts) {
            if (distinct.stream().noneMatch(d -> Arrays.equals(d, part))) distinct.add(part);
        }
        if (distinct.size() == 1) return distinct.get(0);
        JsonObject merged = new JsonObject();
        try {
            for (byte[] part : distinct) {
                String text = new String(part, StandardCharsets.UTF_8).replaceFirst("^\\uFEFF", "");
                mergeMissing(merged, JsonParser.parseString(text).getAsJsonObject());
            }
        } catch (RuntimeException e) {
            return null;
        }
        JsonObject ordered = new JsonObject();
        if (merged.has("version")) ordered.add("version", merged.get("version"));
        merged.entrySet().forEach(e -> ordered.add(e.getKey(), e.getValue()));
        return GSON.toJson(ordered).getBytes(StandardCharsets.UTF_8);
    }

    private static void mergeMissing(JsonObject target, JsonObject extra) {
        for (Map.Entry<String, JsonElement> entry : extra.entrySet()) {
            JsonElement existing = target.get(entry.getKey());
            if (existing == null) {
                target.add(entry.getKey(), entry.getValue().deepCopy());
            } else if (existing.isJsonObject() && entry.getValue().isJsonObject()) {
                mergeMissing(existing.getAsJsonObject(), entry.getValue().getAsJsonObject());
            }
        }
    }

    private void dropOverridesOf(List<Bundle> taken, Set<String> keep) throws IOException {
        Set<String> live = new HashSet<>();
        taken.forEach(b -> live.add(b.name()));
        for (String name : new ArrayList<>(state.overrides.keySet())) {
            if (live.contains(name) || keep.contains(name)) continue;
            Map<String, String> files = state.overrides.remove(name);
            files.forEach((rel, base) -> deleteOverride(name, rel, base));
            save();
        }
    }

    private void deleteOverride(String owner, String rel, String base) {
        boolean claimed = state.overrides.entrySet().stream()
            .anyMatch(e -> !e.getKey().equals(owner) && e.getValue().containsKey(rel));
        if (claimed) return;
        try {
            Path dest = resolve(rel);
            if (Files.exists(dest) && base.equals(sha1(dest))) {
                Files.delete(dest);
                changes++;
            }
        } catch (IOException e) {
            LOG.warn("Could not delete {}", rel, e);
        }
    }

    private void pruneArchives() throws IOException {
        Set<Path> live = new HashSet<>();
        loaded.forEach(b -> live.add(b.archive()));
        Set<Path> deferred = new HashSet<>();
        state.deferred.forEach(d -> {
            if (d.stagedFrom() != null) deferred.add(Path.of(d.stagedFrom()));
        });
        for (String sub : List.of("bundles", "staging")) {
            Path folder = dir.resolve(sub);
            if (!Files.isDirectory(folder)) continue;
            try (var stream = Files.list(folder)) {
                for (Path path : stream.toList()) {
                    if (!live.contains(path) && !deferred.contains(path)) Files.deleteIfExists(path);
                }
            }
        }
    }

    static Bundle readBundle(Path archive, Map<String, Long> sizes) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            ZipEntry index = zip.getEntry("modrinth.index.json");
            if (index == null) throw new IOException("missing modrinth.index.json");
            JsonObject json;
            try (InputStreamReader reader = new InputStreamReader(zip.getInputStream(index), StandardCharsets.UTF_8)) {
                json = JsonParser.parseReader(reader).getAsJsonObject();
            }
            List<BundleFile> files = new ArrayList<>();
            JsonArray array = json.has("files") ? json.getAsJsonArray("files") : new JsonArray();
            for (JsonElement element : array) {
                JsonObject entry = element.getAsJsonObject();
                BundleFile file = parseFile(entry);
                if (file == null) continue;
                files.add(file);
                if (entry.has("fileSize")) sizes.put(file.sha1(), entry.get("fileSize").getAsLong());
            }
            boolean enabled = !json.has("enabled") || json.get("enabled").getAsBoolean();
            return new Bundle(json.get("name").getAsString(), string(json, "category"), enabled, files, archive);
        }
    }

    static BundleFile parseFile(JsonObject json) {
        String path = json.get("path").getAsString();
        String sha1 = json.getAsJsonObject("hashes").get("sha1").getAsString().toLowerCase(Locale.ROOT);
        List<String> urls = new ArrayList<>();
        if (json.has("downloads")) json.getAsJsonArray("downloads").forEach(u -> urls.add(u.getAsString()));
        if (urls.isEmpty()) return null;
        boolean enabled = json.get("enabled").getAsBoolean();
        boolean hidden = json.has("hidden") && json.get("hidden").getAsBoolean();
        boolean advanced = "advanced".equals(string(json, "type"));

        String key = null;
        for (String url : urls) {
            if (!url.startsWith(MODRINTH_CDN)) continue;
            String[] segments = url.substring(MODRINTH_CDN.length()).split("/");
            if (segments.length < 4) return null;
            key = "m:modrinth:" + segments[0];
        }
        if (key == null) {
            String id = json.has("id") && !json.get("id").isJsonNull() ? json.get("id").getAsString().strip() : "";
            key = id.isEmpty() ? "e:" + sha1 : "e:" + (id.startsWith("ext:") ? id : "ext:" + id);
        }

        JsonObject overrides = json.has("overrides") && json.get("overrides").isJsonObject() ? json.getAsJsonObject("overrides") : new JsonObject();
        List<String> authors = new ArrayList<>();
        if (overrides.has("authors") && overrides.get("authors").isJsonArray()) {
            overrides.getAsJsonArray("authors").forEach(a -> {
                if (a.isJsonPrimitive() && !a.getAsString().isBlank()) authors.add(a.getAsString().strip());
            });
        }
        return new BundleFile(path, key, sha1, urls, enabled, hidden, advanced,
            string(overrides, "name"), string(overrides, "description"), List.copyOf(authors), string(overrides, "icon"));
    }

    private static String string(JsonObject json, String member) {
        JsonElement e = json.get(member);
        if (e == null || !e.isJsonPrimitive()) return null;
        String value = e.getAsString().strip();
        return value.isEmpty() ? null : value;
    }

    private Path fetchArchive(String url, String sha1) throws IOException, InterruptedException {
        Path archive = dir.resolve("bundles").resolve(sha1.toLowerCase(Locale.ROOT) + ".mrpack");
        return download(List.of(url), sha1, archive);
    }

    private static Path download(List<String> urls, String sha1, Path dest) throws IOException, InterruptedException {
        if (Files.exists(dest) && sha1.equalsIgnoreCase(sha1(dest))) return dest;
        Files.createDirectories(dest.getParent());
        Path part = dest.resolveSibling(dest.getFileName() + ".part");
        IOException last = null;
        for (String url : urls) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(5))
                    .header("User-Agent", USER_AGENT)
                    .build();
                HttpResponse<Path> response = send(request, HttpResponse.BodyHandlers.ofFile(part));
                if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " from " + url);
                String got = sha1(part);
                if (!sha1.equalsIgnoreCase(got)) throw new IOException("sha1 mismatch from " + url + ": " + got);
                move(part, dest);
                return dest;
            } catch (IOException | IllegalArgumentException e) {
                last = e instanceof IOException io ? io : new IOException(e);
            } finally {
                Files.deleteIfExists(part);
            }
        }
        throw last != null ? last : new IOException("no download URL");
    }

    private Path resolve(String rel) throws IOException {
        Path path = game.resolve(rel).normalize();
        if (rel.isEmpty() || rel.contains("\\") || !path.startsWith(game) || path.equals(game)) {
            throw new IOException("Refusing unsafe bundle path: " + rel);
        }
        return path;
    }

    void save() throws IOException {
        writeJson(statePath, state);
    }

    void saveConfig() throws IOException {
        writeJson(configPath, config);
    }

    private static <T> T read(Path path, Class<T> type, Supplier<T> fallback) {
        try {
            if (Files.exists(path)) {
                T value = GSON.fromJson(Files.readString(path), type);
                if (value != null) return value;
            }
        } catch (Exception e) {
            LOG.warn("Could not read {}; starting fresh", path, e);
        }
        return fallback.get();
    }

    static void writeJson(Path path, Object value) throws IOException {
        Files.createDirectories(path.getParent());
        writeAtomic(path, GSON.toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    private static void writeAtomic(Path path, byte[] bytes) throws IOException {
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.write(temp, bytes);
        move(temp, path);
    }

    private static void move(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String sha1(Path path) throws IOException {
        MessageDigest digest = digest();
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
