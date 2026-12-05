# Minecraft JPE Online

The main installation is a single Android APK for Minecraft Java 1.8.8:

* `client/` contains the 3D renderer, input client, and embedded Java-protocol
  service. The client binds directly to its embedded service through Android's
  local Binder; no loopback socket or second app is involved.
* `framework/` remains available as an optional standalone framework APK. Its
  service listens on `ws://127.0.0.1:8765/wisp` and is not required when using
  the combined client.

Both projects target API 10 (Android 2.3.3) and use Java 6-compatible syntax.
The combined client connects directly to offline-mode Java 1.8.8 servers over
TCP or Eaglercraft 1.8.8 servers over `ws://` and `wss://`. Online-mode Java
authentication is not supported. Secure WebSocket connections use bundled
Bouncy Castle TLS 1.2 with certificate and hostname verification.

## Build and launch

Install an Android SDK containing API 10 and Ant support. Create a
`local.properties` file in the project being built with `sdk.dir` set to the
local Android SDK path. Before building the combined APK, fetch and prepare its
TLS dependencies, then build from the repository root:

```sh
mvn -f client/pom.xml dependency:copy-dependencies
python3 client/prepare-tls-jars.py
ant -f client/build.xml debug
```

Install and launch **Minecraft JPE Online** and enter an offline-mode username
and either a Java server address (`host:port`) or an Eaglercraft WebSocket URL.
No separate framework app needs to be installed or kept running. To build the
optional standalone framework APK, use
`ant -f framework/build.xml debug`.

The client uses a Java 1.8.8 protocol-47 registry covering every catalogued
block metadata state and item damage variant, all entity type IDs, and
original 16x16 pixel-art atlases for blocks, items, mobs, and basic UI. The
atlas art is intentionally original rather than an official Minecraft
resource pack; a few retained Luanti Minetest Game tiles are freely licensed
and credited in
[ATTRIBUTION.txt](./client/assets/default_pack/ATTRIBUTION.txt). The default
player billboard is an original generic blue-shirt avatar, not an official
Steve skin. Registry ID formulas, atlas dimensions, and UV layout are defined
in [registry.txt](./client/assets/default_pack/registry.txt). Optional pack
files can override the bundled files under `MCThinClient/pack` on external
storage. A custom `player.png` is a 16x32 transparent sprite; legacy external
`steve.png` 64x32 classic skins remain supported.
The compact client protocol and WISP envelope are described in
[PROTOCOL.md](./PROTOCOL.md).

## Checks

Pure-Java world and mesher tests live under `client/test`. The repository also
contains Node bridge protocol tests under `server/`; that optional bridge is
not used by the direct-connection architecture.
