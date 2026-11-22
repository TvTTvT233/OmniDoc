package com.javaee.aiservice.review.impact;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Recognizes explicit submission obligations. Keep all text outside the matched predicate. */
record MaterialRequirement(String scope, String operand, String object, String quantity, String qualifier, Force force) {
    enum Force { REQUIRED, OPTIONAL, EXEMPT, PROHIBITED }

    private static final Pattern VERB = Pattern.compile(
            "(无需|无须|不必|不需要|不需|不用|不得|禁止|不允许|不可|不能|可以不|可不|必须|务必|需要|须要|应当|应|须|需|可以选择|可选择|可以|可选|自愿|可)"
            + "\\s*(?:提交|提供|递交|上交)\\s*");
    private static final Pattern LABEL = Pattern.compile(
            "(?:调整为|改为|列为|属于|是|为)\\s*(必交|必需|必须提交|选交|可选|非必交|非必需)(?:的)?材料$");
    private static final Pattern TRAILING_MODE = Pattern.compile("(必交|选交|可选|非必交)$");
    private static final String COUNT = "(?:[0-9]{1,9}|[零一二两三四五六七八九十百]{1,9})\\s*(?:份|张|封|套|本)";
    private static final Pattern EDGE_COUNT = Pattern.compile("^(?:" + COUNT + ")|(?:" + COUNT + ")$");

    static MaterialRequirement parse(String body) {
        String text = body.strip().replaceFirst("[。;]$", "").strip();
        String qualifier = trailingQualifier(text);
        text = text.substring(0,text.length()-qualifier.length()).strip();
        Matcher label = LABEL.matcher(text);
        if (label.find()) return fromSubject(text.substring(0,label.start()), label.group(1), qualifier);
        Matcher predicate = VERB.matcher(text);
        if (predicate.find()) {
            if (predicate.end() == text.length())
                return fromSubject(text.substring(0,predicate.start()), predicate.group(1), qualifier);
            String scope = text.substring(0, predicate.start());
            String operand = text.substring(predicate.end());
            // A compound instruction cannot be reduced to a single obligation.
            if (VERB.matcher(operand).find() || LABEL.matcher(operand).find()) return null;
            return of(scope, operand, predicate.group(1), qualifier);
        }
        label = TRAILING_MODE.matcher(text);
        return label.find() ? fromSubject(text.substring(0,label.start()), label.group(1), qualifier) : null;
    }

    private static MaterialRequirement fromSubject(String subject, String mode, String qualifier) {
        if (VERB.matcher(subject).find()) return null;
        int separator = subject.lastIndexOf(',');
        return of(subject.substring(0,separator+1), subject.substring(separator+1), mode, qualifier);
    }

    private static String trailingQualifier(String text) {
        int open = text.lastIndexOf('(');
        if (open < 0 || !text.endsWith(")") || text.indexOf(')',open) != text.length()-1) return "";
        return text.substring(open);
    }

    private static MaterialRequirement of(String scope, String operand, String mode, String qualifier) {
        operand = operand.strip();
        String local = trailingQualifier(operand);
        qualifier = local + qualifier;
        operand = operand.substring(0,operand.length()-local.length()).strip();
        String object = operand;
        if (object.isEmpty()) return null;
        String quantity = "";
        Matcher count = EDGE_COUNT.matcher(object);
        if (count.find()) {
            quantity = count.group();
            object = (object.substring(0,count.start()) + object.substring(count.end())).strip();
        }
        if (object.isEmpty()) return null;
        if (quantity.isEmpty() && qualifier.matches("\\(" + COUNT + "\\)"))
            quantity = qualifier.substring(1,qualifier.length()-1);
        Force force = switch (mode) {
            case "可以不", "可不", "可", "可以", "可以选择", "可选择", "自愿", "选交", "可选", "非必交", "非必需" -> Force.OPTIONAL;
            case "无需", "无须", "不必", "不需要", "不需", "不用" -> Force.EXEMPT;
            case "不得", "禁止", "不允许", "不可", "不能" -> Force.PROHIBITED;
            default -> Force.REQUIRED;
        };
        return new MaterialRequirement(scope.strip(), operand.strip(), object, quantity, qualifier, force);
    }
}
