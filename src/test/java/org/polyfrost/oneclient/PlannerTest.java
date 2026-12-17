package org.polyfrost.oneclient;

import org.junit.jupiter.api.Test;
import org.polyfrost.oneclient.Planner.Bundle;
import org.polyfrost.oneclient.Planner.BundleFile;
import org.polyfrost.oneclient.Planner.Found;
import org.polyfrost.oneclient.Planner.Install;
import org.polyfrost.oneclient.Planner.Plan;
import org.polyfrost.oneclient.Planner.Tracked;
import org.polyfrost.oneclient.api.BundleService.Choice;
import org.polyfrost.oneclient.api.BundleService.FileRef;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlannerTest {
    private static BundleFile file(String path, String key, String sha1, boolean enabled) {
        return new BundleFile(path, key, sha1, List.of("https://example.invalid/" + sha1), enabled);
    }

    private static Bundle bundle(String name, BundleFile... files) {
        return new Bundle(name, true, List.of(files), null);
    }

    @Test
    void updatesRemovesAndAdds() {
        Bundle perf = bundle("Performance",
            file("mods/sodium-2.jar", "m:modrinth:sodium", "s2", true),
            file("mods/new.jar", "m:modrinth:new", "n1", true),
            file("mods/optional.jar", "m:modrinth:opt", "o1", false));
        Map<String, Tracked> tracked = Map.of(
            "mods/sodium-1.jar", new Tracked("Performance", "m:modrinth:sodium", "s1"),
            "mods/dropped.jar", new Tracked("Performance", "m:modrinth:dropped", "d1"),
            "mods/same.jar", new Tracked("Performance", "m:modrinth:gone-from-disk", "g1"));

        Plan plan = Planner.plan(List.of(perf), Map.of(), Map.of(), Set.of(), tracked, Set.of("mods/same.jar"));

        assertEquals(Set.of(
            new Install("Performance", perf.files().get(0), "mods/sodium-1.jar", false),
            new Install("Performance", perf.files().get(1), null, false)), Set.copyOf(plan.installs()));
        assertEquals(List.of("mods/dropped.jar"), plan.removals());
        assertEquals(Set.of(new FileRef("Performance", "m:modrinth:gone-from-disk")), plan.userRemoved());
    }

    @Test
    void unchangedFileIsLeftAlone() {
        Bundle hud = bundle("HUD", file("mods/a.jar", "m:modrinth:a", "a1", true));
        Plan plan = Planner.plan(List.of(hud), Map.of(), Map.of(), Set.of(), Map.of("mods/a.jar", new Tracked("HUD", "m:modrinth:a", "a1")), Set.of());
        assertEquals(List.of(), plan.installs());
        assertEquals(List.of(), plan.removals());
    }

    @Test
    void fileMovingBetweenBundlesIsKept() {
        Bundle qol = bundle("QoL", file("mods/a.jar", "m:modrinth:a", "a1", true));
        Plan plan = Planner.plan(List.of(qol), Map.of(), Map.of(), Set.of(), Map.of("mods/a.jar", new Tracked("HUD", "m:modrinth:a", "a1")), Set.of());
        assertEquals(List.of(), plan.installs());
        assertEquals(List.of(), plan.removals());
    }

    @Test
    void keptBundleIsNotTouchedOrDuplicated() {
        Bundle qol = bundle("QoL", file("mods/a.jar", "m:modrinth:a", "a2", true));
        Plan plan = Planner.plan(List.of(qol), Map.of(), Map.of(), Set.of("HUD"), Map.of("mods/a-old.jar", new Tracked("HUD", "m:modrinth:a", "a1"),
                "mods/b.jar", new Tracked("HUD", "m:modrinth:b", "b1")), Set.of());
        assertEquals(List.of(), plan.installs());
        assertEquals(List.of(), plan.removals());
    }

    @Test
    void userRemovedKeyIsNotReAdded() {
        Bundle hud = bundle("HUD", file("mods/a.jar", "m:modrinth:a", "a2", true));
        Plan plan = Planner.plan(List.of(hud), Map.of(), Map.of("Old", Map.of("m:modrinth:a", Choice.REMOVED)), Set.of(), Map.of(), Set.of());
        assertEquals(List.of(), plan.installs());
    }

    @Test
    void deselectedBundleIsRemoved() {
        Plan plan = Planner.plan(List.of(), Map.of(), Map.of(), Set.of(), Map.of("mods/a.jar", new Tracked("HUD", "m:modrinth:a", "a1")), Set.of());
        assertEquals(List.of("mods/a.jar"), plan.removals());
    }

    @Test
    void adoptsLauncherJars() {
        Bundle perf = bundle("Performance",
            file("mods/sodium-2.jar", "m:modrinth:sodium", "s2", true),
            file("mods/lithium-2.jar", "m:modrinth:lithium", "l2", true),
            file("mods/chat-2.jar", "m:modrinth:chat", "c2", true));
        Map<String, Tracked> tracked = new TreeMap<>(Map.of(
            "mods/lithium-1.jar", new Tracked("Performance", "m:modrinth:lithium", "l1")));
        Set<String> missing = new HashSet<>(Set.of("mods/lithium-1.jar"));

        Planner.adopt(List.of(perf), Map.of(), Map.of("Old", Map.of("m:modrinth:chat", Choice.REMOVED)), tracked, missing, List.of(
            new Found("mods/sodium-1.jar", "m:modrinth:sodium", "s1"),
            new Found("mods/lithium-1b.jar", "m:modrinth:lithium", "l1b"),
            new Found("mods/chat-1.jar", "m:modrinth:chat", "c1"),
            new Found("mods/mine.jar", "m:modrinth:mine", "x")));

        assertEquals(Map.of(
            "mods/sodium-1.jar", new Tracked("Performance", "m:modrinth:sodium", "s1"),
            "mods/lithium-1b.jar", new Tracked("Performance", "m:modrinth:lithium", "l1b")), tracked);
        assertEquals(Set.of(), missing);

        Plan plan = Planner.plan(List.of(perf), Map.of(), Map.of("Old", Map.of("m:modrinth:chat", Choice.REMOVED)), Set.of(), tracked, missing);
        assertEquals(Set.of(
            new Install("Performance", perf.files().get(0), "mods/sodium-1.jar", false),
            new Install("Performance", perf.files().get(1), "mods/lithium-1b.jar", false)), Set.copyOf(plan.installs()));
    }
}
