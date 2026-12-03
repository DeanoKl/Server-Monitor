# ServerMonitor

ServerMonitor is an asynchronous monitoring plugin for **Paper 26.3** (Java 25). It watches the whole server directory with Java NIO, correlates changes with Bukkit/Paper activity, classifies security-sensitive modifications, records local history, and sends formatted Discord webhook embeds.

It is designed for operators who need an audit trail without adding synchronous disk or network work to the Minecraft main thread.

## Features

- Recursive filesystem monitoring of the server root, not just plugin data.
- Detects file create, modify, delete, rename, and directory create/delete/rename.
- Records an explicit `State` (`CREATED`, `MODIFIED`, `DELETED`, `RENAMED`, `DIRECTORY_*`) together with size before and after, modification time, extension, relative path, category, and SHA-256 before/after where policy permits.
- Detects directory renames conservatively, including on Windows where `BasicFileAttributes.fileKey()` is often `null`.
- Detects file-to-directory and directory-to-file replacement in one reconciliation window and reports both halves.
- Sends Discord embeds with distinct colors for created, modified, deleted, renamed, security, and activity events.
- Routes security, activity, and filesystem traffic to optional separate webhooks.
- Handles Discord `429` responses, `Retry-After`, rate-limit headers, retries with backoff, bounded queues, batching, summaries, and failed-payload spooling.
- Monitors plugin JARs, plugin directories, plugin metadata, enable/disable events, and plugin data changes.
- Flags `ops.json`, whitelist, bans, `server.properties`, permission files, critical configuration, plugin JARs, top-level plugin-directory deletion/rename, and unexpected world deletions.
- Correlates Bukkit/Paper events for joins, leaves, deaths, blocks, containers, entities, worlds, plugins, gamemode changes, inventories, whitelist changes, and sensitive commands.
- Never attributes a filesystem change to a player or plugin unless the event supplies reliable evidence.
- All scanning, hashing, history writes, and webhook I/O run off the Bukkit main thread.
- Bounded queues, history, spool, baseline, and plugin metadata cache; WatchService overflow/invalid-key recovery; periodic reconciliation scans.
- Defers pending native filesystem events until an incomplete initial scan has been reconciled, so a temporary stat failure cannot be reported as a deletion.
- Commands: `status`, `reload`, `scan`, `history`, `test`, and `ignore`.

## Event state model

Every filesystem notification carries an explicit `State`, which is what the embed and history call the change type:

| State | Meaning |
|---|---|
| `CREATED` / `DIRECTORY_CREATED` | The path exists now and did not exist in the previous trusted snapshot. |
| `MODIFIED` | The path was already tracked and its size, mtime, hash, or a native modify notification changed. |
| `DELETED` / `DIRECTORY_DELETED` | The path was tracked before and is now absent after the rename grace window. |
| `RENAMED` / `DIRECTORY_RENAMED` | The identity evidence tied an old path to a new path; the event contains both paths. |

A path that changed type between reconciliation windows is reported as a deletion of the old object and a creation of the new object. `State` is separate from the event category (`SECURITY`, `PLUGIN_DATA`, `WORLD`, `PLAYER_DATA`, `CONFIGURATION`, `SERVER`, `LOG`, or `CACHE`) and from severity.

## Requirements

| Component | Requirement |
|---|---|
| Server | Paper 26.3 build 271 or newer in the 26.3 line (tested against build 271) |
| Java | Java 25 (`pom.xml` uses `release=25`) |
| Build | Maven 3.9 or newer |
| Discord | One or more Discord webhook URLs |

ServerMonitor uses the Paper API as a `provided` dependency. Gson is shaded and relocated so the plugin does not depend on a server-provided Gson version.

## Build

### Windows (PowerShell)

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-25"
mvn.cmd -B clean package
```

### Linux / macOS

```bash
export JAVA_HOME=/path/to/jdk-25
mvn -B clean package
```

The shaded plugin is written to:

```text
target/ServerMonitor-1.0.0.jar
```

Run the tests with:

```bash
mvn -B test
```

Current test suite: **14 tests**, covering ignore/path matching, categorization, rename inference (including nested directory trees and file/directory type replacement), and history persistence/retention.

## Installation

1. Stop the server.
2. Copy `target/ServerMonitor-1.0.0.jar` into the server's `plugins/` directory.
3. Start the server once. Paper creates `plugins/ServerMonitor/config.yml`.
4. Open `plugins/ServerMonitor/config.yml` and set at least:

```yaml
discord:
  enabled: true
  webhook-url: "https://discord.com/api/webhooks/..."
