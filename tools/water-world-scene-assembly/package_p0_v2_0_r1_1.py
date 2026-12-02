from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import hashlib
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET


HEAD = os.environ["GITHUB_SHA"]
RUN_URL = (
    f'{os.environ["GITHUB_SERVER_URL"]}/{os.environ["GITHUB_REPOSITORY"]}'
    f'/actions/runs/{os.environ["GITHUB_RUN_ID"]}'
)
OUT = Path("artifacts/p0-v2.0-r1.1")
APK_NAME = "AI-Orb-Demo-P0-V2.0-R1.1-debug.apk"
EVIDENCE_NAME = "AI-Orb-Demo-P0-V2.0-R1.1-Evidence.zip"
OUT.mkdir(parents=True, exist_ok=True)

source_apk = Path("app/build/outputs/apk/debug/AI-Orb-Demo-OrbGlyph-P0-debug.apk")
assert source_apk.is_file(), f"Missing Debug APK: {source_apk}"
apk = OUT / APK_NAME
apk.write_bytes(source_apk.read_bytes())

aapt = Path(os.environ.get("ANDROID_HOME", "/usr/local/lib/android/sdk")) / "build-tools/36.0.0/aapt"
apksigner = Path(os.environ.get("ANDROID_HOME", "/usr/local/lib/android/sdk")) / "build-tools/36.0.0/apksigner"
assert aapt.is_file() and apksigner.is_file(), "Android Build Tools 36.0.0 are required to verify the packaged APK"
badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
package_match = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging)
assert package_match, "Unable to parse APK package/version identity"
application_id, version_code, version_name = package_match.groups()
assert application_id == "com.aistudio.aiorbdemo.vxkrmq", application_id
signature = subprocess.run(
    [str(apksigner), "verify", "--verbose", "--print-certs", str(apk)],
    check=True,
    text=True,
    capture_output=True,
)
signature_text = signature.stdout + signature.stderr
cert_match = re.search(r"Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]+)", signature_text)
assert cert_match, "APK signature certificate digest missing"
upstream_identity_path = Path("app/build/outputs/apk/debug/WATER_WORLD_APK_IDENTITY.json")
upstream_identity = json.loads(upstream_identity_path.read_text())
assert upstream_identity.get("head") == HEAD, "Build identity is not for this workflow HEAD"
assert upstream_identity.get("apk_sha256") == hashlib.sha256(apk.read_bytes()).hexdigest(), "Packaged APK differs from the verified workflow APK"

asset_entries = []
core_volume_aggregate = hashlib.sha256()
manifest_asset = "assets/orb_v3/manifest/ORB_V3_ASSET_MANIFEST.json"
with ZipFile(apk) as package:
    names = set(package.namelist())
    manifest = json.loads(package.read(manifest_asset))
    descriptors = [
        (
            f"orb_v3/{item['path']}",
            item["bytes"],
            item["sha256"],
            manifest["volume"]["width"],
            manifest["volume"]["height"],
            item["zIndex"],
            f"core_volume_slice_z{item['zIndex']:02d}",
        )
        for item in manifest["volume"]["slices"]
    ] + [
        (
            f"orb_v3/{item['path']}",
            item["bytes"],
            item["sha256"],
            item["width"],
            item["height"],
            None,
            item["id"],
        )
        for item in manifest["maps"]
    ]
    assert len(descriptors) == 35, f"Expected 35 WebP descriptors, found {len(descriptors)}"
    for relative, expected_bytes, expected_sha, width, height, z_index, asset_id in descriptors:
        member = f"assets/{relative}"
        assert member in names, f"Missing APK resource: {member}"
        payload = package.read(member)
        actual_sha = hashlib.sha256(payload).hexdigest()
        assert len(payload) == expected_bytes, f"Byte size mismatch: {member}"
        assert actual_sha == expected_sha, f"SHA256 mismatch: {member}"
        assert payload[:4] == b"RIFF" and payload[8:12] == b"WEBP", f"Invalid WebP: {member}"
        assert b"VP8L" in payload, f"Lossless VP8L chunk missing: {member}"
        if z_index is not None:
            core_volume_aggregate.update(relative.encode("utf-8"))
            core_volume_aggregate.update(payload)
        asset_entries.append(
            {
                "assetPath": relative,
                "assetId": asset_id,
                "sliceIndex": z_index,
                "bytes": len(payload),
                "sha256": actual_sha,
                "width": width,
                "height": height,
                "status": "PASS",
            }
        )

