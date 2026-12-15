"""Getting an APK onto a device, from a path on the server, a URL, or uploaded bytes."""

from __future__ import annotations

import asyncio
import base64
import tempfile
import urllib.request
from dataclasses import dataclass
from pathlib import Path

from .domain.device import Device

MAX_APK_BYTES = 512 * 1024 * 1024


@dataclass(frozen=True)
class ApkSource:
    server_path: str | None = None
    url: str | None = None
    base64_data: str | None = None

    @classmethod
    def of(cls, server_path: str | None = None, url: str | None = None,
           base64_data: str | None = None, required: bool = True) -> "ApkSource | None":
        given = sum(v is not None for v in (server_path, url, base64_data))
        if given == 0 and not required:
            return None
        if given != 1:
            raise ValueError("give exactly one APK source: a server path, a URL or base64 data")
        if url is not None and not url.startswith(("http://", "https://")):
            raise ValueError("APK url must be http(s)")
        return cls(server_path, url, base64_data)


class ApkInstaller:
    def __init__(self, work_dir: Path | None = None):
        self.work_dir = work_dir if work_dir and work_dir.is_dir() else None

    async def install(self, device: Device, source: ApkSource, grant_permissions: bool = True) -> str:
        with tempfile.TemporaryDirectory(dir=self.work_dir) as td:
            apk = await self._materialize(source, Path(td))
            return await device.install(apk, grant_permissions)

    async def _materialize(self, source: ApkSource, tmp: Path) -> Path:
        if source.server_path:
            apk = Path(source.server_path)
            if not apk.is_file():
                raise ValueError(f"{apk} not found on the server")
            return apk
        apk = tmp / "upload.apk"
        if source.url:
            await asyncio.to_thread(_download, source.url, apk)
        else:
            apk.write_bytes(base64.b64decode(source.base64_data or "", validate=True))
        return apk


def _download(url: str, dest: Path) -> None:
    with urllib.request.urlopen(url, timeout=120) as resp, open(dest, "wb") as f:
        total = 0
        while chunk := resp.read(1 << 20):
            total += len(chunk)
            if total > MAX_APK_BYTES:
                raise ValueError("APK larger than 512 MB")
            f.write(chunk)
