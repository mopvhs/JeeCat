package com.jeesite.modules.cat.service.cg.third;

import com.alibaba.fastjson.JSONObject;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.utils.JsonUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.service.FlameHttpService;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.RequestBuilder;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Component
public class WechatRobotAdapter {

    private static final String DISPATCH_TOKEN = "33DD94BBF49356583E460D1FA2907EDB";

    @Value(value = "${jubo.domain}")
    private String domain;

    /** 使用表单提交来源群和新发单人，由 dispatch 原子追加并清理规则缓存。 */
    public Result<Boolean> updateAutoRelation(String convId, String fromId) {
        if (StringUtils.isBlank(convId) || StringUtils.isBlank(fromId)) {
            return Result.ERROR(400, "来源群和发单人不能为空");
        }
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(10_000)
                .setSocketTimeout(10_000)
                .setConnectionRequestTimeout(10_000)
                .build();
        try (CloseableHttpClient client = HttpClients.custom().disableAutomaticRetries().build()) {
            RequestBuilder request = RequestBuilder.post(domain + "/api/rule/updateAutoRelation")
                    .setConfig(config)
                    .setCharset(StandardCharsets.UTF_8)
                    .addHeader("token", DISPATCH_TOKEN)
                    .addParameter("convId", convId.trim())
                    .addParameter("fromId", fromId.trim());
            try (CloseableHttpResponse response = client.execute(request.build())) {
                int status = response.getStatusLine().getStatusCode();
                if (status < 200 || status >= 300 || response.getEntity() == null) {
                    return Result.ERROR(502, "规则服务响应异常，请重试");
                }
                String body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                if (StringUtils.isBlank(body)) {
                    return Result.ERROR(502, "规则服务响应为空，请检查服务鉴权");
                }
                JSONObject result = JSONObject.parseObject(body);
                if (result == null || result.getInteger("code") == null) {
                    return Result.ERROR(502, "规则服务响应格式异常");
                }
                if (result.getInteger("code") != 0) {
                    String message = result.getString("msg");
                    return Result.ERROR(502, StringUtils.isBlank(message) ? "更新规则失败，请重试" : message);
                }
                return Result.OK(true);
            }
        } catch (Exception e) {
            log.warn("更新自动关联规则失败 convId={}, error={}", convId, e.getClass().getSimpleName());
            return Result.ERROR(502, "更新规则失败，请稍后重试");
        }
    }

    public JSONObject getMessageDetail(String wechatId, String msgSvrId) {
        if (StringUtils.isBlank(wechatId) || StringUtils.isBlank(msgSvrId)) {
            return null;
        }

        String url = domain + "/api/app/message/detail/get";

        Map<String, Object> data = new HashMap<>();
        data.put("wechatId", wechatId);
        data.put("msgSvrId", msgSvrId);

        Map<String, String> headers = new HashMap<>();
        headers.put("token", DISPATCH_TOKEN);
        try {

            String response = FlameHttpService.doPostWithHeaders(url, JsonUtils.toJSONString(data), headers);
            log.info("robot msg request {}, response {}", JsonUtils.toJSONString(data), response);
            if (StringUtils.isBlank(response)) {
                return null;
            }
            JSONObject jsonObject = JSONObject.parseObject(response);
            if (jsonObject == null || jsonObject.getInteger("code") == null) {
                return null;
            }
            Integer code = jsonObject.getInteger("code");
            Object detail = jsonObject.get("data");
            if (code != 0 || detail == null) {
                return null;
            }

            return jsonObject.getJSONObject("data");
        } catch (Exception e) {
            log.error("robot msg exception request {}", JsonUtils.toJSONString(data), e);
        }
        return null;
    }

    /**
     * 获取图片原图（大图）指令提交
     * @param wechatId 机器人微信 ID
     * @param convId 会话或群 ID
     * @param msgId 消息详情返回的设备消息 ID
     * @param msgSvrId 微信服务端消息 ID
     * @param md5 图片 MD5
     */
    public void getImageDetail(String wechatId, String convId, String msgId, String msgSvrId, String md5) {
        if (StringUtils.isBlank(wechatId) || StringUtils.isBlank(convId)
                || StringUtils.isBlank(msgId) || StringUtils.isBlank(msgSvrId)) {
            return;
        }

        String url = domain + "/api/app/image/detail";

        Map<String, Object> data = new HashMap<>();
        data.put("wechatId", wechatId);
        data.put("msgId", msgId);
        data.put("msgSrvId", msgSvrId);
        data.put("friendId", convId);
        data.put("md5", md5);
        Map<String, String> headers = new HashMap<>();
        headers.put("token", DISPATCH_TOKEN);
        try {
            String response = FlameHttpService.doPostWithHeaders(url, JsonUtils.toJSONString(data), headers);
            log.info("getImageDetail msg request {}, response {}", JsonUtils.toJSONString(data), response);
        } catch (Exception e) {
            log.error("getImageDetail msg exception request {}", JsonUtils.toJSONString(data), e);
        }
    }
}
