# 公海车单全链路监控设计

## 1. 目标

当前业务状态分散在原始消息表、公海同步表、商品明细表和发单任务表中。不同阶段使用了不同的状态值，AI 请求和回调还存在外部服务边界，所以只看某一张表无法回答以下问题：

- 某个具体单子当前走到哪一步。
- 哪些消息被归到这张单里。
- 这张单在解析、关联、AI 或发单的哪一步停住。
- 某个状态变化前后，字段具体发生了什么变化。
- 失败是业务失败、等待中、外部结果不确定，还是监控本身没有观察到。

本设计增加一条**旁路监控链路**。它只读取现有业务变化并写入独立监控存储，不修改业务表，不改变业务状态判断，不阻断业务请求，不重试业务操作。

本文件是设计稿，不包含业务代码、数据库迁移或运行时开关。获得评审通过后再按本文的实施边界拆分任务。

## 2. 现有链路与可观测缺口

```mermaid
flowchart LR
    W["微信机器人采集微信群或企微群"] --> R["maoche_robot_crawler_message"]
    R --> P["淘宝或京东公海解析"]
    P --> S["maoche_robot_crawler_message_sync"]
    R --> G["按群和发送人切多单"]
    G --> A["relation_id"]
    S --> J["AI 组装和提交"]
    A --> J
    J --> K["AI 外部队列"]
    K --> C["AI 回调"]
    C --> D["企微发单任务"]
    D --> T["dispatch task / delivery / attempt"]

    R -.-> N1["原始状态有变化，缺少统一时间线"]
    S -.-> N2["解析失败原因分散在状态和 remarks"]
    K -.-> N3["taskId 未作为业务关联键持久化"]
    C -.-> N4["回调和发单结果跨线程、跨服务"]
    T -.-> N5["投递结果与原始 robotMsgId 没有直接外键"]
```

### 2.1 当前已有业务标识

| 标识 | 现有含义 | 可用于监控关联 |
| --- | --- | --- |
| `robot_msg_id` | 原始消息表主键对应的微信机器人消息 | 消息级稳定主键。每张图、每条文本一条记录。 |
| `fromgid` | 来源群标识 | 区分微信群和企微群中的具体来源群。 |
| `fromid` | 发消息的用户标识 | 关联切单的第二个分组维度。 |
| `relation_id` | 关联任务收口后写入的组标识 | 一张公海车单的业务分组键，通常是该组首条原始消息 ID。 |
| `robot_msg_id` 与 `maoche_robot_crawler_message_sync.robot_msg_id` | 原始消息与公海同步记录的关联 | 解析结果回溯键。 |
| AI `taskId` | 一次 AI 图文请求的 UUID | 只出现在 AI 请求体和回调体中，需要旁路观察记录。 |
| 本地 dispatch `task.id` | 一个发送账号的一组群发任务 | 发单任务键。一个 AI 回调可能为多个账号创建多个任务。 |
| WCR `data.taskId` | 单条消息被网关受理后返回的远端任务键 | 单条投递的下游关联键。 |

### 2.2 关键缺口

`relation_id` 在关联任务收口后才产生，所以消息刚采集时无法直接得到最终的车单 ID。监控需要先建立消息级轨迹，等观察到 `relation_id` 后再合并为车单级轨迹。

AI 请求、AI 回调和 WCR 请求的关联信息没有完整落在现有业务表中。只做业务表轮询可以判断一部分状态，但不能保证记录外部任务 ID 和每次调用的前后结果。首版必须把数据库变化和外部边界观察分开设计，缺少边界证据时明确展示“观察缺口”，不能用推测补齐。

## 3. 设计原则

1. **旁路写入。** 监控写入独立库表或独立存储，不向现有业务表增加字段，不复用业务状态字段承载监控状态。
2. **业务失败关闭监控。** 监控写入失败时丢弃或延迟监控事件，不能抛回业务线程，不能阻断采集、解析、AI、回调和发单。
3. **事件不可变。** 监控事件只追加，不覆盖历史。当前进度由事件投影生成，原始事件保留用于追查。
4. **先证据后判断。** 只有观察到业务状态或外部响应，才能生成成功或失败事件。超时只能标为 `STUCK` 或 `OBSERVATION_GAP`，不能伪造业务失败。
5. **幂等可重放。** CDC、日志和边界探针可能重复投递，事件必须使用幂等键去重，允许从游标继续消费。
6. **最小数据。** 默认只保存状态、计数、哈希、长度、错误码和脱敏摘要，不保存完整消息正文、图片内容、token、手机号或真实姓名。
7. **兼容历史数据。** 历史消息没有监控事件时，通过回放现有表生成 `BACKFILL` 事件，并在时间线上标注为推断自存量数据。

## 4. 推荐架构

### 4.1 总体结构

```mermaid
flowchart TD
    B[(业务库)] -->|MySQL binlog / CDC，只读账号| O[监控采集器]
    L[业务日志和外部边界访问日志] --> O
    X[AI / WCR 网关响应摘要] --> O
    O --> Q[监控事件队列]
    Q --> I[监控事件入库器]
    I --> M[(监控库)]
    M --> V[车单状态投影器]
    V --> API[查询接口]
    API --> UI[车单时间线和失败定位页]
    M --> AL[卡点与失败告警]
```

### 4.2 采集方式分层

#### 第一层，必须实现的无侵入采集

使用业务库 CDC 读取下列表的新增和更新。CDC 账号只读，不执行业务 SQL，不持有业务锁。

- `maoche_robot_crawler_message`
- `maoche_robot_crawler_message_sync`
- `maoche_robot_crawler_message_product`
- `maoche_dispatch_task`
- `maoche_dispatch_message`
- `maoche_dispatch_recipient`
- `maoche_dispatch_delivery`
- `maoche_dispatch_attempt`
- `maoche_dispatch_account`

CDC 的行镜像必须保留 `before` 和 `after`。监控消费者根据行变化生成状态事件和字段差异，不能通过再次更新业务表补写状态。

#### 第二层，必须实现的外部边界观察

