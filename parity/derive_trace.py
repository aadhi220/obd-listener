"""Every derived value each event of a recording produces, one JSON line per event that produced any.

    python parity/derive_trace.py FILE

The Rust side prints the same with `obd-listener dev derive FILE`; parity/run.py diffs the two.
"""
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from obddash.channels import Derived  # noqa: E402
from obddash.sources import load_recording_abs  # noqa: E402


def main(path: str) -> int:
    try:
        _, ev = load_recording_abs(Path(path))
    except Exception as e:
        print(json.dumps({"error": str(e)}))
        return 1
    vals, d = {}, Derived()
    out = sys.stdout
    for i, (t, c, v) in enumerate(ev):
        vals[c] = (v, t)
        try:
            res = d.compute(vals, {c}, t)
        except Exception as e:  # the Python server's replay thread dies here too
            out.write(json.dumps({"i": i, "python_error": repr(e)}) + "\n")
            return 3
        if not res:
            continue
        for k, x in res.items():
            vals[k] = (x, t)
        out.write(json.dumps({"i": i, "t": t, "out": res}) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1]))
