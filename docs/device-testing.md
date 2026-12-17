# Android device acceptance tests

Build both APKs with `-PsolbraidDeviceAcceptance=true` for the full suite. Only the `.acceptance` target registers the test activity and frame runner. The `.design` build provides the gallery and icon catalog for manual review. Default optimized builds exclude both catalogs and the test host.

The instrumented chat tests run the production Compose screen, engine adapters, and approval response serializers on an Android device. Protocol fixtures supply Codex, Claude Code, and Antigravity events. A recording transport captures approval responses; these tests do not call model providers or execute Agent commands.

The tests check the initially collapsed progress entry, manual expansion and collapse across updates, approval and active execution step placement above the composer, editable drafts, the on-screen keyboard, long approval content, approval queues, allow and deny responses, step advancement, and animated active steps. Completed or stopped execution steps become a collapsible output in their conversation turn and leave the composer area. The tests check that these outputs remain static and that the next turn does not inherit the previous dock. Unit tests cover local snapshot persistence and history restoration. The Codex cases check the mode menu, inherited plan mode, native plan review controls, and mode changes during a turn. Ordinary assistant messages remain text, including messages that describe a plan.

Image acceptance tests use physical taps on the production chat screen for each Agent. They check absolute and relative file paths, file URIs, encoded filenames, Base64 images, remote images served on localhost, user attachments, compact Markdown image links, double-tap zoom, closing and back navigation, and retry after a missing file becomes available. These cases use generated image files and do not require an external image service.

Activity acceptance tests check that commands, file reads, searches, edits and image tools are directly accessible in execution order, with independent expandable details and visible command failures. They also check that an output update preserves the expanded row and that a trace containing 250 commands only composes visible rows while allowing access to the last command.

Activity status tests check changing reasoning summaries, current tool labels, text animation, approval pauses, and static completed or interrupted turns for all three Agents. The scroll control is checked for animated dots during a running turn, an arrow after completion, and working navigation in both states. Animation checks compare rendered frames with a controlled Compose clock.

Reasoning effort tests use the Codex model catalog through a recording transport to check custom-provider capabilities, selection and persistence of `max` and `ultra`, preserved drafts, and the effort sent in a turn request. Model picker cases cover a long catalog, the visible current model, expandable advanced parameters, and a failed catalog refresh that preserves previously loaded capabilities.

## Component library and workspace

`AtomicComponentsAcceptanceTest` checks button callbacks, disabled and busy states, settings row semantics, text entry, clearing, card hit areas, page layout and catalog navigation. It compares pixels at zero and full progress and checks that a running clock leaves static content unchanged. Its dependency screenshot is saved as `dependencies.png`.

`DesignSystemAcceptanceTest` renders every catalog entry at 320 dp in light mode and in dark mode with a 1.3 font scale and reduced motion. It opens the preview from Theme settings, switches its local color mode, dismisses it, and checks the selected tab, control position and saved settings. It also exercises the gallery, renders each registered plugin node with local data, and checks representative form, gesture, overlay, keyboard and accessibility actions. The two TSV files record visible bounds for each case. They measure rendering coverage. Interaction coverage is recorded by separate assertions.

`WorkspaceLayoutAcceptanceTest` opens the file browser, an empty terminal and an editor on a temporary file. These tests require no login or live terminal session.

## Tabs and predictive back

`MotionAcceptanceTest` drives the production tab controls, route host, file browser and component gallery. It checks retained pages and short-lived forms at the start, midpoint and end of a tab change. It also checks list position, touch isolation, adjacent and distant indicator movement, clipped labels and both layout directions. Back events come from the activity dispatcher. The test measures the revealed page at several progress values, reverses and cancels, checks completed navigation and sends a fast flick within a single frame. It also checks reduced motion and file history.

Run these checks after installing the isolated packages described below.

```sh
adb shell am instrument -w \
  -e class com.galiais.agent.acceptance.MotionAcceptanceTest \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

For an additional end-to-end check, use an unlocked Android 14 or later device with gesture navigation and predictive animations enabled. Keep the isolated activity in the foreground. This command injects touchscreen events from each physical edge through Android. It checks the displayed side before release and verifies the resulting destination. Report this run separately from the dispatcher tests.

```sh
adb shell am instrument -w -e systemEdgeInput true \
  -e class 'com.galiais.agent.acceptance.MotionAcceptanceTest#releasingAnEdgeSwipeFinishesTowardTheSameSide' \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

