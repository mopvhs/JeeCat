package com.jeesite.modules.cat.service.dispatch;

import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 发单开关和 WCR 配置入口，不从 application.yml / properties 绑定。
 * 账号列表及各账号接收群从 maoche_rule 动态读取。
 * 开关和 WCR 参数修改需要重新部署，启用前必须核实真实账号及接收群。
 * 不要将真实 token 提交到公共仓库，也不要打印配置对象。
 */
@Component
public class DispatchProperties {
    /** 同接收人消息统一随机等待 4~6 秒，不允许任务覆盖。 */
    public static final int MESSAGE_INTERVAL_MIN_MS = 4000;
    public static final int MESSAGE_INTERVAL_MAX_MS = 6000;
    /** 切换接收人统一随机等待 7~8 秒，不允许任务覆盖。 */
    public static final int RECIPIENT_INTERVAL_MIN_MS = 7000;
    public static final int RECIPIENT_INTERVAL_MAX_MS = 8000;

    private boolean enabled = false;

    /** 获取启用状态。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 设置启用状态。 */
    public void setEnabled(boolean value) {
        this.enabled = value;
    }

    private List<Account> accounts;

    @javax.annotation.Resource
    private DispatchAccountConfig accountConfig;

    @javax.annotation.Resource
    private DispatchRecipientConfigService recipientConfigService;

    /** 每次返回独立账号及群白名单快照；初始化阶段不访问数据库。 */
    public List<Account> getAccounts() {
        if (accounts != null) {
            return copyAccounts(accounts);
        }
        if (accountConfig == null || recipientConfigService == null) {
            throw new IllegalStateException("发单账号或接收群配置服务未初始化");
        }
        List<Account> result = accountConfig.accounts();
        for (Account account : result) {
            account.setRecipients(recipientConfigService.loadRecipients(account.getWecomId()));
        }
        return result;
    }

    private static List<Account> copyAccounts(List<Account> source) {
        List<Account> result = new ArrayList<>();
        for (Account account : source) {
            Account copy = Account.of(account.getKey(), account.getName(), account.getWecomId());
            for (Recipient recipient : account.getRecipients()) {
                copy.getRecipients().add(Recipient.of(recipient.getKey(), recipient.getName(),
                        recipient.getType(), recipient.getConvId(), recipient.isEnabled()));
            }
            result.add(copy);
        }
        return result;
    }

    /** 显式覆盖账号快照供独立调用使用；传 null 恢复数据库配置。 */
    public void setAccounts(List<Account> value) {
        this.accounts = value == null ? null : copyAccounts(value);
    }

    private Wcr wcr = new Wcr();

    /** 获取WCR 接口配置。 */
    public Wcr getWcr() {
        return wcr;
    }

    /** 设置WCR 接口配置。 */
    public void setWcr(Wcr value) {
        this.wcr = value;
    }

    /** 初始化部署开关及 WCR 参数；账号清单在使用时读取数据库。 */
    public DispatchProperties() {
        // 在这里集中填写部署配置；未填写真实参数前请保持禁用。
        enabled = true;
        wcr.setBaseUrl("https://wcr.wcr222.top/app-api");
        wcr.setSendPath("/wcr/message/send");
        wcr.setToken("");
        wcr.setTenantId("154");
        wcr.setConnectTimeout(5000);
        wcr.setReadTimeout(15000);

    }

    /** 发送账号及其可选接收人配置。 */
    public static class Account {
        /** 声明一个账号及其接收人，接收人数组顺序即配置展示顺序。 */
        public static Account of(String key, String name, String wecomId, Recipient... recipients) {
            Account account = new Account();
            account.key = key;
            account.name = name;
            account.wecomId = wecomId;
            account.recipients = new ArrayList<>(java.util.Arrays.asList(recipients));
            return account;
        }

        private String key;

        /** 获取配置标识。 */
        public String getKey() {
            return key;
        }

        /** 设置配置标识。 */
        public void setKey(String value) {
            this.key = value;
        }

        private String name;

        /** 获取显示名称。 */
        public String getName() {
            return name;
        }

