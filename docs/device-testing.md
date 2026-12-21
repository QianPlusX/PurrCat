# Android device acceptance tests

Build both APKs with `-PgaliaisDeviceAcceptance=true` for the full suite. Only the `.acceptance` target registers the test activity and frame runner. The `.design` build provides the gallery and icon catalog for manual review. Default optimized builds exclude both catalogs and the test host.

The instrumented chat tests run the production Compose screen, engine adapters, and approval response serializers on an Android device. Protocol fixtures supply Codex, Claude Code, and Antigravity events. A recording transport captures approval responses; these tests do not call model providers or execute Agent commands.

The tests check the initially collapsed progress entry, manual expansion and collapse across updates, approval and active execution step placement above the composer, editable drafts, the on-screen keyboard, long approval content, approval queues, allow and deny responses, step advancement, and animated active steps. Completed or stopped execution steps become a collapsible output in their conversation turn and leave the composer area. The tests check that these outputs remain static and that the next turn does not inherit the previous dock. Unit tests cover local snapshot persistence and history restoration. The Codex cases check the mode menu, inherited plan mode, native plan review controls, and mode changes during a turn. Ordinary assistant messages remain text, including messages that describe a plan.

`CodexGoalTest` checks the `/goal` command, native status and budget updates, retry after failure, and the order of goal and turn requests. It checks that an unloaded goal waits for confirmation and the selected model settings before resuming. It uses a recording transport on an isolated display. A goal must never send an extra user message or start a second turn. The suite also checks exact control commands, a negative clear acknowledgement and switching Persistent on supported models. A change during an active goal must reach both thread and turn settings.

Run `python3 tools/regressions.py device-plan AsyncQuestionAcceptanceTest CodexGoalTest` for both isolated suites. The question tests compare the exact input sent to Codex with the rendered question, check that the answer appears once, and verify retry, draft preservation, skipped questions and history replay.

Image acceptance tests use physical taps on the production chat screen for each Agent. They check absolute and relative file paths, file URIs, encoded filenames, Base64 images, remote images served on localhost, user attachments, compact Markdown image links, double-tap zoom, closing and back navigation, and retry after a missing file becomes available. These cases use generated image files and do not require an external image service.

Activity acceptance tests check that commands, file reads, searches, edits and image tools are directly accessible in execution order, with independent expandable details and visible command failures. They also check that an output update preserves the expanded row and that a trace containing 250 commands only composes visible rows while allowing access to the last command.

Run `AdaptiveAppearanceAcceptanceTest` with `ActivityRowsAcceptanceTest` and `ActivityStatusAcceptanceTest` to check command output. The tests cover report colors and counts, wrapped commands, copying the full output and the timeline boundary after entering a long draft. Verify that the scroll control stays horizontally centered while running, after completion and with a long draft. With delivery actions visible it sits above the bar, clear of the send icon and both actions. With the keyboard open, type `/` and then `／queue` in a running Codex chat. Check that the suggestions sit directly above the input card, below both actions and the scroll control. Selecting the queue command must open the queue without sending a turn.

Activity status tests check changing reasoning summaries, current tool labels, text animation, approval pauses, and static completed or interrupted turns for all three Agents. The scroll control is checked for animated dots during a running turn, an arrow after completion, and working navigation in both states. Animation checks compare rendered frames with a controlled Compose clock.

Run `python3 tools/regressions.py device-plan ProviderSwitchTest` on an isolated installation. The tests open the model picker from the chat composer inside the app’s window host. They check which window contains the model prompt, cancellation, manual input, busy states, retry, draft retention and the next turn. Codex and gateway replies are local fixtures. The separate `node tools/test-provider-parameters.mjs` test sends requests through the gateway to local HTTP endpoints after rebinding a thread.

