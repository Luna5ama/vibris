# Vibris capture and experiment control

Vibris exposes a request-scoped engineering-validation service. The wire protocol is major 3, minor 1.
Workspace identity, delivery receipts, and delivery transaction manifests retain schema version 2;
durable job checkpoints use schema version 3. Generated protocol classes retain their `v2` package name.
The canonical `server.json` format is schema 4.

## Clean cutover

Build and run matching copies of Iris, Vibris Core, and Vibris MCP. A client must send protocol major 3 and the exact
workspace ID on every request. Missing or different protocol versions fail with `UNSUPPORTED_VERSION` before any job
is submitted.

Persisted workspace identity, build receipts, and delivery transaction manifests whose `schema_version` is not 2 are
rejected and left byte-for-byte unchanged. `server.json` accepts legacy schema 2 without restart support and schema 3
with separate pending/artifact roots for compatibility; schema 4 replaces both roots with `vibris_root`. Move
unsupported files aside manually if their contents must be retained, then let the service create new state. Vibris
never deletes or converts old user data.

The authoritative workspace identity document has this shape:

```json
{
  "schema_version": 2,
  "workspace_id": "11111111-1111-4111-8111-111111111111"
}
```

Configuration additionally contains the loopback listen address, capacity/TTL policy, and deployment-specific paths.
Schema 4 derives `pending`, `artifacts`, and ephemeral `replay_capture` beneath one `vibris_root`:

```json
{
  "schema_version": 4,
  "listen_address": "127.0.0.1:50051",
  "vibris_root": "R:\\vibris",
  "artifact_quota_bytes": 3221225472,
  "artifact_ttl_hours": 168,
  "shaderpack_root": "I:\\code\\mcshaders\\vibris",
  "max_source_bytes": 536870912,
  "max_source_files": 100000,
  "max_global_queue": 32,
  "max_actions_per_job": 64,
  "restart_executable": "I:\\PCL\\启动 1.21.11-Vibris.bat"
}
```

An empty `restart_executable` disables the restart tool; a configured value must resolve to an ordinary file. Relative
paths resolve from the selected game directory exactly as written.

### Windows on-demand startup

Submit rendering actions, matrices, recipes, or preset previews directly on a configured deployment. The bridge
uses the verified dedicated instance if it is already online. When it is stopped, the same request waits for the
trusted startup handshake before submitting work. Follow the returned `vibris_job` handle for asynchronous jobs.
If `STARTUP_PENDING` is returned before submission, retry the original work request. Status, discovery, completed
local result access, and heartbeats never start the game or extend its idle lifetime. `vibris_ensure_runtime` remains
available for an explicit startup. `recover_runtime` operates on the connected runtime's retained rollback state.

The trusted startup manifest can set `"private_desktop": true` alongside its launcher entry. On Windows this starts
the launcher and its children in a private Win32 desktop on `WinSta0`. The supervisor retains the desktop and
launch job independently of any MCP connection. The current game remains in its original desktop when reused.
When the Windows host requires its child processes to stay in its Job Object, the supervisor inherits that job
and manages the game in a nested job. Closing a stdio connection leaves the supervisor running. Terminating
the enclosing host job can also terminate the supervised game.
Only an instance started by the private supervisor takes part in automatic idle exit. After five continuous idle
minutes it normally saves and quits. The interval begins after queued work, execution, and MCP result writeback
have settled. A request arriving during the final save waits for a fresh instance. An explicit planned restart
preserves its usual drain and starts the replacement in the same private desktop. The next ordinary work request
starts a new instance after an idle exit.

`vibris_ensure_runtime` uses the bridge's local `--startup-config`. When `use_configured_restart_entry` is enabled,
the batch path must match the dedicated game's `restart_executable`. The bridge confirms a batch only when the game
that it launched responds to the Core handshake. It remembers the batch PID and creation time beside the startup guard
so a completed batch waiting in a final `pause` does not block the next start. An unconfirmed batch still blocks while
Java may be about to start. A confirmed batch with a live child other than its console host also blocks.

For a one-time upgrade, a trusted deployment can provide `verified_legacy_startup` with the exact old
`resolved_receipt` (the guard's Unix timestamp in seconds) and `completed_batches` (pairs of PID and Windows FILETIME
creation timestamp). Use this only with a recorded successful boot after that receipt and evidence linking each listed
batch to its completed launch. The bridge reconciles the expired receipt under its normal lock after checking current
processes and the port. Fresh or unmatched receipts and unconfirmed startup processes retain their normal behavior.

## MCP surface

The MCP publishes twelve tools:

