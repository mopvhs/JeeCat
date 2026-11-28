package com.jeesite.modules.cat.service.dispatch;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** 仅使用本机模拟服务的独立冒烟测试，使用模块运行时依赖执行 main。 */
public class WcrMessageClientMockTest {
    public static void main(String[] args) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<String> body = new AtomicReference<>("{\"code\":0,\"data\":{\"taskId\":123}}");
        // 仅监听本机随机端口，模拟网关鉴权与响应。
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app-api/wcr/message/send", exchange -> {
            requests.incrementAndGet();
            if (!"Bearer test-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                    || !"1".equals(exchange.getRequestHeaders().getFirst("tenant-id"))) {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            DispatchProperties p = new DispatchProperties();
            p.getWcr().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            p.getWcr().setToken("test-only");
            p.getWcr().setTenantId("1");
            WcrMessageClient c = new WcrMessageClient(p);
            // 禁用时不发送请求；启用后逐项验证响应分类及不重试约束。
            check(c, "FAILED");
            if (requests.get() != 0) {
                throw new AssertionError("disabled HTTP");
            }
            p.setEnabled(true);
            check(c, "ACCEPTED");
            status.set(503);
            check(c, "UNKNOWN");
            status.set(401);
            check(c, "ACCOUNT_ERROR");
            status.set(200);
            body.set("{\"code\":500,\"msg\":\"参数错误\"}");
            check(c, "FAILED");
            body.set("{\"code\":501,\"msg\":\"未找到企微\"}");
            check(c, "ACCOUNT_ERROR");
            body.set("{\"code\":0,\"data\":{\"taskId\":0}}");
            check(c, "UNKNOWN");
            body.set("test-only secret-content");
            check(c, "UNKNOWN");
            if (requests.get() != 7) {
                throw new AssertionError("unexpected retry: " + requests);
            }
            System.out.println("WCR local mock: 8 cases passed");
        } finally {
            server.stop(0);
        }
    }

    private static void check(WcrMessageClient c, String expected) {
        WcrMessageClient.SendResult r = c.send("123", "456", "TEXT", "secret-content", "business-1");
        if (!expected.equals(r.getOutcome())) {
            throw new AssertionError(expected + " != " + r.getOutcome());
        }
        // 错误信息和响应摘要不得泄露令牌或消息内容。
        if ((r.getMessage() + r.getResponseSummary()).contains("test-only")
                || (r.getMessage() + r.getResponseSummary()).contains("secret-content")) {
            throw new AssertionError("sensitive response");
        }
    }
}
