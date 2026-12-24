package com.getjobs.worker.service;

import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BoardService;
import com.getjobs.application.service.GlobalBlacklistService;
import com.getjobs.applyform.ApplyFormTaskService;
import com.getjobs.worker.board.BoardConfig;
import com.getjobs.worker.board.BoardSpec;
import com.getjobs.worker.board.BoardWorker;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.PlatformTaskBrowser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 4 个新 Board 平台的任务编排（共用）：执行走 PlatformTaskBrowser.run(platform, ...)，
 * 带与 JobsdbJobService 一致的 stop 看门狗（15 秒无响应强制复位 isRunning）。
 * <p>
 * 与 PlaywrightManager 的共享浏览器登录监控解耦：isLoggedIn 直接反映 cookie 表里有没有
 * 对应平台的 Cookie，start 不强制要求已登录（外链/applyform 投递不依赖平台登录）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BoardJobService {

    private static final long FORCE_RESET_GRACE_MS = 15_000L;

    private final PlatformTaskBrowser platformTaskBrowser;
    private final BoardService boardService;
    private final AiService aiService;
    private final ApplyFormTaskService applyFormTaskService;
    private final GlobalBlacklistService globalBlacklistService;
    private final com.getjobs.application.service.CookieService cookieService;

    private final Map<String, AtomicBoolean> runningMap = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> stopMap = new ConcurrentHashMap<>();

    private AtomicBoolean runningFlag(String p) {
        return runningMap.computeIfAbsent(p, k -> new AtomicBoolean(false));
    }

    private AtomicBoolean stopFlag(String p) {
        return stopMap.computeIfAbsent(p, k -> new AtomicBoolean(false));
    }

    public void executeDelivery(String platform, Consumer<JobProgressMessage> progressCallback) {
        if (!BoardService.PLATFORMS.contains(platform)) {
            progressCallback.accept(JobProgressMessage.error(platform, "不支持的 Board 平台"));
            return;
        }
        AtomicBoolean running = runningFlag(platform);
        if (!running.compareAndSet(false, true)) {
            progressCallback.accept(JobProgressMessage.warning(platform, "任务已在运行中"));
            return;
        }
        AtomicBoolean stop = stopFlag(platform);
        stop.set(false);
        BoardSpec spec = BoardSpec.specs().get(platform);
        try {
            BoardConfig config = boardService.loadConfig(platform);
            Set<String> black = Set.of();
            try {
                black = globalBlacklistService.getBlackCompanies();
            } catch (Exception ignored) {
            }
            final Set<String> blackSet = black;
            BoardWorker worker = new BoardWorker(spec, config, boardService, aiService, applyFormTaskService,
                    blackSet, (msg, cur, total) -> progressCallback.accept(
                    cur != null && total != null
                            ? JobProgressMessage.progress(platform, msg, cur, total)
                            : JobProgressMessage.info(platform, msg)), stop::get);
            worker.prepare();

            Integer delivered = platformTaskBrowser.run(platform, taskPage -> worker.execute(taskPage));
            progressCallback.accept(JobProgressMessage.success(platform,
                    String.format("投递任务完成，共处理 %d 个职位", delivered == null ? 0 : delivered)));
        } catch (Exception e) {
            log.error("[{}] 投递任务执行失败", platform, e);
            progressCallback.accept(JobProgressMessage.error(platform, "投递失败: " + e.getMessage()));
        } finally {
            running.set(false);
            stop.set(false);
        }
    }

    public void stopDelivery(String platform) {
        AtomicBoolean running = runningFlag(platform);
        if (!running.get()) return;
        stopFlag(platform).set(true);
        Thread t = new Thread(() -> {
            long deadline = System.currentTimeMillis() + FORCE_RESET_GRACE_MS;
            while (running.get() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (running.get()) {
                log.warn("[{}] 投递任务 {} 秒内未响应停止指令，强制复位运行状态", platform, FORCE_RESET_GRACE_MS / 1000);
                running.set(false);
            }
        }, "board-" + platform + "-stop-watchdog");
        t.setDaemon(true);
        t.start();
    }

    public boolean isRunning(String platform) {
        return runningFlag(platform).get();
    }

    public Map<String, Object> getStatus(String platform) {
        Map<String, Object> status = new java.util.HashMap<>();
        status.put("platform", platform);
        status.put("isRunning", isRunning(platform));
        status.put("isLoggedIn", hasCookie(platform));
        return status;
    }

    /** 以 cookie 表是否有非空 Cookie 作为登录态依据（新平台未接入 PlaywrightManager 共享浏览器） */
    public boolean hasCookie(String platform) {
        try {
            var entity = cookieService.getCookieByPlatform(platform);
            return entity != null && entity.getCookieValue() != null && !entity.getCookieValue().isBlank();
        } catch (Exception e) {
            return false;
        }
    }
}
