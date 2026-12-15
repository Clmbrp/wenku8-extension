#!/usr/bin/env bash
# Package the unchanged site favicon on a 48 dp Android launcher canvas.
set -euo pipefail
cd "$(dirname "$0")/../src/zh/wenku8"
for spec in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
    dir="res/mipmap-${spec%:*}"
    size=${spec#*:}
    padding=$(((size + 5) / 10))
    content=$((size - 2 * padding))
    mkdir -p "$dir"
    magick art/favicon.png -resize "${content}x${content}" \
        -gravity center -background none -extent "${size}x${size}" \
        -strip "PNG32:$dir/ic_launcher.png"
done
