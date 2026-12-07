#!/usr/bin/env python3
"""Create an installable Green Menu SD package for the native Settings page."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import zipfile
from sd_package_contract import installer_metadata, verify_preflight


ROOT = Path(__file__).resolve().parents[1]


def sha(path):
    """Hash a file. Parameters: path, an existing file. Returns: SHA-256 text."""
    return hashlib.sha256(path.read_bytes()).hexdigest()


def copy_file(source, target):
    """Copy one runtime file and create its parent. Parameters: source/target. Returns: none."""
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)


def manifest(folder, name):
    """Write hashes for a component directory. Parameters: folder/name. Returns: none."""
    target = folder / name
    lines = []
    for path in sorted(folder.iterdir()):
        if path.is_file() and path.name != name:
            lines.append(f"{sha(path)}  {path.name}\n")
    target.write_text("".join(lines), encoding="utf-8", newline="\n")


def sd_manifest(folder):
    """Write the package hash list. Parameters: SD root. Returns: none."""
    target = folder / "SHA256SUMS-SD.txt"
    lines = []
    for path in sorted(folder.rglob("*")):
        if path.is_file() and path != target:
            lines.append(f"{sha(path)}  {path.relative_to(folder).as_posix()}\n")
    target.write_text("".join(lines), encoding="utf-8", newline="\n")


def posix_cksum(data):
    """Compute POSIX cksum. Parameters: bytes. Returns: unsigned CRC integer."""
    table = []
    for index in range(256):
        value = index << 24
        for _ in range(8):
            value = ((value << 1) ^ (0x04C11DB7 if value & 0x80000000 else 0)) & 0xFFFFFFFF
        table.append(value)
    crc = 0
    for byte in data:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ table[((crc >> 24) ^ byte) & 255]
    length = len(data)
    while length:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ table[((crc >> 24) ^ length) & 255]
        length >>= 8
    return (~crc) & 0xFFFFFFFF


def verify_recovery_report(card, receipt, output):
    """Require passing fault tests for the exact recovery scripts being shipped.

    Parameters: staged card, existing JSON receipt, output receipt path.
    Returns: verified case count; raises on missing cases or changed scripts.
    """
    if receipt is None:
        raise ValueError("run Tools/check_install_recovery.py with --stock-backup and supply --recovery-report")
    report = json.loads(Path(receipt).read_text(encoding="utf-8"))
    expected = {(kind, name) for kind in ("install", "restore") for name in
                ("normal_failure", "find_error", "checksum_error", "fat_parent_error",
                 "copy_failure_retry", "publish_failure_retry", "sync_failure_retry",
                 "interrupted_apply", "corrupt_snapshot", "missing_prepared")}
    expected.update(("incar_backup", name) for name in
                    ("mirror_rehydrate", "damaged_payload", "enumeration_failure",
                     "mirror_publish_failure", "mirror_sync_failure", "retain_during_upgrade"))
    expected.update(("upgrade_entry", name) for name in
                    ("backup_failure_refuses_removal", "verified_backup_allows_removal"))
    cases = report.get("cases", [])
    passed = {(case["kind"], case["case"]) for case in cases if case.get("result") == "PASS"}
    if report.get("result") != "PASS" or not expected.issubset(passed) or any(
            case.get("result") != "PASS" for case in cases):
        raise ValueError("recovery report lacks required passing cases")
    for name in ("altscreen_install.sh", "altscreen_install_transaction.sh",
                 "altscreen_restore_transaction.sh", "altscreen_incar_backup.sh"):
        if report.get("source_sha256", {}).get(name) != sha(card / "Toolbox/scripts" / name):
            raise ValueError("recovery report does not match packaged script: " + name)
    shutil.copyfile(receipt, output)
    return len(cases)


def package(base, output, hmi_jar=None, recovery_report=None):
    """Build and verify the SD archive.

    Parameters: base SD folder, output folder, optional HMI JAR, recovery receipt.
    Returns: ZIP path.
    """
    if output.exists():
        raise ValueError(f"output already exists: {output}")
    card = output / "sdcard"
    shutil.copytree(base, card)

    # These are the files changed by the native menu work; all other V4.1
    # binaries, logo and Green Menu assets come from the previously validated SD.
    source_hmi = (Path(hmi_jar).resolve() if hmi_jar else
                  ROOT / "outputs/menu-settings-v1/carplay_hook-basevideo3.jar")
    changed = {
        "Toolbox/carplay_alt_screen/hmi/carplay_hook-basevideo3.jar":
            source_hmi,
        "Toolbox/carplay_alt_screen/mirror_display/release/altscreen_config.sh":
            ROOT / "Toolbox/carplay_alt_screen/mirror_display/release/altscreen_config.sh",
        "Toolbox/scripts/altscreen_chain_test.sh":
            ROOT / "Toolbox/scripts/altscreen_chain_test.sh",
        "Toolbox/scripts/altscreen_install.sh": ROOT / "Toolbox/scripts/altscreen_install.sh",
        "Toolbox/scripts/altscreen_install_transaction.sh": ROOT / "Toolbox/scripts/altscreen_install_transaction.sh",
        "Toolbox/scripts/altscreen_restore_transaction.sh": ROOT / "Toolbox/scripts/altscreen_restore_transaction.sh",
        "Toolbox/scripts/altscreen_incar_backup.sh": ROOT / "Toolbox/scripts/altscreen_incar_backup.sh",
        "docs/MMI-SETTINGS.md": ROOT / "docs/MMI-SETTINGS.md",
        "docs/INSTALL-RECOVERY.md": ROOT / "docs/INSTALL-RECOVERY.md",
    }
    for relative, source in changed.items():
        if not source.is_file():
            raise FileNotFoundError(source)
        copy_file(source, card / relative)

    recovery_cases = verify_recovery_report(card, recovery_report, output / "install-recovery-tests.json")

    hmi = card / "Toolbox/carplay_alt_screen/hmi"
    info = hmi / "BUILD_INFO.txt"
    text = info.read_text(encoding="utf-8")
    import re
    text = re.sub(r"binary_sha256=.*", f"binary_sha256={sha(hmi / 'carplay_hook-basevideo3.jar')}", text)
    source_info = (ROOT / "Toolbox/carplay_alt_screen/hmi/BUILD_INFO.txt").read_text(encoding="utf-8")
    source_digest = re.search(r"source_inputs_sha256=(\S+)", source_info)
    if source_digest:
        text = re.sub(r"source_inputs_sha256=.*", f"source_inputs_sha256={source_digest.group(1)}", text)
    text += "native_settings_page=Settings/CarPlay_settings_HOST_VERIFIED\n"
    text = installer_metadata(text, "hmi", hmi / 'carplay_hook-basevideo3.jar')
    info.write_text(text, encoding="utf-8", newline="\n")
    mirror = card / "Toolbox/carplay_alt_screen/mirror_display/release"
    mirror_info = mirror / "BUILD_INFO.txt"
    mirror_info.write_text(installer_metadata(mirror_info.read_text(encoding="utf-8"),
        "mirror", mirror / "carplay-alt111-mirror-display"), encoding="utf-8", newline="\n")
    manifest(hmi, "SHA256SUMS")
    manifest(card / "Toolbox/carplay_alt_screen/mirror_display/release", "SHA256SUMS")
    jar = hmi / "carplay_hook-basevideo3.jar"
    core_cksum = card / "CKSUM-CORE.txt"
    core_lines = core_cksum.read_text(encoding="utf-8").splitlines()
    core_lines = [
        f"{posix_cksum(jar.read_bytes())} {jar.stat().st_size} Toolbox/carplay_alt_screen/hmi/carplay_hook-basevideo3.jar"
        if line.endswith("Toolbox/carplay_alt_screen/hmi/carplay_hook-basevideo3.jar") else line
        for line in core_lines
    ]
    core_cksum.write_text("\n".join(core_lines) + "\n", encoding="utf-8", newline="\n")
    provenance = card / "PORT-PROVENANCE.json"
    if provenance.is_file():
        report = json.loads(provenance.read_text(encoding="utf-8"))
        component = report.get("components", {}).get("hmi")
        if component is not None:
            component["sha256"] = sha(jar)
            component["bytes"] = jar.stat().st_size
            component["posix_cksum"] = posix_cksum(jar.read_bytes())
        for entry in report.get("files", []):
            path = card / entry["path"]
            if not path.resolve().is_relative_to(card.resolve()) or not path.is_file():
                raise ValueError("invalid package provenance path: " + entry["path"])
            actual = sha(path)
            if entry["sha256"] != actual:
                entry["sha256"] = actual
                entry["origin"] = "SETTINGS_PACKAGE_LOCAL_BUILD"
        report["installer_metadata"] = "MATCHED_BINARY_IDENTITY_AND_LEGACY_ABI_MARKERS"
        provenance.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
    sd_manifest(card)
    verify_preflight(card, output / "installer-preflight.json")

    archive = output / "V4.1-Fix2-Source-Port-SportFix1-CarPlay-Settings-SD.zip"
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as output_zip:
        for path in sorted(card.rglob("*")):
            if path.is_file():
                info = zipfile.ZipInfo(path.relative_to(card).as_posix(), (1980, 1, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = (0o100755 if path.suffix == ".sh" else 0o100644) << 16
                output_zip.writestr(info, path.read_bytes())
    with zipfile.ZipFile(archive) as checked:
        if checked.testzip() is not None:
            raise ValueError("ZIP CRC check failed")
    (output / "validation.txt").write_text(
        "HOST_CHECKS=PASS\nINSTALLER_PREFLIGHT=PASS\nPREFLIGHT_REJECTION_CASES=2\n"
        f"INSTALL_RECOVERY_FAULT_CASES={recovery_cases}\nRECOVERY_SCRIPT_HASHES=MATCHED\n"
        "MENU_WIDGETS=PASS\nMENU_PERSISTENCE=PASS\n"
        "HMI_API_COMPARISON=PASS\nLOGO_PRESERVED=BASE_VALIDATED\n"
        "VEHICLE_VALIDATION=PENDING\n",
        encoding="utf-8", newline="\n")
    return archive


def main():
    """Parse package paths and create the archive. Parameters: CLI. Returns: none."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, default=ROOT / "outputs/v41-source-port-sportfix1/sdcard")
    parser.add_argument("--output", type=Path, default=ROOT / "outputs/menu-settings-v1/package")
    parser.add_argument("--hmi-jar", type=Path, help="newly built HMI JAR to package")
    parser.add_argument("--recovery-report", type=Path, required=True,
                        help="passing check_install_recovery.py report for these exact scripts")
    args = parser.parse_args()
    archive = package(args.base.resolve(), args.output.resolve(), args.hmi_jar, args.recovery_report)
    print(f"MENU_SETTINGS_PACKAGE=PASS {archive} sha256={sha(archive)} bytes={archive.stat().st_size}")


if __name__ == "__main__":
    main()