- `vibris_get_status`
- `vibris_ensure_runtime`
- `vibris_restart`
- `vibris_list_presets`
- `vibris_list_resources`
- `mcp_vibiris_nsight_analyze`
- `vibris_run_actions`
- `vibris_run_matrix`
- `vibris_run_recipe`
- `vibris_job`
- `vibris_artifacts`
- `vibris_compare`
- `vibris_preview_presets`

Every call includes `worktree_root`. Calls that start work also include `preset_id`. Recipe requests include the typed
`recipe` discriminator. Job query, result, cancel, and resume operations exist only on `vibris_job`.

`vibris_get_status` reports the current runtime lease, pending recovery, queue, transitions, bounded job summaries,
last error and recovery action. While Core and Minecraft remain connected, MCP deliberately hides internal server
state, shader-load phases, foreign runtime leases, immediate-start diagnostics, and stale errors from agents. Long shader
compilation is allowed up to five minutes for unary metadata calls instead of being mislabeled as server failure.
`can_accept_job` is the admission gate: submit immediately when it is true, even if
another workspace owns the runtime. Core uses round-robin workspace turns. Consecutive child jobs from one durable
workflow share a turn for at most four jobs or two minutes, then the next waiting workspace runs. Immediate-start
readiness remains internal and must not be used as a preflight gate. Status waits are
event-driven for `can_accept_job` or one job's terminal state and report whether the condition was satisfied or timed
out.

Never poll or sleep for a global idle lease. Core accepts multiple jobs from the same workspace
and from different workspaces whenever `can_accept_job=true`, then schedules them by workspace round-robin. A
`DURABLE_WORKFLOW_BUSY` response is narrower: one durable workflow worker is already active in that MCP process for
the worktree. It is not a Core queue rejection. Wait for the returned job with one
`vibris_job(operation=wait, timeout_ms=240000)` call, or combine related captures into one `vibris_run_actions`
sequence or one `vibris_run_matrix` request.

If a control stream reports `RST_STREAM` after submission, the MCP reconnects and resumes the accepted request by
request ID. Do not resubmit blindly and do not wait for the current lease to become idle.

`vibris_ensure_runtime` is the Windows on-demand lifecycle tool. Start with a plain `vibris_get_status`. When Core
is offline and the dedicated instance is needed, call `vibris_ensure_runtime` with the same `worktree_root`.
Its optional `timeout_ms` defaults to 45000 and accepts 0–180000. Zero performs one observation and can
request a start. On `STARTUP_PENDING`, call the same tool again to continue waiting. An online result includes
the verified process ID and status. Use `vibris_get_status` for the worktree's normal job admission after that.

Configure the MCP host command with `--server-address 127.0.0.1:50051 --startup-config ABSOLUTE_FILE`.
Keep this JSON in a deployment-controlled directory outside consumer worktrees. For example:

```json
{
  "game_directory": "C:/Minecraft/dedicated-instance",
  "observed_launcher": "C:/Minecraft/Existing Launcher.exe",
  "launcher_executable": "C:/VibrisDeployment/ApprovedProfileLauncher.exe",
  "launcher_arguments": ["--launch", "dedicated-instance"]
}
```

`launcher_executable` and `launcher_arguments` configure a fixed native launcher entry that starts the designated
profile using its normal login. Keep credentials out of the configuration. A deployment with neither launch mode
verifies existing instances and waits for a handshake.
`observed_launcher` is optional and conservatively prevents dispatch while that launcher is open and no Core has
handshaken. `legacy_restart_entry` is an optional absolute path used to identify the existing graceful restart
helper's command interpreter.

To use the same batch file for cold starts, pin its absolute path as `legacy_restart_entry` and explicitly set
`"use_configured_restart_entry": true` in the MCP deployment file. The path must match the dedicated game's
`config/vibris/server.json` value for `restart_executable`. This mode accepts ordinary `.bat` and `.cmd` files
and is exclusive with `launcher_executable` and `launcher_arguments`. The bridge executes the fixed file with the
Windows system command interpreter without reading the batch or giving it worktree data or tool arguments.

The bridge matches the port owner to the game's absolute `--gameDir` (or the trusted launcher's JVM argument
`-Dvibris.launch.gameDirectory=ABSOLUTE_GAME_DIRECTORY`) before accepting Core's status. An exclusive Windows
file handle and durable receipt under `config/vibris/mcp-start.guard` serialize starts across stdio clients and
preserve a pending start after EOF. An unresolved receipt becomes `STARTUP_UNCONFIRMED` when the pending window
expires without a proven process. An operator can remove the guard after independently checking that the target
game and its launcher/restart helpers have stopped and that no ensure call is in flight. A verified connection
clears the receipt automatically. `vibris_get_status` does not create the guard or start a process.

