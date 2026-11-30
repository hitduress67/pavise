"""Find an on-screen node by its visible text and print "x y" for its centre.

Used by the emulator smoke test: `adb shell am start-foreground-service` cannot reach a
service that is correctly declared `exported="false"`, so the test has to drive the real
UI — which is a better test anyway, because it exercises the button the user presses.

    python3 scripts/find_node.py window_dump.xml "Start recording"
"""
import re
import sys

xml_path, needle = sys.argv[1], sys.argv[2]

try:
    xml = open(xml_path, encoding="utf-8", errors="replace").read()
except OSError as e:
    sys.exit(f"cannot read {xml_path}: {e}")

best = None
for node in re.findall(r"<node\b[^>]*>", xml):
    def attr(name):
        m = re.search(rf'{name}="([^"]*)"', node)
        return m.group(1) if m else ""

    label = attr("text") or attr("content-desc")
    if needle.lower() not in label.lower():
        continue
    bounds = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node)
    if not bounds:
        continue
    x1, y1, x2, y2 = (int(g) for g in bounds.groups())
    area = max(0, x2 - x1) * max(0, y2 - y1)
    if area == 0:
        continue
    # Prefer the largest hit area: labels and buttons often both match a substring.
    if best is None or area > best[0]:
        best = (area, (x1 + x2) // 2, (y1 + y2) // 2, label)

if best is None:
    sys.exit(1)

print(f"{best[1]} {best[2]}")
