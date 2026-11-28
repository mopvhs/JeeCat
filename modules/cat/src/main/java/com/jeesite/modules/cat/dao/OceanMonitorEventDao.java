package com.jeesite.modules.cat.dao;

import com.jeesite.common.mybatis.annotation.MyBatisDao;
import com.jeesite.modules.cat.entity.OceanMonitorEventDO;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 车单监控事件 DAO。 */
@MyBatisDao
public interface OceanMonitorEventDao {

    int batchInsert(@Param("events") List<OceanMonitorEventDO> events);

    List<OceanMonitorEventDO> listTimeline(@Param("traceKey") String traceKey,
                                           @Param("messageTraceId") String messageTraceId,
                                           @Param("orderTraceId") String orderTraceId,
                                           @Param("limit") int limit);

    List<OceanMonitorEventDO> listTimelineByMessages(@Param("traceKey") String traceKey,
                                                     @Param("messageTraceIds") List<String> messageTraceIds,
                                                     @Param("orderTraceId") String orderTraceId,
                                                     @Param("limit") int limit);
}
