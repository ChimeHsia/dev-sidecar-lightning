# 一致性验证现状审计（2026-11-12）

> 性质：**只记录，不改代码**。本文件由自动化审计生成，供人类 review 后裁决。
> 所有结论都附带可复核命令，任何人可以重跑。
> 工作区未被修改；上游源码下载到仓库之外（`D:/File/User/code/_upstream/`），未进入版本库。

---

## 1. 本次审计做了什么

1. 确认上游身份与可达性（GitHub 主仓库 → git submodule → 私有核心仓库）。
2. 在仓库之外取得上游核心源码（通过 jsdelivr 镜像，绕过本机 DNS 无法解析 github.com 的限制）。
3. 用仓库内 `port/tests/fixtures/*/source-hashes.json` 钉住的 39 个上游文件 sha256 与取得的源码逐一对哈希。
4. 盘点两侧代码规模，并统计「有 oracle 消费方」的模块数量。

---

## 2. 关键发现

### F1 上游核心是**私有仓库**，公开仓库只有界面层

| 层级 | 仓库 | 是否公开 |
|---|---|---|
| 主仓库 | `docmirror/dev-sidecar`（v2.3.1 tag，226 个文件） | 公开，但**只含 GUI** |
| 子模块 | `vendor/ds-core` → `Blue-Frontier/ds-core` | **私有**（无 tag、npm 无发布） |

主仓库 226 个文件里，`packages/gui` 占 154 个；真正的网络核心通过 `.gitmodules` 挂在
`vendor/ds-core`，即 `https://github.com/Blue-Frontier/ds-core.git`。
```
[submodule "vendor/ds-core"]
	path = vendor/ds-core
	url = https://github.com/Blue-Frontier/ds-core.git
```

**影响**：上游核心没有任何「按版本下载」的公开渠道（npm 上 `@blue-frontier/*` 均无发布，
registry.npmmirror.com 返回 404）。唯一权威来源是官方安装包内的 app.asar，或镜像能取到的
`ds-core` 分支源码。

### F2 仓库与本机都不含上游源码 → 现有 oracle **无法重放**

`port/tests/oracles/wave3/*.cjs` 与 `port/tests/fixtures/*/*.cjs` 都要求
`--upstream <mitmproxy/src>` 指向一个**外部已解包目录**。当前：

- 仓库内无 `mitmproxy/src`
- 本机 `%USERPROFILE%/Downloads`、代码目录均未找到 `*.asar` 或解包产物
- `port/.run/.dev-sidecar/` 只有运行时数据（config/证书/logs），不含源码

→ **今天没有任何人能在本机重跑一次「老程序现场做一遍」**。oracle 只能读不能验。

### F3 钉住的哈希与可取到的源码**全部不一致**，且仓库未记录上游版本

用 `ds-core@master` 对照 `port/tests/fixtures/*/{source-hashes,prerequisite-hashes,*.provenance}.json`：

```
pinned js files: 39   match master: 0   missing: 1
```

不一致项举例：`lib/interceptor/impl/res/script.js`、
`lib/proxy/mitmproxy/createRequestHandler.js`、`lib/interceptor/index.js`、
`lib/proxy/middleware/InsertScriptMiddleware.js` 等。

同时，全仓库（`PORT.md`、`KOTLIN-MIGRATION.md`、所有 fixture）**没有任何一处把「上游版本」
和「哈希」绑定**。`PORT.md:55` 提到 "dev-sidecar 2.3.1 自身 bug"，但这是散文叙述，不是可校验的锚点。
（`fixtures` 中出现的 "2.3.4" 经核查是 IP `1.2.3.4`，非版本号。）

**影响（这是本次最重要的发现）**：
现有 39 个哈希只能证明"当年生成时上游长这样"，**无法证明对应哪个版本，也无法在今天复核**。
换言之：**oracle 数据的来源不可复现**。一旦有人（人或 AI）改动了 `oracle.json`，
没有任何机制能发现。

### F4 覆盖率：上游 26k 行，Kotlin 16k 行，真正对过答案的只有 5 个测试类

| 侧 | 文件数 | 行数 |
|---|---|---|
| 上游 `mitmproxy/src` | 87 | 15,421 |
| 上游 `core/src` | 63 | 10,610 |
| **上游合计** | **150** | **26,031** |
| Kotlin `netcore/src/main` | 96 | 16,126 |

Kotlin 侧（按包）：

| 包 | 文件 | 行数 |
|---|---|---|
| `net.dns` | 29 | 5,127 |
| `net.proxy` | 23 | 4,011 |
| `net.http` | 18 | 2,632 |
| `net.rules` | 9 | 1,480 |
| `net.runtime` | 10 | 1,433 |
| `net.config` | 6 | 1,357 |
| `net.util` | 1 | 86 |
| **合计** | **96** | **16,126** |

消费 oracle 数据的测试类只有 5 个：
`DnsProviderOracleTest`、`EchConfigListTest`、`IpCandidatePolicyTest`、
`SvcbCodecTest`、`HeaderTransformsTest`。

### F5 有 8 份 oracle 数据**没有任何消费方**

| fixture | 用例数 | Kotlin 侧消费方 |
|---|---|---|
| `native-actions/oracle.json` | 14 | **无** |
| `native-rules/oracle.json` | 35 | **无** |
| `native-schedule/oracle.json` | 20 | **无** |
| `native-script/oracle.json` | 26 | **无** |
| `wave2/dynamic-choice.json` | — | **无** |
| `wave2/hostname-all.json` | — | **无** |
| `wave2/path-rules.json` | — | **无** |
| `wave2/request-transform.json` | — | **无** |

即：动态选路、规则匹配、调度、脚本注入这四块的"标准答案"已经生成好了，但 Kotlin 侧
**从未拿它对比过**。这些正是"选错路 = 全部流量走错"的高危区域。

