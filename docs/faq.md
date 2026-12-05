# 常见问题与排错

按你遇到的现象往下找。

---

## 进不去服务器 / 连接失败

先看断开界面上的提示：**标题写的就是真实原因**（服务器正在启动、主线程卡死、游戏服务器没在运行、正版验证没过……），
底部的 `ZN-xxx` 可对照下一节「[断开提示与错误码](#断开提示与错误码zn-xxx)」。然后逐项排查：

1. **版本 / 加载器对不对**：客户端 jar 必须和你的游戏版本、加载器一致（见 [玩家怎么用](for-players.md) 第一步）。
2. **服务端开了吗**：服主的 `zstdnet-server.properties` 里 `enabled=true` 了吗？
3. **后端 `online-mode`**：mod 服后端需要 `online-mode=false`（见 [开服主怎么用](for-server-owners.md)）。
4. **连的端口对不对**：
   - mod 服默认 `auto_takeover=true` → 连**原来的地址端口**即可。
   - 插件服 / Velocity 群组服 / 手动模式 → 要连服主指定的 **zstd 入口端口**（插件服、Velocity 默认都是游戏端口 + 1，如 `:25566`）。
5. **防火墙 / 安全组**：服主要放行对外的 zstd 入口端口。
6. **设了 `proxy_protocol=required`（或旧版 `trust_proxy_protocol=true`）？** 那么直连 zstd 端口、但不带 PROXY 头的连接
   会被**故意拒绝**（防伪造真实 IP）。frp 与直连（Natter 打洞、局域网、公网）共用一个端口时请用 `optional`（新配置默认）。

---

## 断开提示与错误码（ZN-xxx）

ZstdNet 的提示标题写真实原因，「ZstdNet 诊断 · ZN-xxx」只是底部一行小字。白名单、封禁、模组不匹配、登录插件等
**服务器自己的踢出原样显示**，不会被改写。

- **只有对方确实回了非 ZstdNet 数据**，才会提示「这个地址不是 ZstdNet 服务器」；「连上即被关闭、没收到任何数据」多半是
  隧道后面的服务器正在启动 / 已停止 / 刚崩溃。若这个地址最近用 ZstdNet 连成功过，还会补一句「该服务器 N 前还能用
  ZstdNet 连接，多半正在启动 / 重启 / 已停止」。
- 走了 ZstdNet 的连接断开后，断开界面会多 1～2 行灰字诊断（如「ZstdNet 线路正常：断开由服务器发起，原因见上方（与 ZstdNet 无关）」），
  并有 **「复制诊断信息」** 按钮——找服主求助时把它复制给对方最省事。
- 服务器列表显示红字「启动中」「卡顿中」「关闭中」「离线」时，说明服务器本身还没准备好，等一会儿再进即可。

| 来源 | 错误码 |
|---|---|
| 客户端 | `N01` 连不上（被拒绝 / 超时 / 域名解析失败）· `N02` 连上即被关闭、没收到任何数据 · `N03` 握手中途断开 · `N04` 15 秒无响应 · `C01` 不是 ZstdNet 服务器 |
| 服务端 | `S01` 正在启动 · `S02` 主线程卡死 · `S03` 正在关闭 / 重启 · `S04` 游戏服务器没有在运行 · `F01` 连接高峰限流 · `R01` 原版客户端连了只收 ZSTD 的端口（需安装 mod）· `C02` 压缩握手不兼容（请更新 ZstdNet） |
| 正版验证 | `A02` 无法连接会话服务器（服务器侧问题）· `A03` 需要正版账号（strict）· `A04` 正版身份保护（见下节） |

---

## 正版服提示「请重新登录启动器」（ZN-A04）？

这个名字以前用正版进过这台服，这次正版验证没通过（多半是启动器会话过期），被「正版身份保护」拦下，防止你以离线身份进服、
看起来背包全没了。

- **你仍有这个正版账号**：在启动器里重新登录后再进，数据都在。
- **你已改用离线账号**：断开界面有「**改用离线身份进入（全新档案）**」按钮，点击即重连并以离线身份进入。注意这是**全新档案**，
  原正版档案的背包 / 进度**不会**带过来。
- 服主若不想让人自助解除，可设 `premium_uuid_guard_self_service=false`（之后只能由管理员删除 `config/zstdnet-premium-players.properties` 里的条目）。

---

## Ratio 接近 100%，是不是没生效？

`Ratio` 越低越省；接近 100% 说明这条连接几乎没被压缩，常见原因：

- 你连的服务器**没装** ZstdNet 服务端 / 插件（只有你一边装没用）。
- 你**没连到 zstd 入口端口**（插件服要连 `:25566` 那种独立端口，别连成后端原端口了）。
- 这段流量本身重复度低（少见）。

先确认服主侧确实装好、且你连的是 zstd 入口。

---

## 启动游戏就崩溃 / 闪退

几乎都是 **jar 放错**：

- Forge 的 jar 放进了 Fabric（或反过来）；
- 版本号不对（比如 1.20.1 的 jar 放进 1.21.1）；
- 放进了**别的版本**的 mods 文件夹（整合包通常版本隔离，注意是不是放对了那个版本）。

回到 [玩家怎么用](for-players.md) 第一、二步核对。

---

## 找不到 `/zstdhud` 或 `/zstdport` 指令

- 说明 mod 没真正加载：确认 jar 在**你正在玩的那个版本**的 `mods` 文件夹里。
- `/zstdport` 是**客户端**指令，用于单机/局域网开房场景。

---

## 会和其他联机 mod 冲突吗？

一般不会。ZstdNet 工作在网络转发层，对玩法透明。如果你用了**完全替换开房界面**的高级联机 mod，
导致看不到 Zstd 端口输入框，用 `/zstdport show` 查看、`/zstdport zstd <端口>` 手动指定即可。

---

## 能和 AutoModpack（整合包自动同步）一起用吗？

能。AutoModpack 5.x 默认的 `HOLEPUNCH` 模式复用 Minecraft 的游戏端口：它在同一个端口上自己再做一遍原版的
「加密请求 / 加密响应」，然后在 AES 之上跑 TLS 下载整合包。玩家经 ZstdNet 进服时，这条连接同样走 ZstdNet 的本地代理 → 服务端入口。

早期版本的服务端会把这条加密后的下行流当成明文 MC 包流去做区块缓存，把密文**憋在缓冲里**不发，导致 AutoModpack 与服务端互相等待，
10 秒后报 `SSLException: Couldn't kickstart handshaking`（服务端是 `handshake timed out after 10000ms`）。
现在服务端会识别「下行首帧是加密请求」的连接，对它关闭区块缓存 / 实体变换、原样透传。**只需要升级服务端的 ZstdNet**，客户端不用改。

另外，AutoModpack 在**游戏启动前**会直连服务器的公网端口检查整合包更新；ZstdNet 的入口只接 ZSTD 流，会把这类直连当作裸登录拒绝，
AutoModpack 日志里表现为 `Modpack server ... is unreachable; continuing with the local state without a sync`。这是无害的降级，
进服时的同步（经 ZstdNet）不受影响。若希望启动前的检查也生效，可以按 AutoModpack 官方文档把整合包下载挪到它自己的端口
（`connection-mode: MAGIC` + 专用 `bind-port`，并用 `advertised-endpoint-host` / `advertised-endpoint-port` 指向该端口），不经过 ZstdNet。

---

## 语音模组（Simple Voice Chat 等）能用吗？

能，**零配置自动兼容**：Simple Voice Chat、Plasmo，以及 Sable / 机械动力：航空学这类「同端口 UDP」模组都支持。

注意点：

- 如果你的服走 FRP / 隧道，请确保前置转发层**同时转发同一个端口的 TCP 和 UDP**；只转 TCP 的话语音会回退到较慢的 TCP 通道。
- 需要手动调语音端口时：`/zstdport voice <端口>`（后端语音端口）、`/zstdport zstdvoice <端口>`（公网语音入口）。

---

## 开了 transform 但好像没更省？

- 确认**服务端和客户端两边都设了** `transform=true`（少一边就自动回退、不生效）。
- 它主要在**实体/生物密集**时才有明显收益；空旷场景看不出差别是正常的。到契约体旁 / 刷怪塔再看 `/zstdhud` 的 Ratio。
- 详见 [省流量进阶设置 → 实体变换 transform](save-bandwidth.md#2-实体变换-transform实体生物特别多的服)。

---

## Velocity / 群组服怎么用？

把 `zstdnet-velocity-<版本>.jar` 放进 **Velocity** 的 `plugins/`，放行它生成的 zstd 入口端口（默认 Velocity 端口 + 1，
如 `25566`），让装了客户端 mod 的玩家连这个端口即可。**子服什么都不用装**——也**不要**在子服上装 ZstdNet mod 服务端
（它会把子服端口变成只收 ZSTD 的入口，Velocity 连过去会被拒绝，子服日志出现 `rejected raw login attempt`；非装不可就在子服上设 `enabled=false`）。
真实 IP、只对 ZstdNet 连接关闭 Velocity 的 zlib 压缩、`online-mode=true` 下的正版验证都自动处理，不用改 `velocity.toml`。
详见 [开服主怎么用 → D. Velocity 群组服](for-server-owners.md#d-velocity-群组服)。

---

## 插件服 / Velocity 看到的玩家 IP 都是 127.0.0.1？

现在不会了：插件版（Bukkit）与 Velocity 插件都**默认自动还原真实 IP**（`real_ip_forwarding=true`）。代理转发登录时
给握手打上玩家真实地址标记，服务端 / Velocity 读出后剥掉标记、把连接地址改回真实 IP，进服日志、`/ban-ip`、
按 IP 风控的插件都能看到真实 IP；Velocity 后面的子服也会经 Velocity 自身的转发拿到真实 IP。标记只信任本机连接，伪造不了。

如果仍看到 `127.0.0.1`：

- 确认没把 `real_ip_forwarding` 改成 `false`；
- 若 ZstdNet 前面还有 FRP / 反代，ZstdNet 自己看到的就是 frpc 的地址，需要配置
  `proxy_protocol=optional`（新配置默认；混合模式，直连玩家照常进）+ `trusted_proxy_ips`（支持 IP / CIDR），
  并在 frp 侧开启 PROXY protocol（`transport.proxyProtocolVersion = "v2"`，v1 也可）
  （见 [`README.zh-CN.md`](../README.zh-CN.md#真实-ip--frp-proxy-v2-怎么选) 的「真实 IP / FRP PROXY v2 怎么选」）。
  插件版的 ZstdNet 端口前**不需要**再挂 HAProxyDetector；
- 个别特殊服务端内核上注入失败时，日志里会有一条 `WARN`，此时代理照常工作、只是不还原 IP。

---

## 会让游戏更卡吗？

ZstdNet 自身的 CPU 开销很小。如果你本来就在大型整合包里卡，那通常是显卡 / 服务器核数等瓶颈，
和本模组关系不大。CPU 真的吃紧时，可把 `level` 调低一点（见 [省流量进阶](save-bandwidth.md)）。

---

## 还是没解决？

仓库根目录的 [`README.zh-CN.md`](../README.zh-CN.md) / [`README.en-US.md`](../README.en-US.md)
有更完整的参数说明和 FRP / 真实 IP 等高级场景配置，可作为进一步参考。
