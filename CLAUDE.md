# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

ZstdNet is a Minecraft Java Edition mod that transparently compresses relayed
client↔server traffic with ZSTD (via `zstd-jni`) to cut public bandwidth in
high-repetition scenarios (Create-based / large modpack servers, FRP/NAT-traversal
setups). It works by running a **TCP proxy** that compresses Minecraft packets, with
**raw UDP passthrough** on the same local port for voice chat and same-port-UDP mods
(Simple Voice Chat, Sable / Create Aeronautics).

The end-user docs are the authoritative spec for runtime behavior, config keys, and
commands — read them before changing proxy/config semantics:
`README.en-US.md` and `README.zh-CN.md`.

## Repository layout — multi-loader monorepo

This is **not a single Gradle project**. It is twenty-one parallel, independent projects
(nineteen mod variants + one Bukkit/Spigot plugin + one Velocity plugin; each with its own `build.gradle` / `settings.gradle`
— there is no root settings.gradle), plus a shared **`mods/common`** source-only module that is the
single source of truth for the loader-agnostic core:

```
mods/common                      single-source core (compiled into every variant)
mods/1.16.5/zstdnet-forge        Forge 1.16.5        JDK 8   (MCP mappings, FG5 + Gradle 7.6.4; see §13)
mods/1.18.2/zstdnet-forge        Forge 1.18.2        JDK 17
mods/1.19.3/zstdnet-fabric       Fabric 1.19.3       JDK 17  (pre-1.19.4 GUI: PoseStack render, x/y widget fields)
mods/1.19.2/zstdnet-forge        Forge 1.19.2        JDK 17
mods/1.20.1/zstdnet-forge        Forge 1.20.1        JDK 17
mods/1.20.1/zstdnet-neoforge     NeoForge 1.20.1     JDK 17  (reuses forge's integration layer)
mods/1.20.1/zstdnet-fabric       Fabric 1.20.1       JDK 17
mods/1.20.4/zstdnet-fabric       Fabric 1.20.4       JDK 17  (covers 1.20.3/1.20.4; 1.20.2 config-phase + login rewrite; see §16)
mods/1.21.1/zstdnet-neoforge     NeoForge 1.21.1     JDK 21
mods/1.21.1/zstdnet-fabric       Fabric 1.21.1       JDK 21
mods/1.21.11/zstdnet-neoforge    NeoForge 1.21.11    JDK 21  (26.1-shaped client API, still obfuscated; see §15)
mods/1.21.11/zstdnet-fabric      Fabric 1.21.11      JDK 21  (Loom 1.15.x + classic `fabric-loom` id; see §15)
mods/26.1/zstdnet-neoforge       NeoForge 26.1       JDK 25  (un-obfuscated; covers 26.1.x = 26.1.1/26.1.2)
mods/26.1/zstdnet-fabric         Fabric 26.1         JDK 25  (un-obfuscated Loom; covers 26.1.x)
mods/26.2/zstdnet-neoforge       NeoForge 26.2       JDK 25  (un-obfuscated; NeoForge ≥26.2.0.57 stable; MDG 2.0.147; see §14)
mods/26.2/zstdnet-fabric         Fabric 26.2         JDK 25  (un-obfuscated Loom; see §14)
mods/26.3/zstdnet-neoforge       NeoForge 26.3       JDK 25  (NeoForge ≥26.3.0.76 stable; ModDevGradle 2.0.147; see §17)
mods/26.3/zstdnet-fabric         Fabric 26.3         JDK 25  (un-obfuscated Loom; see §17)
mods/26.4/zstdnet-fabric         Fabric 26.4         JDK 25  (built against 26.4-rc-1; Loom 1.19.7 → Gradle 9.8.2; no NeoForge 26.4 yet; see §18)
mods/bukkit/zstdnet-bukkit       Bukkit/Spigot/Paper plugin (server-only)  JDK 17 bytecode, version-independent
mods/velocity/zstdnet-velocity   Velocity proxy plugin (proxy-only)        JDK 17 bytecode (--release 17), velocity-api 3.4.0 → Velocity 3.4/3.5/4.x
```

