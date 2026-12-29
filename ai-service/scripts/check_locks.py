"""
Stdlib-only validator for DocuMind AI's ai-service dependency lockfiles.

What this script verifies:
  1. Required generation metadata headers are present in requirements.lock and requirements-dev.lock.
  2. Source SHA-256 headers match the current requirements.txt and requirements-dev.txt files,
     and runtime-lock-sha256 in requirements-dev.lock matches requirements.lock.
  3. Both lockfiles declare matching 'python-version' and 'torch-cpu-version' metadata and exact
     expected 'source-file' values ('requirements.txt' / 'requirements-dev.txt').
  4. The two exact platform-specific PyTorch CPU wheel filenames and SHA-256 hashes are declared
     accurately in requirements.lock (Windows x64 and Linux x86_64).
  5. Every entry uses exact '==' pinning with at least one valid '--hash=sha256:<64-hex>' line.
  6. No duplicate or conflicting package pins appear within either lockfile.
  7. Every direct pin in requirements.txt is present identically in requirements.lock with NO
     unexpected environment marker.
  8. Every direct pin in requirements-dev.txt is present identically in
     (requirements.lock union requirements-dev.lock) with NO unexpected environment marker.
  9. Zero overlap exists between requirements.lock and requirements-dev.lock, and 'torch' is not
     accidentally emitted inside the PyPI-only lockfiles (CPU-only torch installs separately).

What this script does NOT verify:
  - Full transitive dependency graph correctness or cross-package version satisfiability.
    Use 'uv pip compile --universal --generate-hashes', a clean Python 3.12 venv install,
    and 'pip check' to verify transitive completeness.
"""
from __future__ import annotations

import hashlib
import re
import sys
from pathlib import Path

_HASH_RE = re.compile(r"^--hash=sha256:[0-9a-f]{64}$")
_PIN_RE = re.compile(
    r"^(?P<name>[A-Za-z0-9][A-Za-z0-9._-]*)(?:\[[^\]]+\])?==(?P<version>[^\s;\\]+)(?:\s*;\s*(?P<marker>[^\\]+))?$"
)
_REQ_HEADERS_RUNTIME = (
    "generated-at-utc",
    "resolver",
    "python-version",
    "source-file",
    "source-sha256",
    "torch-cpu-version",
    "torch-cpu-index",
    "torch-cpu-win-amd64-wheel",
    "torch-cpu-win-amd64-sha256",
    "torch-cpu-linux-x86_64-wheel",
    "torch-cpu-linux-x86_64-sha256",
)
_REQ_HEADERS_DEV = (
    "generated-at-utc",
    "resolver",
    "python-version",
    "source-file",
    "source-sha256",
    "runtime-lock-sha256",
    "torch-cpu-version",
)

EXPECTED_TORCH_CPU_VERSION = "2.16.0+cpu"
EXPECTED_TORCH_CPU_WHEELS = {
    "win-amd64": (
        "torch-2.16.0+cpu-cp312-cp312-win_amd64.whl",
        "3ad05a0f6755d26f741ef6433f69e3ce22a7ccb8e2a8a9ec96d1900fa0c49be8",
    ),
    "linux-x86_64": (
        "torch-2.16.0+cpu-cp312-cp312-manylinux_2_28_x86_64.whl",
        "3fbb45061f100b1ecc181ae0f4cae84f485569b51b59d069dff1127e2afb199e",
    ),
}


def _normalize(name: str) -> str:
    return re.sub(r"[-_.]+", "-", name).lower()


def _sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _parse_headers(text: str) -> dict[str, str]:
    headers: dict[str, str] = {}
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        if not stripped.startswith("#"):
            break
        content = stripped[1:].strip()
        if ":" in content:
            key, val = content.split(":", 1)
            headers[key.strip().lower()] = val.strip()
    return headers


def _parse_direct_requirements(path: Path) -> dict[str, str]:
    pins: dict[str, str] = {}
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.split("#", 1)[0].strip()
        if not line or line.startswith("-r ") or line.startswith("-c "):
            continue
        match = _PIN_RE.match(line)
        if not match:
            raise ValueError(f"{path.name}:{lineno}: expected exact '==' pin, got {line!r}")
        if match.group("marker"):
            raise ValueError(
                f"{path.name}:{lineno}: unexpected environment marker on direct requirement: {line!r}"
            )
        name = _normalize(match.group("name"))
        version = match.group("version")
        if name in pins and pins[name] != version:
            raise ValueError(f"{path.name}:{lineno}: conflicting pin for {name}: {pins[name]} vs {version}")
        pins[name] = version
    return pins