Run `python3 tools/regressions.py device-plan AgentReloadAcceptanceTest` on the isolated target. The chat tests cancel restart confirmation and queued work, then verify MCP pagination and forced skill discovery in the selected directory. They also check that a failed Claude MCP connection is reported even when plugin reload succeeded and that each request names the selected session. The chat notice test dismisses a global Codex change, clears the connection state, switches workspaces and checks that a subsequent edit appears. The recording transport never restarts a real daemon.

For live coverage, use a separate acceptance installation in each runtime mode. Create two temporary profiles and a local MCP fixture. Keep a shell open, queue a restart while a request awaits approval, then finish the turn. Check that only the selected profile changes generation. Reopen an empty thread by ID and confirm that its draft and a paused goal survive. Modify a skill, verify the change notice and tool count, and repeat with a broken server. Check the original shell and sibling profile before removing the temporary resources.

Reasoning effort tests use the Codex model catalog through a recording transport to check custom-provider capabilities, selection and persistence of `max` and `ultra`, preserved drafts, and the effort sent in a turn request. Model picker cases cover a long catalog, the visible current model, expandable advanced parameters, and a failed catalog refresh that preserves previously loaded capabilities.

## Bot rooms

Run `python3 tools/regressions.py device-plan BotRoomAcceptanceTest RoleRouteAndDeletionTest PageMotionTest` for the isolated package. The center tests switch between rooms, members and tasks with a filter active, then verify scroll restoration and the empty state. The editor tests touch a model inside the same window as the form, refresh the catalog, select the last item, dismiss the menu with Back and an outside tap, and reopen the canceled draft. They also check offline providers and read the saved custom model from the database. Both tab hosts are sampled at the midpoint, on reversal and when a third tab interrupts the animation. Frame colors are recorded in `tab-frames.txt`.

The portrait tests compare pixels for 20 members on the same engine at 80 dp and 26 dp, including two IDs with the same Java hash. A second grid varies one layer at a time at 26 dp. Inspect `bot-ui-avatars.png`, `bot-ui-avatars-small.png`, `bot-ui-variants.png` and `bot-ui-avatar-editor.png`. The editor test checks consecutive previews, cancellation, saving, reopening and copying. The migration test loads four old SQLite records without an avatar field, then checks their identities, settings and saved portraits after reopening the database.

The room test selects two members in reverse order on a secondary display, creates a future one-shot relay, checks the database and removes its own fixtures. The storage test reopens a session in one environment and checks that deletion leaves the other intact. The panel layout case uses a synthetic conversation in the production screens. It checks the chair’s original session, long press, quoting, text selection, room memory and bubble widths for short replies and Markdown tables with code. A 320 dp display at 1.3 font scale tests streamed summaries, commands and replies with reduced motion. The tests save the center, both room themes, rich content and narrow layouts in `bot-ui-*.png`.

For real model calls, install Codex and Claude Code in the disposable PRoot environment. Run `python3 tools/regressions.py device-plan --live-runtime BotLiveAcceptanceTest#namedRelay` and pass the printed arguments to the acceptance runner with `-e botEndpoint "$TEST_URL" -e codexModel "$MODEL_A" -e claudeModel "$MODEL_B"`. Set both model arguments to the same model to compare engines, or choose different models to exercise routing. Use an authorized, short-lived Responses endpoint of the form `http://127.0.0.1:PORT/RANDOM_PATH/v1` with at least 16 random path characters. Keep credentials outside the app. Limit requests to the test models and synthetic prompts marked `PurrCatBotCheck-`. These runs can incur charges. Validate each result with `device-report`.

Run the same procedure for `twoAnswersThenChair`, `trustFailureThenRetry`, `stopRunningRelay` and `oneShotMention`. The last case waits a real minute. The tests use a temporary Git project, the production room screen, distinct native sessions and a fresh challenge per speaker. The room receives no expected answer in the user message. Successful answer checks save a screenshot under `device-acceptance/bot-MODE.png`.

For additional live checks use disposable profiles and a temporary project. Verify that only the named members answer, the chair waits for both replies, the relay stops on cancellation and the native conversation opens at an approval. Revoke trust before a Claude turn and check that no task starts. Change Linux environments during a turn and inspect both histories before retrying. Confirm that stopped work and the next scheduled run can be managed separately.

