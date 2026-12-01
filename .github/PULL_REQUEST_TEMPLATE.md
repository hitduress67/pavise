## What changed

## How it was verified

State what was measured: a pulled clip inspected with ffprobe, pixel
variance from the preview, a CI assertion, or a named log line. If
something is still unverified, say so here.

## Checklist

- [ ] `(cd core && cargo test --release)`, `check_symbols.py` and
  `scripts/check_jni.py` pass
- [ ] No new runtime dependency, and no background network added
- [ ] Docs updated if the change affects what the app does
- [ ] One idea per commit, short imperative subjects
