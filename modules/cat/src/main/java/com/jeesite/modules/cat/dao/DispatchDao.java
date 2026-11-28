package com.jeesite.modules.cat.dao;

import com.jeesite.common.dao.CrudDao;
import com.jeesite.common.mybatis.annotation.MyBatisDao;
import com.jeesite.modules.cat.entity.DispatchTaskDO;
import org.apache.ibatis.annotations.Param;
import java.util.List;
import java.util.Map;

/** 发单聚合持久化接口；所有锁定方法必须在显式短事务内调用。 */
@MyBatisDao
public interface DispatchDao extends CrudDao<DispatchTaskDO> {
    /** 锁定当前用户可见的任务；管理员可额外查看系统自动任务。 */
    List<Map<String, Object>> lockOwnedTask(@Param("id") Long id, @Param("actor") String actor,
            @Param("includeSystem") boolean includeSystem);

    /** 插入草稿任务。 */
    int insertDraft(DispatchTaskDO task);

    /** 读取当前连接刚插入的任务主键。 */
    Long lastInsertedTaskId();

    /** 更新草稿内容及间隔。 */
    int updateDraft(DispatchTaskDO task);

    /** 删除任务消息快照。 */
    int deleteMessages(@Param("taskId") Long taskId);

    /** 删除任务接收人快照。 */
    int deleteRecipients(@Param("taskId") Long taskId);

    /** 记录发送账号快照。 */
    int updateSender(@Param("wecomId") String wecomId, @Param("id") Long id);

    /** 插入顺序消息快照。 */
    int insertMessage(
            @Param("taskId") Long taskId,
            @Param("seq") Integer seq,
            @Param("type") String type,
            @Param("content") String content);

    /** 插入顺序接收人快照。 */
    int insertRecipient(
            @Param("taskId") Long taskId,
            @Param("seq") Integer seq,
            @Param("recipientKey") String recipientKey,
            @Param("name") String name,
            @Param("type") String type,
            @Param("convId") String convId);

    /** 复制任务为新草稿。 */
    int copyDraft(@Param("id") Long id);

    /** 复制消息到新任务。 */
    int copyMessages(@Param("copyId") Long copyId, @Param("taskId") Long taskId);

    /** 复制接收人到新任务。 */
    int copyRecipients(@Param("copyId") Long copyId, @Param("taskId") Long taskId);

    /** 读取启动前需校验的接收人。 */
    List<Map<String, Object>> findRecipients(@Param("taskId") Long taskId);

    /** 生成消息与接收人组合的待发送投递。 */
    int createDeliveries(@Param("taskId") Long taskId);

    /** 统计阻止恢复的未决投递。 */
    Long countUnresolvedDeliveries(@Param("taskId") Long taskId);

    /** 取消尚未发送的投递。 */
    int cancelPendingDeliveries(@Param("taskId") Long taskId);

    /** 迁移任务状态。 */
    int updateTaskStatus(@Param("status") String status, @Param("id") Long id);

    /** 分页查询当前用户可见任务。 */
    List<Map<String, Object>> findActorTasks(
            @Param("actor") String actor,
            @Param("includeSystem") boolean includeSystem,
            @Param("limit") Integer limit,
            @Param("offset") Integer offset);

    /** 统计当前用户可见任务总数。 */
    Long countActorTasks(@Param("actor") String actor, @Param("includeSystem") boolean includeSystem);

    /** 批量统计当前页任务的投递进度及当前序号，任务 ID 列表不能为空。 */
    List<Map<String, Object>> deliveryProgressByTaskIds(@Param("taskIds") List<Long> taskIds);

    /** 批量统计当前页任务中全部投递已结束的接收人，任务 ID 列表不能为空。 */
    List<Map<String, Object>> countProcessedRecipientsByTaskIds(@Param("taskIds") List<Long> taskIds);

    /** 统计投递进度及当前序号。 */
    Map<String, Object> deliveryProgress(@Param("taskId") Long taskId);

    /** 统计全部投递已结束的接收人。 */
    Long countProcessedRecipients(@Param("taskId") Long taskId);

