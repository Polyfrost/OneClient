package org.polyfrost.oneclient;

import org.polyfrost.oneclient.api.BundleService.Choice;
import org.polyfrost.oneclient.api.BundleService.FileRef;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

final class Planner {
    static final String DISABLED_SUFFIX = ".disabled";

    private Planner() {
    }

    record BundleFile(
        String path,
        String key,
        String sha1,
        List<String> urls,
        boolean enabled,
        boolean hidden,
        boolean advanced,
        String name,
        String description,
        List<String> authors,
        String icon
    ) {
        BundleFile(String path, String key, String sha1, List<String> urls, boolean enabled) {
            this(path, key, sha1, urls, enabled, false, false, null, null, List.of(), null);
        }

        boolean optional() {
            return !enabled && !hidden && !advanced;
        }

        String type() {
            int slash = path.indexOf('/');
            return slash < 0 ? "" : path.substring(0, slash);
        }
    }

    record Bundle(String name, String category, boolean enabledByDefault, List<BundleFile> files, Path archive) {
        Bundle(String name, boolean enabledByDefault, List<BundleFile> files, Path archive) {
            this(name, null, enabledByDefault, files, archive);
        }
    }

    record Tracked(String bundle, String key, String sha1) {
    }

    record Install(String bundle, BundleFile file, String replaces, boolean disabled) {
        String target() {
            return disabled ? file.path() + DISABLED_SUFFIX : file.path();
        }
    }

    record Rename(String from, String to) {
    }

    record Plan(List<Install> installs, List<String> removals, List<Rename> renames, Set<FileRef> userRemoved) {
    }

    record Found(String path, String key, String sha1) {
    }

    private record Target(String bundle, BundleFile file, boolean disabled) {
        String path() {
            return disabled ? file.path() + DISABLED_SUFFIX : file.path();
        }
    }

    static String basePath(String path) {
        return path.endsWith(DISABLED_SUFFIX) ? path.substring(0, path.length() - DISABLED_SUFFIX.length()) : path;
    }

    static void adopt(
        List<Bundle> loaded,
        Map<String, Boolean> taken,
        Map<String, Map<String, Choice>> choices,
        Map<String, Tracked> tracked,
        Set<String> missing,
        List<Found> found
    ) {
        Choices view = new Choices(loaded, taken, choices, tracked, Map.of());
        Set<String> present = new HashSet<>();
        tracked.forEach((path, t) -> {
            if (!missing.contains(path)) present.add(t.key());
        });
        for (Found f : found) {
            Target target = view.resolve(f.key(), null);
            if (target == null || !target.file().sha1().equals(f.sha1()) || !present.add(f.key())) continue;
            tracked.values().removeIf(t -> t.key().equals(f.key()));
            tracked.put(f.path(), new Tracked(target.bundle(), f.key(), f.sha1()));
        }
        missing.retainAll(tracked.keySet());
    }

    static Plan plan(
        List<Bundle> loaded,
        Map<String, Boolean> taken,
        Map<String, Map<String, Choice>> choices,
        Set<String> keep,
        Map<String, Tracked> tracked,
        Set<String> missing,
        Map<String, Set<String>> typeOptOuts
    ) {
        Map<String, Map<String, Choice>> planned = new TreeMap<>();
        choices.forEach((bundle, byKey) -> planned.put(bundle, new TreeMap<>(byKey)));
        Choices view = new Choices(loaded, taken, planned, tracked, typeOptOuts);
        List<Install> installs = new ArrayList<>();
        List<String> removals = new ArrayList<>();
        List<Rename> renames = new ArrayList<>();
        Set<FileRef> userRemoved = new LinkedHashSet<>();
        Set<String> handled = new HashSet<>();

        for (Map.Entry<String, Tracked> entry : tracked.entrySet()) {
            String path = entry.getKey();
            Tracked old = entry.getValue();
            if (keep.contains(old.bundle())) {
                handled.add(old.key());
                continue;
            }
            if (missing.contains(path)) {
                userRemoved.add(new FileRef(old.bundle(), old.key()));
                continue;
            }
            Target target = handled.add(old.key()) ? view.resolve(old.key(), old.bundle()) : null;
            if (target == null) {
                removals.add(path);
            } else if (!target.file().sha1().equals(old.sha1())) {
                installs.add(new Install(target.bundle(), target.file(), path, target.disabled()));
            } else {
                String want = target.disabled() ? basePath(path) + DISABLED_SUFFIX : basePath(path);
                if (!want.equals(path)) renames.add(new Rename(path, want));
            }
        }
        userRemoved.forEach(ref -> {
            handled.add(ref.key());
            choose(planned, ref.bundle(), ref.key(), Choice.DISABLED);
        });

        for (Bundle bundle : loaded) {
            Set<String> optedOut = view.taken(bundle) ? view.remember(bundle, typeOptOuts) : Set.of();
            for (BundleFile file : bundle.files()) {
                if (handled.contains(file.key()) || !view.wantsEnabled(bundle, file)) continue;
                if (view.own(bundle.name(), file.key()) == null && optedOut.contains(file.type())) continue;
                handled.add(file.key());
                installs.add(new Install(bundle.name(), file, null, false));
            }
        }
        return new Plan(installs, removals, renames, userRemoved);
    }

