package com.javaee.aiservice.review.memory;

import com.javaee.aiservice.review.impact.ImpactService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CaseRecallOrdinalTest {
    private CaseMemoryAnswer answers;

    @BeforeEach
    void openFourItemReceipts() {
        var db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=MySQL"));
        db.execute("CREATE TABLE case_memory_page(receipt VARCHAR,conversation_id VARCHAR,start_seq BIGINT,last_seq BIGINT,ceiling BIGINT,reverse_page BOOLEAN)");
        db.execute("CREATE TABLE case_memory_event(case_id VARCHAR,seq BIGINT,action VARCHAR,object_id VARCHAR)");
        db.update("INSERT INTO case_memory_page VALUES('asc','s',0,89,89,FALSE),('desc','s',0,89,89,TRUE)");
        var memory = mock(CaseMemoryService.class);
        when(memory.binding("owner","s")).thenReturn(Optional.of("c"));
        when(memory.list("owner","c")).thenReturn(List.of("s"));
        var impacts = mock(ImpactService.class);
        for (int seq : List.of(85,87,88,89,90)) {
            String id = "analysis-" + seq;
            db.update("INSERT INTO case_memory_event VALUES('c',?,'VERIFY_LINK',?)",seq,id);
            var impact = new ImpactService.Impact("c","case","VERIFY_LINK",null,List.of());
            var analysis = new ImpactService.Analysis(id,new ImpactService.Versions("doc",1,2),1,
                    new ImpactService.Preview(List.of(),List.of(),List.of()),
                    new ImpactService.Confirmed(List.of(),List.of(impact)));
            when(impacts.read("owner",null,id)).thenReturn(new ImpactService.View(analysis,List.of()));
        }
        var timeline = new CaseTimeline(db,memory,null,null,impacts);
        answers = new CaseMemoryAnswer(memory,null,null,timeline,null,"","local");
    }

    private Map<String,Object> ask(String receipt,String question) {
        return answers.reviewQuestion("owner","s",question,receipt).orElseThrow();
    }

    private long selected(String receipt,String question) {
        return ((CaseTimeline.Item) ask(receipt,question).get("item")).seq();
    }

    @Test
    void resolveFromEitherEndOfTheDisplayedReceipt() {
        assertThat(selected("asc","刚才第二项为什么需要复核？")).isEqualTo(87);
        assertThat(selected("asc","刚才倒数第二项为什么？")).isEqualTo(88);
        assertThat(selected("desc","刚才第二项为什么需要复核？")).isEqualTo(88);
        assertThat(selected("desc","刚才倒数第二项为什么？")).isEqualTo(87);
        assertThat(selected("desc","倒数第 1 条")).isEqualTo(85);
    }

    @ParameterizedTest
    @ValueSource(strings={"不是第二项","除了第二项之外的那项","第二项的上一项为什么？","倒数第二项之后那条",
            "第一项还是第二项","从后往前说第二项","别看第二项，解释那一条","倒数第二项为什么不是最后一项",
            "最后两项为什么","倒数第五项为什么","第0项","第51条"})
    void clarifyWithoutReturningAnItem(String question) {
        for (String receipt : List.of("asc","desc")) {
            var reply = ask(receipt,question);
            assertThat(reply).doesNotContainKey("item");
            assertThat(reply.get("answer").toString()).contains("请先核对");
        }
    }
}
