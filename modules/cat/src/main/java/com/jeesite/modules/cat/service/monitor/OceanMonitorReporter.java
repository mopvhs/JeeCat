package com.jeesite.modules.cat.service.monitor;

import com.jeesite.common.codec.Md5Utils;
import com.jeesite.modules.cat.dao.OceanMonitorEventDao;
import com.jeesite.modules.cat.entity.OceanMonitorEventDO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 公海流程监控事件旁路写入器。
 *
 * 业务线程只负责将事件放入有界队列，队列满或监控表写入失败都不会影响业务流程。
 */
@Slf4j
@Component
public class OceanMonitorReporter {

    private static final int QUEUE_CAPACITY = 4096;
    private static final int BATCH_SIZE = 100;

    @Resource
    private OceanMonitorEventDao oceanMonitorEventDao;

    private final ArrayBlockingQueue<OceanMonitorEventDO> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "ocean-monitor-reporter");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong droppedEvents = new AtomicLong();
    private final AtomicLong writeFailures = new AtomicLong();

    @PostConstruct
    public void start() {
        worker.submit(this::drainLoop);
    }

    /**
     * 非阻塞上报。监控自身出现异常时直接丢弃当前事件，不能反向阻塞公海流程。
     */
    public void report(OceanMonitorEventDO event) {
        try {
            if (event == null || event.getTraceKey() == null || event.getStage() == null) {
                return;
            }
            OceanMonitorEventDO normalized = normalize(event);
            if (!queue.offer(normalized)) {
                long dropped = droppedEvents.incrementAndGet();
                if (dropped == 1 || dropped % 1000 == 0) {
                    log.warn("公海监控事件队列已满，已丢弃{}条事件", dropped);
                }
            }
        } catch (RuntimeException e) {
            long dropped = droppedEvents.incrementAndGet();
            if (dropped == 1 || dropped % 1000 == 0) {
                log.warn("公海监控事件组装失败，已丢弃{}条事件", dropped, e);
            }
        }
    }

    public long getDroppedEvents() {
        return droppedEvents.get();
    }

    public long getWriteFailures() {
        return writeFailures.get();
    }

    private OceanMonitorEventDO normalize(OceanMonitorEventDO event) {
        if (event.getObservedAt() == null) {
            event.setObservedAt(new Date());
        }
        if (event.getAfterHash() == null && event.getAfterSnapshot() != null) {
            event.setAfterHash(Md5Utils.md5(event.getAfterSnapshot()));
        }
        if (event.getIdempotencyKey() == null) {
            event.setIdempotencyKey(String.join(":",
                    safe(event.getTraceKey()), safe(event.getStage()), safe(event.getEventType()),
                    safe(event.getBusinessStatus()), safe(event.getSourcePk())));
        }
        if (event.getIdempotencyKey().length() > 191) {
            event.setIdempotencyKey("md5:" + Md5Utils.md5(event.getIdempotencyKey()));
        }
        return event;
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private void drainLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                OceanMonitorEventDO first = queue.poll(1, TimeUnit.SECONDS);
                if (first == null) {
                    continue;
                }
                List<OceanMonitorEventDO> batch = new ArrayList<>(BATCH_SIZE);
                batch.add(first);
                queue.drainTo(batch, BATCH_SIZE - 1);
                try {
                    oceanMonitorEventDao.batchInsert(batch);
                } catch (RuntimeException e) {
                    long failures = writeFailures.incrementAndGet();
                    if (failures == 1 || failures % 100 == 0) {
                        log.error("公海监控事件写入失败，已丢弃{}个事件", batch.size(), e);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.error("公海监控事件消费线程异常", e);
            }
        }
    }

    @PreDestroy
    public void stop() {
        worker.shutdownNow();
    }
}
