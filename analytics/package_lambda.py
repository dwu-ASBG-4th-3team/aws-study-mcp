"""Build one ZIP with three handlers, then test an isolated extraction offline."""

import argparse
import hashlib
import importlib.metadata
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
BUILD = HERE.parent / "build" / "analytics"
VERIFY = """
from importlib import import_module
from pathlib import Path
import sys
sys.path.insert(0, str(Path.cwd()))
import boto3,botocore
from pipeline.core import client
from pipeline.query import SQL
from zoneinfo import ZoneInfo
assert SQL and ZoneInfo("Asia/Seoul")
for name in ("start","check","result"):
    assert callable(getattr(import_module("pipeline.handlers"),name))
from unittest.mock import patch
from pipeline import handlers
with patch.object(handlers.Runtime,"environment",return_value=object()), patch.object(handlers.recovery,"scan",return_value={"repaired":0}) as scan:
    assert handlers.check({"eventType":"ANALYTICS_BATCH_RECOVERY_CHECK"},None)=={"repaired":0}
    scan.assert_called_once()
assert boto3.__version__ == botocore.__version__ == "1.45.3"
assert client("s3").meta.config.retries["total_max_attempts"]==3
for service,operation,fields in [
    ("s3","PutObject",{"IfMatch","IfNoneMatch"}),
    ("scheduler","CreateSchedule",{"ClientToken","ActionAfterCompletion"}),
    ("glue","UpdateTable",{"VersionId"}),
    ("dynamodb","ExportTableToPointInTime",{"ClientToken","ExportTime"}),
    ("athena","StartQueryExecution",{"ClientRequestToken","ResultReuseConfiguration"}),
]:
    shape=client(service).meta.service_model.operation_model(operation).input_shape
    assert fields.issubset(shape.members)
print("Verified three handlers, recovery routing, SQL, time zones and SDK models")
"""


def package(deps=None):
    if sys.version_info[:2] != (3, 13):
        raise RuntimeError("Build with Python 3.13")
    BUILD.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=BUILD) as folder:
        temp = Path(folder)
        stage = temp / "stage"
        requirements = HERE / "requirements.txt"
        if deps:
            shutil.copytree(
                deps, stage, ignore=shutil.ignore_patterns("__pycache__", "*.pyc")
            )
        else:
            subprocess.run(
                [
                    sys.executable,
                    "-m",
                    "pip",
                    "install",
                    "--no-compile",
                    "--only-binary=:all:",
                    "--platform",
                    "manylinux2014_x86_64",
                    "--python-version",
                    "3.13",
                    "--target",
                    str(stage),
                    "-r",
                    str(requirements),
                ],
                check=True,
            )
        installed = {
            d.metadata["Name"].lower() + "==" + d.version
            for d in importlib.metadata.distributions(path=[str(stage)])
        }
        if installed != set(requirements.read_text().splitlines()):
            raise RuntimeError("Dependency lock mismatch")
        for dist in importlib.metadata.distributions(path=[str(stage)]):
            wheel = dist.read_text("WHEEL") or ""
            if "root-is-purelib: true" not in wheel.lower() or "-none-any" not in wheel:
                raise RuntimeError("Expected platform-independent dependencies")
        for name in ("build_results.py", "extract.sql"):
            shutil.copyfile(HERE / name, stage / name)
        (stage / "pipeline").mkdir()
        for source in (HERE / "pipeline").glob("*.py"):
            shutil.copyfile(source, stage / "pipeline" / source.name)
        archive = temp / "analytics-lambda.zip"
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
            for f in sorted(stage.rglob("*")):
                if f.is_file():
                    key = f.relative_to(stage).as_posix()
                    if key.startswith(("bin/", "Scripts/")):
                        continue
                    if f.suffix.lower() in {".exe", ".dll", ".pyd", ".so"}:
                        raise RuntimeError("Unexpected native binary")
                    if (
                        key.startswith(("tests/", ".aws/", "test_", "results/"))
                        or f.name == ".env"
                    ):
                        raise RuntimeError("Unexpected payload")
                    info = zipfile.ZipInfo(key)
                    info.create_system = 3
                    info.external_attr = 0o100644 << 16
                    z.writestr(
                        info,
                        f.read_bytes(),
                        compress_type=zipfile.ZIP_DEFLATED,
                    )
        extracted = temp / "verify"
        with zipfile.ZipFile(archive) as z:
            if any(entry.external_attr >> 16 != 0o100644 for entry in z.infolist()):
                raise RuntimeError("Unexpected Lambda file mode")
            z.extractall(extracted)
        env = {k: v for k, v in os.environ.items() if not k.startswith("AWS_")}
        env.update(
            AWS_EC2_METADATA_DISABLED="true",
            AWS_ACCESS_KEY_ID="mock",
            AWS_SECRET_ACCESS_KEY="mock",
            AWS_CONFIG_FILE=os.devnull,
            AWS_SHARED_CREDENTIALS_FILE=os.devnull,
            PYTHONTZPATH="",
        )
        subprocess.run(
            [sys.executable, "-I", "-S", "-B", "-c", VERIFY],
            cwd=extracted,
            env=env,
            check=True,
        )
        target = BUILD / archive.name
        archive.replace(target)
        print(
            target,
            target.stat().st_size,
            hashlib.sha256(target.read_bytes()).hexdigest(),
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--deps", type=Path, help="Clean dependency directory matching requirements.txt"
    )
    package(parser.parse_args().deps)
