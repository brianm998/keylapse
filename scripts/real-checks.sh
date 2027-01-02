#!/bin/bash
# Milestone 2 acceptance on the coordinator Mac: real DNG Converter, RawTherapee and (opt-in) Photoshop runs.
# Writes docs/results/milestone-2.md. Needs JDK 21 (Apple silicon on a Mac), ExifTool, FFmpeg and a folder of raws.
#
#   ./scripts/real-checks.sh                 DNG Converter, RawTherapee and the unit suite; Photoshop is left alone
#   ./scripts/real-checks.sh --photoshop     also drives Photoshop. IT APPEARS ON THE SCREEN: run it when that is fine
#   ./scripts/real-checks.sh --refused       only the "automation refused" check. First remove the terminal's
#                                            permission: System Settings > Privacy & Security > Automation
#   ./scripts/real-checks.sh --sliders [--controls a,b]
#                                            only the slider check on one raw: RawTherapee, and Adobe through DNG Converter's
#                                            8-bit route. No Photoshop, nothing on screen. Prints the table for
#                                            docs/results/controls.md (also cli/build/sliders/sliders.md) and leaves
#                                            docs/results/milestone-2.md alone. --controls takes command-line names, default
#                                            vibrance,saturation,rt-vibrance,rt-saturation
#   ./scripts/real-checks.sh --sliders --photoshop [--skip-unit]
#                                            only the slider check through Photoshop finals, for every Adobe control the engine
#                                            exposes beyond Exposure, Temperature and Tint. IT APPEARS ON THE SCREEN. Prints one
#                                            row per control (also cli/build/sliders/sliders.md) and leaves the outcome for the
#                                            sliders-real row of a later milestone-2 report. Never touches RawTherapee or DNG Converter
#   ./scripts/real-checks.sh --formats [--photoshop]
#                                            only the photo-format check: a short range of the test sequence in tiff16, tiff8
#                                            and jpeg with RawTherapee and with DNG Converter alone, one video each. Photoshop is
#                                            never opened unless --photoshop is also given (it then appears on screen). Writes
#                                            docs/results/photo-formats.md and leaves docs/results/milestone-2.md alone
#   ./scripts/real-checks.sh --engines [--photoshop]
#                                            only the several-engines check on a copy of 30 photos: RawTherapee, then Adobe
#                                            through DNG Converter's 8-bit route (Re-create, one changed value, both engines'
#                                            previews, one export of both with Cancel after the first chunk and Continue, the
#                                            videos against the previews). No window opens. Photoshop is never started unless
#                                            --photoshop is also given (it then appears on screen, for the owner only). Writes
#                                            docs/results/multiple-engines.md; with --photoshop it writes
#                                            app/build/engines/multiple-engines-photoshop.md instead, to be read first
#   ./scripts/real-checks.sh --gain-fit      only the fit of the instant estimate: raws a quarter, half and three quarters through the test sequence (and each
#                                            folder in KEYLAPSE_FIT_EXTRA_SEQUENCES, path-separated, for other cameras) rendered at several
#                                            exposure, temperature and tint values by RawTherapee and DNG Converter's 8-bit route; fits
#                                            the gains and judges the shipped estimate on values not fitted. Nothing opens on screen.
#                                            Writes cli/build/gainfit/gain-fit.md; paste it into docs/results/controls.md
#   ./scripts/real-checks.sh --white-balance only the check of the white balance conversion against the local corpus (found as the `corpus`
#                                            commands find it; KEYLAPSE_CORPUS_FOLDER overrides): for every sequence with keyframes for both
#                                            engines, the settings error of the converted settings and of today's rule, previews through the
#                                            real engines for about 8 frames a sequence, and the Green sweep. Needs no KEYLAPSE_TEST_SEQUENCE.
#                                            The corpus is only read. No Photoshop, no window. Without a corpus it says skipped. Writes
#                                            cli/build/whitebalance/white-balance.md and docs/results/white-balance.md
#   ./scripts/real-checks.sh --drag          only the slider-drag check (task 4833): a few frames of the test sequence copied, their proxies
#                                            built, and Exposure, Temperature, Tint and one more control dragged offscreen with each
#                                            engine (RawTherapee, Adobe through DNG Converter). Step times, first real picture, release
#                                            to final preview, what each picture was made from, and its error against a real render.
#                                            Fails if proxies are not used. No Photoshop, no window. Writes docs/results/slider-drag.md
#   ./scripts/real-checks.sh --ladder        only the slider-ladder check (task 4834): three frames of the test sequence spread over its
#                                            brightness copied, their proxies built, the ladders of Exposure, Temperature and Tint made with
#                                            each engine, and the picture blended halfway between two rungs compared with a real render of
#                                            the same 4x proxy. Fails above 2 of 255 mean error. No Photoshop, no window. Writes
#                                            docs/results/slider-ladder.md
#   ./scripts/real-checks.sh --lightroom     only finals with Lightroom Classic (Gate A of docs/plans/lightroom-finals.md): the stored checks,
#                                            100 frames, every slider, 8-bit photos, a portrait photo, a damaged raw, cancel and continue.
#                                            LIGHTROOM OPENS ON THE SCREEN about ten times, for the owner only: quit it first and leave it
#                                            alone. Your own catalog is only read, and opened again once at the end. Writes
#                                            cli/build/lightroom/gate-a.md, to be read first
#   ./scripts/real-checks.sh --workflow      only the whole-workflow check (task 5034): every frame of the test sequence, opened with the real app
#                                            state, session and preview owner (Adobe through DNG Converter's 8-bit route): keyframes with
#                                            changing exposure and temperature, all previews and Preview Sequence, one keyframe changed,
#                                            Update and preview, a playback with the Deflicker switch off, and the export of the whole
#                                            sequence. Times, frames rendered again, time estimates, frames dropped at 24 fps offscreen,
#                                            deflicker result, Steps states, memory and disk. A LONG RUN (an hour or more). No Photoshop,
#                                            no window. KEYLAPSE_WORKFLOW_TEMP names the folder for the working files (they can take
#                                            tens of GB); KEYLAPSE_WORKFLOW_FRAMES=n is a trial on the first n photos and not a result.
#                                            Writes docs/results/whole-workflow.md
#   --skip-unit    do not run ./scripts/test.sh first (its rows are then "not run")
#   --fresh        forget results from earlier runs before starting
#
# The raws folder is KEYLAPSE_TEST_SEQUENCE, or the one line in ~/.config/keylapse/test-sequence. It is only read.
# Nothing here writes the folder's path anywhere in the repository; the report hides it.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/.."

