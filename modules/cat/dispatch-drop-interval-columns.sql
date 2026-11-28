-- 仅供旧版数据库手工升级；新建库使用 dispatch-migration.sql，不执行此脚本。
-- MySQL 5.7+ / InnoDB。先备份，并确认下列四列全部存在。
-- 停止调度、暂停写入并等待在途请求完成；部署不再读写这四列的新代码后执行。
-- 本操作永久删除旧间隔配置，不可重复执行；回滚旧程序需要恢复旧表结构/数据。
-- 不删除账号锁、next_at 或 switch_next_at，避免破坏在途状态和已有冷却时间。
ALTER TABLE maoche_dispatch_task
    DROP COLUMN message_min,
    DROP COLUMN message_max,
    DROP COLUMN recipient_min,
    DROP COLUMN recipient_max;
