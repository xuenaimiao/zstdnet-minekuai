# ZstdNet

> 🚀 **First time / never installed a mod or run a server?** Start with the **[beginner-friendly Getting Started guide](docs/getting-started.en-US.md)** — plain language, step by step. All docs live in [`docs/`](docs/README.md).

ZstdNet is a Minecraft Java Edition mod that uses ZSTD to compress relayed traffic between clients and servers, with the goal of significantly reducing public bandwidth usage in high-repetition data scenarios.

It is especially suitable for:

- Create-based servers
- Large modpack servers
- Multiplayer setups using FRP / NAT traversal / tunnel forwarding
- Singleplayer hosts who want to provide a more bandwidth-efficient external entry point for friends

## What This Mod Does

- When a client enters a ZstdNet address, the mod automatically starts a temporary local proxy and takes over the connection
- Provides a dedicated Zstd entry point on the server side and forwards compressed traffic to the backend Minecraft port
- Supports both dedicated servers and LAN worlds hosted from singleplayer
- Includes a HUD so you can check whether the connection is using zstd and view live traffic stats in-game
- Supports vanilla status ping passthrough so the server list can still query the server normally
- The client-side local proxy also provides raw UDP passthrough on the same local port, for compatibility with mods such as Sable / Create Aeronautics that depend on Minecraft same-port UDP

## Real-World Results

The main purpose of this mod is to reduce public bandwidth usage caused by highly repetitive packet traffic.

