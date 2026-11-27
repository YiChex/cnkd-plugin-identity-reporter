# identity-reporter — CNKD 玩家身份上报插件

采集玩家联机身份（稳定 ID / 名字 / IP / 国家）与对局记录，批量上报到指定网站。

| 项 | 值 |
| --- | --- |
| 形态 | **Legacy V1**（必须——V2 拿不到 IP） |
| `internalName` | `identity.reporter` |
| 版本 | `1.0.0` |
| 目标字节码 | Java 11 |
| 上报线程 | 1 个 daemon，独立于游戏线程 |

---

## 1. 快速开始

### 1.1 安装

```powershell
# 1) 停服
# 2) 把 JAR 放进服务端 data\plugins\ 根目录
Copy-Item .\build\libs\cnkd-identity-reporter-1.0.0.jar "<服务端>\data\plugins\"

# 3) 生成生产锁（对目录中【全部】外部插件）
java -jar ..\tools\cnkd-plugin-tool.jar lock "<服务端>\data\plugins" `
     --approved-by "your-name" --force

# 4) 启动服务端
```

首次启动会自动生成配置：

```
<服务端>\data\plugins\data\identity.reporter\config.json
```

### 1.2 配置

```json
{
  "endpoint": "https://your-site/api/ingest/v1/batch",
  "serverId": "srv_xxxxxx",
  "token": "你的服务器密钥",
  "serverName": "我的服务器",
  "batchSize": 100,
  "flushIntervalSeconds": 30,
  "queueCapacity": 4096,
  "bufferMaxMb": 32,
  "uploadEnabled": true,
  "logLevel": "normal"
}
```

| 字段 | 说明 |
| --- | --- |
| `endpoint` | 上报地址。**留空 = 仅本地落盘、不上报** |
| `serverId` / `token` | 网站分配。任一为空则不上报 |
| `batchSize` | 单批最大条数（1–1000） |
| `flushIntervalSeconds` | 攒批间隔秒数（5–3600） |
| `queueCapacity` | 内存队列容量（64–1048576），满了丢弃并计数 |
| `bufferMaxMb` | 本地缓冲上限（1–4096），超限删最旧 |
| `logLevel` | `quiet` / `normal` / `verbose` |
| **`rawObservationMode`** | **赛事/代打判定必须保持 `true`** —— 不去重，保留完整时间线 |
| **`recordSessions`** | 记录离服事件并配对会话（代打判定依赖） |
| `sessionTrackLimit` | 已结束会话记录上限 |

> ⚠️ **赛事场景配置要点**：
> - `rawObservationMode: true` —— **不要开去重**。
>   去重会把「局中途离服 → 换 IP → 回来」这条最关键证据抹掉。
> - `flushIntervalSeconds: 10` —— 降低到站延迟，便于赛事期间实时观察。
> - `recordSessions: true` —— 必须记录离服。

> ⚠️ **配置缺失或写错不会导致服务端异常** —— 插件会降级为「仅本地落盘」
> 并打 WARN 日志。这是刻意的设计，避免第三方服主配错就崩服。

### 1.3 验证

```text
plugins identity.reporter      # 确认 ACTIVE
```

日志中应出现（需 `common.log=INFO` 或更高）：

```
[IdentityReporter] 上报线程已启动（endpoint=..., serverId=...）
[IdentityReporter] 身份上报插件已启用 v1.0.0；数据目录=...；上报=已启用
```

---

## 2. 架构

```
游戏线程（绝不做 I/O）              上报线程（daemon，仅 1 个）
─────────────────────              ──────────────────────────
PlayerJoinEvent  ─┐
GameStartEvent   ─┼─► 有界队列 ────► 批量 + HMAC 签名 + POST
GameOverEvent    ─┘   （满则丢）      失败 → 落盘 → 恢复后补传
```

| 类 | 职责 |
| --- | --- |
| `IdentityReporterPlugin` | 插件入口，注册事件与定时兜底任务 |
| `Reporter` | 协调器：持有队列/映射/缓冲/上报器，跑上报循环 |
| `EventQueue` | 有界队列，非阻塞入队，满则丢弃并计数 |
| `NameIndex` | **名字 → connectHexID 映射**（对局聚合的关键） |
| `MatchTracker` | 对局跟踪 + 兜底检测（应对服务端三个坑） |
| `Uploader` | 批量 POST + HMAC 签名 + 退避 + 补传 |
| `LocalBuffer` | 断网落盘，有上限，超限删最旧 |
| `PluginConfig` | 配置加载，缺失时安全降级 |

---

## 3. 上报协议

```http
POST <endpoint>
Authorization: Bearer <token>
Content-Type: application/json; charset=utf-8
X-CNKD-Server-Id: <serverId>
X-CNKD-Timestamp: <epoch_ms>
X-CNKD-Signature: <HMAC-SHA256 hex>
```

**签名算法**：

```
signature = hex( HMAC-SHA256( key = token, message = "<timestamp>.<body>" ) )
```

其中 `<body>` 是**原始 JSON 字符串**（与请求体逐字节一致）。
服务端应校验签名并拒绝时间戳偏差过大的请求（建议 ±5 分钟，防重放）。

**请求体**：

```json
{
  "serverId": "srv_xxx",
  "serverName": "我的服务器",
  "pluginId": "identity.reporter",   // 来源插件标识（多插件接入时用于路由）
  "pluginVersion": "1.0.0",
  "batchId": "uuid",              // 幂等键，服务端应去重
  "sentAt": 1790000000000,
  "observations": [
    {
      "eventType": "join",            // join / leave
      "connectHexId": "A1B2C3D4E5F6",
      "name": "玩家甲",
      "ip": "203.0.113.45",
      "ipLong24": "203.0.113.0",
      "ipCountry": "中国",
      "ipCountryAll": "中国 北京 电信",
      "position": 1, "team": 0,
      "ai": false, "admin": false,
      "connection": "TCP-NIO",
      "at": 1790000000000,

      "sessionId": "s1x2y3-1",        // 会话 ID（join/leave 共享）
      "previousSessionId": null,      // 上次会话（重连串联）
      "durationMs": 0,                // 仅 leave 有意义

      "identityQuality": "strong",    // invalid / weak / strong
      "identitySource": "client-declared",
      "ipStability": "stable"         // stable / changed / changed-segment / unknown
    },
    {
      "eventType": "leave",
      "connectHexId": "A1B2C3D4E5F6",
      "name": "玩家甲",
      "ip": "203.0.113.45",           // ← 进服时缓存的 IP（离服时连接可能已断）
      "ipLong24": "203.0.113.0",
      "at": 1790184000000,
      "sessionId": "s1x2y3-1",
      "durationMs": 184000
    }
  ],
  "matches": [
    {
      "matchId": "m...",
      "mapName": "Small_Island (2p)",
      "replayName": "xxx.replay",
      "startedAt": 1790000000000,
      "endedAt": 1790000300000,
      "durationSeconds": 300,
      "hasVerdict": true,          // false = 服务端没给结算数据
      "verdictSource": "event",    // event / fallback / fallback_after_error
      "winners": ["玩家乙"],
      "players": [
        {
          "connectHexId": "998877665544",
          "name": "玩家乙",
          "ai": false,
          "mapped": true,          // false = 没能翻译成 ID
          "ambiguous": false,      // true = 本局有同名玩家，无法判定归属
          "team": 1,
          "survive": true,
          "winner": true,
          "unitsKilled": 12, "unitsLost": 14,
          "buildingsKilled": 1, "buildingsLost": 1,
          "experimentalsKilled": 0, "experimentalsLost": 0
        }
      ]
    }
  ]
}
```

**服务端应实现的语义**：

| 场景 | 建议响应 |
| --- | --- |
| 成功 | `200` |
| 签名错误 | `401`（插件会落盘并告警，不重试风暴） |
| 限流 | `429`（插件退避后重试） |
| 服务端错误 | `5xx`（插件退避后重试） |
| 其他 4xx | 落盘 + 告警 |
| **数据本身有问题** | **返回 `200` 而非 `4xx`** —— 否则插件会当网络故障落盘重试，造成死循环 |

> 📄 **完整接口规范见** `docs/INGEST-API-SPEC-CN.md`（含签名校验参考实现、
> 幂等语义、扩展性设计、验收清单）。该规范与本文同源，改动需同步。

---

## 4. 重要设计说明

### 4.1 为什么必须维护「名字 → ID」映射

服务端 `GameOverData` 的 `allPlayerList` / `winPlayerList` / `playerData`
**全部以玩家名作为 key，不含 `connectHexID`**（`GameHessData.kt:78-88`）。

不建立映射，网站只能按名字聚合，**玩家一改名就断链**。

**解析采用三级优先**：

| 优先级 | 来源 | 说明 |
| --- | --- | --- |
| 1 | **本局名单** | 权威。开局/进服时按 `PlayerHess` 对象记录 |
| 2 | **全局映射** | 兜底。查近期在本服出现过的 name→id |
| 3 | 解析不到 | 保留 `name`，标 `mapped=false`（**不丢数据**） |

**⚠️ 同名玩家**：服务端**没有**名字唯一性校验（`Event.kt:62` 只查非空与长度），
两个玩家可以叫同一个名字并同时在场。

此时插件**拒绝猜测**：标 `ambiguous=true`、`connectHexId=null`，并打 WARN。
理由：**错配比缺失更糟**——错误关联会污染数据且难以发现。

> 内部实现：本局名单以 **`connectHexId`** 为 key（不是名字），
> 否则同名后进者会覆盖先到者，导致歧义被静默吞掉。
> 回归测试见 `src/test/java/cnkd/identity/NameResolutionTest.java`（9/9 通过）。

网站侧建议把 `ambiguous=true` 单独标记，便于人工核对与评估发生频率。

### 4.2 代打判定的证据链（本插件的核心用途）

代打判定的关键不是统计，而是**时间线上的突变**：

```
ID A1B2C3D4
  20:01:03  join   ip=203.0.113.45  session=s1
  20:14:22  leave  ip=203.0.113.45  duration=13m19s     ← 局还没结束就走了
  20:15:40  join   ip=198.51.100.7  session=s2  prev=s1 ← 78 秒后换 IP 回来
  20:41:10  leave  ip=198.51.100.7  duration=25m30s
