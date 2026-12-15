#!/usr/bin/env python3
"""Generate crisp SoundBeam app icons for Linux desktop (.deb) and Android (.apk)."""

import math
import os
from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS_DIR = os.path.join(ROOT, "assets")
RES_DIR = os.path.join(ROOT, "android", "app", "src", "main", "res")


def lerp(a: float, b: float, t: float) -> int:
    return int(round(a + (b - a) * t))


def draw_soundbeam_emblem(size: int, include_bg: bool = True) -> Image.Image:
    scale = 4
    w = size * scale
    img = Image.new("RGBA", (w, w), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    if include_bg:
        # Rounded dark squircle with subtle radial gradient feel
        pad = int(w * 0.04)
        radius = int(w * 0.22)
        bg = Image.new("RGBA", (w, w), (0, 0, 0, 0))
        bg_draw = ImageDraw.Draw(bg)
        for y in range(w):
            t = y / max(1, w - 1)
            r = lerp(11, 20, t)
            g = lerp(15, 27, t)
            b = lerp(34, 56, t)
            bg_draw.line([(0, y), (w, y)], fill=(r, g, b, 255))

        mask = Image.new("L", (w, w), 0)
        mask_draw = ImageDraw.Draw(mask)
        mask_draw.rounded_rectangle([pad, pad, w - pad, w - pad], radius=radius, fill=255)
        img.paste(bg, (0, 0), mask)

        # Subtle glowing ring accent
        ring_pad = int(w * 0.085)
        draw.rounded_rectangle(
            [ring_pad, ring_pad, w - ring_pad, w - ring_pad],
            radius=int(w * 0.19),
            outline=(124, 92, 255, 95),
            width=max(2, int(w * 0.015)),
        )

    # Outer concentric sound arcs on right + glowing center beam bars
    cx = w * 0.5
    cy = w * 0.5

    # Draw 5 vertical sound-beam bars with purple -> cyan -> emerald gradient
    bar_heights = [0.24, 0.44, 0.60, 0.44, 0.24]
    bar_colors = [
        (124, 92, 255, 255),
        (99, 132, 255, 255),
        (56, 189, 248, 255),
        (40, 205, 185, 255),
        (34, 197, 94, 255),
    ]
    bar_w = w * 0.072
    gap = w * 0.048
    total_w = len(bar_heights) * bar_w + (len(bar_heights) - 1) * gap
    start_x = cx - total_w / 2.0

    for i, (bh_ratio, color) in enumerate(zip(bar_heights, bar_colors)):
        bh = w * bh_ratio
        x0 = start_x + i * (bar_w + gap)
        y0 = cy - bh / 2.0
        x1 = x0 + bar_w
        y1 = cy + bh / 2.0
        draw.rounded_rectangle([x0, y0, x1, y1], radius=bar_w / 2.0, fill=color)

    # Subtle glowing wireless wave arcs top-right / bottom-left
    arc_box = [w * 0.16, w * 0.16, w * 0.84, w * 0.84]
    draw.arc(arc_box, start=-52, end=52, fill=(56, 189, 248, 175), width=max(2, int(w * 0.024)))
    draw.arc(arc_box, start=128, end=232, fill=(124, 92, 255, 175), width=max(2, int(w * 0.024)))

    resample = getattr(Image, "Resampling", Image).LANCZOS
    return img.resize((size, size), resample)


def draw_notification_icon(size: int) -> Image.Image:
    """Monochrome white notification icon for Android status bar."""
    scale = 4
    w = size * scale
    img = Image.new("RGBA", (w, w), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)
    cx, cy = w * 0.5, w * 0.5
    bar_heights = [0.28, 0.54, 0.74, 0.54, 0.28]
    bar_w = w * 0.095
    gap = w * 0.065
    total_w = len(bar_heights) * bar_w + (len(bar_heights) - 1) * gap
    start_x = cx - total_w / 2.0

    for i, bh_ratio in enumerate(bar_heights):
        bh = w * bh_ratio
        x0 = start_x + i * (bar_w + gap)
        y0 = cy - bh / 2.0
        draw.rounded_rectangle([x0, y0, x0 + bar_w, y0 + bh], radius=bar_w / 2.0, fill=(255, 255, 255, 255))

    resample = getattr(Image, "Resampling", Image).LANCZOS
    return img.resize((size, size), resample)


def main():
    os.makedirs(ASSETS_DIR, exist_ok=True)
    for size in (512, 256, 128, 64):
        icon = draw_soundbeam_emblem(size, include_bg=True)
        icon.save(os.path.join(ASSETS_DIR, f"icon-{size}.png"), "PNG")

    # Android legacy & mipmap icons
    mipmaps = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    for folder, size in mipmaps.items():
        out_dir = os.path.join(RES_DIR, folder)
        os.makedirs(out_dir, exist_ok=True)
        icon = draw_soundbeam_emblem(size, include_bg=True)
        icon.save(os.path.join(out_dir, "ic_launcher.png"), "PNG")
        icon.save(os.path.join(out_dir, "ic_launcher_round.png"), "PNG")

    # Adaptive icon foreground (108dp * 4 = 432px) + XML
    drawable_dir = os.path.join(RES_DIR, "drawable")
    anydpi_dir = os.path.join(RES_DIR, "mipmap-anydpi-v26")
    os.makedirs(drawable_dir, exist_ok=True)
    os.makedirs(anydpi_dir, exist_ok=True)

    fg = Image.new("RGBA", (432, 432), (0, 0, 0, 0))
    emblem = draw_soundbeam_emblem(288, include_bg=False)
    fg.paste(emblem, ((432 - 288) // 2, (432 - 288) // 2), emblem)
    fg.save(os.path.join(drawable_dir, "ic_launcher_foreground.png"), "PNG")

    notif = draw_notification_icon(96)
    notif.save(os.path.join(drawable_dir, "ic_notification.png"), "PNG")

    adaptive_xml = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
</adaptive-icon>
"""
    with open(os.path.join(anydpi_dir, "ic_launcher.xml"), "w", encoding="utf-8") as f:
        f.write(adaptive_xml)
    with open(os.path.join(anydpi_dir, "ic_launcher_round.xml"), "w", encoding="utf-8") as f:
        f.write(adaptive_xml)

    values_dir = os.path.join(RES_DIR, "values")
    os.makedirs(values_dir, exist_ok=True)
    with open(os.path.join(values_dir, "ic_launcher_background.xml"), "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">#0C1124</color>\n</resources>\n')

    print("Generated SoundBeam icons successfully.")


if __name__ == "__main__":
    main()
