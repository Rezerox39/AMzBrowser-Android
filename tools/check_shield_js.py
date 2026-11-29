#!/usr/bin/env python3
"""Parse the JavaScript injected by ShieldInjector with node --check."""
from pathlib import Path
import re
import subprocess
import sys
import tempfile

SOURCE = Path("app/src/main/java/com/amz/browser/shield/ShieldInjector.kt")
PATTERN = re.compile(
    r'(?:private\s+)?const\s+val\s+(\w*SCRIPT)\s*=\s*"""(.*?)"""',
    re.DOTALL,
)


def main() -> int:
    text = SOURCE.read_text(encoding="utf-8")
    scripts = {name: body for name, body in PATTERN.findall(text)}
    if not scripts:
        print("No injected scripts found", file=sys.stderr)
        return 1

    with tempfile.TemporaryDirectory(prefix="amz-js-check-") as tmp:
        for name, body in scripts.items():
            path = Path(tmp) / f"{name}.js"
            path.write_text(body, encoding="utf-8")
            result = subprocess.run(
                ["node", "--check", str(path)],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            if result.returncode != 0:
                print(f"{name}: invalid JavaScript", file=sys.stderr)
                print(result.stderr, file=sys.stderr)
                return result.returncode
    print(f"Checked {len(scripts)} injected script(s): {', '.join(sorted(scripts))}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
