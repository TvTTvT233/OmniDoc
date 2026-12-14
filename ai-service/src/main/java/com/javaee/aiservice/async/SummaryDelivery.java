package com.javaee.aiservice.async;

import com.javaee.aiservice.config.AiRabbitMQConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

@Component
public class SummaryDelivery {
    private static final Logger log = LoggerFactory.getLogger(SummaryDelivery.class);
    static final int MAX_SENDS = 12;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RabbitTemplate publisher;

    public SummaryDelivery(JdbcTemplate db, TransactionTemplate tx, ConnectionFactory connection) {
        this.db = db;
        this.tx = tx;
        publisher = new RabbitTemplate(connection);
        publisher.setMandatory(true);
    }

    record Event(String id, String job, int execution, int attempt) {}

    @Scheduled(fixedDelay = 500)
    public void dispatch() {
        try {
            for (int i = 0; i < 20; i++) {
                Event event = tx.execute(status -> claim());
                if (event == null) return;
                String failure = event.attempt() > MAX_SENDS ? "publish lease expired" : publish(event);
                tx.executeWithoutResult(status -> settle(event, failure));
            }
        } catch (org.springframework.dao.DataAccessException e) {
            log.debug("summary outbox dispatch skipped: {}", e.getClass().getSimpleName());
        }
    }

    private Event claim() {
        var candidates = db.query("""
                SELECT id,job_id,execution,attempts FROM ai_summary_event
                WHERE state='pending' AND due<=NOW(3) ORDER BY due,id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs,n) -> new Event(rs.getString(1),rs.getString(2),rs.getInt(3),rs.getInt(4)+1));
        if (candidates.isEmpty()) return null;
        Event event = candidates.get(0);
        db.update("UPDATE ai_summary_event SET attempts=?,due=TIMESTAMPADD(SECOND,15,NOW(3)) WHERE id=?",
                event.attempt(), event.id());
        return event;
    }

    private String publish(Event event) {
        CorrelationData correlation = new CorrelationData(event.id() + "/" + event.attempt());
        MessageProperties props = new MessageProperties();
        props.setContentType("text/plain");
        props.setMessageId(event.id());
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        try {
            publisher.send(AiRabbitMQConfig.AI_EXCHANGE, AiRabbitMQConfig.SUMMARY_KEY,
                    new Message(event.id().getBytes(StandardCharsets.US_ASCII), props), correlation);
            var confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (correlation.getReturned() != null) return "unroutable";
            return confirm.isAck() ? null : "broker nack";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    private void settle(Event event, String failure) {
        boolean exhausted = failure != null && event.attempt() >= MAX_SENDS;
        String state = failure == null ? "sent" : exhausted ? "failed" : "pending";
        int rows = db.update("""
                UPDATE ai_summary_event SET state=?,reason=?,due=TIMESTAMPADD(SECOND,?,NOW(3))
                WHERE id=? AND state='pending' AND attempts=?
                """, state, failure, Math.min(60, 1 << Math.min(6,event.attempt()-1)), event.id(), event.attempt());
        if (rows == 1 && exhausted) {
            db.update("""
                    UPDATE ai_summary_job SET status='failed',finished=NOW(3),error='delivery exhausted'
                    WHERE id=? AND status='queued' AND execution=?
                    """, event.job(), event.execution()-1);
        }
        log.info("summary publish job={} event={} attempt={} state={} reason={} updated={}",
                event.job(), event.id(), event.attempt(), state, failure, rows);
    }
}