The gallery captures `from-left.png`, `from-right.png` and `gallery-to-theme.png` in the test application's `device-acceptance` directory.

## Build and install

For per-method evidence, use the [maintenance workflow](maintenance.md) to build the isolated APKs with `device-plan`. Add the generated arguments to the instrument command instead of the original class filter and runtime flag. Keep any scenario-specific flags. Pull `device-acceptance/result.json` before starting another run. The `device-report` command checks both installed APKs, the run ID and each requested test result.

Use an isolated application ID to keep the installed application and its data intact:

```sh
bash gradlew :app:assembleDebug :app:assembleDebugAndroidTest \
  -PsolbraidDeviceAcceptance=true -PsolbraidAbis=arm64-v8a
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Use `x86_64` instead for a matching device or emulator. Other build requirements are described in [building.md](building.md).

## Android archive parsing

`ArchiveSignatureTest` asks the platform package manager to parse a signed APK and checks for one signer and JAR signature entries. The default input is the installed test target. To check the actual Release archive without installing it, copy it into the debuggable acceptance package and supply the expected release certificate fingerprint. Run SDK `apksigner` separately to validate all three schemes.

```sh
target=com.galiais.agent.acceptance
runner=$target.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
apk=app/build/outputs/apk/release/app-arm64-v8a-release.apk
adb shell -T "run-as $target sh -c 'cat > files/candidate.apk'" < "$apk"
adb shell am instrument -w -e checkRelease true \
  -e expectedSignerSha256 d3a8007725d49e156ed0e47904aa6c1568bdb847c94dd4a8a6deb9f4edf4f844 \
  -e class "$target.ArchiveSignatureTest" "$runner"
