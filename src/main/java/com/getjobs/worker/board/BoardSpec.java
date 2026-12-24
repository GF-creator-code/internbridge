package com.getjobs.worker.board;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 单个 Board 平台的规格（路线 B：4 家共用一套引擎，只写差异化配置）。
 * <p>
 * searchMode：
 * <ul>
 *   <li>url — 用 searchUrl(kw, page) 直接导航（如应届生、CTgoodjobs 若参数生效）；</li>
 *   <li>input — 打开 baseUrl，向 inputSelector 填关键词回车（牛客 / CTgoodjobs / EFC 等依赖前端搜索的站点）；</li>
 * </ul>
 * 投递策略统一：进入详情页读 JD → AI 匹配 → 外链 / 需登录的站内投递一律
 * applyFormTaskService.enqueue 交给 applyform 引擎异步处理，不阻塞列表循环。
 */
public record BoardSpec(
        String platform,
        String label,
        String baseUrl,
        String searchUrlTemplate,
        String searchInputSelector,
        String searchClickSelector,
        String searchParamName,
        String cookieConsentScript,
        String cardCollectScript,
        String detailUrlPattern,
        List<String> defaultKeywords,
        boolean useHkResume
) {

    /** 依据 spec 构造搜索 URL（searchMode=url 时），占位符 {kw} / {page} */
    public String buildSearchUrl(String keyword, int page) {
        if (searchUrlTemplate == null) {
            return baseUrl;
        }
        return searchUrlTemplate
                .replace("{kw}", java.net.URLEncoder.encode(keyword, java.nio.charset.StandardCharsets.UTF_8))
                .replace("{page}", String.valueOf(page));
    }

    /** 判断链接是否是本平台的外部投递页（需交给 applyform 引擎） */
    public boolean isExternal(String href) {
        if (href == null || href.isBlank()) return false;
        String host = hostOf(href);
        String baseHost = hostOf(baseUrl);
        if (host.isEmpty()) return false;
        return !host.equals(baseHost) && !host.endsWith("." + baseHost);
    }

    private static String hostOf(String url) {
        try {
            return java.net.URI.create(url).getHost();
        } catch (Exception e) {
            return "";
        }
    }

    /** 4 个平台的规格表 */
    public static Map<String, BoardSpec> specs() {
        Map<String, BoardSpec> m = new java.util.LinkedHashMap<>();

        // CTgoodjobs（香港）：Cloudflare 在 offscreen 有头下可通过；搜索框 #search-title
        m.put("ctgoodjobs", new BoardSpec(
                "ctgoodjobs", "CTgoodjobs",
                "https://jobs.ctgoodjobs.hk/jobs",
                null,
                "#search-title",
                null,
                null,
                "() => { for (const b of document.querySelectorAll('button, a')) {"
                        + " const t = (b.innerText || '').trim();"
                        + " if (/^(Read and Agreed|Accept All Cookies|Accept)$/i.test(t)) { try { b.click(); } catch (e) {} } } }",
                CT_COLLECT_JS,
                "ctgoodjobs\\.hk/job/\\d+",
                List.of("finance intern", "quant", "analyst"),
                true
        ));

        // 牛客网实习广场：卡片 a[href*="/jobs/detail/"] 且 class 含 job-message-boxs
        m.put("nowcoder", new BoardSpec(
                "nowcoder", "牛客网",
                "https://www.nowcoder.com/jobs/intern/center?recruitType=2",
                null,
                "input[placeholder*='搜索']",
                null,
                null,
                null,
                NC_COLLECT_JS,
                "nowcoder\\.com/jobs/detail/\\d+",
                List.of("金融", "量化", "风控"),
                false
        ));

        // eFinancialCareers（香港金融垂直）：搜索框 placeholder 含 keyword
        m.put("efinancialcareers", new BoardSpec(
                "efinancialcareers", "eFinancialCareers",
                "https://www.efinancialcareers.hk/",
                null,
                "input[placeholder*='keyword' i]",
                null,
                null,
                "() => { for (const b of document.querySelectorAll('button')) {"
                        + " if (/accept/i.test(b.innerText || '')) { try { b.click(); } catch (e) {} } } }",
                EFC_COLLECT_JS,
                "efinancialcareers\\.hk/job/",
                List.of("quant analyst", "equity research", "risk"),
                true
        ));

        // 应届生求职网：搜索 URL 参数 keyword / page 实测生效（offscreen 有头下无滑块）
        m.put("yingjiesheng", new BoardSpec(
                "yingjiesheng", "应届生",
                "https://q.yingjiesheng.com/jobs/search/",
                "https://q.yingjiesheng.com/jobs/search/?keyword={kw}&page={page}",
                null, null, null,
                null,
                YJS_COLLECT_JS,
                "yingjiesheng\\.com/jobdetail/\\d+\\.html",
                List.of("金融", "量化", "投研"),
                false
        ));

        return m;
    }

    /** CTgoodjobs：a.jc-position 链接（过滤掉空的 whatsapp 容器链接），公司名取卡片文本次行 */
    private static final String CT_COLLECT_JS = """
            () => {
              const seen = new Set(); const out = [];
              for (const a of document.querySelectorAll('a.jc-position')) {
                const href = a.href || ''; if (!href || seen.has(href)) continue;
                const title = (a.innerText || '').replace(/\\s+/g, ' ').trim();
                if (!title) continue; seen.add(href);
                let box = a; for (let i = 0; i < 4 && box.parentElement; i++) box = box.parentElement;
                const txt = (box.innerText || '').replace(/\\s+/g, ' ').trim();
                const m = href.match(/\\/job\\/(\\d+)/); const jobId = m ? m[1] : href;
                out.push({ jobId, title, company: '', location: 'Hong Kong', salary: '', url: href, cardText: txt.slice(0, 300) });
              }
              return out;
            }
            """;

    /** 牛客：卡片文本形如「职位名 120-150元/天 HR今日在线 北京 4天/周 最少3个月 本科 公司名」 */
    private static final String NC_COLLECT_JS = """
            () => {
              const seen = new Set(); const out = [];
              for (const a of document.querySelectorAll('a[href*="/jobs/detail/"]')) {
                const href = a.href || ''; if (!href || seen.has(href)) continue;
                const text = (a.innerText || '').replace(/\\s+/g, ' ').trim();
                if (!text || text.length < 4) continue; seen.add(href);
                const m = href.match(/\\/jobs\\/detail\\/(\\d+)/); const jobId = m ? m[1] : href;
                out.push({ jobId, title: text.split(' ')[0], company: '', location: '', salary: '', url: href.split('?')[0] + '?from=board', cardText: text.slice(0, 300) });
              }
              return out;
            }
            """;

    /** EFC：搜索结果卡片为 a.job-title，href 形如 /jobs-UK-London-<slug>.id25072944 */
    private static final String EFC_COLLECT_JS = """
            () => {
              const seen = new Set(); const out = [];
              for (const a of document.querySelectorAll('a.job-title[href], a[href*=".id"]')) {
                const href = a.href || '';
                const m = href.match(/\\.id(\\d+)/); if (!m) continue;
                if (seen.has(href)) continue;
                const title = (a.innerText || '').replace(/\s+/g, ' ').trim();
                if (!title || title.length < 4) continue; seen.add(href);
                const seg = href.split('/jobs-')[1] || '';
                const loc = seg.split('-').slice(0, 2).join(' ').replace(/_/g, ' ');
                out.push({ jobId: m[1], title: title.slice(0, 120), company: '', location: loc || 'Hong Kong', salary: '', url: href, cardText: title });
              }
              return out;
            }
            """;

    /** 应届生：a.search-list-href → q.yingjiesheng.com/jobdetail/<id>.html，href 内 property 含 jobTitle/companyName */
    private static final String YJS_COLLECT_JS = """
            () => {
              const seen = new Set(); const out = [];
              for (const a of document.querySelectorAll('a.search-list-href')) {
                const href = a.href || ''; if (!href || seen.has(href)) continue; seen.add(href);
                const text = (a.innerText || '').replace(/\\s+/g, ' ').trim();
                let jobId = (href.match(/jobdetail\\/(\\d+)\\.html/) || [])[1] || href;
                let title = text.slice(0, 80), company = '', salary = '', location = '';
                try {
                  const u = new URL(href);
                  const prop = JSON.parse(u.searchParams.get('property') || '{}');
                  if (prop.jobTitle) title = prop.jobTitle;
                  if (prop.companyName) company = prop.companyName;
                  if (prop.monthSalary) salary = prop.monthSalary;
                } catch (e) {}
                const locMatch = text.match(/([\\u4e00-\\u9fa5]{2,6})(?:无需经验|在校生|应届生|\\d+-\\d+)/);
                if (locMatch) location = locMatch[1];
                out.push({ jobId, title, company, location, salary, url: href.split('?')[0], cardText: text.slice(0, 300) });
              }
              return out;
            }
            """;
}