def _parse_lockfile(path: Path) -> tuple[dict[str, str], dict[str, tuple[str, str]]]:
    text = path.read_text(encoding="utf-8")
    headers = _parse_headers(text)
    pins: dict[str, tuple[str, str]] = {}
    current_name: str | None = None
    current_hashes = 0

    def finalize_current(lineno: int) -> None:
        if current_name is not None and current_hashes == 0:
            raise ValueError(f"{path.name}:{lineno}: package {current_name!r} is missing --hash=sha256 entries")

    lines = text.splitlines()
    for lineno, raw in enumerate(lines, start=1):
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if raw.startswith(" ") or raw.startswith("\t"):
            if current_name is None:
                raise ValueError(f"{path.name}:{lineno}: unexpected continuation line: {stripped!r}")
            hash_part = stripped.rstrip("\\").strip()
            if not _HASH_RE.fullmatch(hash_part):
                raise ValueError(f"{path.name}:{lineno}: invalid hash entry {hash_part!r} for {current_name}")
            current_hashes += 1
            continue

        finalize_current(lineno)
        head = stripped.rstrip("\\").strip()
        match = _PIN_RE.match(head)
        if not match:
            raise ValueError(f"{path.name}:{lineno}: invalid lock pin line {head!r}")
        name = _normalize(match.group("name"))
        version = match.group("version")
        marker = (match.group("marker") or "").strip()
        if name in pins:
            prev_ver, _ = pins[name]
            raise ValueError(f"{path.name}:{lineno}: duplicate or conflicting pin for {name}: {prev_ver} vs {version}")
        pins[name] = (version, marker)
        current_name = name
        current_hashes = 0

    finalize_current(len(lines))
    return headers, pins


