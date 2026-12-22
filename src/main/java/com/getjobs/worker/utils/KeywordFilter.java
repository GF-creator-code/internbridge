package com.getjobs.worker.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 通用岗位关键词过滤：include/exclude 双列表机制，所有平台共用。
 * <p>
 * include（标题必含）：列表为空时不限制；非空时岗位标题必须包含其中任意一个词。
 * exclude（排除）：岗位标题或公司名命中其中任意一个词即跳过。
 * <p>
 * 空规则保留为空，已保存的规则按各平台配置读取。
 */
public final class KeywordFilter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private KeywordFilter() {
    }

    /**
     * 解析存储值：支持 JSON 数组（["a","b"]）、逗号分隔（中英文逗号皆可）。
     * 空白/null 返回空列表。
     */
    public static List<String> parse(String raw) {
        if (raw == null) return new ArrayList<>();
        String s = raw.trim();
        if (s.isEmpty() || s.equals("[]")) return new ArrayList<>();
        if (s.startsWith("\"") && s.endsWith("\"")) {
            try {
                String decoded = MAPPER.readValue(s, String.class).trim();
                if (decoded.startsWith("[") && decoded.endsWith("]")) s = decoded;
            } catch (Exception ignored) { }
        }
        if (s.startsWith("[") && s.endsWith("]")) {
            try {
                JsonNode arr = MAPPER.readTree(s);
                List<String> out = new ArrayList<>();
                for (JsonNode n : arr) {
                    String v = n.asText();
                    if (v != null && !v.trim().isEmpty()) out.add(v.trim());
                }
                return out;
            } catch (Exception ignored) {
            }
        }
        return Arrays.stream(s.replace('，', ',').split(","))
                .map(String::trim)
                .filter(v -> !v.isEmpty())
                .collect(Collectors.toList());
    }

    /** 序列化为 JSON 数组字符串存库。 */
    public static String serialize(List<String> list) {
        if (list == null || list.isEmpty()) return "[]";
        try {
            return MAPPER.writeValueAsString(list.stream()
                    .filter(v -> v != null && !v.trim().isEmpty())
                    .map(String::trim)
                    .collect(Collectors.toList()));
        } catch (Exception e) {
            return "[]";
        }
    }

    /**
     * 实习僧等站点会在标题里插入私用区（PUA, U+E000–U+F8FF）字体反爬字符，
     * 把「设计」「运营」等词拆开，导致 contains 匹配不到（排除词失效）。
     * 匹配前先剥掉这些字符。
     */
    public static String stripPrivateUse(String s) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '\uE000' && c <= '\uF8FF') || c == '\uFEFF' || c == '\uFFFD') continue;
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 标题必含判断：includes 为空 → 不限制（true）；否则标题须包含其中任意一个词。
     */
    public static boolean matchesInclude(String title, List<String> includes) {
        if (includes == null || includes.isEmpty()) return true;
        if (title == null) return false;
        String t = stripPrivateUse(title);
        for (String kw : includes) {
            if (kw != null && !kw.isEmpty() && t.contains(kw)) return true;
        }
        return false;
    }

    /**
     * 排除判断：标题或公司命中任意一个排除词 → true（应跳过）。
     */
    public static boolean matchesExclude(String title, String company, List<String> excludes) {
        if (excludes == null || excludes.isEmpty()) return false;
        String t = stripPrivateUse(title);
        String c = stripPrivateUse(company);
        if (t != null) {
            for (String kw : excludes) {
                if (kw != null && !kw.isEmpty() && t.contains(kw)) return true;
            }
        }
        if (c != null) {
            for (String kw : excludes) {
                if (kw != null && !kw.isEmpty() && c.contains(kw)) return true;
            }
        }
        return false;
    }

    /** 返回命中的第一个排除词（用于日志说明原因），未命中返回 null。 */
    public static String hitExcludeWord(String title, String company, List<String> excludes) {
        if (excludes == null || excludes.isEmpty()) return null;
        List<String> texts = new ArrayList<>();
        String t = stripPrivateUse(title);
        String c = stripPrivateUse(company);
        if (t != null && !t.isEmpty()) texts.add(t);
        if (c != null && !c.isEmpty()) texts.add(c);
        for (String kw : excludes) {
            if (kw == null || kw.isEmpty()) continue;
            for (String text : texts) {
                if (text.contains(kw)) return kw;
            }
        }
        return null;
    }
}
