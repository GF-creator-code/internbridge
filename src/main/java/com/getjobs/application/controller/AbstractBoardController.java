package com.getjobs.application.controller;

import com.getjobs.application.service.BoardService;
import com.getjobs.application.service.TaskProgressBroadcaster;
import com.getjobs.worker.manager.PlatformTaskBrowser;
import com.getjobs.worker.service.BoardJobService;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 新 Board 平台通用控制器基类：子类只提供 @RequestMapping("/api/<p>") 与 platform()。
 * 路由、响应字段与 OfferTodayController 对齐，前端可直接照模板复用。
 */
@Slf4j
@CrossOrigin(origins = "*")
public abstract class AbstractBoardController {

    private static final ExecutorService LOGIN_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "board-login");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    protected BoardService boardService;
    @Autowired
    protected BoardJobService boardJobService;
    @Autowired
    protected TaskProgressBroadcaster taskProgressBroadcaster;
    @Autowired
    protected PlatformTaskBrowser platformTaskBrowser;

    protected abstract String platform();

    protected abstract String label();

    protected abstract String loginUrl();

    @GetMapping("/config")
    public Map<String, Object> getConfig() {
        return Map.of("config", boardService.getConfig(platform()));
    }

    @PutMapping("/config")
    public Map<String, Object> updateConfig(@RequestBody Map<String, Object> body) {
        return boardService.updateConfig(platform(), body);
    }

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        boolean logged = boardJobService.hasCookie(platform());
        Map<String, Object> r = new HashMap<>();
        r.put("success", true);
        r.put("isLoggedIn", logged);
        r.put("message", logged ? "已有 Cookie" : "未登录（Cookie 表为空）");
        return ResponseEntity.ok(r);
    }

    /**
     * 登录：在任务浏览器里打开该平台登录页。默认用 normal 窗口模式临时显示窗口方便扫码/输验证码，
     * 若当前是 offscreen 静默运行则提示从任务栏调出。登录完成后 PlatformTaskBrowser 会自动回写 Cookie 到 DB。
     */
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerLogin() {
        Map<String, Object> r = new HashMap<>();
        try {
            // 在平台任务浏览器里打开登录页；该浏览器任务结束时会自动回写 Cookie
            CompletableFuture.runAsync(() -> {
                try {
                    platformTaskBrowser.run(platform(), page -> {
                        navigateQuietly(page, loginUrl());
                        // 保持页面打开等待用户登录（最长 5 分钟）：cookie 由任务结束时统一回写 DB，
                        // 这里不能在循环里读 DB cookie（那正是本任务要写入的），改看页面 cookie 与 URL 变化。
                        for (int i = 0; i < 60; i++) {
                            try {
                                Thread.sleep(5000);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                            try {
                                String u = page.url() == null ? "" : page.url().toLowerCase();
                                int cookieCount = page.context().cookies().size();
                                if (!u.contains("login") && cookieCount >= 8 && i >= 2) {
                                    log.info("[{}] 页面已离开登录页且 Cookie 数为 {}，结束等待并保存登录态", platform(), cookieCount);
                                    break;
                                }
                            } catch (Exception e) {
                                break;
                            }
                        }
                        return null;
                    });
                } catch (Exception e) {
                    log.warn("[{}] 登录窗口异常: {}", platform(), e.getMessage());
                }
            }, LOGIN_EXECUTOR);
            r.put("success", true);
            r.put("message", label() + " 登录窗口已打开（若窗口静默移出屏幕，请从任务栏点 Edge 图标调出）。登录完成后 Cookie 会自动保存。");
            return ResponseEntity.ok(r);
        } catch (Exception e) {
            r.put("success", false);
            r.put("message", "触发登录失败: " + e.getMessage());
            return ResponseEntity.status(500).body(r);
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout() {
        return ResponseEntity.ok(Map.of("success", true, "message", label() + " 已退出（Cookie 清理请用 /api/cookie/save 或数据库）"));
    }

    @GetMapping("/stats")
    public Map<String, Object> stats(@RequestParam(value = "statuses", required = false) String statuses,
                                     @RequestParam(value = "location", required = false) String location,
                                     @RequestParam(value = "keyword", required = false) String keyword) {
        return boardService.stats(platform(), statuses, location, keyword);
    }

    @GetMapping("/list")
    public Map<String, Object> list(@RequestParam(value = "statuses", required = false) String statuses,
                                    @RequestParam(value = "location", required = false) String location,
                                    @RequestParam(value = "keyword", required = false) String keyword,
                                    @RequestParam(value = "page", defaultValue = "1") Integer page,
                                    @RequestParam(value = "size", defaultValue = "20") Integer size) {
        return boardService.list(platform(), statuses, location, keyword, page, size);
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startJob() {
        Map<String, Object> response = new HashMap<>();
        if (boardJobService.isRunning(platform())) {
            response.put("success", false);
            response.put("message", label() + " 任务已在运行中");
            response.put("status", "running");
            return ResponseEntity.badRequest().body(response);
        }
        CompletableFuture.runAsync(() -> boardJobService.executeDelivery(platform(), msg -> {
            log.info("[{}] {}", msg.getPlatform(), msg.getMessage());
            taskProgressBroadcaster.broadcast(msg);
        }));
        response.put("success", true);
        response.put("message", label() + " 任务启动成功");
        response.put("status", "started");
        return ResponseEntity.ok(response);
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopJob() {
        Map<String, Object> response = new HashMap<>();
        if (!boardJobService.isRunning(platform())) {
            response.put("success", false);
            response.put("message", "没有正在运行的 " + label() + " 任务");
            return ResponseEntity.badRequest().body(response);
        }
        boardJobService.stopDelivery(platform());
        response.put("success", true);
        response.put("message", label() + " 任务停止请求已发送");
        return ResponseEntity.ok(response);
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getCurrentStatus() {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.putAll(boardJobService.getStatus(platform()));
        response.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(response);
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        return ResponseEntity.ok(Map.of("success", true, "service", platform() + "Controller",
                "status", "healthy", "timestamp", System.currentTimeMillis()));
    }

    private static void navigateQuietly(Page page, String url) {
        try {
            page.navigate(url, new Page.NavigateOptions().setTimeout(45_000)
                    .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED));
        } catch (Exception e) {
            log.debug("导航登录页异常: {}", e.getMessage());
        }
    }
}