### F6 没有任何 CI 门禁

`.github/workflows` **不存在**。上述所有比对都不会在提交时自动执行。

### F7 已知的、已经被改掉的上游 bug（**仅记录，未触碰**）

| 编号 | 位置 | 上游行为 | 本仓库处理 |
|---|---|---|---|
| D1 | `mitmproxy/src/lib/interceptor/impl/res/script.js:139` | `pathConfig.script` 未判空，配置含 null 规则时崩溃 | 启动前剔除 `intercepts` 中 null 项（见 `PORT.md:55`） |

按指示：**已修复处一律不动**，此处仅登记，待人类确认这属于"有意的行为偏差"还是"需要保持
bug-for-bug 兼容"。同类偏差一旦存在，就必须有白名单，否则差分结果无法判读。

---

## 3. 为什么「只靠 oracle」不够（与本次审计的核心结论一致）

快照式 oracle 的本质是：**把老程序在若干固定输入上的输出录下来，当标准答案。**

它能保证的：这些固定输入上答案一致。
它不能保证的：

1. **没考的地方**：14~35 条用例相对于 26k 行上游逻辑，是极小样本。
2. **过程**：它只比对的"最终答案"。中间步骤全错、但恰好收敛到同一答案的情况，它看不见
   （例如：本该走 A 分支却走了 B，两者在这批输入上输出相同）。
3. **过拟合**：Kotlin 实现可以照着 fixture 反推，让答案对上而逻辑不等价——AI 生成的代码
   天生倾向于此。**答案全对、过程全错，正是快照 oracle 的盲区。**
4. **来源不可复现**（见 F3）：连"答案本身是否可信"都无法在今天验证。

因此：**oracle 应作为回归底线（防止退化），不能作为等价性的上限证明。**

---

## 4. 建议的验证体系（设计，尚未实施）

按"能不能在没有用户反馈的情况下抓到 bug"排序：

### L0 不变量/性质测试（替代"固定考题"）
不再枚举输入输出，而是断言**必须永远成立的性质**，例如：
- 任何输入下 `parse(serialize(x)) == x`（DNS SVCB、ECH config、规则对象）
- 规则匹配：`match(host)` 命中的规则必须是配置中优先级最高者（对任意随机配置成立）
- 选路：对任意 host 集合，路由结果必须与"逐条线性扫描"的朴素实现一致（差分 oracle：**用两套
  独立算法互相验证**，而不是用录好的答案）
- 代理：任意请求头集合，经过 transform 后必须保持 RFC 允许的语义（header 多重集守恒等）

### L1 差分模糊（differential fuzzing）
同一批随机输入（固定 seed）喂给「上游 JS（真代码）」与「Kotlin」，比对输出。
上游一侧是真执行，所以**不是固定考题，考题由生成器现场造**。
覆盖率反馈取上游分支覆盖（c8），未覆盖分支驱动生成器加码——这是把"未知盲区"变成"可见空白"的唯一机械手段。

### L2 过程轨迹对齐（对应"过程全对"）
在两侧的每个阶段边界输出规范化中间产物（canonical JSON），**逐阶段比对**，定位首个分歧点。
这直接回答"结果对但过程错"的担忧：过程不同必然在某阶段暴露。

### L3 真实流量影子对比（替代"等用户反馈"）
在 debug 构建中让上游 JS 与 Kotlin **同时处理同一条真实请求**，只记录分歧、不上报数据。
这是在没有大量用户的情况下，最接近"真实用户暴雷"的手段。

---

## 5. 需要人类裁决的问题

| 编号 | 问题 | 为什么必须由人定 |
|---|---|---|
| Q1 | 上游版本到底是哪个？`2.3.1` / `2.3.4` / `2.3.5` / 记不清 | 全仓库无记录（F3）。版本不定，哈希与 oracle 都无法复核 |
| Q2 | 能否提供当初那个官方安装包（或解包后的 `mitmproxy/src`） | 这是唯一能**逐字节**复核 39 个哈希的途径（F2/F3） |
| Q3 | `lib/p2p`（1934 行）、`lib/speed`（582 行）、`lib/traffic`（566 行）是有意不移植，还是漏了？ | Kotlin 侧未见对应实现。是"范围外"还是"缺口"，只能人来判 |
| Q4 | D1 这类上游 bug：要 bug-for-bug 兼容，还是允许修？ | 决定差分白名单的范围（F7） |
| Q5 | 是否接受「以 `ds-core@master` 为参考基线」重跑一次全量差分 | master 与发布版存在漂移（F3）。接受则立刻可做，不接受则需等 Q2 |

---

## 6. 复现命令（任何人可重跑）

```bash
# 1) 取上游核心树（本机无法解析 github.com，走 jsdelivr 镜像）
curl -k 'https://data.jsdelivr.com/v1/packages/gh/blue-frontier/ds-core@master?structure=flat'

# 2) 取单个文件
curl -k 'https://fastly.jsdelivr.net/gh/blue-frontier/ds-core@master/mitmproxy/src/lib/dns/util.svcb.js'

# 3) 校验钉住的哈希（Python 3.12）
#    见本次审计脚本：对 port/tests/fixtures/*/source-hashes.json 逐项 sha256 比对
```

已下载的上游源码位置（仓库外，未进版本库）：
`D:/File/User/code/_upstream/ds-core-master/`（213 个文件，1.5 MB）

---

## 7. 本次审计**没有**做的事（避免误解）

- 没有修改任何 Kotlin / JS / 构建脚本。
- 没有清理或移动工作区内的任何文件。
- 没有对"Kotlin 代码是否与上游等价"下结论——本文件只审计**验证手段本身**是否成立。
