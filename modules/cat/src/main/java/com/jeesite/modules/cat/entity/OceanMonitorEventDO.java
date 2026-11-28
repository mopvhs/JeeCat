package com.jeesite.modules.cat.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.Date;

/** 车单旁路监控事件，保存状态摘要以及 AI 提交、回调原文。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OceanMonitorEventDO implements Serializable {

    private static final long serialVersionUID = 1L;

    private Long id;
    private String traceKey;
    private String messageTraceId;
    private String orderTraceId;
    private String stage;
    private String eventType;
    private String businessStatus;
    private String beforeSnapshot;
    private String afterSnapshot;
    private String diffSnapshot;
    /** 提交 AI 任务时实际发送的请求内容，仅提交节点有值，便于诊断页核对。 */
    private String submitContent;
    /** AI 回调的完整请求内容，包含每条消息的 aiContent，便于诊断页核对回调结果。 */
    private String callbackContent;
    private String errorCode;
    private String errorMessageSafe;
    private String aiTaskId;
    private String dispatchTaskId;
    private String remoteTaskId;
    private String sourceTable;
    private String sourcePk;
    private Date eventTime;
    private Date observedAt;
    private String afterHash;
    private String idempotencyKey;
}
