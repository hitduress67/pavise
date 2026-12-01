#!/usr/bin/env python3
"""Pavise logo generator — one geometry, all variants.

Regenerates every Pavise logo asset from a single shield geometry
(plan: ~/workspace/pavise-logo-plan.md §3, make_icons.py chamfered crest).
No raster input, no gradients, no AI-generated pixels: every mark is
drawn with PIL geometry from the coordinates below.

    python3 make_pavise_icons.py

Colours: rust #E2622B, bone #EDE8E4, charcoal #12100F, OLED #000000.
Shield (fractions of canvas, 0-1):
    (0.145,0.165) (0.855,0.165) (0.855,0.615) (0.701,0.775)
    (0.500,0.855) (0.299,0.775) (0.145,0.615)
Aperture centre (0.500,0.455), ring r 0.175, stroke 0.034 (0.028 line),
hex pupil r = 0.52 * (ring r - stroke), flat edge up.
"""
import math, os
from PIL import Image, ImageDraw, ImageFont

OUT = os.path.dirname(os.path.abspath(__file__))
SS = 2  # supersampling factor (4x was pathologically slow in Pillow wide outlines)

RUST = (0xE2, 0x62, 0x2B)
RUST_DK = (0x8C, 0x34, 0x12)
BONE = (0xED, 0xE8, 0xE4)
CHARCOAL = (0x12, 0x10, 0x0F)
BLACK = (0, 0, 0)
WHITE = (255, 255, 255)

SHIELD = [(0.145, 0.165), (0.855, 0.165), (0.855, 0.615), (0.701, 0.775),
          (0.500, 0.855), (0.299, 0.775), (0.145, 0.615)]
CX, CY, RING_R, STROKE = 0.500, 0.455, 0.175, 0.034
LINE_STROKE = 0.028

def hex_points(cx, cy, r):
    # flat edge up: vertices at 0, 60, 120, ... degrees
    return [(cx + r * math.cos(math.radians(a)),
             cy + r * math.sin(math.radians(a))) for a in (0, 60, 120, 180, 240, 300)]

def _sc(pts, s):
    return [(x * s, y * s) for x, y in pts]

def draw_shield(d, s, fill=None, outline=None, width=1):
    d.polygon(_sc(SHIELD, s), fill=fill, outline=outline, width=width)

def draw_aperture(d, s, ring, pupil, stroke, pupil_outline=None, inner=None):
    # Ring as two filled ellipses (fast); Pillow wide-outline ellipses are very slow.
    r = RING_R * s
    d.ellipse([(CX * s - r), (CY * s - r), (CX * s + r), (CY * s + r)], fill=ring)
    ri = r - max(1, round(stroke * s))
    d.ellipse([(CX * s - ri), (CY * s - ri), (CX * s + ri), (CY * s + ri)],
              fill=inner if inner is not None else RUST)
    hr = 0.52 * (RING_R - stroke) * s
    hp = _sc(hex_points(CX, CY, hr / s), s)
    if pupil is not None:
        d.polygon(hp, fill=pupil)
    if pupil_outline is not None:
        pts = hp + [hp[0]]
        d.line(pts, fill=pupil_outline, width=max(1, round(0.012 * s)), joint="curve")

def tile(size, bg):
    return Image.new("RGB", (size * SS, size * SS), bg)

def finish(img, size):
    return img.resize((size, size), Image.LANCZOS)

def save(img, path):
    img.save(path, "PNG")
    print("wrote", path, img.size)

def variant_a(size, bg):
    im = tile(size, bg); d = ImageDraw.Draw(im); s = size * SS
    draw_shield(d, s, fill=RUST)
    draw_aperture(d, s, BONE, BONE, STROKE)
    return finish(im, size)

