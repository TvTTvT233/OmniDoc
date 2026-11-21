package com.javaee.aiservice.review.impact;

import org.junit.jupiter.api.Test;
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
    @Test void reorderedConditionsAndAddedScope() {
        var changes = propose(lines("住读：可提交证明\n\n范围：本科生"),lines("范围：本科生\n住读：须提交证明\n住宿证明：需原件"));
        assertThat(changes).containsExactly(new Change(1,2,MATERIAL),new Change(null,3,ADDED));
        var c = new ImpactService.CaseLink("a","甲",1,"MATCH",new ImpactService.Scope(Set.of(),true));
        assertThat(ImpactService.impact(c,changes).reasons()).containsExactly(new Change(null,3,ADDED));
        assertThatThrownBy(() -> validate(changes,List.of(changes.get(0), changes.get(0)))).hasMessageContaining("重复");
    }
}
