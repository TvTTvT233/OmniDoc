package com.javaee.aiservice.review.memory;

import com.javaee.aiservice.review.m0.material.MaterialLifecycleService.AssignmentsChanged;
import com.javaee.aiservice.review.m0.material.MaterialLifecycleService.SourceRemoved;
import com.javaee.aiservice.review.m0.model.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
import java.util.*;

@Component
@ConditionalOnProperty(name={"ai.memory.enabled","ai.review-m0.persistence.enabled"},havingValue="true")
@Transactional(propagation=Propagation.MANDATORY)
public class CaseEventWriter {
    private final JdbcTemplate db;
    public CaseEventWriter(JdbcTemplate db) { this.db = db; }

    private Map<String,SortedSet<String>> uses(List<MaterialAssignment> rows, String actor) {
        Map<String,SortedSet<String>> result = new TreeMap<>();
        for (var row : rows) {
            if (row.status() == AssignmentStatus.USER_CONFIRMED && actor.equals(row.decidedBy()))
                result.computeIfAbsent(row.materialId(), ignored -> new TreeSet<>()).add(row.requirementId());
        }
        return result;
    }

    @EventListener
    public void record(AssignmentsChanged change) {
        var before = uses(change.before(), change.actor());
        var after = uses(change.after(), change.actor());
        var ids = new TreeSet<>(before.keySet());
        ids.addAll(after.keySet());
        for (var id : ids) {
            var old = before.getOrDefault(id, Collections.emptySortedSet());
            var fresh = after.getOrDefault(id, Collections.emptySortedSet());
            if (old.equals(fresh)) continue;
            var current = change.current();
            var sources = db.queryForList("SELECT source_id FROM review_m0_material WHERE case_id=? AND material_id=? AND status<>'REMOVED'",
                    String.class,current.caseId(),id);
            if (sources.isEmpty()) continue;
            boolean prior = old.isEmpty() && db.queryForObject("""
                    SELECT COUNT(*) FROM review_m0_material_assignment WHERE case_id=? AND material_id=?
                    AND decided_by=? AND status='USER_CONFIRMED' AND assignment_revision<=?
                    """,Long.class,current.caseId(),id,change.actor(),current.assignmentRevision()) > 0;
            String action = fresh.isEmpty() ? "RELEASE" : !old.isEmpty() ? "CHANGE" : prior ? "RECONFIRM" : "CONFIRM";
            db.update("""
                    INSERT INTO case_memory_event(case_id,actor,action,object_id,source_id,revision,snapshot_id,previous_uses,confirmed_uses)
                    VALUES(?,?,?,?,?,?,?,?,?)
                    """,current.caseId(),change.actor(),action,id,sources.get(0),current.assignmentRevision()+1,
                    current.currentChecklistSnapshotId(),CanonicalJson.write(old),CanonicalJson.write(fresh));
        }
    }

    @EventListener
    public void record(com.javaee.aiservice.review.impact.ImpactService.Confirmation decision) {
        // ImpactService enumerates cases by ID. Take the same lock as material writers before allocating sequence.
        for(var impact : decision.impacts()) {
            if ("RETAIN".equals(impact.status())) continue;
            if(db.queryForList("SELECT case_id FROM review_m0_case WHERE case_id=? AND user_id=? FOR UPDATE",
                    String.class,impact.caseId(),decision.actor()).isEmpty()) continue;
            db.update("INSERT INTO case_memory_event(case_id,actor,action,object_id,revision) VALUES(?,?,?,?,?)",
                    impact.caseId(),decision.actor(),impact.status(),decision.analysisId(),decision.revision());
        }
    }

    @EventListener
    public void record(SourceRemoved event) {
        var source = event.source();
        db.update("INSERT INTO case_memory_event(case_id,actor,action,object_id,source_id,revision) VALUES(?,?,'WITHDRAW',?,?,?)",
                source.caseId(),event.actor(),source.sourceId(),source.sourceId(),source.removedMaterialSetRevision());
    }
}
