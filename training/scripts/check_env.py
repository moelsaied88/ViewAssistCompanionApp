"""Reports what this machine offers for training: accelerator, CPU, RAM, disk and network.

    python scripts/check_env.py
"""

from __future__ import annotations

import os
import platform
import shutil
import sys
import urllib.request

from common import TRAINING_DIR

HOSTS = {
    "huggingface.co": "https://huggingface.co/api/datasets/binhpham/musan-music",
    "github.com (encoders, Piper generator)": "https://github.com/livekit/livekit-wakeword",
    "pypi.org": "https://pypi.org/simple/livekit-wakeword/",
}


def ram_gb() -> float | None:
    try:
        return os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") / 2**30
    except (ValueError, OSError, AttributeError):
        return None


def main() -> int:
    print(f"python      {sys.version.split()[0]} ({'ok' if sys.version_info >= (3, 12) else 'need 3.12+'})")
    print(f"platform    {platform.platform()} {platform.machine()}")
    print(f"cpu cores   {os.cpu_count()}")
    r = ram_gb()
    print(f"ram         {r:.0f} GB" if r else "ram         unknown")
    free = shutil.disk_usage(TRAINING_DIR).free / 2**30
    print(f"disk free   {free:.0f} GB ({'ok' if free >= 25 else 'need about 25 GB'})")
    try:
        import torch

        if torch.cuda.is_available():
            p = torch.cuda.get_device_properties(0)
            print(f"accelerator cuda: {p.name}, {p.total_memory / 2**30:.0f} GB")
        elif torch.backends.mps.is_available():
            print("accelerator mps (Apple silicon GPU)")
        else:
            print("accelerator none: CPU training would take days (see README)")
    except ImportError:
        print("accelerator unknown: torch is not installed (pip install -r requirements.txt)")
    for name, url in HOSTS.items():
        try:
            urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=10)
            print(f"network     {name}: reachable")
        except Exception as e:  # noqa: BLE001
            print(f"network     {name}: NOT reachable ({e})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
