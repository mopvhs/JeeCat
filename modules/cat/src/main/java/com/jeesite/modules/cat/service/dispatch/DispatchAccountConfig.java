package com.jeesite.modules.cat.service.dispatch;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeesite.modules.cat.entity.MaocheRuleDO;
import com.jeesite.modules.cat.service.OceanRuleService;
import com.jeesite.modules.cat.service.dispatch.DispatchProperties.Account;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Resource;
import org.springframework.stereotype.Component;

/** 发送账号清单从 maoche_rule 固定 key 直接读库，配置变更无需重启。 */
@Component
public class DispatchAccountConfig {
    public static final String RULE_KEY = "dispatch_accounts";
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    @Resource
    private OceanRuleService ruleService;

    /** 每次返回独立账号快照；缺失配置为空，非法配置或读库失败禁止回退。 */
    public List<Account> accounts() {
        try {
            MaocheRuleDO rule = ruleService.getRuleDb(RULE_KEY);
            List<Account> result = new ArrayList<>();
            if (rule == null) {
                return result;
            }
            try (JsonParser parser = mapper.getFactory().createParser(rule.getContent())) {
                JsonNode root = mapper.readTree(parser);
                if (root == null || !root.isObject() || !root.path("accounts").isArray()
                        || parser.nextToken() != null) {
                    throw new IllegalArgumentException("必须配置 accounts 数组");
                }
                Set<String> keys = new HashSet<>();
                Set<String> senders = new HashSet<>();
                for (JsonNode item : root.get("accounts")) {
                    if (!item.isObject()) {
                        throw new IllegalArgumentException("发送账号必须为对象");
                    }
                    String key = requiredText(item, "key", 128);
                    String name = requiredText(item, "name", 128);
                    String wecomId = requiredText(item, "wecomId", 19);
                    long numericId = Long.parseLong(wecomId);
                    if (numericId <= 0 || !Long.toString(numericId).equals(wecomId)) {
                        throw new IllegalArgumentException("wecomId 必须为规范正整数 Long ID");
                    }
                    // 一个物理账号只能有一个配置标识，避免重复调度或接收群串用。
                    if (!keys.add(key) || !senders.add(wecomId)) {
                        throw new IllegalArgumentException("账号 key 和 wecomId 不能重复");
                    }
                    result.add(Account.of(key, name, wecomId));
                }
            }
            return result;
        } catch (Exception e) {
            throw new IllegalStateException("读取发单账号配置失败: " + RULE_KEY, e);
        }
    }

    private String requiredText(JsonNode item, String field, int maxLength) {
        JsonNode value = item.get(field);
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException(field + " 必须为字符串");
        }
        String text = value.asText().trim();
        if (text.isEmpty() || text.length() > maxLength) {
            throw new IllegalArgumentException(field + " 不能为空且长度不能超过 " + maxLength);
        }
        return text;
    }
}
