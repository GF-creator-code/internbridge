package com.getjobs.applyform;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网申自动填充相关数据表的自举初始化。
 * <p>
 * 沿用项目里 CookieService 的做法：@PostConstruct 里 CREATE TABLE IF NOT EXISTS，
 * 老数据库无需手动迁移。首次启动时把 config 表里已有的资料（HK_RESUME_CONTENT / SEEK_*）
 * 预置进 applicant_profile，用户后续一次性导入完整资料时再深合并覆盖。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ApplyformSchemaInitializer {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    @PostConstruct
    public void init() {
        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS applicant_profile (
                        id INTEGER PRIMARY KEY CHECK (id = 1),
                        profile_json TEXT NOT NULL,
                        updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
                    )""");
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS applyform_task (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        source TEXT,
                        platform TEXT,
                        company TEXT,
                        job_title TEXT,
                        apply_url TEXT UNIQUE,
                        ats_type TEXT,
                        status TEXT,
                        steps_log TEXT,
                        fields_log TEXT,
                        resume_used TEXT,
                        screenshot_path TEXT,
                        error TEXT,
                        created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                        updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
                    )""");
            jdbcTemplate.execute(
                    "CREATE INDEX IF NOT EXISTS idx_applyform_task_status ON applyform_task(status)");
            Path filesDir = Paths.get(System.getProperty("user.dir"), "profile-files");
            Files.createDirectories(filesDir);
            seedProfileIfEmpty();
        } catch (Exception e) {
            log.error("[applyform] 初始化网申资料表失败: {}", e.getMessage(), e);
        }
    }

    private void seedProfileIfEmpty() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM applicant_profile", Integer.class);
        if (count != null && count > 0) {
            return;
        }
        Map<String, String> cfg = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT config_key, config_value FROM config WHERE config_value IS NOT NULL");
            for (Map<String, Object> row : rows) {
                cfg.put(String.valueOf(row.get("config_key")), String.valueOf(row.get("config_value")));
            }
        } catch (Exception ignored) {
        }

        // 首次启动仅用 config 中已有的 SEEK_* 字段预置空白档案；
        // 个人敏感信息请通过 /api/applyform/profile 接口导入，绝不硬编码进源码。
        Map<String, Object> profile = new LinkedHashMap<>();
        Map<String, Object> basic = new LinkedHashMap<>();
        basic.put("nameZh", cfg.getOrDefault("SEEK_FIRST_NAME", ""));
        basic.put("nameZhTraditional", "");
        basic.put("nameEn", "");
        basic.put("pinyin", "");
        basic.put("gender", "");
        basic.put("birthDate", "");
        basic.put("nationality", "");
        basic.put("idType", "");
        basic.put("idNumber", "");
        basic.put("phone", cfg.getOrDefault("SEEK_PHONE", ""));
        basic.put("phoneHk", "");
        basic.put("email", cfg.getOrDefault("SEEK_EMAIL", ""));
        basic.put("currentCity", cfg.getOrDefault("SEEK_HOME_LOCATION", ""));
        basic.put("address", "");
        basic.put("postalCode", "");
        profile.put("basic", basic);

        profile.put("education", List.of());
        profile.put("experiences", List.of());

        Map<String, Object> skills = new LinkedHashMap<>();
        skills.put("languages", "");
        skills.put("english", "");
        skills.put("programming", "");
        skills.put("certificates", "");
        skills.put("awards", "");
        profile.put("skills", skills);

        Map<String, Object> intention = new LinkedHashMap<>();
        intention.put("direction", "");
        intention.put("cities", List.of());
        intention.put("availableFrom", "");
        intention.put("daysPerWeek", "");
        intention.put("duration", "");
        intention.put("expectedSalary", cfg.containsKey("SEEK_EXPECTED_SALARY")
                ? cfg.get("SEEK_EXPECTED_SALARY") : "");
        intention.put("freshGraduate", false);
        profile.put("intention", intention);

        profile.put("openQuestions", new LinkedHashMap<String, Object>());

        Map<String, Object> attachments = new LinkedHashMap<>();
        attachments.put("resumeZh", "");
        attachments.put("resumeZhTraditional", "");
        attachments.put("photo", "");
        attachments.put("transcript", "");
        profile.put("attachments", attachments);

        Map<String, Object> platform = new LinkedHashMap<>();
        for (String key : List.of("SEEK_FIRST_NAME", "SEEK_LAST_NAME", "SEEK_HOME_LOCATION",
                "SEEK_PHONE", "SEEK_RIGHT_TO_WORK_OPTION", "SEEK_EDUCATION_OPTION",
                "SEEK_EXPECTED_SALARY")) {
            if (cfg.containsKey(key)) {
                platform.put(key.substring("SEEK_".length()).toLowerCase(), cfg.get(key));
            }
        }
        profile.put("platform", platform);
        profile.put("resumeContent", cfg.getOrDefault("HK_RESUME_CONTENT", ""));

        try {
            jdbcTemplate.update(
                    "INSERT INTO applicant_profile (id, profile_json, updated_at) VALUES (1, ?, CURRENT_TIMESTAMP)",
                    objectMapper.writeValueAsString(profile));
            log.info("[applyform] applicant_profile 已用现有 config 预置基础资料");
        } catch (Exception e) {
            log.error("[applyform] 预置 applicant_profile 失败: {}", e.getMessage());
        }
    }
}
