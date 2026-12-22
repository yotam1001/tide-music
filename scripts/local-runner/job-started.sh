#!/bin/bash
# Runs before every job on the maintainer's Linux runner (outside the checkout).
set -euo pipefail
# The runner writes this file. Never run another repository's pull request here.
python3 -I - "$GITHUB_EVENT_PATH" "$GITHUB_REPOSITORY" <<'PY'
import json, sys
event = json.load(open(sys.argv[1], encoding='utf-8'))
pull = event.get('pull_request')
if pull and ((pull['head'].get('repo') or {}).get('full_name') != sys.argv[2]):
    sys.exit('Refusing a forked pull request on the local runner.')
PY
# Container and sudo steps leave root-owned files that would break checkout.
sudo chown -R ci:ci /home/ci/runner/_work
# Rebuilt test images leave untagged layers behind.
docker image prune --force >/dev/null
