package com.getjobs.applyform;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网申申请人资料库：单行 JSON 存 applicant_profile，支持深合并导入与脱敏展示。
 * <p>
 * 用户一次性交付全部资料后，直接 PUT /api/applyform/profile 传 JSON 即可，
 * 未提及的字段保留原值（从 config 预置的姓名/邮箱/手机/简历内容不会丢）。
 * 敏感字段（证件号、电话、地址、生日）默认在 API 读取时脱敏，仅后 4 位可见；
 * filler 内部调用 getRaw() 拿明文，且绝不把证件号写入日志或发给 AI。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApplicantProfileService {

    private static final List<String> SENSITIVE_KEYS = List.of(
            "idNumber", "idnumber", "id_number", "hkid", "mainlandResidenceId",
            "phone", "phoneHk", "mobile", "tel",
            "address", "birthDate", "birthdate", "postalCode");

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    /** 读取明文资料（仅供内部 filler 使用，禁止打日志） */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getRaw() {
        try {
            String json = jdbcTemplate.queryForObject(
                    "SELECT profile_json FROM applicant_profile WHERE id = 1", String.class);
            if (json == null || json.isBlank()) {
                return new LinkedHashMap<>();
            }
            return objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            log.warn("[applyform] 读取 applicant_profile 失败: {}", e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /** 读取用于前端展示的资料（敏感字段脱敏） */
    public Map<String, Object> getMasked() {
        return mask(getRaw());
    }

    /** 深合并保存（返回脱敏后的资料） */
    @SuppressWarnings("unchecked")
    public Map<String, Object> merge(Map<String, Object> patch) {
        if (patch == null || patch.isEmpty()) {
            return getMasked();
        }
        Map<String, Object> current = getRaw();
        deepMerge(current, patch);
        saveRaw(current);
        return getMasked();
    }

    /** 解析 JSON 文本并深合并 */
    public Map<String, Object> mergeJson(String json) {
        try {
            Map<String, Object> patch = objectMapper.readValue(
                    json, new TypeReference<LinkedHashMap<String, Object>>() {});
            return merge(patch);
        } catch (Exception e) {
            throw new IllegalArgumentException("资料 JSON 解析失败: " + e.getMessage(), e);
        }
    }

    /** 整份替换（清空重来时用） */
    public Map<String, Object> replace(Map<String, Object> profile) {
        saveRaw(profile == null ? new LinkedHashMap<>() : profile);
        return getMasked();
    }

    @SuppressWarnings("unchecked")
    private void deepMerge(Map<String, Object> target, Map<String, Object> patch) {
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            Object value = e.getValue();
            if (value == null) {
                continue;
            }
            if (value instanceof Map<?, ?> patchMap && target.get(e.getKey()) instanceof Map<?, ?> targetMap) {
                deepMerge((Map<String, Object>) targetMap, (Map<String, Object>) patchMap);
            } else {
                target.put(e.getKey(), value);
            }
        }
    }

    private void saveRaw(Map<String, Object> profile) {
        try {
            String json = objectMapper.writeValueAsString(profile);
            jdbcTemplate.update("""
                    INSERT INTO applicant_profile (id, profile_json, updated_at)
                    VALUES (1, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET profile_json = excluded.profile_json,
                                                  updated_at = excluded.updated_at
                    """, json, LocalDateTime.now());
            log.info("[applyform] 已保存申请人资料（{} 个顶层字段，明文不进日志）", profile.size());
        } catch (Exception e) {
            throw new IllegalStateException("保存申请人资料失败: " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> mask(Map<String, Object> src) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : src.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (value instanceof Map<?, ?> m) {
                out.put(key, mask(castMap(m)));
            } else if (value instanceof List<?> list) {
                List<Object> items = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        items.add(mask(castMap(m)));
                    } else {
                        items.add(item);
                    }
                }
                out.put(key, items);
            } else if (isSensitive(key) && value instanceof String s && !s.isBlank()) {
                out.put(key, maskValue(s));
            } else {
                out.put(key, value);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    private static boolean isSensitive(String key) {
        String k = normalize(key);
        return SENSITIVE_KEYS.stream().anyMatch(s -> k.equals(normalize(s)));
    }

    private static String normalize(String s) {
        return s.toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "");
    }

    private static String maskValue(String s) {
        if (s.length() <= 4) {
            return "****";
        }
        return "****" + s.substring(s.length() - 4);
    }

    /**
     * 在资料里按候选 key 找第一个非空字符串（支持点分路径如 basic.nameZh，也支持递归按 key 搜索）。
     * 用于把表单字段标签映射到资料值。
     */
    public static String findValue(Map<String, Object> profile, String... keys) {
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            String found = lookup(profile, key);
            if (found != null && !found.isBlank()) {
                return found;
            }
        }
        return null;
    }

    private static String lookup(Map<String, Object> profile, String key) {
        if (key.contains(".")) {
            Object cur = profile;
            for (String part : key.split("\\.")) {
                if (!(cur instanceof Map<?, ?> m)) {
                    cur = null;
                    break;
                }
                cur = m.get(part);
            }
            if (cur != null) {
                return asText(cur);
            }
        }
        if (profile.containsKey(key)) {
            return asText(profile.get(key));
        }
        // 递归按 key 查找（对列表里的第一个元素也生效）
        for (Map.Entry<String, Object> e : profile.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map<?, ?> m) {
                String found = lookup(castMap(m), key);
                if (found != null) {
                    return found;
                }
            } else if (v instanceof List<?> list && !list.isEmpty()
                    && list.get(0) instanceof Map<?, ?> m) {
                String found = lookup(castMap(m), key);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String asText(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Collection<?> c) {
            return c.isEmpty() ? null : String.valueOf(c.iterator().next());
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }
}
