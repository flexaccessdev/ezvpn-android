# ezvpn-android

A native Kotlin/Jetpack Compose client for Android that connects to an
[`ezvpn`](https://github.com/flexaccessdev/ezvpn) server: dual-stack split
tunnel, optional tunnel DNS with split-DNS match domains (implemented by an
in-tunnel forwarder, since Android has no per-domain VPN DNS), underlay bypass,
always-on support. The Rust core (`libezvpn.so`, built from the `ezvpn` repo)
runs the data plane inside a `VpnService`; this repo is the app, the service,
and the pure-Kotlin `tunnelcore` module around it.

Design and the JNI contract are documented in the core repo:
[`docs/Android-App.md`](https://github.com/flexaccessdev/ezvpn/blob/main/docs/Android-App.md).

## Layout

| Module | What |
|---|---|
| `app` | The Compose app (`MainActivity`, screens under `ui/`), `EzvpnVpnService`, `TunnelsManager`, the encrypted secret/profile stores, and `EzvpnNative` (the JNI binding — its package and name are fixed by the symbols in `libezvpn.so`). |
| `tunnelcore` | Pure Kotlin, no Android dependency: IP/CIDR math (`IpPrefix`, `RouteMath`), the profile model + editor validation, the `VpnService.Builder` plan (`TunnelPlan`), split-DNS rules (`SplitDns`, `DnsProxy`), and the core's JSON shapes. Unit-tested on the JVM. |

## Requirements

- JDK 17, Android SDK with platform 37 and build-tools 37 (the Gradle wrapper
  brings Gradle itself; AGP 9 with built-in Kotlin).
- An Android 14+ (`minSdk` 34) 64-bit device: arm64-v8a or x86_64 (32-bit is
  not supported, per
  [Play's 64-bit requirement](https://developer.android.com/google/play/requirements/64-bit)).
  Development is done against an adb-connected device, since a `VpnService`
  cannot be exercised on the JVM: the arm64 Android Studio emulator (see
  [The emulator](#the-emulator)) or a phone.
- For FFI work: the sibling `../ezvpn` checkout, the Android NDK and
  `cargo-ndk` (see that repo's `build-android.sh`), and for arm64-v8a an arm64
  build host (`macvm`): each ABI's `libezvpn.so` is built on a host with that
  CPU.

`local.properties` (git-ignored) points Gradle at the SDK:
`sdk.dir=/path/to/Android/Sdk`.

## Building

By default the app downloads the pinned `libezvpn-android.zip` release asset of
the core repo (tag + sha256 in `gradle.properties`) and unpacks the
`jniLibs/<abi>/libezvpn.so` tree into `app/build/ezvpn-jnilibs`:

```bash
./gradlew :tunnelcore:test          # pure-Kotlin unit tests
./gradlew :app:testDebugUnitTest    # app-module JVM unit tests
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
ANDROID_SERIAL=<serial> ./gradlew :app:installDebug   # debug install on that device
```

Pin a newer core release with `scripts/bump-jnilibs.sh <tag>` (rewrites the
tag, the sha256, and the app version in `gradle.properties`).

CI (`.github/workflows/ci.yml`) checks the core pin, runs the tests, builds
the instrumented-test APK, and uploads the debug APK of every push/PR as the
`app-debug` workflow artifact. The manual release workflow
(`.github/workflows/release.yml`) tags `v<ezvpn.versionName>` and publishes the
unsigned release APK (a prerelease when run from a branch other than `main`).

### Release APK

```bash
scripts/build-release-apk.sh            # → dist/ezvpn-android-<version>.apk
scripts/build-release-apk.sh --bundle   # → dist/ezvpn-android-<version>.aab (for Play Console)
scripts/build-release-apk.sh --unsigned # no signing (not installable as is)
```

Google Play only accepts an App Bundle (`.aab`), on every track including
internal testing; `--bundle` builds one signed with the same keystore (Play
App Signing uses it as the upload key). Every upload needs a higher
`ezvpn.versionCode` in `gradle.properties`. The app's `ezvpn.versionName` /
`ezvpn.versionCode` are its own and independent of the pinned `ezvpn` release:
`scripts/bump-jnilibs.sh` only re-pins the core, whose version the app shows
next to its own.

The release key is a keystore outside the repo (default
`~/.config/ezvpn-android/release.jks`, override with `EZVPN_KEYSTORE`;
password from `EZVPN_KEYSTORE_PASSWORD` or prompted). The script creates it on
first use — back it up, devices only accept updates signed with the same key.
A release build cannot be installed over a debug build of the app (different
signature); uninstall the other one first.

Install the signed APK on a real device (the serial is required — there is
no default device):

```bash
RELEASE_DEVICE_SERIAL=<serial> scripts/install-release-apk.sh           # dist/ezvpn-android-<version>.apk
RELEASE_DEVICE_SERIAL=<serial> scripts/install-release-apk.sh --build   # build it first
RELEASE_DEVICE_SERIAL=<serial> scripts/install-release-apk.sh --launch  # and start the app
```

It verifies the signature with `apksigner` and refuses unsigned or
debug-signed APKs, and refuses to target the emulator (`EMULATOR_SERIAL`
overrides that serial).

### Local FFI development

To run against a local build of the core instead of the pinned release, build
it in the sibling checkout and set `EZVPN_LOCAL_JNILIBS=1` (only the exact
value `1` opts in; anything else uses the release):

```bash
# x86_64, on an x86_64 host:
(cd ../ezvpn && ./build-android.sh release)
# arm64-v8a, built on macvm's copy of ../ezvpn and fetched back:
(cd ../ezvpn && ci/unix/remote.sh -H macvm run ./build-android.sh release &&
  ci/unix/remote.sh -H macvm fetch dist/android/jniLibs/arm64-v8a dist/android/jniLibs/arm64-v8a)
EZVPN_LOCAL_JNILIBS=1 ANDROID_SERIAL=<serial> ./gradlew :app:installDebug
```

`scripts/run-device.sh` does all of it — builds the core for the device's ABI
(on the host `CORE_BUILD_HOSTS` in `.devtools.conf` names for it), installs
the debug APK, launches the app, and tails `logcat` for the `ezvpn` tag
(`--pinned` skips the local core and uses the release, `--no-core` skips
rebuilding it, `--no-log` skips logcat). It targets `ADB_SERIAL`, else
`EMULATOR_SERIAL`, else the single attached device:

```bash
export ANDROID_ADB_SERVER_PORT=15037 ADB_SERIAL=emulator-5554   # the MBP's emulator, through FlexTunnel
scripts/run-device.sh
```

### End-to-end tests

`scripts/e2e.sh` runs the instrumented tests (`app/src/androidTest`) on the
emulator against throwaway ezvpn servers on this machine: the tunnel, split
DNS, the in-place reconnect and the screens. See [docs/e2e.md](docs/e2e.md).

## Using the app

1. **Auth keys** (key icon): generate a key on the device or paste an
   `ed25519-sec:…` secret from another device. Put the shown `ed25519-pub:…`
   line on the server's `authorized_keys` file. Keys are shared by all
   profiles; deleting one does not affect profiles already saved with it.
2. **Add a profile** (+): server node id, the auth key, optional custom relay
   URLs (+ token, and whether they serve QUIC address discovery: turn it off
   for relays behind a Cloudflare Tunnel or another HTTP-only front), split-tunnel CIDRs (the server gateway is always routed),
   and optionally DNS servers with match domains.
3. Toggle the profile to connect. The first connect shows Android's VPN
   consent dialog. The detail screen shows the applied addresses, routes,
   bypass set, DNS setup, and a live "Connection path" readout (direct vs
   relay).

A lost session (the server restarted, or a heartbeat or idle timeout) is
reconnected in place on the same interface, shown as *Reconnecting…*; if the
server comes back with other addresses, the app connects afresh on a new
interface. While that fresh connect runs (seconds, and only after such a
server-side change), the routes stay up but the VPN's DNS servers are the
underlying network's, so the new session can resolve discovery and relay
names: in that window every app's lookups, match-domain names included, go to
the network's resolvers, as they would with the VPN off, instead of failing
against the stopped session. Keeping them in the tunnel would need the core to
take an explicit underlay resolver for its endpoints and relay probes. Network changes disconnect the tunnel (reconnect on the new
network), as in the Apple app. A
profile whose split-tunnel prefix overlaps the Wi-Fi/Ethernet subnet the device
is on is refused, since routing the local subnet into the tunnel would cut the
tunnel's own underlay off. For always-on VPN (Settings › Network › VPN › ezvpn),
the service connects the last-used profile when the system starts it.

### Split DNS

With DNS servers and match domains set, names under the match domains resolve
through the profile's servers over the tunnel and everything else keeps the
network's normal resolvers. Android's `VpnService` cannot express that, so the
app points the VPN's DNS at a proxy address inside the tunnel (`198.18.0.53` /
`fd7e:7a00:d45::53`) and the Rust core forwards each query to the right
resolver (Tailscale's MagicDNS approach). With servers but no match domains,
the servers answer every name, as on any VPN app.

## Logs

```bash
adb logcat -s ezvpn          # add -s <serial> with several devices attached
```

Both the Kotlin side and the Rust core log under the `ezvpn` tag.

## The emulator

The development emulator is the arm64 AVD `Pixel_9_API_37` on the MBP, used
from other machines through the MBP's adb server over FlexTunnel
(`ANDROID_ADB_SERVER_PORT=15037`, `emulator-5554`); the setup is in
`../devtools/claude/android.md`. Start it with both `-no-snapshot-load
-no-snapshot-save` (a stale Quick Boot snapshot fails with a `goldfish_pipe`
error).

Its networking is QEMU user-mode, but iroh still gets direct paths from it,
through the router's public address. It has no multicast, and its direct path
goes out through the router rather than over the LAN, so LAN paths can only be
checked on a real phone.

## Seeing and driving a device from a terminal

Useful when the device is remote (wireless adb, a VM, an emulator reached over
an ssh port forward) or when a script needs to watch the screen.

**Screenshots** — `adb exec-out screencap -p > shot.png` works everywhere and
needs no display. If an X display is available (a desktop session on the build
host), mirror the device with [scrcpy](https://github.com/Genymobile/scrcpy)
and capture its window with [scrot](https://github.com/resurrecting-open-source-projects/scrot):

```bash
DISPLAY=:0 scrcpy -s <serial> --window-title dev --max-size 1000 &   # live mirror (always -s: scrcpy refuses to pick among several devices)
WID=$(DISPLAY=:0 xdotool search --name '^dev$' | head -1)
DISPLAY=:0 scrot -o -w "$WID" shot.png      # just the device window (-o overwrites)
DISPLAY=:0 scrot -o shot.png                # the whole desktop
```

scrcpy keyboard shortcuts sent to that window reach the device (`xdotool key
--window "$WID" alt+n` opens the notification shade), but synthetic xdotool
mouse clicks do not register in scrcpy's SDL window — drive the device with
adb instead:

```bash
adb shell input tap X Y                 # coordinates in device pixels
adb shell input text 'hello%sworld'     # %s for a space
adb shell input keyevent KEYCODE_BACK   # keyevent 111 (ESCAPE) hides the keyboard without navigating back
adb shell 'uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml'  # widget tree with bounds
```

`uiautomator dump` sees Compose text and content descriptions with their
bounds, which is enough to find a field or button to tap. Two Compose quirks:
an unfocused text field is best tapped a little below its label's top edge, and
pressing BACK to dismiss the keyboard also dismisses a Compose dialog — tap the
dialog's button instead. Emulators with Gboard show a one-time "Try out your
stylus" sheet over the first text field; it swallows taps until cancelled.
