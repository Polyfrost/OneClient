package org.polyfrost.oneclient;

import org.junit.jupiter.api.Test;
import org.polyfrost.oneclient.Planner.Bundle;
import org.polyfrost.oneclient.Planner.BundleFile;
import org.polyfrost.oneclient.Planner.Install;
import org.polyfrost.oneclient.Planner.Plan;
import org.polyfrost.oneclient.Planner.Rename;
import org.polyfrost.oneclient.Planner.Tracked;
import org.polyfrost.oneclient.api.BundleService.Choice;
import org.polyfrost.oneclient.api.BundleService.FileRef;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChoicePlannerTest {
    private static final String BUNDLE = "Test Bundle";
    private static final String SHARED = "Shared Bundle";
    private static final String SODIUM = "m:modrinth:sodium";
    private static final String NEWCOMER = "m:modrinth:newcomer";
    private static final String LOOKS = "m:modrinth:looks";
    private static final String FABRIC_API = "m:modrinth:fabric-api";

    private static BundleFile file(String path, String key, String sha1, boolean enabled) {
        return new BundleFile(path, key, sha1, List.of("https://example.invalid/" + sha1), enabled);
    }

    private static BundleFile sodium(boolean enabled) {
        return file("mods/sodium.jar", SODIUM, "s1", enabled);
    }

    private static BundleFile sodiumV2() {
        return file("mods/sodium.jar", SODIUM, "s2", true);
    }

    private static final BundleFile NEWCOMER_FILE = file("mods/newcomer.jar", NEWCOMER, "n1", true);
    private static final BundleFile LOOKS_FILE = file("resourcepacks/looks.zip", LOOKS, "l1", true);
    private static final BundleFile FABRIC_API_FILE = file("mods/fabric-api.jar", FABRIC_API, "f1", true);
    private static final BundleFile HIDDEN_DEP = new BundleFile("mods/lib.jar", "m:modrinth:lib", "h1",
        List.of("https://example.invalid/h1"), true, true, false, null, null, List.of(), null);

    private static Bundle bundle(String name, BundleFile... files) {
        return new Bundle(name, true, List.of(files), null);
    }

    private static Bundle optIn(String name, BundleFile... files) {
        return new Bundle(name, false, List.of(files), null);
    }

    private static final class Setup {
        final List<Bundle> loaded = new ArrayList<>();
        final Map<String, Boolean> taken = new HashMap<>();
        final Map<String, Map<String, Choice>> choices = new TreeMap<>();
        final Map<String, Tracked> tracked = new TreeMap<>();
        final Set<String> missing = new HashSet<>();
        final Set<String> keep = new HashSet<>();
        final Map<String, Set<String>> typeOptOuts = new TreeMap<>();

        Setup(Bundle... bundles) {
            loaded.addAll(List.of(bundles));
        }

        Setup trackSodium() {
            tracked.put("mods/sodium.jar", new Tracked(BUNDLE, SODIUM, "s1"));
            return this;
        }

        Setup trackDisabledSodium() {
            tracked.put("mods/sodium.jar.disabled", new Tracked(BUNDLE, SODIUM, "s1"));
            return this;
        }

        Setup choose(String bundle, String key, Choice choice) {
            choices.computeIfAbsent(bundle, b -> new TreeMap<>()).put(key, choice);
            return this;
        }

        Plan plan() {
            return Planner.plan(loaded, taken, choices, keep, tracked, missing, typeOptOuts);
        }

        List<String> added() {
            return plan().installs().stream().filter(i -> i.replaces() == null).map(i -> i.file().key()).toList();
        }

        List<FileRef> offers(Set<String> answered) {
            return Planner.optionalOffers(loaded, taken, choices, tracked, answered, typeOptOuts);
        }
    }

    private static void assertNoChange(Plan plan) {
        assertEquals(List.of(), plan.installs());
        assertEquals(List.of(), plan.removals());
        assertEquals(List.of(), plan.renames());
    }

    @Test
    void modStillInManifestIsNotRemoved() {
        assertNoChange(new Setup(bundle(BUNDLE, sodium(true))).trackSodium().plan());
    }

    @Test
    void modDroppedFromManifestIsRemoved() {
        assertEquals(List.of("mods/sodium.jar"), new Setup(bundle(BUNDLE)).trackSodium().plan().removals());
    }

    @Test
    void disabledModDroppedFromManifestIsStillRemoved() {
        Plan plan = new Setup(bundle(BUNDLE)).trackDisabledSodium().choose(BUNDLE, SODIUM, Choice.DISABLED).plan();
        assertEquals(List.of("mods/sodium.jar.disabled"), plan.removals());
    }

    @Test
    void userDisabledModIsNotTreatedAsARemoval() {
        assertNoChange(new Setup(bundle(BUNDLE, sodium(true))).trackDisabledSodium().choose(BUNDLE, SODIUM, Choice.DISABLED).plan());
    }

    @Test
    void disablingAFileRenamesItAndEnablingRenamesItBack() {
        Setup off = new Setup(bundle(BUNDLE, sodium(true))).trackSodium().choose(BUNDLE, SODIUM, Choice.DISABLED);
        assertEquals(List.of(new Rename("mods/sodium.jar", "mods/sodium.jar.disabled")), off.plan().renames());

        Setup on = new Setup(bundle(BUNDLE, sodium(true))).trackDisabledSodium().choose(BUNDLE, SODIUM, Choice.ENABLED);
        assertEquals(List.of(new Rename("mods/sodium.jar.disabled", "mods/sodium.jar")), on.plan().renames());

        Setup noChoice = new Setup(bundle(BUNDLE, sodium(true))).trackDisabledSodium();
        assertEquals(List.of(new Rename("mods/sodium.jar.disabled", "mods/sodium.jar")), noChoice.plan().renames(),
            "a file switched off with no choice on record follows the bundle default");
    }

    @Test
    void deletedBundledModIsRemovedAndNotReinstalled() {
        Plan plan = new Setup(bundle(BUNDLE, sodiumV2())).trackDisabledSodium().choose(BUNDLE, SODIUM, Choice.REMOVED).plan();
        assertEquals(List.of("mods/sodium.jar.disabled"), plan.removals());
        assertEquals(List.of(), plan.installs());
    }

    @Test
    void deletingABundledFileRecordsTheRemovalUnderItsBundle() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true))).trackSodium();
        setup.missing.add("mods/sodium.jar");
        Plan plan = setup.plan();
        assertNoChange(plan);
        assertEquals(Set.of(new FileRef(BUNDLE, SODIUM)), plan.userRemoved());
    }

    @Test
    void deletedModIsNotReAddedByAnotherBundle() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true)), bundle(SHARED, sodium(true), NEWCOMER_FILE))
            .choose(BUNDLE, SODIUM, Choice.REMOVED)
            .choose(SHARED, NEWCOMER, Choice.ENABLED);
        assertEquals(List.of(NEWCOMER), setup.added());
    }

    @Test
    void userDisabledModStillTakesUpdates() {
        Plan plan = new Setup(bundle(BUNDLE, sodiumV2())).trackDisabledSodium().choose(BUNDLE, SODIUM, Choice.DISABLED).plan();
        assertEquals(List.of(new Install(BUNDLE, sodiumV2(), "mods/sodium.jar.disabled", true)), plan.installs());
        assertEquals("mods/sodium.jar.disabled", plan.installs().get(0).target());
        assertEquals(List.of(), plan.removals());
        assertEquals(List.of(), plan.renames());
    }

    @Test
    void liveBundleTakesOnNewCatalogFiles() {
        assertEquals(List.of(NEWCOMER), new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE)).trackSodium().added());
    }

    @Test
    void emptiedBundleDoesNotTakeOnNewCatalogFiles() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE)).trackDisabledSodium().choose(BUNDLE, SODIUM, Choice.DISABLED);
        assertEquals(List.of(), setup.added());
    }

    @Test
    void removedBundleContentDoesNotTakeOnNewCatalogFiles() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE)).choose(BUNDLE, SODIUM, Choice.REMOVED);
        assertEquals(List.of(), setup.added());
    }

    @Test
    void optingASingleFileInKeepsTheBundleLive() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE)).trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED)
            .choose(BUNDLE, NEWCOMER, Choice.ENABLED);
        assertEquals(List.of(NEWCOMER), setup.added());
    }

    @Test
    void switchingANewModOnBesideSwitchedOffOnesInstallsIt() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE, LOOKS_FILE)).trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED)
            .choose(BUNDLE, LOOKS, Choice.ENABLED)
            .choose(BUNDLE, NEWCOMER, Choice.ENABLED);
        assertTrue(setup.added().contains(NEWCOMER));
    }

    @Test
    void delistedBundleContentIsRemoved() {
        assertEquals(List.of("mods/sodium.jar"), new Setup().trackSodium().plan().removals());
    }

    @Test
    void delistedBundleContentAnotherBundleStillShipsIsKept() {
        assertNoChange(new Setup(bundle("Successor Bundle", sodium(true))).trackSodium().plan());

        Setup declined = new Setup(optIn("Successor Bundle", sodium(true))).trackSodium();
        assertEquals(List.of("mods/sodium.jar"), declined.plan().removals(), "only a taken bundle keeps it");
    }

    @Test
    void trackedBundleThatFailedToLoadIsNotRemoved() {
        Setup setup = new Setup().trackSodium();
        setup.keep.add(BUNDLE);
        assertNoChange(setup.plan());
    }

    @Test
    void disablingEveryModStopsNewModsWhileAResourcePackStaysOn() {
        BundleFile optionalMod = file("mods/extra.jar", "m:modrinth:extra", "e1", false);
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE, LOOKS_FILE, optionalMod)).trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED)
            .choose(BUNDLE, LOOKS, Choice.ENABLED);
        assertEquals(List.of(LOOKS), setup.added());
        assertEquals(List.of(), setup.offers(Set.of()), "mods were switched off so a new mod must not be offered either");
    }

    @Test
    void aModEveryBundleShipsDoesNotKeepADisabledBundleTakingNewMods() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE, FABRIC_API_FILE), bundle(SHARED, FABRIC_API_FILE))
            .trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED);
        setup.tracked.put("mods/fabric-api.jar", new Tracked(SHARED, FABRIC_API, "f1"));
        assertEquals(List.of(), setup.added());
    }

    @Test
    void aHiddenDependencyOnlyThisBundleShipsDoesNotHoldItOpen() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE, HIDDEN_DEP))
            .trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED);
        setup.tracked.put("mods/lib.jar", new Tracked(BUNDLE, HIDDEN_DEP.key(), "h1"));
        assertEquals(List.of(), setup.added());
    }

    @Test
    void switchingOneModOffBeforeAnythingIsInstalledKeepsTheRest() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE)).choose(BUNDLE, SODIUM, Choice.DISABLED);
        assertEquals(List.of(NEWCOMER), setup.added());
        assertEquals(Map.of(), setup.typeOptOuts);
    }

    @Test
    void anUnrelatedCatalogBundleSharingAModDoesNotUndoTheOptOut() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE, LOOKS_FILE), bundle("Unrelated Bundle", sodium(true)))
            .trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED)
            .choose(BUNDLE, LOOKS, Choice.ENABLED);
        assertEquals(List.of(LOOKS), setup.added());
        assertEquals(List.of(), setup.plan().renames(), "the other bundle does not switch sodium back on");
    }

    @Test
    void aDisableFiledUnderAnotherBundleStillOptsTheModsOut() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE, LOOKS_FILE))
            .trackDisabledSodium()
            .choose("Old Bundle", SODIUM, Choice.DISABLED)
            .choose(BUNDLE, LOOKS, Choice.ENABLED);
        assertEquals(List.of(LOOKS), setup.added());
        assertEquals(List.of(), setup.plan().renames());
    }

    @Test
    void theCatalogDroppingEverySwitchedOffModKeepsTheOptOut() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), LOOKS_FILE))
            .trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED)
            .choose(BUNDLE, LOOKS, Choice.ENABLED);
        setup.plan();

        BundleFile optionalMod = file("mods/extra.jar", "m:modrinth:extra", "e1", false);
        setup.loaded.set(0, bundle(BUNDLE, NEWCOMER_FILE, LOOKS_FILE, optionalMod));
        assertFalse(setup.added().contains(NEWCOMER), "mods stay opted out after the catalog replaces them");
        assertEquals(List.of(), setup.offers(Set.of()), "the offer list must remember the opt-out too");

        Planner.choose(setup.choices, BUNDLE, LOOKS, Choice.ENABLED);
        assertFalse(setup.added().contains(NEWCOMER), "switching a resource pack on must not opt the mods back in");

        Planner.choose(setup.choices, BUNDLE, NEWCOMER, Choice.ENABLED);
        assertTrue(setup.added().contains(NEWCOMER), "switching a mod back on opts the mods back in");
        assertEquals(List.of(new FileRef(BUNDLE, optionalMod.key())), setup.offers(Set.of()));
    }

    @Test
    void anOptInBundleCountsAsTakenOnlyOnARecordedChoice() {
        Setup setup = new Setup(optIn("Opt In", NEWCOMER_FILE));
        assertEquals(List.of(), setup.added());
        setup.taken.put("Opt In", true);
        assertEquals(List.of(NEWCOMER), setup.added());
    }

    @Test
    void takingABundleAtThePromptRecordsTheChoice() {
        List<Bundle> loaded = List.of(bundle(BUNDLE, sodium(true)), optIn("Opt In", NEWCOMER_FILE));
        assertEquals(List.of("Opt In"), Planner.bundleOffers(loaded, Set.of()));
        assertEquals(List.of(), Planner.bundleOffers(loaded, Set.of("Opt In")));
    }

    @Test
    void turningABundleDownRemovesWhatItInstalled() {
        Setup setup = new Setup(optIn(BUNDLE, sodium(true), NEWCOMER_FILE)).trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED);
        setup.tracked.put("mods/newcomer.jar", new Tracked(BUNDLE, NEWCOMER, "n1"));
        setup.taken.put(BUNDLE, false);
        Plan plan = setup.plan();
        assertEquals(Set.of("mods/sodium.jar.disabled", "mods/newcomer.jar"), Set.copyOf(plan.removals()));
        assertEquals(List.of(), plan.installs());
        assertEquals(Map.of(SODIUM, Choice.DISABLED), setup.choices.get(BUNDLE), "a mod the user switched off stays off");
    }

    @Test
    void holdingOneModOfADeclinedBundleDoesNotBringTheRest() {
        Setup setup = new Setup(optIn("Opt In", sodium(true), FABRIC_API_FILE));
        assertEquals(List.of(), setup.added(), "an opt-in bundle nobody took adds nothing");

        setup.choose("Opt In", SODIUM, Choice.ENABLED);
        assertEquals(List.of(SODIUM), setup.added());
    }

    @Test
    void aDisableUnderADeclinedBundleDoesNotSwitchOffATakenBundlesCopy() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true)), optIn("Declined", sodium(true))).trackSodium()
            .choose("Declined", SODIUM, Choice.DISABLED);
        assertNoChange(setup.plan());
    }

    @Test
    void removalFromADeclinedBundleThatBecameDefaultStillSuppresses() {
        Setup setup = new Setup(bundle("Previously optional", NEWCOMER_FILE), bundle(BUNDLE, sodium(true), NEWCOMER_FILE))
            .trackSodium()
            .choose("Previously optional", NEWCOMER, Choice.REMOVED);
        setup.taken.put("Previously optional", false);
        assertEquals(List.of(), setup.added());
    }

    @Test
    void aModDeletedUnderAnotherBundleTakesNoUpdates() {
        Plan plan = new Setup(bundle(BUNDLE, sodiumV2())).trackSodium().choose("Other Bundle", SODIUM, Choice.REMOVED).plan();
        assertEquals(List.of(), plan.installs());
    }

    @Test
    void restoringADeletedModReinstallsIt() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true)));
        Planner.choose(setup.choices, BUNDLE, SODIUM, Choice.REMOVED);
        assertEquals(List.of(), setup.added());

        Planner.choose(setup.choices, BUNDLE, SODIUM, Choice.ENABLED);
        assertEquals(Map.of(BUNDLE, Map.of(SODIUM, Choice.ENABLED)), setup.choices);
        assertEquals(List.of(SODIUM), setup.added());
    }

    @Test
    void restoringADeletedOptionalModKeepsItOptedIn() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(false))).choose(BUNDLE, SODIUM, Choice.ENABLED);
        Planner.choose(setup.choices, BUNDLE, SODIUM, Choice.REMOVED);
        assertEquals(List.of(), setup.added());
        Planner.choose(setup.choices, BUNDLE, SODIUM, Choice.ENABLED);
        assertEquals(List.of(SODIUM), setup.added());
    }

    @Test
    void restoringADeletedModKeepsEveryBundlesOptIn() {
        Map<String, Map<String, Choice>> choices = new TreeMap<>();
        Planner.choose(choices, BUNDLE, SODIUM, Choice.ENABLED);
        Planner.choose(choices, "Other Bundle", SODIUM, Choice.ENABLED);
        Planner.choose(choices, "Declined", SODIUM, Choice.ENABLED);

        Planner.choose(choices, BUNDLE, SODIUM, Choice.REMOVED);
        Planner.choose(choices, BUNDLE, SODIUM, Choice.ENABLED);

        assertEquals(Map.of(
            BUNDLE, Map.of(SODIUM, Choice.ENABLED),
            "Other Bundle", Map.of(SODIUM, Choice.ENABLED),
            "Declined", Map.of(SODIUM, Choice.ENABLED)), choices);
    }

    @Test
    void turningAModBackOnDoesNotOptIntoADeclinedBundle() {
        Map<String, Map<String, Choice>> choices = new TreeMap<>();
        Planner.choose(choices, "Declined", SODIUM, Choice.REMOVED);
        Planner.choose(choices, BUNDLE, SODIUM, Choice.DISABLED);
        Planner.choose(choices, BUNDLE, SODIUM, Choice.ENABLED);
        assertFalse(choices.get("Declined").containsValue(Choice.ENABLED));
        assertFalse(choices.get("Declined").containsValue(Choice.REMOVED), "the key is back on disk, so no removal may hold it off");
    }

    @Test
    void optionalFileIsOfferedNotInstalled() {
        BundleFile extra = file("mods/extra.jar", "m:modrinth:extra", "e1", false);
        Setup setup = new Setup(bundle(BUNDLE, sodium(true), extra)).trackSodium();
        assertEquals(List.of(), setup.added());
        assertEquals(List.of(new FileRef(BUNDLE, extra.key())), setup.offers(Set.of()));
        assertEquals(List.of(), setup.offers(Set.of(BUNDLE + "/" + extra.key())), "answered offers are not asked again");

        setup.choose(BUNDLE, extra.key(), Choice.ENABLED);
        assertEquals(List.of(extra.key()), setup.added());
        assertEquals(List.of(), setup.offers(Set.of()));
    }

    @Test
    void onlyVisibleNormalFilesOfTakenBundlesAreOffered() {
        BundleFile hidden = new BundleFile("mods/h.jar", "m:modrinth:h", "h", List.of("u"), false, true, false, null, null, List.of(), null);
        BundleFile advanced = new BundleFile("mods/a.jar", "m:modrinth:a", "a", List.of("u"), false, false, true, null, null, List.of(), null);
        BundleFile declinedOptional = file("mods/d.jar", "m:modrinth:d", "d", false);
        BundleFile enabledElsewhere = file("mods/x.jar", "m:modrinth:x", "x", false);
        Setup setup = new Setup(
            bundle(BUNDLE, hidden, advanced, enabledElsewhere),
            bundle(SHARED, file("mods/x.jar", "m:modrinth:x", "x", true)),
            optIn("Declined", declinedOptional));
        assertEquals(List.of(), setup.offers(Set.of()));
    }

    @Test
    void legacyRemovedKeysMigrateIntoChoices() {
        State state = new State();
        state.removed.addAll(Set.of(SODIUM, "m:modrinth:gone"));
        List<Bundle> loaded = List.of(bundle(BUNDLE, sodium(true)), bundle(SHARED, sodium(true)));

        Planner.migrate(state, loaded);

        assertEquals(Map.of(BUNDLE, Map.of(SODIUM, Choice.REMOVED), SHARED, Map.of(SODIUM, Choice.REMOVED)), state.choices);
        assertEquals(Set.of("m:modrinth:gone"), state.removed, "kept until a bundle ships it");
        assertEquals(List.of(), new Setup(loaded.toArray(Bundle[]::new)).choose(BUNDLE, SODIUM, Choice.REMOVED).added());
    }

    private static void turnOn(Setup setup, String bundle, String key) {
        Planner.turnOn(setup.loaded, setup.taken, setup.choices, setup.tracked, setup.typeOptOuts, bundle, key);
    }

    @Test
    void turningAModBackOnClearsEveryOffRecord() {
        Setup setup = new Setup(bundle(BUNDLE, sodium(true)), bundle(SHARED, sodium(true))).trackDisabledSodium()
            .choose(BUNDLE, SODIUM, Choice.DISABLED)
            .choose(SHARED, SODIUM, Choice.REMOVED);
        turnOn(setup, BUNDLE, SODIUM);
        assertEquals(Map.of(), setup.choices);
        assertEquals(List.of(new Rename("mods/sodium.jar.disabled", "mods/sodium.jar")), setup.plan().renames());

        setup.taken.put(BUNDLE, false);
        setup.taken.put(SHARED, false);
        assertEquals(List.of("mods/sodium.jar.disabled"), setup.plan().removals(), "it goes with its bundles");
    }

    @Test
    void turningOnAModThatIsOffWithoutARecordStoresTheChoice() {
        Setup optional = new Setup(bundle(BUNDLE, sodium(false))).trackDisabledSodium().choose(BUNDLE, SODIUM, Choice.DISABLED);
        turnOn(optional, BUNDLE, SODIUM);
        assertEquals(Map.of(BUNDLE, Map.of(SODIUM, Choice.ENABLED)), optional.choices);

        Setup declined = new Setup(optIn(BUNDLE, sodium(true))).choose(BUNDLE, SODIUM, Choice.REMOVED);
        turnOn(declined, BUNDLE, SODIUM);
        assertEquals(Map.of(BUNDLE, Map.of(SODIUM, Choice.ENABLED)), declined.choices);

        Setup optedOut = new Setup(bundle(BUNDLE, sodium(true), NEWCOMER_FILE)).choose(BUNDLE, SODIUM, Choice.REMOVED);
        assertEquals(List.of(), optedOut.added());
        turnOn(optedOut, BUNDLE, SODIUM);
        assertEquals(Map.of(BUNDLE, Map.of(SODIUM, Choice.ENABLED)), optedOut.choices);
        assertTrue(optedOut.added().contains(SODIUM));
    }
}
