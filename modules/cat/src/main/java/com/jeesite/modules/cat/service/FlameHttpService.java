package com.jeesite.modules.cat.service;

import cn.hutool.http.body.RequestBody;
import com.jeesite.common.collect.MapUtils;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.utils.JsonUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.common.MtxHttpClientUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpEntity;
import org.apache.http.NameValuePair;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.RequestBuilder;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.entity.mime.MultipartEntityBuilder;
import org.apache.http.entity.mime.content.FileBody;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicNameValuePair;
import org.apache.http.util.EntityUtils;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.io.File;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Slf4j
//@Component
public class FlameHttpService {

    private static final CloseableHttpClient HTTP_CLIENT = MtxHttpClientUtils.getHttpsClient();

    /** 上游 HTTP、网络或无效响应失败，业务方收到后应终止当前链接处理，不再重试。 */
    public static final int UPSTREAM_FAILURE_CODE = 20012;

    // 与旧客户端隔离，严格接口禁用传输层自动重试，不改变原有公共方法的行为。
    private static final CloseableHttpClient CHECKED_HTTP_CLIENT = MtxHttpClientUtils.getHttpsClient(false);
    private static final RequestConfig CHECKED_REQUEST_CONFIG = RequestConfig.custom()
            .setCookieSpec(CookieSpecs.STANDARD)
            .setConnectTimeout(10_000)
            .setSocketTimeout(10_000)
            .setConnectionRequestTimeout(10_000)
            .build();

    /**
     * 严格 GET：仅接受最终 2xx 且非空响应，HTTP 错误和网络异常直接返回 20012，不自动重试。
     * 返回值只携带成功正文或简短失败原因，不把错误页、请求 URL 和密钥写入错误信息。
     * 响应内容是否符合链接或 JSON 协议，由调用方继续校验。
     */
    public static Result<String> doGetChecked(String url) {
        return executeChecked("GET", url, null);
    }

    /**
     * 严格 JSON POST：与严格 GET 共用状态校验、10 秒连接/读取超时和响应资源释放规则。
     * 不记录请求正文；不改变旧 doPost 的状态处理、日志及重试行为。
     */
    public static Result<String> doPostChecked(String url, String body) {
        return executeChecked("POST", url, body);
    }

    /** 按真实 HTTP 状态判定兜底条件，不依赖错误文案，也不把业务错误码当成 HTTP 状态。 */
    public static boolean hasHttpStatus(Result<?> result, int status) {
        return result instanceof HttpFailureResult && ((HttpFailureResult) result).httpStatus == status;
    }

    /** 仅在进程内保留 HTTP 失败状态，不改变公共 Result 的字段或原有业务错误码。 */
    private static final class HttpFailureResult extends Result<String> {
        private static final long serialVersionUID = 1L;
        private final int httpStatus;

        private HttpFailureResult(int status) {
            this.httpStatus = status;
            setSuccess(false);
            setCode(UPSTREAM_FAILURE_CODE);
            setMessage("上游 HTTP 状态异常：" + status);
        }
    }

    /** 所有构建及执行异常都收敛为短错误，避免异常消息泄露带密钥的 URL 或请求正文。 */
    private static Result<String> executeChecked(String method, String url, String body) {
        try {
            RequestBuilder builder = RequestBuilder.create(method)
                    .setConfig(CHECKED_REQUEST_CONFIG)
                    .setUri(url);
            if ("POST".equals(method)) {
                builder.setEntity(new StringEntity(body, ContentType.create("application/json", Charset.forName("UTF-8"))));
            }
            try (CloseableHttpResponse response = CHECKED_HTTP_CLIENT.execute(builder.build())) {
                int status = response.getStatusLine().getStatusCode();
                if (status < 200 || status >= 300) {
                    // 404/5xx 等直接失败，不读取、更不向下游传递错误页正文。
                    return new HttpFailureResult(status);
                }
                HttpEntity entity = response.getEntity();
                String content = entity == null ? null : EntityUtils.toString(entity, "UTF-8");
                if (StringUtils.isBlank(content)) {
                    return Result.ERROR(UPSTREAM_FAILURE_CODE, "上游响应为空（HTTP " + status + "）");
                }
                return Result.OK(content);
            }
        } catch (Exception e) {
            // 只返回异常类型，不附加 e.getMessage() 或完整堆栈，避免携带请求参数及响应内容。
            return Result.ERROR(UPSTREAM_FAILURE_CODE, "上游请求失败：" + e.getClass().getSimpleName());
        }
    }

//    @PostConstruct
//    public void init() {
//        httpClient = MtxHttpClientUtils.getHttpsClient();
//    }


