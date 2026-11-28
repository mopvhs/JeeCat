package com.jeesite.modules.cat.service;

import com.jeesite.common.collect.MapUtils;
import com.jeesite.common.web.Result;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Authenticator;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.Route;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
//@Component
public class OkHttpService {

    private static final OkHttpClient client = new OkHttpClient();

    // 用户名密码, 若已添加白名单则不需要添加
    private static final String username = "t19480788660030";
    private static final String password = "gbxfb12m";

    private static String ip = "o160.kdltps.com";   // 代理服务器IP
    private static int port = 15818;


    public static HttpUrl doGetHttpUrl(String url) {

        OkHttpClient client = new OkHttpClient();
        Request request = new Request.Builder().url(url).build();
        HttpUrl resp = null;
        try {
            Response response = client.newCall(request).execute();
            resp = response.request().url();
        } catch (Exception e) {
            e.printStackTrace();
        }


        return resp;
    }


    /**
     * 转链解析专用的代理 GET，保留正常跳转，但 HTTP 错误、超时和网络异常均直接失败。
     * 失败结果只包含状态或异常类别，不向业务层返回错误页面正文；不改变旧调用方法的行为。
     *
     * @param url 待请求的有效 HTTP/HTTPS 地址
     * @param readBody true 获取中间页正文，false 仅获取最终重定向地址
     * @return 成功时的正文或最终地址；失败使用统一的上游异常码，不触发转链重试
     */
    public static Result<String> getForLinkResolution(String url, boolean readBody) {
        return getForLinkResolution(url, readBody, null);
    }

    /** 中间页接口需要 Referer 等请求头时使用，同样禁重试并检查 HTTP 状态。 */
    public static Result<String> getForLinkResolution(String url, boolean readBody, Map<String, String> headers) {
        Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(ip, port));
        OkHttpClient resolutionClient = new OkHttpClient.Builder()
                .proxy(proxy)
                .proxyAuthenticator((route, response) -> {
                    // 已带认证信息仍失败时停止，避免对代理重复认证。
                    if (response.request().header("Proxy-Authorization") != null) {
                        return null;
                    }
                    return response.request().newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(username, password))
                            .build();
                })
                .retryOnConnectionFailure(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .addNetworkInterceptor(chain -> {
                    Response response = chain.proceed(chain.request());
                    // 截断 408/503 等错误，避免 OkHttp 自动跟进；407 留给一次正常的代理认证握手。
                    // 已携带认证信息仍返回 407 时，authenticator 返回 null，再由下方状态检查直接失败。
                    if (response.code() >= 400 && response.code() != 407) {
                        int status = response.code();
                        response.close();
                        throw new LinkHttpStatusException(status);
                    }
                    return response;
                })
                .build();
        try {
            Request.Builder builder = new Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/60.0.3100.0 Safari/537.36")
                    .header("Connection", "close");
            if (MapUtils.isNotEmpty(headers)) {
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    builder.header(header.getKey(), header.getValue());
                }
            }
            try (Response response = resolutionClient.newCall(builder.build()).execute()) {
                if (!response.isSuccessful()) {
                    return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "HTTP " + response.code());
                }
                if (!readBody) {
                    return Result.OK(response.request().url().toString());
                }
                String body = response.body() == null ? null : response.body().string();
                if (body == null || body.trim().isEmpty()) {
                    return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "返回空响应");
                }
                return Result.OK(body);
            }
        } catch (LinkHttpStatusException e) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "HTTP " + e.status);
        } catch (InterruptedIOException e) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "请求超时或被中断");
        } catch (Exception e) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "请求失败（" + e.getClass().getSimpleName() + "）");
        }
    }

    /** 仅用于在 OkHttp 内部自动跟进前终止 HTTP 错误响应，不携带页面正文。 */
    private static final class LinkHttpStatusException extends IOException {
        private final int status;

        private LinkHttpStatusException(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    public static HttpUrl doGetHttpUrlWithProxy(String url) {
        Response response = null;
        try {
            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(ip, port));
            log.info("doGetHttpUrlWithProxy url:{}", url);
            Authenticator authenticator = new Authenticator() {
                @Override
                public Request authenticate(Route route, Response response) throws IOException {
                    String credential = Credentials.basic(username, password);
                    return response.request().newBuilder()
                            .header("Proxy-Authorization", credential)
                            .build();
                }
            };
            OkHttpClient client = new OkHttpClient.Builder()
                    .proxy(proxy)
                    .proxyAuthenticator(authenticator)
                    .build();

            Request request = new Request.Builder()
                    .url(url)
                    .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/60.0.3100.0 Safari/537.36")
                    .addHeader("Connection","close")
                    .build();

            response = client.newCall(request).execute();

            return response.request().url();
        } catch (Exception e) {
            log.error("doGetHttpUrlWithProxy exception url:{}", url, e);
        } finally {
            // 确保响应被关闭
            if (response != null) {
                response.close();
            }
        }
        return null;
    }

    public static String doGetHtmlWithProxy(String url) {
        Response response = null;

        try {
            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(ip, port));

            Authenticator authenticator = new Authenticator() {
                @Override
                public Request authenticate(Route route, Response response) throws IOException {
                    String credential = Credentials.basic(username, password);
                    return response.request().newBuilder()
                            .header("Proxy-Authorization", credential)
                            .build();
                }
            };
            OkHttpClient client = new OkHttpClient.Builder()
                    .proxy(proxy)
                    .proxyAuthenticator(authenticator)
                    .build();

            Request request = new Request.Builder()
                    .url(url)
                    .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/60.0.3100.0 Safari/537.36")
                    .addHeader("Connection","close")
                    .build();

            response = client.newCall(request).execute();

            return response.body().string();
        } catch (Exception e) {
            log.error("doGetHttpUrlWithProxy exception url:{}", url, e);
        } finally {
            // 确保响应被关闭
            if (response != null) {
                response.close();
            }
        }
        return null;
    }

    public static String doGetHtmlWithProxyHeaders(String url, Map<String, String> headers) {
        Response response = null;

        try {
            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(ip, port));

            Authenticator authenticator = new Authenticator() {
                @Override
                public Request authenticate(Route route, Response response) throws IOException {
                    String credential = Credentials.basic(username, password);
                    return response.request().newBuilder()
                            .header("Proxy-Authorization", credential)
                            .build();
                }
            };
            OkHttpClient client = new OkHttpClient.Builder()
                    .proxy(proxy)
                    .proxyAuthenticator(authenticator)
                    .build();

            Request.Builder builder = new Request.Builder()
                    .url(url)
                    .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/60.0.3100.0 Safari/537.36")
                    .addHeader("Connection", "close");
            if (MapUtils.isNotEmpty(headers)) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    builder.addHeader(entry.getKey(), entry.getValue());
                }
            }

            Request request = builder.build();
            response = client.newCall(request).execute();

            return response.body().string();
        } catch (Exception e) {
            log.error("doGetHttpUrlWithProxy exception url:{}", url, e);
        } finally {
            // 确保响应被关闭
            if (response != null) {
                response.close();
            }
        }
        return null;
    }

    public static String doGetHtml(String url) {

        try {
            OkHttpClient client = new OkHttpClient();
            Request request = new Request.Builder()
                    .url(url)
                    .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/60.0.3100.0 Safari/537.36")
                    .addHeader("Connection","close")
                    .build();

            Response response = client.newCall(request).execute();

            return response.body().string();
        } catch (Exception e) {
            log.error("doGetHttpUrlWithProxy exception url:{}", url, e);
        }
        return null;
    }

}
