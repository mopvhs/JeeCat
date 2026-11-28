package com.jeesite.modules.cat.web;

import com.jeesite.modules.cat.service.dispatch.*;
import com.jeesite.modules.sys.utils.UserUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

/** 发单页面及任务接口，统一校验登录会话和写操作 CSRF。 */
@Controller
public class DispatchTaskController {
    private static final Logger LOG = LoggerFactory.getLogger(DispatchTaskController.class);
    private static final String CSRF_ATTRIBUTE = DispatchTaskController.class.getName() + ".csrf";
    private static final SecureRandom RANDOM = new SecureRandom();

    // 每个会话生成并复用随机令牌，供写接口校验。
    private String csrfToken(HttpSession session) {
        synchronized (session) {
            String token = (String) session.getAttribute(CSRF_ATTRIBUTE);
            if (token == null) {
                byte[] bytes = new byte[32];
                RANDOM.nextBytes(bytes);
                token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                session.setAttribute(CSRF_ATTRIBUTE, token);
            }
            return token;
        }
    }

    // 写操作仅接受当前会话令牌，并使用恒定时间比较。
    private void verifyCsrf(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String expected = session == null ? null : (String) session.getAttribute(CSRF_ATTRIBUTE);
        String actual = request.getHeader("X-Dispatch-CSRF");
        if (expected == null || actual == null || !MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8))) {
            throw new SecurityException("CSRF validation failed");
        }
    }

    private final DispatchService service;
    private final DispatchProperties properties;

    /** 注入发单服务与配置。 */
    public DispatchTaskController(DispatchService service, DispatchProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    private String actor() {
        String code = UserUtils.getUser().getUserCode();
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("请先登录");
        }
        return code;
    }

    private Map<String, Object> ok(Object data) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("success", true);
        r.put("data", browserSafe(data));
        r.put("message", "");
        return r;
    }

    /**
     * 递归将大整数转换为字符串，避免 JavaScript 解析 JSON 时丢失 ID 精度。
     */
    private Object browserSafe(Object value) {
        if (value instanceof Long || value instanceof java.math.BigInteger) {
            return value.toString();
        }
        if (value instanceof Map) {
            Map<String, Object> result = new LinkedHashMap<>();
            ((Map<?, ?>) value).forEach((key, item) -> result.put(String.valueOf(key), browserSafe(item)));
            return result;
        }
        if (value instanceof Collection) {
            List<Object> result = new ArrayList<>();
            for (Object item : (Collection<?>) value) {
                result.add(browserSafe(item));
            }
            return result;
        }
        return value;
    }

    private int offset(int page, int size) {
        if (page < 1 || page > 1000000 || size < 1 || size > 100) {
            throw new IllegalArgumentException("分页参数无效");
        }
        return (page - 1) * size;
    }

    private Map<String, Object> paged(Object rows, int page, int size) {
        return paged(rows, page, size, -1L);
    }

    private Map<String, Object> paged(Object rows, int page, int size, long total) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("items", rows);
        r.put("page", page);
        r.put("pageSize", size);
        if (total >= 0) {
            r.put("total", total);
        }
        return ok(r);
    }

    /** 管理员可在任务列表中查看业务自动生成的 dispatch-test 任务。 */
    private boolean includeSystemTasks() {
        try {
            return UserUtils.getUser().isAdmin();
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 返回发单管理页面。 */
    @GetMapping("${adminPath}/cat/dispatch")
    public String page() {
        return "modules/cat/dispatchTask";
    }

    /** 分页查询当前用户的任务。 */
    @GetMapping("${adminPath}/api/dispatch/tasks")
    @ResponseBody
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        String currentActor = actor();
        boolean includeSystem = includeSystemTasks();
        return paged(
                service.list(currentActor, includeSystem, offset(page, pageSize), pageSize),
                page,
                pageSize,
                service.count(currentActor, includeSystem));
    }

    /** 返回可展示配置和会话 CSRF 令牌，不暴露鉴权配置。 */
    @GetMapping("${adminPath}/api/dispatch/tasks/config")
    @ResponseBody
    public Map<String, Object> config(HttpServletRequest request, HttpServletResponse response) {
        actor();
        response.setHeader("Cache-Control", "no-store");
        List<Object> accounts = new ArrayList<>();
        for (DispatchProperties.Account a : properties.getAccounts()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", a.getKey());
            v.put("name", a.getName());
            List<Object> recipients = new ArrayList<>();
            for (DispatchProperties.Recipient r : a.getRecipients()) {
                if (!r.isEnabled()) {
                    continue;
                }
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("id", r.getKey());
                x.put("name", r.getName());
                x.put("type", r.getType());
                recipients.add(x);
            }
            v.put("recipients", recipients);
            accounts.add(v);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("csrfToken", csrfToken(request.getSession()));
        data.put("accounts", accounts);
        data.put("enabled", properties.isEnabled());
        return ok(data);
    }

    /** 查询任务详情及首批消息、接收人。 */
    @GetMapping("${adminPath}/api/dispatch/tasks/{id}")
    @ResponseBody
    public Map<String, Object> detail(@PathVariable long id) {
        String currentActor = actor();
        boolean includeSystem = includeSystemTasks();
        Map<String, Object> d = new LinkedHashMap<>(service.detail(currentActor, id, includeSystem));
        d.put("messages", service.messages(currentActor, id, includeSystem, 0, 100));
        d.put("recipients", service.recipients(currentActor, id, includeSystem, 0, 500));
        return ok(d);
    }

    /** 分页查询投递或尝试记录。 */
    @GetMapping("${adminPath}/api/dispatch/tasks/{id}/{kind:deliveries|attempts}")
    @ResponseBody
    public Map<String, Object> records(@PathVariable long id, @PathVariable String kind, @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        int offset = offset(page, pageSize);
        String currentActor = actor();
        boolean includeSystem = includeSystemTasks();
        return paged(
                "attempts".equals(kind)
                        ? service.attempts(currentActor, id, includeSystem, offset, pageSize)
                        : service.deliveries(currentActor, id, includeSystem, offset, pageSize),
                page,
                pageSize);
    }

    /** 校验 CSRF 后创建草稿。 */
    @PostMapping("${adminPath}/api/dispatch/tasks")
    @ResponseBody
    public Map<String, Object> create(@RequestBody DraftRequest request, HttpServletRequest httpRequest) {
        verifyCsrf(httpRequest);
        return ok(service.create(actor(), request));
    }

    /** 校验 CSRF 后更新草稿。 */
    @PutMapping("${adminPath}/api/dispatch/tasks/{id}")
    @ResponseBody
    public Map<String, Object> update(@PathVariable long id, @RequestBody DraftRequest request, HttpServletRequest httpRequest) {
        verifyCsrf(httpRequest);
        service.update(actor(), id, request);
        return ok(id);
    }

    /** 校验 CSRF 后执行任务操作。 */
    @PostMapping("${adminPath}/api/dispatch/tasks/{id}/{action:start|pause|resume|cancel|copy}")
    @ResponseBody
    public Map<String, Object> action(@PathVariable long id, @PathVariable String action, HttpServletRequest httpRequest) {
        verifyCsrf(httpRequest);
        String currentActor = actor();
        return ok(service.action(currentActor, id, action, includeSystemTasks()));
    }

    /** 返回统一错误响应，避免暴露内部异常。 */
    @ExceptionHandler(Exception.class)
    @ResponseBody
    public Map<String, Object> error(Exception ex, HttpServletResponse response) {
        LOG.error("Dispatch API request failed", ex);
        if (ex instanceof SecurityException) {
            response.setStatus(403);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("success", false);
        r.put("data", null);
        r.put("message", ex instanceof IllegalArgumentException ? ex.getMessage() : "请求失败，请检查权限和参数或联系管理员");
        return r;
    }
}
