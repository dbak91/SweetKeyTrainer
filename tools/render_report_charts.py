#!/usr/bin/env python3
"""
Renders high-resolution PNG charts from the SVG calibration plot and measured benchmark results
using Pillow (PIL) for embedding in DABBOARD documentation and artifacts.
"""
import math
import os
import re
import xml.etree.ElementTree as ET
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SVG_PATH = os.path.join(ROOT, "docs", "calibration_learned_distributions.svg")


def load_font(size: int, bold: bool = False):
    candidates = [
        r"C:\Windows\Fonts\segoeuib.ttf" if bold else r"C:\Windows\Fonts\segoeui.ttf",
        r"C:\Windows\Fonts\arialbd.ttf" if bold else r"C:\Windows\Fonts\arial.ttf",
    ]
    for p in candidates:
        if os.path.exists(p):
            return ImageFont.truetype(p, size)
    return ImageFont.load_default()


def render_calibration_png():
    tree = ET.parse(SVG_PATH)
    svg_root = tree.getroot()
    w = int(float(svg_root.attrib.get("width", "1080")))
    h = int(float(svg_root.attrib.get("height", "750")))

    img = Image.new("RGBA", (w, h), (15, 23, 42, 255))
    draw = ImageDraw.Draw(img)
    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    odraw = ImageDraw.Draw(overlay)
    f_title = load_font(22, True)
    f_sub = load_font(14, False)
    f_key = load_font(15, True)

    draw.text((28, 16), "DABBOARD — Learned Per-Key 2σ Anisotropic Spatial Calibration Distributions", fill=(248, 250, 252, 255), font=f_title)
    draw.text((28, 46), "Slate boxes: Fixed geometric key boundaries  |  Cyan dots: Recorded physical thumb touches  |  Amber rotated ellipses: Learned NIW 2σ posteriors", fill=(148, 163, 184, 255), font=f_sub)

    ns = "{http://www.w3.org/2000/svg}"
    for elem in svg_root:
        tag = elem.tag.replace(ns, "")
        a = elem.attrib
        if tag == "rect" and "x" in a:
            x, y, rw, rh = float(a["x"]), float(a["y"]), float(a["width"]), float(a["height"])
            draw.rounded_rectangle([x, y, x + rw, y + rh], radius=10, fill=(30, 41, 59, 255), outline=(51, 65, 85, 255), width=2)
        elif tag == "text" and float(a.get("y", "0")) > 80:
            x, y = float(a["x"]), float(a["y"]) - 15
            draw.text((x, y), elem.text or "", fill=(148, 163, 184, 255), font=f_key)
        elif tag == "circle":
            cx, cy, r = float(a["cx"]), float(a["cy"]), float(a["r"])
            fill_hex = a.get("fill", "#38BDF8")
            if fill_hex == "#38BDF8":
                odraw.ellipse([cx - r, cy - r, cx + r, cy + r], fill=(56, 189, 248, 155))
            elif fill_hex == "#F59E0B":
                odraw.ellipse([cx - r, cy - r, cx + r, cy + r], fill=(245, 158, 11, 255))
            else:
                draw.ellipse([cx - r, cy - r, cx + r, cy + r], fill=(100, 116, 139, 255))
        elif tag == "line":
            x1, y1, x2, y2 = float(a["x1"]), float(a["y1"]), float(a["x2"]), float(a["y2"])
            odraw.line([x1, y1, x2, y2], fill=(251, 191, 36, 245), width=3)
        elif tag == "ellipse":
            cx, cy, rx, ry = float(a["cx"]), float(a["cy"]), float(a["rx"]), float(a["ry"])
            tf = a.get("transform", "")
            m = re.search(r"rotate\(([-\d.]+)", tf)
            deg = float(m.group(1)) if m else 0.0
            rad = math.radians(deg)
            c, s = math.cos(rad), math.sin(rad)
            pts = []
            for step in range(48):
                th = 2.0 * math.pi * step / 48
                ex, ey = rx * math.cos(th), ry * math.sin(th)
                px = cx + ex * c - ey * s
                py = cy + ex * s + ey * c
                pts.append((px, py))
            ellipse_layer = Image.new("RGBA", (w, h), (0, 0, 0, 0))
            ed = ImageDraw.Draw(ellipse_layer)
            ed.polygon(pts, fill=(245, 158, 11, 44))
            ed.line(pts + [pts[0]], fill=(251, 191, 36, 215), width=2)
            overlay = Image.alpha_composite(overlay, ellipse_layer)
            odraw = ImageDraw.Draw(overlay)

    img = Image.alpha_composite(img, overlay)

    for out_p in [
        os.path.join(ROOT, "docs", "calibration_learned_distributions.png"),
    ]:
        img.convert("RGB").save(out_p, "PNG")
    print("Rendered calibration_learned_distributions.png")


