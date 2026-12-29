"""Build the standalone export tool from the lib/ and plugins/ of a matching PACT distribution."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent
MAIN = "io.github.pactproject.postgresql.client.Adopt"


def build(dist, output):
    jdk = Path(os.environ["JAVA_HOME"]) / "bin" if "JAVA_HOME" in os.environ else Path()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        bundle = work / "pact-adopt-postgresql"
        lib = bundle / "lib"
        lib.mkdir(parents=True)
        for folder, artifacts in {
            "lib": ["pact-api", "pact-spi", "pact-postgresql-policy", "postgresql", "slf4j-api",
                    "slf4j-simple", "jackson-annotations", "jackson-core", "jackson-databind",
                    "jackson-dataformat-yaml", "snakeyaml"],
            "plugins": ["pact-kubernetes", "pact-postgresql"],
        }.items():
            for artifact in artifacts:
                version = "2." if artifact.startswith("jackson-") else "[0-9]"
                jars = list((dist / folder).glob(f"{artifact}-{version}*.jar"))
                if len(jars) != 1:
                    raise RuntimeError(f"Expected one {artifact} JAR in {dist / folder}, found {len(jars)}")
                shutil.copyfile(jars[0], lib / jars[0].name)
        classes = work / "classes"
        subprocess.run([jdk / "javac", "--enable-preview", "--release", "21", "-cp", lib / "*",
                        "-d", classes, *sorted(ROOT.glob("*.java"))], check=True)
        paths = " ".join("lib/" + jar.name for jar in sorted(lib.glob("*.jar")))
        manifest = work / "MANIFEST.MF"
        manifest.write_text(f"Main-Class: {MAIN}\nClass-Path: {paths}\n", encoding="utf-8")
        subprocess.run([jdk / "jar", "--create", "--file", bundle / "adopt.jar",
                        "--manifest", manifest, "-C", classes, "."], check=True)
        shutil.copyfile(ROOT / "README.md", bundle / "README.md")
        shutil.copytree(bundle, output)
        shutil.make_archive(str(output), "zip", work, bundle.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dist", type=Path)
    parser.add_argument("output", type=Path, help="New directory for adopt.jar and lib/")
    args = parser.parse_args()
    build(args.dist.resolve(), args.output.resolve())
