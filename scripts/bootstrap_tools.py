import concurrent.futures
import hashlib
import os
import pathlib
import shutil
import urllib.request
import zipfile

ROOT = pathlib.Path(r"C:\Users\breno\Desktop\Tello")
TOOLS = ROOT / ".tools"
CACHE = ROOT / ".cache"
DL = CACHE / "downloads"
DL.mkdir(parents=True, exist_ok=True)

TARGETS = [
    (
        "jdk21.zip",
        "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_windows_hotspot_21.0.13.1_2.zip",
        None,
    ),
    (
        "node24.zip",
        "https://nodejs.org/dist/v24.22.3/node-v24.22.3-win-x64.zip",
        None,
    ),
    (
        "jadx-headless-mcp-0.8.0-all.jar",
        "https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.8.0/jadx-headless-mcp-0.8.0-all.jar",
        "4b9a01c23845c123c217840182d2b5f2c26a7ca20dec3d08810b310fc80a2372",
    ),
    (
        "apktool_3.0.3.jar",
        "https://github.com/iBotPeaches/Apktool/releases/download/v3.0.3/apktool_3.0.3.jar",
        None,
    ),
    (
        "cmdline-tools.zip",
        "https://dl.google.com/android/repository/commandlinetools-win-15859902_latest.zip",
        None,
    ),
    (
        "gradle-8.11.1-bin.zip",
        "https://services.gradle.org/distributions/gradle-8.11.1-bin.zip",
        None,
    ),
]


def download_one(item):
    name, url, expected_sha = item
    dest = DL / name
    if name == "jadx-headless-mcp-0.8.0-all.jar":
        dest = TOOLS / name
    elif name == "apktool_3.0.3.jar":
        dest = TOOLS / "apktool" / name
        dest.parent.mkdir(parents=True, exist_ok=True)

    if dest.exists() and dest.stat().st_size > 0:
        if expected_sha:
            h = hashlib.sha256(dest.read_bytes()).hexdigest().lower()
            if h == expected_sha:
                return f"CACHED OK: {name} ({dest.stat().st_size} B)"
        else:
            return f"CACHED OK: {name} ({dest.stat().st_size} B)"

    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=180) as resp, open(dest, "wb") as f:
        shutil.copyfileobj(resp, f, length=1024 * 256)

    if expected_sha:
        actual = hashlib.sha256(dest.read_bytes()).hexdigest().lower()
        if actual != expected_sha:
            dest.unlink(missing_ok=True)
            raise RuntimeError(f"SHA256 mismatch for {name}: {actual} != {expected_sha}")
    return f"DOWNLOADED: {name} ({dest.stat().st_size} B)"


def extract_flatten(zip_path: pathlib.Path, out_dir: pathlib.Path, inner_marker: str):
    if out_dir.exists() and any(out_dir.iterdir()):
        return f"ALREADY EXTRACTED: {out_dir}"
    tmp_ex = DL / f"_ex_{zip_path.stem}"
    if tmp_ex.exists():
        shutil.rmtree(tmp_ex)
    tmp_ex.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path, "r") as zf:
        zf.extractall(tmp_ex)

    # Locate folder containing inner_marker (e.g. 'bin/java.exe' or 'node.exe')
    chosen = None
    if (tmp_ex / inner_marker).exists():
        chosen = tmp_ex
    else:
        for child in tmp_ex.iterdir():
            if child.is_dir() and (child / inner_marker).exists():
                chosen = child
                break
    if chosen is None:
        raise RuntimeError(f"Marker {inner_marker} not found in {zip_path}")

    out_dir.parent.mkdir(parents=True, exist_ok=True)
    if out_dir.exists():
        shutil.rmtree(out_dir)
    shutil.move(str(chosen), str(out_dir))
    if tmp_ex.exists():
        shutil.rmtree(tmp_ex, ignore_errors=True)
    return f"EXTRACTED: {zip_path.name} -> {out_dir}"


def main():
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
        for res in ex.map(download_one, TARGETS):
            print(res)

    extractions = [
        (DL / "jdk21.zip", TOOLS / "jdk21", "bin/java.exe"),
        (DL / "node24.zip", TOOLS / "node24", "node.exe"),
        (DL / "cmdline-tools.zip", TOOLS / "android-sdk" / "cmdline-tools" / "latest", "bin/sdkmanager.bat"),
        (DL / "gradle-8.11.1-bin.zip", TOOLS / "gradle", "bin/gradle.bat"),
    ]
    for zp, od, marker in extractions:
        print(extract_flatten(zp, od, marker))


if __name__ == "__main__":
    main()
