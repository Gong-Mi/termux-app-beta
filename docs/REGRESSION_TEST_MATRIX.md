# Regression test matrix

Inventory basis: the five requested module source sets (`src/test`, `src/androidTest`, and `src/androidTestVerification`) and the Python test roots (`scripts/test_*.py` and `scripts/tests/`) were enumerated from source at the census cutoff. **Test classes found: 138; test classes listed: 138.** Supplemental rows for non-test bases/entries, host probes, and CI gate scripts are not part of that class count. The source roster was generated from those directories and class declarations, not copied from the previous matrix; the census does not wait for files added after its cutoff.

Evidence labels: **JVM** means pure JVM; **Robolectric** means Android framework behavior simulated on the JVM in a class using `RobolectricTestRunner`; **Android instrumentation** runs with the Android test runner; **bare ART host probe** runs a host-side ART/JNI harness; **Python gate** is a Python test of a gate or evidence parser; **CI gate** is a workflow/source check.

## 1. Activity, service, and session lifecycle

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `TermuxActivityClientOwnershipTest` | `support_ui` / Robolectric | A stale activity's late destruction must not clear the client installed by its newer replacement. |
| `TermuxActivityStopFromNotificationTest` | `support_ui` / Robolectric | When the service requests a stop, activity start/connect callbacks finish before attaching the rest of the UI. |
| `TermuxActivitySessionReattachTest` | `support_ui` / Robolectric | Attaching an initialized session restarts the cursor blinker even when `updateSize()` emits no callback. |
| `TermuxServiceDestroyDispatchTest` | `app` / Robolectric | A plugin-result callback queued before `onDestroy()` still runs after destruction. |
| `TermuxServiceNotificationAfterDestroyTest` | `app` / Robolectric | A destroyed service does not refresh its notification while result dispatch remains independently deliverable. |
| `TermuxServiceWakeLockReleaseTest` | `app` / Robolectric | Destroying the service with an unheld wake lock completes normally and clears the wake-lock field. |
| `RunCommandServiceStopSelfTest` | `app` / Robolectric | The invalid-action path stops the service itself rather than leaving it running. |
| `TermuxSessionResultAfterActivityDetachTest` | `app` / Robolectric | A detached activity does not prevent the service client from delivering a plugin result exactly once. |
| `HelpActivityWebViewReleaseTest` | `support_ui` / Robolectric | `HelpActivity.onDestroy()` releases the WebView reference. |
| `SettingsActivityPreferenceVisibilityTest` | `support_ui` / Robolectric | Preference visibility set from a background thread is applied on the main looper, and a detached fragment leaves it unchanged. |
| `TermuxTerminalViewClientStopTest` | `support_ui` / Robolectric | A delayed keyboard request is skipped after stop but still runs when the activity is not stopped. |
| `TerminalSessionExitCoordinatorTest` | `terminal-emulator` / JVM | Process exit, reader completion, pending output, timeout, and duplicate callbacks obey the asserted single-finish ordering. |
| `SessionAttachFramePublishTest` | `terminal-emulator` / JVM | Attaching a sink to an initialized session publishes the current screen without requiring new PTY output. |
| `SessionClientHandoffIntegrationTest` | `terminal-emulator` / JVM | A retained callback endpoint uses the client installed by the real session setter across repeated handoffs. |
| `SessionFailureStatusTest` | `terminal-emulator` / JVM | A logical parser failure does not overwrite the child's observed exit status or invent one before process start. |
| `TerminalSessionDetachedRouteTest` | `terminal-emulator` / JVM | Detach and reattach prevent an old or in-flight route from repopulating the current snapshot cache. |
| `TerminalSessionClientMainThreadWrapperTest` | `terminal-emulator` / JVM | The injected dispatcher preserves callback routing and ordering without a real Android `Handler` or `Looper`. |
| `TerminalSessionNoProcessOrderedInputTest` | `terminal-emulator` / JVM | A process-less session rejects writes and pastes synchronously, while a zero-length write remains a no-op. |
| `UpdateSizeAfterExitTest` | `terminal-emulator` / JVM | `updateSize()` after process exit does not access the closed PTY descriptor. |
| `TermuxSessionFailureResultTest` | `termux-shared` / JVM | A parser error remains an internal failure rather than a forged child exit code, and healthy or unknown exits stay unchanged. |
| `ParserFailureCleanupTest` | `terminal-emulator` / JVM | Parser, sink, and logging failures close resources and record failure before one finish without disguising VM errors as recovery. |

