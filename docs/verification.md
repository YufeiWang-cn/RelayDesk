# 回归验证手册

[项目首页](../README.md) · [English](verification.en.md) · [启动说明](launch.md) · [操作手册](guide.md) · [API 手册](api.md)

[选择测试](#选择测试) · [启动和模块边界](#启动和模块边界) · [草稿与分组](#草稿与分组) · [审核与修订](#审核与修订) · [列表分页与批量读取](#列表分页与批量读取) · [工作台与业务回归](#工作台与业务回归) · [排期与恢复](#排期与恢复) · [重试与回执](#重试与回执)

## 选择测试

先按 [README 的测试与开发](../README.md#测试与开发) 准备环境。浏览器测试使用已打包的 JAR，改动前端或后端后请重新打包。在仓库根目录可以单独运行以下用例。

```sh
# 核对启动参数、依赖、端口占用和构建输入变更
node --test scripts/start.test.mjs

# 从真实 HTTP 请求复验旧库启动顺序，以及按来源读取冲突的查询计划
mvn -f server/pom.xml "-Dtest=StartupReadinessTest,RetryConflictIndexTest,SnapshotRulesTest" test

# 检查请求体连写两个 JSON 对象时，第一条操作也不会执行
mvn -f server/pom.xml "-Dtest=TaskApiTest#multipleJsonRootsCannotExecuteEvenTheFirstAction" test

# 走完五人首发、失败重试和回执导出
npm --prefix web run test:e2e -- walkthrough.spec.ts

# 验证中英文切换、内置模板搜索、两级审批、排期、投递、导出与重试
npm --prefix web run test:e2e -- language.spec.ts templateCatalog.spec.ts
```

[双语模板验证](../web/e2e/templateCatalog.spec.ts)逐项比对 `/api/templates` 与[共享目录](../server/src/main/resources/template-catalog.json)，检查六个模板的中英文名称和正文、V1 原文与 V2 日期。遇到未知编号、未知版本、日期不一致或自定义内容，必须保留原文。单独修改目录后，旧前端产物也应被打包校验拒绝。

[五人演练](../web/e2e/walkthrough.spec.ts) 使用本地服务，按演练前后的差值核对短信统计。首发应增加 4 次尝试、3 次送达、1 次失败，另有 1 位被拦截。重试后应增加 1 次恢复，首发失败 CSV 的内容应逐字节保持不变。

**验证打包**　在独立副本中，缺少构建入口、引用资源或校验清单时，`mvn -f server/pom.xml -Pweb validate` 应失败。前端构建完成后，修改源码并将时间戳调回过去、重命名源码、向产物目录混入旧文件也会阻止打包。在预览目录生成产物，检查正式目录的清单未变，原本没有清单的旧包仍会被拒绝。保留现有输出再次构建时，清单自身不参与计算。重新构建后运行 `-Pweb clean verify`，核对最终 JAR 中的静态文件集合与内容。见[静态资源校验](../server/build-support/CheckWeb.java)和[临时副本测试](../web/e2e/consoleBuild.spec.ts)。

| 验证方式 | 可以核对什么 |
| --- | --- |
| [Playwright 与本地服务](../web/playwright.config.ts) | Playwright 启动端口 `18479` 的应用，使用内存 H2。浏览器通过 HTTP 操作本地服务，各渠道均模拟投递。 |
| 浏览器路由与时钟 | 丢包用例可先用 `route.fetch()` 完成服务端写入，再中断响应。`route.fulfill()` 也可直接提供预设快照。`page.clock` 只推进页面时间，服务端时钟独立运行。 |
| Java 测试 | MockMvc 在进程内调用 Spring 接口。领域测试传入指定时刻，恢复测试使用独立的临时 H2 文件和可控的 Java 时钟。 |

## 启动和模块边界

在 Windows 上从项目外调用 [start.cmd](../start.cmd)，在 macOS 上运行 [start.command](../start.command)，在 Linux 上执行 [start.sh](../start.sh)。用独立工作区和空闲端口，依次检查中英文提示、就绪地址、重复启动、Ctrl+C 停止和重启后保留分组。详细步骤见[启动说明](launch.md)。Ubuntu、Debian 和 macOS 的自动化检查用[临时副本](../scripts/check-launch.sh)捕获浏览器目标地址，避免打开桌面窗口。

**Linux 启动检查**　对照同一提交的 `unix-launcher` 和 `debian-launcher` 日志，确认两组任务都覆盖 `ubuntu-24.04`（x64）与 `ubuntu-24.04-arm`（ARM64）。Debian 12 使用原生架构的 `node:22-bookworm` 容器，与 Ubuntu 主机共享内核。验证范围包括发行版工具链和运行环境，未覆盖独立 Debian 内核及桌面交互。

1. 核对运行器、内核、Node.js 和 Java 架构一致。分别用两种语言验证启动提示，在包含空格和中文的目录执行 `start.sh --build-only --lang=en`。Debian 的上级进程专门设为 `LC_ALL=C`，以验证 UTF-8 回退。
2. 用 `start.sh --lang=en` 启动，核对 `/api/readiness` 返回 `application=RelayDesk` 和 `ready=true`，检查首页包含 RelayDesk 和 `id="app"`，浏览器目标地址带有 `?lang=en`。
3. 新建分组后停服，再以 `--no-browser --lang=zh` 启动。再次核对就绪状态，确认分组可读取、未打开新页面、构建标记未变化。

**Windows 原生启动检查**　在同一提交的 [GitHub Actions](../.github/workflows/verify.yml) 日志中，分别核对 `windows-latest`（x64）和 `windows-11-arm`（ARM64）两个任务。

1. 核对 Windows、Node.js 和 Java 报告的架构。x64 任务应分别为 `X64`、`x64`、`amd64`，ARM64 任务应分别为 `Arm64`、`arm64`、`aarch64`。在 ARM64 上使用模拟运行的 x64 工具不能通过此项检查。
2. 从干净的工作区运行 `start.cmd --build-only`，再次执行后确认已验证的 JAR 得到复用，`server/target/.relaydesk-launch` 和 `server/target/relaydesk-0.1.0.jar` 的修改时间都不变。
3. [Windows 启动测试](../scripts/check-launch.ps1)在空闲的本机端口使用内存 H2，以 `--no-browser --lang=en` 启动。启动核对期间可暂时收到 `503`。确认 `/api/readiness` 在 90 秒内返回 `200`、`application=RelayDesk` 和 `ready=true`，再检查 `/?lang=en` 返回 `200`，且 HTML 中包含 RelayDesk 和 `id="app"`。

| 场景 | 预期结果 | 验证入口 |
| --- | --- | --- |
| 旧库正在恢复，前代重试回退至待发送 | 真正的 HTTP 服务在核验前返回 503，核验后异常记录返回 409，仅保留已完成的后代回执。工作台保留明确被拒绝的排期输入。 | [启动验证](../server/src/test/java/io/relaydesk/StartupReadinessTest.java) · [页面确认](../web/e2e/uncertain.spec.ts) |
| 旧冲突需要补齐索引，或来源已修复 | 按原件编号定位冲突，健康来源的派发不解析无关冲突。修复后同步清除索引。 | [冲突查询](../server/src/test/java/io/relaydesk/RetryConflictIndexTest.java) · [独立校验](../server/src/test/java/io/relaydesk/SnapshotRulesTest.java) |
| 完整目录和摘要接口发生切换 | 打开一组关联详情不会丢失其他任务，全局统计不会缩小成当前关联记录。 | [工作台状态](../web/e2e/workbenchState.spec.ts) |
| Java 报表和旧接口浏览器统计 | 用[同一批样例](../server/src/test/resources/delivery-follow-up-cases.json)验证跟进状态和优先级，核对老版本说明及 CSV 结果。 | [Java](../server/src/test/java/io/relaydesk/FollowUpPolicyTest.java) · [浏览器](../web/e2e/followUp.spec.ts) |

## 草稿与分组

| 场景 | 预期结果 | 验证入口 |
| --- | --- | --- |
| 创建成功后丢失响应 | 原身份和原内容重试沿用同一请求标识，服务返回 `200`，列表中只有一份草稿。换内容复用标识返回 `409`。 | [创建丢包](../web/e2e/retry.spec.ts) · [任务接口](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| 创建响应中断后，另一页用同样人数换了名单 | 回放原请求后和确认差异时都读取最新关联历史。任务状态再次变化时重新确认，读取失败时保留原请求。 | [恢复核对](../web/e2e/retry.spec.ts) |
| 编辑已经落库，响应中断后成功读取新版本 | 通知同浏览器中的另一页重新查询。两页均显示新名单，服务端只有一次编辑事件。 | [跨页恢复](../web/e2e/tabUpdates.spec.ts) |
| 修改名单后丢失响应，刷新也失败 | 保留输入，重开详情仍显示「待核对」。核实新名单后才可送审，历史中只增加一次编辑。 | [编辑中断](../web/e2e/draftSafety.spec.ts) |
| 标题或分组名只有零宽字符或空白占位符 | 表单拦截不可见名称。直接提交不可见名称、数字或布尔值返回 `400`。带有 emoji 的正常名称可保存。 | [表单校验](../web/e2e/draftSafety.spec.ts) · [任务接口](../server/src/test/java/io/relaydesk/TaskApiTest.java) · [分组接口](../server/src/test/java/io/relaydesk/GroupApiTest.java) |
| 另一页面更新或删除分组 | 加入名单前重新核对成员。版本冲突、读取失败或合并超限时保留当前输入，已保存任务的名单不变。 | [分组合并](../web/e2e/groups.spec.ts) · [分组快照](../server/src/test/java/io/relaydesk/GroupApiTest.java) |
| 创建草稿后响应丢失，加入分组新增 0 位 | 保留旧请求、原输入及提示，核对后仍只有一份草稿。 | [草稿核对](../web/e2e/groups.spec.ts) |
| 分组写入响应丢失 | 只读核对结果，读取失败时保留输入，避免再次提交。删除结果不明确且有隔离分组时，按编号核对，正常分组仍可加入名单。 | [分组核对](../web/e2e/groups.spec.ts) |

## 审核与修订

| 场景 | 预期结果 | 验证入口 |
| --- | --- | --- |
| 同一待初审版本同时收到通过和驳回 | 一个请求返回 `200`，另一个返回 `409`。版本从 2 变为 3，历史只增加一条决定。 | [并发审核](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| 同一请求体连写提交和取消 | 返回 `400`，草稿的状态、版本和事件均保持原样。 | [请求校验](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| 创建人自审，或管理员初审后继续复核 | 通过和驳回都受身份限制，越权请求返回 `403`。 | [身份切换](../web/e2e/permissions.spec.ts) · [审核权限规则](../server/src/main/java/io/relaydesk/domain/Actor.java) |
| 连点、重复触摸或按住回车 | 下一步仍须单独确认，初审不会连带完成复核或发送。 | [输入操作](../web/e2e/review.spec.ts) |
| 只改 `RD-1002` 修订稿的标题 | 沿用调研模板且未补日期时，送审返回 `409`。补齐日期后新稿使用 V2，原件保留 V1 正文和驳回意见。 | [日期模板](../server/src/test/java/io/relaydesk/DateTemplateApiTest.java) · [修订示例](api.md#7-根据驳回意见创建修订版) |
| 新旧名单人数相同但成员或顺序变化 | 两级审核都可查看新增、移除的完整编号和共同成员的顺序变化。 | [修订对比](../web/e2e/variables.spec.ts) |

## 列表分页与批量读取

以下用例使用独立的内存数据库和模拟任务。批量读取按实际解析的快照数量断言，运行耗时随设备变化。

```sh
mvn -f server/pom.xml "-Dtest=TaskPageTest,TaskPageApiTest,SnapshotIsolationTest" test
npm --prefix web run test:e2e -- pagination.spec.ts isolation.spec.ts
```

| 场景 | 预期结果 | 验证入口 |
| --- | --- | --- |
| 1,000 条创建序号不连续的任务，读取中再插入一条 | 每批 100 条，原有任务各解析一次，无遗漏、无重复。重新读取首页可见新任务。 | [H2 分页与启动恢复](../server/src/test/java/io/relaydesk/TaskPageTest.java) |
| 已完成任务中仍有等待投递的回执 | 只隔离异常任务，拒绝导出矛盾的回执，可信快照恢复后可重新读到该任务。 | [快照隔离与复查](../server/src/test/java/io/relaydesk/SnapshotIsolationTest.java) |
| 整页隔离、尾页不足一批、无效或重复参数 | 空页仍可继续，末页无游标，非法请求返回 400。无分页参数时保持完整数组。 | [列表接口](../server/src/test/java/io/relaydesk/TaskPageApiTest.java) |
| 后页失败、游标重复或编号重复 | 页面保留旧列表与隔离提示，停止续页并提供重试。 | [工作台分页](../web/e2e/pagination.spec.ts) |

## 工作台与业务回归

| 场景 | 核对结果 | 验证入口 |
| --- | --- | --- |
| 重试完成，任务摘要很慢或失败 | 投递分析单独重新查询。返回前停用导出，返回后 CSV 中只保留仍未送达的编号，最近投递编号指向本次重试。 | [统计与下载](../web/e2e/reportRefresh.spec.ts) |
| 服务端已投递但响应丢失，首次核对也失败 | 轮询前和重载后，受影响通道与全部通道禁止下载。核对并刷新后再读取 CSV，已恢复编号不在文件中。 | [结果核对](../web/e2e/reportRefresh.spec.ts) |
| 投递完成后关闭详情 | 摘要与报表版本相同，无论报表是否已返回都只统计一次。后续独立投递和手动刷新仍更新统计。 | [请求计数](../web/e2e/reportRefresh.spec.ts) |
| 跨 UTC 日期的首个统计请求失败 | 保留通道和上一次统计，隐藏跟进建议并停用下载。服务恢复后，无需写入任务即可自动核对。 | [跨日恢复](../web/e2e/reportRefresh.spec.ts) |
| 多条写入待核对，其中一条查询失败 | 其他行正常刷新，新建按钮可用，查不到的行保留待核对标记。 | [工作台局部恢复](../web/e2e/workbenchRecovery.spec.ts) |
| 详情读到页外投递变化、重试申请响应丢失、单个通道查询失败 | 旧建议和下载不可用，核对后导出实际剩余编号。查询失败仍能切换通道。 | [统计与下载](../web/e2e/reportRefresh.spec.ts) |
| 申请响应丢失后刷新、重载或轮询发现申请 | 合并同一首发的读取，不重发申请。模板或任务列表加载失败时仍能刷新当前通道报表。 | [报表与申请核对](../web/e2e/reportRefresh.spec.ts) |
| 无关草稿持续变更 | 原详情可正常打开。同一待核对操作复用进行中的读取，真正的新版本仍需追读。 | [工作台更新](../web/e2e/workbenchRecovery.spec.ts) |
| 详情或关联版本核对返回前目标离开筛选，或筛选外出现新申请 | 列表连续更新时再次核对，关联版本变化时更新详情，旧操作不再出现。 | [关联详情](../web/e2e/workbenchRecovery.spec.ts) |
| 派生申请已保存但后续读取失败，或关联详情晚于其他标签的操作返回 | 先广播保存结果，重查时只读最新一代。晚到的详情不能重新显示已失效的操作。 | [跨标签与慢响应](../web/e2e/workbenchRecovery.spec.ts) |
| 统计候选记录的摘要阶段错误、重试来源丢失、隔离后刚恢复快照 | 统计依据快照核对，后台分批修复索引。隔离标记清除前，查看、导出与派生操作保持一致。 | [索引和接口恢复](../server/src/test/java/io/relaydesk/ProjectionRecoveryTest.java) |
| 到站提醒延迟 299 秒，摘要回填写入曾失败 | 核对原排期一致后立即处理，定时索引不匹配的记录仍待复查。 | [排期核对](../server/src/test/java/io/relaydesk/ProjectionRecoveryTest.java) |
| 显式 V1 自带日期，或 V2 缺少版本和变量且正文末尾有空白 | 保留明确标记的 V1。疑似缺失元数据的 V2 隔离待核对，过期后不会继续投递。 | [历史快照](../server/src/test/java/io/relaydesk/HistoricalAudienceTest.java) |
| 名单重复、超限或全部拦截 | 暂停不合规的排期、重试和重新申请。历史零尝试记录不覆盖最近实际投递编号。 | [名单与回执](../server/src/test/java/io/relaydesk/HistoricalAudienceTest.java) |
| 两个线程回填同一记录，先成功后失败 | 迟到的失败不能写回隔离标记。即使内存队列为空，复查也能发现数据库中的遗留标记。 | [并发回填](../server/src/test/java/io/relaydesk/IndexRepairTest.java) |
| 排期时间索引丢失，或回填后转人工确认 | 健康摘要仍可筛选，缺时记录列为待核验。调度按快照恢复，迟到 299 秒的到站提醒当轮派发。清除隔离会更新报表标识。 | [调度恢复](../server/src/test/java/io/relaydesk/IndexRepairTest.java) |
| 排期缺失复核、身份冲突，或重试未匹配首发失败名单 | 隔离并停止派发，旧格式未记录身份的有效审批仍可用。 | [恢复校验](../server/src/test/java/io/relaydesk/ActiveHistoryRecoveryTest.java) |
| 来源自指、同源旧排期回滚、排期时间矛盾或已知提交与审核身份冲突 | 给出隔离诊断，异常记录不能执行。同一首发并发写入仅保留一次实际重试。 | [恢复校验](../server/src/test/java/io/relaydesk/ActiveHistoryRecoveryTest.java) |
| 重试中同时出现恢复、失败和被拦截的编号 | 页面与 CSV 排除已恢复编号，按每个剩余编号显示实际投递任务及建议。 | [历史回执](../server/src/test/java/io/relaydesk/HistoricalAudienceTest.java) · [名单下载](../web/e2e/insights.spec.ts) |
| 摘要筛选、翻页与关联申请 | 首屏只返回 8 条摘要，按名称和编号跨页查找，打开详情才读取关联快照，失效版本无法修改摘要。 | [工作台接口](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) · [浏览器](../web/e2e/workbench.spec.ts) |
| 连续输入关键词及慢请求返回 | 连续提交中文或表情符号只查最终输入。粘贴与清空立即查询，切换视图保留有效刷新。 | [工作台搜索](../web/e2e/workbench.spec.ts) |
| 稀疏或密集的待审核筛选、空结果和关联查询 | 根据命中数选择分页索引。空结果省略取页，关联详情和版本查询使用相同的索引分支。 | [查询计划](../server/src/test/java/io/relaydesk/WorkbenchQueryPlanTest.java) · [取页次数](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) |
| H2 巡检、空隔离复查与摘要查询 | 对照执行计划和扫描量，检查计数与分页。 | [执行计划](../server/src/test/java/io/relaydesk/WorkbenchQueryPlanTest.java) |
| 升级旧库时摘要回填失败 | 暂时禁止写入摘要，模拟无排期的旧草稿首次回填失败。恢复写入后，后台复查能让任务重新出现在列表，更新变更标识且保留原版本。 | [分页和恢复](../server/src/test/java/io/relaydesk/TaskPageTest.java) |
| 旧库待核验、隔离和索引写入失败 | 待核验与已隔离分别计数，无法投影的来源编号保留原因。连续写入失败时，同批已修复的正常任务仍能恢复显示。 | [复查和回填](../server/src/test/java/io/relaydesk/TaskPageTest.java) · [工作台计数](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) |
| 筛选失败、详情迟到或跨过 UTC 午夜 | 隐藏与当前筛选不符的行，保留编辑内容和关闭操作。即使任务没有写入，跨日后也重新核对重试资格。 | [工作台操作与跨日](../web/e2e/workbenchNavigation.spec.ts) |
| 8 条任务一起送审 | 一个变更标识触发一次当前页查询，8 条状态同时更新。 | [批量变更](../web/e2e/workbench.spec.ts) |
| 创建响应丢失，原记录随后被隔离 | 409 带隔离错误码，恢复后复用同一请求标识，只保留原任务。 | [隔离重放](../web/e2e/retry.spec.ts) |
| 一条分组记录损坏 | 正常分组仍可加入，面板显示异常数量，恢复后提示消失。 | [分组](../web/e2e/groups.spec.ts) |
| 导出重试后的剩余名单 | 原始失败和重试失败文件保持各自的行数，汇总只含未恢复编号及最近投递编号。 | [名单和导出](../web/e2e/workbench.spec.ts) |
| 三个通道使用相同编号 | 临时失败重试恢复，持续失败保留对应的通道原因。 | [模拟投递](../web/e2e/simulation.spec.ts) |
| 旧活动更改排期 | 重新核对并记录对应计划。历史记录保留未记录状态。 | [活动记录](../web/e2e/legacyEvent.spec.ts) |

## 排期与恢复

对无日期的旧活动确认，验证未确认时无法新建重试、重新申请、排期或手动发送。变更发送时间后页面清除勾选。见[接口校验](../server/src/test/java/io/relaydesk/LegacyEventApiTest.java)和[排期确认](../web/e2e/legacyEvent.spec.ts)。

隔离测试覆盖单条损坏记录、V2 活动及调研缺少日期或正文日期与变量不一致、固定拦截状态丢失，以及原排期索引恢复。真实 V1 和历史终态回执保持可读。[日期和回执恢复](../server/src/test/java/io/relaydesk/DeliveryRecoveryTest.java) · [隔离提示](../web/e2e/isolation.spec.ts)

| 场景 | 预期结果 | 验证入口 |
| --- | --- | --- |
| 详情停在「待发送」筛选，等待本地服务到期投递 | 排期期间不能手动发送。只出现一次 `SYSTEM` 投递事件，时间不早于计划时间。页面切回全部回执并启用下载。 | [实际定时投递](../web/e2e/schedule.spec.ts) |
| 设置排期或撤销时丢失响应 | 先读回任务核对。旧版本、缺少回执或回执与终态不符的响应不能自动解除「待核对」。核对未提交、迟到提交和并发决定三种情况。 | [排期核对](../web/e2e/uncertain.spec.ts) |
| 保持「待核对」时整页重载 | 仍为原版本时保持锁定，等待时间不重新起算。无法使用会话存储时提示不要重载。 | [中断后重载](../web/e2e/uncertain.spec.ts) |
| 确认页跨过 UTC 零点，或服务错过投递窗口 | 模拟页面跨日后确认按钮停用。服务端优先检查正文日期，仍有效时才按最大延迟决定投递、过期或等待人工确认。 | [浏览器时钟与时区](../web/e2e/policy.spec.ts) · [领域边界](../server/src/test/java/io/relaydesk/domain/TaskTest.java) |
| 重启时存在历史任务或已撤销的排期 | 恢复缺失的日期索引，已取消和已撤销的排期不再触发。同一批次跨过零点时按每条任务的处理时间判断。 | [调度恢复](../server/src/test/java/io/relaydesk/FileRecoveryTest.java) |
| 积压与轮转 | 201 条任务在预算允许时连续处理。501 条达到每轮 5 批上限后保留游标。临近截止时避免默认推荐最后一秒。 | [调度](../server/src/test/java/io/relaydesk/ScheduledDeliveryTest.java) · [排期](../web/e2e/policy.spec.ts) |
| 500 条已隔离的到期任务排在健康提醒之前 | 延迟 299 秒的健康提醒能在第一轮完成检查。隔离项不占用正常批次，恢复后重新按原时间判定。 | [调度队列与恢复](../server/src/test/java/io/relaydesk/TaskPageTest.java) |
| 同时到期 101 条提醒，取出前 100 条后取消一条 | 分别在读快照前、条件写入前取消。第 101 条在延迟 299 秒时完成，到 301 秒仍只投递一次。首批全部无法处理时，后续任务仍可执行，修复后回扫首批。 | [调度批次与并发](../server/src/test/java/io/relaydesk/ScheduledDeliveryTest.java) |
| 另一个标签页撤销、取消或重设排期 | 原页面读回新版本后，详情状态与服务端一致，旧版成功提示消失。 | [跨标签核对](../web/e2e/schedule.spec.ts) |
| 本地时间重复或不存在 | 纽约秋季回拨时分别核对两次 01:30 对应的 UTC 时刻。春季跳时期间拒绝不存在的时间。 | [夏令时排期](../web/e2e/timezone.spec.ts) |
| 保持日期表单打开跨过 UTC 零点 | 保留名单和名称，立即更新日期错误与预览。已提交但丢失响应的原请求仍能核对。 | [跨日与重放](../web/e2e/retry.spec.ts) |
| 同一浏览器的两个标签页同时操作 | 远期排期被撤销后原页主动读取新版本。草稿输入、驳回意见和本页身份保留，旧版保存返回冲突。 | [跨标签通知](../web/e2e/tabUpdates.spec.ts) |
| 新到期任务持续加入、扫描查询中断 | 按本轮截止时间读完后回扫已修复的记录。扫描失败保留上次成功时间，恢复后按当前延迟处理。 | [调度回扫与统计](../server/src/test/java/io/relaydesk/ScheduledDeliveryTest.java) |
| 首批 100 条已完成，下一批开始前数据库异常关闭 | 重开后原有回执不变，延迟 301 秒的第 101 条到站提醒只写入一次过期事件。 | [批次恢复](../server/src/test/java/io/relaydesk/FileRecoveryTest.java) |
| 查看调度状态时接口中断或返回无效数据 | 保留上次结果并提示重试，恢复后再更新。隐藏页面暂停轮询，通道筛选不改变全局统计。 | [调度状态卡](../web/e2e/schedulerHealth.spec.ts) |
| 数据库异常停止或重复初始化样例 | 重开文件库后能读回已保存的草稿和送审结果，原标识重放返回最新快照。再次初始化样例保留已有审核决定。 | [文件恢复](../server/src/test/java/io/relaydesk/FileRecoveryTest.java) · [样例初始化](../server/src/test/java/io/relaydesk/DemoTasksTest.java) |

文件恢复测试对临时库执行 `SHUTDOWN IMMEDIATELY` 后重新连接。覆盖范围限于 H2 异常停止与重开，未模拟强制终止应用进程、断电或硬件故障。

## 重试与回执

| 场景 | 预期结果 | 验证入口 |
| --- | --- | --- |
| 失败项重试后回看首发 | 仅原任务的失败项进入新草稿，重新审核。两份任务各自保留正文、回执和事件。 | [重试与历史](../web/e2e/desk.spec.ts) · [任务模型](../server/src/main/java/io/relaydesk/domain/Task.java) |
| 升级时丢失重试来源，前代回退或后代损坏 | 禁止派发已取消的前代。仍有效的到站提醒延迟 299 秒时可派发。 | [旧库恢复](../server/src/test/java/io/relaydesk/RetryHistoryTest.java) |
| 投递标记与快照来源不同 | 暂停涉及的两个首发的重试，其他首发仍可处理。恢复可信快照后重新核对。 | [来源冲突](../server/src/test/java/io/relaydesk/RetryHistoryTest.java) · [异常提示](../web/e2e/isolation.spec.ts) |
| 前代正文不一致或存在 500 个已取消前代 | 拒绝不一致的申请且不留新草稿。复用已核实的解析结果，同版本快照变化时重新校验。 | [历史核对与解析计数](../server/src/test/java/io/relaydesk/RetryHistoryTest.java) |
| 并发重新申请或响应丢失 | 同一来源、类型和代次只生成一份草稿。重放返回直接下一次申请的最新快照。 | [申请历史与丢包](../web/e2e/reapply.spec.ts) · [并发申请](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| 其他页面已重新申请或修改申请 | 界面核对关联历史，打开最新代。确认期间禁用会丢失输入的跳转，关联请求失败可在弹窗内直接重试。 | [申请历史与弹窗](../web/e2e/familyUpdates.spec.ts) |
| 报表慢于轮询周期，同时持续更新任务 | 先展示第一份完整统计，再合并后续刷新。普通草稿操作不触发重新统计，切换通道后迟到的结果不能覆盖当前数据。 | [报表刷新](../web/e2e/reportRefresh.spec.ts) · [变更标识](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) |
| 同一编号在多个任务中失败 | 按原任务、通道和收件人匹配恢复记录。拦截和重试不增加首发尝试数。 | [筛选本地服务返回的任务](../web/e2e/insights.spec.ts) · [预设回执组合](../web/e2e/outcomes.spec.ts) |
| 下载过程中切换筛选，或收到 HTML 错误页 | 文件仍按点击时的筛选生成。错误页不会保存为 CSV，可重新下载。 | [下载测试](../web/e2e/export.spec.ts) |
| 导出期间查看操作记录，或跨标签页继续旧版驳回 | 按原筛选完成下载，旧版驳回返回冲突且不改变已生效的审批。 | [切换页签与审批冲突](../web/e2e/exportTabs.spec.ts) |
| 2,000 次首发中成功 1,997 次 | 首次和最终送达率均按一位小数四舍五入为 99.9%。 | [送达率取整](../web/e2e/outcomes.spec.ts) |
| 首发或重试过期 | 未投递和拦截单独统计。过期 CSV 使用过期记录时间，只有重试行填写来源编号。 | [预设任务和下载响应](../web/e2e/outcomes.spec.ts) · [服务端 CSV 字节校验](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