```

5. Restart, or run `/servermonitor reload` after saving the file.
6. Run `/servermonitor status` to confirm the watcher, baseline, queue, and webhook state.
7. Run `/servermonitor test` to verify Discord delivery.

On first start with the default `initialize-baseline: true`, existing files become the silent baseline. No creation alerts are generated for pre-existing server files. Later changes are reported normally. Set `initialize-baseline: false` if you intentionally want the first scan to report the entire inventory; that can produce a large burst.

## Discord setup

Create a webhook in Discord under **Server Settings -> Integrations -> Webhooks**, then paste its URL into `discord.webhook-url`. Treat this URL as a password: anyone with it can post to the channel.

Optional dedicated routes:

| Setting | Route |
|---|---|
| `discord.webhook-url` | Primary/default route, and fallback for every other route |
| `discord.security-webhook-url` | Security alerts and sensitive activity |
| `discord.activity-webhook-url` | Player/server activity |
| `discord.filesystem-webhook-url` | Normal filesystem changes and summaries |

A blank route URL falls back to the primary webhook. A route with no usable URL is skipped and counted in `status`; it is not retried forever.

### Embed colors

| Event | Default color |
|---|---|
| File/directory created | Green `#57F287` |
| File/directory modified | Orange `#FAA61A` |
| File/directory deleted | Red `#ED4245` |
| File/directory renamed | Blue `#5865F2` |
| Security / HIGH / CRITICAL | Purple `#9B59B6` |
| Activity | Light blue `#00A8FC` |

Colors are configurable under `discord.colors`.

### Webhook safety behavior

- Webhook URLs are never written to plugin logs, command replies, history, or spool files.
- Discord error response bodies are not logged; a hostile or misconfigured endpoint could echo a URL back.
- HTTP failures are logged by route name and status only.
- `429` responses honor `Retry-After` and `X-RateLimit-Reset-After`; transient `5xx`, `408`, and `425` responses are retried with exponential backoff and jitter.
- Redirects are not followed, so a 3xx response cannot forward a webhook payload to another host.
- Response bodies are never read or logged; only status and rate-limit headers are used. This prevents a hostile endpoint from echoing a webhook URL into chat/logs.
- Pacing and serialization are keyed by the **resolved webhook URL**, not the logical route. If security or activity falls back to the primary URL, those sends share one lock and one rate-limit budget instead of racing each other.
- Retryable failures are serialized into `plugins/ServerMonitor/spool/` and replayed later while the plugin is running. Spool records contain the payload and route name, never the URL.
- Set `discord.max-spool-files: 0` to disable spool writes. The replay task is bounded and sends at most five payloads per interval.
- A normal burst above `summarize-overflow-at` is collapsed per route into one summary embed rather than hundreds of individual messages. Route-specific summaries use the route that actually owns the events.

## Commands and permissions

| Command | Purpose | Permission |
|---|---|---|
| `/servermonitor status` | Watcher, baseline, scan, queue, history, and webhook state | `servermonitor.admin` |
| `/servermonitor reload` | Reload `config.yml`, filters, summaries, and intervals | `servermonitor.reload` or `servermonitor.admin` |
| `/servermonitor scan` | Run an asynchronous full reconciliation now | `servermonitor.scan` or `servermonitor.admin` |
| `/servermonitor history [count]` | Show recent in-memory history (default 10, maximum 50) | `servermonitor.history` or `servermonitor.admin` |
| `/servermonitor test` | Send a synthetic Discord test embed | `servermonitor.admin` |
| `/servermonitor ignore <relative-path>` | Add a persistent ignore rule and trigger reconciliation | `servermonitor.admin` |

Aliases: `/sm` and `/servermon`. The bare command is treated as `status` and still requires the admin permission.

`ignore` accepts paths relative to the server root, with `/` separators. Quoted paths are accepted. Absolute paths, drive-letter paths, and `..` traversal are rejected. The rule is written to `ignore.paths` and persisted in `config.yml`.

## How detection works

