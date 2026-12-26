![RelayDesk · 多渠道消息投递沙箱](docs/images/relaydesk.svg)

<div align="center">

[![Verify](https://github.com/YufeiWang-cn/RelayDesk/actions/workflows/verify.yml/badge.svg)](https://github.com/YufeiWang-cn/RelayDesk/actions/workflows/verify.yml)
**Java 17** · **Spring Boot** · **Vue 3** · **TypeScript** · **H2**

[快速启动](#快速启动) · [演练一次群发](#演练一次群发) · [设计与取舍](#设计与取舍) · [API 手册](docs/api.md) · [测试与开发](#测试与开发)

</div>

# RelayDesk · 多渠道消息投递沙箱

群发任务显示「已完成」，每位收件人都收到消息了吗？两位审核者同时操作，哪一次决定会被保存？创建请求超时后，再点一次会不会多发一份？

RelayDesk 把这些问题放进一个可以在本机操作的消息控制台。选择短信、邮件或 RCS 富媒体模板，用虚拟编号创建任务，走完初审与复核，再按收件人查看每条回执。**所有投递都在本地模拟，无需消息网关、真实号码或邮箱。**

![RelayDesk 控制台，展示任务统计、通道筛选与审核状态](docs/images/console.png)

## 快速启动

准备 JDK 17、Maven 3.9、Node.js 22.12 以上版本和 npm。在首次构建时需要联网下载依赖。

```sh
git clone https://github.com/YufeiWang-cn/RelayDesk.git
cd RelayDesk
npm --prefix web ci
npm --prefix web run build
mvn -f server/pom.xml -Pweb clean verify
java -jar server/target/relaydesk-0.1.0.jar
```

打开 **[http://127.0.0.1:8080](http://127.0.0.1:8080)**。前端静态资源和后端服务已打进同一个 JAR，之后只需执行最后一条命令。首次打开会看到 6 份模板和 8 条可操作的示例任务。

> 默认监听本机回环地址。H2 将任务写入启动目录下的 `data/`，重启会保留审核记录。若要从空白环境开始，可在新目录中使用 JAR 的绝对路径启动，并附加参数 `--relaydesk.seed=false`。这个参数只关闭样例初始化，已有记录仍会保留。

## 演练一次群发

1. 点击「新建任务」，输入「周末到站提醒」，选择「短信 · 包裹到站提醒」。
2. 点击「填入示例」，创建草稿。也可以在末尾再加一次 `demo-001`，观察重复编号如何合并。
3. 在任务详情中依次点击「提交初审」「初审通过」「复核通过」。
4. 点击「模拟发送」，核对 4 位待投递、1 位已拦截后确认。打开「收件人与回执」，切换结果筛选，再回到「操作记录」查看 5 次状态变更。

| 虚拟收件人 | 预期结果 | 规则 |
| --- | --- | --- |
| `demo-001`、`demo-002`、`demo-025` | 3 位送达 | 普通编号按成功处理 |
| `demo-010` | 1 位失败 | 尾号为 0 模拟投递失败 |
| `demo-013` | 1 位拦截 | 与 `demo-099` 一样，在草稿阶段就被拦截 |

**已完成**表示这轮处理结束。5 位收件人中实际尝试投递 4 位，成功 3 位。拦截和投递失败各有独立的回执。

### 提交前修正草稿

在普通草稿详情里选择「编辑草稿」，可以改名、切换模板或调整收件人。保存后仍是同一个草稿，操作记录会列出修改了哪些字段。只改名称或收件人时保留原消息正文。切换模板时采用新模板的正文和渠道。

例如，先把收件人改成 `demo-001, demo-001, demo-013`。去重后只剩 2 位，其中 1 位会被拦截。再次保存相同内容不会增加版本或操作记录。提交初审后编辑入口关闭，重试草稿也不能改写名单。遇到并发冲突时可以先复制未保存的内容，再返回详情核对最新版本。

### 驳回后保留原件，重新送审

搜索示例编号 `RD-1002`，打开「体验日满意度调研」。点击「修订草稿」，核对驳回意见后选择「创建修订草稿」。新草稿沿用上一版的模板和名单，编辑时仍能看到驳回原因。保存后从初审重新开始，复核阶段的驳回也遵循相同流程。

原件保持「已驳回」，原始意见和审核时间不会修改。通过「查看上一版」和「查看修订任务」在两个版本间切换。同一份驳回记录只对应一个直接修订版。如果新版本再次被驳回，可从该版本继续修订。失败项重试任务不能通过此入口更改收件人。

### 只重试失败的收件人

在最初的五人演练任务中点击「重试失败项」，核对人数后选择「创建重试草稿」。新草稿只包含 `demo-010`，沿用原消息内容和渠道。重新通过两级审核并模拟发送后，这一位会显示送达。点击「查看原任务」，仍能看到首次投递时的失败记录。

如果想同时观察恢复和持续失败，用 `demo-010`、`demo-020`、`demo-013` 和 `demo-001` 另建一个任务。首次模拟中尾号为 0 的两位失败。重试时，编号能被 20 整除的 `demo-020` 仍然失败，`demo-010` 恢复送达。已拦截和已送达的两位不会进入重试草稿。

每个原任务最多关联一项重试。重复点击、跨标签页操作或请求超时后重试，都会打开同一项任务。即使该项被取消或驳回也会保留记录。重试任务不能继续派生下一轮重试。

想试试并发冲突？在两个标签页打开同一条待初审任务。在第一个标签页通过初审，再回到第二个标签页提交驳回意见。后者会提示版本冲突，刷新后保留先前的审核决定。

## 设计与取舍

```mermaid
flowchart LR
    A[草稿] -->|提交| B[待初审]
    A -->|编辑普通草稿| A
    B -->|通过| C[待复核]
    C -->|通过| D[待发送]
    D -->|模拟投递| E[已完成]
    B -->|填写原因| F[已驳回]
    C -->|填写原因| F
    F -.->|新建修订版| A
    classDef done fill:#dff7ef,stroke:#57b99a,color:#145843
    classDef declined fill:#ffebed,stroke:#e896a3,color:#913548
    class E done
    class F declined
```

任一非终态均可取消。已完成、已驳回和已取消的任务不能再次投递。虚线表示创建一份有独立编号和审核记录的新任务。

| 问题 | 实现 | 验证方式 |
| --- | --- | --- |
| 创建成功后丢失响应 | 表单重试复用 `Idempotency-Key`，数据库用唯一约束防重。同一标识换内容返回 `409` | [浏览器丢包测试](web/e2e/retry.spec.ts) |
| 重试误发给已送达的收件人 | 服务端从原始回执提取失败项，按原任务编号去重，重试草稿重新审核 | [重试和回执测试](web/e2e/desk.spec.ts) |
| 两人同时审批 | 客户端仅提交动作和版本号。状态机校验流转，数据库按旧版本条件更新 | [并发审核测试](server/src/test/java/io/relaydesk/TaskApiTest.java) |
| 发送后难以还原经过 | 创建时保存模板快照，状态、逐条回执与事件历史在同一行原子更新 | [任务模型](server/src/main/java/io/relaydesk/domain/Task.java) |
| 演示数据覆盖真实操作 | 内置任务使用独立请求标识，再次启动跳过已存在的样例 | [重复初始化测试](server/src/test/java/io/relaydesk/DemoTasksTest.java) |
| 请求已成功，进程意外退出后改动丢失 | 本地 H2 文件库使用 `WRITE_DELAY=0`，以额外的写入开销换取提交时同步写入 | [异常退出恢复测试](server/src/test/java/io/relaydesk/FileRecoveryTest.java) |

请求依次经过 [Vue 控制台](web/src/App.vue)、[HTTP 接口](server/src/main/java/io/relaydesk/TaskApi.java)、[领域规则](server/src/main/java/io/relaydesk/domain) 和 [JDBC 存储](server/src/main/java/io/relaydesk/TaskStore.java)。领域层使用纯 Java，可单独测试。接口示例、参数限制和错误码见 [API 手册](docs/api.md)。

### 适用范围

异常退出测试在独立临时库中分别验证了创建草稿和提交初审后的恢复，以及同一请求标识的重放。该测试只覆盖进程和数据库异常停止，未验证硬件故障或断电场景。若自行替换数据库连接地址，需单独确认新配置的写入行为。

这个项目适合演示审批机制、调试前后端和编写回归测试。三种渠道共用确定性的模拟规则，未接入运营商或邮件服务。两个审核阶段可由同一人操作，没有身份认证和角色隔离。任务列表一次加载完整快照，适合本地小数据集。请使用虚拟内容，保留默认的本机访问范围。

## 测试与开发

[GitHub Actions](.github/workflows/verify.yml) 在推送到 `main` 和提交 PR 时构建前端、运行 Java 测试，并用 Chromium 验证打包后的应用。浏览器测试使用独立端口 `18479` 和内存数据库。

```sh
# 在已安装前端依赖的仓库根目录执行
npm --prefix web run build
mvn -f server/pom.xml -Pweb clean verify

# 首次测试需要安装浏览器
cd web
npx playwright install chromium --only-shell
npm run test:e2e
```

开发时可以在两个终端分别运行 `mvn -f server/pom.xml spring-boot:run` 和 `npm --prefix web run dev`。打开 Vite 输出的本机地址，`/api` 会代理到端口 `8080`。如已运行打包版本，请先关闭该进程。
