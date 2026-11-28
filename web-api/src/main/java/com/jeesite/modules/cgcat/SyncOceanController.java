package com.jeesite.modules.cgcat;

import com.jeesite.modules.cat.service.dispatch.DraftRequest;

import com.alibaba.fastjson.JSONObject;
import com.jeesite.common.codec.Md5Utils;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.utils.JsonUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.cache.CacheService;
import com.jeesite.modules.cat.dao.MaocheRobotCrawlerMessageDao;
import com.jeesite.modules.cat.dao.MaocheRobotCrawlerMessageSyncDao;
import com.jeesite.modules.cat.entity.MaocheRobotCrawlerMessageDO;
import com.jeesite.modules.cat.entity.MaocheRobotCrawlerMessageSyncDO;
import com.jeesite.modules.cat.entity.OceanMonitorEventDO;
import com.jeesite.modules.cat.enums.ElasticSearchIndexEnum;
import com.jeesite.modules.cat.enums.OceanStatusEnum;
import com.jeesite.modules.cat.es.config.es7.ElasticSearch7Service;
import com.jeesite.modules.cat.service.FlameHttpService;
import com.jeesite.modules.cat.service.MaocheRobotCrawlerMessageSyncService;
import com.jeesite.modules.cat.service.cg.ocean.dto.AIMessage;
import com.jeesite.modules.cat.service.cg.ocean.dto.AIMessageInfo;
import com.jeesite.modules.cat.service.cg.third.WechatRobotAdapter;
import com.jeesite.modules.cat.service.es.OceanEsService;
import com.jeesite.modules.cat.service.message.QyWeiXinService;
import com.jeesite.modules.cat.service.monitor.OceanMonitorReporter;
import com.jeesite.modules.cat.service.monitor.OceanFailureReason;
import com.jeesite.modules.cat.service.stage.cg.ocean.AbstraOceanStage;
import com.jeesite.modules.cat.service.stage.cg.ocean.helper.OceanContentHelper;
import com.jeesite.modules.cat.service.stage.cg.ocean.helper.OceanMonitorHelper;
import com.jeesite.modules.cat.service.stage.cg.ocean.v2.AbstraUpOceanStage;
import com.jeesite.modules.cat.service.stage.cg.ocean.v2.OceanUpContext;
import com.jeesite.modules.cat.service.stage.cg.ocean.v2.OceanUpStage;
import com.jeesite.modules.cat.service.toolbox.CommandService;
import com.jeesite.modules.cgcat.dto.ocean.SyncOceanMsgVO;
import io.netty.util.concurrent.DefaultThreadFactory;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Controller
@RequestMapping(value = "${adminPath}")
public class SyncOceanController {

    // 查询
    @Resource
    private MaocheRobotCrawlerMessageDao maocheRobotCrawlerMessageDao;

    @Resource
    private CacheService cacheService;

    @Resource
    private MaocheRobotCrawlerMessageSyncService maocheRobotCrawlerMessageSyncService;

    @Resource
    private ElasticSearch7Service elasticSearch7Service;

    @Resource
    private OceanUpStage tbUpOceanStage;

    @Resource
    private OceanUpStage jdUpOceanStage;

    @Resource
    private QyWeiXinService qyWeiXinService;

    @Resource
    private WechatRobotAdapter wechatRobotAdapter;

    @Resource
    private OceanEsService oceanEsService;

    @Resource
    private MaocheRobotCrawlerMessageSyncDao maocheRobotCrawlerMessageSyncDao;

    @Resource
    private OceanMonitorReporter oceanMonitorReporter;

    // 线程池
    private static ExecutorService threadPool = new ThreadPoolExecutor(32, 32,
            60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            new DefaultThreadFactory("ocean-sync-message"));