def variant_a_transparent(size):
    im = Image.new("RGBA", (size * SS, size * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(im); s = size * SS
    draw_shield(d, s, fill=RUST + (255,))
    draw_aperture(d, s, BONE + (255,), BONE + (255,), STROKE)
    return finish(im, size)

def variant_b(size):
    # Simplified line variant: bone shield outline + ring + hex outline + dot, on pure black.
    im = tile(size, BLACK); d = ImageDraw.Draw(im); s = size * SS
    draw_shield(d, s, fill=BONE)
    inset = [(0.5 + (x - 0.5) * 0.94, 0.5 + (y - 0.5) * 0.94) for x, y in SHIELD]
    d.polygon(_sc(inset, s), fill=BLACK)
    # ring: bone disc, black disc inside; hex outline via lines
    r = RING_R * s
    d.ellipse([(CX * s - r), (CY * s - r), (CX * s + r), (CY * s + r)], fill=BONE)
    ri = r - max(1, round(LINE_STROKE * s))
    d.ellipse([(CX * s - ri), (CY * s - ri), (CX * s + ri), (CY * s + ri)], fill=BLACK)
    hr = 0.52 * (RING_R - LINE_STROKE) * s
    hp = _sc(hex_points(CX, CY, hr / s), s)
    d.line(hp + [hp[0]], fill=BONE, width=max(1, round(0.012 * s)), joint="curve")
    dr = 0.17 * RING_R * s
    d.ellipse([(CX * s - dr), (CY * s - dr), (CX * s + dr), (CY * s + dr)], fill=BONE)
    return finish(im, size)

def variant_c(size):
    # Monochrome: solid rust shield, white aperture cut-out (ring + hex), transparent bg.
    im = Image.new("RGBA", (size * SS, size * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(im); s = size * SS
    draw_shield(d, s, fill=RUST + (255,))
    draw_aperture(d, s, WHITE + (255,), WHITE + (255,), STROKE)
    return finish(im, size)

def main():
    os.makedirs(f"{OUT}/branding", exist_ok=True)
    os.makedirs(f"{OUT}/adaptive", exist_ok=True)
    for name, folder in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]:
        os.makedirs(f"{OUT}/mipmap-{name}", exist_ok=True)

    # Primary masters
    save(variant_a(1024, CHARCOAL), f"{OUT}/branding/pavise-1024.png")
    save(variant_a(512, CHARCOAL), f"{OUT}/branding/pavise-512.png")
    save(variant_a(512, BLACK), f"{OUT}/branding/pavise-512-oled.png")
    save(variant_a(192, CHARCOAL), f"{OUT}/branding/pavise-192.png")
    save(variant_b(512), f"{OUT}/branding/pavise-512-line-oled.png")
    save(variant_c(512), f"{OUT}/branding/pavise-512-monochrome.png")
    save(variant_a_transparent(432), f"{OUT}/adaptive/ic_launcher_foreground.png")

    # Mipmap legacy sizes, primary on charcoal (launcher masks the square)
    for name, px in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]:
        save(variant_a(px, CHARCOAL), f"{OUT}/mipmap-{name}/ic_launcher.png")

    # Legibility sheet: each variant at 48 and 96 px, on light and dark
    variants = [("A primary", variant_a(96, CHARCOAL)), ("A OLED", variant_a(96, BLACK)),
                ("B line OLED", variant_b(96)), ("C mono", variant_c(96))]
    cell, label_h = 120, 28
    sheet = Image.new("RGB", (cell * 4, label_h + cell * 2 + 20), WHITE)
    d = ImageDraw.Draw(sheet)
    try:
        font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf", 13)
        small = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf", 11)
    except Exception:
        font = small = ImageFont.load_default()
    for i, (name, img96) in enumerate(variants):
        x = i * cell
        d.text((x + 6, 6), name, fill=(0, 0, 0), font=small)
        for row, px in enumerate((96, 48)):
            y = label_h + row * cell
            # checker-ish: 96 on charcoal, 48 on white, to test both
            bg = CHARCOAL if row == 0 else WHITE
            sheet.paste(Image.new("RGB", (cell, cell), bg), (x, y))
            small_img = img96.resize((px, px), Image.LANCZOS)
            sheet.paste(small_img, (x + (cell - px) // 2, y + (cell - px) // 2),
                        small_img if small_img.mode == "RGBA" else None)
            d.text((x + 6, y + cell - 16), f"{px}px", fill=(255, 255, 255) if row == 0 else (0, 0, 0), font=small)
    save(sheet, f"{OUT}/legibility-check.png")

if __name__ == "__main__":
    main()