1. **Recursive watch registration.** Every directory below the server root is registered with Java NIO `WatchService`, excluding ignored trees. The watch thread only records paths; it does no hashing or scanning.
2. **Debounce.** Paths are collected for `performance.debounce-ms` so a single editor save or world write is evaluated once.
3. **Snapshot and hash.** A dedicated event worker reads attributes, classifies the path, and computes SHA-256 when the size/category policy allows it. Hashing is retried once if the file changes while being read.
4. **Diff and rename inference.** File renames require a matching `fileKey`, or an exact match of SHA-256, size, and modification time. Directory renames use `fileKey` first. On filesystems where `fileKey` is `null`, ServerMonitor uses an exact descendant-tree signature: relative descendant names, sizes, modification times, and hashes must all match. Partial tree matches are rejected.
5. **Publish.** Events are filtered by category and notification type, recorded in history, then sent to the bounded notification queue. Critical/HIGH events use the immediate lane; normal events are batched.
6. **Reconcile.** A periodic full scan catches events the native watcher missed, including after `OVERFLOW` or watcher recovery. A truncated scan is rejected rather than generating false deletion alerts.
7. **Persist.** A gzip baseline is written atomically to `plugins/ServerMonitor/cache/baseline.dat`. On the next startup, it is compared against the new scan to report changes that happened while the server was offline.

### Rename behavior and platform caveats

- On Linux, `fileKey` is normally available and gives strong rename evidence.
- On Windows, `fileKey` is commonly `null`. The exact tree-signature fallback is intentionally conservative; a delete plus create is reported when there is not enough evidence.
- An atomic save can look like a temporary delete followed by a create. `rename-grace-ms` keeps delete tombstones briefly so a matching recreation can still be correlated.
- A directory rename is reported once for the moved tree. Nested directories are not emitted as additional renames, and moved children already present in the trusted snapshot are not re-queued as `MODIFIED`.
- A directory created and moved again very rapidly can be observed as two creations instead of a rename. ServerMonitor does not guess identity when the source or destination is no longer available.
- A full scan removes pending native paths whose latest event predates the scan start, because the complete snapshot already accounts for them. Events that arrive during the scan remain pending and can produce a conservative second notification.
- When the watcher service is closed, invalidated, or overflows, ServerMonitor rebuilds the watch registrations and immediately requests a reconciliation scan instead of waiting for the periodic interval.
- While a baseline is not ready, or while a recovery scan is outstanding, pending native events are deliberately held until an authoritative complete scan exists. This can delay alerts during persistent scan failures but avoids false deletion reports.
- Reloading the configuration refreshes watch registrations, so a directory that was previously ignored and is now unignored starts being watched after the next reconciliation.
- Symbolic links are not followed or hashed, preventing monitoring from escaping the server root. A symlink replacing a tracked file is not represented as a regular file change.

## Baseline, startup, and shutdown

- `monitoring.persist-baseline: true` stores the baseline in `plugins/ServerMonitor/cache/baseline.dat`.
- If a persisted baseline exists, startup reports offline changes.
- If no baseline exists and `monitoring.initialize-baseline: true`, startup establishes the baseline silently.
- If no baseline exists and `initialize-baseline: false`, startup reports the initial inventory. Expect a large number of events.
- A complete, intentionally empty tree produces a valid empty baseline. An empty baseline is not confused with a missing, truncated, or failed one.
- A truncated initial scan, or an initial scan with path errors, is never trusted as authoritative. With no usable persisted baseline, changes are deferred until a later complete reconciliation establishes the baseline silently.
- A partial scan retries every 30 seconds while the watcher remains available. If scan failures persist, pending native events stay queued for reconciliation instead of being discarded or turned into guessed deletions.
- Only a complete scan is persisted. A truncated scan never overwrites a good baseline.
- Baseline files are bounded in entry count and compressed size, read with `NOFOLLOW_LINKS`, and saved atomically with a Windows-compatible replacement fallback.
- On `/servermonitor scan`, a full reconciliation is queued asynchronously; the command does not block the main thread.
- On disable, ServerMonitor flushes the activity summary, world summary, and pending filesystem changes; records the shutdown event when enabled; drains the history writer; attempts a bounded Discord flush; spools anything that cannot be sent; then closes the HTTP executor.
- A Paper server on Windows can take roughly a minute to complete its own shutdown after plugins disable. ServerMonitor's own shutdown is bounded, but total process shutdown time also includes Paper/Moonrise work.

## Configuration reference

