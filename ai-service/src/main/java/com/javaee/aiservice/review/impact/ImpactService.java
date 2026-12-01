package com.javaee.aiservice.review.impact;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.client.DocumentReadAccessClient;
import com.javaee.aiservice.review.m0.store.ReviewM0PersistenceProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static com.javaee.aiservice.review.impact.ClauseDiff.*;

@Service
@ConditionalOnProperty(name="ai.review-m0.persistence.enabled", havingValue="true")
public class ImpactService {
    public record Versions(String documentId, int oldVersion, int newVersion) {}
    public record Preview(List<Line> oldLines, List<Line> newLines, List<Change> changes) {}
    public record Scope(Set<Integer> oldLines, boolean includesAdditions) {}
    public record Link(int expectedRevision, int expectedBinding, Scope scope) {}
    public record Decision(int expectedRevision, List<Change> changes) {}
    public record Impact(String caseId, String title, String status, Scope scope, List<Change> reasons) {}
    public record Confirmed(List<Change> changes, List<Impact> impacts) {}
    public record CaseLink(String caseId, String title, int revision, String relation, Scope scope) {}
    public record Analysis(String id, Versions versions, int revision, Preview preview, Confirmed confirmed) {}
    public record View(Analysis analysis, List<CaseLink> cases) {}
    public record Confirmation(String actor,String analysisId,int revision,List<Impact> impacts) {}
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher events;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final NoticeVersions versions;
    private final DocumentReadAccessClient access;

    ImpactService(JdbcTemplate db, ObjectMapper mapper, NoticeVersions versions,
                  DocumentReadAccessClient access, ReviewM0PersistenceProperties properties) {
        this.db = db;
        this.mapper = mapper;
        this.versions = versions;
        this.access = access;
        if (properties.getSchema().getAutoMigration().isEnabled())
            new ResourceDatabasePopulator(new ClassPathResource("db/rule-impact/V001__rule_impact.sql"))
                    .execute(Objects.requireNonNull(db.getDataSource()));
    }

    public View create(String owner, String token, Versions pair) {
        if (pair.documentId() == null || !pair.documentId().matches("[a-zA-Z0-9_-]{1,64}")
                || pair.oldVersion() < 1 || pair.oldVersion() >= pair.newVersion()) throw invalid("请选择同一通知的先后两个版本");
        var old = lines(versions.read(pair.documentId(), pair.oldVersion(), token));
        var fresh = lines(versions.read(pair.documentId(), pair.newVersion(), token));
        var preview = new Preview(old, fresh, propose(old, fresh));
        var id = UUID.randomUUID().toString();
        db.update("INSERT INTO rule_impact_analysis(analysis_id,owner_id,document_id,old_version,new_version,revision,preview_json) VALUES(?,?,?,?,?,0,?)",
                id, owner, pair.documentId(), pair.oldVersion(), pair.newVersion(), encode(preview));
        return new View(new Analysis(id, pair, 0, preview, null), cases(owner, pair));
    }

