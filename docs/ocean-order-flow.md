# 公海车单从群消息到企微发单

公海消息来自微信群和企微群，两种来源群的消息都由微信机器人采集，上报后进入同一套公海流程。

一张公海车单可以由同一个人连续发出的图片和多条文本组成。采集后，系统分别回答两个问题：**每条文本能解析出什么商品和推广内容？哪些消息应该放进同一张车单？** 到提交 AI 时，系统才用每条原始消息的 ID 把两路结果对上。AI 回调放行后，发单服务按发送账号建任务，再把图文逐条提交给目标群。

## 1. 全链路

```mermaid
flowchart TD
    WG["微信群"] --> W["微信机器人采集并上报群消息"]
    QG["企微群"] --> W
    W --> F["采集规则过滤、保存消息、执行猫车事件"]
    F --> R["写猫车原始消息，取得 robotMsgId"]
    R -->|识别出平台的文本| P["淘宝或京东解析、转链、写公海记录"]
    R -->|命中自动关联规则| G["按群和发送人切单，写 relationId"]
    P --> J["按组读取原始图文，按 robotMsgId 匹配解析结果"]
    G --> J
    J -->|文本及图片检查通过| A["向外部 AI 队列提交有序图文"]
    A --> C["接收 AI 文案并检查整组"]
    C -->|有文本被拒| X["整组停止"]
    C -->|通过| D["为有启用群的企微账号建发单任务"]
    D --> S["调度器逐群、逐条调用 WCR，记录受理结果"]
```

外部 AI 的模型、提示词和内部处理规则也需要在 AI 服务侧核对。本文中的时间和批量上限来自源码，线上任务的调度周期取决于部署配置。

## 2. 微信机器人如何采集两类群的消息

| 节点 | 判断与动作 | 下一步能拿到什么 |
| --- | --- | --- |
| 微信机器人上报 | 机器人接收微信群或企微群中的消息，调用 `/tbl/wx/message/upload`。服务按接收账号取采集规则，执行内容过滤；没有规则或命中过滤条件即返回。通过后保存 `tbl_wx_message`，按规则处理原图，并调用配置的后置事件。 | 微信消息记录。配置为猫车事件时才继续写猫车库。 |
| 猫车入库 | 事件从群消息中拆出发送人和内容，通过猫车数据源写 `maoche_robot_crawler_message`。保存来源群 `fromgid`、发送人 `fromid`、接收账号 `toid`、类型、时间，以及设备和微信服务端的消息标识。 | 原始表主键 `id`，下文称 `robotMsgId`。每张图、每条文本各占一行。 |
| 文本分流 | 采集事件将文本交给 `detect_platform.html` 识别平台，保存返回的 `affType`。返回值非空时置 `processed=1`，入库成功后用 `robotMsgId` 调猫车同步解析接口。猫车当前实现了 `tb` 和 `jd` 两个处理分支。 | 文本进入公海解析。图片留在原始表，后续由组内消息引用。 |
| 关联准入 | 默认原始状态为 `NORMAL`。收到的消息（`issend=false`）须命中群规则、内容类型，并匹配指定发送人或发送人列表，才置 `SPECIAL`。 | 同一条文本可同时进入公海解析和自动关联。只通过文本解析的消息也可以出现在公海里。 |

源码入口见 [微信上报][upload]、[采集过滤和事件分派][wx-biz]、[猫车入库事件][capture]、[自动关联规则][rule]。

## 3. 文本如何解析成公海记录

1. **找到原文。** `/api/ocean/msg/sync/analysis` 接收 `robotMsgId`，先查采集原始表。找不到原消息就返回参数错误。入口调用的 `fixAffType` 当前原样返回传入的平台值，实际平台识别发生在采集侧。
2. **建立同步记录。** 用处理后的文本算指纹，计算时排除命中淘宝口令或京东链接的行。先按 `robot_msg_id` 查已有同步记录，有则复用；新记录通常从 `INIT` 开始。近 3 天已有相同原文指纹时，新记录标为 `SIMILAR`。包含“凑单参考”，或符合入口特定淘宝券条件的文本，可跳过这次指纹查重。
3. **按平台加工。** 接口先写公海消息索引，再异步处理非 `SIMILAR` 记录。淘宝走中间页处理、逐行匹配口令、查询联盟转换结果，并把返回的推广口令写回文案。京东提取与转换短链、收集商品或优惠信息，再生成转换文案；若只解析出淘宝商品，会转交淘宝保存逻辑。
4. **保存解析结果。** 同步表 `maoche_robot_crawler_message_sync` 保存文案、平台、资源 ID、状态等。解析出的商品明细写 `maoche_robot_crawler_message_product`，可用原始消息 ID 和同步记录 ID 追溯。平台处理还可按商品组合再次查重。成功可用为 `NORMAL`，相似为 `SIMILAR`，最终解析失败为 `FAIL`；明确标为不可重试的上游失败直接进入失败分支。
5. **识别触发方式。** 除采集后的实时接口，代码还提供 `cgRobotMessageSyncXxlJob` 按位点扫描淘宝、京东原始消息，以及 `cgOceanAnalysisXxlJob` 分平台扫描 `INIT` 记录。排查时区分接口调用与定时扫描，具体启用情况看 XXL-JOB 配置。

