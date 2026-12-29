"""Verify that each isolated production module compiles with only java.base."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
MODULES = ("pact-spi", "pact-core-api", "pact-postgresql-policy")


def main():
    home = os.environ.get("JAVA_HOME")
    javac = str(Path(home) / "bin" / "javac") if home else "javac"
    for module in MODULES:
        sources = sorted((ROOT / module / "src/main/java").rglob("*.java"))
        with tempfile.TemporaryDirectory() as output:
            subprocess.run(
                [javac, "--release", "21", "--limit-modules", "java.base",
                 "-encoding", "UTF-8", "-proc:none", "-classpath", output,
                 "-d", output, *map(str, sources)],
                check=True,
            )
        print(f"{module} compiled independently with java.base")


if __name__ == "__main__":
    main()
