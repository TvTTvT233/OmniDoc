package com.javaee.aiservice.async;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.dto.TextSummarizeDTO;
import com.javaee.aiservice.model.ModelType;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

@Service
public class SummaryJobs {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public SummaryJobs(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional
    public AsyncAIJobVO submit(TextSummarizeDTO dto, String model, String owner, String key, boolean acceptNew) {
        if (key != null && !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Idempotency-Key");
        }
        int length = dto.getMaxLength() == null ? 200 : dto.getMaxLength();
        if (dto.getContent() == null || dto.getContent().isBlank() || length <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid summary input");
        }
        String effectiveModel = ModelType.fromCode(model).getCode();
        byte[] fingerprint = digest(List.of(dto.getContent(), length, effectiveModel));
        if (!acceptNew) {
            return get(requireMatchingId(owner, key, fingerprint), owner, false);
        }
        String candidate = "sum-" + UUID.randomUUID();
        db.update("""
                INSERT INTO ai_summary_job(id, owner_id, request_key, fingerprint, content, max_length, model)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id
                """, candidate, owner, key, fingerprint, dto.getContent(), length, effectiveModel);
        String id = key == null ? candidate : requireMatchingId(owner, key, fingerprint);
        if (candidate.equals(id)) enqueue(id, 1, 0);
        return get(id, owner, false);
    }

    private String requireMatchingId(String owner, String key, byte[] fingerprint) {
        var ids = db.query("""
                SELECT id, fingerprint FROM ai_summary_job WHERE owner_id=? AND request_key=? FOR SHARE
                """, (rs, n) -> {
            if (!MessageDigest.isEqual(rs.getBytes("fingerprint"), fingerprint)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Key already used with different input");
            }
            return rs.getString("id");
        }, owner, key);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "New summary submissions are paused here; retry with the same key");
        }
        return ids.get(0);
    }

    private byte[] digest(List<?> values) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(values));
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            throw new IllegalStateException("Cannot fingerprint summary");
        }
    }

    void enqueue(String id, int execution, int delaySeconds) {
        db.update("""
                INSERT INTO ai_summary_event(id,job_id,execution,due)
                VALUES (?,?,?,TIMESTAMPADD(SECOND,?,NOW(3)))
                """, UUID.randomUUID().toString(), id, execution, delaySeconds);
    }

    public AsyncAIJobVO get(String id, String owner, boolean admin) {
        var jobs = db.query("""
                SELECT id,owner_id,model,status,submitted,started,finished,result,error
                FROM ai_summary_job WHERE id=?
                """, (rs, n) -> {
            if (!admin && !owner.equals(new String(rs.getBytes("owner_id"), StandardCharsets.UTF_8))) {
                throw new SecurityException("无权访问该异步任务");
            }
            AsyncAIJobVO job = new AsyncAIJobVO();
            job.setJobId(id);
            job.setUserId(new String(rs.getBytes("owner_id"), StandardCharsets.UTF_8));
            job.setType("summarize");
            job.setModel(rs.getString("model"));
            job.setStatus(rs.getString("status"));
            job.setSubmittedAt(millis(rs, "submitted"));
            job.setStartedAt(millis(rs, "started"));
            job.setFinishedAt(millis(rs, "finished"));
            job.setError(rs.getString("error"));
            if (rs.getString("result") != null) {
                try {
                    job.setResult(json.readTree(rs.getString("result")));
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("Unreadable summary result");
                }
            }
            return job;
        }, id);
        if (jobs.isEmpty()) throw new IllegalArgumentException("异步任务不存在: " + id);
        return jobs.get(0);
    }

    private static Long millis(ResultSet rs, String field) throws SQLException {
        var value = rs.getTimestamp(field);
        return value == null ? null : value.getTime();
    }
}