        /** 设置显示名称。 */
        public void setName(String value) {
            this.name = value;
        }

        private String wecomId;

        /** 获取发送账号 ID。 */
        public String getWecomId() {
            return wecomId;
        }

        /** 设置发送账号 ID。 */
        public void setWecomId(String value) {
            this.wecomId = value;
        }

        private List<Recipient> recipients = new ArrayList<>();

        /** 获取接收人列表。 */
        public List<Recipient> getRecipients() {
            return recipients;
        }

        /** 设置接收人列表。 */
        public void setRecipients(List<Recipient> value) {
            this.recipients = value;
        }
    }

    /** 接收人配置；账号和会话 ID 使用字符串，避免精度损失。 */
    public static class Recipient {
        /** 声明好友接收人，convId 必须是实际会话 ID，而非展示名称。 */
        public static Recipient user(String key, String name, String convId, boolean enabled) {
            return of(key, name, "USER", convId, enabled);
        }

        /** 声明群聊接收人；未核实真实会话前保持 enabled=false。 */
        public static Recipient group(String key, String name, String convId, boolean enabled) {
            return of(key, name, "GROUP", convId, enabled);
        }

        private static Recipient of(String key, String name, String type, String convId, boolean enabled) {
            Recipient recipient = new Recipient();
            recipient.key = key;
            recipient.name = name;
            recipient.type = type;
            recipient.convId = convId;
            recipient.enabled = enabled;
            return recipient;
        }

        private String key;

        /** 获取配置标识。 */
        public String getKey() {
            return key;
        }

        /** 设置配置标识。 */
        public void setKey(String value) {
            this.key = value;
        }

        private String name;

        /** 获取显示名称。 */
        public String getName() {
            return name;
        }

        /** 设置显示名称。 */
        public void setName(String value) {
            this.name = value;
        }

        private String type;

        /** 获取接收人类型。 */
        public String getType() {
            return type;
        }

        /** 设置接收人类型。 */
        public void setType(String value) {
            this.type = value;
        }

        private String convId;

        /** 获取会话 ID。 */
        public String getConvId() {
            return convId;
        }

        /** 设置会话 ID。 */
        public void setConvId(String value) {
            this.convId = value;
        }

        private boolean enabled = false;

        /** 获取启用状态。 */
        public boolean isEnabled() {
            return enabled;
        }

        /** 设置启用状态。 */
        public void setEnabled(boolean value) {
            this.enabled = value;
        }
    }

    /** WCR 接口地址、鉴权和超时配置。 */
    public static class Wcr {
        private String baseUrl;

        /** 获取接口基础地址。 */
        public String getBaseUrl() {
            return baseUrl;
        }

        /** 设置接口基础地址。 */
        public void setBaseUrl(String value) {
            this.baseUrl = value;
        }

        private String sendPath = "/app-api/wcr/message/send";

        /** 获取发送接口路径。 */
        public String getSendPath() {
            return sendPath;
        }

        /** 设置发送接口路径。 */
        public void setSendPath(String value) {
            this.sendPath = value;
        }

        private String token;

        /** 获取鉴权令牌。 */
        public String getToken() {
            return token;
        }

        /** 设置鉴权令牌。 */
        public void setToken(String value) {
            this.token = value;
        }

        private String tenantId;

        /** 获取租户 ID。 */
        public String getTenantId() {
            return tenantId;
        }

        /** 设置租户 ID。 */
        public void setTenantId(String value) {
            this.tenantId = value;
        }

        private int connectTimeout = 5000;

        /** 获取连接超时毫秒数。 */
        public int getConnectTimeout() {
            return connectTimeout;
        }

        /** 设置连接超时毫秒数。 */
        public void setConnectTimeout(int value) {
            this.connectTimeout = value;
        }

        private int readTimeout = 15000;

        /** 获取读取超时毫秒数。 */
        public int getReadTimeout() {
            return readTimeout;
        }

        /** 设置读取超时毫秒数。 */
        public void setReadTimeout(int value) {
            this.readTimeout = value;
        }
    }
}