> **MC 26.1+ (the un-obfuscated era)** needs a different toolchain (JDK 25, Gradle 9.x, new Fabric
> Loom, many vanilla API renames). See `ADDING_A_VARIANT.md` §10 for the full 26.1 reference and §14
> for the 26.1 → 26.2 deltas (26.2 reworked the client GUI: `ShareToLanScreen` → `MultiplayerOptionsScreen`,
> `Minecraft.screen`/`Options.hideGui`/`Connection.isEncrypted()` all moved) and §17 for 26.2 → 26.3 (the LAN
> screen was merged again into `screens.WorldOptionsScreen`, and **input moved from GLFW to SDL3** — key codes
> changed, so never hardcode `257`/`335`; use `InputConstants.KEY_*` or `KeyEvent.isConfirmation()`) and §18 for
> 26.3 → 26.4 (login rewritten around a session-key exchange: `authenticatedProfile` → `resolvedUserProfile`,
> `ClientIntentionPacket` became a record with no `(FriendlyByteBuf)` ctor, and the handshake host may now carry
> `?query` properties — connection IDs for `allowed-connection-ids` — which the proxy must keep). The Bukkit plugin is
> version-independent and runs on 26.1.x / 26.2.x servers unchanged (no rebuild needed).
>
> **MC 1.21.11** is the odd one in between (§15): its *client* API is already 26.1-shaped
> (`Identifier`, `KeyEvent`/`MouseButtonEvent`, `Permissions`, `HudElementRegistry`), but the game is
> **still obfuscated** and still Java 21 — so its thin layer is copied from the 26.1 variants and only
> a handful of names are reverted, while Fabric needs Loom's *classic* `fabric-loom` plugin id.
>
> **MC 1.20.4** (§16) shares 1.20.1's toolchain exactly (JDK 17, Gradle 8.8, Loom 1.7.4) but crosses the
> **1.20.2 configuration-phase + login rewrite**: `connection` moved from `ServerGamePacketListenerImpl`
> up to the new shared parent `ServerCommonPacketListenerImpl`, `ServerLoginPacketListenerImpl.gameProfile`
> split into `requestedUsername` + `authenticatedProfile`, login custom queries gained a `CustomQueryPayload`
> wrapper, and `ServerData`'s `boolean isLan` became `ServerData.Type`. **This is why the 1.20.1 jar hard-crashes
> on 1.20.4** (`InvalidAccessorException` on `field_14127` → mixin apply failure at `LanCompressionSync.init`).
> One build covers **1.20.3 + 1.20.4** (byte-identical intermediary mappings); 1.20.2 and 1.20.5+ are out of range.

The **`mods/bukkit/zstdnet-bukkit`** plugin is server-side only (no mod loader). It reuses the same
`mods/common` proxy core but, because a plugin loads *after* the MC port is bound, it cannot relocate
the backend — it runs the proxy on a **separate listen port** (`auto_takeover=false`) and forwards to
the local MC server. It loads at `load: STARTUP` (before worlds) so its port answers "server is starting"
(`RUNTIME.startDuringBoot`) until `ServerLoadEvent` (`markServerReady`); `RealIpForwarding` is attached at
that event (the MC netty listener may not exist earlier), and a plugin loaded at runtime (worlds already
present) starts directly in the ready state. It compiles against Spigot-API (`compileOnly`) + slf4j (`compileOnly`, provided
by Paper/Spigot at runtime), embeds the original **un-relocated** `zstd-jni` jar as a plain resource
(`cn/tohsaka/factory/zstdnet/embedded/zstd-jni.jar`, loaded at runtime by `core/compress/ZstdCodecs` in an
isolated `URLClassLoader` so it can't clash with a host-provided zstd-jni, e.g. Mohist's — see the bundling
notes under "Build"), and targets Java 17 bytecode so one jar runs on both 1.20.1
(JDK 17) and 1.21.x (JDK 21) servers. It **excludes** `server/DedicatedServerAutoPort.java` from its
source set (that file is the only common file importing `net.minecraft.*`; the plugin never relocates
ports). To make that exclusion possible, the MC-free pieces of auto-takeover were split out of
`DedicatedServerAutoPort` into `server/AutoPortPlan` (record) + `server/DedicatedAutoPortState` (active-plan
holder), which the core (`ServerProxyRuntime`) and the per-variant bootstraps now reference instead of the
MC-coupled class. The plugin's own thin layer is `Zstdnet` (JavaPlugin entry), `platform/BukkitPlatform`,
`server/ServerProxyBootstrap` (same package as the core, so it can call the package-private
`start/stop/...`), `network/VoicePortSync`, and `network/RealIpForwarding`; config defaults are written via
`ServerProxyConfigFile.writePluginDefaults(...)`.

