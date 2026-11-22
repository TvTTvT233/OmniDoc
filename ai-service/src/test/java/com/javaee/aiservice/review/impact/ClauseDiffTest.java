package com.javaee.aiservice.review.impact;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import java.util.*;
import static com.javaee.aiservice.review.impact.ClauseDiff.*;
import static com.javaee.aiservice.review.impact.ClauseDiff.Kind.*;
import static org.assertj.core.api.Assertions.*;

class ClauseDiffTest {
    @Test void fixedFiveAndAmbiguity() {
        var a = lines("截止日期：10月15日\n成绩单：须提交成绩单\n附件：须提交旧附件\n范围：本科生\n说明：甲\n说明：乙");
        var b = lines("成绩单：需提供成绩单\n截止日期：10月10日\n推荐信：须提交推荐信\n范围：本科生\n说明：丙\n说明：丁");
        var changes = propose(a,b);
        assertThat(changes).containsExactlyInAnyOrder(new Change(1,2,MATERIAL),new Change(2,1,WORDING),
                new Change(3,null,REMOVED),new Change(null,3,ADDED),new Change(5,null,UNCERTAIN),
                new Change(6,null,UNCERTAIN),new Change(null,5,UNCERTAIN),new Change(null,6,UNCERTAIN));
        assertThatThrownBy(() -> validate(changes,changes)).hasMessageContaining("裁决");
        var decided = new ArrayList<>(changes.stream().filter(c -> c.kind()!=UNCERTAIN).toList());
        decided.add(new Change(5,6,MATERIAL));
        decided.add(new Change(6,5,REJECT));
        validate(changes,decided);
    }
    @ParameterizedTest
    @CsvSource({
        "须提交成绩单,成绩单为必交材料,WORDING",
        "须提交在读证明,在读证明为必交材料,WORDING",
        "实习记录必须提交,实习记录为必须提交的材料,WORDING",
        "须提交一本院校证明,院校证明一本为必交材料,UNCERTAIN",
        "实践日志为选交材料,可以递交实践日志,WORDING",
        "须提交在读证明,在读证明为可选材料,MATERIAL",
        "记录表为必交材料,可不提交记录表,MATERIAL",
        "记录表为必交材料,可选提交记录表,MATERIAL",
        "需提供记录表,记录表改为选交材料,MATERIAL",
        "需提供两份调研记录,须提交三份调研记录,MATERIAL",
        "须提交成绩单（2份）,成绩单为必交材料（3份）,MATERIAL",
        "须提交在读证明（签名版）,在读证明（签名版）为必交材料,WORDING",
        "须提交在读证明（限本科）,在读证明为必交材料（限研究生）,UNCERTAIN",
        "须提交两份调研记录,两份调研记录为必交材料,WORDING",
        "毕业生须提交调研记录,所有学生须提交调研记录,MATERIAL",
        "不需要提交调研记录,需要提交调研记录,MATERIAL",
        "不得提交调研记录,调研记录为选交材料,MATERIAL",
        "截止日期为10月15日,截止日期为10月10日,MATERIAL"
    })
    void pairsByObjectAndKeepsObligationAndQualifiers(String old, String fresh, Kind kind) {
        assertThat(propose(lines(old),lines(fresh))).containsExactly(new Change(1,1,kind));
    }

    @Test void unknownPredicateAndRepeatedObjectsRequireAdjudication() {
        var uncertain = propose(lines("须提交项目简报"),lines("项目简报另行通知"));
        assertThat(uncertain).containsExactly(new Change(1,null,UNCERTAIN),new Change(null,1,UNCERTAIN));
        assertThatThrownBy(() -> validate(uncertain,uncertain)).hasMessageContaining("裁决");
        var duplicates = propose(lines("应届生须提交项目简报\n往届生须提交项目简报"),lines("项目简报为必交材料"));
        assertThat(duplicates).allMatch(c -> c.kind()==UNCERTAIN);
    }
    @Test void reorderedConditionsAndAddedScope() {
        var changes = propose(lines("住读：可提交证明\n\n范围：本科生"),lines("范围：本科生\n住读：须提交证明\n住宿证明：需原件"));
        assertThat(changes).containsExactly(new Change(1,2,MATERIAL),new Change(null,3,ADDED));
        var c = new ImpactService.CaseLink("a","甲",1,"MATCH",new ImpactService.Scope(Set.of(),true));
        assertThat(ImpactService.impact(c,changes).reasons()).containsExactly(new Change(null,3,ADDED));
        assertThatThrownBy(() -> validate(changes,List.of(changes.get(0), changes.get(0)))).hasMessageContaining("重复");
    }
}