The generated `config.yml` is the canonical reference. The important groups are summarized below.

### `discord`

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Master Discord delivery switch. History still records events when disabled. |
| `webhook-url` | `YOUR_WEBHOOK_URL` | Primary URL. The placeholder disables delivery. |
| `security-webhook-url` | empty | Optional security route. |
| `activity-webhook-url` | empty | Optional activity route. |
| `filesystem-webhook-url` | empty | Optional filesystem route. |
| `username` | `ServerMonitor` | Webhook display name. |
| `avatar-url` | empty | Optional webhook avatar. |
| `connect-timeout-seconds` | `10` | HTTP connect timeout. |
| `request-timeout-seconds` | `20` | Per-request timeout. |
| `max-retries` | `3` | Retries for transient failures (`0`-`10`). |
| `retry-base-delay-ms` | `1000` | Exponential backoff base. |
| `min-send-interval-ms` | `400` | Minimum spacing between requests to each resolved webhook URL; routes that fall back to the same URL share this pacing. |
| `batch-window-ms` | `3000` | Normal event batching delay. |
| `summarize-overflow-at` | `100` | Normal queue size at which a batch is collapsed into a summary. |
| `critical-queue-limit` | `500` | Bounded critical-event queue. |
| `spool-failed` | `true` | Persist retryable failed payloads. |
| `max-spool-files` | `5000` | Spool file cap (`0` disables spool writes). |
| `spool-replay-interval-seconds` | `30` | Retry interval for spooled payloads. |
| `notify-startup` | `true` | Send a startup embed. |
| `notify-shutdown` | `true` | Send a shutdown embed. |

### `monitoring`

| Key | Default | Meaning |
|---|---|---|
| `server-files` | `true` | Monitor ordinary server files. |
| `plugin-files` | `true` | Monitor plugin JARs and plugin data. |
| `world-files` | `true` | Monitor world files. |
| `configuration-files` | `true` | Monitor configuration files. |
| `player-data` | `true` | Monitor player data. |
| `server-activity` | `true` | Enable Bukkit/Paper activity listeners. |
| `initialize-baseline` | `true` | Silence the first inventory scan. |
| `persist-baseline` | `true` | Save the baseline across restarts. |
| `baseline-save-interval-seconds` | `300` | Baseline save cadence. |
| `reconciliation-seconds` | `300` | Periodic full scan interval; `0` disables it. |
| `activity-summary-interval-seconds` | `30` | Activity summary cadence. |

### `notifications`

Controls which event classes are delivered: created, modified, deleted, renamed, directory changes, player activity, plugin changes, and security events. `world-files-mode` accepts:

| Mode | Behavior |
|---|---|
| `SUMMARY` | World events are recorded and aggregated into periodic summaries. Security-relevant HIGH/CRITICAL world events bypass the summary. |
| `INDIVIDUAL` | Every enabled world event is sent individually. |
| `CRITICAL_ONLY` | Only HIGH/CRITICAL world events are delivered; the rest go to history. |

`notifications.activity` controls joins/leaves, deaths, blocks, containers, entity spawn/death, world load/unload, world saves, plugin enable/disable, gamemode changes, inventory modifications, sensitive commands, whitelist changes, and optional player IPs. Entity spawns/deaths support `SUMMARY`, `INDIVIDUAL`, or `CRITICAL_ONLY`.

`monitoring.server-activity` is the master listener switch. `notifications.player-activity` controls routine player/server activity (joins, leaves, deaths, blocks, containers, entities, worlds, inventory, gamemode, world saves). Plugin enable/disable follows `notifications.plugin-changes`. Sensitive commands, whitelist changes, and other security-routed activity follow `notifications.security-events` and are not silently disabled by turning off `player-activity`.

The `SECURITY` category cannot be disabled as a whole. Each dedicated security monitor gates its own files. If a dedicated monitor is disabled, its file is also excluded from the generic `critical-files` path, so disabling `monitor-server-properties` or `monitor-permissions` cannot accidentally produce a HIGH/CRITICAL alert through another rule.

### `performance`

