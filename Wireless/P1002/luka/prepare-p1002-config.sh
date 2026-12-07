#!/bin/bash
set -euo pipefail
if [ "$#" -ne 2 ]; then
    echo "Usage: $0 LUKA_SOURCE BUILD_DIRECTORY" >&2
    exit 2
fi
src=$1
mount=$2
work=$(mktemp -d "${TMPDIR:-/tmp}/p1002-config.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work/carplay/root" "$work/unit" "$mount/p1002-config-candidate"
cp "$mount"/p1002-config-input/*.conf "$mount"/p1002-config-input/{smartphone_integrator.json,dio_manager.json,boot.sh} "$work/unit/"
cp "$mount/p1002-config-input/carplay_child.json" "$work/carplay/"
python3 - "$src/install_MoreIncredibleBash/mod/custom.sh" "$work/custom.sh" <<'PY'
import sys
from pathlib import Path
src, dest = map(Path, sys.argv[1:])
text = src.read_text()
start = text.index('echo "custom.sh: CarPlay $ACTION"')
functions = text[:start]
assert functions.count('src=/mnt/system/etc/$profile') == 1
functions = functions.replace('src=/mnt/system/etc/$profile', 'src=$P1002_UNIT/$profile')
dest.write_text(functions + '''
CFG=$P1002_UNIT/smartphone_integrator.json
DIO=$P1002_UNIT/dio_manager.json
WIRELESS_ACTIVE=1
patch_json || exit 1
patch_dio || exit 1
patch_pf || exit 1
''')
PY
P1002_UNIT="$work/unit" bash "$work/custom.sh" install
bash "$src/wireless/integration/rc_local_manage.sh" preflight "$work/unit/rc.local" "$work/unit/boot.sh"
bash "$src/wireless/integration/rc_local_manage.sh" install "$work/unit/rc.local" "$work/unit/boot.sh"
bash "$src/wireless/integration/rc_local_manage.sh" check "$work/unit/rc.local" "$work/unit/boot.sh"
grep -q 'carplay_startup.sh' "$work/unit/smartphone_integrator.json"
grep -q 'Wireless CarPlay on the local access point' "$work/unit/pf.conf"
cp "$work/unit/"{smartphone_integrator.json,dio_manager.json,boot.sh,rc.local,pf.conf,pf.ecm0.conf,pf.mlan0.conf,pf.ppp0.conf} "$mount/p1002-config-candidate/"
sha256sum "$mount/p1002-config-candidate/"*