`vibris_restart` is a top-level lifecycle control, never a run action. Core immediately closes new admission, broadcasts
`ServerShuttingDown` to every connected MCP, drains every already accepted queued or active job without cancelling it,
then invokes `restart_executable`. MCP clients retain the planned-restart state, reconnect until the replacement runtime
sends `ServerHello`, and continue job-starting calls after that handshake instead of reporting the expected disconnect
as a runtime failure. Status and durable-job control remain available while the old instance drains.

### Windows GPU scheduling for a dedicated game

The Fabric mod can opt a Windows game into WDDM process scheduling. Put a UTF-8
`config/vibris/windows-gpu-scheduling.txt` in the designated game directory before starting the client.
Its two lines specify the absolute directory of that same instance and the mode:

```text
I:/PCL/.minecraft/versions/1.21.11-Vibris
managed
```

In `managed` mode the mod requests Idle (0) when the Core queue is idle and Realtime (5) just before a job
executes. The worker keeps the class through adjacent jobs and the scheduler's bounded continuation grace.
Queued requests, cancellations before execution, read-only calls, and reconnects do not acquire GPU priority.
The idle transition follows job finalization and applies after success, failure, or cancellation. Only the
current game process is affected. The CPU scheduling class is outside this feature.

For paired measurements, `baseline` restores the GPU class read when the mod started. Replace the mode file
between complete measurement groups after the queue drains. The worker reads the mode at the idle boundary
and again before the first subsequent job, then retains it while servicing that queue. A process that starts
without the opt-in needs a new game process to activate it. A malformed replacement retains the active mode.

Use the `Vibris GPU scheduling` entries in the game log to compare the requested class, NTSTATUS and readback
at `queue_idle`, `job_start`, and `job_end`. Each entry includes the game PID, process start, UTC, monotonic
time, and the last or current job, request, workspace and group IDs. A denied or clamped request is recorded
with `verified=false`. Compare timing only among complete, matched groups with observed scheduling classes.

## Atomic Nsight GPU Trace

Raw replay-capture actions (`capture_pass` and `capture_multi`) are not part of the public MCP or wire action surface.
They remain an Iris/Vibris runtime implementation detail used only by the atomic `nsight_gpu_trace` run action. Its
`capture` selector is either one exact named pass (`mode: "single"`, `pass_id`) or one stage group
(`mode: "multi"`, `capture_type`: `prepare`, `begin`, `deferred`, or `composite`).

One Core job owns the complete sequence: wait for the internal capture service, capture into
`<vibris_root>/replay_capture`, run the selected Vibris GL/VK replayer under Nsight GPU Trace, require the complete
auto-export BASE bundle, publish the descriptor/TSV/log files through the normal managed artifact transaction, and
delete the raw replay capture and `.ngfx-gputrace` tree. Core's single active-job scheduler therefore serializes the
entire Nsight sequence across MCP processes and agents; there is no separately acquirable Nsight lock or partial trace
phase.

Example action:

```json
{
  "worktree_root": "I:/code/mcshaders/example",
  "preset_id": "720p",
  "actions": [{
    "type": "nsight_gpu_trace",
    "capture": {"mode": "single", "pass_id": "composite/composite1"},
    "artifact_name": "composite1",
    "replay_backend": "gl",
    "architecture": "Ada",
    "metric_set_name": "Throughput Metrics",
    "replay_frames": 300,
    "start_after_ms": 1000,
    "max_duration_ms": 1000,
    "timeout_seconds": 300,
    "time_every_action": true,
    "gpu_clocks": "base"
  }]
}
```

Deploy the optimized replayers together with the mod as `<game_directory>/vibris/replayer-gl.jar` and/or
`<game_directory>/vibris/replayer-vk.jar`; this game-side directory is independent of `vibris_root` and
`replay_capture`. Java is resolved from `<vibris_root>/runtime/java/bin/java.exe`, `VIBRIS_REPLAY_JAVA`, `JAVA_HOME`,
then `PATH`. Nsight is resolved from
`VIBRIS_NSIGHT_NGFX` or the newest installed Nsight Graphics. Multi-pass metrics are intentionally unavailable because
they are incompatible with the required auto-export workflow.

Pass the returned `*.nsight.bundle.json` managed artifact path to `mcp_vibiris_nsight_analyze`. This top-level tool runs
entirely inside MCP and does not contact Minecraft or Core. Its JSON `query.operation` supports `summary`, `stages`,
`actions`, `metric`, `stalls`, `bandwidth`, `shader_bound`, `texture_cache`, `overdraw`, `geometry`, and `draws`.
`GPUTRACE_REGIMES.xls` is streamed with metric-column projection. By default only durations and metrics inside the
outer `Replay` marker are shader evidence; whole-trace/frame-budget, CPU submission, `Copy`, sleep/yield, and unmarked
tail values are context or excluded.