AI 和 WCR 的请求、响应不完整持久化在上述表中，需要在现有网关或 HTTP 访问层旁路记录以下元数据：

- AI 请求的 `taskId`、有序 `msgId` 列表、内容类型列表、内容摘要、外部 HTTP 状态和受理摘要。
- AI 回调的 `taskId`、每个 `msgId`、是否有 `aiContent`、审核结果和回调 HTTP 结果。
- 本地发单任务创建结果，包括账号、消息数量、目标群数量和本地 task ID。
- WCR 单条请求的 `delivery_id`、账号、会话摘要、WCR 返回的远端 task ID、结果分类和安全响应摘要。

边界观察器只复制请求和响应的脱敏元数据，不能修改请求体、响应体、HTTP 状态、超时或重试策略。观察器不可用时，业务调用继续按原逻辑执行，监控侧写入一条 `OBSERVATION_GAP`，并由监控告警处理。

首版优先使用已有网关的访问日志、反向代理镜像或 HTTP 观测能力。若只能在猫车进程内增加探针，应使用独立的旁路切面或客户端监听器，捕获失败必须被监控组件自己吸收，不能向业务方法抛出异常。该探针属于后续实施方案，需单独评审，不在本设计中直接改业务方法。

#### 第三层，回放与对账

每日或按需运行只读对账任务，比较监控投影与业务表当前状态。对账只新增监控事件和差异记录，不修正业务表。对账发现业务表存在但监控没有的记录时，生成 `RECONCILED` 事件并标注来源为 `RECONCILIATION`。

## 5. 轨迹模型

### 5.1 两级轨迹

```mermaid
flowchart LR
    M1["消息轨迹 m-robotMsgId"] --> L["关系映射"]
    M2["消息轨迹 m-robotMsgId"] --> L
    M3["消息轨迹 m-robotMsgId"] --> L
    L --> O["车单轨迹 o-relationId"]
    O --> AI["AI taskId 映射"]
    O --> DT["本地 dispatch task 映射"]
    DT --> WD["WCR remote taskId 映射"]
```

**消息轨迹**在第一次观察到原始消息插入时创建，稳定键为 `m-<robot_msg_id>`。**车单轨迹**在第一次观察到非空 `relation_id` 时创建，稳定键为 `o-<relation_id>`。关联收口前，页面展示消息轨迹和“待生成车单轨迹”，不通过时间窗口猜测车单 ID。

一个车单可以包含多条消息，一个 AI 请求可以包含一个车单的一组图文，一个账号可能对应一个本地发单任务，多个账号会生成多个本地发单任务，一个本地任务下又有多个目标群和多条投递。因此不能把 AI task ID、本地 task ID 或 WCR task ID 当成车单主键。

### 5.2 监控存储模型

#### `ocean_monitor_message`

消息级索引，保存一条原始消息的稳定身份和当前投影。

| 字段 | 说明 |
| --- | --- |
| `id` | 监控内部主键 |
| `message_trace_id` | `m-<robot_msg_id>`，唯一 |
| `robot_msg_id` | 原始业务消息 ID |
| `source_group_id` | `fromgid`，脱敏展示可另存摘要 |
| `source_group_type` | `WECHAT_GROUP` 或 `WEWORK_GROUP`，来源以机器人上报字段或配置映射为准 |
| `sender_id` | `fromid` 的脱敏值或摘要 |
| `message_type` | 文本、图片等 |
| `relation_id` | 观察到后回填监控投影，不回写业务表 |
| `raw_status` | 原始消息表当前状态 |
| `sync_status` | 公海同步表当前状态 |
| `current_stage` | 消息级当前阶段 |
| `current_outcome` | `RUNNING`、`WAITING`、`SUCCEEDED`、`FAILED`、`UNKNOWN`、`STUCK` |
| `first_observed_at`、`last_observed_at` | 监控观察时间 |
| `last_event_id` | 当前投影对应的最后事件 |

#### `ocean_monitor_order`

车单级聚合索引。

| 字段 | 说明 |
| --- | --- |
| `order_trace_id` | `o-<relation_id>`，唯一 |
| `relation_id` | 业务关联 ID |
| `source_group_id` | 来源群 ID |
| `source_group_type` | 微信群或企微群 |
| `sender_id` | 发送人摘要 |
| `message_count` | 组内消息数量 |
| `text_count`、`image_count` | 组内文本和图片数量 |
| `current_stage` | 车单当前阶段，按最早未完成的消息和未决外部事件聚合 |
| `current_outcome` | 车单当前结果 |
| `first_message_at`、`last_message_at` | 微信消息时间 |
| `first_observed_at`、`last_observed_at` | 监控时间 |
| `failure_stage`、`failure_code` | 第一处已确认失败 |
| `pending_reason` | 当前等待原因 |

#### `ocean_monitor_event`

追加式事件表，是排查时间线的事实来源。

| 字段 | 说明 |
| --- | --- |
| `event_id` | 全局唯一事件 ID |
| `message_trace_id` | 可为空，适用于整车单事件 |
| `order_trace_id` | 可为空，关联收口前允许为空 |
| `stage` | 采集、解析、关联、AI、发单等阶段 |
| `event_type` | `STARTED`、`STATE_CHANGED`、`SUCCEEDED`、`FAILED`、`WAITING`、`SKIPPED`、`UNKNOWN`、`OBSERVATION_GAP` |
| `event_time` | 业务事件发生时间，优先取业务记录时间 |
| `observed_at` | 监控观察到的时间 |
| `source_type` | `CDC`、`BOUNDARY`、`LOG`、`RECONCILIATION`、`BACKFILL` |
| `source_table`、`source_pk` | 业务证据位置 |
| `before_snapshot` | 允许字段的变更前快照 |
| `after_snapshot` | 允许字段的变更后快照 |
| `diff_snapshot` | 监控计算的字段差异 |
| `error_code` | 稳定错误分类 |
| `error_message_safe` | 脱敏后的短原因 |
| `ai_task_id` | 观察到时填写 |
| `dispatch_task_id` | 观察到时填写 |
| `remote_task_id` | WCR 观察到时填写 |
| `payload_digest` | 请求或响应摘要，不能还原原文 |
| `idempotency_key` | 去重键，唯一索引 |
| `observer_version` | 监控规则版本 |

