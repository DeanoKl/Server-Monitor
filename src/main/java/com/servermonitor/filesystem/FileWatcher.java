package com.servermonitor.filesystem;

import com.servermonitor.config.ConfigManager;
import com.servermonitor.config.MonitorConfig;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Recursive WatchService monitor combined with debouncing, a periodic
 * reconciliation scan, rename identity matching, and a compressed baseline.
 *
 * <p>Only one event worker mutates the in-memory snapshot. The WatchService
 * thread never stats files or waits for hashing; it merely records changed
 * paths. All scanning and hashing therefore occurs off the Bukkit main thread.</p>
 */
public final class FileWatcher {
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final ConfigManager configManager;
    private final Path root;
    private final FileCategorizer categorizer;
    private final DirectoryScanner scanner;
    private final BaselineStore baselineStore;
    private final SnapshotDiffer differ;
    private final Consumer<FileChangeEvent> eventSink;
    private final Logger logger;

    private final ExecutorService eventExecutor;
    private final ExecutorService ioExecutor;
    private final ScheduledExecutorService scheduler;

    private final Map<WatchKey, Path> keyToPath = new ConcurrentHashMap<>();
    private final Map<Path, WatchKey> pathToKey = new ConcurrentHashMap<>();
    private final Object registrationLock = new Object();
    private final Map<Path, Long> pending = new ConcurrentHashMap<>();
    private final Map<Path, FileSnapshot> state = new HashMap<>();
    private final Map<Path, Tombstone> tombstones = new ConcurrentHashMap<>();

    private final AtomicLong eventsDetected = new AtomicLong();
    private final AtomicLong watchEvents = new AtomicLong();
    private final AtomicLong overflows = new AtomicLong();
    private final AtomicLong watchFailures = new AtomicLong();
    private final AtomicLong scansCompleted = new AtomicLong();
    private final AtomicLong scanErrors = new AtomicLong();
    private final AtomicLong droppedPending = new AtomicLong();
    private final AtomicInteger trackedEntries = new AtomicInteger();
    private final AtomicBoolean flushQueued = new AtomicBoolean();
    private final AtomicBoolean scanGate = new AtomicBoolean();
    private final AtomicBoolean rescanRequested = new AtomicBoolean();
    private final AtomicBoolean saveInFlight = new AtomicBoolean();
    private final AtomicLong lastWatchFailureNanos = new AtomicLong(0L);
    private final AtomicLong lastSaveNanos = new AtomicLong(0L);
    private final AtomicLong lastScanNanos = new AtomicLong(0L);
    private final AtomicLong lastBaselineAttemptNanos = new AtomicLong(0L);
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean initialised = new AtomicBoolean();

    private volatile PathFilter filter;
    private volatile WatchService watchService;
    private volatile boolean watchHealthy;
    private volatile boolean baselineReady;
    private volatile boolean recoveryScanNeeded;
    private volatile WatchState watchState = WatchState.STARTING;
    private volatile String lastEventSummary = "none";
    private volatile String lastScanSummary = "none";
    private volatile String lastError = "";
    private Thread watchThread;
    private ScheduledFuture<?> pendingFuture;
    private ScheduledFuture<?> reconcileFuture;
    private ScheduledFuture<?> saveFuture;