    static Plan plan(
        List<Bundle> loaded,
        Map<String, Boolean> taken,
        Map<String, Map<String, Choice>> choices,
        Set<String> keep,
        Map<String, Tracked> tracked,
        Set<String> missing
    ) {
        return plan(loaded, taken, choices, keep, tracked, missing, new HashMap<>());
    }

    static List<String> bundleOffers(List<Bundle> loaded, Set<String> answeredBundles) {
        return loaded.stream()
            .filter(b -> !b.enabledByDefault() && !answeredBundles.contains(b.name()))
            .map(Bundle::name)
            .distinct()
            .toList();
    }

    static List<FileRef> optionalOffers(
        List<Bundle> loaded,
        Map<String, Boolean> taken,
        Map<String, Map<String, Choice>> choices,
        Map<String, Tracked> tracked,
        Set<String> answeredOptional,
        Map<String, Set<String>> typeOptOuts
    ) {
        Choices view = new Choices(loaded, taken, choices, tracked, typeOptOuts);
        Set<String> skip = new HashSet<>(view.trackedKeys);
        for (Bundle bundle : loaded) {
            for (BundleFile file : bundle.files()) {
                if (view.wantsEnabled(bundle, file)) skip.add(file.key());
            }
        }
        List<FileRef> offers = new ArrayList<>();
        for (Bundle bundle : loaded) {
            if (!view.taken(bundle)) continue;
            Set<String> optedOut = view.optedOutTypes(bundle);
            for (BundleFile file : bundle.files()) {
                if (!file.optional()
                    || skip.contains(file.key())
                    || view.effective(bundle.name(), file.key()) != null
                    || optedOut.contains(file.type())
                    || answeredOptional.contains(bundle.name() + "/" + file.key())) continue;
                skip.add(file.key());
                offers.add(new FileRef(bundle.name(), file.key()));
            }
        }
        return offers;
    }

    static void choose(Map<String, Map<String, Choice>> choices, String bundle, String key, Choice choice) {
        if (choice == Choice.ENABLED) {
            choices.values().forEach(byKey -> byKey.remove(key, Choice.REMOVED));
        }
        choices.computeIfAbsent(bundle, b -> new TreeMap<>()).put(key, choice);
    }

    static void turnOn(
        List<Bundle> loaded,
        Map<String, Boolean> taken,
        Map<String, Map<String, Choice>> choices,
        Map<String, Tracked> tracked,
        Map<String, Set<String>> typeOptOuts,
        String bundle,
        String key
    ) {
        Map<String, Map<String, Choice>> cleared = new TreeMap<>();
        choices.forEach((name, byKey) -> {
            Map<String, Choice> kept = new TreeMap<>(byKey);
            if (kept.get(key) != Choice.ENABLED) kept.remove(key);
            if (!kept.isEmpty()) cleared.put(name, kept);
        });
        Choices view = new Choices(loaded, taken, cleared, tracked, typeOptOuts);
        boolean onWithoutARecord = loaded.stream().filter(b -> b.name().equals(bundle) && view.taken(b))
            .anyMatch(b -> b.files().stream().anyMatch(f -> f.key().equals(key) && f.enabled()
                && (view.trackedKeys.contains(key) || !view.optedOutTypes(b).contains(f.type()))));
        if (!onWithoutARecord) {
            choose(choices, bundle, key, Choice.ENABLED);
            return;
        }
        choices.clear();
        choices.putAll(cleared);
    }

    static void migrate(State state, List<Bundle> loaded) {
        state.removed.removeIf(key -> {
            boolean shipped = false;
            for (Bundle bundle : loaded) {
                if (bundle.files().stream().noneMatch(f -> f.key().equals(key))) continue;
                state.choices.computeIfAbsent(bundle.name(), b -> new TreeMap<>()).putIfAbsent(key, Choice.REMOVED);
                shipped = true;
            }
            return shipped;
        });
    }

    private static final class Choices {
        final List<Bundle> loaded;
        final Map<String, Boolean> taken;
        final Map<String, Map<String, Choice>> choices;
        final Map<String, Tracked> tracked;
        final Map<String, Set<String>> remembered;
        final Set<String> trackedKeys = new HashSet<>();
        final Set<String> declined = new HashSet<>();
        private Set<String> sharedKeys;

