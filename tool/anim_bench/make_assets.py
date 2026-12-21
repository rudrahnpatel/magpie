#!/usr/bin/env python3
"""Mask, outline overlay and blink pixel like StickerImage.writeAnimAssets (1:1), plus the clips.
python3 tool/anim_bench/make_assets.py  → ~/.cache/s2s-bench (needs Pillow, yt-dlp)."""
import os, subprocess
from PIL import Image, ImageDraw
W = os.path.expanduser("~/.cache/s2s-bench")
os.makedirs(f"{W}/dl", exist_ok=True)
S, SS = 512, 4
o, r = S / 64, S * 0.14
m = Image.new("L", (S * SS, S * SS), 0)
ImageDraw.Draw(m).rounded_rectangle([o / 2 * SS, o / 2 * SS, (S - o / 2) * SS, (S - o / 2) * SS], radius=r * SS, fill=255)
m.resize((S, S), Image.LANCZOS).save(f"{W}/mask.png")
ov = Image.new("RGBA", (S * SS, S * SS), (0, 0, 0, 0))
ImageDraw.Draw(ov).rounded_rectangle([o / 2 * SS, o / 2 * SS, (S - o / 2) * SS, (S - o / 2) * SS], radius=r * SS, outline=(255, 255, 255, 255), width=int(o * SS))
ov = ov.resize((S, S), Image.LANCZOS)
for x, y in [(0, 0), (S - 2, 0), (0, S - 2), (S - 2, S - 2)]:
    for dx in range(2):
        for dy in range(2):
            ov.putpixel((x + dx, y + dy), (255, 255, 255, 6))
ov.save(f"{W}/overlay.png")
b = Image.new("RGBA", (S, S), (0, 0, 0, 0))
for dx in range(2):
    for dy in range(2):
        b.putpixel((dx, dy), (255, 255, 255, 5))
b.save(f"{W}/blink.png")
# Public YouTube clips used in .notes/rust_webp_encoder.md (talking head, cooking, dance, concert).
for vid, sect in [("7_PERMog1GU", "*0-40"), ("8Wd8YHhRPH4", "*0-40"), ("DBeEFZ2cFqA", None), ("S-b0OpWO4So", None)]:
    cmd = ["yt-dlp", "-q", "-f", "bv*[height<=1280][ext=mp4]/bv*[height<=1280]/b", "-o", f"{W}/dl/%(id)s.%(ext)s"]
    if sect:
        cmd += ["--download-sections", sect]
    subprocess.run(cmd + [f"https://youtu.be/{vid}"], check=False)