def render_benchmark_png():
    w, h = 1040, 520
    img = Image.new("RGB", (w, h), (15, 23, 42))
    draw = ImageDraw.Draw(img)
    f_title = load_font(22, True)
    f_sub = load_font(14, False)
    f_lbl = load_font(14, True)
    f_val = load_font(13, True)

    draw.text((32, 22), "DABBOARD vs Uncalibrated Static Baseline — Identical Shifted Two-Thumb Touch Stream", fill=(248, 250, 252), font=f_title)
    draw.text((32, 54), "Lower is better for Word Error Rate (WER), False Spoilage, and Rejected-Correction Recurrence  |  Higher is better for Top-1 Accuracy", fill=(148, 163, 184), font=f_sub)

    systems = [
        ("Static Uncalibrated Baseline", 51.5, 29.5, 100.0, 48.5),
        ("DABBOARD (Cold Start, 0 taps)", 20.1, 0.0, 0.0, 79.9),
        ("DABBOARD (Post-Quick Calib)", 4.1, 0.0, 0.0, 95.9),
        ("DABBOARD (Full Calib + Learned)", 3.0, 0.0, 0.0, 97.0),
    ]
    metrics = [
        ("Word Error Rate (↓)", (248, 113, 113)),
        ("False Spoilage Rate (↓)", (251, 146, 60)),
        ("Rejected Recurrence (↓)", (192, 132, 252)),
        ("Top-1 Word Accuracy (↑)", (74, 222, 128)),
    ]

    # Legend
    lx = 32
    for name, col in metrics:
        draw.rounded_rectangle([lx, 86, lx + 18, 104], radius=4, fill=col)
        draw.text((lx + 26, 85), name, fill=(226, 232, 240), font=f_sub)
        lx += 245

    chart_top = 135
    chart_bot = 435
    chart_h = chart_bot - chart_top
    draw.line([60, chart_bot, w - 40, chart_bot], fill=(71, 85, 105), width=2)

    group_w = (w - 120) / len(systems)
    bar_w = 36

    for g_idx, (s_name, wer, spoil, recur, top1) in enumerate(systems):
        gx = 82 + g_idx * group_w
        vals = [wer, spoil, recur, top1]
        for b_idx, val in enumerate(vals):
            bx = gx + b_idx * (bar_w + 8)
            bh = max(4, (val / 100.0) * (chart_h - 24))
            by = chart_bot - bh
            col = metrics[b_idx][1]
            draw.rounded_rectangle([bx, by, bx + bar_w, chart_bot], radius=5, fill=col)
            draw.text((bx + 2, by - 20), f"{val:.1f}%" if val < 100 else "100%", fill=col, font=f_val)
        draw.text((gx, chart_bot + 14), s_name, fill=(248, 250, 252), font=f_lbl)

    draw.text((32, 478), "Measured P50 Decode Latency (Spatial NIW 2×2 + 32.5k UK Lexicon + Trigram + Int8 GRU): 0.51 ms  |  P95: 1.76 ms  (Target < 20 ms)", fill=(56, 189, 248), font=f_lbl)

    for out_p in [
        os.path.join(ROOT, "docs", "dabboard_benchmark_comparison.png"),
    ]:
        img.save(out_p, "PNG")
    print("Rendered dabboard_benchmark_comparison.png")


if __name__ == "__main__":
    render_calibration_png()
    render_benchmark_png()
