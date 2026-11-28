# 发单手动联调接口

实现入口：[TestController](../web-api/src/main/java/com/jeesite/modules/cgcat/TestController.java)。下述消息入口会真实发送，仅供受限环境、授权接收人联调。

## 配置与调度前置

- 先部署现有数据库迁移，在 `maoche_rule` 中维护固定 key `dispatch_accounts` 的账号列表及 `dispatch_recipients_<wecomId>` 的启用接收群和有效 ID，格式见[账号与接收群配置](dispatch-recipients-config.md)。开关及网关参数仍在 Java `DispatchProperties` 中维护，不新增 YAML。
- 必须明确启用 `DispatchProperties.enabled` 并提供有效 WCR `baseUrl`、`sendPath`、`tenantId`，连接与读取超时均需在 1～60000 毫秒范围内。WCR 不需要 Token：客户端不读取 `cfg.getToken()`，不发送 `Authorization`；旧 Token 配置字段仅保留兼容，不参与调用。测试入口固定 `X-Dispatch-CSRF` 仍需携带。本次不打开全局发送开关。
- 缺少开关或 WCR 本地配置无效时，在写入草稿前拒绝。校验不访问网关，不能证明租户权限正确、账号在线或网关可达；运行时权限异常仍按原发送链路暂停/隔离。
- **此消息入口不需要 XXL-JOB**。Spring 管理的本地调度组件固定 2 个执行线程，允许不同账号并行发送，最多承接 100 个任务（含等待及执行中），每任务最多一个待执行回调。业务群发会按账号拆成多个任务，整批容量不足或正在关闭时在创建前拒绝。只推进本次新建任务，不调用全局 tick；正式接口及已有 XXL 默认行为不变。
- 复用 sendTestStep、账号锁、next_at、switch_next_at 和 UNKNOWN 隔离。首次立即异步提交，后续依据数据库时间计算等待；锁忙至少退避 1 秒，不占请求线程等待。XXL 误开启时仍由数据库认领锁防重复，但 XXL 自身可能推进其他任务。同接收人间隔 4～6 秒，切换接收人 7～8 秒。
- `${adminPath}` 以部署为准，通常为 `/a`。只使用明确授权的测试接收人。

## 1. 异步创建并启动真实发送

POST `${adminPath}/api/test/dispatch/messages`

无需登录或 Cookie；固定请求头：

```text
Content-Type: application/json
X-Dispatch-CSRF: 8dbed03d-bca3-6e96-7927-6267dbaeb23b
```

```json
{
  "name": "授权异步发送联调",
  "accountKey": "default",
  "recipientKeys": ["10775461854643486"],
  "messages": [
    {"type": "TEXT", "content": "手动测试文字一，请忽略"},
    {"type": "TEXT", "content": "手动测试文字二，请忽略"}
  ]
}
```

替换为真实配置后才可手动提交。任务统一归属 `dispatch-test`。草稿、消息/接收人快照、投递记录和 RUNNING 状态在同一独立事务提交，启动失败全部回滚，不遗留半完成草稿；调度器等待事务提交后才登记执行，因此该任务提交独立于调用方的外层业务事务。请求线程不发送消息。手动接口仍只处理请求中指定的一个 accountKey；业务入口 `QyWeiXinService` 才会自动读取全部账号并批量建任务。

返回纯文本 `taskId=...; queued=true; 已立即安排应用内异步发送，非已发送或送达`。表示持久化和本地调度提交成功，不表示网关受理或送达。暂停、终态、UNKNOWN、关闭开关会停止推进；异常或提交失败会记录任务 ID 并尽力暂停，数据库不可用导致暂停失败时会额外报错，需人工核对。不要因失败响应盲目重提。

每次 POST 都创建新任务，无幂等键。响应丢失时不得盲目重提，应由授权运维根据 `dispatch-test` 归属核对持久化任务及投递记录。普通用户列表和详情仍按当前用户隔离，不能查询/操作这些任务；管理员在具备 `cat:dispatch:view/edit` 权限时可通过正式任务页查看和管理系统自动任务；不新增匿名查询入口。

