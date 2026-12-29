package org.polyfrost.oneclient;

import org.polyfrost.oneclient.api.BundleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

final class BundleServiceImpl implements BundleService {
    private static final Logger LOG = LoggerFactory.getLogger("BundleUpdater");

    private final BundleUpdater updater;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Bundle Updater");
        thread.setDaemon(true);
        return thread;
    });
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean rerunQueued = new AtomicBoolean();
    private final Object lock = new Object();
    private Snapshot snapshot;
    private final List<Notice> notices = new ArrayList<>();
    private boolean busy;

    BundleServiceImpl(BundleUpdater updater) {
        this.updater = updater;
        snapshot = updater.snapshot(false);
    }

    CompletableFuture<Void> start() {
        return CompletableFuture.runAsync(() -> {
            updater.dropChangedUpdates();
            runNow(false);
        }, executor);
    }

    @Override
    public Snapshot snapshot() {
        synchronized (lock) {
            return snapshot;
        }
    }

    @Override
    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    @Override
    public void setBundleEnabled(String bundle, boolean enabled, List<String> alsoDisable) {
        List<String> copy = List.copyOf(alsoDisable);
        change(() -> {
            updater.disable(copy);
            if (!enabled && !updater.state.onboarded && !updater.leaving(bundle, null, Choice.DISABLED).dependents().isEmpty()) {
                updater.state.files.values().removeIf(tracked -> tracked.bundle().equals(bundle)
                    || Boolean.FALSE.equals(updater.config.bundles.get(tracked.bundle())));
                updater.save();
            }
            updater.config.bundles.put(bundle, enabled);
            updater.saveConfig();
        });
    }

    @Override
    public void answerBundleOffer(String bundle, boolean take) {
        change(() -> {
            if (take) updater.config.bundles.put(bundle, true);
            updater.state.answeredBundles.add(bundle);
            updater.saveConfig();
            updater.save();
        });
    }

    @Override
    public void setFileChoice(String bundle, String key, Choice choice, List<String> alsoDisable) {
        List<String> copy = List.copyOf(alsoDisable);
        change(() -> {
            updater.disable(copy);
            updater.choose(bundle, key, choice);
            updater.save();
        });
    }

    @Override
    public CompletableFuture<Leaving> leaving(String bundle, String key, Choice choice) {
        return CompletableFuture.supplyAsync(() -> {
            if (rerunQueued.get()) runNow(false);
            try {
                return updater.leaving(bundle, key, choice);
            } catch (IOException e) {
                LOG.error("Could not look up what needs {} {}", bundle, key, e);
                throw new CompletionException(e);
            }
        }, executor);
    }

    @Override
    public void answerOptionalOffers(List<FileRef> offered, List<FileRef> take) {
        change(() -> {
            for (FileRef ref : take) updater.choose(ref.bundle(), ref.key(), Choice.ENABLED);
            for (FileRef ref : offered) updater.state.answeredOptional.add(ref.bundle() + "/" + ref.key());
            updater.save();
        });
    }

    @Override
    public void setUpdateMode(UpdateMode mode) {
        task(() -> {
            updater.config.updateMode = mode;
            updater.saveConfig();
        });
    }

    @Override
    public void applyUserUpdates(List<String> hashes) {
        List<String> copy = List.copyOf(hashes);
        task(() -> {
            setBusy(true);
            try {
                updater.applyUserUpdates(copy);
            } finally {
                setBusy(false);
            }
        });
    }

    @Override
    public void declineUserUpdates(List<String> hashes) {
        List<String> copy = List.copyOf(hashes);
        task(() -> updater.declineUserUpdates(copy));
    }

    @Override
    public CompletableFuture<Void> checkNow() {
        return run(true);
    }

    @Override
    public void markOnboarded() {
        change(() -> {
            updater.state.onboarded = true;
            updater.save();
        });
    }

    @Override
    public List<Notice> drainNotices() {
        synchronized (lock) {
            List<Notice> drained = List.copyOf(notices);
            notices.clear();
            return drained;
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private void change(Step step) {
        task(() -> {
            step.run();
            if (!rerunQueued.getAndSet(true)) {
                executor.execute(() -> {
                    rerunQueued.set(false);
                    runNow(false);
                });
            }
        });
    }

    private CompletableFuture<Void> run(boolean force) {
        return CompletableFuture.runAsync(() -> runNow(force), executor);
    }

    private void runNow(boolean force) {
        setBusy(true);
        try {
            updater.run(force);
        } catch (Exception e) {
            LOG.error("Bundle update failed", e);
            updater.failed("Bundle update failed: " + e.getMessage());
        } finally {
            setBusy(false);
        }
    }

    private CompletableFuture<Void> task(Step step) {
        return CompletableFuture.runAsync(() -> {
            try {
                step.run();
            } catch (Exception e) {
                LOG.error("Could not save a bundle change", e);
                updater.failed("Could not save a bundle change: " + e.getMessage());
            }
            publish();
        }, executor);
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        publish();
    }

    private void publish() {
        synchronized (lock) {
            snapshot = updater.snapshot(busy);
            notices.addAll(updater.drainNotices());
        }
        listeners.forEach(Runnable::run);
    }
}
