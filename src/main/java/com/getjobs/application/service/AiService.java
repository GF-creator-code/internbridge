package com.getjobs.application.service;

import com.getjobs.application.entity.AiEntity;
import com.getjobs.application.mapper.AiMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * AI 服务（Spring 管理）
 * 从数据库配置获取 BASE_URL、API_KEY、MODEL 并发起 AI 请求。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AiService {
    private final ConfigService configService;
    private final AiMapper aiMapper;

    /**
     * 发送 AI 请求（非流式）并返回回复内容。
     * @param content 用户消息内容
     * @return AI 回复文本
     */
    public String sendRequest(String content) {
        // 读取并校验配置
        var cfg = configService.getAiConfigs();
        String baseUrl = cfg.get("BASE_URL");
        String apiKey = cfg.get("API_KEY");
        String model = cfg.get("MODEL");
        // 根据模型类型选择兼容的端点（部分“推理/Reasoning”模型需要使用 Responses API）
        String endpoint = isResponsesModel(model)
                ? buildResponsesEndpoint(baseUrl)
                : buildChatCompletionsEndpoint(baseUrl);

        int timeoutInSeconds = 60;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutInSeconds))
                .build();

        // 构建 JSON 请求体
        JSONObject requestData = new JSONObject();
        requestData.put("model", model);
        requestData.put("temperature", 0.5);
        if (endpoint.endsWith("/responses")) {
            // Responses API 采用 input 字段
            requestData.put("input", content);
            // 如需显式控制推理强度，可按需开启：
            // JSONObject reasoning = new JSONObject();
            // reasoning.put("effort", "medium");
            // requestData.put("reasoning", reasoning);
        } else {
            // Chat Completions API 使用 messages
            JSONArray messages = new JSONArray();
            JSONObject message = new JSONObject();
            message.put("role", "user");
            message.put("content", content);
            messages.put(message);
            requestData.put("messages", messages);
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                // 某些服务（例如 Azure OpenAI）需要 api-key 头，额外加一层兼容
                .header("api-key", apiKey);

        // opencode-go 网关要求带上会话标识，否则报 MissingSessionID
        if (baseUrl != null && baseUrl.contains("opencode.ai")) {
            String session = configService.getConfigValue("OPENCODE_SESSION");
            if (session == null || session.isBlank()) {
                session = "zc-opencode-go-7f3a92";
            }
            builder.header("x-opencode-session", session);
        }

        HttpRequest request = builder
                .timeout(Duration.ofSeconds(timeoutInSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(requestData.toString()))
                .build();

        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JSONObject responseObject = new JSONObject(response.body());

                String requestId = responseObject.optString("id");
                long created = responseObject.optLong("created", 0);
                String usedModel = responseObject.optString("model");

                String responseContent;
                if (endpoint.endsWith("/responses")) {
                    responseContent = responsesText(responseObject);
                } else {
                    // Chat Completions API
                    JSONObject messageObject = responseObject.getJSONArray("choices")
                            .getJSONObject(0)
                            .getJSONObject("message");
                    responseContent = messageObject.getString("content");
                }

                JSONObject usageObject = responseObject.optJSONObject("usage");
                int promptTokens = usageObject != null ? usageObject.optInt("prompt_tokens", -1) : -1;
                int completionTokens = usageObject != null ? usageObject.optInt("completion_tokens", -1) : -1;
                int totalTokens = usageObject != null ? usageObject.optInt("total_tokens", -1) : -1;

                LocalDateTime createdTime = created > 0
                        ? Instant.ofEpochSecond(created).atZone(ZoneId.systemDefault()).toLocalDateTime()
                        : LocalDateTime.now();
                DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

                log.info("AI响应: id={}, time={}, model={}, promptTokens={}, completionTokens={}, totalTokens={}",
                        requestId, createdTime.format(formatter), usedModel, promptTokens, completionTokens, totalTokens);

                return responseContent;
            } else {
                // 更详细的错误日志，便于定位 400 问题
                log.error("AI请求失败: status={}, endpoint={}", response.statusCode(), endpoint);
                // 针对 Responses-only 模型误用 Chat Completions 的常见错误做一次自动重试
                if (!endpoint.endsWith("/responses") && containsReasoningParamError(response.body())) {
                    String fallbackEndpoint = buildResponsesEndpoint(baseUrl);
                    log.warn("检测到 reasoning 相关参数错误，自动切换到 Responses API 重试: {}", fallbackEndpoint);
                    return sendRequestViaResponses(content, apiKey, model, fallbackEndpoint);
                }
                throw new RuntimeException("AI请求失败，状态码: " + response.statusCode());
            }
        } catch (Exception e) {
            log.error("调用AI服务异常", e);
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    private String responsesText(JSONObject response) {
        String text = response.optString("output_text", "");
        if (!text.isBlank()) return text;
        var parts = new StringBuilder();
        var output = response.optJSONArray("output");
        if (output != null) {
            for (Object value : output) {
                if (!(value instanceof JSONObject message) || !"message".equals(message.optString("type"))) continue;
                var content = message.optJSONArray("content");
                if (content == null) continue;
                for (Object part : content) {
                    if (part instanceof JSONObject item && "output_text".equals(item.optString("type")))
                        parts.append(item.optString("text", ""));
                }
            }
        }
        if (!parts.isEmpty()) return parts.toString();
        // Some compatible providers use the chat-completions envelope on this endpoint.
        var choices = response.optJSONArray("choices");
        if (choices != null && !choices.isEmpty())
            return choices.getJSONObject(0).getJSONObject("message").getString("content");
        throw new IllegalStateException("AI 响应中没有可读取的文本。");
    }

    private String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) return "";
        String trimmed = baseUrl.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    /**
     * 根据配置构造 chat/completions 端点，避免重复拼接 /v1
     */
    private String buildChatCompletionsEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        // 如果 baseUrl 已经包含 /v1（常见配置为 https://api.openai.com/v1），则只拼接 /chat/completions
        if (normalized.endsWith("/v1") || normalized.contains("/v1/")) {
            return normalized + "/chat/completions";
        }
        return normalized + "/v1/chat/completions";
    }

    /**
     * 构造 Responses API 端点
     */
    private String buildResponsesEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.endsWith("/v1") || normalized.contains("/v1/")) {
            return normalized + "/responses";
        }
        return normalized + "/v1/responses";
    }

    /**
     * 粗略识别需要使用 Responses API 的模型（o-系列、4.1、reasoner 等）
     */
    private boolean isResponsesModel(String model) {
        if (model == null) return false;
        String m = model.toLowerCase();
        return m.contains("o1") || m.contains("o3") || m.contains("o4")
                || m.contains("4.1") || m.contains("reasoner")
                || m.contains("4o-mini") || m.contains("gpt-4o-mini");
    }

    /**
     * 检查错误响应中是否包含 reasoning 相关参数错误（如 reasoning.summary unsupported_value）
     */
    private boolean containsReasoningParamError(String body) {
        if (body == null) return false;
        String s = body.toLowerCase();
        return (s.contains("reasoning") && s.contains("unsupported_value"))
                || s.contains("reasoning.summary");
    }

    /**
     * 使用 Responses API 发送一次请求（用于自动降级/重试）
     */
    private String sendRequestViaResponses(String content, String apiKey, String model, String endpoint) {
        int timeoutInSeconds = 60;
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutInSeconds))
                .build();

        JSONObject requestData = new JSONObject();
        requestData.put("model", model);
        requestData.put("temperature", 0.5);
        requestData.put("input", content);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("api-key", apiKey)
                .timeout(Duration.ofSeconds(timeoutInSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(requestData.toString()))
                .build();

        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JSONObject resp = new JSONObject(response.body());
                return responsesText(resp);
            }
            log.error("Responses API 调用失败: status={}, endpoint={}", response.statusCode(), endpoint);
            throw new RuntimeException("AI请求失败，状态码: " + response.statusCode());
        } catch (Exception e) {
            log.error("Responses API 调用异常", e);
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    // ================= 简历匹配识别 + 平台适配文案 =================

    /**
     * AI「简历匹配识别 + 适配化文案」的结果。
     * matched=true 时 text 为按平台要求生成的招呼语 / 求职信（实习僧只判匹配，text 为 null）。
     */
    public record MatchDecision(boolean matched, String text) {}

    /** 只需要 true / false 判定、不需要发送文本的平台（实习僧投递只选附件简历，没有招呼语输入框） */
    private static final java.util.Set<String> MATCH_ONLY_PLATFORMS = java.util.Set.of("shixiseng");

    /**
     * AI 余额不足熔断：接口返回 402 后 30 分钟内不再调用（避免 14:07–14:41 那样
     * 余额不足还每条岗位都去撞一次 AI、全部被当成「不匹配」空转几十个岗位）。
     */
    private static final long AI_QUOTA_FUSE_MILLIS = 30L * 60 * 1000;
    private static volatile long aiQuotaExhaustedUntil = 0L;

    /** 当前是否处于 AI 余额不足熔断期（worker 循环里可据此中止任务） */
    public boolean isAiQuotaExhausted() {
        return System.currentTimeMillis() < aiQuotaExhaustedUntil;
    }

    /**
     * 统一入口：所有平台投递前都用它做两件事 ——
     * 1) 匹配识别：把简历内容 + 岗位 JD 交给 AI，判定岗位是否匹配（不匹配返回 matched=false）；
     * 2) 适配化：匹配时按平台语言和用途（Boss / 实习僧 → 简体中文；OfferToday → 繁體中文；JobsDB → 英文）
     *    生成针对该岗位的招呼语 / 求职信。
     * <p>
     * AI 无结果或请求异常时按不匹配处理（绝不凭关键词直接放行）。
     */
    public MatchDecision judgeAndDraft(String platform, String keyword, String companyName,
                                       String jobName, String jd, String fallbackText) {
        String p = platform == null ? "" : platform.trim().toLowerCase();
        if (isAiQuotaExhausted()) {
            // 熔断期：不做无谓的 API 调用，worker 循环会根据 isAiQuotaExhausted() 中止任务
            return new MatchDecision(false, null);
        }
        try {
            AiEntity aiConfig = getAiConfig();
            String introduce = (aiConfig != null && aiConfig.getIntroduce() != null) ? aiConfig.getIntroduce() : "";
            String resume = resumeForPlatform(p, introduce);
            String request = buildMatchPrompt(p, resume, keyword, companyName, jobName, jd, fallbackText);

            String result = sendRequest(request);
            if (result == null || result.isBlank()) {
                log.warn("AI未返回匹配判定结果，跳过岗位 [{}] {} | {}", p, companyName, jobName);
                return new MatchDecision(false, null);
            }
            String trimmed = result.trim();
            if (isAiRejectResponse(trimmed)) {
                log.info("AI匹配识别：不匹配，跳过 [{}] {} | {}", p, companyName, jobName);
                return new MatchDecision(false, null);
            }
            if (MATCH_ONLY_PLATFORMS.contains(p)) {
                if (!isAiAcceptResponse(trimmed)) {
                    log.warn("AI未返回明确的 true 判定，跳过岗位 [{}] {} | {}", p, companyName, jobName);
                    return new MatchDecision(false, null);
                }
                return new MatchDecision(true, null);
            }
            if (isAiAcceptResponse(trimmed)) {
                // 模型只回了 true 没写文案，用平台默认模板兜底（岗位已经过匹配判定）
                return new MatchDecision(true, fallbackText);
            }
            // 兼容「true 开头，后面跟了文案」的回复：剥掉前缀后用后面的文案
            String maybeDraft = trimmed
                    .replaceFirst("(?is)^[*`'\"\\s]*(true|yes)[。.!！:：,，\\-\\s]+", "").trim();
            if (!maybeDraft.isEmpty() && !maybeDraft.equals(trimmed)) {
                return new MatchDecision(true, maybeDraft);
            }
            return new MatchDecision(true, trimmed);
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("402")) {
                aiQuotaExhaustedUntil = System.currentTimeMillis() + AI_QUOTA_FUSE_MILLIS;
                log.error("AI 余额不足(402) —— 匹配识别熔断 30 分钟，请给账户充值；任务建议先停：{}", msg);
            } else {
                log.warn("AI匹配识别请求失败，跳过岗位 [{}] {} | {}: {}", p, companyName, jobName, e.getMessage());
            }
            return new MatchDecision(false, null);
        }
    }

    /**
     * 香港平台（JobsDB / OfferToday）用香港版简历内容（有 HK 本地经历与可实习时间），
     * 其余平台用 ai.introduce（主简历内容）。HK_RESUME_CONTENT 未配置时回退 ai.introduce。
     */
    private String resumeForPlatform(String platform, String introduce) {
        if ("jobsdb".equals(platform) || "offertoday".equals(platform) || "ctgoodjobs".equals(platform) || "efinancialcareers".equals(platform)) {
            String hkResume = configService.getConfigValue("HK_RESUME_CONTENT");
            if (hkResume != null && !hkResume.isBlank()) {
                return hkResume;
            }
        }
        return introduce;
    }

    private String buildMatchPrompt(String platform, String resume, String keyword, String companyName,
                                    String jobName, String jd, String fallbackText) {
        String company = companyName == null ? "" : companyName;
        switch (platform) {
            case "shixiseng":
                return "以下是我的简历内容：\n" + resume + "\n\n"
                        + "我正在找实习（量化研究 / 量化开发 / 金融科技 / 投研方向）。"
                        + "本次搜索关键词是【" + keyword + "】，公司是【" + company + "】，岗位名称是【" + jobName + "】，"
                        + "岗位要求（JD）如下：【" + jd + "】\n\n"
                        + "请严格判断这个岗位是否与我的简历背景和求职方向匹配：\n"
                        + "- 匹配：工作内容涉及量化研究、因子 / 策略研究、量化开发、交易系统、金融工程、金融科技、投研、风控、衍生品等，或与我简历中的经历直接相关；\n"
                        + "- 不匹配：销售、运营、客服、市场推广、人力、行政、财务、会计、审计、法务、设计、文案、编辑等非目标岗位，或与金融 / 量化 / 技术无关的岗位。\n"
                        + "匹配请只返回 true，不匹配请只返回 false，不要返回任何其他内容。";
            case "jobsdb":
                return "Below is my resume:\n" + resume + "\n\n"
                        + "I am looking for an internship in Hong Kong (quant / finance / fintech direction). "
                        + "Search keyword: 【" + keyword + "】. Company: 【" + company + "】. "
                        + "Job title: 【" + jobName + "】. Job description (JD): 【" + jd + "】\n\n"
                        + "Step 1 - Match screening: judge strictly whether this job matches my resume background and target direction. "
                        + "If it does NOT match, reply with exactly: false\n"
                        + "Step 2 - If it matches, write a concise English cover letter (no more than 120 words) "
                        + "tailored to this job and my resume, highlighting the most relevant experience and skills. "
                        + "Do NOT write 'true' when matched — reply with the cover letter text only, no explanations.\n\n"
                        + "Reference message (for tone only): 【" + fallbackText + "】";
            case "ctgoodjobs":
            case "efinancialcareers":
                return "Below is my resume:\n" + resume + "\n\n"
                        + "I am looking for a finance / quant / fintech internship in Hong Kong. "
                        + "Platform keyword: 【" + keyword + "】. Company: 【" + company + "】. Job title: 【" + jobName + "】. JD: 【" + jd + "】\n\n"
                        + "Judge strictly whether this job matches my resume. If NOT, reply exactly: false. "
                        + "If matched, write a short English cover letter (<=120 words) tailored to this role. Reply with the cover letter only.";
            case "nowcoder":
            case "yingjiesheng":
                return "以下是我的简历内容：\n" + resume + "\n\n"
                        + "我正在找实习（金融 / 量化 / 投研 / 金融科技 / 数据分析方向）。关键词：【" + keyword + "】，公司：【" + company + "】，"
                        + "岗位：【" + jobName + "】，JD：【" + jd + "】\n\n"
                        + "请判断匹配度：只要岗位方向属于金融/量化/投研/数据分析/金融科技/审计财务等与简历相关的实习，即视为匹配；"
                        + "仅当岗位是纯销售/客服/行政/市场推广，或明确写着「仅限硕士/博士」「要求X年工作经验」等硬性门槛与简历冲突时，才只返回 false；"
                        + "若匹配，返回一段中文求职招呼语（不超过100字），只返回招呼语文本。";
            case "offertoday":
                return "以下是我的履歷內容：\n" + resume + "\n\n"
                        + "我正在找香港的實習（金融 / 量化 / 基金方向）。本次搜尋關鍵詞：【" + keyword + "】，公司：【" + company + "】，"
                        + "崗位名稱：【" + jobName + "】，崗位要求（JD）：【" + jd + "】\n\n"
                        + "請先嚴格判斷這個崗位是否與我的履歷背景及求職方向匹配：不匹配就只回覆 false。\n"
                        + "如果匹配，請根據我的履歷內容和這個崗位的 JD，寫一段給 HR 的繁體中文招呼語（不超過 80 字），"
                        + "突出我與崗位最相關的經歷和技能。匹配時請直接寫招呼語，不要回覆 true；只回覆招呼語文本，不要其他說明。\n\n"
                        + "我之前的參考招呼語是：【" + fallbackText + "】";
            default:
                return "以下是我的简历内容：\n" + resume + "\n\n"
                        + "本次搜索关键词是【" + keyword + "】，公司是【" + company + "】，岗位名称是【" + jobName + "】，"
                        + "岗位要求（JD）如下：【" + jd + "】\n\n"
                        + "请先判断这个岗位与我的简历是否匹配：不匹配就只返回 false；"
                        + "匹配则写一段给 HR 的招呼语（不超过 100 字），突出简历中与岗位最相关的经历和技能，只返回招呼语文本。\n\n"
                        + "参考招呼语：【" + fallbackText + "】";
        }
    }

    private boolean isAiRejectResponse(String result) {
        if (result == null) return false;
        String t = result.trim().replaceAll("^[*`'\"\\s]+", "").trim();
        return t.matches("(?i)^(false|no|不匹配)[*`'\"。.!！\\s]*$")
                || t.matches("(?is)^(false|不匹配)[:：,，.。\\-\\s].*$");
    }

    private boolean isAiAcceptResponse(String result) {
        if (result == null) return false;
        String t = result.trim().replaceAll("^[*`'\"\\s]+", "").trim();
        return t.matches("(?i)^(true|yes|匹配)[*`'\"。.!！\\s]*$")
                || t.matches("(?is)^(true|yes|匹配)[:：,，.。\\-\\s].*$");
    }

    // ================= 合并的 AI 配置管理方法 =================

    /**
     * 获取AI配置（获取最新一条，如果不存在则创建默认配置）
     */
    @Transactional(readOnly = true)
    public AiEntity getAiConfig() {
        var list = aiMapper.selectList(null);
        AiEntity aiEntity = (list == null || list.isEmpty()) ? null : list.get(list.size() - 1);
        if (aiEntity == null) {
            aiEntity = createDefaultConfig();
        }
        // 兼容旧版：先前「求职档案」页把技能介绍写进了 profile.introduce，
        // 但投递 worker 读的是 ai_config。这里做一次回退，让那份内容仍能被看到。
        if ((aiEntity.getIntroduce() == null || aiEntity.getIntroduce().isBlank())) {
            String profileIntroduce = configService.getConfigValue(GlobalProfileService.KEY_INTRODUCE);
            if (profileIntroduce != null && !profileIntroduce.isBlank()) {
                aiEntity.setIntroduce(profileIntroduce);
            }
        }
        return aiEntity;
    }

    /**
     * 获取所有AI配置
     */
    @Transactional(readOnly = true)
    public java.util.List<AiEntity> getAllAiConfigs() {
        return aiMapper.selectList(null);
    }

    /**
     * 根据ID获取AI配置
     */
    @Transactional(readOnly = true)
    public AiEntity getAiConfigById(Long id) {
        return aiMapper.selectById(id);
    }

    /**
     * 保存或更新AI配置（introduce/prompt）
     */
    @Transactional
    public AiEntity saveOrUpdateAiConfig(String introduce, String prompt) {
        var list = aiMapper.selectList(null);
        AiEntity aiEntity = (list == null || list.isEmpty()) ? null : list.get(list.size() - 1);

        if (aiEntity == null) {
            aiEntity = new AiEntity();
            aiEntity.setIntroduce(introduce);
            aiEntity.setPrompt(prompt);
            aiEntity.setCreatedAt(java.time.LocalDateTime.now());
            aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
            aiMapper.insert(aiEntity);
            log.info("创建新的AI配置，ID: {}", aiEntity.getId());
        } else {
            aiEntity.setIntroduce(introduce);
            aiEntity.setPrompt(prompt);
            aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
            aiMapper.updateById(aiEntity);
            log.info("更新AI配置，ID: {}", aiEntity.getId());
        }

        // 同步回全局档案，避免两份「技能介绍」各说各话
        try {
            configService.updateConfig(GlobalProfileService.KEY_INTRODUCE, introduce == null ? "" : introduce);
        } catch (Exception e) {
            log.warn("同步技能介绍到全局档案失败: {}", e.getMessage());
        }
        return aiEntity;
    }

    /**
     * 删除AI配置
     */
    @Transactional
    public boolean deleteAiConfig(Long id) {
        int result = aiMapper.deleteById(id);
        if (result > 0) {
            log.info("删除AI配置成功，ID: {}", id);
            return true;
        }
        return false;
    }

    /**
     * 创建默认配置
     */
    @Transactional
    protected AiEntity createDefaultConfig() {
        AiEntity aiEntity = new AiEntity();
        aiEntity.setIntroduce("");
        aiEntity.setPrompt(null);
        aiEntity.setCreatedAt(java.time.LocalDateTime.now());
        aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
        aiMapper.insert(aiEntity);
        log.info("创建默认AI配置，ID: {}", aiEntity.getId());
        return aiEntity;
    }
}