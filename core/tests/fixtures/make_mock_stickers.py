#!/usr/bin/env python3
"""Draws the mock animated stickers the tests use (real_anim_*.webp) and encodes them with ffmpeg.

    python3 core/tests/fixtures/make_mock_stickers.py [out_dir]

Needs Pillow and an ffmpeg with libwebp_anim. Nothing in them comes from a real video.
"""
import math
import subprocess
import sys
from pathlib import Path

from PIL import Image, ImageDraw

SS = 2  # drawn at twice the size, for smooth edges
SIDE = 512


INK = "#1B1B22"
BODY = ("#6BAA4F", "#C9573B", "#E0A13A", "#B98254", "#4F7CAC", "#B9AFCB", "#8A6FB0", "#D98E9B", "#9AA5AE")
SKY = ("#26433F", "#E9C46A", "#7FA7B8", "#B7C7A3", "#DFAE8F", "#394867", "#A8B5C9", "#EAD7C3", "#5B7065")


def scene(w, h, k, t):
    """Creature number k, the same ones as FakeArt in ScreenshotsTest.kt; it hops and sways as t runs 0..1 (a loop)."""
    W, H, m = w * SS, h * SS, min(w, h) * SS
    im = Image.new("RGB", (W, H), SKY[k])
    d = ImageDraw.Draw(im, "RGBA")
    # Out of step with the creature: equal neighbouring frames would be merged by the encoder.
    sun = W * (0.78 - 0.08 * math.sin(2 * math.pi * t + 0.8))
    d.ellipse((sun - m * 0.12, H * 0.2 - m * 0.12, sun + m * 0.12, H * 0.2 + m * 0.12), fill=(255, 255, 255, 102))
    d.ellipse((-W * 0.3, H * 0.68, W * 1.3, H * 1.5), fill=(32, 32, 32, 85))

    r = m * 0.3
    hop = abs(math.sin(4 * math.pi * t))
    cx = W * (0.44 + 0.03 * (k % 4)) + r * 0.12 * math.sin(2 * math.pi * t)
    cy = H * 0.52 - r * 0.14 * hop

    def box(x0, y0, x1, y1):
        return cx + x0 * r, cy + y0 * r, cx + x1 * r, cy + y1 * r

    body = BODY[k]
    if k % 3 == 1:
        d.rounded_rectangle(box(-0.2, -1.25, 0.2, -0.7), r * 0.1, fill=body)
    else:
        for s in (-1, 1):
            if k % 3 == 0:
                d.ellipse(box(0.5 * s - 0.32, -1.07, 0.5 * s + 0.32, -0.43), fill=body)
            else:
                d.polygon([(cx + s * r * x, cy + r * y) for x, y in ((0.9, -0.4), (0.8, -1.2), (0.2, -0.85))], fill=body)
    d.rounded_rectangle(box(-1, -0.9, 1, 1), r * 0.8, fill=body)
    look = 0.06 * math.sin(2 * math.pi * t)
    for s in (-1, 1):
        d.ellipse(box(0.38 * s - 0.22, -0.42, 0.38 * s + 0.22, 0.02), fill="white")
        d.ellipse(box(0.34 * s + look - 0.11, -0.28, 0.34 * s + look + 0.11, -0.06), fill=INK)
    if k % 2 == 0:
        d.ellipse(box(-0.28, 0.2, 0.28, 0.45 + 0.2 * hop), fill=INK)
    else:
        d.arc(box(-0.4, 0, 0.4, 0.5), 10, 170, fill=INK, width=int(r * 0.08))
    return im.resize((w, h), Image.LANCZOS)


def sticker(picture, radius=0, outline=0, marks=False):
    """The picture centred on the 512 canvas, as the app does it."""
    w, h = picture.size
    x, y = (SIDE - w) // 2, (SIDE - h) // 2
    mask = Image.new("L", (w * SS, h * SS), 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, w * SS - 1, h * SS - 1), radius * SS, fill=255)
    out = Image.new("RGBA", (SIDE, SIDE))
    out.paste(picture, (x, y), mask.resize((w, h), Image.LANCZOS))
    if outline:
        line = Image.new("RGBA", (w * SS, h * SS))
        ImageDraw.Draw(line).rounded_rectangle((0, 0, w * SS - 1, h * SS - 1), radius * SS, outline="white", width=outline * SS)
        out.alpha_composite(line.resize((w, h), Image.LANCZOS), (x, y))
    if marks:  # nearly invisible corners, so the encoder keeps the first frame full size
        for p in ((0, 0), (SIDE - 1, 0), (0, SIDE - 1), (SIDE - 1, SIDE - 1)):
            if out.getpixel(p)[3] < 4:
                out.putpixel(p, (255, 255, 255, 4))
    return out


def write(path, n, fps, quality, frame):
    cmd = ["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "rgba", "-s", f"{SIDE}x{SIDE}", "-r", str(fps), "-i", "-",
           "-c:v", "libwebp_anim", "-pix_fmt", "yuva420p", "-q:v", str(quality), "-loop", "0", "-map_metadata", "-1", str(path)]
    subprocess.run(cmd, input=b"".join(frame(i / n).tobytes() for i in range(n)), check=True)


def main():
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parent
    # Edge to edge, 15 fps, 2 s.
    write(out / "real_anim_15fps.webp", 30, 15, 40, lambda t: sticker(scene(512, 512, 6, t)))
    # Wrong on purpose: shrunk onto the canvas without corner marks, so its first frame is cut to the picture.
    write(out / "real_anim_padded.webp", 50, 25, 40, lambda t: sticker(scene(384, 384, 0, t)))
    # As the app makes them: rounded, outlined, 12 fps, 3 s.
    write(out / "real_anim_fill_1x1.webp", 36, 12, 30, lambda t: sticker(scene(512, 512, 2, t), 64, 8, True))
    write(out / "real_anim_fill_16x9.webp", 36, 12, 30, lambda t: sticker(scene(512, 288, 1, t), 40, 8, True))


if __name__ == "__main__":
    main()
