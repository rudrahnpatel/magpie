#!/usr/bin/env python3
"""Native encoder runs: python3 tool/anim_bench/tune.py out.jsonl <soft_q list> [threads list].
Needs ~/.cache/s2s-bench/{dl/<clips>,mask.png,overlay.png,blink.png} and
`cargo build --release --example anim_bench` in core/. Scores each slot against its own source frame."""
import json, os, subprocess, sys, time
W = os.path.expanduser("~/.cache/s2s-bench")
BIN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../core/target/release/examples/anim_bench")
CROP = "crop='min(iw,ih)':'min(iw,ih)'"
CLIPS = {"talking": ("7_PERMog1GU.mp4", 5.0), "cooking": ("8Wd8YHhRPH4.mp4", 5.0), "dance": ("DBeEFZ2cFqA.mp4", 10.0), "concert": ("S-b0OpWO4So.mp4", 8.0)}
SETS = [(c, L) for L in (5, 10) for c in ("talking", "cooking", "dance", "concert")]
SOFTS = [float(x) for x in sys.argv[2].split(",")]
THREADS = sys.argv[3].split(",") if len(sys.argv) > 3 else ["4"]
def ff(args): subprocess.run(["ffmpeg", "-v", "error", "-y", "-threads", "4"] + args, check=True)
def metric(a, b):
    r = subprocess.run(["ffmpeg", "-v", "info", "-threads", "4", "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", "512x512", "-i", a,
                        "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", "512x512", "-i", b,
                        "-lavfi", "[0:v]split[a][b];[1:v]split[c][e];[a][c]ssim;[b][e]psnr", "-f", "null", "-"], capture_output=True, text=True)
    s = p = None
    for line in r.stderr.splitlines():
        if "SSIM" in line and "All:" in line: s = float(line.split("All:")[1].split()[0])
        if "PSNR" in line and "average:" in line: p = float(line.split("average:")[1].split()[0])
    return s, p
out = open(sys.argv[1], "a")
for clip, L in SETS:
    f, start = CLIPS[clip]
    ff(["-ss", str(start), "-t", str(L + 0.5), "-i", f"{W}/dl/{f}", "-an", "-vf", "fps=25,scale='if(lt(iw,ih),512,-2)':'if(lt(iw,ih),-2,512)':flags=bicubic",
        "-c:v", "libx264", "-preset", "superfast", "-crf", "18", "-g", "5", "-bf", "0", "-pix_fmt", "yuv420p", f"{W}/proxy.mp4"])
    g = f"[0:v]fps=25,{CROP},scale=512:512:flags=lanczos,format=rgba[v];[1:v]format=gray[m];[v][m]alphamerge[p];[p][2:v]overlay=0:0:format=auto[o]"
    ff(["-i", f"{W}/proxy.mp4", "-i", f"{W}/mask.png", "-i", f"{W}/overlay.png", "-filter_complex", g, "-map", "[o]", "-frames:v", str(L * 25), "-f", "rawvideo", "-pix_fmt", "rgba", f"{W}/src.rgba"])
    for fps in (25, 15, 10):
        for sq in SOFTS:
            for th in THREADS:
                t = time.time()
                r = subprocess.run([BIN, "encode", f"{W}/src.rgba", "512", "512", str(L * 25), "40", f"{W}/nat.webp", str(fps), th], capture_output=True, text=True, env={**os.environ, "SOFT_Q": str(sq)})
                wall = time.time() - t
                j = json.loads(r.stdout)
                row = {"clip": clip, "len": L, "fps": fps, "soft_q": sq, "threads": int(th), "s": round(wall, 2)}
                if j["ok"]:
                    o = j["out"]
                    row.update(q=round(o["q"], 1), q_min=round(o["q_min"], 1), detail=o["detail"], kb=round(o["size"] / 1024), valid=j["valid"], timings=o["timings"])
                    if th == THREADS[0]:
                        subprocess.run([BIN, "compare", f"{W}/nat.webp", f"{W}/src.rgba", str(L * 25), "40", str(fps), f"{W}/d.rgb", f"{W}/r.rgb"], check=True, capture_output=True)
                        row["ssim"], row["psnr"] = metric(f"{W}/d.rgb", f"{W}/r.rgb")
                else:
                    row["error"] = j["error"]
                print(json.dumps(row), file=out, flush=True)
for x in ("src.rgba", "nat.webp", "d.rgb", "r.rgb", "proxy.mp4"):
    if os.path.exists(f"{W}/{x}"): os.remove(f"{W}/{x}")
