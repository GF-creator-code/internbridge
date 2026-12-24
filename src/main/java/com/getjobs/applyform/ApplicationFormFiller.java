package com.getjobs.applyform;

import com.getjobs.application.service.AiService;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 通用网申表单填充器：单页一次性 JS 采集 → 本地规则字段映射 → 填充/上传 →
 * 校验错误检测 → 多步向导推进 → 截图留证。
 * <p>
 * 关键约束（踩坑记录）：
 * <ul>
 *   <li>不使用 locator.count() 做全页扫描（重页面会永久挂起），一律单次 page.evaluate 采集；</li>
 *   <li>Playwright :visible 会把 opacity:0 的蜜罐框判为可见，采集时显式排除 opacity &lt; 0.05；</li>
 *   <li>不无脑点「提交」：必须走完步骤、无校验错误、无验证码/短信才点；</li>
 *   <li>证件号等敏感字段绝不进日志，也不发给 AI；只有开放题才用简历内容让 AI 生成初稿。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ApplicationFormFiller {

    private final ApplicantProfileService profileService;
    private final AiService aiService;

    private static final int MAX_STEPS = 12;
    private static final Pattern VALIDATION_ERROR = Pattern.compile(
            "(?i)(please\\s+(?:select|complete|fill|answer|address|make\\s+a\\s+selection|"
                    + "enter|provide|upload)|required\\s+field|this\\s+field\\s+is\\s+required|"
                    + "before\\s+you\\s+can\\s+continue|error\\s+in\\s+form|"
                    + "请选择|必填|请填写|请上传|不能为空|尚有必填|未填写)");
    private static final Pattern CAPTCHA = Pattern.compile(
            "(?i)(captcha|verification\\s+code|verify\\s+you\\s+are\\s+human|"
                    + "slider\\s+verification|短信验证码|验证码|滑块|人機驗證|人机验证|安全验证)");
    private static final Pattern SUCCESS = Pattern.compile(
            "(?i)(application\\s+(?:submitted|received|complete)|thank\\s+you\\s+for\\s+"
                    + "(?:applying|your\\s+interest)|submission\\s+successful|"
                    + "employer'?s\\s+application\\s+site\\s+visited|"
                    + "we\\s+have\\s+added\\s+this\\s+job\\s+to\\s+your\\s+applied\\s+jobs|"
                    + "申请已提交|投递成功|提交成功|已收到您的申请|申請已提交)");

    /** 采集页面所有可见表单控件（单次 JS，避免 locator.count() 挂死） */
    private static final String COLLECT_FIELDS_JS = """
            () => {
              const esc = (s) => window.CSS && CSS.escape ? CSS.escape(s) : s.replace(/["\\\\]/g, '\\\\$&');
              const out = [];
              const els = Array.from(document.querySelectorAll('input, select, textarea, [contenteditable="true"]'));
              for (const el of els) {
                const r = el.getBoundingClientRect();
                const st = getComputedStyle(el);
                const visible = r.width > 0 && r.height > 0 && st.visibility !== 'hidden'
                    && st.display !== 'none' && parseFloat(st.opacity || '1') > 0.05
                    && el.getAttribute('type') !== 'hidden';
                if (!visible) continue;
                const id = el.id || '';
                const name = el.name || '';
                let label = '';
                if (id) {
                  const l = document.querySelector('label[for="' + esc(id) + '"]');
                  if (l) label = (l.innerText || '').trim();
                }
                if (!label) {
                  const l = el.closest('label');
                  if (l) label = (l.innerText || '').trim();
                }
                if (!label) label = (el.getAttribute('aria-label') || '').trim();
                if (!label) {
                  const p = el.parentElement;
                  if (p && p.innerText && p.innerText.length < 120) label = p.innerText.trim();
                }
                let options = [];
                if (el.tagName === 'SELECT') {
                  options = Array.from(el.options).map(o => ({text: (o.text || '').trim(), value: o.value}));
                }
                out.push({
                  tag: el.tagName.toLowerCase(),
                  type: (el.getAttribute('type') || '').toLowerCase(),
                  name: name, id: id,
                  label: label.slice(0, 160),
                  placeholder: (el.getAttribute('placeholder') || '').trim().slice(0, 160),
                  required: !!(el.required || el.getAttribute('aria-required') === 'true'
                               || (el.getAttribute('class') || '').includes('required')),
                  value: (el.value || '').toString().slice(0, 400),
                  accept: (el.getAttribute('accept') || '').slice(0, 200),
                  options: options.slice(0, 100)
                });
              }
              return out;
            }
            """;

    /** 采集页面按钮（用于决定下一步还是提交） */
    private static final String COLLECT_BUTTONS_JS = """
            () => {
              const els = Array.from(document.querySelectorAll('button, input[type="submit"], a[role="button"], a.btn'));
              return els.filter(el => {
                const r = el.getBoundingClientRect();
                const st = getComputedStyle(el);
                return r.width > 0 && r.height > 0 && st.display !== 'none'
                    && st.visibility !== 'hidden' && parseFloat(st.opacity || '1') > 0.05
                    && !el.disabled;
              }).map(el => ({
                text: ((el.innerText || el.value || el.getAttribute('aria-label') || '')).trim().slice(0, 100),
                type: (el.getAttribute('type') || '').toLowerCase(),
                id: el.id || '',
                name: el.name || ''
              })).filter(b => b.text || b.type === 'submit');
            }
            """;

    public record Result(String status, String atsType, List<Map<String, Object>> steps,
                         Map<String, Object> fieldsLog, String resumeUsed,
                         String screenshotPath, String error) {
    }

    public Result fill(Page page, Map<String, Object> task) {
        Map<String, Object> profile = profileService.getRaw();
        List<Map<String, Object>> steps = new ArrayList<>();
        Map<String, Object> fieldsLog = new LinkedHashMap<>();
        String atsType = detectAts(page.url());
        String resumeUsed = null;
        String screenshot = null;
        String lastError = null;

        try {
            page.setDefaultTimeout(15_000);
            for (int step = 1; step <= MAX_STEPS; step++) {
                // 被重定向到登录页：不要再填登录表单或点 "Log in"，直接暂停等待人工/登录态恢复
                if (isLoginPage(page)) {
                    screenshot = screenshot(page, task, "login-required");
                    steps.add(stepInfo(step, "跳转到登录页，暂停等待登录态", page.url()));
                    log.warn("[applyform] 任务 #{} 需要登录，暂停: {}", task.get("id"), page.url());
                    return new Result("needs_review", atsType, steps, fieldsLog, resumeUsed, screenshot,
                            "网申链接跳转到登录页，请先完成登录后再重试");
                }
                String bodyText = safeBodyText(page);
                if (SUCCESS.matcher(bodyText).find() || isSuccessUrl(page.url())) {
                    screenshot = screenshot(page, task, "submitted");
                    steps.add(stepInfo(step, "已确认提交成功", page.url()));
                    log.info("[applyform] 任务 #{} 已提交成功: {}", task.get("id"), page.url());
                    return new Result("submitted", atsType, steps, fieldsLog, resumeUsed, screenshot, null);
                }
                if (CAPTCHA.matcher(bodyText).find()) {
                    screenshot = screenshot(page, task, "captcha-step" + step);
                    steps.add(stepInfo(step, "检测到验证码/人工验证，暂停", page.url()));
                    log.warn("[applyform] 任务 #{} 遇到验证码/人工验证，暂停等待人工处理", task.get("id"));
                    return new Result("needs_review", atsType, steps, fieldsLog, resumeUsed, screenshot,
                            "检测到验证码/人工验证，需人工介入");
                }

                List<Map<String, Object>> fields = collectFields(page);
                int filled = 0;
                for (Map<String, Object> field : fields) {
                    String resolution = fillOne(page, field, profile, task);
                    if (resolution != null) {
                        filled++;
                        if (!fieldsLog.containsKey(resolution)) {
                            fieldsLog.put(resolution, "✓");
                        }
                    }
                }
                String resume = uploadDocuments(page, profile, task);
                if (resume != null) {
                    resumeUsed = resume;
                }
                if (screenshot == null) {
                    screenshot = screenshot(page, task, "step" + step);
                }
                steps.add(stepInfo(step, "采集 " + fields.size() + " 个字段，填充 " + filled + " 个", page.url()));
                log.info("[applyform] 任务 #{} 第 {} 步：采集 {} 字段，填充 {} 个 | {}",
                        task.get("id"), step, fields.size(), filled, page.url());

                String errText = validationErrors(page);
                List<Map<String, Object>> buttons = collectButtons(page);
                String action = chooseAction(buttons, errText, bodyText);

                if ("blocked".equals(action)) {
                    screenshot = screenshot(page, task, "needs-review-step" + step);
                    steps.add(stepInfo(step, "无可用推进按钮，暂停", page.url()));
                    return new Result("needs_review", atsType, steps, fieldsLog, resumeUsed, screenshot,
                            lastError != null ? lastError : "未找到下一步/提交按钮或存在校验错误");
                }
                if ("wait".equals(action)) {
                    steps.add(stepInfo(step, "等待表单加载", page.url()));
                    sleep(2);
                    continue;
                }
                if ("submit".equals(action)) {
                    screenshot = screenshot(page, task, "before-submit");
                    clickButton(page, buttons, true);
                    sleep(3);
                    String after = safeBodyText(page);
                    if (SUCCESS.matcher(after).find() || isSuccessUrl(page.url())) {
                        screenshot = screenshot(page, task, "submitted");
                        steps.add(stepInfo(step + 1, "已点击提交并确认成功", page.url()));
                        log.info("[applyform] 任务 #{} 已提交成功: {}", task.get("id"), page.url());
                        return new Result("submitted", atsType, steps, fieldsLog, resumeUsed, screenshot, null);
                    }
                    screenshot = screenshot(page, task, "after-submit");
                    steps.add(stepInfo(step + 1, "已点击提交，但未确认成功页", page.url()));
                    return new Result("needs_review", atsType, steps, fieldsLog, resumeUsed, screenshot,
                            "已点击提交但未检测到成功确认，请人工核对邮箱/页面");
                }
                if (!clickButton(page, buttons, false)) {
                    screenshot = screenshot(page, task, "needs-review-step" + step);
                    return new Result("needs_review", atsType, steps, fieldsLog, resumeUsed, screenshot,
                            "点击「下一步」失败");
                }
                sleep(2);
            }
            screenshot = screenshot(page, task, "max-steps");
            return new Result("needs_review", atsType, steps, fieldsLog, resumeUsed, screenshot,
                    "超过最大步骤数 " + MAX_STEPS + "，未确认提交");
        } catch (Exception e) {
            log.warn("[applyform] 任务 #{} 填充异常: {}", task.get("id"), e.getMessage());
            try {
                screenshot = screenshot(page, task, "error");
            } catch (Exception ignored) {
            }
            return new Result("failed", atsType, steps, fieldsLog, resumeUsed, screenshot, e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> collectFields(Page page) {
        try {
            Object raw = page.evaluate(COLLECT_FIELDS_JS);
            if (raw instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        out.add((Map<String, Object>) m);
                    }
                }
                return out;
            }
        } catch (Exception e) {
            log.debug("[applyform] 采集字段失败: {}", e.getMessage());
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> collectButtons(Page page) {
        try {
            Object raw = page.evaluate(COLLECT_BUTTONS_JS);
            if (raw instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        out.add((Map<String, Object>) m);
                    }
                }
                return out;
            }
        } catch (Exception ignored) {
        }
        return List.of();
    }

    /**
     * 单个字段映射与填充。返回 "字段名 -> 资料键" 的日志条目（敏感值不记录），未命中返回 null。
     */
    private String fillOne(Page page, Map<String, Object> field, Map<String, Object> profile,
                           Map<String, Object> task) {
        String tag = str(field.get("tag"));
        String type = str(field.get("type"));
        // <input> 不写 type 时默认是 text；不能因为 type 为空就跳过整类字段
        if ("input".equals(tag) && type.isBlank()) {
            type = "text";
        }
        String label = str(field.get("label"));
        String placeholder = str(field.get("placeholder"));
        String name = str(field.get("name"));
        String id = str(field.get("id"));
        String hint = (label + " " + placeholder + " " + name + " " + id).trim();
        if (hint.isBlank()) {
            return null;
        }

        // 文件上传由 uploadDocuments 统一处理
        if ("file".equals(type)) {
            return null;
        }
        // 已有的非空值不覆盖（如预填的姓名、日期）；radio/checkbox 默认 value="on" 不适用此判断
        boolean choice = "radio".equals(type) || "checkbox".equals(type);
        if (!choice && !"select".equals(tag) && !str(field.get("value")).isBlank()) {
            return null;
        }

        String selector = selectorFor(field);
        if (selector == null) {
            return null;
        }
        try {
            Locator loc = page.locator(selector).first();
            if ("select".equals(tag)) {
                String val = resolveValue(hint, profile, task);
                if (val == null) {
                    return null;
                }
                String chosen = selectBestOption(field, val);
                if (chosen == null) {
                    return null;
                }
                loc.selectOption(chosen);
                return abbrev(hint) + " -> " + abbrev(chosen);
            }
            if ("radio".equals(type) || "checkbox".equals(type)) {
                return fillChoice(page, field, hint, profile, selector);
            }
            if ("textarea".equals(tag) || "text".equals(type) || "email".equals(type)
                    || "tel".equals(type) || "number".equals(type) || "date".equals(type)
                    || "month".equals(type) || "url".equals(type) || "contenteditable".equals(tag)) {
                String val = resolveValue(hint, profile, task);
                if (val == null) {
                    return null;
                }
                if ("contenteditable".equals(tag)) {
                    loc.click();
                    page.keyboard().insertText(val);
                } else {
                    try {
                        loc.fill(val, new Locator.FillOptions().setTimeout(5000));
                    } catch (Exception e) {
                        loc.click(new Locator.ClickOptions().setTimeout(5000));
                        page.keyboard().insertText(val);
                    }
                    try {
                        loc.press("Tab");
                    } catch (Exception ignored) {
                    }
                }
                // 敏感值只记录字段名和命中键，不记录值
                return abbrev(hint) + " -> filled";
            }
        } catch (Exception e) {
            log.debug("[applyform] 填充字段 [{}] 失败: {}", abbrev(hint), e.getMessage());
        }
        return null;
    }

    private String fillChoice(Page page, Map<String, Object> field, String hint,
                              Map<String, Object> profile, String selector) {
        String id = str(field.get("id"));
        String name = str(field.get("name"));
        String type = str(field.get("type"));
        String value = str(field.get("value"));
        String optionText = (hint + " " + value).toLowerCase();
        String gender = str(profileService.findValue(profile, "basic.gender", "gender"));
        String nationality = str(profileService.findValue(profile, "basic.nationality", "nationality"));
        String fresh = str(profileService.findValue(profile, "intention.freshGraduate"));

        // 性别
        if (Pattern.compile("(?i)(gender|sex|性別|性别)").matcher(hint).find() && !gender.isBlank()) {
            boolean wantMale = gender.matches("(?i)(男|male|m)");
            boolean wantFemale = gender.matches("(?i)(女|female|f)");
            if ((wantMale && optionText.matches(".*(男|male|\\bm\\b).*"))
                    || (wantFemale && optionText.matches(".*(女|female|\\bf\\b).*"))) {
                return clickChoice(page, selector, "gender");
            }
            return null;
        }
        // 国籍 / 工作权限
        if (Pattern.compile("(?i)(permanent resident|hong kong|中国香港|香港居民|right to work)").matcher(hint).find()
                && nationality.contains("香港")) {
            return clickChoice(page, selector, "nationality");
        }
        // 是否应届
        if (Pattern.compile("(?i)(fresh graduate|应届|應屆|current student)").matcher(hint).find()
                && !fresh.isBlank()) {
            boolean wantYes = fresh.matches("(?i)(true|yes|是|1)");
            if ((wantYes && optionText.matches(".*(yes|是|true|应|應).*"))
                    || (!wantYes && optionText.matches(".*(no|否|false).*"))) {
                return clickChoice(page, selector, "freshGraduate");
            }
            return null;
        }
        // 必填的同意/条款类勾选（排除营销订阅）
        if ("checkbox".equals(type) && Boolean.TRUE.equals(field.get("required"))
                && !Pattern.compile("(?i)(newsletter|subscribe|marketing|订阅|訂閱|推送|广告|廣告)").matcher(hint).find()
                && Pattern.compile("(?i)(agree|consent|terms|privacy|policy|confirm|同意|接受|条款|條款|确認|确认|声明|聲明)")
                        .matcher(hint).find()) {
            return clickChoice(page, selector, "consent");
        }
        return null;
    }

    private String clickChoice(Page page, String selector, String key) {
        try {
            Locator loc = page.locator(selector).first();
            loc.check(new Locator.CheckOptions().setTimeout(5000).setForce(true));
            return key + " -> checked";
        } catch (Exception e) {
            try {
                page.locator(selector).first().click(new Locator.ClickOptions().setTimeout(4000).setForce(true));
                return key + " -> clicked";
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /**
     * 按字段提示词匹配资料值。返回 null 表示无匹配，交给开放题处理。
     */
    private String resolveValue(String hint, Map<String, Object> profile, Map<String, Object> task) {
        String h = hint.toLowerCase();
        String email = str(profileService.findValue(profile, "basic.email", "email"));
        String phone = localPhone(str(profileService.findValue(profile, "basic.phone", "phone", "platform.phone")));
        String nameZh = str(profileService.findValue(profile, "basic.nameZhTraditional", "basic.nameZh", "nameZh"));
        String nameEn = str(profileService.findValue(profile, "basic.nameEn", "nameEn"));
        String first = str(profileService.findValue(profile, "platform.first_name", "platform.firstname", "firstName"));
        String last = str(profileService.findValue(profile, "platform.last_name", "platform.lastname", "lastName"));

        if (Pattern.compile("(?i)(e-?mail|郵箱|邮箱|電郵|电邮)").matcher(hint).find()) return email;
        if (Pattern.compile("(?i)(first\\s*name|given\\s*name|名\\s*$)").matcher(hint).find())
            return !first.isBlank() ? first : firstToken(nameEn);
        if (Pattern.compile("(?i)(last\\s*name|surname|family\\s*name|姓\\s*$)").matcher(hint).find())
            return !last.isBlank() ? last : lastToken(nameEn);
        if (Pattern.compile("(?i)(full\\s*name|姓名|名字|\\bname\\b)").matcher(hint).find())
            return Pattern.compile("[\\u4e00-\\u9fff]").matcher(hint).find() ? nameZh : nameEn;
        if (Pattern.compile("(?i)(phone|mobile|tel|手机|手機|電話|电话|联系)").matcher(hint).find())
            return phone;
        if (Pattern.compile("(?i)(country\\s*code|dial\\s*code|区号|區號)").matcher(hint).find())
            return "86";
        if (Pattern.compile("(?i)(id\\s*(number|no)|身份證|身份证|passport|hkid|证件|證件)").matcher(hint).find()) {
            if (Pattern.compile("(?i)(hkid|hong\\s*kong\\s*id|香港身份證|香港身份证)").matcher(hint).find()) {
                return str(profileService.findValue(profile, "basic.hkid", "hkid"));
            }
            if (Pattern.compile("(?i)(resident|居住證|居住证|mainland)").matcher(hint).find()) {
                return str(profileService.findValue(profile, "basic.mainlandResidenceId", "mainlandResidenceId"));
            }
            return str(profileService.findValue(profile, "basic.idNumber", "idNumber"));
        }
        if (Pattern.compile("(?i)(birth|出生)").matcher(hint).find())
            return str(profileService.findValue(profile, "basic.birthDate", "birthDate"));
        if (Pattern.compile("(?i)(school|university|college|学校|學校|院校)").matcher(hint).find())
            return str(profileService.findValue(profile, "education.schoolEn", "education.school", "school", "schoolEn"));
        if (Pattern.compile("(?i)(major|专业|專業|主修)").matcher(hint).find())
            return str(profileService.findValue(profile, "education.major", "major"));
        if (Pattern.compile("(?i)(degree|学历|學歷|学位|學位|qualification)").matcher(hint).find())
            return str(profileService.findValue(profile, "education.degree", "degree"));
        if (Pattern.compile("(?i)(graduation|grad\\s*date|毕业|畢業|expected\\s*end)").matcher(hint).find())
            return normalizeDate(str(profileService.findValue(profile, "education.end", "end")));
        if (Pattern.compile("(?i)(gpa|绩点|績點|grade\\s*point)").matcher(hint).find())
            return str(profileService.findValue(profile, "education.gpa", "gpa"));
        if (Pattern.compile("(?i)(nationality|国籍|國籍)").matcher(hint).find())
            return str(profileService.findValue(profile, "basic.nationality", "nationality"));
        if (Pattern.compile("(?i)(expected\\s*salary|salary\\s*expectation|desired\\s*salary|期望.*薪|待遇)").matcher(hint).find())
            return digitsOnly(str(profileService.findValue(profile, "intention.expectedSalary", "expectedSalary")));
        if (Pattern.compile("(?i)(available|到岗|到崗|入职|入職|start\\s*date)").matcher(hint).find())
            return str(profileService.findValue(profile, "intention.availableFrom", "availableFrom"));
        if (Pattern.compile("(?i)(days\\s*per\\s*week|每周|每週|per\\s*week|天数|天數)").matcher(hint).find())
            return str(profileService.findValue(profile, "intention.daysPerWeek", "daysPerWeek"));
        if (Pattern.compile("(?i)(duration|internship\\s*period|实习时长|實習時長|months)").matcher(hint).find())
            return str(profileService.findValue(profile, "intention.duration", "duration"));
        if (Pattern.compile("(?i)(address|地址|住址)").matcher(hint).find())
            return str(profileService.findValue(profile, "basic.address", "address"));
        if (Pattern.compile("(?i)(postal|zip|邮编|郵編)").matcher(hint).find())
            return str(profileService.findValue(profile, "basic.postalCode", "postalCode"));
        if (Pattern.compile("(?i)(city|城市|地區|地区|location)").matcher(hint).find())
            return str(profileService.findValue(profile, "basic.currentCity", "currentCity",
                    "platform.home_location", "platform.homelocation", "intention.cities"));
        if (Pattern.compile("(?i)(github|linkedin|portfolio|website)").matcher(hint).find())
            return Pattern.compile("(?i)github").matcher(hint).find() ? "https://github.com/GF-creator-code" : null;

        // 开放题：先查答案库，再由 AI 用简历内容生成初稿（不虚构硬信息）
        if (isOpenQuestion(hint)) {
            String answer = lookupOpenAnswer(hint, profile);
            if (answer != null) {
                return answer;
            }
            return aiDraft(hint, profile, task);
        }
        return null;
    }

    private boolean isOpenQuestion(String hint) {
        return Pattern.compile("(?i)(why\\s+|tell\\s+us|describe|self[-\\s]?introduction|"
                        + "motivation|career|achievement|strength|weakness|challenge|"
                        + "为什么|為什麼|自我介紹|自我介绍|职业规划|職業規劃|优势|優勢|不足|成就|申请理由|申請理由)")
                .matcher(hint).find()
                && hint.length() >= 8;
    }

    @SuppressWarnings("unchecked")
    private String lookupOpenAnswer(String hint, Map<String, Object> profile) {
        Object bank = profile.get("openQuestions");
        if (!(bank instanceof Map<?, ?> m)) {
            return null;
        }
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String key = String.valueOf(e.getKey());
            if (hint.toLowerCase().contains(key.toLowerCase())
                    || key.toLowerCase().contains(hint.toLowerCase())) {
                return str(e.getValue());
            }
        }
        return null;
    }

    private String aiDraft(String question, Map<String, Object> profile, Map<String, Object> task) {
        try {
            if (aiService.isAiQuotaExhausted()) {
                return null;
            }
            String resume = str(profile.get("resumeContent"));
            if (resume.length() > 2500) {
                resume = resume.substring(0, 2500);
            }
            String company = str(task.get("company"));
            String jobTitle = str(task.get("job_title"));
            String prompt = """
                    你是求职助手。请基于下面简历内容，为网申开放题生成一段简短、真诚、不虚构任何硬信息（学校/成绩/公司/日期/证件号一律照抄简历，不可编造）的中文回答，不超过 120 字，直接给答案正文，不要解释：
                    公司：%s
                    岗位：%s
                    问题：%s
                    简历：
                    %s
                    """.formatted(company, jobTitle, question, resume);
            String answer = aiService.sendRequest(prompt);
            if (answer != null && !answer.isBlank()) {
                String clean = answer.replaceAll("^[\"\\s]+|[\"\\s]+$", "");
                return clean.length() > 600 ? clean.substring(0, 600) : clean;
            }
        } catch (Exception e) {
            log.debug("[applyform] AI 开放题草稿失败: {}", e.getMessage());
        }
        return null;
    }

    /** 简历/照片/成绩单上传（按 input[type=file] 的 accept/label 匹配） */
    @SuppressWarnings("unchecked")
    private String uploadDocuments(Page page, Map<String, Object> profile, Map<String, Object> task) {
        try {
            List<Map<String, Object>> fields = collectFields(page);
            String resumeZh = str(profileService.findValue(profile, "attachments.resumeZhTraditional",
                    "attachments.resumeZh", "resumeZhTraditional", "resumeZh"));
            String resumeSimplified = str(profileService.findValue(profile, "attachments.resumeZh", "resumeZh"));
            String photo = str(profileService.findValue(profile, "attachments.photo", "photo"));
            String transcript = str(profileService.findValue(profile, "attachments.transcript", "transcript"));
            String used = null;
            for (Map<String, Object> f : fields) {
                if (!"file".equals(str(f.get("type")))) {
                    continue;
                }
                String hint = (str(f.get("label")) + " " + str(f.get("name")) + " " + str(f.get("accept"))).toLowerCase();
                String path = null;
                if (Pattern.compile("(?i)(photo|照片|证件照|頭像|头像|image)").matcher(hint).find()) {
                    path = photo;
                } else if (Pattern.compile("(?i)(transcript|成绩单|成績單|academic)").matcher(hint).find()) {
                    path = transcript;
                } else {
                    // 繁体/英文页面优先繁体简历，简体页面优先简体简历
                    String body = safeBodyText(page);
                    boolean traditional = Pattern.compile("[\\u4e00-\\u9fff]").matcher(body).find()
                            && (body.contains("實習") || body.contains("履歷") || body.contains("香港"));
                    path = traditional || resumeSimplified.isBlank() ? resumeZh : resumeSimplified;
                    if (path != null && !path.isBlank()) {
                        used = Paths.get(path).getFileName().toString();
                    }
                }
                if (path == null || path.isBlank()) {
                    continue;
                }
                Path p = Paths.get(path);
                if (!Files.isRegularFile(p)) {
                    log.debug("[applyform] 附件不存在: {}", path);
                    continue;
                }
                String selector = selectorFor(f);
                if (selector != null) {
                    page.locator(selector).first().setInputFiles(p);
                    log.info("[applyform] 任务 #{} 上传附件: {}", task.get("id"), p.getFileName());
                    sleep(1);
                }
            }
            return used;
        } catch (Exception e) {
            log.debug("[applyform] 上传附件失败: {}", e.getMessage());
            return null;
        }
    }

    private String chooseAction(List<Map<String, Object>> buttons, String errText, String bodyText) {
        if (buttons.isEmpty()) {
            return "wait";
        }
        boolean hasError = !errText.isBlank();
        String submit = null;
        String next = null;
        for (Map<String, Object> b : buttons) {
            String t = str(b.get("text"));
            String type = str(b.get("type"));
            // 登录/注册按钮绝不能当「提交申请」点
            if (Pattern.compile("(?i)(log\\s*in|sign\\s*in|register|sign\\s*up|登录|登入|註冊|注册)").matcher(t).find()) {
                continue;
            }
            if ("submit".equals(type) || Pattern.compile("(?i)(submit\\s*application|apply\\s*now|"
                    + "confirm\\s*application|提交申请|提交申請|递交申请|遞交申請|立即申请|立即申請|"
                    + "确认提交|確認提交|complete\\s*application|submit)").matcher(t).find()) {
                if (submit == null) submit = t;
            } else if (Pattern.compile("(?i)(next|continue|save\\s*(and|&)?\\s*continue|proceed|"
                    + "下一步|继续|繼續|保存并继续|儲存並繼續|下一页|下一頁)").matcher(t).find()) {
                if (next == null) next = t;
            }
        }
        if (hasError) {
            // 有校验错误但仍有「下一步」：再尝试推进一次让页面刷新错误提示；否则暂停
            return next != null ? "next" : "blocked";
        }
        if (submit != null) {
            return "submit";
        }
        if (next != null) {
            return "next";
        }
        return "blocked";
    }

    private boolean clickButton(Page page, List<Map<String, Object>> buttons, boolean submit) {
        Pattern p = submit
                ? Pattern.compile("(?i)(submit|apply\\s*now|confirm\\s*application|提交|递交|遞交|立即申请|立即申請|确认提交|確認提交)")
                : Pattern.compile("(?i)(next|continue|save\\s*(and|&)?\\s*continue|proceed|下一步|继续|繼續|保存并继续|下一页|下一頁)");
        for (Map<String, Object> b : buttons) {
            String t = str(b.get("text"));
            if (Pattern.compile("(?i)(log\\s*in|sign\\s*in|register|sign\\s*up|登录|登入|註冊|注册)").matcher(t).find()) {
                continue;
            }
            if (p.matcher(t).find() || (submit && "submit".equals(str(b.get("type"))))) {
                try {
                    String selector = buttonSelector(b);
                    if (selector != null) {
                        page.locator(selector).first().click(new Locator.ClickOptions().setTimeout(8000));
                        return true;
                    }
                } catch (Exception e) {
                    log.debug("[applyform] 点击按钮 [{}] 失败: {}", t, e.getMessage());
                }
            }
        }
        return false;
    }

    private static String buttonSelector(Map<String, Object> b) {
        String id = str(b.get("id"));
        if (!id.isBlank()) return "#" + cssEscape(id);
        String text = str(b.get("text"));
        if (!text.isBlank()) return "button:has-text(" + cssString(text) + "), input[type='submit']";
        if ("submit".equals(str(b.get("type")))) return "input[type='submit']";
        return null;
    }

    private static String selectorFor(Map<String, Object> f) {
        String id = str(f.get("id"));
        if (!id.isBlank()) return "#" + cssEscape(id);
        String name = str(f.get("name"));
        if (!name.isBlank()) {
            String tag = str(f.get("tag"));
            return tag + "[name=" + cssString(name) + "]";
        }
        return null;
    }

    private static String cssEscape(String s) {
        return s.replaceAll("([^a-zA-Z0-9_-])", "\\\\$1");
    }

    private static String cssString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @SuppressWarnings("unchecked")
    private String selectBestOption(Map<String, Object> field, String desired) {
        List<Map<String, Object>> options = (List<Map<String, Object>>) field.get("options");
        if (options == null || desired == null || desired.isBlank()) {
            return null;
        }
        String d = desired.trim().toLowerCase();
        for (Map<String, Object> o : options) {
            String text = str(o.get("text")).trim().toLowerCase();
            String value = str(o.get("value")).trim().toLowerCase();
            if (text.equals(d) || value.equals(d)) {
                return str(o.get("value"));
            }
        }
        for (Map<String, Object> o : options) {
            String text = str(o.get("text")).trim().toLowerCase();
            String value = str(o.get("value")).trim().toLowerCase();
            if (text.contains(d) || (d.length() >= 3 && d.contains(text) && !text.isBlank())) {
                return str(o.get("value"));
            }
        }
        // 期望薪资形如 "15000 HKD" → 试纯数字
        String digits = digitsOnly(desired);
        if (!digits.isBlank()) {
            for (Map<String, Object> o : options) {
                if (digitsOnly(str(o.get("text"))).equals(digits)) {
                    return str(o.get("value"));
                }
            }
        }
        return null;
    }

    private String validationErrors(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const sels = ['[role="alert"]', '.error', '.error-message', '.field-error',
                                    '.invalid-feedback', '.validation-error', '[aria-invalid="true"]'];
                      let text = '';
                      for (const s of sels) {
                        for (const el of Array.from(document.querySelectorAll(s)).slice(0, 10)) {
                          const r = el.getBoundingClientRect();
                          if (r.width > 0 && r.height > 0) text += ' ' + (el.innerText || '');
                        }
                      }
                      return text.slice(0, 600);
                    }
                    """);
            String text = str(raw);
            return VALIDATION_ERROR.matcher(text).find() ? text : "";
        } catch (Exception e) {
            return "";
        }
    }

    private String safeBodyText(Page page) {
        try {
            Object raw = page.evaluate("() => (document.body && document.body.innerText || '').slice(0, 6000)");
            return str(raw);
        } catch (Exception e) {
            return "";
        }
    }

    private String screenshot(Page page, Map<String, Object> task, String tag) {
        try {
            Path dir = Paths.get(System.getProperty("user.dir"), "debug-shots");
            Files.createDirectories(dir);
            Path file = dir.resolve("applyform-" + task.get("id") + "-" + tag + ".png");
            page.screenshot(new Page.ScreenshotOptions().setPath(file).setFullPage(false));
            return file.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String detectAts(String url) {
        String u = url == null ? "" : url.toLowerCase();
        if (u.contains("mokahr")) return "mokahr";
        if (u.contains("myworkdayjobs") || u.contains("workday")) return "workday";
        if (u.contains("taleo")) return "taleo";
        if (u.contains("greenhouse")) return "greenhouse";
        if (u.contains("lever.co")) return "lever";
        if (u.contains("beisen") || u.contains("zhiye")) return "beisen";
        if (u.contains("sinolink") || u.contains("gjzq")) return "sinolink";
        if (u.contains("jobsdb") || u.contains("seek.com")) return "seek";
        return "generic";
    }

    private static boolean isLoginPage(Page page) {
        try {
            String url = page.url() == null ? "" : page.url();
            // 只看 # 之前的真实路径：SEEK OAuth 回调成功后 URL 片段仍可能残留 #/oauth/login
            // 且页面正显示加载动画，此时不能误判为登录页而提前中止。
            String path = url.split("#", 2)[0].toLowerCase();
            boolean candidate = path.contains("login.seek.com") || path.contains("/oauth/login")
                    || path.contains("/passport/") || path.contains("/login?");
            if (!candidate) {
                return false;
            }
            Object raw = page.evaluate("() => (document.body && document.body.innerText || '').slice(0, 1500)");
            String body = raw == null ? "" : raw.toString();
            return Pattern.compile("(?i)(password|log\\s*in|sign\\s*in|密码|登录|登入|验证码)").matcher(body).find();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isSuccessUrl(String url) {
        if (url == null) return false;
        String u = url.toLowerCase();
        return u.contains("/success") || u.contains("submitted") || u.contains("thank-you")
                || u.contains("confirmation") || u.contains("applicationcomplete");
    }

    private static Map<String, Object> stepInfo(int step, String action, String url) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("step", step);
        m.put("action", action);
        m.put("url", url);
        return m;
    }

    private static String firstToken(String s) {
        if (s == null || s.isBlank()) return null;
        String[] p = s.trim().split("\\s+");
        return p[0];
    }

    private static String lastToken(String s) {
        if (s == null || s.isBlank()) return null;
        String[] p = s.trim().split("\\s+");
        return p[p.length - 1];
    }

    private static String digitsOnly(String s) {
        if (s == null) return null;
        String d = s.replaceAll("[^0-9]", "");
        return d.isEmpty() ? null : d;
    }

    /** +86 13800138000 → 13800138000；表单另有区号下拉时只填本地号码 */
    private static String localPhone(String s) {
        String d = digitsOnly(s);
        if (d == null) return null;
        return d.length() == 13 && d.startsWith("86") ? d.substring(2) : d;
    }

    private static String normalizeDate(String s) {
        if (s == null || s.isBlank()) return null;
        String[] p = s.trim().split("[./-]");
        if (p.length == 2 && p[0].length() == 4) {
            return p[0] + "-" + (p[1].length() == 1 ? "0" + p[1] : p[1]);
        }
        if (p.length == 2 && p[1].length() == 4) {
            return p[1] + "-" + (p[0].length() == 1 ? "0" + p[0] : p[0]);
        }
        return s;
    }

    private static String abbrev(String s) {
        if (s == null) return "";
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static void sleep(int seconds) {
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