`network/RealIpForwarding` is the plugin's stand-in for the mod variants' `zstdnet_server_real_ip`
coremod/mixin: a plugin can't ASM-transform vanilla, so it instead reflects its way to the server's netty
listener (`CraftServer#getServer()` → `ServerConnectionListener` → `List<ChannelFuture>`, all located **by
type**, so Spigot-obfuscated and Mojang-mapped Paper both work) and adds an acceptor that puts a one-shot
handler at the head of every accepted child pipeline. That handler reads the raw first frame, parses the
vanilla handshake wire format (stable since 1.7 — no `net.minecraft.*` types involved, which is why one jar
covers 1.20.1 → 1.21.x), pulls the `zstdnet-real-ip=<base64>` marker the proxy appended, **strips it** (so it
never reaches the backend and can't collide with spigot.yml BungeeCord forwarding, which splits the same host
on `\0`), and reflectively swaps the `Connection`'s `SocketAddress` field — matched *by current value* rather
than by field name, so obfuscation doesn't matter and Paper's `haProxyAddress` isn't clobbered. The marker is
only trusted from loopback peers (same rule as the mod's `isTrustedLocalProxy`); non-loopback children detach
in `handlerAdded`, so vanilla direct connections cost nothing and can't spoof. Gated by the
`real_ip_forwarding` config key (default `true`, plugin-only — mod variants always do this via coremod/mixin).
This is why the plugin's `build.gradle` carries `compileOnly` netty (`netty_version` in `gradle.properties`,
pinned to the oldest supported server's 4.1.82; netty itself is provided by the server at runtime).

The **`mods/velocity/zstdnet-velocity`** plugin runs on the Velocity proxy (backends need nothing) and follows
the Bukkit model exactly: same `mods/common` source set with the same `DedicatedServerAutoPort.java` exclusion,
same embedded-resource zstd-jni, `auto_takeover=false`, Velocity keeps its `bind` port for vanilla players and
the proxy listens on bind port + 1 (config in `plugins/zstdnet/zstdnet-server.properties`), forwarding to
`127.0.0.1:<bind port>`. It compiles against `velocity-api` 3.4.0 (`compileOnly`, plus `compileOnly` netty
incl. `netty-codec-haproxy`) with `--release 17`, so one jar loads on Velocity 3.4/3.5 (Java 21) and 4.x
(Java 25). `velocity-plugin.json` is expanded from a resource template in `processResources` (no Velocity
annotation processor), like Bukkit's `plugin.yml`. Thin layer: `Zstdnet` (Guice `@Inject` entry;
`ProxyInitializeEvent`/`ProxyShutdownEvent`), `platform/VelocityPlatform` (`configDir` = `@DataDirectory`),
`server/ServerProxyBootstrap` (lifecycle, config-watch hot reload, `/zstdnet status|reload|start|stop`
`SimpleCommand` gated by `zstdnet.admin`), `network/VelocityPipelineInjector` + `network/ZstdnetConnections` +
`network/RealIpHandshake`, and `auth/VelocityPremiumAuth`. The injector wraps Velocity's
`ServerChannelInitializerHolder` initializer (the same hook ViaVersion uses; installed from
`ProxyInitializeEvent` at `PostOrder.FIRST`, because Velocity only reads the child initializer when it binds,
and FIRST keeps our handler ahead of other wrappers so it sees raw bytes). For ZstdNet connections (the marker is
only trusted from local peers) it (1) restores the real IP by firing a netty `HAProxyMessage` that Velocity's
`MinecraftConnection` consumes natively (so it also coexists with `haproxy-protocol = true`), and (2) raises the
compression encoder threshold so Velocity's zlib is effectively off for those connections only (vanilla players
keep `compression-threshold`). Premium auth (`premium_verification=auto` follows Velocity's `online-mode`) skips
Velocity's AES handshake for ZstdNet connections via `PreLoginEvent` `forceOfflineMode`, runs ZstdNet's built-in
verification over `LoginPhaseConnection#sendLoginPluginMessage`, and applies the verified profile in
`GameProfileRequestEvent`. Not ported from Bukkit: `VoicePortSync` (only same-port UDP passthrough applies).
Build with `.\build-velocity.ps1`; `-PbuildSuffix=<name>` gives an isolated build dir for parallel compiles.

All variants share the Java package `cn.tohsaka.factory.zstdnet`. **The loader-agnostic core
lives once in `mods/common`** — `core/`, `proxy/LocalZstdNet`, `proxy/AndroidZstdNativeLoader`,
`server/ServerProxyRuntime`, `server/ServerProxyConfigFile`, `server/DedicatedServerAutoPort`
(+ its MC-free split `server/AutoPortPlan` / `server/DedicatedAutoPortState`),
`ZstdServerList`, the `platform/` SPI, plus shared resources (lang files, Android `.so` natives)
and the unit tests. Each variant's `build.gradle` pulls it in:

```groovy
sourceSets {
    main { java.srcDir '../../common/src/main/java'; resources.srcDir '../../common/src/main/resources' }
    test { java.srcDir '../../common/src/test/java' }
}
```

so common is compiled inside each variant's own classpath + mappings (all three loaders use
official Mojang mappings, so `net.minecraft.*` names match everywhere — this is why the core can
be one shared copy). **Change shared logic once in `mods/common`; it propagates to every variant.**
Only the thin loader-integration layer is per-variant. `mods/1.20.1/zstdnet-neoforge` additionally
borrows forge-1.20.1's integration layer via `srcDir '../zstdnet-forge/src/main/java'` (NeoForge
1.20.1 shares Forge's `net.minecraftforge.*` namespace), so it carries no Java of its own.