#### `ocean_monitor_link`

外部 ID 映射表。一个车单允许多个 dispatch task 和多个 WCR task。

```text
order_trace_id -> message_trace_id
order_trace_id -> ai_task_id
order_trace_id -> dispatch_task_id
dispatch_task_id -> delivery_id
 delivery_id -> remote_task_id
```

映射写入只在监控库发生。业务库不增加外键、不增加回写字段。

## 6. 监控阶段和事件定义

### 6.1 阶段状态机

```mermaid
stateDiagram-v2
    [*] --> COLLECTED
    COLLECTED --> PLATFORM_DETECTED: 文本识别到 tb 或 jd
    COLLECTED --> RELATION_WAITING: 命中 SPECIAL 关联规则
    PLATFORM_DETECTED --> PARSE_RUNNING
    PARSE_RUNNING --> PARSE_SUCCEEDED
    PARSE_RUNNING --> PARSE_FAILED
    RELATION_WAITING --> RELATION_FINISHED
    RELATION_FINISHED --> AI_WAITING
    PARSE_SUCCEEDED --> AI_WAITING
    AI_WAITING --> AI_SUBMITTED
    AI_WAITING --> AI_PREPARE_FAILED
    AI_SUBMITTED --> AI_CALLBACK_RECEIVED
    AI_SUBMITTED --> AI_CALLBACK_WAITING
    AI_CALLBACK_RECEIVED --> AI_REJECTED
    AI_CALLBACK_RECEIVED --> DISPATCH_TASK_CREATED
    DISPATCH_TASK_CREATED --> DELIVERY_RUNNING
    DELIVERY_RUNNING --> DELIVERY_ACCEPTED
    DELIVERY_RUNNING --> DELIVERY_FAILED
    DELIVERY_RUNNING --> DELIVERY_UNKNOWN
    DELIVERY_ACCEPTED --> [*]
    DELIVERY_FAILED --> [*]
    DELIVERY_UNKNOWN --> [*]
    PARSE_FAILED --> [*]
    AI_PREPARE_FAILED --> [*]
    AI_REJECTED --> [*]
```

状态机是监控投影，不替代现有业务状态机。`WAITING`、`STUCK` 和 `OBSERVATION_GAP` 只表示监控判断或证据缺失，不会被写回业务状态。

### 6.2 业务证据与监控事件对应关系

| 监控阶段 | 观察证据 | 成功或等待判定 | 失败或不确定判定 |
| --- | --- | --- | --- |
| `COLLECTED` | 原始消息表插入 | 观察到 `robot_msg_id` | CDC 缺口时只能报 `OBSERVATION_GAP` |
| `PLATFORM_DETECTED` | `aff_type`、`processed` 变化 | `aff_type=tb/jd` 且进入同步记录 | 平台为空或没有同步记录，记录 `PLATFORM_UNRESOLVED`，不能直接归为业务失败 |
| `PARSE_RUNNING` | 同步表 `INIT`、解析任务日志或记录更新时间 | 记录进入处理 | 长时间没有后继事件时标 `PARSE_STUCK`，阈值配置化 |
| `PARSE_SUCCEEDED` | 同步表 `status=NORMAL`、`processed=1`、商品明细 | 文案、资源和商品明细可关联 | `FAIL`、`EXCEPTION` 或明确上游错误为 `PARSE_FAILED` |
| `RELATION_WAITING` | 原始表 `status=SPECIAL` | 仍等待新消息或 2 分钟收口 | 超过运营阈值仍未收口为 `RELATION_STUCK`，不是业务失败 |
| `RELATION_FINISHED` | 原始表批量更新为 `FINISHED` 且 `relation_id` 非空 | 组内成员可枚举 | 组成员缺失或 relation 映射不完整为 `RELATION_INCOMPLETE` |
| `AI_WAITING` | 关联组已收口，文本解析正常，图片可用性可判断 | 满足现有提交条件 | 缺同步记录、文案为空、图片原图缺失、文本超过 30 分钟分别记录原因 |
| `AI_SUBMITTED` | AI 请求边界事件，含 `taskId` 和 msg ID 列表；原始表状态为 `OCEAN` 可作为交叉证据 | 请求被观察到 | 请求边界不可见时记录 `OBSERVATION_GAP`，不能仅因 `OCEAN` 反推请求成功 |
| `AI_CALLBACK_RECEIVED` | AI 回调边界事件，含 task ID 和 msg ID | 收到完整回调 | 超过配置阈值未收到为 `AI_CALLBACK_STUCK` |
| `AI_REJECTED` | 回调中空文案或静默词，原始表写 `AI_ANALYSIS_FAIL` | 记录每条被拒文本及整组结论 | 回调证据缺失时不能生成拒绝结论 |
| `DISPATCH_TASK_CREATED` | 本地 dispatch task 插入、消息和接收人快照 | 任务进入 `RUNNING` 或至少创建成功 | 无启用群、配置错误、事务失败为 `DISPATCH_BUILD_FAILED` |
| `DELIVERY_RUNNING` | delivery 进入 `SENDING`，attempt 进入 `SENDING` | 等待单条 WCR 结果 | 认领超时为 `DELIVERY_STUCK` |
| `DELIVERY_ACCEPTED` | attempt 返回 `ACCEPTED`，delivery 为 `ACCEPTED` | 网关已受理 | 不能等同于群内最终送达 |
| `DELIVERY_FAILED` | attempt `FAILED` 或账号错误 | 单条失败或任务暂停 | 记录 code 和安全摘要 |
| `DELIVERY_UNKNOWN` | attempt `UNKNOWN`、超时或 5xx | 任务暂停，等待人工核对 | 禁止监控自动重发 |

### 6.3 失败码建议

错误码固定在监控规则中，错误详情放 `error_message_safe`。建议初始分类如下：