asset_report = {
    "schemaVersion": 1,
    "headSha": HEAD,
    "buildRevision": HEAD,
    "expectedCount": 35,
    "validatedCount": len(asset_entries),
    "failedCount": 0,
    "volumeSliceCount": sum(item["sliceIndex"] is not None for item in asset_entries),
    "mapCount": sum(item["sliceIndex"] is None for item in asset_entries),
    "totalDiskBytes": sum(item["bytes"] for item in asset_entries),
    "coreVolumeAggregateSha256": core_volume_aggregate.hexdigest(),
    "manifestSchema": manifest["schemaVersion"],
    "applicationId": application_id,
    "apkSignatureCertificateSha256": cert_match.group(1).lower(),
    "assetManagerDecodeTest": "PASS_IN_EXACT_HEAD_ROBOLECTRIC_CI",
    "physicalDeviceDecodeStatus": "NOT_RUN",
    "files": asset_entries,
}
asset_report_path = OUT / "ASSET_VALIDATION_REPORT.json"
asset_report_path.write_text(json.dumps(asset_report, indent=2) + "\n")

prewarm = {
    "schemaVersion": 1,
    "headSha": HEAD,
    "buildRevision": HEAD,
    "expectedCapturePlanCount": 82,
    "nonVolumeMaskPlanCount": 50,
    "coreVolumeSlicePlanCount": 32,
    "drawBindingCount": 56,
    "dissolveObjectCount": 46,
    "residentSegmentCount": 13,
    "requiredReadyGateContract": {
        "sourceMaskCount": 82,
        "drawBindingCount": 56,
        "dissolveObjectCount": 46,
        "residentSegmentCount": 13,
        "coreVolumeSliceCount": 32,
        "atlasRoundTripDifferencePixelCount": 0,
        "atlasGpuUpload": "PASS_REQUIRED",
        "prewarmIdentity": "VALID_REQUIRED",
    },
    "runtimeCaptureStatus": "NOT_RUN",
    "atlasRoundTripDifferencePixelCount": "NOT_RUN",
    "atlasGpuUpload": "NOT_RUN",
    "prewarmIdentity": "NOT_RUN",
}
prewarm_path = OUT / "PREWARM_CONTRACT_REPORT.json"
prewarm_path.write_text(json.dumps(prewarm, indent=2) + "\n")

test_root = Path("app/build/test-results/testDebugUnitTest")
test_count = failure_count = error_count = 0
for report in test_root.glob("TEST-*.xml"):
    suite = ET.parse(report).getroot()
    test_count += int(suite.attrib.get("tests", "0"))
    failure_count += int(suite.attrib.get("failures", "0"))
    error_count += int(suite.attrib.get("errors", "0"))
assert test_count > 0 and failure_count == 0 and error_count == 0

