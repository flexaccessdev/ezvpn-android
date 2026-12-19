# End-to-end tests

`scripts/e2e.sh` runs the app's tunnel for real: on the development emulator,
against throwaway ezvpn servers on the machine that runs the script. The
tests take about two minutes once the servers are up.

```sh
export ANDROID_ADB_SERVER_PORT=15037 ADB_SERIAL=emulator-5554
scripts/e2e.sh                   # every test, against the pinned release

# One class or test: extra arguments go to gradle.
scripts/e2e.sh -Pandroid.testInstrumentationRunnerArguments.class=dev.flexaccess.ezvpn.ReconnectE2eTest

# Against a core change in ../ezvpn:
scripts/run-device.sh --no-log   # the local core build, for the device's ABI
EZVPN_LOCAL_JNILIBS=1 scripts/e2e.sh
```

`scripts/e2e.sh --serve` runs no tests: it starts the same servers, installs
the app with the run's key and a profile for each case (`ManualSetup`:
`site`, `site split DNS`, `locked`, `site wrong fingerprint`), prints the addresses to try and the
`curl` commands that restart, pause and renumber the site server, and keeps
everything up until interrupted.

One run at a time: a second one, while the first is going, stops at once
(`build/e2e/lock`). The script needs Linux (the servers' TUN devices),
passwordless `sudo` for two things only — starting the control endpoint as
this user with `CAP_NET_ADMIN` in its ambient set (`setpriv`), which the
servers it starts and their `ip` commands inherit, and the DNS responder's
port 53 — plus uv, curl and internet access.

## What runs where

| Piece | Where |
| --- | --- |
| The app and the tests | the MBP's emulator, `emulator-5554`, through the MBP's adb server (`ANDROID_ADB_SERVER_PORT=15037`, see `../devtools/claude/android.md`) |
| Two servers | this machine, as this user with an ambient `CAP_NET_ADMIN` for their TUN devices: the release binary of the pinned core tag (`ezvpn.releaseTag` in `gradle.properties`); a fresh iroh identity and auth key each (the tests pin the auth keys' `SHA384:` fingerprints), and one fresh client key |
| The fixture site and the control endpoint | `scripts/e2e/control.py`, on the `site` server's tunnel addresses: serves `scripts/e2e/fixtures`, restarts and renumbers `site`, and serves the logs |
| The DNS responder | `scripts/e2e/dns.py` (root, for port 53) on `site`'s tunnel address |

The servers and the app speak one protocol version and keep no backward
compatibility, so the servers are the release of the tag the app's libezvpn
comes from (`ezvpn-linux-<arch>.gz`), and `flexaccess-keys` at the tag that
release's `Cargo.lock` pins (ezvpn takes the key format through
flexaccess-iroh). Each is downloaded once per tag into
`build/e2e/releases` and checked against the sha256 digest GitHub reports for
the asset, then unpacked. With `EZVPN_LOCAL_JNILIBS=1` the app links the local core build, so
the server is built from the sibling `../ezvpn` working tree instead (into
`build/e2e/tools`, which needs cargo).

The emulator finds the servers through iroh's n0 discovery and default relays,
as a real client would, so they need nothing but internet access. The device
cannot see this machine: the site, the control endpoint and the DNS responder
listen only on the `site` server's tunnel addresses (bound with
`IP_FREEBIND`, so they outlive the TUN device across a restart), so whatever
answers there came through the tunnel.

| Server | Networks | Role |
| --- | --- | --- |
| `site` | `10.231.1.0/24` + `fd7a:e2e:1::/64`, the server at `.1` / `::1`; renumbered: `10.231.2.0/24` + `fd7a:e2e:2::/64` | Authorizes the client key. Carries the site, the control endpoint, and the responder for `e2e.ezvpn.test`. |
| `locked` | `10.231.3.0/24` | Authorizes another key: the client is refused. Its key fingerprint, pinned for `site`, is the wrong one. |

The control endpoint's `restart`, `renumber` and `pause/<seconds>` answer
first and act half a second later, since the test asks through the very tunnel
they take down; `pause` brings the server back by itself.

