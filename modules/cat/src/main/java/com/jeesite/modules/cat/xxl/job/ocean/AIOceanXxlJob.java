package com.jeesite.modules.cat.xxl.job.ocean;

import com.alibaba.fastjson.JSONObject;
import com.jeesite.common.lang.DateUtils;
import com.jeesite.common.lang.NumberUtils;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.utils.JsonUtils;
import com.jeesite.common.utils.excel.ExcelException;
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
import com.jeesite.modules.cat.service.cg.ocean.dto.AIMessage;
import com.jeesite.modules.cat.service.cg.ocean.dto.AIMessageInfo;
import com.jeesite.modules.cat.service.cg.third.WechatRobotAdapter;
import com.jeesite.modules.cat.service.es.OceanEsService;
import com.jeesite.modules.cat.service.monitor.OceanMonitorReporter;
import com.xxl.job.core.handler.IJobHandler;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.collections.MapUtils;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.InterruptedIOException;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.jeesite.modules.cat.enums.OceanStatusEnum.AI_FAILED_TIMEOUT;

@Slf4j
@Component
public class AIOceanXxlJob extends IJobHandler {

    @Resource
    private MaocheRobotCrawlerMessageDao maocheRobotCrawlerMessageDao;

    @Resource
    private MaocheRobotCrawlerMessageSyncDao maocheRobotCrawlerMessageSyncDao;

    @Resource
    private WechatRobotAdapter wechatRobotAdapter;

    @Resource
    private ElasticSearch7Service elasticSearch7Service;

    @Resource
    private CacheService cacheService;

    @Resource
    private OceanEsService oceanEsService;

    @Resource
    private OceanMonitorReporter oceanMonitorReporter;

    @Override
    @XxlJob("aiOceanXxlJob")
    public void execute() throws Exception {

        // 30分钟内车单
        long time = System.currentTimeMillis() - (30 * 60 * 1000L);
//        Date date = new Date(time);
//        Date dayFirst = DateUtils.getOfDayFirst(DateUtils.addDays(new Date(), -1));
//        String formatDate = DateUtils.formatDateTime(date);

        // 拉取最近的100条 status = finished 按照 time倒序
        List<MaocheRobotCrawlerMessageDO> dos = maocheRobotCrawlerMessageDao.listFinishedRelationMessage(null);
        if (CollectionUtils.isEmpty(dos)) {
            return;
        }

        // 分桶 <关联id, <List<消息>>
        Map<Long, List<MaocheRobotCrawlerMessageDO>> group = new HashMap<>();
        dispatchGroup(group, dos);

        // 发消息给ai
        dispatchMessage(group);
    }

    public void testApi(List<Long> ids) throws Exception {

        // 拉取最近的100条 status = finished 按照 time倒序
        List<MaocheRobotCrawlerMessageDO> dos = maocheRobotCrawlerMessageDao.listByIds(ids);
        if (CollectionUtils.isEmpty(dos)) {
            return;
        }

        // 分桶 <关联id, <List<消息>>
        Map<Long, List<MaocheRobotCrawlerMessageDO>> group = new HashMap<>();
        dispatchGroup(group, dos);

        // 发消息给ai
        dispatchMessage(group);
    }

    private void dispatchMessage(Map<Long, List<MaocheRobotCrawlerMessageDO>> group) {

        int max = 10;
        int i = 0;
        for (Map.Entry<Long, List<MaocheRobotCrawlerMessageDO>> entry : group.entrySet()) {

            if (i >= 10) {
                return;
            }
            List<MaocheRobotCrawlerMessageDO> value = entry.getValue();
            try {
                // 关联关系处理
                boolean res = doDispatchMessage(value);
                // todo 先处理一次
                if (res) {
                    Thread.sleep(2000);
                    i++;
                }
            } catch (Exception e) {
                log.error("AIOceanXxlJob 推送AI消息异常 value:{}", JsonUtils.toJSONString(value), e);
            }

        }

    }