    public FileWatcher(ConfigManager configManager, Path root,
                       FileCategorizer categorizer, DirectoryScanner scanner,
                       BaselineStore baselineStore, SnapshotDiffer differ,
                       Consumer<FileChangeEvent> eventSink, Logger logger) {
        this.configManager = configManager;
        this.root = root.toAbsolutePath().normalize();
        this.categorizer = categorizer;
        this.scanner = scanner;
        this.baselineStore = baselineStore;
        this.differ = differ;
        this.eventSink = eventSink;
        this.logger = logger;
        this.filter = configManager.createPathFilter(this.root);
        this.eventExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "ServerMonitor-EventWorker");
            thread.setDaemon(true);
            return thread;
        });
        this.ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "ServerMonitor-IO");
            thread.setDaemon(true);
            return thread;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "ServerMonitor-Scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }

    public Path root() {
        return root;
    }

    public void start() {
        if (!initialised.compareAndSet(false, true)) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        watchState = WatchState.STARTING;
        eventExecutor.execute(this::initialise);
    }

    private void initialise() {
        try {
            OptionalBaseline previous = loadBaseline();
            try {
                openWatchService();
            } catch (IOException e) {
                lastError = "WatchService open failed";
                watchState = WatchState.DEGRADED;
                logger.log(Level.WARNING, "Unable to open filesystem watcher; reconciliation scans will be used until recovery.", e);
            }
            // Hold the scan gate across the startup gap so a native event
            // cannot start a full scan before the initial snapshot is built.
            scanGate.set(true);
            startWatchThread();
            scanInitial(previous.snapshot(), previous.existed());
            if (rescanRequested.getAndSet(false)) {
                recoveryScanNeeded = true;
            }
            scheduleTasks();
            scheduleFlush(0L);
        } catch (Throwable t) {
            scanGate.set(false);
            watchState = WatchState.FAILED;
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            logger.log(Level.SEVERE, "ServerMonitor filesystem initialisation failed", t);
        }
    }

    private OptionalBaseline loadBaseline() {
        boolean persist = configManager.config().monitoring().persistBaseline();
        if (!persist) {
            return new OptionalBaseline(Map.of(), false);
        }
        Optional<Map<Path, FileSnapshot>> loaded = baselineStore.load();
        return new OptionalBaseline(loaded.orElse(Map.of()), loaded.isPresent());
    }

    private void scanInitial(Map<Path, FileSnapshot> previous, boolean hadPersistedBaseline) {
        scanGate.set(true);
        long scanStarted = System.nanoTime();
        try {
            DirectoryScanner.ScanResult result = scanner.scan(filter);
            if (result.truncated()) {
                lastError = "Initial scan truncated at performance.max-files";
                watchState = WatchState.DEGRADED;
                logger.severe("Initial ServerMonitor scan was truncated. Raise performance.max-files; filesystem change detection is degraded.");
                // Keep the persisted baseline if available rather than applying an
                // incomplete snapshot, which would create false deletion alerts.
                state.clear();
                state.putAll(previous);
                updateTrackedCount();
                // A truncated scan is never authoritative, even when it saw
                // some entries. Only a previously persisted baseline may be
                // used until the recovery scan completes.
                baselineReady = hadPersistedBaseline;
                recoveryScanNeeded = true;
                return;
            }
            Map<Path, FileSnapshot> current = result.snapshot();
            boolean incomplete = result.errors() > 0;
            if (incomplete) {
                // An incomplete scan is not an authoritative inventory: paths
                // that failed to stat may still exist. Merge the previous
                // baseline so the next successful reconciliation does not
                // report a mass deletion, and never emit an initial diff.
                current = new LinkedHashMap<>(current);
                for (Map.Entry<Path, FileSnapshot> entry : previous.entrySet()) {
                    if (!current.containsKey(entry.getKey()) && !filter.isIgnored(entry.getKey())) {
                        current.put(entry.getKey(), entry.getValue());
                    }
                }
                lastError = "Initial scan incomplete: " + result.errors() + " path error(s)";
                logger.warning("Initial scan had " + result.errors()
                        + " path error(s); it will be retried before changes are trusted.");
            } else {
                lastError = null;
                recoveryScanNeeded = false;
            }
            state.clear();
            state.putAll(current);
            updateTrackedCount();
            // Trust only a complete scan. A prior persisted baseline remains
            // usable as the comparison base while the local snapshot is
            // partial; with no prior baseline, defer trust until a complete
            // reconciliation scan so the first real diff is not a false mass
            // creation.
            baselineReady = !incomplete || hadPersistedBaseline;
            watchState = watchHealthy && !incomplete ? WatchState.READY : WatchState.DEGRADED;
            lastScanNanos.set(System.nanoTime());
            lastScanSummary = summary(result, new SnapshotDiffer.DiffResult(
                    List.of(), 0, 0, 0, 0, 0));
            scansCompleted.incrementAndGet();
            if (incomplete) {
                recoveryScanNeeded = true;
                logger.warning("Initial snapshot retained as partial; changes will be reconciled by the next complete scan.");
                return;
            }
            SnapshotDiffer.DiffResult diff = differ.diff(previous, current);
            if (hadPersistedBaseline) {
                publish(diff.events());
                logger.info("Startup baseline compared: " + diff.total() + " offline change(s) detected.");
            } else if (!configManager.config().monitoring().initializeBaseline()) {
                // Explicit opt-in: report the initial inventory instead of
                // silently treating every existing file as pre-existing.
                publish(diff.events());
                logger.info("Initial inventory reported: " + diff.total() + " existing entries.");
            } else {
                logger.info("Initial baseline established silently; no notifications were generated for existing files.");
            }
            // The complete snapshot covers every pending path whose latest
            // native event predates the scan start. Do not re-report those
            // paths as modifications after the baseline was already built.
            pending.entrySet().removeIf(entry -> entry.getValue() <= scanStarted);
            logger.info("Initial scan complete: " + result.files() + " files, " + result.directories()
                    + " directories in " + result.durationMillis() + " ms.");
            scheduleBaselineSave();
        } catch (Throwable t) {
            scanErrors.incrementAndGet();
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            watchState = WatchState.DEGRADED;
            if (state.isEmpty() && !previous.isEmpty()) {
                state.putAll(previous);
                updateTrackedCount();
            }
            // Without a prior baseline this scan cannot be trusted to be
            // complete; a later reconciliation establishes it silently.
            baselineReady = hadPersistedBaseline;
            recoveryScanNeeded = true;
            logger.log(Level.SEVERE, "Initial filesystem scan failed", t);
        } finally {
            scanGate.set(false);
        }
    }

    public void refreshSettings() {
        this.filter = configManager.createPathFilter(root);
        // A reload can remove an ignore rule. Directories skipped by the old
        // filter were never registered, so rebuild the registrations by
        // walking the tree again (existing valid keys are left untouched).
        submitEvent(() -> {
            pruneIgnoredState();
            registerTree(root);
        });
        scheduleTasks();
        requestFullScan(false);
    }

    private void pruneIgnoredState() {
        PathFilter active = filter;
        List<Path> remove = new ArrayList<>();
        for (Path path : state.keySet()) {
            if (active.isIgnored(path)) {
                remove.add(path);
            }
        }
        for (Path path : remove) {
            state.remove(path);
        }
        pending.keySet().removeIf(active::isIgnored);
        tombstones.entrySet().removeIf(entry -> active.isIgnored(entry.getKey()));
        updateTrackedCount();
    }

    private synchronized void scheduleTasks() {
        cancel(pendingFuture);
        cancel(reconcileFuture);
        cancel(saveFuture);
        if (!running.get()) {
            return;
        }
        MonitorConfig config = configManager.config();
        pendingFuture = scheduler.scheduleWithFixedDelay(this::pendingTick, 250L, 250L, TimeUnit.MILLISECONDS);
        int reconciliationSeconds = config.monitoring().reconciliationSeconds();
        if (reconciliationSeconds > 0) {
            reconcileFuture = scheduler.scheduleWithFixedDelay(
                    () -> requestFullScan(false),
                    reconciliationSeconds,
                    reconciliationSeconds,
                    TimeUnit.SECONDS);
        }
        int saveSeconds = config.monitoring().baselineSaveIntervalSeconds();
        if (saveSeconds > 0 && config.monitoring().persistBaseline()) {
            saveFuture = scheduler.scheduleWithFixedDelay(
                    this::scheduleBaselineSave,
                    saveSeconds,
                    saveSeconds,
                    TimeUnit.SECONDS);
        }
    }

    private static void cancel(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private void pendingTick() {
        if (!running.get()) {
            return;
        }
        // A failed watcher must be recovered even while the baseline is not
        // ready. Otherwise a truncated/incomplete initial scan would block
        // watch recovery indefinitely, leaving only periodic reconciliation.
        if (!watchHealthy) {
            submitEvent(this::ensureWatchService);
        }
        if (!baselineReady || recoveryScanNeeded) {
            long now = System.nanoTime();
            long previous = lastBaselineAttemptNanos.get();
            if ((previous == 0L || now - previous >= TimeUnit.SECONDS.toNanos(30))
                    && lastBaselineAttemptNanos.compareAndSet(previous, now)) {
                requestFullScan(false);
            }
            // A persisted baseline may still be usable for a partial scan,
            // but pending native events must wait for an authoritative
            // reconciliation. Flushing them now could report a path that the
            // incomplete scan simply failed to stat as deleted.
            return;
        }
        if (baselineReady && flushQueued.compareAndSet(false, true)) {
            if (!submitEvent(() -> {
                flushQueued.set(false);
                try {
                    flushPending(false, false);
                } catch (Throwable t) {
                    lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
                    logger.log(Level.WARNING, "Filesystem event batch failed", t);
                }
            })) {
                flushQueued.set(false);
            }
        }
    }

    private void scheduleFlush(long delayMillis) {
        scheduler.schedule(() -> {
            if (running.get() && flushQueued.compareAndSet(false, true)) {
                if (!submitEvent(() -> {
                    flushQueued.set(false);
                    try {
                        flushPending(false, false);
                    } catch (Throwable t) {
                        logger.log(Level.WARNING, "Filesystem event batch failed", t);
                    }
                })) {
                    flushQueued.set(false);
                }
            }
        }, delayMillis, TimeUnit.MILLISECONDS);
    }

    private void ensureWatchService() {
        if (!running.get() || watchHealthy) {
            return;
        }
        long now = System.nanoTime();
        long last = lastWatchFailureNanos.get();
        if (last != 0L && now - last < TimeUnit.SECONDS.toNanos(2)) {
            return;
        }
        try {
            openWatchService();
            watchState = baselineReady ? WatchState.READY : WatchState.STARTING;
            logger.info("Filesystem watcher recovered.");
            // Events during the outage were not queued. Reconcile against the
            // last complete snapshot now instead of waiting for the next
            // periodic scan (which may be minutes away).
            requestFullScan(false);
        } catch (IOException | RuntimeException e) {
            lastWatchFailureNanos.set(now);
            watchState = WatchState.DEGRADED;
            lastError = "WatchService recovery failed";
            logger.log(Level.WARNING, "Filesystem watcher recovery failed; will retry.", e);
        }
    }

    private synchronized void openWatchService() throws IOException {
        if (watchHealthy && watchService != null) {
            return;
        }
        WatchService old = watchService;
        if (old != null) {
            try {
                old.close();
            } catch (IOException ignored) {
            }
        }
        keyToPath.clear();
        pathToKey.clear();
        WatchService fresh = FileSystems.getDefault().newWatchService();
        watchService = fresh;
        registerTree(root);
        WatchKey rootKey = pathToKey.get(root);
        if (rootKey == null || !rootKey.isValid()) {
            try {
                fresh.close();
            } catch (IOException ignored) {
            }
            watchService = null;
            throw new IOException("The server root directory could not be registered with WatchService");
        }
        watchHealthy = true;
        lastWatchFailureNanos.set(0L);
    }

    private void startWatchThread() {
        if (watchThread != null) {
            return;
        }
        watchThread = new Thread(this::watchLoop, "ServerMonitor-Watch");
        watchThread.setDaemon(true);
        watchThread.start();
    }

    private void watchLoop() {
        while (running.get()) {
            WatchService service = watchService;
            if (service == null || !watchHealthy) {
                sleepQuietly(500L);
                continue;
            }
            try {
                WatchKey key = service.take();
                handleWatchKey(key, service);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException e) {
                if (!running.get()) {
                    break;
                }
                boolean current;
                synchronized (this) {
                    // Recovery replaces watchService under the same monitor.
                    // Only the thread holding the *current* service may mark
                    // the watcher unhealthy; otherwise recovery can be undone
                    // by a late exception from the closed old service.
                    current = watchService == service;
                    if (current) {
                        watchHealthy = false;
                        watchService = null;
                        watchFailures.incrementAndGet();
                        lastWatchFailureNanos.set(System.nanoTime());
                    }
                }
                if (current) {
                    logger.warning("Filesystem WatchService closed unexpectedly; scheduling recovery.");
                    sleepQuietly(1000L);
                }
            } catch (Throwable t) {
                boolean current;
                synchronized (this) {
                    current = watchService == service;
                    if (current) {
                        watchFailures.incrementAndGet();
                        lastWatchFailureNanos.set(System.nanoTime());
                        watchHealthy = false;
                        watchService = null;
                    }
                }
                try {
                    service.close();
                } catch (IOException | ClosedWatchServiceException ignored) {
                }
                if (current) {
                    lastError = "Watcher failure: " + t.getClass().getSimpleName();
                    logger.log(Level.WARNING, "Filesystem watcher error; scheduling recovery", t);
                    sleepQuietly(1000L);
                }
            }
        }
    }

    private void handleWatchKey(WatchKey key, WatchService service) {
        if (!running.get()) {
            key.reset();
            return;
        }
        Path dir;
        // A newly registered key can become ready before registerTree has
        // published its key/path mapping. Publishing and looking up the
        // mapping under the same lock prevents the first event from being
        // discarded as an unknown key.
        synchronized (registrationLock) {
            dir = keyToPath.get(key);
        }
        if (dir == null) {
            key.reset();
            return;
        }
        for (WatchEvent<?> event : key.pollEvents()) {
            if (!running.get()) {
                break;
            }
            WatchEvent.Kind<?> kind = event.kind();
            if (kind == StandardWatchEventKinds.OVERFLOW) {
                overflows.incrementAndGet();
                requestFullScan(false);
                continue;
            }
            Object context = event.context();
            if (!(context instanceof Path name)) {
                continue;
            }
            Path child = dir.resolve(name).normalize();
            if (!child.startsWith(root) || filter.isIgnored(child)) {
                continue;
            }
            pending.put(child, System.nanoTime());
            watchEvents.incrementAndGet();
            if (pending.size() > configManager.config().performance().maxPendingPaths()) {
                droppedPending.addAndGet(pending.size());
                pending.clear();
                overflows.incrementAndGet();
                logger.warning("Pending filesystem paths exceeded performance.max-pending-paths; recovering with a full reconciliation scan.");
                requestFullScan(false);
            }
        }
        boolean valid = key.reset();
        if (!valid) {
            keyToPath.remove(key);
            java.nio.file.WatchKey removed = pathToKey.get(dir);
            if (removed == key) {
                pathToKey.remove(dir, key);
            }
            // An invalid key silently stops notifications for that subtree.
            // Rebuild the watch service and reconcile so a transient OS
            // invalidation cannot leave part of the server unwatched.
            watchHealthy = false;
            lastWatchFailureNanos.set(System.nanoTime());
            requestFullScan(false);
        }
        if (service != watchService) {
            // A recovery replaced the service while this key was being handled.
            key.cancel();
        }
    }

    private boolean submitEvent(Runnable task) {
        if (!running.get()) {
            return false;
        }
        try {
            eventExecutor.execute(task);
            return true;
        } catch (RuntimeException ignored) {
            // The executor is shutting down; the final flush and baseline save
            // are submitted separately by stop().
            return false;
        }
    }

    private void requestFullScan(boolean manual) {
        if (!running.get()) {
            return;
        }
        if (!scanGate.compareAndSet(false, true)) {
            // A scan is already in flight. Remember that another
            // reconciliation was requested so overflow or watch recovery
            // cannot be silently lost. The in-flight scan clears this flag
            // when it starts; a later arrival therefore forces one more scan
            // after the current one finishes.
            rescanRequested.set(true);
            recoveryScanNeeded = true;
            return;
        }
        try {
            eventExecutor.execute(() -> {
                try {
                    performFullScan(manual);
                } finally {
                    scanGate.set(false);
                }
            });
        } catch (RuntimeException e) {
            scanGate.set(false);
            if (running.get()) {
                recoveryScanNeeded = true;
                lastError = "Unable to schedule reconciliation scan";
            }
        }
    }

    public CompletableFuture<ScanReport> manualScan() {
        CompletableFuture<ScanReport> future = new CompletableFuture<>();
        if (!running.get()) {
            future.completeExceptionally(new IllegalStateException("Filesystem monitor is not running"));
            return future;
        }
        if (!scanGate.compareAndSet(false, true)) {
            future.completeExceptionally(new IllegalStateException("A scan is already in progress"));
            return future;
        }
        try {
            eventExecutor.execute(() -> {
                try {
                    ScanReport report = performFullScan(true);
                    if (report == null) {
                        future.completeExceptionally(new IllegalStateException("Scan failed or was truncated"));
                    } else {
                        future.complete(report);
                    }
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                } finally {
                    scanGate.set(false);
                }
            });
        } catch (RuntimeException e) {
            scanGate.set(false);
            future.completeExceptionally(e);
        }
        return future;
    }

    private ScanReport performFullScan(boolean manual) {
        if (!running.get()) {
            return null;
        }
        rescanRequested.set(false);
        long begin = System.nanoTime();
        long scanStarted = begin;
        DirectoryScanner.ScanResult result;
        try {
            result = scanner.scan(filter);
        } catch (Throwable t) {
            scanFailed("Reconciliation scan failed", t);
            return null;
        }
        if (result.truncated()) {
            scanErrors.incrementAndGet();
            lastError = "Scan truncated at performance.max-files";
            recoveryScanNeeded = true;
            watchState = WatchState.DEGRADED;
            logger.warning("Manual/periodic scan truncated; snapshot rejected.");
            return null;
        }
        if (result.errors() > 0) {
            // A scan that could not inspect part of the tree must not be
            // compared as if every missing path had been deleted. Keep the
            // previous state and let the watcher/next scan reconcile it.
            scanErrors.incrementAndGet();
            lastError = "Scan incomplete: " + result.errors() + " path error(s)";
            recoveryScanNeeded = true;
            watchState = WatchState.DEGRADED;
            logger.warning("Manual/periodic scan had " + result.errors()
                    + " path error(s); snapshot rejected to avoid false deletions.");
            return null;
        }
        boolean establishOnly = !baselineReady;
        SnapshotDiffer.DiffResult diff;
        try {
            diff = establishOnly
                    ? new SnapshotDiffer.DiffResult(List.of(), 0, 0, 0, 0, 0)
                    : differ.diff(state, result.snapshot());
        } catch (Throwable t) {
            scanFailed("Reconciliation diff failed", t);
            return null;
        }
        state.clear();
        state.putAll(result.snapshot());
        tombstones.clear();
        // Native events received before this complete scan are represented by
        // the scan snapshot; retaining them would duplicate every manual or
        // periodic reconciliation as a synthetic modification.
        pending.entrySet().removeIf(entry -> entry.getValue() <= scanStarted);
        baselineReady = true;
        // A request that arrived while this scan was running must not be lost
        // when the scan completes. pendingTick will schedule it immediately
        // after scanGate is released.
        recoveryScanNeeded = rescanRequested.getAndSet(false);
        lastBaselineAttemptNanos.set(0L);
        lastError = null;
        watchState = watchHealthy ? WatchState.READY : WatchState.DEGRADED;
        updateTrackedCount();
        if (!establishOnly) {
            publish(diff.events());
        } else {
            // Recovery after a partial initial scan: establish the baseline
            // silently. Reporting the whole tree as created would flood
            // Discord and misrepresent existing files.
            logger.info("Filesystem baseline established by reconciliation; existing entries were not reported as changes.");
        }
        lastScanNanos.set(begin);
        lastScanSummary = summary(result, diff);
        scansCompleted.incrementAndGet();
        if (manual || diff.total() > 0) {
            logger.info("Filesystem reconciliation: " + diff.total() + " change(s), "
                    + result.entries() + " entries in " + result.durationMillis() + " ms.");
        }
        scheduleBaselineSave();
        return new ScanReport(result.files(), result.directories(), result.ignored(),
                result.errors(), diff.total(), diff.created(), diff.modified(), diff.deleted(),
                diff.renamed(), diff.directoryChanges(), result.durationMillis(), Instant.now());
    }

    private void scanFailed(String message, Throwable error) {
        scanErrors.incrementAndGet();
        recoveryScanNeeded = true;
        watchState = WatchState.DEGRADED;
        lastError = message + ": " + error.getClass().getSimpleName();
        logger.log(Level.WARNING, message + "; the previous snapshot was retained", error);
    }

    private void scheduleBaselineSave() {
        if (!running.get() || !configManager.config().monitoring().persistBaseline() || !baselineReady) {
            return;
        }
        if (!saveInFlight.compareAndSet(false, true)) {
            return;
        }
        Map<Path, FileSnapshot> copy = new HashMap<>(state);
        try {
            ioExecutor.execute(() -> {
                try {
                    // Re-check under the same monitor used by the final shutdown
                    // save so a stale queued copy cannot overwrite a newer one.
                    synchronized (baselineStore) {
                        if (!running.get()) {
                            return;
                        }
                        if (baselineStore.save(copy)) {
                            lastSaveNanos.set(System.nanoTime());
                        } else {
                            logger.warning("Unable to save the filesystem baseline; the previous copy was kept.");
                        }
                    }
                } catch (Throwable t) {
                    logger.log(Level.WARNING, "Unable to save the filesystem baseline", t);
                } finally {
                    saveInFlight.set(false);
                }
            });
        } catch (RuntimeException e) {
            saveInFlight.set(false);
            logger.log(Level.FINE, "Baseline save skipped during shutdown: " + e.getMessage());
        }
    }

    private void flushPending(boolean force, boolean shutdown) {
        if (!baselineReady) {
            return;
        }
        long now = System.nanoTime();
        long debounceNanos = TimeUnit.MILLISECONDS.toNanos(configManager.config().performance().debounceMs());
        if (force) {
            debounceNanos = 0L;
        }
        List<Path> ready = new ArrayList<>();
        for (Map.Entry<Path, Long> entry : pending.entrySet()) {
            Path path = entry.getKey();
            long stamp = entry.getValue();
            if (now - stamp >= debounceNanos && pending.remove(path, stamp)) {
                ready.add(path);
            }
        }
        expireTombstones(now, shutdown);
        if (ready.isEmpty()) {
            // Expiring tombstones publishes the deferred deletions itself. Do
            // not run a second difference against an empty observed set: that
            // would repeatedly compare the whole tracked tree and could
            // re-report unrelated paths.
            return;
        }

        PathFilter active = filter;
        Map<Path, FileSnapshot> observed = new LinkedHashMap<>();
        for (Path path : ready) {
            if (active.isIgnored(path)) {
                state.remove(path);
                continue;
            }
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) {
                    continue;
                }
                FileSnapshot snapshot = scanner.snapshot(path, attrs, active);
                if (snapshot != null) {
                    observed.put(path, snapshot);
                }
            } catch (IOException ignored) {
                // The path is gone; deletion is handled below.
            }
        }

        // New directories are scanned as a whole before differencing. This
        // gives the conservative directory-rename matcher the complete tree
        // signature even on filesystems (notably Windows) that report a
        // directory move as a lone creation event.
        Set<Path> expandedDirs = new HashSet<>();
        for (Path path : new ArrayList<>(observed.keySet())) {
            FileSnapshot entry = observed.get(path);
            if (entry == null || !entry.directory() || state.containsKey(path)) {
                continue;
            }
            DirectoryScanner.ScanResult subtree = scanner.scanSubtree(path, active);
            if (subtree.truncated() || subtree.errors() > 0) {
                // A partial subtree must not become authoritative state; a
                // full reconciliation will retry it without false deletions.
                lastError = "Directory expansion incomplete: " + path.getFileName();
                requestFullScan(false);
                continue;
            }
            observed.putAll(subtree.snapshot());
            expandedDirs.add(path);
        }

        Map<Path, FileSnapshot> previous = new LinkedHashMap<>();
        for (Path path : ready) {
            FileSnapshot entry = state.get(path);
            if (entry != null) {
                previous.put(path, entry);
            }
        }
        // A directory that vanished from disk but has not produced its native
        // delete event yet still participates in rename matching. Include its
        // persisted subtree so an exactly matching new directory can be
        // recognised as a rename rather than a delete plus a create. Build the
        // missing-directory set first: a nested scan here would be quadratic
        // when a large world folder disappears.
        Set<Path> missingDirectories = new HashSet<>();
        for (Path path : ready) {
            FileSnapshot snapshot = state.get(path);
            if (snapshot != null && snapshot.directory()
                    && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                missingDirectories.add(path);
            }
        }
        if (!missingDirectories.isEmpty()) {
            for (Map.Entry<Path, FileSnapshot> entry : state.entrySet()) {
                Path candidate = entry.getKey();
                while (candidate != null && candidate.startsWith(root)) {
                    if (missingDirectories.contains(candidate)) {
                        previous.put(entry.getKey(), entry.getValue());
                        break;
                    }
                    if (candidate.equals(root)) {
                        break;
                    }
                    candidate = candidate.getParent();
                }
            }
        }
        for (Map.Entry<Path, Tombstone> entry : tombstones.entrySet()) {
            FileSnapshot snapshot = state.get(entry.getKey());
            if (snapshot != null) {
                previous.put(entry.getKey(), snapshot);
            }
        }
        for (Path path : observed.keySet()) {
            if (tombstones.containsKey(path)) {
                // Recreated at the same path before the rename grace elapsed.
                tombstones.remove(path);
            }
        }

        SnapshotDiffer.DiffResult diff = differ.diff(previous, observed);
        List<FileChangeEvent> events = new ArrayList<>(diff.events());
        // The native watcher reported a modification even if the file's size,
        // mtime and hash were restored before the debounce elapsed. Preserve
        // that reliable signal instead of silently losing the event.
        Set<Path> emittedPaths = new HashSet<>();
        for (FileChangeEvent event : events) {
            emittedPaths.add(event.path());
        }
        for (Map.Entry<Path, FileSnapshot> entry : observed.entrySet()) {
            FileSnapshot before = state.get(entry.getKey());
            FileSnapshot currentSnapshot = entry.getValue();
            if (before == null || before.directory() || currentSnapshot.directory()
                    || emittedPaths.contains(entry.getKey())) {
                continue;
            }
            events.add(FileChangeEvent.builder(ChangeType.FILE_MODIFIED, entry.getKey())
                    .directory(false)
                    .category(categorizer.categoryOf(entry.getKey()))
                    .timestamp(Instant.now())
                    .sizeBefore(before.size())
                    .sizeAfter(currentSnapshot.size())
                    .hashBefore(before.sha256())
                    .hashAfter(currentSnapshot.sha256())
                    .fileModifiedAt(currentSnapshot.lastModifiedMillis())
                    .extension(FileCategorizer.extension(entry.getKey()))
                    .build());
        }
        // Directory renames first; they remap state and suppress descendant noise.
        events.sort(Comparator
                .comparingInt((FileChangeEvent event) -> event.type() == ChangeType.DIRECTORY_RENAMED ? 0
                        : event.type() == ChangeType.FILE_RENAMED ? 1 : 2)
                .thenComparingInt(event -> event.path().getNameCount()));

        Set<Path> renamedOldPrefixes = new HashSet<>();
        for (FileChangeEvent event : events) {
            switch (event.type()) {
                case DIRECTORY_RENAMED -> {
                    Path oldPath = event.oldPath();
                    if (oldPath == null) {
                        continue;
                    }
                    cancelTreeKeys(oldPath);
                    moveStatePrefix(oldPath, event.path());
                    state.put(event.path(), observed.getOrDefault(event.path(),
                            new FileSnapshot(event.path(), true, 0L, 0L, null, null)));
                    tombstones.remove(oldPath);
                    renamedOldPrefixes.add(oldPath);
                    registerTree(event.path());
                    queueSubtree(event.path());
                    publish(event);
                }
                case FILE_RENAMED -> {
                    Path oldPath = event.oldPath();
                    if (oldPath != null) {
                        state.remove(oldPath);
                        tombstones.remove(oldPath);
                    }
                    FileSnapshot nowSnapshot = observed.get(event.path());
                    if (nowSnapshot != null) {
                        state.put(event.path(), nowSnapshot);
                    }
                    publish(event);
                }
                case FILE_CREATED, DIRECTORY_CREATED -> {
                    FileSnapshot nowSnapshot = observed.get(event.path());
                    FileSnapshot replacedSnapshot = state.get(event.path());
                    if (nowSnapshot != null && replacedSnapshot != null
                            && replacedSnapshot.directory() != nowSnapshot.directory()) {
                        // The path changed type in one reconciliation window.
                        // The deletion half was intentionally not tombstoned
                        // (the path is present now), so report the old object
                        // immediately before recording the new one.
                        tombstones.remove(event.path());
                        if (replacedSnapshot.directory()) {
                            int affected = countUnder(state, event.path());
                            removeUnder(state, event.path());
                            state.remove(event.path());
                            removeTombstonesUnder(event.path());
                            publish(FileChangeEvent.builder(ChangeType.DIRECTORY_DELETED, event.path())
                                    .directory(true)
                                    .category(categorizer.categoryOf(event.path()))
                                    .timestamp(Instant.now())
                                    .affectedEntries(affected)
                                    .build());
                        } else {
                            state.remove(event.path());
                            publish(FileChangeEvent.builder(ChangeType.FILE_DELETED, event.path())
                                    .directory(false)
                                    .category(categorizer.categoryOf(event.path()))
                                    .timestamp(Instant.now())
                                    .sizeBefore(replacedSnapshot.size())
                                    .hashBefore(replacedSnapshot.sha256())
                                    .fileModifiedAt(replacedSnapshot.lastModifiedMillis())
                                    .extension(FileCategorizer.extension(event.path()))
                                    .build());
                        }
                    }
                    if (nowSnapshot != null) {
                        state.put(event.path(), nowSnapshot);
                    }
                    if (event.type() == ChangeType.DIRECTORY_CREATED) {
                        registerTree(event.path());
                        // A normal new directory was already expanded above.
                        // A type replacement or an existing-path replacement
                        // still needs its descendants queued for inspection.
                        if (!expandedDirs.contains(event.path())) {
                            queueSubtree(event.path());
                        }
                    }
                    publish(event);
                }
                case FILE_MODIFIED -> {
                    FileSnapshot nowSnapshot = observed.get(event.path());
                    if (nowSnapshot != null) {
                        state.put(event.path(), nowSnapshot);
                    }
                    publish(event);
                }
                case FILE_DELETED, DIRECTORY_DELETED -> {
                    if (observed.containsKey(event.path())) {
                        // A type replacement is handled by the paired creation
                        // event, which reports the old object immediately.
                        continue;
                    }
                    if (underAny(event.path(), renamedOldPrefixes)) {
                        continue;
                    }
                    if (hasAncestorTombstone(event.path())) {
                        continue;
                    }
                    FileSnapshot previousSnapshot = state.get(event.path());
                    if (previousSnapshot == null) {
                        previousSnapshot = new FileSnapshot(event.path(), event.directory(),
                                event.sizeBefore() == null ? 0L : event.sizeBefore(),
                                event.fileModifiedAt(), null, event.hashBefore());
                    }
                    tombstones.putIfAbsent(event.path(), new Tombstone(previousSnapshot, now));
                }
            }
        }

        // Persist metadata for observed paths that did not produce a change
        // event (for example, a directory mtime update).
        for (Map.Entry<Path, FileSnapshot> entry : observed.entrySet()) {
            state.put(entry.getKey(), entry.getValue());
        }
        updateTrackedCount();
        if (!ready.isEmpty() || !events.isEmpty()) {
            lastEventSummary = TIME_FORMAT.format(LocalTime.now()) + " | " + diff.total()
                    + " event(s) | " + ready.size() + " path(s)";
        }
        scheduleBaselineSave();
    }

    private void publish(List<FileChangeEvent> events) {
        for (FileChangeEvent event : events) {
            publish(event);
        }
    }

    private void publish(FileChangeEvent event) {
        boolean currentIgnored = filter.isIgnored(event.path());
        boolean previousIgnored = event.oldPath() == null || filter.isIgnored(event.oldPath());
        if (currentIgnored && previousIgnored) {
            return;
        }
        boolean securityBypass = securitySensitive(event);
        if (!configManager.config().categoryEnabled(event.category()) && !securityBypass) {
            return;
        }
        boolean typeEnabled = configManager.config().notifications().enabledFor(event.type());
        if (!typeEnabled && !securityBypass) {
            return;
        }
        eventsDetected.incrementAndGet();
        lastEventSummary = TIME_FORMAT.format(event.timestamp().atZone(ZoneId.systemDefault())) + " | "
                + event.type().id() + " | " + event.fileName();
        try {
            eventSink.accept(event);
        } catch (Throwable t) {
            logger.log(Level.WARNING, "Unable to publish filesystem event", t);
        }
    }

    /**
     * Security-relevant categories bypass ordinary file-type toggles so that
     * disabling routine creation notifications cannot silently disable
     * ops.json, plugin-JAR, or critical-file alerts. The sink still applies
     * the security assessment and drops non-security events that were only
     * admitted by this bypass.
     */
    private boolean securitySensitive(FileChangeEvent event) {
        MonitorConfig config = configManager.config();
        if (!config.notifications().securityEvents()) {
            return false;
        }
        String currentRelative = categorizer.relative(event.path()).toLowerCase(Locale.ROOT);
        String previousRelative = event.oldPath() == null ? null
                : categorizer.relative(event.oldPath()).toLowerCase(Locale.ROOT);
        if (event.category() == FileCategory.SECURITY) {
            // Category SECURITY is always enabled, but a disabled individual
            // security monitor must not bypass the normal file-type switches.
            return (config.security().monitorOps()
                        && (currentRelative.equals("ops.json") || "ops.json".equals(previousRelative)))
                    || (config.security().monitorWhitelist()
                        && (currentRelative.equals("whitelist.json")
                            || "whitelist.json".equals(previousRelative)))
                    || (config.security().monitorBans()
                        && (currentRelative.equals("banned-players.json")
                            || currentRelative.equals("banned-ips.json")
                            || "banned-players.json".equals(previousRelative)
                            || "banned-ips.json".equals(previousRelative)))
                    || (config.security().monitorPermissions()
                        && (currentRelative.equals("permissions.yml")
                            || "permissions.yml".equals(previousRelative)));
        }
        if (config.security().monitorPermissions()
                && (currentRelative.equals("permissions.yml") || currentRelative.endsWith("/permissions.yml")
                || (previousRelative != null && (previousRelative.equals("permissions.yml")
                || previousRelative.endsWith("/permissions.yml"))))) {
            return true;
        }
        if (config.security().monitorServerProperties()
                && (currentRelative.equals("server.properties")
                    || "server.properties".equals(previousRelative))) {
            return true;
        }
        if (config.security().monitorCriticalFiles()
                && (config.security().criticalFiles().contains(currentRelative)
                    || (previousRelative != null
                        && config.security().criticalFiles().contains(previousRelative)))) {
            return true;
        }
        FileCategory oldCategory = event.oldPath() == null ? null : categorizer.categoryOf(event.oldPath());
        if (config.security().monitorPluginJars() && !event.directory()
                && (event.category() == FileCategory.PLUGIN || oldCategory == FileCategory.PLUGIN)) {
            return true;
        }
        if (event.category() == FileCategory.CONFIGURATION) {
            if (config.security().monitorCriticalFiles()
                    && config.security().criticalFiles().contains(currentRelative)) {
                return true;
            }
            if (config.security().monitorCriticalFiles() && event.oldPath() != null) {
                String oldRelative = categorizer.relative(event.oldPath()).toLowerCase(Locale.ROOT);
                return config.security().criticalFiles().contains(oldRelative);
            }
            return false;
        }
        boolean worldPath = event.category() == FileCategory.WORLD
                || categorizer.isWorldPath(event.path())
                || (event.oldPath() != null && categorizer.isWorldPath(event.oldPath()));
        if (worldPath && (event.type().isDeletion() || event.type().isRename())) {
            return true;
        }
        boolean pluginData = event.category() == FileCategory.PLUGIN_DATA
                || oldCategory == FileCategory.PLUGIN_DATA;
        return config.security().monitorPluginJars()
                && pluginData
                && (event.type() == ChangeType.DIRECTORY_DELETED
                    || event.type() == ChangeType.DIRECTORY_RENAMED)
                && (isPluginTopLevel(event.path())
                    || (event.oldPath() != null && isPluginTopLevel(event.oldPath())));
    }

    private boolean isPluginTopLevel(Path path) {
        String[] parts = categorizer.relative(path).split("/");
        return parts.length >= 1 && parts.length <= 2 && parts[0].equalsIgnoreCase("plugins");
    }

    private void expireTombstones(long now, boolean force) {
        if (tombstones.isEmpty()) {
            return;
        }
        long grace = TimeUnit.MILLISECONDS.toNanos(configManager.config().performance().renameGraceMs());
        if (force) {
            grace = 0L;
        }
        List<Map.Entry<Path, Tombstone>> expired = new ArrayList<>();
        for (Map.Entry<Path, Tombstone> entry : tombstones.entrySet()) {
            if (now - entry.getValue().detectedAtNanos() >= grace) {
                expired.add(entry);
            }
        }
        if (expired.isEmpty()) {
            return;
        }
        expired.sort(Comparator.comparingInt(entry -> entry.getKey().getNameCount()));
        Set<Path> emittedPrefixes = new LinkedHashSet<>();
        for (Map.Entry<Path, Tombstone> entry : expired) {
            Path path = entry.getKey();
            if (underAny(path, emittedPrefixes)) {
                tombstones.remove(path);
                continue;
            }
            // A path can be deleted and recreated inside the rename grace
            // window. If it exists again (as a real file/directory, not a
            // symlink), the pending event/diff is authoritative and this
            // deferred deletion must not fire. Check only on expiry so a mass
            // deletion does not stat every tombstone on every 250 ms tick.
            try {
                BasicFileAttributes recreated = Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!recreated.isSymbolicLink()) {
                    tombstones.remove(path);
                    continue;
                }
            } catch (IOException ignored) {
                // Still absent: the deferred deletion is real.
            }
            Tombstone tombstone = entry.getValue();
            tombstones.remove(path);
            if (tombstone.snapshot().directory()) {
                int affected = countUnder(state, path);
                removeUnder(state, path);
                // The directory itself must leave the tracked state too,
                // otherwise every later reconciliation reports it as deleted
                // again.
                state.remove(path);
                removeTombstonesUnder(path);
                emittedPrefixes.add(path);
                publish(FileChangeEvent.builder(ChangeType.DIRECTORY_DELETED, path)
                        .directory(true)
                        .category(categorizer.categoryOf(path))
                        .timestamp(Instant.now())
                        .affectedEntries(affected)
                        .build());
            } else {
                state.remove(path);
                publish(FileChangeEvent.builder(ChangeType.FILE_DELETED, path)
                        .directory(false)
                        .category(categorizer.categoryOf(path))
                        .timestamp(Instant.now())
                        .sizeBefore(tombstone.snapshot().size())
                        .hashBefore(tombstone.snapshot().sha256())
                        .fileModifiedAt(tombstone.snapshot().lastModifiedMillis())
                        .extension(FileCategorizer.extension(path))
                        .build());
            }
        }
        updateTrackedCount();
    }

    private void removeTombstonesUnder(Path prefix) {
        tombstones.keySet().removeIf(path -> path.startsWith(prefix));
    }

    private boolean hasAncestorTombstone(Path path) {
        Path parent = path.getParent();
        while (parent != null && parent.startsWith(root)) {
            if (tombstones.containsKey(parent)) {
                return true;
            }
            parent = parent.getParent();
        }
        return false;
    }

    private void moveStatePrefix(Path oldPrefix, Path newPrefix) {
        List<Map.Entry<Path, FileSnapshot>> moved = new ArrayList<>();
        for (Map.Entry<Path, FileSnapshot> entry : state.entrySet()) {
            if (entry.getKey().startsWith(oldPrefix)) {
                moved.add(entry);
            }
        }
        for (Map.Entry<Path, FileSnapshot> entry : moved) {
            Path oldPath = entry.getKey();
            state.remove(oldPath);
            Path relative = oldPrefix.relativize(oldPath);
            state.put(newPrefix.resolve(relative).normalize(), entry.getValue().withPath(newPrefix.resolve(relative)));
        }
    }

    private static boolean underAny(Path path, Set<Path> prefixes) {
        for (Path prefix : prefixes) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static int countUnder(Map<Path, FileSnapshot> entries, Path prefix) {
        int count = 0;
        for (Path path : entries.keySet()) {
            if (path.startsWith(prefix) && !path.equals(prefix)) {
                count++;
            }
        }
        return count;
    }

    private static void removeUnder(Map<Path, FileSnapshot> entries, Path prefix) {
        entries.keySet().removeIf(path -> path.startsWith(prefix) && !path.equals(prefix));
    }

    private void cancelTreeKeys(Path prefix) {
        List<Path> dirs = new ArrayList<>();
        for (Path path : pathToKey.keySet()) {
            if (path.startsWith(prefix)) {
                dirs.add(path);
            }
        }
        for (Path dir : dirs) {
            WatchKey key = pathToKey.remove(dir);
            if (key != null) {
                keyToPath.remove(key);
                key.cancel();
            }
        }
    }

    private void queueSubtree(Path dir) {
        if (!running.get() || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        int maxPending = configManager.config().performance().maxPendingPaths();
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) {
                    if (!directory.equals(dir) && filter.isIgnored(directory)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (pending.size() >= maxPending) {
                        requestFullScan(false);
                        return FileVisitResult.TERMINATE;
                    }
                    // Directory renames move their known subtree in state
                    // before this walk. Re-queuing already tracked children
                    // would later look like a modification for every file and
                    // could flood Discord after a single folder move.
                    if (directory.equals(dir) || !state.containsKey(directory)) {
                        pending.put(directory, System.nanoTime());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (pending.size() >= maxPending) {
                        requestFullScan(false);
                        return FileVisitResult.TERMINATE;
                    }
                    if (!filter.isIgnored(file) && !state.containsKey(file)) {
                        pending.put(file, System.nanoTime());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            logger.log(Level.FINE, "Unable to queue subtree after directory change: " + e.getMessage());
        }
        if (pending.size() > maxPending) {
            droppedPending.addAndGet(pending.size());
            pending.clear();
            overflows.incrementAndGet();
            requestFullScan(false);
        }
    }

    private void registerTree(Path start) {
        WatchService service = watchService;
        if (service == null || !running.get()) {
            return;
        }
        try {
            Files.walkFileTree(start, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(start) && filter.isIgnored(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!dir.startsWith(root)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    WatchKey existing = pathToKey.get(dir);
                    if (existing != null && existing.isValid()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (existing != null) {
                        // Replace an invalid key without leaving a stale
                        // keyToPath entry behind.
                        pathToKey.remove(dir, existing);
                        keyToPath.remove(existing);
                    }
                    try {
                        synchronized (registrationLock) {
                            WatchKey key = dir.register(service,
                                    StandardWatchEventKinds.ENTRY_CREATE,
                                    StandardWatchEventKinds.ENTRY_MODIFY,
                                    StandardWatchEventKinds.ENTRY_DELETE);
                            pathToKey.put(dir, key);
                            keyToPath.put(key, dir);
                        }
                    } catch (IOException e) {
                        watchFailures.incrementAndGet();
                        logger.log(Level.FINE, "Unable to watch directory " + safeRelative(dir) + ": " + e.getMessage());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            logger.log(Level.WARNING, "Unable to register directory tree " + safeRelative(start) + ": " + e.getMessage());
        }
    }

    private void updateTrackedCount() {
        trackedEntries.set(state.size());
    }

    private String summary(DirectoryScanner.ScanResult result, SnapshotDiffer.DiffResult diff) {
        return result.files() + " files, " + result.directories() + " dirs, "
                + diff.total() + " changes, " + result.errors() + " errors, "
                + result.durationMillis() + " ms";
    }

    private String safeRelative(Path path) {
        try {
            return root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
        } catch (IllegalArgumentException ignored) {
            return path.getFileName() == null ? "unknown" : path.getFileName().toString();
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public Status status() {
        MonitorConfig config = configManager.config();
        return new Status(watchState, baselineReady, watchHealthy, trackedEntries.get(), pending.size(),
                tombstones.size(), eventsDetected.get(), watchEvents.get(), overflows.get(),
                watchFailures.get(), scansCompleted.get(), scanErrors.get(),
                lastEventSummary, lastScanSummary, lastError, root.toString(),
                config.performance().debounceMs(), config.monitoring().reconciliationSeconds());
    }

    public void stop(Duration timeout) {
        if (!running.compareAndSet(true, false)) {
            shutdownExecutors(timeout);
            return;
        }
        watchState = WatchState.STOPPING;
        if (pendingFuture != null) pendingFuture.cancel(false);
        if (reconcileFuture != null) reconcileFuture.cancel(false);
        if (saveFuture != null) saveFuture.cancel(false);
        watchHealthy = false;
        WatchService service = watchService;
        watchService = null;
        if (service != null) {
            try {
                service.close();
            } catch (IOException ignored) {
            }
        }
        if (watchThread != null) {
            watchThread.interrupt();
            try {
                // Let the watch thread finish its current poll before the final
                // flush snapshots pending paths. Otherwise a late put could be
                // lost after the final flush and final baseline save.
                watchThread.join(1500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        Future<?> finalTask = null;
        try {
            finalTask = eventExecutor.submit(() -> {
                try {
                    if (baselineReady) {
                        flushPending(true, true);
                    }
                } catch (Throwable t) {
                    logger.log(Level.WARNING, "Graceful filesystem shutdown flush encountered an error", t);
                }
                try {
                    // An empty baseline is meaningful when the monitored tree
                    // was legitimately emptied. Only an unready/failed baseline
                    // must be skipped.
                    if (configManager.config().monitoring().persistBaseline() && baselineReady) {
                        synchronized (baselineStore) {
                            baselineStore.save(state);
                        }
                    }
                } catch (Throwable t) {
                    logger.log(Level.WARNING, "Unable to save the final filesystem baseline", t);
                }
            });
        } catch (RuntimeException ignored) {
            // Executor already stopping.
        }
        if (finalTask != null) {
            try {
                finalTask.get(Math.max(1000L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                logger.warning("Timed out while flushing final filesystem events; shutting down workers.");
                finalTask.cancel(true);
            } catch (Exception e) {
                logger.log(Level.FINE, "Final filesystem flush ended: " + e.getMessage());
            }
        }
        scheduler.shutdownNow();
        eventExecutor.shutdownNow();
        ioExecutor.shutdownNow();
        try {
            eventExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        watchState = WatchState.STOPPED;
    }

    private void shutdownExecutors(Duration timeout) {
        scheduler.shutdownNow();
        eventExecutor.shutdown();
        ioExecutor.shutdown();
    }

    public void saveNow() {
        if (!baselineReady) {
            return;
        }
        scheduleBaselineSave();
    }

    private record Tombstone(FileSnapshot snapshot, long detectedAtNanos) {
    }

    private record OptionalBaseline(Map<Path, FileSnapshot> snapshot, boolean existed) {
    }

    public enum WatchState {
        STARTING,
        READY,
        DEGRADED,
        FAILED,
        STOPPING,
        STOPPED
    }

    public record Status(
            WatchState state,
            boolean baselineReady,
            boolean watchHealthy,
            int trackedEntries,
            int pendingPaths,
            int pendingDeletions,
            long eventsDetected,
            long watchEvents,
            long overflows,
            long watchFailures,
            long scansCompleted,
            long scanErrors,
            String lastEvent,
            String lastScan,
            String lastError,
            String root,
            int debounceMs,
            int reconciliationSeconds
    ) {
    }

    public record ScanReport(
            int files,
            int directories,
            int ignored,
            int errors,
            int changes,
            int created,
            int modified,
            int deleted,
            int renamed,
            int directoryChanges,
            long durationMillis,
            Instant completedAt
    ) {
    }
}
