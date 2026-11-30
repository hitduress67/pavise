"""Pixel-accurate mock of the Pavise main screen, for visual review before
implementing the same measurements in Java views."""
from PIL import Image, ImageDraw, ImageFont

W, H = 420, 940
S = 2
BG      = "#0F0D0C"
SURFACE = "#1A1715"
SURF2   = "#221E1C"
STROKE  = "#2E2926"
ACCENT  = "#E2622B"
TEXT    = "#EDE8E4"
DIM     = "#9A908A"

img = Image.new("RGB", (W * S, H * S), BG)
d = ImageDraw.Draw(img)


def font(sz, bold=False, mono=False):
    if mono:
        c = ["/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf"]
    elif bold:
        c = ["/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"]
    else:
        c = ["/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"]
    for f in c:
        try:
            return ImageFont.truetype(f, int(sz * S))
        except Exception:
            pass
    return ImageFont.load_default()


def rr(x, y, w, h, r, fill=None, outline=None, width=1):
    d.rounded_rectangle([x * S, y * S, (x + w) * S, (y + h) * S],
                        radius=r * S, fill=fill, outline=outline, width=max(1, int(width * S)))


def text(x, y, s, f, color=TEXT, anchor="la"):
    d.text((x * S, y * S), s, font=f, fill=color, anchor=anchor)


M = 18
CW = W - 2 * M
PAD = 18
IN = M + PAD
IW = CW - 2 * PAD


def segmented(x, y, w, items, sel, h=40):
    rr(x, y, w, h, 12, SURF2, STROKE, 1)
    seg = (w - 8) / len(items)
    for i, it in enumerate(items):
        sx = x + 4 + i * seg
        if i == sel:
            rr(sx, y + 4, seg - 4, h - 8, 9, ACCENT)
            text(sx + (seg - 4) / 2, y + h / 2, it, font(12, bold=True), "#FFFFFF", anchor="mm")
        else:
            text(sx + (seg - 4) / 2, y + h / 2, it, font(12), DIM, anchor="mm")


def section(y, title):
    text(M + 2, y, title, font(10, bold=True), DIM)
    return y + 26


y = 22
# ---------------- header
text(M, y, "PAVISE", font(25, bold=True), ACCENT)
text(W - M, y + 8, "v1.0", font(10), DIM, anchor="ra")
y += 44

# ---------------- status card
rr(M, y, CW, 118, 20, SURFACE, STROKE, 1)
d.ellipse([(IN) * S, (y + 18) * S, (IN + 12) * S, (y + 30) * S], fill=ACCENT)
text(IN + 20, y + 14, "RECORDING", font(11, bold=True), ACCENT)
text(M + CW - PAD, y + 14, "00:04:12", font(11), DIM, anchor="ra")
text(IN, y + 42, "Buffering the last 15 min", font(17, bold=True), TEXT)
text(IN, y + 70, "14 segments  ·  148 MB", font(12), DIM)
text(IN, y + 90, "2 rear / 2 front sensors", font(10), DIM)
y += 134

# ---------------- primary action
rr(M, y, CW, 56, 16, ACCENT)
text(W / 2, y + 28, "Stop recording", font(16, bold=True), "#FFFFFF", anchor="mm")
y += 76

# ---------------- recording section
y = section(y, "RECORDING")
CARD_H = 226
rr(M, y, CW, CARD_H, 20, SURFACE, STROKE, 1)
text(IN, y + 16, "Keep last", font(11), DIM)
segmented(IN, y + 34, IW, ["15 min", "30 min"], 0)
text(IN, y + 88, "Cameras", font(11), DIM)
segmented(IN, y + 106, IW, ["Back", "Both", "Front"], 1)
text(IN, y + 160, "Rear lens", font(11), DIM)
segmented(IN, y + 178, IW, ["Normal", "Wide"], 0, h=36)
y += CARD_H + 22

# ---------------- storage section
y = section(y, "STORAGE")
rr(M, y, CW, 150, 20, SURFACE, STROKE, 1)
text(IN, y + 14, "Saving to", font(11), DIM)
text(IN, y + 32, "Internal storage", font(15, bold=True), TEXT)
text(IN, y + 56, "Android/data/com.pavise.dashcam", font(9, mono=True), DIM)
text(IN, y + 70, "files/Dashcam", font(9, mono=True), DIM)
text(IN, y + 90, "62.4 GB free", font(11), DIM)
rr(IN, y + 108, IW, 32, 10, SURF2, STROKE, 1)
text(IN + IW / 2, y + 124, "Change location", font(12, bold=True), ACCENT, anchor="mm")
y += 150 + 22

# ---------------- files section
y = section(y, "RECORDINGS")
rr(M, y, CW, 118, 20, SURFACE, STROKE, 1)
text(IN, y + 14, "14 files  ·  148 MB", font(14, bold=True), TEXT)
text(IN, y + 38, "Newest: PAVISE_20261103_212530_back.mp4", font(9, mono=True), DIM)
rr(IN, y + 62, (IW - 10) / 2, 36, 11, SURF2, STROKE, 1)
text(IN + (IW - 10) / 4, y + 80, "Open folder", font(12, bold=True), ACCENT, anchor="mm")
rr(IN + (IW - 10) / 2 + 10, y + 62, (IW - 10) / 2, 36, 11, SURF2, STROKE, 1)
text(IN + (IW - 10) / 2 + 10 + (IW - 10) / 4, y + 80, "Copy path", font(12, bold=True), TEXT, anchor="mm")

img.resize((W, H), Image.LANCZOS).save("/home/ubuntu/pavise/branding/ui-mock.png")
print("ok")