    private boolean doDispatchMessage(List<MaocheRobotCrawlerMessageDO> messages) {

        // 查询关联关系下的公海消息，找到已经处理完成的（状态=NORMAL）

        // 按照时间从小到大排序
        messages = messages.stream().sorted(Comparator.comparing(i -> i.getTime().getTime())).collect(Collectors.toList());
        recordAiEvent(messages, "STARTED", "AI_WAITING", null, null, null, null);

//        List<String> statusList = new ArrayList<>();
//        statusList.add(OceanStatusEnum.SIMILAR.name());
//        statusList.add(OceanStatusEnum.NORMAL.name());
        // 查询公海是否已经全部转换完成
        List<Long> msgIds = messages.stream().map(MaocheRobotCrawlerMessageDO::getIid).toList();
        List<MaocheRobotCrawlerMessageSyncDO> syncMsgs = maocheRobotCrawlerMessageSyncDao.listRobotMsgIds(msgIds, null);
        if (CollectionUtils.isEmpty(syncMsgs)) {
            // 无数据，并且messages只有一个，而且是图片
            if (messages.size() == 1 && messages.get(0).getMsgtype().equals("2")) {
                // 直接失败
                maocheRobotCrawlerMessageDao.updateStatus(msgIds, "FAILED_TEXT_MISSED");
                recordAiEvent(messages, "FAILED", "FAILED_TEXT_MISSED", "AI_TEXT_MISSED", "未找到对应的公海文本记录", null, null);
                return false;
            }

            // 多次不存在，直接废弃
            String key = StringUtils.join(msgIds, "_");
            String val = cacheService.get(key);
            Long incr = NumberUtils.toLong(val);
            if (incr <= 10) {
                incr = cacheService.incr(key);
                cacheService.expire(key, (int) TimeUnit.DAYS.toSeconds(1));
                log.error("查询关联关系下的公海消息获取到的数据为空 机器人消息id：{}", JsonUtils.toJSONString(msgIds));
                return false;
            }

            cacheService.delete(key);
            // 多次不存在，直接废弃
            maocheRobotCrawlerMessageDao.updateStatus(msgIds, "FAILED_SYNC_MISSED");
            recordAiEvent(messages, "FAILED", "FAILED_SYNC_MISSED", "SYNC_RECORD_MISSING", "多次未找到公海同步记录", null, null);
            return false;

        }

        Map<Long, MaocheRobotCrawlerMessageSyncDO> syncMap = syncMsgs.stream().collect(Collectors.toMap(MaocheRobotCrawlerMessageSyncDO::getRobotMsgId, Function.identity(), (o1, o2) -> o1));

        boolean match = true;
        Boolean imgMatch = null;
        int picNum = 0;
        boolean similar = false;
        boolean failed = false;
        long current = System.currentTimeMillis();
        boolean timeout = false;
        List<AIMessage> aiMessages = new ArrayList<>();
        List<Long> imageReadyMessageIds = new ArrayList<>();

        long minutes = TimeUnit.MINUTES.toMillis(30);

//        long before30Min = System.currentTimeMillis() - 30 * 60 * 1000L;

        // 判断是否满足组合发送到AI
        long retryMsgId = 0;
        for (MaocheRobotCrawlerMessageDO message : messages) {
            AIMessage msg = new AIMessage();
            msg.setMsgId(message.getIid());
            msg.setTime(message.getTime().getTime());

            if (message.getMsgtype().equals("2")) {
                picNum++;
                msg.setContentType(2);
                String img = getImg(message.getMsg());
                // 如果没有md5直接忽略图片
//                String md5 = getImgMd5(message.getMsg());
//                if (StringUtils.isBlank(md5)) {
//                    continue;
//                }
                // todo 查询原图是否下载完成
                JSONObject messageDetail = wechatRobotAdapter.getMessageDetail(message.getToid(), message.getMsgsvrid());
                // ext 有值不代表原图已准备好，只有以 http:// 开头时才是可用图片地址。
                if (messageDetail == null || !StringUtils.startsWith(messageDetail.getString("ext"), "http://b1.wcr222.top")) {
                    // 次数判断
                    String imgKey = "imgMatch_" + message.getMsgsvrid();
                    String s = cacheService.get(imgKey);
                    long c = NumberUtils.toLong(s);
                    // 1次机会
                    if (c < 1) {
                        // 优先使用采集入库的设备消息 ID，历史记录为空时从消息详情获取。
                        String msgId = message.getMsgid();
                        if (StringUtils.isBlank(msgId) && messageDetail != null) {
                            msgId = messageDetail.getString("msgId");
                        }
                        if (StringUtils.isBlank(msgId)) {
                            log.warn("获取原图缺少 msgId，等待消息详情同步 msgSvrId={}", message.getMsgsvrid());
                            imgMatch = false;
                            break;
                        }
                        cacheService.incr(imgKey);
                        cacheService.expire(imgKey, 86400);
                        log.info("大图获取为空 getMsgsvrid {}", message.getMsgsvrid());
                        imgMatch = false;
                        // wxid_xzyl8uv7peea12:{"Thumb":"http://b1.wcr222.top/ff386c874d9d22eb/2026/04/18/f8261889d16249d8ab711329cc0d35df.jpg","Md5":"b8edbaefd3584f4803e3bf16183c4da7","length":35981, "hdlen":72312}
                        // 消息详情尚未同步时，使用采集内容提取图片 MD5。
                        String imgContent = messageDetail == null ? message.getMsg() : messageDetail.getString("content");
                        String md5 = extractMd5(imgContent);

                        // 调用一次接口，获取大图
                        wechatRobotAdapter.getImageDetail(message.getToid(), message.getFromgid(), msgId, message.getMsgsvrid(), md5);
                        break;
                    } else {
                        // 已经请求过但原图仍未准备好，本轮不能继续构建 AI 消息。
                        imgMatch = false;
                        break;
                    }

                } else {
                    img = messageDetail.getString("ext");
                    imageReadyMessageIds.add(message.getIid());
                }
                // {"Thumb":"http://b1.wcr222.top/ff386c874d9d22eb/2025/03/30/418af5996afb493984a851c7bd96cf77.jpg","Md5":"","length":118815, "hdlen":0}
                msg.setContent(img);
            } else {
                msg.setContentType(1);
                // 从公海获取数据
                MaocheRobotCrawlerMessageSyncDO syncDO = syncMap.get(message.getIid());
                if (syncDO == null || StringUtils.isBlank(syncDO.getMsg())) {
                    // 公海中有转换异常的数据，（todo 后续可以考虑加一次重试）
                    retryMsgId = message.getIid();
                    match = false;
                    break;
                }
                // 单子超过30分钟
                long time = syncDO.getWxTime().getTime();
                if (current - time > minutes) {
                    timeout = true;
                    break;
                }

                if (OceanStatusEnum.FAIL.name().equals(syncDO.getStatus())) {
                    // 相似的消息，直接跳过
                    failed = true;
                    break;
                }
                if (OceanStatusEnum.SIMILAR.name().equals(syncDO.getStatus())) {
                    // 相似的消息，直接跳过
                    similar = true;
                    break;
                }
                if (!OceanStatusEnum.NORMAL.name().equals(syncDO.getStatus())) {
                    // 相似的消息，直接跳过
                    failed = true;
                    break;
                }

                String syncMsg = syncDO.getMsg();

                // 移除公海固定头 尾
                //resContent = "✨有好价✨\n" + resContent;
                // resContent = resContent + "---------------------\n" + "自助查车 dwz.cn/qveM26UV";
                String replaceAll = syncMsg.replaceAll("✨有好价✨\\n", "");
                replaceAll = replaceAll.replaceAll("---------------------\\n", "");
                replaceAll = replaceAll.replaceAll("自助查车 dwz.cn/qveM26UV", "");
                msg.setContent(replaceAll);
            }
            aiMessages.add(msg);
        }
        if (imgMatch != null && !imgMatch) {
            recordAiEvent(messages, "WAITING", "AI_IMAGE_NOT_READY", "AI_IMAGE_NOT_READY", "图片原图尚未准备好", null, null);
            return false;
        }
        if (picNum > 0 && imageReadyMessageIds.size() == picNum) {
            recordAiEvent(messages, "SUCCEEDED", "AI_IMAGE_READY", null, "图片原图已准备好", null,
                    imageReadyMessageIds);
        }
        if (timeout) {
            // 更新索引
            oceanEsService.updateRobotState(msgIds, AI_FAILED_TIMEOUT.name(), null, syncMap);

            maocheRobotCrawlerMessageDao.updateStatus(msgIds, AI_FAILED_TIMEOUT.name());
            recordAiEvent(messages, "FAILED", AI_FAILED_TIMEOUT.name(), "AI_INPUT_TIMEOUT", "文本超过 AI 允许时效", null, null);
            return false;
        }
        if (failed) {
            // 更新索引
            oceanEsService.updateRobotState(msgIds, "FAILED_ANALYSIS", null, syncMap);

            maocheRobotCrawlerMessageDao.updateStatus(msgIds, "FAILED_ANALYSIS");
            recordAiEvent(messages, "FAILED", "FAILED_ANALYSIS", "PARSE_FAILED", "公海解析状态不可用", null, null);
            return false;
        }
        if (similar) {
            oceanEsService.updateRobotState(msgIds, "FAILED_SIMILAR", null, syncMap);

            maocheRobotCrawlerMessageDao.updateStatus(msgIds, "FAILED_SIMILAR");
            recordAiEvent(messages, "FAILED", "FAILED_SIMILAR", "PARSE_SIMILAR", "公海内容相似", null, null);
            return false;
        }
        if (!match) {
            if (retryMsgId > 0) {
                String key = "retry_ocean_" + retryMsgId;
                String val = cacheService.get(key);
                if (StringUtils.isBlank(val)) {
                    cacheService.incr(key);
                    cacheService.expire(key, 86400);
                } else {
                    long times = NumberUtils.toLong(val);
                    if (times > 10) {
                        // 修改状态为需要再次加工
                        maocheRobotCrawlerMessageDao.updateStatus(msgIds, "RETRY");
                        log.error("关联车单从公海查询聚合失败，存在漏单 robotMsgIds：{}，picNum:{}, sync:{}", msgIds, picNum, JSONObject.toJSONString(syncMap.keySet()));
                        recordAiEvent(messages, "FAILED", "RETRY", "SYNC_RECORD_MISSING", "关联车单存在漏单，转入再次加工", null, null);
                    } else {
                        cacheService.incr(key);
                        cacheService.expire(key, 86400);
                        recordAiEvent(messages, "WAITING", "AI_WAITING", "SYNC_RECORD_MISSING", "关联车单公海记录尚未齐全", null, null);
                    }
                }
            }

            return false;
        }

        AIMessageInfo info = new AIMessageInfo();
        info.setTaskId(UUID.randomUUID().toString());
        info.setContents(aiMessages);

        String payload = JsonUtils.toJSONString(info);
        // 文本和图片均已完成转换，AI 消息体及请求内容构建成功。
        recordAiEvent(messages, "SUCCEEDED", "AI_MESSAGE_BUILT", null, "AI 消息构建成功", info.getTaskId(),
                aiMessageIds(aiMessages));

        log.info("send to ai info {}", payload);

        // todo 发送给Ai，并且标记状态为新的状态
        String s = FlameHttpService.doPost("https://wx.mtxtool.com/maoche/enqueue_task.html", payload);
        // 提交节点额外保存完整请求内容，诊断页可展开核对本次实际发送的文本和图片。
        recordAiEvent(messages,
                StringUtils.isBlank(s) ? "UNKNOWN" : "SUCCEEDED",
                "OCEAN",
                StringUtils.isBlank(s) ? "AI_SUBMIT_UNKNOWN" : null,
                StringUtils.isBlank(s) ? "AI 队列未返回可记录的响应" : null,
                info.getTaskId(),
                aiMessageIds(aiMessages),
                payload);

        // 更新索引
        oceanEsService.updateRobotState(msgIds, "OCEAN", null, syncMap);
        maocheRobotCrawlerMessageDao.updateStatus(msgIds, "OCEAN");

        return true;
    }

