package com.jeesite.modules.cat.dao;

import com.jeesite.common.dao.CrudDao;
import com.jeesite.common.mybatis.annotation.MyBatisDao;
import com.jeesite.modules.cat.entity.MaocheRuleDO;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 操作日志表DAO接口
 * @author YHQ
 * @version 2023-10-21
 */
@MyBatisDao
public interface MaocheRuleDao extends CrudDao<MaocheRuleDO> {

    List<MaocheRuleDO> findByKeyNameLike(@Param("keyNamePattern") String keyNamePattern);

    int addDispatchRecipientRule(MaocheRuleDO rule);

    int updateDispatchRecipientRule(MaocheRuleDO rule);

    int deleteById(@Param("id") String id);
}
