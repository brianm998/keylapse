#!/bin/bash
# ADOBE-1, DNG Converter part. Needs Adobe DNG Converter, exiftool, sips, python3.
# usage: dng-converter.sh RAW_FOLDER SCRATCH_FOLDER NAME.ARW
# RAW_FOLDER is only read. The raw is copied into SCRATCH_FOLDER (keep it outside the repository).
# Output: SCRATCH_FOLDER/report.txt. Does not drive Photoshop or open any window.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
RAWS="$1"
SCR="$2"
N="$3"
APP="/Applications/Adobe DNG Converter.app"
CONV="$APP/Contents/MacOS/Adobe DNG Converter"
[ -x "$CONV" ] || { echo "DNG Converter missing"; exit 1; }
mkdir -p "$SCR" || exit 1
REP="$SCR/report.txt"
: > "$REP"
say() { echo "$*" | tee -a "$REP"; }
say "DNG Converter: $(defaults read "$APP/Contents/Info" CFBundleShortVersionString)"
say "macOS: $(sw_vers -productVersion)  arch: $(uname -m)  exiftool: $(exiftool -ver)"
say "file: $N (name only)"
B="${N%.*}"

# preview DIR_WITH_DNG_OUT NAME : decode the full-size preview to preview.jpg and preview.bmp
preview() {
  exiftool -b -JpgFromRaw "$1/out/$B.dng" > "$1/preview.jpg"
  if [ ! -s "$1/preview.jpg" ]; then exiftool -b -PreviewImage "$1/out/$B.dng" > "$1/preview.jpg"; fi
  sips -s format bmp "$1/preview.jpg" --out "$1/preview.bmp" > /dev/null 2>&1
  say "$(basename "$1"): preview $(wc -c < "$1/preview.jpg") bytes, bmp md5 $(md5 -q "$1/preview.bmp")"
}

# convert CASE PV EXPOSURE BOM : copy raw, write sidecar, convert with full-size preview
convert() {
  d="$SCR/$1"
  rm -rf "$d"
  mkdir -p "$d/out"
  cp "$RAWS/$N" "$d/$N"
  python3 -I "$HERE/make_xmp.py" "$d/$B.xmp" "$3" "$2" "$4"
  "$CONV" -c -p2 -d "$d/out" "$d/$N" > "$d/conv.log" 2>&1
  if grep -q "Failed to convert" "$d/conv.log" || [ ! -s "$d/out/$B.dng" ]; then
    say "$1: CONVERSION FAILED"
    return 1
  fi
  preview "$d"
}

cmpx() { say "  $1 vs $2: $(python3 -I "$HERE/compare_pixels.py" "$SCR/$1/preview.bmp" "$SCR/$2/preview.bmp")"; }

# Q1 and Q3: exposure decimals under each process version
for pv in 11.0 15.4; do
  for e in 0.50 0.503 0.51; do convert "exp-pv$pv-$e" "$pv" "+$e" yes; done
  cmpx "exp-pv$pv-0.50" "exp-pv$pv-0.503"
  cmpx "exp-pv$pv-0.503" "exp-pv$pv-0.51"
  cmpx "exp-pv$pv-0.50" "exp-pv$pv-0.51"
done
say "process version 11.0 vs 15.4 at +0.50:"
cmpx "exp-pv11.0-0.50" "exp-pv15.4-0.50"

# Q4: byte-order mark in the xpacket begin attribute
convert bom-yes 15.4 "+1.00" yes
convert bom-no 15.4 "+1.00" no
cmpx bom-yes bom-no

# Q2: a DNG made without settings, then (a) XMP embedded, (b) sidecar beside it, (c) neither
S="$SCR/dng-src"
rm -rf "$S"
mkdir -p "$S"
cp "$RAWS/$N" "$S/$N"
"$CONV" -c -p2 -d "$S" "$S/$N" > "$S/conv.log" 2>&1
rm "$S/$N"
for c in none embed sidecar; do
  rm -rf "$SCR/dng-$c"
  mkdir -p "$SCR/dng-$c/out"
  cp "$S/$B.dng" "$SCR/dng-$c/$B.dng"
done
python3 -I "$HERE/make_xmp.py" "$SCR/dng-embed/x.xmp" "+1.00" 15.4 yes
exiftool -overwrite_original -tagsFromFile "$SCR/dng-embed/x.xmp" "-XMP-crs:all" "$SCR/dng-embed/$B.dng" > "$SCR/dng-embed/exiftool.log" 2>&1
python3 -I "$HERE/make_xmp.py" "$SCR/dng-sidecar/$B.xmp" "+1.00" 15.4 yes
for c in none embed sidecar; do
  "$CONV" -c -p2 -d "$SCR/dng-$c/out" "$SCR/dng-$c/$B.dng" > "$SCR/dng-$c/conv.log" 2>&1
  preview "$SCR/dng-$c"
done
say "DNG source: preview rebuilt after embedded XMP (+1.00)?"
cmpx dng-none dng-embed
say "DNG source: sidecar beside DNG used (+1.00)?"
cmpx dng-none dng-sidecar
say "Report: $REP"
