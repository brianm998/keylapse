#!/usr/bin/env bash
# Native runner, using MinGW-w64 on Windows. Build both x265 depths into static libraries.
set -euo pipefail
x265=$1 ffmpeg=$2 tools=$3 target=$4
extra=()
suffix=""
encoders=prores_ks,libx265,mjpeg,rawvideo,tiff,wrapped_avframe
cxx=-lstdc++
case "$target" in
  macos-arm64) cxx=-lc++; encoders+=,hevc_videotoolbox,prores_videotoolbox; extra+=(--enable-videotoolbox --enable-audiotoolbox) ;;
  windows-x64)
    x265=$(cygpath -u "$1"); ffmpeg=$(cygpath -u "$2"); tools=$(cygpath -u "$3")
    suffix=.exe
    # Webcam capture needs AVICAP32.dll, which not every Windows has.
    extra+=(--extra-ldflags=-static --disable-indev=vfwcap)
    ;;
  linux-x64) ;;
  *) exit 2 ;;
esac
prefix="$PWD/deps"
common=(-G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$prefix"
  -DENABLE_SHARED=OFF -DENABLE_CLI=OFF -DENABLE_ASSEMBLY=OFF -DCMAKE_POLICY_VERSION_MINIMUM=3.5)
cmake -S "$x265/source" -B ten "${common[@]}" -DHIGH_BIT_DEPTH=ON -DEXPORT_C_API=OFF
cmake --build ten --parallel 4
cmake -S "$x265/source" -B eight "${common[@]}" -DLINKED_10BIT=ON -DEXTRA_LIB=x265_main10.a -DEXTRA_LINK_FLAGS=-L.
cp ten/libx265.a eight/libx265_main10.a
cmake --build eight --parallel 4
cmake --install eight
cp ten/libx265.a "$prefix/lib/libx265_main10.a"
if [ "$target" = windows-x64 ]; then
  # x265 lists every library its compiler links by default. In MinGW, gcc_s is always the DLL, even with -static.
  sed -i 's/ *-lgcc_s\b//g' "$prefix/lib/pkgconfig/x265.pc"
fi
export PKG_CONFIG_PATH="$prefix/lib/pkgconfig"
cd "$ffmpeg"
./configure --enable-gpl --enable-version3 --disable-nonfree --disable-network --disable-autodetect \
  --enable-libx265 --enable-static --disable-shared --disable-doc --disable-ffplay --disable-debug \
  --disable-encoders --enable-encoder="$encoders" --disable-x86asm --pkg-config-flags=--static --extra-ldflags="-L$prefix/lib" \
  --extra-libs="-lx265_main10 $cxx" "${extra[@]}"
make -j4 "ffmpeg$suffix" "ffprobe$suffix"
for prog in ffmpeg ffprobe; do
  install -m 755 "$prog$suffix" "$tools/$prog$suffix"
done
