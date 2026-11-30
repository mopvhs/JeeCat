package com.jeesite.modules.cat.service.toolbox;

import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.service.FlameHttpService;
import okhttp3.HttpUrl;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 初一哥 ios 中间页的完整淘口令提取，不请求页面或执行网页脚本。 */
public final class CygIosCommandParser {

    // 与页面 np.match(/\w{11}/) 一致，使用 ASCII 字母、数字及下划线。
    private static final Pattern COMMAND_CODE = Pattern.compile("[A-Za-z0-9_]{11}");

    private CygIosCommandParser() {
    }

    /**
     * 根据已核实的页面复制规则生成 7(口令码)/ AC1500。
     * 非 cyg888.cn/ios.html 返回成功空值以沿用旧流程；命中但参数异常时明确失败。
     */
    public static Result<String> parse(String redirectUrl) {
        HttpUrl url = redirectUrl == null ? null : HttpUrl.parse(redirectUrl);
        if (url == null || !"cyg888.cn".equals(url.host()) || !"/ios.html".equals(url.encodedPath())) {
            return Result.OK(null);
        }
        // 先拆查询参数再解码，防止嵌套链接中的 &/= 污染 word；不对整条 URL 解码。
        List<String> words = url.queryParameterValues("word");
        if (words.size() != 1 || words.get(0) == null || words.get(0).isBlank()) {
            return failure("初一哥 ios 页面缺少唯一有效的 word 参数");
        }
        Matcher matcher = COMMAND_CODE.matcher(words.get(0));
        if (!matcher.find()) {
            return failure("初一哥 ios 页面的 word 中未找到 11 位口令码");
        }
        return Result.OK("7(" + matcher.group() + ")/ AC1500");
    }

    private static Result<String> failure(String message) {
        return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, message);
    }
}
