# 批量发单后台部署与验收

## 部署

1. 在测试环境备份后，由运维手工执行 [数据库迁移](../modules/cat/dispatch-migration.sql)，然后部署包含服务、客户端、控制器与页面的完整应用。脚本不是自动迁移，不能重复执行。需要 MySQL 5.7+ / InnoDB，除五张业务表外有一张账号串行锁表。不要在真实业务库运行测试。
2. 菜单地址为 `${adminPath}/cat/dispatch`（浏览器中实际管理前缀一般是 `/a`，以环境为准）。授予查看角色 `cat:dispatch:view`，操作角色另授予 `cat:dispatch:edit`。API 同样检查 Shiro 权限，不能仅隐藏按钮。
3. actor 固定取 `UserUtils.getUser().getUserCode()`，不接受客户端 actorId。核心服务按 actor 隔离任务。
4. 开关和 WCR 参数写在 [DispatchProperties](../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchProperties.java)，修改后重新编译部署。账号列表由 [DispatchAccountConfig](../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchAccountConfig.java) 从 `maoche_rule` 固定 key `dispatch_accounts` 读取，接收群使用 `dispatch_recipients_<wecomId>`，数据库配置修改无需重启。部署前先维护账号记录，格式见[账号与接收群配置](dispatch-recipients-config.md)。不使用 YAML；真实凭据不要暴露到页面、日志或公共仓库。
5. 初次部署保持 `dispatch.enabled=false`。配置接口只返回账号 key/name 和启用接收人的 key/name/type，不返回 wecomId、convId、token 或整个 Properties 对象。
6. 控制器提供会话级 CSRF 防护：config 返回安全随机生成的 csrfToken，并设置 Cache-Control: no-store；页面对 POST/PUT 添加 X-Dispatch-CSRF 请求头。创建、更新、所有状态动作在调用 service 前校验会话令牌，缺失或错误返回 HTTP 403。令牌随登录会话失效；会话过期后重新登录并刷新页面。部署须保持同源，禁止为此 API 配置宽泛的凭据式跨域访问；既有全局 CSRF 防护仍应保留。注意 csrfToken 是防伪随机值，不是 WCR 凭证。

## 旧数据库升级：删除间隔配置列

任务表不再保存 `message_min`、`message_max`、`recipient_min`、`recipient_max`，发送节奏统一由 Java 常量定义（消息 1～3 秒、接收人 5～10 秒）。

- 新建库：使用当前[建表脚本](../modules/cat/dispatch-migration.sql)，无需额外删除列。
- 已有旧库：备份并确认四列存在后，手工执行[删除间隔列脚本](../modules/cat/dispatch-drop-interval-columns.sql)，不可重复执行。
- 升级窗口内停用调度、暂停全部发单写入并等待在途请求结束。必须完成新版代码部署和删列两步后再恢复流量；旧结构的非空列与新代码不兼容，旧代码也不能运行在删列后的结构上。
- 删除只针对四个配置列；保留账号锁、`next_at` 和 `switch_next_at`，不清理未决请求或已有冷却时间。脚本未自动执行。

## 调度接入

请按[账号与接收群配置](dispatch-recipients-config.md)维护数据库中的账号及接收群，在 [DispatchProperties](../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchProperties.java) 中维护 WCR 值，参考 [WCR 合同](dispatch-wcr.md) 核对 API 前缀、鉴权与租户。文中的 dispatch.enabled 指该配置对象的 enabled 字段，不是 YAML 配置键。

XXL-job handler 名为 `maocheDispatchTick`。在目标应用的现有执行器中注册该 handler，建议每秒触发一次（单机串行阻塞策略），实际频率受 HTTP 耗时和调度器精度约束。随机间隔是“最早允许发送时间”，不是准点发送保证；没有后台线程自动启动发送。保持任务停用，先通过 mock 验收，再授权开启 dispatch.enabled 并启用调度。不开调度时任务可以管理但不会执行。

UNKNOWN 或进程中断遗留请求会隔离整个发送账号，单纯取消任务不会清除隔离。先停调度并确认旧请求已结束，按流水中的 extId/token/远端 taskId 核对是否受理；在没有明确结论前不得清理账号锁或复制重发。第一版不提供危险的 UI 强制解锁/重试按钮。最终送达回执不在本版范围内。

## HTTP 合同

统一业务响应 `{success: boolean, data: any, message: string}`；框架权限/会话失败可能返回 HTTP 401/403 或登录页，页面对非 JSON 和网络错误统一提示，不自动重发写请求。

基础路径 `${adminPath}/api/dispatch/tasks`：

