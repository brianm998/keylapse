# Why keylapse landing batches went red with no member at fault

Task #5048. Read on 2027-01-01. Window of the ticket: 2026-12-30 22:00 to 2027-01-01 19:00, 91 batches, 28 red.
Labels follow AGENTS.md: [TESTED] is a line read in a log or record, [UNTESTED] is a reading nobody has checked by a run.
Machines: the GitHub legs ran Gradle 9.4.0, JDK 21 (Temurin) on `ubuntu-24.04` and `windows-2022`; the `gradle` suite ran on the owner's Mac.

## Answer in one paragraph

Most reds are flaky tests in the `app` module, not faults of a member. 18 of the 27 named batches went red on a test that passes on
a rerun; the failing test changes from run to run, and the same nine test classes come back. What turns a flaky test into a
red batch is MASON's reading of the run: a run where one leg failed and the other was cancelled is reported as "CI could not verify it",
and a run whose log names the failing tests is reported as "a build failure that names no test". The rest: three batches
where a local JVM was killed with SIGTERM, three where a member's change was really at fault, two where a test wrote
`app/test` into the checkout (already fixed on `develop`), one deadlock that was already on `develop`.

The ticket names 27 batches, not 28; the 28th red batch is not named, so this report has 27 rows.

## Table: one row per batch

Class: **F** flaky test, **H** the local host killed the test JVM (runner fault, local), **M** a member's own defect, **B** red on the base,
**W** tests that write into the checkout. "Log" says where the first failing line was read: `ci` = GitHub job log fetched with `fetch_ci`,
`local` = the `gradle` suite log under `t/batches/<id>/`.

