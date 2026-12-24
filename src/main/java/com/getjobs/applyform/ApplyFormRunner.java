package com.getjobs.applyform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.getjobs.worker.utils.BrowserResolver;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 网申任务串行执行器：单后台线程轮询 pending 任务，按需懒启动一个 offscreen 浏览器，
 * 复用 context、每单结束关掉多余标签页，不会像各平台任务那样堆积窗口。
 * <p>
 * 与平台 worker 解耦：JobsDB / OfferToday / 邮件监听只负责入队，不阻塞主循环。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ApplyFormRunner {

    private final ApplyFormTaskService taskService;
    private final ApplicationFormFiller filler;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    @Value("${internbridge.task-window:offscreen}")
    private String taskWindowMode;

    @Value("${internbridge.applyform.enabled:true}")
    private boolean enabled;

    private ExecutorService executor;
    private Playwright playwright;
    private BrowserContext context;
    private Page page;

    @PostConstruct
    public void start() {
        if (!enabled) {
            log.info("[applyform] 自动执行已禁用（internbridge.applyform.enabled=false）");
            return;
        }
        executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "applyform-runner");
            t.setDaemon(true);
            return t;
        });
        executor.submit(this::loop);
        log.info("[applyform] 网申任务执行器已启动（轮询 5s，窗口模式 {}）", taskWindowMode);
    }

    private void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Map<String, Object> task = taskService.nextPending().orElse(null);
                if (task == null) {
                    Thread.sleep(5_000);
                    continue;
                }
                long id = ((Number) task.get("id")).longValue();
                if (!taskService.markRunning(id)) {
                    continue;
                }
                log.info("[applyform] 开始处理任务 #{}: {}", id, task.get("apply_url"));
                ApplicationFormFiller.Result result = runOne(id, String.valueOf(task.get("apply_url")), task);
                taskService.update(id, result.status(), result.atsType(),
                        taskService.toJson(result.steps()), taskService.toJson(result.fieldsLog()),
                        result.resumeUsed(), result.screenshotPath(), result.error());
                log.info("[applyform] 任务 #{} 结束：status={} ats={} 步骤={} 日志={}",
                        id, result.status(), result.atsType(), result.steps().size(), result.error() == null ? "正常" : result.error());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("[applyform] 任务循环异常: {}", e.getMessage(), e);
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private ApplicationFormFiller.Result runOne(long id, String url, Map<String, Object> task) {
        try {
            ensureBrowser();
            page.navigate(url, new Page.NavigateOptions()
                    .setTimeout(45_000)
                    .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED));
            return filler.fill(page, task);
        } catch (Exception e) {
            log.warn("[applyform] 任务 #{} 打开链接失败: {}", id, e.getMessage());
            try {
                closeExtraPages();
            } catch (Exception ignored) {
            }
            return new ApplicationFormFiller.Result("failed", "generic", List.of(), Map.of(),
                    null, null, e.getMessage());
        } finally {
            closeExtraPages();
        }
    }

    private synchronized void ensureBrowser() {
        if (page != null && !page.isClosed() && context != null) {
            return;
        }
        closeQuietly();
        log.info("[applyform] 启动网申专用浏览器（{}）", taskWindowMode);
        playwright = Playwright.create();
        Path userDataDir = Paths.get(System.getProperty("user.dir"), "browser-data-tasks", "applyform");
        boolean headless = "headless".equalsIgnoreCase(taskWindowMode);
        boolean offscreen = !headless && !"normal".equalsIgnoreCase(taskWindowMode);
        BrowserResolver.Choice browser = BrowserResolver.resolve();
        BrowserType.LaunchPersistentContextOptions opts = new BrowserType.LaunchPersistentContextOptions()
                .setHeadless(headless)
                .setSlowMo(headless ? 0 : 20)
                .setViewportSize(null);
        BrowserType engine;
        if (browser.engine() == BrowserResolver.Engine.FIREFOX) {
            engine = playwright.firefox();
        } else if (browser.engine() == BrowserResolver.Engine.WEBKIT) {
            engine = playwright.webkit();
        } else {
            engine = playwright.chromium();
            List<String> args = new ArrayList<>(List.of(
                    "--test-type", "--no-first-run", "--no-default-browser-check",
                    "--no-proxy-server", "--proxy-bypass-list=*",
                    "--disable-blink-features=AutomationControlled",
                    "--disable-background-timer-throttling",
                    "--disable-backgrounding-occluded-windows",
                    "--disable-renderer-backgrounding",
                    "--disable-features=CalculateNativeWinOcclusion"));
            if (offscreen) {
                args.add("--window-size=1680,1050");
            } else {
                args.add("--start-maximized");
            }
            opts.setExecutablePath(browser.executable()).setArgs(args);
        }
        context = engine.launchPersistentContext(userDataDir, opts);
        if (offscreen) {
            com.getjobs.worker.utils.WindowController.start("applyform", context);
        }
        injectCookies();
        List<Page> pages = context.pages();
        page = pages.isEmpty() ? context.newPage() : pages.get(0);
        page.setDefaultTimeout(15_000);
    }

    /**
     * 注入 DB 里的 SEEK / JobsDB 登录态。
     * <p>
     * JobsDB 的 /apply/external 中转页会先走 SEEK OAuth，如果专用浏览器没有 SEEK Cookie，
     * 会被重定向到 login.seek.com，后续表单根本出不来（实测任务 #3 踩过）。
     */
    private void injectCookies() {
        try {
            List<Cookie> cookies = new ArrayList<>();
            for (String platform : List.of("jobsdb", "seek")) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT cookie_value FROM cookie WHERE platform = ? ORDER BY id DESC LIMIT 1",
                        platform);
                if (rows.isEmpty()) continue;
                String json = String.valueOf(rows.get(0).get("cookie_value"));
                if (json == null || json.isBlank()) continue;
                JsonNode arr = objectMapper.readTree(json);
                if (!arr.isArray()) continue;
                for (JsonNode n : arr) {
                    if (!n.hasNonNull("name") || !n.hasNonNull("value") || !n.hasNonNull("domain")) continue;
                    Cookie c = new Cookie(n.get("name").asText(), n.get("value").asText());
                    c.domain = n.get("domain").asText();
                    if (n.hasNonNull("path")) c.path = n.get("path").asText();
                    if (n.hasNonNull("expires")) c.expires = n.get("expires").asDouble();
                    if (n.hasNonNull("httpOnly")) c.httpOnly = n.get("httpOnly").asBoolean();
                    if (n.hasNonNull("secure")) c.secure = n.get("secure").asBoolean();
                    if (n.hasNonNull("sameSite")) {
                        try {
                            c.sameSite = com.microsoft.playwright.options.SameSiteAttribute.valueOf(
                                    n.get("sameSite").asText().toUpperCase());
                        } catch (Exception ignored) {
                        }
                    }
                    cookies.add(c);
                }
            }
            if (!cookies.isEmpty()) {
                context.addCookies(cookies);
                log.info("[applyform] 已注入 {} 条 SEEK/JobsDB Cookie", cookies.size());
            }
        } catch (Exception e) {
            log.warn("[applyform] 注入 SEEK Cookie 失败: {}", e.getMessage());
        }
    }

    private synchronized void closeExtraPages() {
        if (context == null) {
            return;
        }
        try {
            for (Page p : new ArrayList<>(context.pages())) {
                if (p == page) continue;
                try {
                    p.close();
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            log.debug("[applyform] 清理多余标签页失败: {}", e.getMessage());
        }
    }

    private void closeQuietly() {
        try { if (page != null) page.close(); } catch (Exception ignored) {}
        try { if (context != null) context.close(); } catch (Exception ignored) {}
        try { if (playwright != null) playwright.close(); } catch (Exception ignored) {}
        page = null;
        context = null;
        playwright = null;
    }

    @PreDestroy
    public void destroy() {
        if (executor != null) executor.shutdownNow();
        closeQuietly();
        log.info("[applyform] 已释放网申浏览器资源");
    }
}