## Agent clones and Linux environments

Run `python3 tools/regressions.py device-plan LinuxManagementTest` in the isolated acceptance app. The tests create temporary PRoot directory trees without starting a distribution. They check the management list, creation sheet, direct detail navigation on a narrow secondary display, manual refresh, mount exclusions and link handling. Inspect `linux-list.png` and `linux-detail.png`. In `linux-timing.txt`, `readyUs` measures time from a forced refresh to observing both installations. `completeUs` measures time until both directory scans finish. `returnUs` measures a repeat visit after removing the other marker, including verification that the first measurement was reused. These durations exclude screen rendering. The first tree contains 6,000 extra files. Its usage must still be unknown when both installation states arrive. If the device denies hard link creation, verify the JVM hard link case on Linux.

Run `CloneEnvironmentAcceptanceTest` in the isolated acceptance app. It covers the Pi suite selector, failed local imports and stale edits. For live checks use disposable environments and accounts. Verify Root and PRoot separately. Create two clones of the same engine, change the provider and instructions in one, restart it and check the other. Open the bound terminal from session details and verify its environment ID. Export a snapshot with a sentinel on a shared mount and confirm that the sentinel is absent from the archive. Stop services, restore the snapshot and remove only the test environment.

## Component library and workspace

`AtomicComponentsAcceptanceTest` checks button callbacks, disabled and busy states, settings row semantics, text entry, clearing, card hit areas, page layout and catalog navigation. It compares pixels at zero and full progress and checks that a running clock leaves static content unchanged. Its dependency screenshot is saved as `dependencies.png`.

`DesignSystemAcceptanceTest` renders every catalog entry at 320 dp in light mode and in dark mode with a 1.3 font scale and reduced motion. It opens the preview from Theme settings, switches its local color mode, dismisses it, and checks the selected tab, control position and saved settings. It also exercises the gallery, renders each registered plugin node with local data, and checks representative form, gesture, overlay, keyboard and accessibility actions. The two TSV files record visible bounds for each case. They measure rendering coverage. Interaction coverage is recorded by separate assertions.

`WorkspaceLayoutAcceptanceTest` opens the file browser, an empty terminal and an editor on a temporary file. These tests require no login or live terminal session.

## Settings navigation

Run the two settings cases in `SectionSpacingTest` with the isolated acceptance app. `settingsFocusScrollsOnceAndEachTabKeepsItsPosition` uses a 320 dp layout, 1.3 font scale and the shared settings scaffold. It checks the fixed action and independent scroll positions. `inboxDeepLinkSelectsDropModeWithoutStartingServers` opens the production transfer screen through navigation, switches to MCP and back, and compares server and share state.

On the same isolated build, check that returning from a result preserves the query. Try both screen choices and emergency stop with a disposable session. Confirm that leaving a partially filled clone form to manage Linux environments preserves its inputs. Check that canceling stop and restart keeps a test task running. Keep the production host out of these checks.

## Tabs and predictive back

`FilesScreenTest` uses the isolated display and app-owned temporary directories. Keep broad storage access disabled. Measure folder entry and return at three frames. Check grid scroll restoration after a cancelled gesture, a completed return and a search. Delay one directory response beyond the animation duration and deliver a cancelled response last. Verify that pending rows stay visible but cannot receive input. With a built-in backdrop, compare a full scanline below the file rows while dragging from each edge and after cancellation or commit. The test checks the file row displacement and saves `folder-*.png`.

`PageMotionTest` checks nested page reversals, physical back edges, commit without replay and conversation route transitions using local test content. Use `python3 tools/regressions.py device-plan FilesScreenTest PageMotionTest RoleRouteAndDeletionTest#deletingAFileKeepsItsSiblingAndCurrentDirectory` for the isolated batch.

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
  -PgaliaisDeviceAcceptance=true -PgaliaisAbis=arm64-v8a
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Use `x86_64` instead for a matching device or emulator. Other build requirements are described in [building.md](building.md).