## Sources and settings

Omitting `source` selects the caller's workspace source. If `source` is supplied, `kind` is mandatory. Workspace and
commit sources are frozen before execution. Results include source identity, shader-content identity, effective shader
settings, origins, defaults, stable settings hash, and completion-time staleness facts.

A config without `values`, or an omitted recipe `config`, selects shaderpack defaults. It never preserves settings from
an earlier request. `vibris_run_matrix` applies that rule independently to every generated source/config case.

Vibris freezes an integrated world after its rendered terrain has settled. It uses Minecraft's
`tick freeze` command so client rendering, camera controls and command handling follow vanilla.
While idle, manual `tick freeze`, `tick unfreeze` and `time set` commands use their normal behavior.
`vibris_run_actions` and `vibris_run_matrix` accept the optional top-level boolean `unfreeze_world`
(default `false`). With `true`, world ticks advance while the job owns the runtime. Vibris freezes
the world again when the job finishes, fails, or is cancelled. A durable matrix applies the same
option to each scheduled runtime lease and returns to the frozen default between leases.

`vibris_run_actions`, `vibris_run_matrix`, and rendering recipes on `vibris_run_recipe` accept the optional
top-level `hud_mode`. The default `f1` hides the HUD and first-person hands during the job. If the default job
reloads the shader, Minecraft stays in F1 afterward, as it did before. `hud_only` suppresses HUD, saving, toast,
debug, subtitle, and Vibris overlay drawing while allowing vanilla and Iris to render first-person hands and held
items normally. In this mode Vibris restores the previous F1 option when it releases the job, including after a
failure or cancellation. The connected runtime must advertise `CAPABILITY_HUD_ONLY`.

Example `vibris_run_recipe` arguments for Alpha Piscium using the caller's workspace source and pack defaults:

```json
{
  "worktree_root": "I:/code/mcshaders/Alpha-Piscium",
  "preset_id": "non-cube-1-720p",
  "recipe": "load_and_screenshot",
  "source": {"kind": "workspace"},
  "warmup_frames": 32,
  "hud_mode": "hud_only"
}
```

Jobs keep their final world, shader source, and settings after success, failure, or cancellation. Benchmark,
profile-matrix, compile-validation, preview, and camera-motion jobs do not automatically return to their starting
state. Requested loads still apply the target scene and reset temporal history as required for the measurement.

Callers can explicitly opt into `restore_state.on_success` and/or `restore_state.on_error`; both default to `false`.
Terminal results carry state-verification receipts. With restoration disabled these describe the retained final state
and report `temporal_state_reset=false`; they do not claim a return to the starting state. An explicit restoration
requires a verified initial snapshot and fails closed with a recovery action if restoration cannot be proved.
Failed shader activation still rolls back uncommitted links and repairs a damaged pipeline when needed for safety;
it does not switch back to the previous world unless error restoration was explicitly requested.

## Durable jobs

Long-running work is stored below `.vibris/jobs/<job_id>` with immutable request/source inputs, atomic state,
append-only events, immutable per-step receipts, and an immutable terminal result. Async submission returns a
`next_action` containing `vibris_job(operation=wait, timeout_ms=240000)`. Invoke that blocking wait once. If it reaches
its five-minute bound first, invoke `wait` again. Never combine `query` with `Start-Sleep`, shell sleep, or repeated
tool calls; `query` is only a one-time diagnostic snapshot. `wait` returns directly when the job completes, fails,
pauses for resume, or is cancelled, and includes the terminal result when one exists. Use `cancel` to cancel a job and
`resume` only when its recorded phase is safe. Completed steps are never repeated; uncertain side effects are not
replayed. A retryable terminal child result pauses before checkpointing that step and is resubmitted on resume. A
non-retryable child result terminalizes the durable job as `failed`; later steps are never executed.

While an accepted request is quiet, MCP probes Core status every five seconds. An unreachable server leaves
the request pending. On reconnect MCP sends `ResumeJob` for the accepted request ID. Core retains up to 128
terminal requests for ten minutes. A cache miss can return `SERVER_RESTARTED` even when the JVM is unchanged.
MCP resubmits that step once and pauses on a second loss. If this happens about ten minutes after `job_end`,
check the game log for the original request ID and shader errors before retrying.

