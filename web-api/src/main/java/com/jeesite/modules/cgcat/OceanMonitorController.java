package com.jeesite.modules.cgcat;

import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.dao.MaocheRobotCrawlerMessageDao;
import com.jeesite.modules.cat.dao.MaocheRobotCrawlerMessageSyncDao;
import com.jeesite.modules.cat.dao.OceanMonitorEventDao;
import com.jeesite.modules.cat.entity.MaocheRobotCrawlerMessageDO;
import com.jeesite.modules.cat.entity.MaocheRobotCrawlerMessageSyncDO;
import com.jeesite.modules.cat.entity.OceanMonitorEventDO;
import com.jeesite.modules.cgcat.dto.ocean.OceanMonitorEventVO;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** 公海订单监控时间线查询接口。 */
@Controller
@RequestMapping(value = "${adminPath}/api/")
public class OceanMonitorController {

    @Resource
    private OceanMonitorEventDao oceanMonitorEventDao;

    @Resource
    private MaocheRobotCrawlerMessageDao maocheRobotCrawlerMessageDao;

    @Resource
    private MaocheRobotCrawlerMessageSyncDao maocheRobotCrawlerMessageSyncDao;

    /** 按追踪标识、机器人消息、关联订单或公海卡片查询监控时间线。 */
    @RequestMapping(value = "ocean/monitor/timeline")
    @ResponseBody
    public Result<List<OceanMonitorEventVO>> timeline(
            @RequestParam(value = "traceKey", required = false) String traceKey,
            @RequestParam(value = "robotMsgId", required = false) Long robotMsgId,
            @RequestParam(value = "relationId", required = false) Long relationId,
            @RequestParam(value = "syncMsgId", required = false) Long syncMsgId,
            @RequestParam(value = "limit", required = false, defaultValue = "200") Integer limit) {
        traceKey = StringUtils.isBlank(traceKey) ? null : StringUtils.trimToNull(traceKey);
        boolean hasTraceFilter = traceKey != null || robotMsgId != null || relationId != null;
        if (!hasTraceFilter && syncMsgId == null) {
            return Result.ERROR(400, "traceKey、robotMsgId、relationId、syncMsgId 至少传一个");
        }
        if (hasTraceFilter && syncMsgId != null) {
            return Result.ERROR(400, "syncMsgId 不能与其他查询标识同时使用");
        }
        if ((robotMsgId != null && robotMsgId <= 0) || (relationId != null && relationId <= 0)
                || (syncMsgId != null && syncMsgId <= 0)) {
            return Result.ERROR(400, "ID 必须为正数");
        }
        if (limit == null || limit < 1 || limit > 500) {
            return Result.ERROR(400, "limit 必须在1到500之间");
        }
        if (syncMsgId != null) {
            MaocheRobotCrawlerMessageSyncDO sync = maocheRobotCrawlerMessageSyncDao.getById(syncMsgId);
            if (sync == null) {
                return Result.ERROR(404, "未找到该公海卡片的同步记录");
            }
            robotMsgId = sync.getRobotMsgId();
            if (robotMsgId == null || robotMsgId <= 0) {
                return Result.ERROR(404, "该公海卡片未关联有效的机器人消息");
            }
            // 已归单时读取整单上下文，未归单或原消息已删除时仍按本卡消息查历史记录。
            MaocheRobotCrawlerMessageDO message = maocheRobotCrawlerMessageDao.getById(robotMsgId);
            if (message != null && message.getRelationId() != null && message.getRelationId() > 0) {
                relationId = message.getRelationId();
            }
        }
        String messageTraceId = robotMsgId == null ? null : "m-" + robotMsgId;
        String cardMessageTraceId = syncMsgId == null ? null : messageTraceId;
        String orderTraceId = relationId == null ? null : "o-" + relationId;
        List<OceanMonitorEventDO> events;
        if (relationId != null) {
            List<MaocheRobotCrawlerMessageDO> messages = maocheRobotCrawlerMessageDao.listByRelationId(relationId);
            List<String> messageTraceIds = messages == null ? new ArrayList<>() : messages.stream()
                    .map(MaocheRobotCrawlerMessageDO::getIid)
                    .filter(id -> id != null)
                    .map(id -> "m-" + id)
                    .collect(Collectors.toCollection(ArrayList::new));
            // 即使关联消息列表不完整，也要包含本卡归单前记录的采集、解析等事件。
            if (cardMessageTraceId != null && !messageTraceIds.contains(cardMessageTraceId)) {
                messageTraceIds.add(cardMessageTraceId);
            }
            events = oceanMonitorEventDao.listTimelineByMessages(
                    traceKey, messageTraceIds, orderTraceId, limit);
        } else {
            events = oceanMonitorEventDao.listTimeline(
                    traceKey, messageTraceId, null, limit);
        }
        return Result.OK(events.stream()
                .map(event -> OceanMonitorEventVO.from(event, cardMessageTraceId))
                .collect(Collectors.toList()));
    }
}
