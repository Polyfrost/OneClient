package org.polyfrost.oneclient.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.polyfrost.oneclient.api.BundleService;
import org.polyfrost.oneclient.api.BundleService.Snapshot;
import org.polyfrost.oneclient.api.BundleService.UpdateMode;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MenuPromptsTest {
    @AfterEach
    void clear() {
        BundleService.INSTANCE.set(null);
        BundleState.INSTANCE.getShown().clear();
    }

    @Test
    void onboardingWaitsUntilTheCatalogHasLoaded() {
        List<String> calls = new ArrayList<>();
        Snapshot empty = snapshot(true);
        BundleService.INSTANCE.set((BundleService) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{BundleService.class}, (proxy, method, args) -> {
                calls.add(method.getName());
                return switch (method.getName()) {
                    case "snapshot" -> empty;
                    case "drainNotices" -> List.of();
                    default -> null;
                };
            }));

        assertNull(new MenuPrompts().apply(null));
        assertFalse(calls.contains("markOnboarded"));
        assertEquals(Set.of(), BundleState.INSTANCE.getShown());
    }

    @Test
    void promptsAgainOnceTheUpdaterFinishesOnAnOpenMenu() {
        PromptTrigger trigger = new PromptTrigger();
        Object menu = new Object();
        Snapshot loaded = snapshot(false);
        assertFalse(trigger.due(menu, null));
        assertFalse(trigger.due(menu, snapshot(true)));
        assertTrue(trigger.due(menu, loaded));
        assertFalse(trigger.due(menu, loaded));
        assertTrue(trigger.due(menu, snapshot(false)));
        assertFalse(trigger.due(null, loaded));
        assertTrue(trigger.due(menu, loaded));
    }

    private static Snapshot snapshot(boolean busy) {
        return new Snapshot(List.of(), List.of(), List.of(), List.of(), UpdateMode.PROMPT, busy, false, 0, false);
    }
}
