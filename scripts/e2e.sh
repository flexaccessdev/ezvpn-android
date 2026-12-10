#!/usr/bin/env bash
#
# End-to-end tests: the app on the development emulator, against throwaway
# ezvpn servers running on this machine. See docs/e2e.md.
#
#   1. the servers are the release binary of the tag the app's pinned
#      libezvpn comes from (ezvpn.releaseTag in gradle.properties), downloaded
#      once per tag into build/e2e/releases and checked against the sha256
#      digest GitHub reports for the asset — client and server speak one
#      protocol version and keep no backward compatibility. flexaccess-keys
#      comes the same way, at the tag that release's Cargo.lock pins. With
#      EZVPN_LOCAL_JNILIBS=1 the app links the local core build instead
#      (scripts/run-device.sh), so the servers are built from the sibling
#      ../ezvpn working tree;
#   2. two servers start here (site, dual-stack; locked, which authorizes
#      another key), each with a fresh identity and auth key, and one fresh
#      client key. A
#      server needs a TUN device: it runs as this user with CAP_NET_ADMIN in
#      its ambient set (sudo setpriv), which the `ip` commands it runs to
#      configure the device inherit, rather than as root;
#   3. the fixture site (scripts/e2e/fixtures) and a control endpoint that
#      restarts and renumbers site (scripts/e2e/control.py) listen on site's
#      tunnel addresses, and so does a DNS responder for the split-DNS zone
#      (scripts/e2e/dns.py, under sudo for port 53): the emulator cannot see
#      this machine, so what answers there came through the tunnel;
#   4. the instrumented tests (app/src/androidTest) install and run on the
#      device, given the servers' node ids and key fingerprints, the client
#      key and the ports.
#      The emulator finds the servers through iroh's n0 discovery and default
#      relays, as a real client would;
#   5. everything stops, whatever happened; the run's logs stay in
#      build/e2e/run.
#
# The device is ADB_SERIAL (default emulator-5554) on the adb server
# ANDROID_ADB_SERVER_PORT points at (the MBP's, through FlexTunnel: 15037).
# Needs Linux, sudo, uv, curl and internet access; a local server build needs
# cargo.
#
# Usage: scripts/e2e.sh [gradle arguments]
#   scripts/e2e.sh -Pandroid.testInstrumentationRunnerArguments.class=dev.flexaccess.ezvpn.TunnelE2eTest
#        scripts/e2e.sh --serve
#   --serve: no tests. Install the app, set it up with the run's key and a
#   profile per server (ManualSetup), print what to try, and keep the
#   servers up until interrupted.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."
SIBLING=../ezvpn
WORK=$PWD/build/e2e
RUN=$WORK/run
# Release binaries, apart from local builds: only a checked download lands here.
RELEASES_ROOT=$WORK/releases
TOOLS_ROOT=$WORK/tools
export ANDROID_SERIAL="${ADB_SERIAL:-emulator-5554}"

# The site server's networks, its alternate ones (renumber), and the locked
# server's. Each server's own address is the first in its network.
SITE_NET=10.231.1.0/24 SITE_IP=10.231.1.1
SITE_NET6=fd7a:e2e:1::/64 SITE_IP6=fd7a:e2e:1::1
ALT_NET=10.231.2.0/24 ALT_IP=10.231.2.1
ALT_NET6=fd7a:e2e:2::/64 ALT_IP6=fd7a:e2e:2::1
LOCKED_NET=10.231.3.0/24
DNS_ZONE=e2e.ezvpn.test

info() { echo "== $*"; }
die() { echo "e2e: error: $*" >&2; exit 1; }

case "${1:-}" in
  -h|--help) sed -n '2,44p' "${BASH_SOURCE[0]}"; exit 0 ;;
esac
serve=0
if [ "${1:-}" = --serve ]; then
  serve=1
  shift
  [ $# = 0 ] || die '--serve takes no other arguments'
fi
[ "$(uname -s)" = Linux ] || die 'the servers need Linux (a TUN device through CAP_NET_ADMIN)'
for tool in uv curl sudo setpriv; do command -v "$tool" >/dev/null || die "$tool not found"; done
sudo -n true 2>/dev/null || die 'sudo needs a password: run `sudo -v` first'

# One run at a time, before anything under build/e2e is touched: a run
# replaces build/e2e/run, which a running one's servers read their identity
# and keys from (and both would share the device and the addresses). An
# flock on fd 9, taken by uv's Python and held until this shell exits; what
# it starts gets fd 9 closed, so a leftover child can't keep the lock.
mkdir -p "$WORK"
exec 9>"$WORK/lock"
lock_status=0
uv run --no-project python -c '
import fcntl, sys
try:
    fcntl.flock(9, fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError:
    sys.exit(75)' || lock_status=$?
case $lock_status in
  0) ;;
  75) die "another e2e run is using $WORK" ;;
  *) die "could not lock $WORK/lock" ;;
