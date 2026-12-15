import os
import socket
import stat
import zipfile
from pathlib import Path

import pytest

from pouledroid import platforms
from pouledroid.android import sdk as sdkmod
from pouledroid.config import load_config
from pouledroid.domain.errors import SetupError
from pouledroid.setup import local


class Harness:
    """Stands in for sdkmanager/avdmanager, the download, Java and the snapshot boot."""

    def __init__(self, tmp_path):
        self.tmp = tmp_path
        self.calls: list[list[str]] = []
        self.downloads: list[str] = []
        self.java: str | None = str(tmp_path / "jdk")

    def run(self, argv, env, stdin="", what=""):
        self.calls.append([str(a) for a in argv])
        if "avdmanager" in str(argv[0]):
            avd_home = Path(env["ANDROID_AVD_HOME"])
            (avd_home / "pouledroid-base.avd").mkdir(parents=True)
            (avd_home / "pouledroid-base.ini").write_text("path=x\n")
            (avd_home / "pouledroid-base.avd" / "config.ini").write_text("hw.ramSize=1536\nhw.keyboard=no\n")
        return ""

    def fetch(self, url, dest):
        self.downloads.append(url)
        with zipfile.ZipFile(dest, "w") as z:
            for tool in ("sdkmanager", "avdmanager"):
                z.writestr(f"cmdline-tools/bin/{tool}", "")

    async def prepare(self, cfg):
        cfg.snapshot_dir.mkdir(parents=True)

    def setup(self, opts):
        return local.setup(opts, run=self.run, fetch=self.fetch, find_java=lambda: self.java,
                           prepare_snapshot=self.prepare)


@pytest.fixture
def fake_sdk(tmp_path, monkeypatch):
    """An SDK with adb, emulator and a system image, but no AVD and no cmdline-tools yet."""
    sdk = tmp_path / "sdk"
    for rel in ("platform-tools/adb", "emulator/emulator"):
        p = Path(platforms.exe(sdk / rel))
        p.parent.mkdir(parents=True)
        p.write_text("")
    (sdk / "system-images" / "android-34" / "google_apis" / platforms.system_image_abi()).mkdir(parents=True)
    monkeypatch.setenv("POULEDROID_HOME", str(tmp_path / "home"))
    return sdk, Harness(tmp_path)


def test_first_run_sets_everything_up(fake_sdk):
    sdk, h = fake_sdk
    cfg = h.setup(local.LocalOptions(sdk=str(sdk), memory_mb=3072, max_emulators="3"))
    assert cfg.host == "127.0.0.1" and cfg.token == ""
    assert Path(cfg.sdk_root) == sdk  # Windows paths survive the TOML round trip
    assert cfg.capacity() == 3 and cfg.memory_mb == 3072
    assert [c for c in h.calls if "avdmanager" in c[0]]  # AVD created
    assert not [c for c in h.calls if "sdkmanager" in c[0]]  # packages already installed
    assert len(h.downloads) == 1 and "commandlinetools-" in h.downloads[0]  # for avdmanager
    ini = (Path(cfg.avd_home) / "pouledroid-base.avd" / "config.ini").read_text()
    assert "hw.ramSize=3072" in ini and "hw.keyboard=yes" in ini and ini.count("hw.keyboard") == 1
    assert cfg.snapshot_dir.exists()


def test_second_run_reuses_config(fake_sdk):
    sdk, h = fake_sdk
    h.setup(local.LocalOptions(sdk=str(sdk)))
    n = len(h.calls)
    cfg = h.setup(local.LocalOptions(sdk="/somewhere/else", api=99))
    assert len(h.calls) == n  # nothing reinstalled, existing AVD kept
    assert Path(cfg.sdk_root) == sdk


def test_missing_image_is_installed(fake_sdk):
    sdk, h = fake_sdk
    h.setup(local.LocalOptions(sdk=str(sdk), api=35))
    installs = [c for c in h.calls if "sdkmanager" in c[0] and "--install" in c]
    assert installs and any(a.startswith("system-images;android-35;google_apis;") for a in installs[0])


def test_no_java_gives_a_clear_error(fake_sdk):
    sdk, h = fake_sdk
    h.java = None
    with pytest.raises(SetupError, match="Java"):
        h.setup(local.LocalOptions(sdk=str(sdk)))


@pytest.mark.skipif(platforms.IS_WINDOWS, reason="no Unix permissions on Windows")
def test_zip_extraction_keeps_exec_bit(tmp_path):
    zf = tmp_path / "t.zip"
    with zipfile.ZipFile(zf, "w") as z:
        info = zipfile.ZipInfo("cmdline-tools/bin/sdkmanager")
        info.external_attr = (0o755 | stat.S_IFREG) << 16
        z.writestr(info, "#!/bin/sh\n")
    sdkmod.extract_zip(zf, tmp_path / "out")
    assert os.access(tmp_path / "out" / "cmdline-tools" / "bin" / "sdkmanager", os.X_OK)


def test_platform_helpers():
    assert platforms.total_ram_mb() > 0
    assert platforms.system_image_abi() in ("x86_64", "arm64-v8a")
    name = platforms.exe("emulator")
    assert name.endswith(".exe") == platforms.IS_WINDOWS
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    s.listen()
    try:
        assert platforms.port_in_use(s.getsockname()[1])
    finally:
        s.close()


def test_server_config_written_by_install_sh_still_loads(tmp_path):
    p = tmp_path / "c.toml"
    p.write_text('host = "0.0.0.0"\ntoken = "t"\nmax_emulators = "auto"\nmin_warm = 1\n')
    cfg = load_config(p)
    assert cfg.capacity() >= 1
