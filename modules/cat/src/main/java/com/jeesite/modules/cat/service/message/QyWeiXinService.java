package com.jeesite.modules.cat.service.message;

import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.service.dispatch.DispatchProperties;
import com.jeesite.modules.cat.service.dispatch.DispatchTestScheduler;
import com.jeesite.modules.cat.service.dispatch.DraftRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 企业微信图文发送入口：每个账号向自己的启用群创建任务，不同账号独立调度。 */
@Slf4j
@Component
public class QyWeiXinService {
    @Resource
    private DispatchProperties dispatchProperties;

    @Resource
    private DispatchTestScheduler dispatchTestScheduler;

    /** 文本异步入队；成功仅代表已创建任务，不代表网关受理或送达。 */
    public Result<String> sendText(String text) {
        return sendMessages(Collections.singletonList(message("TEXT", text)));
    }

    /** 图片 URL 异步入队，由发单网关处理图片，不再本地下载和转 Base64。 */
    public Result<String> sendImage(String img) {
        return sendMessages(Collections.singletonList(message("IMAGE", img)));
    }

    /** 一组图文为每个账号创建一个任务，保持图片在前、文案在后的顺序。 */
    public Result<String> sendImageText(String img, String text) {
        List<DraftRequest.Message> messages = new ArrayList<>();
        if (StringUtils.isNotBlank(img)) {
            messages.add(message("IMAGE", img));
        }
        if (StringUtils.isNotBlank(text)) {
            messages.add(message("TEXT", text));
        }
        return sendMessages(messages);
    }

    private DraftRequest.Message message(String type, String content) {
        DraftRequest.Message message = new DraftRequest.Message();
        message.setType(type);
        message.setContent(content);
        return message;
    }

    /** 为全部有启用群的账号批量建任务；跨账号并行，同账号遵守发送间隔。 */
    public Result<String> sendMessages(List<DraftRequest.Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return Result.ERROR(500, "消息内容不能为空");
        }
        for (DraftRequest.Message message : messages) {
            if (message == null || StringUtils.isBlank(message.getContent())
                    || !("TEXT".equals(message.getType()) || "IMAGE".equals(message.getType()))) {
                return Result.ERROR(500, "消息类型或内容无效");
            }
        }
        if (!dispatchProperties.isEnabled()) {
            return Result.ERROR(500, "发单服务未启用");
        }
        try {
            List<DispatchProperties.Account> accounts = dispatchProperties.getAccounts();
            if (accounts == null || accounts.isEmpty()) {
                return Result.ERROR(500, "未配置发送账号");
            }
            List<DraftRequest> requests = new ArrayList<>();
            List<String> skippedAccounts = new ArrayList<>();
            for (DispatchProperties.Account account : accounts) {
                if (account == null) {
                    return Result.ERROR(500, "发送账号配置无效");
                }
                List<String> recipients = new ArrayList<>();
                if (account.getRecipients() != null) {
                    for (DispatchProperties.Recipient recipient : account.getRecipients()) {
                        if (recipient != null && recipient.isEnabled() && "GROUP".equals(recipient.getType())) {
                            recipients.add(recipient.getKey());
                        }
                    }
                }
                if (recipients.isEmpty()) {
                    skippedAccounts.add(account.getKey());
                    continue;
                }
                DraftRequest request = new DraftRequest();
                request.setName("业务群发-图文");
                request.setAccountKey(account.getKey());
                request.setRecipientKeys(recipients);
                // 每个账号保存独立消息快照，顺序与本次业务消息一致。
                List<DraftRequest.Message> snapshot = new ArrayList<>();
                for (DraftRequest.Message item : messages) {
                    snapshot.add(message(item.getType(), item.getContent()));
                }
                request.setMessages(snapshot);
                requests.add(request);
            }
            if (requests.isEmpty()) {
                return Result.ERROR(500, "没有已启用的接收群");
            }
            List<Long> taskIds = dispatchTestScheduler.createAndScheduleBatch(requests);
            String taskResult = taskIds.size() == 1 ? "taskId=" + taskIds.get(0) : "taskIds=" + taskIds;
            String skipped = skippedAccounts.isEmpty() ? "" : "; skippedAccountKeys=" + skippedAccounts;
            return Result.OK(taskResult + "; queued=true" + skipped + "; 已入队，非已送达");
        } catch (RuntimeException e) {
            log.error("业务群发任务提交失败，需核对任务状态后再重试", e);
            return Result.ERROR(500, "任务提交失败，请核对任务状态，勿自动重复提交");
        }
    }
}
