package com.jeesite.modules.cat.service.dispatch;

import com.xxl.job.core.handler.IJobHandler;
import com.xxl.job.core.handler.annotation.XxlJob;
import org.springframework.stereotype.Component;

/**
 * 发单调度入口，需在 XXL 管理端手动注册，不自动安装调度。
 */
@Component
public class DispatchTickJob extends IJobHandler {
    private final DispatchService service;

    /**
     * 注入发单服务。
     */
    public DispatchTickJob(DispatchService service) {
        this.service = service;
    }

    /**
     * 执行一轮账号发单扫描。
     */
    @Override
    @XxlJob("maocheDispatchTick")
    public void execute() {
        service.tick();
    }
}
