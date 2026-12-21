#!/usr/bin/env python3
"""Re-score ffmpeg rungs with a reference made by ffmpeg's own fps filter (time-aligned)."""
import json, os, subprocess, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
W = os.path.expanduser("~/.cache/s2s-bench")
BIN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../core/target/release/examples/anim_bench")
CROP = "crop='min(iw,ih)':'min(iw,ih)'"
CLIPS = {"talking": ("7_PERMog1GU.mp4", 5.0), "cooking": ("8Wd8YHhRPH4.mp4", 5.0), "dance": ("DBeEFZ2cFqA.mp4", 10.0), "concert": ("S-b0OpWO4So.mp4", 8.0)}
# (clip, len, fps, q, detail) + controls
CASES = [("talking", 5, 15, 12, 256), ("talking", 5, 10, 30, 448), ("cooking", 5, 15, 12, 256), ("cooking", 5, 10, 40, 320),
         ("dance", 5, 10, 12, 256), ("concert", 5, 15, 30, 448), ("concert", 5, 10, 60, 448), ("concert", 10, 10, 12, 256),
         ("talking", 5, 10, 75, 512), ("concert", 5, 10, 75, 512)]


def ff(args):
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-threads", "4"] + args, check=True)


def metric(a, b, fmt_a="rgba", fmt_b="rgba"):
    g = ("color=c=0x808080:s=512x512[g1];color=c=0x808080:s=512x512[g2];[g1][0:v]overlay=shortest=1:format=auto,format=rgb24[a];"
         "[g2][1:v]overlay=shortest=1:format=auto,format=rgb24[b];[a]split[a1][a2];[b]split[b1][b2];[a1][b1]ssim;[a2][b2]psnr")
    r = subprocess.run(["ffmpeg", "-v", "info", "-threads", "4", "-f", "rawvideo", "-pix_fmt", fmt_a, "-s", "512x512", "-r", "25", "-i", a,
                        "-f", "rawvideo", "-pix_fmt", fmt_b, "-s", "512x512", "-r", "25", "-i", b, "-filter_complex", g, "-f", "null", "-"],
                       capture_output=True, text=True)
    s = p = None
    for line in r.stderr.splitlines():
        if "SSIM" in line and "All:" in line: s = float(line.split("All:")[1].split()[0])
        if "PSNR" in line and "average:" in line: p = float(line.split("average:")[1].split()[0])
    return s, p


def main():
    out = open(sys.argv[1], "w")
    cur = None
    for clip, L, fps, q, d in CASES:
        if cur != (clip, L):
            f, start = CLIPS[clip]
            ff(["-ss", str(start), "-t", str(L + 0.5), "-i", f"{W}/dl/{f}", "-an", "-vf",
                "fps=25,scale='if(lt(iw,ih),512,-2)':'if(lt(iw,ih),-2,512)':flags=bicubic",
                "-c:v", "libx264", "-preset", "superfast", "-crf", "18", "-g", "5", "-bf", "0", "-pix_fmt", "yuv420p", f"{W}/proxy.mp4"])
            g = (f"[0:v]fps=25,{CROP},scale=512:512:flags=lanczos,format=rgba[v];[1:v]format=gray[m];[v][m]alphamerge[p];"
                 f"[p][2:v]overlay=0:0:format=auto[o]")
            ff(["-i", f"{W}/proxy.mp4", "-i", f"{W}/mask.png", "-i", f"{W}/overlay.png", "-filter_complex", g, "-map", "[o]",
                "-frames:v", str(L * 25), "-f", "rawvideo", "-pix_fmt", "rgba", f"{W}/src.rgba"])
            cur = (clip, L)
        n = int(L * fps + 1e-6)
        down = f"scale={d}:{d}:flags=lanczos,scale=512:512:flags=bicubic" if d < 512 else "scale=512:512:flags=lanczos"
        g = (f"[0:v]fps={fps},{CROP},{down},format=rgba[v];[1:v]format=gray[m];[v][m]alphamerge[p];"
             f"[p][2:v]overlay=0:0:format=auto[o];[o][3:v]overlay=0:0:format=auto:enable='mod(n,2)'[b]")
        ff(["-i", f"{W}/proxy.mp4", "-i", f"{W}/mask.png", "-i", f"{W}/overlay.png", "-i", f"{W}/blink.png", "-filter_complex", g,
            "-map", "[b]", "-frames:v", str(n), "-an", "-c:v", "libwebp_anim", "-lossless", "0", "-q:v", str(q),
            "-compression_level", "4", "-loop", "0", "-f", "webp", f"{W}/ff.webp"])
        size = os.path.getsize(f"{W}/ff.webp")
        # decoded canvases at slot starts
        subprocess.run([BIN, "decode", f"{W}/ff.webp", str(n), str(1000.0 / fps), f"{W}/dec.rgba"], check=True, capture_output=True)
        # reference A: ffmpeg's own fps filter over the source frames (what ffmpeg encoded)
        ff(["-f", "rawvideo", "-pix_fmt", "rgba", "-s", "512x512", "-r", "25", "-i", f"{W}/src.rgba", "-vf", f"fps={fps}",
            "-frames:v", str(n), "-f", "rawvideo", "-pix_fmt", "rgba", f"{W}/refA.rgba"])
        sa, pa = metric(f"{W}/dec.rgba", f"{W}/refA.rgba")
        subprocess.run([BIN, "compare", f"{W}/ff.webp", f"{W}/src.rgba", str(L * 25), "40", str(fps), f"{W}/d.rgb", f"{W}/r.rgb"], check=True, capture_output=True)
        sb, pb = metric(f"{W}/d.rgb", f"{W}/r.rgb", "rgb24", "rgb24")
        os.remove(f"{W}/d.rgb"); os.remove(f"{W}/r.rgb")
        row = {"ssim_ourref": sb, "psnr_ourref": pb}
        row.update({"clip": clip, "len": L, "fps": fps, "q": q, "detail": d, "kb": round(size / 1024), "ssim_ffref": sa, "psnr_ffref": pa})
        print(json.dumps(row), file=out, flush=True); print(json.dumps(row), flush=True)
    for x in ("dec.rgba", "refA.rgba", "src.rgba", "ff.webp"):
        if os.path.exists(f"{W}/{x}"): os.remove(f"{W}/{x}")


main()
