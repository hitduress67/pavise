"""Generate all Pavise launcher icon variants.

  classic        filled rust shield + iris (original)
  arctic         Arcticons-style thin line art, transparent, white strokes
  arctic_dark    same line art on a dark rounded tile (dark theme)
"""
import math
import os
from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(ROOT, "app/src/main/res")
BRANDING = os.path.join(ROOT, "branding")
S = 2048

CHARCOAL = (18, 16, 15, 255)
RUST = (226, 98, 43, 255)
RUST_DK = (140, 52, 18, 255)
BONE = (237, 232, 228, 255)
WHITE = (255, 255, 255, 255)


def shield(w, h, inset=0.0):
    """Crest silhouette: wide shoulders, chamfered lower corners, short point."""
    x0, x1 = 0.145 + inset, 0.855 - inset
    top, side = 0.165 + inset, 0.615
    chamf, tip = 0.775, 0.855 - inset
    cx = 0.5
    return [(x * w, y * h) for x, y in [
        (x0, top), (x1, top), (x1, side),
        (x1 - (x1 - cx) * 0.42, chamf), (cx, tip),
        (x0 + (cx - x0) * 0.42, chamf), (x0, side),
    ]]


def rounded_mask(size, ratio=0.22):
    m = Image.new("L", (size, size), 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, size - 1, size - 1],
                                        radius=int(size * ratio), fill=255)
    return m


def classic():
    img = Image.new("RGBA", (S, S), CHARCOAL)
    d = ImageDraw.Draw(img)
    for y in range(S):
        t = abs(y / S - 0.35)
        f = max(0.0, 1 - t * 1.8)
        d.line([(0, y), (S, y)],
               fill=(int(18 + 16 * f), int(16 + 12 * f), int(15 + 10 * f), 255))
    d.polygon(shield(S, S), fill=RUST)
    rim = shield(S, S)
    d.line(rim + [rim[0]], fill=RUST_DK, width=int(S * 0.016), joint="curve")
    cx, cy = S * 0.5, S * 0.455
    r_out, ring = S * 0.175, int(S * 0.034)
    d.ellipse([cx - r_out, cy - r_out, cx + r_out, cy + r_out], outline=BONE, width=ring)
    r_in, hexr = r_out - ring * 0.6, (r_out - ring * 0.6) * 0.52
    for i in range(6):
        a0, a1 = math.radians(i * 60), math.radians(i * 60 + 60)
        p1 = (cx + hexr * math.cos(a0), cy + hexr * math.sin(a0))
        p2 = (cx + hexr * math.cos(a1), cy + hexr * math.sin(a1))
        ang = math.radians(i * 60 + 30)
        p3 = (cx + r_in * math.cos(ang), cy + r_in * math.sin(ang))
        d.line([p1, p3], fill=BONE, width=int(S * 0.018))
        d.line([p1, p2], fill=BONE, width=int(S * 0.018))
    d.polygon([(cx + hexr * 0.62 * math.cos(math.radians(i * 60 + 30)),
                cy + hexr * 0.62 * math.sin(math.radians(i * 60 + 30))) for i in range(6)],
              fill=RUST_DK)
    out = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    out.paste(img, (0, 0), rounded_mask(S))
    return out


def line_art(stroke, stroke_w_ratio=0.028):
    """Arcticons-style: shield outline + an unmistakable lens.

    The previous version drew six radial ticks between two rings, which reads as a
    **gear** at launcher size — teeth on a hub. An inscribed hexagon plus a filled
    pupil reads as an aperture/eye, which is what a camera is.
    """
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    w = max(2, int(S * stroke_w_ratio))

    pts = shield(S, S, inset=0.045)
    d.line(pts + [pts[0]], fill=stroke, width=w, joint="curve")

    cx, cy = S * 0.5, S * 0.445
    r = S * 0.152
    d.ellipse([cx - r, cy - r, cx + r, cy + r], outline=stroke, width=w)

    # Iris: hexagon inscribed in the lens, rotated so a flat edge faces up.
    hexr = r * 0.64
    hexpts = [
        (cx + hexr * math.cos(math.radians(60 * i + 30)),
         cy + hexr * math.sin(math.radians(60 * i + 30)))
        for i in range(6)
    ]
    d.line(hexpts + [hexpts[0]], fill=stroke, width=w, joint="curve")

    ri = r * 0.17
    d.ellipse([cx - ri, cy - ri, cx + ri, cy + ri], fill=stroke)
    return img


def arctic():
    """Transparent outline art. Dark strokes, because a transparent icon is only ever
    seen over the launcher wallpaper: white lines vanish on a light one, and the
    charcoal-tile variant already covers dark wallpapers."""
    return line_art((26, 23, 22, 255))


def arctic_dark():
    """Line art on a dark tile so it reads on light wallpapers."""
    tile = Image.new("RGBA", (S, S), CHARCOAL)
    d = ImageDraw.Draw(tile)
    for y in range(S):
        t = abs(y / S - 0.4)
        f = max(0.0, 1 - t * 1.6)
        d.line([(0, y), (S, y)],
               fill=(int(14 + 10 * f), int(13 + 9 * f), int(12 + 8 * f), 255))
    masked = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    masked.paste(tile, (0, 0), rounded_mask(S))
    masked.alpha_composite(line_art((238, 233, 229, 255)))
    return masked


def main():
    variants = {
        "ic_launcher_classic": classic(),
        "ic_launcher_arctic": arctic(),
        "ic_launcher_arctic_dark": arctic_dark(),
    }
    densities = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for name, master in variants.items():
        for bucket, px in densities.items():
            d = os.path.join(OUT, f"mipmap-{bucket}")
            os.makedirs(d, exist_ok=True)
            master.resize((px, px), Image.LANCZOS).save(os.path.join(d, f"{name}.png"))
        print("wrote", name)

    os.makedirs(BRANDING, exist_ok=True)
    for name, master in variants.items():
        master.resize((512, 512), Image.LANCZOS).save(
            os.path.join(BRANDING, f"{name}-512.png"))
    print("branding written")

    # Contact sheet on BOTH a light and a dark viewer, because white line art is
    # invisible on a light background and would pass review by default.
    tiles = []
    for bg in [(255, 255, 255, 255), (18, 16, 15, 255)]:
        for name, master in variants.items():
            t = Image.new("RGBA", (256, 256), bg)
            t.alpha_composite(master.resize((224, 224), Image.LANCZOS), (16, 16))
            tiles.append(t)
    sheet = Image.new("RGBA", (256 * len(variants), 256 * 2), (128, 128, 128, 255))
    for i, t in enumerate(tiles):
        sheet.paste(t, ((i % len(variants)) * 256, (i // len(variants)) * 256))
    sheet.save(os.path.join(BRANDING, "icon-sheet.png"))
    print("icon sheet written (row 1 light, row 2 dark)")


if __name__ == "__main__":
    main()