photoshop=0 refused=0 unit=1 fresh=0 sliders=0 formats=0 engines=0 gainfit=0 drag=0 ladder=0 lightroom=0 whitebalance=0 workflow=0 controls=""
while [ $# -gt 0 ]; do
    arg="$1"; shift
    case "$arg" in
        --sliders) sliders=1 ;;
        --formats) formats=1 ;;
        --engines) engines=1 ;;
        --gain-fit) gainfit=1 ;;
        --white-balance) whitebalance=1 ;;
        --drag) drag=1 ;;
        --workflow) workflow=1 ;;
        --ladder) ladder=1 ;;
        --lightroom) lightroom=1 ;;
        --controls) [ $# -gt 0 ] || { echo "--controls needs a list" >&2; exit 2; }; controls="$1"; shift ;;
        --photoshop) photoshop=1 ;;
        --refused) refused=1 ;;
        --skip-unit) unit=0 ;;
        --fresh) fresh=1 ;;
        -h|--help) sed -n 2,72p "$0"; exit 0 ;;
        *) echo "Unknown option: $arg" >&2; exit 2 ;;
    esac
done

if [ "$whitebalance" = 1 ]; then
    # This option uses the corpus, not the test sequence.
    # shellcheck source=find-jdk.sh
    . "$here/find-jdk.sh"
    report=cli/build/whitebalance/white-balance.md
    rm -f "$report"
    status=0
    ./gradlew :cli:whiteBalanceReal || status=$?
    if [ -f "$report" ]; then
        mkdir -p docs/results
        cp "$report" docs/results/white-balance.md
        echo "Report written to docs/results/white-balance.md (and $report). It holds sequence labels and frame numbers only; read it before committing."
    else
        echo "No report was written: the check was skipped or failed. A skipped check is not a pass." >&2
    fi
    exit "$status"
fi

if [ -z "${KEYLAPSE_TEST_SEQUENCE:-}" ] && [ -f "$HOME/.config/keylapse/test-sequence" ]; then
    KEYLAPSE_TEST_SEQUENCE="$(head -n 1 "$HOME/.config/keylapse/test-sequence")"
fi
if [ -z "${KEYLAPSE_TEST_SEQUENCE:-}" ]; then
    echo "Set KEYLAPSE_TEST_SEQUENCE, or put the folder of raws on one line in ~/.config/keylapse/test-sequence." >&2
    exit 2
fi
if [ ! -d "$KEYLAPSE_TEST_SEQUENCE" ]; then
    echo "The test sequence is not a folder." >&2
    exit 2
fi
export KEYLAPSE_TEST_SEQUENCE

# shellcheck source=find-jdk.sh
. "$here/find-jdk.sh"

if [ "$sliders" = 1 ]; then
    unset KEYLAPSE_SLIDER_PHOTOSHOP
    [ -n "$controls" ] && export KEYLAPSE_SLIDER_CONTROLS="$controls"
    if [ "$photoshop" = 1 ]; then
        export KEYLAPSE_SLIDER_PHOTOSHOP=1
        echo "Photoshop will open on this Mac's screen for a few minutes. Do not quit it."
    fi
    ./gradlew :cli:slidersReal
    echo "Table written to cli/build/sliders/sliders.md. Paste it into docs/results/controls.md."
    exit 0
fi

if [ "$gainfit" = 1 ]; then
    ./gradlew :cli:gainFitReal
    echo "Report written to cli/build/gainfit/gain-fit.md. Read it for personal paths before pasting it into docs/results/controls.md."
    exit 0
