package com.jeesite.modules.cat.service.dispatch;

import java.nio.file.*;
import com.jeesite.modules.cat.dao.DispatchDao;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.FileSystemResource;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Standalone, offline H2 MySQL-mode regression suite. Never opens a network connection. */
public class DispatchDatabaseTest {
    static void check(boolean value, String label) {
        if (!value) {
            throw new AssertionError(label);
        }
    }

    public static void main(String[] args) throws Exception {
        // 使用内存数据库准备表结构，全程不连接外部服务。
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setUrl("jdbc:h2:mem:dispatch;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        JdbcTemplate db = new JdbcTemplate(ds);
        String sql =
                new String(Files.readAllBytes(Paths.get("modules/cat/dispatch-migration.sql")), "UTF-8");
        for (String statement : sql.replaceAll("(?m)--.*$", "").split(";")) {
            if (!statement.trim().isEmpty()) {
                db.execute(statement);
            }
        }
        DispatchProperties properties = new DispatchProperties();
        properties.setEnabled(true);
        for (int a = 1; a <= 2; a++) {
            DispatchProperties.Account account = new DispatchProperties.Account();
            account.setKey("a" + a);
            account.setWecomId("" + a);
            for (int r = 1; r <= 2; r++) {
                DispatchProperties.Recipient recipient = new DispatchProperties.Recipient();
                recipient.setKey("r" + r);
                recipient.setName("recipient" + r);
                recipient.setType("USER");
                recipient.setConvId("" + (a * 100 + r));
                recipient.setEnabled(true);
                account.getRecipients().add(recipient);
            }
            properties.getAccounts().add(account);
        }
        List<String> calls = new ArrayList<>();
        String[] outcome = {"ACCEPTED"};
        WcrMessageClient fake =
                new WcrMessageClient(properties) {
                    @Override
                    public SendResult send(
                            String account, String conv, String type, String content, String ext) {
                        calls.add(account + ":" + conv + ":" + content);
                        return new SendResult(outcome[0], "remote", "0", "test", "");
                    }
                };
        // Real production mapper SQL; JdbcTemplate below is only fixture setup/assertions.
        // Match core mybatis-config settings without bootstrapping unrelated application plugins.
        org.apache.ibatis.session.Configuration configuration =
                new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setCallSettersOnNulls(true);
        configuration.setJdbcTypeForNull(org.apache.ibatis.type.JdbcType.NULL);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new FileSystemResource(
                "modules/cat/src/main/resources/mappings/modules/cat/DispatchDao.xml"));
        DispatchDao dao = new SqlSessionTemplate(factory.getObject()).getMapper(DispatchDao.class);
        DispatchService service =
                new DispatchService(dao, new DataSourceTransactionManager(ds), properties, fake);
        DraftRequest draft = new DraftRequest();
        draft.setName("offline");
        draft.setAccountKey("a1");
        draft.setRecipientKeys(Arrays.asList("r1", "r2"));
        List<DraftRequest.Message> messages = new ArrayList<>();
        for (int i = 1; i <= 2; i++) {
            DraftRequest.Message m = new DraftRequest.Message();
            m.setType("TEXT");
            m.setContent("m" + i);
            messages.add(m);
        }
        draft.setMessages(messages);
        draft.setMessageIntervalMinMs(1000);
        draft.setMessageIntervalMaxMs(1000);
        draft.setRecipientIntervalMinMs(5000);
        draft.setRecipientIntervalMaxMs(5000);
        // 验证串行发送、间隔限制及暂停恢复后的精确续发。
        org.springframework.transaction.support.TransactionTemplate rollback =
                new org.springframework.transaction.support.TransactionTemplate(
                        new DataSourceTransactionManager(ds));
        rollback.execute(status -> {
            service.create("rollback-owner", draft);
            check(db.queryForObject("select count(*) from maoche_dispatch_task", Integer.class) == 1,
                    "mapper insert participates in Spring transaction");
            status.setRollbackOnly();
            return null;
        });
        check(db.queryForObject("select count(*) from maoche_dispatch_task", Integer.class) == 0,
                "mapper task rolled back");
        check(db.queryForObject("select count(*) from maoche_dispatch_delivery", Integer.class) == 0,
                "mapper deliveries rolled back");
        check(db.queryForObject("select count(*) from maoche_dispatch_message", Integer.class) == 0,
                "mapper messages rolled back");
        check(db.queryForObject("select count(*) from maoche_dispatch_recipient", Integer.class) == 0,
                "mapper recipients rolled back");
        long id = service.create("owner", draft);
        service.action("owner", id, "start");
        Object mappedContent = dao.lockFirstPendingDelivery(id).get(0).get("content");
        check(mappedContent instanceof String,
                "mapper TEXT content must be String, got " + mappedContent.getClass().getName());
        check(dao.pageMessages(id, 20, 0).get(0).get("content") instanceof String,
                "paged message TEXT content must be String");
        service.tick();
        check(calls.equals(Arrays.asList("1:101:m1")), "first recipient first message");
        Map<String, Object> attempt = dao.pageAttempts(id, 20, 0).get(0);
        check("test".equals(attempt.get("message")), "attempt TEXT message mapped as String");
        check("".equals(attempt.get("response_summary")),
                "attempt MEDIUMTEXT response summary mapped as String");
        long messageNext =
                db.queryForObject(
                        "select next_at from maoche_dispatch_account where account_key='1'", Long.class);
        service.tick();
        check(calls.size() == 1, "message interval gates next call");
        service.action("owner", id, "pause");
        db.update("update maoche_dispatch_account set next_at=0,switch_next_at=0");
        service.tick();
        check(calls.size() == 1, "pause");
        service.action("owner", id, "resume");
        outcome[0] = "FAILED";
        service.tick();
        check(calls.get(1).equals("1:101:m2"), "resume exact next message");
        long recipientNext =
                db.queryForObject(
                        "select next_at from maoche_dispatch_account where account_key='1'", Long.class);
        check(recipientNext - messageNext >= 4000, "recipient interval exceeds message interval");
        db.update("update maoche_dispatch_account set next_at=0,switch_next_at=0");
        service.tick();
        check(calls.get(2).equals("1:102:m1"), "failure continues next recipient");
        db.update("update maoche_dispatch_account set next_at=0,switch_next_at=0");
        service.tick();
        check(calls.get(3).equals("1:102:m2"), "failure continues next message");
        check(
                "COMPLETED"
                        .equals(
                                db.queryForObject(
                                        "select status from maoche_dispatch_task where id=?", String.class, id)),
                "completed");
        // 不确定结果必须隔离账号，禁止重复发送。
        long unknown = service.create("owner", draft);
        service.action("owner", unknown, "start");
        outcome[0] = "UNKNOWN";
        db.update("update maoche_dispatch_account set next_at=0,switch_next_at=0");
        service.tick();
        int before = calls.size();
        service.tick();
        check(calls.size() == before, "UNKNOWN never replayed");
        try {
            service.action("owner", unknown, "resume");
            throw new AssertionError("unknown resumed");
        } catch (IllegalArgumentException expected) {
        }
        draft.setAccountKey("a2");
        long other = service.create("owner", draft);
        service.action("owner", other, "start");
        outcome[0] = "ACCEPTED";
        service.tick();
        check(calls.size() == before + 1 && calls.get(before).startsWith("2:"), "account isolation");
        service.action("owner", other, "cancel");
        db.update("update maoche_dispatch_account set next_at=0,switch_next_at=0");
        service.tick();
        check(calls.size() == before + 1, "cancel stops pending");
        try {
            service.detail("intruder", other);
            throw new AssertionError("ownership bypass");
        } catch (IllegalArgumentException expected) {
        }
        // 跨任务切换必须遵守接收人间隔，而非上一条消息间隔。
        long switchTask = service.create("owner", draft);
        service.action("owner", switchTask, "start");
        db.update(
                "update maoche_dispatch_account set next_at=0,switch_next_at=9999999999999 where"
                        + " account_key='2'");
        service.tick();
        check(calls.size() == before + 1, "cross-task recipient interval");
        db.update("update maoche_dispatch_account set switch_next_at=0 where account_key='2'");
        service.tick();
        check(calls.size() == before + 2, "cross-task resumes after delay");
        // 迟到结果不能覆盖 UNKNOWN 状态，也不能解除账号隔离。
        Map<String, Object> abandoned =
                db.queryForMap(
                        "select d.*,a.account_key from maoche_dispatch_delivery d join maoche_dispatch_account"
                                + " a on a.delivery_id=d.id where d.task_id=? and d.status='UNKNOWN'",
                        unknown);
        java.lang.reflect.Method finish =
                DispatchService.class.getDeclaredMethod(
                        "finish", Map.class, WcrMessageClient.SendResult.class);
        finish.setAccessible(true);
        finish.invoke(
                service, abandoned, new WcrMessageClient.SendResult("ACCEPTED", "late", "0", "late", ""));
        check(
                "UNKNOWN"
                        .equals(
                                db.queryForObject(
                                        "select status from maoche_dispatch_delivery where id=?",
                                        String.class,
                                        abandoned.get("id"))),
                "late result cannot release UNKNOWN");
        properties.getAccounts().get(1).setWecomId("01");
        try {
            service.create("owner", draft);
            throw new AssertionError("noncanonical account accepted");
        } catch (IllegalArgumentException expected) {
        }
        properties.getAccounts().get(1).setWecomId("2");
        properties.getAccounts().get(1).getRecipients().get(1).setConvId("201");
        try {
            service.create("owner", draft);
            throw new AssertionError("duplicate conversation accepted");
        } catch (IllegalArgumentException expected) {
        }
        System.out.println(
                "PASS: serial order, two intervals, failure continuation, account isolation,"
                        + " pause/resume/cancel, UNKNOWN quarantine, ownership,"
                        + " real MyBatis XML, Spring rollback, TEXT String mappings");
    }
}
