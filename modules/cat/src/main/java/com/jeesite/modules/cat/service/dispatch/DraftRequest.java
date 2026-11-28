package com.jeesite.modules.cat.service.dispatch;

import java.util.List;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

/**
 * 发单草稿请求，包含消息和接收人；发送间隔由服务端统一定义。
 */
@Data
public class DraftRequest {
    private String name;
    private String accountKey;
    private List<String> recipientKeys;
    private List<Message> messages;

    /** 仅保留旧调用编译兼容；忽略入参，发送间隔由服务端统一定义。 */
    @Deprecated
    @JsonIgnore
    public void setMessageIntervalMinMs(int ignored) {
        // 不保存或使用旧间隔。
    }

    /** 仅保留旧调用编译兼容；忽略入参，发送间隔由服务端统一定义。 */
    @Deprecated
    @JsonIgnore
    public void setMessageIntervalMaxMs(int ignored) {
        // 不保存或使用旧间隔。
    }

    /** 仅保留旧调用编译兼容；忽略入参，发送间隔由服务端统一定义。 */
    @Deprecated
    @JsonIgnore
    public void setRecipientIntervalMinMs(int ignored) {
        // 不保存或使用旧间隔。
    }

    /** 仅保留旧调用编译兼容；忽略入参，发送间隔由服务端统一定义。 */
    @Deprecated
    @JsonIgnore
    public void setRecipientIntervalMaxMs(int ignored) {
        // 不保存或使用旧间隔。
    }

    /**
     * 草稿中的单条文本或图片消息。
     */
    @Data
    public static class Message {
        private String type;
        private String content;
    }
}