    /** 查询账号下次发送时间。 */
    List<Map<String, Object>> findAccountSchedule(@Param("accountKey") String accountKey);

    /** 分页查询消息快照。 */
    List<Map<String, Object>> pageMessages(
            @Param("taskId") Long taskId,
            @Param("limit") Integer limit,
            @Param("offset") Integer offset);

    /** 分页查询接收人快照。 */
    List<Map<String, Object>> pageRecipients(
            @Param("taskId") Long taskId,
            @Param("limit") Integer limit,
            @Param("offset") Integer offset);

    /** 分页查询投递记录。 */
    List<Map<String, Object>> pageDeliveries(
            @Param("taskId") Long taskId,
            @Param("limit") Integer limit,
            @Param("offset") Integer offset);

    /** 分页查询发送尝试。 */
    List<Map<String, Object>> pageAttempts(
            @Param("taskId") Long taskId,
            @Param("limit") Integer limit,
            @Param("offset") Integer offset);

    /** 幂等初始化账号锁记录。 */
    int ensureAccount(@Param("accountKey") String accountKey);

    /** 锁定账号以串行认领和完成。 */
    Map<String, Object> lockAccount(@Param("accountKey") String accountKey);

    /** 读取数据库毫秒时间。 */
    Long databaseTimeMillis();

    /** 仅暂停运行中任务。 */
    int pauseRunningTask(@Param("id") Long id);

    /** 隔离超时发送中的投递。 */
    int markSendingUnknown(@Param("id") Long id);

    /** 结束超时尝试并记录人工核对提示。 */
    int abandonAttempt(@Param("token") String token);

    /** 锁定账号最早的运行任务。 */
    List<Map<String, Object>> lockFirstRunningTask(@Param("accountKey") String accountKey);

    /** 仅锁定当前用户明确指定的运行任务。 */
    List<Map<String, Object>> lockRunningTestTask(@Param("accountKey") String accountKey,
            @Param("taskId") Long taskId, @Param("actor") String actor);

    /** 暂停账号快照失效的任务。 */
    int pauseTask(@Param("id") Long id);

    /** 锁定最早待发送投递并读取发送内容。 */
    List<Map<String, Object>> lockFirstPendingDelivery(@Param("taskId") Long taskId);

    /** 结束没有待发送投递的任务。 */
    int completeTask(@Param("id") Long id);

    /** 将待发送投递原子认领为发送中。 */
    int claimDelivery(@Param("token") String token, @Param("id") Long id);

    /** 记录账号认领令牌及时间。 */
    int claimAccount(
            @Param("token") String token,
            @Param("claimedAt") Long claimedAt,
            @Param("taskId") Long taskId,
            @Param("deliveryId") Long deliveryId,
            @Param("accountKey") String accountKey);

    /** 记录发送尝试。 */
    int insertAttempt(@Param("taskId") Long taskId, @Param("deliveryId") Long deliveryId, @Param("token") String token);

    /** 锁定发送完成对应任务。 */
    Map<String, Object> lockTask(@Param("id") Long id);

    /** 读取投递状态以拒绝迟到结果。 */
    String findDeliveryStatus(@Param("id") Long id);

    /** 保存发送尝试的远端结果。 */
    int finishAttempt(
            @Param("outcome") String outcome,
            @Param("remoteTaskId") String remoteTaskId,
            @Param("code") String code,
            @Param("message") String message,
            @Param("responseSummary") String responseSummary,
            @Param("token") String token);

    /** 按令牌确认投递结果。 */
    int finishDelivery(@Param("status") String status, @Param("id") Long id, @Param("token") String token);

    /** 查询下次投递接收人以选择间隔。 */
    List<Map<String, Object>> findNextRecipient(@Param("taskId") Long taskId);

    /** 按令牌释放账号并设置两类发送时间。 */
    int releaseAccount(
            @Param("delay") Long delay,
            @Param("switchDelay") Long switchDelay,
            @Param("accountKey") String accountKey,
            @Param("token") String token);

    /** 仅结束仍在运行的任务。 */
    int completeRunningTask(@Param("id") Long id);

}