On shader reload failure, the job and action receipts carry a summary of the first error. Core stores the full
diagnostics in `shader.log` after the capture transaction releases the request directory. Look for the diagnostic
artifact in `error.details.artifacts`. The error remains `shader_compile_failed` if log storage is unavailable.

A 2.13 MB driver dump repeated in a load prelude, two cancelled actions and the job error exceeded the native
4 MiB gRPC receive limit. Each resume replayed the same oversized message until expiry. Run
`./gradlew :vibris-core:test --tests '*RuntimeLeaseStatusTest'` to check delivery size, complete log storage and
cached replay for ordinary and deterministic captures.

If the process stops, start the matching v2 service, inspect status and the job record, then request resume. A job that
cannot prove a safe continuation returns a terminal failure with recovery guidance.

## Compile validation and benchmarks

Run `vibris_run_recipe` with `recipe: "compile_validate"` to enumerate the complete compile catalog and compare stable
diagnostic fingerprints with an optional baseline. Compile validation does not require GPU warmup.

Matrix and A/B benchmark jobs use typed target, sibling, and sentinel cases. Decisions require measured noise,
confidence, order/reversal/drift checks, compile and visual gates, immutable provenance, and verified terminal runtime state.
The result explains every failed guardrail instead of producing an unqualified winner.

## Resources and action examples

Use `vibris_list_resources` to obtain logical texture/buffer names, exact pass IDs, available views, dimensions, formats,
and the catalog mapping hash. Physical texture suffixes are result metadata, not valid selectors.

Immediate texture and buffer capture:

```json
{
  "worktree_root": "I:/code/mcshaders/example",
  "preset_id": "720p",
  "actions": [
    {
      "dump_texture": {
        "resource": {"logical_name": "colortex0", "view": "TEXTURE_VIEW_CURRENT"},
        "format": "ARTIFACT_FORMAT_PNG",
        "artifact_name": "color"
      }
    },
    {
      "dump_buffer": {
        "resource": {"logical_name": "scene_ssbo"},
        "artifact_name": "scene"
      }
    }
  ]
}
```

Exact named-pass texture and buffer capture:

```json
{
  "worktree_root": "I:/code/mcshaders/example",
  "preset_id": "720p",
  "actions": [
    {
      "dump_texture_after_pass": {
        "pass_id": "deferred",
        "resource": {"logical_name": "colortex0", "view": "TEXTURE_VIEW_CURRENT"},
        "format": "ARTIFACT_FORMAT_PNG",
        "artifact_name": "deferred-color"
      }
    },
    {
      "dump_buffer_after_pass": {
        "pass_id": "deferred",
        "resource": {"logical_name": "scene_ssbo"},
        "artifact_name": "deferred-scene"
      }
    }
  ]
}
```

After-pass requests register before the next matching boundary and capture after the named pass completes. Receipts
include the exact pass, frame/occurrence, logical and physical resource identity, view, GL metadata, artifact paths,
hashes, manifest ID, and manifest hash. PNG output has the documented image orientation; BIN output preserves native
readback bytes.

## Agent result projection

Agent responses use one MCP boundary projection. Complete job results and receipts on disk are unchanged;
Durable waits are capped at 240 seconds, leaving headroom below a 300-second transport deadline.
Up to eight durable waits can run concurrently on one stdio connection; control calls remain serviceable and
responses retain their request IDs. EOF interrupts client observers (without cancelling accepted GPU work),
then joins outstanding waits before the backend is destroyed.

Durable responses exceeding 256 KiB replace inline result details with a summary and `full_result_path`.
The complete durable result remains on disk. Read that file for complete metrics and receipts; the summary
explicitly marks omitted inline details. Events require an explicit cursor, return at most 128 records, and
report `event_cursor`, `event_tail_cursor` and `event_has_more` so subsequent pages lose no events.
Artifact lists return manifest summaries with full manifest paths and SHA values; `get` retrieves one full manifest.

`JobTimings.execution_spans` records monotonic operation offsets from job acceptance and durations in nanoseconds.
Spans may nest: action spans contain scene application, reset and frame-wait spans. Do not sum parent and child
spans. Failed terminal receipts preserve completed operation spans. Runtime texture analysis and GPU measurements
publish sampling progress instead of leaving the previous warmup stage active. Durable snapshots additionally
report `preparation_timings.source_freeze_ms`, measured before Core submission and excluded from Core execution.
`timings.native.source_prepare_and_delivery_ms` measures the local source copy/registration preparation.
`submit_to_terminal_ms` contains Core queue and execution time; it is a parent interval, not additional work.
Texture analysis reports `texture.sampling`, `texture.readback`, and `texture.statistics` or
`texture.statistics_and_artifact_write` (the accumulation writer interleaves these two operations).
`action.deferred_capture` likewise combines capture readback and its artifact writes. No per-frame GPU
synchronization was added. Explicit restoration and manifest commit have their own spans.

