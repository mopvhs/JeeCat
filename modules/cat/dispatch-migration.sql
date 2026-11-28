-- MANUAL migration only. MySQL 5.7+/InnoDB. Never run automatically.
CREATE TABLE maoche_dispatch_task (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, actor_id VARCHAR(64) NOT NULL,
 name VARCHAR(128) NOT NULL, account_key VARCHAR(128) NOT NULL, wecom_id VARCHAR(128), status VARCHAR(24) NOT NULL,
 created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 KEY ix_actor(actor_id,id),KEY ix_account(account_key,status,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE maoche_dispatch_message (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,task_id BIGINT NOT NULL,seq INT NOT NULL,type VARCHAR(16) NOT NULL,content TEXT NOT NULL,
 UNIQUE KEY uq_message(task_id,seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE maoche_dispatch_recipient (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,task_id BIGINT NOT NULL,seq INT NOT NULL,
 recipient_key VARCHAR(128) NOT NULL,name VARCHAR(128),type VARCHAR(32),conv_id VARCHAR(256) NOT NULL,
 UNIQUE KEY uq_recipient(task_id,seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE maoche_dispatch_delivery (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,task_id BIGINT NOT NULL,message_id BIGINT NOT NULL,recipient_id BIGINT NOT NULL,
 seq INT NOT NULL,status VARCHAR(24) NOT NULL,token VARCHAR(36), UNIQUE KEY uq_delivery(task_id,seq),KEY ix_pending(task_id,status,seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE maoche_dispatch_attempt (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,task_id BIGINT NOT NULL,delivery_id BIGINT NOT NULL,token VARCHAR(36) NOT NULL,
 finished_at TIMESTAMP(3) NULL,duration_ms BIGINT,outcome VARCHAR(24) NOT NULL,remote_task_id VARCHAR(256),code VARCHAR(128),message TEXT,response_summary MEDIUMTEXT,
 created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),UNIQUE KEY uq_token(token),KEY ix_task(task_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- token retained on UNKNOWN: account is intentionally quarantined until operator reconciliation.
-- Do not clear tokens for live/possibly in-flight requests. No automatic retry or lease takeover.
CREATE TABLE maoche_dispatch_account (
 account_key VARCHAR(128) NOT NULL PRIMARY KEY,next_at BIGINT NOT NULL DEFAULT 0,token VARCHAR(36),
 claimed_at BIGINT,task_id BIGINT,delivery_id BIGINT,
 switch_next_at BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
