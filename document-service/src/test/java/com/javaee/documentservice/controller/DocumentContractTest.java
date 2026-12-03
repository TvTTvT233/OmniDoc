package com.javaee.documentservice.controller;

import com.javaee.common.exception.GlobalExceptionHandler;
import com.javaee.documentservice.dto.DocumentUpdateDTO;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.DocumentService;
import com.javaee.documentservice.service.DocumentVersionConflict;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DocumentContractTest {
    private final DocumentService service = mock(DocumentService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        DocumentController controller = new DocumentController();
        RequestUserContext user = mock(RequestUserContext.class);
        when(user.getRequiredUserId()).thenReturn(1L);
        ReflectionTestUtils.setField(controller, "documentService", service);
        ReflectionTestUtils.setField(controller, "requestUserContext", user);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(), new DocumentExceptionHandler()).build();
    }

    @Test
    void staleSaveReturnsHttpConflictWithBothVersions() throws Exception {
        when(service.update(eq("d"), any(DocumentUpdateDTO.class), eq(1L)))
                .thenThrow(new DocumentVersionConflict(1, 3));
        mvc.perform(put("/api/documents/d").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseVersion\":1,\"content\":\"text\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.errorCode").value("DOCUMENT_VERSION_CONFLICT"))
                .andExpect(jsonPath("$.data.baseVersion").value(1))
                .andExpect(jsonPath("$.data.currentVersion").value(3));
    }

    @Test
    void fractionalVersionCannotBeRoundedByJsonBinding() throws Exception {
        mvc.perform(put("/api/documents/d").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseVersion\":1.2}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void unexpectedWriteFailureReturnsHttp500() throws Exception {
        when(service.update(eq("d"), any(DocumentUpdateDTO.class), eq(1L)))
                .thenThrow(new RuntimeException("commit failed"));
        mvc.perform(put("/api/documents/d").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseVersion\":1,\"title\":\"title\"}"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value(500));
    }
}
