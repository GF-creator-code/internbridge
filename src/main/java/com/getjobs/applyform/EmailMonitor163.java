package com.getjobs.applyform;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 163 邮箱 IMAP 邀约监听（可选）。
 * <p>
 * 163 需要：① 开启 IMAP/SMTP 服务；② 使用「授权码」而非登录密码；
 * ③ 登录前发送 IMAP ID 命令，否则返回 Unsafe Login。
 * <p>
 * 未配置 EMAIL_163_AUTH_CODE 时完全静默，不建立连接；配置后每 3 分钟轮询一次，
 * 按 Message-ID 去重，筛选含「国金证券|校招|网申|测评|笔试|面试|邀请」等关键词的邮件，
 * 提取正文链接并入队 applyform_task（source=email_invite）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailMonitor163 {

    private static final String IMAP_HOST = "imap.163.com";
    private static final int IMAP_PORT = 993;
    private static final Pattern INVITE_KEYWORD = Pattern.compile(
            "(?i)(国金证券|國金證券|sinolink|校招|校園招聘|校园招聘|网申|網申|测评|測評|笔试|筆試|"
                    + "面试|面試|邀请|邀請|invitation|apply|internship|campus)");
    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)https?://[^\\s\"'<>\\\\）)】]+");
    private static final Pattern SKIP_URL = Pattern.compile(
            "(?i)(unsubscribe|退订|退訂|163\\.com|netease|logo|\\.png|\\.jpg|\\.gif|\\.css|\\.js)");
    private static final Pattern MESSAGE_ID = Pattern.compile("(?im)^Message-ID:\\s*(.+)$");
    private static final Pattern SUBJECT = Pattern.compile("(?im)^Subject:\\s*(.+)$");
    private static final Pattern FROM = Pattern.compile("(?im)^From:\\s*(.+)$");
    private static final Pattern ENCODED_WORD = Pattern.compile("=\\?([^?]+)\\?([bqBQ])\\?([^?]+)\\?=");

    private final JdbcTemplate jdbcTemplate;
    private final ApplyFormTaskService taskService;

    private Thread worker;
    private volatile boolean running = true;

    @PostConstruct
    public void start() {
        worker = new Thread(() -> {
            // 启动后先等 20 秒，避免与服务初始化/登录态恢复抢资源
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                return;
            }
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    if (isConfigured()) {
                        pollOnce();
                    }
                } catch (Exception e) {
                    log.warn("[applyform] 163 邮箱轮询异常: {}", e.getMessage());
                }
                try {
                    Thread.sleep(180_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "applyform-email163");
        worker.setDaemon(true);
        worker.start();
    }

    @PreDestroy
    public void destroy() {
        running = false;
        if (worker != null) worker.interrupt();
    }

    public boolean isConfigured() {
        Map<String, Object> cfg = config();
        return cfg.get("EMAIL_163_AUTH_CODE") != null
                && !String.valueOf(cfg.get("EMAIL_163_AUTH_CODE")).isBlank()
                && !"false".equalsIgnoreCase(String.valueOf(cfg.getOrDefault("EMAIL_163_ENABLED", "true")));
    }

    public Map<String, Object> status() {
        Map<String, Object> cfg = config();
        String address = str(cfg.get("EMAIL_163_ADDRESS"));
        boolean enabled = isConfigured();
        return Map.of(
                "configured", enabled,
                "address", address,
                "imapHost", IMAP_HOST + ":" + IMAP_PORT,
                "pollSeconds", 180,
                "hint", enabled ? "已启用 IMAP 邀约监听" : "未设置授权码，轮询休眠（可在 settings 配置 EMAIL_163_AUTH_CODE）");
    }

    public int pollOnce() {
        Map<String, Object> cfg = config();
        String address = str(cfg.get("EMAIL_163_ADDRESS"));
        String authCode = str(cfg.get("EMAIL_163_AUTH_CODE"));
        if (address.isBlank() || authCode.isBlank()) {
            log.info("[applyform] 163 邮箱未配置地址或授权码，跳过轮询");
            return 0;
        }
        Set<String> seen = loadSeen();
        int added = 0;
        try (ImapClient imap = new ImapClient(address, authCode)) {
            imap.connectAndLogin();
            List<String> uids = imap.searchUnseen();
            log.info("[applyform] 163 邮箱检索到 {} 封未读邮件", uids.size());
            for (String num : uids) {
                String raw = imap.fetch(num);
                if (raw == null || raw.isBlank()) continue;
                String mid = group(MESSAGE_ID, raw);
                String key = mid != null && !mid.isBlank() ? mid.trim() : "num:" + num;
                if (seen.contains(key)) continue;
                seen.add(key);
                if (!INVITE_KEYWORD.matcher(raw).find()) continue;
                String subject = decodeMime(group(SUBJECT, raw));
                String from = decodeMime(group(FROM, raw));
                String body = decodeBody(raw);
                String link = firstApplyLink(body);
                if (link == null) {
                    log.debug("[applyform] 邮件《{}》未找到可用申请链接", subject);
                    continue;
                }
                String company = subject.contains("国金证券") || subject.contains("國金證券") ? "国金证券" : "";
                taskService.enqueue(link, "email_invite", "163", company, subject);
                added++;
                log.info("[applyform] 从 163 邮件入队邀约: {} | {} | {}", from, subject, link);
            }
            saveSeen(seen);
        } catch (Exception e) {
            log.warn("[applyform] 163 邮箱轮询失败: {}", e.getMessage());
        }
        return added;
    }

    private String firstApplyLink(String text) {
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            String url = m.group().replaceAll("[.,;:]+$", "");
            if (!SKIP_URL.matcher(url).find()) {
                return url;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> config() {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT config_key, config_value FROM config WHERE config_key LIKE 'EMAIL_163_%'");
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                out.put(String.valueOf(r.get("config_key")), r.get("config_value"));
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    public void saveConfig(String address, String authCode, Boolean enabled) {
        upsert("EMAIL_163_ADDRESS", address);
        if (authCode != null && !authCode.isBlank()) {
            upsert("EMAIL_163_AUTH_CODE", authCode);
        }
        if (enabled != null) {
            upsert("EMAIL_163_ENABLED", enabled ? "true" : "false");
        }
    }

    private void upsert(String key, String value) {
        jdbcTemplate.update("""
                INSERT INTO config (config_key, config_value, config_type, category, description, created_at, updated_at)
                VALUES (?, ?, 'string', 'email', '163 邮箱网申邀约监听', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                ON CONFLICT(config_key) DO UPDATE SET config_value = excluded.config_value,
                                                      updated_at = CURRENT_TIMESTAMP
                """, key, value);
    }

    private Set<String> loadSeen() {
        Set<String> out = new LinkedHashSet<>();
        try {
            String raw = str(config().get("EMAIL_163_SEEN_IDS"));
            if (!raw.isBlank()) {
                for (String part : raw.split("\\|")) {
                    if (!part.isBlank()) out.add(part.trim());
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void saveSeen(Set<String> seen) {
        List<String> list = new ArrayList<>(seen);
        if (list.size() > 200) {
            list = list.subList(list.size() - 200, list.size());
        }
        upsert("EMAIL_163_SEEN_IDS", String.join("|", list));
    }

    private static String decodeMime(String s) {
        if (s == null) return "";
        Matcher m = ENCODED_WORD.matcher(s);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            sb.append(s, last, m.start());
            String charset = m.group(1);
            String enc = m.group(2).toUpperCase(Locale.ROOT);
            String payload = m.group(3);
            try {
                byte[] bytes = "B".equals(enc)
                        ? Base64.getDecoder().decode(payload)
                        : quotedPrintable(payload.getBytes(StandardCharsets.US_ASCII));
                sb.append(new String(bytes, charset));
            } catch (Exception e) {
                sb.append(payload);
            }
            last = m.end();
        }
        sb.append(s.substring(last));
        return sb.toString().replaceAll("[\r\n]+", " ").trim();
    }

    private static String decodeBody(String raw) {
        // 优先取 text/plain 部分；简单处理 base64 / quoted-printable 正文
        int sep = raw.indexOf("\r\n\r\n");
        if (sep < 0) sep = raw.indexOf("\n\n");
        if (sep < 0) return raw;
        String headers = raw.substring(0, sep);
        String body = raw.substring(sep + (raw.substring(sep).startsWith("\r\n") ? 4 : 2));
        if (headers.toLowerCase(Locale.ROOT).contains("content-transfer-encoding: base64")) {
            try {
                return new String(Base64.getMimeDecoder().decode(body.replaceAll("\\s+", "")),
                        StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
        }
        if (headers.toLowerCase(Locale.ROOT).contains("content-transfer-encoding: quoted-printable")) {
            return new String(quotedPrintable(body.getBytes(StandardCharsets.ISO_8859_1)),
                    StandardCharsets.UTF_8);
        }
        return body;
    }

    private static byte[] quotedPrintable(byte[] src) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < src.length; i++) {
            if (src[i] == '=' && i + 2 < src.length) {
                int hi = Character.digit(src[i + 1], 16);
                int lo = Character.digit(src[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            out.write(src[i]);
        }
        return out.toByteArray();
    }

    private static String group(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? m.group(1) : null;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    /** 极简 IMAP 客户端：支持 ID / LOGIN / SELECT / SEARCH / FETCH BODY.PEEK[] 与字面量读取 */
    private static class ImapClient implements AutoCloseable {
        private final String user;
        private final String authCode;
        private InputStream in;
        private OutputStream out;
        private int tag = 0;

        ImapClient(String user, String authCode) {
            this.user = user;
            this.authCode = authCode;
        }

        void connectAndLogin() throws IOException {
            var socket = SSLSocketFactory.getDefault().createSocket(IMAP_HOST, IMAP_PORT);
            socket.setSoTimeout(25_000);
            in = socket.getInputStream();
            out = socket.getOutputStream();
            readResponse("*");
            command("ID", "(\"name\" \"internbridge\" \"version\" \"1.0\" \"vendor\" \"internbridge\")");
            command("LOGIN", quote(user) + " " + quote(authCode));
            command("SELECT", "INBOX");
        }

        List<String> searchUnseen() throws IOException {
            String resp = command("SEARCH", "UNSEEN");
            List<String> nums = new ArrayList<>();
            for (String line : resp.split("\r?\n")) {
                if (line.startsWith("* SEARCH")) {
                    for (String tok : line.substring(8).trim().split("\\s+")) {
                        if (tok.matches("\\d+")) nums.add(tok);
                    }
                }
            }
            return nums;
        }

        String fetch(String num) throws IOException {
            return command("FETCH", num + " (BODY.PEEK[])");
        }

        private String command(String cmd, String args) throws IOException {
            String t = "A" + (++tag);
            String line = t + " " + cmd + (args.isBlank() ? "" : " " + args) + "\r\n";
            out.write(line.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return readResponse(t);
        }

        private String readResponse(String expectedTag) throws IOException {
            StringBuilder sb = new StringBuilder();
            ByteArrayOutputStream currentLine = new ByteArrayOutputStream();
            boolean done = false;
            while (!done) {
                int b = in.read();
                if (b < 0) break;
                if (b == '\r') continue;
                if (b == '\n') {
                    String line = currentLine.toString(StandardCharsets.UTF_8);
                    currentLine.reset();
                    sb.append(line).append('\n');
                    // 字面量 {N}：精确读取 N 字节正文（按 UTF-8 解码，避免中文乱码）
                    Matcher lit = Pattern.compile("\\{(\\d+)\\}$").matcher(line);
                    if (lit.find()) {
                        int size = Integer.parseInt(lit.group(1));
                        if (size > 2_000_000) {
                            log.warn("[applyform] 跳过超大邮件字面量 {} bytes", size);
                            break;
                        }
                        byte[] literal = new byte[size];
                        int off = 0;
                        while (off < size) {
                            int r = in.read(literal, off, size - off);
                            if (r < 0) break;
                            off += r;
                        }
                        sb.append(new String(literal, 0, off, StandardCharsets.UTF_8));
                        continue;
                    }
                    if (expectedTag.equals("*") ? line.startsWith("* OK")
                            : (line.startsWith(expectedTag + " OK") || line.startsWith(expectedTag + " NO")
                            || line.startsWith(expectedTag + " BAD"))) {
                        done = true;
                    }
                } else {
                    currentLine.write(b);
                }
            }
            return sb.toString();
        }

        private static String quote(String s) {
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }

        @Override
        public void close() {
            try {
                if (out != null) out.write("A999 LOGOUT\r\n".getBytes(StandardCharsets.UTF_8));
                if (out != null) out.flush();
            } catch (Exception ignored) {
            }
        }
    }
}
