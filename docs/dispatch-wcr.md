# Dispatch → WCR 适配合同

## Java / 配置

[DispatchProperties](../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchProperties.java) 是普通 `@Component`，不使用 `@ConfigurationProperties`；开关及 WCR 参数直接在类中填写，修改后重新编译部署。账号列表由 [DispatchAccountConfig](../modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/DispatchAccountConfig.java) 从 `maoche_rule` 固定 key `dispatch_accounts` 读取，接收群按 `dispatch_recipients_<wecomId>` 读取；数据库配置变更无需重启，格式见[账号与接收群配置](dispatch-recipients-config.md)，不读取 YAML。
`enabled` 默认 false，disabled 返回 FAILED / DISABLED，不创建HTTP请求。
accounts 是 Account 列表，字段 key/name/wecomId(String)/recipients；Recipient 字段 key/name/type/convId(String)/enabled，默认禁用。ID配置必须加引号，禁止经 JS 浮点数中转。

wcr 配置字段：baseUrl（服务origin）、sendPath（默认 `/app-api/wcr/message/send`，部署核对）、token、tenantId、connectTimeout（毫秒，默认5000）、readTimeout（毫秒，默认15000）。这些值统一在 DispatchProperties 构造方法中填写，当前 baseUrl/token/tenantId 留空。不要打印配置对象或将真实 token 提交到公共仓库。

`send(String wecomId, String convId, String type, String content, String extId)` 返回嵌套 `WcrMessageClient.SendResult`，getters：outcome/taskId/code/message/responseSummary，均为String。type接受TEXT/IMAGE（大小写不敏感）和1/2。转换ID为Long后POST JSON，contentType=1文字/2图片，content为字符串，extId仅业务透传，不承诺下游幂等。图片content具体格式须按部署接口联调核对。

## 已核对的外部源码（只读）

在 `/Users/admin/Downloads/development/mtx/wcr-web-server/`：
- `ApiMessageController` POST `/wcr/message/send`，请求WecomMessageInfoVO，返回CommonResult。缺少ID返回业务code500、msg参数错误；成功任务位于data.taskId。
- `SecurityProperties` tokenHeader默认Authorization；`SecurityFrameworkUtils.obtainAuthorization`接受并剥离Bearer前缀。本适配器发送 `Authorization: Bearer <token>`。
- `WebFrameworkUtils.HEADER_TENANT_ID` 为 `tenant-id`，本适配器发送此header。
- `WecomUtils.check` 未找到企微返回业务code501/msg未找到企微；掉线检查目前被注释，不能假设服务端必然拒绝离线账户。

Controller本身不含app-api前缀，默认完整路径仍须部署核对。部署若覆盖鉴权header或经过网关，应先调整适配器再启用，不可猜测真实凭据测试。

## 结果语义

- HTTP2xx、CommonResult.code=0且data.taskId为正整数：ACCEPTED，仅排队受理，绝不表示送达。
- HTTP401/403、业务401/403、明确未找到企微/企微不在线：ACCOUNT_ERROR。
- 本地参数错误、HTTP400/422、明确参数错误：FAILED。
- 配置不完整/非法：ACCOUNT_ERROR，让调度器暂停而非消耗任务。
- 超时、网络异常、HTTP5xx（即使body有参数错误）、无taskId、非JSON、其他业务错误（包括指令提交失败）：UNKNOWN；不得盲目自动重试。

OkHttpClient惰性初始化并复用；connect/readTimeout仅允许1..60000ms，总callTimeout固定60秒，小于5分钟lease。超时配置变更需要重启以重新创建client。禁用OkHttp连接自动重试及重定向，避免重复提交和凭据跨域。响应仅返回固定安全摘要（HTTP状态+字段已脱敏），不回显任意原始msg、body、token、content或异常文本；读取响应上限64KiB。摘要固定短文本即为严格截断/全量脱敏策略。未知结果应人工核查下游任务，不依据extId自动重发。

## 已执行本地mock烟测

2026-11-07 使用JDK17、reactor导出的运行classpath，编译并运行 `WcrMessageClientMockTest.main`，输出 `WCR local mock: 8 cases passed`，退出码0。实际覆盖默认禁用零请求、ACCEPTED、HTTP503、HTTP401、业务参数错误、账号不存在、taskId=0、非法响应以及安全摘要；7次HTTP均仅访问127.0.0.1随机端口，没有真实发消息。

可复现命令（仓库根目录，classpath由Maven编译环境预先导出）：

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
python3 - <<'PY'
from pathlib import Path
import os, subprocess
cp = Path('modules/cat/target/dispatch-classpath.txt').read_text().strip()
out = 'modules/cat/target/wcr-mock-tests'
Path(out).mkdir(exist_ok=True)
subprocess.run([os.environ['JAVA_HOME']+'/bin/javac', '-proc:none', '-cp', cp,
    '-d', out, 'modules/cat/src/test/java/com/jeesite/modules/cat/service/dispatch/WcrMessageClientMockTest.java'], check=True)
subprocess.run([os.environ['JAVA_HOME']+'/bin/java', '-cp', out+':'+cp,
    'com.jeesite.modules.cat.service.dispatch.WcrMessageClientMockTest'], check=True)
PY
```

此前Maven test-compile在本子会话因.m2写权限受限失败；上述验证复用父会话已编译的生产类与classpath，不代表全量测试通过。

## 扩展本地mock验证方案（以下完整矩阵尚未全部自动覆盖）

使用JDK `com.sun.net.httpserver.HttpServer` 仅绑定127.0.0.1随机端口，wcr.baseUrl指向本地，token=test-only，tenantId=1。切勿使用部署URL或真实token。

断言：默认disabled时请求计数0；启用后header为Bearer test-only和tenant-id=1，body中的IDs为数字、contentType正确、extId原样；`{\"code\":0,\"data\":{\"taskId\":123}}` → ACCEPTED/123；taskId=0 → UNKNOWN；HTTP503 → UNKNOWN；HTTP401 → ACCOUNT_ERROR；业务501/msg未找到企微 → ACCOUNT_ERROR；业务500/msg参数错误（HTTP200）→ FAILED；无效JSON → UNKNOWN；延迟超过readTimeout → UNKNOWN且只收到一次请求；响应包含token/content时任何返回字段均不得包含这些值。
