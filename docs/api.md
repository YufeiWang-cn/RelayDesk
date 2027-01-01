# 一条任务的完整生命周期

[English](api.en.md) · [项目首页](../README.md) · [操作手册](guide.md) · [回归验证](verification.md)

服务默认监听 `http://127.0.0.1:8080`。示例使用 Bash 和 curl。服务生成任务编号和操作时间，返回的时间统一为 UTC。定时发送时由客户端提供带时区偏移的计划时间。

请在同一个 UTF-8 终端中按节运行，Windows 可使用 Git Bash。含中文的请求通过标准输入传给 curl，避免命令行参数被转换为本地代码页。复制多行请求时，结束标记 `JSON` 要单独占一行并顶格书写。

## 启动与就绪状态

先查询 `GET /api/readiness`。返回 `200` 和 `{"application":"RelayDesk","ready":true}` 后再进行业务操作。服务在加载数据库和恢复排期时可能已经监听端口，此时所有映射到 `/api/**` 的请求都先返回 `503`，响应包含 `Retry-After: 2` 和错误码 `SERVICE_STARTING`。收到该错误码的写请求没有进入业务处理，待就绪后可由用户重新确认。连接超时或其他服务错误仍需先核对结果，避免重复提交。

## 演示身份与事件记录

所有写请求必须包含一个 `X-Relay-Actor` 请求头。GET 查询和 CSV 下载可直接使用。身份来自本机预设的四个选项，切换身份用于演练职责分离，无法证明请求者的真实身份。

带请求体的写操作只接受单个 JSON 对象。重复字段、对象后追加第二条指令，或用数字、布尔值代替字符串都会返回 `400`，整次请求不执行。新建和编辑任务时的标题、新建分组时的名称都至少要包含一个可见的文字、数字、标点或符号。

| 请求头取值 | 权限 |
| --- | --- |
| `AUTHOR` | 创建任务、维护分组，操作本人创建的任务 |
| `REVIEWER` | 在 `PENDING` 执行 `APPROVE` 或 `REJECT` |
| `VERIFIER` | 在 `REVIEW` 执行 `CONFIRM` 或 `REJECT` |
| `ADMIN` | 可创建任务、维护分组和操作本人任务，可取消仍允许人工操作的非终态任务，也可为其他人创建的任务承担一个审核阶段 |

任务创建人不得审核自己的任务。参与初审的身份不能再复核或驳回同一任务。管理员也受这两条规则约束。编辑、提交、手动投递、设置或撤销排期、派生重试与修订草稿都要求使用原创建身份。

每次任务操作在 `events[].actor` 记录执行身份。定时触发的 `DISPATCH` 由服务端写入 `SYSTEM`，以此区分手动和自动投递。旧事件缺失身份时返回 `LEGACY`，旧任务交由 `AUTHOR` 继续管理，旧事件保持原样。客户端不得用 `SYSTEM` 或 `LEGACY` 提交动作。

## 1. 查看模板，创建草稿

```sh
base=http://127.0.0.1:8080/api
curl -sS "$base/templates"
curl -i "$base/tasks" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-arrival-1' \
  --data-binary @- <<'JSON'
{"title":"周末到站提醒","templateId":"arrival","recipients":["demo-001","demo-010","demo-013","demo-001"]}
JSON
```

首次返回 `201`，状态为 `DRAFT`，版本为 1。同一创建身份使用相同请求标识和字段值重试，返回 `200` 和原任务的最新快照。更换创建身份、修改标题或改变收件人顺序后复用标识会得到 `409`。新任务需换一个标识。若原任务因快照异常暂时无法读取，409 响应额外包含 `code: "TASK_ISOLATED"`。应保留原标识，恢复后用原请求核对。

- 请求标识为 1–80 个英文字母、数字、点、下划线或连字符。
- 标题去除首尾空白后为 1–60 个 Unicode 码点。收件人数组含 1–100 项，先检查数量，再去除首尾空白并按首次出现顺序去重。
- 仅接受 `demo-001` 至 `demo-999`。`demo-013` 与 `demo-099` 在创建时拦截。全部被拦截时拒绝创建。
- 返回的 `content` 和 `channel` 是选定模板时保存的快照。客户端不能直接指定状态、回执、模板版本或模板内容。

### 日期变量与快照

`GET /api/templates` 返回模板的 `version`、基础正文 `content` 和日期字段说明 `dateVariable`。新建任务或更换模板时，按下表传入对应的 `variables` 对象。

| 模板编号 | 模板版本 | variables 示例 |
| --- | --- | --- |
| `survey` 体验反馈邀请 | V2 | `{"deadline":"2099-12-31"}` |
| `event` 活动报名确认 | V2 | `{"eventDate":"2099-10-01"}` |
| `arrival`、`weekly`、`welcome`、`exhibition` | V1 | 省略该字段 |