    private void recordAiEvent(List<MaocheRobotCrawlerMessageDO> messages,
                               String eventType,
                               String businessStatus,
                               String errorCode,
                               String errorMessage,
                               String aiTaskId,
                               List<Long> aiMessageIds) {
        recordAiEvent(messages, eventType, businessStatus, errorCode, errorMessage, aiTaskId, aiMessageIds, null);
    }

    /**
     * 记录 AI 阶段监控事件。
     * submitContent 只在提交 AI 任务节点传入，用于诊断页还原实际提交的请求内容。
     */
    private void recordAiEvent(List<MaocheRobotCrawlerMessageDO> messages,
                               String eventType,
                               String businessStatus,
                               String errorCode,
                               String errorMessage,
                               String aiTaskId,
                               List<Long> aiMessageIds,
                               String submitContent) {
        if (CollectionUtils.isEmpty(messages)) {
            return;
        }
        Long relationId = messages.get(0).getRelationId();
        List<Long> ids = messages.stream().map(MaocheRobotCrawlerMessageDO::getIid).toList();
        Map<String, Object> snapshot = new HashMap<>();
        snapshot.put("messageIds", ids);
        snapshot.put("messageCount", ids.size());
        if (aiMessageIds != null) {
            snapshot.put("aiMessageIds", aiMessageIds);
            snapshot.put("submitContentCount", aiMessageIds.size());
        }
        oceanMonitorReporter.report(OceanMonitorEventDO.builder()
                .traceKey(relationId == null ? "messages:" + ids : "relation:" + relationId)
                .orderTraceId(relationId == null ? null : "o-" + relationId)
                .stage("AI")
                .eventType(eventType)
                .businessStatus(businessStatus)
                .afterSnapshot(JsonUtils.toJSONString(snapshot))
                .submitContent(submitContent)
                .errorCode(errorCode)
                .errorMessageSafe(errorMessage)
                .aiTaskId(aiTaskId)
                .sourceTable("maoche_robot_crawler_message")
                .sourcePk(String.valueOf(ids.get(0)))
                .idempotencyKey("ai:" + ids + ":" + eventType + ":" + businessStatus + ":" + aiTaskId)
                .build());
    }