源码见 [同步解析入口][sync]、[同步记录及原文查重][dedup]、[平台值处理][aff]、[公共解析及异常处理][base]、[淘宝处理][tb]、[京东处理][jd]、[定时同步与解析][scan]。

## 4. 多条图文如何归为同一单

`oceanRelationXxlJob` 每轮从原始表按消息时间升序取最多 **100 条** `SPECIAL`。先按具体的来源群 ID（`fromgid`）分组，再按发送人（`fromid`）分组。即使是同一个人，在两个不同群发出的消息也会分别切单。比较的是相邻两条消息的时间，商品 ID、平台和文案相似度不参与切单。

```mermaid
flowchart TD
    A["同群、同发送人的一批候选消息"] --> B["首条消息开组，记下其原始 ID"]
    B --> C{"还有下一条？"}
    C -->|有| D{"下一条是图片，或距上一条超过 60 秒？"}
    D -->|是| E["写入上一组，以当前消息开新组"]
    D -->|否| F["当前消息追加到组尾"]
    E --> C
    F --> C
    C -->|无| G{"当前时间距末条已满 120 秒？"}
    G -->|是| H["写入末组"]
    G -->|否| I["保留 SPECIAL，后续扫描再判断"]
```

写入一组时，组内每条原始记录都得到相同的 `relation_id`（本组首条原始记录 ID），状态变为 `FINISHED`。恰好间隔 60 秒的文本仍可接在上一条后面。发生新图片或超时切组时，上一组立即收口；只有这一批的末组需要检查 120 秒。源码见 [关联任务][relation]、[取数与回写 SQL][raw-sql]。

**例子。** 同一群、同一发送人，假设下列五条都命中关联规则，且同轮被扫描到。

| 消息时间 | 原始 ID | 内容 | 切单结果 |
| --- | --- | --- | --- |
| 10:00:00 | 101 | 商品 A 图片 | 开始第 1 组 |
| 10:00:20 | 102 | 商品 A 的淘宝口令和券后价 | 接入第 1 组 |
| 10:01:20 | 103 | 同商品的另一条可解析文案 | 相隔恰好 60 秒，仍在第 1 组 |
| 10:01:30 | 104 | 商品 B 图片 | 第 1 组收口，101、102、103 的 `relation_id=101`；104 开新组 |
| 10:01:50 | 105 | 商品 B 的京东链接 | 接入第 2 组。若此后无消息，10:03:50 起扫描时可收口，`relation_id=104` |

第 1 组送 AI 时，系统用 102 和 103 分别取各自的转换文案，用 101 找图片。若 103 没有对应的公海解析记录，即使 102 已成功，第 1 组也会先进入等待或重新加工分支。

## 5. 组装 AI 输入与处理回调

`aiOceanXxlJob` 按时间倒序取最多 **200 条** `FINISHED` 原始记录，再在本批结果中按 `relationId` 分组。每组内部按时间升序排列，批量按原始 ID 查同步记录。这里的 200 是消息条数；实现按本批数据组装，没有按 `relationId` 回查全部成员。每轮最多处理 10 个返回提交成功的组。

| 按组检查的情况 | 执行动作或写回原始表的状态 |
| --- | --- |
| 无任何同步记录，组内只有一张图 | `FAILED_TEXT_MISSED`。 |
| 无任何同步记录，其他组合 | 按本组消息 ID 计数，先留待后续扫描。读取到计数大于 10 且仍为空时，置 `FAILED_SYNC_MISSED`。 |
| 已有部分同步记录，但某条非图片消息缺记录或文案为空 | 按缺失的原始 ID 计数，先等待；读到计数大于 10 时，将本组置 `RETRY`。 |
| 文本的同步记录已有文案 | 从同步记录的 `wxTime` 算起，超过 30 分钟置 `AI_FAILED_TIMEOUT`。时效通过后，`SIMILAR` 置 `FAILED_SIMILAR`；其余非 `NORMAL` 状态置 `FAILED_ANALYSIS`。循环遇到拦截条件即结束本次组装。 |
| 图片详情已有原图地址 | 用详情的 `ext` 填充图片内容。缺原图时优先用采集保存的设备消息 ID，再尝试从详情取 ID。取不到 ID 就先等；能取到时请求一次大图，本轮暂缓。后续仍无原图且已请求过时，会跳过这张图继续处理。 |
| 通过以上检查 | 去掉文本的公海固定头尾，以 UUID 生成 AI `taskId`。每个 `contents[]` 元素携带原始 `msgId`、毫秒时间 `time`、`contentType`（1 文本、2 图片）及 `content`。POST 到 `/maoche/enqueue_task.html` 后写 `OCEAN`；这段调用没有校验 AI 返回的业务受理结果。 |

