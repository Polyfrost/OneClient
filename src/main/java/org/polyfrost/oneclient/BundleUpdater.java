package org.polyfrost.oneclient;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import org.polyfrost.oneclient.Deleter.Pending;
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
import org.polyfrost.oneclient.UserModUpdater.Dependency;
import org.polyfrost.oneclient.UserModUpdater.Jar;
import org.polyfrost.oneclient.UserModUpdater.Staged;
import org.polyfrost.oneclient.api.BundleService;
import org.polyfrost.oneclient.api.BundleService.BundleView;
import org.polyfrost.oneclient.api.BundleService.Choice;
import org.polyfrost.oneclient.api.BundleService.Dependent;
import org.polyfrost.oneclient.api.BundleService.FileRef;
import org.polyfrost.oneclient.api.BundleService.FileView;
import org.polyfrost.oneclient.api.BundleService.Leaving;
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
import java.io.Reader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.polyfrost.oneclient.Deleter.digest;
import static org.polyfrost.oneclient.Deleter.hex;
import static org.polyfrost.oneclient.Deleter.move;
import static org.polyfrost.oneclient.Deleter.sha1;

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
    private static final int DEPENDENCY_DEPTH = 4;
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
    Set<String> ownDependencies = Set.of();
    Version loaderVersion;
    Set<String> environment = Set.of("minecraft", "java", "fabricloader");
    private List<Bundle> loaded = List.of();
    private final Map<String, Long> sizes = new HashMap<>();
    private Map<String, Info> projects = Map.of();
    private final Set<Path> heldBack = new HashSet<>();
    private final Map<String, Mod> readMods = new HashMap<>();
    private final List<Notice> notices = new ArrayList<>();
    private int changes;
    private boolean restartNoticed;
    boolean exitHookAdded;
    Predicate<Path> locked = path -> false;

    public BundleUpdater() {
    }

    BundleUpdater(Path game, Path configPath, String mcVersion, String modrinthApi) {
        init(game, configPath, mcVersion, modrinthApi);
    }

    private void init(Path game, Path configPath, String mcVersion, String modrinthApi) {
        this.game = game.toAbsolutePath().normalize();
        this.dir = this.game.resolve(Deleter.DIR);
        this.statePath = dir.resolve("state.json");
        this.configPath = configPath;
        this.mcVersion = mcVersion;
        this.modrinthApi = modrinthApi;
        this.userMods = new UserModUpdater(modrinthApi);
    }

    @Override
    public void onPreLaunch() {
        FabricLoader loader = FabricLoader.getInstance();
        Path modsFolder = Path.of(System.getProperty("fabric.modsFolder", loader.getGameDir().resolve("mods").toString()));
        if (launcherManagesBundles(System.getProperty("oneclient.bundles"), System.getProperty("oneclient.discordDetect") != null, modsFolder)) {
            LOG.info("OneLauncher manages the bundles for this instance; not updating them here");
            return;
        }
        String mc = loader.getModContainer("minecraft").orElseThrow().getMetadata().getVersion().getFriendlyString();
        init(loader.getGameDir(), loader.getConfigDir().resolve("bundleupdater.json"), mc, MODRINTH_API);
        loaderVersion = loader.getModContainer("fabricloader").orElseThrow().getMetadata().getVersion();
        Path mods = game.resolve("mods");
        environment = loader.getAllMods().stream().filter(mod -> !fromMods(mod, mods))
            .flatMap(mod -> Stream.concat(Stream.of(mod.getMetadata().getId()), mod.getMetadata().getProvides().stream()))
            .collect(Collectors.toSet());
        locked = path -> WINDOWS && mods.equals(path.getParent()) && path.getFileName().toString().endsWith(".jar") && Files.exists(path);
        ownDependencies = loader.getModContainer("oneclient").orElseThrow().getMetadata().getDependencies().stream()
            .filter(d -> d.getKind() == ModDependency.Kind.DEPENDS)
            .flatMap(d -> loader.getModContainer(d.getModId()).stream())
            .map(mod -> mod.getMetadata().getId())
            .collect(Collectors.toSet());
        if (!load()) return;
        BundleServiceImpl service = new BundleServiceImpl(this);
        BundleService.INSTANCE.set(service);
        service.start();
    }

    static boolean launcherManagesBundles(String flag, boolean oneLauncher, Path modsFolder) {
        if (flag != null) return flag.equals("launcher");
        if (!oneLauncher) return false;
        Path parent = modsFolder.toAbsolutePath().getParent();
        Path file = parent == null ? null : parent.resolve(".instance.json");
        if (file == null || !Files.isRegularFile(file)) return false;
        try (Reader reader = Files.newBufferedReader(file)) {
            JsonObject instance = JsonParser.parseReader(reader).getAsJsonObject();
            String kind = instance.has("kind") ? instance.get("kind").getAsString() : "one_client";
            return kind.equals("one_client") || instance.has("takes_bundles") && instance.get("takes_bundles").getAsBoolean();
        } catch (Exception e) {
            LOG.warn("Could not read {}", file, e);
            return false;
        }
    }

    private static boolean fromMods(ModContainer mod, Path mods) {
        ModContainer root = mod;
        while (root.getContainingMod().isPresent()) root = root.getContainingMod().get();
        ModOrigin origin = root.getOrigin();
        return origin.getKind() == ModOrigin.Kind.PATH && origin.getPaths().stream().anyMatch(path -> path.toAbsolutePath().normalize().startsWith(mods.toAbsolutePath().normalize()));
    }

    boolean load() {
        config = read(configPath, Config.class, Config::new);
        if (config.bundles == null) config.bundles = new TreeMap<>();
        if (config.updateMode == null) config.updateMode = UpdateMode.PROMPT;
        if (!config.enabled) return false;
        state = read(statePath, State.class, State::new);
        state.fill();
        if (!state.onboarded && !state.files.isEmpty() && !savedKey(statePath, "onboarded")) state.onboarded = true;
        catchUp();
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
            return update.hash().equals(current(update.path()));
        } catch (IOException e) {
            return false;
        }
    }

    void run(boolean force) throws Exception {
        finishAfterExit();
        settle();
        boolean check = force || System.currentTimeMillis() - state.lastCheck >= CHECK_INTERVAL.toMillis();
        String base = config.metaUrl.replaceAll("/+$", "");
        boolean complete = loadCatalog(base, base + "/oneclient/bundles/" + config.channel + "/metadata.json", check) && !loaded.isEmpty();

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

        Map<String, String> mods = scanMods();
        if (complete && !state.onboarded) recognizeModpack(mods);
        followHandEdits(mods);

        Set<String> missing = new HashSet<>();
        for (String path : state.files.keySet()) {
            if (!exists(path)) missing.add(path);
        }
        Planner.adopt(loaded, config.bundles, state.choices, state.files, missing, shippedJars(mods));

        Plan plan = Planner.plan(loaded, config.bundles, state.choices, keep, state.files, missing, state.typeOptOuts);
        for (String path : missing) state.files.remove(path);
        for (FileRef ref : plan.userRemoved()) Planner.choose(state.choices, ref.bundle(), ref.key(), Choice.DISABLED);
        save();

        if (apply(plan, mods) && state.onboarded) {
            Map<String, List<byte[]>> mergeParts = new TreeMap<>();
            List<Bundle> taken = loaded.stream().filter(this::taken).toList();
            List<String> kept = new ArrayList<>();
            for (Bundle bundle : taken) syncOverrides(bundle, mergeParts, kept);
            if (!kept.isEmpty()) notice(Kind.KEPT_CONFIG_EDITS, null, kept);
            dropOverridesOf(taken, keep);
            writeMerged(mergeParts, complete);
            if (complete) pruneArchives();
        }

        commit();

        if (check) {
            projects = ProjectInfo.refresh(modrinthApi, modrinthProjects(), projects, dir.resolve("projects.json"));
            checkUserMods(force);
        }
        save();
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
        JsonArray entries = loaders == null ? null : loaders.getAsJsonArray(UserModUpdater.LOADER);
        return entries == null ? new JsonArray() : entries;
    }

    private Map<String, String> scanMods() throws IOException {
        Map<String, String> jars = new TreeMap<>();
        for (String rel : listMods()) jars.put(rel, current(rel));
        return jars;
    }

    private Set<String> listMods() throws IOException {
        Set<String> jars = new TreeSet<>(state.pending.keySet());
        Path mods = game.resolve("mods");
        if (Files.isDirectory(mods)) {
            try (Stream<Path> files = Files.list(mods)) {
                files.filter(jar -> Files.isRegularFile(jar) && !jar.toFile().isHidden())
                    .forEach(jar -> jars.add("mods/" + jar.getFileName()));
            }
        }
        jars.removeIf(rel -> !rel.startsWith("mods/") || rel.startsWith("mods/.") || rel.lastIndexOf('/') != 4
            || !Planner.basePath(rel).endsWith(".jar")
            || state.pending.containsKey(rel) && state.pending.get(rel).want() == null);
        return jars;
    }

    private void recognizeModpack(Map<String, String> mods) throws IOException {
        if (loaded.stream().anyMatch(bundle -> bundle.enabledByDefault() && !taken(bundle))) return;
        Set<String> on = new HashSet<>();
        Set<String> off = new HashSet<>();
        mods.forEach((path, sha1) -> (path.endsWith(DISABLED) ? off : on).add(sha1));
        off.removeAll(on);
        Set<String> have = new HashSet<>(on);
        have.addAll(off);
        if (!mostlyInstalled(loaded.stream().filter(this::taken).toList(), have)) return;

        LOG.info("Most of the bundles' mods are already installed; keeping every bundle on without asking");
        for (Bundle bundle : loaded) {
            if (!taken(bundle) && mostlyInstalled(List.of(bundle), have)) config.bundles.put(bundle.name(), true);
            if (!taken(bundle)) continue;
            for (BundleFile file : bundle.files()) {
                if (off.contains(file.sha1())) choose(bundle.name(), file.key(), Choice.DISABLED);
                if (file.optional()) state.answeredOptional.add(bundle.name() + "/" + file.key());
            }
        }
        saveConfig();
        state.answeredBundles.addAll(Planner.bundleOffers(loaded, state.answeredBundles));
        state.onboarded = true;
    }

    private static boolean mostlyInstalled(List<Bundle> bundles, Set<String> have) {
        Set<String> shipped = bundles.stream().flatMap(bundle -> bundle.files().stream())
            .filter(file -> file.enabled() && file.path().startsWith("mods/"))
            .map(BundleFile::sha1)
            .collect(Collectors.toSet());
        return shipped.stream().filter(have::contains).count() * 2 > shipped.size();
    }

    private void followHandEdits(Map<String, String> mods) throws IOException {
        Map<String, String> untracked = new HashMap<>();
        mods.forEach((path, sha1) -> {
            if (!state.files.containsKey(path)) untracked.putIfAbsent(sha1, path);
        });
        for (Map.Entry<String, Tracked> entry : new ArrayList<>(state.files.entrySet())) {
            String path = entry.getKey();
            Tracked tracked = entry.getValue();
            if (!path.startsWith("mods/")) continue;
            String disk = mods.get(path);
            if (disk == null) {
                String moved = untracked.remove(tracked.sha1());
                if (moved == null) continue;
                LOG.info("Following {} renamed by hand to {}", path, moved);
                state.files.remove(path);
                state.files.put(moved, tracked);
                boolean off = moved.endsWith(DISABLED);
                if (off != path.endsWith(DISABLED)) {
                    choose(tracked.bundle(), tracked.key(), off ? Choice.DISABLED : Choice.ENABLED);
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
            if (!path.endsWith(DISABLED)) choose(owner, match.key(), Choice.ENABLED);
        }
        save();
    }

    void choose(String bundle, String key, Choice choice) {
        if (choice == Choice.ENABLED) Planner.turnOn(loaded, config.bundles, state.choices, state.files, state.typeOptOuts, bundle, key);
        else Planner.choose(state.choices, bundle, key, choice);
    }

    private boolean switchedOff(String key) {
        return state.choices.values().stream().anyMatch(byKey -> {
            Choice choice = byKey.get(key);
            return choice == Choice.DISABLED || choice == Choice.REMOVED;
        });
    }

    private boolean apply(Plan plan, Map<String, String> mods) throws IOException, InterruptedException {
        heldBack.clear();
        List<Install> present = new ArrayList<>();
        List<Install> needed = new ArrayList<>();
        for (Install install : plan.installs()) {
            if (install.replaces() == null && !install.target().startsWith("mods/") && exists(install.target())) continue;
            try {
                resolve(install.target());
                if (install.replaces() != null) resolve(install.replaces());
                if (!install.target().equals(install.replaces()) && exists(install.target()) && !usersOther(install, mods)) present.add(install);
                else if (install.replaces() != null || state.onboarded) needed.add(install);
            } catch (IOException e) {
                LOG.warn("Not installing {}", install.file().path(), e);
            }
        }
        needed.removeAll(outdated(needed, mods));
        List<Install> onDisk = needed.stream().filter(this::stillOnDisk).toList();
        needed.removeAll(onDisk);
        Map<Install, Path> staged = downloadAll(needed);
        if (staged == null) return false;
        onDisk.forEach(install -> staged.put(install, game.resolve(install.target())));
        present.removeIf(install -> changedByHand(install.replaces()));
        staged.keySet().removeIf(install -> changedByHand(install.replaces()));
        List<Rename> renames = plan.renames().stream().filter(rename -> !changedByHand(rename.from())).toList();
        plan = new Plan(plan.installs(), plan.removals(), renames, plan.userRemoved());
        Map<String, Tracked> planned = Map.copyOf(state.files);
        if (loaderTooOld(plan, staged)) return false;
        Set<Object> lacking = lackingRequirements(plan, present, staged);
        staged.keySet().removeIf(install -> {
            if (!lacking.contains(install)) return false;
            heldBack.add(staged.get(install));
            return true;
        });

        List<String> installed = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> removed = new ArrayList<>();

        for (Rename rename : plan.renames()) {
            if (lacking.contains(rename)) continue;
            try {
                rename(rename.from(), state.files.get(rename.from()).sha1(), rename.to());
            } catch (IOException e) {
                LOG.warn("Could not rename {} to {}", rename.from(), rename.to(), e);
                continue;
            }
            state.files.put(rename.to(), state.files.remove(rename.from()));
            changes++;
            save();
        }

        for (Install install : present) {
            try {
                swap(install.replaces(), replaced(install), install.file().sha1(), install.target());
            } catch (IOException e) {
                LOG.warn("Not installing {}", install.target(), e);
                continue;
            }
            track(install);
        }

        Map<String, String> userModIds = null;
        for (Map.Entry<Install, Path> entry : staged.entrySet()) {
            Install install = entry.getKey();
            try {
                if (install.replaces() == null) {
                    if (userModIds == null) userModIds = userModIds();
                    if (!makeWay(install, entry.getValue(), userModIds, mods)) {
                        heldBack.add(entry.getValue());
                        continue;
                    }
                }
                swap(install.replaces(), replaced(install), install.file().sha1(), install.target());
            } catch (IOException e) {
                LOG.warn("Could not install {}", install.target(), e);
                heldBack.add(entry.getValue());
                continue;
            }
            track(install);
            (install.replaces() == null ? installed : updated).add(install.target());
        }

        for (String path : plan.removals()) {
            // another bundle entry took the file over
            if (!planned.get(path).equals(state.files.get(path))) continue;
            if (ownDependency(path)) {
                LOG.info("Keeping {}: OneClient needs it", path);
                state.files.remove(path);
                save();
                continue;
            }
            try {
                put(path, state.files.get(path).sha1(), null);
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

    private boolean loaderTooOld(Plan plan, Map<Install, Path> staged) {
        Set<String> needs = new TreeSet<>();
        staged.forEach((install, jar) -> {
            if (!install.disabled()) needs.addAll(unmetLoader(jar));
        });
        for (Rename rename : plan.renames()) {
            if (!rename.to().endsWith(DISABLED)) needs.addAll(unmetLoader(content(rename.from())));
        }
        if (needs.isEmpty()) return false;
        LOG.warn("Not applying the bundles: Fabric Loader is {}, mods need {}", loaderVersion, needs);
        notice(Kind.FAILED, updateLoader(needs) + " Your mods stay as they are until then.", List.of());
        return true;
    }

    private Set<Object> lackingRequirements(Plan plan, List<Install> present, Map<Install, Path> staged) throws IOException {
        Map<Object, Path> arriving = new LinkedHashMap<>();
        staged.forEach((install, jar) -> {
            if (!install.disabled()) arriving.put(install, jar);
        });
        plan.renames().forEach(rename -> {
            if (!rename.to().endsWith(DISABLED)) arriving.put(rename, content(rename.from()));
        });
        if (arriving.isEmpty()) return Set.of();
        Set<String> leaving = new HashSet<>();
        plan.removals().forEach(path -> {
            if (!ownDependency(path)) leaving.add(path);
        });
        plan.renames().forEach(rename -> leaving.add(rename.from()));
        present.forEach(install -> leaving.add(install.replaces()));
        Set<Object> held = new LinkedHashSet<>();
        Set<String> missing = new TreeSet<>();
        for (boolean found = true; found; ) {
            found = false;
            Set<String> gone = new HashSet<>(leaving);
            staged.keySet().forEach(install -> {
                if (install.replaces() != null && !held.contains(install)) gone.add(install.replaces());
            });
            List<Path> coming = new ArrayList<>();
            arriving.forEach((item, jar) -> {
                if (!held.contains(item)) coming.add(jar);
            });
            Set<String> ids = activeIds(gone, coming);
            for (Map.Entry<Object, Path> entry : arriving.entrySet()) {
                if (held.contains(entry.getKey())) continue;
                Set<String> unmet = unmet(entry.getValue(), ids);
                if (unmet.isEmpty()) continue;
                held.add(entry.getKey());
                missing.addAll(unmet);
                found = true;
            }
        }
        if (!held.isEmpty()) {
            String names = held.stream().map(item -> item instanceof Install install ? fileName(install.file().path()) : fileName(((Rename) item).to()))
                .collect(Collectors.joining(", "));
            LOG.warn("Not switching on {}: missing {}", names, missing);
            notice(Kind.FAILED, "Not switching on " + names + ": it needs " + String.join(", ", missing)
                + ", which is off or missing. Turn that mod back on to get it.", List.of());
        }
        return held;
    }

    private Set<String> activeIds(Set<String> leaving, Collection<Path> arriving) throws IOException {
        Set<String> ids = new HashSet<>(environment);
        for (String path : listMods()) {
            if (!path.endsWith(".jar") || leaving.contains(path)) continue;
            Mod mod = mod(content(path), true);
            if (mod != null) ids.addAll(mod.ids());
        }
        for (Path jar : arriving) {
            Mod mod = mod(jar, true);
            if (mod != null) ids.addAll(mod.ids());
        }
        return ids;
    }

    private Set<String> unmet(Path jar, Set<String> ids) {
        Mod mod = mod(jar, false);
        if (mod == null) return Set.of();
        Set<String> unmet = new TreeSet<>(mod.depends());
        unmet.removeAll(ids);
        return unmet;
    }

    private String updateLoader(Set<String> needs) {
        return "Fabric Loader " + loaderVersion.getFriendlyString() + " is too old, some mods need "
            + String.join(", ", needs) + ". Update Fabric Loader to get them.";
    }

    private List<String> unmetLoader(Path jar) {
        if (loaderVersion == null) return List.of();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("fabric.mod.json");
            if (entry == null || !(metadata(zip.getInputStream(entry)).get("depends") instanceof JsonObject depends)) return List.of();
            JsonElement wanted = depends.get("fabricloader");
            if (wanted == null) return List.of();
            List<String> ranges = new ArrayList<>();
            if (wanted instanceof JsonArray any) any.forEach(range -> ranges.add(range.getAsString()));
            else ranges.add(wanted.getAsString());
            for (VersionPredicate range : VersionPredicate.parse(ranges)) {
                if (range.test(loaderVersion)) return List.of();
            }
            return ranges;
        } catch (Exception e) {
            LOG.warn("Could not read which Fabric Loader {} needs", jar, e);
            return List.of();
        }
    }

    private boolean stillOnDisk(Install install) {
        Pending queued = state.pending.get(install.target());
        return queued != null && install.file().sha1().equals(queued.expect());
    }

    private boolean usersOther(Install install, Map<String, String> mods) {
        String own = mods.get(install.target());
        return install.replaces() == null && own != null && !own.equals(install.file().sha1()) && !state.files.containsKey(install.target());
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
                bySha.computeIfAbsent(file.sha1(), sha1 -> pool.submit(() -> download(file.urls(), sha1, staged(sha1))));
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

    private boolean makeWay(Install install, Path staged, Map<String, String> userModIds, Map<String, String> mods) throws IOException {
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
            refuseChanged(copy, mods.get(copy));
            String[] user = modIdAndVersion(content(copy));
            if (user == null || !older(user[1], bundled[1])) {
                LOG.info("Not installing {}: your own copy of mod {} is the same or newer", path, bundled[0]);
                return false;
            }
        }
        if (!copies.contains(path)) refuseOverwrite(path, install.file().sha1());
        for (String copy : copies) {
            try {
                rename(copy, mods.get(copy), copy + DISABLED);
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
        for (String jar : listMods()) {
            if (!jar.endsWith(".jar") || state.files.containsKey(jar)) continue;
            String[] mod = modIdAndVersion(content(jar));
            if (mod != null) ids.put(jar, mod[0]);
        }
        return ids;
    }

    private static String[] modIdAndVersion(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("fabric.mod.json");
            if (entry == null) return null;
            JsonObject json = metadata(zip.getInputStream(entry));
            return new String[]{json.get("id").getAsString(), json.has("version") ? json.get("version").getAsString() : ""};
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonObject metadata(InputStream in) {
        return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private boolean ownDependency(String path) {
        String[] mod = modIdAndVersion(content(path));
        return mod != null && ownDependencies.contains(mod[0]);
    }

    private record Mod(String name, Set<String> ids, Set<String> depends) {
    }

    private Mod mod(Path jar, boolean nested) {
        String key = jar + " " + jar.toFile().lastModified() + " " + nested;
        return readMods.computeIfAbsent(key, k -> readMod(jar, nested));
    }

    private Mod withNested(String path, Mod mod) {
        return Objects.requireNonNullElse(mod(content(path), true), mod);
    }

    private static Mod readMod(Path jar, boolean nested) {
        try (FileSystem zip = FileSystems.newFileSystem(jar)) {
            Set<String> ids = new HashSet<>();
            JsonObject json = addIds(zip, ids, nested);
            if (json == null) return null;
            String name = string(json, "name");
            return new Mod(name != null ? name : json.get("id").getAsString(), ids,
                json.get("depends") instanceof JsonObject depends ? depends.keySet() : Set.of());
        } catch (Exception e) {
            LOG.warn("Could not read {}", jar, e);
            return null;
        }
    }

    private static JsonObject addIds(FileSystem jar, Set<String> ids, boolean nested) throws IOException {
        Path file = jar.getPath("fabric.mod.json");
        if (!Files.exists(file)) return null;
        JsonObject json = metadata(Files.newInputStream(file));
        ids.add(json.get("id").getAsString());
        if (json.get("provides") instanceof JsonArray provides) provides.forEach(id -> ids.add(id.getAsString()));
        if (nested && json.get("jars") instanceof JsonArray jars) {
            for (JsonElement element : jars) {
                Path inner = jar.getPath(element.getAsJsonObject().get("file").getAsString());
                if (!Files.exists(inner)) continue;
                try (FileSystem zip = FileSystems.newFileSystem(inner)) {
                    addIds(zip, ids, true);
                }
            }
        }
        return json;
    }

    Leaving leaving(String bundle, String key, Choice choice) throws IOException {
        Map<String, Boolean> taken = new TreeMap<>(config.bundles);
        Map<String, Map<String, Choice>> choices = new TreeMap<>();
        state.choices.forEach((name, byKey) -> choices.put(name, new TreeMap<>(byKey)));
        if (key == null) taken.put(bundle, false);
        else if (bundle != null) Planner.choose(choices, bundle, key, choice);
        else loaded.stream().filter(b -> b.files().stream().anyMatch(f -> f.key().equals(key)))
            .forEach(b -> Planner.choose(choices, b.name(), key, choice));
        Map<String, Set<String>> typeOptOuts = new TreeMap<>();
        state.typeOptOuts.forEach((name, types) -> typeOptOuts.put(name, new TreeSet<>(types)));
        Set<String> keep = state.files.values().stream().map(Tracked::bundle).collect(Collectors.toSet());
        loaded.forEach(b -> keep.remove(b.name()));
        Set<String> missing = new HashSet<>();
        for (String path : state.files.keySet()) {
            if (!exists(path)) missing.add(path);
        }
        Plan plan = Planner.plan(loaded, taken, choices, keep, state.files, missing, typeOptOuts);
        Set<String> going = new HashSet<>();
        plan.renames().forEach(rename -> going.add(rename.from()));
        plan.installs().stream().filter(Install::disabled).forEach(install -> going.add(install.replaces()));
        for (String path : plan.removals()) {
            if (!ownDependency(path)) going.add(path);
        }

        Map<String, Mod> on = new TreeMap<>();
        for (String path : listMods()) {
            Mod mod = path.endsWith(".jar") ? mod(content(path), false) : null;
            if (mod != null) on.put(path, mod);
        }
        going.retainAll(on.keySet());
        Set<String> gone = new HashSet<>();
        going.forEach(path -> gone.addAll(withNested(path, on.remove(path)).ids()));
        if (on.values().stream().allMatch(mod -> Collections.disjoint(mod.depends(), gone))) return new Leaving(going.size(), List.of());
        on.replaceAll(this::withNested);
        List<Dependent> dependents = new ArrayList<>();
        for (boolean found = true; found; ) {
            Set<String> left = new HashSet<>();
            on.values().forEach(mod -> left.addAll(mod.ids()));
            found = on.entrySet().removeIf(entry -> {
                Mod mod = entry.getValue();
                if (mod.depends().stream().noneMatch(id -> gone.contains(id) && !left.contains(id))) return false;
                dependents.add(new Dependent(entry.getKey(), mod.name()));
                gone.addAll(mod.ids());
                return true;
            });
        }
        return new Leaving(going.size(), List.copyOf(dependents));
    }

    void disable(List<String> paths) throws IOException {
        for (String path : paths) {
            if (exists(path)) refuseOverwrite(path + DISABLED, current(path));
        }
        for (String path : paths) {
            Tracked tracked = state.files.get(path);
            if (tracked != null) {
                state.choices.values().forEach(byKey -> byKey.replace(tracked.key(), Choice.ENABLED, Choice.DISABLED));
                choose(tracked.bundle(), tracked.key(), Choice.DISABLED);
                for (Bundle bundle : loaded) {
                    if (bundle.files().stream().anyMatch(f -> f.key().equals(tracked.key()))) choose(bundle.name(), tracked.key(), Choice.DISABLED);
                }
            } else if (exists(path)) {
                rename(path, current(path), path + DISABLED);
                changes++;
            }
        }
        save();
    }

    private void track(Install install) throws IOException {
        if (install.replaces() != null) state.files.remove(install.replaces());
        state.files.put(install.target(), new Tracked(install.bundle(), install.file().key(), install.file().sha1()));
        changes++;
        save();
    }

    private Path staged(String sha1) {
        return dir.resolve(Deleter.STAGING).resolve(sha1);
    }

    private String stage(Path file) throws IOException {
        String sha1 = sha1(file);
        if (sha1 == null) throw new NoSuchFileException(file.toString());
        Path copy = staged(sha1);
        if (!Files.exists(copy)) {
            Path part = staged(sha1 + ".part");
            Files.createDirectories(part.getParent());
            Files.copy(file, part, StandardCopyOption.REPLACE_EXISTING);
            move(part, copy);
        }
        return sha1;
    }

    private String current(String path) throws IOException {
        Pending queued = state.pending.get(path);
        return queued == null ? sha1(game.resolve(path)) : queued.want();
    }

    private Path content(String path) {
        Pending queued = state.pending.get(path);
        return queued == null || queued.want() == null ? game.resolve(path) : staged(queued.want());
    }

    boolean exists(String path) {
        Pending queued = state.pending.get(path);
        return queued == null ? Files.exists(game.resolve(path)) : queued.want() != null;
    }

    private void refuseOverwrite(String path, String sha1) throws IOException {
        String there = current(path);
        if (there != null && !there.equals(sha1)) throw new FileAlreadyExistsException(path);
    }

    private String replaced(Install install) {
        return install.replaces() == null ? null : state.files.get(install.replaces()).sha1();
    }

    private void rename(String from, String expect, String to) throws IOException {
        swap(from, expect, stage(content(from)), to);
    }

    private void swap(String from, String expect, String sha1, String to) throws IOException {
        if (to.equals(from)) {
            put(to, expect, sha1);
            return;
        }
        if (!to.startsWith("mods/") && exists(to)) throw new FileAlreadyExistsException(to);
        refuseOverwrite(to, sha1);
        // checked before anything is queued, so the new file does not end up beside one the player put there
        if (from != null) refuseChanged(from, expect);
        put(to, null, sha1);
        if (from != null) put(from, expect, null);
    }

    private boolean changedByHand(String path) {
        if (path == null) return false;
        try {
            refuseChanged(path, state.files.get(path).sha1());
            return false;
        } catch (IOException e) {
            LOG.warn("Not updating {}", path, e);
            return true;
        }
    }

    private void refuseChanged(String path, String expect) throws IOException {
        Pending queued = state.pending.get(path);
        if (!Objects.equals(current(path), expect) || queued != null && !Objects.equals(sha1(resolve(path)), queued.expect())) throw changed(path);
    }

    private static IOException changed(String path) {
        return new IOException(path + " was changed by hand; leaving it alone");
    }

    private void put(String path, String expect, String want) throws IOException {
        Path file = resolve(path);
        Pending queued = state.pending.get(path);
        String disk = sha1(file);
        Pending next = new Pending(queued == null ? expect : queued.expect(), want);
        if (Objects.equals(disk, want) || !Objects.equals(disk, next.expect())) {
            state.pending.remove(path);
            if (!Objects.equals(disk, want)) throw changed(path);
            return;
        }
        if (want != null && !want.equals(next.expect()) && !Files.exists(staged(want))) throw new NoSuchFileException(staged(want).toString());
        state.pending.put(path, next);
    }

    private void commit() throws IOException, InterruptedException {
        Path mods = game.resolve("mods");
        boolean wait = state.pending.keySet().stream().anyMatch(path -> path.startsWith("mods/") && locked.test(game.resolve(path)));
        Deleter.finish(game, state.pending, wait ? file -> file.startsWith(mods) || locked.test(file) : locked, 1, LOG::info, () -> { });
        save();
    }

    private void catchUp() {
        try {
            Path list = dir.resolve(Deleter.LIST);
            if (Files.exists(list)) {
                state.pending.keySet().retainAll(Deleter.read(list).keySet());
                save();
                Files.delete(list);
            }
            if (state.deferred == null) return;
            for (Deferred d : state.deferred) queue(d);
            state.deferred = null;
            save();
        } catch (IOException e) {
            LOG.warn("Could not read what the last session left to do", e);
        }
    }

    private void queue(Deferred d) throws IOException {
        if (d.delete() == null || d.stagedFrom() != null && !Files.exists(Path.of(d.stagedFrom()))) return;
        String disk = sha1(resolve(d.delete()));
        String expect = d.sha1() == null ? disk : d.sha1();
        String want = d.stagedFrom() == null ? null : stage(Path.of(d.stagedFrom()));
        if (d.delete().equals(d.moveTo())) {
            state.pending.put(d.delete(), new Pending(expect, want));
            return;
        }
        if (want != null) {
            String there = sha1(resolve(d.moveTo()));
            if (there != null && !there.equals(want)) return;
            state.pending.put(d.moveTo(), new Pending(there, want));
        }
        state.pending.put(d.delete(), new Pending(expect, null));
    }

    private void settle() throws IOException, InterruptedException {
        commit();
        if (state.pending.values().stream().anyMatch(p -> p.want() != null && !Files.exists(staged(p.want())))) {
            LOG.warn("The files for {} are gone; starting over with what is on disk", state.pending.keySet());
            state.files.keySet().removeAll(state.pending.keySet());
            state.pending.clear();
        }
        save();
    }

    private void finishAfterExit() {
        if (exitHookAdded) return;
        exitHookAdded = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (state.pending.isEmpty()) return;
            try {
                Path jar = Path.of(Deleter.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                Path helper = jar;
                if (Files.isRegularFile(jar)) {
                    helper = dir.resolve("deleter.jar");
                    Files.copy(jar, helper, StandardCopyOption.REPLACE_EXISTING);
                }
                Deleter.write(dir.resolve(Deleter.LIST), state.pending);
                new ProcessBuilder(javaExecutable(), "-cp", helper.toString(), Deleter.class.getName(),
                    String.valueOf(ProcessHandle.current().pid()), game.toString())
                    .directory(game.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            } catch (Exception e) {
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

    private List<Found> shippedJars(Map<String, String> mods) {
        List<Found> found = new ArrayList<>();
        mods.forEach((path, sha1) -> {
            if (!path.endsWith(".jar") || state.files.containsKey(path)) return;
            loaded.stream().flatMap(bundle -> bundle.files().stream())
                .filter(file -> file.sha1().equals(sha1) && !switchedOff(file.key()))
                .findFirst()
                .ifPresent(file -> found.add(new Found(path, file.key(), sha1)));
        });
        return found;
    }

    private List<Install> outdated(List<Install> installs, Map<String, String> mods) {
        List<Install> fresh = installs.stream()
            .filter(i -> i.replaces() == null && i.file().key().startsWith("m:modrinth:"))
            .toList();
        Set<String> mine = new HashSet<>();
        mods.forEach((path, sha1) -> {
            if (path.endsWith(".jar") && !state.files.containsKey(path)) mine.add(sha1);
        });
        if (fresh.isEmpty() || mine.isEmpty()) return List.of();
        try {
            Set<String> all = new HashSet<>(mine);
            fresh.forEach(i -> all.add(i.file().sha1()));
            JsonObject versions = modrinthVersions(all);
            Map<String, Instant> newest = new HashMap<>();
            for (String sha1 : mine) {
                Instant at = published(versions, sha1);
                if (at != null) {
                    newest.merge("m:modrinth:" + versions.getAsJsonObject(sha1).get("project_id").getAsString(), at,
                        (a, b) -> a.isAfter(b) ? a : b);
                }
            }
            return fresh.stream().filter(i -> {
                Instant own = newest.get(i.file().key());
                Instant shipped = published(versions, i.file().sha1());
                return own != null && shipped != null && !shipped.isAfter(own);
            }).toList();
        } catch (IOException | RuntimeException | InterruptedException e) {
            LOG.warn("Could not compare your mods with the bundles' on Modrinth", e);
            return List.of();
        }
    }

    private static Instant published(JsonObject versions, String sha1) {
        JsonElement version = versions.get(sha1);
        String at = version == null || !version.isJsonObject() ? null : string(version.getAsJsonObject(), "date_published");
        return at == null ? null : Instant.parse(at);
    }

    private JsonObject modrinthVersions(Set<String> sha1s) throws IOException, InterruptedException {
        JsonObject body = new JsonObject();
        JsonArray hashes = new JsonArray();
        sha1s.forEach(hashes::add);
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
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private void checkUserMods(boolean force) throws IOException, InterruptedException {
        List<Jar> jars = new ArrayList<>();
        scanMods().forEach((path, sha1) -> {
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

    void applyUserUpdates(List<String> hashes) throws IOException, InterruptedException {
        List<String> updated = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<UserUpdate> left = new ArrayList<>();
        List<String> installed = new ArrayList<>();
        Set<String> settled = settledProjects();
        Set<String> loaderNeeds = new TreeSet<>();
        List<String> lacking = new ArrayList<>();
        Set<String> missing = new TreeSet<>();
        for (UserUpdate update : state.userUpdates) {
            if (!hashes.contains(update.hash())) {
                left.add(update);
                continue;
            }
            if (!stillPresent(update)) continue;
            Set<String> settledBefore = settled == null ? Set.of() : Set.copyOf(settled);
            try {
                Staged staged = userMods.download(update, dir.resolve(Deleter.STAGING));
                String to = "mods/" + staged.fileName();
                resolve(to);
                if (!to.endsWith(DISABLED)) {
                    requireLoader(staged.file());
                    if (settled != null) installDependencies(staged, settled, installed, 1);
                    Set<String> unmet = unmet(staged.file(), activeIds(Set.of(update.path()), List.of(staged.file())));
                    if (!unmet.isEmpty()) {
                        if (settled != null) settled.retainAll(settledBefore);
                        missing.addAll(unmet);
                        lacking.add(fileName(update.path()));
                        left.add(update);
                        continue;
                    }
                }
                swap(update.path(), update.hash(), stage(staged.file()), to);
                updated.add(to);
                changes++;
            } catch (LoaderTooOld e) {
                if (settled != null) settled.retainAll(settledBefore);
                loaderNeeds.addAll(e.needs);
                left.add(update);
            } catch (IOException | InterruptedException e) {
                LOG.warn("Could not update {}", update.path(), e);
                failed.add(update.path());
                left.add(update);
            }
        }
        state.userUpdates = List.copyOf(left);
        save();
        if (!installed.isEmpty()) notice(Kind.INSTALLED, null, installed);
        if (!updated.isEmpty()) notice(Kind.UPDATED, null, updated);
        if (!failed.isEmpty()) notice(Kind.FAILED, "Could not update every mod", failed);
        if (!loaderNeeds.isEmpty()) notice(Kind.FAILED, updateLoader(loaderNeeds), List.of());
        if (!lacking.isEmpty()) notice(Kind.FAILED, "Not updating " + String.join(", ", lacking) + ": it needs "
            + String.join(", ", missing) + ", which is off or missing. Turn that mod back on to get it.", List.of());
        commit();
        finishAfterExit();
        noticeRestart();
    }

    private Set<String> settledProjects() {
        try {
            Map<String, String> mods = scanMods();
            JsonObject versions = modrinthVersions(new HashSet<>(mods.values()));
            Set<String> settled = new HashSet<>();
            mods.forEach((path, sha1) -> {
                if (!(versions.get(sha1) instanceof JsonObject version)) return;
                settled.add(string(version, "project_id"));
                if (path.endsWith(".jar")) {
                    UserModUpdater.required(version).forEach(d -> settled.add(d.project()));
                }
            });
            settled.remove(null);
            return settled;
        } catch (IOException | RuntimeException | InterruptedException e) {
            LOG.warn("Could not look up your mods on Modrinth; updating without new dependencies", e);
            return null;
        }
    }

    private static final class LoaderTooOld extends Exception {
        final List<String> needs;

        LoaderTooOld(List<String> needs) {
            super(null, null, false, false);
            this.needs = needs;
        }
    }

    private void requireLoader(Path jar) throws LoaderTooOld {
        List<String> needs = unmetLoader(jar);
        if (!needs.isEmpty()) throw new LoaderTooOld(needs);
    }

    private void installDependencies(Staged mod, Set<String> settled, List<String> installed, int depth) throws InterruptedException, LoaderTooOld {
        for (Dependency dependency : mod.required()) {
            if (settled.contains(dependency.project())) continue;
            try {
                Staged staged = userMods.download(dependency, mcVersion, dir.resolve(Deleter.STAGING));
                if (!settled.add(staged.project()) || bundleHas(staged.project()) || hasMod(staged.file())) continue;
                requireLoader(staged.file());
                if (depth < DEPENDENCY_DEPTH) installDependencies(staged, settled, installed, depth + 1);
                Set<String> unmet = unmet(staged.file(), activeIds(Set.of(), List.of(staged.file())));
                if (!unmet.isEmpty()) {
                    LOG.warn("Not installing dependency {}: missing {}", staged.fileName(), unmet);
                    continue;
                }
                String to = "mods/" + staged.fileName();
                swap(null, null, stage(staged.file()), to);
                installed.add(to);
                changes++;
            } catch (IOException | RuntimeException e) {
                LOG.warn("Could not install dependency {}", dependency, e);
            }
        }
    }

    private boolean bundleHas(String project) {
        String key = "m:modrinth:" + project;
        return switchedOff(key) || state.files.values().stream().anyMatch(t -> t.key().equals(key));
    }

    private boolean hasMod(Path jar) throws IOException {
        String[] mod = modIdAndVersion(jar);
        if (mod == null) return false;
        for (String path : listMods()) {
            String[] own = modIdAndVersion(content(path));
            if (own != null && own[0].equals(mod[0])) return true;
        }
        return false;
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
        if (installedAt != null) return installedAt.endsWith(DISABLED) && switchedOff(file.key()) ? Choice.DISABLED : Choice.ENABLED;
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
        state.pending.values().stream().map(Pending::want).filter(Objects::nonNull).forEach(want -> live.add(staged(want)));
        for (String sub : List.of("bundles", Deleter.STAGING)) {
            Path folder = dir.resolve(sub);
            if (!Files.isDirectory(folder)) continue;
            try (var stream = Files.list(folder)) {
                for (Path path : stream.toList()) {
                    if (!live.contains(path) && !heldBack.contains(path)) Files.deleteIfExists(path);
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

    static String string(JsonObject json, String member) {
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
        if (rel.isEmpty() || rel.contains("\\") || rel.contains("\n") || !path.startsWith(game) || path.equals(game)) {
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
}
