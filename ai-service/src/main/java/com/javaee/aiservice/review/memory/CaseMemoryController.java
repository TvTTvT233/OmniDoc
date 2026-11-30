package com.javaee.aiservice.review.memory;

import com.javaee.aiservice.review.m0.api.ReviewM0Controller;
import com.javaee.aiservice.security.RequestUserContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/review-m0/cases/{caseId}/conversations")
@ConditionalOnProperty(name={"ai.memory.enabled","ai.review-m0.persistence.enabled"}, havingValue="true")
public class CaseMemoryController {
    private final CaseMemoryService memory;
    private final RequestUserContext users;
    private final ReviewM0Controller materials;

    public CaseMemoryController(CaseMemoryService memory, RequestUserContext users, ReviewM0Controller materials) {
        this.memory=memory;
        this.users=users;
        this.materials=materials;
    }

    @PostMapping
    public Map<String,String> create(@PathVariable String caseId) {
        return Map.of("conversationId",memory.create(users.getRequiredUserId(),caseId));
    }

    @GetMapping
    public List<String> list(@PathVariable String caseId) {
        return memory.list(users.getRequiredUserId(),caseId);
    }

    @GetMapping("/{conversation}/facts")
    public List<CaseMemoryService.Fact> facts(@PathVariable String caseId,@PathVariable String conversation) {
        return memory.facts(users.getRequiredUserId(),caseId,conversation);
    }

    @GetMapping("/{conversation}/evidence/{assignment}")
    public ResponseEntity<StreamingResponseBody> evidence(@PathVariable String caseId,
            @PathVariable String conversation,@PathVariable String assignment) {
        String material = memory.evidence(users.getRequiredUserId(),caseId,conversation,assignment);
        return materials.download(caseId,material);
    }
}