- GET 空路径：`page=1&pageSize=20`，最大100；返回 data.items/page/pageSize，末页依据返回条数判断。
- GET `/config`：读取数据库配置，按字段白名单返回账号及其启用接收群。
- GET `/{id}`：任务字段、进度字段及完整消息（最多100）/接收人（最多500）快照。
- GET `/{id}/deliveries`、`/{id}/attempts`：独立分页。
- POST 空路径：创建草稿；PUT `/{id}`：更新草稿。
- POST `/{id}/start|pause|resume|cancel|copy`：操作，服务端状态校验。

草稿字段：name、accountKey、recipientKeys、messages（按数组顺序，type=TEXT/IMAGE、content）。所有任务统一使用服务端 Java 默认规则：同一接收人的消息随机间隔 1～3 秒，切换接收人随机间隔 5～10 秒。无需设置，页面和 API 均不能自定义间隔，草稿请求不包含间隔字段。

## 使用和安全语义

先选择账号与该账号启用接收人，再按顺序添加消息。可上移、下移、删除和预览。IMAGE 第一版只输入稳定、公开可访问 HTTP(S) URL，不提供上传。预览只展示 URL 与文本，不主动加载第三方图片，避免泄露操作者地址。所有用户内容使用 jQuery text/val 或 text node，不作为 HTML 插入。

草稿保存不触发发送；启动和继续会安排真实发送，需二次确认。ACCEPTED / 已提交只表示远端网关接单，不代表最终送达。UNKNOWN 表示结果不确定，核心隔离账号并暂停，不可直接重试，必须人工核对远端流水后按运维流程处理。复制创建独立草稿，不等于重发失败项。暂停/取消不能撤回已发出的请求。

## 数据访问与数据库回归测试

[DispatchService](../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchService.java) 通过 [DispatchDao](../modules/cat/src/main/java/com/jeesite/modules/cat/dao/DispatchDao.java)（`@MyBatisDao`、`CrudDao<DispatchTaskDO>`）调用 [生产 Mapper XML](../modules/cat/src/main/resources/mappings/modules/cat/DispatchDao.xml)。Service 不继承 CrudService，避免继承的类级事务将整个 tick（包括远程调用）包在长事务内；占用、结果落库仍使用显式短事务，网络发送在其间执行。

[数据库回归测试](../modules/cat/src/test/java/com/jeesite/modules/cat/service/dispatch/DispatchDatabaseTest.java) 使用 SqlSessionFactoryBean / SqlSessionTemplate 加载上述生产 XML，在 H2 MySQL 模式运行真实 SQL，不以 fake DAO 替代。测试与 Spring DataSourceTransactionManager 共享 DataSource，并断言任务及投递插入随外层事务回滚；JdbcTemplate 仅用于建表、夹具和数据库断言。工厂同步项目的驼峰映射、null Map 字段及 JDBC null 类型设置，刻意不启动无关应用拦截器。仅远程 WCR 客户端为 fake，不发送网络请求。

[测试脚本](../modules/cat/src/test/dispatch-core-test.sh) 直接编译 Service、DAO、实体及测试源码，从源码目录读取 XML，避免 target 中旧 mapper/class 造成假通过。H2 不替代上线前真实 MySQL 锁与并发验收。

## 本次实现验证

- Java 17：`mvn -o -pl modules/cat -am -DskipTests compile` 最终通过。
- 内存 H2 / MySQL 模式核心测试：`JAVA_HOME=$(/usr/libexec/java_home -v 17) bash modules/cat/src/test/dispatch-core-test.sh` 通过。本轮使用生产 MyBatis XML 实际复跑通过；覆盖串行顺序、双级间隔、明确失败继续、账号隔离、暂停/恢复/取消、UNKNOWN 不盲重放、跨任务冷却、用户隔离和配置重复校验，并验证四表写入参与 Spring 事务回滚，以及认领/分页消息和发送记录 TEXT/MEDIUMTEXT 字段映射为 String。脚本依赖已生成编译 classpath 和本地 H2 缓存，详见脚本说明。
- 本地 WCR Mock 8 个用例通过；仅访问 127.0.0.1，未真实发送。页面 JavaScript 语法检查通过。
- 未启动完整应用或浏览器验收，未执行真实 MySQL 多实例并发验证，未执行部署迁移；这些仍须在测试环境完成。既有 Maven 配置警告和多 SLF4J binding 警告未在本次范围修改。

## 上线验收（不得真实发送）

保持 enabled=false，使用测试库和 mock WCR：检查无权限403、查看角色不能写、跨用户ID访问被拒；保存草稿、修改、顺序调整、固定节奏说明及请求不含间隔字段、复制、分页与详情快照；输入 `<img onerror=...>` 和脚本标签确认仅文本显示；浏览器网络确认配置不包含凭证；异常/断网不能显示成功；状态机和 UNKNOWN 使用 mock 核心测试验证。正式启用需另行业务授权，不属于本实现验证。