## 2. Input queues, ordering, cancellation, and cleanup

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `ByteQueueTest` | `terminal-emulator` / JVM | Complete writes, wraparound, close semantics, non-blocking reads, and producer wakeups preserve queued bytes. |
| `ByteQueueCloseAllWaitersTest` | `terminal-emulator` / JVM | Closing or freeing queue capacity wakes all blocked producers and consumers as asserted. |
| `ClipboardWriteQueueTest` | `terminal-emulator` / JVM | Clipboard writes run on one worker in submission order; a throwing write does not wedge later work and null submissions are ignored. |
| `PtyStreamGateTest` | `terminal-emulator` / JVM | Reader and writer use separate monitors, close is published before waiting, and the descriptor pair is detached once and can be reopened. |
| `TerminalInputQueueDrainTest` | `terminal-emulator` / JVM | Drains respect the byte budget and repeated drains preserve all input bytes in order. |
| `TerminalOutboundQueueTest` | `terminal-emulator` / JVM | The bounded output queue copies ownership, admits or rejects whole chunks, reads FIFO across chunk boundaries, and honors close semantics. |
| `TerminalParserWorkerOrderedInputTest` | `terminal-emulator` / JVM | Key, paste, and mouse input admission remains bounded and preserves exact transport-byte order without partial acceptance. |
| `TerminalParserWorkerPasteOrderedInputTest` | `terminal-emulator` / JVM | Bracketed and unbracketed pastes each reach the transport as one atomic write. |
| `TerminalParserWorkerTest` | `terminal-emulator` / JVM | Worker command scheduling, append budgets, route replacement, and coalesced viewport requests satisfy their assertions. |
| `TerminalTextChangeCoalescerTest` | `terminal-emulator` / JVM | Pending text notifications coalesce to one post, later work can post again, and a failed post releases the pending slot. |
| `AsyncMigrationContractTest` | `terminal-emulator` / JVM | Scroll counters apply once across clear/output orderings, completion banners reach busy or idle consumers, and cursor enablement follows model state. |
| `DetachedSinkCaptureTest` | `terminal-emulator` / JVM | A sink that refuses capture does not force a snapshot, and the worker republishes after reattachment or frame consumption. |

## 3. Terminal parsing, screen state, Unicode, and style

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `ApcTest` | `terminal-emulator` / JVM | Kitty-graphics and non-printable APC payloads are consumed without appearing in the asserted screen contents. |
| `ControlSequenceIntroducerTest` | `terminal-emulator` / JVM | CSI commands and parameter forms produce the asserted terminal responses, screen changes, and style effects. |
| `CursorAndScreenTest` | `terminal-emulator` / JVM | Cursor movement, deletion/insertion, reports, and wrapping leave the asserted cursor and screen contents. |
| `DecSetTest` | `terminal-emulator` / JVM | DECSET/DECRST controls cursor visibility, bracketed paste, and wraparound mode as asserted. |
| `DeviceControlStringTest` | `terminal-emulator` / JVM | DCS input produces the asserted device-control responses, including the long-string case. |
| `HistoryTest` | `terminal-emulator` / JVM | Transcript history remains correct with and without a scroll region. |
| `KeyHandlerTest` | `terminal-emulator` / JVM | Terminal capability strings and key-code translations match the asserted mappings. |
| `OperatingSystemControlTest` | `terminal-emulator` / JVM | OSC title, title-stack, color, clipboard, and reset sequences preserve the asserted state and responses. |
| `PasteNullTest` | `terminal-emulator` / JVM | A null paste request is ignored instead of failing the parser worker or terminal session. |
| `RectangularAreasTest` | `terminal-emulator` / JVM | Rectangular fill, erase, copy, and attribute operations produce the asserted cell contents and styles. |
| `ResizeTest` | `terminal-emulator` / JVM | Resizing preserves the asserted cursor, history, wrapping, alternate-buffer, wide-character, and combining-character behavior. |
| `RowCopyIntervalStyleTest` | `terminal-emulator` / JVM | `copyInterval` snapshots source styles so overlapping copies do not smear styles into the destination. |
| `RowSupplementaryCombiningTest` | `terminal-emulator` / JVM | A one-column row stores supplementary-plane zero-width code points without overrunning its backing array and retains BMP combining behavior. |
| `ScreenBufferTest` | `terminal-emulator` / JVM | Screen basics, block updates, selection text, and word lookup produce the asserted rows and text. |
| `ScrollRegionTest` | `terminal-emulator` / JVM | Vertical and horizontal scroll margins, origin mode, index operations, and region resets follow the asserted VT behavior. |
| `SgrTruecolorFastPathTest` | `terminal-emulator` / JVM | The optimized RGB SGR forms match general-path semantics, while non-matching forms retain fallback behavior. |
| `TerminalRowTest` | `terminal-emulator` / JVM | Row storage and column mapping satisfy the asserted ASCII, Unicode, wide-cell, surrogate, overwrite, and normalization cases. |
| `TerminalTest` | `terminal-emulator` / JVM | General terminal input sequences produce the asserted cursor, screen, mouse, reset, color, and response behavior. |
| `TextStyleTest` | `terminal-emulator` / JVM | Encoded style values preserve the asserted single, 24-bit, combined, strike-through, and protected attributes. |
| `UnicodeInputTest` | `terminal-emulator` / JVM | UTF-8 decoding and terminal cells preserve the asserted malformed, combining, wide, deletion, and wrapping cases. |
| `WcWidthTest` | `terminal-emulator` / JVM | Character widths match the asserted ASCII, wide, combining, emoji, and interval-table cases. |
| `ScreenActiveRowsUninitializedTest` | `terminal-emulator` / JVM | Reading active rows before initialization returns the safe default, while initialized reads use the actual buffer. |
| `TranscriptTextUninitializedTest` | `terminal-emulator` / JVM | An uninitialized emulator returns null transcript text rather than throwing while entering the monitor. |