    public static String doPost(String url, String stringEntity) {

        String method = "POST";
        RequestBuilder builder = RequestBuilder.create(method);
        RequestConfig configBuilder = RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build();
        builder.setConfig(configBuilder);
        builder.setUri(url);

        HttpEntity httpEntity = new StringEntity(stringEntity, ContentType.create("application/json", Charset.forName("UTF-8")));
        builder.setEntity(httpEntity);

        String resp = null;
        try {
            CloseableHttpResponse response = HTTP_CLIENT.execute(builder.build());
            HttpEntity entity = response.getEntity();
            resp = EntityUtils.toString(entity, "UTF-8");
        } catch (Exception e) {
            log.error("doPost 请求失败 url {}, stringEntity {} ", url, stringEntity, e);
        }

        return resp;
    }

    public static String doPostWithHeaders(String url, String stringEntity, Map<String, String> headers) {

        String method = "POST";
        RequestBuilder builder = RequestBuilder.create(method);
        RequestConfig configBuilder = RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build();
        builder.setConfig(configBuilder);
        builder.setUri(url);
        if (MapUtils.isNotEmpty(headers)) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                builder.addHeader(entry.getKey(), entry.getValue());
            }
        }

        HttpEntity httpEntity = new StringEntity(stringEntity, ContentType.create("application/json", Charset.forName("UTF-8")));
        builder.setEntity(httpEntity);

        String resp = null;
        try {
            CloseableHttpResponse response = HTTP_CLIENT.execute(builder.build());
            HttpEntity entity = response.getEntity();
            resp = EntityUtils.toString(entity, "UTF-8");
        } catch (Exception e) {
            log.error("doPost 请求失败 url {}, stringEntity {} ", url, stringEntity, e);
        }

        return resp;
    }

    public static String doFormPost(String url, Map<String, String> params) {

        HttpPost post = new HttpPost(url);
        post.addHeader("Content-type", "application/x-www-form-urlencoded; Charset=utf-8");

        List<NameValuePair> pairList = new ArrayList<>();
        if (MapUtils.isNotEmpty(params)) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                pairList.add(new BasicNameValuePair(entry.getKey(), entry.getValue()));
            }
        }

        String resp = null;
        try {
            post.setEntity(new UrlEncodedFormEntity(pairList, "utf-8"));
            CloseableHttpResponse response = HTTP_CLIENT.execute(post);

            HttpEntity entity = response.getEntity();
            resp = EntityUtils.toString(entity, "UTF-8");
        } catch (Exception e) {
            log.error("doFormPost 请求失败 url {}, stringEntity {} ", url, JsonUtils.toJSONString(params), e);
        }

        return resp;
    }

    public static String doUploadFilePost(String url, File file) {

        HttpPost post = new HttpPost(url);
        post.addHeader("Content-type", "image/png; multipart/form-data; Charset=utf-8");

        FileBody fileBody = new FileBody(file);

        HttpEntity requestEntity = MultipartEntityBuilder.create()
                .addPart("file", fileBody)
                .build();
        post.setEntity(requestEntity);

        String resp = null;
        try {
            CloseableHttpResponse response = HTTP_CLIENT.execute(post);

            HttpEntity entity = response.getEntity();
            resp = EntityUtils.toString(entity, "UTF-8");
        } catch (Exception e) {
            log.error("doUploadFilePost 请求失败 url {}", url, e);
        }

        return resp;
    }

    public static String doGet(String url) {

        String method = "GET";
        RequestBuilder builder = RequestBuilder.create(method);
        RequestConfig configBuilder = RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build();
        builder.setConfig(configBuilder);
        builder.setUri(url);


        String resp = null;
        try {
            CloseableHttpResponse response = HTTP_CLIENT.execute(builder.build());
            HttpEntity entity = response.getEntity();
            resp = EntityUtils.toString(entity, "UTF-8");
        } catch (Exception e) {
            log.error("doGet 请求失败 url {}", url, e);
        }

        return resp;
    }

    public static CloseableHttpResponse doGetResponse(String url, HttpClientContext context) {

        String method = "GET";
        RequestBuilder builder = RequestBuilder.create(method);
        RequestConfig configBuilder = RequestConfig.custom().setCookieSpec(CookieSpecs.STANDARD).build();
        builder.setConfig(configBuilder);
        builder.setUri(url);


        CloseableHttpResponse resp = null;
        try {
            resp = HTTP_CLIENT.execute(builder.build(), context);

        } catch (Exception e) {
            log.error("doGet 请求失败 url {}", url, e);
        }

        return resp;
    }

}
