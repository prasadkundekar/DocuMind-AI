# ai-service

Private FastAPI service. See [setup guide](../docs/SETUP_GUIDE.md).

## Reproducible Installation (Python 3.12)

Ordinary runtime and development dependencies install **exclusively from PyPI** (`https://pypi.org/simple`) using SHA-256-verified lockfiles (`requirements.lock` and `requirements-dev.lock`). CPU-only PyTorch (`2.16.0+cpu`) is downloaded separately from the official PyTorch CPU index and SHA-256 verified per platform before installing:

| Platform | Wheel | SHA-256 |
|---|---|---|
| Windows x64 | `torch-2.16.0+cpu-cp312-cp312-win_amd64.whl` | `3ad05a0f6755d26f741ef6433f69e3ce22a7ccb8e2a8a9ec96d1900fa0c49be8` |
| Linux x86_64 | `torch-2.16.0+cpu-cp312-cp312-manylinux_2_28_x86_64.whl` | `3fbb45061f100b1ecc181ae0f4cae84f485569b51b59d069dff1127e2afb199e` |

### Windows x64 (PowerShell)
```powershell
$whl = "$env:TEMP\torch-2.16.0+cpu-cp312-cp312-win_amd64.whl"
Invoke-WebRequest -Uri "https://download.pytorch.org/whl/cpu/torch-2.16.0%2Bcpu-cp312-cp312-win_amd64.whl" -OutFile $whl
if ((Get-FileHash -Algorithm SHA256 $whl).Hash.ToLower() -ne "3ad05a0f6755d26f741ef6433f69e3ce22a7ccb8e2a8a9ec96d1900fa0c49be8") {
    throw "PyTorch CPU wheel SHA-256 mismatch!"
}
.venv\Scripts\python.exe -m pip install --no-deps $whl
Remove-Item $whl
.venv\Scripts\python.exe -m pip install --no-deps --require-hashes --index-url https://pypi.org/simple -r requirements.lock
# Dev / test environment only:
.venv\Scripts\python.exe -m pip install --no-deps --require-hashes --index-url https://pypi.org/simple -r requirements-dev.lock
.venv\Scripts\python.exe -m pip check
.venv\Scripts\python.exe -m pytest -v
```

### Linux x86_64 (bash)
```bash
WHL="/tmp/torch-2.16.0+cpu-cp312-cp312-manylinux_2_28_x86_64.whl"
curl -fSL -o "$WHL" "https://download.pytorch.org/whl/cpu/torch-2.16.0%2Bcpu-cp312-cp312-manylinux_2_28_x86_64.whl"
echo "3fbb45061f100b1ecc181ae0f4cae84f485569b51b59d069dff1127e2afb199e  $WHL" | sha256sum -c -
.venv/bin/python -m pip install --no-deps "$WHL" && rm -f "$WHL"
.venv/bin/python -m pip install --no-deps --require-hashes --index-url https://pypi.org/simple -r requirements.lock
# Dev / test environment only (omit in production images):
.venv/bin/python -m pip install --no-deps --require-hashes --index-url https://pypi.org/simple -r requirements-dev.lock
.venv/bin/python -m pip check
```

Validate lock headers, freshness, direct pins, and platform PyTorch hashes with:
```text
python scripts/check_locks.py
```