| Batch | Ticket wording | Red job or suite | First failing test or error line | Class | Log |
|---|---|---|---|---|---|
| 2791 | gradle red once | gradle | no test failed; log ends in `> Task :cli:test` with signal=15 (killed); rerun green | H | local |
| 2804 | cause not found | gradle, both halves | both halves end in `> Task :cli:test`, signal=15, no failed test | H | local |
| 2825 | gradle red once | gradle | `Execution failed for task ':cli:test'. Process 'Gradle Test Executor 35' finished with non-zero exit value 143` (SIGTERM) | H | local |
| 2896 | deadlock | gradle | `SessionTest > choosingAnotherEngineLocksTheOpenProjectToIt() FAILED` (`SessionTest.kt:313`), then the test JVM hangs until killed; owner's note: `AppState.selectFrame` against `reviewTick`, code already on `develop` | B | local |
| 3092 | cause not found | gradle | `ExportTest.kt:708:104 Argument type mismatch: actual type is 'Int', but 'Smoothing' was expected` (`:app:compileTestKotlin`) | M | local |
| 3094 | gradle red once | gradle | same compile error, also in `SequenceStepsTest.kt:27` and `CurvesTest.kt:88,89`; rerun green | M | local |
| 3107 | Linux red once | test (Linux) | `SessionTest > anEntryWithoutASummaryShowsOnlyItsNameAndNothingIsWrittenToTheSource() FAILED`, `SessionTest.kt:464` | F | ci |
| 3110 | `?? app/test` | gradle | `ExportTest > defaultNamesHold... FAILED`: `Timed out waiting for the names follow the switch to Adobe`; then `?? app/test` in the worktree | W | local |
| 3111 | Linux red once | test (Linux) | same `SessionTest` test, `SessionTest.kt:468` | F | ci |
| 3120 | build failure, no test | test (Linux), run 1 | `ExportTest > defaultNamesHold... FAILED`, `java.lang.IllegalStateException at ExportTest.kt:77`; run 2 cancelled | F | ci |
| 3123 | Windows red once | test (Windows) | `DragFreezeTest > withoutAProxyTheDragStillPausesAndHandsOverTheFinalValueOnce(Path) FAILED`, `java.io.IOException at ForEachOps.java:184` | F | ci |
| 3124 | cause not found | test (Windows) | five `PrivateFilesTest` tests: `java.nio.file.InvalidPathException at PlatformTest.kt:329` (a test path with double quotes); Linux leg green | M | ci |
| 3128 | cancelled | test (Linux), run 1 | `SequencePreviewsTest > withBoostOnTheNormalQueue... FAILED`, `SequencePreviewsTest.kt:276`; local gradle: `undoingAnEnginesKeyframes...`, `timed out waiting for the other engine is rendering in the background`; run 2 cancelled | F | ci, local |
| 3133 | gradle red once | gradle | `SliderLadderEngineTest > aLadderIsNeverUsedFor... FAILED`: `java.io.IOException: Failed to delete temp directory ... could not be deleted: <root>, cache` | F | local |
| 3134 | cause not found | gradle | same test, same `Failed to delete temp directory` | F | local |
| 3137 | `?? app/test` | gradle | no test red (exit 0); `?? app/test` after verification | W | local |
| 3138 | Linux red once | test (Linux) | `CurvesTest > draggingAMarkerMovesTheKeyframeInOneUndoStep... FAILED`, `ArrayIndexOutOfBoundsException at CurvesTest.kt:282` | F | ci |
| 3140 | Windows red once | test (Windows) | `SliderLadderEngineTest > aLadderIsNeverUsedFor... FAILED`, `java.io.IOException at ForEachOps.java:184`; local gradle: `ThumbnailTest.fittedGrid... expected: <[2, 5, 9, 14, 20]> but was: <[2, 5, 9, 14]>` | F | ci, local |
| 3143 | cancelled | test (Linux), run 1 | five tests failed: `ExportTest.defaultNames...` (`ExportTest.kt:77`), two `SequencePreviewsTest`, `ThumbnailTest.noKeyframes...`, `PlaybackBarTest.selectorStays...`; run 2 cancelled | F | ci |
| 3146 | cause not found | gradle | `SliderLadderEngineTest > aDragInsideAReadyLadder... FAILED`, `java.io.IOException` (temp directory) | F | local |
| 3153 | Linux red once | test (Linux) | `SequencePreviewsTest > withBoostOnTheNormalQueue... FAILED` (`:276`) and `DragFreezeTest > dragRenders... FAILED` (`TimeoutCancellationException`) | F | ci |
| 3154 | cause not found | test (Linux), run 1 | `SequencePreviewsTest > withBoostOnTheNormalQueue...`, `DragFreezeTest > withoutAProxy...` (timeout), `AppStateTest > a frame added by matching...` (`UncaughtExceptionsBeforeTest`); run 2 green; local gradle green | F | ci |
| 3156 | build failure, no test | test (Linux), runs 1 and 2 | run 1: `ThumbnailTest.noKeyframes...` and `CurvesTest.dragging...` (`CurvesTest.kt:282`); run 2: `SequencePreviewsTest.withBoost...` and `ThumbnailTest.noKeyframes...` | F | ci |
| 3157 | Linux red once | test (Linux) | `ExportTest.defaultNames... FAILED` (`ExportTest.kt:77`) and `DragFreezeTest.dragRenders...` (`DragFreezeTest.kt:78`) | F | ci |
| 3160 | build failure, no test | test (Linux), runs 1 and 2 | run 1: `CurvesTest.dragging...` (`CurvesTest.kt:282`); run 2: `SequencePreviewsTest.withBoost...` (`:276`); local gradle: `DragFreezeTest.dragRenders...`, `expected: <4> but was: <7>` | F | ci, local |
| 3164 | Linux red once | test (Linux) | `SequencePreviewsTest.anEngineAtAnotherVersion...` (`:76`), `ThumbnailTest.noKeyframes...`, `PlaybackBarTest.selectorStays...` | F | ci |
| 3166 | Linux red once | test (Linux) | `ExportTest.defaultNames... FAILED` (`ExportTest.kt:77`); the batch was later yielded (owner forced a member), its `fold-5` gradle run ended in signal=15 | F | ci |

Count by class (27 batches): F 18, H 3, M 3, W 2, B 1. No batch is a runner or GitHub fault on GitHub's side. [TESTED]

