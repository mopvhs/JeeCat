package com.jeesite.modules.cat.service.toolbox;

import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.service.FlameHttpService;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中间页解密的纯本地兜底：只处理已核实的 crypturl/DES 页面模板，不执行外部 JavaScript。
 * 当前模板来自 cyg888.cn；相同模板的不同密文均可处理，其他算法或模板变化明确失败。
 */
public final class LocalLinkDecryptor {

    private static final int MAX_HTML_LENGTH = 256 * 1024;
    private static final int MAX_CIPHERTEXT_LENGTH = 16 * 1024;
    private static final Pattern CRYPT_URL = Pattern.compile(
            "\\bvar\\s+crypturl\\s*=\\s*\"([A-Za-z0-9+/=]+)\"\\s*;?");
    // 仅移除 crypturl 赋值及首尾空白；保留脚本内部（尤其字符串中）的空白语义。
    private static final String DES_TEMPLATE_SHA256 =
            "d0318501de9a6f104eeb4e8d2234ec2ff86ebb8e9b6f251e38a45c15ff1e8a55";

    private LocalLinkDecryptor() {
    }

    /** 复用已抓取的 HTML，不发网络请求；失败只返回短原因，不泄露页面及解密内容。 */
    public static Result<String> decrypt(String html) {
        if (html == null || html.isBlank() || html.length() > MAX_HTML_LENGTH) {
            return failure("页面为空或超过本地解密大小限制");
        }
        try {
            String ciphertext = null;
            for (Element script : Jsoup.parse(html).select("script:not([src])")) {
                String source = script.data();
                Matcher matcher = CRYPT_URL.matcher(source);
                if (!matcher.find()) {
                    continue;
                }
                if (ciphertext != null) {
                    return failure("页面包含多个解密目标");
                }
                String value = matcher.group(1);
                String template = source.substring(0, matcher.start()) + source.substring(matcher.end());
                if (matcher.find() || !matchesTemplate(template)) {
                    return failure("不支持的本地解密页面模板");
                }
                if (value.length() > MAX_CIPHERTEXT_LENGTH) {
                    return failure("密文超过本地解密大小限制");
                }
                ciphertext = value;
            }
            if (ciphertext == null) {
                return failure("未找到支持的 crypturl 解密模板");
            }

            // 页面混淆脚本实际为 DES/CBC/Pkcs7，密钥为公开的 Utf8.parse('tkfurlen')。
            // CryptoJS 的 IV 字符串为 0123456789ABCDEF；DES 块长 8 字节，只使用前 8 字节。
            Cipher cipher = Cipher.getInstance("DES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE,
                    new SecretKeySpec("tkfurlen".getBytes(StandardCharsets.UTF_8), "DES"),
                    new IvParameterSpec("01234567".getBytes(StandardCharsets.UTF_8)));
            byte[] plaintext = cipher.doFinal(Base64.getDecoder().decode(ciphertext));
            // 严格 UTF-8 解码，不用替换字符掩盖损坏密文或错误密钥。
            String candidate = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plaintext)).toString().trim();
            URI uri = new URI(candidate);
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            boolean weixin = "weixin".equalsIgnoreCase(uri.getScheme()) && "dl".equals(uri.getHost());
            if ((!http && !weixin) || uri.getHost() == null || uri.getUserInfo() != null) {
                return failure("本地解密结果不是有效的链接");
            }
            return Result.OK(candidate);
        } catch (Exception e) {
            return failure("本地解密失败（" + e.getClass().getSimpleName() + "）");
        }
    }

    /** 仅比较静态脚本，不加载 CryptoJS、不使用 eval 或脚本引擎。 */
    private static boolean matchesTemplate(String template) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(template.trim().getBytes(StandardCharsets.UTF_8));
        return DES_TEMPLATE_SHA256.equals(HexFormat.of().formatHex(digest));
    }

    private static Result<String> failure(String message) {
        return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, message);
    }
}