The handful of loader-specific touch points the core needs are abstracted behind a tiny
**Platform SPI** in `mods/common`: `platform/Platform` (interface) + `platform/Platforms` (holder)
+ `platform/DefaultPlatform` (fallback), exposing `configDir()`, `isClient()`, and
`adjustHandshakeHostSuffix()` (Forge's `\0FML2\0` handshake marker). Each variant provides its
implementation (`ForgePlatform` / `NeoForgePlatform` / `FabricPlatform`) and registers it as the
first line of its `Zstdnet` main entry via `Platforms.set(...)`. To add a loader touch point to
shared code, add a method to `Platform` and implement it in each variant rather than forking the
core file.

**Adding a new loader/version variant?** Follow `ADDING_A_VARIANT.md` — a step-by-step guide
(fetch dep versions, scaffold the thin layer, wire to common, provide a `Platform` impl, fix the
per-MC-version mixin/coremod targets, build & verify).

`net/minecraft/...` at the repo root are clean modified-vanilla reference sources
(`ShareToLanScreen`, `PublishCommand`) showing the intended screen/command modifications.
They are not part of any build — treat them as reference only.

## How loaders differ (the per-variant integration layer)

Everything a variant keeps for itself lives in its own `src/main/java`: `Zstdnet` (main entry,
registers the Platform impl), `ClientConfig`, `client/ClientProxyPublisher`, `network/LanCompressionSync`,
`server/ServerProxyBootstrap`, `coremod/*Hooks`, the `platform/*Platform` impl, and (Fabric only)
`client/ZstdnetClient` + `mixin/*`. Everything else is shared from `mods/common`.

The same three vanilla patch points are implemented two ways:

- **Forge / NeoForge** use **coremods**: JS ASM transformers in
  `src/main/resources/coremods/*.js`, registered via `META-INF/coremods.json`. They inject
  calls into static hook classes in `coremod/*Hooks.java`.
- **Fabric** uses **Mixins**: `src/main/java/.../mixin/*.java` + `zstdnet.mixins.json`. The
  Fabric variant *also* keeps the `coremod/*Hooks.java` classes — the mixins call into the
  same hook methods, so the hook logic stays shared and only the injection mechanism changes.

The three patch points (identical intent across loaders):
`zstdnet_connect_screen_intercept` (client connection takeover), `zstdnet_lan_compression_threshold`,
`zstdnet_server_real_ip` (PROXY protocol v2 real-IP).

Fabric also has a separate `client` entrypoint (`client/ZstdnetClient`); Forge/NeoForge
gate client init via `FMLEnvironment.dist`.

## Architecture (package `cn.tohsaka.factory.zstdnet`)

Entries tagged **(common)** live once in `mods/common`; the rest are per-variant (see above).

- `Zstdnet` — main entry. Registers the Platform impl (`Platforms.set(...)`), then inits
  `ClientProxyPublisher` (client only), `LanCompressionSync`, and `ServerProxyBootstrap`.
- `platform/` **(common)** — the **Platform SPI**: `Platform` interface, `Platforms` holder
  (defaults to `DefaultPlatform`), abstracting `configDir()` / `isClient()` /
  `adjustHandshakeHostSuffix()`. Each variant ships its own `*Platform` impl.
- `proxy/LocalZstdNet` **(common)** — **client-side local proxy**. Opens a local TCP listener, takes over
  the connection, compresses client→server, and provides raw UDP passthrough on the same local
  port. Has `Mode` AUTO/RAW/ZSTD.
- `server/ServerProxyRuntime` **(common)** — **server-side proxy runtime** (the largest file, ~2.4k lines).
  Listens on the entry port, does bidirectional forwarding (decompress client→backend, compress
  backend→client), rate limiting, anti-spam/ban, traffic stats, PROXY v2 real-IP restoration,
  voice UDP passthrough, and vanilla status-ping passthrough.
- `server/ServerProxyBootstrap` — hooks the loader server lifecycle (started/stopping/tick/login)
  to start/stop the runtime.
- `server/DedicatedServerAutoPort` **(common)** — `auto_takeover`: reads `server.properties` `server-port`,
  keeps it as the public entry, and moves the backend Minecraft server to a free local port.
- `server/ServerProxyConfigFile` **(common)** — reads/writes the auto-maintained `zstdnet-server.properties`
  (rewritten with a commented template on change; supports hot reload).
- `client/ClientProxyPublisher` — client runtime: leaves vanilla server entries untouched and
  swaps the connection target to the local proxy; registers `/zstdhud` and `/zstdport` commands;
  adds the Zstd-port field to the "Open to LAN" screen; renders the HUD.
- `ClientConfig` — client TOML config (compression `level`).
- `network/LanCompressionSync` — syncs LAN compression-threshold state.
- `core/` **(common)** — shared building blocks: `io/` (counting streams, `StreamTransfer`),
  `limit/TokenBucketLimiter` (rate limiting), `protocol/` (`VarIntCodec`/`VarIntRead`/`PacketIo`/
  `ByteArrayOps` — Minecraft packet framing), `stats/TrafficStats`.
- `proxy/AndroidZstdNativeLoader` **(common)** — loads bundled Android `.so` natives from
  `resources/zstdnet/android/<abi>/` (zstd-jni ships no Android natives), for Pojav/Android clients.

### Player-facing messages (keep these rules when adding any disconnect/notice text)

- **Headline = the real cause; ZstdNet only in the footer** (`ZstdNet 诊断 · ZN-xxx`). Never word an
  ambiguous failure as "not installed" — a server that is still starting, crashed, or sits behind a
  tunnel with nothing running produces the same bytes. Only `ZN-C01` (peer answered ≥4 non-zstd bytes)
  may say "not a ZstdNet server". Server kicks (whitelist/ban/mod mismatch/login plugins) pass through untouched.
- Server-originated text (`server/EntryNotices`, `auth/PremiumVerificationService`) is **bilingual literal**
  JSON (the client may be an old ZstdNet or vanilla); client-originated text (`proxy/LocalZstdNet`) uses
  **translate keys** from `assets/zstdnet/lang`. JSON is built with `core/protocol/TextComponentJson`.
- Error codes: client N01–N04 / C01, server S01–S04 / F01 / R01 / C02, premium A02–A04. The table lives in
  the READMEs — update both when adding one.
- `server/ServerHealth` **(common)** holds lifecycle phase (STARTING/RUNNING/STOPPING) + a main-thread
  heartbeat. Each variant's `ServerProxyBootstrap` calls `RUNTIME.prepareEarlyEntry()` in `init()` (binds the
  entry port at mod init → "server is starting" notices), `ServerHealth.heartbeat()` every tick, and
  `RUNTIME.beginShutdown()` (not `stop()`) in ServerStopping (keeps the port answering "stopping" until JVM exit;
  LAN = plain stop). `DedicatedServerAutoPort` releases the early listener if auto-takeover ends up inactive.
  The freeze watchdog only speaks when the backend has sent **no byte** (`FirstByteGate`), so a missing
  heartbeat can never block logins (no heartbeat ⇒ `stalledMillis()==0`).
