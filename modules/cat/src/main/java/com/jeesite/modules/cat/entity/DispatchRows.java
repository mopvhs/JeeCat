package com.jeesite.modules.cat.entity;

import java.util.LinkedHashMap;

/** 保留 JDBC 原响应中值为 null 的列，不改变全局 MyBatis 配置。 */
public final class DispatchRows {
    private DispatchRows() {
    }
    /** Task 查询保留的可空字段。 */
    public static class Task extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        public Task() {
            put("wecom_id", null);
        }
    }
    /** Recipient 查询保留的可空字段。 */
    public static class Recipient extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        public Recipient() {
            put("name", null);
            put("type", null);
        }
    }
    /** Delivery 查询保留的可空字段。 */
    public static class Delivery extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        public Delivery() {
            put("token", null);
        }
    }
    /** Attempt 查询保留的可空字段。 */
    public static class Attempt extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        public Attempt() {
            put("finished_at", null);
            put("duration_ms", null);
            put("remote_task_id", null);
            put("code", null);
            put("message", null);
            put("response_summary", null);
        }
    }
    /** Account 查询保留的可空字段。 */
    public static class Account extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        public Account() {
            put("token", null);
            put("claimed_at", null);
            put("task_id", null);
            put("delivery_id", null);
        }
    }
    /** Progress 查询保留的可空字段。 */
    public static class Progress extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        public Progress() {
            put("current_seq", null);
        }
    }
}
