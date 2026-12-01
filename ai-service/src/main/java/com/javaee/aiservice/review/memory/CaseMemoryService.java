package com.javaee.aiservice.review.memory;

import com.javaee.aiservice.conversation.service.ConversationService;
import com.javaee.aiservice.review.m0.file.*;
import com.javaee.aiservice.review.m0.model.*;
import com.javaee.aiservice.review.m0.store.ReviewM0PersistenceProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

@Service
@org.springframework.context.annotation.DependsOn({"memorySchemaInitializer", "reviewM0SchemaInitializer"})
@ConditionalOnProperty(name={"ai.memory.enabled","ai.review-m0.persistence.enabled"}, havingValue="true")
public class CaseMemoryService {
    public record Fact(String state, String name, String requirement, String confirmedBy,
                       String confirmedAt, String materialId, String assignmentId) {
        static Fact unavailable(String state) { return new Fact(state,null,null,null,null,null,null); }
    }

    private final JdbcTemplate db;
    private final ConversationService conversations;
    private final ReviewM0FileAccess files;

    public CaseMemoryService(JdbcTemplate db, ConversationService conversations, ReviewM0FileAccess files,
                             ReviewM0PersistenceProperties properties) {
        this.db = db;
        this.conversations = conversations;
        this.files = files;
        if (properties.getSchema().getAutoMigration().isEnabled())
            new ResourceDatabasePopulator(new ClassPathResource("db/case-memory/V001__case_conversation.sql"),
                    new ClassPathResource("db/case-memory/V002__timeline.sql"))
                    .execute(Objects.requireNonNull(db.getDataSource()));
    }

    static ReviewM0Exception missing() {
        return new ReviewM0Exception(ReviewM0ErrorCode.REVIEW_M0_RESOURCE_NOT_FOUND, "Resource unavailable");
    }

    private void requireCase(String owner, String caseId) {
        if (db.queryForList("SELECT case_id FROM review_m0_case WHERE case_id=? AND user_id=?",String.class,caseId,owner).isEmpty())
            throw missing();
    }

    @Transactional
    public String create(String owner, String caseId) {
        requireCase(owner, caseId);
        String id = conversations.createConversation(owner,"案例材料用途").conversationId();
        db.update("INSERT INTO case_memory_conversation(conversation_id,case_id) VALUES(?,?)", id,caseId);
        return id;
    }

    public List<String> list(String owner,String caseId) {
        requireCase(owner,caseId);
        return db.queryForList("""
                SELECT b.conversation_id FROM case_memory_conversation b
                JOIN ai_conversation t ON t.conversation_id=b.conversation_id
                WHERE t.user_id=? AND t.status='ACTIVE' AND b.case_id=?
                ORDER BY t.created_at DESC,t.conversation_id
                """,String.class,owner,caseId);
    }

    public Optional<String> binding(String owner,String conversation) {
        return db.queryForList("""
                SELECT b.case_id FROM case_memory_conversation b JOIN ai_conversation t
                ON t.conversation_id=b.conversation_id WHERE t.user_id=? AND b.conversation_id=?
                """,String.class,owner,conversation).stream().findFirst();
    }

    public List<Fact> facts(String owner,String caseId,String conversation) {
        if (!binding(owner,conversation).filter(caseId::equals).isPresent()) throw missing();
        requireCase(owner,caseId);
        return db.query("""
                SELECT a.assignment_id,a.decided_by,a.created_at,m.material_id,m.submission_file_name,
                       m.status material_status,m.content_digest,m.kind,s.status source_status,s.file_id,
                       s.file_digest,s.storage_version,s.file_size_bytes,r.display_name
                FROM review_m0_case c
                JOIN review_m0_material_assignment a ON a.case_id=c.case_id AND a.assignment_revision=c.assignment_revision
                JOIN review_m0_material m ON m.material_id=a.material_id AND m.case_id=c.case_id
                JOIN review_m0_submission_source s ON s.source_id=m.source_id AND s.case_id=c.case_id
                LEFT JOIN review_m0_checklist_snapshot k ON k.checklist_snapshot_id=c.current_checklist_snapshot_id AND k.case_id=c.case_id AND k.lifecycle='CONFIRMED'
                LEFT JOIN review_m0_requirement_revision r ON r.checklist_revision_id=k.checklist_revision_id AND r.requirement_id=a.requirement_id AND r.enabled=TRUE AND r.applicability='APPLIES'
                WHERE c.case_id=? AND c.user_id=? AND a.status='USER_CONFIRMED'
                ORDER BY a.material_id,a.requirement_id
                """,(row,n)->verify(owner,row),caseId,owner);
    }

    private Fact verify(String owner,ResultSet row) throws SQLException {
        if ("REMOVED".equals(row.getString("source_status")) || "REMOVED".equals(row.getString("material_status")))
            return Fact.unavailable("WITHDRAWN");
        FileArtifactSnapshot live;
        try {
            live = files.getOwnedFile(owner,row.getString("file_id"));
        } catch (OwnedFileAccessException e) {
            return Fact.unavailable(e.kind()==OwnedFileAccessException.Kind.NOT_FOUND ? "UNAVAILABLE" : "UNVERIFIED");
        }
        String digest = row.getString("content_digest");
        if (!live.available() || !Objects.equals(row.getString("file_digest"),live.contentDigest())
                || !Objects.equals(row.getString("storage_version"),live.storageVersion())
                || live.sizeBytes()!=row.getLong("file_size_bytes")
                || !"AVAILABLE".equals(row.getString("material_status"))
                || digest==null || !digest.matches("[0-9a-f]{64}")
                || ("TOP_LEVEL_FILE".equals(row.getString("kind")) && !digest.equals(live.contentDigest()))
                || !owner.equals(row.getString("decided_by")) || row.getString("display_name")==null)
            return Fact.unavailable("RECONFIRM");
        return new Fact("CONFIRMED",row.getString("submission_file_name"),row.getString("display_name"),
                owner,row.getTimestamp("created_at").toInstant().toString(),row.getString("material_id"),row.getString("assignment_id"));
    }

    public String evidence(String owner,String caseId,String conversation,String assignment) {
        return facts(owner,caseId,conversation).stream().filter(f -> assignment.equals(f.assignmentId()))
                .findFirst().orElseThrow(CaseMemoryService::missing).materialId();
    }
}
