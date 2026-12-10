#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
exec java -Duser.timezone=GMT -Xmx1g -jar FixEngine.jar "$@"