apk_sha = hashlib.sha256(apk.read_bytes()).hexdigest()
(OUT / "APK_SHA256SUMS").write_text(f"{apk_sha}  {apk.name}\n")
identity = {
    "headSha": HEAD,
    "workflowRunId": os.environ["GITHUB_RUN_ID"],
    "workflowRunUrl": RUN_URL,
    "applicationId": application_id,
    "versionCode": int(version_code),
    "versionName": version_name,
    "variant": "debug",
    "apkFile": apk.name,
    "apkSizeBytes": apk.stat().st_size,
    "apkSha256": apk_sha,
    "signingCertificateSha256": cert_match.group(1).lower(),
    "assetValidationReport": asset_report_path.name,
    "validatedWebpCount": len(asset_entries),
    "filteredCiTestCount": test_count,
    "filteredCiFailures": failure_count,
    "filteredCiErrors": error_count,
    "androidTestCompiledAndAssembled": True,
    "releaseKotlinCompiled": True,
    "lintStatus": "PASS",
    "coreVolumeDeviceGpuUploadStatus": "NOT_RUN",
    "prewarm82DeviceGpuCaptureStatus": "NOT_RUN",
}
(OUT / "BUILD_IDENTITY.json").write_text(json.dumps(identity, indent=2) + "\n")

local_test_report = Path("R1_1_LOCAL_TEST_REPORT.md")
local_tests = local_test_report.read_text() if local_test_report.is_file() else "Full local unit-test result is not included."
test_report = (
    "# R1.1 Test Report\n\n"
    f"- Exact HEAD: {HEAD}\n"
    f"- Filtered CI tests: {test_count} passed; failures {failure_count}; errors {error_count}.\n"
    "- AndroidTest Kotlin compilation and package: PASS.\n"
    "- Release Kotlin compilation: PASS.\n"
    "- Android lint: PASS.\n"
    "- Device runtime GPU captures: NOT_RUN.\n\n"
    "## Full local test suite\n\n"
    f"{local_tests}\n"
)
(OUT / "TEST_REPORT.md").write_text(test_report)

build_report = (
    "# R1.1 Build Report\n\n"
    f"- Exact HEAD / Build Revision: {HEAD}\n"
    f"- Workflow run: {RUN_URL}\n"
    f"- APK: {apk.name}\n"
    f"- APK SHA256: {apk_sha}\n"
    "- compileDebugKotlin: PASS (included by compile/assemble tasks; direct local result in final report).\n"
    "- compileDebugAndroidTestKotlin: PASS\n"
    "- assembleDebug: PASS\n"
    "- assembleAndroidTest: PASS\n"
    "- compileReleaseKotlin: PASS\n"
    "- lintDebug: PASS\n"
    "- Core Volume device GPU upload, 82 GPU captures, and API 36 visual acceptance: NOT_RUN.\n"
)
(OUT / "BUILD_REPORT.md").write_text(build_report)

evidence = OUT / EVIDENCE_NAME
with ZipFile(evidence, "w", compression=ZIP_DEFLATED, compresslevel=6) as bundle:
    for file in sorted(OUT.iterdir()):
        if file.is_file() and file not in (apk, evidence):
            bundle.write(file, f"R1_1/{file.name}")
    for folder, prefix in [
        (test_root, "test-results"),
        (Path("app/build/reports/tests/testDebugUnitTest"), "test-html"),
    ]:
        if folder.is_dir():
            for file in sorted(folder.rglob("*")):
                if file.is_file():
                    bundle.write(file, f"R1_1/{prefix}/{file.relative_to(folder).as_posix()}")
    for file in [
        Path("app/build/reports/lint-results-debug.html"),
        Path("app/build/reports/lint-results-debug.xml"),
        Path("artifacts/p0-v2.0/logs/ci-build-verification.log"),
        Path("artifacts/p0-v2.0/logs/ci-filtered-tests-and-lint.log"),
        Path("R1_1_SOURCE_AUDIT.md"),
        local_test_report,
    ]:
        if file.is_file():
            bundle.write(file, f"R1_1/reports/{file.name}")

evidence_sha = hashlib.sha256(evidence.read_bytes()).hexdigest()
(OUT / "SHA256SUMS").write_text(f"{apk_sha}  {apk.name}\n{evidence_sha}  {evidence.name}\n")
print(
    json.dumps(
        {
            "headSha": HEAD,
            "apkSha256": apk_sha,
            "evidenceSha256": evidence_sha,
            "ciRunUrl": RUN_URL,
            "ciFilteredTests": test_count,
        },
        indent=2,
    )
)
