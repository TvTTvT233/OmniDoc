package com.javaee.aiservice.review.impact;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.rag.SegmentReadException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;
import static com.javaee.aiservice.review.impact.ImpactService.*;

@RestController
@RequestMapping("/api/review-m0/impact/analyses")
@ConditionalOnProperty(name="ai.review-m0.persistence.enabled", havingValue="true")
public class ImpactController {
    private final ImpactService service;
    private final RequestUserContext users;
    ImpactController(ImpactService service, RequestUserContext users) { this.service = service; this.users = users; }

    @PostMapping
    public View create(@RequestHeader("Authorization") String token, @RequestBody Versions pair) {
        return service.create(users.getRequiredUserId(), token, pair);
    }
    @GetMapping
    public java.util.List<Summary> history(@RequestHeader("Authorization") String token, @RequestParam String documentId) {
        return service.history(users.getRequiredUserId(), token, documentId);
    }
    @GetMapping("/{id}")
    public View read(@RequestHeader("Authorization") String token, @PathVariable String id) {
        return service.read(users.getRequiredUserId(), token, id);
    }
    @PutMapping("/{id}/dependencies/{caseId}")
    public View bind(@RequestHeader("Authorization") String token, @PathVariable String id, @PathVariable String caseId, @RequestBody Link link) {
        return service.bind(users.getRequiredUserId(), token, id, caseId, link);
    }
    @PostMapping("/{id}/confirm")
    public View confirm(@RequestHeader("Authorization") String token, @PathVariable String id, @RequestBody Decision decision) {
        return service.confirm(users.getRequiredUserId(), token, id, decision);
    }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> failure(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message", ex.getReason()));
    }
    @ExceptionHandler(SegmentReadException.class)
    ResponseEntity<?> denied(SegmentReadException ex) {
        return ResponseEntity.status(ex.status()).body(Map.of("message", ex.getMessage()));
    }
}