    private List<Long> aiMessageIds(List<AIMessage> messages) {
        if (CollectionUtils.isEmpty(messages)) {
            return Collections.emptyList();
        }
        return messages.stream().map(AIMessage::getMsgId).collect(Collectors.toList());
    }


    // 示例用法
    public static void main(String[] args) {
        String raw = "wxid_xzyl8uv7peea12:{\"Thumb\":\"http://b1.wcr222.top/ff386c874d9d22eb/2026/04/18/f8261889d16249d8ab711329cc0d35df.jpg\",\"Md5\":\"b8edbaefd3584f4803e3bf16183c4da7\",\"length\":35981, \"hdlen\":72312}";
        String md5 = extractMd5(raw);
        System.out.println("提取的 Md5: " + md5);  // 输出：b8edbaefd3584f4803e3bf16183c4da7
    }

    public static String extractMd5(String input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        // 正则匹配 "Md5":"任意非引号字符"
        Pattern pattern = Pattern.compile("\"Md5\"\\s*:\\s*\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(input);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }


    private static String getImg(String msg) {
        JSONObject jsonObject = JSONObject.parseObject(msg);
        return jsonObject.getString("Thumb");
    }

    private static String getImgMd5(String msg) {
        JSONObject jsonObject = JSONObject.parseObject(msg);
        return jsonObject.getString("Md5");
    }


    private void dispatchGroup(Map<Long, List<MaocheRobotCrawlerMessageDO>> group, List<MaocheRobotCrawlerMessageDO> dos) {
        for (MaocheRobotCrawlerMessageDO messageDO : dos) {
            List<MaocheRobotCrawlerMessageDO> relations = group.get(messageDO.getRelationId());
            if (CollectionUtils.isEmpty(relations)) {
                relations = new ArrayList<>();
            }

            relations.add(messageDO);
            group.put(messageDO.getRelationId(), relations);
        }
    }
}
