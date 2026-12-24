package com.getjobs.worker.board;

import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BoardService;
import com.getjobs.applyform.ApplyFormTaskService;
import com.getjobs.worker.utils.KeywordFilter;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.LoadState;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 通用 Board 投递 worker：搜索/输入关键词 → 单次 JS 采集卡片 → 过滤/去重 →
 * 详情页读 JD → AI 匹配 → 站内投递或外部链接入队 applyform。
 * <p>
 * 不在实例上共享状态，每次任务 new 一个实例；依赖由 BoardJobService 传入。
 */
@Slf4j
public class BoardWorker {

    public interface ProgressCallback {
        void onProgress(String message, Integer current, Integer total);
    }

    private static final int MAX_PAGES_PER_KEYWORD = 3;
    private static final int MAX_DELIVER_PER_KEYWORD = 15;

    private static final String FALLBACK_TEXT = "您好，我对这个岗位很感兴趣，相关经历见简历，期待进一步沟通。";

    private static final String CLOSE_OVERLAYS_JS = """
            () => {
              for (const m of document.querySelectorAll('.modal.show, .el-dialog__wrapper, [role="dialog"]')) {
                try {
                  if (getComputedStyle(m).display === 'none') continue;
                  const btn = m.querySelector('.close, .btn-close, .el-dialog__close, button[aria-label="Close"], button[aria-label="close"]');
                  if (btn) { try { btn.click(); } catch (e) {} }
                  m.style.display = 'none'; m.classList.remove('show');
                } catch (e) {}
              }
              for (const b of document.querySelectorAll('.modal-backdrop')) { try { b.remove(); } catch (e) {} }
              try { document.body.classList.remove('modal-open'); document.body.style.overflow = ''; } catch (e) {}
            }
            """;

    private final BoardSpec spec;
    private final BoardConfig config;
    private final BoardService boardService;
    private final AiService aiService;
    private final ApplyFormTaskService applyFormTaskService;
    private final ProgressCallback callback;
    private final Supplier<Boolean> shouldStopCallback;
    private final Set<String> blackCompanies;

    private boolean loginRequired = false;