In large modpack [齿轮盛宴官方网站](https://www.xn--dctt54dhmrbwo.com) environments, the compression gains can be very significant. Here is a real example of server-side stats:

```text
Raw: 189.06 GB (3.6MB/s) | Zstd: 10.28 GB (252.7KB/s) | Ratio: 5.44% | Conns: 8
Raw: 189.06 GB (5.0MB/s) | Zstd: 10.28 GB (234.3KB/s) | Ratio: 5.44% | Conns: 8
Raw: 189.06 GB (3.2MB/s) | Zstd: 10.28 GB (215.5KB/s) | Ratio: 5.44% | Conns: 8
Raw: 189.07 GB (4.8MB/s) | Zstd: 10.28 GB (303.7KB/s) | Ratio: 5.44% | Conns: 8
```

**The lower the ratio, the less traffic is actually being transmitted after compression.**

## Installation

It is recommended to install this mod on both the client and the server.

- Current versions supported in this repository:
  Forge 1.19.2, Forge 1.20.1, NeoForge 1.20.1, NeoForge 1.21.1, Fabric 1.20.1, Fabric 1.20.4, Fabric 1.21.1, NeoForge 1.21.11, Fabric 1.21.11, NeoForge 26.1, Fabric 26.1, NeoForge 26.2, Fabric 26.2, NeoForge 26.3, Fabric 26.3, Fabric 26.4
  (the 26.1 builds cover the whole 26.1.x line, i.e. 26.1.1 / 26.1.2, the 26.2 builds cover 26.2.x, and the 26.3 builds cover 26.3.x; all require Java 25; NeoForge 26.2 / 26.3 are now stable — they require NeoForge ≥ 26.2.0.57 / ≥ 26.3.0.76, earlier betas are no longer supported)
  (Fabric 26.4 is currently built against 26.4-rc-1 and covers the 26.4 RC, the final release and 26.4.x; there is no NeoForge 26.4 yet)
  (1.21.11 requires Java 21; that build targets 1.21.11 only — it is not compatible with 1.21.9 / 1.21.10)
  (the Fabric 1.20.4 build also covers 1.20.3 — identical mappings; 1.20.2 and 1.20.5+ are NOT compatible)
- **Plugin servers (no mod loader)**: Bukkit / Spigot / Paper / Purpur, plus hybrid servers like Arclight / Mohist — see "[Plugin & Hybrid Servers](#plugin--hybrid-servers-bukkit--spigot--paper--arclight--mohist)" below
- **Velocity proxy (networks)**: install on Velocity only, nothing on the backend servers — see "[Velocity Proxy Plugin](#velocity-proxy-plugin)" below
- When connecting to a remote ZstdNet-enabled server: the client needs it
- When using the built-in Zstd server entry: the server needs it
- When opening a LAN world and sharing a Zstd entry externally: the host client needs it

## How Players Connect

If the server owner uses the default recommended `auto_takeover=true` setup, players usually keep using the same public address and port they already know. They do not need to learn a second port just for ZstdNet.

For example:

```text
play.example.com:25565
1.2.3.4:25565
```

In the default auto-takeover mode:

- Players keep connecting to the public port from `server.properties`
- ZstdNet automatically takes that port over
- The backend Minecraft server is moved to another local port automatically

Only when the server owner disables `auto_takeover` and switches to manual mode do players need to use a separate `listen` port, for example:

```properties
auto_takeover=false
listen=0.0.0.0:35565
target=127.0.0.1:25565
```

## Required Preparation

Before using the built-in ZstdNet server entry on a dedicated server, make sure the backend Minecraft server is configured correctly.

In your server's `server.properties`, at minimum set:

```properties
online-mode=false
```

- `online-mode=false`: disable vanilla online authentication on the backend server
- `network-compression-threshold=1048576`: when the built-in ZstdNet server entry is enabled on a dedicated server, the mod will take this over automatically at startup, so you usually do not need to fill it manually

If you keep vanilla authentication enabled on the backend server, connections may fail. If vanilla network compression is not taken over by ZstdNet, compression efficiency may also be much worse than expected.

### Built-in premium verification (no extra mod needed)

ZstdNet can now verify premium accounts **itself**: during login it uses a custom query that makes the client prove account ownership to Mojang locally (the access token never leaves the client); the server verifies the result and keeps the real premium UUID/skin — all without enabling encryption, so compression still works. This means premium verification on an offline backend **no longer requires a separate mod such as TrueUUID**.

- The `premium_verification` option (`config/zstdnet-server.properties`) defaults to `auto`: it **follows `server.properties`'s `online-mode`**. So you just set a premium server to `online-mode=true` as usual — ZstdNet enables built-in verification automatically and forces the backend to offline mode at runtime to keep compression working (**without rewriting `online-mode` on disk**). Use `on`/`off` to force it.
- `premium_verification_mode`: `lenient` (default — premium players get their real UUID, others fall back to an offline UUID) or `strict` (premium-only).
- authlib-injector / self-hosted Yggdrasil is supported via `premium_session_server` (accepts a comma-separated list of base URLs, tried in order; when the server JVM runs authlib-injector, the skin-station address is auto-detected — LittleSkin / LinkSkin work with zero config).
- Premium identity guard (`premium_uuid_guard`, on by default): a name that previously joined as a verified premium account is rejected with a clear "please re-login in your launcher" message (ZN-A04) when its session fails to verify, instead of silently falling back to an offline UUID (which would look like a wiped inventory).
  - Self-service (`premium_uuid_guard_self_service`, on by default): the rejection screen shows a "Join with an offline identity (new profile)" button. Clicking it reconnects; the server removes that name from `config/zstdnet-premium-players.properties` and lets the player in with an **offline UUID** — a brand-new profile; the premium profile's inventory/progress is **not** carried over (an offline account is never allowed to reuse the premium UUID, or anyone typing the name could take the inventory). Players who still own the premium account should re-login in their launcher instead (keeps their data).
  - Note for admins: anyone can press the button, so an impersonator could also join under that name with a fresh offline profile (without access to the original data). Set `premium_uuid_guard_self_service=false` to restore the old behavior where only an admin can remove the entry. Works on mod servers and the Velocity plugin.
- Rejections state the real cause: ZN-A03 "account not verified as premium" (strict mode; explains re-login / offline account / wrong skin site) and ZN-A02 "session server unreachable" (a server-side problem, not your account). The client also no longer swallows the launcher's `joinServer` error (invalid/expired session, …): it is logged at WARN and shown on the disconnect screen.
- Compatible with permission systems like LuckPerms: the premium profile swap now completes *before* the permission system reads the login UUID, so premium players are no longer wrongly kicked with "Invalid player data" due to a UUID-timing race (previously triggered on hybrid servers such as Arclight + LuckPerms + an external login). **Covered on every loader — Forge / NeoForge / Fabric** (Fabric via a mixin gate, the rest via coremods).

> **The built-in feature now ships in every mod loader**: Fabric, Forge, and NeoForge (1.18.2 ~ 26.4; see `PREMIUM_VERIFICATION.md`). **The Bukkit/Spigot plugin does not support it** (a standalone proxy cannot hook MC login) — on the plugin keep the backend on `online-mode=false` (optionally pairing [TrueUUID](https://www.curseforge.com/minecraft/mc-mods/trueuuid) to preserve premium identity). **The Velocity plugin does support it** (it hooks Velocity's own login flow — see "[Velocity Proxy Plugin](#velocity-proxy-plugin)"). ZstdNet will not silently switch the backend to offline on a loader that cannot verify.
>
> Note: once built-in verification is on, verified players use their premium UUID, and existing offline `playerdata` is not migrated automatically (same as any offline→online switch).

## Dedicated Server Setup

On first launch, the mod generates:

```text
config/zstdnet-server.properties
```

The most common configuration looks like this:

```properties
enabled=true
auto_takeover=true
```

Meaning:

- `auto_takeover=true`: read `server.properties` at startup and automatically use `server-port` as the public entry
- `listen` / `target`: resolved internally by ZstdNet in auto mode, so they usually do not need to be filled manually

In other words:

- Players still connect to the original public port
- ZstdNet takes that port over automatically
- The backend server is moved to another local port automatically
- ZstdNet decompresses/compresses traffic and forwards it internally

If you also use FRP, HAProxy, NAT traversal, or any other forwarding layer, make sure your public entry ultimately forwards to `listen`. Do not forward directly to the vanilla game port, or zstd will be bypassed.

If your modpack includes Sable / Create Aeronautics or any other mod that depends on same-port UDP, make sure the forwarding layer also forwards both TCP and UDP on the same port. ZstdNet listens on both TCP and UDP at the client-side local address `127.0.0.1:<local proxy port>` and forwards UDP packets unchanged to the same remote port; if your public tunnel only forwards TCP, Sable may fall back to its slower TCP pipeline.

With the default config, dedicated servers no longer need manual port planning. ZstdNet will read `server-port`, keep it as the public entry, and automatically move the backend to another free local port.

**Honest messages while starting / stopping / frozen**, instead of being misreported as "ZstdNet not installed":

- `startup_notice=true` (default): when the config file already exists and `enabled=true`, ZstdNet opens the entry port at mod initialization (long before the world loads; with `auto_takeover` that is `server-port`). Players joining before startup finishes see "server is starting (x so far, last boot took about y)" (ZN-S01), and the server list shows a red "Starting" version plus the elapsed time. During shutdown the port stays open and players see "server is shutting down or restarting" (ZN-S03). The last boot time is stored in `config/zstdnet-state.properties`. Set `false` to restore the old behavior.
- `freeze_notice_after=10s` (`0` disables): if a login gets no answer from the backend and the main thread hasn't ticked for longer than this, the player is told "the server's main thread has not responded for N s" (ZN-S02) before the client's own timeout; the server list shows "Not responding". It only speaks when the backend really isn't answering, so it can't block healthy logins.
- If the backend game server refuses the connection, players see "game server is not running" with the exact cause (ZN-S04; the server list shows "Offline").

All messages and codes are listed in "[Disconnect messages & error codes](#disconnect-messages--error-codes)".

## Plugin & Hybrid Servers (Bukkit / Spigot / Paper / Arclight / Mohist)

If your server is a **plugin server** (Paper / Spigot / Purpur, no mod loader) or a **hybrid server** (Arclight / Mohist / CatServer, which run both Forge mods and Bukkit plugins), use the **plugin build** `zstdnet-bukkit-<version>.jar`.

**Important prerequisite first**: ZSTD compression is inherently two-sided. The plugin is only the *server half* — **players who want compression still install the existing ZstdNet client mod** (Forge/NeoForge/Fabric, unchanged). Vanilla players without the mod connect normally and are unaffected; they simply get no ZSTD compression.

**Key difference from a mod server**: by the time plugins load, the Minecraft server port is already bound, so the plugin **cannot** relocate the backend and take over the original port the way the mod does. The plugin therefore uses a **separate listen port**:

```text
vanilla / no-mod players ──────────────►  MC server 25565          (plugin doesn't touch this)
players with ZstdNet      ──► plugin proxy 25566 ──(decompress)──► 127.0.0.1:25565 backend
```

**Installation**:

1. Drop `zstdnet-bukkit-<version>.jar` into the server's `plugins/` folder and start. **The same jar supports both 1.20.1 and the latest 1.21.x.**
2. First start generates `plugins/ZstdNet/zstdnet-server.properties` with defaults:
   ```properties
   enabled=true
   auto_takeover=false
   listen=0.0.0.0:25566      # zstd proxy public entry (= server-port + 1)
   target=127.0.0.1:25565    # local Minecraft backend port
   ```
3. Open the `listen` port (e.g. 25566) in your firewall / security group. Vanilla players keep using 25565.
4. Players with the ZstdNet client mod point their server-list entry at `serverIp:25566` to get compression. All other settings (compression level, dictionaries, rate limits, …) are identical to a mod server (see "Configuration Files").

> Note: the `listen` port must differ from the Minecraft `server-port` and be free; edit that line if needed. Keep `auto_takeover=false` on plugin servers.

**Admin commands** (require permission `zstdnet.admin`, default OP):

```text
/zstdnet status   show proxy state, listen/backend ports, connections, compression ratio
/zstdnet reload   re-read config and restart the proxy (config edits also hot-reload within a few seconds)
/zstdnet start    start the proxy
/zstdnet stop     stop the proxy
```

**Voice mods are zero-config too**: the plugin auto-supports Simple Voice Chat / Plasmo Voice. It scans `plugins/voicechat/` and `plugins/PlasmoVoice/` for the voice mod's independent UDP port and, when a player joins, pushes that port to the ZstdNet client mod (over a Bukkit plugin message — harmless to vanilla players), which then opens a matching local listener automatically. The default `tunnel` mode carries voice over the single `listen` entry port (no separate voice port to open); set `voice_transport=bridge` in the config to switch. Use `extra_udp_ports` to add anything detection misses. Full details and caveats are in "[What about Simple Voice Chat, Plasmo Voice or other UDP-based voice mods](#what-about-simple-voice-chat-plasmo-voice-or-other-udp-based-voice-mods)" below.

**Hybrid servers**: Arclight / Mohist / CatServer run Forge/NeoForge underneath and accept **both mods and plugins**:

- Simplest: use this plugin (drop into `plugins/`) — it does not rely on the hybrid's coremod / auto-takeover compatibility.
- You may also use the matching Forge/NeoForge **mod build** (drop into `mods/`); but hybrids may alter port init or the network stack, so if `auto_takeover` fails to relocate the port, set `auto_takeover=false` in the mod's config and fill in `listen`/`target` manually, or just use the plugin build instead.

**Real IP is restored automatically**: because the proxy dials the backend over loopback, a relayed player would otherwise show up as `127.0.0.1` in the join log, `/ban-ip`, connection throttling and any IP-based plugin. The plugin fixes this the same way the mod builds do — the proxy tags the login handshake with the player's real address, and the plugin reads that tag off the first frame, strips it (so it never reaches the backend), and rewrites the connection's address. It is on by default; set `real_ip_forwarding=false` in `zstdnet-server.properties` to disable. The tag is only trusted on loopback connections, so vanilla players connecting straight to `server-port` are never parsed and cannot spoof an address. If injection fails on an unusual server build, a `WARN` is logged once and the proxy keeps working without the restore. (The Velocity plugin restores the real IP automatically as well — see "[Velocity Proxy Plugin](#velocity-proxy-plugin)".)

> If frp / a reverse proxy sits in front of ZstdNet, the address ZstdNet itself sees is frpc's, so configure `proxy_protocol` (new configs default to `optional`) + `trusted_proxy_ips` and enable PROXY protocol on the frp side — see "[Real IP / FRP PROXY v2 Mode](#real-ip--frp-proxy-v2-mode)". You **no longer need** HAProxyDetector or similar in front of the ZstdNet port; the real IP still reaches the backend through ZstdNet's own forwarding.

**Startup / shutdown messages**: the plugin loads at `load: STARTUP`, so the proxy port already answers "server is starting" (ZN-S01) while worlds load, and switches to normal forwarding on `ServerLoadEvent` (real-IP restore is attached at that point too). On Paper, during a full server shutdown the port keeps answering "stopping" (ZN-S03); a plugin reload releases the port immediately. `startup_notice` / `freeze_notice_after` mean the same as on a mod server (see "[Dedicated Server Setup](#dedicated-server-setup)").

## Velocity Proxy Plugin

If you run a **Velocity** network (one Velocity proxy in front of several backend servers), install the **Velocity plugin build** `zstdnet-velocity-<version>.jar` on Velocity. The prerequisite is the same as for the Bukkit plugin: **players who want compression still install the ZstdNet client mod**; vanilla players keep connecting to Velocity directly and are unaffected.

The model matches the Bukkit plugin: Velocity keeps its own `bind` port, and the plugin opens a separate zstd entry port:

```text
vanilla / no-mod players ──────────────────────────────►  Velocity 25565 ──► backends
players with ZstdNet      ──► ZstdNet 25566 ──(decompress)──► 127.0.0.1:25565 Velocity ──► backends
```

**Installation**:

1. Drop `zstdnet-velocity-<version>.jar` into Velocity's `plugins/` folder and start. **The same jar supports Velocity 3.4 / 3.5 (Java 21) and 4.x (Java 25).**
2. First start generates `plugins/zstdnet/zstdnet-server.properties` with defaults:
   ```properties
   enabled=true
   auto_takeover=false
   listen=0.0.0.0:25566      # zstd entry (= Velocity's bind port + 1)
   target=127.0.0.1:25565    # Velocity's local bind port
   ```
   If `bind` in `velocity.toml` is a specific IP rather than `0.0.0.0`, set `target` to that IP.
3. Open the `listen` port (e.g. 25566) in your firewall / security group. Vanilla players keep using 25565.
4. Players with the ZstdNet client mod connect to `serverIp:25566` to get compression. All other settings (compression level, dictionaries, rate limits, …) are identical to a mod server.

**Backend servers need nothing.** In fact, do **not** install the ZstdNet mod server-side on backends behind Velocity: its `auto_takeover` turns the backend port into a ZSTD-only entry, and Velocity's plain connection is rejected (the backend logs `rejected raw login attempt` and players are kicked with "当前服务器启用了 ZSTD 连接…") (if you must install it there, set `enabled=false` on that backend).

**Admin commands**: `/zstdnet status|reload|start|stop`, same as the Bukkit plugin but registered as a Velocity proxy command; requires `zstdnet.admin` (the console is always allowed). Config edits hot-reload within a few seconds.

**Handled automatically — no `velocity.toml` changes needed**:

- **Real IP**: with the default `real_ip_forwarding=true`, Velocity sees the player's real IP (bans, logs, rate limits all work), and backends get it too through Velocity's player-info forwarding. It also works when `velocity.toml` has `haproxy-protocol = true`. The marker is only trusted from local connections, so it cannot be spoofed. If frp sits in front of the ZstdNet port, the usual rules apply: configure `proxy_protocol` + `trusted_proxy_ips` as in "[Real IP / FRP PROXY v2 Mode](#real-ip--frp-proxy-v2-mode)".
- **Compression**: the plugin turns off Velocity's own zlib compression **only for connections coming through ZstdNet** (ZSTD on top of zlib gains almost nothing); vanilla players keep Velocity's `compression-threshold`.
- **Premium accounts**: when Velocity has `online-mode=true`, ZstdNet connections skip Velocity's AES encryption handshake (encryption would make compression impossible) and use ZstdNet's built-in premium verification instead: `premium_verification=auto` follows Velocity's `online-mode`, and `premium_verification_mode`, `premium_session_server`, `premium_uuid_guard` (including the `premium_uuid_guard_self_service` button) and `premium_pass_real_ip` work as in the mod (see "[Built-in premium verification](#built-in-premium-verification-no-extra-mod-needed)"). Clients that complete verification: Forge 1.18.2 / 1.19.2 / 1.20.1 and NeoForge 1.20.1 / 1.21.1 (1.4.2-m1+), every Fabric version, and NeoForge 1.21.11 / 26.x (1.4.2-m2.9+). Clients that can't answer (older builds, offline launcher sessions) are handled per `premium_verification_mode` (`lenient` falls back to an offline UUID, `strict` rejects; names that previously joined as premium are protected by `premium_uuid_guard`). Forge 1.16.5 clients have no out-of-band verification and go through Velocity's own online-mode login as usual (encrypted; the plugin then keeps Velocity's zlib compression, ZSTD just adds nothing). Vanilla players connecting straight to Velocity still get Velocity's normal online-mode authentication.

**Clients need no update** to get compression. With the client's default `raw_fallback=true`, a mod player who connects to Velocity's normal port simply plays uncompressed.

**Limitations**: the Bukkit plugin's voice-port sync (auto-detecting independent UDP ports and pushing them to clients) is not ported to Velocity; only same-port UDP passthrough applies there. The "server is starting" / "main thread frozen" messages (`startup_notice` / `freeze_notice_after`) do not apply to Velocity either. Switching between backend servers works as usual — ZstdNet sits in front of Velocity and never sees a backend switch as a new connection.

## Typical FRP Chain

Recommended chain:

```text
Player client -> Public FRP port -> Host ZstdNet listen port -> Local game port
```

For example:

- Public port: `25565`
- Backend game port: `25566` (auto-assigned if free)
- FRP public port: `25565`

Then the recommended setup is:

- Leave `auto_takeover=true` in `zstdnet-server.properties`
- Let ZstdNet keep `listen` on the configured public port
- Let ZstdNet move `target` to another local port automatically
- Configure `frpc.toml` to forward the public port to the host's public `listen`
- Players connect using the same public port they already know

## Real IP / FRP PROXY v2 Mode

With FRP / a reverse proxy in front, ZstdNet sees frpc's address. To let the backend see the player's real IP, frp must send a PROXY protocol header (both v1 text and v2 binary are accepted), and `proxy_protocol` decides whether ZstdNet trusts it:

| `proxy_protocol` | Behavior |
|---|---|
| `off` | Never trust. A header, if present, is stripped; the source IP is the socket address |
| `optional` (**default for new configs, recommended**) | Mixed mode: connections from `trusted_proxy_ips` that carry a header get the real IP from it; connections without a header are treated as direct — frp plus Natter hole-punching, LAN and public direct players can **share one port**. A header from a peer not in the list is ignored (not trusted, logged once per IP), but the connection is not rejected |
| `required` | Strict: only trusted peers with a valid header are accepted, everything else is rejected (same as the old `trust_proxy_protocol=true`) |

If players all connect directly (public / LAN / virtual LAN), keep the default — ZstdNet reads the player's IP straight from the TCP connection. With FRP in front:

```properties
# switch to required if players may only come in through frp
proxy_protocol=optional
trusted_proxy_ips=127.0.0.1,::1,0:0:0:0:0:0:0:1
```

The FRP TCP proxy must also send PROXY protocol (v2 recommended, `"v1"` works too), for example:

```toml
transport.proxyProtocolVersion = "v2"
```

`trusted_proxy_ips` is the list of proxy machines that are allowed to tell ZstdNet the player's real IP. It is not a player IP allowlist and not a list of allowed network ranges. It accepts single IPs and CIDR ranges, IPv4 and IPv6 (e.g. `127.0.0.1,::1,192.168.1.0/24`); IPv4-mapped IPv6 addresses match IPv4 rules. Only literal IPs are accepted — host names are not resolved, and invalid entries are logged and ignored. If frpc runs on the same machine as the server, keep the default localhost values. If frpc runs on another machine, put the LAN / virtual-network IP (or range) that machine uses to connect to this server. A PROXY v2 LOCAL header (health check) or v1 `UNKNOWN` falls back to the socket address.

**Upgrading from older versions**: `proxy_protocol` replaces the old `trust_proxy_protocol` key. Existing configs keep their behavior — `trust_proxy_protocol=true` → `required`, otherwise → `off` — and the old key is migrated automatically when the file is rewritten. Only newly generated configs default to `optional`; to let frp and direct players share one port on an existing server, set `proxy_protocol=optional` by hand.

Note: with `required`, direct connections to the ZstdNet entry port without a PROXY header (local, LAN, virtual LAN, or public direct connections to the `listen` port) are rejected. This is intentional to prevent clients from spoofing real IP addresses.

## Singleplayer / LAN Hosting

When opening a singleplayer world to LAN, ZstdNet adds a Zstd port field to the "Open to LAN" screen and keeps the normal game port field compatible with vanilla or advanced LAN screens.

Recommended usage:

- Leave the game port empty unless you explicitly need a fixed Minecraft LAN port. ZstdNet will follow the actual LAN port used by this session.
- The Zstd port uses the configured port first. If that port is already occupied or reserved by the current LAN session, ZstdNet automatically falls back to another available port.
- After the LAN world is opened, the in-game chat prints the actual Zstd port. The Zstd port in that message can be clicked to copy it.

The active settings are stored in:

```text
config/zstdnet-server.properties
```

and support hot reload.

If friends are joining from outside your local network, give them this address:

```text
Your public IP or domain:Zstd port
```

For example:

```text
mc.example.com:35565
203.0.113.10:35565
```

If a LAN UI mod fully replaces the screen and the Zstd field is not visible, use `/zstdport show` to view the current ports, or `/zstdport zstd <port>` only when you need to pin a fixed public/tunnel port.

## Commands

### `/zstdhud`

Used to check or toggle the HUD:

```text
/zstdhud
/zstdhud on
/zstdhud off
/zstdhud toggle
```

### `/zstdport`

Used to view or change ports in singleplayer / LAN hosting scenarios:

```text
/zstdport show
/zstdport game 25565
/zstdport zstd 35565
/zstdport voice 25565
/zstdport zstdvoice 24455
```

Notes:

- `/zstdport` is a client-side command
- `show` can view the current config
- `voice` changes `voice_chat_target`, which is the backend voice port
- `zstdvoice` changes `voice_chat_listen`, which is the public voice entry
- In singleplayer/LAN hosting, the default `voice_chat_target` is `127.0.0.1:25565`
- On dedicated servers, the default `voice_chat_target` remains `127.0.0.1:24454`
- `game`, `zstd`, `voice`, and `zstdvoice` can only be changed by the local host with admin permission
- This command does not modify dedicated server configs
- For dedicated servers, edit `config/zstdnet-server.properties` directly

## HUD Panel

After enabling `zstdhud`, you can view the following in-game:

- Current connection mode
- Listen address or remote target address
- Compressed real-time throughput
- Raw real-time throughput
- Total transferred traffic
- Compression ratio
- Current connection count

If you want to confirm whether the connection is actually using zstd, the HUD is the most direct way to check.

> Fixed on 1.21.11 / 26.1 / 26.2 / 26.3 (Fabric & NeoForge): `/zstdhud on` drew only solid colored blocks with no text (text colors were missing their alpha byte).

## FAQ

### Why can't I join the server?

Read the disconnect screen first: the headline states the real cause, and the `ZN-xxx` in the footer can be looked up in "[Disconnect messages & error codes](#disconnect-messages--error-codes)" below. Then check these:

1. If `auto_takeover=true`, players should keep using the usual public port from `server.properties`. If `auto_takeover=false`, make sure players are using the configured `listen` port.
2. Make sure FRP or other tunnels are forwarding to the `listen` port.
3. Make sure `enabled=true` is set in `config/zstdnet-server.properties`.
4. Make sure `listen` and `target` are not reversed.
5. Make sure the Zstd port is not already in use by another program.
6. Make sure no other mod is intercepting the login or handshake flow.
7. In LAN setups, use the Zstd port shown in chat. The game port can usually be left empty because ZstdNet follows the actual LAN session port automatically.
8. On a Velocity network, do not install the ZstdNet mod server-side on the backends (or set `enabled=false` there); otherwise Velocity's connection to the backend is rejected (backend log: `rejected raw login attempt`).
9. With `proxy_protocol=required`, direct connections without a PROXY header are rejected on purpose; use `optional` if frp and direct players share one port (see "[Real IP / FRP PROXY v2 Mode](#real-ip--frp-proxy-v2-mode)").

### Disconnect messages & error codes

ZstdNet's messages put **the real cause in the headline**; "ZstdNet diagnostics - ZN-xxx" is only a small footer to quote to the server admin. **Kicks issued by the server itself** (whitelist, bans, mod mismatch, login plugins) are always passed through unchanged (a kick reason could previously get lost when the connection was torn down too early — fixed).

- **The client no longer guesses "not installed"**: only when the other side really answers with non-ZstdNet data does it say "this address is not a ZstdNet server". Connected-then-closed with no data usually means the server behind a tunnel is starting, stopped or just crashed. If that address worked over ZstdNet recently, the message adds "this server worked over ZstdNet N ago — most likely starting, restarting or stopped" (remembered in `config/zstdnet-known-servers.properties`).
- **Disconnect-screen diagnostics**: when the last connection went through ZstdNet, the vanilla disconnect screen shows 1–2 grey lines (e.g. "ZstdNet link OK: the server ended the connection; see the reason above (not caused by ZstdNet)", a connection reset / corrupt stream with the real exception, or the real launcher-session error) plus a "Copy diagnostics" button that copies a full report for the server admin.
- Server-side status messages (starting / frozen / stopping / backend down) are described in "[Dedicated Server Setup](#dedicated-server-setup)"; premium-related ones in "[Built-in premium verification](#built-in-premium-verification-no-extra-mod-needed)".

| Source | Codes |
|---|---|
| Client | `N01` can't connect (refused / timed out / DNS) · `N02` closed immediately without any data · `N03` dropped during handshake · `N04` no response for 15s · `C01` not a ZstdNet server |
| Server | `S01` starting · `S02` main thread frozen · `S03` stopping / restarting · `S04` game server not running · `F01` connection-flood lockdown · `R01` vanilla client on a ZSTD-only port (needs the mod) · `C02` incompatible compressed handshake (update ZstdNet) |
| Premium | `A02` session server unreachable · `A03` premium required (strict) · `A04` identity guard (self-service "Join with an offline identity" button on the disconnect screen) |

### Does a ratio near 100% mean it's not working?

Not necessarily.

Some traffic simply does not compress well, or may already be encrypted, which reduces the benefit significantly.

### Can this conflict with other multiplayer mods?

Possibly.

UI-heavy menu rewrites can still cause compatibility issues.

### How do I use it with Velocity / a server network?

Drop `zstdnet-velocity-<version>.jar` into **Velocity's** `plugins/`, open the zstd entry port it generates (Velocity's port + 1 by default, e.g. 25566), and have players with the client mod connect to that port. **Backend servers need nothing** (and should not run the ZstdNet mod server-side). Real IP, turning off Velocity's zlib compression for ZstdNet connections only, and premium verification under `online-mode=true` are all handled automatically. See "[Velocity Proxy Plugin](#velocity-proxy-plugin)".

### What about Simple Voice Chat, Plasmo Voice or other UDP-based voice mods?

Yes — and it's **zero-config** (**on both mod servers and the plugin**). Voice audio is not compressed; it's forwarded as raw UDP. ZstdNet auto-detects the independent UDP port that common voice mods (Simple Voice Chat, Plasmo Voice) listen on, takes those ports over, and once a player joins it automatically opens matching listeners on the client's machine — you don't have to fill in any port. (The plugin build scans `plugins/voicechat/` and `plugins/PlasmoVoice/`, and pushes the ports to the client mod over a Bukkit plugin message.)

There are two voice transport modes, controlled by the server-side `voice_transport` setting:

- **`tunnel` (default)**: voice UDP also rides ZstdNet's public entry port (the same port as the game), and the server demultiplexes it to the backend voice ports. **This means you only need to expose one public port**, which is ideal for FRP/NAT-traversal setups that forward a single port.
- **`bridge`**: the client forwards voice UDP straight to the *real server's same port* with no extra server-side hop. This requires you to **port-forward/expose that voice UDP port separately**.

Notes:

- **Same-port voice mods** (Sable / Create Aeronautics, and SVC configured to follow the server port) already work — their UDP shares the game port and is covered by the built-in game passthrough.
- **Known limitation**: if an admin explicitly sets Simple Voice Chat's `voice_host` or Plasmo's `[host.public].ip` to a public address, the client connects there directly and **bypasses ZstdNet** (the server logs a WARN). Leave them at their defaults (blank / `0.0.0.0`) for ZstdNet to handle voice.
- **Other UDP mods**: for anything auto-detection misses, list the ports manually via `extra_udp_ports`.
- If the voice route fails to arm, the game TCP path still works; only voice goes offline.
- The legacy `voice_chat_listen` / `voice_chat_target` keys are kept for compatibility; `/zstdport voice <port>` and `/zstdport zstdvoice <port>` still work for manual tweaks.

> 📖 For a **step-by-step, no-prior-knowledge** walkthrough (how players join and talk / how owners open ports / tunnel vs bridge / a per-mod overview), see the **[Voice Mod Guide (beginner-friendly)](docs/voice.en-US.md)**.

## Configuration Files

- Client: `config/zstdnet-client.toml`
- Server: `config/zstdnet-server.properties`
- `zstdnet-server.properties` is auto-maintained. When ports are changed by commands or auto takeover, the file is rewritten with the built-in commented template.

**Configuration Item Explanation :**

- `enabled`：Whether to enable ZstdNet service (default: true)
  - Set to true to use Zstd compression

- `auto_takeover`：Whether to automatically use the `server-port` from `server.properties` as the public entry (default: true)
  - When enabled, server owners usually do not need to fill ports manually
  - ZstdNet will move the backend Minecraft server to another free local port during startup

- Dedicated auto mode：The config usually does not need fixed `listen` / `target` values
  - `listen` is resolved to the current public entry during startup
  - `target` is resolved to an automatically assigned local backend port during startup
  - Do not expose the runtime `target` directly to the internet

- `listen`：Zstd compressed entry address and port in manual mode
  - When `auto_takeover=false`, this is the address and port players should use
  - `0.0.0.0` means allow access from all IPs

- `target`：Backend Minecraft server address and port in manual mode
  - ZstdNet forwards compressed traffic to this address
  - `127.0.0.1` means local server

- `level`：Compression strength (1-22, recommended 3-9, default: 9)
  - Higher numbers mean better compression but use more CPU
  - Usually 3-5 is enough for a good balance of performance and compression

- `long_distance_matching`：Enable long-distance matching for highly repetitive servers (default: false)
  - Better ratio at the cost of extra per-connection memory; off by default
  - With `window_log` ≤ 27 it stays wire-compatible with existing (un-updated) clients

- `window_log`：LDM window as a power-of-two exponent (default: 0 = conservative 24, ~16MiB)
  - 24≈16MiB, 25≈32MiB, 27≈128MiB of memory per direction per connection
  - Only takes effect with `long_distance_matching=true`; values >27 require clients to enable a matching `window_log`

- `dictionary_auto`：**One-switch, fully automatic dictionary (recommended).** Set to true and you are done (default: false)
  - The server auto-samples live traffic, auto-trains once enough connections accumulate (~32), then auto-enables the dictionary and pushes it to players — no further file edits, no restart, no manual distribution
  - Players auto-download it on first join and are asked to reconnect once; afterwards they enjoy dictionary compression
  - Biggest win for the login registry/tag/recipe burst and streams of small packets
  - Explicit `dictionary` below takes precedence if set

- `dictionary`：(Manual) Trained dictionary file name under `config/zstdnet/dict/` (default: empty = off)
  - Use this only if you want to pin a specific dictionary file; otherwise prefer `dictionary_auto`
  - Automatically distributed to clients on first join (see "Compression Tuning & Dictionaries")

- `dictionary_capture`：(Manual build) Sample connection-start traffic into `config/zstdnet/dict/samples/` for training (default: false)
  - Not needed when `dictionary_auto=true`; turn it off once you have collected enough samples

- `dictionary_train`：(Manual build) One-shot training. Set to true and save to train `dict/trained.dict` from `samples/` (default: false)
  - Afterwards set `dictionary=trained.dict`, `dictionary_train=false`. Not needed when `dictionary_auto=true`

- `transform`：Entity packet-stream transform, for entity/mob-heavy scenes (default: false)
  - Before ZSTD, applies a **reversible de-interleaving** to the server→client stream: entity move/rotation/velocity fields and the high-repetition payloads of many similar mobs are grouped together, markedly improving compression for Create contraptions, mob farms/raids, etc.
  - **Only takes effect on a connection when the client also has `transform=true` and advertises support**; byte-for-byte compatible with un-upgraded / disabled clients (auto falls back to passthrough)
  - Dictionary connections prefer the dictionary (no transform on those); the two don't conflict
  - Correctness does not depend on the built-in packet table: a missing/wrong table only costs ratio, never corrupts (fail-closed)

- `transform_max_version`：Highest transform version (default: 3; effective = min of client/server)
  - `1`=version-agnostic de-interleaving only; `2`=+entity-move SoA columns; `3`=+mob-packet grouping
  - Versions 2/3 (entity-level gains) apply on covered MC versions (1.19.2 / 1.20.1 / 1.21.1); other versions auto-degrade to 1

- `transform_coalesce_ms`：(Reserved, not yet active) coalesce window in ms, currently always treated as 0 (default: 0)

- `chunk_cache`：Chunk Reference Cache (CRC), for servers with many repeated / revisited chunks (default: auto, **on by default**)
  - Before ZSTD, replaces chunks the client already holds with 8/16-byte tokens (or byte-level deltas), stacked with ZSTD (see "[Chunk Reference Cache (CRC, on by default)](#chunk-reference-cache-crc-on-by-default)")
  - `auto` (default, recommended) / `ref` / `full` / `measure` (measure only, no byte changes) / `off`
  - Only engages when the client supports it and negotiation succeeds; unsupported / un-upgraded clients pass through byte-for-byte, any anomaly is `fail-closed` (drop + reconnect), never a wrong packet
  - The cacheable-packet table covers every shipped variant (1.18.2 / 1.19.2 / 1.20.1 / 1.21.1 / 26.1); any other uncovered protocol is a no-op with bytes unchanged

- `max_conn_per_ip`：Maximum simultaneous connections per IP (default: 9999)
  - Set to 0 or negative to disable limit
  - Prevents a single IP from using too many connections

- `max_req_per_window`：Maximum requests per IP within a time window (default: 50)
  - Set to 0 or negative to disable limit
  - Prevents malicious request spamming

- `request_window`：Time range for request counting (default: 10s)
  - Works with max_req_per_window, e.g., max 50 requests within 10 seconds

- `ban_duration`：Ban duration after exceeding limits (default: 1m)
  - Prevents malicious attacks, banned IPs can't connect temporarily

- `max_global_conn`：Global concurrent connection cap (default: 0, unlimited)
  - Stops distributed bot floods that rotate IPs and bypass per-IP limits
  - A practical starting point is `max-players` plus headroom (e.g. 160 on a 100-player server)

- `max_global_req_per_window`：Global new-connection budget inside `request_window` (default: 0, unlimited)
  - Exceeding it enters login lockdown. Extra TCP is kept open so clients get a retry message instead of a silent reset

- `max_login_per_window`：Global new-login budget inside `request_window` (default: 0, unlimited)
  - Counts join handshakes only, not MOTD / status pings
  - Exceeding it enters lockdown: the first login from an IP is told to reconnect immediately, and the second try from that same IP is allowed once. One-shot rotating IPs stay out. Online players stay connected

- `lockdown_duration`：How long new logins are limited after a login flood (default: 20s)

- `lockdown_login_interval`：After lockdown rejects an IP, the next connection from that IP is allowed only once this interval has passed (default: 2s; 0 allows the second connection immediately). An immediate double-connect does not enter the world

- `flood_bypass_ips`：Comma-separated IPs that skip connection and login limits (default: empty)

- `flash_session`：If a forwarded session ends sooner than this, ban that IP for `ban_duration` (default: 0, off). Stops the same address from joining and leaving again immediately

- `ban_permanent_after`：After this many bans, the IP stays blocked until restart (default: 0, no escalation). First ban uses `ban_duration`, then 5×, then 20×

- `handshake_timeout`：Entry handshake read timeout (default: 0, disabled)
  - Under attack, 15s-20s is safer. 3s often surfaces as a client disconnect. Do not reuse `idle_timeout` for this; that timer can drop real play connections

- `proxy_protocol`：Whether to trust PROXY protocol headers (v1 / v2) from frp / a reverse proxy to restore the real IP (default for new configs: optional)
  - `off` / `optional` (mixed, recommended) / `required` (strict, same as the old `trust_proxy_protocol=true`); see "[Real IP / FRP PROXY v2 Mode](#real-ip--frp-proxy-v2-mode)"
  - The old `trust_proxy_protocol` key is migrated automatically (true → required, otherwise → off)

- `trusted_proxy_ips`：Proxy machines allowed to forward the player's real IP (default: `127.0.0.1,::1,0:0:0:0:0:0:0:1`)
  - Comma-separated single IPs and CIDR ranges (IPv4 / IPv6); literal IPs only, host names are not resolved

- `startup_notice`：Open the entry port early and tell players "starting" / "shutting down or restarting" while the server starts or stops (default: true)
  - Set to false to restore the old behavior

- `freeze_notice_after`：When the main thread has stalled this long and the backend isn't answering a login, tell the player "the server's main thread has not responded for N s" (default: 10s)
  - Set to 0 to disable

- `stats_interval`：Interval for server logs to show traffic statistics (default: 0s, disables stats logs)
  - When set to a positive interval, periodically shows traffic information in the console

- `flush_interval`：How often to send compressed data (default: 2ms)
  - Set to 0 to send immediately after each compression
  - Smaller values mean lower latency but may increase network overhead

- `idle_timeout`：Backend connection idle timeout (default: 0)
  - Set to 0 to keep connections active indefinitely
  - Non-zero value means automatically close connections that are idle for longer than this time

- `max_rate_per_conn_bps`：Maximum speed limit per connection (default: 0)
  - Unit is bytes/second, set to 0 to disable limit
  - Prevents a single connection from using too much bandwidth

- `max_rate_global_bps`：Total speed limit for all connections (default: 0)
  - Unit is bytes/second, set to 0 to disable limit
  - Controls overall bandwidth usage

- `burst_bytes`：Allowed burst traffic size (default: 262144)
  - Unit is bytes, acts as a "buffer pool" for traffic
  - Allows short-term burst traffic to exceed the limit even with rate limiting enabled

- `voice_chat_passthrough`：Enable raw UDP passthrough for Simple Voice Chat (default: true)
  - Voice traffic is forwarded without zstd compression
  - Set to false to disable voice UDP handling entirely (no detection, takeover, or sync)

- `voice_transport`: voice/UDP mod transport mode (default: tunnel)
  - `tunnel`: voice also rides ZstdNet's public entry port (same port as the game); only one public port needs exposing
  - `bridge`: the client connects voice UDP straight to the real server's same port; you must expose that UDP port separately
  - Keep Simple Voice Chat's `voice_host` and Plasmo's `[host.public].ip` at their defaults (blank / `0.0.0.0`), or the client will bypass ZstdNet

- `extra_udp_ports`: additional UDP ports to pass through (comma-separated, default: empty)
  - For other UDP mods that auto-detection misses, e.g. `extra_udp_ports=24454,30000`
  - Empty means auto-detection only (Simple Voice Chat / Plasmo Voice)

- `voice_chat_listen`：Optional public UDP entry for voice chat (legacy manual config)
  - In singleplayer/LAN mode, the generated default is usually `0.0.0.0:24455`
  - In separate-port mode, this must be set explicitly

- `voice_chat_target`：Optional backend UDP target for voice chat
  - In singleplayer/LAN mode, the generated default is `127.0.0.1:25565`
  - On dedicated servers, the generated default is `127.0.0.1:24454`
  - In separate-port mode, when `voice_chat_listen` is set, it defaults to `127.0.0.1:<SVC port>`

### Client Configuration File `zstdnet-client.toml` Content

```toml
# Configuration file

[general]
	# zstd compression level for client->server stream
	level = 3
```

**Configuration Item Explanation:**

- `level`：Zstd compression level for client->server stream (default: 3, range: 1-22)
  - Higher levels provide better compression but increase CPU usage
  - It is recommended to choose between 3-5 to balance compression effect and performance

- `raw_fallback`：automatically fall back to a plain vanilla connection when the server has no ZstdNet (default: true, **on by default**)
  - On "Join Server" the client first sends a **zstd-compressed status probe**: only a ZstdNet server can answer it.
    If the peer does not speak ZSTD (typical case: **a SakuraFrp/OpenFrp tunnel mapping a vanilla "Open to LAN" port straight to the public internet**, with no ZstdNet behind that port) → the client joins over a **plain direct connection** and prints a chat notice ("this session is uncompressed") after joining
  - If the probe cannot even connect (server offline / wrong address) → the ZSTD proxy path is kept, so the existing clear error messages still apply
  - If the probe is **closed without any data** → a second plain vanilla status ping decides: a real vanilla server → fall back to a vanilla connection; a tunnel with nothing behind it → stay on ZSTD and show the "closed immediately" (ZN-N02) message instead of falling back
  - ZstdNet servers genuinely behind FRP tunnels are unaffected: they pass the probe and compress as usual
  - Set to `false` for the old behavior: force ZSTD and fail the login with an error when the server lacks ZstdNet

- `compress_lan`：also compress LAN/loopback/private-IP targets (default: false, LAN uses a plain direct connection)

- `long_distance_matching`：Enable LDM for the client->server stream (default: false)
- `window_log`：LDM window exponent (default: 0 = conservative 24); only set >27 if the target server uses it too
- `dictionary`：Manual dictionary file under `config/zstdnet/dict/` (default: empty)
  - Usually unnecessary: dictionaries are auto-downloaded from servers that use them
- `transform`：Enable the entity packet-stream transform for servers that support it (default: false)
  - When enabled, the client advertises support in the handshake and installs a reverse decoder for the server→client stream
  - The connection is only actually transformed when the target server also has `transform=true`; otherwise it stays byte-for-byte compatible passthrough
  - Aimed at entity/mob-heavy servers (Create contraptions, mob farms), cutting downstream bandwidth substantially in those scenes

- `chunk_cache`：whether to participate in the Chunk Reference Cache CRC (default: true, **on by default**)
  - When enabled, the client advertises support in the handshake and installs a reverse decoder for the server→client stream; it only actually engages when the target server also enables it (`chunk_cache=auto/ref/full`), otherwise byte-for-byte passthrough
  - Stacked with ZSTD: repeated chunks replay from the local cache instead of being received again (see "[Chunk Reference Cache (CRC, on by default)](#chunk-reference-cache-crc-on-by-default)")
- `chunk_cache_persist`：whether to persist fully-sent chunks to disk for cross-session WARM_REF (default: true); off = in-session de-dup only
- `chunk_cache_persist_mb`：disk + memory budget for the cross-session cache, per server, in MiB (default: 64)

## Compression Tuning & Dictionaries

All of the options below are opt-in and off by default — the defaults keep the exact original behavior and stay compatible with un-updated clients.

### Long-distance matching (LDM)
For servers where the same large structures repeat over minutes (Create-based / large modpacks), set `long_distance_matching=true` (optionally `window_log=25`) on the server. With `window_log` ≤ 27 this is decodable by existing clients with no client update. Cost: roughly `2^window_log` bytes of memory per direction per connection, which adds up on a busy server — hence off by default.

### Entity packet-stream transform (for entity/mob-heavy servers)
When a server has **many entities** (Create contraptions moving at constant velocity, mob farms/raids packed with similar mobs), the high-repetition fields inside entity move/rotation/velocity packets and mob metadata are **interleaved** with structural bytes, so ZSTD can't match across packets and compression suffers.

With the transform enabled, the proxy applies a **reversible de-interleaving** to the server→client stream **before** feeding ZSTD: same-field values are grouped into contiguous columns (all entities' Δx together, entity IDs together, similar mobs' metadata placed adjacently), then **byte-exactly reconstructed** after decompression. Cross-tick repetition of the same field becomes a long match ZSTD can hit directly, leveraging the continuous frame (match history is kept across flushes) for a large ratio gain.

Usage: set **`transform=true` on both server and client** (off by default). Notes:
- With it off, behavior is byte-for-byte identical to before; if either side is un-upgraded / disabled, that connection auto-falls back to passthrough with no impact on connectivity or gameplay.
- Correctness does not depend on the built-in packet table: the table only guides the encoder's split; a missing/wrong table only costs ratio, never corrupts (fail-closed).
- Dictionary connections prefer the dictionary (no transform there); the two don't conflict.
- Entity-level gains (versions 2/3) cover 1.19.2 / 1.20.1 / 1.21.1; other versions auto-degrade to version-agnostic de-interleaving (version 1).

### Dictionaries (zero-config auto-distribution)
A trained ZSTD dictionary gives the biggest gain for the login burst (registry/tags/recipes) and for streams of small, similar packets (entity moves, block updates).

**Recommended — one switch, fully automatic:** set `dictionary_auto=true` on the server. That's the whole setup. The server then, on its own:
1. samples live connection-start traffic in the background (each connection is split into several small chunk-samples, since dictionary training needs a minimum number of samples),
2. after just a couple of player connections' worth of samples, trains `config/zstdnet/dict/trained.dict` on a background thread,
3. enables the dictionary **live (hot-swapped, without disconnecting any current session)** and pushes it to **all online players plus new joiners** — no second edit, no restart, no manual file distribution.

Players who receive the dictionary are asked to reconnect once (a clear in-game message); from then on they are dictionary-compressed. Players who already have it are not kicked. The server keeps running normally the whole time (it just isn't dictionary-compressing yet during the short learning phase). Once trained, the dictionary is permanent and used for every later connection.

You do **not** need 7-8 people to repeatedly join and leave — normal first-session joins are enough to reach the training threshold.

<details><summary>Manual workflow (advanced — only if you want to control training explicitly)</summary>

1. Set `dictionary_capture=true`, let players connect for a while (samples accumulate in `config/zstdnet/dict/samples/`), then set `dictionary_capture=false`.
2. Set `dictionary_train=true` and save — `config/zstdnet/dict/trained.dict` is produced (or train externally with the `zstd --train` CLI).
3. Set `dictionary=trained.dict` and `dictionary_train=false`.

</details>

Players need no setup in either case. When they join, the server announces its dictionary; a client that does not yet have it downloads it (≤1 MB), caches it under `config/zstdnet/dict/auto/`, maps it to that server, and is disconnected once with a message asking it to rejoin. From the next connection the dictionary is used from the very first packet. Later joins already have it and connect dictionary-compressed with no kick.

Note: if you later change the server's dictionary, players who cached the old one may need to delete `config/zstdnet/dict/auto/` once to recover.

## Chunk Reference Cache (CRC, on by default)

> **Origin**: this feature's `full` / `ref` / `patch` chunk-reuse approach is **inspired by / references** the
> open-source project [BandwidthOptimizer](https://github.com/duckgun13476/BandwidthOptimizer) (BO, GNU LGPL 2.1).
> ZstdNet's implementation is a **clean-room, independent rewrite that uses none of BO's code** — the wire format,
> caching strategy, negotiation and `fail-closed` rules are all designed and implemented in this repository; only
> the *idea / direction* pays homage to BO's design.

For scenarios where **the same chunk is sent repeatedly** (walking in and out of chunks, cross-dimension round
trips, reloading after a reconnect — common on Create-based servers and large modpacks), ZSTD's sliding window can
only fold repetition within "the last little while"; a chunk that reappears outside the window, or across a
reconnect, still gets retransmitted in full. The Chunk Reference Cache (CRC) fills exactly that gap:

- **In-session REF**: when the same chunk is sent again within this game session, only an **8-byte reference token**
  is sent, and the client replays its locally cached original bytes.
- **Cross-session WARM_REF**: fully-sent chunks are persisted to local disk; chunks still held **after a reconnect**
  are sent as a **16-byte token**, saving bandwidth across game sessions.
- **Byte-level PATCH**: when a chunk changed only slightly (e.g. block-entity data), a **delta** against an
  already-held baseline is sent instead of the whole chunk.
- All other, non-cacheable packets pass through **byte-for-byte**.

### Stacked with ZSTD, not either/or

CRC runs **before ZSTD**: it first removes the repeated chunks that can be replaced by a token / delta, and
**whatever remains is then compressed normally by ZSTD**. The two attack different kinds of redundancy:

```text
backend packet stream
   │
   ▼  CRC: repeated chunks → 8/16-byte tokens / small deltas (these bytes never reach ZSTD)
   ▼  ZSTD: byte-level compression of the remaining brand-new chunks + other packets
   ▼
on-the-wire traffic  =  ZSTD(new content)  +  a handful of tokens
```

So CRC and ZSTD gains are **multiplicative**: CRC cuts the *number* of repeated chunks, ZSTD compresses the *bytes*
of what's left. On servers with highly repetitive chunks, ratios that ZSTD alone can't reach become attainable by
eliminating whole-chunk retransmissions. (CRC shares the single pre-ZSTD rewrite slot with the "entity packet-stream
transform"; the two are mutually exclusive, with CRC taking priority, while ZSTD is always the fallback base layer —
even when no pre-layer engages, the connection stays byte-for-byte identical to legacy.)

### On by default, but only engages after negotiation

Unlike LDM / dictionaries / the entity transform (off by default), CRC is **on by default** (server
`chunk_cache=auto`, client `chunk_cache=true`), so out of the box you already get **ZSTD + CRC stacked**, with no
manual configuration. But "on by default" does not mean "always rewrites bytes" — it only engages on a connection
when all of the following hold:

- the client also has ZstdNet installed and enabled (advertised in the handshake);
- the current MC protocol has a built-in cacheable-packet table (covers every shipped variant: 1.18.2 / 1.19.2 /
  1.20.1 / 1.21.1 / 26.1; any other uncovered protocol → the connection is a no-op);
- the connection is not using a trained dictionary.

If any of these is unmet → the connection **passes through byte-for-byte**, exactly as if the feature were off; any
runtime anomaly → it is **`fail-closed`: the connection drops and vanilla auto-reconnects, never sending a wrong
packet**. Correctness does not depend on the built-in packet table: the table only tells the encoder *which* chunks
are worth caching; a missing / wrong table only costs ratio, never corrupts data. That is why it is safe to enable
by default: unsupported clients / versions degrade automatically, with no compatibility risk.

### Modes & configuration

Server `chunk_cache` (`config/zstdnet-server.properties`):

- `auto` (**default, recommended**): once negotiated, automatically enables REF + cross-session WARM_REF + adaptive
  bypass, and layers byte-level PATCH when it pays off; backs off temporarily after a run of non-paying chunks and
  re-probes periodically.
- `ref`: deterministic chunk de-duplication only (REF + WARM_REF); no PATCH, no adaptive bypass.
- `full`: REF + WARM_REF + PATCH (deterministic, no bypass).
- `measure`: **measure only, no byte changes** — reports the de-duplicable repeated-chunk traffic and how much the
  existing ZSTD/LDM window already folds vs. the marginal headroom left, as a decision aid for adopting CRC.
- `off`: fully disabled, byte-identical to legacy, zero overhead.

Client `config/zstdnet-client.toml`:

- `chunk_cache` (default true): whether to participate in the chunk reference cache.
- `chunk_cache_persist` (default true): whether to persist fully-sent chunks to disk for cross-session WARM_REF;
  off = in-session REF only.
- `chunk_cache_persist_mb` (default 64): disk + memory budget for the cross-session cache (per server, in MiB).

> Note: this is a relatively new addition, backed by byte-level correctness unit tests and `fail-closed` on
> unsupported paths; before production, consider running `chunk_cache=measure` first to observe real gains, or roll
> it out gradually.

## Dependencies

- zstd-jni

## Credits & Provenance

This project is a derivative work based on **ZstdNet** by **wish**
([wish131400/zstdnet](https://github.com/wish131400/zstdnet), MIT License), maintained and extended by
**xuenai · 麦块联机 / MineKuai ([minekuai.com](https://minekuai.com))**. The original author retains their
copyright; the copyright of the additions and modifications in this repository belongs to this project's
maintainer. wish's original portions remain under the MIT License (that grant is preserved and not revoked;
the MIT notice is kept in `NOTICE`), while **this project as a whole — and its additions/modifications — is now
distributed under [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)** (Attribution ·
NonCommercial · ShareAlike).

Bundled third-party component: [zstd-jni](https://github.com/luben/zstd-jni) (Luben Karavelov, BSD 2-Clause),
which embeds [Zstandard](https://github.com/facebook/zstd) (Meta, BSD 2-Clause). See the `LICENSE` and `NOTICE`
files shipped alongside the release and bundled inside every jar.

The "Chunk Reference Cache (CRC)" feature's `full` / `ref` / `patch` chunk-reuse **design approach is inspired by /
references** the open-source project [BandwidthOptimizer](https://github.com/duckgun13476/BandwidthOptimizer)
(GNU LGPL 2.1). ZstdNet's implementation is a **clean-room, independent rewrite that uses none of its code**, paying
homage only to the idea and direction; the copyright and license of this repository's implementation belong to this
project.

## License

This project as a whole is licensed under **[CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)**
(Creative Commons Attribution-NonCommercial-ShareAlike 4.0 International):

- **Attribution (BY)** — keep the copyright notices below and give appropriate credit;
- **NonCommercial (NC)** — **you may not use the material for commercial purposes**;
- **ShareAlike (SA)** — remixes and modified redistributions must use the same license and **make the source available**.

This is a derivative work of **wish**'s MIT-licensed [wish131400/zstdnet](https://github.com/wish131400/zstdnet):
wish's original portions stay under MIT (grant preserved, MIT notice retained in `NOTICE`); the additions in this
repository and the combined distribution are licensed under CC BY-NC-SA 4.0. Full terms in `LICENSE`; third-party
notices in `NOTICE` (both shipped inside every jar).

- Copyright (c) 2026 wish (original author — https://github.com/wish131400/zstdnet)
- Copyright (c) 2026 xuenai · 麦块联机 / MineKuai (https://minekuai.com) — modifications and additions
