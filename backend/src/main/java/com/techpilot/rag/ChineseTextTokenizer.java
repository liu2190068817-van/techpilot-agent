package com.techpilot.rag;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量中英文混合分词器（服务于 PostgreSQL simple tsvector 全文检索）：
 * 1. 完整保留英文标识符、错误码（如 ERR_REDIS_LOCK_TIMEOUT）、服务名（order-service）、数字配置项；
 * 2. 对中文连续片段提取 unigram + bigram，零外部插件依赖即可在 PostgreSQL 上实现高召回中文全文检索。
 */
@Component
public class ChineseTextTokenizer {

    private static final Pattern TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_./:-]+|[\\u4e00-\\u9fa5]+");

    public String tokenizeForIndex(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        List<String> tokens = extractTokens(text, false);
        return String.join(" ", tokens);
    }

    /**
     * 构造 PostgreSQL OR 形式的 tsquery（使用 plain token 拼接 '|'），
     * 保证既有精确错误码命中，又能兼顾中文关键词召回。
     */
    public String buildTsQuery(String query) {
        if (query == null || query.isBlank()) {
            return "";
        }
        List<String> tokens = extractTokens(query, true);
        if (tokens.isEmpty()) {
            return "";
        }
        // 限制 query token 数量，防止超长输入导致 tsquery 过大
        int limit = Math.min(tokens.size(), 24);
        List<String> sanitized = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            String t = tokens.get(i).replaceAll("[^a-z0-9_\\u4e00-\\u9fa5]", "");
            if (!t.isEmpty()) {
                sanitized.add(t);
            }
        }
        return String.join(" | ", sanitized);
    }

    private List<String> extractTokens(String text, boolean deduplicate) {
        List<String> raw = new ArrayList<>();
        Matcher matcher = TOKEN_PATTERN.matcher(text);
        while (matcher.find()) {
            String segment = matcher.group();
            if (isChinese(segment.charAt(0))) {
                // 提取中文 bigram（精度高）；单字仅在长度为 1 时保留
                if (segment.length() == 1) {
                    raw.add(segment);
                } else {
                    for (int i = 0; i < segment.length() - 1; i++) {
                        raw.add(segment.substring(i, i + 2));
                    }
                }
            } else {
                String lower = segment.toLowerCase(Locale.ROOT);
                raw.add(lower);
                // 同时把带下划线/连字符的复合词拆出子词，便于部分匹配
                if (lower.contains("_") || lower.contains("-") || lower.contains(".")) {
                    for (String part : lower.split("[_\\-./:]+")) {
                        if (part.length() >= 2) {
                            raw.add(part);
                        }
                    }
                }
            }
        }
        if (!deduplicate) {
            return raw;
        }
        Set<String> unique = new LinkedHashSet<>(raw);
        return new ArrayList<>(unique);
    }

    private boolean isChinese(char c) {
        return c >= '\u4e00' && c <= '\u9fa5';
    }
}