```text
COLLECT_FILTERED             消息被采集规则过滤，不算业务失败
PLATFORM_UNRESOLVED          平台无法识别
SYNC_RECORD_MISSING          找不到公海同步记录
PARSE_UPSTREAM_FAILED        淘宝或京东上游解析失败
PARSE_SIMILAR                公海内容或商品相似
PARSE_EXCEPTION              解析异常
RELATION_NOT_CLOSED          关联组仍未收口
RELATION_MEMBER_MISSING      关联组成员不完整
AI_TEXT_MISSED               AI 前文本缺失
AI_IMAGE_NOT_READY           图片原图未准备好
AI_INPUT_TIMEOUT              文本超过 AI 允许时效
AI_CALLBACK_REJECTED         AI 回调判定静默或审核未通过
AI_CALLBACK_TIMEOUT          未在监控阈值内收到 AI 回调
DISPATCH_NO_RECIPIENT        没有启用目标群
DISPATCH_CONFIG_INVALID      发单配置无效
DISPATCH_BUILD_FAILED        本地发单任务创建失败
DELIVERY_FAILED              WCR 明确失败
DELIVERY_ACCOUNT_ERROR       账号不可用
DELIVERY_UNKNOWN             网关结果不确定
OBSERVATION_GAP              监控没有拿到所需证据
```

`COLLECT_FILTERED`、`RELATION_NOT_CLOSED`、`OBSERVATION_GAP` 是业务未继续或证据不全，不应在页面上和已确认的业务失败混为一类。

## 7. 每一步的前后快照

### 7.1 快照原则

监控事件使用字段白名单。每个事件同时保存：

- `before_snapshot`，CDC 的变更前值。首次插入为空。
- `after_snapshot`，CDC 的变更后值。
- `diff_snapshot`，只保留变化字段和值摘要。
- `evidence`，来源表、主键、CDC 位点或边界请求摘要。

同一业务字段既可能被多个任务写入，事件必须附带 `source_table`、`source_pk` 和 `observed_at`。业务时间使用记录中的 `time`、`wx_time`、`create_time` 或 `created_at`，监控接收时间单独保存，不能用接收时间覆盖业务时间。

### 7.2 各阶段快照白名单

| 阶段 | 记录的前后字段 |
| --- | --- |
| 采集 | `robot_msg_id`、`fromgid` 摘要、`fromid` 摘要、`toid` 摘要、`msgtype`、`time`、`processed`、`aff_type`、`status`、`relation_id`、`msg_hash`、`msg_length` |
| 公海同步 | `robot_msg_id`、同步主键、`aff_type`、`processed`、`status`、`wx_time`、`resource_id_count`、`product_hash`、`msg_hash`、`msg_length`、`remarks.apiErrorMap` 的错误码摘要 |
| 商品明细 | `robot_msg_id`、同步主键、商品明细数量、资源 ID 摘要、商品 ID 摘要、API 结果摘要。默认不保存标题、店铺名、推广文案原文。 |
| 关联 | 来源群摘要、发送人摘要、消息 ID 有序列表、消息类型有序列表、首末消息时间、旧 relation ID、新 relation ID、组成员数量 |
| AI 提交 | AI task ID、消息 ID 有序列表、内容类型有序列表、每条内容的 hash 和长度、HTTP 状态、响应分类。提交节点额外把实际请求体保存到 `submit_content`，供诊断页核对文案和图片地址。 |
| AI 回调 | AI task ID、消息 ID、有无 `aiContent`、文案 hash 和长度、通过或静默判定、审核原因码、回调 HTTP 状态 |
| 发单建任务 | 本地 dispatch task ID、账号 key、企微账号 ID 摘要、消息数量、接收群数量、任务状态 |
| 投递 | task ID、delivery ID、消息序号、接收群摘要、消息类型、attempt ID、WCR remote task ID、outcome、code、duration、response summary |

### 7.3 内容脱敏

- 文本和图片只保存不可逆摘要、长度和类型，默认不保存正文或图片地址。
- 账号 ID、群 ID、用户 ID、会话 ID 使用不可逆摘要展示，原值只保存在有权限的审计区域。
- `token`、Authorization、手机号、真实姓名、身份证、银行卡号一律不落监控表。
- `submit_content` 是唯一保存完整 AI 请求内容的字段：它只包含提交节点已组装的公海文案和图片地址，用于运营在诊断页核对“实际提交了什么”。其他阶段仍只保存摘要和长度。
- 错误信息最多保存固定长度的安全摘要，不复制外部响应原文。

## 8. 单子查询与聚合规则

### 8.1 查询入口

监控查询至少支持以下任一键：

- `robotMsgId`
- `relationId`
- AI `taskId`
- 本地 dispatch `taskId`
- WCR `remote_task_id`
- `source_group_id + source_message_time`，仅用于人工缩小范围，不能代替唯一键

推荐查询接口返回以下结构：

```json
{
  "orderTraceId": "o-101",
  "currentStage": "AI_CALLBACK_WAITING",
  "currentOutcome": "STUCK",
  "failure": null,
  "messages": [],
  "externalIds": {
    "aiTaskIds": [],
    "dispatchTaskIds": [],
    "remoteTaskIds": []
  },
  "timeline": [],
  "observationGaps": []
}
```

接口只是读监控库，不实时查询或修改业务库。没有 `relation_id` 时返回消息级轨迹，并明确 `orderTraceId` 尚未生成。

### 8.2 当前阶段聚合

车单级当前阶段按以下优先级计算：

1. 存在已确认业务失败的消息或外部投递，显示最早失败阶段。
2. 没有失败时，显示最早未完成且有证据的阶段。
3. 只有全部投递为 `ACCEPTED` 时显示 `COMPLETED`，该结论仍表示网关受理完成。
4. 存在未决 `UNKNOWN` 时显示 `DELIVERY_UNKNOWN`，不显示完成。
5. 只有监控缺证据时显示 `OBSERVATION_GAP`，不把缺证据推断成失败。

### 8.3 示例时间线

