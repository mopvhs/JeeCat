package com.jeesite.modules.cat.common;

import lombok.extern.slf4j.Slf4j;
import org.apache.http.conn.socket.LayeredConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.client.LaxRedirectStrategy;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.X509Certificate;

@Slf4j
public class MtxHttpClientUtils {
    /** 保留现有调用方的默认自动重试行为。 */
    public static CloseableHttpClient getHttpsClient() {
        return getHttpsClient(true);
    }

    /**
     * 创建沿用现有 SSL 与重定向策略的客户端。
     *
     * @param automaticRetries 是否启用 HttpClient 默认的 I/O 自动重试；严格上游请求传 false
     */
    public static CloseableHttpClient getHttpsClient(boolean automaticRetries) {
        try {

            return createHttpClientWithNoSsl(automaticRetries);

        } catch (Exception e) {
            log.error("获取客户端失败", e);
        }
        return null;
    }

    private static CloseableHttpClient createHttpClientWithNoSsl(boolean automaticRetries) throws Exception {
        // Create a trust manager that does not validate certificate chains
        TrustManager[] trustAllCerts = new TrustManager[]{
                new X509TrustManager() {
                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return null;
                    }

                    @Override
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {
                        // don't check
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {
                        // don't check
                    }
                }
        };

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, trustAllCerts, null);
        LayeredConnectionSocketFactory sslSocketFactory = new SSLConnectionSocketFactory(ctx);
        HttpClientBuilder builder = HttpClients.custom()
                .setSSLSocketFactory(sslSocketFactory)
                .setRedirectStrategy(new LaxRedirectStrategy());
        if (!automaticRetries) {
            // 严格请求失败后直接交给业务方，不在传输层悄悄再次请求。
            builder.disableAutomaticRetries();
        }
        return builder.build();
    }
}