def validate_locks(ai_service_dir: Path) -> list[str]:
    errors: list[str] = []
    req_txt = ai_service_dir / "requirements.txt"
    req_dev_txt = ai_service_dir / "requirements-dev.txt"
    rt_lock = ai_service_dir / "requirements.lock"
    dev_lock = ai_service_dir / "requirements-dev.lock"

    for required in (req_txt, req_dev_txt, rt_lock, dev_lock):
        if not required.is_file():
            errors.append(f"Missing required file: {required}")
    if errors:
        return errors

    try:
        direct_rt = _parse_direct_requirements(req_txt)
        direct_dev = _parse_direct_requirements(req_dev_txt)
        rt_headers, rt_pins = _parse_lockfile(rt_lock)
        dev_headers, dev_pins = _parse_lockfile(dev_lock)
    except ValueError as exc:
        return [str(exc)]

    for key in _REQ_HEADERS_RUNTIME:
        if not rt_headers.get(key):
            errors.append(f"requirements.lock missing required header: {key}")
    for key in _REQ_HEADERS_DEV:
        if not dev_headers.get(key):
            errors.append(f"requirements-dev.lock missing required header: {key}")

    # Exact source-file header identification
    if rt_headers.get("source-file") != "requirements.txt":
        errors.append(
            f"requirements.lock source-file must be 'requirements.txt', got {rt_headers.get('source-file')!r}"
        )
    if dev_headers.get("source-file") != "requirements-dev.txt":
        errors.append(
            f"requirements-dev.lock source-file must be 'requirements-dev.txt', got {dev_headers.get('source-file')!r}"
        )

    # Cross-file metadata consistency
    if rt_headers.get("python-version") != dev_headers.get("python-version"):
        errors.append(
            f"python-version mismatch across lockfiles: runtime={rt_headers.get('python-version')!r} dev={dev_headers.get('python-version')!r}"
        )
    if rt_headers.get("torch-cpu-version") != EXPECTED_TORCH_CPU_VERSION:
        errors.append(
            f"requirements.lock torch-cpu-version must be {EXPECTED_TORCH_CPU_VERSION!r}, got {rt_headers.get('torch-cpu-version')!r}"
        )
    if dev_headers.get("torch-cpu-version") != rt_headers.get("torch-cpu-version"):
        errors.append(
            f"torch-cpu-version mismatch across lockfiles: runtime={rt_headers.get('torch-cpu-version')!r} dev={dev_headers.get('torch-cpu-version')!r}"
        )

    # Platform-specific PyTorch CPU wheel filenames and SHA-256 hashes
    for platform_key, (expected_whl, expected_sha) in EXPECTED_TORCH_CPU_WHEELS.items():
        whl_header = f"torch-cpu-{platform_key}-wheel"
        sha_header = f"torch-cpu-{platform_key}-sha256"
        if rt_headers.get(whl_header) != expected_whl:
            errors.append(
                f"requirements.lock {whl_header} mismatch: header={rt_headers.get(whl_header)!r} expected={expected_whl!r}"
            )
        if rt_headers.get(sha_header) != expected_sha:
            errors.append(
                f"requirements.lock {sha_header} mismatch: header={rt_headers.get(sha_header)!r} expected={expected_sha!r}"
            )

    actual_rt_sha = _sha256_file(req_txt)
    if rt_headers.get("source-sha256") != actual_rt_sha:
        errors.append(
            f"requirements.lock source-sha256 mismatch: header={rt_headers.get('source-sha256')} actual={actual_rt_sha}"
        )

    actual_dev_sha = _sha256_file(req_dev_txt)
    if dev_headers.get("source-sha256") != actual_dev_sha:
        errors.append(
            f"requirements-dev.lock source-sha256 mismatch: header={dev_headers.get('source-sha256')} actual={actual_dev_sha}"
        )

    actual_rt_lock_sha = _sha256_file(rt_lock)
    if dev_headers.get("runtime-lock-sha256") != actual_rt_lock_sha:
        errors.append(
            f"requirements-dev.lock runtime-lock-sha256 mismatch: header={dev_headers.get('runtime-lock-sha256')} actual={actual_rt_lock_sha}"
        )

    overlap = sorted(set(rt_pins) & set(dev_pins))
    if overlap:
        errors.append(f"Overlap between requirements.lock and requirements-dev.lock: {overlap}")

    for label, pins in (("requirements.lock", rt_pins), ("requirements-dev.lock", dev_pins)):
        if "torch" in pins:
            errors.append(f"{label} must not contain 'torch' (CPU-only torch installs separately)")

    for name, version in sorted(direct_rt.items()):
        entry = rt_pins.get(name)
        if entry is None or entry[0] != version:
            errors.append(
                f"Direct runtime pin mismatch for {name}: requirements.txt={version} requirements.lock={entry[0] if entry else None}"
            )
        elif entry[1]:
            errors.append(
                f"Unexpected environment marker on direct runtime dependency {name} in requirements.lock: {entry[1]!r}"
            )

    combined = {**rt_pins, **dev_pins}
    for name, version in sorted(direct_dev.items()):
        entry = combined.get(name)
        if entry is None or entry[0] != version:
            errors.append(
                f"Direct dev pin mismatch for {name}: requirements-dev.txt={version} locks={entry[0] if entry else None}"
            )
        elif entry[1]:
            errors.append(
                f"Unexpected environment marker on direct dev dependency {name} in lockfiles: {entry[1]!r}"
            )

    return errors


def main() -> int:
    ai_service_dir = Path(__file__).resolve().parent.parent
    errors = validate_locks(ai_service_dir)
    if errors:
        print("LOCK VALIDATION FAILED:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    _, rt_pins = _parse_lockfile(ai_service_dir / "requirements.lock")
    _, dev_pins = _parse_lockfile(ai_service_dir / "requirements-dev.lock")
    print(
        f"LOCK VALIDATION OK: runtime={len(rt_pins)} hashed pins (excl. torch+cpu), "
        f"dev-only={len(dev_pins)} hashed pins, torch+cpu platform hashes verified (win-amd64, linux-x86_64)."
    )
    print("NOTE: This script validates headers, SHA-256 freshness, direct pins, marker absence on direct pins,")
    print("      torch+cpu wheel hashes, hash presence, and disjointness; full transitive dependency correctness")
    print("      is verified by uv compilation, clean-venv install, and 'pip check'.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
