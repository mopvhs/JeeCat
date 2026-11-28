package com.jeesite.modules.cat.service.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * WCR 单次发送客户端；ACCEPTED 仅代表受理，不代表送达成功。
 */
@Component
public class WcrMessageClient {
    private final DispatchProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile OkHttpClient sharedClient;

    private synchronized OkHttpClient client(DispatchProperties.Wcr cfg) {
        if (sharedClient == null) {
            sharedClient = new OkHttpClient.Builder()
                    .connectTimeout(cfg.getConnectTimeout(), TimeUnit.MILLISECONDS)
                    .readTimeout(cfg.getReadTimeout(), TimeUnit.MILLISECONDS)
                    .writeTimeout(cfg.getReadTimeout(), TimeUnit.MILLISECONDS)
                    .callTimeout(60, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build();
        }
        return sharedClient;
    }

    /**
     * 注入发单配置。
     */
    public WcrMessageClient(DispatchProperties properties) {
        this.properties = properties;
    }

    /** 创建前仅校验本地地址、租户及超时；WCR 无需 Token，不发送 Authorization。 */
    public void validateConfiguration() {
        DispatchProperties.Wcr cfg = properties.getWcr();
        if (cfg == null || blank(cfg.getTenantId()) || blank(cfg.getBaseUrl())
                || blank(cfg.getSendPath()) || cfg.getConnectTimeout() <= 0 || cfg.getReadTimeout() <= 0
                || cfg.getConnectTimeout() > 60000 || cfg.getReadTimeout() > 60000) {
            throw new IllegalArgumentException("Incomplete WCR configuration");
        }
        try {
            HttpUrl base = HttpUrl.parse(cfg.getBaseUrl());
            if (base == null || !base.username().isEmpty() || !base.password().isEmpty()
                    || base.query() != null || base.fragment() != null) {
                throw new IllegalArgumentException();
            }
            new Request.Builder()
                    .url(cfg.getBaseUrl().replaceAll("/+$", "") + "/" + cfg.getSendPath().replaceAll("^/+", ""))
                    .header("tenant-id", cfg.getTenantId()).build();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid WCR URL or authentication header configuration");
        }
    }

    /**
     * 单次提交消息并返回分类结果，不自动重试。
     */
    public SendResult send(String wecomId, String convId, String type, String content, String extId) {
        if (!properties.isEnabled()) {
            return result("FAILED", null, "DISABLED", "Dispatch disabled", "");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        DispatchProperties.Wcr cfg = properties.getWcr();
        Request request;
        OkHttpClient client;
        try {
            // 配置 ID 保持字符串，仅在构建请求时转为 Long，避免浮点精度损失。
            body.put("wecomId", Long.valueOf(wecomId));
            body.put("convId", Long.valueOf(convId));
            int contentType;
            if ("TEXT".equalsIgnoreCase(type) || "1".equals(type)) {
                contentType = 1;
            } else if ("IMAGE".equalsIgnoreCase(type) || "2".equals(type)) {
                contentType = 2;
            } else {
                return result("FAILED", null, "INVALID_TYPE", "Only TEXT/IMAGE supported", "");
            }
            if (content == null || content.trim().isEmpty()) {
                return result("FAILED", null, "INVALID_CONTENT", "Content required", "");
            }
            body.put("contentType", contentType);
            body.put("content", content);
            body.put("extId", extId);
            if (cfg == null || blank(cfg.getTenantId()) || blank(cfg.getBaseUrl())
                    || blank(cfg.getSendPath()) || cfg.getConnectTimeout() <= 0 || cfg.getReadTimeout() <= 0
                    || cfg.getConnectTimeout() > 60000 || cfg.getReadTimeout() > 60000) {
                return result("ACCOUNT_ERROR", null, "CONFIG", "Incomplete WCR configuration", "");
            }
            String url = cfg.getBaseUrl().replaceAll("/+$", "") + "/" + cfg.getSendPath().replaceAll("^/+", "");
            request = new Request.Builder().url(url)
                    .header("tenant-id", cfg.getTenantId())
                    .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), mapper.writeValueAsString(body))).build();
            client = client(cfg);
        } catch (NumberFormatException e) {
            return result("FAILED", null, "INVALID_ID", "IDs must be signed Long integers", "");
        } catch (Exception e) {
            return result("ACCOUNT_ERROR", null, "CONFIG", "Invalid WCR configuration", "");
        }
        try (Response response = client.newCall(request).execute()) {
            int http = response.code();
            // 不返回服务端原文，避免泄露凭据、消息内容或个人信息。
            // 按鉴权失败、明确拒绝和结果不确定分类，不盲目重试。
            String summary = "HTTP " + http + "; response fields redacted";
            if (http == 401 || http == 403) {
                return result("ACCOUNT_ERROR", null, String.valueOf(http), "Authentication rejected", summary);
            }
            if (http >= 500) {
                return result("UNKNOWN", null, String.valueOf(http), "Server outcome uncertain", summary);
            }
            if (http == 400 || http == 422) {
                return result("FAILED", null, String.valueOf(http), "Request rejected", summary);
            }
            if (http < 200 || http >= 300) {
                return result("UNKNOWN", null, String.valueOf(http), "HTTP outcome uncertain", summary);
            }
            String raw = response.peekBody(65537).string();
            if (raw.length() > 65536) {
                return result("UNKNOWN", null, "OVERSIZE", "Response too large", summary);
            }
            JsonNode root = mapper.readTree(raw);
            String code = root.path("code").asText("");
            String msg = root.path("msg").asText("");
            JsonNode task = root.path("data").path("taskId");
            if ("0".equals(code) && task.asText().matches("[0-9]+") && new java.math.BigInteger(task.asText()).signum() > 0) {
                return result("ACCEPTED", task.asText(), "0", "Accepted; delivery unconfirmed", summary);
            }
            if ("401".equals(code) || "403".equals(code) || "未找到企微".equals(msg) || "企微不在线".equals(msg)) {
                return result("ACCOUNT_ERROR", null, safeCode(code), "Authentication or account unavailable", summary);
            }
            if ("400".equals(code) || "参数错误".equals(msg)) {
                return result("FAILED", null, safeCode(code), "Invalid parameters", summary);
            }
            return result("UNKNOWN", null, safeCode(code), "Submission outcome uncertain", summary);
        } catch (Exception e) {
            return result("UNKNOWN", null, "IO_OR_RESPONSE", "Transport or response uncertain; do not retry blindly", "Response unavailable/redacted");
        }
    }

    private static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeCode(String s) {
        return s.matches("-?[0-9]{1,16}") ? s : "UNRECOGNIZED";
    }

    private static SendResult result(String outcome, String taskId, String code, String message, String summary) {
        return new SendResult(outcome, taskId, code, message, summary);
    }

    /**
     * 单次提交结果；任务 ID 使用字符串保留完整精度。
     */
    public static final class SendResult {
        private final String outcome;
        private final String taskId;
        private final String code;
        private final String message;
        private final String responseSummary;

        /**
         * 保存脱敏后的提交结果。
         */
        public SendResult(String outcome, String taskId, String code, String message, String responseSummary) {
            this.outcome = outcome;
            this.taskId = taskId;
            this.code = code;
            this.message = message;
            this.responseSummary = responseSummary;
        }

        /**
         * 获取结果分类。
         */
        public String getOutcome() {
            return outcome;
        }

        /**
         * 获取受理任务 ID。
         */
        public String getTaskId() {
            return taskId;
        }

        /**
         * 获取安全错误码。
         */
        public String getCode() {
            return code;
        }

        /**
         * 获取结果说明。
         */
        public String getMessage() {
            return message;
        }

        /**
         * 获取脱敏响应摘要。
         */
        public String getResponseSummary() {
            return responseSummary;
        }
    }
}
