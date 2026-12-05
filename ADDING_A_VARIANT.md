# Adding a new loader / version variant

This guide is for **adding a new variant** (a loader × Minecraft-version combination) to
ZstdNet, e.g. "Fabric 1.21.4" or "Forge 1.19.2". Read `CLAUDE.md` first for the overall
architecture. This document assumes the **single-source-of-truth** layout: the core lives once
in `mods/common`, and a variant is just a thin loader-integration layer that pulls common in.

> **Mental model.** You are **not** copying the core. The ~4200-line core (`ServerProxyRuntime`,
> `LocalZstdNet`, `core/**`, …) already lives in `mods/common` and is compiled into every variant
> via `sourceSets.srcDir`. Adding a variant = (1) scaffold a thin project, (2) wire it to common,
> (3) provide a `Platform` impl, (4) fix the per-MC-version mixin/coremod targets. **Never edit or
> duplicate `mods/common` to add a variant** — only touch it if the *shared* logic itself changes.

> **Plugin (non-loader) variants.** For a Bukkit/Spigot/Paper plugin there is no mod loader, mixins,
> or coremods — see `mods/bukkit/zstdnet-bukkit` as the reference. Differences from a mod variant:
> server-only (no client layer); `BukkitPlatform.configDir()` points at the plugin data folder;
> the bootstrap runs the proxy on a **separate listen port** (`auto_takeover=false`, written via
> `ServerProxyConfigFile.writePluginDefaults`); `zstd-jni` is bundled with `com.gradleup.shadow`
> instead of `jarJar`/`include` **and relocated** to `cn.tohsaka.factory.zstdnet.shaded.com.github.luben.zstd`
> (so it can't clash with a host-provided zstd-jni, e.g. on Mohist); and the source set **excludes** `server/DedicatedServerAutoPort.java`
> (the lone `net.minecraft.*`-importing common file) — its MC-free parts live in
> `server/AutoPortPlan` + `server/DedicatedAutoPortState`.

---

## 0. Decide the target and pick a template

- **Loader**: Forge / NeoForge / Fabric.
- **MC version** → **JDK**: roughly MC ≤ 1.20.4 → **JDK 17**; MC 1.20.5 / 1.21+ → **JDK 21**
  (always match the Java version that MC release requires).
- **Template variant to copy** = the *closest existing variant*, in priority order:
  1. Same loader, nearest MC version (best — minimal porting). E.g. new Fabric 1.21.4 → copy
     `mods/1.21.1/zstdnet-fabric`.
  2. If the loader is new for that MC line, the same MC version's other loader.

Existing variants (templates):

```
mods/1.18.2/zstdnet-forge        Forge 1.18.2      JDK 17   coremods
mods/1.19.2/zstdnet-forge        Forge 1.19.2      JDK 17   coremods
mods/1.19.3/zstdnet-fabric       Fabric 1.19.3     JDK 17   mixins   (pre-1.19.4 GUI; see §12)
mods/1.20.1/zstdnet-forge        Forge 1.20.1      JDK 17   coremods
mods/1.20.1/zstdnet-neoforge     NeoForge 1.20.1   JDK 17   coremods, BORROWS forge's integration layer (see §7b)
mods/1.20.1/zstdnet-fabric       Fabric 1.20.1     JDK 17   mixins
mods/1.20.4/zstdnet-fabric       Fabric 1.20.4     JDK 17   mixins   (1.20.2 配置阶段/登录重写；见 §16)
mods/1.21.1/zstdnet-neoforge     NeoForge 1.21.1   JDK 21   coremods, full own integration layer
mods/1.21.1/zstdnet-fabric       Fabric 1.21.1     JDK 21   mixins
mods/1.21.11/zstdnet-neoforge    NeoForge 1.21.11  JDK 21   coremods  (26.1-shaped API, still obfuscated; see §15)
mods/1.21.11/zstdnet-fabric      Fabric 1.21.11    JDK 21   mixins    (classic `fabric-loom` id + Loom 1.15.x; see §15)
mods/26.1/zstdnet-neoforge       NeoForge 26.1     JDK 25   coremods  (un-obfuscated; see §10)
mods/26.1/zstdnet-fabric         Fabric 26.1       JDK 25   mixins    (un-obfuscated; see §10)
mods/26.2/zstdnet-neoforge       NeoForge 26.2     JDK 25   coremods  (see §14)
mods/26.2/zstdnet-fabric         Fabric 26.2       JDK 25   mixins    (see §14)
mods/26.3/zstdnet-neoforge       NeoForge 26.3     JDK 25   mixins    (see §17)
mods/26.3/zstdnet-fabric         Fabric 26.3       JDK 25   mixins    (see §17)
```

---

## 1. Fetch the dependency versions (authoritative, scriptable)

Plug a `<mc>` version in. These are the values that go into `gradle.properties`.

| `gradle.properties` key | Loader | How to fetch the latest |
|---|---|---|
| `forge_version` | Forge | `curl -s https://maven.minecraftforge.net/net/minecraftforge/forge/maven-metadata.xml \| grep -oE "<version><mc>-[0-9.]+</version>" \| tail -1` → use the part **after** `<mc>-` |
| `neo_version` (1.21+) | NeoForge | `curl -s https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml \| grep -oE "<version>YY\.X\.[0-9]+</version>" \| tail -1` (NeoForge numbers by MC minor: 1.21.1→`21.1.x`, 1.21→`21.0.x`, 1.20.6→`20.6.x` …) |
| `neo_version` (1.20.1) | NeoForge | **legacy scheme** `1.20.1-47.1.x` under coords `net.neoforged:forge` — see `mods/1.20.1/zstdnet-neoforge/gradle.properties` |
| `loader_version` | Fabric | `curl -s https://meta.fabricmc.net/v2/versions/loader/<mc> \| head` → first `"version"` |
| `fabric_api_version` | Fabric | `curl -s 'https://api.modrinth.com/v2/project/fabric-api/version?loaders=%5B%22fabric%22%5D&game_versions=%5B%22<mc>%22%5D' \| grep -oE '"version_number":"[^"]+"' \| head -1` |
| (sanity) MC list | — | `https://launchermeta.mojang.com/mc/game/version_manifest_v2.json` |

---

## 2. Scaffold the directory

Copy the template, then **delete the build outputs/caches** if any were copied. Example (new
Fabric 1.21.4 from Fabric 1.21.1):

```bash
cp -r mods/1.21.1/zstdnet-fabric mods/1.21.4/zstdnet-fabric
```

A variant contains only these (everything else comes from `mods/common`):

```
<variant>/
  build.gradle              # wired to common (see §4)
  settings.gradle           # just rootProject.name
  gradle.properties         # MC + dependency versions (§3)
  src/main/java/cn/tohsaka/factory/zstdnet/
      Zstdnet.java                      # main entry — registers Platform (§6)
      ClientConfig.java                 # loader-specific config API
      client/ClientProxyPublisher.java
      network/LanCompressionSync.java
      server/ServerProxyBootstrap.java
      coremod/ConnectScreenHooks.java   # hook bodies (shared shape, loader-specific bits)
      coremod/LanCompressionHooks.java
      coremod/ServerRealIpHooks.java
      platform/<Loader>Platform.java    # the SPI impl (§6)
      # Fabric only:
      client/ZstdnetClient.java
      mixin/*.java
  src/main/resources/
      META-INF/mods.toml            (Forge)   |  neoforge.mods.toml (NeoForge)  |  fabric.mod.json (Fabric)
      META-INF/coremods.json + coremods/*.js   (Forge/NeoForge only)
      zstdnet.mixins.json                       (Fabric only)
      pack.mcmeta
      # NOTE: lang files and android/*.so natives are NOT here — they live in mods/common.
```

If you copied a variant that still had `src/main/resources/zstdnet/android/*.so` or
`assets/zstdnet/lang/*.json`, **delete them** — those are shared from `mods/common` and a
duplicate path can collide in `processResources`.

---

## 3. `gradle.properties` — set versions

```properties
minecraft_version=<mc>
# then the loader-specific dependency key(s) from §1:
forge_version=<...>            # Forge
# or
neo_version=<...>             # NeoForge
# or
loader_version=<...>          # Fabric
fabric_api_version=<...>      # Fabric
```

`mod_version` is the shared mod version — keep it in sync with the other variants.

---

## 4. `build.gradle` — wire to common + set JDK + dep coords

The single most important block (already present in every existing variant). Confirm it exists,
verbatim, near the top (after `group = mod_group_id`):

```groovy
// 共享核心源码：单一真源在 mods/common，被所有变体作为额外源根编译
sourceSets {
    main {
        java.srcDir '../../common/src/main/java'
        resources.srcDir '../../common/src/main/resources'
    }
    test {
        java.srcDir '../../common/src/test/java'
    }
}
```

> The `'../../common'` path is relative to the variant's project dir (`mods/<mc>/<variant>`), so
> it resolves to `mods/common`. If you nest the variant at a different depth, fix the `..` count.

Also update in `build.gradle`:
- **JDK toolchain**: `JavaLanguageVersion.of(17)` or `of(21)` to match the MC version.
- **Dependency coordinates** that reference the version keys (`minecraft`, `forge`/`neoforge`/
  `fabric-loader` + `fabric-api`). These usually already use `${...}` interpolation, so §3 covers them.
- The `archivesName`, `layout.buildDirectory`, and `runDir` paths use `${minecraft_version}` —
  no change needed.

---

## 5. `settings.gradle`

Only one line matters:

```groovy
rootProject.name = 'zstdnet-<loader>'
```

(plus the loader's `pluginManagement` repositories — keep what the template has.)

---

## 6. `Platform` implementation + registration

The core reaches the loader through `cn.tohsaka.factory.zstdnet.platform.Platform` (in
`mods/common`). Each variant ships an impl and registers it.

- **Reuse if identical**: Fabric variants can copy `platform/FabricPlatform.java` verbatim. Forge
  variants copy `ForgePlatform.java`. (They only use loader APIs, no MC-version-sensitive code.)
- **The 3 methods**:
  - `configDir()` — Fabric: `FabricLoader.getInstance().getConfigDir()`; Forge/NeoForge:
    `FMLPaths.GAMEDIR.get().resolve("config")`.
  - `isClient()` — Fabric: `getEnvironmentType() == EnvType.CLIENT`; Forge/NeoForge:
    `FMLEnvironment.dist == Dist.CLIENT`.
  - `adjustHandshakeHostSuffix(String)` — default returns input unchanged; **Forge** overrides to
    ensure the `\0FML2\0` marker (see `ForgePlatform`). NeoForge/Fabric use the default.
  - Forge vs NeoForge differ only by package: `net.minecraftforge.*` vs `net.neoforged.*`.
- **Register it** as the *first line* of the variant's `Zstdnet` main entry:
  ```java
  Platforms.set(new <Loader>Platform());
  ```
  (Forge/NeoForge: in the mod constructor. Fabric: top of `onInitialize()`.)
  If you skip this, the core falls back to `DefaultPlatform` (relative `config` dir, server
  environment) — fine for unit tests, **wrong for a real client**, so don't skip it.

---

## 7. Per-MC-version porting — the only place real work happens

The core compiles unchanged across MC versions (official Mojang mappings keep `net.minecraft.*`
names stable for the APIs it uses). What **does** change between MC versions is the patch
injection layer, because it targets specific vanilla classes/methods:

### 7a. Fabric — mixins
- `src/main/java/.../mixin/*.java`: `@Mixin` targets and `@Inject`/`@Redirect` `method = "..."`
  descriptors must match the **new MC version's** vanilla signatures (use the official-mapped
  names). Compare the nearest existing Fabric variant's mixins and fix any that drifted.
- `src/main/resources/zstdnet.mixins.json`: ensure every listed mixin class exists; set
  `"compatibilityLevel"` and `"minVersion"` appropriately.

### 7b. Forge / NeoForge — coremods
- `src/main/resources/coremods/*.js`: the ASM transformers match methods by name/descriptor.
  If a targeted vanilla method's name/signature changed in the new MC version, update the matcher.
- `META-INF/coremods.json`: maps coremod id → JS file; keep in sync.
- **NeoForge 1.20.1 special case**: it shares Forge's `net.minecraftforge.*` namespace, so
  `mods/1.20.1/zstdnet-neoforge` carries **no Java of its own** — its `build.gradle` borrows
  forge's integration layer *and* common:
  ```groovy
  sourceSets {
      main { java.srcDir '../zstdnet-forge/src/main/java'; java.srcDir '../../common/src/main/java'
             resources.srcDir '../../common/src/main/resources' }
      test { java.srcDir '../zstdnet-forge/src/test/java';  java.srcDir '../../common/src/test/java' }
  }
  ```
  NeoForge **1.21+** is a clean fork (`net.neoforged.*`) and has its own full integration layer.

### 7c. Mod metadata (version-sensitive fields)
- **Fabric** `fabric.mod.json`: `"depends"` → `"minecraft": "~<mc>"`, `"java": ">=17|21"`,
  `"fabricloader": ">=${loader_version}"`.
- **Forge** `META-INF/mods.toml` / **NeoForge** `META-INF/neoforge.mods.toml`: the
  `[[dependencies]]` `versionRange` for `minecraft` (e.g. `[1.21.1,1.22)`) and `neoforge`/`forge`,
  plus `javaVersion="[17,)"`/`[21,)"`.

---

## 8. Build & verify

Builds use the external Gradle at `../zstdnet-build/tools/gradle-8.8` and write outputs there.
**On this machine the JDKs are not at the paths `build-*.ps1` hardcode** — see
`CLAUDE.md` / the build-toolchain note. Invoke gradle directly with the right `JAVA_HOME`:

```powershell
# pick JAVA_HOME for the MC version:
#   JDK 17  -> D:\JDK   (whatever JDK17 you have)
#   JDK 21  -> D:\dev\MCmod\zstdnet-build\tools\jdk-21.0.11+10  (or any JDK21)
$env:JAVA_HOME = '<jdk path>'
$env:Path = "$env:JAVA_HOME\bin;" + $env:Path
$env:GRADLE_USER_HOME = 'D:\dev\MCmod\zstdnet-build\cache\gradle-user'
$gradle = 'D:\dev\MCmod\zstdnet-build\tools\gradle-8.8\bin\gradle.bat'
Push-Location mods\<mc>\zstdnet-<loader>
& $gradle --project-cache-dir "D:\dev\MCmod\zstdnet-build\cache\project-cache\zstdnet-<loader>-<mc>" --console=plain build
Pop-Location
```

`build` runs `compileJava` + `compileTestJava` + `test` + the jar/jarJar (Forge/NeoForge) or
`remapJar` (Fabric). A green `BUILD SUCCESSFUL` means the variant compiles, the shared `mods/common`
core + your `Platform` impl link correctly, the shared tests pass, and the final jar (with bundled
`zstd-jni`) is produced under `../zstdnet-build/mods/<mc>/zstdnet-<loader>/libs/`.

**Sanity checks if it fails:**
- `cannot find symbol` for a core class → the `sourceSets` common `srcDir` is missing/mis-pathed (§4).
- `Platform not initialized` / NPE in config path → you forgot `Platforms.set(...)` (§6).
- duplicate-resource / duplicate-class → a copied variant still has its own `zstdnet/android/*.so`,
  `lang/*.json`, or a core `.java` that should only be in `mods/common` (§2).
- mixin/coremod apply failure → vanilla target signature changed for this MC version (§7).

---

## 9. Wire it into the helper scripts (optional)

If you want one-command builds, mirror the new variant in:
- `build-forge.ps1` / `build-neoforge.ps1` (or add a `build-fabric.ps1`),
- `scripts/run-regression.ps1` (it builds "all variants").

---

## Appendix — shared vs per-variant (quick reference)

**Shared, in `mods/common` (never duplicate):** `core/**`, `proxy/LocalZstdNet`,
`proxy/AndroidZstdNativeLoader`, `server/ServerProxyRuntime`, `server/ServerProxyConfigFile`,
`server/DedicatedServerAutoPort`, `ZstdServerList`, `platform/{Platform,Platforms,DefaultPlatform}`,
`assets/zstdnet/lang/*`, `zstdnet/android/**`, the unit tests.

**Per-variant (the thin layer you actually write):** `Zstdnet`, `ClientConfig`,
`client/ClientProxyPublisher`, `network/LanCompressionSync`, `server/ServerProxyBootstrap`,
`coremod/*Hooks`, `platform/<Loader>Platform`, (Fabric) `client/ZstdnetClient` + `mixin/*`, the
mod metadata + mixins.json/coremods.json + JS coremods, `build.gradle` / `settings.gradle` /
`gradle.properties`.

---

## 10. Minecraft 26.1+ (the un-obfuscated era) — what's different

26.1 (the first 2026 "year.drop.hotfix" drop, successor to 1.21.x) is **Minecraft's first
un-obfuscated release** and needs a different toolchain. The `mods/26.1/*` variants are the
reference. One 26.1 variant covers the whole `26.1.x` line (26.1.1 / 26.1.2).

**Toolchain (new):**
- **JDK 25** required (was 17/21). On this machine: `C:\Users\78569\.jdks\liberica-25.0.3`.
- **Gradle 9.x** required (NeoForge ≥9.1, Fabric Loom 1.16 → 9.4.1). A `gradle-9.4.1` dist lives at
  `../zstdnet-build/tools/gradle-9.4.1`. `build-neoforge.ps1` / `build-fabric.ps1` pick gradle+JDK
  per `-MinecraftVersion`; `scripts/run-regression.ps1` sets a per-target `gradleBat`.
- **Gradle 9 quirk:** add `testRuntimeOnly 'org.junit.platform:junit-platform-launcher'` or `:test`
  fails with "Failed to load JUnit Platform" (Gradle 9 no longer adds the launcher automatically).

**Pinned versions (26.1.2):** `neo_version=26.1.2.76`, ModDevGradle `2.0.141`; Fabric
`loader_version=0.19.2`, `fabric_api_version=0.151.0+26.1.2`, `loom_version=1.16.3`; zstd-jni `1.5.7-7`.

**NeoForge build.gradle:** toolchain 25; `neoforge.mods.toml` → `javaVersion="[25,)"`, minecraft
`versionRange="[26.1,26.2)"`. zstd-jni is bundled+relocated via `com.gradleup.shadow` (Gradle-9
compatible **9.x**, not the 8.3.x used on Gradle 8 variants), **not** `jarJar` — `shadowJar` flattens
it into the mod jar, relocates `com.github.luben.zstd` → `cn.tohsaka.factory.zstdnet.shaded.…`, and
`exclude 'module-info.class'` drops the nested module so it can't collide with a host zstd-jni (Mohist).
ModDevGradle **removed `additionalRuntimeClasspath`** — keep `implementation 'com.github.luben:zstd-jni:1.5.7-7'`
(it's on the moddev dev-run/test classpath with the original package) plus a `shadowBundle` config holding
the same coordinate as the only thing shadow merges.

**Fabric build.gradle (un-obfuscated Loom):** apply via `plugins { id 'net.fabricmc.fabric-loom'
version "${loom_version}" }` (resolved from the fabric maven in `settings.gradle` pluginManagement).
**No `mappings` line** (names are official already); use `implementation` (not `modImplementation`);
no `remapJar`. `zstdnet.mixins.json` → `compatibilityLevel "JAVA_25"`; `fabric.mod.json` →
`"java": ">=25"`, `"minecraft": ">=26.1 <26.2"`.

**Vanilla API rename cheat-sheet (1.21.1 → 26.1)** — affects the per-variant layer only
(`mods/common` is API-light and unchanged). Always confirm with `javap` against the real jar
(`.../caches/fabric-loom/minecraftMaven/.../minecraft-merged-deobf-26.1.2.jar`):
- `net.minecraft.resources.ResourceLocation` → `…resources.Identifier` (`fromNamespaceAndPath` same)
- `GuiGraphics` → `GuiGraphicsExtractor`; `drawString`→`text`, `drawCenteredString`→`centeredText`;
  `blit` now needs a `RenderPipeline`; `Screen.render(...)` → `extractRenderState(GuiGraphicsExtractor,…)`
- `ClickEvent`/`HoverEvent` are interfaces → `new ClickEvent.CopyToClipboard(String)`,
  `new HoverEvent.ShowText(Component)`, etc.
- `Player.hasPermissions(int)` → `permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)` (lvl 2)
- `Button.onPress()` → `onPress(InputWithModifiers)` (synthesize `new KeyEvent(KEY_RETURN,0,0)`)
- screen input: `keyPressed(int,int,int)`→`keyPressed(KeyEvent)`, `mouseClicked(double,double,int)`→
  `mouseClicked(MouseButtonEvent, boolean)`; `CommonInputs` removed (use `InputWithModifiers.isSelection()`)
- `NetworkServerEntry.getServerData()` removed → protected `serverData` field (Fabric `@Accessor`
  mixin; NeoForge reflection)
- `GameProfile.getName()` → `name()` (authlib bumped to a record)

**Fabric API moves (26.1):** `ClientCommandManager` → `ClientCommands` (static `literal`/`argument`);
`HudRenderCallback` **removed** → `HudElementRegistry.addLast(Identifier, (gui, deltaTracker) -> …)`;
`PayloadTypeRegistry.playS2C()/playC2S()` → `clientboundPlay()/serverboundPlay()`.

**NeoForge networking (26.1):** `PacketDistributor.sendToServer(...)` (in-handler) → `context.reply(...)`.

---

## 11. Minecraft 1.18.2 (pre-1.19) — back-port deltas

Going **older** than 1.19.2 (e.g. the Forge 1.18.2 variant) crosses two 1.19 API breaks plus a
handful of pre-1.19 renames. Toolchain is unchanged from 1.19.2 (**JDK 17, Gradle 8.8, ForgeGradle
`[6.0.24,6.2)`** — confirmed: FG6 sets up 1.18.2 fine). `gradle.properties` → `forge_version=40.3.x`,
`mods.toml` → `loaderVersion="[40,)"` + minecraft `versionRange="[1.18.2,1.19)"`, `pack.mcmeta`
→ `"pack_format": 8`. The shared `mods/common` core compiles unchanged.

**Text / chat API (1.19 introduced the `Component` factories):**
- `Component.translatable(k, …)` → `new TranslatableComponent(k, …)`; `Component.literal(s)` →
  `new TextComponent(s)` (`net.minecraft.network.chat.{TranslatableComponent,TextComponent}`).
- `entity.sendSystemMessage(Component)` → `entity.sendMessage(Component, net.minecraft.Util.NIL_UUID)`.
- *Unchanged*: `ClickEvent`/`HoverEvent` are still concrete classes (became interfaces only in 26.1);
  `Connection.setupCompression(int, boolean)` already takes the 2-arg form in 1.18.2.

**Forge event renames (the 1.19 `ScreenEvent` re-nest + a few others):**
- `ScreenEvent.Init.Post` → `ScreenEvent.InitScreenEvent.Post` (`getListenersList()/addListener()/
  removeListener()` unchanged); `ScreenEvent.Render.Pre/Post` → `ScreenEvent.DrawScreenEvent.Pre/Post`
  (accessor is `getPoseStack()`); `ScreenEvent.KeyPressed.Pre` → `ScreenEvent.KeyboardKeyPressedEvent.Pre`;
  `ScreenEvent.MouseButtonPressed.Pre` → `ScreenEvent.MouseClickedEvent.Pre`.
- `ScreenEvent.Opening` → **top-level** `net.minecraftforge.client.event.ScreenOpenEvent` (only
  `getScreen()` = the screen being opened; no `getCurrentScreen()` — read the outgoing screen from the
  public field `Minecraft.getInstance().screen`, still valid at event time).
- `ScreenEvent.Closing` **does not exist** in 1.18.2 → drop the handler; screen-keyed `WeakHashMap`
  state self-clears on GC.
- `RenderGuiEvent.Post` → `RenderGameOverlayEvent.Post`; its PoseStack accessor is `getMatrixStack()`
  (the `getPoseStack()` rename landed in 1.19's `RenderGuiEvent`).
- `ClientPlayerNetworkEvent.LoggingIn/LoggingOut` → `LoggedInEvent/LoggedOutEvent`.
- *Unchanged*: `RegisterClientCommandsEvent`, `PlayerEvent.PlayerLoggedInEvent` (`getEntity()` works),
  `TickEvent.ServerTickEvent`, `ServerStartedEvent`/`ServerStoppingEvent`.

**Forge networking (`SimpleChannel.MessageBuilder`):** `.consumerMainThread(X::handle)` →
`.consumer(X::handle)` (1.18.2 has no `consumerMainThread`; the handlers already `enqueueWork(...)`
+ `setPacketHandled(true)` themselves, so the raw `.consumer` is a drop-in).

**Client server-list (`ServerList`):** no by-IP `get(String)` and no 2-arg `add(ServerData, boolean)`
in 1.18.2 → dedup by iterating `for (i<size()) get(int)` comparing `.ip`, and `add(ServerData)` 1-arg.

**Coremods:** no change. SRG ids (`m_6328_`/`m_7038_`/`m_139777_`/`m_130136_`) are stable across
1.18.2↔1.19.2↔1.20.1; `ConnectScreen.startConnecting` is the 4-arg form (the `isQuickPlay` boolean is
1.20+), matching the 1.19.2 descriptor. (`new ResourceLocation(String, String)` is merely deprecated
in 1.18.2 — a warning, not an error.)

---

## 12. Minecraft 1.19.3 (Fabric) — back-port deltas

Reference variant: `mods/1.19.3/zstdnet-fabric` (template = `mods/1.20.1/zstdnet-fabric`). 1.19.3 sits
**between two GUI-API generations** and differs subtly from *both* neighbors — don't blindly copy from
either:
- **vs 1.19.2:** 1.19.3 (22w42a) made `AbstractWidget.x/y` **private** and added
  `getX()/getY()/setX()/setY()`. So 1.19.2's public `.x`/`.y` field access does **not** compile on 1.19.3 —
  use the getters (same as 1.20.1). (The 1.19.2 *Forge* variant still uses the public fields; that's the trap.)
- **vs 1.20.1:** 1.19.3 still renders with **`PoseStack`** (not `GuiGraphics`, which is 1.20) and has **no**
  `Tooltip` / `EditBox.setHint` / `CommonInputs` (all part of the 1.19.4 widget rework).

Toolchain is the same as the other JDK-17 Fabric variants (**JDK 17, Gradle 8.8, Loom 1.7.4**).
`gradle.properties` → `loader_version=0.16.10`, `fabric_api_version=0.76.1+1.19.3`; `pack.mcmeta` →
`"pack_format": 12`; `fabric.mod.json` keeps `"java": ">=17"` + `minecraft "~1.19.3"`; `zstdnet.mixins.json`
stays `compatibilityLevel "JAVA_17"`. The whole `mods/common` core compiles unchanged.

**Only 3 files needed edits vs the 1.20.1 Fabric template; everything else copies verbatim:**
- **Rendering → `PoseStack`** (`client/ClientProxyPublisher`, `mixin/ShareToLanScreenMixin`):
  `GuiGraphics gui` → `PoseStack gui`; `gui.fill(...)` → `GuiComponent.fill(gui, ...)`;
  `gui.drawString(font, …)` → `font.drawShadow(gui, …)`. The `HudRenderCallback` callback and the
  `Screen.render` mixin take `PoseStack` (`render(Lcom/mojang/blaze3d/vertex/PoseStack;IIF)V`).
- **No widget Tooltip/hint/CommonInputs** (those are 1.19.4): drop `EditBox.setHint` /
  `setTooltip(Tooltip.create(...))` / `setFocused`; replace `CommonInputs.selected(keyCode)` with
  `keyCode == 257 || keyCode == 335`. **Keep** `getX()/getY()/getWidth()/getHeight()` (all present in 1.19.3).
- **`ConnectScreen.startConnecting` is 4-arg** (no `quickPlay` — that's 1.20+): drop the trailing arg at
  both call sites in `ClientProxyPublisher` and in `ConnectScreenMixin`'s `@ModifyVariable method=`
  descriptor + handler signature.
- **`ServerGamePacketListenerImpl` has no `getRemoteAddress()`** in 1.19.3 (`server/ServerProxyBootstrap`):
  read it off the underlying `Connection` via the existing accessor —
  `((ServerGamePacketListenerImplAccessor) player.connection).zstdnet$getConnection().getRemoteAddress()`.

*Unchanged / verbatim:* all server/network/auth/coremod-hook files; the accessors (`gameProfile` +
`connection` fields exist); `ConnectionMixin`, `ClientIntentionPacketMixin`, `DedicatedServerMixin`
(`initServer` STORE), `MinecraftServerMixin` (`getCompressionThreshold`),
`ServerHandshakePacketListenerImplMixin` (`handleIntention`), `PlayerTabOverlayMixin` (`render` redirect —
the `isEncrypted` TAB-head gate exists since 1.19.1). `HttpUtil.isPortAvailable` **is** available in 1.19.3
(it was added in 1.19.3; only the older 1.19.2 Forge variant has to work around its absence). The two
`@Mixin target … ContainerEventHandler/Screen … not found in environment type SERVER` WARNs on a dedicated
server are expected (client-only mixins listed in the common section) and harmless. Build (10-variant) green
+ shared unit tests pass; dedicated-server runtime startup verified (auto-takeover + threshold override apply).

## 13. Minecraft 1.16.5 (Forge) — the most expensive variant (Java-8 wall + cross-1.17 rename)

Reference variant: `mods/1.16.5/zstdnet-forge` (template = `mods/1.18.2/zstdnet-forge`). This is **not** a
3–5-file back-port like §11/§12 — it's the costliest variant in the repo, because **three walls stack**.
Build it with `build-forge-1.16.5.ps1` (its own script — the toolchain is fundamentally different).

**Wall 1 — Java 8 (decisive).** 1.16.5 runs Java 8 (class 52). The shared `mods/common` core therefore
**must be Java-8 source** (records → final classes, text blocks → concat, `var`/arrow-switch/instanceof-patterns
desugared, `String.isBlank`→`trim().isEmpty()`, `HttpClient`→`HttpURLConnection`, `List/Map/Set.of`→
`Arrays`/`Collections`, `Files.read/writeString`/`readAllBytes`/`String.repeat`/`BAOS.writeBytes`/`HexFormat`
all removed). That down-level is a **one-time, single-source** change: Java-8 source still compiles on
JDK 17/21/25, so the other ten variants are unaffected — **do not fork a Java-8 copy of common.** ★ Lesson:
keyword-grep misses Java 9+ usages; the only reliable gate is **compiling with a real JDK 8 `javac`**.

**Wall 2 — a second, older toolchain.** ForgeGradle **5.1.+** (legacy `buildscript{}` + `apply plugin`),
**Gradle 7.6.4**, **JDK 8 for the whole build** (FG5's ForgeFlower decompiler runs on the host JVM and crashes
on JDK 16+, so `toolchain.of(8)` can't save you — the daemon itself must be JDK 8). Put a `gradle-7.6.4`
dist at `zstdnet-build/tools/`. Two more 1.16.5-isms: **no `jarJar`** (FML added it in 1.18.2/Forge40), so
zstd-jni is bundled as an **embedded resource jar** (`embeddedZstd` config → `stageEmbeddedZstd` Copy task →
`cn/tohsaka/factory/zstdnet/embedded/zstd-jni.jar`) loaded at runtime through the `ZstdCodecs` reflective
façade (same isolation pattern as the Mohist fix — never relocate; relocation breaks JNI binding); and the
**`reobf { jar {} }`** step (FG5 reobfuscates the published jar back to SRG runtime names).

**Wall 3 — MCP-snapshot mappings ⇒ every class name differs.** Forge only adopted Mojang **class** names in
1.17; 1.16.5's `official` channel gives method/field names but **no class names**. So this variant uses
`mappings channel: 'snapshot', version: '20210309-1.16.5'` (MCP). Consequence: unlike every other variant
(which share official `net.minecraft.*` names and thus share `mods/common` verbatim), **1.16.5's thin layer
uses MCP class names**, and SRG ids are `func_*`/`field_*` (not `m_*`/`f_*`). The core map (1.18.2 → 1.16.5):
`Component`→`util.text.ITextComponent`, `TextComponent`→`StringTextComponent`, `TranslatableComponent`→
`TranslationTextComponent`, `ChatFormatting`→`util.text.TextFormatting`, `ClickEvent/HoverEvent`→
`util.text.event.*`, `Connection`→`network.NetworkManager`, `FriendlyByteBuf`→`network.PacketBuffer`
(`readUtf`/`writeUtf`→`readString`/`writeString`), `ResourceLocation`→`util.ResourceLocation`,
`ServerPlayer`→`entity.player.ServerPlayerEntity`, `player.connection`(`ServerGamePacketListenerImpl`)→
`network.play.ServerPlayNetHandler` (its `.connection` field → `.netManager`), `ClientIntentionPacket`→
`network.handshake.client.CHandshakePacket` (host in private field **`ip`**, read in `readPacketData`),
`ServerHandshakePacketListenerImpl`→`network.handshake.ServerHandshakeNetHandler` (field `networkManager`,
method `processHandshake`), `ConnectScreen`→`gui.screen.ConnectingScreen`, `EditBox`→`widget.TextFieldWidget`
(`getText`/`setText`/`setMaxStringLength`), `AbstractWidget`→`widget.Widget` (public `x`/`y` fields),
`GuiComponent`→`gui.AbstractGui`, `PlayerTabOverlay`→`gui.overlay.PlayerTabOverlayGui`. Methods: `getPort`→
`getServerPort`, `isPublished`→`getPublic`, `getMotd`→`getMOTD`, `usesAuthentication`/`setUsesAuthentication`→
`isServerInOnlineMode`/`setOnlineMode`, `isSingleplayer`→`isSinglePlayer`, `setupCompression(int,bool)`→
`setCompressionThreshold(int)`, `disconnect(Component)` on a raw NetworkManager → `closeChannel(ITextComponent)`,
`Util.NIL_UUID`→`util.Util.DUMMY_UUID`, `withStyle`→`modifyStyle`, rendering uses `blaze3d.matrix.MatrixStack`
(not PoseStack). Forge networking is under `net.minecraftforge.fml.network.*`; lifecycle events are
`fml.event.server.FMLServerStartedEvent/FMLServerStoppingEvent` + `fml.server.ServerLifecycleHooks`; GUI events
are `client.event.GuiScreenEvent.*`/`GuiOpenEvent`/`RenderGameOverlayEvent`/`ClientPlayerNetworkEvent`.

**Two structural deltas beyond pure renames:**
- **`server/DedicatedServerAutoPort` (common) is `exclude`d** (`sourceSets.main.java.exclude
  '**/server/DedicatedServerAutoPort.java'`, same as the Bukkit plugin) because it uses 1.17+ dedicated-server
  signatures (`DedicatedServerProperties` single-arg ctor; `serverPort`/`serverIp` fields). Its logic is rewritten
  in the thin layer as **`server/DedicatedAutoPortHooks`** (kept in the `server` package so it can reach the
  package-private `DedicatedAutoPortState`/`AutoPortPlan`). 1.16.5's `ServerProperties` ctor is 2-arg
  (`Properties, DynamicRegistries`) — reconstructing is painful — but it exposes `server-port`/`online-mode`/
  `network-compression-threshold` as **`public final` instance fields**, so the hook **mutates those final fields
  in place via reflection** (`setAccessible(true)+set` is legal on JDK 8 for non-static final instance fields) and
  updates the backing `Properties` map, returning the same instance. `ServerProxyBootstrap` then calls
  `DedicatedAutoPortState.activePlan()/.clear()` directly (not `DedicatedServerAutoPort.*`).
- **Connection-intercept coremod retargeted.** 1.16.5 has no static `ConnectScreen.startConnecting`; both
  `ConnectingScreen` constructors funnel into the private instance method **`connect(String ip, int port)`**
  (verified: the `(Screen,Minecraft,ServerData)` ctor parses `serverData.serverIP`→`ServerAddress`→`getIP()`→
  `connect`). The coremod injects at the head of `connect`, calls `ConnectScreenHooks.interceptConnect(String,int)`
  →`ServerAddress`, then writes host/port back to locals 1/2 via the helper methods `ConnectScreenHooks.hostOf`/
  `portOf` (so the coremod never has to emit a vanilla `getIP()/getPort()` whose SRG name is runtime-only —
  those calls live in compiled, reobf'd Java instead). The dedicated-auto-port coremod (folded into
  `zstdnet_lan_compression_threshold.js`) matches the `getProperties()` call inside `DedicatedServer.init()`
  (`func_71197_b ()Z`) by **return descriptor** `()Lnet/minecraft/server/dedicated/ServerProperties;` + following
  `ASTORE`, then injects `ALOAD0; SWAP; INVOKESTATIC DedicatedAutoPortHooks.prepareDedicatedServerProperties`.
  `getNetworkCompressionThreshold` is `func_175577_aI ()I`; the real-IP and tab-head coremods are the §11 ones with
  `Connection`→`NetworkManager`, `ClientIntentionPacket`→`CHandshakePacket`, `PacketBuffer.readString` = `func_150789_c`.

**Round-1 scope cuts (intentional):** premium verification is **off** (`ForgePlatform.supportsPremiumVerification()`
returns `false`; the two `PremiumAuth*Hooks` + `zstdnet_premium_auth.js` are deleted) — the `auth/*` common classes
still ship but stay dormant. 1.16.5 has **no `RegisterClientCommandsEvent`**, so `/zstdhud` + `/zstdport` register
via `RegisterCommandsEvent` (`net.minecraft.command.Commands`) — i.e. only on the integrated/LAN-host command
dispatcher, not when connected to a remote dedicated server (a known limitation; the HUD itself still renders via
`RenderGameOverlayEvent`).

**Status:** `build` green on JDK 8 (Gradle 7.6.4 + FG5) — `compileJava` + shared unit tests + `reobfJar` + dist jar
(`zstdnet-1.16.5-forge-<ver>.jar`, embedded zstd-jni, 4 coremods, reobf-to-SRG confirmed). No-regression: Forge
1.20.1 still builds green on JDK 17 (common's Java-8 down-level compiles unchanged there). Runtime not yet smoke-tested.

## 14. Minecraft 26.2 (NeoForge + Fabric) — 26.1 → 26.2 deltas (client-GUI rework)

Reference variants: `mods/26.2/zstdnet-neoforge` + `mods/26.2/zstdnet-fabric` (templates = the matching `mods/26.1/*`).
26.2 ("Chaos Cubed", 2026's second game drop) is content-focused but shipped a **client-GUI rework** that breaks the
thin per-variant layer. The **toolchain is identical to 26.1** (JDK 25, Gradle 9.4.1, Loom `1.16.3`, ModDevGradle
`2.0.141`) and `mods/common` compiles unchanged — only the loader-integration layer needed edits.

**Pinned versions (26.2):** `minecraft_version=26.2`; NeoForge `neo_version=26.2.0.15-beta` (the whole 26.2.x
NeoForge line is still **beta** — `<release>` on the maven metadata is still `26.1.2.x`; ModDevGradle resolves the
beta fine). **2026-12 update:** NeoForge 26.2 went stable at `26.2.0.57`; the variant now builds against `26.2.0.95`
and declares `neo_min_version=26.2.0.57` in `neoforge.mods.toml` (betas may still break), which also required
ModDevGradle **2.0.147** (2.0.141's NeoFormRuntime fails `recompile` on the stable NeoForm — same `HolderSet$1.contents()`
error as §17); Fabric `loader_version=0.19.3`, `fabric_api_version=0.154.2+26.2`, `loom_version=1.16.3` (1.16.3 handles
26.2 — Loom is version-independent in the un-obfuscated era). zstd-jni `1.5.7-7` unchanged. Metadata ranges:
`neoforge.mods.toml` minecraft `versionRange="[26.2,26.3)"`; `fabric.mod.json` `"minecraft": ">=26.2 <26.3"`;
`javaVersion`/`java` stay `25`; mixin `compatibilityLevel "JAVA_25"`. `pack.mcmeta` `pack_format` unchanged from 26.1.

**Vanilla API cheat-sheet (26.1 → 26.2)** — confirm with `javap` against the merged jar
(`.../caches/fabric-loom/minecraftMaven/.../minecraft-merged-deobf-26.2.jar`). All four affect the thin layer only:

| 26.1 | 26.2 | notes |
|---|---|---|
| `minecraft.screen` (field) | `minecraft.gui.screen()` | current screen moved off `Minecraft` onto `Minecraft.gui` (`net.minecraft.client.gui.Gui`); `Gui.screen()` reads it, `Minecraft.setScreenAndShow` / `Gui.setScreen` write it |
| `minecraft.options.hideGui` (field) | `minecraft.gui.hud.isHidden()` | F1 hide-HUD state moved to `Gui.hud` (`net.minecraft.client.gui.Hud`), `public boolean isHidden()` |
| `Connection.isEncrypted()` | *(removed)* — TAB-head gate is now `minecraft.getConnection().onlineMode()` (`ClientPacketListener#onlineMode`) | `PlayerTabOverlay#extractRenderState`'s "connection secure" gate was rewritten from `isEncrypted()` to `onlineMode()`. Retarget the redirect/coremod to `ClientPacketListener.onlineMode()Z`; the handler ORs in `LocalZstdNet.isLocalProxyEndpoint(listener.getConnection().getRemoteAddress())`. (`Connection` has no `isEncrypted`/`encrypted` flag anymore — `setEncryptionKey` just inserts Netty `CipherDecoder`/`CipherEncoder` handlers — so don't try to reconstruct `isEncrypted`.) |
| `net.minecraft.client.gui.screens.ShareToLanScreen` | `net.minecraft.client.gui.screens.MultiplayerOptionsScreen` | the "Open to LAN" screen was **renamed** (not deleted-as-feature): same `Screen` subclass, still has `EditBox portEdit`, the `lanServer.start` button + `lanServer.port` field, and calls `IntegratedServer.publishServer`. **Drift:** it overrides `extractBackground(GuiGraphicsExtractor,int,int,float)`, **not** `extractRenderState(...)` (that stays inherited from `Screen`), so a mixin's render `@Inject` must target `extractBackground` — `init()` (widget add) is unchanged. |

**Files edited (per variant; everything else copies verbatim from 26.1):**
- **Fabric:** `client/ClientProxyPublisher` (type `ShareToLanScreen`→`MultiplayerOptionsScreen` throughout, `minecraft.screen`→`minecraft.gui.screen()`, `options.hideGui`→`gui.hud.isHidden()`); `mixin/ShareToLanScreenMixin` (`@Mixin(MultiplayerOptionsScreen.class)`, render injects `extractRenderState`→`extractBackground`, casts); `mixin/ContainerEventHandlerMixin` + `mixin/ScreenMixin` (`instanceof` type swap); `mixin/PlayerTabOverlayMixin` (`@Redirect` retarget `Connection.isEncrypted()`→`ClientPacketListener.onlineMode()`). The mixin **class/file name `ShareToLanScreenMixin` is kept** (internal label) so `zstdnet.mixins.json` needs no change.
- **NeoForge:** `client/ClientProxyPublisher` (import + `instanceof MultiplayerOptionsScreen` + classname fallback `"multiplayeroptions"`, `options.hideGui`→`gui.hud.isHidden()`); `coremod/TabPlayerHeadHooks` (param `Connection`→`ClientPacketListener`, `onlineMode()`); `coremods/zstdnet_tab_player_head.js` (match owner `net/minecraft/client/multiplayer/ClientPacketListener` + name `onlineMode` + desc `()Z`; replacement hook descriptor `(L…/ClientPacketListener;)Z`). The other coremods (connect-intercept, lan-threshold, real-ip, premium-auth) were left as-is (their targets are core networking, not the reworked GUI).

**Status:** `build` green for both variants on JDK 25 (Gradle 9.4.1) — `compileJava` + shared unit tests + dist jars
(`zstdnet-26.2-fabric-<ver>.jar`, `zstdnet-26.2-neoforge-<ver>.jar`). No-regression: `mods/common` untouched, existing
variants unaffected (build scripts only gained additive `26.2` cases). **Runtime not yet smoke-tested** — in particular
the `MultiplayerOptionsScreen` mixin/coremod application and the LAN-port-field injection should be verified in-game
(the `lanServer.start`/`lanServer.port` text-matching degrades gracefully to "no field injected" if the layout drifted;
`/zstdport` remains the fallback for setting the port).

## 15. Minecraft 1.21.11 (NeoForge + Fabric) — 26.1-shaped API on a still-obfuscated game

Reference variants: `mods/1.21.11/zstdnet-neoforge` + `mods/1.21.11/zstdnet-fabric`. **Template = the matching
`mods/26.1/*` variant, not `mods/1.21.1/*`** — this is the counter-intuitive part and the single most
important decision for this variant.

**Why 26.1 is the right template.** 1.21.11 (2025-12-09, protocol 774, `java_version` 21) already carries the
whole 1.21.9 client rework *and* most of the "un-obfuscation era" renames that §10 lists as 26.1 deltas:
`ResourceLocation` → **`Identifier`**, `keyPressed(int,int,int)` → **`keyPressed(KeyEvent)`**,
`mouseClicked(DDI)` → **`mouseClicked(MouseButtonEvent, boolean)`**, `Player.hasPermissions(int)` →
**`permissions().hasPermission(Permissions.…)`**, `NetworkServerEntry.getServerData()` → protected
**`serverData`** field (needs the `NetworkServerEntryAccessor` mixin), and on the Fabric API side
`HudRenderCallback` → **`HudElementRegistry.addLast(Identifier, …)`**. Copying from 1.21.1 would mean
re-deriving all of that; copying from 26.1 leaves **six** reversions (below).

**But the game is still obfuscated**, and it is still **Java 21** (26.1 is Java 25). So the toolchain is a
hybrid: JDK 21 + mappings, with a Loom new enough to set 1.21.11 up.

**Pinned versions:** `minecraft_version=1.21.11`; NeoForge `neo_version=21.11.44` (a real release, not beta),
ModDevGradle `2.0.141`, **Gradle 8.8**; Fabric `loader_version=0.19.3`, `fabric_api_version=0.141.5+1.21.11`,
`loom_version=1.15.5`, **Gradle 9.4.1** (Loom 1.15.x needs it). zstd-jni `1.5.7-7` unchanged. Metadata:
`neoforge.mods.toml` minecraft `versionRange="[1.21.11,1.22)"` + `javaVersion="[21,)"`; `fabric.mod.json`
`"minecraft": ">=1.21.11 <1.22"` + `"java": ">=21"`; mixin `compatibilityLevel "JAVA_21"`.

**★ Fabric Loom trap — the classic vs no-remap plugin id.** Loom ≥1.15 publishes *two* plugin ids:

| plugin id | impl class | use |
|---|---|---|
| `net.fabricmc.fabric-loom` | `LoomNoRemapGradlePlugin` | **26.x only** — forces `disableObfuscation=true` |
| `fabric-loom` | `LoomGradlePlugin` | the classic remapping plugin — **what 1.21.11 needs** |

The 26.1 template uses the first one, so a copied 1.21.11 project fails at configuration with
`Cannot use Mojang mappings in a non-obfuscated environment` — and if you "fix" that by dropping
`mappings`, Loom happily produces a *non*-deobfuscated "deobf" jar and then dies on
`Expected official namespace for access widener entry, found: intermediary in mod: fabric-biome-api-v1`.
The fix is `plugins { id 'fabric-loom' version "${loom_version}" }` plus the classic dependency block
(`mappings loom.officialMojangMappings()`, `modImplementation` for loader + fabric-api). Loom 1.15.5 then
remaps the mixin annotations **in place** to intermediary (`method_25394`, `field_45013`, …) — the built jar
carries **no refmap file**, and that is correct, not a bug. Verify with
`javap -v -p cn/tohsaka/factory/zstdnet/mixin/*.class | grep method=` on the dist jar: every `method=`/
`@Accessor` value must be an intermediary name; anything left as a plain vanilla name means that target
did not resolve.

**The six reversions from the 26.1 template** (everything else copies verbatim, both loaders):

| 26.1 | 1.21.11 | where |
|---|---|---|
| `GuiGraphicsExtractor` | `GuiGraphics` | `client/ClientProxyPublisher` (both loaders), `mixin/ShareToLanScreenMixin` |
| `gui.text(font, …)` | `gui.drawString(font, …)` | `client/ClientProxyPublisher` (both loaders) |
| `extractRenderState(GuiGraphicsExtractor,IIF)V` | `render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V` | `mixin/ShareToLanScreenMixin` — 1.21.11 has no render-state split |
| `@Redirect(method = "extractRenderState")` | `@Redirect(method = "render")` | `mixin/PlayerTabOverlayMixin` (`Connection.isEncrypted()Z` still exists, so the redirect target itself is unchanged) |
| `ClientCommands.literal/argument` | `ClientCommandManager.literal/argument` | `client/ClientProxyPublisher` (Fabric) |
| `PayloadTypeRegistry.clientboundPlay()/serverboundPlay()` | `playS2C()/playC2S()` | `network/{DictionarySync,LanCompressionSync,VoicePortSync}` (Fabric) |

Plus one that is neither 26.1 nor 1.21.1 flavoured: **`LocalPlayer` has no `sendSystemMessage(Component)`** in
1.21.11 (it is a `CommandSource` method, and the *client* player does not implement it) → use
`minecraft.player.displayClientMessage(message, false)`. `ServerPlayer.sendSystemMessage` is unaffected, so
`server/ServerProxyBootstrap` needs no change.

**Unchanged / verbatim from 26.1:** all server/network/auth files; every other mixin
(`ConnectScreenMixin` — `startConnecting` is still the 6-arg `(Screen,Minecraft,ServerAddress,ServerData,Z,TransferState)V`,
`ConnectionMixin`, `ClientIntentionPacketMixin`, `DedicatedServerMixin`, `MinecraftServerMixin`,
`ServerHandshakePacketListenerImplMixin` — `handleIntention` is the 1-arg form, the three accessors,
`ScreenMixin`/`ContainerEventHandlerMixin`/`JoinMultiplayerScreenMixin`/`DirectJoinServerScreenMixin` with the
new `KeyEvent`/`MouseButtonEvent` signatures, both `PremiumAuth*` mixins); and **all five NeoForge coremods
byte-for-byte** — verified against the 1.21.11 jar: `ConnectScreen#startConnecting` exact descriptor matches,
`MinecraftServer#getCompressionThreshold()I` / `DedicatedServer#initServer()Z` match, the real-IP coremod already
accepts the 1-arg `handleIntention`, `verifyLoginAndFinishConnectionSetup(GameProfile)V` still contains the
`NEW ClientboundLoginCompressionPacket` the premium-auth coremod keys on, and the TAB-head coremod locates
`Connection.isEncrypted()Z` by owner+descriptor.

**Build:** `.\build-neoforge.ps1 -MinecraftVersion 1.21.11` (JDK 21, Gradle 8.8) /
`.\build-fabric.ps1 -MinecraftVersion 1.21.11` (JDK 21, **Gradle 9.4.1**). Both are wired into
`build-all.ps1` and `scripts/run-regression.ps1`.

**Status:** `build` green for both variants — `compileJava` + shared unit tests + dist jars
(`zstdnet-1.21.11-neoforge-<ver>.jar` with the 5 coremods + embedded `zstd-jni.jar`,
`zstdnet-1.21.11-fabric-<ver>.jar` with all 17 mixins remapped to intermediary). `mods/common` untouched;
existing variants unaffected (build scripts only gained additive `1.21.11` cases). **Runtime not yet
smoke-tested.** Note the metadata pins `[1.21.11,1.22)` — the mixin refmapping is against 1.21.11's
intermediary, so do **not** widen the range to 1.21.9 / 1.21.10 without rebuilding against them.

## 16. Minecraft 1.20.4 (Fabric) — 1.20.2 的「配置阶段 + 登录重写」

Reference variant: `mods/1.20.4/zstdnet-fabric` (template = `mods/1.20.1/zstdnet-fabric`). **一个 1.20.4 构建同时覆盖
1.20.3**：两版的 intermediary 映射逐字节相同（`diff` 过 `intermediary-1.20.3-v2.jar` 与 `-1.20.4-v2.jar` 的
`mappings/mappings.tiny`，无差异），所以 refmap 通用，`fabric.mod.json` 因此写
`"minecraft": ">=1.20.3 <1.20.5"`。**1.20.2 和 1.20.5+ 不在范围内**（1.20.2 映射不同；1.20.5 是组件化大改）。

工具链与 1.20.1 完全一致（**JDK 17、Gradle 8.8、Loom 1.7.4**），`mods/common` 一行未改。
`gradle.properties` → `loader_version=0.19.3`、`fabric_api_version=0.97.3+1.20.4`；`pack.mcmeta` → `"pack_format": 22`；
`zstdnet.mixins.json` 仍是 `compatibilityLevel "JAVA_17"`；mixin 列表、`fabric.mod.json` 的入口/依赖结构均不变。

> ★ 用户实测的崩溃就是拿 1.20.1 的 jar 跑 1.20.4：
> `InvalidAccessorException: No candidates were found matching field_14127:Lnet/minecraft/class_2535; in
> net/minecraft/class_3244`（`ServerGamePacketListenerImplAccessor` 找不到 `connection` 字段）→
> `Mixin transformation of net.minecraft.class_3244 failed` → 主入口 `LanCompressionSync.init` 处
> `BootstrapMethodError`（注册接收器时那个 lambda 的签名里含 `ServerGamePacketListenerImpl`，光注册就会加载该类）。
> 根因即下表第 1 行。

**只有 6 处需要改；其余全部逐字节照抄 1.20.1：**

| 1.20.1 | 1.20.4 | 位置 |
|---|---|---|
| `@Mixin(ServerGamePacketListenerImpl.class)` + `@Accessor("connection")` | `@Mixin(ServerCommonPacketListenerImpl.class)` | `mixin/ServerGamePacketListenerImplAccessor` —— 1.20.2 加入配置阶段后，`connection` 上移到 play/configuration 共用的新父类 `ServerCommonPacketListenerImpl`（intermediary `class_8609`，字段 `field_45013`）。**类名与调用方保持不变**：子类继承父类被织入的接口，`(ServerGamePacketListenerImplAccessor) player.connection` 照样成立 |
| `@Accessor("gameProfile")` (get/set) | `@Accessor("requestedUsername")`（取名字）+ `@Accessor("authenticatedProfile")`（换档 get/set） | `mixin/ServerLoginPacketListenerImplAccessor` —— 1.20.2 把单一 `gameProfile` 拆成两个字段 |
| `ServerboundCustomQueryPacket` / `packet.getTransactionId()` | `ServerboundCustomQueryAnswerPacket` / `packet.transactionId()`（record） | `mixin/PremiumAuthServerLoginMixin`、`network/PremiumAuthSync`。方法名 `handleCustomQueryPacket` 不变 |
| `new ClientboundCustomQueryPacket(id, ResourceLocation, FriendlyByteBuf)`；读侧 `packet.getIdentifier()` | `new ClientboundCustomQueryPacket(id, CustomQueryPayload)`；读侧 `packet.payload().id()` | `network/PremiumAuthSync` —— 1.20.2 给登录自定义查询套了 `CustomQueryPayload` 接口（`id()` + `write(buf)`）。发送侧新增了一个空负载 record `NonceChallengePayload`（nonce 本来就编码在信道路径 `zstdnet:auth/<hex>` 里，线格式与 Forge/NeoForge coremod 路线保持一致）；接收侧未知信道被原版解成 `DiscardedQueryPayload`、被 fabric-api 解成它自家保留字节的实现，**两者都实现 `id()`**，所以读法统一。应答包 `ServerboundCustomQueryAnswerPacket(txId, null)` 的 null 负载合法（`write` 走 `writeNullable`） |
| `sessionService.joinServer(GameProfile, token, serverId)` | `sessionService.joinServer(user.getProfileId(), token, serverId)` | `network/PremiumAuthSync` —— 1.20.2 把 authlib 升到 6.x，首参改成 `UUID`；`User.getGameProfile()` 也一并没了（用 `getProfileId()`） |
| `new ServerData(motd, ip, boolean isLan)` | `new ServerData(motd, ip, ServerData.Type.LAN / .OTHER)` | `client/ClientProxyPublisher` 两处（LAN 条目 → `LAN`，直连新建条目 → `OTHER`） |

**登录门控的落点也随之变了**（逻辑不变，只是被 `@Redirect` 的方法换了名字）：1.20.1 的 `tick()` 里是
`state == NEGOTIATING → acceptPlayer()`；1.20.4 是 `state == VERIFYING →
verifyLoginAndFinishConnectionSetup(Objects.requireNonNull(authenticatedProfile))`（已用 `javap -c` 确认）。
我方 mixin 仍注入 `tick()` **首部**并 cancel，所以照旧早于 fabric-api 在 `tick()` 内部的 `@Redirect`；
放行前把 `authenticatedProfile` 换成正版档案，`verifyLoginAndFinishConnectionSetup` 拿到的就是正版档案。

*未变 / 逐字照抄：* 其余 14 个 mixin 的目标全部原样命中（已 `javap` 逐个核对）——
`ConnectScreen.startConnecting` 仍是 5 参（`TransferState` 是 1.20.5 才加的）、`Connection.setupCompression(int,boolean)`/
`isEncrypted()`/`getRemoteAddress()`、`MinecraftServer.getCompressionThreshold()`、`DedicatedServer.initServer()`、
`ServerHandshakePacketListenerImpl.handleIntention(ClientIntentionPacket)`、`ClientIntentionPacket(FriendlyByteBuf)`
里的 `readUtf(255)`、`Screen.keyPressed(III)Z`/`removed()V`、`ContainerEventHandler.mouseClicked(DDI)Z`、
`ShareToLanScreen.init()V` + `render(GuiGraphics,IIF)V`、`PlayerTabOverlay.render(GuiGraphics,I,Scoreboard,Objective)`、
`ClientHandshakePacketListenerImpl.handleCustomQuery`。`ClientIntentionPacket` 虽已变成 record 且第四参换成
`ClientIntent`，但 `ServerRealIpHooks.forwardedHostName` 本来就是反射按 `hostName`/`getHostName` 取的，无需改。
fabric-api 的网络 API 也没动（`CustomPayload` 重构是 1.20.5）。

**Build:** `.\build-fabric.ps1 -MinecraftVersion 1.20.4`（JDK 17，Gradle 8.8）。已接入 `build-all.ps1`、
`scripts/run-regression.ps1`、`scripts/verify-runtime-startup.ps1`（公网口 25625）。

**Status:** `build` 绿（`compileJava` + 共享单测 + `remapJar` → `dist/zstdnet-1.20.4-fabric-<ver>.jar`，
含内嵌 `zstd-jni`、16 个 mixin 在 refmap 里**全部**解析成 intermediary，无一条悬空）。运行时已实测：
`runServer` 专用服起服正常（auto-takeover 生效：公网口 25625 / 后端 25626，`network-compression-threshold`
被强制成 1048576，`zstdnet-server.properties` 的 `listen`/`target` 均正确），`runClient` 能过原崩溃点
（`zstdnet loaded` / `zstdnet client loaded`）直达标题界面，全程 0 条 mixin apply 失败。
专用服上那两条 `@Mixin target … ContainerEventHandler/Screen … not found in environment type SERVER` WARN
是预期的（客户端专属 mixin 挂在 common 段），无害。**尚未点进游戏内 GUI 实测**（多人游戏列表 / 开放局域网 /
TAB 头像）与端到端连服压缩。

## 17. Minecraft 26.3 (NeoForge + Fabric) — 26.2 → 26.3 的增量（LAN 界面再次合并 + 输入层换 SDL3）

Reference variants: `mods/26.3/zstdnet-neoforge` + `mods/26.3/zstdnet-fabric`（模板 = 对应的 `mods/26.2/*`）。
26.3 于 2026-09-15 发布（protocol 777，`java_version` 25）。`mods/common` 一行未改；只动了薄层 + 构建配置。

**Pinned versions (26.3):** `minecraft_version=26.3`；NeoForge `neo_version=26.3.0.22-beta`（26.3.x 整条线仍是 **beta**；
**2026-12 更新：** 26.3.0.76 起转正，现按 `26.3.0.119` 编译，`neoforge.mods.toml` 声明下限 `neo_min_version=26.3.0.76`，beta 不再放行），
**ModDevGradle `2.0.147`**；Fabric `loader_version=0.19.5`（编译用）+ **`loader_min_version=0.19.3`**（对玩家声明的下限，
= fabric-api 自身声明的下限），`fabric_api_version=0.161.0+26.3`，`loom_version=1.16.3`（照旧可用）。Gradle 9.4.1、JDK 25、
zstd-jni `1.5.7-7` 均不变。元数据：`neoforge.mods.toml` minecraft `versionRange="[26.3,26.4)"`；`fabric.mod.json`
`"minecraft": ">=26.3 <26.4"`。

> ★ **ModDevGradle 必须升到 2.0.147**（仅 26.3 变体；其余变体不动）。沿用 26.2 的 2.0.141 时，`createMinecraftArtifacts`
> 在 NeoForm 的 `recompile` 步骤失败（`HolderSet$1.contents()` 覆盖 `HolderSet.Named.contents()` 时「分配了更低的访问权限」
> 这类 javac 错误）——是 2.0.141 自带的 NeoFormRuntime 太旧，与我方代码无关；2.0.147（带更新的 NeoFormRuntime）即可通过。
> 另：**别同时并行构建两个 26.x 变体**，Vineflower 反编译会 OOM（`Vineflower ran out of memory during decompilation`）。

**Vanilla / 加载器 API 增量（26.2 → 26.3）**——均已对 `minecraft-merged-deobf-26.3.jar` 用 `javap` 核对：

| 26.2 | 26.3 | 影响 |
|---|---|---|
| `net.minecraft.client.gui.screens.MultiplayerOptionsScreen` | `net.minecraft.client.gui.screens.WorldOptionsScreen` | 「开放到局域网」界面与旧 `options/WorldOptionsScreen` **合并**成一个「世界选项」界面（通用选项 + 多人选项放进 `ScrollableLayout`）；仍有 `EditBox portEdit`、仍调用 `IntegratedServer.publishServer`。薄层所有 `MultiplayerOptionsScreen` 类型换成 `WorldOptionsScreen`；LAN Zstd 端口框改由新的 `mixin/WorldOptionsScreenMixin`（两个加载器各一份）驱动，见下文「LAN Zstd 端口框」。 |
| `MultiplayerOptionsScreen` 覆写 `extractBackground(GuiGraphicsExtractor,IIF)V` | `WorldOptionsScreen` 覆写 `extractRenderState(GuiGraphicsExtractor,IIF)V`（+ `extractMenuBackground(GuiGraphicsExtractor)`），**不再**覆写 `extractBackground` | 注入只能落在目标类自己声明的方法上，照搬 26.2 对 `extractBackground` 的注入在 required 配置下直接崩。26.3 已不再注入渲染方法：旧 `ShareToLanScreenMixin` 整个删除，由 `WorldOptionsScreenMixin` 取代（标签用原版 `StringWidget` 进布局，不再自绘）。 |
| 输入层 **GLFW** | 输入层 **SDL3** | `KeyEvent(int key, int keycode, int modifiers)`：`key()` 现为 **SDL 物理扫描码**。`InputConstants.KEY_RETURN` 257→**40**、`KEY_NUMPADENTER` 335→**88**、`KEY_SPACE` 32→**44**、`KEY_ESCAPE` 256→41。薄层里写死的 `257`/`335` **能编译、但永远匹配不上**（ENTER 拦截静默失效）。一律改用 `InputConstants.KEY_*` 常量（编译期内联成当前版本的值）或 `InputWithModifiers.isConfirmation()`/`isSelection()`。 |
| NeoForge `ScreenEvent.KeyPressed#getKeyCode()` | 已删除（改为 `getKey()` = SDL 扫描码、`getKeycode()` = SDL 虚拟键码） | NeoForge `ClientProxyPublisher` 改用 `event.getKeyEvent().isConfirmation()`，不写任何数字。 |
| `JoinMultiplayerScreen.selectButton` | `joinButton` | 我方按按钮文字 `selectServer.select` 匹配（26.3 仍用这个 key），不受影响。 |
| `MinecraftServer.publishServer(MultiplayerScope, GameType, boolean, int)` | `publishServer(MultiplayerScope, boolean, int)` | 薄层与 common 都不直接调用，无需改。 |

**★ Fabric 专用服启动即崩的坑（mixin 兼容等级）。** 从 26.2 复制来的 `zstdnet.mixins.json` 把 `ContainerEventHandlerMixin`、
`ScreenMixin` 放在公共 `"mixins"` 段。以前在专用服上这只是一条无害 WARN（见 §12/§16），但 26.3 首次 `runServer` 直接
`InvalidMixinException: @Mixin target …ContainerEventHandler was not found` → `Mixin transformation of net.minecraft.server.Main failed`。
根因链（已反编译确认）：Fabric Loader 按**本 mod 声明的 `fabricloader` 下限**给 mixin 配置打 `fabric-compat` 等级
（`FabricMixinVersions`：下限 ≥0.19.4 → 17004）；sponge-mixin **0.17.4**（loader 0.19.5 自带）在 `handleTargetError` 里，
当 compat ≥ 17004 **且** 配置 `required` 时把「目标类找不到」从 WARN 升级为抛错。26.3 起初写的是 `>=${loader_version}`=0.19.5，
正好踩线。修法两处：(1) 这两个客户端专属 mixin 挪进 `"client"` 段（根治）；(2) 按 1.21.11 的先例新增 `loader_min_version=0.19.3`。
其余 7 个 Fabric 变体（1.19.3 / 1.20.1 / 1.20.4 / 1.21.1 / 1.21.11 / 26.1 / 26.2）声明的下限都 ≤0.19.3（compat ≤17001），
原本只是 WARN，但为了以后抬 loader 下限时不再踩雷，**这两个 mixin 在所有 Fabric 变体里都已挪进 `"client"` 段**（纯配置改动，
客户端行为不变；专用服上从此连那两条 WARN 都没有）。

**Files edited（其余逐字照抄 26.2）：**
- **Fabric:** `client/ClientProxyPublisher`（`isActivationKey` 用 `InputConstants.KEY_NUMPADENTER`，新增 `isConfirmationKey` 替换两处
  `257/335`；旧的按文字找按钮/按坐标摆框/截鼠标 ENTER 的整套 LAN 代码删掉，换成下文四个 `onWorldOptions*` 钩子）；新增
  `mixin/WorldOptionsScreenMixin` + `client/WorldOptionsLanAccess`，删除 `mixin/ShareToLanScreenMixin`；`mixin/ContainerEventHandlerMixin` +
  `mixin/ScreenMixin` 去掉「世界选项」分支；`zstdnet.mixins.json`（这两个挪进 `"client"`，`ShareToLanScreenMixin`→`WorldOptionsScreenMixin`）；
  `fabric.mod.json` + `build.gradle` + `gradle.properties`（`loader_min_version`）。
- **NeoForge:** `client/ClientProxyPublisher`（`DirectJoin` 的 `getKeyCode()!=257/335` → `!getKeyEvent().isConfirmation()`；旧的基于 `ScreenEvent`
  的 LAN 代码与 `Render.Pre/Post` 监听删掉，换成同样四个 `onWorldOptions*` 钩子）；新增 `mixin/WorldOptionsScreenMixin`（`"client"` 段）+
  `client/WorldOptionsLanAccess`；`build.gradle`（MDG 2.0.147）。**原有 9 个 mixin 全部原样**：`MinecraftServer#getCompressionThreshold`、`DedicatedServer#initServer`
  （`DedicatedServerProperties` 局部变量仍在 slot 2，只有一处 STORE）、`ClientIntentionPacket(FriendlyByteBuf)` 里的 `readUtf(I)`（仍只一处）、
  `ServerHandshakePacketListenerImpl#handleIntention`、`Connection#getRemoteAddress`、`ServerLoginPacketListenerImpl` 的
  `tick`/`verifyLoginAndFinishConnectionSetup(GameProfile)`/`handleCustomQueryPacket`、`ClientHandshakePacketListenerImpl#handleCustomQuery`、
  `ConnectScreen#startConnecting`（6 参不变）、`PlayerTabOverlay#extractRenderState` 里的 `ClientPacketListener#onlineMode()`（仍只一处）。

**LAN Zstd 端口框（26.3 重做，两个加载器同一套）：** 旧实现靠按钮文字 `lanServer.start` 找「开始」按钮、按坐标把输入框摆在端口框旁边、
在 Screen 头部截鼠标/ENTER 先写配置——但 26.2 的 `MultiplayerOptionsScreen` 与 26.3 的 `WorldOptionsScreen` 都**不再用这个 key**
（按钮是 `menu.multiplayerOptions.applyChanges`），26.3 的端口框还藏进了 `ScrollableLayout`，所以旧实现在 26.2/26.3 上整段落空
（`compress_lan=true` 也看不到 Zstd 端口框）。26.3 改为 `WorldOptionsScreenMixin` 挂在原版自己的流程上（均对照 26.3 反编译源码核对）：

| 注入点 | 作用 |
|---|---|
| `multiplayerOptions(LinearLayout, IntegratedServer)` 内、`updatePortControlsState()` 调用前（MixinExtras `@Local GridLayout.RowHelper`） | 原版端口框刚加进两列网格，紧接着加「Zstd 端口」`StringWidget` + `EditBox` 占下一整行。进的是原版布局：`ScrollableLayout.arrangeElements()` 会重新收集子控件，滚动/缩放/Tab 焦点/渲染全由原版负责 |
| `updatePortControlsState()` TAIL | 随原版端口框一起启用/禁用（局域网开关关着时灰掉） |
| `hasChanges()` RETURN | Zstd 端口无效（越界 / 被占用 / 与游戏端口相同）时让「应用更改」保持禁用——与原版端口无效同样处理，不再拦截点击 |
| `publish(IntegratedServer, MultiplayerScope)` HEAD（仅 LAN） | 用原版最终选定的 `this.port`（端口框留空时由原版自动挑）作后端，把 Zstd 端口一起写进 zstdnet-server.properties；随后服务端 tick 按 `lan_compression` 拉起局域网 zstd 代理 |

薄层通过鸭子接口 `WorldOptionsLanAccess`（mixin 织入：`zstdnet$lanPort()` / `zstdnet$refreshApplyChanges()`）读原版端口、刷新按钮状态。
不再拦截该界面的 ENTER/鼠标：「世界选项」把整套世界设置放在一起，在头部截 ENTER 会劫持焦点所在开关/按钮的键盘操作。
状态表不在 `Screen#removed()` 时清理（原版「锁定难度」确认弹窗会先 removed 本界面，点「是」后才在原实例上 applyChanges → publish），
由 `WeakHashMap` 随界面回收。已发布后再次打开：正在运行的局域网代理占着的端口视为自己的、不算被占用。
**26.2 仍是旧实现**（Zstd 端口框在 26.2 上不会出现，用 `/zstdport`）；26.2 若要同样修，思路一致，但 `MultiplayerOptionsScreen`
没有 `hasChanges()`，校验需挂到 `updateApplyChangesActiveState()` 上。

**Build:** `.\build-neoforge.ps1 -MinecraftVersion 26.3` / `.\build-fabric.ps1 -MinecraftVersion 26.3`（均 JDK 25 + Gradle 9.4.1）。
已接入 `build-all.ps1`、`scripts/run-regression.ps1`。

**★ 端口框文字透明（1.21.6+ 通病，已一并修）：** `PORT_TEXT_NORMAL/INVALID` 原是 `14737632`/`16733525`（`0x00E0E0E0`/`0x00FF5555`，
alpha=0）。1.21.6 起文字渲染不再自动补 alpha，这类颜色画出来完全透明——Zstd 端口框看着是个空黑框（值其实在，所以连提示语也不显示）。
26.3 实测时暴露，已在 1.21.11 / 26.1 / 26.2 / 26.3 两个加载器里统一改成 `0xFFE0E0E0` / `0xFFFF5555`（更老的版本 `Font` 会自动补 alpha，不受影响）。

**★ Fabric 开发运行在 26.3 上随机崩在 `jvm.dll`（与 mod 无关）：** 26.3 的官方启动清单新增 JVM 参数 `-XX:StackShadowPages=32`
（26.2 没有；SDL3 输入层的原生回调栈更深）。官方启动器、NeoForge 的 MDG 都会带上，Loom 1.16.3 的 `runClient` 不会——缺了它客户端会在
任意时刻以 `0xC0000005`（faulting module `jvm.dll`，连 `hs_err` 都写不出来）退出。已在 26.3 Fabric 的 `loom.runs.configureEach` 里补
`vmArg '-XX:StackShadowPages=32'`，只影响本地开发运行。另外 MDG 的 `runClient --args=…` 会**替换**（不是追加）它生成的参数文件，
要给 NeoForge 开发客户端加 `--quickPlay…` 之类参数得改 `neoForge.runs.client.programArguments`。

**Status:** 两个变体 `build` 绿（`compileJava` + 共享单测 + dist jar）。**实测（2026-09-26）：**
- 专用服（`runServer`，offline，两边）：`auto takeover armed` → 后端改绑、阈值强制 1048576、UDP 路由、`started: mode=dedicated`；
  脚本探测经 ZSTD 入口的 status ping 透传、直连后端的离线登录走完登录监听器，**0 条 mixin 警告/错误**。
- 客户端联机（两边，经局域网 IP 连同版本专用服）：探测 `-> ZSTD` → `ConnectScreenMixin` 接管 → 握手 `mode=ZSTD` → 服务端真实 IP 还原 →
  进服正常。注意 `127.0.0.1`/`localhost` 目标按设计**永不接管**（防止接管本地代理自己），私网 IP 需 `compress_lan=true`；
  用 127.0.0.1 测会被 ZSTD 入口以「请用 ZSTD 客户端」踢回——这是正确行为。
- 单人开局域网（Fabric）：「世界选项」里 Zstd Port 行出现在「LAN | 端口」正下方、显示配置端口 `25635`；开 LAN 后「应用更改」→
  `publish` 钩子写入 `listen=25635 → target=<原版自动挑的端口>` → `LAN world published …, zstd proxy armed`。NeoForge 用同一套 mixin/钩子，
  其局域网界面未单独点测。
- 服务端每次被客户端探测会留一条 `pipe error … ZstdIOException: Truncated source`：`ZstdProbe` 只发握手就断开，属预期噪音，与 26.3 无关。

## 18. Minecraft 26.4 (Fabric) — 26.3 → 26.4 的增量（登录重写 + 握手 host 带查询属性）

Reference variant: `mods/26.4/zstdnet-fabric`（模板 = `mods/26.3/zstdnet-fabric`）。**NeoForge 26.4 尚未发布**（maven 上没有
`26.4.*`），所以本次只有 Fabric。26.4 于 2026-12-03 出 **rc-1**（protocol `1073742176` = 快照位 + 352，`java_version` 25），
正式版未出——先对 RC 编译，正式版一出把 `minecraft_version` 改成 `26.4` 重建即可（jar 名随之从 `zstdnet-26.4-rc-1-fabric-…` 变成
`zstdnet-26.4-fabric-…`，构建目录同理）。

**Pinned versions (26.4):** `minecraft_version=26.4-rc-1`；`loader_version=0.20.1`（编译用）+ **`loader_min_version=0.20.0`**
（= fabric-api 0.169.0+26.4 自身声明的下限）；`fabric_api_version=0.169.0+26.4`；**`loom_version=1.19.7` + Gradle 9.8.2**。
`fabric.mod.json` `"minecraft": ">=26.4- <26.5-"`（尾部 `-` = 含预发布：RC / 正式版 / 26.4.x 都认，26.5 的快照不认；已用 Fabric Loader 的
`VersionPredicate` 实测）。顺带把 26.3 Fabric 的上限从 `<26.4` 改成 `<26.4-`——semver 里 `26.4-rc.1 < 26.4`，旧写法会让 26.3 的 jar
认领 26.4 的快照 / RC。Gradle、JDK 25、zstd-jni `1.5.7-7` 之外均不变。

> ★ **Loom / Gradle 必须一起升。** 26.4 的 LWJGL 版本号是 `3.4.3-mojang`，Loom 1.16.3 配置阶段直接
> `Failed to setup Minecraft, java.lang.NumberFormatException: For input string: "3-mojang"`。而 1.16 之后的 Loom 都抬了 Gradle 下限：
> 1.17 → 9.5、1.18 → 9.7、**1.19 → 9.8**（Gradle 用 `org.gradle.plugin.api-version` 变体属性拦下：`No matching variant of
> net.fabricmc:fabric-loom:1.18.4 … api-version '9.7.0'`）。所以 26.4 用 Loom 1.19.7 + `../zstdnet-build/tools/gradle-9.8.2`
> （从 services.gradle.org 下载并核对 sha256）。其余 26.x 变体保持 Loom 1.16.3 + Gradle 9.4.1 不动。`build-fabric.ps1` /
> `build-all.ps1` / `scripts/run-regression.ps1` 已为 26.4 指向 9.8.2。

**Vanilla / Fabric API 增量（26.3 → 26.4）**——均已对 26.4-rc-1 的 client.jar 用 `javap` + Vineflower 反编译核对：

| 26.3 | 26.4 | 影响 |
|---|---|---|
| 登录：`ClientboundHelloPacket` + RSA/AES，`ServerLoginPacketListenerImpl.authenticatedProfile` | 会话密钥交换（`SessionKeyExchange`，X25519/XDH + 定期换钥 `key-rotation-period-seconds`），`ClientboundKeyPacket` 仍是 login id **1**；字段改名 **`resolvedUserProfile`**；新增 `ClientboundApplyOptionsPacket`(id 6) / `ServerboundOptionsAppliedPacket`；`ClientboundLoginCompressionPacket` → `ClientboundSetupCompressionPacket`（id 仍是 3），**压缩改在 LoginAcknowledged 之后才生效**（LoginFinished 不再是压缩帧） | `ServerLoginPacketListenerImplAccessor` 两个 `@Accessor` 改成 `resolvedUserProfile`（访问器名错了是**运行时**才炸，编译不报）。离线登录仍是 `handleHello → startOfflineClientVerification`（状态 VERIFYING）→ `tick()` 里 `verifyLoginAndFinishConnectionSetup(resolvedUserProfile)`，所以 `PremiumAuthServerLoginMixin` 的 `tick` HEAD 门控 / `handleCustomQueryPacket` 原样可用。**离线模式不加密**（只有 `usesAuthentication()` 才走密钥交换），压缩路径不受影响。`FirstFrameGate` 的「首包 id 0x01 = 加密」判据在 26.4 仍成立（KeyPacket 也是 1）。登录包 id 0/2/3/4（Disconnect/Finished/压缩/自定义查询）不变，所以服务端代理合成的断开提示照常可用 |
| `ClientIntentionPacket(FriendlyByteBuf)` 构造器内 `readUtf(255)` | **record** + `StreamCodec.composite(…, stringUtf8(1024), …)`，没有 `(FriendlyByteBuf)` 构造器 | `ClientIntentionPacketMixin` **删除**（它只是把原始 host 记进 ThreadLocal；26.4 的 `packet.hostName()` 本身就是完整原始 host，`ServerRealIpHooks.forwardedHostName` 自动回退到它）。host 上限 255 → 1024 |
| 握手 host 只有主机名（+ `\0` 后缀） | host 可带 **查询属性**：`ServerConnectionDetails.hostForIntentPacket()` = `host?props`。`ServerAddress.parseString("id@host?k=v")` → `_id`（连接 ID）；SRV 等解析后地址不同时还会带 `_o=原始地址`。服务端 `handleIntention` 先 `ServerConnectionDetails.fromIntentPacket(packet)` 按 `'?'` 拆分，再 `acceptsConnection(connection, details)`：`allowed-connection-ids` 非空时只放行 `_id` 在名单里的连接（拒绝时**不发任何包**直接关连接） | 三处：① **common `LocalZstdNet.rewriteHandshakeDestination`** 改写目标主机时保留 `?props`（`extractHandshakeHostQuery`；旧版本 host 里不会有 `'?'`，空串、行为不变，`HandshakeHostQueryTest`）；② 26.4 `ConnectScreenHooks` 改投本地代理时用 `new ServerAddress(host, port, original.getProperties())` 带上属性（`withQueryProperties`），写回 `ServerData.ip` 也保留 `?…`；③ 26.4 `ServerHandshakePacketListenerImplMixin` 用 MixinExtras `@WrapOperation` 包住 `fromIntentPacket`，交给原版解析前去掉 `\0zstdnet-…` 标记（`ServerRealIpHooks.stripZstdnetMarkers`）——否则服务端代理追加的 `\0zstdnet-real-ip=…` 会并进最后一个属性值（`_id=abc\0zstdnet-real-ip=…`），开了连接 ID 的服务器会拒绝所有 ZstdNet 玩家 |
| `PlayerTabOverlay.extractRenderState(GuiGraphicsExtractor, int, Scoreboard, Objective)` | `extractRenderState(GuiGraphicsExtractor)`，列表内容拆进私有 **`extractContents(…)`**（`onlineMode()` 调用在这里） | `PlayerTabOverlayMixin` 的 `method` 改成 `extractContents`（同样是运行时才炸） |
| `Screen.extractRenderState(g, mouseX, mouseY, partialTick)`；Fabric `ScreenEvents.AfterExtract(screen, g, mouseX, mouseY, tickDelta)`、`HudElement.extractRenderState(g, deltaTracker)` | 鼠标坐标 / 帧时间改由 `GuiGraphicsExtractor` 自己提供（`mouseX()`/`mouseY()`/`partialTicks()`）：`AfterExtract(screen, g)`、`HudElement.extractRenderState(g)` | `ClientProxyPublisher` 的 HUD lambda、`DisconnectScreenAddon` 的 afterExtract lambda 各少两个参数（仅有的两处编译错误） |
| `ServerAddress(String, int)` | `ServerAddress(String, int, QueryProperties)` | 薄层只用 `parseString`，不受影响 |

其余 mixin 目标（`Connection#getRemoteAddress`、`MinecraftServer#getCompressionThreshold`、`DedicatedServer#initServer` 的
`DedicatedServerProperties` 局部变量、`ConnectScreen#startConnecting` 6 参、`DirectJoinServerScreen`/`JoinMultiplayerScreen` 的
`init`/`keyPressed(KeyEvent)`、`ContainerEventHandler#mouseClicked(MouseButtonEvent,Z)`、`Screen#removed`、`WorldOptionsScreen` 的
`multiplayerOptions`/`updatePortControlsState`/`hasChanges`/`publish` 方法体、`ClientHandshakePacketListenerImpl#handleCustomQuery`、
`NetworkServerEntry.serverData`）均逐一核对未变。另外：26.4 新建的专用服 **`white-list=true` 是默认值**（原版改动），测试时记得关。

**Status（2026-12-05）：** `build` 绿（`compileJava` + 共享单测 + dist jar）。**专用服实测**（`runServer`，脚本经 ZstdNet 客户端代理
→ ZSTD 入口登录）：0 条 mixin 警告/错误；`auto takeover`、阈值强制 1048576、真实 IP 钩子均生效；`allowed-connection-ids=abc` 下
`?_id=abc` 放行并走完离线登录（SetupCompression → LoginFinished），`_id=wrong` / 无 ID 被拒；`online-mode=true` 时收到内置正版验证的
`zstdnet:auth/<nonce>` 自定义查询。**客户端界面（接管连接、断开界面诊断行与按钮、HUD、Tab 头像、局域网 Zstd 端口框）未实测**，
需要真人点测。