```mermaid
sequenceDiagram
    participant J as AI 定时任务
    participant A as 外部 AI 服务
    participant C as 猫车回调接口
    participant D as 发单服务
    J->>A: 提交 taskId 和有序图文 contents
    Note over J: POST 调用返回后写 OCEAN
    A->>C: 回调 contents，文本带 aiContent
    C-->>A: 非空回调提交异步处理后返回 OK
    alt 任一非图片项文案为空或含静默词
        C->>C: 文本记录写 AI_ANALYSIS_FAIL，整组停止
    else 全组通过
        C->>D: 按回调顺序提交图片和整理后的文案
        alt 创建并登记发单任务成功
            D-->>C: 返回本地发单任务 ID
            C->>C: 文本记录写 AI_FINISHED
        else 建任务或调度登记失败
            D-->>C: 返回错误
            C->>C: 记录失败，不写 AI_FINISHED
        end
    end
```

回调路径为 `/api/ocean/ai/callback`（猫车接口另有部署的 `adminPath` 前缀）。回调先校验 `contents` 非空，后台逐条检查非图片项的 `aiContent`。出现“保持静默”或“审核未通过”就拦住整组。通过时，图片取回调的 `content`，文本取 `aiContent`，移除原有固定尾注并统一补一次。**回调只把文本的原始 ID 加入成功或静默状态的回写列表**，所以同组图片和文本可以显示不同状态。回调入口、静默拦截、发单入队失败和最终完成都会写入公海流程监控；入口事件保存完整回调原文，诊断页可展开查看每条 `aiContent`。源码见 [AI 组装与提交][ai]、[请求体][ai-info]、[消息字段][ai-message]、[回调与发单入口][sync]。

## 6. 一组图文如何发到多个群

```mermaid
flowchart TD
    A["AI 回调交来一组有序图文"] --> B["读取发送账号及各账号已启用的群"]
    B --> C["每个有目标群的账号建一个任务，保存群与消息快照"]
    C --> D["为每个群的每条消息生成一条待投递记录"]
    D --> E["按账号认领一条，记录发送尝试并请求 WCR"]
    E --> F{"网关结果"}
    F -->|ACCEPTED| G["保存网关任务 ID，投递记为已受理"]
    F -->|FAILED| H["该条记失败"]
    F -->|ACCOUNT_ERROR| I["该条记失败，暂停本任务"]
    F -->|UNKNOWN| K["暂停任务并保留账号认领，等待核对"]
    G --> N["有下一条则按间隔继续，否则结束任务"]
    H --> N
```

1. **确定目标。** 发单服务校验类型和内容，按配置取账号，只选各账号已启用的 `GROUP`。没有启用群的账号跳过；当所有账号均无目标或发单开关关闭时，本次建任务失败。目标群来自发送配置，来源群仅用于采集和切单。
2. **保存任务和投递明细。** 同一批账号的建任务与启动在事务内完成。每个账号把消息和接收群保存为快照，投递按群顺序、组内消息顺序展开。例如 1 个发送账号、2 个目标群、1 图 2 文会生成 **1 个本地任务、6 条投递**。
3. **调度发单。** 当前 AI 回调走 `DispatchTestScheduler.createAndScheduleBatch` 本地登记并推进。不同账号可并行，同账号通过数据库认领串行。按当前代码常量，同一群连续消息抽取 4–6 秒间隔，切换目标群抽取 7–8 秒间隔。取得发送机会后，调用 WCR 的 `/wcr/message/send`。
4. **记录结果。** 网关返回 HTTP 2xx、业务码 0 和正数 `data.taskId` 时记为 `ACCEPTED`。明确参数错误记 `FAILED`；账号不可用等记 `ACCOUNT_ERROR` 并暂停任务；超时、服务端 5xx 等不确定结果记 `UNKNOWN`，暂停并保留账号认领。要确认群内实际送达，应继续核对该次 WCR 任务的下游结果。

