#!/bin/sh
# Stands in for ffmpeg's build helper ffbuild/bin2c.c (a file as a C array), so that building ffmpeg for
# Android needs no compiler for the PC it is built on. Used by build-ffmpeg.sh.
#   bin2c.sh <file> <output.c> <name>
set -e
length=$(wc -c < "$1" | tr -d ' ')
{
    printf 'const unsigned char ff_%s_data[] = { ' "$3"
    od -An -v -tx1 "$1" | tr -s ' \n' '\n\n' | sed -n 's/^\([0-9a-f][0-9a-f]\)$/0x\1, /p' | tr -d '\n'
    printf '0x00 };\nconst unsigned int ff_%s_len = %s;\n' "$3" "$length"
} > "$2"