## 4. Snapshot reuse, dirty-row tracking, and rendering

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `DirtyRowJournalTest` | `terminal-emulator` / JVM | Each tested row mutation records exactly the dirty rows and mutation batches without exposing the journal's internal snapshot. |
| `TerminalAppendStepMetricsTest` | `terminal-emulator` / JVM | Append-step metric deltas drain and reset, while independent steps accumulate separately. |
| `TerminalFeedDirtyJournalTest` | `terminal-emulator` / JVM | Parser input, SGR, erase, append, and resize paths update the dirty-row journal and revision as asserted. |
| `TerminalParserMetricsTest` | `terminal-emulator` / JVM | Parser phase timings and append-step counts accumulate independently, and negative phase times are ignored. |
| `TerminalRenderRowLazyColumnStartsTest` | `terminal-emulator` / JVM | Lazy `columnStarts` agree with row column boundaries for ASCII, wide, and combining text. |
| `TerminalRowScanEquivalenceTest` | `terminal-emulator` / JVM | Cached row scans match the original from-scratch scans after randomized writes, clears, and interval copies. |
| `TerminalScreenSnapshotReuseContractTest` | `terminal-emulator` / JVM | For the listed 80×24 scenarios, snapshot rows match a fresh copy and expected reuse counts, and later buffer mutation leaves captured snapshots unchanged. |
| `TerminalScreenSnapshotViewportTest` | `terminal-emulator` / JVM | A snapshot reports only its owned external rows, and a changed viewport is not treated as covered by an older snapshot. |
| `RenderFrameMetricsTest` | `terminal-view` / JVM | Published, acknowledged, dropped, redrawn, and coalesced frame counters satisfy the asserted accounting invariants. |
| `TerminalFrameInvalidationGateTest` | `terminal-view` / JVM | Repeated invalidation requests share one pending callback, requests during a callback queue a follow-up, and rejected posts reopen the gate. |
| `TerminalRenderFrameTest` | `terminal-view` / JVM | Frames preserve immutable rows, styles, cursor/selection reasons, row identity sharing, and full-redraw conditions. |
| `TerminalRenderMailboxTest` | `terminal-view` / JVM | The latest-value mailbox publishes atomically and accounts for replaced frames and skipped revisions. |
| `TerminalRenderSessionGateTest` | `terminal-view` / JVM | Advancing the session generation invalidates callbacks authorized by an earlier generation. |
| `TerminalRenderStepMetricsTest` | `terminal-view` / JVM | Render-step metric deltas drain/reset and all counters accumulate independently. |
| `TerminalRendererPixelLoopCostTest` | `terminal-view` / JVM | Renderer drawing assertions preserve rect coalescing, paint caching, ASCII width fast paths, and skipped undecorated spaces. |
| `TerminalRowSkipPolicyTest` | `terminal-view` / JVM | Only clean rows outside cursor and selection obligations are skipped under the tested retained-canvas policy. |
| `TerminalViewScreenUpdateInvalidationTest` | `terminal-view` / Robolectric | A drawn current frame avoids redundant invalidation, but pending frames or viewport movement still invalidate. |
| `TerminalViewTextSizeInvalidationTest` | `terminal-view` / Robolectric | Changing text size invalidates the view because previously rendered cell pixels are stale. |