源码见 [按账号建单][send]、[批量任务调度][schedule]、[认领及结果写入][dispatch]、[投递展开与排序][dispatch-sql]、[发送间隔][interval]、[网关结果判定][gateway]。账号与群配置见[工程现有说明](dispatch-recipients-config.md)。

## 7. 按 ID 查一张单停在哪里

| 手中线索 | 去哪里看 | 能回答的问题 |
| --- | --- | --- |
| 单条原始消息 `robotMsgId` | `maoche_robot_crawler_message.id`，再按 `robot_msg_id` 查 `maoche_robot_crawler_message_sync` 和 `maoche_robot_crawler_message_product` | 原文、来源群、平台是什么？有转换后的文案和明细吗？原始表的 `NORMAL` 是默认采集状态，同步表的 `NORMAL` 才表示文本解析可用。 |
| `relationId` | 原始表按 `relation_id` 查同组成员，按时间列出类型及状态，再逐条核对文本的同步记录 | 图片和哪几段文字被分成了一单？哪条文本挡住了整组？`FINISHED` 表示切单已完成。 |
| AI 的 `taskId` 或原始消息 ID | 对照 AI 提交记录中的 `taskId`、`contents[].msgId` 与回调内容；再看文本记录的 `OCEAN`、`AI_ANALYSIS_FAIL` 或 `AI_FINISHED` | 提交了哪些图文？是否收到回调？回调是否放行并成功建单？ |
| 本地发单任务 ID | 从回调入队结果取本地任务 ID，查 `maoche_dispatch_task`、`maoche_dispatch_delivery`、`maoche_dispatch_attempt` | 给哪些群、哪条消息发起过请求？每次请求是已受理、失败还是结果未知？ |
| WCR 的 `data.taskId` | 从发送尝试中取下游任务 ID，继续查 WCR 或设备侧处理结果 | 哪一次网关提交被受理？最终是否到群，需要下游记录佐证。 |

AI 的 UUID 标识整组图文的一次 AI 请求，本地发单 ID 标识一个账号的一次群发任务，WCR 任务 ID 标识单条投递被网关受理。三者通过消息内容中的原始 ID、回调建单结果和发送尝试逐段对应。表结构见[发单建表脚本][schema]。

[sync]: ../web-api/src/main/java/com/jeesite/modules/cgcat/SyncOceanController.java
[aff]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/stage/cg/ocean/AbstraOceanStage.java
[dedup]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/MaocheRobotCrawlerMessageSyncService.java
[tb]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/stage/cg/ocean/v2/TbUpOceanStage.java
[jd]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/stage/cg/ocean/v2/JdUpOceanStage.java
[base]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/stage/cg/ocean/v2/AbstraUpOceanStage.java
[scan]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/cg/OceanSyncService.java
[relation]: ../modules/cat/src/main/java/com/jeesite/modules/cat/xxl/job/ocean/OceanRelationXxlJob.java
[raw-sql]: ../modules/cat/src/main/resources/mappings/modules/cat/MaocheRobotCrawlerMessageDao.xml
[ai]: ../modules/cat/src/main/java/com/jeesite/modules/cat/xxl/job/ocean/AIOceanXxlJob.java
[ai-info]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/cg/ocean/dto/AIMessageInfo.java
[ai-message]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/cg/ocean/dto/AIMessage.java
[send]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/message/QyWeiXinService.java
[schedule]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchTestScheduler.java
[dispatch]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchService.java
[dispatch-sql]: ../modules/cat/src/main/resources/mappings/modules/cat/DispatchDao.xml
[interval]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchProperties.java
[gateway]: ../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/WcrMessageClient.java
[schema]: ../modules/cat/dispatch-migration.sql
[upload]: ../../wechat-rpa-service/yudao-module-tbl/yudao-module-tbl-biz/src/main/java/cn/iocoder/yudao/module/tbl/controller/app/AppTblWxMessageUploadController.java
[wx-biz]: ../../wechat-rpa-service/yudao-module-tbl/yudao-module-tbl-biz/src/main/java/cn/iocoder/yudao/module/tbl/service/wx/biz/WxMsgBizService.java
[capture]: ../../wechat-rpa-service/yudao-module-tbl/yudao-module-tbl-biz/src/main/java/cn/iocoder/yudao/module/tbl/service/wx/biz/event/finish/CgCatMessageEvent.java
[rule]: ../../wechat-rpa-service/yudao-module-tbl/yudao-module-tbl-biz/src/main/java/cn/iocoder/yudao/module/tbl/service/wx/dto/WxMsgRule.java
