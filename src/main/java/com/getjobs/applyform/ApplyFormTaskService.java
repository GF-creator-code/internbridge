package com.getjobs.applyform;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * applyform_task 状态机：pending → running → filled / needs_review / submitted / failed / skipped。
 * <p>
 * 按 apply_url 去重；已 submitted 的任务不会重复跑。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApplyFormTaskService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public Map<String, Object> enqueue(String url, String source, String platform,
                                       String company, String jobTitle) {
        if (url == null || !url.matches("(?i)^https?://.+")) {
            throw new IllegalArgumentException("apply_url 必须是合法的 http(s) 链接");
        }
        String s = nz(source);
        String p = nz(platform);
        String c = nz(company);
        String j = nz(jobTitle);
        try {
            int inserted = jdbcTemplate.update("""
                    INSERT OR IGNORE INTO applyform_task
                        (source, platform, company, job_title, apply_url, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, 'pending', ?, ?)
                    """, s, p, c, j, url, LocalDateTime.now(), LocalDateTime.now());
            if (inserted == 0) {
                Map<String, Object> existing = findByUrl(url)
                        .orElseGet(() -> Map.of("apply_url", url, "status", "duplicate"));
                log.info("[applyform] 去重跳过已入队链接: {}", url);
                return existing;
            }
            Map<String, Object> task = findByUrl(url).orElse(new LinkedHashMap<>());
            log.info("[applyform] 入队任务 #{} [{}] {} | {}", task.get("id"), s, c, j);
            return task;
        } catch (Exception e) {
            throw new IllegalStateException("入队失败: " + e.getMessage(), e);
        }
    }

    public Optional<Map<String, Object>> findByUrl(String url) {
        try {
            return jdbcTemplate.queryForList("SELECT * FROM applyform_task WHERE apply_url = ?", url)
                    .stream().findFirst();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public Optional<Map<String, Object>> findById(long id) {
        try {
            return jdbcTemplate.queryForList("SELECT * FROM applyform_task WHERE id = ?", id)
                    .stream().findFirst();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public List<Map<String, Object>> list(String status, int limit) {
        String sql = "SELECT * FROM applyform_task"
                + (status != null && !status.isBlank() ? " WHERE status = ?" : "")
                + " ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 500));
        return status != null && !status.isBlank()
                ? jdbcTemplate.queryForList(sql, status)
                : jdbcTemplate.queryForList(sql);
    }

    /** 取最早的一个 pending 任务（单线程串行跑，避免同时开太多窗口/触发风控） */
    public Optional<Map<String, Object>> nextPending() {
        try {
            return jdbcTemplate.queryForList(
                    "SELECT * FROM applyform_task WHERE status = 'pending' ORDER BY id ASC LIMIT 1")
                    .stream().findFirst();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public boolean markRunning(long id) {
        return jdbcTemplate.update(
                "UPDATE applyform_task SET status = 'running', error = NULL, updated_at = ? "
                        + "WHERE id = ? AND status = 'pending'",
                LocalDateTime.now(), id) > 0;
    }

    public void update(long id, String status, String atsType, String stepsLog,
                       String fieldsLog, String resumeUsed, String screenshotPath, String error) {
        jdbcTemplate.update("""
                UPDATE applyform_task
                   SET status = COALESCE(?, status),
                       ats_type = COALESCE(?, ats_type),
                       steps_log = COALESCE(?, steps_log),
                       fields_log = COALESCE(?, fields_log),
                       resume_used = COALESCE(?, resume_used),
                       screenshot_path = COALESCE(?, screenshot_path),
                       error = ?,
                       updated_at = ?
                 WHERE id = ?
                """, status, atsType, stepsLog, fieldsLog, resumeUsed, screenshotPath,
                truncate(error, 1500), LocalDateTime.now(), id);
    }

    public boolean stop(long id) {
        int n = jdbcTemplate.update(
                "UPDATE applyform_task SET status = 'skipped', error = '用户手动停止', updated_at = ? "
                        + "WHERE id = ? AND status IN ('pending', 'running')",
                LocalDateTime.now(), id);
        return n > 0;
    }

    public String toJson(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
