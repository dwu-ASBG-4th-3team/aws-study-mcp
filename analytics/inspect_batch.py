"""Offline only: inspect a downloaded batch-state file. Never invoke AWS."""

import json
import sys
from datetime import UTC, datetime
from pathlib import Path

from pipeline.recovery import inspect

if __name__ == "__main__":
    print(
        json.dumps(
            inspect(json.loads(Path(sys.argv[1]).read_bytes()), datetime.now(UTC))
        )
    )