## Host control and chat layout

Run `python3 tools/regressions.py device-plan ChatAcceptanceTest DelegationAcceptanceTest MobileUseImeTest` on a separate acceptance build. The Codex fixture replays a restored tool call and the current tool call. Each must produce exactly one hub request and one success response. No real Android command runs in this fixture.

Review the narrow layout with enlarged text, both color schemes and the keyboard open. Check the parent action, approval count, current step, completed fraction, model label and pause button. The generated step title should be absent. Keep real plan notes visible. A zero context reading must have an empty track. Verify the assistant can still navigate back and the draft survives approval.

In an isolated installation compare the Linux runtime label with Android command status. With system commands disabled, in independent display mode or during an emergency stop, the command status must be unavailable. Leave the user's stop state and permissions untouched. Record any untested drivers.

## Desktop connections

Check `desktop-accounts.png` with the runtime stopped and `desktop-pair.png` with a synthetic pairing link. No code should appear in the confirmation. Verify that the pairing intent targets ChatGPT explicitly and the other services open browser-owned tabs. The isolated test captures the intent without opening a signed-in app.

For account tests use a disposable profile. Confirm the host and workspace in ChatGPT after scanning a desktop pairing QR. Verify the Google dashboard using the same Google account on the desktop. Neither flow should mark a native chat as connected. For Claude SDK checks use a temporary HOME and local HTTP fixtures. Check the outer session ID, one-shot approvals, delivery acknowledgements, a forced disconnect and replay of a previously delivered sequence. Do not use a production profile.

Run `python3 tools/regressions.py device-plan DesktopConnectTest` on the isolated package. The secondary display checks a rejected probe, SSH port edits across protocol and engine changes, saving without connecting, a duplicate PC identifier and access to the seventh discovery result. Inspect `desktop-draft.png` and `desktop-list.png` for narrow screens, visible errors and independent action labels.

On the isolated installation, leave the phone CLIs uninstalled. Confirm the three active targets are accessible from the conversation list, the new conversation sheet and the connection page. Check the inactive and busy states. Try a desktop-only working directory, switch devices and verify an older conversation keeps its original device label. For Claude SSH, confirm project trust before opening. For Claude cloud, use a test profile with the Claude SDK installed and check that reopening the same target reuses its conversation. Check that an inactive target rejects sending and the phone project list remains unchanged.

On Linux the desktop suite also starts the real Codex multiplexer, Claude host and Agent Hub in a temporary home. A loopback WebSocket and disposable SSH process stand in for desktop applications. It verifies the first message, the selected directory and rejection of stale targets. These fixtures do not exercise Android UI or a live model.

Run `node tools/test-desktop-parity.mjs` and `node tools/test-pc-usb-autodetect.mjs` with a temporary HOME. The WebSocket, socket and USB fixtures run on loopback. SSH commands use temporary CLI fixtures. Claude session discovery and verification use sample responses. These checks do not verify real accounts or desktop operating systems. For a live Codex check, start an isolated app-server on loopback and repeat with `--listen unix://` in a temporary CODEX_HOME. Verify initialization through the signed endpoint and the stdio bridge without sending a user turn. The socket tests cover the hashed Codex link, private permissions and legacy line-delimited JSON. Never use a live development session or export its credentials.

## Mobile Use stop button

Run `python3 tools/regressions.py device-plan MobileUseImeTest#floatingStopAvoidsGesturesAndKeepsEditorFocus`. The isolated activity hosts the production button in an application panel. The test checks the touch bounds with a long label, gesture clearance, cancellation, dragging, reopening, one-tap stop and editor focus. It uses a local callback. It does not inject input into other apps or require overlay permission.

With an isolated test installation, separately check accessibility and application overlays. Verify the phone, display and approval icons, both screen orientations, the notification action, and service disconnect. After dragging the button to either edge, run a tap at its center in a controlled fixture. Check that the fixture receives the tap and the button returns to its saved position on the next action. A secondary display gesture must not reposition the main display button.