```text
10:00:00  COLLECTED              raw message id=101 inserted
10:00:01  PLATFORM_DETECTED      aff_type=tb
10:00:02  PARSE_RUNNING           sync id=9001 status=INIT
10:00:08  PARSE_SUCCEEDED         sync status INIT -> NORMAL, products=1
10:01:30  RELATION_FINISHED       relation_id=101, members=[101,102,103]
10:01:31  AI_SUBMITTED            ai_task_id=ai-xxx, contents=3
10:01:35  AI_CALLBACK_RECEIVED    ai_task_id=ai-xxx, contents=3
10:01:36  DISPATCH_TASK_CREATED    dispatch_task_id=501, recipients=2
10:01:37  DELIVERY_ACCEPTED       delivery_id=7001, remote_task_id=8001
10:01:42  DELIVERY_UNKNOWN        delivery_id=7002, code=HTTP_503
```

页面应能直接回答“停在 AI 回调等待”或“第 2 个目标群的单条投递结果不确定”，而不是只显示一个笼统的 `FAILED`。

## 9. 可靠性、并发和幂等

### 9.1 事件幂等

建议按来源生成幂等键：

```text
CDC:           cdc:<source_table>:<source_pk>:<binlog_file>:<binlog_pos>
Boundary:      boundary:<direction>:<request_id_or_digest>:<observed_at_bucket>
Reconciliation: reconcile:<source_table>:<source_pk>:<after_hash>
Backfill:      backfill:<source_table>:<source_pk>:<snapshot_time>
```

外部边界没有请求 ID 时，必须使用请求摘要、业务 task ID、消息 ID 列表和时间窗口的组合，不能只使用内容 hash。相同内容允许重复出现，监控不能因此错误合并不同车单。

### 9.2 失败隔离

- 监控队列、监控库或投影器不可用时，采集、解析、AI 和发单不回滚。
- 监控消费者只允许重试监控写入，不允许重放 AI、转链或 WCR 业务请求。
- 监控事件写入使用有界异步队列和独立线程池，满载时记录丢弃计数，并由 CDC 位点或边界日志补偿。
- 任何监控异常都不能覆盖业务异常，也不能改变业务方法的返回值和异常类型。
- 多实例部署时，监控事件消费使用 MQ 竞争消费或数据库幂等，不使用单机内存队列作为全局唯一保障。

### 9.3 顺序和迟到事件

CDC 事件按源分区顺序消费。投影器按业务时间和 CDC 位点保存版本，迟到事件不能覆盖更晚的 `after_snapshot`。AI 回调可能晚于原始表状态变化，使用 `ai_task_id + msg_id` 作为外部映射，并在时间线上保留真实到达顺序。

## 10. 性能与数据保留

- 首次只回放当前仍可追溯的业务数据，回放窗口和批量大小由部署容量评估后配置，不一次性加载全表。
- CDC 消费按表分区，监控库按 `observed_at` 和 `order_trace_id` 建索引。
- 事件大字段只保存 hash 和长度，避免把消息正文复制到监控库。
- 事件表、快照表和错误摘要分别设置保留策略。保留期由合规和排障需求确认后配置，不能在代码中硬编码。
- 监控查询按页或游标返回，单次返回的事件数设上限。

## 11. 告警和看板

### 11.1 车单详情页

- 顶部显示 `order_trace_id`、来源群类型、来源群摘要、发送人摘要、当前阶段和当前结果。
- 中间显示消息成员列表，区分文本和图片，展示每条消息自己的公海状态、关联状态和 AI 状态。
- 时间线展示每个事件的业务时间、观察时间、前后字段差异、证据来源和外部 ID。
- 失败卡片展示阶段、稳定错误码、安全原因、首次发生时间、重试或等待次数。
- “提交 AI 任务”节点提供“查看提交内容”，展开 `submit_content` 中的 AI task ID、消息 ID、内容类型和实际提交的文本或图片地址。
- “AI 回调”节点提供“查看回调结果”，展开 `callback_content` 中的每条 `aiContent`；静默拦截、发单入队失败和处理异常会直接显示在时间线上。
- 观察缺口单独展示，避免把监控不完整误认为业务失败。

### 11.2 运营看板

- 各阶段当前积压量和停留时长分布。
- 解析失败按平台、上游错误码和版本分布。
- 关联等待超过阈值的组数以及成员缺失数量。
- AI 提交、回调等待和静默比例。
- 发单任务按账号、目标群、投递结果分类。
- `UNKNOWN`、`OBSERVATION_GAP` 和 CDC 延迟单独告警。

### 11.3 阈值

代码中已有的业务时间约束直接作为事实展示，例如关联收口逻辑中的 1 分钟分段和 2 分钟末组收口，以及 AI 输入中的 30 分钟文本时效。监控告警阈值，例如“解析多久算卡住”和“AI 回调多久未到算卡住”，需要按线上平均耗时和业务方确认后配置，不能把猜测值写进设计或代码。

## 12. 实施步骤

### 第 0 步，确认口径

- 确认“单子”以 `relation_id` 作为业务分组键。
- 确认来源群类型如何从微信机器人上报字段或账号配置映射为微信群、企微群。
- 确认 AI 和 WCR 网关是否可以提供只读访问日志或请求镜像。
- 确认监控数据保存位置、权限、保留期和查询入口。

### 第 1 步，先做 CDC 监控

- 创建监控库和四类监控表，不修改现有业务表。
- 开通业务库只读 CDC 账号和指定表的 binlog 订阅。
- 回放原始消息、公海同步和发单表，生成消息轨迹、关系映射和当前投影。
- 上线单子详情查询，先覆盖采集、解析、关联和发单表状态。

### 第 2 步，补齐外部边界证据

- 从 AI 网关记录请求 task ID、msg ID 列表和回调结果摘要。
- 从发单服务记录本地 task ID 与消息组、目标群数量的关系。
- 从 WCR 网关记录单条 remote task ID 与 delivery ID 的关系。
- 对没有可用边界证据的节点统一生成 `OBSERVATION_GAP`，不通过猜测补齐。

### 第 3 步，对账和告警

- 增加只读对账任务，检测监控投影与业务表当前状态的差异。
- 增加 CDC 延迟、事件落库失败、外部观察缺失和业务阶段卡点告警。
- 抽取真实样本验证一条车单从消息成员到最终投递的完整时间线。