    private Analysis load(String owner, String token, String id, boolean lock) {
        var rows = db.query("SELECT * FROM rule_impact_analysis WHERE owner_id=? AND analysis_id=?" + (lock ? " FOR UPDATE" : ""),
                (rs,n) -> new Analysis(id, new Versions(rs.getString("document_id"), rs.getInt("old_version"), rs.getInt("new_version")),
                        rs.getInt("revision"), decode(rs.getString("preview_json"), Preview.class),
                        decode(rs.getString("confirmed_json"), Confirmed.class)), owner, id);
        if (rows.isEmpty()) throw missing();
        var analysis = rows.get(0);
        access.assertCanRead(analysis.versions().documentId(), owner, token);
        return analysis;
    }
    public record Summary(String id, int oldVersion, int newVersion, boolean confirmed) {}
    public List<Summary> history(String owner, String token, String documentId) {
        access.assertCanRead(documentId, owner, token);
        return db.query("""
                SELECT analysis_id,old_version,new_version,confirmed_json IS NOT NULL AS decided
                FROM rule_impact_analysis WHERE owner_id=? AND document_id=?
                ORDER BY created_at DESC,analysis_id DESC LIMIT 50
                """, (rs,n) -> new Summary(rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getBoolean(4)), owner,documentId);
    }
    public View read(String owner, String token, String id) {
        var a = load(owner, token, id, false);
        return new View(a, cases(owner, a.versions()));
    }
    private List<CaseLink> cases(String owner, Versions pair) {
        return db.query("""
            SELECT c.case_id,c.title,d.document_id,d.old_version,d.revision,d.scope_json
            FROM review_m0_case c LEFT JOIN rule_impact_dependency d ON d.case_id=c.case_id
            WHERE c.user_id=? ORDER BY c.case_id
            """, (rs,n) -> {
            String doc = rs.getString("document_id");
            String relation = doc == null ? "UNKNOWN" : !doc.equals(pair.documentId()) ? "OTHER"
                    : rs.getInt("old_version") == pair.oldVersion() ? "MATCH" : "VERSION";
            return new CaseLink(rs.getString("case_id"), rs.getString("title"), rs.getInt("revision"), relation,
                    relation.equals("MATCH") ? decode(rs.getString("scope_json"), Scope.class) : null);
        }, owner);
    }
    @Transactional
    public View bind(String owner, String token, String id, String caseId, Link link) {
        var a = load(owner, token, id, true);
        requireDraft(a, link.expectedRevision());
        var scope = link.scope();
        if (scope == null || scope.oldLines() == null || scope.oldLines().contains(null)
                || !a.preview().oldLines().stream().map(Line::number).toList().containsAll(scope.oldLines()))
            throw invalid("关联的旧版行号无效");
        if (db.queryForList("SELECT case_id FROM review_m0_case WHERE case_id=? AND user_id=? FOR UPDATE",String.class,caseId,owner).isEmpty())
            throw missing();
        var current = db.queryForList("SELECT revision FROM rule_impact_dependency WHERE case_id=? FOR UPDATE", Integer.class, caseId);
        int revision = current.isEmpty() ? 0 : current.get(0);
        if (revision != link.expectedBinding()) throw conflict();
        if (revision == 0)
            db.update("INSERT INTO rule_impact_dependency(document_id,old_version,scope_json,case_id,revision) VALUES(?,?,?,?,1)",
                    a.versions().documentId(), a.versions().oldVersion(), encode(scope), caseId);
        else
            db.update("UPDATE rule_impact_dependency SET document_id=?,old_version=?,scope_json=?,revision=revision+1 WHERE case_id=?",
                    a.versions().documentId(), a.versions().oldVersion(), encode(scope), caseId);
        db.update("UPDATE rule_impact_analysis SET revision=revision+1 WHERE analysis_id=?", id);
        return read(owner, token, id);
    }

    @Transactional
    public View confirm(String owner, String token, String id, Decision decision) {
        var a = load(owner, token, id, true);
        var bindings = cases(owner, a.versions());
        if (a.confirmed() != null && Objects.equals(a.confirmed().changes(), decision.changes()))
            return new View(a, bindings);
        requireDraft(a, decision.expectedRevision());
        validate(a.preview().changes(), decision.changes());
        var impacts = bindings.stream().filter(c -> !c.relation().equals("OTHER"))
                .map(c -> impact(c, decision.changes())).toList();
        var confirmed = new Confirmed(decision.changes(), impacts);
        db.update("UPDATE rule_impact_analysis SET revision=revision+1,confirmed_json=? WHERE analysis_id=?", encode(confirmed), id);
        events.publishEvent(new Confirmation(owner,id,a.revision()+1,impacts));
        return new View(new Analysis(id, a.versions(), a.revision()+1, a.preview(), confirmed), bindings);
    }
    static Impact impact(CaseLink c, List<Change> changes) {
        if (c.scope() == null) return new Impact(c.caseId(), c.title(), "VERIFY_LINK", null, List.of());
        var reasons = changes.stream().filter(d -> d.kind() != Kind.REJECT)
                .filter(d -> d.oldLine() == null ? c.scope().includesAdditions() : c.scope().oldLines().contains(d.oldLine())).toList();
        boolean material = reasons.stream().anyMatch(d -> d.kind() != Kind.WORDING);
        return new Impact(c.caseId(), c.title(), material ? "REVIEW" : "RETAIN", c.scope(), reasons);
    }
    private void requireDraft(Analysis a, int revision) {
        if (a.confirmed() != null || a.revision() != revision) throw conflict();
    }
    private ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "资源不存在或无权访问"); }
    private ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT, "记录已更新，请重新读取后核对"); }
    private String encode(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法保存分析", e); }
    }
    private <T> T decode(String json, Class<T> type) {
        try { return json == null ? null : mapper.readValue(json, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("分析存储异常", e); }
    }
}
