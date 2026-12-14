package com.javaee.aiservice.async;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.aiops.MonitoringService;
import com.javaee.aiservice.config.AiRabbitMQConfig;
import com.javaee.aiservice.dto.TextSummarizeDTO;
import com.javaee.aiservice.service.AIService;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpStatusCodeException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class SummaryWorker {
    private static final Logger log = LoggerFactory.getLogger(SummaryWorker.class);
    private static final int MAX_EXECUTIONS = 3;
    private final JdbcTemplate db;
    private final SummaryJobs jobs;
    private final AIService ai;
    private final MonitoringService metrics;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ExecutorService models = new ThreadPoolExecutor(0, 4, 60, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "summary-model");
                thread.setDaemon(true);
                return thread;
            });

    public SummaryWorker(JdbcTemplate db, SummaryJobs jobs, AIService ai, ObjectMapper json, TransactionTemplate tx,
                         MonitoringService metrics) {
        this.metrics = metrics;
        this.db = db;
        this.jobs = jobs;
        this.ai = ai;
        this.json = json;
        this.tx = tx;
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        models.shutdownNow();
    }

    record Task(String id, int execution, TextSummarizeDTO dto, String model, long waitMs) {}

    @RabbitListener(queues = AiRabbitMQConfig.SUMMARY_QUEUE, containerFactory = "summaryListenerFactory",
            concurrency = "${ai.summary.concurrency:1}", ackMode = "MANUAL", messageConverter = "summaryWireConverter")
    public void receive(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        String event = new String(message.getBody(), StandardCharsets.US_ASCII);
        try {
            Task task = tx.execute(status -> claim(event));
            log.info("summary receive event={} redelivered={} claimed={}", event,
                    message.getMessageProperties().isRedelivered(), task != null);
            if (task != null) execute(task);
        } catch (Exception e) {
            log.warn("summary write unavailable event={} error={}", event,e.getClass().getSimpleName());
            channel.basicNack(tag, false, true);
            return;
        }
        channel.basicAck(tag, false);
    }

    private Task claim(String event) {
        var candidates = db.query("""
                SELECT j.id,e.execution,j.content,j.max_length,j.model,
                       TIMESTAMPDIFF(MICROSECOND,j.submitted,NOW(3)) DIV 1000
                FROM ai_summary_event e JOIN ai_summary_job j ON j.id=e.job_id
                WHERE e.id=? AND e.execution=j.execution+1 AND j.status='queued'
                """, (rs,n) -> {
            TextSummarizeDTO dto = new TextSummarizeDTO();
            dto.setContent(rs.getString(3));
            dto.setMaxLength(rs.getInt(4));
            return new Task(rs.getString(1),rs.getInt(2),dto,rs.getString(5),rs.getLong(6));
        },event);
        if (candidates.isEmpty()) return null;
        Task task = candidates.get(0);
        int changed = db.update("""
                UPDATE ai_summary_job SET execution=?,status='running',started=COALESCE(started,NOW(3)),
                    lease_until=TIMESTAMPADD(SECOND,75,NOW(3))
                WHERE id=? AND status='queued' AND execution=?
                """, task.execution(), task.id(), task.execution()-1);
        return changed == 1 ? task : null;
    }

    private void execute(Task task) throws Exception {
        long start = System.nanoTime();
        Future<?> call = null;
        Object result;
        try {
            call = models.submit(() -> {
                log.info("summary model start job={} execution={} queueMs={}",task.id(),task.execution(),task.waitMs());
                metrics.incrementCounter("ai.summary.model.starts");
                return ai.summarize(task.dto(),task.model());
            });
            result = call.get(60,TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
            if (call != null) call.cancel(true);
            boolean permanent = permanent(e);
            tx.executeWithoutResult(status -> retry(task.id(),task.execution(),permanent,false,
                    permanent ? "model rejected request" : "model unavailable"));
            return;
        }
        String encoded = json.writeValueAsString(result);
        int rows = db.update("""
                UPDATE ai_summary_job SET result=?,status='success',finished=NOW(3),lease_until=NULL
                WHERE id=? AND execution=? AND status='running' AND lease_until>NOW(3)
                """,encoded,task.id(),task.execution());
        long elapsed = task.waitMs() + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        if (rows == 1) {
            metrics.incrementCounter("ai.summary.results.committed");
            metrics.recordTimer("ai.summary.endToEnd", elapsed);
        }
        log.info("summary result job={} execution={} committed={} endToEndMs={}", task.id(), task.execution(), rows, elapsed);
    }

    private boolean permanent(Throwable error) {
        for (Throwable e=error; e!=null; e=e.getCause()) {
            if (e instanceof HttpStatusCodeException http) {
                int code = http.getStatusCode().value();
                return code >= 400 && code < 500 && code != 408 && code != 429;
            }
            if (e instanceof IllegalArgumentException || e instanceof IllegalStateException) return true;
        }
        return false;
    }

    private void retry(String id,int execution,boolean permanent,boolean expired,String reason) {
        boolean failed = permanent || execution >= MAX_EXECUTIONS;
        int changed = db.update("""
                UPDATE ai_summary_job SET status=?,error=?,lease_until=NULL,finished=IF(?,NOW(3),NULL)
                WHERE id=? AND status='running' AND execution=? AND (lease_until<=NOW(3))=?
                """,failed ? "failed" : "queued",failed ? reason : null,failed,id,execution,expired);
        log.info("summary recovery job={} execution={} reason={} nextStatus={} changed={}",
                id, execution, reason, failed ? "failed" : "queued", changed);
        if (!failed && changed == 1) jobs.enqueue(id,execution+1,1 << (execution-1));
    }

    @Scheduled(fixedDelay=1000)
    public void recover() {
        try {
            tx.executeWithoutResult(status -> {
                var expired = db.query("""
                        SELECT id,execution FROM ai_summary_job WHERE status='running' AND lease_until<=NOW(3)
                        ORDER BY lease_until LIMIT 20 FOR UPDATE SKIP LOCKED
                        """,(rs,n) -> new Lease(rs.getString(1),rs.getInt(2)));
                for (Lease lease : expired) retry(lease.id(),lease.execution(),false,true,"worker lease expired");
            });
        } catch (org.springframework.dao.DataAccessException e) {
            log.debug("summary lease recovery skipped: {}", e.getClass().getSimpleName());
        }
    }

    record Lease(String id,int execution) {}

    @Scheduled(fixedDelay=3600000)
    public void clean() {
        try {
            db.update("DELETE FROM ai_summary_job WHERE finished < TIMESTAMPADD(HOUR,-48,NOW(3)) LIMIT 500");
        } catch (org.springframework.dao.DataAccessException e) {
            log.debug("summary retention cleanup skipped: {}", e.getClass().getSimpleName());
        }
    }
}
