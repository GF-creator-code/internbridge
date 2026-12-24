package com.getjobs.applyform;

import com.getjobs.application.service.AiService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 微信群岗位 Excel → 邮件自动投递引擎。
 * <p>
 * 岗位表里的投递方式通常是「简历发送至邮箱」并附邮件命名要求（如
 * 「姓名-本科学校-专业-年级-实习时长」），而不是网页网申表单。本服务：
 * <ol>
 *   <li>导入 Excel 解析出的行（地点/远程/JD/投递邮箱）；</li>
 *   <li>按「邮箱 + JD 指纹」去重，避免重复投递；</li>
 *   <li>用 AI 从 JD 提取公司/岗位、判定是否匹配简历、按命名要求生成邮件主题；</li>
 *   <li>通过 163 SMTP（ssl://smtp.163.com:465，授权码）发送带简历 PDF 附件的邮件；</li>
 *   <li>全程记录到 email_delivery_task 状态机（pending / matched / sent / failed / skipped）。</li>
 * </ol>
 * <p>
 * 与 EmailMonitor163 共用 EMAIL_163_ADDRESS / EMAIL_163_AUTH_CODE 配置；
 * 授权码只存本地 db/getjobs.db，不进日志。SMTP 用纯 JDK SSLSocket 实现，不引入新依赖。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmailDeliveryService {

    private final JdbcTemplate jdbcTemplate;
    private final ApplicantProfileService profileService;
    private final AiService aiService;

    private static final String SMTP_HOST = "smtp.163.com";
    private static final int SMTP_PORT = 465;
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[\\w.\\-+]+@[\\w.\\-]+\\.\\w+");
    private static final Pattern NAMING_PATTERN = Pattern.compile(
            "(?i)(?:邮件主题|邮件命名|简历命名|命名格式|主题格式|命名方式|subject)[^\\n]{0,40}?[：:是为]?\\s*[“\"'「《]([^”\"'」》]{4,120})[”\"'」》]");
    private static final Pattern NAMING_LOOSE = Pattern.compile(
            "(?i)(?:邮件主题|邮件命名|简历命名|命名格式|subject)[^\\n]{0,120}");

    @PostConstruct
    public void init() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS email_delivery_task (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source_file TEXT,
                    group_name TEXT,
                    location TEXT,
                    remote TEXT,
                    company TEXT,
                    job_title TEXT,
                    jd_text TEXT,
                    to_email TEXT,
                    naming_hint TEXT,
                    subject TEXT,
                    body TEXT,
                    resume_path TEXT,
                    status TEXT DEFAULT 'pending',
                    match_reason TEXT,
                    error TEXT,
                    jd_fingerprint TEXT,
                    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
                    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
                )""");
        // 兼容老库：用 PRAGMA 精确判断列是否存在（空表时 SELECT 会抛异常，不能用来探测列）
        boolean hasFingerprint = jdbcTemplate.query(
                "PRAGMA table_info(email_delivery_task)",
                rs -> {
                    while (rs.next()) {
                        if ("jd_fingerprint".equalsIgnoreCase(rs.getString("name"))) {
                            return true;
                        }
                    }
                    return false;
                });
        if (!hasFingerprint) {
            jdbcTemplate.execute("ALTER TABLE email_delivery_task ADD COLUMN jd_fingerprint TEXT");
        }
        // SQLite 无内置 md5；老表遗留行用行号占位，保证唯一索引可建（新行由 Java 计算真实指纹）
        try {
            jdbcTemplate.execute("""
                    UPDATE email_delivery_task
                       SET jd_fingerprint = 'legacy-' || id
                     WHERE jd_fingerprint IS NULL""");
        } catch (Exception ignored) {
        }
        jdbcTemplate.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_email_delivery_dedup ON email_delivery_task(to_email, jd_fingerprint)");
        log.info("[maildelivery] 邮件投递表已就绪");
    }

    /** 导入 Excel 解析出的岗位行，返回 {imported, duplicate, noEmail, total} */
    public Map<String, Object> importRows(List<Map<String, Object>> rows, String sourceFile, String groupName) {
        int imported = 0, duplicate = 0, noEmail = 0;
        if (rows == null) rows = List.of();
        for (Map<String, Object> row : rows) {
            String jd = str(row.get("jd"));
            String email = str(row.get("email"));
            if (email.isBlank()) {
                Matcher m = EMAIL_PATTERN.matcher(jd);
                if (m.find()) email = m.group();
            }
            if (!EMAIL_PATTERN.matcher(email).find()) {
                noEmail++;
                continue;
            }
            String fingerprint = md5(jd.length() > 1200 ? jd.substring(0, 1200) : jd);
            try {
                int n = jdbcTemplate.update("""
                        INSERT OR IGNORE INTO email_delivery_task
                            (source_file, group_name, location, remote, jd_text, to_email,
                             naming_hint, jd_fingerprint, status, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?)
                        """, nz(sourceFile), nz(groupName), str(row.get("location")),
                        str(row.get("remote")), jd, email, extractNamingHint(jd),
                        fingerprint, LocalDateTime.now(), LocalDateTime.now());
                if (n > 0) imported++;
                else duplicate++;
            } catch (Exception e) {
                log.warn("[maildelivery] 入队失败 {}: {}", email, e.getMessage());
                duplicate++;
            }
        }
        log.info("[maildelivery] 导入 {} 行：新增 {}，去重 {}，无邮箱 {}",
                rows.size(), imported, duplicate, noEmail);
        return Map.of("total", rows.size(), "imported", imported,
                "duplicate", duplicate, "noEmail", noEmail);
    }

    public List<Map<String, Object>> list(String status, int limit) {
        String sql = "SELECT * FROM email_delivery_task"
                + (status != null && !status.isBlank() ? " WHERE status = ?" : "")
                + " ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 500));
        return status != null && !status.isBlank()
                ? jdbcTemplate.queryForList(sql, status)
                : jdbcTemplate.queryForList(sql);
    }

    public Map<String, Object> get(long id) {
        return jdbcTemplate.queryForList("SELECT * FROM email_delivery_task WHERE id = ?", id)
                .stream().findFirst().orElse(null);
    }

    /**
     * 分析待处理任务：AI 提取公司/岗位、匹配度、按命名要求生成邮件主题。
     * 只处理 status=pending 的任务，最多 max 条；AI 熔断或余额不足时跳过不报错。
     */
    public Map<String, Object> analyzePending(int max) {
        List<Map<String, Object>> pending = jdbcTemplate.queryForList(
                "SELECT * FROM email_delivery_task WHERE status = 'pending' ORDER BY id ASC LIMIT ?", max);
        int analyzed = 0, matched = 0, unmatched = 0;
        for (Map<String, Object> row : pending) {
            long id = ((Number) row.get("id")).longValue();
            try {
                if (aiService.isAiQuotaExhausted()) {
                    log.info("[maildelivery] AI 熔断中，停止本轮分析");
                    break;
                }
                String jd = str(row.get("jd_text"));
                String resume = str(profileService.getRaw().get("resumeContent"));
                if (resume.length() > 2500) resume = resume.substring(0, 2500);
                String prompt = """
                        你是求职投递助手。根据下面【岗位信息】和【简历】，完成三件事并只输出一个 JSON 对象（不要 markdown 代码块）：
                        {"company":"公司名","title":"岗位名","matched":true/false,"reason":"一句话匹配理由","subject":"按命名要求生成的邮件主题"}
                        规则：
                        1) company/title 从岗位信息里提取，提取不到填空字符串；
                        2) matched 严格基于【简历】内容判断，明显要求硕士/CPA/多年经验/特定专业不符的填 false；
                        3) subject 必须严格遵守岗位信息中的【邮件命名要求】，用【简历】中的真实信息替换占位符（姓名、学校、专业、年级、实习时长、每周到岗天数、所在城市、应聘岗位）；若是本科生不适用硕士字段则填「—」或省略；若没有命名要求，用「<姓名>-<学校>-<专业>-应聘<岗位名>」。
                        4) 不虚构任何硬信息。
                        【邮件命名要求】：%s
                        【岗位信息】：
                        %s
                        【简历】：
                        %s
                        """.formatted(str(row.get("naming_hint")),
                        jd.length() > 1800 ? jd.substring(0, 1800) : jd, resume);
                String answer = aiService.sendRequest(prompt);
                Map<String, Object> parsed = parseAiJson(answer);
                String company = str(parsed.get("company"));
                String title = str(parsed.get("title"));
                String reason = str(parsed.get("reason"));
                String subject = str(parsed.get("subject"));
                if (subject.isBlank()) {
                    subject = fallbackSubject(title, str(row.get("naming_hint")));
                }
                boolean isMatch = !Boolean.FALSE.equals(parsed.get("matched"));
                String status = isMatch ? "matched" : "skipped";
                jdbcTemplate.update("""
                        UPDATE email_delivery_task
                           SET company = ?, job_title = ?, subject = ?, body = ?, match_reason = ?,
                               status = ?, resume_path = ?, updated_at = ?
                         WHERE id = ?
                        """, company, title, subject, buildBody(company, title), reason, status,
                        defaultResumePath(), LocalDateTime.now(), id);
                analyzed++;
                if (isMatch) matched++; else unmatched++;
            } catch (Exception e) {
                log.warn("[maildelivery] 分析任务 #{} 失败: {}", id, e.getMessage());
                jdbcTemplate.update("UPDATE email_delivery_task SET status = 'needs_review', error = ?, updated_at = ? WHERE id = ?",
                        truncate(e.getMessage(), 500), LocalDateTime.now(), id);
            }
        }
        return Map.of("analyzed", analyzed, "matched", matched, "skipped", unmatched);
    }

    /** 重新生成某条任务的分析结果（人工改 JD/命名要求后重跑） */
    public Map<String, Object> analyzeOne(long id) {
        jdbcTemplate.update("UPDATE email_delivery_task SET status = 'pending', error = NULL WHERE id = ?", id);
        Map<String, Object> r = get(id);
        if (r == null) return Map.of("error", "任务不存在");
        // 直接调用内部逻辑：借 analyzePending 的相同处理
        String jd = str(r.get("jd_text"));
        String resume = str(profileService.getRaw().get("resumeContent"));
        if (resume.length() > 2500) resume = resume.substring(0, 2500);
        String prompt = """
                你是求职投递助手。根据下面【岗位信息】和【简历】，只输出一个 JSON 对象（不要 markdown）：
                {"company":"公司名","title":"岗位名","matched":true/false,"reason":"一句话理由","subject":"邮件主题"}
                邮件命名要求：%s
                岗位信息：%s
                简历：%s
                用【简历】中的真实信息替换占位符（姓名、学校、专业、年级、实习时长、每周到岗天数、城市）。不虚构硬信息。
                """.formatted(str(r.get("naming_hint")),
                jd.length() > 1800 ? jd.substring(0, 1800) : jd, resume);
        try {
            Map<String, Object> p = parseAiJson(aiService.sendRequest(prompt));
            String title = str(p.get("title"));
            String subject = str(p.get("subject"));
            if (subject.isBlank()) subject = fallbackSubject(title, str(r.get("naming_hint")));
            boolean matched = !Boolean.FALSE.equals(p.get("matched"));
            jdbcTemplate.update("""
                    UPDATE email_delivery_task
                       SET company=?, job_title=?, subject=?, body=?, match_reason=?, status=?,
                           resume_path=?, error=NULL, updated_at=?
                     WHERE id=?
                    """, str(p.get("company")), title, subject, buildBody(str(p.get("company")), title),
                    str(p.get("reason")), matched ? "matched" : "skipped",
                    defaultResumePath(), LocalDateTime.now(), id);
            return get(id);
        } catch (Exception e) {
            jdbcTemplate.update("UPDATE email_delivery_task SET status='needs_review', error=?, updated_at=? WHERE id=?",
                    truncate(e.getMessage(), 500), LocalDateTime.now(), id);
            return Map.of("error", e.getMessage());
        }
    }

    /** 发送单条邮件（可覆盖主题/正文/简历路径） */
    public Map<String, Object> send(long id, String subjectOverride, String bodyOverride, String resumeOverride) {
        Map<String, Object> row = get(id);
        if (row == null) return Map.of("success", false, "message", "任务不存在");
        String address = str(config("EMAIL_163_ADDRESS"));
        String authCode = str(config("EMAIL_163_AUTH_CODE"));
        if (address.isBlank()) {
            return Map.of("success", false,
                    "message", "未配置 163 邮箱地址（POST /api/applyform/maildelivery/config {address, authCode}）");
        }
        if (authCode.isBlank()) {
            return Map.of("success", false,
                    "message", "未配置 163 邮箱授权码（POST /api/applyform/maildelivery/config {authCode}）");
        }
        String to = str(row.get("to_email"));
        String subject = subjectOverride != null && !subjectOverride.isBlank()
                ? subjectOverride : str(row.get("subject"));
        if (subject.isBlank()) subject = fallbackSubject(str(row.get("job_title")), str(row.get("naming_hint")));
        String body = bodyOverride != null && !bodyOverride.isBlank()
                ? bodyOverride : str(row.get("body"));
        if (body.isBlank()) body = buildBody(str(row.get("company")), str(row.get("job_title")));
        String resume = resumeOverride != null && !resumeOverride.isBlank()
                ? resumeOverride : str(row.get("resume_path"));
        if (resume.isBlank()) resume = defaultResumePath();
        Path resumeFile = Paths.get(resume);
        if (!Files.isRegularFile(resumeFile)) {
            jdbcTemplate.update("UPDATE email_delivery_task SET status='failed', error=?, updated_at=? WHERE id=?",
                    "简历文件不存在: " + resume, LocalDateTime.now(), id);
            return Map.of("success", false, "message", "简历文件不存在: " + resume);
        }
        try {
            sendSmtp(address, authCode, to, subject, body, resumeFile);
            jdbcTemplate.update("UPDATE email_delivery_task SET status='sent', subject=?, body=?, resume_path=?, error=NULL, updated_at=? WHERE id=?",
                    subject, body, resume, LocalDateTime.now(), id);
            log.info("[maildelivery] 已发送任务 #{} → {} | {}", id, to, subject);
            return Map.of("success", true, "message", "已投递至 " + to, "subject", subject);
        } catch (Exception e) {
            jdbcTemplate.update("UPDATE email_delivery_task SET status='failed', error=?, updated_at=? WHERE id=?",
                    truncate(e.getMessage(), 500), LocalDateTime.now(), id);
            log.warn("[maildelivery] 任务 #{} 发送失败: {}", id, e.getMessage());
            return Map.of("success", false, "message", e.getMessage());
        }
    }

    /** 批量发送 matched 状态的任务 */
    public Map<String, Object> sendMatched(int max) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id FROM email_delivery_task WHERE status = 'matched' ORDER BY id ASC LIMIT ?", max);
        int ok = 0, fail = 0;
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            boolean s = Boolean.TRUE.equals(send(id, null, null, null).get("success"));
            if (s) ok++; else fail++;
        }
        return Map.of("attempted", rows.size(), "sent", ok, "failed", fail);
    }

    /** SMTP 配置状态（不返回授权码明文） */
    public Map<String, Object> status() {
        String address = str(config("EMAIL_163_ADDRESS"));
        String authCode = str(config("EMAIL_163_AUTH_CODE"));
        return Map.of(
                "configured", !authCode.isBlank(),
                "address", address,
                "smtp", SMTP_HOST + ":" + SMTP_PORT,
                "resume", defaultResumePath());
    }

    public void saveConfig(String address, String authCode) {
        upsert("EMAIL_163_ADDRESS", address);
        if (authCode != null && !authCode.isBlank()) {
            upsert("EMAIL_163_AUTH_CODE", authCode);
        }
    }

    private void upsert(String key, String value) {
        jdbcTemplate.update("""
                INSERT INTO config (config_key, config_value, config_type, category, description, created_at, updated_at)
                VALUES (?, ?, 'string', 'email', '163 邮箱网申邮件投递/邀约监听', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                ON CONFLICT(config_key) DO UPDATE SET config_value = excluded.config_value,
                                                      updated_at = CURRENT_TIMESTAMP
                """, key, value);
    }

    private String config(String key) {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT config_value FROM config WHERE config_key = ?", key);
            return rows.isEmpty() ? "" : str(rows.get(0).get("config_value"));
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 纯 JDK 实现 163 SMTP SSL 发送：EHLO → AUTH LOGIN → MAIL FROM → RCPT TO → DATA（multipart/mixed，UTF-8 正文 + PDF 附件）。
     */
    private void sendSmtp(String from, String authCode, String to, String subject, String body, Path attachment)
            throws Exception {
        try (var socket = SSLSocketFactory.getDefault().createSocket(SMTP_HOST, SMTP_PORT)) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            readReply(in); // 220
            cmd(out, in, "EHLO localhost");
            cmd(out, in, "AUTH LOGIN");
            cmd(out, in, b64(from));
            cmd(out, in, b64(authCode));
            cmd(out, in, "MAIL FROM:<" + from + ">");
            cmd(out, in, "RCPT TO:<" + to + ">");
            cmd(out, in, "DATA");

            String boundary = "----InternBridgeBoundary" + System.currentTimeMillis();
            StringBuilder mime = new StringBuilder();
            String displayName = senderDisplayName();
            mime.append("From: =?UTF-8?B?").append(b64(displayName)).append("?= <").append(from).append(">\r\n");
            mime.append("To: <").append(to).append(">\r\n");
            mime.append("Subject: =?UTF-8?B?").append(b64(subject)).append("?=\r\n");
            mime.append("MIME-Version: 1.0\r\n");
            mime.append("Content-Type: multipart/mixed; boundary=\"").append(boundary).append("\"\r\n");
            mime.append("X-Mailer: InternBridge\r\n\r\n");
            mime.append("--").append(boundary).append("\r\n");
            mime.append("Content-Type: text/plain; charset=UTF-8\r\n");
            mime.append("Content-Transfer-Encoding: base64\r\n\r\n");
            mime.append(b64Lines(body)).append("\r\n");
            mime.append("--").append(boundary).append("\r\n");
            mime.append("Content-Type: application/pdf; name=\"").append(attachment.getFileName()).append("\"\r\n");
            mime.append("Content-Disposition: attachment; filename=\"").append(attachment.getFileName()).append("\"\r\n");
            mime.append("Content-Transfer-Encoding: base64\r\n\r\n");
            mime.append(b64Lines(Files.readAllBytes(attachment))).append("\r\n");
            mime.append("--").append(boundary).append("--\r\n.");

            out.write(mime.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String reply = readReply(in); // 250 queued
            if (!reply.startsWith("250")) throw new IllegalStateException("SMTP DATA 被拒绝: " + reply);
            cmd(out, in, "QUIT");
        }
    }

    private static void cmd(OutputStream out, BufferedReader in, String line) throws Exception {
        out.write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String reply = readReply(in);
        if (reply.startsWith("5") || reply.startsWith("4")) {
            throw new IllegalStateException("SMTP " + line.split(" ")[0] + " 失败: " + reply);
        }
    }

    private static String readReply(BufferedReader in) throws Exception {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            sb.append(line).append("\n");
            if (line.length() >= 4 && line.charAt(3) == ' ') break;
        }
        return sb.toString().trim();
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64Lines(String s) {
        return b64Lines(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64Lines(byte[] bytes) {
        String encoded = Base64.getEncoder().encodeToString(bytes);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < encoded.length(); i += 76) {
            sb.append(encoded, i, Math.min(i + 76, encoded.length())).append("\r\n");
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseAiJson(String text) {
        if (text == null) return Map.of();
        String clean = text.replaceAll("(?s)^.*?```(?:json)?", "").replaceAll("```.*$", "").trim();
        int a = clean.indexOf('{'), b = clean.lastIndexOf('}');
        if (a < 0 || b <= a) return Map.of();
        try {
            return new org.json.JSONObject(clean.substring(a, b + 1)).toMap();
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String extractNamingHint(String jd) {
        Matcher m = NAMING_PATTERN.matcher(jd);
        if (m.find()) return m.group(1).trim();
        Matcher l = NAMING_LOOSE.matcher(jd);
        if (l.find()) return l.group().trim();
        return "";
    }

    private String fallbackSubject(String title, String namingHint) {
        Map<String, Object> p = profileService.getRaw();
        String name = str(ApplicantProfileService.findValue(p, "basic.nameZh", "nameZh"));
        String school = str(ApplicantProfileService.findValue(p, "education.school", "school"));
        String major = str(ApplicantProfileService.findValue(p, "education.major", "major"));
        String duration = str(ApplicantProfileService.findValue(p, "intention.duration", "duration"));
        if (!namingHint.isBlank() && !namingHint.contains("邮件主题")) {
            return namingHint.replaceAll("姓名|名字", name)
                    .replaceAll("本科学校|学校名称|院校|学校", school)
                    .replaceAll("专业", major)
                    .replaceAll("实习时长|最长可实习时间|可实习时间", duration)
                    .replaceAll("[“\"'」》]", "")
                    .replaceAll("年级|硕士学校|硕士专业", "—")
                    .trim();
        }
        return name + "-" + school + "-" + major + "-应聘" + (title.isBlank() ? "实习生" : title) + "-" + duration;
    }

    private String buildBody(String company, String title) {
        Map<String, Object> p = profileService.getRaw();
        String name = str(ApplicantProfileService.findValue(p, "basic.nameZh", "nameZh"));
        String school = str(ApplicantProfileService.findValue(p, "education.school", "school"));
        String major = str(ApplicantProfileService.findValue(p, "education.major", "major"));
        String phone = str(ApplicantProfileService.findValue(p, "basic.phone", "phone"));
        String email = str(ApplicantProfileService.findValue(p, "basic.email", "email"));
        String duration = str(ApplicantProfileService.findValue(p, "intention.duration", "duration"));
        String daysPerWeek = str(ApplicantProfileService.findValue(p, "intention.daysPerWeek", "daysPerWeek"));
        return "您好，\n\n"
                + "我是" + name + "，" + school + major + "专业在读，"
                + "应聘" + (company.isBlank() ? "" : company) + "「" + (title.isBlank() ? "实习岗位" : title) + "」。\n"
                + (daysPerWeek.isBlank() ? "" : "每周可实习 " + daysPerWeek + " 天，")
                + duration + "，附件为个人简历，期待有机会进一步沟通。\n\n"
                + "电话：" + phone + "\n邮箱：" + email + "\n\n此致\n" + name + "\n";
    }

    /** 发件人显示名取自申请人档案，未导入资料时回退为 InternBridge */
    private String senderDisplayName() {
        String name = str(ApplicantProfileService.findValue(profileService.getRaw(), "basic.nameZh", "nameZh"));
        return name.isBlank() ? "InternBridge" : name;
    }

    private String defaultResumePath() {
        return "profile-files/resume_zh.pdf";
    }

    private static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
