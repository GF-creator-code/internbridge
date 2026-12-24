package com.getjobs.application.service;

import com.getjobs.application.worker.ProfileApplier;
import com.getjobs.worker.board.BoardConfig;
import com.getjobs.worker.utils.KeywordFilter;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 通用 Board 平台数据服务：4 个新平台共用，表结构严格遵循既有约定
 * <p>
 * - <p>_config：id, keywords, city, account, password, include_keywords, exclude_keywords, enable_ai, wait_time, created_at, updated_at
 * - <p>_data：id, job_id, job_title, job_link, salary, location, company_name, delivery_status(未投递/已投递/投递失败), create_time, update_time
 * </p>
 * 只用 JdbcTemplate 动态表名（平台 key 白名单校验），避免为 4 个平台各写 2 个 entity + mapper。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BoardService {

    /** 允许的平台 key 白名单（防 SQL 注入） */
    public static final Set<String> PLATFORMS = Set.of("ctgoodjobs", "nowcoder", "efinancialcareers", "yingjiesheng");

    private final JdbcTemplate jdbcTemplate;
    private final ProfileApplier profileApplier;

    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private void check(String p) {
        if (p == null || !PLATFORMS.contains(p)) {
            throw new IllegalArgumentException("不支持的 Board 平台: " + p);
        }
    }

    @PostConstruct
    public void ensureTables() {
        for (String p : PLATFORMS) {
            try {
                jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + p + "_config (" +
                        " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        " keywords VARCHAR(500)," +
                        " city VARCHAR(100)," +
                        " account VARCHAR(200)," +
                        " password VARCHAR(200)," +
                        " include_keywords TEXT," +
                        " exclude_keywords TEXT," +
                        " enable_ai INTEGER DEFAULT 1," +
                        " wait_time INTEGER DEFAULT 2," +
                        " created_at DATETIME," +
                        " updated_at DATETIME" +
                        ")");
                for (String col : List.of("include_keywords TEXT", "exclude_keywords TEXT",
                        "enable_ai INTEGER DEFAULT 1", "wait_time INTEGER DEFAULT 2")) {
                    try {
                        jdbcTemplate.execute("ALTER TABLE " + p + "_config ADD COLUMN " + col);
                    } catch (Exception ignored) {
                    }
                }
                jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + p + "_data (" +
                        " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        " job_id VARCHAR(128)," +
                        " job_title VARCHAR(200)," +
                        " job_link VARCHAR(300)," +
                        " salary VARCHAR(100)," +
                        " location VARCHAR(100)," +
                        " company_name VARCHAR(200)," +
                        " delivery_status VARCHAR(20) DEFAULT '未投递'," +
                        " create_time DATETIME," +
                        " update_time DATETIME" +
                        ")");
                jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_" + p + "_job_id ON " + p + "_data(job_id)");
                log.info("已确保 {}_config / {}_data 表存在", p, p);
            } catch (Exception e) {
                log.warn("创建 {} 表失败: {}", p, e.getMessage());
            }
        }
    }

    // ==================== 配置 ====================

    public Map<String, Object> getConfig(String p) {
        check(p);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT * FROM " + p + "_config ORDER BY id ASC LIMIT 1");
        Map<String, Object> out = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            out.put("id", null);
            out.put("keywords", "");
            out.put("city", "");
            out.put("account", "");
            out.put("password", "");
            out.put("includeKeywords", "");
            out.put("excludeKeywords", "");
            out.put("enableAi", true);
            out.put("waitTime", 2);
            return out;
        }
        Map<String, Object> r = rows.get(0);
        out.put("id", r.get("id"));
        out.put("keywords", r.get("keywords") == null ? "" : r.get("keywords"));
        out.put("city", r.get("city"));
        out.put("account", r.get("account"));
        out.put("password", r.get("password"));
        out.put("includeKeywords", r.get("include_keywords") == null ? "" : r.get("include_keywords"));
        out.put("excludeKeywords", r.get("exclude_keywords") == null ? "" : r.get("exclude_keywords"));
        Object ai = r.get("enable_ai");
        out.put("enableAi", ai == null || String.valueOf(ai).equals("1") || Boolean.TRUE.equals(ai));
        Object wt = r.get("wait_time");
        out.put("waitTime", wt == null ? 2 : Integer.parseInt(String.valueOf(wt)));
        return out;
    }

    /** 写入配置（深合并语义：null 字段不覆盖） */
    public Map<String, Object> updateConfig(String p, Map<String, Object> body) {
        check(p);
        Map<String, Object> existing = getConfig(p);
        String keywords = body.get("keywords") != null ? str(body.get("keywords")) : str(existing.get("keywords"));
        String city = body.get("city") != null ? str(body.get("city")) : str(existing.get("city"));
        String account = body.get("account") != null ? str(body.get("account")) : str(existing.get("account"));
        String password = body.get("password") != null && !str(body.get("password")).isBlank()
                ? str(body.get("password")) : str(existing.get("password"));
        String include = body.get("includeKeywords") != null ? str(body.get("includeKeywords"))
                : str(existing.get("includeKeywords"));
        String exclude = body.get("excludeKeywords") != null ? str(body.get("excludeKeywords"))
                : str(existing.get("excludeKeywords"));
        Object enableAiObj = body.get("enableAi");
        boolean enableAi = enableAiObj != null ? Boolean.parseBoolean(str(enableAiObj))
                : Boolean.TRUE.equals(existing.get("enableAi"));
        int waitTime = body.get("waitTime") != null ? Integer.parseInt(str(body.get("waitTime")))
                : Integer.parseInt(str(existing.get("waitTime")));
        String now = LocalDateTime.now().format(DT);
        if (existing.get("id") == null) {
            jdbcTemplate.update("INSERT INTO " + p + "_config (keywords, city, account, password, include_keywords, " +
                            "exclude_keywords, enable_ai, wait_time, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    keywords, city, account, password, include, exclude, enableAi ? 1 : 0, waitTime, now, now);
        } else {
            jdbcTemplate.update("UPDATE " + p + "_config SET keywords=?, city=?, account=?, password=?, include_keywords=?, " +
                            "exclude_keywords=?, enable_ai=?, wait_time=?, updated_at=? WHERE id=?",
                    keywords, city, account, password, include, exclude, enableAi ? 1 : 0, waitTime, now, existing.get("id"));
        }
        return getConfig(p);
    }

    public BoardConfig loadConfig(String p) {
        Map<String, Object> m = getConfig(p);
        BoardConfig c = new BoardConfig();
        List<String> kws = parseList(str(m.get("keywords")));
        List<String> inc = KeywordFilter.parse(str(m.get("includeKeywords")));
        List<String> exc = KeywordFilter.parse(str(m.get("excludeKeywords")));
        try {
            kws = profileApplier.applyKeywords(kws);
            exc = profileApplier.applyExcludeKeywords(exc);
        } catch (Exception ignored) {
        }
        c.setKeywords(kws);
        c.setCity(str(m.get("city")));
        c.setAccount(str(m.get("account")));
        c.setPassword(str(m.get("password")));
        c.setIncludeKeywords(inc);
        c.setExcludeKeywords(exc);
        c.setEnableAi(Boolean.TRUE.equals(m.get("enableAi")));
        c.setWaitTime(Integer.parseInt(str(m.get("waitTime"))));
        return c;
    }

    private static List<String> parseList(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new ArrayList<>();
        String s = raw.trim().replace('，', ',');
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        return Arrays.stream(s.split(",")).map(String::trim)
                .map(t -> t.replaceAll("^[\"']+|[\"']+$", ""))
                .filter(t -> !t.isEmpty()).collect(Collectors.toList());
    }

    // ==================== 岗位数据 ====================

    public boolean existsByJobId(String p, String jobId) {
        check(p);
        if (jobId == null || jobId.isBlank()) return false;
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + p + "_data WHERE job_id = ?", Integer.class, jobId);
        return n != null && n > 0;
    }

    public boolean isDeliveredByJobId(String p, String jobId) {
        check(p);
        if (jobId == null || jobId.isBlank()) return false;
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + p + "_data WHERE job_id = ? AND delivery_status = '已投递'", Integer.class, jobId);
        return n != null && n > 0;
    }

    public void insertJob(String p, String jobId, String title, String link, String salary,
                          String location, String company) {
        check(p);
        String now = LocalDateTime.now().format(DT);
        jdbcTemplate.update("INSERT INTO " + p + "_data (job_id, job_title, job_link, salary, location, company_name, " +
                        "delivery_status, create_time, update_time) VALUES (?,?,?,?,?,?,?, ?,?)",
                jobId, truncate(title, 200), link, truncate(salary, 100), truncate(location, 100),
                truncate(company, 200), "未投递", now, now);
    }

    /** 已有岗位的公司名若此前抓错（如抓到导航文字），补全为正确的公司名 */
    public void updateCompany(String p, String jobId, String company) {
        check(p);
        if (jobId == null || jobId.isBlank() || company == null || company.isBlank()) return;
        jdbcTemplate.update("UPDATE " + p + "_data SET company_name = ?, update_time = ? WHERE job_id = ?",
                truncate(company, 200), LocalDateTime.now().format(DT), jobId);
    }

    public void markStatus(String p, String jobId, String status) {
        check(p);
        if (jobId == null || jobId.isBlank()) return;
        jdbcTemplate.update("UPDATE " + p + "_data SET delivery_status = ?, update_time = ? WHERE job_id = ?",
                status, LocalDateTime.now().format(DT), jobId);
    }

    // ==================== 统计与列表（字段与前端看板一致） ====================

    public Map<String, Object> stats(String p, String statuses, String location, String keyword) {
        List<Map<String, Object>> filtered = query(p, statuses, location, keyword);
        Map<String, Object> kpi = new LinkedHashMap<>();
        long delivered = countStatus(filtered, "已投递");
        long pending = countStatus(filtered, "未投递");
        long failed = countStatus(filtered, "投递失败");
        kpi.put("total", filtered.size());
        kpi.put("delivered", delivered);
        kpi.put("pending", pending);
        kpi.put("failed", failed);
        kpi.put("avgMonthlyK", null);

        Map<String, Object> charts = new LinkedHashMap<>();
        charts.put("byStatus", group(filtered, "delivery_status"));
        charts.put("byCity", group(filtered, "location"));
        charts.put("byCompany", group(filtered, "company_name"));
        charts.put("salaryBuckets", List.of());

        Map<String, Long> byDay = new LinkedHashMap<>();
        for (Map<String, Object> row : filtered) {
            Object t = row.get("create_time");
            String day = t == null ? "" : String.valueOf(t).substring(0, Math.min(10, String.valueOf(t).length()));
            if (!day.isBlank()) byDay.merge(day, 1L, Long::sum);
        }
        List<Map<String, Object>> trend = new ArrayList<>();
        byDay.forEach((k, v) -> trend.add(Map.of("name", k, "value", v)));
        charts.put("dailyTrend", trend);

        return Map.of("kpi", kpi, "charts", charts);
    }

    public Map<String, Object> list(String p, String statuses, String location, String keyword, int page, int size) {
        if (page <= 0) page = 1;
        if (size <= 0) size = 20;
        List<Map<String, Object>> all = query(p, statuses, location, keyword);
        int total = all.size();
        int from = (int) Math.min(total, (long) (page - 1) * size);
        int to = (int) Math.min(total, (long) from + size);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : all.subList(from, to)) {
            items.add(camelize(r));
        }
        return Map.of("items", items, "total", total, "page", page, "size", size);
    }

    private List<Map<String, Object>> query(String p, String statuses, String location, String keyword) {
        check(p);
        StringBuilder sql = new StringBuilder("SELECT * FROM " + p + "_data WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (statuses != null && !statuses.isBlank()) {
            List<String> st = Arrays.stream(statuses.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
            if (!st.isEmpty()) {
                sql.append(" AND delivery_status IN (");
                sql.append(String.join(",", st.stream().map(s -> "?").toList())).append(")");
                args.addAll(st);
            }
        }
        if (location != null && !location.isBlank()) {
            sql.append(" AND location = ?");
            args.add(location.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (company_name LIKE ? OR job_title LIKE ?)");
            args.add("%" + keyword.trim() + "%");
            args.add("%" + keyword.trim() + "%");
        }
        sql.append(" ORDER BY id DESC");
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    private static long countStatus(List<Map<String, Object>> rows, String st) {
        return rows.stream().filter(r -> st.equals(str(r.get("delivery_status")))).count();
    }

    private static List<Map<String, Object>> group(List<Map<String, Object>> rows, String key) {
        Map<String, Long> m = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String v = str(r.get(key));
            if (!v.isBlank()) m.merge(v, 1L, Long::sum);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        m.forEach((k, v) -> out.add(Map.of("name", k, "value", v)));
        return out;
    }

    private static Map<String, Object> camelize(Map<String, Object> r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.get("id"));
        out.put("jobId", r.get("job_id"));
        out.put("jobTitle", r.get("job_title"));
        out.put("jobLink", r.get("job_link"));
        out.put("salary", r.get("salary"));
        out.put("location", r.get("location"));
        out.put("companyName", r.get("company_name"));
        out.put("deliveryStatus", r.get("delivery_status"));
        out.put("createTime", r.get("create_time"));
        out.put("updateTime", r.get("update_time"));
        return out;
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
