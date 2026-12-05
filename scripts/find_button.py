"""Find a dialog button by its exact text and print "x y" for its centre.

Used by the emulator smoke test for AlertDialog confirmations: `find_node.py`
matches by substring and prefers the largest node, so asking for "Move to
Trash" would tap the dialog's title ("Move this clip to Trash?") instead of
its button. Dialog buttons are android.widget.Button; the list rows and
titles are TextViews, so filtering on the class and matching the text exactly
picks the button and nothing else.

The match is case-insensitive: the Material alert theme uppercases button
text, so a "Rename clip" button appears in the tree as "RENAME CLIP".

    python3 scripts/find_button.py window_dump.xml "Move to Trash"
"""
import re
import sys

xml_path, needle = sys.argv[1], sys.argv[2]

try:
    xml = open(xml_path, encoding="utf-8", errors="replace").read()
except OSError as e:
    sys.exit(f"cannot read {xml_path}: {e}")

for node in re.findall(r"<node\b[^>]*>", xml):
    def attr(name):
        m = re.search(rf'{name}="([^"]*)"', node)
        return m.group(1) if m else ""

    if attr("class") != "android.widget.Button":
        continue
    # The Material alert theme uppercases button text ("RENAME CLIP" for a
    # "Rename clip" button), so compare case-insensitively.
    if attr("text").lower() != needle.lower():
        continue
    bounds = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node)
    if not bounds:
        continue
    x1, y1, x2, y2 = (int(g) for g in bounds.groups())
    if x2 <= x1 or y2 <= y1:
        continue
    print(f"{(x1 + x2) // 2} {(y1 + y2) // 2}")
    sys.exit(0)

sys.exit(1)