adb shell run-as "$target" rm files/candidate.apk
```

## Optional Agents, external workspaces and tool images

Use a fresh ARM64 acceptance install for the first run. The following checks target only the isolated test app. They use PRoot without model credentials. Do not run the recovery test against a fresh install. Its real model turn requires an installed, authenticated Codex.

```sh
runner=com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
suite=com.galiais.agent.acceptance
adb shell am instrument -w -e liveRuntime true -e class "$suite.OnDemandRuntimeTest" "$runner"
adb shell am instrument -w -e class "$suite.MaintenanceStoreTest" "$runner"
adb shell am instrument -w -e class "$suite.ConversationForkTest" "$runner"
adb shell am instrument -w -e class "$suite.ChatTopEdgeTest" "$runner"
adb shell am instrument -w -e class "$suite.BackdropImportAcceptanceTest" "$runner"
adb shell am instrument -w -e liveRuntime true -e class "$suite.SuperAgentDeliveryTest" "$runner"
adb shell am instrument -w -e liveRuntime true -e testChooser true -e class "$suite.AgentChooserTest" "$runner"
adb shell am instrument -w -e class "$suite.DirectWorkspaceDeviceTest" "$runner"
adb shell am instrument -w -e liveRuntime true -e testPicker true -e class "$suite.ExternalTreePickerTest" "$runner"
adb shell am instrument -w -e class "$suite.ToolImagePreviewTest" "$runner"
```

- The first test boots with zero Agents, writes and reads text and binary files, runs commands, searches a project and checks Git status. Add `-e expected claude,codex` to verify a specified set of existing installations. Add `-e disconnect true` with Claude installed to simulate a lost channel, verify the workspace remains usable and reload Claude.
- `ConversationForkTest` uses a secondary display and local protocol fixtures. It opens a saved copy from the list, copies a completed turn from the reply actions, checks attachment access after source removal, and samples both list edges during a drag.
- `ChatTopEdgeTest` compares the top 10 dp of the chat with composer blur off and on, both at the latest message and after scrolling back. It uses a secondary display with light, dark and simulated streaming states. On Android 13 and higher it also checks the effect behind the composer for completed replies. The test saves crops and pixel counts in `device-acceptance/chat-top-*`.
- `BackdropImportAcceptanceTest` checks image import, orientation, transparency and failed replacements. On a secondary display it compares the top edge of each tab with the same full-screen backdrop, using fixed insets for floating and docked navigation.
- `MaintenanceStoreTest` checks concurrent claims, revision conflicts, recovery and shared budgets in SQLite.
- Add `-e systemSchedule true` to the delivery test on a charging device. The test temporarily fills the execution slots in the acceptance app. After the one-minute retry delay, it waits up to three minutes for a real JobScheduler callback, checks the recorded source and commit, and verifies that the next wakeup is scheduled and then cancelled. Do not force a job or simulate battery state. The test runner writes its result to the acceptance app's external files directory under `device-acceptance/result.json`.
- `SuperAgentDeliveryTest` creates a local Git fixture, checks it through Node in PRoot, changes the files after verification, and attempts delivery through the actual dialog. It checks that the late edit is retained and only a freshly verified candidate reaches the target. No installed Agent or credentials are required.
- `AgentChooserTest` uses a secondary display on Android 12 or later to open the chooser from the home screen, check all four install buttons and cancel each confirmation. Run this on a fresh environment without download caches.
- `DirectWorkspaceDeviceTest` checks the bind and file operations independently of the picker. It requires the provisioned PRoot from the first test. The separate picker test requires Android 12 or later, an awake and unlocked device, and AOSP DocumentsUI. It fails before creating a test directory if the keyguard is showing. It uses a secondary display and selects only a temporary subdirectory of the acceptance app’s media directory. It checks persistent permission, confirmation cancellation, a runtime restart, the default project, reopening a child folder without a restart, edits to the original, independent copy and writeback, detachment and grant release. The non-interactive test supplies expired grant metadata to check cleanup of projects and nested trust without removing a saved copy. Test other document providers and removable storage separately.
- The image test uses a virtual display and a 250-row activity trace. It checks lazy composition, thumbnail expansion, the full-screen image, zoom, a missing file, retry and temporary file cleanup. Frame metrics in `files/preview-test.json` are diagnostic measurements of the instrumented build.
- Optional `-e installOfficial codex`, `claude`, `antigravity` or `pi` downloads **one** Agent into the test installation. Set `expected` to the previously installed IDs. These cases require unmetered networking and can download several hundred megabytes. For a prefilled, verified native cache use `-e installCached claude` instead. Test the next boot with the new ID included in `expected`.

## Shizuku accessibility switch

The "Enable accessibility through Shizuku" switch in Settings writes `enabled_accessibility_services` and `accessibility_enabled` through the Shizuku shell. It needs a real device with Shizuku started by wireless debugging and this application authorized. The switch is a device-only path and is not part of the instrumented suite.

Check the following on the device:

- Enable the switch while Shizuku is authorized. The accessibility status row reports a connected service and the system accessibility page lists the application service.
- Disable the switch. The service leaves `enabled_accessibility_services`. Other enabled accessibility services stay untouched and the global accessibility switch keeps its previous state.
- Enable the switch before Shizuku is authorized. The application records the intent, reports that Shizuku is not ready and enables the service as soon as Shizuku becomes available.
- Leave the switch off and enable the service from the system settings. Turning the switch on and off again must not remove accessibility services the user configured outside this switch.

Compare the written settings with the device state:

```sh
adb shell settings get secure enabled_accessibility_services
adb shell settings get secure accessibility_enabled
```

## Modal window stacking and chat expansion height

Both paths are Compose window and layout behaviour, so they need a real device to confirm.

Modal stacking:

- Open the file sheet, then open the trash view and trigger "Permanently empty trash?". The confirmation dialog must render on top of the sheet instead of being covered by it.
- Open a second sheet while the first one is still open. The later sheet must fully cover the earlier one; no content of the covered sheet may show through.
- Close the topmost sheet. The covered sheet must become visible and interactive again.

Chat expansion height:

- Open Settings, General settings, "Chat expanded content height" and choose "Expand all". Expanding an execution trace shows every record without a height limit.
- Switch to "Maximum height" and pick "Specific height value". Enter a value in dp. The expanded trace stops at that height and scrolls inside the container.
- Switch to "Maximum height" and pick "Percentage of page height". The expanded trace height follows the percentage of the actual chat page height, including after a rotation or a keyboard resize.
- Values outside the allowed range are clamped: dp between 120 and 4000, percent between 10 and 100.

## Built-in magpie gateway

The application bundles the arm64 magpie binary (`app/src/main/assets/magpie/magpie-linux-arm64`) and installs it into the active Linux root (`linux-proot` or `linux`) on first start. This path needs an arm64 device with a provisioned PRoot or Root environment.

Check the following on the device:

- Open Settings, "Collaboration and environment", "magpie gateway". With the runtime stopped, the page offers "Start runtime first" and does not try to install the binary.
- Start the runtime, then start magpie. The first start copies the binary to `/opt/magpie/magpie`, creates `/opt/magpie/data` (portable mode) and reports "magpie gateway running".
- The gateway answers on `127.0.0.1:3425`; the embedded web console opens `http://127.0.0.1:3430/?k=<generated key>` without a manual sign-in.
- Settings, "Providers" lists a built-in provider named `magpie` with base URL `http://127.0.0.1:3425/v1`, Bearer auth and key `magpie`. After the gateway is running, the provider model list is filled from `/v1/models`.
- Stop magpie. The web console panel is replaced by the diagnostic log and the provider entry stays configured.
- Disable "Start with the runtime" and restart the runtime. magpie stays stopped until started manually.
- On an x86_64 device the page reports that the bundled binary only supports arm64 instead of attempting to run it.

