#!/usr/bin/env python3
"""Report the first failing API36 Candidate business round."""
from __future__ import annotations

import argparse
import json
from pathlib import Path


def read_json(path: Path) -> dict:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


def classify(rounds_root: Path, candidate_session: Path, failure_classification: Path | None = None) -> dict:
    for number in range(1, 7):
        round_name = f"round_{number:02d}"
        directory = rounds_root / round_name
        metadata = read_json(directory / "round-metadata.json")
        status = metadata.get("roundStatus")
        if status and status != "PASS":
            return {
                "schema": "candidate-first-failure/1.0",
                "status": "FAIL",
                "classification": metadata.get("failureClassification") or "CANDIDATE_ROUND_FAILURE",
                "failedRound": round_name,
                "failedStage": metadata.get("failedStage"),
                "rootCause": metadata.get("rootCause") or metadata.get("failureRootCause"),
                "lastSuccessfulStage": metadata.get("lastSuccessfulStage"),
                "testsExecuted": metadata.get("testsExecuted"),
                "testsPassed": metadata.get("testsPassed"),
                "testsFailed": metadata.get("testsFailed"),
                "sourceSha": metadata.get("sourceSha") or metadata.get("candidateSourceSha"),
                "apkSha256": metadata.get("apkSha256"),
                "metadataPath": str((directory / "round-metadata.json").as_posix()),
            }
    for filename in ("emulator_exit_status.json", "emulator_process_status.json"):
        receipt = read_json(candidate_session / filename)
        if receipt.get("classification"):
            return {
                "schema": "candidate-first-failure/1.0",
                "status": "FAIL",
                "classification": receipt["classification"],
                "failedRound": None,
                "failedStage": receipt.get("failedStage"),
                "rootCause": receipt.get("rootCause") or receipt.get("reason"),
                "evidencePath": str((candidate_session / filename).as_posix()),
            }
    if failure_classification and failure_classification.is_file():
        fields = {}
        for line in failure_classification.read_text(encoding="utf-8", errors="replace").splitlines():
            key, separator, value = line.partition("=")
            if separator:
                fields[key] = value
        if fields.get("classification"):
            return {
                "schema": "candidate-first-failure/1.0",
                "status": "FAIL",
                "classification": fields["classification"],
                "failedRound": None,
                "failedStage": fields.get("failed_step"),
                "rootCause": fields.get("root_cause") or fields.get("reason"),
                "evidencePath": str(failure_classification.as_posix()),
            }
    return {
        "schema": "candidate-first-failure/1.0",
        "status": "FAIL",
        "classification": "CANDIDATE_RUNTIME_FAILURE",
        "failedRound": None,
        "failedStage": None,
        "rootCause": "No failed-round metadata or API36 session classification receipt was found.",
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--rounds-root", required=True)
    parser.add_argument("--candidate-session", required=True)
    parser.add_argument("--failure-classification")
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    result = classify(
        Path(args.rounds_root),
        Path(args.candidate_session),
        Path(args.failure_classification) if args.failure_classification else None,
    )
    destination = Path(args.output)
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