```

要让网站能画出这条时间线，插件必须提供：

| 要素 | 字段 | 为什么必需 |
| --- | --- | --- |
| **离服事件** | `eventType=leave` | 只看进服看不出「中途走了」 |
| **会话配对** | `sessionId` | 把 join 与 leave 串起来 |
| **重连串联** | `previousSessionId` | 直接看出「刚离开又回来」 |
| **会话时长** | `durationMs` | 时长异常短 = 可疑 |
| **离服时的 IP** | `ip`（缓存值） | 判断「换 IP 回来」 |

> ⚠️ **这就是为什么 `rawObservationMode` 默认 `true`**：
> 去重会把 20:15:40 那次 join 折叠掉，而那次**正是换人的那一刻**。

### 4.3 为什么需要兜底检测

服务端对局数据有三个坑（源码确证）：

1. `gameOverData` **可空** —— 事件照常 fire 但没数据
2. **只有一个队获胜时才生成数据** —— 平局 / 多队获胜恒为 `null`
3. **生存模式下结算事件可能被完全跳过** —— 连事件都不发

对策：插件自己维护「本局名单」，并用定时任务（每 30s）检测
「之前在局中、现在不在局中但没收到结算事件」→ 主动收尾。
这类对局标 `verdictSource=fallback`、`hasVerdict=false`。

### 4.3 AI 处理

按决策 **AI 保持记录**：

- AI **不进入身份表**（它们不触发 `PlayerJoinEvent`，天然如此）
- AI **保留在对局参与者中**，标 `ai=true`
- ⚠️ AI 的 `connectHexID` 是 `AI-<8位随机>`（**每局都变**），
  **不能跨局聚合同一个 AI**，网站不要试图把 `AI-简单` 当成"同一个玩家"

### 4.4 上报纪律（硬性）

- 游戏事件回调**绝不做 I/O**，只入队后立即返回
- 队列满 → 丢弃并计数，**绝不阻塞游戏线程**
- 上报失败 → 落盘，恢复后补传，**绝不影响游戏**
- 本地缓冲有上限，超限删最旧，**绝不无限增长**
- 一切异常都被捕获并记日志，**绝不让游戏线程抛异常**

---

## 5. 构建

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.18.8-hotspot"
$env:GRADLE_USER_HOME = "C:\Users\Administrator\.gradle"

# V1 需要服务端 jar 作编译依赖（放在工作区 libs\Server-All.jar）
..\gradlew.bat clean jar --no-daemon --offline --console=plain

# 校验
java -jar ..\tools\cnkd-plugin-tool.jar validate .\build\libs\cnkd-identity-reporter-1.0.0.jar
```