Compare the guest installation with the host:

```sh
adb shell ls -l /data/user/0/com.galiais.agent/files/linux-proot/opt/magpie
adb shell curl -s http://127.0.0.1:3425/api/hello
```

## Run

Keep the device unlocked and let the tests control its foreground application. To collect screenshots and a JSON result on the build machine, start the receiver in a separate terminal:

```sh
node tools/device-acceptance-receiver.mjs
adb reverse tcp:40461 tcp:40461
adb shell am instrument -w \
  -e class com.galiais.agent.acceptance.ChatAcceptanceTest,com.galiais.agent.acceptance.ChatImageAcceptanceTest,com.galiais.agent.acceptance.ActivityRowsAcceptanceTest,com.galiais.agent.acceptance.ActivityStatusAcceptanceTest,com.galiais.agent.acceptance.ReasoningEffortAcceptanceTest \
  -e reportUrl http://127.0.0.1:40461 \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

Run the component and workspace checks separately on the same test install.

```sh
adb shell am instrument -w \
  -e class com.galiais.agent.acceptance.AtomicComponentsAcceptanceTest,com.galiais.agent.acceptance.DesignSystemAcceptanceTest,com.galiais.agent.acceptance.WorkspaceLayoutAcceptanceTest \
  com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
```

### Design system 3.0

Run the following classes on the isolated installation. Keep the screen on and unlocked. The frame test needs a quiet device without a simultaneous build. Each invocation should print a JUnit success summary.

```sh
for suite in DesignV3AcceptanceTest AdaptiveAppearanceAcceptanceTest GalleryFramesAcceptanceTest
do
  adb shell am instrument -w -e class "com.galiais.agent.acceptance.$suite" \
    com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner
done
adb pull /sdcard/Android/data/com.galiais.agent.acceptance/files/device-acceptance ./current
```

The appearance matrix checks ten individual text nodes per scene. It covers both brightness modes for each preset, then combines widths of 320, 360, 412, 600 and 840 dp with four font scales and both layout directions on a settings fixture. The test overrides Compose density inside its viewport. System settings stay unchanged. Simulated widths do not verify tablet hardware, rotation or split-screen behavior.

The four cropped PNG fixtures exclude system bars and use reduced motion. Compare two runs from the same device, operating system, font and display profile. The reference set in `docs/design/screenshots/pjz110-sdk36` was captured on Android 16 at 1080 × 2376 with display density 480 dpi. A different profile needs a separately reviewed baseline.

```sh
java tools/UiSnapshotCheck.java docs/design/screenshots/pjz110-sdk36 current build/ui-diff
```

The check fails on missing images, size changes or a changed pixel fraction above 0.1%. A pixel counts when at least one channel differs by more than 8. The diff highlights changed pixels in pink. Inspect the images before replacing a baseline. Re-run the comparison after any intentional update.

The frame test launches an Activity on the system clock, warms the gallery, injects six real swipes and verifies consumed scroll distance. It records the first report for each intended vsync in `catalog-frames.tsv`. Compare total duration with the reported deadline where available and record lost reports. These measurements characterize a debug build on one device. Use a release benchmark to set performance budgets.

### Reproducible catalog scrolling

Keep the device, runner, build flags, compilation mode and motion settings constant when comparing layouts. The AndroidX runner loads a second APK. Its timing can differ substantially from the standalone platform runner even with the same target APK. Use the standalone runner on both builds for performance comparisons and the AndroidX runner for UI regression tests. For the isolated ARM64 AOT variant append `-PsolbraidAot=true` to the build command above. Record whether R8 was enabled. The following optional command fully compiles **only the isolated app** for a controlled benchmark. A normal install may instead use the shipped baseline profile, a local profile, or JIT.

```sh
adb shell cmd package compile -m speed -f com.galiais.agent.acceptance
mkdir -p samples
for run in 1 2 3 4
do
  adb shell am instrument -w -e class com.galiais.agent.acceptance.GalleryFramesAcceptanceTest \
    com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner | tee "samples/junit-$run.log"
  grep -q 'OK (1 test)' "samples/junit-$run.log" || exit 1
  for kind in frames run
  do
    adb pull "/sdcard/Android/data/com.galiais.agent.acceptance/files/device-acceptance/catalog-$kind.tsv" \
      "samples/$kind-$run.tsv" || exit 1
  done
