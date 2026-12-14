package com.javaee.aiservice.async;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.controller.AsyncAIController;
import com.javaee.aiservice.security.RequestUserContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.MessageDigest;
import java.sql.ResultSet;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SummaryRollbackTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AsyncAIJobService legacy = mock(AsyncAIJobService.class);
    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void closedNode() {
        var controller = new AsyncAIController();
        var identity = mock(RequestUserContext.class);
        when(identity.getRequiredUserId()).thenReturn("11");
        ReflectionTestUtils.setField(controller, "requestUserContext", identity);
        ReflectionTestUtils.setField(controller, "asyncAIJobService", legacy);
        ReflectionTestUtils.setField(controller, "summaries", new SummaryJobs(db, json));
        ReflectionTestUtils.setField(controller, "acceptSummaries", false);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void replayUsesAuthenticatedOwnerAndCanonicalInput() throws Exception {
        var row = mock(ResultSet.class);
        when(row.getBytes("fingerprint")).thenReturn(MessageDigest.getInstance("SHA-256")
                .digest(json.writeValueAsBytes(List.of("hello", 200, "qwen3.7-max-2026-05-20"))));
        when(row.getString("id")).thenReturn("sum-original");
        when(row.getBytes("owner_id")).thenReturn(new byte[]{'1','1'});
        when(row.getString("status")).thenReturn("running");
        when(db.query(contains("request_key=?"), any(RowMapper.class), eq("11"), eq("key")))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
        when(db.query(contains("WHERE id=?"), any(RowMapper.class), eq("sum-original")))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));

        mvc.perform(post("/api/ai/async/summarize").header("Idempotency-Key","key")
                        .contentType("application/json").content("{\"content\":\"hello\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.jobId").value("sum-original"))
                .andExpect(jsonPath("$.data.status").value("running"));
        mvc.perform(post("/api/ai/async/summarize").header("Idempotency-Key","key")
                        .contentType("application/json").content("{\"content\":\" hello\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(409));
        verifyNoInteractions(legacy);
        verify(db, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void unknownKeyRemainsRetryable() throws Exception {
        mvc.perform(post("/api/ai/async/summarize").header("Idempotency-Key","unseen")
                        .contentType("application/json").content("{\"content\":\"hello\"}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(503));
        verifyNoInteractions(legacy);
        verify(db, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void missingKeyUsesLegacySubmission() throws Exception {
        mvc.perform(post("/api/ai/async/summarize")
                        .contentType("application/json").content("{\"content\":\"hello\"}"))
                .andExpect(status().isOk());
        verify(legacy).submit(eq("summarize"), any(), isNull(), eq("11"));
        verifyNoInteractions(db);
    }
}
