package com.jeesite.modules.cat.service.dispatch;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 承接本实例新建业务及联调任务；不同账号可并行，容量包含等待和执行中的任务。 */
@Component
public class DispatchTestScheduler {
    private static final Logger log = LoggerFactory.getLogger(DispatchTestScheduler.class);
    private static final String ACTOR = "dispatch-test";
    private static final int CAPACITY = 100;
    private final DispatchService service;
    private final DispatchProperties config;
    private final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(2);
    private final Set<Long> tasks = new HashSet<>();
    private boolean closed;

    public DispatchTestScheduler(DispatchService service, DispatchProperties config) {
        this.service = service;
        this.config = config;
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /** 单任务入口复用批量容量预留、提交和调度流程。 */
    public long createAndSchedule(DraftRequest request) {
        return createAndScheduleBatch(Collections.singletonList(request)).get(0);
    }

    /** 先检查整批容量再原子建任务；账号各自调度，同账号由数据库认领锁串行。 */
    public synchronized List<Long> createAndScheduleBatch(List<DraftRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            throw new IllegalArgumentException("requests required");
        }
        if (closed || requests.size() > CAPACITY - tasks.size()) {
            throw new IllegalStateException("local dispatch scheduler unavailable or full");
        }
        List<Long> ids = service.createAndStartBatch(ACTOR, requests);
        tasks.addAll(ids);
        try {
            for (Long id : ids) {
                schedule(id, 0);
            }
        } catch (RuntimeException e) {
            // 持有同一 monitor，已提交的本地回调尚不能发送；移除整批登记并尽力暂停。
            for (Long id : ids) {
                stop(id, e);
            }
            throw new IllegalStateException("taskIds=" + ids + "; scheduling failed; reconcile before retry", e);
        }
        return ids;
    }

    private synchronized boolean registered(long id) {
        return !closed && tasks.contains(id);
    }

    private synchronized void schedule(long id, long delay) {
        if (closed) {
            throw new IllegalStateException("local dispatch scheduler closed");
        }
        executor.schedule(() -> advance(id), delay, TimeUnit.MILLISECONDS);
    }

    private void advance(long id) {
        // 等整批调度登记完成再推进，提交失败或关闭后遗留回调直接退出。
        if (!registered(id)) {
            return;
        }
        try {
            if (!config.isEnabled()) {
                stop(id, new IllegalStateException("dispatch disabled"));
                return;
            }
            Map<String, Object> task = service.detail(ACTOR, id);
            if (!"RUNNING".equals(task.get("status"))) {
                release(id);
                return;
            }
            if (task.get("unknown") instanceof Number && ((Number) task.get("unknown")).longValue() > 0) {
                stop(id, new IllegalStateException("unresolved UNKNOWN delivery"));
                return;
            }
            task = service.sendTestStep(ACTOR, id);
            if (!"RUNNING".equals(task.get("status"))) {
                release(id);
                return;
            }
            // 数据库时间计算延迟；账号忙至少退避一秒，未决认领仍由原 claim 隔离。
            schedule(id, service.testScheduleDelay(ACTOR, id));
        } catch (Exception e) {
            stop(id, e);
        }
    }

    private synchronized void release(long id) {
        tasks.remove(id);
    }

    private void stop(long id, Exception reason) {
        log.error("Local dispatch stopped, taskId={}; manual reconciliation required", id, reason);
        try {
            service.pauseTestTask(ACTOR, id);
        } catch (Exception failure) {
            log.error("Cannot pause local dispatch taskId={}; database state requires manual recovery", id, failure);
        } finally {
            release(id);
        }
    }

    /** 关闭不再接单；暂停已登记任务，不中断正在进行的网关调用。 */
    @PreDestroy
    public void close() {
        Set<Long> snapshot;
        synchronized (this) {
            closed = true;
            executor.shutdown();
            snapshot = new HashSet<>(tasks);
        }
        for (Long id : snapshot) {
            stop(id, new IllegalStateException("application shutting down"));
        }
        // 不持有 monitor 等待，允许执行中的回调完成落库并释放登记。
        try {
            if (!executor.awaitTermination(125, TimeUnit.SECONDS)) {
                log.error("Local dispatch shutdown timed out; in-flight outcomes require manual reconciliation");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.error("Local dispatch shutdown interrupted; in-flight outcomes require manual reconciliation");
        }
    }
}