## 5. Selection, clipboard targeting, and input-view lifecycle

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `ClipboardPasteTargetTest` | `support_ui` / JVM | An explicit requested session wins, and a null request falls back to the current session. |
| `ExtraKeysViewDetachTest` | `support_ui` / Robolectric | Detaching an extra-keys view is safe without a popup and closes/clears an open popup. |
| `SoftKeyboardTogglePolicyTest` | `support_ui` / JVM | Show/hide and enable/disable modes choose the asserted branch from actual keyboard visibility. |
| `RootViewBottomMarginPolicyTest` | `support_ui` / JVM | Window/view geometry and current margin resolve to the asserted margin, including shrink, close, and fixed-point cases. |
| `MarginAdjustmentPreferenceGateTest` | `support_ui` / JVM | Bottom-margin updates are absent when the preference is disabled and still occur when it is enabled. |
| `TerminalSelectionCoordinatesTest` | `terminal-view` / JVM | Pixel-to-row mapping uses the renderer baseline and preserves the transcript viewport offset. |
| `TerminalSelectionRangeTest` | `terminal-view` / JVM | The selector's `[y1,y2,x1,x2]` protocol maps to frame `[x1,y1,x2,y2]` and preserves unset selection. |
| `TerminalSelectionRenderedViewportTest` | `terminal-view` / JVM | Selection anchors and handles use the rendered viewport when available and clamp drags to the captured window. |
| `TerminalViewCursorBlinkerDetachTest` | `terminal-view` / Robolectric | A cursor-blinker runnable does not enqueue itself again after stop. |
| `TerminalViewCursorBlinkerLateSessionTest` | `terminal-view` / Robolectric | A session attached after the view resumes a blinker suspended while no session was available. |
| `TerminalViewCursorBlinkerReattachTest` | `terminal-view` / Robolectric | Detach records suspension only when a blinker existed, and attach preserves that suspension until a session is ready. |
| `TerminalViewCursorBlinkerReattachWithSessionTest` | `terminal-view` / Robolectric | Detach followed by attach with a ready session clears suspension and creates a live blinker runnable. |
| `TerminalViewMiddleClickEmptyClipTest` | `terminal-view` / Robolectric | A non-null primary clip with zero items is consumed without throwing or writing pasted bytes to the terminal. |
| `TextSelectionCopyFallbackTest` | `terminal-view` / JVM | Copying selections outside the current frame falls back to session data, joins wrapped rows, and does not require a frame. |
| `TextSelectionLifecycleHideTest` | `terminal-view` / JVM | Selection-controller lifecycle transitions hide the handles without requiring Android popup windows. |