done
node tools/catalog-frames.mjs samples/frames-*.tsv
```

For a standalone measurement, build **only the isolated target** using the command below. Omit `-PsolbraidR8=true` to measure the unminified target with the same runner. Omit the `cmd package compile` step for a fresh-install series and record the actual dexopt status before and after sampling. Its instrumentation and catalog are compiled together. This keeps AndroidX Test from calling APIs that R8 removed or rewrote. Run the full UI suite separately on the non-minified isolated build. Do not use a standalone frame run as a functional test result.

```sh
bash gradlew :app:assembleDebug :app:verifyDebugRuntimePackage \
  -PsolbraidAbis=arm64-v8a -PsolbraidDeviceAcceptance=true -PsolbraidAot=true -PsolbraidR8=true
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell cmd package compile -m speed -f com.galiais.agent.acceptance
mkdir -p optimized
for run in 1 2 3 4 5
do
  adb shell am instrument -w com.galiais.agent.acceptance/com.galiais.agent.acceptance.CatalogFrameRunner | tee "optimized/runner-$run.log"
  grep -q 'status=catalog-scroll-passed' "optimized/runner-$run.log" || exit 1
  grep -q 'INSTRUMENTATION_CODE: -1' "optimized/runner-$run.log" || exit 1
  for kind in frames run
  do
    adb pull "/sdcard/Android/data/com.galiais.agent.acceptance/files/device-acceptance/catalog-$kind.tsv" \
      "optimized/$kind-$run.tsv" || exit 1
  done
done
node tools/catalog-frames.mjs optimized/frames-*.tsv
```

The default fixture uses reduced motion. Pass `-e reducedMotion false` before the runner name for a separate normal-motion series. Keep these runs in a different directory. The run file includes time from setting Compose content to its first layout callback, measured interval, cumulative scroll distance and swipe size. First layout excludes process launch and GPU presentation. Compare equivalent distances. Keep the first run after installation identifiable.

Run `node --test tools/test-catalog-frames.mjs` to check the analyzer. The report pools unique intended vsync timestamps and uses nearest-rank percentiles. Only positive system deadlines contribute to the deadline percentage. For a separate, fixed comparison choose one budget in nanoseconds before comparing builds, for example `node tools/catalog-frames.mjs --budget-ns 13666666 samples/frames-*.tsv`. The example is the most common deadline on the tested PJZ110. A refresh rate alone does not determine a frame's budget. FrameMetrics phases can overlap and may include Compose layout during an animation callback. Use a separate Perfetto recording to attribute slow frames.

When the receiver runs inside the phone's Linux environment, port forwarding is unnecessary. The receiver listens only on `127.0.0.1`. Without `reportUrl`, results and screenshots remain in the test application's external files directory under `device-acceptance`.

Inspect the instrumentation summary and failure files; an installed or launched test package alone is not a passing result. After testing, uninstall `com.galiais.agent.acceptance.test` and `com.galiais.agent.acceptance`.
