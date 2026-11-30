"""Generate the Pavise launcher icon: a shield containing a camera iris."""
import math
import os
from PIL import Image, ImageDraw

OUT = "/home/ubuntu/pavise/app/src/main/res"
S = 1024  # supersampled master

CHARCOAL = (18, 16, 15, 255)
CHARCOAL_LT = (32, 29, 27, 255)
RUST = (226, 98, 43, 255)
RUST_DK = (140, 52, 18, 255)
BONE = (237, 232, 228, 255)


def shield_polygon(w, h, inset=0.0):
    x0, x1 = 0.185 + inset, 0.815 - inset
    top, mid, tip = 0.145 + inset, 0.575, 0.885 - inset
    pts = [(x0, top), (x1, top), (x1, mid), (0.5, tip), (x0, mid)]
    return [(x * w, y * h) for x, y in pts]


def rounded_mask(size, radius_ratio=0.22):
    m = Image.new("L", (size, size), 0)
    ImageDraw.Draw(m).rounded_rectangle(
        [0, 0, size - 1, size - 1], radius=int(size * radius_ratio), fill=255)
    return m


def build_master():
    img = Image.new("RGBA", (S, S), CHARCOAL)
    d = ImageDraw.Draw(img)

    # soft warm vignette so the flat charcoal doesn't read as dead black
    for y in range(S):
        t = abs(y / S - 0.35)
        f = max(0.0, 1 - t * 1.8)
        d.line([(0, y), (S, y)],
               fill=(int(18 + 16 * f), int(16 + 12 * f), int(15 + 10 * f), 255))

    # shield: solid rust, darker rim
    d.polygon(shield_polygon(S, S), fill=RUST)
    rim = shield_polygon(S, S)
    d.line(rim + [rim[0]], fill=RUST_DK, width=int(S * 0.016), joint="curve")

    # ---- iris ----
    cx, cy = S * 0.5, S * 0.455
    r_out = S * 0.175
    ring_w = int(S * 0.034)

    # outer ring
    d.ellipse([cx - r_out, cy - r_out, cx + r_out, cy + r_out],
              outline=BONE, width=ring_w)

    # six blades: chords that pass tangentially, leaving a hexagonal pupil
    r_in = r_out - ring_w * 0.6
    hexr = r_in * 0.52
    for i in range(6):
        a0 = math.radians(i * 60)
        a1 = math.radians(i * 60 + 60)
        p1 = (cx + hexr * math.cos(a0), cy + hexr * math.sin(a0))
        p2 = (cx + hexr * math.cos(a1), cy + hexr * math.sin(a1))
        # extend each hex edge out to the ring on one side -> iris blade look
        ang = math.radians(i * 60 + 30)
        p3 = (cx + r_in * math.cos(ang), cy + r_in * math.sin(ang))
        d.line([p1, p3], fill=BONE, width=int(S * 0.018))
        d.line([p1, p2], fill=BONE, width=int(S * 0.018))

    # pupil
    d.polygon([(cx + hexr * 0.62 * math.cos(math.radians(i * 60 + 30)),
                cy + hexr * 0.62 * math.sin(math.radians(i * 60 + 30)))
               for i in range(6)], fill=RUST_DK)

    mask = rounded_mask(S)
    out = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


def main():
    master = build_master()
    for bucket, px in {"mdpi": 48, "hdpi": 72, "xhdpi": 96,
                       "xxhdpi": 144, "xxxhdpi": 192}.items():
        d = os.path.join(OUT, f"mipmap-{bucket}")
        os.makedirs(d, exist_ok=True)
        master.resize((px, px), Image.LANCZOS).save(os.path.join(d, "ic_launcher.png"))
        print("wrote", bucket, px)

    os.makedirs("/home/ubuntu/pavise/branding", exist_ok=True)
    master.resize((512, 512), Image.LANCZOS).save("/home/ubuntu/pavise/branding/pavise-512.png")
    master.resize((192, 192), Image.LANCZOS).save("/home/ubuntu/pavise/branding/pavise-192.png")
    master.save("/home/ubuntu/pavise/branding/pavise-1024.png")
    print("branding written")


if __name__ == "__main__":
    main()