### 第 4 步，评审后再实施探针

只有当 CDC、日志和边界镜像仍无法提供足够证据时，才评估在猫车进程中增加旁路探针。探针必须满足以下条件：

- 只采集参数摘要和返回摘要，不参与业务判断。
- 监控写入使用异步队列，异常自动吸收。
- 不修改业务返回值、状态码、异常、重试、超时和事务边界。
- 不在业务锁内执行监控数据库或网络 IO。
- 先做压测和故障演练，再进入灰度。

## 13. 验收标准

### 单子追踪

- 输入任意 `robotMsgId`，可以看到消息轨迹以及当前是否已归入 `relation_id`。
- 输入任意 `relation_id`，可以列出完整成员和每个成员的阶段状态。
- 输入 AI task ID、本地 dispatch task ID 或 WCR remote task ID，可以反查到车单和具体消息。

### 失败定位

- 每个已确认失败都有阶段、稳定错误码、首次发生时间和证据来源。
- 解析失败能区分上游失败、相似、异常和缺少同步记录。
- AI 能区分输入准备失败、回调等待、AI 静默和外部观察缺口。
- 发单能区分建任务失败、账号错误、单条明确失败和结果不确定。

### 前后变化

- 每个状态变化事件能显示允许字段的 `before`、`after` 和 `diff`。
- 关联收口能显示成员列表、首末消息时间和 relation ID 变化。
- 每个外部调用能显示安全请求摘要、响应分类、耗时和外部任务 ID，缺失时显示观察缺口。

### 无业务干预

- 监控组件停止时，现有业务流程仍能完成原有调用和状态更新。
- 监控写入异常不改变业务返回值、异常和事务结果。
- 监控重放不会调用 AI、转链或 WCR，不会重复发单。
- 监控库只保存脱敏字段，不保存 token 和完整消息正文。

## 14. 当前不确定项

以下问题需要在实现前由业务或部署负责人确认：

1. 微信机器人上报数据中如何可靠区分微信群和企微群，是否有固定来源字段或账号映射。
2. AI 队列和回调是否能提供只读请求日志，以及请求日志是否包含 `taskId` 和完整 `msgId` 列表。
3. 发单回调到本地 task ID 的映射是否能从现有发单库或网关日志准确恢复。
4. WCR 是否提供按 remote task ID 查询最终送达结果的只读接口。
5. 监控库的存储位置、访问角色、保留期和脱敏策略。
6. 解析、AI 回调和发单的卡点告警阈值。

在这些问题确认前，不能宣称能百分之百还原外部调用的前后变化。CDC 可以覆盖业务表变化，外部边界需要对应的只读证据。

## 16. 落地成本与推荐方案

### 16.1 首版采用一张监控事件表和内嵌旁路埋点

首版可以只新增一张 `ocean_monitor_event` 事件表、一个内嵌旁路埋点组件和一个查询接口。业务节点只提交轻量事件，事件由异步写入器批量落表。XXL-JOB 只承担补偿扫描和对账，不承担主链路记录。埋点不修改现有业务表，也不参与现有业务事务。

一张事件表同时保存历史事件和当前快照。每次观察到业务状态变化就追加一行，页面查询每个 `trace_key` 的最新事件作为当前状态。表中至少需要以下字段：

| 字段 | 作用 |
| --- | --- |
| `id` | 监控事件主键 |
| `trace_key` | 业务证据键，例如 `raw:101`、`sync:9001`、`dispatch_task:501`、`delivery:7002` |
| `message_trace_id` | `m-<robot_msg_id>` |
| `order_trace_id` | 观察到 `relation_id` 后填写 `o-<relation_id>` |
| `stage` | `COLLECTED`、`PARSE`、`RELATION`、`AI`、`DISPATCH`、`DELIVERY` |
| `event_type` | `STARTED`、`STATE_CHANGED`、`SUCCEEDED`、`FAILED`、`WAITING`、`UNKNOWN` |
| `business_status` | 业务表中观察到的原始状态，例如 `SPECIAL`、`FINISHED`、`OCEAN`、`AI_FINISHED`、`NORMAL`、`FAIL` |
| `before_snapshot` | 最近一次监控观察的字段快照 |
| `after_snapshot` | 本次观察到的字段快照 |
| `diff_snapshot` | 变化字段及前后值 |
| `error_code` | 稳定的监控错误码 |
| `error_message_safe` | 脱敏后的错误摘要 |
| `ai_task_id`、`dispatch_task_id`、`remote_task_id` | 观察到时分别填写 |
| `source_table`、`source_pk` | 业务证据位置 |
| `event_time`、`observed_at` | 业务时间和监控观察时间 |
| `after_hash` | 快照哈希，用于去重 |
| `idempotency_key` | 事件幂等键 |

### 16.2 埋点和补偿扫描怎么配合

补偿扫描任务按业务表已有的主键和更新时间增量读取。每轮执行以下动作：

1. 读取原始消息、公海同步、商品明细和发单表的新增或近期变化记录。
2. 把业务记录转换为允许字段的 `after_snapshot`，去掉正文、图片地址、token 和个人信息。
3. 按 `trace_key` 读取监控表中最近一条事件。
4. 比较快照哈希。没有变化时不新增事件，有变化时追加 `STATE_CHANGED` 或结果事件。
5. 根据原始状态、同步状态、关联 ID 和发单状态计算监控阶段。
6. 只写监控表。监控表不可写时记录监控自身的失败指标，业务任务继续运行。

任务使用公司已有的 XXL-JOB 调度，不在代码中新增 `@Scheduled`。扫描频率由线上吞吐和数据库压力评估后配置。

### 16.3 一张表首版能覆盖什么

一张表加内嵌埋点和补偿扫描可以覆盖：

