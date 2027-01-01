<div align="center">

**简体中文** · [English](README.en.md) ｜ **[快速启动](#快速启动)** · [使&NoBreak;用&NoBreak;指&NoBreak;南](docs/guide.md) · [界&NoBreak;面&NoBreak;展&NoBreak;示](#界面展示) · [问&NoBreak;题&NoBreak;反&NoBreak;馈](https://github.com/YufeiWang-cn/RelayDesk/issues)

</div>

[![RelayDesk 多渠道群发演练，展示 Windows、macOS 和 Linux 支持，以及内置任务控制台和投递统计](docs/images/hero.png)](docs/images/hero.png)

<div align="center">

[![Verify](https://github.com/YufeiWang-cn/RelayDesk/actions/workflows/verify.yml/badge.svg)](https://github.com/YufeiWang-cn/RelayDesk/actions/workflows/verify.yml)
**Java 17** · **Spring Boot** · **Vue 3** · **TypeScript** · **H2**

[五人演练](#演练一次群发) · [业务流程](#业务流程) · [投递分析](#投递分析) · [系统架构](#系统架构) · [测试与开发](#测试与开发) · [跨平台启动](docs/launch.md) · [API 示例](docs/api.md)

</div>

# RelayDesk · 多渠道消息投递沙箱

RelayDesk 让你在一台电脑上走完短信、邮件和 RCS 富媒体消息的群发流程。从选择模板、准备名单，到两级审核、定时投递、导出回执，每一步都能在浏览器中操作。

**工作台支持简体中文和 English。** 在右上角选择语言，当前语言会高亮。窄屏上「简体中文」会缩写为「中文」。编辑或审批时也能在弹窗顶部切换，已填内容会保留。浏览器允许本地存储时，下次访问同一地址会沿用你的选择。

## 界面展示

[![群发任务控制台，8 个示例任务中有 2 个待审核、1 个待发送、3 个已完成](docs/images/console.png)](docs/images/console.png)

**5 位收件人，3 位送达，1 位失败，1 位被拦截。任务为什么显示「已完成」？** 在下面的演练里，你可以查到每位收件人的结果，只重试失败的那一位，再核对首发和重试各自的审批记录与 CSV。

> 所有投递均在本机模拟。只使用虚拟编号，无需短信网关、邮件账号或外部数据库。演示身份可自由切换，不能用于真实登录认证。

| 想了解什么 | 阅读入口 |
| --- | --- |
| 如何处理驳回、错过排期或请求中断 | [操作手册](docs/guide.md) |
| 如何用 curl 创建、审批和查询任务 | [API 手册](docs/api.md) |
| 如何验证并发、重放、异常恢复和统计结果 | [回归验证手册](docs/verification.md) |

## 快速启动

建议使用 JDK 17、Maven 3.9、Node.js 22 LTS（22.12 以上）和随附的 npm。最低版本和旧系统限制见[跨平台启动说明](docs/launch.md)。下载仓库并解压到可写目录，或用 Git 克隆到本地。首次构建需要联网下载缺少的依赖。

| 平台 | 启动方式 | 从终端直接进入英文版 |
| --- | --- | --- |
| Windows | 双击 [start.cmd](start.cmd) | `.\start.cmd --lang=en` |
| macOS Intel 和 Apple Silicon | 双击 [start.command](start.command) | `./start.command --lang=en` |
| Linux（含 Ubuntu 和 Debian） | 在终端执行 [start.sh](start.sh) | `sh ./start.sh --lang=en` |

三个入口都使用 [scripts/start.mjs](scripts/start.mjs)，也可以在项目根目录执行 `node scripts/start.mjs`，或用 `node scripts/start.mjs --lang=en` 启动英文版。启动脚本检查依赖、构建前端、运行 Java 测试并校验 JAR。服务完成启动核对后自动打开浏览器。保留命令窗口，按 Ctrl+C 停止服务。

普通启动时，如果同一端口已有就绪的 RelayDesk，脚本会直接复用，不检查代码更新。更新源码或更换端口前，请先停止旧服务。同一数据目录只运行一个实例。

首次打开默认使用简体中文，也可用 `--lang=en` 直接进入英文版。切换语言不会重新提交表单。内置模板和样例提供英文展示，用户输入、已保存的正文、接口字段及 CSV 格式保持原样。[English user guide](docs/guide.en.md)

以下选项适用于三个启动脚本和直接执行的 Node.js 命令。

| 选项 | 用途 |
| --- | --- |
| `--lang=zh` 或 `--lang=en` | 指定脚本提示和本次打开的页面语言，省略时使用系统区域和浏览器已保存的选择 |
| `--port=8081` | 指定其他本地端口。端口被其他应用占用时脚本会退出，不会停止已有进程 |
| `--no-browser` | 保留服务和终端输出，不自动打开浏览器 |
| `--build-only` | 只准备可运行的 JAR |
| `--rebuild` | 重新构建并验证，即使源码和 JAR 未变 |

脚本始终以项目根目录作为工作目录，数据保存在此处的 `data/`。首次成功构建后会记录源码和 JAR 的摘要，后续内容不变时直接启动。该检查包含前后端共用的报表规则。若依赖已经安装且与锁文件相符，脚本会复用它们。缺失或不匹配时会执行 `npm ci`，请保持网络可用。

### 手动构建与启动

```sh
git clone https://github.com/YufeiWang-cn/RelayDesk.git
cd RelayDesk
npm --prefix web ci
npm --prefix web run build
mvn -f server/pom.xml -Pweb clean verify
java -jar server/target/relaydesk-0.1.0.jar
```

打开 **[http://127.0.0.1:8080](http://127.0.0.1:8080)**。首次启动会看到 6 份模板和 8 条示例任务。控制台与后端已打进同一个 JAR，后续可在同一目录直接执行最后一条命令。

Vite 会记录[前端构建输入](web/build-inputs.txt)和产物的文件路径与内容摘要。用 `--outDir` 单独构建预览时，清单写在预览目录。Maven 的 `-Pweb` 配置使用 `web/dist` 作为发布目录，会在打包前和 `verify` 时核对这两组摘要，保留旧时间戳的源码替换、文件增删和产物变化都会触发检查。若校验失败，请重新执行 `npm --prefix web run build` 和 Maven 命令。`verify` 还会核对 JAR 的静态文件集合及内容。单独运行后端测试无需启用 `web` 配置。

H2 把任务和分组保存在**启动目录**下的 `data/`。需要空白环境时，在新目录中用 JAR 的绝对路径启动，并附加 `--relaydesk.seed=false`。这个开关只关闭示例初始化，不会清空已有数据。

从旧版升级前，建议停服备份 `data/`。首次启动会为历史任务补齐摘要和重试来源，检查已有的投递记录，核对完成后才开始调度。记录较多时可能需要额外时间。

## 演练一次群发

1. 用默认身份「创建人」点击「新建任务」。输入「周末到站提醒」，选择「短信 · 包裹到站提醒」。
2. 点击「填入示例」。可以在末尾再加一次 `demo-001`，观察重复编号如何合并。点击「创建草稿」。
3. 点击「提交初审」，核对名单并确认。在详情中切换为「初审员」，点击「初审通过」并确认。
4. 切换为「复核员」，点击「复核通过」并确认。任务进入「待发送」，此时还没有投递。
5. 切回「创建人」，选择「模拟发送」。确认 4 位待投递、1 位已拦截后执行，打开「收件人与回执」。

| 虚拟收件人 | 首发结果 | 原因 |
| --- | --- | --- |
| `demo-001`、`demo-002`、`demo-025` | 3 位送达 | 普通编号按成功处理 |
| `demo-010` | 1 位失败 | 尾号为 0 模拟首次投递失败 |
| `demo-013` | 1 位拦截 | 与 `demo-099` 一样，在准备名单时就被拦截 |

**已完成**表示本轮处理结束。实际尝试投递 4 位，首次送达率为 3 ÷ 4，即 **75%**。

在「收件人与回执」中筛选「发送失败」，点击「导出 CSV」保存首发失败记录。选择「重试失败项」和「创建重试草稿」，确认新草稿只有 `demo-010`。按第 3 至 5 步重新送审和模拟发送，这次应为 **1 位待投递、0 位拦截**。

在重试任务中筛选「已送达」并导出 CSV，再点「查看原任务」，确认首发的失败回执仍在。两份文件里的 `demo-010` 分别记录了失败和恢复送达。在「投递分析」查看重试恢复人数的变化。打开两份任务的「操作记录」，可以分别核对创建人、初审员、复核员和发送时间。[查看这个场景的端到端测试](web/e2e/walkthrough.spec.ts)

### 比较三种通道

[![RelayDesk · 多渠道消息投递沙箱](docs/images/relaydesk.svg)](docs/images/relaydesk.svg)

用 `demo-991, demo-992, demo-993` 分别创建短信、邮件和 RCS 任务。在「收件人与回执」查看失败原因，再申请一次重试。临时失败会恢复，持续失败仍保留失败原因。其他编号沿用原有规则。

| 虚拟编号 | 短信 | 邮件 | RCS |
| --- | --- | --- | --- |
| `demo-991` | 临时失败 | 持续失败 | 送达 |
| `demo-992` | 送达 | 临时失败 | 持续失败 |
| `demo-993` | 持续失败 | 送达 | 临时失败 |

[操作手册](docs/guide.md)还介绍了模板日期、定时投递、驳回与修订、请求中断、多标签页冲突、重试限制和数据恢复。

## 业务流程

任务创建人不能自审，同一身份也不能承担两级审核。两次审核通过后，创建人可以立即模拟发送，或设置一个未来时间。**实线**表示同一任务的状态变化，**虚线**表示从历史记录创建一份需要重新审核的新草稿。

[![任务从草稿经初审、复核进入待发送，可手动或定时投递。图中还标明驳回、重试、取消、人工确认和过期的处理方式](docs/images/workflow.svg)](docs/images/workflow.svg)

| 用内置任务试一试 | 操作 | 核对结果 |
| --- | --- | --- |
| `RD-1002` 体验日满意度调研 | [根据驳回意见补上截止日期](docs/guide.md#修订与模板日期) | 原件保留 V1，修订稿使用带日期的 V2 正文 |
| `RD-1004` 本周精选 · 阅读清单 | [预约 30 秒后发送](docs/guide.md#定时投递) | 排期和实际投递各有一条记录，系统投递标明操作者 |
| `RD-1006` 自提点到站通知 | [筛选失败回执并导出](docs/guide.md#回执导出) | 8 行失败记录，拦截项单独保留 |
| `RD-1008` 周末影像展 · 首场邀请 | [在两个标签页同时审核](docs/guide.md#请求中断) | 只有第一个版本匹配的决定生效 |

### 在两个标签页审核

在两个标签页打开待初审的 `RD-1008`。在第二页用管理员身份填写驳回意见，暂不确认。回到第一页用初审员通过初审。此时第二页会保留尚未提交的意见。按旧版本确认驳回会收到版本冲突提示，刷新后任务仍是「待复核」。[查看跨页更新规则](docs/guide.md#跨标签更新)

### 错过排期

若服务在排期期间停止，重启后会先检查正文日期，再按模板检查最大延迟。超时的任务可能过期或等待人工确认。只有创建该任务的身份能选择「恢复待发送」，恢复后仍需另行选择投递方式。[查看六种模板的延迟规则](docs/guide.md#延迟与过期)

### 请求中断后如何核对

连接中断后，原请求仍可能生效。先[核对操作结果](docs/guide.md#请求中断)，再决定是否继续。如果浏览器提示无法暂存，请保留当前标签页，不要刷新。

| 中断时的操作 | 恢复连接后 |
| --- | --- |
| 创建草稿 | 在原标签页使用原身份，保持名称、模板、日期和名单顺序不变，点「核对旧请求」 |
| 编辑、审批或排期 | 复制未保存的输入，按提示点「返回核对最新任务」或「重试刷新」，核对版本和操作记录 |
| 重试或修订 | 打开原任务，按提示点「重新查询最新申请」，只读取历史，不重复提交 |
| 修改分组 | 点「刷新分组」，比对成员后再继续 |

[任务数据检查](docs/guide.md#任务数据检查)列出了异常记录的恢复步骤。请先记下编号和原因，停服并备份当前数据，再核对备份之后的排期和投递记录，避免重复发送。

## 投递分析

**送达率 =（首次送达 + 重试恢复）÷ 首发尝试**。同一个编号在不同任务中分别计数。重试恢复只匹配同一通道、同一原任务中的失败编号。拦截、过期未投递和重试尝试都不会扩大分母。

以下两条重试路径都从**未改动的内置数据**出发。每个原任务只能实际重试一次，请任选一条演练。若已完成上面的五人演练，控制台还会计入你新建的任务。

| 场景 | 首发尝试 | 首次送达 | 重试恢复 | 仍未送达 | 送达率 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 初始数据 | 175 | 159 | 0 | 16 | 90.9% |
| `RD-1006` 的 8 个失败项完成重试 | 175 | 159 | 4 | 12 | **93.1%** |
| 同一批重试在投递前过期 | 175 | 159 | 0 | 16 | 90.9% |

[![初始数据的投递分析，展示送达构成、通道对比、未送达任务、过期统计与调度状态](docs/images/insights.png)](docs/images/insights.png)

要复现过期路径，将这批重试设为定时发送，在到期前停止服务，计划时间过去 6 分钟后再启动。到站提醒的延迟上限为 5 分钟，8 人次记为过期未投递。

点击通道筛选结果，再点「仍未送达」下的人数查看名单。重试后，`RD-1006` 的汇总只剩 `demo-020`、`demo-040`、`demo-060` 和 `demo-080`。「导出未送达名单」会保存当前通道范围内所有剩余记录。若投递结果待核对，受影响的通道和「全部通道」会暂停导出。历史重试被拦截的编号按上一次实际投递记录显示。「查看原任务」仍保留首发的 8 条失败回执。过期任务可单独导出未投递和拦截名单，文件标明系统记录过期的时间。[查看统计口径](docs/guide.md#投递分析) · [查看 CSV 字段](docs/api.md#8-导出已完成或已过期任务的回执)

**排期到了，消息还没发出？** 在「投递分析」底部查看[调度状态](docs/guide.md#调度状态)。先看多少项检查已到期、最久等了多久，再展开明细核对最近一次成功扫描、自动投递、转人工确认及异常次数。也可以直接请求 [`GET /api/scheduler`](docs/api.md#调度状态)。

## 系统架构

浏览器按页展示任务，打开详情时读取关联记录。服务保持单进程、单数据库和单 JAR 部署。启动时先核对重试历史和排期，再开放 HTTP 业务接口、定时投递和后台复查。手动操作与后台调度共用领域规则和存储，关闭浏览器后，运行中的服务仍会处理排期。

[![浏览器通过 HTTP 访问 Spring Boot，接口和定时调度共用 Java 领域规则与 JDBC 存储，任务和分组分别写入本地 H2](docs/images/architecture.svg)](docs/images/architecture.svg)

### 代码分工

| 模块 | 职责 |
| --- | --- |
| [语言选择](web/src/i18n.ts) · [内置内容](web/src/localizedContent.ts) | 文案在展示时按语言读取。前后端共用[样例名称](server/src/main/resources/sample-titles.json)与[双语模板](server/src/main/resources/template-catalog.json)，搜索可使用原名或英文名。自定义内容与不同于内置文案的历史快照保留原文 |
| [工作台状态](web/src/taskState.ts) · [页面协调](web/src/taskDesk.ts) | 分开维护分页摘要、旧版全量目录和关联详情。弹窗、轮询与报表更新分别处理 |
| [启动检查](server/src/main/java/io/relaydesk/StartupReadiness.java) · [任务应用服务](server/src/main/java/io/relaydesk/TaskCommands.java) | 按服务就绪状态接收命令，核对操作身份、版本和请求标识，调用任务领域模型 |
| [工作台查询](server/src/main/java/io/relaydesk/WorkbenchQueries.java) · [任务读取](server/src/main/java/io/relaydesk/TaskQueries.java) | 集中管理查询计划和关联读取，列表计数与分页在同一只读事务中完成 |
| [任务存储](server/src/main/java/io/relaydesk/TaskStore.java) · [数据恢复](server/src/main/java/io/relaydesk/TaskRecovery.java) | 按版本写入业务结果，独立复查隔离记录、摘要、冲突来源和到期时间 |
| [快照装载](server/src/main/java/io/relaydesk/SnapshotReader.java) · [快照核验](server/src/main/java/io/relaydesk/SnapshotIsolation.java) | 先取齐首发及历代记录，再校验快照和申请链。校验规则可以脱离数据库独立测试 |
| [报表跟进规则](server/src/main/resources/delivery-follow-up.json) | 服务端报表和旧接口的浏览器统计共用同一张有序决策表，按稳定的状态码生成跟进说明 |

### 设计与取舍

| 业务问题 | 实现 | 核心代码 |
| --- | --- | --- |
| 创建成功后丢失响应，如何避免多建一份 | 原标签页暂存请求摘要与随机标识。服务按标识查重，并核对请求内容和创建身份 | [浏览器暂存](web/src/pendingDraft.ts) · [任务接口](server/src/main/java/io/relaydesk/TaskApi.java) |
| 审批通过后名单或模板变了怎么办 | 任务保存独立的正文、日期和收件人快照。修订和重试有独立编号和审批记录 | [任务模型](server/src/main/java/io/relaydesk/domain/Task.java) · [修订对比](web/src/RevisionComparison.vue) |
| 撤销定时与到期投递恰好同时发生 | 按任务版本条件更新，状态、逐条回执和事件在同一行写入。冲突方需读回最新结果 | [调度器](server/src/main/java/io/relaydesk/ScheduledDelivery.java) · [快照存储](server/src/main/java/io/relaydesk/TaskStore.java) |
| 两个标签页正在处理同一任务 | 同源页面只交换任务编号和版本。接收页向服务核对，编辑中保留输入，旧版保存仍受版本检查保护 | [跨页通知](web/src/taskUpdates.ts) · [双页回归](web/e2e/tabUpdates.spec.ts) |
| 处理一批任务时服务中断 | 从数据库恢复未完成的检查，按实际时刻核对有效期和延迟上限，已投递任务保留原回执 | [重启验证](server/src/test/java/io/relaydesk/FileRecoveryTest.java) |
| 一条异常记录会影响哪些任务 | 隔离无法读取或状态矛盾的快照，标出统计缺口。其余任务仍可处理，恢复原记录后再核对排期 | [异常隔离](server/src/main/java/io/relaydesk/SnapshotIsolation.java) · [千条任务分页验证](server/src/test/java/io/relaydesk/TaskPageTest.java) |
| 重试后如何保留首发结果 | 服务按原任务、通道和编号匹配重试，汇总名单与单轮回执分别导出 | [统计逻辑](server/src/main/java/io/relaydesk/DeliveryReport.java) · [文件导出](server/src/main/java/io/relaydesk/ReceiptExport.java) |

默认只监听本机回环地址。三种渠道使用可重复的模拟规则，未接入运营商或邮件服务。请只使用虚拟内容，保留默认的本机访问范围。

工作台首屏读取 8 条任务摘要和全局计数。连续输入搜索词时合并查询，清空和粘贴时立即查询。搜索、通道和状态筛选在服务端分页前执行。打开详情才读取正文、回执和关联申请。列表和分析页可见且未打开对话框时，浏览器每 2.5 秒核对一次变更标识，有变化才重新查询。报表可独立刷新，普通草稿变更无需重新计算报表。服务启动时从历史快照分批补齐摘要和排期索引。待核验任务和已隔离任务分开统计，后台单独复查隔离记录，保留原始正文。[工作台接口](docs/api.md#工作台摘要与投递分析)和原有[游标分页接口](docs/api.md#任务列表分页)均可使用。

## 测试与开发

[GitHub Actions](.github/workflows/verify.yml) 在推送到 `main` 和提交 PR 时验证启动脚本、构建前端、运行 Java 测试，并用 Chromium 验证打包后的应用。浏览器测试使用独立端口 `18479` 和内存 H2。Windows x64 和 ARM64 任务分别检查系统、Node.js 和 Java 的架构，用 `start.cmd` 从干净的工作区构建，检查 JAR 复用，再用内存 H2 启动服务并访问就绪接口和首页。Ubuntu 24.04、Debian 12 和 macOS 的 x64、ARM64 任务在临时目录中实测启动和停止、就绪接口、浏览器目标地址及重启后读取 H2 数据。Debian 使用对应原生架构的容器，与 Ubuntu 主机共享内核。

```sh
# 在仓库根目录执行。已安装匹配的前端依赖时可省略 npm ci
node --test scripts/start.test.mjs
npm --prefix web ci
npm --prefix web run build
mvn -f server/pom.xml -Pweb clean verify

# 首次测试需要安装浏览器
cd web
npx playwright install chromium --only-shell
npm run test:e2e
```

[回归验证手册](docs/verification.md) 列出异常和边界场景、预期结果与测试入口。文件恢复测试覆盖 H2 异常停止和重开，未模拟断电或硬件故障。只想核对本页演练与语言切换时，可在仓库根目录执行 `npm --prefix web run test:e2e -- walkthrough.spec.ts language.spec.ts`。

开发时在仓库根目录打开两个终端，分别运行 `mvn -f server/pom.xml spring-boot:run` 和 `npm --prefix web run dev`。打开 Vite 输出的本机地址，`/api` 会代理到端口 `8080`。如已运行打包版本，请先关闭该进程。
