"""Lays the screenshots of one locale out as a contact sheet: light on top, dark below.

    uv run --with pillow scripts/contact-sheet.py docs/screenshots/de docs/screenshots/contact-sheet-de.png
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

src, out = Path(sys.argv[1]), Path(sys.argv[2])
names = sorted({p.name.rsplit("-", 1)[0] for p in src.glob("*-light.png")})
if not names:
    sys.exit(f"no screenshots in {src}")

W = 320  # thumbnail width
GAP, PAD, LABEL = 28, 48, 44
first = Image.open(src / f"{names[0]}-light.png")
H = round(first.height * W / first.width)
cols = len(names)
band = PAD + H + LABEL + PAD
sheet = Image.new("RGB", (PAD * 2 + cols * W + (cols - 1) * GAP, band * 2))
draw = ImageDraw.Draw(sheet)
try:
    font = ImageFont.truetype("DejaVuSans.ttf", 20)
except OSError:
    font = ImageFont.load_default(size=20)

for row, (mode, bg, fg, edge) in enumerate([("light", "#F2F0EB", "#42403C", "#D2D0CC"), ("dark", "#101113", "#F8F8F2", "#34353A")]):
    top = row * band
    draw.rectangle([0, top, sheet.width, top + band], fill=bg)
    for i, name in enumerate(names):
        x = PAD + i * (W + GAP)
        img = Image.open(src / f"{name}-{mode}.png").convert("RGB").resize((W, H), Image.LANCZOS)
        mask = Image.new("L", (W, H), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, W - 1, H - 1], radius=24, fill=255)
        sheet.paste(img, (x, top + PAD), mask)
        draw.rounded_rectangle([x, top + PAD, x + W - 1, top + PAD + H - 1], radius=24, outline=edge, width=2)
        label = name.split("-", 1)[1].replace("-", " ")
        draw.text((x + W / 2, top + PAD + H + 14), label, fill=fg, font=font, anchor="mt")

out.parent.mkdir(parents=True, exist_ok=True)
sheet.save(out, optimize=True)
print(out, sheet.size)
