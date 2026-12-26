"""Build ../../program.flat.hex from the generator in this folder.

    python3 -B work/plutus-ml-dsa-44/src/gen/build.py        (from the repository root)

Needs the judge built (challenges/plutus-ml-dsa-44/setup.sh) and Python 3, standard library
only. The generator writes the program as textual untyped Plutus Core; the judge's own importer
(`uplc-judge import`) encodes it as flat and writes the hex file.
"""
import json
import os
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from u import lam, program          # noqa: E402
import verify                       # noqa: E402


def main():
    root = os.path.abspath(os.path.join(HERE, "..", "..", "..", ".."))
    judge = os.path.join(root, "challenges", "plutus-ml-dsa-44", "judge", "bin", "uplc-judge")
    out = os.path.abspath(os.path.join(HERE, "..", "..", "program.flat.hex"))
    p, body = verify.verifier()
    text = program(p.wrap(lam(["pk", "msg", "sig"], body)))
    with tempfile.NamedTemporaryFile("w", suffix=".uplc", delete=False) as f:
        f.write(text)
        path = f.name
    try:
        r = subprocess.run([judge, "import", path, "--out", out], capture_output=True, text=True)
        info = json.loads(r.stdout or r.stderr)
    finally:
        os.unlink(path)
    if not info.get("ok"):
        sys.exit(f"the judge refused the program: {info}")
    print(f"wrote {out}: {info['script_bytes']} bytes of flat")


if __name__ == "__main__":
    main()
