-- MySQL：在部署读取 msgid 的应用代码之前执行一次。
-- 保存采集到的微信设备消息 ID；允许为空以兼容历史记录和旧版采集端。
ALTER TABLE maoche_robot_crawler_message
    ADD COLUMN msgid VARCHAR(256) DEFAULT NULL COMMENT '微信设备消息ID，用于获取图片原图' AFTER msgsvrid;
