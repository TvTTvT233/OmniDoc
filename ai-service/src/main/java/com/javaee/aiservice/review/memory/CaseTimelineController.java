package com.javaee.aiservice.review.memory;

import com.javaee.aiservice.security.RequestUserContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/review-m0/cases/{caseId}/conversations/{conversation}/timeline")
@ConditionalOnProperty(name={"ai.memory.enabled","ai.review-m0.persistence.enabled"},havingValue="true")
public class CaseTimelineController {
    private final CaseTimeline service;
    private final RequestUserContext users;
    CaseTimelineController(CaseTimeline service,RequestUserContext users) { this.service=service; this.users=users; }
    private CaseTimeline.Context context(String c,String s,String t) {
        return new CaseTimeline.Context(users.getRequiredUserId(),c,s,t);
    }
    @PostMapping
    public CaseTimeline.Window page(@PathVariable String caseId,@PathVariable String conversation,@RequestHeader("Authorization") String token,
                                    @RequestParam(required=false) String after,@RequestParam(defaultValue="10") int limit,
                                    @RequestParam(defaultValue="false") boolean reverse) {
        return service.page(context(caseId,conversation,token),after,limit,reverse);
    }
    @PostMapping("/{receipt}/seen")
    public Map<String,Long> seen(@PathVariable String caseId,@PathVariable String conversation,@RequestHeader("Authorization") String token,
                                @PathVariable String receipt) {
        return Map.of("seen",service.acknowledge(context(caseId,conversation,token),receipt));
    }
    @GetMapping("/reminders")
    public List<CaseTimeline.Item> reminders(@PathVariable String caseId,@PathVariable String conversation,@RequestHeader("Authorization") String token) {
        return service.reminders(context(caseId,conversation,token));
    }
    @GetMapping("/explain")
    public Map<String,Object> explain(@PathVariable String caseId,@PathVariable String conversation,@RequestHeader("Authorization") String token,
                                      @RequestParam(required=false) String receipt,@RequestParam int ordinal) {
        var item=service.explain(context(caseId,conversation,token),receipt,ordinal);
        return item.<Map<String,Object>>map(i->Map.of("item",i,"answer",i.history()+"。"+i.current()))
                .orElse(Map.of("answer","请先打开回顾并指定本页的条目。"));
    }
}
