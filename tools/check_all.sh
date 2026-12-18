#!/bin/bash
# Run all offline checks (shell syntax, Python unit/integration suites, APK builds).
set -euo pipefail
cd "$(dirname "$0")/.."

echo "==> Shell syntax checks"
for s in tools/*.sh; do
  bash -n "$s"
done
if command -v shellcheck >/dev/null 2>&1; then
  shellcheck tools/*.sh
fi

echo "==> Python offline suites"
python3 -B tools/test_guard.py
python3 -B tools/test_media.py
python3 -B tools/test_tls_session.py
python3 -B tools/test_library.py
python3 -B tools/test_astra_server.py
python3 -B tools/test_cast.py
python3 -B tools/test_security_boundaries.py
python3 -B tools/test_web_dashboard.py
python3 -B tools/test_netwatch.py
QT_QPA_PLATFORM=offscreen /usr/bin/python3 -B tools/test_remote.py
QT_QPA_PLATFORM=offscreen /usr/bin/python3 -B tools/test_companion.py

echo "==> APK builds & signature/permission verification"
./tools/build.sh settings
./tools/build.sh screen
./tools/build.sh media

echo "ALL CHECKS PASSED"
