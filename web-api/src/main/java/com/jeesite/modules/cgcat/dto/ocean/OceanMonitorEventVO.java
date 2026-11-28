package com.jeesite.modules.cgcat.dto.ocean;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.modules.cat.entity.OceanMonitorEventDO;
import com.jeesite.modules.cat.enums.OceanStatusEnum;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/** 公海流程监控时间线返回对象。 */
@Data
public class OceanMonitorEventVO implements Serializable {

    private static final long serialVersionUID = 1L;

    private Long id;
    private String traceKey;
    private String messageTraceId;
    /** 仅按公海卡片查询时返回：本卡消息、同单其他消息或整单共享事件。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String cardScope;
    private String orderTraceId;
    private String stage;
    private String eventType;
    private String businessStatus;
    private String businessStatusDesc;
    private String beforeSnapshot;
    private String afterSnapshot;
    private String diffSnapshot;
    /** 提交 AI 任务时实际发送的请求内容，供诊断页展开查看。 */
    private String submitContent;
    /** AI 回调的完整请求内容，供诊断页展开查看 aiContent 和静默原因。 */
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

    public static OceanMonitorEventVO from(OceanMonitorEventDO event) {
        return from(event, null);
    }

    /** 以服务端解析的本卡消息追踪 ID 判定归属，不从阶段、时间或业务快照推断。 */
    public static OceanMonitorEventVO from(OceanMonitorEventDO event, String cardMessageTraceId) {
        OceanMonitorEventVO vo = new OceanMonitorEventVO();
        vo.id = event.getId();
        vo.traceKey = event.getTraceKey();
        vo.messageTraceId = event.getMessageTraceId();
        if (cardMessageTraceId != null) {
            if (cardMessageTraceId.equals(vo.messageTraceId)) {
                vo.cardScope = "CURRENT";
            } else if (StringUtils.isBlank(vo.messageTraceId)) {
                vo.cardScope = "ORDER";
            } else {
                vo.cardScope = "RELATED";
            }
        }
        vo.orderTraceId = event.getOrderTraceId();
        vo.stage = event.getStage();
        vo.eventType = event.getEventType();
        vo.businessStatus = event.getBusinessStatus();
        OceanStatusEnum status = OceanStatusEnum.getByStatus(vo.businessStatus);
        vo.businessStatusDesc = status == null ? null : status.getDesc();
        vo.beforeSnapshot = event.getBeforeSnapshot();
        vo.afterSnapshot = event.getAfterSnapshot();
        vo.diffSnapshot = event.getDiffSnapshot();
        vo.submitContent = event.getSubmitContent();
        vo.callbackContent = event.getCallbackContent();
        vo.errorCode = event.getErrorCode();
        vo.errorMessageSafe = event.getErrorMessageSafe();
        vo.aiTaskId = event.getAiTaskId();
        vo.dispatchTaskId = event.getDispatchTaskId();
        vo.remoteTaskId = event.getRemoteTaskId();
        vo.sourceTable = event.getSourceTable();
        vo.sourcePk = event.getSourcePk();
        vo.eventTime = event.getEventTime();
        vo.observedAt = event.getObservedAt();
        vo.afterHash = event.getAfterHash();
        vo.idempotencyKey = event.getIdempotencyKey();
        return vo;
    }
}