Synchronous and durable terminal results include `full_result_path`. Terminal `vibris_job` responses include events only when
`event_cursor` was explicitly supplied. Effective settings retain the settings SHA, total setting count and only
non-default, request-override or preset settings. Origins use short enum names. Subsequent occurrences of the same
SHA refer to the first settings object using a JSON pointer in `settings_ref`. Repeated artifact records retain
only artifact ID, path and SHA. Repeated resource descriptors may use `resource_ref` plus their frame ID.

Resource catalogs omit redundant per-pass readable resource lists. Resource rows carry logical name, frame ID and
`layout_ref`; the shared descriptors are in `catalog.resource_layouts`. Texture depth/layers/mip-level defaults are
declared once in `texture_layout_defaults`; kind, scalar type and view enums omit their fixed protocol prefixes.
Buffer layouts retain kind and byte size. Source dimensions equal to the layout dimensions are omitted. A frame ID
shared by every resource is moved into `catalog_context`. Pass stage/program ID are derived from `pass_id`.
In each pass's programs, omitted program_id is the final segment of pass_id, omitted stage is compute,
and omitted entry_file is `/{program_id}.{extension}` using `program_stage_extensions`, unless
program_defaults supplies entry_file. Shared main_source paths may also be supplied by program_defaults.
All paths retain their full spelling. texture_layout_defaults also supplies common available_views.
`catalog_context` identifies the active source,
settings SHA and shader generation. Empty source/settings fields indicate a generation not observed by Core;
they must not be treated as proof that a prior configuration is still loaded. Pass programs list their stage,
entry file and full main-source path, associated through actual program objects.

Public tool schemas are flattened closed objects. The server validates the original strict branch schema and reports
field paths, applicable branches and allowed discriminator values. Unknown names include up to three suggestions;
invalid texture views include available views. Missing profile metrics return `missing` entries instead of failing
the job. Benchmark target/sibling/sentinel metrics remain mandatory.

## Experiments

`profile_matrix` accepts `presets` (up to 32) or `preset_id`, `rounds` (1-10), and `order` (`palindrome`,
`sequential` or seeded `randomized`). Palindrome executes the forward order followed by its reverse, including
the two central occurrences (ABC becomes ABCCBA). Preset is the outer axis, then round, then case.
The expanded experiment must not exceed 512 steps. `vibris_run_matrix` also accepts a presets axis.

Profile summaries provide one row per preset/source/config/metric: run count, median run-level p50/p95/avg,
minimum/maximum p50 and main source. Optional `baseline: {source_id, config_id}` produces paired per-round
relative deltas using `delta_statistic` (`p50` by default, or `avg`). Median/minimum/maximum describe the deltas;
with at least three rounds, the 95% Student t interval estimates their mean. It does not estimate the median.
`consistency` reports source/config/preset/scene/pass-mapping/environment changes within a case without failing it.
Raw measurements are stored in a CSV artifact and the full result; only `result_detail: "full"` inlines them.
Within each run, identical aggregate/program records for the same metric are counted once, preferring program
metadata. Conflicting records are excluded from that run's statistics and listed in `metric_conflicts`.
The full result and CSV retain all original records.

Commit sources accept `patch`, relative to the worktree or absolute. The frozen patch and SHA accompany the job.
A private Git index applies the patch to the selected commit and archives the resulting shader tree without
changing the worktree or its index. Every changed path must stay under `shader_directory`.
`git stash create` can provide a revision containing uncommitted tracked changes (not untracked files).
Binary changes require a patch generated with `git diff --binary`.

## Texture analysis

`dump_texture` and `dump_buffer` accept optional `pass_id`; absent pass means the current final output.
Texture dumps accept `region: {x,y,width,height}` in texels at the selected mip, using BIN row order.
Bounds errors report the mip dimensions. Metadata includes region and original source dimensions.

`texture_stats` accepts the same texture selector, optional pass and region. It creates no artifact and returns
per-channel min/max/mean/population std, exact interpolated p1/p50/p99 and separate NaN/+Inf/-Inf/zero counts.
Nonfinite values are excluded from finite statistics; all-nonfinite statistics are null.

