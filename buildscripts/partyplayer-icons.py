#!/usr/bin/env python3
"""Party Player launcher icons.

Renders the launcher art from the v1.0 vector definition (dark #1B1B1B
rounded square, white play triangle, burgundy accent bar) into every
mipmap density, overwriting the upstream mpv PNGs in place.

Why a script instead of committed PNGs: the repo is pushed as text, so
binary icon files travel through the build, not the push. Run by CI
before Gradle; also runnable locally: python3 buildscripts/partyplayer-icons.py

Art (108dp viewport, from ic_launcher_foreground.xml):
  triangle: M42,36 L42,72 L75,54 Z   (white)
  bar:      M44,79 L64,79 L64,83 L44,83 Z  (burgundy #7a2233)
"""
import os
import sys

from PIL import Image, ImageDraw

BG = (27, 27, 27, 255)        # #1B1B1B
WHITE = (255, 255, 255, 255)
BURGUNDY = (122, 34, 51, 255)  # #7a2233

# (mipmap dir, pixel size) for the legacy launcher icon
LEGACY = [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]
# (mipmap dir, pixel size) for the adaptive-icon foreground (108dp viewport)
FOREGROUND = [("mdpi", 108), ("hdpi", 162), ("xhdpi", 216), ("xxhdpi", 324), ("xxxhdpi", 432)]

SS = 4  # supersample factor for smooth edges


def draw_icon(size):
    """Render one icon at `size` px, returning a PIL Image (RGBA)."""
    big = size * SS
    img = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    # Rounded-square background, corner radius ~22% of the size.
    d.rounded_rectangle([0, 0, big - 1, big - 1], radius=int(big * 0.22), fill=BG)
    s = big / 108.0

    def pt(x, y):
        return (x * s, y * s)

    # White play triangle.
    d.polygon([pt(42, 36), pt(42, 72), pt(75, 54)], fill=WHITE)
    # Burgundy accent bar.
    d.rectangle([pt(44, 79), pt(64, 83)], fill=BURGUNDY)
    return img.resize((size, size), Image.LANCZOS)


def draw_banner():
    """TV banner (320x180, referenced by AndroidManifest android:banner):
    same art, fit to the banner height and centred."""
    w, h = 320, 180
    big_w, big_h = w * SS, h * SS
    img = Image.new("RGBA", (big_w, big_h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([0, 0, big_w - 1, big_h - 1], radius=int(big_h * 0.22), fill=BG)
    s = big_h / 108.0
    ox = (big_w - 108 * s) / 2

    def pt(x, y):
        return (ox + x * s, y * s)

    d.polygon([pt(42, 36), pt(42, 72), pt(75, 54)], fill=WHITE)
    d.rectangle([pt(44, 79), pt(64, 83)], fill=BURGUNDY)
    return img.resize((w, h), Image.LANCZOS)


def main():
    root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
    res = os.path.join(root, "app", "src", "main", "res")
    # The repo is pushed as text, so the mipmap dirs may not exist on
    # a fresh checkout (their only contents, the PNGs, are generated
    # by this script) — create them instead of assuming they are there.
    for d, size in LEGACY:
        out = os.path.join(res, "mipmap-" + d, "mpv_launcher_icon.png")
        os.makedirs(os.path.dirname(out), exist_ok=True)
        draw_icon(size).save(out, "PNG")
        print("wrote", out)
    for d, size in FOREGROUND:
        out = os.path.join(res, "mipmap-" + d, "mpv_launcher_foreground.png")
        os.makedirs(os.path.dirname(out), exist_ok=True)
        draw_icon(size).save(out, "PNG")
        print("wrote", out)
    banner = os.path.join(res, "mipmap-xhdpi", "ic_banner.png")
    os.makedirs(os.path.dirname(banner), exist_ok=True)
    draw_banner().save(banner, "PNG")
    print("wrote", banner)


if __name__ == "__main__":
    sys.exit(main())