fi

if [ "$drag" = 1 ]; then
    rm -f app/build/drag/slider-drag.md
    status=0
    ./gradlew :app:dragReal || status=$?
    if [ -f app/build/drag/slider-drag.md ]; then
        mkdir -p docs/results
        cp app/build/drag/slider-drag.md docs/results/slider-drag.md
        echo "Report written to docs/results/slider-drag.md. Read it for personal paths before committing."
    fi
    exit "$status"
fi

if [ "$workflow" = 1 ]; then
    rm -f app/build/workflow/whole-workflow.md
    status=0
    ./gradlew :app:workflowReal || status=$?
    if [ -f app/build/workflow/whole-workflow.md ]; then
        if [ -n "${KEYLAPSE_WORKFLOW_FRAMES:-}" ]; then
            echo "A trial run (first ${KEYLAPSE_WORKFLOW_FRAMES} photos): the report stays in app/build/workflow/whole-workflow.md and docs/results is left alone."
        else
            mkdir -p docs/results
            cp app/build/workflow/whole-workflow.md docs/results/whole-workflow.md
            echo "Report written to docs/results/whole-workflow.md. Read it for personal paths before committing."
        fi
    fi
    exit "$status"
fi

if [ "$ladder" = 1 ]; then
    rm -f app/build/ladder/slider-ladder.md
    status=0
    ./gradlew :app:ladderReal || status=$?
    if [ -f app/build/ladder/slider-ladder.md ]; then
        mkdir -p docs/results
        cp app/build/ladder/slider-ladder.md docs/results/slider-ladder.md
        echo "Report written to docs/results/slider-ladder.md. Read it for personal paths before committing."
    fi
    exit "$status"
fi

if [ "$lightroom" = 1 ]; then
    report=cli/build/lightroom/gate-a.md
    rm -f "$report"
    echo "Lightroom Classic will open and close about ten times. Leave it alone until this says it has finished."
    echo "macOS may ask once whether this program may control Lightroom Classic. Allow it."
    status=0
    # Without the daemon, so that macOS asks for this Terminal and not for whoever started the daemon.
    ./gradlew --no-daemon :cli:lightroomReal || status=$?
    if [ -f "$report" ]; then
        echo
        echo "Finished. Lightroom has been opened with your own catalog again."
        printf 'Which dialogs or messages did Lightroom show? (Return for none): '
        answer=""
        read -r answer || true
        printf '\nDialogs or messages seen by the owner: %s\n' "${answer:-none}" >> "$report"
        echo "Report written to $report. Read it for personal paths before sharing it."
    fi
    exit "$status"
fi

if [ "$engines" = 1 ]; then
    unset KEYLAPSE_ENGINES_PHOTOSHOP
    result=docs/results/multiple-engines.md
    if [ "$photoshop" = 1 ]; then
        export KEYLAPSE_ENGINES_PHOTOSHOP=1
        result=app/build/engines/multiple-engines-photoshop.md
        echo "Photoshop will open on this Mac's screen for several minutes. Do not quit it."
    fi
    rm -f app/build/engines/multiple-engines.md
    status=0
    ./gradlew :app:enginesReal || status=$?
    if [ -f app/build/engines/multiple-engines.md ]; then
        mkdir -p "$(dirname "$result")"
        cp app/build/engines/multiple-engines.md "$result"
        echo "Report written to $result. Read it for personal paths before committing."
    fi
    exit "$status"
fi

if [ "$formats" = 1 ]; then
    unset KEYLAPSE_FORMATS_PHOTOSHOP
    if [ "$photoshop" = 1 ]; then
        export KEYLAPSE_FORMATS_PHOTOSHOP=1
        echo "Photoshop will open on this Mac's screen for a few minutes. Do not quit it."
    fi
    status=0
    ./gradlew :cli:photoFormatsReal || status=$?
    if [ -f cli/build/formats/photo-formats.md ]; then
        mkdir -p docs/results
        cp cli/build/formats/photo-formats.md docs/results/photo-formats.md
        echo "Report written to docs/results/photo-formats.md. Read it for personal paths before committing."
    fi
    exit "$status"
fi

state="cli/build/milestone2"
[ "$fresh" = 1 ] && rm -rf "$state"

unit_result=""
if [ "$unit" = 1 ] && [ "$refused" = 0 ]; then
    if ./scripts/test.sh; then unit_result=passed; else unit_result=failed; fi
fi
export KEYLAPSE_UNIT_SUITE="$unit_result"
export KEYLAPSE_M2_PHOTOSHOP="$photoshop"
export KEYLAPSE_M2_REFUSED="$refused"
if [ "$photoshop" = 1 ]; then
    echo "Photoshop will open on this Mac's screen for the next several minutes. Do not quit it."
fi

status=0
./gradlew :cli:milestone2Real || status=$?

mkdir -p docs/results
if [ -f "$state/milestone-2.md" ]; then
    cp "$state/milestone-2.md" docs/results/milestone-2.md
    echo "Report written to docs/results/milestone-2.md. Read it for personal paths before committing."
fi
exit "$status"