## Mobile Use keyboard isolation

Run `python3 tools/regressions.py device-plan MobileUseImeTest` on Android 14 or later with the isolated packages. Leave the main keyboard closed and avoid interacting with the device during the run. The test launches the production display host with both command variants under the Android shell UID. It checks the Root process group, reads the effective IME policy before opening an editor, then taps, requests the keyboard, types, captures the display and verifies release. The main display must retain its policy and IME windows.

The same suite checks both the private acceptance display and the public display used by the system picker. Before starting an activity, `IsolatedTestDisplay` verifies the granted display flags and configures the display through the Mobile Use IME policy code. If isolation fails, it releases the display. Android 12 and 13 can isolate the IME but lack the independent focus flags required by the full test suite.

The IME tests sample main-screen keyboard windows every 40 ms during display creation, input and release. Keep the main screen idle throughout. Repeat `ProviderSwitchTest` to cover manual model entry inside a Compose dialog. A public display test alone does not exercise DocumentsUI.

Run `python3 tools/regressions.py device-plan ChatAcceptanceTest#secondaryLaunchWaitsWithoutDismissingTheActiveKeyboard` separately on an idle test phone. This case intentionally uses the main screen. It opens the keyboard for its own editor and attempts to create an isolated display. The attempt must time out with the original keyboard, focus and draft intact. The test dismisses its own keyboard, verifies the hidden state and retries the launch.

Each main-screen Compose case checks the keyboard before its activity rule can open a window. The isolated display checks again before creating a display and launching its activity. A visible or unverified keyboard blocks the launch for up to 12 seconds. After a busy reading, two consecutive hidden samples are required. A timeout fails the case. Never dismiss a user's keyboard to continue. Run `AsyncQuestionAcceptanceTest#idleMultipleQuestionsSendOneTurnWithCustomAnswer` to verify that the secondary editor stays hidden without a hide request.

For the production driver, use a separate installation on Android 14 or later. Repeat with Root and Shizuku, each with accessibility enabled and disabled. With a test editor open on display 0, request a launch, tap, swipe, key, text replacement and submit on the secondary display. Include a button that opens another editor. Verify no input arrives while the main IME is shown, including between clear and submit. Check that unattended reads still work. Dismiss the test keyboard and confirm the next action succeeds. Change the target while waiting and verify the old command is rejected. Repeat with emergency stop.

