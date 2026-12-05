"""Find the text field in a dialog and print "x y" for its centre.

Used by the emulator smoke test for the rename dialog: the field's text is
the clip's name, but the test must not assume which clip the first row holds
(the newest file by `ls -t` and the first row by lastModified can disagree
when two segments share a millisecond, so looking the name up from the disk
is flaky). The dialog has exactly one EditText, so finding it by class is
enough — the test then appends a suffix and confirms, and verifies the
renamed file on disk.

    python3 scripts/find_edit.py window_dump.xml
"""
import re
import sys

xml_path = sys.argv[1]

try:
    xml = open(xml_path, encoding="utf-8", errors="replace").read()
except OSError as e:
    sys.exit(f"cannot read {xml_path}: {e}")

for node in re.findall(r"<node\b[^>]*>", xml):
    def attr(name):
        m = re.search(rf'{name}="([^"]*)"', node)
        return m.group(1) if m else ""

    if attr("class") != "android.widget.EditText":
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