## Batches that landed and batches that did not

12 of the 27 landed after the rerun (2791, 2825, 3094, 3107, 3111, 3123, 3133, 3138, 3140, 3153, 3157, 3164): the `rerun-failed` step of
`[on_red]` did its job and each cost one more CI cycle of about 5 to 8 minutes per leg. The other 15 did not land: 2804, 2896, 3092, 3110,
3120, 3124, 3128, 3134, 3137, 3143, 3146, 3154, 3156, 3160, 3166. Of those: F 9 (3120, 3128, 3134, 3143, 3146, 3154, 3156, 3160, 3166), M 2 (3092, 3124), W 2 (3110, 3137), H 1 (2804), B 1 (2896).
The flaky tests failed twice in a row, or MASON could not name a cause.

## The red-once batches: which tests failed the first time

"Red once and green on a rerun" is 13 batches in the ticket: 3107, 3111, 3138, 3153, 3157, 3164, 3166 (Linux), 3123, 3140 (Windows),
2791, 2825, 3094, 3133 (gradle). Counted per batch (a test that failed in two runs of one batch counts once). 2791 and 2825 (killed JVM) and 3094
(compile error) have no failing test.

| Count | Test | Batches |
|---|---|---|
| 2 | `SessionTest.anEntryWithoutASummaryShowsOnlyItsNameAndNothingIsWrittenToTheSource` | 3107, 3111 |
| 2 | `ExportTest.defaultNamesHoldTheEngineIdAndFollowAChangeOfEngineUntilEdited` | 3157, 3166 |
| 2 | `DragFreezeTest.dragRendersTheCurrentFrameFromTheProxyAndNothingElseUntilRelease` | 3153, 3157 |
| 2 | `SliderLadderEngineTest.aLadderIsNeverUsedForAnotherFrameBoostStateOrOtherValues` | 3133, 3140 |
| 1 | seven more, each once: `DragFreezeTest.withoutAProxy...`, `CurvesTest.draggingAMarker...`, `SequencePreviewsTest.withBoostOnTheNormalQueue...`, `SequencePreviewsTest.anEngineAtAnotherVersion...`, `ThumbnailTest.noKeyframes...`, `ThumbnailTest.fittedGrid...`, `PlaybackBarTest.selectorStays...` | |

Only four tests appear twice; the fifth place is a seven-way tie at one, so the honest "five most frequent" of this set is the four above plus
any of the seven. Taking all 18 flaky batches (the same tests keep coming back) gives a clearer top five, by the number of batches a test failed in:

| Count | Test | Batches |
|---|---|---|
| 5 | `SequencePreviewsTest.withBoostOnTheNormalQueueRendersEveryFrameOnlyWhileASequencePreviewWaits` | 3128, 3153, 3154, 3156, 3160 |
| 4 | `ExportTest.defaultNamesHoldTheEngineIdAndFollowAChangeOfEngineUntilEdited` | 3120, 3143, 3157, 3166 |
| 3 | `CurvesTest.draggingAMarkerMovesTheKeyframeInOneUndoStepAndEscapeOrOccupiedChangeNothing` | 3138, 3156, 3160 |
| 3 | `DragFreezeTest.dragRendersTheCurrentFrameFromTheProxyAndNothingElseUntilRelease` | 3153, 3157, 3160 |
| 3 | `SliderLadderEngineTest.aLadderIsNeverUsedForAnotherFrameBoostStateOrOtherValues` | 3133, 3134, 3140 |
| 3 | `ThumbnailTest.noKeyframesShowsTheMessageAndNothingCrashes` | 3143, 3156, 3164 |

By test class over the 18 flaky batches: `SequencePreviewsTest` 7, `DragFreezeTest` 5, `ThumbnailTest` 4, `SliderLadderEngineTest` 4, `ExportTest` 4,
`CurvesTest` 3, `SessionTest` 2, `PlaybackBarTest` 2, `AppStateTest` 1. [TESTED]

### What these tests have in common [UNTESTED]

Nobody has run a fix; these are readings of the failure lines.