## 6. Files, permissions, package identity, and shell boundaries

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `ClipboardAndStorageInstrumentedTest` | `app` / Android instrumentation | Clipboard copy, storage capability selection, manifest capabilities, and modern MediaStore round trips meet the Android API assertions. |
| `VerificationBuildTypeInstrumentedTest` | `app` / Android instrumentation | The release-derived verification variant is non-debuggable and retains the `com.termux` package identity. |
| `FileReceiverActivitySaveTest` | `app` / Robolectric | Dismissing the dialog does not close the input stream while the save worker is still reading. |
| `FileReceiverActivityTest` | `app` / Robolectric | Shared-text URL recognition and filename traversal stripping match the asserted inputs. |
| `TermuxDocumentsProviderUnreadableDirTest` | `app` / Robolectric | An unreadable directory returns an empty child listing rather than throwing from the cursor query. |
| `TermuxActivityTest` | `app` / JVM | URL extraction returns the expected values for its test input. |
| `TermuxConstantsTest` | `app` / Robolectric | The prefix-ignored path constants are initialized to the asserted values. |
| `StoragePermissionCapabilityTest` | `termux-shared` / JVM | Legacy and manage-external-storage capabilities have their separately asserted applicability boundaries. |
| `StoragePermissionCapabilitiesResolveTest` | `termux-shared` / JVM | Platform version and preference resolve to one consistent capability result, including no-applicable-capability. |
| `TermuxDataPathUtilsTest` | `termux-shared` / JVM | UID-to-user mapping selects the asserted legacy or user-scoped Termux data path. |
| `CrashHandlerDefaultUEHTest` | `termux-shared` / Robolectric | A pre-log callback failure still delegates to the default handler, while the normal callback and file-logging path completes. |
| `StreamGobblerInterruptTest` | `termux-shared` / JVM | Interrupts during suspended waits restore the interrupt flag and follow the asserted continue/return behavior. |
| `ExampleInstrumentedTest` | `termux-shared` / Android instrumentation | The Android instrumentation context targets the expected application package. |
| `AppShellStdinAndKillTest` | `termux-shared` / Robolectric | Unused child stdin is closed before waiting, and `killIfExecuting` kills only a command that was executing before failure state was set. |
| `AmSocketServerWriteFailureTest` | `termux-shared` / Robolectric | A failed error-response socket write does not fall through to a success response and is reported once. |
| `LocalClientSocketInputCloseTest` | `termux-shared` / Robolectric | Closing a client socket's request stream leaves the shared duplex socket open so the response can still be written. |

## 7. Performance benchmark

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `PerfBenchmarkTest` | `terminal-emulator` / JVM | Runs the nine named terminal hot-path benchmarks and records JUnit timings; the class does not assert output content. |

## 8. Python test suites for CI and artifact evidence