- 某个 `robotMsgId` 是否入库。
- 平台识别、公海同步记录和解析结果是否产生。
- 解析状态从 `INIT` 到 `NORMAL`、`FAIL` 或 `SIMILAR` 的变化。
- 多单关联前的 `SPECIAL`、关联完成后的 `FINISHED` 和 `relation_id`。
- AI 前置条件是否满足，以及原始消息是否进入 `OCEAN` 或 `AI_FINISHED`。
- 发单任务、投递记录和已受理、失败、结果不确定等状态。
- 每次被扫描到的前后快照和字段差异。

### 16.4 一张表首版看不到什么

以下信息不在现有业务表中，单靠扫描无法保证完整记录：

- AI 外部请求的 UUID `taskId` 和完整请求响应前后文。
- AI 回调到达但业务表尚未更新时的瞬时状态。
- WCR 请求的完整 HTTP 结果和远端 task ID，若它没有同步落入发单表。
- 两次扫描之间发生又恢复的短暂状态，例如 `SENDING` 很快变成 `ACCEPTED`。
- CDC 能提供的严格行级 `before` 镜像。扫描只能把上一次监控快照当作 `before`，首次观察没有真实的变更前值。

这些情况在页面上显示为 `OBSERVATION_GAP`，不能根据最终状态推测中间发生过什么。

### 16.5 成本分层

| 方案 | 新增内容 | 基础设施成本 | 证据完整度 | 适合阶段 |
| --- | --- | --- | --- | --- |
| 一张事件表 + 只读扫描 | 1 张表、1 个 XXL-JOB 任务、查询接口 | 低。使用现有数据库和调度平台 | 能覆盖业务表状态，可能漏掉瞬时状态和外部 task ID | 首版验证和日常排查 |
| 在同一张表补充边界事件 | AI、回调和 WCR 的只读访问日志或旁路观察器 | 中。主要是日志接入和脱敏处理 | 能补齐外部 task ID、请求摘要和响应结果 | 首版稳定后 |
| CDC + 事件队列 | binlog 订阅、CDC 组件、MQ 和独立监控库 | 中高。需要平台权限、运维和容量规划 | 行级变化完整，适合高吞吐和严格审计 | 规模扩大或完整审计 |

### 16.6 推荐落地顺序

第一阶段做“一张表 + 内嵌旁路埋点 + 异步写入 + 查询页面”，补偿扫描只负责弥补进程重启或埋点丢弃。先验证运营人员能否通过 `robotMsgId`、`relation_id` 和本地 dispatch task ID 找到卡点，确认阶段映射和错误码。

第二阶段把 AI 和 WCR 的只读边界日志写入同一张事件表，补齐外部任务 ID。边界采集失败只写 `OBSERVATION_GAP`，不影响外部调用。

第三阶段根据埋点丢弃率、补偿扫描遗漏率和数据库负载决定是否引入 CDC。只有现有埋点和补偿扫描无法满足吞吐或审计要求时，才增加 binlog、事件队列和独立监控库。

这个顺序把首版运行成本控制在现有数据库和调度平台范围内，同时保留向完整事件采集升级的路径。

## 17. 内嵌旁路埋点的具体设计

### 17.1 组件形态

新增一个监控报告接口和一个异步实现。业务节点只调用报告接口，不直接写监控表，不直接调用监控数据库或 MQ。

```text
业务节点
  -> MonitorReporter.tryRecord(event)
      -> 组装最小事件
      -> 有界队列 offer，零等待
      -> 立即返回

独立监控线程
  -> 批量取事件
  -> 写 ocean_monitor_event
  -> 写入失败时重试或记录监控自身指标
```

`tryRecord` 必须具备以下行为：

- 队列满时立即返回，并增加 `monitor_event_drop_total`，不阻塞业务线程。
- 监控表、序列化、队列和线程池异常由监控组件自己吸收，不向业务方法抛出异常。
- 不开启业务事务，不持有业务锁，不调用 AI、转链、企微或 WCR。
- 事件对象只包含 ID、状态、计数、摘要和错误码。正文和图片只生成 hash 与长度。
- 事件带 `idempotency_key`，异步写入器可以安全重试。
- 监控实现不可用时调用方继续执行原有业务逻辑，业务应用不因监控写入失败而回滚。

### 17.2 业务节点埋点清单

| 业务节点 | 建议埋点位置 | 记录内容 |
| --- | --- | --- |
| 微信机器人采集 | `CgCatMessageEvent.process` 在 `createRobotCrawlerMessage` 返回 ID 后 | `robot_msg_id`、来源群、发送人摘要、消息类型、原始状态、`aff_type`、采集结果 |
| 公海同步创建 | `SyncOceanController.syncAndAnalysisOceanMessage` 在 `addIfAbsentV2` 返回后 | 同步记录 ID、`robot_msg_id`、初始状态、是否相似、平台、唯一哈希摘要 |
| 公海解析开始 | `AbstraUpOceanStage.process` 进入平台处理前 | 同步记录 ID、平台、解析开始时间、输入长度和摘要 |
| 公海解析成功 | `saveMessageAndProduct` 更新同步记录后 | 解析前后状态、`processed`、资源数量、商品数量、商品哈希、文案摘要 |
| 公海解析失败 | `AbstraUpOceanStage.process` 的 `QueryThirdApiException` 和异常分支 | 失败分类、上游错误码、安全原因、是否允许业务重试、最终状态 |
| 多单关联收口 | `OceanRelationXxlJob.doRelationship` 调用 `relationMessage` 成功后 | 来源群、发送人、成员 ID 有序列表、首末消息时间、旧 relation ID、新 relation ID |
| AI 准备 | `AIOceanXxlJob.doDispatchMessage` 每个等待或失败分支 | 缺同步记录、图片未就绪、解析状态、超时、相似、失败原因和成员列表 |
| AI 提交 | `AIOceanXxlJob.doDispatchMessage` 生成 `AIMessageInfo` 并调用外部 AI 前后 | AI `taskId`、有序 `msgId` 列表、内容类型、数量、请求结果摘要、原始表状态变化 |
| AI 回调 | `SyncOceanController.oceanCallBack` 入口、整组判断和 `sendMessages` 返回后 | AI `taskId`、每条 `msgId`、回调原文、放行或静默原因、图片和文本数量、本地发单 task ID。事件类型为 `AI_CALLBACK_RECEIVED`、`AI_ANALYSIS_FAIL`、`AI_CALLBACK_FAILED`、`AI_FINISHED` |
| 单条企微投递 | `DispatchService.tick` 和 `sendTestStep` 调用 `client.send` 前后 | task ID、delivery ID、attempt ID、接收群摘要、发送开始、WCR 结果、remote task ID、耗时 |
| 投递状态落库 | `DispatchService.finish` 完成 delivery 和 attempt 写入后 | 投递前后状态、outcome、错误码、是否暂停任务、下一条序号 |