`accumulate_texture` samples 2-65535 frames on the GPU at one named pass or frame end. Default batches are 16;
batches must be 2-64 and frames must be at least twice batches. It supports single-layer 2D textures, mip and
region, with optional RGB luma weights. 3D, array and MSAA textures are rejected. State exceeding 1 GiB is rejected.
Outputs select mean/variance/stderr/flicker/nonfinite, with mean/variance/stderr as defaults. Variance is unbiased
sample variance. Flicker averages absolute differences between consecutive finite pairs.
Normalized texture accumulation uses GPU sampling units (`units: gpu_normalized`), while integer
and floating-point textures use native numeric values. Source numeric class is recorded explicitly. BIN dumps and
CPU texture_stats keep raw integer-code units for normalized textures; SNORM raw codes cannot be reconstructed from
GPU samples. Nonfinite samples do
not enter Welford moments or batch means. Each frame is sampled at most once even if its pass repeats.

Files use `<name>.<output>.bin` and same-name JSON metadata; luma files use `<name>.luma.<output>.bin` (R32F).
Additional valid_count, valid_batches and incomplete_batches files preserve per-pixel effective counts.
Metadata records actual batch lengths, incomplete batch indices, screen batch means, valid pixel counts and
per-batch nonfinite counts. SE uses the unweighted valid batch means. It is marked as standard batch-means SE
only when all batches have equal lengths and all samples are valid. Other SE values are explicitly qualified.

`vibris_compare` decodes local PNG (8/16 bit normalized) and typed BIN sidecars under worktree `.vibris`.
Topology mismatches fail. Difference mode reports overall/per-channel MAE/RMSE/max/exact p95, mean values,
relative MSE, threshold pixel ratio and nonfinite mismatches. Relative MSE divides squared error by A's energy.
PSNR and luminance SSIM apply only to PNG/normalized formats; other values are null.
SSIM uses an 11x11 Gaussian window, sigma 1.5, with reflected boundaries (not the former global SSIM).
Statistical mode accepts accumulation `.mean.bin` files with variance/stderr siblings, assumes independent
runs and propagates batch qualification. Its screen mean ratios always refer to the full capture, even when pixel
metrics select a region; `screen_mean_scope` marks this explicitly. Analysis JSON and optional heatmap are written under `.vibris/analysis`.
Without thresholds, the verdict is `not_evaluated`. A/B workflows compare every requested capture pair locally.
The Core CompareCaptures action and enum number 5 are reserved and no longer executable.

## Preset previews

`vibris_preview_presets` selects `preset_ids` or `tags`, supports refresh and sync/async execution, and renders
cache misses through the durable multi-preset workflow using frozen workspace source and default settings.
Previews retain the final runtime scene on success and error. Thumbnails are keyed by preset SHA, tile width and
Vibris version;
their metadata records render-time source/settings SHAs. Contact sheets contain up to 24 scenes in 6x4 tiles,
with preset IDs and tags in an embedded ASCII bitmap font. `list_presets` includes a cached thumbnail when available.

## Artifacts

All generated output is owned by the worktree-local `.vibris/artifact` tree. `vibris_artifacts` lists, describes, and
deletes managed v2 manifests subject to workspace ownership. Manifests include request/job grouping, TTL, size, hashes,
and every output path. Capacity is reserved before capture; a request that would exceed policy fails before partial
output is published.

`vibris_artifacts operation=prune` composes list and SHA-checked deletes. At least one of older_than_ms,
job_ids, recipe or keep_latest is required; dry_run previews selection without deleting anything.
Time-only pruning also removes old local analysis directories, with keep_latest applied separately.
The response lists selected/deleted manifests, byte totals and failures. Linked analysis trees are not followed.

## GPU admission on a shared host

A managed game discovers `vela-resource` on its PATH at startup. Set `VELA_GPU_PROVIDER` to select the executable explicitly. Standalone installations without a provider continue to use the local runtime queue. A configured provider failure is reported on the job before it starts.

The Core worker acquires the machine GPU before warmup. Screenshots and content checks can share a window. GPU metrics, Nsight traces and benchmark jobs acquire an exclusive window through restoration. The paired benchmark MCP marks the four arms of each comparison or control round. If an arm loses that window, the round fails and needs a complete rerun. The dedicated Windows GPU priority policy still applies to the running job. For an existing outer exclusive launcher, pass its actual lease in `VELA_GPU_PARENT_TICKET`; the provider verifies identity and remaining duration.

## Build and delivery

Use the repository Gradle/CMake builds, then run `tools/build-delivery.ps1` and `tools/package-delivery.ps1` when a
delivery is explicitly requested. The delivery contains `vibris-mcp.exe` and an independent `vibris-fabric-*.jar`.
Iris is a compile-time composite dependency, not the container for Vibris. The package command uses `-VibrisModJar`.
Both scripts require schema-2 receipts/manifests and publish transactionally. Building
or packaging does not authorize deployment, Minecraft restart, launcher restart, or user-data cleanup.