        Choices(
            List<Bundle> loaded,
            Map<String, Boolean> taken,
            Map<String, Map<String, Choice>> choices,
            Map<String, Tracked> tracked,
            Map<String, Set<String>> remembered
        ) {
            this.loaded = loaded;
            this.taken = taken;
            this.choices = choices;
            this.tracked = tracked;
            this.remembered = remembered;
            tracked.values().forEach(t -> trackedKeys.add(t.key()));
            for (Bundle bundle : loaded) {
                if (!taken(bundle)) declined.add(bundle.name());
            }
        }

        boolean taken(Bundle bundle) {
            return taken.getOrDefault(bundle.name(), bundle.enabledByDefault());
        }

        Choice own(String bundle, String key) {
            Map<String, Choice> byKey = choices.get(bundle);
            return byKey == null ? null : byKey.get(key);
        }

        Choice effective(String bundle, String key) {
            Choice fallback = null;
            for (Map.Entry<String, Map<String, Choice>> entry : choices.entrySet()) {
                Choice choice = entry.getValue().get(key);
                if (choice == Choice.REMOVED) return Choice.REMOVED;
                if (choice == Choice.DISABLED && !declined.contains(entry.getKey())) fallback = Choice.DISABLED;
            }
            Choice own = own(bundle, key);
            return own != null ? own : fallback;
        }

        boolean wantsEnabled(Bundle bundle, BundleFile file) {
            Choice choice = effective(bundle.name(), file.key());
            if (!taken(bundle)) return choice == Choice.ENABLED;
            return choice == null ? file.enabled() : choice == Choice.ENABLED;
        }

        boolean wantsDisabled(Bundle bundle, BundleFile file) {
            return taken(bundle) && effective(bundle.name(), file.key()) == Choice.DISABLED;
        }

        Target resolve(String key, String bundle) {
            Target enabled = null;
            Target disabled = null;
            for (Bundle candidate : loaded) {
                boolean preferred = candidate.name().equals(bundle);
                for (BundleFile file : candidate.files()) {
                    if (!file.key().equals(key)) continue;
                    if (wantsEnabled(candidate, file)) {
                        if (enabled == null || preferred) enabled = new Target(candidate.name(), file, false);
                    } else if (wantsDisabled(candidate, file)) {
                        if (disabled == null || preferred) disabled = new Target(candidate.name(), file, true);
                    }
                }
            }
            return enabled != null ? enabled : disabled;
        }

        Set<String> optedOutTypes(Bundle bundle) {
            Map<String, Boolean> allOff = signals(bundle);
            Set<String> types = new HashSet<>();
            allOff.forEach((type, off) -> {
                if (off) types.add(type);
            });
            for (String type : remembered.getOrDefault(bundle.name(), Set.of())) {
                if (!allOff.containsKey(type)) types.add(type);
            }
            return types;
        }

        Set<String> remember(Bundle bundle, Map<String, Set<String>> into) {
            Set<String> types = optedOutTypes(bundle);
            signals(bundle).forEach((type, off) -> {
                if (off) {
                    into.computeIfAbsent(bundle.name(), b -> new TreeSet<>()).add(type);
                } else if (into.containsKey(bundle.name())) {
                    into.get(bundle.name()).remove(type);
                    if (into.get(bundle.name()).isEmpty()) into.remove(bundle.name());
                }
            });
            return types;
        }

        private Map<String, Boolean> signals(Bundle bundle) {
            Set<String> shared = sharedKeys();
            Map<String, Boolean> allOff = new HashMap<>();
            for (BundleFile file : bundle.files()) {
                if (file.hidden() || shared.contains(file.key())) continue;
                Choice choice = effective(bundle.name(), file.key());
                if ((choice == null || choice == Choice.DISABLED) && !trackedKeys.contains(file.key())) continue;
                allOff.merge(file.type(), choice == Choice.DISABLED || choice == Choice.REMOVED, Boolean::logicalAnd);
            }
            return allOff;
        }

        private Set<String> sharedKeys() {
            if (sharedKeys != null) return sharedKeys;
            Set<String> engaged = new HashSet<>();
            tracked.values().forEach(t -> engaged.add(t.bundle()));
            choices.forEach((name, byKey) -> {
                if (!byKey.isEmpty()) engaged.add(name);
            });
            Map<String, Integer> counts = new HashMap<>();
            for (Bundle bundle : loaded) {
                if (!taken(bundle) || !engaged.contains(bundle.name())) continue;
                bundle.files().stream().map(BundleFile::key).distinct().forEach(key -> counts.merge(key, 1, Integer::sum));
            }
            sharedKeys = new HashSet<>();
            counts.forEach((key, count) -> {
                if (count > 1) sharedKeys.add(key);
            });
            return sharedKeys;
        }
    }
}