    public BoardWorker(BoardSpec spec, BoardConfig config, BoardService boardService, AiService aiService,
                       ApplyFormTaskService applyFormTaskService, Set<String> blackCompanies,
                       ProgressCallback callback, Supplier<Boolean> shouldStopCallback) {
        this.spec = spec;
        this.config = config;
        this.boardService = boardService;
        this.aiService = aiService;
        this.applyFormTaskService = applyFormTaskService;
        this.blackCompanies = blackCompanies == null ? Set.of() : blackCompanies;
        this.callback = callback;
        this.shouldStopCallback = shouldStopCallback;
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    public boolean prepare() {
        log.info("[{}] 准备工作完成", spec.platform());
        return true;
    }

    public int execute(Page page) {
        int deliveredTotal = 0;
        List<String> keywords = config.getKeywords();
        if (keywords.isEmpty()) {
            keywords = spec.defaultKeywords();
        }
        notifyInfo(spec.label() + " 任务开始，关键词: " + keywords);

        for (String kw : keywords) {
            if (shouldStop() || aiService.isAiQuotaExhausted()) break;
            int deliveredForKw = 0;
            for (int pageNo = 1; pageNo <= MAX_PAGES_PER_KEYWORD && deliveredForKw < MAX_DELIVER_PER_KEYWORD; pageNo++) {
                if (shouldStop()) break;
                List<Map<String, Object>> jobs;
                try {
                    jobs = openAndCollect(page, kw, pageNo);
                } catch (Exception e) {
                    log.warn("[{}] 采集第 {} 页异常: {}", spec.platform(), pageNo, e.getMessage());
                    break;
                }
                if (jobs.isEmpty()) {
                    log.info("[{}] 关键词【{}】第 {} 页无岗位，结束该关键词", spec.platform(), kw, pageNo);
                    break;
                }
                notifyInfo("关键词【" + kw + "】第 " + pageNo + " 页采集到 " + jobs.size() + " 个岗位");

                boolean reachedEnd = true;
                for (Map<String, Object> job : jobs) {
                    if (shouldStop() || deliveredForKw >= MAX_DELIVER_PER_KEYWORD) {
                        reachedEnd = false;
                        break;
                    }
                    try {
                        String title = str(job.get("title"));
                        String company = str(job.get("company"));
                        String link = str(job.get("url"));
                        String jobId = str(job.get("jobId"));
                        if (jobId.isBlank() || link.isBlank()) continue;

                        if (boardService.isDeliveredByJobId(spec.platform(), jobId)) continue;
                        if (!keywordMatch(title + " " + str(job.get("cardText")))) continue;
                        final String companyFilter = company;
                        if (blackCompanies.stream().anyMatch(bc -> !bc.isBlank() && companyFilter.toLowerCase().contains(bc.toLowerCase()))) {
                            continue;
                        }

                        // 详情页读 JD（同时拿准确公司名）
                        Page detail = null;
                        String jd = str(job.get("cardText"));
                        try {
                            detail = page.context().newPage();
                            detail.setDefaultTimeout(15_000);
                            navigateSafe(detail, link);
                            PlaywrightUtil.sleep(2);
                            detail.evaluate(CLOSE_OVERLAYS_JS);
                            String dt = safeBodyText(detail);
                            String card = str(job.get("cardText"));
                            if (dt.length() > 200) {
                                String merged = (card.isBlank() ? "" : card + "\n") + dt;
                                jd = merged.length() > 2600 ? merged.substring(0, 2600) : merged;
                            }
                            String realCompany = extractCompany(detail, company);
                            if (!realCompany.isBlank()) company = realCompany;
                        } catch (Exception e) {
                            log.debug("[{}] 打开详情失败 {}: {}", spec.platform(), link, e.getMessage());
                        } finally {
                            closeQuietly(detail);
                        }

                        // 入库（若尚未存在）
                        if (!boardService.existsByJobId(spec.platform(), jobId)) {
                            boardService.insertJob(spec.platform(), jobId, title, link,
                                    str(job.get("salary")), str(job.get("location")), company);
                        } else if (!company.isBlank()) {
                            boardService.updateCompany(spec.platform(), jobId, company);
                        }

                        // AI 匹配
                        boolean matched = true;
                        String draft = FALLBACK_TEXT;
                        if (config.isEnableAi()) {
                            if (aiService.isAiQuotaExhausted()) break;
                            AiService.MatchDecision d = aiService.judgeAndDraft(
                                    spec.platform(), kw, company, title, jd, FALLBACK_TEXT);
                            matched = d.matched();
                            draft = d.text() != null ? d.text() : FALLBACK_TEXT;
                        }
                        if (!matched) {
                            log.info("[{}] AI 判定不匹配，跳过：{} | {}", spec.platform(), company, title);
                            continue;
                        }

                        // 投递：外链或需登录的站内投递 → 交给 applyform 引擎
                        boolean done = applyJob(page, job, company, title, draft);
                        if (done) {
                            boardService.markStatus(spec.platform(), jobId, "已投递");
                            deliveredForKw++;
                            deliveredTotal++;
                            notifyInfo("已处理投递：" + company + " | " + title);
                        }
                    } catch (Exception e) {
                        log.warn("[{}] 处理岗位失败: {}", spec.platform(), e.getMessage());
                    }
                }
                if (!reachedEnd || jobs.size() < 5) break;
            }
            notifyInfo("关键词【" + kw + "】完成，本次处理 " + deliveredForKw + " 个");
        }
        notifyInfo(spec.label() + " 投递任务完成，本次共 " + deliveredTotal + " 个");
        return deliveredTotal;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> openAndCollect(Page page, String kw, int pageNo) {
        page.setDefaultTimeout(20_000);
        if (spec.searchInputSelector() != null) {
            // 第 1 页：打开 base 并输入关键词回车；后续页优先用当前 URL 的分页参数
            if (pageNo == 1) {
                navigateSafe(page, spec.baseUrl());
                PlaywrightUtil.sleep(3);
                dismissOverlays(page);
                if (spec.cookieConsentScript() != null) {
                    safeEval(page, spec.cookieConsentScript());
                }
                PlaywrightUtil.sleep(1);
                fillSearchInput(page, kw);
                page.keyboard().press("Enter");
                PlaywrightUtil.sleep(Math.max(3, config.getWaitTime() + 1));
            } else {
                // 尝试翻页参数
                String url = page.url();
                if (url.contains("page=")) {
                    String next = url.replaceAll("([?&]page=)\\d+", "$1" + pageNo);
                    navigateSafe(page, next);
                    PlaywrightUtil.sleep(3);
                } else {
                    // 尝试点「下一页」
                    boolean clicked = clickNext(page);
                    if (!clicked) return List.of();
                    PlaywrightUtil.sleep(3);
                }
            }
        } else {
            navigateSafe(page, spec.buildSearchUrl(kw, pageNo));
            PlaywrightUtil.sleep(Math.max(3, config.getWaitTime()));
            dismissOverlays(page);
        }

        dismissOverlays(page);
        if (isCaptchaPage(page) && !waitForSecurityCheck(page, 45)) {
            log.warn("[{}] 安全验证 45 秒内未通过，暂停该关键词（可在任务浏览器手动验证后重试）", spec.platform());
            return List.of();
        }
        // 首次采集为空时多等两轮再判定无岗位（部分站点首屏渲染较慢 / 刚过安全验证）
        for (int attempt = 1; attempt <= 3; attempt++) {
            Object raw = page.evaluate(spec.cardCollectScript());
            List<Map<String, Object>> out = new ArrayList<>();
            if (raw instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
            if (attempt < 3) {
                PlaywrightUtil.sleep(2);
                dismissOverlays(page);
            }
        }
        return List.of();
    }

    /** 优先 Playwright 真实输入（触发前端监听最可靠），失败再退回原生 setter 赋值 */
    private void fillSearchInput(Page page, String kw) {
        try {
            page.locator(spec.searchInputSelector()).first().fill(kw,
                    new com.microsoft.playwright.Locator.FillOptions().setTimeout(8000));
            return;
        } catch (Exception e) {
            log.debug("[{}] fill 失败，改用 JS 赋值: {}", spec.platform(), e.getMessage());
        }
        safeEval(page, "(kw) => { const el = document.querySelector('" + jsStr(spec.searchInputSelector()) + "'); "
                + " if (!el) return; const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;"
                + " setter.call(el, kw); el.dispatchEvent(new Event('input', { bubbles: true })); el.focus(); }", kw);
    }

    private boolean clickNext(Page page) {
        try {
            Object r = page.evaluate("""
                    () => {
                      for (const a of document.querySelectorAll('a, button')) {
                        const t = (a.innerText || '').trim();
                        if (/^(下一页|Next|next|›|»)$/.test(t) && !a.disabled) { a.click(); return true; }
                      }
                      return false;
                    }
                    """);
            return Boolean.TRUE.equals(r);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 投递动作：外链 ATS → 直接入队 applyform；
     * 站内投递（CTgoodjobs / 牛客 / 应届生站内详情）→ 尝试点击「申请/投递」按钮，
     * 若弹出登录要求或跳到外部域名 → 捕获最终 URL 入队 applyform。
     */
    private boolean applyJob(Page listPage, Map<String, Object> job, String company, String title, String draft) {
        String url = str(job.get("url"));
        String detailUrl = url;

        // 优先在详情页点申请按钮（新标签页）
        Page detail = null;
        try {
            detail = listPage.context().newPage();
            detail.setDefaultTimeout(15_000);
            navigateSafe(detail, url);
            PlaywrightUtil.sleep(2);
            dismissOverlays(detail);
            String before = detail.url();

            // 1) 先找「官网/外部网申」外链按钮（牛客「官网投递」、应届生「立即申请」外链）
            String external = clickExternalApplyLink(detail);
            if (external != null && external.startsWith("http")) {
                applyFormTaskService.enqueue(external, spec.platform(), spec.platform(), company, title);
                log.info("[{}] 捕获外部网申链接入队：{} | {}", spec.platform(), title, external);
                return true;
            }

            // 2) 点击站内申请/立即投递按钮
            boolean clicked = clickApplyButton(detail);
            if (clicked) {
                PlaywrightUtil.sleep(3);
                String after = detail.url();
                if (isLoginRedirect(after)) {
                    log.warn("[{}] 投递跳转登录页，入队 applyform 异步处理（需先登录）: {}", spec.platform(), after);
                    loginRequired = true;
                    applyFormTaskService.enqueue(after, spec.platform(), spec.platform(), company, title);
                    return false;
                }
                // 跳到外部域名或仍在非站内域名 → 入队
                if (spec.isExternal(after) || after.contains("/apply") || after.contains("applyform")) {
                    applyFormTaskService.enqueue(after, spec.platform(), spec.platform(), company, title);
                    log.info("[{}] 投递跳转网申页入队：{} | {}", spec.platform(), title, after);
                    return true;
                }
                // 站内直接显示投递成功字样
                String body = safeBodyText(detail);
                if (body.contains("投递成功") || body.contains("申请成功") || body.contains("已投递")
                        || body.toLowerCase().contains("application submitted")) {
                    return true;
                }
            }

            // 3) 兜底：详情页 URL 若是站内申请详情页，交给 applyform 引擎处理（它不依赖本平台登录态或走外链）
            applyFormTaskService.enqueue(detailUrl, spec.platform(), spec.platform(), company, title);
            log.info("[{}] 投递入口未直接完成，已入队 applyform：{} | {}", spec.platform(), title, detailUrl);
            return false;
        } catch (Exception e) {
            log.debug("[{}] 投递动作异常 {}: {}", spec.platform(), title, e.getMessage());
            try {
                applyFormTaskService.enqueue(detailUrl, spec.platform(), spec.platform(), company, title);
            } catch (Exception ignored) {
            }
            return false;
        } finally {
            closeQuietly(detail);
        }
    }

    private String clickExternalApplyLink(Page detail) {
        try {
            Object r = detail.evaluate("""
                    () => {
                      const links = [...document.querySelectorAll('a[href]')];
                      for (const a of links) {
                        const t = (a.innerText || '').trim();
                        const h = a.href || '';
                        if (/(官网投递|官网申请|立即网申|Apply on|Apply now)/i.test(t) && /^https?:\\/\\//.test(h)) {
                          return h;
                        }
                      }
                      return null;
                    }
                    """);
            return r == null ? null : r.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean clickApplyButton(Page page) {
        try {
            Object r = page.evaluate("""
                    () => {
                      const nodes = [...document.querySelectorAll('button, a, [role="button"]')];
                      for (const b of nodes) {
                        const t = (b.innerText || '').trim();
                        if (b.offsetParent === null) continue;
                        if (/^(立即投递|一键投递|一键网申|投递简历|申请|立即申请|Apply|Apply Now|Easy Apply|Submit application)$/i.test(t)) {
                          b.click(); return t;
                        }
                      }
                      return null;
                    }
                    """);
            return r != null;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean keywordMatch(String text) {
        if (text == null) return false;
        List<String> inc = config.getIncludeKeywords();
        List<String> exc = config.getExcludeKeywords();
        if (exc != null && !exc.isEmpty()) {
            String lower = text.toLowerCase();
            for (String e : exc) {
                if (e != null && !e.isBlank() && lower.contains(e.toLowerCase())) return false;
            }
        }
        if (inc != null && !inc.isEmpty()) {
            String lower = text.toLowerCase();
            for (String i : inc) {
                if (i != null && !i.isBlank() && lower.contains(i.toLowerCase())) return true;
            }
            return false;
        }
        return true;
    }

    /** 等 Cloudflare / 站点安全验证自动通过（页面文案消失），返回是否已通过 */
    private boolean waitForSecurityCheck(Page page, int timeoutSeconds) {
        for (int i = 0; i < timeoutSeconds / 2; i++) {
            PlaywrightUtil.sleep(2);
            if (!isCaptchaPage(page)) {
                log.info("[{}] 安全验证已通过（等待约 {}s）", spec.platform(), (i + 1) * 2);
                return true;
            }
        }
        return false;
    }

    private boolean isCaptchaPage(Page page) {
        String body = safeBodyText(page);
        return body.contains("请进行验证") || body.contains("访问验证")
                || body.contains("正在執行安全驗證") || body.contains("正在进行安全验证")
                || body.contains("Just a moment") || body.contains("请稍候")
                || body.contains("Checking your browser") || body.contains("Ray ID");
    }

    private boolean isLoginRedirect(String url) {
        if (url == null) return false;
        String u = url.toLowerCase();
        return u.contains("/login") || u.contains("passport") || u.contains("login.seek.com");
    }

    private static final java.util.Set<String> NAV_WORDS = java.util.Set.of(
            "我要招人", "登录", "注册", "登录/注册", "首页", "更多", "查看公司其他职位", "公司信息",
            "招聘", "校园招聘", "社会招聘", "实习", "宣讲会", "收藏", "立即申请", "立即投递");

    private String extractCompany(Page detail, String fallback) {
        try {
            Object r = detail.evaluate("""
                    () => {
                      const sels = ['.company-name', '.job-company', '.company_name', '.company-title',
                                    '.employer-name', '[class*="companyName"]', 'a[href*="company_detail"]'];
                      for (const s of sels) {
                        const el = document.querySelector(s);
                        if (el && el.innerText && el.innerText.trim().length < 60) return el.innerText.trim();
                      }
                      return '';
                    }
                    """);
            String s = r == null ? "" : r.toString().trim();
            if (s.isEmpty() || NAV_WORDS.contains(s) || s.length() < 4) {
                return fallback;
            }
            // 详情页抽出来的文字要像公司名（含常见机构后缀），否则保留卡片里的公司名
            boolean looksLikeCompany = java.util.regex.Pattern
                    .compile("(公司|集团|银行|证券|基金|事务所|协会|中心|研究院|学院|大学|期货|信托|保险|投资|资本|科技|有限|股份|银行)")
                    .matcher(s).find();
            return looksLikeCompany ? s : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private void dismissOverlays(Page page) {
        safeEval(page, CLOSE_OVERLAYS_JS);
    }

    private void navigateSafe(Page page, String url) {
        try {
            page.navigate(url, new Page.NavigateOptions().setTimeout(45_000)
                    .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED));
        } catch (Exception e) {
            log.debug("[{}] 导航超时/异常 {}: {}", spec.platform(), url, e.getMessage());
        }
    }

    private Object safeEval(Page page, String js) {
        try {
            return page.evaluate(js);
        } catch (Exception e) {
            return null;
        }
    }

    private Object safeEval(Page page, String js, Object arg) {
        try {
            return page.evaluate(js, arg);
        } catch (Exception e) {
            return null;
        }
    }

    private String safeBodyText(Page page) {
        try {
            Object o = page.evaluate("() => (document.body && document.body.innerText || '').slice(0, 8000)");
            return o == null ? "" : o.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void closeQuietly(Page page) {
        if (page == null) return;
        try {
            page.close();
        } catch (Exception ignored) {
        }
    }

    private static String jsStr(String s) {
        return s.replace("\\", "\\\\").replace("'", "\\'");
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private void notifyInfo(String msg) {
        log.info("[{}] {}", spec.platform(), msg);
        if (callback != null) callback.onProgress(msg, null, null);
    }
}