日期必须是四位年份的 `YYYY-MM-DD` 字符串，不能早于当前 UTC 日期。无效日历日期、重复字段、额外变量、变量与模板不匹配均返回 `400`。同一创建标识更改日期会得到 `409`。旧版无日期请求可用原标识和原请求体重放，页面发现匹配的旧记录时可点击「核对旧请求」。

任务响应中的 `version` 用于并发控制，`templateVersion` 表示选用的模板版本。任务同时保存 `variables`、渠道与生成后的完整 `content`。旧任务缺少这两个模板字段时按 V1 和空变量读取，不重新生成正文。提交初审或新建失败重试草稿时会再次核对已保存的日期，过期返回 `409`。此前已经成功的请求仍可按原标识核对结果。

## 2. 提交、初审、复核与投递

先确认第 1 节返回 `201`、`DRAFT` 和版本 1，再把响应中的 `id` 复制给下方变量。若收到 `200`，先核对已有任务进度。需要从头演练时换一个请求标识重新创建。实际客户端应读取每次响应中的最新 `version`。

```sh
id='替换为响应中的任务编号'
act() {
  curl -fsS "$base/tasks/$id/actions" \
    -H "X-Relay-Actor: $3" \
    -H 'Content-Type: application/json' \
    -d "{\"action\":\"$1\",\"version\":$2}" || return 1
  printf '\n'
}
act SUBMIT 1 AUTHOR &&
  act APPROVE 2 REVIEWER &&
  act CONFIRM 3 VERIFIER &&
  act DISPATCH 4 AUTHOR &&
  curl -fsS "$base/tasks/$id"
```

任一步发生 HTTP 错误或连接失败，后续操作就会停止。恢复连接后单独执行 `curl -fsS "$base/tasks/$id"`，根据状态和最新版本决定下一步。此处在同一终端切换演示身份，仅用于本机模拟。

最终应有 **3 位收件人、5 条事件、版本 5**。其中 `demo-001` 送达，`demo-010` 失败，`demo-013` 仍为拦截。任务状态 `COMPLETED` 代表本次模拟已经结束，是否送达由每条回执决定。

## 3. 其他分支

