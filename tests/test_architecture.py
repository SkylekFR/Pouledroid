"""Layering rules, checked on every test run so the architecture does not erode.

    domain          pure models + interfaces; imports nothing from pouledroid
    android         adapters (adb, emulator, SDK) implementing domain interfaces
    pool, journeys  use cases; depend on domain, never on android/server/cli
    sessions, apk   use cases glue
    server, cli     entry points; the only places allowed to know everything
"""

import ast
from pathlib import Path

PKG = Path(__file__).parent.parent / "pouledroid"

# package -> pouledroid subpackages/modules it must NOT import
FORBIDDEN = {
    "domain": {"android", "pool", "journeys", "sessions", "server", "cli", "setup", "apk", "client", "config"},
    "journeys": {"android", "server", "cli", "setup", "pool", "sessions"},
    "pool": {"android", "journeys", "server", "cli", "setup", "sessions"},
    "android": {"journeys", "server", "cli", "sessions"},
    "sessions": {"android", "server", "cli"},
    "apk": {"android", "server", "cli", "journeys"},
    "server": {"cli"},
}
THIRD_PARTY_FORBIDDEN = {
    "domain": {"mcp", "uvicorn", "starlette", "yaml", "PIL"},
    "journeys": {"mcp", "uvicorn", "starlette"},
    "pool": {"mcp", "uvicorn", "starlette"},
}


def imports_of(path: Path) -> set[str]:
    """pouledroid-relative top-level names imported by a module (relative or absolute)."""
    rel_parts = path.relative_to(PKG).with_suffix("").parts
    out = set()
    for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
        if isinstance(node, ast.ImportFrom):
            if node.level:  # relative: resolve against the module's package
                base = list(rel_parts[:-1])[: len(rel_parts) - node.level]
                target = base + (node.module.split(".") if node.module else [])
                if target:
                    out.add(target[0])
                else:
                    out.update(a.name for a in node.names)
            elif node.module and node.module.startswith("pouledroid."):
                out.add(node.module.split(".")[1])
            elif node.module:
                out.add("ext:" + node.module.split(".")[0])
        elif isinstance(node, ast.Import):
            for a in node.names:
                out.add(a.name.split(".")[1] if a.name.startswith("pouledroid.") else "ext:" + a.name.split(".")[0])
    return out


def modules_of(layer: str):
    p = PKG / layer
    return sorted(p.rglob("*.py")) if p.is_dir() else [PKG / f"{layer}.py"]


def test_layers_respect_dependency_rules():
    violations = []
    for layer, forbidden in FORBIDDEN.items():
        for mod in modules_of(layer):
            bad = imports_of(mod) & forbidden
            ext_bad = {i[4:] for i in imports_of(mod) if i.startswith("ext:")} & THIRD_PARTY_FORBIDDEN.get(layer, set())
            if bad or ext_bad:
                violations.append(f"{mod.relative_to(PKG)} imports {sorted(bad | ext_bad)}")
    assert not violations, "layering violations:\n" + "\n".join(violations)


def test_only_android_layer_talks_adb():
    for mod in PKG.rglob("*.py"):
        if "android" in mod.parts:
            continue
        src = mod.read_text(encoding="utf-8")
        assert "input tap" not in src and "uiautomator dump" not in src, \
            f"{mod.relative_to(PKG)} contains adb command strings; use the Device interface"
