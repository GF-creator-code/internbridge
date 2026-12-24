package com.getjobs.worker.jobsdb;

import com.getjobs.applyform.ApplyFormTaskService;
import com.getjobs.application.entity.AiEntity;
import com.getjobs.application.entity.JobsdbJobDataEntity;
import com.getjobs.application.service.AiService;
import com.getjobs.application.service.ConfigService;
import com.getjobs.application.service.GlobalBlacklistService;
import com.getjobs.application.service.JobsdbService;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.KeywordFilter;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.SelectOption;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * JobsDB（香港）自动投递 - Playwright 版本
 * <p>
 * 流程：在 /internship-jobs 落地页输入关键词 → 跳到 /&lt;kw&gt;-jobs → 逐页（?page=N）解析 article 卡片 →
 * 逐个打开详情页点「Quick apply」→ 填写 SEEK 申请表单（简历 + cover letter）→ 提交。
 * <p>
 * 注意：投递需要登录 SEEK 账号；未登录会被重定向到 login.seek.com，此时中断任务。
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Jobsdb {

    @Setter
    private Page page;

    @Setter
    private JobsdbConfig config;

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<Job> resultList = new ArrayList<>();
    private volatile boolean loginRequired = false;

    /** 每个关键词最多翻页数（每页 30 条） */
    private static final int MAX_PAGE = 5;

    /** 每个关键词最多投递数 */
    private static final int MAX_DELIVER_PER_KEYWORD = 20;

    private static final String FALLBACK_COVER_LETTER =
            "Dear Hiring Team,\n\nI would like to apply for this internship. Thank you for reviewing my application. I would welcome the opportunity to discuss the role.";

    private final JobsdbService jobsdbService;
    private final GlobalBlacklistService globalBlacklistService;
    private final ConfigService configService;

    /** 全局黑名单快照：prepare 时加载，本任务周期内复用 */
    private volatile java.util.Set<String> blackCompanies = java.util.Set.of();
    private volatile java.util.Set<String> blackJobs = java.util.Set.of();
    private final AiService aiService;
    private final ApplyFormTaskService applyFormTaskService;

    private static class PageJob {
        String jobId;
        String jobTitle;
        String companyName;
        String location;
        String detailUrl;
        String cardText;
    }

    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    public void prepare() {
        log.info("JobsDB 准备工作开始...");
        blackCompanies = globalBlacklistService.getBlackCompanies();
        blackJobs = globalBlacklistService.getBlackJobs();
        log.info("全局黑名单已加载：公司 {} 项 / 职位 {} 项", blackCompanies.size(), blackJobs.size());
        resultList.clear();
        loginRequired = false;
        log.info("JobsDB 准备工作完成");
    }

    public int execute() {
        log.info("JobsDB 投递任务开始...");
        long startTime = System.currentTimeMillis();

        try {
            List<String> keywords = config.getKeywords();
            if (keywords == null || keywords.isEmpty()) {
                sendProgress("JobsDB 关键词为空，任务结束", null, null);
                return 0;
            }

            for (String keyword : keywords) {
                if (shouldStop() || loginRequired) {
                    sendProgress("用户取消投递或需要登录", null, null);
                    break;
                }
                if (aiService.isAiQuotaExhausted()) {
                    log.error("AI 余额不足，匹配识别已熔断，JobsDB 任务中止");
                    sendProgress("AI 余额不足，匹配识别已熔断，任务中止（充值后请重新开始）", null, null);
                    break;
                }
                deliverByKeyword(keyword);
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format("JobsDB 投递完成，共投递 %d 个岗位，用时 %s",
                    resultList.size(), formatDuration(duration));
            log.info(message);
            sendProgress(message, null, null);
        } catch (Exception e) {
            log.error("JobsDB 投递过程出现异常", e);
            sendProgress("投递出现异常: " + e.getMessage(), null, null);
        }

        return resultList.size();
    }

    private void deliverByKeyword(String keyword) {
        if (loginRequired) {
            return;
        }

        try {
            log.info("开始搜索关键词: {}", keyword);
            sendProgress("正在搜索关键词: " + keyword, null, null);

            if (!searchKeyword(keyword)) {
                return;
            }

            int delivered = 0;
            String baseUrl = stripPageParam(page.url());

            for (int pageNum = 1; pageNum <= MAX_PAGE; pageNum++) {
                if (shouldStop() || loginRequired) {
                    sendProgress("用户取消投递或需要登录", null, null);
                    return;
                }

                if (pageNum > 1) {
                    navigate(page, baseUrl + "?page=" + pageNum);
                    PlaywrightUtil.sleep(2);
                }

                List<PageJob> jobs = collectCurrentPage();
                log.info("关键词【{}】第 {} 页采集到 {} 个岗位", keyword, pageNum, jobs.size());
                if (jobs.isEmpty()) {
                    break;
                }

                for (PageJob pj : jobs) {
                    if (shouldStop() || loginRequired) {
                        sendProgress("用户取消投递或需要登录", null, null);
                        return;
                    }
                    if (aiService.isAiQuotaExhausted()) {
                        sendProgress("AI 余额不足，匹配识别已熔断，任务中止（充值后请重新开始）", null, null);
                        return;
                    }
                    if (delivered >= MAX_DELIVER_PER_KEYWORD) {
                        log.info("关键词【{}】达到单关键词投递上限 {}", keyword, MAX_DELIVER_PER_KEYWORD);
                        break;
                    }

                    if (config.isCollectOnly()) {
                        continue;
                    }

                    try {
                        // 通用关键词过滤：英文站的排除词种子与简体站一致（公司名多为中文/英文混合）
                        // 全局黑名单（设置中心 → 全局规则）：公司/职位命中即跳过
                        if (pj.companyName != null && blackCompanies.stream().anyMatch(pj.companyName::contains)) {
                            log.info("命中全局公司黑名单，跳过：{} | {}", pj.companyName, pj.jobTitle);
                            continue;
                        }
                        if (pj.jobTitle != null && blackJobs.stream().anyMatch(pj.jobTitle::contains)) {
                            log.info("命中全局职位黑名单，跳过：{} | {}", pj.companyName, pj.jobTitle);
                            continue;
                        }
                        String excludeHit = KeywordFilter.hitExcludeWord(pj.jobTitle, pj.companyName, config.getExcludeKeywords());
                        if (excludeHit != null) {
                            log.info("命中排除关键词[{}]，跳过：{} | {}", excludeHit, pj.companyName, pj.jobTitle);
                            continue;
                        }
                        if (!KeywordFilter.matchesInclude(pj.jobTitle, config.getIncludeKeywords())) {
                            log.info("标题未命中必含关键词，跳过：{} | {}", pj.companyName, pj.jobTitle);
                            continue;
                        }
                        if (deliverOne(pj, keyword)) {
                            resultList.add(buildJob(pj));
                            delivered++;
                        }
                    } catch (Exception ex) {
                        log.warn("投递失败，继续下一个岗位: {}", ex.getMessage());
                    }

                    PlaywrightUtil.sleep(Math.max(1, config.getWaitTime()));
                }

                if (delivered >= MAX_DELIVER_PER_KEYWORD) {
                    break;
                }
            }

            log.info("关键词【{}】投递完成，本次 {} 个", keyword, delivered);
        } catch (Exception e) {
            log.error("处理关键词【{}】时出现异常", keyword, e);
        }
    }

    /**
     * 在落地页输入关键词并提交，等待跳转到结果页。
     */
    private boolean searchKeyword(String keyword) {
        log.info("JobsDB 打开搜索落地页...");
        navigate(page, Locators.SEARCH_LANDING_URL);
        PlaywrightUtil.sleep(2);
        log.info("JobsDB 落地页已打开: {}", page.url());

        // Cloudflare 挑战可能在搜索页再出现一次，轮询等输入框渲染出来
        Locator input = null;
        for (int i = 0; i < 15; i++) {
            input = page.locator(Locators.KEYWORDS_INPUT).first();
            if (input.count() > 0) {
                break;
            }
            PlaywrightUtil.sleep(2);
        }
        if (input == null || input.count() == 0) {
            log.warn("未找到 JobsDB 关键词输入框（可能仍在安全验证）");
            return false;
        }
        input.click(new Locator.ClickOptions().setTimeout(10_000));
        log.info("JobsDB 关键词框已聚焦");
        jsFill(input, keyword);
        PlaywrightUtil.sleep(1);
        log.info("JobsDB 关键词已填入: {}", keyword);

        Locator submit = page.locator(Locators.SUBMIT_SEARCH).first();
        if (submit.count() == 0) {
            log.warn("未找到 JobsDB 搜索提交按钮");
            return false;
        }
        try {
            jsClick(submit);
            log.info("JobsDB 搜索按钮已点击");
        } catch (Exception e) {
            log.warn("点击搜索按钮失败，改回车: {}", e.getMessage());
            input.press("Enter");
        }
        PlaywrightUtil.sleep(4);
        log.info("JobsDB 搜索后 URL: {}", page.url());

        try {
            page.waitForSelector(Locators.CARD,
                    new Page.WaitForSelectorOptions().setTimeout(15_000));
        } catch (Exception e) {
            log.warn("等待 JobsDB 岗位列表超时: {}", keyword);
            return false;
        }

        String url = page.url();
        if (url.contains("/oauth/login") || url.contains("login.seek.com")) {
            log.warn("JobsDB 登录态失效，中断任务");
            loginRequired = true;
            return false;
        }
        log.info("JobsDB 搜索跳转到: {}", url);
        return true;
    }

    private List<PageJob> collectCurrentPage() {
        List<PageJob> jobs = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        Locator cards = page.locator(Locators.CARD);
        int count = cards.count();
        for (int i = 0; i < count; i++) {
            try {
                Locator card = cards.nth(i);
                String cardText = safeInnerText(card);
                if (cardText == null || cardText.isBlank()) {
                    continue;
                }

                Locator jobLinks = card.locator(Locators.CARD_JOB_LINK);
                String href = null;
                String title = null;
                int n = jobLinks.count();
                for (int j = 0; j < n; j++) {
                    String h = jobLinks.nth(j).getAttribute("href");
                    String t = safeInnerText(jobLinks.nth(j));
                    if (h != null && h.contains("/job/") && t != null && !t.isBlank()) {
                        href = h;
                        title = t.trim();
                        break;
                    }
                }
                if (href == null || title == null) {
                    continue;
                }

                String jobId = extractJobId(href);
                if (jobId.isEmpty() || !seen.add(jobId)) {
                    continue;
                }

                PageJob pj = new PageJob();
                pj.jobId = jobId;
                pj.jobTitle = title;
                pj.companyName = safeInnerText(card.locator(Locators.CARD_COMPANY_LINK).first());
                pj.location = extractLocation(card);
                pj.detailUrl = href.startsWith("http") ? href : Locators.HOME_URL + href;
                pj.cardText = cardText;
                jobs.add(pj);

                persistIfAbsent(pj);
            } catch (Exception e) {
                log.debug("解析 JobsDB 卡片失败: {}", e.getMessage());
            }
        }
        return jobs;
    }

    private String extractLocation(Locator card) {
        try {
            Locator links = card.locator("a[href*='-jobs/in-']");
            if (links.count() > 0) {
                return safeInnerText(links.first()).trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private void persistIfAbsent(PageJob pj) {
        try {
            if (jobsdbService.existsByJobId(pj.jobId)) {
                return;
            }
            JobsdbJobDataEntity entity = new JobsdbJobDataEntity();
            entity.setJobId(pj.jobId);
            entity.setJobTitle(pj.jobTitle);
            entity.setJobLink(pj.detailUrl);
            entity.setSalary("");
            entity.setLocation(pj.location);
            entity.setCompanyName(pj.companyName);
            entity.setDeliveryStatus("未投递");
            jobsdbService.insertJob(entity);
        } catch (Exception e) {
            log.warn("保存 JobsDB 岗位失败: {}", e.getMessage());
        }
    }

    private boolean deliverOne(PageJob pj, String keyword) {
        if (pj.detailUrl == null || pj.detailUrl.isEmpty()) {
            return false;
        }
        try {
            if (jobsdbService.isDeliveredByJobId(pj.jobId)) {
                return false;
            }
        } catch (Exception ignored) {
        }

        Page detail = page.context().newPage();
        try {
            navigate(detail, pj.detailUrl);
            PlaywrightUtil.sleep(2);

            Locator apply = detail.locator(Locators.APPLY_LINK).first();
            if (apply.count() == 0) {
                log.info("岗位【{}】没有 Quick apply 入口，跳过", pj.jobTitle);
                return false;
            }
            // 外部投递通道（href 形如 /job/<id>/apply/external）会跳到雇主自己的 ATS（如 mokahr），
            // 每家结构不同，站内表单流程处理不了 —— 捕获外链交给 applyform 引擎异步处理，
            // 不阻塞 JobsDB 列表循环，也不计入 JobsDB 已投递（等 applyform 成功再回写）。
            String applyHref = null;
            try {
                applyHref = apply.getAttribute("href");
            } catch (Exception ignored) {
            }
            if (applyHref != null && applyHref.contains("/apply/external")) {
                enqueueExternal(detail, applyHref, pj.companyName, pj.jobTitle);
                return false;
            }

            String jd = safeInnerText(detail.locator("body").first());
            if (jd.length() > 1800) {
                jd = jd.substring(0, 1800);
            }

            // 简历匹配识别 + 英文 cover letter：AI 依据简历内容判定是否匹配，不匹配直接跳过
            String coverLetter;
            if (config.isEnableAi()) {
                AiService.MatchDecision decision = aiService.judgeAndDraft(
                        "jobsdb", keyword, pj.companyName, pj.jobTitle, jd, FALLBACK_COVER_LETTER);
                coverLetter = decision.matched() ? decision.text() : null;
            } else {
                coverLetter = FALLBACK_COVER_LETTER;
            }
            if (coverLetter == null) {
                log.info("AI 判定不适合投递，跳过：{} | {}", pj.companyName, pj.jobTitle);
                return false;
            }

            jsClick(apply);
            PlaywrightUtil.sleep(3);
            String url = detail.url();
            if (url.contains("login.seek.com") || url.contains("/oauth/login")) {
                log.warn("JobsDB 投递需要登录，中断本次任务");
                loginRequired = true;
                return false;
            }
            if (url.contains("/apply/external")) {
                enqueueExternal(detail, url, pj.companyName, pj.jobTitle);
                return false;
            }

            boolean submitted = fillAndSubmitApplication(detail, coverLetter, pj);
            if (submitted) {
                try {
                    jobsdbService.markDeliveredByJobId(pj.jobId);
                } catch (Exception ignored) {
                }
                log.info("已投递：{} | {} | {}", pj.companyName, pj.jobTitle, pj.detailUrl);
            } else {
                log.info("岗位【{}】申请未确认提交成功", pj.jobTitle);
            }
            return submitted;
        } catch (Exception e) {
            log.warn("JobsDB 打开详情或投递失败: {}", e.getMessage());
            return false;
        } finally {
            try {
                detail.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 外部 ATS 投递链接入队，交给 applyform 引擎异步处理。
     * <p>
     * /apply/external 是 JobsDB 的中转链接，浏览器打开后会 302 到雇主自己的 ATS
     * （mokahr / workday / 国金证券校招门户等）。这里不立即打开、不阻塞列表循环，
     * 由 applyform 专用浏览器按 apply_url 去重后串行填充。
     */
    private void enqueueExternal(Page page, String href, String company, String jobTitle) {
        try {
            String absolute = href;
            if (href != null && href.startsWith("/")) {
                absolute = java.net.URI.create(page.url()).resolve(href).toString();
            }
            if (absolute == null || !absolute.startsWith("http")) {
                return;
            }
            applyFormTaskService.enqueue(absolute, "jobsdb", "jobsdb", company, jobTitle);
            log.info("该岗位走外部投递通道（外部 ATS），已入队自动填充：{} | {} | {}",
                    company, jobTitle, absolute);
        } catch (Exception e) {
            log.warn("外部 ATS 链接入队失败: {} | {}", jobTitle, e.getMessage());
        }
    }

    /**
     * SEEK 申请表单：Choose documents → Update profile → Review and submit。
     */
    private boolean fillAndSubmitApplication(Page detail, String coverLetter, PageJob pj) {
        try {
            // 等表单渲染（SEEK 的申请页是重客户端，加载慢）
            for (int i = 0; i < 25; i++) {
                if (containsText(detail, "Choose documents") || containsText(detail, "Personal details")) {
                    break;
                }
                PlaywrightUtil.sleep(1);
            }
            log.info("JobsDB 申请表单已加载: {}", detail.url());
            if (detail.url().contains("/apply/external")) {
                enqueueExternal(detail, detail.url(), pj.companyName, pj.jobTitle);
                return false;
            }

            // 账号首次投递时 Personal details 是空的（First/Last name、Home location、Phone），
            // 不补全的话点 Continue 页面只会报 "Please complete your personal details."、URL 不变。
            fillPersonalDetailsIfBlank(detail);

            // SEEK uses the applicant's own profile. Missing personal details must be completed on the original site.

            // 简历：如果表单已默认选中一份简历，直接跳过上传；否则上传 PDF
            try {
                Locator checkedResume = detail.locator("input[type='radio'][name^='document-select']:checked").first();
                if (checkedResume.count() > 0) {
                    log.info("申请表单已默认选中简历，跳过上传");
                } else {
                    String resumePath = config.getResumePath();
                    if (resumePath != null && !resumePath.isBlank()) {
                        Path p = Paths.get(resumePath);
                        if (Files.exists(p)) {
                            Locator fileInput = detail.locator(Locators.APPLY_FILE_INPUT).first();
                            if (fileInput.count() > 0) {
                                fileInput.setInputFiles(p);
                            } else {
                                Locator upload = detail.locator("button:has-text('Upload'), label:has-text('Upload')").first();
                                if (upload.count() > 0) {
                                    com.microsoft.playwright.FileChooser chooser =
                                            detail.waitForFileChooser(() -> upload.click());
                                    chooser.setFiles(p);
                                } else {
                                    log.warn("未找到简历上传入口");
                                }
                            }
                            log.info("已上传简历: {}", p.getFileName());
                            PlaywrightUtil.sleep(2);
                        } else {
                            log.warn("简历文件不存在: {}", resumePath);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("上传简历失败: {}", e.getMessage());
            }

            // Cover letter：必须选中「Write a cover letter」这个 radio（value=change），
            // 只点文字不会切换选项，导致 Continue 校验不过。
            try {
                Locator changeRadio = detail.locator("input[type='radio'][value='change']").first();
                if (changeRadio.count() > 0 && !changeRadio.isChecked()) {
                    try {
                        changeRadio.check(new Locator.CheckOptions().setForce(true));
                    } catch (Exception e) {
                        jsClick(changeRadio);
                    }
                    PlaywrightUtil.sleep(1);
                }
                log.info("Cover letter 选项已选中: {}", changeRadio.count() > 0 && changeRadio.isChecked());
                Locator textarea = detail.locator("textarea:visible").first();
                if (textarea.count() > 0) {
                    // 必须用真实输入，合成 input 事件不会更新 SEEK 的受控组件
                    try {
                        textarea.click();
                        textarea.fill(coverLetter);
                    } catch (Exception e) {
                        try {
                            textarea.click();
                            textarea.type(coverLetter);
                        } catch (Exception ignored) {
                        }
                    }
                    PlaywrightUtil.sleep(1);
                    log.info("Cover letter 已填写，输入框长度: {}", textarea.inputValue().length());
                } else {
                    log.warn("未找到 Cover letter 输入框");
                }
            } catch (Exception e) {
                log.warn("填写 cover letter 失败: {}", e.getMessage());
            }

            // 逐步 Continue：SEEK 的申请流程按步骤推进（Choose documents → [Answer employer questions]
            // → Update Jobsdb Profile → Review and submit），步数因岗位而异，不能写死次数。
            // 循环点 Continue，直到页面出现提交按钮（最多 6 步）。
            boolean roleLogged = false;
            boolean profileLogged = false;
            boolean reviewLogged = false;
            for (int step = 0; step < 6; step++) {
                if (detail.url().contains("/apply/review")) {
                    if (!reviewLogged) {
                        reviewLogged = true;
                        logReviewStep(detail);
                    }
                    // review 页的 Profile visibility level 不选，Submit 会被
                    // "You must select profile visibility setting to continue" 拦下
                    handleReviewVisibility(detail);
                }
                if (findSubmitButtonText(detail) != null) {
                    break;
                }
                if (!clickTextButton(detail, Locators.APPLY_CONTINUE_TEXT)) {
                    log.warn("JobsDB 未找到 Continue 按钮（第 {} 步）", step + 1);
                    break;
                }
                PlaywrightUtil.sleep(3);
                log.info("JobsDB 第 {} 步 Continue 后页面: {}", step + 1, detail.url());
                if (detail.url().contains("role-requirements")) {
                    if (!roleLogged) {
                        roleLogged = true;
                        logRoleRequirements(detail);
                    }
                    // 必答的雇主筛选问题：单选组 / 下拉框未作答的，按规则自动选一个
                    answerRoleRequirements(detail);
                }
                if (detail.url().contains("/apply/profile")) {
                    if (!profileLogged) {
                        profileLogged = true;
                        logProfileStep(detail);
                    }
                    // 学生没有正式工作经历：打开「I am new to the workforce」跳过空白的 Career history 表单
                    markNewToWorkforce(detail);
                    // 简历解析出的 profile 建议项全部 Don't include，快速通过该步骤
                    dismissProfileSuggestions(detail);
                }
                String err = visibleValidationErrors(detail);
                if (!err.isBlank()) {
                    log.warn("JobsDB 申请资料尚未完整（{}），请在原站核对后完成申请", err);
                    return false;
                }
            }

            // 最后一步提交
            boolean clicked = false;
            for (String t : Locators.APPLY_SUBMIT_TEXTS.split(",")) {
                if (clickTextButton(detail, t.trim())) {
                    clicked = true;
                    log.info("JobsDB 已点击提交按钮【{}】", t.trim());
                    break;
                }
            }
            if (!clicked) {
                log.warn("JobsDB 未找到提交按钮，页面: {}", detail.url());
                logVisibleButtons(detail);
                saveDebugScreenshot(detail, "stuck");
                return false;
            }
            // Record a delivery only after SEEK confirms receipt. A click can also return validation errors.
            Locator confirmation = detail.getByText(Pattern.compile(
                    "application submitted|applied for this job|successfully applied|thank you for applying",
                    Pattern.CASE_INSENSITIVE)).first();
            try {
                confirmation.waitFor(new Locator.WaitForOptions().setTimeout(10000));
                return true;
            } catch (com.microsoft.playwright.TimeoutError timeout) {
                // SEEK 新版提交成功后直接跳到 /apply/success 页面（页面未必有可匹配的确认文案）
                String current = detail.url();
                if (current != null && current.contains("/apply/success")) {
                    log.info("JobsDB 已跳转申请成功页: {}", current);
                    return true;
                }
                log.warn("JobsDB 点击提交后未出现确认文案，页面: {}", current);
                logVisibleButtons(detail);
                saveDebugScreenshot(detail, "no-confirm");
                return false;
            }
        } catch (Exception e) {
            log.warn("JobsDB 申请表单处理异常: {}", e.getMessage());
            return false;
        }
    }

    private String visibleValidationErrors(Page p) {
        try {
            Object r = p.evaluate("() => {\n"
                    + "  const bad = [...document.querySelectorAll('*')]\n"
                    + "    .filter(e => e.children.length === 0 && e.offsetParent && e.textContent\n"
                    + "      && /Please select|Please complete|Please make a selection|Please answer|Please address|Before you can continue|required|You must|Enter a|must be|is required/i.test(e.textContent))\n"
                    + "    .map(e => e.textContent.trim());\n"
                    + "  return [...new Set(bad)].slice(0, 5).join(' | ');\n"
                    + "}");
            return r == null ? "" : r.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * SEEK 申请页的 Personal details 区块：账号首次投递时 First name / Last name /
     * Home location / Phone number 全是空的，不补全的话 Continue 只会在原地报
     * "Please complete your personal details."（页面 URL 不变）。
     * 取值优先读 config 表的 SEEK_* 键，缺省用内置默认值。
     */
    private void fillPersonalDetailsIfBlank(Page detail) {
        boolean changed = false;
        try {
            Locator first = detail.getByLabel("First name").first();
            if (first.count() > 0 && isBlank(first.inputValue())) {
                first.fill(configValue("SEEK_FIRST_NAME", "Jiajie"));
                changed = true;
                log.info("JobsDB 已填 First name");
            }
        } catch (Exception e) {
            log.debug("JobsDB 填 First name 失败: {}", e.getMessage());
        }
        try {
            Locator last = detail.getByLabel("Last name").first();
            if (last.count() > 0 && isBlank(last.inputValue())) {
                last.fill(configValue("SEEK_LAST_NAME", "Liang"));
                changed = true;
                log.info("JobsDB 已填 Last name");
            }
        } catch (Exception e) {
            log.debug("JobsDB 填 Last name 失败: {}", e.getMessage());
        }

        // Home location 是带下拉建议的 combobox：输入后要选一条建议才算填好
        try {
            Locator home = detail.getByLabel("Home location").first();
            if (home.count() > 0 && isBlank(home.inputValue())) {
                home.click();
                home.fill(configValue("SEEK_HOME_LOCATION", "Hong Kong"));
                PlaywrightUtil.sleep(2);
                boolean picked = false;
                try {
                    Locator opts = detail.getByRole(AriaRole.OPTION);
                    for (int i = 0; i < opts.count(); i++) {
                        String ot = safeInnerText(opts.nth(i));
                        if (ot != null && !ot.isBlank()) {
                            opts.nth(i).click();
                            picked = true;
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
                if (!picked) {
                    home.press("ArrowDown");
                    home.press("Enter");
                }
                PlaywrightUtil.sleep(1);
                changed = true;
                log.info("JobsDB 已填 Home location: {}", home.inputValue());
            }
        } catch (Exception e) {
            log.debug("JobsDB 填 Home location 失败: {}", e.getMessage());
        }

        // 手机号：区号选择器默认 Hong Kong SAR (+852)，切到 China (+86) 再填号码
        try {
            Locator phoneInput = detail.locator("input[placeholder*='Enter phone number'], input[type='tel']").first();
            if (phoneInput.count() > 0 && isBlank(phoneInput.inputValue())) {
                try {
                    Locator combos = detail.locator("[role='combobox']");
                    for (int i = 0; i < combos.count(); i++) {
                        String t = safeInnerText(combos.nth(i));
                        if (t != null && (t.contains("+852") || t.contains("Hong Kong SAR"))) {
                            combos.nth(i).click();
                            PlaywrightUtil.sleep(1);
                            Locator opts = detail.getByRole(AriaRole.OPTION);
                            for (int j = 0; j < opts.count(); j++) {
                                String ot = safeInnerText(opts.nth(j));
                                if (ot != null && ot.contains("China") && ot.contains("86")) {
                                    opts.nth(j).click();
                                    break;
                                }
                            }
                            break;
                        }
                    }
                } catch (Exception e) {
                    log.debug("JobsDB 切换手机区号失败: {}", e.getMessage());
                }
                PlaywrightUtil.sleep(1);
                phoneInput.click();
                phoneInput.fill(configValue("SEEK_PHONE", ""));
                changed = true;
                log.info("JobsDB 已填 Phone number");
            }
        } catch (Exception e) {
            log.debug("JobsDB 填 Phone number 失败: {}", e.getMessage());
        }

        if (changed) {
            try {
                clickTextButton(detail, "Save");
                PlaywrightUtil.sleep(2);
            } catch (Exception e) {
                log.debug("JobsDB 保存 personal details 失败: {}", e.getMessage());
            }
        }
    }

    private String configValue(String key, String def) {
        try {
            String v = configService.getConfigValue(key);
            return (v == null || v.isBlank()) ? def : v.trim();
        } catch (Exception e) {
            return def;
        }
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** 申请表单卡住时打印当前可见按钮文案，便于定位 SEEK 的按钮命名变化 */
    private void logVisibleButtons(Page p) {
        try {
            Object r = p.evaluate("() => [...document.querySelectorAll('button, a[role=button]')]"
                    + ".filter(b => b.offsetParent)"
                    + ".map(b => (b.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 40))"
                    + ".filter(t => t).slice(0, 20)");
            log.warn("JobsDB 当前可见按钮: {}", r);
        } catch (Exception ignored) {
        }
    }

    /** 申请流程卡在 role-requirements（Answer employer questions）时把页面问题和表单元素打出来 */
    private void logRoleRequirements(Page p) {
        try {
            String text = p.locator("body").innerText();
            log.info("JobsDB role-requirements 页面文本: {}",
                    text.length() > 1200 ? text.substring(0, 1200) : text);
        } catch (Exception ignored) {
        }
        try {
            Object els = p.evaluate("() => [...document.querySelectorAll('input, select, textarea')].slice(0, 30).map(e => ({"
                    + " tag: e.tagName, type: e.type || '', name: e.name || '', id: e.id || '', "
                    + " label: (e.labels && e.labels[0] ? (e.labels[0].innerText || '').slice(0, 80) : '') }))");
            log.info("JobsDB role-requirements 表单元素: {}", els);
        } catch (Exception ignored) {
        }
        try {
            Object sels = p.evaluate("() => JSON.stringify([...document.querySelectorAll('select')].map(s => ({"
                    + " name: s.name, label: (s.labels && s.labels[0] ? (s.labels[0].innerText || '').trim().slice(0, 80) : ''), "
                    + " options: [...s.options].map(o => (o.text || '').trim().slice(0, 60)) })))");
            log.info("JobsDB role-requirements 下拉选项: {}", sels);
        } catch (Exception ignored) {
        }
    }

    /**
     * 处理 SEEK 的「Answer employer questions」步骤：必答的单选题组和下拉框还没作答时，
     * 按选项文案规则自动选一个合理答案（默认：HK 永久居民 / 期望月薪 15000 档 / 无经验 / 本科）。
     * 关键词可用 config 表 SEEK_* 键覆盖。
     */
    private void answerRoleRequirements(Page p) {
        answerRadioGroups(p);
        answerSelects(p);
        answerCheckboxGroups(p);
    }

    /**
     * 必答的多选组（如「Which languages are you fluent in?」）：复选框按 name 分组，
     * 一组里一个都没勾就按语言规则勾选（Mandarin / English / Cantonese / Chinese），兜底勾第一个。
     * 只处理表单内的问题项，跳过「new to the workforce」这类开关与页脚订阅/同意项。
     */
    private void answerCheckboxGroups(Page p) {
        try {
            Object raw = p.evaluate("() => JSON.stringify((() => {\n"
                    + "  const map = {};\n"
                    + "  const skip = /new to the workforce|newsletter|job alert|keep me|agree|consent|terms|privacy|contact me|marketing/i;\n"
                    + "  document.querySelectorAll('input[type=checkbox]').forEach(c => {\n"
                    + "    const label = c.labels && c.labels[0] ? (c.labels[0].innerText || '').trim() : '';\n"
                    + "    if (skip.test(label)) return;\n"
                    + "    if (c.closest('footer, header, nav')) return;\n"
                    + "    (map[c.name || c.id] = map[c.name || c.id] || []).push({ id: c.id, checked: !!c.checked, label });\n"
                    + "  });\n"
                    + "  return map;\n"
                    + "})())");
            if (raw == null) return;
            JSONObject groups = new JSONObject(String.valueOf(raw));
            for (String name : groups.keySet()) {
                JSONArray arr = groups.getJSONArray(name);
                if (arr.length() < 2) continue;   // 单个复选框多半是开关，不当问题组处理
                boolean checked = false;
                for (int i = 0; i < arr.length(); i++) {
                    if (arr.getJSONObject(i).optBoolean("checked")) {
                        checked = true;
                        break;
                    }
                }
                if (checked) continue;
                boolean any = false;
                for (String want : new String[]{"mandarin", "english", "cantonese", "chinese"}) {
                    for (int i = 0; i < arr.length(); i++) {
                        String label = arr.getJSONObject(i).optString("label").toLowerCase();
                        if (label.contains(want)) {
                            String id = arr.getJSONObject(i).optString("id");
                            try {
                                p.locator("#" + id).check(new Locator.CheckOptions().setForce(true));
                            } catch (Exception e) {
                                jsClick(p.locator("#" + id));
                            }
                            log.info("JobsDB 已勾选多选题 [{}] -> {}", name, arr.getJSONObject(i).optString("label"));
                            any = true;
                            break;
                        }
                    }
                }
                if (!any && arr.length() > 0) {
                    String id = arr.getJSONObject(0).optString("id");
                    try {
                        p.locator("#" + id).check(new Locator.CheckOptions().setForce(true));
                    } catch (Exception e) {
                        jsClick(p.locator("#" + id));
                    }
                    log.info("JobsDB 已兜底勾选多选题 [{}] -> {}", name, arr.getJSONObject(0).optString("label"));
                }
            }
        } catch (Exception e) {
            log.debug("JobsDB 回答多选题失败: {}", e.getMessage());
        }
    }

    private void answerRadioGroups(Page p) {
        try {
            Object raw = p.evaluate("() => JSON.stringify((() => {\n"
                    + "  const map = {};\n"
                    + "  document.querySelectorAll('input[type=radio]').forEach(r => {\n"
                    + "    (map[r.name] = map[r.name] || []).push({\n"
                    + "      id: r.id, checked: !!r.checked,\n"
                    + "      label: r.labels && r.labels[0] ? (r.labels[0].innerText || '').trim() : ''\n"
                    + "    });\n"
                    + "  });\n"
                    + "  return map;\n"
                    + "})())");
            if (raw == null) return;
            JSONObject groups = new JSONObject(String.valueOf(raw));
            for (String name : groups.keySet()) {
                JSONArray arr = groups.getJSONArray(name);
                boolean checked = false;
                for (int i = 0; i < arr.length(); i++) {
                    if (arr.getJSONObject(i).optBoolean("checked")) {
                        checked = true;
                        break;
                    }
                }
                if (checked) continue;
                String rtw = configValue("SEEK_RIGHT_TO_WORK_OPTION", "permanent resident").toLowerCase();
                String edu = configValue("SEEK_EDUCATION_OPTION", "bachelor").toLowerCase();
                int pick = -1;
                for (int i = 0; i < arr.length(); i++) {
                    String label = arr.getJSONObject(i).optString("label").toLowerCase();
                    if (label.contains(rtw) || label.contains(edu)
                            || label.contains("none") || label.contains("no experience")
                            || label.contains("less than 1")) {
                        pick = i;
                        break;
                    }
                }
                if (pick < 0) pick = 0;   // 兜底：选第一个选项
                String id = arr.getJSONObject(pick).optString("id");
                try {
                    p.locator("#" + id).check(new Locator.CheckOptions().setForce(true));
                } catch (Exception e) {
                    jsClick(p.locator("#" + id));
                }
                log.info("JobsDB 已作答单选题 [{}] -> {}", name, arr.getJSONObject(pick).optString("label"));
            }
        } catch (Exception e) {
            log.debug("JobsDB 回答单选题失败: {}", e.getMessage());
        }
    }

    private void answerSelects(Page p) {
        try {
            Object raw = p.evaluate("() => JSON.stringify([...document.querySelectorAll('select')].map(s => ({\n"
                    + "  name: s.name, index: s.selectedIndex,\n"
                    + "  label: s.labels && s.labels[0] ? (s.labels[0].innerText || '').trim() : '',\n"
                    + "  options: [...s.options].map(o => (o.text || '').trim())\n"
                    + "})))");
            if (raw == null) return;
            JSONArray selects = new JSONArray(String.valueOf(raw));
            double salaryTarget = 15000;
            try {
                salaryTarget = Double.parseDouble(configValue("SEEK_EXPECTED_SALARY", "15000").replaceAll("[^0-9.]", ""));
            } catch (Exception ignored) {
            }
            for (int i = 0; i < selects.length(); i++) {
                JSONObject sel = selects.getJSONObject(i);
                if (sel.optInt("index", 0) > 0) continue;   // 已作答
                JSONArray opts = sel.getJSONArray("options");
                String q = sel.optString("label").toLowerCase();
                int pick = -1;
                if (q.contains("salary")) {
                    double best = Double.MAX_VALUE;
                    for (int j = 0; j < opts.length(); j++) {
                        double v = parseSalaryOption(opts.optString(j));
                        if (v <= 0) continue;
                        if (Math.abs(v - salaryTarget) < best) {
                            best = Math.abs(v - salaryTarget);
                            pick = j;
                        }
                    }
                } else if (q.contains("experience") || q.contains("years")) {
                    for (int j = 0; j < opts.length(); j++) {
                        String t = opts.optString(j).toLowerCase();
                        if (t.contains("none") || t.contains("no experience") || t.contains("less than 1")
                                || t.startsWith("0")) {
                            pick = j;
                            break;
                        }
                    }
                } else if (q.contains("education")) {
                    String edu = configValue("SEEK_EDUCATION_OPTION", "bachelor").toLowerCase();
                    for (int j = 0; j < opts.length(); j++) {
                        if (opts.optString(j).toLowerCase().contains(edu)) {
                            pick = j;
                            break;
                        }
                    }
                    if (pick < 0) {   // 没有 bachelor 时再退而求其次找 degree
                        for (int j = 0; j < opts.length(); j++) {
                            if (opts.optString(j).toLowerCase().contains("degree")) {
                                pick = j;
                                break;
                            }
                        }
                    }
                }
                if (pick < 0) pick = opts.length() > 1 ? 1 : 0;   // 跳过 placeholder
                String name = sel.optString("name");
                try {
                    p.locator("select[name='" + name + "']")
                            .selectOption(new SelectOption().setIndex(pick));
                    log.info("JobsDB 已作答下拉题 [{}] -> {}", sel.optString("label"), opts.optString(pick));
                } catch (Exception e) {
                    log.debug("JobsDB 选择下拉项失败 [{}]: {}", name, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("JobsDB 回答下拉题失败: {}", e.getMessage());
        }
    }

    /** 解析下拉选项里的薪资金额：$15K -> 15000，$10,000 - $15,000 取第一个数 */
    private double parseSalaryOption(String text) {
        if (text == null || text.isBlank()) return -1;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(\\d[\\d,]*(?:\\.\\d+)?)\\s*([kK]?)")
                    .matcher(text);
            if (!m.find()) return -1;
            double v = Double.parseDouble(m.group(1).replace(",", ""));
            if (!m.group(2).isEmpty()) v *= 1000;
            return v;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 申请表单卡住时把当前视口截图存到 debug-shots/，便于事后查看页面长什么样 */
    private void saveDebugScreenshot(Page p, String tag) {
        try {
            Path dir = Paths.get(System.getProperty("user.dir"), "debug-shots");
            Files.createDirectories(dir);
            Path f = dir.resolve(tag + "-" + System.currentTimeMillis() + ".png");
            p.screenshot(new Page.ScreenshotOptions().setPath(f));
            log.warn("JobsDB 调试截图已保存: {}", f);
        } catch (Exception ignored) {
        }
    }

    /** /apply/profile（Update Jobsdb Profile）步骤卡住时打印页面文本，便于定位需要补什么 */
    private void logProfileStep(Page p) {
        try {
            String text = p.locator("body").innerText();
            log.info("JobsDB apply/profile 页面文本: {}",
                    text.length() > 1500 ? text.substring(0, 1500) : text);
        } catch (Exception ignored) {
        }
        saveDebugScreenshot(p, "profile");
    }

    /**
     * profile 步骤：把「I am new to the workforce」开关打开（切换成年生/无工作经历状态），
     * 这样页面不必填 Career history 的 Job title / 公司 / 起止时间，Continue 才能过。
     * （不打开时页面会报 "Career History - Please update your career history"）
     */
    private void markNewToWorkforce(Page p) {
        try {
            Object state = p.evaluate("() => {\n"
                    + "  const els = [...document.querySelectorAll('span, label, div')]\n"
                    + "    .filter(e => (e.textContent || '').includes('new to the workforce'))\n"
                    + "    .sort((a, b) => (a.textContent || '').length - (b.textContent || '').length);\n"
                    + "  if (!els.length) return 'no-label';\n"
                    + "  const el = els[0];\n"
                    + "  const lab = el.closest('label') || el.parentElement;\n"
                    + "  const cb = lab ? lab.querySelector('input[type=checkbox]') : null;\n"
                    + "  if (!cb) return 'no-input';\n"
                    + "  if (cb.checked) return 'checked';\n"
                    + "  cb.click();\n"
                    + "  return 'clicked';\n"
                    + "}");
            log.info("JobsDB I am new to the workforce 开关: {}", state);
            if ("clicked".equals(String.valueOf(state))) {
                PlaywrightUtil.sleep(2);
            }
        } catch (Exception e) {
            log.debug("JobsDB 打开 new-to-workforce 开关失败: {}", e.getMessage());
        }
    }

    /** review 页（Review and submit）出现时打印页面文本 + 可见性相关表单元素 */
    private void logReviewStep(Page p) {
        try {
            String text = p.locator("body").innerText();
            log.info("JobsDB apply/review 页面文本: {}",
                    text.length() > 1600 ? text.substring(0, 1600) : text);
        } catch (Exception ignored) {
        }
        try {
            Object els = p.evaluate("() => JSON.stringify({"
                    + " radios: [...document.querySelectorAll('input[type=radio]')].map(r => ({"
                    + "   id: r.id, name: r.name, checked: !!r.checked, "
                    + "   label: r.labels && r.labels[0] ? (r.labels[0].innerText || '').trim().slice(0, 120) : '' })),"
                    + " selects: [...document.querySelectorAll('select')].map(s => ({"
                    + "   name: s.name, index: s.selectedIndex, "
                    + "   label: s.labels && s.labels[0] ? (s.labels[0].innerText || '').trim().slice(0, 120) : '', "
                    + "   options: [...s.options].map(o => (o.text || '').trim().slice(0, 80)) })),"
                    + " switches: [...document.querySelectorAll('input[type=checkbox]')].map(c => ({"
                    + "   id: c.id, checked: !!c.checked, "
                    + "   label: c.labels && c.labels[0] ? (c.labels[0].innerText || '').trim().slice(0, 120) : '' }))"
                    + " })");
            log.info("JobsDB apply/review 控件: {}", els);
        } catch (Exception ignored) {
        }
        saveDebugScreenshot(p, "review");
    }

    /** 在 review 页选择 Profile visibility 设置（默认选含 employer/public 的选项） */
    private void handleReviewVisibility(Page p) {
        try {
            Object raw = p.evaluate("() => JSON.stringify((() => {\n"
                    + "  const out = {radios: [], selects: []};\n"
                    + "  document.querySelectorAll('input[type=radio]').forEach(r => out.radios.push({"
                    + "    id: r.id, checked: !!r.checked, label: r.labels && r.labels[0] ? (r.labels[0].innerText || '').trim() : ''}));\n"
                    + "  [...document.querySelectorAll('select')].forEach(s => out.selects.push({"
                    + "    name: s.name, index: s.selectedIndex, "
                    + "    label: s.labels && s.labels[0] ? (s.labels[0].innerText || '').trim() : '', "
                    + "    options: [...s.options].map(o => (o.text || '').trim())}));\n"
                    + "  return out;\n"
                    + "})())");
            if (raw == null) return;
            JSONObject obj = new JSONObject(String.valueOf(raw));
            JSONArray radios = obj.optJSONArray("radios");
            if (radios != null && radios.length() > 0) {
                boolean anyChecked = false;
                int pick = -1;
                for (int i = 0; i < radios.length(); i++) {
                    JSONObject r = radios.getJSONObject(i);
                    if (r.optBoolean("checked")) anyChecked = true;
                    String label = r.optString("label").toLowerCase();
                    if (pick < 0 && (label.contains("employer") || label.contains("public") || label.contains("visible"))) {
                        pick = i;
                    }
                }
                if (!anyChecked && pick >= 0) {
                    String id = radios.getJSONObject(pick).optString("id");
                    if (!id.isBlank()) {
                        jsClick(p.locator("#" + id));
                        log.info("JobsDB 已选择 profile visibility(单选项): {}", radios.getJSONObject(pick).optString("label"));
                        PlaywrightUtil.sleep(1);
                    }
                }
            }
            JSONArray selects = obj.optJSONArray("selects");
            if (selects != null) {
                for (int i = 0; i < selects.length(); i++) {
                    JSONObject sel = selects.getJSONObject(i);
                    String label = sel.optString("label").toLowerCase();
                    if (!label.contains("visibility") && !label.contains("visible")) continue;
                    if (sel.optInt("index", 0) > 0) continue;
                    JSONArray opts = sel.getJSONArray("options");
                    int pick = -1;
                    for (int j = 0; j < opts.length(); j++) {
                        String t = opts.optString(j).toLowerCase();
                        if (t.contains("employer") || t.contains("public") || t.contains("visible")) { pick = j; break; }
                    }
                    if (pick < 0 && opts.length() > 1) pick = 1;
                    if (pick >= 0) {
                        p.locator("select[name='" + sel.optString("name") + "']")
                                .selectOption(new SelectOption().setIndex(pick));
                        log.info("JobsDB 已选择 profile visibility(下拉): {}", opts.optString(pick));
                        PlaywrightUtil.sleep(1);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("JobsDB 选择 profile visibility 失败: {}", e.getMessage());
        }
    }

    /** profile 步骤里简历解析出的建议项（Add to Profile / Don't include）：全部选 Don't include 快速跳过 */
    private void dismissProfileSuggestions(Page p) {
        try {
            for (int k = 0; k < 10; k++) {
                Locator btn = p.locator("button:visible:has-text(\"Don't include\")").first();
                if (btn.count() == 0) {
                    btn = p.locator("button:visible:has-text(\"Don’t include\")").first();
                }
                if (btn.count() == 0) break;
                // 不能用 btn.click()：可行动性等待会被底部固定条/动画卡住（每次等 30s 超时），
                // 用 JS 直接触发 click 事件即可。
                jsClick(btn);
                log.info("JobsDB 已点击 Don't include（跳过一条简历解析建议）");
                PlaywrightUtil.sleep(1);
            }
        } catch (Exception e) {
            log.debug("JobsDB 处理 profile 建议失败: {}", e.getMessage());
        }
    }

    private boolean jsFill(Locator loc, String value) {
        try {
            if (loc == null || loc.count() == 0) {
                return false;
            }
            loc.first().evaluate("(el, v) => {\n"
                    + "  el.focus();\n"
                    + "  const s = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;\n"
                    + "  s.call(el, v);\n"
                    + "  el.dispatchEvent(new Event('input', { bubbles: true }));\n"
                    + "  el.dispatchEvent(new Event('change', { bubbles: true }));\n"
                    + "}", value);
            return true;
        } catch (Exception e) {
            log.debug("jsFill 失败: {}", e.getMessage());
            return false;
        }
    }

    private boolean jsClick(Locator loc) {
        try {
            if (loc == null || loc.count() == 0) {
                return false;
            }
            loc.first().evaluate("el => { el.scrollIntoView({ block: 'center' }); el.click(); }");
            return true;
        } catch (Exception e) {
            log.debug("jsClick 失败: {}", e.getMessage());
            return false;
        }
    }

    private void fillIfEmpty(Page p, String selector, String value) {
        try {
            Locator input = p.locator(selector).first();
            if (input.count() > 0) {
                String v = input.inputValue();
                if (v == null || v.isBlank()) {
                    jsFill(input, value);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private boolean clickTextButton(Page p, String text) {
        try {
            Locator buttons = p.locator("button:visible");
            int n = buttons.count();
            for (int i = 0; i < n; i++) {
                String t = safeInnerText(buttons.nth(i));
                if (t == null) {
                    continue;
                }
                // SEEK 的按钮文案里带零宽字符（Continue⁠），先清洗再比较
                String norm = t.replace("\u2060", "").replace("\u200B", "").trim();
                if (norm.equalsIgnoreCase(text)) {
                    jsClick(buttons.nth(i));
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("点击按钮【{}】失败: {}", text, e.getMessage());
        }
        return false;
    }

    /** 当前页面是否存在提交按钮；有则返回匹配到的文案候选 */
    private String findSubmitButtonText(Page p) {
        try {
            Locator buttons = p.locator("button:visible");
            int n = buttons.count();
            for (int i = 0; i < n; i++) {
                String t = safeInnerText(buttons.nth(i));
                if (t == null) {
                    continue;
                }
                String norm = t.replace("\u2060", "").replace("\u200B", "").trim();
                for (String cand : Locators.APPLY_SUBMIT_TEXTS.split(",")) {
                    if (norm.equalsIgnoreCase(cand.trim())) {
                        return cand.trim();
                    }
                }
            }
        } catch (Exception e) {
            log.debug("查找提交按钮失败: {}", e.getMessage());
        }
        return null;
    }

    private String extractJobId(String href) {
        int idx = href.indexOf("/job/");
        if (idx < 0) {
            return "";
        }
        String rest = href.substring(idx + "/job/".length());
        StringBuilder sb = new StringBuilder();
        for (char c : rest.toCharArray()) {
            if (Character.isDigit(c)) {
                sb.append(c);
            } else {
                break;
            }
        }
        return sb.toString();
    }

    private String stripPageParam(String url) {
        if (url == null) {
            return Locators.SEARCH_LANDING_URL;
        }
        int q = url.indexOf('?');
        return q >= 0 ? url.substring(0, q) : url;
    }

    private void navigate(Page p, String url) {
        try {
            p.navigate(url, new Page.NavigateOptions()
                    .setTimeout(45_000)
                    .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED));
        } catch (Exception navEx) {
            String u = null;
            try {
                u = p.url();
            } catch (Exception ignored) {
            }
            if (u == null || !u.contains("jobsdb.com")) {
                throw navEx;
            }
        }
    }

    private Job buildJob(PageJob pj) {
        Job job = new Job();
        job.setJobName(pj.jobTitle);
        job.setCompanyName(pj.companyName);
        return job;
    }

    private boolean containsText(Page p, String text) {
        try {
            return p.locator("text=" + text).count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String safeInnerText(Locator locator) {
        try {
            if (locator == null || locator.count() == 0) {
                return "";
            }
            String t = locator.innerText();
            return t == null ? "" : t;
        } catch (Exception e) {
            return "";
        }
    }

    private String formatDuration(long millis) {
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;

        if (hours > 0) {
            return String.format("%d小时%d分钟", hours, minutes % 60);
        } else if (minutes > 0) {
            return String.format("%d分钟%d秒", minutes, seconds % 60);
        } else {
            return String.format("%d秒", seconds);
        }
    }

    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && shouldStopCallback.get();
    }
}