- `server/ProxyProtocol` + `server/IpAllowList` **(common)** — PROXY v1/v2 parsing and the
  `proxy_protocol=off|optional|required` policy (legacy `trust_proxy_protocol` maps to required/off).
- `proxy/ConnectionDiagnostics` + `proxy/KnownZstdServers` **(common)** — last-connection outcome, the
  launcher `joinServer` failure (recorded by each variant's premium client hook), and per-address
  "last worked over ZSTD" memory. Each client variant has `client/DisconnectScreenAddon` (grey diagnostic
  lines + "copy diagnostics" button + "join with an offline identity" for the premium identity guard) and
  records the last real connect target in `coremod/ConnectScreenHooks`.
- `auth/PremiumGuardAck` **(common)** — guard self-service: client re-joins with a `\0zstdnet-guard-ack=1`
  handshake marker (stripped by the server proxy, which reads the login-start name and grants a one-shot
  ack); `PremiumVerificationService` then forgets the registry entry and admits an **offline** identity
  (never the premium UUID). Gated by `premium_uuid_guard_self_service`.
- HUD/text colours on MC 1.21.6+ must carry alpha (`0xFFxxxxxx`) — `text()`/`drawString` skip alpha-0 text.

Runtime config files live in Minecraft's `config/`: `zstdnet-client.toml` (client) and
`zstdnet-server.properties` (server, auto-maintained). Player-facing commands: `/zstdhud`
(toggle HUD) and `/zstdport` (view/change ports in singleplayer/LAN hosting).

## Build

Builds use an **external build root** at `../zstdnet-build` (a sibling of this repo, gitignored).
It must contain a Gradle 8.8 distribution at `tools/gradle-8.8` (and, for MC 26.1+, a Gradle 9.x
distribution at `tools/gradle-9.4.1`; Fabric 26.4 needs `tools/gradle-9.8.2` because Loom 1.19 requires Gradle ≥9.8)
and holds all caches and output jars — `build.gradle` redirects
`layout.buildDirectory` there, so there is no in-repo `build/`. Builds use the external `gradle.bat`
directly (not the in-repo wrapper). Required JDKs: 17, 21, 25 (and 8 for the 1.16.5 Forge variant).

**JDK paths live in exactly one place: `jdk-paths.ps1` at the repo root.** Every build/regression script
dot-sources it and calls `Resolve-ZstdnetJdk <8|17|21|25>`, which walks a candidate list and returns the
first directory that actually contains `bin\javac.exe`; `$env:ZSTDNET_JDK<major>` overrides it outright.
Do not hardcode a JDK path in a new script — add a candidate to `jdk-paths.ps1` instead. Note that file is
UTF-8 **with BOM** on purpose: PowerShell 5.1 decodes BOM-less `.ps1` as the ANSI codepage, and under GBK a
Chinese comment ending in `。` can swallow the following newline, silently commenting out the next line of
code. Any `.ps1` that mixes Chinese comments with code it must not lose should carry the BOM.

**All final jars land in one shared directory `../zstdnet-build/dist/`** (not the scattered
per-variant `mods/<ver>/<variant>/libs/`). Every variant's `build.gradle` redirects its final
artifact task's `destinationDirectory` there — `jarJar` (Forge 1.18.2/1.19.2/1.20.1 + NeoForge
1.20.1), the plain `jar` (Forge 1.16.5, NeoForge 1.21.1/1.21.11/26.x, Bukkit, Velocity — the variants that
embed zstd-jni as a resource), or `remapJar` (Fabric, via `base.libsDirectory`). The filename already
encodes the MC version + loader (`zstdnet-<mc>-<loader>-<mod_version>.jar`, e.g.
`zstdnet-1.21.1-neoforge-1.4.2-m2.jar`; Bukkit is `zstdnet-bukkit-<mod_version>.jar`, Velocity is
`zstdnet-velocity-<mod_version>.jar`), so all jars coexist in one folder with no collision. The transient
slim/thin/dev jars stay in each variant's own `libs/` (and the jarJar variants delete theirs after build).