- Waits on real time: `ExportTest.until` and `SequencePreviewsTest.until` use `withTimeout(20_000) { while (!cond()) delay(10) }`; the failure line is
  the timeout (`Timed out waiting for ...`, `TimeoutCancellationException`). On a loaded runner the wait runs out.
- A background job outlives the test: `SliderLadderEngineTest` and `DragFreezeTest` fail with `IOException: Failed to delete temp directory ... <root>, cache`
  (`@TempDir`): a render writes into the folder while JUnit deletes it. `ThumbnailTest`, `PlaybackBarTest` and `AppStateTest` fail with
  `UncaughtExceptionsBeforeTest`: an exception from a coroutine of an earlier test surfaces in the next one.
- Counts of renders: `DragFreezeTest.kt:78` `expected: <4> but was: <7>`; `SequencePreviewsTest.kt:276`; `ThumbnailTest` `expected <[2, 5, 9, 14, 20]> but was <[2, 5, 9, 14]>`.
  The test counts what happened in a time window, not what it waited for.
- `CurvesTest.kt:282` `ArrayIndexOutOfBoundsException`: an index into a rendered image, read after a fixed number of frames.

## The three "build failure that names no test" batches: 3120, 3156, 3160

The phrase comes from MASON. The logs do name the tests: each Linux job shows `XTest > name FAILED` lines and `Execution failed for task ':app:test'.
`There were failing tests`. It is not a compile error, not a Gradle cache problem and not the runner. [TESTED]

- **3120.** The run cited in the batch note (53189716519) holds no build error at all: both legs were cancelled in the same second
  (`##[error]The operation was canceled.`, 19:44:35, about a minute into the job, while Gradle was still at `:build-logic:checkKotlinGradlePluginConfigurationErrors`).
  The run before it (53188949934, branch `mason/ci/keylapse-b3120-1`, job 164709631291, lines 373-374) failed with
  `ExportTest > defaultNamesHoldTheEngineIdAndFollowAChangeOfEngineUntilEdited() FAILED` / `java.lang.IllegalStateException at ExportTest.kt:77`,
  `404 tests completed, 1 failed, 3 skipped`, `BUILD FAILED in 4m 52s`. Class: the code (a flaky test).
- **3156.** Run 53231462527 (job 164845349320): `ThumbnailTest > noKeyframesShowsTheMessageAndNothingCrashes(Path) FAILED`
  (`kotlinx.coroutines.test.UncaughtExceptionsBeforeTest at ThumbnailTest.kt:322`) and `CurvesTest > draggingAMarker... FAILED`
  (`java.lang.ArrayIndexOutOfBoundsException at CurvesTest.kt:282`), `422 tests completed, 2 failed, 3 skipped`. Run 53232130783 (job 164847456356,
  the one the note cites): `SequencePreviewsTest.withBoost...` and the same `ThumbnailTest` failure. Class: the code (flaky tests), different tests in each run.
- **3160.** Run 53236059503 (job 164860295537): `CurvesTest > draggingAMarker... FAILED` / `ArrayIndexOutOfBoundsException at CurvesTest.kt:282`,
  `422 tests completed, 1 failed`. Run 53236644317 (job 164862137621, cited): `SequencePreviewsTest > withBoostOnTheNormalQueue... FAILED`. Class: the code (flaky tests).

"The base shows the same failure" (notes for 3120 and 3156) is consistent with this: the base has the same flaky tests. [UNTESTED: the base runs were not read.]

## Cancelled runs: what MASON's note hides

