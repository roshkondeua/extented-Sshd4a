#!/usr/bin/env bash
# Build github.com/odsakr/sheftprun (SSH command/file tool with password auth, failover and SOCKS5) from a
# PINNED commit as static linux/arm64 and linux/arm (ARMv7) binaries for the Sshd4a package manager, keep a
# source snapshot in this repository (in case upstream disappears) and rewrite the sheftprun lines of
# docs/pkg-index/default.list.
# Run by .github/workflows/sheftprun-build.yml. Needs Go, qemu-user, openssh-server, python3, sudo.
#
#   SHEFT_REF          commit to build (default: the reviewed one)
#   SHEFT_UPDATE_DEPS  1 (default) = refresh golang.org/x/{crypto,net,sys} to the latest versions before
#                      building; the upstream integration tests then decide whether the result is usable
set -euxo pipefail

REF=${SHEFT_REF:-000c874f4f1b65279258868a4e740823b8b325b4}
UPDATE_DEPS=${SHEFT_UPDATE_DEPS:-1}
ROOT=$(git rev-parse --show-toplevel)
WORK=$(mktemp -d)
OUT="$ROOT/docs/pkg-index/binaries"
TP="$ROOT/docs/third-party"
BASE=https://raw.githubusercontent.com/roshkondeua/extented-Sshd4a/main/docs/pkg-index/binaries

git clone https://github.com/odsakr/sheftprun "$WORK/src"
cd "$WORK/src"
git checkout "$REF"
FULL=$(git rev-parse HEAD)
SHORT=${FULL:0:7}

# 1. source snapshot (without upstream's prebuilt binaries)
mkdir -p "$TP" "$OUT"
git archive --format=tar.gz --prefix="sheftprun-$SHORT/" -o "$TP/sheftprun-src-$SHORT.tar.gz" HEAD -- . ':(exclude)releases'

# 2. dependencies
go version
if [ "$UPDATE_DEPS" = 1 ]; then
    go get golang.org/x/crypto@latest golang.org/x/net@latest golang.org/x/sys@latest
fi
go mod tidy
go vet ./...
git diff --stat -- go.mod go.sum || true

# 3. upstream integration tests (real sshd with/without SFTP, SOCKS5, failover) on a host build of the same code
CGO_ENABLED=0 go build -trimpath -o "$WORK/sheftprun-host" .
bash tests/integration.sh "$WORK/sheftprun-host" 2>&1 | tee "$WORK/integration.txt"
if grep -q '^FAIL' "$WORK/integration.txt"; then
    echo "upstream integration tests failed - not publishing" >&2
    exit 1
fi

# 4. target builds
build() { # goarch goarm outfile
    GOOS=linux GOARCH="$1" GOARM="$2" CGO_ENABLED=0 \
        go build -trimpath -ldflags "-s -w -X main.version=git-$SHORT" -o "$OUT/$3" .
}
build arm64 "" sheftprun-aarch64
build arm 7 sheftprun-armv7
file "$OUT/sheftprun-aarch64" "$OUT/sheftprun-armv7"
qemu-aarch64 "$OUT/sheftprun-aarch64" version | tee "$WORK/v64.txt"
grep -q "git-$SHORT" "$WORK/v64.txt"
qemu-arm "$OUT/sheftprun-armv7" version | tee "$WORK/v32.txt"
grep -q "git-$SHORT" "$WORK/v32.txt"

# 5. provenance note
cat > "$TP/sheftprun-NOTICE.txt" <<NOTE
sheftprun - https://github.com/odsakr/sheftprun
Built by CI (tools/sheftprun/build.sh) from commit $FULL.
Dependencies refreshed before the build: $UPDATE_DEPS (golang.org/x/crypto, golang.org/x/net, golang.org/x/sys).
Upstream repository contained no LICENSE file at that commit; ask the author before redistributing outside this project.
A snapshot of the source is kept next to this file: sheftprun-src-$SHORT.tar.gz
NOTE

# 6. package index
python3 - "$ROOT/docs/pkg-index/default.list" "$OUT" "$BASE" "$SHORT" <<'PY'
import hashlib, sys
idx, out, base, short = sys.argv[1:5]
lines = [l for l in open(idx).read().splitlines() if not l.startswith('sheftprun|')]
for arch, fn in (('arm64-v8a', 'sheftprun-aarch64'), ('armeabi-v7a', 'sheftprun-armv7')):
    sha = hashlib.sha256(open(f'{out}/{fn}', 'rb').read()).hexdigest()
    lines.append(f'sheftprun|{arch}|git-{short}|{base}/{fn}|{sha}|sheftprun')
open(idx, 'w').write('\n'.join(lines) + '\n')
PY
grep '^sheftprun|' "$ROOT/docs/pkg-index/default.list"