PowerShell build scripts at the repo root pick the right JDK and gradle invocation:

```powershell
.\build-forge.ps1                              # Forge 1.20.1 (JDK 17, default)
.\build-forge.ps1 -MinecraftVersion 1.19.2     # Forge 1.19.2 (JDK 17)
.\build-neoforge.ps1                           # NeoForge 1.21.1 (JDK 21, default)
.\build-neoforge.ps1 -MinecraftVersion 1.20.1  # NeoForge 1.20.1 (JDK 17)
.\build-neoforge.ps1 -MinecraftVersion 1.21.11 # NeoForge 1.21.11 (JDK 21, Gradle 8.8)
.\build-neoforge.ps1 -MinecraftVersion 26.1    # NeoForge 26.1 (JDK 25, Gradle 9.4.1)
.\build-neoforge.ps1 -MinecraftVersion 26.2    # NeoForge 26.2 (JDK 25, Gradle 9.4.1)
.\build-neoforge.ps1 -MinecraftVersion 26.3    # NeoForge 26.3 (JDK 25, Gradle 9.4.1)
.\build-fabric.ps1   -MinecraftVersion 1.20.4  # Fabric 1.20.4 (JDK 17, Gradle 8.8; covers 1.20.3/1.20.4)
.\build-fabric.ps1   -MinecraftVersion 1.21.11 # Fabric 1.21.11 (JDK 21, Gradle 9.4.1 — Loom 1.15.x)
.\build-fabric.ps1   -MinecraftVersion 26.1    # Fabric 26.1 (JDK 25, Gradle 9.4.1); also supports 1.20.1/1.21.1
.\build-fabric.ps1   -MinecraftVersion 26.2    # Fabric 26.2 (JDK 25, Gradle 9.4.1)
.\build-fabric.ps1   -MinecraftVersion 26.3    # Fabric 26.3 (JDK 25, Gradle 9.4.1)
.\build-fabric.ps1   -MinecraftVersion 26.4    # Fabric 26.4 (JDK 25, Gradle 9.8.2 — Loom 1.19.x)
.\build-bukkit.ps1                             # Bukkit/Spigot/Paper plugin (JDK 17, version-independent)
.\build-velocity.ps1                           # Velocity proxy plugin (JDK 17, Gradle 8.8; Velocity 3.4/3.5/4.x)
.\build-all.ps1                                # all 21 variants serially into ../zstdnet-build/dist/
.\build-all.ps1 -Only bukkit,velocity          # only the given keys (e.g. forge-1.20.1, fabric-26.1, velocity)
```

