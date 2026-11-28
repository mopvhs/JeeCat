package com.jeesite.modules.cat.entity;

import com.jeesite.common.entity.DataEntity;
import com.jeesite.common.mybatis.annotation.Column;
import com.jeesite.common.mybatis.annotation.Table;

/** 发单任务实体；数据库状态与框架通用状态分开映射。 */
@Table(name = "maoche_dispatch_task", alias = "a", columns = {
    @Column(name = "id", attrName = "iid", isPK = true),
    @Column(name = "actor_id", attrName = "actorId"),
    @Column(name = "name", attrName = "name"),
    @Column(name = "account_key", attrName = "accountKey"),
    @Column(name = "wecom_id", attrName = "wecomId"),
    @Column(name = "status", attrName = "dispatchStatus"),
    @Column(name = "created_at", attrName = "createdAt")
})
public class DispatchTaskDO extends DataEntity<DispatchTaskDO> {
    private static final long serialVersionUID = 1L;
    private Long iid;

    public Long getIid() {
        return iid;
    }

    public void setIid(Long iid) {
        this.iid = iid;
    }

    private String actorId;

    public String getActorId() {
        return actorId;
    }

    public void setActorId(String actorId) {
        this.actorId = actorId;
    }

    private String name;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    private String accountKey;

    public String getAccountKey() {
        return accountKey;
    }

    public void setAccountKey(String accountKey) {
        this.accountKey = accountKey;
    }

    private String wecomId;

    public String getWecomId() {
        return wecomId;
    }

    public void setWecomId(String wecomId) {
        this.wecomId = wecomId;
    }

    private String dispatchStatus;

    public String getDispatchStatus() {
        return dispatchStatus;
    }

    public void setDispatchStatus(String dispatchStatus) {
        this.dispatchStatus = dispatchStatus;
    }

    private java.util.Date createdAt;

    public java.util.Date getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(java.util.Date createdAt) {
        this.createdAt = createdAt;
    }

    @Override
    public String getId() {
        return iid == null ? "" : iid.toString();
    }

    @Override
    public void setId(String id) {
        iid = id == null || id.trim().isEmpty() ? null : Long.valueOf(id);
    }
}
