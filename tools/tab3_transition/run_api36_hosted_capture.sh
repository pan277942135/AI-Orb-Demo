#!/usr/bin/env bash
set -euo pipefail

workspace="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/../.." && pwd)}"
exec bash "$workspace/tools/tab3_transition/run_api36_candidate_session.sh"