To build a single variant manually, set `JAVA_HOME`/`PATH` to the matching JDK and run, from
the variant's project dir:
`& ..\..\..\..\zstdnet-build\tools\gradle-8.8\bin\gradle.bat --project-cache-dir <cache> build`

How `zstd-jni` is bundled differs by variant family:
- **Forge 1.18.2 / 1.19.2 / 1.20.1** (and forge-style `1.20.1-neoforge`): `jarJar` embeds the
  un-relocated `zstd-jni` as a nested jar (a slim jar is built then deleted in favor of the all-in-one).
- **NeoForge 1.21.1 / 1.21.11 / 26.x** (ModDevGradle), **Forge 1.16.5**, and the **Bukkit** and
  **Velocity** plugins: an `embeddedZstd` configuration + `stageEmbeddedZstd` task copy the original,
  **un-relocated** zstd-jni jar into the final jar as a plain resource
  `cn/tohsaka/factory/zstdnet/embedded/zstd-jni.jar` (not on the classpath / module path; the plain `jar` is
  the artifact, classifier `''`, no shadow). At runtime `core/compress/ZstdCodecs` first reuses a host-provided
  `com.github.luben.zstd` if one is visible, and only otherwise extracts the embedded jar and loads it in an
  **isolated `URLClassLoader`**. This keeps the jar working on hosts that ship their own zstd-jni — e.g.
  **Mohist injects `zstd-jni` into the boot module layer**, and a nested/flattened bundle would crash with JPMS
  *"reads more than one module named com.github.luben.zstd_jni"*. The earlier approach (shadow **relocation**
  to `cn.tohsaka.factory.zstdnet.shaded.…`) was dropped because it breaks JNI: the native symbol names are
  compiled against the original package, so relocated classes fail with `UnsatisfiedLinkError`. (The
  remaining jarJar Forge variants would still hit the Mohist clash.)