## Bounded camera motion

`vibris_run_actions` accepts `camera_motion` on runtimes advertising `CAPABILITY_CAMERA_MOTION`.
The protocol extension is additive; the protocol version stays 3.1. A new client rejects this action on older runtimes
before preparing sources or submitting the Core job. Existing actions retain their behavior.

The action controls first-person yaw/pitch, with optional bounded world-axis XYZ offsets on runtimes advertising `CAPABILITY_CAMERA_TRANSLATION`. Angles are degree offsets from the starting player rotation, using
Minecraft's conventions. Yaw follows the explicit continuous offset; no shortest-arc wrap is introduced. Recorded
actual yaw is normalized to [-180, 180). Every requested absolute pitch must remain within [-90, 90]. No physics-driven movement, world edits, input-lock changes, or arbitrary scripts are supported.
Optional `x_delta`, `y_delta`, `z_delta` default to zero and are world-axis offsets in blocks from the starting player
position. Each component must be finite and within +/-16 blocks; interpolation is limited to one block per rendered
frame on each axis. The initial offsets must all be zero. Nonzero offsets require the separate translation capability,
so a new client rejects older runtimes before preparing sources or submitting a job. Target chunks must already be
loaded and lie within the world border. The local player is positioned directly within the existing deterministic
simulation scope; no input injection or collision-driven travel is used. Every frame verifies the actual first-person
eye position against the interpolated position and exports `planned_pose` alongside `actual_pose`. Player position,
old interpolation coordinates and rotation are restored locally before the future completes on success, error or
cancellation; the enclosing job keeps its final source/settings/scene unless restoration was explicitly requested.

There must be 2-16 keyframes with strictly increasing frame offsets, starting at offset zero with zero yaw/pitch
deltas. The final offset is at most 239; yaw deltas are finite and bounded to +/-720 degrees, pitch deltas to +/-180.
`warmup_frames` defaults to 128 in the MCP client and is bounded to 0-256. `artifact_prefix` is a safe flat name of at
most 48 characters. The trajectory uses piecewise linear interpolation and one fixed 1/60-second shader-time step per
rendered frame. Wall-clock capture cadence is measured separately.

On the Minecraft host, frame-end and after-pass artifacts, per-frame camera PNGs, and texture analysis use the
same bounded OpenGL readback queue. The renderer issues the copy at the requested boundary and checks fences
with a zero timeout. A worker reads completed staging data, encodes artifacts and writes files. The queue holds
at most 24 staging stores and 1 GiB of mapped staging memory, including buffers retained for reuse. A request
that exceeds that capacity fails explicitly. A trajectory completes only after every requested capture has
finished and its receipts can be returned in frame order.

Example action after `load_shader`:

```json
{
  "type": "camera_motion",
  "artifact_prefix": "turn-fixed",
  "warmup_frames": 128,
  "keyframes": [
    {"frame_offset": 0, "yaw_delta_degrees": 0, "pitch_delta_degrees": 0},
    {"frame_offset": 30, "yaw_delta_degrees": 0, "pitch_delta_degrees": 0},
    {"frame_offset": 45, "yaw_delta_degrees": 90, "pitch_delta_degrees": 0},
    {"frame_offset": 90, "yaw_delta_degrees": 90, "pitch_delta_degrees": 0},
    {"frame_offset": 105, "yaw_delta_degrees": 0, "pitch_delta_degrees": 0},
    {"frame_offset": 135, "yaw_delta_degrees": 0, "pitch_delta_degrees": 0}
  ]
}
```

Artifact capacity is reserved for every trajectory PNG before the camera starts moving. Each trajectory frame records
its offset, global rendered frame ID, planned angles, actual camera eye position and angles, measured shader time,
renderer-head/tail monotonic timestamps, and the PNG capture receipt carrying the same frame ID. Shader time is read
from its runtime provider; it is not a GPU timestamp. These timestamps are
CPU renderer timestamps, not GPU timings. Missing/duplicate frames, changing viewport/world, invalid actual pose,
misaligned shader clocks, cancellation, timeout, or readback errors fail the action rather than publishing a sparse
sequence as complete. Use the full result file when the compact MCP projection omits detailed per-frame records.

Camera motion does not require whole-job restoration or a prior source/settings/scene snapshot.
The camera position and rotation are restored and the deterministic clock scope is released locally before the motion
future completes on success, error, or cancellation. The enclosing job retains its final source/config/scene unless
whole-job restoration was explicitly requested. The existing window-position
preservation remains active. No game restart is implicit in this action.