**预期输出**（两条 WARN 是预期的，见下）：

```
CNKD_PLUGIN_REPORT status=WARN ... api=V1 compatible=true
  ISSUE WARN legacy_v1             | Legacy V1 depends on server internals...
  ISSUE WARN unmanaged_concurrency | Plugin references unmanaged thread/executor APIs
```

- `legacy_v1`：**必然** —— V2 拿不到 IP
- `unmanaged_concurrency`：**有意为之** —— 上报线程必须独立于游戏调度器

---

## 6. 本地测试

### 6.1 启动 mock 接收端

```powershell
python -u .\tools\mock-ingest.py 8899
```

### 6.2 跑上报链路自测（不需要游戏客户端）

```powershell
$cp = "build\classes\java\main;build\classes\java\test;..\libs\Server-All.jar"
java -Dfile.encoding=UTF-8 -cp $cp cnkd.identity.SelfTest `
     ".\selftest" "http://127.0.0.1:8899/api/ingest/v1/batch" "test-token-abc123"
```

mock 端应打印收到的观测与对局，且 `mapped=True`、AI 被标记。

### 6.3 在真实服务端上验证

```powershell
java -Dcnkd.plugins.mode=development `
     -Dcnkd.plugins.directory="<隔离实例>\dev-plugins" `
     -jar "<隔离实例>\Server-All.jar"
```

---

## 7. 运维提示

### `common.log=WARN` 会隐藏插件 INFO 日志

`ServerConfig.json` 的 `common.log` 默认是 `WARN`，插件 INFO 日志（含
「插件已启用」「上报器已停止」）**不会显示**。排查时需临时改为 `INFO`。

`WARN` / `ERROR` 始终可见——所以「配置缺失」这类关键提示不会漏。

### 数据落点

| 内容 | 路径 |
| --- | --- |
| 配置 | `data\plugins\data\identity.reporter\config.json` |
| 待补传缓冲 | `data\plugins\data\identity.reporter\buffer\*.jsonl` |
| 隔离的坏文件 | `data\plugins\data\identity.reporter\buffer\failed\` |

### 诊断

`Reporter.statusLine()` 输出（在 `verbose` 模式下可见）：

```
队列：观测 0 / 对局 0；累计接受 观测 3 / 对局 1；丢弃 观测 0 / 对局 0；
名字映射 3；待补传文件 0；缓冲 0 KB
```

`待补传文件` 持续 > 0 说明上报不通，检查 endpoint / token / 网络。
