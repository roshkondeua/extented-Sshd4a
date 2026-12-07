#!/usr/bin/env bash
# Build the example CLI of github.com/melbahja/goph (MIT) as static linux/arm64 and linux/arm (ARMv7)
# binaries for the Sshd4a package manager, and (re)write the goph lines of docs/pkg-index/default.list.
# Run by .github/workflows/goph-build.yml; needs Go >= 1.25, qemu-user (smoke test).
set -euxo pipefail

REF=${GOPH_REF:-f09ed48}
ROOT=$(git rev-parse --show-toplevel)
WORK=$(mktemp -d)
OUT="$ROOT/docs/pkg-index/binaries"
BASE=https://raw.githubusercontent.com/roshkondeua/extented-Sshd4a/main/docs/pkg-index/binaries

git clone https://github.com/melbahja/goph "$WORK/goph"
cd "$WORK/goph"
git checkout "$REF"
SHORT=$(git rev-parse --short=7 HEAD)
cp "$ROOT/tools/goph/dns_android.go" examples/goph/
go version

build() { # arch goarm outfile
    GOOS=linux GOARCH="$1" GOARM="$2" CGO_ENABLED=0 \
        go build -trimpath -ldflags "-s -w" -o "$OUT/$3" ./examples/goph
}
mkdir -p "$OUT"
build arm64 "" goph-aarch64
build arm 7 goph-armv7
file "$OUT/goph-aarch64" "$OUT/goph-armv7"

# smoke test: the binary starts and knows its flags
qemu-aarch64 "$OUT/goph-aarch64" -h 2>&1 | tee "$WORK/h64.txt" || true
grep -q -- '-ip' "$WORK/h64.txt"
qemu-arm "$OUT/goph-armv7" -h 2>&1 | tee "$WORK/h32.txt" || true
grep -q -- '-ip' "$WORK/h32.txt"

mkdir -p "$ROOT/docs/third-party"
cp LICENSE "$ROOT/docs/third-party/goph-LICENSE.txt"

python3 - "$ROOT/docs/pkg-index/default.list" "$OUT" "$BASE" "$SHORT" <<'PY'
import hashlib, sys
idx, out, base, short = sys.argv[1:5]
lines = [l for l in open(idx).read().splitlines() if not l.startswith('goph|')]
for arch, fn in (('arm64-v8a', 'goph-aarch64'), ('armeabi-v7a', 'goph-armv7')):
    sha = hashlib.sha256(open(f'{out}/{fn}', 'rb').read()).hexdigest()
    lines.append(f'goph|{arch}|git-{short}|{base}/{fn}|{sha}|goph')
open(idx, 'w').write('\n'.join(lines) + '\n')
PY
grep '^goph|' "$ROOT/docs/pkg-index/default.list"
