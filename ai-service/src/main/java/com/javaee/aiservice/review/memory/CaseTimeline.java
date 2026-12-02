package com.javaee.aiservice.review.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.review.m0.file.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.javaee.aiservice.review.m0.model.ReviewM0Exception;
import com.javaee.aiservice.review.m0.model.ReviewM0ErrorCode;
import java.util.*;
import java.util.regex.Pattern;
import static com.javaee.aiservice.review.memory.CaseMemoryService.missing;

@Service
@ConditionalOnProperty(name={"ai.memory.enabled","ai.review-m0.persistence.enabled"},havingValue="true")
public class CaseTimeline {
    public record Context(String owner,String caseId,String conversation,String token) {}
    public record Item(long seq,String action,String history,String current,String assignmentId,String analysisId,
                       Integer oldLine,Integer newLine) {}
    public record Window(String receipt,long start,long last,long ceiling,List<Item> items,String coverage) {}
    private record Bounds(long start,long last,long ceiling,boolean reverse) {}
    private final JdbcTemplate db;
    private final CaseMemoryService memory;
    private final ReviewM0FileAccess files;
    private final com.javaee.aiservice.review.impact.ImpactService impacts;
    private final ObjectMapper json;

    public CaseTimeline(JdbcTemplate db, CaseMemoryService memory, ReviewM0FileAccess files,ObjectMapper json,com.javaee.aiservice.review.impact.ImpactService impacts) {
        this.impacts=impacts;
        this.db=db; this.memory=memory; this.files=files; this.json=json;
    }

    private void authorize(Context c) {
        if (!memory.list(c.owner,c.caseId).contains(c.conversation)) throw missing();
    }

    private Bounds bounds(Context c,String receipt) {
        return db.query("""
                SELECT start_seq,last_seq,ceiling,reverse_page FROM case_memory_page WHERE receipt=? AND conversation_id=?
                """,(r,n)->new Bounds(r.getLong(1),r.getLong(2),r.getLong(3),r.getBoolean(4)),receipt,c.conversation)
                .stream().findFirst().orElseThrow(CaseMemoryService::missing);
    }

    private long seen(Context c) {
        return db.queryForObject("SELECT COALESCE(MAX(seen),0) FROM case_memory_read_position WHERE case_id=? AND user_id=?",
                Long.class,c.caseId,c.owner);
    }

    @Transactional
    public Window page(Context c,String after,int limit,boolean reverse) {
        authorize(c);
        if (limit<1 || limit>50) throw new ReviewM0Exception(ReviewM0ErrorCode.REVIEW_M0_REQUEST_INVALID,"Invalid page size");
        long start, ceiling;
        if (after==null) {
            start=seen(c);
            ceiling=db.queryForObject("SELECT COALESCE(MAX(seq),0) FROM case_memory_event WHERE case_id=?",Long.class,c.caseId);
        } else {
            var prev=bounds(c,after);
            start=prev.last; ceiling=prev.ceiling; reverse=prev.reverse;
        }
        var events=rows(c,start,ceiling,limit);
        var items=new ArrayList<>(events.stream().map(row->render(c,row)).toList());
        long last=items.isEmpty()?start:items.get(items.size()-1).seq;
        String id=UUID.randomUUID().toString();
        db.update("INSERT INTO case_memory_page(receipt,conversation_id,start_seq,last_seq,ceiling,reverse_page) VALUES(?,?,?,?,?,?)",
                id,c.conversation,start,last,ceiling,reverse);
        if(reverse) Collections.reverse(items);
        String coverage=db.queryForObject("""
                SELECT CASE WHEN c.created_at<m.installed_at
                    THEN CONCAT('旧案例：变更记录自 ',m.installed_at,' 起启用。更早用途请查当前材料。')
                    ELSE CONCAT('案例创建于 ',c.created_at,'。') END
                FROM review_m0_case c CROSS JOIN case_memory_rollout m WHERE c.case_id=? AND m.id=1
                """,String.class,c.caseId);
        return new Window(id,start,last,ceiling,items,coverage);
    }