| Key | Default | Meaning |
|---|---|---|
| `debounce-ms` | `1000` | Wait before evaluating changed paths. |
| `batch-size` | `8` | Embeds per normal request (maximum 10). |
| `queue-limit` | `10000` | Bounded normal notification queue. |
| `hash-large-files` | `false` | Allow hashing above the normal size limit, up to a hard 512 MiB cap. |
| `max-hash-size-mb` | `50` | Normal per-file hashing limit. |
| `hash-world-files` | `false` | Hash region/world files. Usually leave disabled. |
| `max-files` | `250000` | Maximum entries retained by a scan. A truncated scan is rejected. |
| `max-pending-paths` | `200000` | Pending-path cap before overflow reconciliation. |
| `rename-grace-ms` | `2500` | Delete tombstone window for rename correlation. |
| `http-threads` | `2` | HTTP client executor threads. |

`max-files` counts files and directories. If the cap is reached before the tree is exhausted, the scan is marked truncated and is not applied, preventing false mass deletions.

### `ignore`

`ignore.paths` accepts plain relative prefixes and globs. A plain prefix also ignores everything below it. `ignore.extensions` accepts values with or without a leading dot. Defaults exclude logs, cache directories, ServerMonitor's own cache/spool/tmp/logs, temporary files, lock files, and partial downloads. ServerMonitor's own `config.yml` and JAR remain monitored.

### `security`

Each monitor can be toggled independently: ops, bans, whitelist, server properties, plugin JARs, permissions files, and critical files. Severity overrides are under `security.severity`; critical relative paths are listed under `security.critical-files`. Setting `security.critical-files: []` disables only the generic critical-file list; the dedicated ops/bans/whitelist/server-properties/permissions/plugin-JAR monitors still apply. An empty list is intentional, not a parse failure.

Plugin JAR changes are security events independent of `notifications.plugin-changes`. A JAR change is marked suspicious when the plugin is currently enabled; this is an advisory signal, not proof of compromise. Renaming an enabled plugin JAR to an ordinary path is assessed using the old path as well, so moving a JAR out of `plugins/` does not evade the alert. Deleting or renaming a top-level plugin directory under `plugins/` is also HIGH.

Op changes are detected from `ops.json` changes and from observed `/op` and `/deop` commands. Paper does not provide a reliable universal `PlayerOpEvent` for every issuer path, so an op change performed through a plugin API while suppressing both the command event and the file write may not be individually attributed. ServerMonitor does not invent an issuer.

## Security model and attribution

Native filesystem notifications do not identify the process, player, or plugin that caused a change. ServerMonitor therefore:

- Sets the actor to `null` and adds an explicit `Actor: Not attributed` field on filesystem embeds.
- Labels a plugin data folder owner only as informational metadata.
- Uses the event's player only for activity events where the player is the reliable subject or issuer (join, quit, death, player command, block placement/breaking).
- Does not infer that a player changed a file because they were nearby, online, or recently active.
- Does not treat plugin JAR metadata as proof of maliciousness.

Use the audit trail together with host-level process accounting and file-access auditing if you need to identify the responsible OS process.

## Performance and resource bounds

- No filesystem scanning, hashing, history writing, or Discord I/O on the Bukkit main thread.
- Watch events are debounced and processed by one event worker. Scans and hashing are serialized to keep snapshots consistent.
- If the native watcher reports a modification but the file's size, mtime, and hash were restored before the debounce window, the reliable native signal is preserved as `MODIFIED` instead of being silently lost.
- Missing-directory rename preparation walks ancestors linearly rather than rescanning the subtree per path, keeping a large world deletion bounded.
- Normal and critical Discord queues are bounded; overflow drops the oldest event and logs a rate-limited warning. Large normal bursts are summarized.
- A Discord request contains at most 10 embeds and is capped near Discord's aggregate embed limit; long fields and descriptions are truncated before sending.
- History keeps the newest 5,000 records in memory and rotates its JSON-lines file by UTF-8 byte size at 10 MiB. Loaded records are validated and bounded; malformed or oversized entries are skipped.
- Spool files are individually capped at 256 KiB, listed with a bounded scan, and read with `NOFOLLOW_LINKS`; a spool directory that is a symlink is rejected.
- The baseline is bounded by `max-files`, has a 256 MiB decompressed read cap and a 1,000,000-entry ceiling, and is read without following links.
- Plugin metadata descriptors are read with a 256 KiB cap, JARs with a 256 MiB cap, and the cache is bounded and time-limited.
- The HTTP client uses a fixed daemon executor; all plugin executors are daemon threads.
- `OVERFLOW` triggers a full reconciliation. Invalid watch keys are removed and directories are re-registered. If the watch service fails, reconciliation continues in degraded mode and recovery is retried.
- Reconciliation runs on the same serialized event worker, so very large servers may see delayed detection while a full scan is in progress. Raise intervals or lower `max-files` on constrained hosts.