**安全风险：固定公开令牌不是身份认证。** 必须通过网络白名单、网关限制和受控暴露保护此真实发送入口；不要暴露公网。它不依赖会话 CSRF，正式接口继续保留登录态及会话令牌检查。

## 2. 保留的单步发送接口

POST `${adminPath}/api/test/dispatch/tasks/{taskId}/send?confirm=true`

该入口仍需登录：先 GET `${adminPath}/api/dispatch/tasks/config` 获取 `data.csrfToken`，携带相同会话 Cookie 和 `X-Dispatch-CSRF`。仅操作当前登录用户的任务，不能操作 `dispatch-test` 任务。

无请求体，缺少 `confirm=true` 拒绝。DRAFT 首次启动，RUNNING 尝试一次；每次最多一条，遵守锁及间隔，不自动恢复 PAUSED 或重发 UNKNOWN。独立使用本入口做单步联调时，须先确认后台调度是否开启，避免误以为后续消息不会自动发送。

返回 taskId、status、total、accepted、failed、unknown、pending、sending、next_at。ACCEPTED 仅表示网关受理，不代表最终送达。UNKNOWN 必须人工核对，不可通过复制任务或清理锁绕过。

## 3. 正式企微任务列表

企微管理页使用正式任务接口，不使用上面的固定公开联调入口：

- `GET ${adminPath}/api/dispatch/tasks?page=1&pageSize=20` 返回 `data.items`、`data.page`、`data.pageSize` 和 `data.total`；普通用户只看自己的任务，管理员额外可见 `dispatch-test` 系统任务。
- `GET ${adminPath}/api/dispatch/tasks/config` 返回账号、启用接收群和会话 `csrfToken`，不返回 WCR 鉴权配置。
- 草稿使用 `POST /api/dispatch/tasks`、`PUT /api/dispatch/tasks/{id}`，状态操作使用 `POST /api/dispatch/tasks/{id}/{start|pause|resume|cancel|copy}`；写请求必须携带当前会话的 `X-Dispatch-CSRF`。
- 详情和投递流水分别使用 `GET /api/dispatch/tasks/{id}`、`GET /api/dispatch/tasks/{id}/{deliveries|attempts}`。列表进度仅表示网关提交/失败/不确定状态，不是企微最终送达回执。

## 验证范围

本次使用 Java 17 执行 `mvn -pl web-api -am -DskipTests compile`，七个模块 BUILD SUCCESS。未新增或修改测试，未调用业务接口、写业务数据库或实际发送。凭据在线有效性及真实发送未做运行验证。

## 生命周期与恢复限制

内存调度不持久化、不在启动时扫描历史 RUNNING。正常关闭停止接单并尽力暂停登记任务，不强制中断正在进行的网关调用，并最多等待执行线程结束 125 秒；等待超时或中断会报错，此后依赖资源销毁可能影响结果落库，必须人工核对。异常退出可能留下 RUNNING/SENDING。重新开启总开关或重启不会重新登记旧任务。固定 dispatch-test 归属不能通过普通登录用户的单步接口恢复。本版本不提供匿名恢复或本地重新挂载接口；授权运维须核对 taskId、投递与网关结果，未决 SENDING/UNKNOWN 不可自动重发或清锁。确需恢复只能由受控运维使用既有归属服务操作并安排既有调度（XXL 为可选且是全局扫描，不能当作仅恢复该任务的开关），或在确认无未决且核对已发送内容后取消旧任务，仅为剩余内容创建新任务。不要整单盲目复制。账号被其他任务未决认领时本地任务会低频等待，不擅自隔离或推进那个任务，需人工处理账号阻塞；本任务超时认领仍沿用原 claim 的五分钟 UNKNOWN 隔离规则。
