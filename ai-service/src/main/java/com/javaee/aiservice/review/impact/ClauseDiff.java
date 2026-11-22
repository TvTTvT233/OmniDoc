package com.javaee.aiservice.review.impact;

import java.text.Normalizer;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class ClauseDiff {
    private ClauseDiff() {}
    public enum Kind { ADDED, REMOVED, MATERIAL, WORDING, UNCERTAIN, REJECT }
    public record Change(Integer oldLine, Integer newLine, Kind kind) {}
    public record Line(int number, String text) {}

    static List<Line> lines(String text) {
        if (text.length() > 120000) throw invalid("通知超过 12 万字符");
        List<Line> result = new ArrayList<>();
        String[] raw = text.split("\n", -1);
        for (int i = 0; i < raw.length; i++) {
            if (!raw[i].isBlank()) result.add(new Line(i + 1, raw[i]));
        }
        if (result.isEmpty() || result.size() > 1000) throw invalid("请选择含 1 至 1000 条非空文本行的版本");
        return result;
    }
    private static String normalized(Line line) {
        return Normalizer.normalize(line.text(), Normalizer.Form.NFKC).strip().replaceAll("\\s+", " ");
    }
    private record Clause(Line line, String heading, String body, MaterialRequirement requirement) {
        static Clause parse(Line line) {
            String text = normalized(line).replaceFirst("^\\s*(?:[0-9]+[、.)]|第[一二三四五六七八九十0-9]+条)\\s*", "");
            int colon = text.indexOf(':');
            String heading = colon > 0 ? text.substring(0,colon).strip() : "";
            String body = colon > 0 ? text.substring(colon+1).strip() : text;
            return new Clause(line, heading, body, MaterialRequirement.parse(body));
        }
        String topic() {
            if (requirement != null) return "material:" + requirement.object();
            if (!heading.isEmpty()) return "heading:" + heading;
            if (body.contains("截止")) return "deadline";
            return "text:" + body.replaceAll("\\d+", "#");
        }
        boolean mightCorrespond(Clause other) {
            if (!heading.isEmpty() && heading.equals(other.heading)) return true;
            return mentionsObjectOf(other) || other.mentionsObjectOf(this);
        }
        private boolean mentionsObjectOf(Clause other) {
            return other.requirement != null && body.contains(other.requirement.object());
        }
    }
    private static Kind classify(Clause before, Clause after) {
        if (!before.heading.equals(after.heading)) return Kind.UNCERTAIN;
        if (before.requirement != null && after.requirement != null) {
            if (before.requirement.equals(after.requirement)) return Kind.WORDING;
            var a = before.requirement;
            var b = after.requirement;
            if (a.force() != b.force() || !a.scope().equals(b.scope()) || !a.quantity().equals(b.quantity()))
                return Kind.MATERIAL;
            // Equal anchor and count alone do not prove that a moved modifier has the same scope.
            return Kind.UNCERTAIN;
        }
        if (before.body.equals(after.body)) return Kind.WORDING;
        if (before.body.matches(".*[0-9].*") && after.body.matches(".*[0-9].*")
                && before.body.replaceAll("\\d+", "#").equals(after.body.replaceAll("\\d+", "#")))
            return Kind.MATERIAL;
        return Kind.UNCERTAIN;
    }
    private static Map<String,List<Line>> group(List<Line> lines, Function<Line,String> key) {
        return lines.stream().collect(Collectors.groupingBy(key, LinkedHashMap::new, Collectors.toList()));
    }
    static List<Change> propose(List<Line> oldLines, List<Line> newLines) {
        List<Line> old = new ArrayList<>(oldLines), fresh = new ArrayList<>(newLines);
        var exactOld = group(old, ClauseDiff::normalized);
        var exactNew = group(fresh, ClauseDiff::normalized);
        for (var entry : exactOld.entrySet()) {
            var matches = exactNew.getOrDefault(entry.getKey(), List.of());
            if (entry.getValue().size() == 1 && matches.size() == 1) {
                old.remove(entry.getValue().get(0));
                fresh.remove(matches.get(0));
            }
        }
        var left = old.stream().map(Clause::parse).collect(Collectors.groupingBy(Clause::topic, LinkedHashMap::new, Collectors.toList()));
        var right = fresh.stream().map(Clause::parse).collect(Collectors.groupingBy(Clause::topic, LinkedHashMap::new, Collectors.toList()));
        var onlyOld = left.entrySet().stream().filter(e -> !right.containsKey(e.getKey())).flatMap(e -> e.getValue().stream()).toList();
        var onlyNew = right.entrySet().stream().filter(e -> !left.containsKey(e.getKey())).flatMap(e -> e.getValue().stream()).toList();
        Set<String> topics = new LinkedHashSet<>(left.keySet());
        topics.addAll(right.keySet());
        List<Change> result = new ArrayList<>();
        for (String topic : topics) {
            var a = left.getOrDefault(topic, List.of());
            var b = right.getOrDefault(topic, List.of());
            if (a.size() == 1 && b.size() == 1) {
                var before = a.get(0);
                var after = b.get(0);
                Kind kind = classify(before, after);
                result.add(new Change(before.line.number(), after.line.number(), kind));
            } else {
                for (var clause : a) {
                    boolean unresolved = !b.isEmpty() || onlyNew.stream().anyMatch(clause::mightCorrespond);
                    result.add(new Change(clause.line.number(), null, unresolved ? Kind.UNCERTAIN : Kind.REMOVED));
                }
                for (var clause : b) {
                    boolean unresolved = !a.isEmpty() || onlyOld.stream().anyMatch(clause::mightCorrespond);
                    result.add(new Change(null, clause.line.number(), unresolved ? Kind.UNCERTAIN : Kind.ADDED));
                }
            }
        }
        return result;
    }
    static void validate(List<Change> proposed, List<Change> decided) {
        if (decided == null || decided.size() > 2000) throw invalid("决定列表无效");
        var old = new HashSet<Integer>();
        var fresh = new HashSet<Integer>();
        for (var c : proposed) { old.add(c.oldLine()); fresh.add(c.newLine()); }
        old.remove(null);
        fresh.remove(null);
        for (var c : decided) {
            if (c == null || c.kind() == null) throw invalid("请选择决定");
            boolean a = c.oldLine() != null, b = c.newLine() != null;
            if (!(a || b) || (a && !old.remove(c.oldLine())) || (b && !fresh.remove(c.newLine())))
                throw invalid("原文行重复或超出候选范围");
            boolean valid = switch(c.kind()) {
                case ADDED -> !a && b;
                case REMOVED -> a && !b;
                case MATERIAL, WORDING -> a && b;
                case REJECT -> true;
                case UNCERTAIN -> false;
            };
            if (!valid) throw invalid("请核对两侧依据并裁决未决项");
        }
        if (!old.isEmpty() || !fresh.isEmpty()) throw invalid("仍有未裁决的原文行");
    }
    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
