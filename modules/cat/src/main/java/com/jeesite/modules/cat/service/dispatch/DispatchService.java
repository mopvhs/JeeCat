package com.jeesite.modules.cat.service.dispatch;

import java.net.URI;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

import com.jeesite.common.utils.JsonUtils;
import com.jeesite.modules.cat.dao.DispatchDao;
import com.jeesite.modules.cat.entity.DispatchTaskDO;
import com.jeesite.modules.cat.entity.OceanMonitorEventDO;
import com.jeesite.modules.cat.service.monitor.OceanMonitorReporter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 持久化发单服务；失联或超时的发送认领不会自动重放。
 */
@Service
public class DispatchService {
    private final DispatchDao db;
    private final TransactionTemplate tx;
    private final DispatchProperties config;
    private final WcrMessageClient client;

    @Autowired(required = false)
    private OceanMonitorReporter oceanMonitorReporter;

    /**
     * 创建发单服务并配置事务执行器。
     */
    public DispatchService(
            DispatchDao db,
            org.springframework.transaction.PlatformTransactionManager manager,
            DispatchProperties config,
            WcrMessageClient client) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.config = config;
        this.client = client;
    }

    private void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }

    private long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private Map<String, Object> owned(String actor, long id) {
        return owned(actor, id, false);
    }

    private Map<String, Object> owned(String actor, long id, boolean includeSystem) {
        require(actor != null && !actor.trim().isEmpty(), "actor required");
        List<Map<String, Object>> rows =
                db.lockOwnedTask(id, actor, includeSystem);
        require(rows.size() == 1, "task not found");
        return rows.get(0);
    }

    private DispatchProperties.Account account(String key) {
        Set<String> senders = new HashSet<>();
        Set<String> keys = new HashSet<>();
        List<DispatchProperties.Account> accounts = config.getAccounts();
        for (DispatchProperties.Account a : accounts) {
            require(canonicalId(a.getWecomId()), "wecomId must be a canonical positive Long");
            require(
                    senders.add(a.getWecomId()) && keys.add(a.getKey()), "duplicate account configuration");
            Set<String> conversations = new HashSet<>();
            for (DispatchProperties.Recipient recipient : a.getRecipients()) {
                require(canonicalId(recipient.getConvId()), "convId must be a canonical positive Long");
                require(conversations.add(recipient.getConvId()), "duplicate recipient conversation");
            }
        }
        return accounts.stream()
                .filter(a -> Objects.equals(a.getKey(), key))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("account not configured"));
    }

    private boolean canonicalId(String value) {
        try {
            long id = Long.parseLong(value);
            return id > 0 && Long.toString(id).equals(value);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private void validate(DraftRequest r) {
        require(r != null, "request required");
        require(
                r.getName() != null && !r.getName().trim().isEmpty() && r.getName().length() <= 128,
                "invalid name");
        DispatchProperties.Account selected = account(r.getAccountKey());
        require(
                selected.getKey() != null
                        && selected.getKey().length() <= 128
                        && selected.getWecomId() != null
                        && !selected.getWecomId().trim().isEmpty(),
                "invalid account config");
        require(
                config.getAccounts().stream()
                        .filter(a -> Objects.equals(a.getWecomId(), selected.getWecomId()))
                        .count()
                        == 1,
                "duplicate wecomId aliases not allowed");
        require(
                r.getRecipientKeys() != null
                        && !r.getRecipientKeys().isEmpty()
                        && r.getRecipientKeys().size() <= 500,
                "1..500 recipients required");
        require(
                new HashSet<>(r.getRecipientKeys()).size() == r.getRecipientKeys().size(),
                "duplicate recipients");
        require(
                r.getMessages() != null && !r.getMessages().isEmpty() && r.getMessages().size() <= 100,
                "1..100 messages required");
        for (DraftRequest.Message m : r.getMessages()) {
            require(
                    m != null && ("TEXT".equals(m.getType()) || "IMAGE".equals(m.getType())),
                    "invalid message type");
            require(
                    m.getContent() != null
                            && !m.getContent().trim().isEmpty()
                            && m.getContent().length() <= 10000,
                    "invalid content");
            if ("IMAGE".equals(m.getType())) {
                URI u = URI.create(m.getContent());
                require(
                        m.getContent().length() <= 2048
                                && ("https".equalsIgnoreCase(u.getScheme())
                                || "http".equalsIgnoreCase(u.getScheme()))
                                && u.getHost() != null
                                && u.getUserInfo() == null,
                        "invalid image URL");
            }
        }
    }

    /**
     * 校验请求并创建草稿及消息、接收人快照。
     */
    public long create(String actor, DraftRequest r) {
        return tx.execute(
                s -> {
                    require(
                            actor != null && !actor.trim().isEmpty() && actor.length() <= 64, "invalid actor");
                    validate(r);
                    db.insertDraft(draft(null, actor, r));
                    long id = db.lastInsertedTaskId();
                    children(id, r);
                    return id;
                });
    }

    /** 本地调度失败或关闭时只暂停指定归属任务，不覆盖终态。 */
    public void pauseTestTask(String actor, long id) {
        tx.execute(s -> {
            owned(actor, id);
            db.pauseRunningTask(id);
            return null;
        });
    }

    /** 根据账号 next_at 和跨任务间隔计算相对等待，避免应用与数据库时钟偏差。 */
    public long testScheduleDelay(String actor, long id) {
        return tx.execute(s -> {
            Map<String, Object> task = owned(actor, id);
            List<Map<String, Object>> rows = db.findAccountSchedule((String) task.get("wecom_id"));
            if (rows.isEmpty()) {
                return 1000L;
            }
            Map<String, Object> account = rows.get(0);
            long next = number(account, "next_at");
            if (!Objects.equals(account.get("task_id"), task.get("id")) && account.get("switch_next_at") != null) {
                next = Math.max(next, number(account, "switch_next_at"));
            }
            return Math.max(1000L, next - db.databaseTimeMillis());
        });
    }

    /** 整批任务独立事务提交后才返回，避免调度线程读取到未提交任务。 */
    public List<Long> createAndStartBatch(String actor, List<DraftRequest> requests) {
        require(requests != null && !requests.isEmpty(), "requests required");
        TransactionTemplate batchTx = new TransactionTemplate(tx.getTransactionManager());
        batchTx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return batchTx.execute(status -> {
            List<Long> ids = new ArrayList<>();
            for (DraftRequest request : requests) {
                // 内层 REQUIRED 加入整批事务，任一账号校验或落库失败均回滚。
                ids.add(createAndStart(actor, request));
            }
            return ids;
        });
    }

    /** 原子创建并启动真实发送任务；由调用方安排调度，不在请求中发送。 */
    public long createAndStart(String actor, DraftRequest request) {
        require(config.isEnabled(), "dispatch disabled: enable DispatchProperties before submitting");
        client.validateConfiguration();
        // 内层 TransactionTemplate 使用 REQUIRED，启动失败时连同草稿一起回滚。
        return tx.execute(status -> {
            long id = create(actor, request);
            return action(actor, id, "start");
        });
    }

    /**
     * 更新当前用户的草稿及其消息、接收人。
     */
    public void update(String actor, long id, DraftRequest r) {
        tx.execute(
                s -> {
                    Map<String, Object> t = owned(actor, id);
                    require("DRAFT".equals(t.get("status")), "draft only");
                    validate(r);
                    db.updateDraft(draft(id, actor, r));
                    db.deleteMessages(id);
                    db.deleteRecipients(id);
                    children(id, r);
                    return null;
                });
    }

    // 草稿写入使用明确实体，不携带框架审计列或其他表字段。
    private DispatchTaskDO draft(Long id, String actor, DraftRequest request) {
        DispatchTaskDO task = new DispatchTaskDO();
        task.setIid(id);
        task.setActorId(actor);
        task.setName(request.getName());
        task.setAccountKey(request.getAccountKey());
        return task;
    }

    private void children(long id, DraftRequest r) {
        // 发送账号和接收人使用同一次配置快照落库。
        DispatchProperties.Account a = account(r.getAccountKey());
        db.updateSender(a.getWecomId(), id);
        int pos = 0;
        for (DraftRequest.Message m : r.getMessages()) {
            db.insertMessage(id, pos++, m.getType(), m.getContent());
        }
        pos = 0;
        for (String key : r.getRecipientKeys()) {
            DispatchProperties.Recipient recipient =
                    a.getRecipients().stream()
                            .filter(v -> Objects.equals(key, v.getKey()) && v.isEnabled())
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("recipient unavailable"));
            require(
                    key != null
                            && key.length() <= 128
                            && recipient.getName() != null
                            && recipient.getName().length() <= 128
                            && recipient.getType() != null
                            && recipient.getType().length() <= 32
                            && recipient.getConvId() != null
                            && !recipient.getConvId().trim().isEmpty()
                            && recipient.getConvId().length() <= 256,
                    "invalid recipient configuration");
            db.insertRecipient(
                    id,
                    pos++,
                    key,
                    recipient.getName(),
                    recipient.getType(),
                    recipient.getConvId());
        }
    }

    /**
     * 执行复制、启动、暂停、恢复或取消操作。
     */
    public long action(String actor, long id, String action) {
        return action(actor, id, action, false);
    }

    /** 执行任务操作；管理员可操作系统自动生成的业务发单任务。 */
    public long action(String actor, long id, String action, boolean includeSystem) {
        return tx.execute(
                s -> {
                    Map<String, Object> t = owned(actor, id, includeSystem);
                    String state = (String) t.get("status");
                    if ("copy".equals(action)) {
                        db.copyDraft(id);
                        long copy = db.lastInsertedTaskId();
                        db.copyMessages(copy, id);
                        db.copyRecipients(copy, id);
                        return copy;
                    }
                    String target;
                    // 按当前任务状态校验迁移，终态不再恢复发送。
                    switch (action) {
                        case "start":
                            if ("RUNNING".equals(state)) {
                                return id;
                            }
                            require("DRAFT".equals(state), "draft only");
                            require(config.isEnabled(), "dispatch disabled");
                            DispatchProperties.Account a = account((String) t.get("account_key"));
                            List<Map<String, Object>> rs =
                                    db.findRecipients(id);
                            require(!rs.isEmpty(), "no recipients");
                            for (Map<String, Object> r : rs) {
                                require(
                                        a.getRecipients().stream()
                                                .anyMatch(
                                                        v ->
                                                                v.isEnabled()
                                                                        && Objects.equals(v.getKey(), r.get("recipient_key"))
                                                                        && Objects.equals(v.getConvId(), r.get("conv_id"))),
                                        "recipient config changed");
                            }
                            db.createDeliveries(id);
                            target = "RUNNING";
                            break;
                        case "pause":
                            require("RUNNING".equals(state), "running only");
                            target = "PAUSED";
                            break;
                        case "resume":
                            require("PAUSED".equals(state), "paused only");
                            require(config.isEnabled(), "dispatch disabled");
                            require(
                                    db.countUnresolvedDeliveries(id)
                                            == 0,
                                    "unresolved send; cancel and create a new task after manual reconciliation");
                            target = "RUNNING";
                            break;
                        case "cancel":
                            require(!"COMPLETED".equals(state) && !"CANCELLED".equals(state), "terminal task");
                            target = "CANCELLED";
                            db.cancelPendingDeliveries(id);
                            break;
                        default:
                            throw new IllegalArgumentException("invalid action");
                    }
                    db.updateTaskStatus(target, id);
                    return id;
                });
    }

    /**
     * 分页查询当前用户的任务及进度。
     */
    public List<Map<String, Object>> list(String actor, int offset, int limit) {
        return list(actor, false, offset, limit);
    }

    /** 分页查询当前用户可见任务；管理员可额外查看系统自动任务。 */
    public List<Map<String, Object>> list(String actor, boolean includeSystem, int offset, int limit) {
        require(actor != null && !actor.isEmpty(), "actor required");
        List<Map<String, Object>> tasks =
                db.findActorTasks(actor, includeSystem, Math.max(1, Math.min(100, limit)), Math.max(0, offset));
        fillPageProgress(tasks);
        return tasks;
    }

    /** 仅批量统计当前页任务，避免每条任务分别查询进度和接收人。 */
    private void fillPageProgress(List<Map<String, Object>> tasks) {
        if (tasks.isEmpty()) {
            return;
        }
        List<Long> taskIds = new ArrayList<>(tasks.size());
        Map<Long, Map<String, Object>> tasksById = new HashMap<>();
        for (Map<String, Object> task : tasks) {
            long taskId = number(task, "id");
            taskIds.add(taskId);
            tasksById.put(taskId, task);
            // 草稿或尚无已处理接收人的任务仍返回零；无账号记录时保留空时间。
            task.put("recipients_processed", 0L);
            task.putIfAbsent("next_at", null);
        }
        for (Map<String, Object> counts : db.deliveryProgressByTaskIds(taskIds)) {
            long taskId = number(counts, "task_id");
            counts.remove("task_id");
            tasksById.get(taskId).putAll(counts);
        }
        for (Map<String, Object> counts : db.countProcessedRecipientsByTaskIds(taskIds)) {
            tasksById.get(number(counts, "task_id"))
                    .put("recipients_processed", counts.get("recipients_processed"));
        }
    }

    /** 查询当前用户可见任务总数。 */
    public long count(String actor, boolean includeSystem) {
        require(actor != null && !actor.isEmpty(), "actor required");
        Long count = db.countActorTasks(actor, includeSystem);
        return count == null ? 0L : count;
    }

    /**
     * 查询当前用户的任务详情及进度。
     */
    public Map<String, Object> detail(String actor, long id) {
        return detail(actor, id, false);
    }

    /** 查询当前用户可见任务详情；管理员可额外查看系统自动任务。 */
    public Map<String, Object> detail(String actor, long id, boolean includeSystem) {
        return tx.execute(s -> progress(owned(actor, id, includeSystem)));
    }

    private Map<String, Object> progress(Map<String, Object> task) {
        Map<String, Object> counts =
                db.deliveryProgress(((Number) task.get("id")).longValue());
        task.putAll(counts);
        task.put(
                "recipients_processed",
                db.countProcessedRecipients(((Number) task.get("id")).longValue()));
        List<Map<String, Object>> accountRows =
                db.findAccountSchedule((String) task.get("wecom_id"));
        task.put("next_at", accountRows.isEmpty() ? null : accountRows.get(0).get("next_at"));
        return task;
    }

    // 使用固定业务查询，表名不参与 SQL 拼接。
    private List<Map<String, Object>> pageChildren(String table, Long taskId, int limit, int offset) {
        switch (table) {
            case "message": return db.pageMessages(taskId, limit, offset);
            case "recipient": return db.pageRecipients(taskId, limit, offset);
            case "delivery": return db.pageDeliveries(taskId, limit, offset);
            case "attempt": return db.pageAttempts(taskId, limit, offset);
            default: throw new IllegalArgumentException("invalid child type");
        }
    }

    private List<Map<String, Object>> rows(
            String table, String actor, long id, int offset, int limit) {
        return rows(table, actor, id, false, offset, limit);
    }

    private List<Map<String, Object>> rows(
            String table, String actor, long id, boolean includeSystem, int offset, int limit) {
        return tx.execute(
                s -> {
                    owned(actor, id, includeSystem);
                    return pageChildren(table, id, Math.max(1, Math.min(500, limit)), Math.max(0, offset));
                });
    }

    /**
     * 分页查询任务消息。
     */
    public List<Map<String, Object>> messages(String actor, long id, int offset, int limit) {
        return messages(actor, id, false, offset, limit);
    }

    public List<Map<String, Object>> messages(String actor, long id, boolean includeSystem, int offset, int limit) {
        return rows("message", actor, id, includeSystem, offset, limit);
    }

    /**
     * 分页查询任务接收人。
     */
    public List<Map<String, Object>> recipients(String actor, long id, int offset, int limit) {
        return recipients(actor, id, false, offset, limit);
    }

    public List<Map<String, Object>> recipients(String actor, long id, boolean includeSystem, int offset, int limit) {
        return rows("recipient", actor, id, includeSystem, offset, limit);
    }

    /**
     * 分页查询任务投递记录。
     */
    public List<Map<String, Object>> deliveries(String actor, long id, int offset, int limit) {
        return deliveries(actor, id, false, offset, limit);
    }

    public List<Map<String, Object>> deliveries(String actor, long id, boolean includeSystem, int offset, int limit) {
        return rows("delivery", actor, id, includeSystem, offset, limit);
    }

    /**
     * 分页查询任务发送尝试。
     */
    public List<Map<String, Object>> attempts(String actor, long id, int offset, int limit) {
        return attempts(actor, id, false, offset, limit);
    }

    public List<Map<String, Object>> attempts(String actor, long id, boolean includeSystem, int offset, int limit) {
        return rows("attempt", actor, id, includeSystem, offset, limit);
    }

    /**
     * 逐账号认领待发消息，在事务外发送并落库结果。
     */
    public void tick() {
        if (!config.isEnabled()) {
            return;
        }
        for (DispatchProperties.Account a : config.getAccounts()) {
            Map<String, Object> claim = tx.execute(s -> claim(a.getKey()));
            if (claim == null) {
                continue;
            }
            reportDispatchEvent(claim, "STARTED", null, null);
            WcrMessageClient.SendResult result = null;
            Exception sendException = null;
            try {
                if (config.isEnabled()) {
                    result =
                            client.send(
                                    (String) claim.get("wecom_id"),
                                    (String) claim.get("conv_id"),
                                    (String) claim.get("type"),
                                    (String) claim.get("content"),
                                    "cat-dispatch:" + claim.get("id"));
                }
            } catch (Exception e) {
                // 发送结果不确定，按 UNKNOWN 处理，不自动重试。
                sendException = e;
            }
            reportDispatchEvent(claim, "RESULT", result, sendException);
            final WcrMessageClient.SendResult sent = result;
            tx.execute(
                    s -> {
                        finish(claim, sent);
                        return null;
                    });
        }
    }

    /** 仅启动或继续当前用户指定任务，一次最多发送一条，不恢复暂停任务。 */
    public Map<String, Object> sendTestStep(String actor, long id) {
        require(config.isEnabled(), "dispatch disabled");
        action(actor, id, "start");
        String accountKey = (String) detail(actor, id).get("account_key");
        Map<String, Object> claim = tx.execute(s -> {
            require(config.isEnabled(), "dispatch disabled");
            return claim(accountKey, id, actor);
        });
        if (claim != null) {
            reportDispatchEvent(claim, "STARTED", null, null);
            WcrMessageClient.SendResult result = null;
            Exception sendException = null;
            try {
                if (config.isEnabled()) {
                    result = client.send((String) claim.get("wecom_id"),
                            (String) claim.get("conv_id"), (String) claim.get("type"),
                            (String) claim.get("content"), "cat-dispatch:" + claim.get("id"));
                }
            } catch (Exception e) {
                // 不确定结果由 finish 隔离，禁止自动重试。
                sendException = e;
            }
            reportDispatchEvent(claim, "RESULT", result, sendException);
            final WcrMessageClient.SendResult sent = result;
            tx.execute(s -> {
                finish(claim, sent);
                return null;
            });
        }
        return detail(actor, id);
    }

    private Map<String, Object> claim(String account) {
        return claim(account, null, null);
    }

    private Map<String, Object> claim(String account, Long taskId, String actor) {
        // 认领与完成均先锁账号，再锁任务，保持锁顺序一致。
        String sender = account(account).getWecomId();
        db.ensureAccount(sender);
        Map<String, Object> lock =
                db.lockAccount(sender);
        long now = db.databaseTimeMillis();
        if (lock.get("token") != null) {
            if ((taskId == null || taskId.longValue() == number(lock, "task_id"))
                    && now - number(lock, "claimed_at") > 300000) {
                db.pauseRunningTask(((Number) lock.get("task_id")).longValue());
                db.markSendingUnknown(((Number) lock.get("delivery_id")).longValue());
                db.abandonAttempt((String) lock.get("token"));
            }
            // 未决认领隔离整个账号，等待人工核对，不自动释放或重发。
            return null;
        }
        if (number(lock, "next_at") > now) {
            return null;
        }
        List<Map<String, Object>> tasks =
                taskId == null ? db.lockFirstRunningTask(account)
                        : db.lockRunningTestTask(account, taskId, actor);
        if (tasks.isEmpty()) {
            return null;
        }
        Map<String, Object> t = tasks.get(0);
        if (taskId != null && db.countUnresolvedDeliveries(taskId) > 0) {
            // 手动入口不越过未决发送，即使任务状态被外部修改也不重放。
            return null;
        }
        if (!Objects.equals(lock.get("task_id"), t.get("id")) && number(lock, "switch_next_at") > now) {
            return null;
        }
        if (!Objects.equals(sender, t.get("wecom_id"))) {
            db.pauseTask(((Number) t.get("id")).longValue());
            return null;
        }
        List<Map<String, Object>> rows =
                db.lockFirstPendingDelivery(((Number) t.get("id")).longValue());
        if (rows.isEmpty()) {
            db.completeTask(((Number) t.get("id")).longValue());
            return null;
        }
        Map<String, Object> c = rows.get(0);
        DispatchProperties.Account configured = account(account);
        boolean allowed =
                configured.getRecipients() != null
                        && configured.getRecipients().stream()
                        .anyMatch(v -> v.isEnabled() && Objects.equals(v.getConvId(), c.get("conv_id")));
        if (!allowed
                || config.getAccounts().stream()
                .filter(v -> Objects.equals(v.getWecomId(), configured.getWecomId()))
                .count()
                != 1) {
            db.pauseRunningTask(((Number) t.get("id")).longValue());
            return null;
        }
        String token = UUID.randomUUID().toString();
        c.put("token", token);
        c.put("account_key", sender);
        c.put("wecom_id", sender);
        db.claimDelivery(token, ((Number) c.get("id")).longValue());
        db.claimAccount(
                token,
                now,
                ((Number) c.get("task_id")).longValue(),
                ((Number) c.get("id")).longValue(),
                sender);
        db.insertAttempt(((Number) c.get("task_id")).longValue(), ((Number) c.get("id")).longValue(), token);
        return c;
    }

    private void finish(Map<String, Object> c, WcrMessageClient.SendResult r) {
        Map<String, Object> lock =
                db.lockAccount((String) c.get("account_key"));
        if (!Objects.equals(lock.get("token"), c.get("token"))) {
            return;
        }
        db.lockTask(((Number) c.get("task_id")).longValue());
        // 超时后已隔离的认领不能被迟到的发送结果重新确认。
        String deliveryState =
                db.findDeliveryStatus(((Number) c.get("id")).longValue());
        if (!"SENDING".equals(deliveryState)) {
            return;
        }
        String outcome = r == null ? "UNKNOWN" : String.valueOf(r.getOutcome());
        String state =
                "ACCEPTED".equals(outcome)
                        ? "ACCEPTED"
                        : ("FAILED".equals(outcome) || "ACCOUNT_ERROR".equals(outcome)) ? "FAILED" : "UNKNOWN";
        if ("ACCOUNT_ERROR".equals(outcome)) {
            db.pauseRunningTask(((Number) c.get("task_id")).longValue());
        }
        db.finishAttempt(
                outcome,
                r == null ? null : r.getTaskId(),
                r == null ? null : r.getCode(),
                r == null ? null : r.getMessage(),
                r == null ? null : r.getResponseSummary(),
                (String) c.get("token"));
        db.finishDelivery(state, ((Number) c.get("id")).longValue(), (String) c.get("token"));
        // UNKNOWN 暂停任务并保留账号认领，避免不确定结果被重复发送。
        if ("UNKNOWN".equals(state)) {
            db.pauseRunningTask(((Number) c.get("task_id")).longValue());
            return;
        }
        List<Map<String, Object>> next =
                db.findNextRecipient(((Number) c.get("task_id")).longValue());
        boolean same =
                !next.isEmpty() && Objects.equals(next.get(0).get("recipient_id"), c.get("recipient_id"));
        // 始终使用统一间隔（含上下界），旧草稿、复制及运行中任务的历史快照不参与调度。
        long min = same ? DispatchProperties.MESSAGE_INTERVAL_MIN_MS : DispatchProperties.RECIPIENT_INTERVAL_MIN_MS,
                max = same ? DispatchProperties.MESSAGE_INTERVAL_MAX_MS : DispatchProperties.RECIPIENT_INTERVAL_MAX_MS;
        long delay = ThreadLocalRandom.current().nextLong(min, max + 1);
        // 同接收人连续发送时，另采样跨任务切换所需的接收人间隔。
        long switchDelay =
                same
                        ? ThreadLocalRandom.current()
                        .nextLong(DispatchProperties.RECIPIENT_INTERVAL_MIN_MS, DispatchProperties.RECIPIENT_INTERVAL_MAX_MS + 1)
                        : delay;
        db.releaseAccount(delay, switchDelay, (String) c.get("account_key"), (String) c.get("token"));
        if (next.isEmpty()) {
            db.completeRunningTask(((Number) c.get("task_id")).longValue());
        }
    }

    private void reportDispatchEvent(Map<String, Object> claim,
                                     String eventType,
                                     WcrMessageClient.SendResult result,
                                     Exception exception) {
        if (oceanMonitorReporter == null || claim == null) {
            return;
        }
        String taskId = String.valueOf(claim.get("task_id"));
        String deliveryId = String.valueOf(claim.get("id"));
        String outcome = result == null ? (exception == null ? null : "UNKNOWN") : result.getOutcome();
        Map<String, Object> snapshot = new HashMap<>();
        snapshot.put("taskId", taskId);
        snapshot.put("deliveryId", deliveryId);
        snapshot.put("seq", claim.get("seq"));
        snapshot.put("type", claim.get("type"));
        snapshot.put("convIdHash", claim.get("conv_id") == null ? null : claim.get("conv_id").hashCode());
        snapshot.put("outcome", outcome);
        oceanMonitorReporter.report(OceanMonitorEventDO.builder()
                .traceKey("dispatch_delivery:" + deliveryId)
                .stage("DELIVERY")
                .eventType(eventType)
                .businessStatus(outcome)
                .afterSnapshot(JsonUtils.toJSONString(snapshot))
                .errorCode(exception == null ? (result == null ? null : result.getCode()) : "DELIVERY_EXCEPTION")
                .errorMessageSafe(exception == null ? (result == null ? null : result.getMessage()) : exception.getClass().getSimpleName())
                .dispatchTaskId(taskId)
                .remoteTaskId(result == null ? null : result.getTaskId())
                .sourceTable("maoche_dispatch_delivery")
                .sourcePk(deliveryId)
                .idempotencyKey("delivery:" + deliveryId + ":" + eventType + ":" + outcome)
                .build());
    }
}