The mod version is in each variant's `gradle.properties` (`mod_version`).

## Tests & regression

- **Unit tests** (JUnit 5) now live once in `mods/common/src/test/java`
  (`ServerProxyRuntimeVoiceChatTest`, `LocalZstdNetUdpPassthroughTest`) and run in every variant
  via the shared `test` srcDir. Run with the variant's gradle: `gradle test` (single test:
  `gradle test --tests '*VoiceChatTest'`).
- **Full regression** (`scripts/`, run from the repo via the external gradle):
  - `scripts/run-regression.ps1 [-SkipBuild] [-SkipDedicated] [-SkipLan]` — builds all five
    variants, then runs dedicated-server startup verification and LAN regression verification.
  - `scripts/verify-runtime-startup.ps1` — dedicated-server startup checks.
  - `scripts/verify-lan-regression.ps1` — LAN hosting / "Open to LAN" checks.

## Conventions

- Javadoc and inline comments are frequently written in Chinese; match the surrounding style of
  the file you are editing.
- Source files carry a CC BY-NC-SA 4.0 license header (see any `.java` for the exact block) — keep it on new
  files. The project is a derivative of wish's MIT-licensed ZstdNet; wish's original MIT grant is retained in
  `NOTICE`, while the project as a whole is CC BY-NC-SA 4.0 (`LICENSE`). Both `LICENSE`/`NOTICE` are mirrored into
  `mods/common/src/main/resources/` (bundled into every jar) — update both copies together.