| Test class | Module / evidence layer | Protected contract |
|---|---|---|
| `PerfBudgetGateTest` | `scripts/test_ci_gates.py` / Python gate | All nine tracked benchmark records parse, every missing tracked method fails with `PERF-MISSING`, four measured budgets still fail when exceeded, and the other five are INFO-only. |
| `PerfTimingExtractTest` | `scripts/test_ci_gates.py` / Python gate | The extractor emits every tracked benchmark outside the slowest-N window and refuses missing tracked JUnit records or zero tests. |
| `VerifyTestsGuardTest` | `scripts/test_ci_gates.py` / Python gate | The CI module roster matches required unit-test modules, and empty suites or report failures make the guard fail. |
| `SerialContractNegativeControlTest` | `scripts/test_beta_emulator_certify.py` / Python gate | Missing, whitespace, or flag-shaped serials are rejected as usage errors. |
| `TargetIdentityNegativeControlTest` | `scripts/test_beta_emulator_certify.py` / Python gate | Physical, unsupported, unbooted, offline, or unparseable targets fail/refuse before device mutation. |
| `InputArtifactNegativeControlTest` | `scripts/test_beta_emulator_certify.py` / Python gate | Missing local APK or ART gate input fails before any device command is issued. |
| `InstrumentationParserNegativeControlTest` | `scripts/test_beta_emulator_certify.py` / Python gate | Failed, empty, truncated, crashed, or wrong-count instrumentation streams are rejected while exact-count good streams pass. |
| `PipelineNegativeControlTest` | `scripts/test_beta_emulator_certify.py` / Python gate | Install, hash, compile, ART-gate, launch, or instrumentation failure blocks later stages and fails the certification run. |
| `PositiveControlTest` | `scripts/test_beta_emulator_certify.py` / Python gate | Simulated API 32/36 success records ordered gates, explicit serial/argv wiring, and the expected certification artifacts. |
| `HelperRegressionTest` | `scripts/test_beta_emulator_certify.py` / Python gate | Property, target, package-path, hash, subprocess, and expectation helpers retain their asserted parsing boundaries. |
| `MainSmokeTest` | `scripts/test_beta_emulator_certify.py` / Python gate | The public `main()` refuses a simulated non-emulator without mutation and writes a failed report. |
| `TestInputValidation` | `scripts/test_beta_ci_gate.py` / Python gate | Repository, SHA, expectations, and exact input spelling are validated before API requests. |
| `TestNonPassCases` | `scripts/test_beta_ci_gate.py` / Python gate | Missing, stale-head, pending, failed, skipped, cancelled, or misplaced workflow/job evidence cannot pass. |
| `TestPassCases` | `scripts/test_beta_ci_gate.py` / Python gate | Exact-head successes, latest reruns, pagination, read-only API requests, and deterministic reports satisfy the positive controls. |
| `TestFailClosed` | `scripts/test_beta_ci_gate.py` / Python gate | API errors, malformed JSON, unknown statuses, partial failures, and unreadable fixtures never become green. |
| `TestHelpers` | `scripts/test_beta_ci_gate.py` / Python gate | Workflow-path matching and the closed status-to-verdict mapping produce the asserted classifications. |
| `DriverIntegrityTest` | `scripts/test_beta_certification_integrity.py` / Python gate | Nonzero reads, invalid ART reports, failed launches, malformed serials, zero expectations, and expired deadlines block instrumentation or device traffic. |
| `ArtifactIntegrityTest` | `scripts/test_beta_certification_integrity.py` / Python gate | V3 certificate digests parse, while a DEX string reference without a class definition is not treated as class fusion. |
| `CIIntegrityTest` | `scripts/test_beta_certification_integrity.py` / Python gate | A running workflow and a failed unlisted workflow cannot be masked by an expected successful job. |
| `HeadParsingTest` | `scripts/test_beta_artifact_gate.py` / Python gate | Git-head input accepts only one valid 40-hex SHA and rejects malformed or extra tokens. |
| `CertParsingTest` | `scripts/test_beta_artifact_gate.py` / Python gate | Certificate digest normalization does not repair malformed values and reports malformed signer lines. |
| `BadgingParsingTest` | `scripts/test_beta_artifact_gate.py` / Python gate | Package/version/ABI/debuggable fields are extracted and missing or debug markers are classified. |
| `DexParsingTest` | `scripts/test_beta_artifact_gate.py` / Python gate | DEX structure, checksum, bounds, and exact string-table lookup are validated against malformed fixtures. |
| `GateDecisionTest` | `scripts/test_beta_artifact_gate.py` / Python gate | Synthetic artifact identity, signer, package, DEX, and tool failures reach their named gate decisions. |
| `CliIntegrationTest` | `scripts/test_beta_artifact_gate.py` / Python gate | Real subprocess execution with executable tool stubs preserves CLI exit codes and JSON reports for pass, failure, and input errors. |
| `NegativeControlTests` | `scripts/test_beta_art_gate.py` / Python gate | Invalid CLI inputs and unavailable transport arguments fail closed with non-passing reports. |
| `GateFailureTests` | `scripts/test_beta_art_gate.py` / Python gate | Wrong hash/filter, split ambiguity, missing evidence, and disagreeing ART sources are rejected or marked incomplete. |
| `PositiveControlTests` | `scripts/test_beta_art_gate.py` / Python gate | Synthetic speed/everything controls pass and real captured parser text is parsed without claiming a device pass. |
| `InvariantTests` | `scripts/test_beta_art_gate.py` / Python gate | Device command allowlists, serial pinning, and transport boundaries reject mutating commands and local-shell fallback. |
| `ReportContractTests` | `scripts/test_beta_art_gate.py` / Python gate | Reports preserve schema, raw command evidence, scope disclaimers, and parser results for captured text. |
| `GfxInfoParserContractTest` | `scripts/test_parsers.py` / Python gate | Valid frame statistics parse to the asserted counts/ratio, while empty and zero-frame input raise `ValueError`. |
| `PtyOwnershipGuardTest` | `scripts/tests/test_verify_pty_fd_ownership.py` / Python gate | The source guard accepts safe captured-FD cleanup and rejects mutations to PTY ownership, close ordering, monitor, and wait contracts. |

## 9. Host probes and CI gate scripts (supplemental, not test classes)