    @Transactional
    public long acknowledge(Context c,String receipt) {
        // Serialize first-time acknowledgements too, before taking a repeatable-read snapshot.
        if(db.queryForList("SELECT case_id FROM review_m0_case WHERE user_id=? AND case_id=? FOR UPDATE",
                String.class,c.owner,c.caseId).isEmpty()) throw missing();
        authorize(c);
        var page=bounds(c,receipt);
        long seen=seen(c);
        if(seen<page.start) throw new ReviewM0Exception(ReviewM0ErrorCode.REVIEW_M0_VERSION_CONFLICT,"请先确认上一页");
        if(seen<page.last)
            db.update("""
                    INSERT INTO case_memory_read_position(case_id,user_id,seen) VALUES(?,?,?)
                    ON DUPLICATE KEY UPDATE seen=GREATEST(seen,VALUES(seen))
                    """,c.caseId,c.owner,page.last);
        return Math.max(seen,page.last);
    }

    // Match the whole question so qualifiers outside the reference cannot silently change its meaning.
    private static final Pattern ITEM_QUESTION = Pattern.compile(
            "(?:请问\\s*)?(?:(?:刚才|刚刚|本页|这页)(?:展示的|列出的|的)?\\s*)?"
            + "(?<fromEnd>倒数\\s*)?第\\s*(?<rank>[一二三四五六七八九十]|[1-9][0-9]?)\\s*[项条]"
            + "\\s*(?:为什么(?:需要复核|要复核)?|为何(?:需要复核|要复核)?|是什么|怎么回事)?[呢吗]?[？?。！!]*");

    public Optional<Item> explain(Context c,String receipt,String question) {
        var match=ITEM_QUESTION.matcher(question.strip());
        if (!match.matches()) return explain(c,receipt,0);
        String n=match.group("rank");
        int rank=Character.isDigit(n.charAt(0)) ? Integer.parseInt(n) : "一二三四五六七八九十".indexOf(n)+1;
        return explain(c,receipt,rank,match.group("fromEnd")!=null);
    }

    public Optional<Item> explain(Context c,String receipt,int ordinal) {
        return explain(c,receipt,ordinal,false);
    }

    private Optional<Item> explain(Context c,String receipt,int ordinal,boolean fromEnd) {
        authorize(c);
        if (ordinal<1 || ordinal>50) return Optional.empty();
        if(receipt==null) receipt=db.queryForList("""
                SELECT receipt FROM case_memory_page WHERE conversation_id=? ORDER BY created_at DESC,receipt DESC LIMIT 1
                """,String.class,c.conversation).stream().findFirst().orElse(null);
        if(receipt==null) return Optional.empty();
        var b=bounds(c,receipt);
        var items=rows(c,b.start,b.last,50);
        if(b.reverse) Collections.reverse(items);
        if (ordinal>items.size()) return Optional.empty();
        int index=fromEnd ? items.size()-ordinal : ordinal-1;
        return Optional.of(render(c,items.get(index)));
    }

