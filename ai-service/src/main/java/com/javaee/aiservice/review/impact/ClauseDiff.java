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
    private static String topic(Line line) {
        String text = normalized(line).replaceFirst("^\\s*(?:[0-9]+[、.)]|第[一二三四五六七八九十0-9]+条)\\s*", "");
        int colon = text.indexOf(':');
        if (colon > 0) return text.substring(0, colon).strip();
        if (text.contains("截止")) return "截止";
        for (String term : List.of("成绩单","推荐信","附件"))
            if (text.contains(term)) return term;
        return wording(new Line(0,text)).replaceAll("\\d+", "#");
    }
    private static String wording(Line line) {
        return normalized(line)
                .replaceAll("必须|需要|须要|应当|应|需", "须")
                .replaceAll("递交|提供|上交", "提交")
                .replaceAll("请(?=提交)", "")
                .replaceAll("[。；;]$", "");
    }
    private static Kind classify(Line before, Line after) {
        String a = wording(before), b = wording(after);
        if (a.equals(b)) return Kind.WORDING;
        // Removing the common context leaves quantities, modal requirements or changed materials.
        int start = 0, endA = a.length(), endB = b.length();
        while (start < Math.min(endA,endB) && a.charAt(start) == b.charAt(start)) start++;
        while (endA > start && endB > start && a.charAt(endA-1) == b.charAt(endB-1)) { endA--; endB--; }
        String delta = a.substring(start,endA) + b.substring(start,endB);
        if (delta.matches("(?s).*[0-9年月日份件须可免不必限仅].*")
                || delta.matches("(?s).*(证明|附件|成绩单|推荐信|材料|盖章|签名).*")) return Kind.MATERIAL;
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
        var left = group(old, ClauseDiff::topic);
        var right = group(fresh, ClauseDiff::topic);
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
                result.add(new Change(before.number(), after.number(), kind));
            } else {
                for (var line : a) result.add(new Change(line.number(), null, b.isEmpty() ? Kind.REMOVED : Kind.UNCERTAIN));
                for (var line : b) result.add(new Change(null, line.number(), a.isEmpty() ? Kind.ADDED : Kind.UNCERTAIN));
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