## The tests

Each test sets up what it needs (`E2e.reset`: the VPN consent granted through
`appops`, the test key, no profiles) and connects its own session. They reach
the servers with plain sockets from the app's process, which the VPN routes
like any app's. Without the arguments the script passes, every test skips, so
a plain `./gradlew connectedAndroidTest` passes without servers.

`TunnelE2eTest`, the tunnel:
- both families reach the server; the interface gets the assigned addresses
  and routes only the server's own (`/32` and `/128`), and the server logged
  the address it assigned;
- the alt network, on the same machine but on no route, is not reached;
- split DNS: a name in the match domain resolves through the in-tunnel
  forwarder to the responder, and one outside it goes to the network's
  resolvers without the responder hearing of it;
- DNS servers without match domains answer every name;
- a server that does not authorize the key ends the connect with an
  authentication error, and logs the key by the `mldsa87-id:`
  public key ID the app shows;
- a server that cannot prove the key the profile pins (the site, pinned to
  the locked server's fingerprint) ends the connect with *server key not
  proven* before the client key is sent, and the server logs that the client
  rejected its proof.

`ReconnectE2eTest`, a lost session:
- a restarted server is reconnected in place: *Reconnecting…* with the
  interface kept, then connected again with the same address and start time;
- the split-DNS forwarder works again after that reconnect;
- a server back on other networks makes the app connect afresh on a new
  interface with the new addresses and routes (and back again);
- with split DNS on, that fresh connect still finds the server (the service
  holds the routes on an interface with the underlying network's resolvers
  meanwhile, not the stopped forwarder), and the forwarder answers again after;
- a disconnect while reconnecting ends the session cleanly, and a fresh
  connect works once the server is back.

`StandbyE2eTest`, network changes (it turns the emulator's Wi-Fi off and on
with `cmd wifi`; cellular stays up, on the same `/24` as Wi-Fi, so the tests
route only the Wi-Fi address):
- a route that overlaps the Wi-Fi network starts the session on standby: up,
  with its addresses, but nothing routed and the site out of reach; off Wi-Fi
  the routes come back with the same address and start time, back on Wi-Fi it
  stands by again, and resuming once more makes no new handshake on the
  server;
- with split DNS, leaving Wi-Fi brings cellular's resolvers: the service
  connects afresh, and names in and outside the match domain resolve.

`FirstConnectE2eTest`, a first connect to a server that is down (paused
through the control endpoint while connected, since nothing reaches it
otherwise):
- it stays on *Connecting…* instead of failing, a disconnect then ends the
  retries without an error (the native connect returns too, well before the
  server is back), and a connect after that comes up once the server is back;
- turning Wi-Fi off during the wait ends the connect and begins it again on
  cellular, which is the one that comes up once the server is back.
- `StandbyE2eTest` also covers a connect afresh waiting for a down server:
  each Wi-Fi change during the wait holds the interface again, planned for
  the new networks (no route to the Wi-Fi address on Wi-Fi, the full routes
  off it), and the session comes up on standby once the server is back.

`ScreensE2eTest`, the screens (Compose test rule):
- add a profile in the editor (the picked key shown by its public key ID,
  a malformed server key fingerprint refused on save), connect from its
  detail screen, see it connected with its routes and connection path,
  disconnect;
- the key list shows each key's public key ID and copies it;
- the linked core says which refusal a pasted secret gets, mistyped or not a key, and the key list says so;
- the list's switch connects and disconnects;
- the QUIC address discovery switch is off-limits without custom relays and
  saves off with one;
- a relay token is refused with a relay URL that is not `https://` or
  `wss://`, nor `http://` or `ws://` on the device: the error names it on the
  relay URLs, scrolled into view on save, and the profile saves once every
  relay URL is.

## When a test fails

The script prints the servers', control endpoint's and responder's log tails.
The whole run — logs, configs, keys — stays in `build/e2e/run`, and gradle's
report is at `app/build/reports/androidTests/connected/debug/index.html`.