    /**
     * 同步&分析公海
     *
     * @param query
     * @return
     */
    @RequestMapping(value = "/api/ocean/msg/sync/analysis")
    public Result<Boolean> syncAndAnalysisOceanMessage(@RequestBody SyncOceanMsgVO query) {

        if (query == null || query.getRobotMsgId() == null) {
            return Result.ERROR(500, "参数错误");
        }

        MaocheRobotCrawlerMessageDO message = maocheRobotCrawlerMessageDao.getById(query.getRobotMsgId());
        if (message == null) {
            return Result.ERROR(500, "参数错误");

        }
        monitorMessageEvent(message, "COLLECTED", "SUCCEEDED", message.getStatus(), null, null);
        List<MaocheRobotCrawlerMessageSyncDO> crawlerMessages = new ArrayList<>();
        List<MaocheRobotCrawlerMessageDO> robotMessages = new ArrayList<>();
        robotMessages.add(message);

        Date date = new Date();

        // afftype 干预订正
        String affType = message.getAffType();
        String msg = message.getMsg();
        affType = AbstraOceanStage.fixAffType(msg, affType);
        message.setAffType(affType);

        MaocheRobotCrawlerMessageSyncDO sync = new MaocheRobotCrawlerMessageSyncDO();
        msg = OceanContentHelper.interposeMsg(msg);

        boolean ignoreSimHash = msg.contains("凑单参考");

        // 是否需要忽略相似度判断
        boolean couponIgnoreSimHash = ignoreSimHash(affType, msg);

        String status = OceanStatusEnum.INIT.name();
      /*  if (ignoreSimHash || couponIgnoreSimHash) {
            status = OceanStatusEnum.NORMAL.name();
        }*/

        String uniqueHash = AbstraUpOceanStage.doCalSimHash(msg);

        sync.setMsg(message.getMsg());
        sync.setProcessed(0L);
        sync.setResourceIds("");
        sync.setUniqueHash(uniqueHash);
        sync.setOriUniqueHash(uniqueHash);
        sync.setWxTime(message.getTime());
        sync.setAffType(affType);
        sync.setRobotMsgId(message.getIid());
        sync.setCreateBy("");
        sync.setCreateDate(date);
        sync.setUpdateBy("");
        sync.setUpdateDate(date);
        sync.setRemarks("");
        sync.setStatus(status);
        sync.setProductHash("");

        String robotMsgNumKey = OceanMonitorHelper.getRobotMsgNumKey(affType);
        cacheService.incr(robotMsgNumKey);
        Result<List<MaocheRobotCrawlerMessageSyncDO>> res = maocheRobotCrawlerMessageSyncService.addIfAbsentV2(sync, 3, ignoreSimHash || couponIgnoreSimHash);

        String syncEventType = Result.isOK(res) ? "SUCCEEDED" : (res != null && res.getCode() == 300 ? "WAITING" : "FAILED");
        Map<String, Object> syncSnapshot = new HashMap<>();
        syncSnapshot.put("syncId", sync.getUiid());
        syncSnapshot.put("robotMsgId", sync.getRobotMsgId());
        syncSnapshot.put("affType", sync.getAffType());
        syncSnapshot.put("processed", sync.getProcessed());
        syncSnapshot.put("status", sync.getStatus());
        syncSnapshot.put("sourceChannel", message.getFromtype());
        syncSnapshot.put("sourceGroupHash", message.getFromgid() == null ? null : Md5Utils.md5(message.getFromgid()));
        oceanMonitorReporter.report(OceanMonitorEventDO.builder()
                .traceKey("raw:" + message.getIid())
                .messageTraceId("m-" + message.getIid())
                .stage("PARSE")
                .eventType(syncEventType)
                .businessStatus(sync.getStatus())
                .afterSnapshot(JsonUtils.toJSONString(syncSnapshot))
                .sourceTable("maoche_robot_crawler_message_sync")
                .sourcePk(String.valueOf(message.getIid()))
                .eventTime(sync.getCreateDate())
                .idempotencyKey("parse:" + message.getIid() + ":" + syncEventType + ":" + sync.getStatus())
                .build());

        if (Result.isOK(res)) {
            crawlerMessages.add(sync);
            if (CollectionUtils.isNotEmpty(res.getResult())) {
                String robotMsgSameNumKey = OceanMonitorHelper.getRobotMsgSameNumKey(affType);
                cacheService.incr(robotMsgSameNumKey);
                cacheService.expire(robotMsgSameNumKey, 86400);
                log.info("robotMsg messageSync is exist uniqueHash:{}", sync.getUniqueHash());
            }
        } else if (res != null && res.getCode() == 300) {
            crawlerMessages.addAll(res.getResult());
        } else {
            log.info("robotMsg messageSync is fail {}", sync.getUniqueHash());
        }

        if (CollectionUtils.isNotEmpty(crawlerMessages)) {
            // 需要写索引
            List<Map<String, Object>> messageSyncIndex = OceanContentHelper.getMessageSyncIndex(crawlerMessages, robotMessages);
            elasticSearch7Service.index(messageSyncIndex, ElasticSearchIndexEnum.MAOCHE_OCEAN_MESSAGE_SYNC_INDEX, "id", 10);
        }

        String finalAffType = affType;
        threadPool.submit(new Runnable() {
            @Override
            public void run() {
                for (MaocheRobotCrawlerMessageSyncDO syncDO : crawlerMessages) {
                    if (syncDO.getStatus().equals(OceanStatusEnum.SIMILAR.name())) {
                        log.info(String.format("robotMsg messageSync is exist uniqueHash:%s", syncDO.getUniqueHash()));
                        continue;
                    }
                    try {
                        OceanUpContext context = new OceanUpContext(syncDO);
                        context.setIgnoreSimHash(ignoreSimHash);
                        context.setCouponIgnoreSimHash(ignoreSimHash);
                        context.setRobotMsg(message);
                        if (finalAffType.equals("tb")) {
                            tbUpOceanStage.process(context);
                        } else if (finalAffType.equals("jd")) {
                            jdUpOceanStage.process(context);
                        }

                    } catch (Exception e) {
                        break;
                    }
                }

            }
        });


        return Result.OK(true);
    }

