#!/usr/bin/env bash
# Build the Android launcher resources from the original two-tone mark.
set -euo pipefail
cd "$(dirname "$0")/../src/zh/wenku8"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# Exclude the favicon's bottom/right rule. Trace its red-channel silhouette
# at subpixel precision so high-density resources don't magnify the blur.
magick art/favicon.png -crop 31x31+0+0 +repage -channel R -separate +channel \
    -resize 800% -threshold 22% pbm:- |
    potrace -s -a 0.85 -C '#00A2FF' -o "$tmp/mark.svg"
rsvg-convert -w 1216 -h 1216 -b '#C3E7FC' "$tmp/mark.svg" -o "$tmp/face.png"

# 8x supersampling. At xxxhdpi the face is 152px with 12px corners
# on a 192px canvas. Keep the shadow separate from the face mask.
magick "$tmp/face.png" \
    \( -size 1216x1216 xc:none -fill white -draw 'roundrectangle 0,0 1215,1215 96,96' \) \
    -compose DstIn -composite -compose Over -gravity center -background none \
    -extent 1536x1536 "$tmp/tile.png"
magick "$tmp/tile.png" \( +clone -background black -shadow 22x14+0+14 \) \
    +swap -background none -layers merge +repage -crop 1536x1536+28+14 +repage "$tmp/master.png"

for spec in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
    dir="res/mipmap-${spec%:*}"
    size=${spec#*:}
    mkdir -p "$dir"
    magick "$tmp/master.png" -filter Gaussian -resize "${size}x${size}" \
        -background black -alpha background -strip "PNG32:$dir/ic_launcher.png"
done