Every first run of 3120, 3128, 3143, 3154, 3156, 3160 and 3164 has the Linux leg `failure` and the Windows leg `cancelled`
(checked with `fetch_ci`: runs 53188949934, 53201081615, 53218726983, 53229913147, 53232130783, 53236644317, 53238359372). `ci.yml` sets
`fail-fast: false`, so GitHub does not cancel the other leg; and `cancel-in-progress` works per ref, while MASON uses a new ref for every round
(`mason/ci/keylapse-b3120-1`, `-2`, ...), so the concurrency group did not cancel them either. [DOCUMENTED: `.github/workflows/ci.yml`] That leaves MASON
cancelling the run after the first red leg. [UNTESTED: MASON's code was not read; the cancel time of run 53189716519 (19:44:35) is 85 seconds after the batch
phase `red` (19:43:10)] The second run that MASON then dispatched for the rerun (`-2`) was cancelled in turn
before it ran a test, and the batch note says "CI could not verify it ... that is the runner's or GitHub's": 3128 and 3143 are
labelled a runner fault, but the Linux failure of the run before is a flaky test. This is a fault of MASON's reading, not of the runner. The fix belongs to
project `mason` (filed, see below).

## Other findings

- **Killed JVM (2791, 2804, 2825).** All three stop in `:cli:test` with signal 15 or exit 143, with no failing test; 2791's and 2825's reruns were green. The cause
  of the SIGTERM was not found. [UNTESTED] They are local to the owner's Mac, not GitHub. They date from 12-29 and 12-30, before the flaky-test reds. (3166's `fold-5` run also ended in signal 15, but the owner had forced a member then.)
- **Compile break (3092, 3094).** `ExportTest.kt:708` and three more test files pass an `Int` where `Smoothing` is expected: two members' tests and a change
  to the type met in one batch. MASON's note for 3092 says the cause was not found, but the compile error is the first `e:` line of the log. Batch 3095
  then sent #4955 back as red alone. [TESTED: local log]
- **Windows-only (3124).** `PlatformTest.kt:329` built a path with double quotes, which Windows rejects. Already fixed on `develop` by
  `27d8c42d Tests: path without double quotes on Windows`. [TESTED: git log]
- **Tests writing into the checkout (3110, 3137).** `PlaybackTest` opened the relative path `test`, which left `app/test`. Fixed on `develop` by
  `b404211e Use a temporary folder in the new Preview Sequence tests so they leave no app/test behind` (#4934). [TESTED: git log]
- **Deadlock (2896).** A product defect on `develop` (`AppState.selectFrame` against `reviewTick`), found by the test JVM hanging. The owner stopped it. Not read further.

## Coverage

- Read from logs (CI job logs fetched with `fetch_ci`, plus the local `gradle` logs in `t/batches/<id>/`): all 27 batches have at least the local
  `gradle` log or a CI job log. The CI logs are 21 job logs from 20 runs of the branches `mason/ci/keylapse-b3107-1` to `-b3166-1` (see the run numbers above).
- Classified from the batch note and the `gradle` log only, with no CI log read: 2791, 2804, 2825, 2896, 3092, 3094, 3110, 3133, 3134, 3137, 3146. (For 3133, 3134 and
  3146 the red is the local Mac suite; no GitHub job was read.)
- CI logs of the red-once batches 3107, 3111, 3123, 3138, 3140, 3153, 3157, 3164, 3166 were read for the first run only; the green rerun was not read.
- Not read: the "base shows the same failure" checks, MASON's source, the nine base-red problems MASON filed on 12-31 and 01-01, and the remaining 64 batches of the window.
- The ticket says 28 red batches and names 27. The 28th is not identified.

## Filed

`file_proposal` answered "accepted" for both and gave no ids.

1. keylapse, testing medium: "Make the flaky app tests wait on conditions, not time or counts" (class F, 18 of 27). It names the eight test files
   under `app/src/test/kotlin/io/github/brianm998/keylapse/app/`: `SequencePreviewsTest`, `ExportTest`, `ui/CurvesTest`, `live/DragFreezeTest`,
   `live/SliderLadderEngineTest`, `ThumbnailTest`, `SessionTest`, `ui/PlaybackBarTest`.
2. project `mason`, title starting `[mason]`, testing medium: name the failing tests from the CI log, and do not class a run MASON cancelled as a
   runner fault. The fault is in MASON's landing, not in keylapse (`file_proposal` has no project field, so the body says it belongs to `mason`).

No second keylapse task: the next class (H and M, 3 batches each) is below a quarter of 27 (7 batches).