The accessibility case uses UiAutomation and a real EditText. It checks Chinese text, hints, appending, replacement, click count, focus, submission and password rejection. Record separate results for a Root process and a connected Shizuku service when available.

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
adb shell am instrument -w -e class "$suite.MaintenanceEditorTest" "$runner"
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
- `ChatTopEdgeTest` compares the top 10 dp and bottom 20 dp of the chat with the composer shadow off and on at the latest message and after scrolling back. It excludes the animated button from the lower sample and moves the same text to the lower edge to detect a fixed gradient. It runs on a secondary display in light, dark and simulated streaming states. On Android 13 and higher it also checks that the shadow changes pixels inside the composer for completed replies. Find crops and pixel counts under `device-acceptance/chat-top-*` and `device-acceptance/chat-bottom-*`.
- `BackdropImportAcceptanceTest` checks image import, orientation, transparency and failed replacements. On a secondary display it compares the top edge of each tab with the same full-screen backdrop, using fixed insets for floating and docked navigation. It checks the mode selector, bubble content and standalone settings scaffold. During predictive back, a blue marker on the previous page must appear only in the exposed strip. The test covers both edges, reversal, cancellation, commit, reduced motion and a narrow RTL layout with nested pages.
- Use `python3 tools/regressions.py device-plan MaintenanceStoreTest MaintenanceEditorTest` to check database migrations, the initial repair queue, source replay, cursor conflicts, plan revocation and the optional public Issue feed form. The issue records in this batch are local fixtures.
- Use `python3 tools/regressions.py device-plan --live-runtime SuperAgentDeliveryTest` for the live PRoot batch. The link test moves one page referenced from two documents, associates a local report, opens the board, reads the exported ZIP in memory and rejects export after the target advances. It leaves the Android document picker and external storage providers untested. Check that the device has cooled down before the batch.
- The same live batch runs a pinned Node test against a two-file snapshot. It rejects an untrusted project and an unbound plan, ignores dirty files, observes a real assertion failure and a repaired commit, then verifies that replacing the test stops the plan. This batch needs no model credentials. Run the [optional provider test](super-agent-testing.md#可选的真实模型验证) separately.
- `MaintenanceEditorTest` checks custom intervals, validity, repair limits and project budgets on an isolated display. Toggle each unlimited checkbox, return from the preview and verify the previous draft. Check the overnight time range, retry settings, recovery notice, independent usage alert and public Issue history. It uses local protocol replies for project identity and usage. The 300 dp layout with 1.3 font scale records `maintenance-editor.png` and `maintenance-repair.png`.
- `MaintenanceStoreTest` checks concurrent claims, revision conflicts, recovery and shared budgets in SQLite. It reopens a custom plan, verifies the pending JobScheduler time and checks that eight authorized rounds cannot admit a ninth. A separate unlimited plan must still stop at the shared project budget and after revocation.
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

Keep the device, runner, build flags, compilation mode and motion settings constant when comparing layouts. The AndroidX runner loads a second APK. Its timing can differ substantially from the standalone platform runner even with the same target APK. Use the standalone runner on both builds for performance comparisons and the AndroidX runner for UI regression tests. For the isolated ARM64 AOT variant append `-PgaliaisAot=true` to the build command above. Record whether R8 was enabled. The following optional command fully compiles **only the isolated app** for a controlled benchmark. A normal install may instead use the shipped baseline profile, a local profile, or JIT.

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

For a standalone measurement, build **only the isolated target** using the command below. Omit `-PgaliaisR8=true` to measure the unminified target with the same runner. Omit the `cmd package compile` step for a fresh-install series and record the actual dexopt status before and after sampling. Its instrumentation and catalog are compiled together. This keeps AndroidX Test from calling APIs that R8 removed or rewrote. Run the full UI suite separately on the non-minified isolated build. Do not use a standalone frame run as a functional test result.

```sh
bash gradlew :app:assembleDebug :app:verifyDebugRuntimePackage \
  -PgaliaisAbis=arm64-v8a -PgaliaisDeviceAcceptance=true -PgaliaisAot=true -PgaliaisR8=true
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


## Host plugin import

Run `python3 tools/regressions.py device-plan DesignSystemAcceptanceTest#pluginImportRequiresReviewAndRetainsDraftOnFailure` for an isolated acceptance build. The fixture rejects the first preview and checks the original text. The second preview must leave installation pending until confirmation. Select the optional command permission and confirm. The test records the submitted grants locally. It never installs a real plugin.

## Plugin marketplace and Bot drivers

Build the isolated app and test APKs with `python3 tools/regressions.py device-plan DesignSystemAcceptanceTest BotRoomAcceptanceTest`. The import and marketplace fixtures use temporary responses. Test `pluginImportDropsStaleReviewAndKeepsSignedDraft` for stale reviews and retained text, then `pluginMarketReviewsHistoryAndConfirmsAutomaticUpdates` for trust, historical versions and policy confirmation. Test `pluginDriverSelectionRequiresRebindingAfterUpdate` for driver selection, model choice and invalidation after an update.

On a dedicated test installation, check both Root and PRoot separately. Use a new local Bot template and an event flow. Confirm a local text reply, then change the driver source and check that the next round waits for explicit selection. Check the flow count with an ordinary chat. Exercise draft changes, permission confirmation, failure recovery and snapshot restore. A kernel without the required filters must reject the restricted process. Record the actual ABI, Node version, runtime mode and outcomes. Compiling the APKs alone does not exercise these steps.
