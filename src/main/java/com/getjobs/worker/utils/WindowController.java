package com.getjobs.worker.utils;

import com.google.gson.JsonObject;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 浏览器窗口「最小化但不占屏、可点任务栏拉出查看」控制器。
 * <p>
 * 背景：原先静默模式用 --window-position=-32000,-32000 把窗口移到屏幕外，
 * 任务栏图标点开也看不到内容。改为：窗口留在正常位置但通过 CDP
 * Browser.setWindowBounds(windowState=minimized) 最小化到任务栏：
 * <ul>
 *   <li>不会主动弹出遮挡桌面（启动时最小化，新开的弹窗也自动最小化）；</li>
 *   <li>用户点击任务栏图标即可还原窗口查看当前页面；</li>
 *   <li>用户还原后不再自动最小化，直到用户自己再次最小化窗口。</li>
 * </ul>
 * 每个 BrowserContext 启动一个守护线程轮询窗口状态（约 2.5s 一次）。
 */
@Slf4j
public final class WindowController {

    private static final Map<String, AtomicBoolean> RUNNING = new ConcurrentHashMap<>();
    private static final long MINIMIZE_GRACE_MS = 3000L;

    private WindowController() {
    }

    public static void start(String key, BrowserContext context) {
        if (context == null) {
            return;
        }
        AtomicBoolean running = RUNNING.computeIfAbsent(key, k -> new AtomicBoolean(false));
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> watch(key, context, running), "win-ctl-" + key);
        t.setDaemon(true);
        t.start();
        log.info("[win] 已启动窗口最小化控制器: {}", key);
    }

    public static void stop(String key) {
        AtomicBoolean r = RUNNING.get(key);
        if (r != null) {
            r.set(false);
        }
    }

    private static void watch(String key, BrowserContext context, AtomicBoolean running) {
        Map<Page, CDPSession> sessions = new ConcurrentHashMap<>();
        Set<Integer> knownWindows = ConcurrentHashMap.newKeySet();
        Set<Integer> userRestored = ConcurrentHashMap.newKeySet();
        Map<Integer, Long> lastAutoMinimizeAt = new ConcurrentHashMap<>();
        // 新开标签页（context.newPage）会让 Windows 把最小化窗口还原成 normal；
        // 记录最近一次新开页时间，4 秒内的 normal 判定为「开页副作用」而不是用户点击任务栏还原。
        java.util.concurrent.atomic.AtomicLong lastNewPageAt = new java.util.concurrent.atomic.AtomicLong(0);
        try {
            context.onPage(p -> lastNewPageAt.set(System.currentTimeMillis()));
        } catch (Exception ignored) {
        }
        while (running.get()) {
            try {
                List<Page> pages;
                try {
                    pages = context.pages();
                } catch (Exception e) {
                    break;
                }
                for (Page p : pages) {
                    try {
                        if (p.isClosed()) {
                            sessions.remove(p);
                            continue;
                        }
                        CDPSession s = sessions.get(p);
                        if (s == null) {
                            s = context.newCDPSession(p);
                            sessions.put(p, s);
                        }
                        Integer windowId = getWindowId(s);
                        if (windowId == null) {
                            continue;
                        }
                        String state = getWindowState(s, windowId);
                        if ("minimized".equals(state)) {
                            userRestored.remove(windowId);
                            continue;
                        }
                        // 窗口当前是 normal / maximized
                        if (userRestored.contains(windowId)) {
                            // 用户主动从任务栏拉出查看，不再打扰
                            continue;
                        }
                        long now = System.currentTimeMillis();
                        Long lastAt = lastAutoMinimizeAt.get(windowId);
                        boolean recentNewPage = now - lastNewPageAt.get() < 4000L;
                        if (lastAt != null && now - lastAt < MINIMIZE_GRACE_MS) {
                            // 刚下发过最小化，等系统生效；若仍为 normal 则再下发一次
                            minimize(s, windowId);
                            lastAutoMinimizeAt.put(windowId, now);
                        } else if (knownWindows.contains(windowId)) {
                            if (recentNewPage) {
                                // 新开标签页引起的还原（非用户操作）：立刻重新最小化
                                minimize(s, windowId);
                                lastAutoMinimizeAt.put(windowId, now);
                            } else {
                                // 之前已最小化过、现在又变回 normal 且无新开页 → 判定为用户手动还原
                                userRestored.add(windowId);
                                log.info("[win] {} 检测到窗口被用户还原(windowId={})，保持可见不自动最小化", key, windowId);
                            }
                        } else {
                            knownWindows.add(windowId);
                            minimize(s, windowId);
                            lastAutoMinimizeAt.put(windowId, now);
                            log.info("[win] {} 已自动最小化窗口(windowId={})", key, windowId);
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception e) {
                log.debug("[win] 窗口状态轮询异常: {}", e.getMessage());
            }
            try {
                Thread.sleep(2500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        sessions.clear();
    }

    private static Integer getWindowId(CDPSession session) {
        try {
            JsonObject r = session.send("Browser.getWindowForTarget");
            if (r != null && r.has("windowId")) {
                return r.get("windowId").getAsInt();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String getWindowState(CDPSession session, int windowId) {
        try {
            JsonObject params = new JsonObject();
            params.addProperty("windowId", windowId);
            JsonObject r = session.send("Browser.getWindowBounds", params);
            if (r != null && r.has("bounds")) {
                JsonObject b = r.getAsJsonObject("bounds");
                if (b != null && b.has("windowState")) {
                    return b.get("windowState").getAsString();
                }
            }
        } catch (Exception ignored) {
        }
        return "normal";
    }

    private static void minimize(CDPSession session, int windowId) {
        try {
            JsonObject bounds = new JsonObject();
            bounds.addProperty("windowState", "minimized");
            JsonObject params = new JsonObject();
            params.addProperty("windowId", windowId);
            params.add("bounds", bounds);
            session.send("Browser.setWindowBounds", params);
        } catch (Exception e) {
            log.debug("[win] 最小化窗口失败: {}", e.getMessage());
        }
    }
}