esac

case "$(uname -m)" in
  x86_64) platform=linux-amd64 ;;
  aarch64|arm64) platform=linux-arm64 ;;
  *) die "no ezvpn release binary for Linux/$(uname -m)" ;;
esac

# Downloads release asset $3 of GitHub repo $1 at tag $2, a gzipped binary,
# and unpacks it to $4, once.
download_release_binary() {
  local repo=$1 tag=$2 asset=$3 dest=$4 digest tmp actual
  [ -x "$dest" ] && return
  info "downloading $repo $tag $asset"
  digest=$(curl -fsSL "https://api.github.com/repos/$repo/releases/tags/$tag" |
    uv run --no-project python -c '
import json, sys
assets = [a for a in json.load(sys.stdin)["assets"] if a["name"] == sys.argv[1]]
print(assets[0].get("digest") or "" if assets else "")' "$asset") ||
    die "could not read the $repo $tag release"
  [[ $digest == sha256:* ]] || die "$repo $tag has no sha256 digest for $asset"
  mkdir -p "$RELEASES_ROOT" "$(dirname "$dest")"
  tmp=$(mktemp "$RELEASES_ROOT/.download.XXXXXX")
  curl -fsSL -o "$tmp" "https://github.com/$repo/releases/download/$tag/$asset" ||
    { rm -f "$tmp"; die "could not download $asset from $repo $tag"; }
  actual=$(sha256sum "$tmp" | cut -d' ' -f1)
  [ "$actual" = "${digest#sha256:}" ] ||
    { rm -f "$tmp"; die "$asset from $repo $tag: sha256 $actual, release says ${digest#sha256:}"; }
  gunzip -c "$tmp" >"$tmp.bin" ||
    { rm -f "$tmp" "$tmp.bin"; die "could not decompress $asset from $repo $tag"; }
  rm -f "$tmp"
  chmod +x "$tmp.bin"
  mv "$tmp.bin" "$dest"
}

# The flexaccess-keys tag an ezvpn Cargo.lock (on stdin) pins: ezvpn takes
# the key format through flexaccess-iroh, so the lock is what names it.
keys_tag_of() { sed -n 's|^source = "git+https://github.com/flexaccessdev/flexaccess-keys?tag=\([^#"]*\)#.*|\1|p' | head -n 1; }

if [ "${EZVPN_LOCAL_JNILIBS:-}" = 1 ]; then
  command -v cargo >/dev/null || die 'cargo not found (needed to build the local server)'
  info "building ezvpn from the $SIBLING working tree"
  CARGO_TARGET_DIR=$WORK/cargo-target cargo install --locked --quiet \
    --path "$SIBLING" --bin ezvpn --root "$TOOLS_ROOT" --force
  built=$TOOLS_ROOT/bin/ezvpn
  keys_tag=$(keys_tag_of <"$SIBLING/Cargo.lock")
else
  tag=$(sed -n 's/^ezvpn\.releaseTag=//p' gradle.properties)
  [ -n "$tag" ] || die 'no ezvpn.releaseTag in gradle.properties'
  built=$RELEASES_ROOT/ezvpn-$tag/ezvpn
  download_release_binary flexaccessdev/ezvpn "$tag" "ezvpn-$platform.gz" "$built"
  keys_tag=$(curl -fsSL "https://raw.githubusercontent.com/flexaccessdev/ezvpn/$tag/Cargo.lock" |
    keys_tag_of) || die "could not read Cargo.lock at ezvpn $tag"
fi
[ -n "$keys_tag" ] || die 'could not find the flexaccess-keys tag in the ezvpn Cargo.lock'
keys=$RELEASES_ROOT/flexaccess-keys-$keys_tag/flexaccess-keys
download_release_binary flexaccessdev/flexaccess-keys "$keys_tag" "flexaccess-keys-$platform.gz" "$keys"

json_field() { uv run --no-project python -c 'import json, sys; print(json.load(sys.stdin)[sys.argv[1]])' "$1"; }

# --- servers, site and DNS ---------------------------------------------------
#
# Two servers, each with its own identity, auth key and runtime directory:
#   - site: dual-stack, authorizing the client key. Its tunnel addresses
#     carry the fixture site, the control endpoint and the DNS responder; its
#     alt config (same identity, other networks) is what renumber restarts it
#     on, so the client's in-place reconnect sees new network settings;
#   - locked: authorizes only another key, so the client is refused.

rm -rf "$RUN"
mkdir -p "$RUN/www" "$RUN/site-run" "$RUN/locked-run"
chmod 700 "$RUN"
cp scripts/e2e/fixtures/* "$RUN/www/"

ezvpn=$built

client=$("$keys" generate-client-key --json)
client_secret=$(json_field private_key <<<"$client")
json_field public_key_id <<<"$client" >"$RUN/site.authorized_clients"
"$keys" generate-client-key --json | json_field public_key_id >"$RUN/locked.authorized_clients"
# The iroh identity (<server>.key) locates a server; its auth key
# (<server>.auth.key) is what it proves on every connection, and the client
# pins that key's fingerprint.
for server in site locked; do
  "$ezvpn" generate-server-key -o "$RUN/$server.key" >/dev/null 2>&1
  "$keys" generate-server-key -o "$RUN/$server.auth.key" >/dev/null
done
node_id() { "$ezvpn" show-server-id -s "$RUN/$1.key" --json 2>/dev/null | json_field endpoint_id; }
fingerprint() { "$keys" show-server-key --private-key-file "$RUN/$1.auth.key"; }
site_node_id=$(node_id site)
locked_node_id=$(node_id locked)
site_fingerprint=$(fingerprint site)
locked_fingerprint=$(fingerprint locked)

# server_config <file> <key name> <network> [network6]
server_config() {
  {
    echo 'role = "vpnserver"'
    echo '[network]'
    echo "network = \"$3\""
    [ -z "${4:-}" ] || echo "network6 = \"$4\""
    echo '[auth]'
    echo "auth_key_file = \"$RUN/$2.auth.key\""
    echo "authorized_clients_file = \"$RUN/$2.authorized_clients\""
    echo '[iroh]'
    echo "secret_file = \"$RUN/$2.key\""
  } >"$1"
}
server_config "$RUN/site.toml" site "$SITE_NET" "$SITE_NET6"
server_config "$RUN/site-alt.toml" site "$ALT_NET" "$ALT_NET6"
server_config "$RUN/locked.toml" locked "$LOCKED_NET"

# Free ports for the site and the control endpoint (picked on loopback; the
# tunnel addresses are this run's alone).
read -r site_port control_port < <(uv run --no-project python -c '
import socket
socks = [socket.socket() for _ in range(2)]
for s in socks: s.bind(("127.0.0.1", 0))
print(*(s.getsockname()[1] for s in socks))')

uv run --no-project python -c '
import json, sys
ezvpn, run = sys.argv[1:]
def argv(config):
    return [ezvpn, "server", "start", "-c", f"{run}/{config}.toml"]
print(json.dumps({
    "site": {
        "configs": {"main": argv("site"), "alt": argv("site-alt")},
        "env": {"EZVPN_RUNTIME_DIR": f"{run}/site-run"},
        "log": f"{run}/site.log",
    },
    "locked": {
        "configs": {"main": argv("locked")},
        "env": {"EZVPN_RUNTIME_DIR": f"{run}/locked-run"},
        "log": f"{run}/locked.log",
    },
}))' "$ezvpn" "$RUN" >"$RUN/servers.json"

pids=()
cleanup() {
  # The control endpoint runs as this user under a root sudo: stop it by its
  # own pid, and its servers stop with it.
  if [ -s "$RUN/control.pid" ]; then kill "$(cat "$RUN/control.pid")" 2>/dev/null || true; fi
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
  if [ -s "$RUN/dns.pid" ]; then sudo -n kill "$(cat "$RUN/dns.pid")" 2>/dev/null || true; fi
  wait 2>/dev/null || true
}
trap cleanup EXIT
# A signal exits through the EXIT trap too, so the servers stop with us.
trap 'exit 130' INT
trap 'exit 143' TERM

info "starting the e2e servers ($("$ezvpn" --version))"
# uv's Python, by an absolute path root can run too.
python=$(uv python find --managed-python 3.13 2>/dev/null || uv python find 3.13)
# As this user, with CAP_NET_ADMIN in the ambient set for the servers and the
# `ip` commands they run; it writes its own pid to control.pid.
sudo -n setpriv --reuid="$(id -u)" --regid="$(id -g)" --init-groups \
  --inh-caps=+net_admin --ambient-caps=+net_admin -- \
  "$python" -I "$PWD/scripts/e2e/control.py" "$RUN/control.pid" "$site_port" "$control_port" \
  "$RUN/servers.json" "$RUN/www" "$SITE_IP" "$SITE_IP6" "$ALT_IP" "$ALT_IP6" >"$RUN/control.log" 2>&1 9>&- &
pids+=($!)
# Root for port 53.
# It writes its own pid (sudo's child) to dns.pid, for cleanup to stop as root.
sudo -n "$python" -I "$PWD/scripts/e2e/dns.py" "$RUN/dns.log" "$RUN/dns.pid" "$DNS_ZONE" "$SITE_IP" "$SITE_IP" "$SITE_IP6" \
  >"$RUN/dns.out" 2>&1 9>&- &
pids+=($!)

# Ready once both servers print their id and the site, the control endpoint
# (which sees its servers running) and the DNS responder answer on the
# site's tunnel address.
logs=("$RUN/site.log" "$RUN/locked.log" "$RUN/control.log" "$RUN/dns.out")
ready=0
for _ in $(seq 60); do
  if [ "$(grep -l "Node ID" "$RUN/site.log" "$RUN/locked.log" 2>/dev/null | wc -l)" -eq 2 ] &&
    curl -fsS --max-time 3 -o /dev/null "http://$SITE_IP:$site_port/" &&
    curl -fsS --max-time 3 -o /dev/null "http://$SITE_IP:$control_port/health" &&
    grep -q listening "$RUN/dns.log" 2>/dev/null; then
    ready=1
    break
  fi
  # /proc, not kill -0: these are sudo processes, which this user cannot signal.
  for pid in "${pids[@]}"; do [ -d "/proc/$pid" ] || break 2; done
  sleep 1
done
if [ "$ready" != 1 ]; then
  echo 'the e2e servers did not come up:' >&2
  tail -n 20 "${logs[@]}" >&2
  exit 1
fi
echo "   site   $site_node_id ($site_fingerprint), http://$SITE_IP:$site_port, control on $control_port"
echo "   locked $locked_node_id ($locked_fingerprint)"

# --- serve: set the app up for trying by hand ------------------------------------

if [ "$serve" = 1 ]; then
  info "installing the app on $ANDROID_SERIAL"
  ./gradlew :app:installDebug :app:installDebugAndroidTest --console=plain -q 9>&-
  info "setting it up"
  # am instrument, not connectedAndroidTest: that uninstalls the app after.
  setup=$(adb shell am instrument -w \
    -e manualSetup true \
    -e siteNodeId "$site_node_id" \
    -e lockedNodeId "$locked_node_id" \
    -e siteFingerprint "$site_fingerprint" \
    -e lockedFingerprint "$locked_fingerprint" \
    -e authKey "$client_secret" \
    -e sitePort "$site_port" \
    -e controlPort "$control_port" \
    -e class dev.flexaccess.ezvpn.ManualSetup \
    dev.flexaccess.ezvpn.test/androidx.test.runner.AndroidJUnitRunner 9>&-)
  if ! grep -q 'OK (1 test)' <<<"$setup" || grep -q 'AssumptionViolated' <<<"$setup"; then
    echo "$setup" >&2
    die 'the app setup failed'
  fi
  adb shell am start -n dev.flexaccess.ezvpn/.MainActivity >/dev/null 9>&-
  control="http://$SITE_IP:$control_port"
  cat <<EOT

The app on $ANDROID_SERIAL has four profiles (VPN consent already granted):
  site                    the dual-stack server
  site split DNS          the same, resolving *.$DNS_ZONE through the tunnel
  locked                  a server that refuses this key
  site wrong fingerprint  the site, pinning the locked server's key: refused
                          before this device sends its key

Connected to site, the emulator's browser reaches:
  http://$SITE_IP:$site_port/   http://[$SITE_IP6]:$site_port/   (and /page2.html)
With site split DNS, also any name in the zone, e.g. http://www.$DNS_ZONE:$site_port/

Things to do to the site server, from this machine:
  curl -X POST $control/site/restart     # the app reconnects in place
  curl -X POST $control/site/pause/20    # down for 20 s, then back
  curl -X POST $control/site/renumber    # new addresses: connects afresh on a new
                                         # interface (site then at http://$ALT_IP:$site_port/,
                                         # control at http://$ALT_IP:$control_port)
  curl -X POST <control>/site/reset      # back to the main network
Logs: $RUN (site.log, control.log, dns.log), and adb logcat -s ezvpn

Servers up until interrupted (Ctrl-C).
EOT
  wait "${pids[@]}" || true
  die 'the servers stopped'
fi

# --- tests -----------------------------------------------------------------------

info "running the instrumented tests on $ANDROID_SERIAL"
arg=-Pandroid.testInstrumentationRunnerArguments
status=0
./gradlew :app:connectedDebugAndroidTest --console=plain \
  "$arg.siteNodeId=$site_node_id" \
  "$arg.lockedNodeId=$locked_node_id" \
  "$arg.siteFingerprint=$site_fingerprint" \
  "$arg.lockedFingerprint=$locked_fingerprint" \
  "$arg.authKey=$client_secret" \
  "$arg.sitePort=$site_port" \
  "$arg.controlPort=$control_port" \
  "$@" 9>&- || status=$?

if [ "$status" != 0 ]; then
  for log in "$RUN/site.log" "$RUN/locked.log" "$RUN/control.log" "$RUN/dns.log"; do
    info "$(basename "$log")"
    tail -n 30 "$log" || true
  done
fi
exit "$status"