    /** 采集节点埋点只保存状态摘要，正文不会进入监控事件。 */
    private void monitorMessageEvent(MaocheRobotCrawlerMessageDO message,
                                     String stage,
                                     String eventType,
                                     String businessStatus,
                                     String errorCode,
                                     String errorMessage) {
        Map<String, Object> snapshot = new HashMap<>();
        snapshot.put("status", message.getStatus());
        snapshot.put("relationId", message.getRelationId());
        snapshot.put("processed", message.getProcessed());
        snapshot.put("affType", message.getAffType());
        snapshot.put("msgType", message.getMsgtype());
        snapshot.put("sourceChannel", message.getFromtype());
        snapshot.put("sourceGroupHash", message.getFromgid() == null ? null : Md5Utils.md5(message.getFromgid()));
        snapshot.put("time", message.getTime());
        oceanMonitorReporter.report(OceanMonitorEventDO.builder()
                .traceKey("raw:" + message.getIid())
                .messageTraceId("m-" + message.getIid())
                .orderTraceId(message.getRelationId() == null ? null : "o-" + message.getRelationId())
                .stage(stage)
                .eventType(eventType)
                .businessStatus(businessStatus)
                .afterSnapshot(JsonUtils.toJSONString(snapshot))
                .errorCode(errorCode)
                .errorMessageSafe(errorMessage)
                .sourceTable("maoche_robot_crawler_message")
                .sourcePk(String.valueOf(message.getIid()))
                .eventTime(message.getTime())
                .idempotencyKey(stage.toLowerCase() + ":" + message.getIid() + ":" + eventType + ":" + businessStatus)
                .build());
    }

    /**
     * msg是处理过的
     * @param affType
     * @param msg
     * @return
     */
    private boolean ignoreSimHash(String affType, String msg) {
        if (!"tb".equals(affType)) {
            return false;
        }

        if (!msg.contains("券")) {
            return false;
        }

        Pattern coupon = Pattern.compile("[0-9]+");

        int num = 0;
        String[] split = msg.split("\n");
        List<Integer> coupons = new ArrayList<>();
        // 判断是否带口令或者是链接，忽略
        for (String line : split) {
            Matcher matcher = CommandService.tb.matcher(line);
            if (matcher.find()) {
                num++;
                continue;
            }
            Matcher mc = coupon.matcher(line);
            while (mc.find()) {
                coupons.add(Integer.parseInt(mc.group()));
            }
        }

        if (num != 1) {
            return false;
        }
//        // 只有一个口令+包含凑单参考
//        if (containAddOrder) {
//            return true;
//        }

        if (CollectionUtils.isEmpty(coupons)) {
            return false;
        }
        // 是否同时包含140 10或者88 5
        if (CollectionUtils.isNotEmpty(coupons)) {
            return true;
        }

        return false;
    }

    public static void main(String[] args) {
        String line = "先领140-10/88-5券";
        Pattern coupon = Pattern.compile("[0-9]+");
        Matcher mc = coupon.matcher(line);

        while (mc.find()) {
            String group = mc.group();
            System.out.println(group);
        }
    }


