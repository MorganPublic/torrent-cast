#!/bin/bash
# Builds the ffmpeg that goes into the app: ffmpeg and ffprobe as programs, with only what Torrent Cast uses
# (reading video files, sound decoders, the AAC and AC-3 encoders, text subtitles to WebVTT). No video
# decoder or encoder, nothing GPL, no external library: it is LGPL 2.1 or later.
#
#   tools/build-ffmpeg.sh [arm64-v8a] [armeabi-v7a] [x86_64]      (all three when none is named)
#
# Needs, under .native/ (kept out of git):
#   android-ndk-r30/        Google's NDK (or set ANDROID_NDK_HOME)
#   dl/ffmpeg-9.1.tar.xz    from https://ffmpeg.org/releases/ (check its .asc signature)
# and a shell with tar and xz: Git Bash on Windows, or Linux. make is the NDK's own. zlib (for videos whose
# subtitle tracks are packed with it) is Android's own, which every device has.
#
# The result is written to app/src/main/jniLibs/<abi>/ as lib*.so: Android only unpacks files with such a
# name, and only from there may a program be started.
set -euo pipefail

VERSION=9.1
SHA256=1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433  # of ffmpeg-9.1.tar.xz
API=28
HERE=$(cd "$(dirname "$0")/.." && pwd)
N="$HERE/.native"
NDK=${ANDROID_NDK_HOME:-$N/android-ndk-r30}

case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) HOST=windows-x86_64; EXE=.exe; mixed() { cygpath -m "$1"; } ;;
    Linux) HOST=linux-x86_64; EXE=; mixed() { echo "$1"; } ;;
    Darwin) HOST=darwin-x86_64; EXE=; mixed() { echo "$1"; } ;;
    *) echo "This script does not know $(uname -s)"; exit 1 ;;
esac
BIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
MAKE="$NDK/prebuilt/$HOST/bin/make$EXE"
[ -x "$BIN/clang$EXE" ] || { echo "No NDK at $NDK"; exit 1; }
[ -f "$N/dl/ffmpeg-$VERSION.tar.xz" ] || { echo "No $N/dl/ffmpeg-$VERSION.tar.xz"; exit 1; }
echo "$SHA256 *$N/dl/ffmpeg-$VERSION.tar.xz" | sha256sum -c - >/dev/null \
    || { echo "ffmpeg-$VERSION.tar.xz is not the file this script was written for"; exit 1; }
# The tools are called by their bare names, found through PATH: ffmpeg keeps the command it was configured
# with inside what it builds, and a folder of this PC has no place in an app.
export PATH="$BIN:$PATH"
export TMPDIR=$(mixed "$N/tmp"); mkdir -p "$N/tmp"

DEMUXERS=matroska,mov,avi,mpegts,mpegps,ass,srt,webvtt
MUXERS=matroska,webvtt
DECODERS=aac,aac_latm,ac3,eac3,dca,truehd,mlp,mp3,mp2,flac,opus,vorbis,pcm_s16le,pcm_s24le,pcm_s16be,pcm_s24be,pcm_bluray,pcm_dvd,subrip,srt,ass,ssa,mov_text,webvtt,text
ENCODERS=aac,ac3,webvtt
PARSERS=aac,aac_latm,ac3,dca,mpegaudio,flac,opus,vorbis,mlp,h264,hevc,vp8,vp9,av1,mpeg4video,mpegvideo,vc1
BSFS=aac_adtstoasc,extract_extradata,vp9_superframe
FILTERS=aresample,aformat,anull,null,format
PROTOCOLS=file,pipe,http,tcp

build() {
    local abi=$1 arch triple extra=
    case $abi in
        arm64-v8a) arch=aarch64; triple=aarch64-linux-android$API ;;
        armeabi-v7a) arch=arm; triple=armv7a-linux-androideabi$API; extra="--cpu=armv7-a" ;;
        x86_64) arch=x86_64; triple=x86_64-linux-android$API; extra="--disable-x86asm" ;;
        *) echo "Unknown processor type $abi"; exit 1 ;;
    esac
    local src="$N/src-$abi"
    rm -rf "$src"; mkdir -p "$src"
    tar -xJf "$N/dl/ffmpeg-$VERSION.tar.xz" -C "$src" --strip-components=1
    cd "$src"
    ./configure \
        --target-os=android --arch=$arch $extra --enable-cross-compile \
        --cc="clang --target=$triple" \
        --host-cc="clang --target=$triple" \
        --ar=llvm-ar --nm=llvm-nm --ranlib=llvm-ranlib --strip=llvm-strip \
        --extra-ldflags="-Wl,-z,max-page-size=16384" \
        --enable-shared --disable-static --enable-pic \
        --disable-everything --disable-autodetect --enable-zlib --disable-doc --disable-debug \
        --disable-ffplay --disable-avdevice --disable-swscale \
        --enable-protocol=$PROTOCOLS --enable-demuxer=$DEMUXERS --enable-muxer=$MUXERS \
        --enable-decoder=$DECODERS --enable-encoder=$ENCODERS --enable-parser=$PARSERS \
        --enable-bsf=$BSFS --enable-filter=$FILTERS
    # No program that runs on the PC itself is built (--host-cc above only satisfies configure's check, and
    # what it makes of ffbuild/bin2c is never started): the one helper the build runs, bin2c, is the shell
    # script beside this one.
    "$MAKE" -j"${JOBS:-8}" BIN2C="sh ../../tools/bin2c.sh"
    local out="$HERE/app/src/main/jniLibs/$abi"
    mkdir -p "$out"
    rm -f "$out"/libffmpeg.so "$out"/libffprobe.so "$out"/libav*.so "$out"/libsw*.so
    cp ffmpeg "$out/libffmpeg.so"
    cp ffprobe "$out/libffprobe.so"
    cp libavutil/libavutil.so libavcodec/libavcodec.so libavformat/libavformat.so \
        libavfilter/libavfilter.so libswresample/libswresample.so "$out/"
    llvm-strip --strip-unneeded "$out"/libffmpeg.so "$out"/libffprobe.so "$out"/libav*.so "$out"/libsw*.so
    ls -l "$out"
}

[ $# -gt 0 ] || set -- arm64-v8a armeabi-v7a x86_64
for abi in "$@"; do build "$abi"; done
