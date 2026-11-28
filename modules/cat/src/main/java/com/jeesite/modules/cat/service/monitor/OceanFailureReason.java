package com.jeesite.modules.cat.service.monitor;

import com.jeesite.common.lang.StringUtils;

/** 诊断短原因：保留可读错误，避免把请求凭据、长链接和响应正文带到页面。 */
public final class OceanFailureReason {

    private OceanFailureReason() {
    }

    public static String safe(String message) {
        if (StringUtils.isBlank(message)) {
            return null;
        }
        String safe = message.replaceAll("(?is)(?:<!doctype\\s+html|<html\\b).*", "[HTML 响应正文已省略]")
                .replaceAll("(?i)\\b(?:Bearer|Basic)\\s+[A-Za-z0-9._~+/-]+=*", "[鉴权信息已隐藏]")
                .replaceAll("(?i)https?://[^\\s<>\"，；]+", "[链接已省略]")
                .replaceAll("(?i)([\"']?(?:vekey|access_token|token|secret|password|authorization|api_key)[\"']?\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\r\\n,;，；}]+)", "$1[已隐藏]")
                .replaceAll("[\\r\\n\\t]+", " ").trim();
        return safe.length() > 500 ? safe.substring(0, 497) + "..." : safe;
    }

    /** 异常没有 message 时仍保留类型，避免页面只剩一个失败状态。 */
    public static String exception(Throwable error) {
        if (error instanceof java.net.SocketTimeoutException
                || error instanceof org.apache.http.conn.ConnectTimeoutException) {
            return "上游请求超时（" + error.getClass().getSimpleName() + "）";
        }
        if (error instanceof java.net.UnknownHostException) {
            return "上游域名解析失败（UnknownHostException）";
        }
        if (error instanceof java.net.ConnectException) {
            return "连接上游服务失败（ConnectException）";
        }
        if (error instanceof com.alibaba.fastjson.JSONException) {
            return "上游响应 JSON 格式或字段无效（JSONException）";
        }
        String message = safe(error.getMessage());
        return safe(error.getClass().getSimpleName() + (message == null ? "（未提供详细原因）" : "：" + message));
    }
}