埋点调用只增加观测副作用，不改变这些方法原有的分支、返回值、异常、重试和状态更新顺序。

### 17.3 失败保护

业务节点的埋点调用采用旁路保护。推荐每个节点只写一条开始或结果事件，复杂的字段差异在监控线程中计算，减少业务线程 CPU 和序列化开销。

```text
tryRecord(stage, event) 失败
  -> 监控内部记录失败计数
  -> 业务方法继续执行原有代码
```

监控线程批量写表时使用独立连接池和批量插入。监控写入异常不能回滚业务事务。业务进程重启期间未送入队列的事件由补偿扫描发现后写入 `RECONCILIATION` 事件，并在页面上标明观察来源。

### 17.4 事件量和运行成本

业务线程增加的工作只有 ID 提取、状态读取和一次非阻塞 `offer`。监控表写入由独立线程批量执行，事件量与埋点节点数线性增长。首版可以只对状态变化、异常和外部调用记录事件，避免对高频循环中的每一条中间日志逐条落库。

容量评估至少需要统计：每秒采集消息数、每个消息平均事件数、批量大小、队列长度、监控表写入耗时、丢弃事件数和补偿扫描量。根据这些指标再调整批量大小和队列容量，不在业务线程增加等待。

### 17.5 与一张表方案的关系

一张表负责保存监控事实和前后快照。内嵌埋点负责在业务节点产生事实。补偿扫描负责发现埋点丢失或进程重启造成的缺口。三者都只写监控存储，不回写业务表。

这套方式可以在现有工程里先落地，后续再把异步写入器替换为 MQ 或 CDC，业务节点仍然只依赖 `MonitorReporter` 这个旁路接口。

## 15. 代码证据

- [原始消息实体](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/entity/MaocheRobotCrawlerMessageDO.java)
- [公海同步实体](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/entity/MaocheRobotCrawlerMessageSyncDO.java)
- [商品明细实体](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/entity/MaocheRobotCrawlerMessageProductDO.java)
- [公海状态枚举](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/enums/OceanStatusEnum.java)
- [多单关联任务](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/xxl/job/ocean/OceanRelationXxlJob.java)
- [AI 组装和提交](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/xxl/job/ocean/AIOceanXxlJob.java)
- [AI 回调和发单入口](/Users/admin/Downloads/development/mtx/cat/web-api/src/main/java/com/jeesite/modules/cgcat/SyncOceanController.java)
- [企微群发入队](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/service/message/QyWeiXinService.java)
- [发单调度和结果归类](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchService.java)
- [发单表结构](/Users/admin/Downloads/development/mtx/cat/modules/cat/dispatch-migration.sql)

## 18. 本次实现范围

首版已按“一张监控表 + 内嵌旁路埋点 + 异步写入 + 查询接口”落地：

- [监控表迁移脚本](/Users/admin/Downloads/development/mtx/cat/modules/cat/monitoring-migration.sql) 新增 `ocean_monitor_event`，通过幂等键避免重复记录；已有表使用 [提交内容字段迁移](/Users/admin/Downloads/development/mtx/cat/modules/cat/ocean-monitor-submit-content-migration.sql) 增加 `submit_content`，使用 [回调内容字段迁移](/Users/admin/Downloads/development/mtx/cat/modules/cat/ocean-monitor-callback-content-migration.sql) 增加 `callback_content`。
- [监控事件实体](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/entity/OceanMonitorEventDO.java)、[DAO](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/dao/OceanMonitorEventDao.java) 和 [异步报告器](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/service/monitor/OceanMonitorReporter.java) 负责非阻塞批量写入。
- [公海同步埋点](/Users/admin/Downloads/development/mtx/cat/web-api/src/main/java/com/jeesite/modules/cgcat/SyncOceanController.java) 在本地首次读取微信机器人落库消息时记录采集观察点、同步创建和来源群类型摘要。来源群标识只保存哈希。机器人写入数据库发生在外部组件时，首版不改机器人写入逻辑。
- [解析埋点](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/service/stage/cg/ocean/v2/AbstraUpOceanStage.java)、[关联埋点](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/xxl/job/ocean/OceanRelationXxlJob.java)、[AI 埋点](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/xxl/job/ocean/AIOceanXxlJob.java) 和 [发单埋点](/Users/admin/Downloads/development/mtx/cat/modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchService.java) 覆盖开始、等待、成功和失败节点。
- [AI 回调埋点](/Users/admin/Downloads/development/mtx/cat/web-api/src/main/java/com/jeesite/modules/cgcat/SyncOceanController.java) 在回调入口按 `msgId` 反查原始消息的 `relation_id`，与提交事件使用同一个 `traceKey` 和 `orderTraceId`。入口事件保存完整回调原文，结束事件记录放行、静默、发单入队失败或处理异常。监控查询或写入失败不会阻断回调。
- [监控时间线接口](/Users/admin/Downloads/development/mtx/cat/web-api/src/main/java/com/jeesite/modules/cgcat/OceanMonitorController.java) 支持按 `traceKey`、`robotMsgId` 或 `relationId` 查询单据流程。

按 `relationId` 查询时，接口会先读取该关系下的全部 `robotMsgId`，再合并查询关系事件、解析事件和 AI 事件，调用方不需要逐个消息再次查询。

部署时先执行迁移脚本，再发布应用。首版没有增加定时扫描任务，避免改变现有调度行为。后续根据 `droppedEvents`、`writeFailures` 和业务表状态差异决定是否补充 XXL-JOB 对账扫描。