    private List<Map<String,Object>> rows(Context c,long start,long end,int limit) {
        return db.queryForList("SELECT * FROM case_memory_event WHERE case_id=? AND seq>? AND seq<=? ORDER BY seq LIMIT ?",
                c.caseId,start,end,limit);
    }
    private String labels(String snapshot,String encoded) {
        if(encoded==null) return "";
        List<String> labels=new ArrayList<>();
        try {
            for(var id:json.readTree(encoded)) {
                labels.addAll(db.queryForList("""
                        SELECT r.display_name FROM review_m0_requirement_revision r JOIN review_m0_checklist_snapshot k
                        ON k.checklist_revision_id=r.checklist_revision_id WHERE k.checklist_snapshot_id=? AND r.requirement_id=?
                        """,String.class,snapshot,id.asText()));
            }
        } catch(com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
        return String.join("、",labels);
    }
    public List<Item> reminders(Context c) {
        authorize(c);
        // Includes confirmed analyses from before timeline coverage began.
        var ids=db.queryForList("""
                SELECT analysis_id FROM rule_impact_analysis WHERE owner_id=? AND
                JSON_CONTAINS(confirmed_json,JSON_OBJECT('caseId',?),'$.impacts')
                ORDER BY created_at,analysis_id
                """,String.class,c.owner,c.caseId);
        return ids.stream().map(id->rule(c,0,id)).filter(Objects::nonNull)
                .filter(i->i.analysisId()!=null).toList();
    }

    private Item rule(Context c,long seq,String id) {
        try {
            var analysis=impacts.read(c.owner,c.token,id).analysis();
            var impact=analysis.confirmed().impacts().stream().filter(i->c.caseId.equals(i.caseId())).findFirst().orElseThrow();
            if("RETAIN".equals(impact.status())) return null;
            var reason=impact.reasons().stream().filter(change->!change.kind().name().equals("WORDING")).findFirst();
            Integer old=reason.map(r->r.oldLine()).orElse(null), fresh=reason.map(r->r.newLine()).orElse(null);
            String before=analysis.preview().oldLines().stream().filter(l->Objects.equals(old,l.number())).map(l->l.text()).findFirst().orElse("无对应条款");
            String after=analysis.preview().newLines().stream().filter(l->Objects.equals(fresh,l.number())).map(l->l.text()).findFirst().orElse("无对应条款");
            String versions="通知 v"+analysis.versions().oldVersion()+" → v"+analysis.versions().newVersion();
            boolean review="REVIEW".equals(impact.status());
            return new Item(seq,impact.status(),review?versions+" · 规则变化："+before+" → "+after:versions,
                    review?"已确认规则影响：待复核。":"通知适用范围待确认。",null,id,old,fresh);
        } catch(com.javaee.aiservice.rag.SegmentReadException denied) { return unavailable(seq); }
    }

    private Item unavailable(long seq) {
        return new Item(seq,"UNAVAILABLE","依据不可访问。","请核对来源权限。",null,null,null,null);
    }
    private Item render(Context c,Map<String,Object> event) {
        long seq=((Number)event.get("seq")).longValue();
        String action=(String)event.get("action"), object=(String)event.get("object_id");
        if ("REVIEW".equals(action) || "VERIFY_LINK".equals(action)) return rule(c,seq,object);
        var source=db.queryForMap("SELECT * FROM review_m0_submission_source WHERE case_id=? AND source_id=?",c.caseId,event.get("source_id"));
        try {
            var live=files.getOwnedFile(c.owner,(String)source.get("file_id"));
            if(!live.available() || !Objects.equals(live.contentDigest(),source.get("file_digest"))
                    || !Objects.equals(live.storageVersion(),source.get("storage_version"))) return unavailable(seq);
        } catch(OwnedFileAccessException unavailable) { return unavailable(seq); }
        var snapshot=(String)event.get("snapshot_id");
        String old=labels(snapshot,(String)event.get("previous_uses"));
        String fresh=labels(snapshot,(String)event.get("confirmed_uses"));
        String history=switch(action) {
            case "CONFIRM" -> "首次确认用途："+fresh;
            case "RECONFIRM" -> "重新确认用途："+fresh;
            case "CHANGE" -> "改用途："+old+" → "+fresh;
            case "RELEASE" -> "解除用途："+old;
            case "WITHDRAW" -> "撤回材料来源";
            default -> throw new IllegalStateException("Unknown case event");
        };
        history=source.get("original_file_name_snapshot")+" · "+history;
        String current="来源已撤回。", assignment=null;
        if(!"REMOVED".equals(source.get("status"))) {
            var facts=memory.facts(c.owner,c.caseId,c.conversation).stream().filter(f->object.equals(f.materialId())).toList();
            current=facts.isEmpty()?"当前无可核验的确认用途。":"当前用途："+String.join("、",facts.stream().map(CaseMemoryService.Fact::requirement).toList());
            if(!facts.isEmpty()) assignment=facts.get(0).assignmentId();
        }
        return new Item(seq,action,history,current,assignment,null,null,null);
    }
}