## Troubleshooting

### No Discord messages

1. Run `/servermonitor test`; HTTP status and attempt count are shown without exposing the URL.
2. Check `discord.enabled` and the route URL.
3. Check `/servermonitor status` for queue counts, dropped events, and the last result.
4. A `401`, `403`, or `404` means the webhook is invalid or was deleted. ServerMonitor does not retry permanent failures.
5. If the channel is rate-limited, `429` and `Retry-After` are handled automatically. Reduce noise with `SUMMARY` modes or ignore rules.

### Changes are missing

- Run `/servermonitor scan` and check `status` for scan errors.
- Check `ignore.paths`, `ignore.extensions`, category toggles, and `notifications` toggles.
- If the initial scan was truncated, raise `performance.max-files`; the truncated snapshot is intentionally rejected.
- Some editors replace files atomically; a delete/create pair can be reported when rename evidence is insufficient.

### Baseline reports hundreds of changes on startup

That is expected when a persisted baseline exists and files changed while the server was offline. On the very first run, ensure `initialize-baseline: true` if you do not want the initial inventory reported.

### Server shutdown appears slow

Paper on Windows can spend about a minute in its own shutdown after plugins disable. ServerMonitor waits up to 6 seconds for the watcher, 2 seconds for history, and a bounded time for Discord. If webhook delivery is slow, remaining payloads are spooled instead of blocking indefinitely.

### Rename appears as delete plus create

The identity evidence was insufficient: `fileKey` was unavailable and the exact tree signature did not match. This is deliberate; ServerMonitor prefers an honest delete/create report over a false rename. Increase `rename-grace-ms` if the filesystem reports events far apart.

## Project layout

```text
src/main/java/com/servermonitor/
  ServerMonitor.java              lifecycle and wiring
  activity/                       Bukkit/Paper activity listeners
  command/                        /servermonitor implementation
  config/                         YAML parsing and typed immutable config
  discord/                        webhook transport, embeds, queue, spool
  filesystem/                     watcher, scanner, differ, filters, baseline
  history/                        bounded in-memory and JSON-lines history
  plugin/                         JAR metadata resolution
  security/                       classification and severity
  util/                           formatting helpers
src/main/resources/
  config.yml
  plugin.yml
src/test/java/                    unit tests
```

## Verification performed

- `mvn -B clean package` builds `target/ServerMonitor-1.0.0.jar` on Java 25; all **14 unit tests pass**.
- Final JAR contents checked: `plugin.yml`, `config.yml`, and the relocated Gson classes are present; no original `com.google.gson` classes, `module-info.class`, or signature files remain.
- Paper 26.3 build 271 final smoke test on Java 25: startup, baseline/initial scan, `/servermonitor status`, file create/modify/rename, nested directory rename, plugin JAR create/delete (`HIGH`), world summaries, `/servermonitor reload`, `/servermonitor scan`, `/servermonitor history`, webhook delivery, and clean shutdown. Earlier integration runs also exercised `/test`, `/ignore`, `ops.json` alerts, and Discord `429` retry behavior.
- The webhook URL is never included in logged failure messages; response bodies are intentionally not logged.

## Limitations

- Native filesystem notifications do not provide actor attribution.
- Symbolic links are not followed.
- Rename inference is conservative by design and can report delete/create instead of rename, particularly for a directory that is created and moved again before either snapshot is available.
- Bukkit/Paper activity events only cover activity exposed by the server API; raw filesystem edits made while the server is stopped are reported on the next startup comparison.
- A world directory that has never been loaded on this server cannot always be recognized as a world. It may be classified as ordinary server files until `WorldLoadEvent`/`WorldInitEvent` registers it. Existing default and loaded world names are recognized immediately.
- If scans continue to fail or truncate, pending native events are deliberately delayed until a complete reconciliation exists. This favors truthful deletion reporting over low latency during degraded operation.
- Op changes made through plugin APIs that neither write `ops.json` in an observable way nor emit an observable `/op`/`/deop` command cannot always be individually reported. The plugin does not guess an actor.
- The plugin cannot prevent changes; it observes and reports them.