    /**
     * AI处理回调
     *
     * @return
     */
    @RequestMapping(value = "/api/ocean/ai/callback")
    public Result<Boolean> oceanCallBack(@RequestBody AIMessageInfo aiMessageInfo) {

        String callbackContent = JsonUtils.toJSONString(aiMessageInfo);
        log.info("oceanCallBack request {}", callbackContent);
        if (aiMessageInfo == null || CollectionUtils.isEmpty(aiMessageInfo.getContents())) {
            return Result.ERROR(500, "参数错误");
        }

        // 回调通过 msgId 反查原始消息的 relation_id，和提交事件落在同一条监控链路。
        List<Long> callbackMsgIds = aiMessageInfo.getContents().stream()
                .map(AIMessage::getMsgId)
                .filter(msgId -> msgId != null && msgId > 0)
                .distinct()
                .collect(Collectors.toList());
        List<MaocheRobotCrawlerMessageDO> callbackMessages = new ArrayList<>();
        if (!callbackMsgIds.isEmpty()) {
            try {
                callbackMessages = maocheRobotCrawlerMessageDao.listByIds(callbackMsgIds);
            } catch (RuntimeException e) {
                // 关联查询失败只影响监控归属，不能阻断 AI 回调。
                log.warn("AI 回调关联原始消息失败 msgIds:{}", callbackMsgIds, e);
            }
        }
        Long relationId = null;
        List<Long> relationIds = new ArrayList<>();
        for (MaocheRobotCrawlerMessageDO message : callbackMessages) {
            if (message.getRelationId() == null || relationIds.contains(message.getRelationId())) {
                continue;
            }
            relationIds.add(message.getRelationId());
            if (relationId == null) {
                relationId = message.getRelationId();
            }
        }

        // 回调到达先记录一条开始事件，异步处理异常或阻塞时诊断页仍能看到回调已经抵达。
        int textCount = 0;
        int imageCount = 0;
        for (AIMessage aiMessage : aiMessageInfo.getContents()) {
            if (aiMessage.getContentType() == 2) {
                imageCount++;
            } else {
                textCount++;
            }
        }
        Map<String, Object> receivedSnapshot = new HashMap<>();
        receivedSnapshot.put("textCount", textCount);
        receivedSnapshot.put("imageCount", imageCount);
        receivedSnapshot.put("relationIds", relationIds);
        recordAiCallbackEvent(callbackMsgIds, relationId,
                "STARTED", "AI_CALLBACK_RECEIVED", null, null,
                aiMessageInfo.getTaskId(), null, callbackContent, receivedSnapshot);

        final Long callbackRelationId = relationId;
        final List<Long> callbackMessageIds = callbackMsgIds;

        // 图文统一由发单服务发送到配置中所有已启用群。
        threadPool.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    processOceanCallback(aiMessageInfo, callbackMessageIds, callbackRelationId);
                } catch (Exception e) {
                    log.error("AI 回调异步处理异常 taskId:{}", aiMessageInfo.getTaskId(), e);
                    Map<String, Object> snapshot = new HashMap<>();
                    snapshot.put("exception", e.getClass().getSimpleName());
                    recordAiCallbackEvent(callbackMessageIds, callbackRelationId,
                            "FAILED", "AI_CALLBACK_FAILED", "AI_CALLBACK_EXCEPTION",
                            OceanFailureReason.exception(e), aiMessageInfo.getTaskId(), null, null, snapshot);
                }
            }
        });

        return Result.OK(true);
    }

    /**
     * 处理一组 AI 回调图文。
     * 监控事件只记录判断结果、文案状态和发单入队结果，不改变原有业务分支。
     */
    private void processOceanCallback(AIMessageInfo aiMessageInfo, List<Long> callbackMsgIds, Long relationId) {

        boolean analysis = true;
        List<Long> msgIds = new ArrayList<>();
        List<Long> rejectedMsgIds = new ArrayList<>();
        List<String> rejectionReasons = new ArrayList<>();
        // 判断单子是否可以发
        for (AIMessage aiMessage : aiMessageInfo.getContents()) {
            int contentType = aiMessage.getContentType();
            if (contentType == 2) {
                continue;
            }
            if (StringUtils.isEmpty(aiMessage.getAiContent())) {
                analysis = false;
                rejectedMsgIds.add(aiMessage.getMsgId());
                rejectionReasons.add("AI 未返回文案");
                continue;
            }
            if (aiMessage.getAiContent().contains("审核未通过，保持静默")
                    || aiMessage.getAiContent().contains("保持静默")
                    || aiMessage.getAiContent().contains("审核未通过")) {
                analysis = false;
                rejectedMsgIds.add(aiMessage.getMsgId());
                // 保留 AI 明确返回的审核说明，不把正常改写文案当作拒绝原因。
                rejectionReasons.add("消息 " + aiMessage.getMsgId() + "："
                        + OceanFailureReason.safe(aiMessage.getAiContent()));
            }
        }

        if (!analysis) {
            for (AIMessage aiMessage : aiMessageInfo.getContents()) {
                if (aiMessage.getContentType() != 2) {
                    msgIds.add(aiMessage.getMsgId());
                }
            }
            if (CollectionUtils.isNotEmpty(msgIds)) {
                List<MaocheRobotCrawlerMessageSyncDO> syncMsgs = maocheRobotCrawlerMessageSyncDao.listRobotMsgIds(msgIds, null);
                Map<Long, MaocheRobotCrawlerMessageSyncDO> syncMap = syncMsgs.stream().collect(Collectors.toMap(MaocheRobotCrawlerMessageSyncDO::getRobotMsgId, Function.identity(), (o1, o2) -> o1));
                // 更新索引
                oceanEsService.updateRobotState(msgIds, "AI_ANALYSIS_FAIL", null, syncMap);
                maocheRobotCrawlerMessageDao.updateStatus(msgIds, "AI_ANALYSIS_FAIL");
            }

            String reason = rejectionReasons.stream().distinct().collect(Collectors.joining("；"));
            Map<String, Object> snapshot = new HashMap<>();
            snapshot.put("analysis", false);
            snapshot.put("rejectedMsgIds", rejectedMsgIds);
            snapshot.put("rejectionReasons", rejectionReasons);
            snapshot.put("updatedMsgIds", msgIds);
            recordAiCallbackEvent(callbackMsgIds, relationId,
                    "RESULT", "AI_ANALYSIS_FAIL", "AI_CALLBACK_REJECTED",
                    safeMonitorMessage(StringUtils.isBlank(reason) ? "AI 回调判定不通过" : reason),
                    aiMessageInfo.getTaskId(), null, null, snapshot);
            return;
        }

        // 一次回调是一组业务图文，保持原始消息顺序，由发送服务按账号分别建任务。
        List<DraftRequest.Message> messages = new ArrayList<>();
        for (AIMessage aiMessage : aiMessageInfo.getContents()) {
            DraftRequest.Message message = new DraftRequest.Message();
            int contentType = aiMessage.getContentType();
            if (contentType == 2) {
                message.setType("IMAGE");
                message.setContent(aiMessage.getContent());
            } else {
                if (StringUtils.isEmpty(aiMessage.getAiContent())) {
                    continue;
                }

                msgIds.add(aiMessage.getMsgId());
                String content = aiMessage.getAiContent();

                content = content.replaceAll("---------------------\n", "");
                content = content.replaceAll("自助查车 dwz.cn/qveM26UV", "");

                String tail = "---------------------\n" + "自助查车 dwz.cn/qveM26UV";
                if (content.endsWith("\n")) {
                    content = content + tail;
                } else {
                    content = content + "\n" + tail;
                }

                message.setType("TEXT");
                message.setContent(content);
            }
            messages.add(message);
        }
        Result<String> result = qyWeiXinService.sendMessages(messages);
        String dispatchTaskIds = extractDispatchTaskIds(result == null ? null : result.getResult());
        if (!Result.isOK(result)) {
            log.error("AI 回调图文任务入队失败，请核对任务状态: {}", result);
            Map<String, Object> snapshot = new HashMap<>();
            snapshot.put("analysis", true);
            snapshot.put("sendCode", result == null ? null : result.getCode());
            snapshot.put("sendResult", result == null ? null : result.getMessage());
            recordAiCallbackEvent(callbackMsgIds, relationId,
                    "FAILED", "AI_CALLBACK_FAILED", "AI_CALLBACK_ENQUEUE_FAILED",
                    safeMonitorMessage(result == null ? "发单服务未返回结果" : result.getMessage()),
                    aiMessageInfo.getTaskId(), dispatchTaskIds, null, snapshot);
            return;
        }
        log.info("AI 回调图文任务已入队，非已送达: {}", result);

        if (CollectionUtils.isNotEmpty(msgIds)) {

            List<MaocheRobotCrawlerMessageSyncDO> syncMsgs = maocheRobotCrawlerMessageSyncDao.listRobotMsgIds(msgIds, null);
            Map<Long, MaocheRobotCrawlerMessageSyncDO> syncMap = syncMsgs.stream().collect(Collectors.toMap(MaocheRobotCrawlerMessageSyncDO::getRobotMsgId, Function.identity(), (o1, o2) -> o1));
            // 更新索引
            oceanEsService.updateRobotState(msgIds, "AI_FINISHED", null, syncMap);
            maocheRobotCrawlerMessageDao.updateStatus(msgIds, "AI_FINISHED");

        }

        Map<String, Object> snapshot = new HashMap<>();
        snapshot.put("analysis", true);
        snapshot.put("sendResult", result.getResult());
        snapshot.put("dispatchTaskIds", dispatchTaskIds);
        snapshot.put("updatedMsgIds", msgIds);
        recordAiCallbackEvent(callbackMsgIds, relationId,
                "SUCCEEDED", "AI_FINISHED", null, null,
                aiMessageInfo.getTaskId(), dispatchTaskIds, null, snapshot);
    }

    /**
     * 记录 AI 回调监控事件。
     * 回调能从 msgId 关联到 relation_id 时，复用提交事件的 traceKey 和 orderTraceId。
     */
    private void recordAiCallbackEvent(List<Long> msgIds,
                                       Long relationId,
                                       String eventType,
                                       String businessStatus,
                                       String errorCode,
                                       String errorMessage,
                                       String aiTaskId,
                                       String dispatchTaskId,
                                       String callbackContent,
                                       Map<String, Object> extraSnapshot) {
        if (oceanMonitorReporter == null) {
            return;
        }
        try {
            List<Long> ids = msgIds == null ? new ArrayList<>() : new ArrayList<>(msgIds);
            Map<String, Object> snapshot = new HashMap<>();
            snapshot.put("messageIds", ids);
            snapshot.put("messageCount", ids.size());
            snapshot.put("aiTaskId", aiTaskId);
            if (extraSnapshot != null) {
                snapshot.putAll(extraSnapshot);
            }
            String taskId = StringUtils.isBlank(aiTaskId) ? "unknown" : aiTaskId.trim();
            String traceKey;
            String messageTraceId = null;
            if (relationId != null) {
                traceKey = "relation:" + relationId;
            } else if (!ids.isEmpty()) {
                traceKey = "messages:" + ids;
                // 未归单时挂到本组第一条消息，保证按卡片诊断仍能看到回调。
                messageTraceId = "m-" + ids.get(0);
            } else {
                traceKey = "ai_callback:" + taskId;
            }
            String sourcePk = ids.isEmpty() ? taskId : String.valueOf(ids.get(0));
            String contentHash = callbackContent == null ? "" : Md5Utils.md5(callbackContent);
            oceanMonitorReporter.report(OceanMonitorEventDO.builder()
                    .traceKey(traceKey)
                    .messageTraceId(messageTraceId)
                    .orderTraceId(relationId == null ? null : "o-" + relationId)
                    .stage("AI")
                    .eventType(eventType)
                    .businessStatus(businessStatus)
                    .afterSnapshot(JsonUtils.toJSONString(snapshot))
                    .callbackContent(callbackContent)
                    .errorCode(errorCode)
                    .errorMessageSafe(errorMessage)
                    .aiTaskId(aiTaskId)
                    .dispatchTaskId(dispatchTaskId)
                    .sourceTable("maoche_robot_crawler_message")
                    .sourcePk(sourcePk)
                    .eventTime(new Date())
                    .idempotencyKey("ai_callback:" + taskId + ":" + ids + ":" + eventType + ":" + businessStatus + ":" + contentHash)
                    .build());
        } catch (RuntimeException e) {
            // 监控事件组装失败不能反向影响回调处理。
            log.warn("AI 回调监控事件组装失败 taskId:{}", aiTaskId, e);
        }
    }

    /** 发单返回串里的本地 taskId，用于和后续投递事件关联。 */
    private String extractDispatchTaskIds(String sendResult) {
        if (StringUtils.isBlank(sendResult)) {
            return null;
        }
        Matcher matcher = Pattern.compile("taskIds?=([^;]+)").matcher(sendResult);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /** 监控错误摘要限制在列长度内，对外只保留可读短原因。 */
    private String safeMonitorMessage(String message) {
        if (StringUtils.isBlank(message)) {
            return null;
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }
}
