package com.jeesite.modules.cat.service.dispatch;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeesite.modules.cat.entity.MaocheRuleDO;
import com.jeesite.modules.cat.service.OceanRuleService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Resource;
import org.springframework.stereotype.Service;

/** 按发送账号读取接收群白名单；每次直接读库，异常时禁止回退发送。 */
@Service
public class DispatchRecipientConfigService {
    public static final String RULE_KEY_PREFIX = "dispatch_recipients_";
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    @Resource
    private OceanRuleService ruleService;

    /** 按 wecomId 读取对应规则；缺失配置为空，非法内容或读取失败明确抛出异常。 */
    public List<DispatchProperties.Recipient> loadRecipients(String wecomId) {
        String ruleKey = RULE_KEY_PREFIX + wecomId;
        try {
            long sender = Long.parseLong(wecomId);
            if (sender <= 0 || !Long.toString(sender).equals(wecomId)) {
                throw new IllegalArgumentException("wecomId 必须为规范正整数 Long ID");
            }
            MaocheRuleDO rule = ruleService.getRuleDb(ruleKey);
            List<DispatchProperties.Recipient> result = new ArrayList<>();
            if (rule == null) {
                return result;
            }
            try (JsonParser parser = mapper.getFactory().createParser(rule.getContent())) {
                JsonNode root = mapper.readTree(parser);
                if (root == null || !root.isObject() || !root.path("recipients").isArray()
                        || parser.nextToken() != null) {
                    throw new IllegalArgumentException("必须配置 recipients 数组");
                }
                Set<String> seen = new HashSet<>();
                for (JsonNode item : root.get("recipients")) {
                    if (!item.isObject()) {
                        throw new IllegalArgumentException("接收群必须为对象");
                    }
                    JsonNode idNode = item.get("convId");
                    JsonNode nameNode = item.get("name");
                    JsonNode enabledNode = item.get("enabled");
                    if ((idNode != null && !idNode.isNull() && !idNode.isTextual())
                            || (nameNode != null && !nameNode.isTextual())
                            || (enabledNode != null && !enabledNode.isBoolean())) {
                        throw new IllegalArgumentException("convId/name 必须为字符串，enabled 必须为布尔值");
                    }
                    String id = idNode == null || idNode.isNull() ? "" : idNode.asText().trim();
                    if (id.isEmpty()) {
                        continue;
                    }
                    long numericId = Long.parseLong(id);
                    if (numericId <= 0 || !Long.toString(numericId).equals(id)) {
                        throw new IllegalArgumentException("convId 必须为规范正整数 ID");
                    }
                    String name = nameNode == null ? id : nameNode.asText().trim();
                    if (name.isEmpty()) {
                        name = id;
                    }
                    if (name.length() > 128) {
                        throw new IllegalArgumentException("群名称不能超过128字符");
                    }
                    // 保留首次出现的群，保持配置顺序。
                    if (seen.add(id)) {
                        result.add(DispatchProperties.Recipient.group(id, name, id,
                                enabledNode == null || enabledNode.booleanValue()));
                    }
                }
            }
            return result;
        } catch (Exception e) {
            throw new IllegalStateException("读取发单接收群配置失败: " + ruleKey, e);
        }
    }
}