| 操作 | 可操作状态 | 目标状态 |
| --- | --- | --- |
| `SUBMIT` | `DRAFT` | `PENDING` |
| `APPROVE` | `PENDING` | `REVIEW` |
| `CONFIRM` | `REVIEW` | `APPROVED` |
| `DISPATCH` | `APPROVED` | `COMPLETED` |
| [设置定时发送](#10-设置与撤销定时发送) | `APPROVED` | `SCHEDULED` |
| `UNSCHEDULE` | `SCHEDULED` | `APPROVED` |
| 服务在有效窗口内自动投递 | `SCHEDULED` | `COMPLETED` |
| 服务超过最大延迟后执行 `HOLD` | `SCHEDULED` | `ON_HOLD` |
| `RELEASE` | `ON_HOLD` | `APPROVED` |
| 服务执行 `EXPIRE` | 日期到期的 `PENDING`、`REVIEW`、`APPROVED`、`SCHEDULED`、`ON_HOLD`，或超过自动过期策略延迟的排期 | `EXPIRED` |
| `REJECT` | `PENDING`、`REVIEW` | `REJECTED` |
| `CANCEL` | 非终态且没有已到期的系统过期或暂挂动作 | `CANCELLED` |

驳回时需提供字符串 `note`，例如 `{"action":"REJECT","version":2,"note":"请核对活动时间"}`。去除首尾空白后上限 200 个 Unicode 码点，至少含一个可见的文字、数字、标点或符号。布尔值、数值、纯空白或仅含零宽字符的意见会得到 `400`。

已驳回、已完成、已取消和已过期均为终态。取消、驳回或过期使 `WAITING` 变为 `NOT_SENT`（未投递），`BLOCKED` 保持不变。读取旧版取消、驳回记录时也会按该规则返回，不改写历史版本和时间。`NOT_SENT` 不属于投递失败，不能用于失败重试或已完成任务的 CSV 筛选。

## 4. 查询与错误处理

- `GET /api/tasks` 默认按创建顺序从新到旧返回全部可用任务，保持数组格式。
- `GET /api/tasks/{id}` 返回单条任务及回执和事件。状态变更请求超时后，先读取详情再决定下一步。
- 业务错误以 `{"message":"…"}` 返回。输入非法为 `400`，演示身份缺失、重复、无效或无权操作为 `403`，任务不存在为 `404`，状态、版本或幂等请求冲突为 `409`。并发操作时只有第一个版本匹配的更新生效。

### 工作台摘要与投递分析

```sh
curl -fsS -H 'X-Relay-View: summary' "$base/tasks?stage=AUDIT&channel=SMS&page=1&size=8"
curl -fsS "$base/task-changes"
curl -fsS "$base/tasks/RD-1006/family"
curl -fsS "$base/delivery-report?channel=SMS"
```

- `X-Relay-View: summary` 启用服务端筛选和分页。可传 `q`（名称或编号的子串，内置样例也可输入英文显示名称）、`channel`、`stage`（含合并两级审核的 `AUDIT`）、`page`（从 1 开始）、`size`（默认 8，范围 1–100）。缺少筛选条件表示全部。超出末页自动回到最后一个有效页，无结果时页码为 1。摘要模式的大小由 `size` 决定。
- 切换工作台语言仅改变界面。接口仍返回原始任务名、模板正文、意见、跟进文案和错误信息。客户端用状态码处理流程，在展示时翻译已知提示。导出文件沿用原有列名、顺序及状态码。
- `GET /api/templates` 的 `name` 和 `content` 保持原文。工作台使用[双语模板目录](../server/src/main/resources/template-catalog.json)显示译文，核对已保存的任务时使用 `templateId`、`templateVersion`、通道、变量和原始正文。未知版本或不匹配的正文按原样展示。
- `rows` 按创建序号倒序，每行提供 `id`、`version`、`title`、`channel`、`status`、`createdAt`、`scheduledAt` 和 `recipientCount`，重试和修订另有来源字段 `sourceTaskId`、`revisionOf`。正文、名单和事件只在读取完整任务时返回。`page` 和 `total` 对应当前筛选，全局计数 `all`、`audit`、`approved` 和 `completed` 只包含可用摘要。`pending` 为尚未核验或摘要字段不完整的记录数（包括已排期但缺少时间索引的记录），`isolated` 为已确认异常的记录数。二者均不计入 `all`。快照与摘要在同一条 SQL 中更新。
- `GET /api/task-changes` 返回当前 `token`。与摘要的标识不同就重新读取当前页。标识仅用于相等比较，进程重启后会变化。写操作仍须使用任务自身的版本号。
- 摘要中的 `reportToken` 单独表示投递统计、重试跟进或恢复状态有更新。普通草稿创建、编辑、送审不会改变该标识。调用方仍应在 UTC 日期切换或手动刷新时重新查询统计。统计读取前后标识一致时，报表响应会携带 `X-Relay-Report-Token`。同通道、同一 UTC 日期内，若标识与摘要相同且没有新的本地操作，可复用这份统计。响应头缺失时不能据此跳过刷新。
- `GET /api/tasks/{id}/family` 先返回当前任务，随后是可读取的直接来源、同一来源的申请及直接派生记录。关联关系请按各任务的编号字段判断。不存在返回 404，当前任务被隔离返回 409。响应头 `X-Relay-List-Token` 记录开始读取关联详情前的列表标识，`X-Relay-Report-Token` 记录读取后的报表标识，供客户端判断是否需要更新统计。
- `GET /api/tasks/{id}/family-versions` 返回同一关联范围内的 `id`、`version` 数组，不受列表筛选与分页影响。目标不存在或处于隔离状态时返回空数组。列表标识改变时可先比较关联版本，比较时若列表再次更新，请按新标识复核。关联任务变化时重读详情，连续无法确认时暂停操作。
- `GET /api/delivery-report` 可传 `channel=SMS|EMAIL|RCS`。响应提供 `total`、`retry`、`expired`、`unresolved`、`isolated`、`observedAt`，`channels` 始终提供三种通道对比。只有已完成重试中匹配首发任务、通道和编号的送达回执才计入恢复。
- `unresolved[].recipients` 是剩余编号，`lastDeliveryId` 表示任务级最近一次实际投递，`followUpCode` 是跟进状态码，`followUp` 保留中文说明。单个编号与任务级结果不同时，优先使用 `recipientOverrides[编号]` 中的 `lastDeliveryId` 、`followUpCode` 和 `followUp`。例如，重试中被拦截的收件人仍指向首发。工作台从这次查询结果生成 `relaydesk-remaining-{通道或ALL}.csv`，列出首发编号、最近实际投递编号、通道、虚拟收件人、重试状态和统计时间。若还有待核验或隔离记录，汇总导出暂停。当前标签页有投递待核对时，相关通道和全通道导出也会暂停。原有单轮回执文件格式不变。

### 跟进状态码

新客户端优先读取 `followUpCode`。旧服务仅返回 `followUp` 时，浏览器按已知说明兼容读取。未知状态不能直接写入 CSV。任务级别和单个收件人的规则按[同一张表](../server/src/main/resources/delivery-follow-up.json)的顺序匹配。

| 状态码 | 含义 |
| --- | --- |
| `CHECK_ISOLATION` | 需要先核对隔离记录 |
| `RECIPIENT_BLOCKED`、`RECIPIENT_SKIPPED` | 当前收件人在重试时被拦截或未参与 |
| `ALREADY_RETRIED`、`RETRY_NOT_SENT` | 已实际重试，或重试虽结束但没有实际投递 |
| `CONTENT_EXPIRED`、`INVALID_RECIPIENTS` | 正文过期，或失败名单异常 |
| `CAN_RETRY`、`CAN_REAPPLY` | 可以首次申请重试，或在驳回、取消后重新申请 |
| `RETRY_EXPIRED`、`RETRY_PENDING` | 重试已过期，或已存在进行中的重试申请 |

### 任务列表分页

在首个请求中指定 `GET /api/tasks?limit=100`，或在 `GET /api/tasks` 中带上请求头 `X-Relay-Page-Size: 100`。两种写法任选一种，页长范围为 1 至 100。每页仍返回任务数组，响应禁止缓存。

| 响应头 | 读取方法 |
| --- | --- |
| `X-Relay-Next-Before` | 如果值为 `301`，下一次请求使用 `GET /api/tasks?limit=100&before=301`。保留十进制原文，不要自行加减。缺少此头表示已到末页。 |
| `X-Relay-Isolated-Count` | 本页隔离的记录数，跨页求和可得此次读取的隔离总数。 |

查询按创建序号降序排列，仅取游标之前的记录。页长包含隔离记录，因此即使返回空数组，也要检查下一页游标。重复参数、页长越界、未指定页长却传入游标，以及非正整数的游标都会返回 `400`。

分页期间新建的任务在下一次从首页刷新时可见。各页独立读取，任务状态可能在读取期间变化，写入时仍须提交版本号。

## 5. 从失败回执创建重试草稿

继续使用第 2 步中已完成的任务编号和它的最终版本。

```sh
curl -i "$base/tasks/$id/retry-draft" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -d '{"version":5}'
```

接口只接收原任务的版本号。服务端从已完成的原任务中选取 `FAILED` 项，保留原消息正文和渠道。示例返回新任务编号、`sourceTaskId`、`DRAFT` 状态、版本 1 和唯一的待发送收件人 `demo-010`。原任务的版本、事件和回执保持不变。

首次成功返回 `201`。同一原任务重复请求返回 `200` 和第 1 次重试申请的最新快照，无需传入 `Idempotency-Key`。该入口不会创建第 2 次申请。客户端不能覆盖收件人或消息内容。原任务不存在返回 `404`，版本冲突、没有失败项、未完成或对重试任务再次发起请求返回 `409`。

这份草稿可用于两种演练，任选一条路线。

- **核对恢复结果**。将 `id` 设为重试草稿的编号，重新执行第 2 节中的四个操作。编号能被 20 整除的收件人仍会模拟失败。`demo-991` 至 `demo-993` 按[通道演练规则](../README.md#比较三种通道)处理。其余失败项模拟恢复。新失败回执含 `failureReason`，历史记录缺少该字段时不推断原因。通过 `GET /api/tasks/{sourceTaskId}` 可以回看首轮结果。
- **演练重新申请**。保留这份草稿，跳到[重新申请未投递的任务](#重新申请未投递的任务)。完成投递后无法取消，重复调用原任务的 `/retry-draft` 只会返回已有记录。

## 6. 编辑尚未提交的普通草稿

使用新的创建请求标识另建一个普通草稿，将下方 `id` 和 `version` 换成实际值。编辑需提交完整的标题、模板编号和收件人列表。

```sh
id='替换为普通草稿编号'
curl -i "$base/tasks/$id/edit" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  --data-binary @- <<'JSON'
{"version":1,"title":"本周阅读推荐","templateId":"weekly","recipients":["demo-001","demo-013"]}
JSON
```

成功返回 `200` 和完整任务。草稿编号、创建时间与历史事件保持不变。切换模板或修改日期会采用目录中当前版本的模板生成正文。同一模板下省略 `variables` 会保留已存日期和原文。标题去除首尾空白、名单规范化及去重后，如果内容没有变化则保留原版本与更新时间。有效修改会增加一次版本和一条 `EDIT` 事件，后续提交初审请使用新版本。编辑事件不能通过 `/actions` 直接创建。

提交后的任务、重试草稿及过期版本均返回 `409`。此时先查询详情核对最新版本。创建时的原始请求标识和字段仍然可以用于重放并获取当前快照，编辑无需额外的幂等请求头。

## 7. 根据驳回意见创建修订版

默认的 `RD-1002` 示例任务在初审时被驳回。先读取当前任务，确认 `status` 为 `REJECTED`，再使用响应中的 `version` 申请修订。

```sh
curl -sS "$base/tasks/RD-1002"
curl -i "$base/tasks/RD-1002/revision" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -d '{"version":3}'
```

首次成功返回 `201`。新任务的 `revisionOf` 指向被驳回的直接上一版，`sourceTaskId` 为空。新草稿复制原始标题、渠道和消息快照，重新校验名单。版本从 1 开始，历史仅包含创建事件。上一版的意见保留在其 `REJECT` 事件中。

`RD-1002` 使用尚无日期的 V1 调研模板。沿用该模板时，只改任务名称就提交初审会返回 `409`。下面的 Bash 示例沿用原有 36 位虚拟收件人，补上截止日期并送审。适用于刚创建、尚未编辑的修订稿，先在同一终端定义第 2 节的 `act` 函数。

```sh
id='替换为新修订草稿的编号'
members=$(printf '"demo-%03d",' {1..36})
printf '{"version":1,"title":"体验日满意度调研","templateId":"survey","variables":{"deadline":"2099-12-31"},"recipients":[%s]}\n' "${members%,}" |
  curl -fsS "$base/tasks/$id/edit" \
    -H 'X-Relay-Actor: AUTHOR' \
    -H 'Content-Type: application/json' \
    --data-binary @- &&
  act SUBMIT 2 AUTHOR
```

保存后 `templateVersion` 为 2，正文末尾新增「调研截止日期：2099-12-31。」。提交初审后任务版本为 3。通过 `revisionOf` 读取上一版即可比对标题、消息正文、渠道、模板版本及名单。

同一原件并发或重复调用 `/revision`，已有修订时返回 `200` 和第 1 次修订申请的最新快照。如果修订版再次被驳回，请使用该修订版的编号和版本号继续调用 `/revision`，生成对应新意见的修订稿。接口只接受版本字段，额外字段返回 `400`。旧版本、未驳回的任务或失败重试任务返回 `409`。

### 重新申请未投递的任务

当重试申请已取消或驳回，或修订申请已取消时，创建人可对**这一次申请的编号**调用 `POST /api/tasks/{id}/reapply`。普通取消记录和已投递任务没有此入口。

下例从第 5 节刚生成、还未提交的重试草稿开始。如果已经投递，可改用尚未申请重试的示例任务 `RD-1006`（版本 5）执行第 5 节的 `/retry-draft` 请求。确认返回 `201` 且草稿处于 `DRAFT`、版本为 1，再用第 2 节的 `act` 函数取消草稿并重新申请。

```sh
id='替换为第 1 次重试申请的编号'
act CANCEL 1 AUTHOR &&
  curl -fsSi "$base/tasks/$id/reapply" \
    -H 'X-Relay-Actor: AUTHOR' \
    -H 'Content-Type: application/json' \
    -d '{"version":2,"generation":1}'
```

成功返回 `201` 和一份新草稿。新草稿有独立编号，`version` 为 1，`generation` 为 2，`previousAttemptId` 指向刚取消的记录。新任务只有创建事件，排期为空，需重新提交并通过两级审核。

| 字段 | 含义 |
| --- | --- |
| `generation` | 普通任务为 0，同一来源的首次重试或修订为 1，此后每次重新申请加 1。旧记录按来源关系推断 |
| `previousAttemptId` | 第 2 次起指向同一来源的上一次申请，便于逐次回看 |
| `sourceTaskId` | 各次重试均指向最初投递的任务。重新从该任务提取失败项，核对与上次名单一致，沿用已保存的正文 |
| `revisionOf` | 各次修订申请均指向提出该条意见的驳回记录。重新申请保留上次取消前修改过的内容和名单 |

- 同一来源、类型和代次只保留一条记录。并发或超时重放返回 `200` 及**直接下一次申请**的最新快照。例如已有第 3 次申请时，重放第 1 次到第 2 次的请求仍返回第 2 次，不会创建第 4 次。
- 要定位最新申请，可以在 `GET /api/tasks` 中按对应的 `sourceTaskId` 或 `revisionOf` 筛选，取 `generation` 最大的记录。
- 请求只接受两个正整数。缺少字段、类型错误或自填名单返回 `400`。非创建身份返回 `403`。版本、代次或状态不符、已投递、过期后新申请重试均返回 `409`。查询已成功的重放结果不受日期跨日影响。

## 8. 导出已完成或已过期任务的回执

`GET /api/tasks/{id}/receipts.csv` 默认导出全部结果。可传入一个区分大小写的 `status` 参数。可选值和时间列取决于任务状态。

| 任务状态 | 可选的 `status` | 文件名 |
| --- | --- | --- |
| 已完成 `COMPLETED` | `ALL`、`DELIVERED`、`FAILED`、`BLOCKED` | `relaydesk-{id}-{status}.csv` |
| 已过期 `EXPIRED` | `ALL`、`NOT_SENT`、`BLOCKED` | `relaydesk-{id}-EXPIRED-{status}.csv` |

下例使用内置的已完成任务，输出响应头并将失败回执保存到临时目录。

```sh
out=$(mktemp -d)
curl -fsS -D - "$base/tasks/RD-1006/receipts.csv?status=FAILED" \
  -o "$out/relaydesk-RD-1006-FAILED.csv"
```

成功响应为 `200 text/csv; charset=UTF-8`，附带 `Content-Disposition` 下载文件名和 `Cache-Control: no-store`。文件包含 UTF-8 BOM、中文表头与 CRLF 换行。示例返回 8 行数据，按原始名单顺序排列。状态筛选没有匹配项时仅返回表头。

| 列 | 内容 |
| --- | --- |
| 任务编号、任务版本 | 当前导出的任务及快照版本 |
| 投递通道 | `SMS`、`EMAIL` 或 `RCS` |
| 虚拟收件人 | 去重后的 `demo-001` 至 `demo-999` |
| 回执状态 | 已完成时为 `DELIVERED`、`FAILED` 或 `BLOCKED`，过期时为 `NOT_SENT` 或 `BLOCKED` |
| 投递完成时间(UTC) | 仅已完成文件的第 6 列，任务完成时刻 |
| 过期记录时间(UTC) | 仅过期文件的第 6 列，系统写入 `EXPIRE` 事件的时刻，可能晚于实际截止时间 |
| 任务类型 | 仅过期文件的第 7 列，`INITIAL` 代表首发（含修订），`RETRY` 代表失败重试 |
| 重试来源编号 | 仅过期文件的第 8 列，重试时为 `sourceTaskId`，首发时保留空列 |

两类时间都取自终态快照的 `updatedAt`，采用 ISO 8601 UTC 格式。已完成文件沿用原有六列。若重试任务过期，查询该重试任务的 `receipts.csv?status=NOT_SENT` 可以核对哪些收件人未参与重试。再用「重试来源编号」查询原任务的 `receipts.csv?status=FAILED`，两份名单应一致。

接口只读，不改写任务和事件。错误的参数名、空值、重复参数或与任务状态不匹配的筛选返回 `400`，任务不存在返回 `404`。其余任务状态（包括待人工确认、已取消和已驳回）或快照中的回执与终态不符时返回 `409`。下载前应确认成功状态和响应类型，避免把错误响应当作回执文件保存。

## 9. 维护虚拟收件人分组

在本机保存一组常用编号。示例返回 `id`、`name`、`recipients` 和 `version`，其中名单按首次出现的顺序保留两项。

```sh
curl -i "$base/groups" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  --data-binary @- <<'JSON'
{"name":"周末活动","recipients":["demo-002","demo-013","demo-002"]}
JSON
curl -sS "$base/groups"
```

| 接口 | 行为 |
| --- | --- |
| `GET /api/groups` | 按创建时间从新到旧列出可用分组，空列表返回 `[]`。`X-Relay-Isolated-Count` 为隔离数量 |
| `GET /api/groups/{id}` | 加入名单前读取所选分组。已删除返回 `404`，数据异常返回 `409` |
| `POST /api/groups` | 首次保存返回 `201`，同名且规范化名单和顺序一致时返回 `200`，同名不同名单返回 `409` |
| `PUT /api/groups/{id}` | 用 `{"version":1,"recipients":["demo-005"]}` 替换完整名单，保留名称，有变化才增加版本 |
| `DELETE /api/groups/{id}?version=2` | 永久删除指定版本的分组，返回删除前的快照。不会删除任务或修改任务名单 |

分组名称去除首尾空白后为 1–30 个 Unicode 码点，区分大小写，不能含控制字符。名单与第 1 节的校验规则相同，保存前最多 100 项，去重后至少有 1 位可投递。更新和删除必须提交当前版本，参数错误返回 `400`，分组不存在返回 `404`，版本冲突返回 `409`。遇到冲突请重新查询，核对最新成员后再决定是否修改。

任务接口直接接收展开后的 `recipients` 数组。分组只用于准备名单，不建立与历史任务的动态关联。

## 10. 设置与撤销定时发送

用新的请求标识创建任务，将 `id` 设为它的编号。沿用第 2 节的 `act` 函数，运行下方三步后停在 `APPROVED`，不要提前执行 `DISPATCH`。

```sh
act SUBMIT 1 AUTHOR &&
  act APPROVE 2 REVIEWER &&
  act CONFIRM 3 VERIFIER
```

确认任务为 `APPROVED` 且版本为 4 后，将下方示例时间替换为未来时刻，再执行 `POST /api/tasks/{id}/schedule`。

```sh
curl -i "$base/tasks/$id/schedule" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -d '{"version":4,"scheduledAt":"2030-05-01T10:30:00+08:00"}'
curl -sS "$base/tasks/$id"
```

成功返回 `200`、版本 5 和状态 `SCHEDULED`。示例中的 `scheduledAt` 转换为 `2030-05-01T02:30:00Z`，`SCHEDULE` 事件的 `note` 保留该计划时间。此时回执不变。如果在允许的时间内执行，系统写入一条 `DISPATCH` 事件，状态变为 `COMPLETED`，清空 `scheduledAt`。投递结果以该次更新后的回执为准。

- **撤销排期**可执行 `act UNSCHEDULE 5 AUTHOR`。任务返回 `APPROVED`，保留复核结果。再次排期或手动投递时使用新版本。
- **终止任务**可在已排期时执行 `act CANCEL 5 AUTHOR`。任务进入 `CANCELLED`。撤销和终止均清空计划时间，历史事件仍可查询。
- **时间校验**要求 ISO 8601 字符串包含 `Z` 或明确的 UTC 偏移，晚于服务端当前时间，UTC 年份不超过 9999。无效输入或向 `/actions` 提交 `SCHEDULE` 返回 `400`。
- **并发冲突**返回 `409`。未通过复核、重复排期或向已排期任务手动提交 `DISPATCH` 也返回 `409`。发生超时或冲突时，请先查询任务当前状态与版本。

### 正文日期和最大延迟

服务端根据模板为每项任务保存 `deliveryPolicy`，例如到站提醒为 `{"maxDelayMinutes":5,"onLate":"EXPIRE"}`。客户端不能在创建或排期时指定策略。旧快照缺少策略时按模板补齐。重试和修订沿用保存的策略，切换模板或更新模板变量时采用当前策略。

1. **先核对正文日期。** 调研和活动自所选日期的下一个 UTC 零点起失效。例如 `deadline` 为 `2099-12-30` 时，`2099-12-31T07:59:59+08:00` 仍有效，`2099-12-31T08:00:00+08:00` 已越界。选取越界的排期返回 `400`。当下正文已经失效时，提交、通过审核、排期、撤销排期、手动投递和人工恢复均返回 `409`。系统对已提交且仍在流程中的任务写入 `EXPIRE`。
2. **再检查计划时间。** 早于计划时间不投递。计划时间至计划时间加 `maxDelayMinutes` 分钟之间允许自动投递，包含两端。超过上限后无法通过撤销排期绕开策略。`EXPIRE` 策略结束任务，`HOLD` 策略保留原回执并转为 `ON_HOLD`。两者都会清空排期，系统事件的 `actor` 为 `SYSTEM`。
3. **人工确认需要独立操作。** 只有任务创建身份可在 `ON_HOLD` 执行 `RELEASE`。可用 `weekly` 周报模板演练，若服务在计划时间过去 121 分钟后才恢复，版本 5 的排期会被暂挂并变为版本 6。使用第 2 节的 `act RELEASE 6 AUTHOR` 恢复为版本 7 的 `APPROVED`。如需投递，再用新版本单独提交 `DISPATCH` 或安排新排期。到站提醒超过 5 分钟会直接过期，不能恢复。直接提交 `HOLD` 或 `EXPIRE` 返回 `400`。

服务按最近的排期或正文截止时间检查任务，每批上限 100，每轮最多 5 批。批间累计用时达到 1 秒时暂停本轮，轮间等待 2 秒。浏览器可以关闭。使用原数据库重启时，服务根据快照校正检查时间，逐条读取当前时刻，按任务版本写回。未完成的系统处理不会提前记作成功。

### 超时与人工决定的优先级

已进入审批流程的正文到 UTC 截止时刻，或排期严格超过最大延迟时，服务端会拒绝在调度处理前抢先取消或驳回，返回 `409`。请读取系统处理后的任务状态再操作。规则适用于所有身份。未提交草稿仍可取消。

### 无日期的旧版活动重试

针对无 `eventDate` 的 `event` V1 任务，创建失败重试草稿及重试的重新申请需要请求头 `X-Relay-Event-Confirmed: true`。在此类重试任务上手动发送或排期，也需在本次调用中携带该头。缺失确认返回 `409`，不会新增申请或写入决定。确认排期前请核对活动在计划时刻仍有效。已成功的派生请求可按原参数重放，重放只查询原结果。新申请的 `CREATE`、设定计划的 `SCHEDULE` 和手动 `DISPATCH` 事件会写入 `eventConfirmed: true`，可同时核对 `actor`、`at` 和排期 `note`。系统自动投递不重复写入人工确认。旧记录缺少声明时显示未记录。确认只适用于当前操作，不能推算活动截止日期。

## 任务诊断

读取 `GET /api/tasks` 时，响应头 `X-Relay-Isolated-Count` 表示本次查询未能读取的记录数。列表只返回可用任务。直接查询损坏记录、修改或导出其回执会返回 `409`。不存在的编号仍返回 `404`。

`GET /api/task-diagnostics` 只读核对已发现的异常编号，返回 `isolatedCount` 和 `items`。每项含 `id` 及 `code`。重试的来源记录互相矛盾时，另返回 `relatedIds`，只列出可在任务表中查到的相关编号。两次查询之间若有修复，数量可能不同。

| `code` | 含义 |
| --- | --- |
| `UNREADABLE_SNAPSHOT` | 快照无法还原，或必需的字段格式不正确 |
| `ID_MISMATCH`、`VERSION_MISMATCH` | 编号、版本与数据库不一致 |
| `INVALID_ORIGIN` | 历史申请的来源编号不适合建立索引，或修订指向自身 |
| `BODY_DATE_MISMATCH` | 活动或调研的正文日期与保存的模板信息不一致 |
| `BLOCKED_RECIPIENT_MISMATCH` | 非终态任务的拦截状态与编号规则不一致 |
| `INVALID_RECIPIENT_LIST` | 非终态名单含重复编号、超过 100 项或没有可投递项 |
| `INVALID_APPROVAL_HISTORY` | 非终态任务的审核事件缺失、顺序或身份与阶段不一致，兼容未记录身份的旧事件 |
| `RETRY_SOURCE_UNAVAILABLE` | 待执行重试的原件缺失、已隔离或暂时无法核对 |
| `RETRY_SOURCE_MISMATCH` | 重试指向自身，或与首发状态、通道、模板内容、投递策略、创建身份或失败名单及顺序不符 |
| `RETRY_HISTORY_CONFLICT` | 申请代次、上一代关系或实际投递记录冲突。已有投递标记的重试必须处于已完成状态，并指向标记对应的首发 |
| `SCHEDULE_TIME_MISMATCH` | 排期快照与最近一次有效排期事件的计划时间不同 |
| `SUMMARY_WRITE_FAILED` | 摘要待回填，已核实的到期时间仍参与调度，执行前再次核验快照和时间 |
| `PROJECTION_FAILED` | 摘要或排期索引尚未恢复，后台将重试 |

后台每 5 秒复查一批隔离记录，每批最多 100 条。复查会从数据库补充内存队列。回填同时核对任务版本、索引版本与原快照，迟到的失败不能覆盖其他线程已修复的索引。每轮调度先分批核对时间索引缺失的排期，再处理到期任务。一条记录回填失败不影响其余记录。恢复快照后，必须等索引回填成功，详情、关联查询、重放、导出和派生操作才会重新开放。隔离期间直接访问该任务返回 `409 TASK_ISOLATED`。恢复的排期继续受原正文日期和最大延迟约束。[恢复步骤](guide.md#任务数据检查)

启动时先分批补齐 `retry_ref`，再核对申请链和排期，完成后统一开放业务请求和定时调度。`retry_ref` 记录申请时的首发编号，与用于工作台查询的 `retry_origin` 分开维护。即使后代申请被隔离或缺少摘要索引，也要纳入前代的历史核对。旧库优先使用派生请求标识恢复来源，缺少标识时再核对投递标记和快照。 对已隔离的重试冲突，`retry_conflict_source` 保存快照侧的来源，申请和派发按来源索引核对冲突。旧记录在启动核验时回填，恢复成功时一并清除该字段和隔离标记。

恢复排期时按同一时刻比较计划时间，兼容不含可解析时间的旧事件。仍可执行的任务会交叉核对已知的提交与审核身份。重试在申请、恢复与派发时核对首发及历代申请。已完成的旧重试通过核验后补记 `retry_sent_for`，新投递在写入回执的同一事务中记录该字段。唯一索引防止并发写入第二份结果。若投递标记和快照指向不同首发，服务保留原始快照，隔离该重试，暂停双方的新申请和重试投递。

统计查询同时参考独立的候选标记、摘要阶段和重试来源。启动核验完成后，另一个后台任务每 5 秒按创建序号倒序检查最多 100 条未隔离记录，走完一轮后从最新记录继续。它根据原始快照修复摘要、关联字段、统计候选标记和到期时间。若多个索引同时异常，统计可能在巡检到该条记录前短暂偏差。

工作台用 H2 生成列 `summary_state` 区分摘要状态，按状态、阶段和通道汇总全局计数。无关键词时从同一次汇总计算筛选总数。普通巡检和隔离复查各自按索引分批读取。

## 调度状态

`GET /api/scheduler` 返回本地服务的全局调度快照。查询不触发任务执行。接口直接统计数据库中的到期索引，不读取任务正文、名单或回执。

```sh
curl -sS http://127.0.0.1:8080/api/scheduler
```

| 字段 | 含义 |
| --- | --- |
| `observedAt` | 服务端采集时刻，UTC |
| `dueChecks` | 正常队列中已到期的检查总量，包含正文到期和排期投递，跨全部批次统计 |
| `isolatedDueChecks` | 已到期但处于隔离状态的检查数量，不消耗正常队列的调度额度 |
| `oldestDelayMillis` | 正常队列中最早到期的检查已等待的毫秒数，空队列为 0 |
| `worker.lastScanAt`、`worker.lastSuccessfulScanAt` | 最近一次扫描、最近一次成功读取队列的开始时刻。空队列也算查询成功，暂无对应扫描时为 `null` |
| `worker.dispatched`、`worker.expired`、`worker.held` | 调度器已写入的自动投递、过期、转人工确认次数。手动投递不计入 |
| `worker.maxDispatchDelayMillis` | 成功写入的自动投递中，处理时刻相对计划时刻的最大延迟。尚无自动投递时为 0 |
| `worker.changed`、`worker.conflicts` | 选中后已无需处理的次数、版本条件写入未成功的次数 |
| `worker.scanFailures`、`worker.readFailures` | 扫描队列失败次数、读取或核对单条任务快照失败次数 |
| `worker.processingFailures`、`worker.restoreFailures` | 单条处理或写入异常次数、启动时校正单条索引失败次数 |

`worker` 仅保留进程本次启动以来的统计。积压查询和进程计数分别采集，任务正在处理时两者可能相差一次更新。失败次数按尝试累计，同一任务可能出现多次。