| Probe or gate | Module / evidence layer | Protected contract |
|---|---|---|
| `terminal-emulator/jni-behavior` | `terminal-emulator` / bare ART host probe | The real native library and JNI harness exercise PTY creation, window size, I/O, child status, exec failure, and descriptor-leak checks under `app_process`. |
| `terminal-emulator/jni-fault-injection` | `terminal-emulator` / host C fixture with stub JNI (no Gradle) | Injected `grantpt`, `unlockpt`, `ptsname_r`, and `fork` failures in the extracted `create_subprocess` must close the ptm descriptor; the pre-fix source leaks it and the fixed source does not. |
| `terminal-emulator/session-art-behavior` | `terminal-emulator` / bare ART host probe | A real `TerminalSession`, parser worker and emulator over a real PTY to `/system/bin/sh` (no bootstrap): screen text and wide-character positions, SGR styles, cursor movement, exit status, resize after exit, and the ptmx descriptor baseline. |
| `terminal-view/row-cache-art-behavior` | `terminal-view` / bare ART host probe | With real `RenderNode` objects, the row display-list cache re-records the full frame only on geometry, palette, reverse-video or cursor-style changes, re-records only the cursor or selection rows otherwise, reuses untouched rows, and shifts the per-index cache on viewport scrolls. |
| `terminal-view/renderer-art-perf` | `terminal-view` / bare ART host probe | CPU-side `TerminalRenderer.render()` recording time and step counters across ASCII, block, block-cursor, non-BMP, wide/combining, blank, mixed-style and selection/cursor workloads with real `RenderNode`/`RecordingCanvas`; no GPU/presentation claim. |
| `termux-shared/local-socket-behavior` | `termux-shared` / bare ART host probe | Device-side C and ART probes check local-socket accept wakeup, JNI shutdown behavior, and the Java/native path boundary. |
| `termux-shared/am-socket-art-behavior` | `termux-shared` / bare ART host probe | The real local-socket server answers an `am` request over an abstract socket, keeps serving after a client that disconnects early, and returns its socket descriptors to the baseline. |
| `tools/local-art-perf` | `tools/local-art-perf` / bare ART host probe | Direct append, worker/mailbox consumption, and snapshot-cache capture are measured and checked against identity-bound ART receipts. |
| `.github/workflows/verify_tests.py` | `.github/workflows` / CI gate | Required modules must have nonzero JUnit test counts and any reported failures/errors fail the job. |
| `.github/workflows/perf_check_thresholds.py` | `.github/workflows` / CI gate | All nine tracked benchmarks must be present and under budgets measured in perf run 48728950235; a missing record or an over-budget time fails the job. |
| `.github/workflows/perf_extract_timing.py` | `.github/workflows` / CI gate | JUnit XML timings include every tracked benchmark and extraction fails on zero tests or a missing tracked record. |
| `scripts/verify_pty_fd_ownership.py` | `scripts` / CI gate | Source assertions pin PTY descriptor ownership, nonblocking I/O, close ordering, child-exit observation, and native PID reservation. |
| `scripts/verify_manifest_compat.py` | `scripts` / CI gate | Manifest permissions retain API-level bounds and the launcher activity remains in the `support_ui` dynamic feature only. |

## 10. Non-test bases and entry classes (supplemental)

| Class | Module / evidence layer | Role |
|---|---|---|
| `TerminalTestCase` | `terminal-emulator` / JVM test base (not a test) | Shared emulator setup and assertions check row uniqueness, Unicode width, alternate-buffer geometry, screen lines, cursor, styles, and responses. |
| `PerfProfileMain` | `terminal-emulator` / JVM profiling entry (not a test) | Runs repeated CJK append payloads for JFR sampling and prints loop/byte/throughput totals. |
| `TermuxActivityFixtures` | `support_ui` / Robolectric test helper (not a test) | Installs test-only activity/service fields and lifecycle plumbing without running the full `onCreate()` path. |
| `GateCase` | `scripts/test_beta_ci_gate.py` / Python gate fixture base (not a test) | Builds temporary synthetic API routes, invokes the gate, and reads the resulting report. |
| `GateTestCase` | `scripts/test_beta_artifact_gate.py` / Python gate fixture base (not a test) | Builds synthetic APK/DEX inputs and provides fake-runner and report helpers for artifact-gate tests. |

## Evidence ladder

```text
JVM
  → deterministic parser, state, policy, queue, and snapshot assertions

Robolectric
  → Android framework simulation on the JVM; not physical or emulator lifecycle evidence

Android instrumentation
  → Android API, package, permission, MediaStore, and in-process runtime assertions

bare ART host probe
  → ART/JNI/native behavior for the harnessed boundary; not installed-app lifecycle evidence

SwiftShader/render smoke
  → packaged APK and emulator Canvas/render-frame evidence

Pandora/Xiaomi physical device
  → OEM ActionMode, SystemUI/Gboard, layout, input, and real-device behavior

CI gate (orthogonal structural evidence)
  → source, roster, timing-file, and report-contract enforcement; not runtime equivalence
```

A regression report must name the highest layer actually exercised for the specific claim; passing a lower or orthogonal layer does not upgrade it to the next one.
