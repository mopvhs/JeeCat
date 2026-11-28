package com.jeesite.modules.cgcat;

import com.jeesite.common.entity.Page;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.utils.JsonUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.dao.MaocheRuleDao;
import com.jeesite.modules.cat.entity.MaocheRuleDO;
import com.jeesite.modules.cat.cache.CacheService;
import com.jeesite.modules.sys.utils.UserUtils;
import lombok.Data;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * WeCom dispatch recipient rule APIs.
 */
@Controller
@RequestMapping(value = "${adminPath}/api/")
public class MaocheRuleController {

    private static final String DISPATCH_RECIPIENT_RULE_PREFIX = "dispatch_recipients_";
    private static final String DISPATCH_RECIPIENT_RULE_PATTERN = "%dispatch_recipients_%";

    @Resource
    private MaocheRuleDao maocheRuleDao;

    @Resource
    private CacheService cacheService;

    @RequestMapping(value = "/push/dispatch/recipient/rule/list")
    @ResponseBody
    public Page<MaocheRuleDO> list(HttpServletRequest request, HttpServletResponse response) {
        Page<MaocheRuleDO> page = new Page<>(request, response);
        List<MaocheRuleDO> rules = maocheRuleDao.findByKeyNameLike(DISPATCH_RECIPIENT_RULE_PATTERN);
        if (rules == null || rules.isEmpty()) {
            return page;
        }

        int pageSize = page.getPageSize() > 0 ? page.getPageSize() : 20;
        int pageNo = Math.max(page.getPageNo(), 1);
        int fromIndex = Math.min((pageNo - 1) * pageSize, rules.size());
        int toIndex = Math.min(fromIndex + pageSize, rules.size());
        List<MaocheRuleDO> pageRules = fromIndex < toIndex
                ? rules.subList(fromIndex, toIndex)
                : Collections.emptyList();

        return new Page<>(pageNo, pageSize, rules.size(), pageRules);
    }

    @RequestMapping(value = "/push/dispatch/recipient/rule/save")
    @ResponseBody
    @Transactional
    public Result<String> save(@RequestBody DispatchRecipientRuleRequest request) {
        if (request == null) {
            return Result.ERROR(400, "参数不能为空");
        }

        MaocheRuleDO rule;
        if (StringUtils.isNotBlank(request.getId())) {
            MaocheRuleDO query = new MaocheRuleDO();
            query.setId(request.getId().trim());
            rule = maocheRuleDao.getByEntity(query);
            if (rule == null) {
                return Result.ERROR(404, "规则不存在");
            }
            ensureDispatchRecipientRule(rule.getKeyName());
        } else {
            rule = new MaocheRuleDO();
        }

        String keyName = StringUtils.isBlank(request.getKeyName())
                ? rule.getKeyName()
                : request.getKeyName().trim();
        ensureDispatchRecipientRule(keyName);

        List<RecipientRequest> recipients;
        try {
            recipients = normalizeRecipients(request.getRecipients());
        } catch (IllegalArgumentException e) {
            return Result.ERROR(400, e.getMessage());
        }

        String now = currentActor();
        rule.setKeyName(keyName);
        rule.setContent(buildContent(recipients));
        rule.setStatus("NORMAL");
        rule.setUpdateBy(now);
        rule.setRemarks("发送消息");

        if (StringUtils.isBlank(rule.getId())) {
            rule.setCreateBy(now);
            rule.setUpdateBy(now);
            rule.setCreateDate(new java.util.Date());
            rule.setUpdateDate(new java.util.Date());
            maocheRuleDao.addDispatchRecipientRule(rule);
        } else {
            rule.setUpdateDate(new java.util.Date());
            maocheRuleDao.updateDispatchRecipientRule(rule);
        }

        cacheService.delete(keyName);
        return Result.OK("保存成功");
    }

    @RequestMapping(value = "/push/dispatch/recipient/rule/delete")
    @ResponseBody
    @Transactional
    public Result<String> delete(@RequestBody RuleIdRequest request) {
        if (request == null || StringUtils.isBlank(request.getId())) {
            return Result.ERROR(400, "参数不能为空");
        }

        MaocheRuleDO query = new MaocheRuleDO();
        query.setId(request.getId().trim());
        MaocheRuleDO rule = maocheRuleDao.getByEntity(query);
        if (rule == null) {
            return Result.ERROR(404, "规则不存在");
        }
        ensureDispatchRecipientRule(rule.getKeyName());

        maocheRuleDao.deleteById(rule.getId());
        cacheService.delete(rule.getKeyName());
        return Result.OK("删除成功");
    }

    @RequestMapping(value = "/push/dispatch/recipient/rule/cache/delete")
    @ResponseBody
    public Result<String> deleteCache(@RequestBody RuleKeyRequest request) {
        if (request == null || StringUtils.isBlank(request.getKeyName())) {
            return Result.ERROR(400, "规则标识不能为空");
        }
        String keyName = request.getKeyName().trim();
        ensureDispatchRecipientRule(keyName);
        boolean deleted = cacheService.delete(keyName);
        return Result.OK(deleted ? "缓存已删除" : "缓存不存在");
    }

    private String buildContent(List<RecipientRequest> recipients) {
        Map<String, Object> content = new HashMap<>();
        content.put("recipients", recipients);
        return JsonUtils.toJSONString(content);
    }

    private List<RecipientRequest> normalizeRecipients(List<RecipientRequest> recipients) {
        List<RecipientRequest> normalized = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        List<RecipientRequest> source = recipients == null
                ? Collections.<RecipientRequest>emptyList()
                : recipients;
        for (RecipientRequest item : source) {
            if (item == null || StringUtils.isBlank(item.getConvId())) {
                throw new IllegalArgumentException("群聊 ID 不能为空");
            }
            String convId = item.getConvId().trim();
            if (!convId.matches("[0-9]+") || !Long.toString(Long.parseLong(convId)).equals(convId)) {
                throw new IllegalArgumentException("群聊 ID 必须是正整数");
            }
            if (!ids.add(convId)) {
                throw new IllegalArgumentException("群聊 ID 不能重复：" + convId);
            }

            String name = StringUtils.isBlank(item.getName()) ? convId : item.getName().trim();
            if (name.length() > 128) {
                throw new IllegalArgumentException("群名称不能超过128个字符");
            }

            RecipientRequest target = new RecipientRequest();
            target.setConvId(convId);
            target.setName(name);
            target.setEnabled(item.getEnabled() == null || item.getEnabled());
            normalized.add(target);
        }
        return normalized;
    }

    private void ensureDispatchRecipientRule(String keyName) {
        if (StringUtils.isBlank(keyName) || !keyName.startsWith(DISPATCH_RECIPIENT_RULE_PREFIX)) {
            throw new IllegalArgumentException("只允许操作 dispatch_recipients_ 前缀的规则");
        }
    }

    private String currentActor() {
        try {
            String actor = UserUtils.getUser().getUserCode();
            return StringUtils.isBlank(actor) ? "admin" : actor;
        } catch (Exception ignored) {
            return "admin";
        }
    }

    @Data
    public static class DispatchRecipientRuleRequest {
        private String id;
        private String keyName;
        private List<RecipientRequest> recipients;
    }

    @Data
    public static class RecipientRequest {
        private String convId;
        private String name;
        private Boolean enabled;
    }

    @Data
    public static class RuleIdRequest {
        private String id;
    }

    @Data
    public static class RuleKeyRequest {
        private String keyName;
    }
}
