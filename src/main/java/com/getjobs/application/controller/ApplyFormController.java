package com.getjobs.application.controller;

import com.getjobs.applyform.ApplyFormTaskService;
import com.getjobs.applyform.ApplicantProfileService;
import com.getjobs.applyform.EmailDeliveryService;
import com.getjobs.applyform.EmailMonitor163;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网申自动填充接口：资料库、任务队列、163 邮箱邀约监听。
 */
@Slf4j
@RestController
@RequestMapping("/api/applyform")
@RequiredArgsConstructor
public class ApplyFormController {

    private final ApplicantProfileService profileService;
    private final ApplyFormTaskService taskService;
    private final EmailMonitor163 emailMonitor;
    private final EmailDeliveryService emailDeliveryService;

    /** 读取申请人资料（默认脱敏；raw=true 返回明文，供本机编辑） */
    @GetMapping("/profile")
    public ResponseEntity<Map<String, Object>> getProfile(
            @RequestParam(value = "raw", defaultValue = "false") boolean raw) {
        return ok(Map.of("profile", raw ? profileService.getRaw() : profileService.getMasked()));
    }

    /** 深合并保存申请人资料（JSON 对象，可一次贴入全部资料） */
    @PutMapping("/profile")
    public ResponseEntity<Map<String, Object>> saveProfile(@RequestBody Map<String, Object> body) {
        return ok(Map.of("profile", profileService.merge(body)));
    }

    /** 直接导入 JSON 文本（兼容把整份资料作为字符串粘贴） */
    @PostMapping("/profile/import")
    public ResponseEntity<Map<String, Object>> importProfile(@RequestBody String json) {
        try {
            return ok(Map.of("profile", profileService.mergeJson(json)));
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        }
    }

    /** 入队一个网申链接（JobsDB 外链 / 国金证券邀约 / 手动提交都走这里） */
    @PostMapping("/enqueue")
    public ResponseEntity<Map<String, Object>> enqueue(@RequestBody Map<String, Object> body) {
        try {
            String url = str(body.get("url"));
            String source = str(body.get("source"));
            String platform = str(body.get("platform"));
            String company = str(body.get("company"));
            String jobTitle = str(body.get("jobTitle"));
            if (source.isBlank()) source = "manual";
            Map<String, Object> task = taskService.enqueue(url, source, platform, company, jobTitle);
            return ok(Map.of("task", task));
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        }
    }

    /** 任务列表（可按 status 筛选） */
    @GetMapping("/tasks")
    public ResponseEntity<Map<String, Object>> tasks(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        return ok(Map.of("tasks", taskService.list(status, limit)));
    }

    /** 单个任务详情（含步骤日志与字段填充日志） */
    @GetMapping("/tasks/{id}")
    public ResponseEntity<Map<String, Object>> task(@PathVariable long id) {
        return taskService.findById(id)
                .<ResponseEntity<Map<String, Object>>>map(t -> ok(Map.of("task", t)))
                .orElseGet(() -> bad("任务不存在: " + id));
    }

    /** 停止/跳过任务 */
    @PostMapping("/tasks/{id}/stop")
    public ResponseEntity<Map<String, Object>> stop(@PathVariable long id) {
        return ok(Map.of("stopped", taskService.stop(id)));
    }

    /** 163 邮箱监听状态 */
    @GetMapping("/email/status")
    public ResponseEntity<Map<String, Object>> emailStatus() {
        return ok(Map.of("email", emailMonitor.status()));
    }

    /** 配置 163 邮箱授权码（不是登录密码，需开启 IMAP 服务） */
    @PostMapping("/email/config")
    public ResponseEntity<Map<String, Object>> emailConfig(@RequestBody Map<String, Object> body) {
        emailMonitor.saveConfig(str(body.get("address")), str(body.get("authCode")),
                body.containsKey("enabled") ? Boolean.valueOf(str(body.get("enabled"))) : null);
        return ok(Map.of("email", emailMonitor.status()));
    }

    /** 手动触发一次 163 邮箱轮询 */
    @PostMapping("/email/poll")
    public ResponseEntity<Map<String, Object>> emailPoll() {
        int added = emailMonitor.pollOnce();
        return ok(Map.of("added", added, "message", "本次新入队 " + added + " 封邀约"));
    }

    // ---------- 微信群岗位 Excel → 邮件自动投递 ----------

    /** 导入微信桥接解析出的岗位行 {rows:[{location,remote,jd,email}], sourceFile, groupName} */
    @PostMapping("/maildelivery/import")
    public ResponseEntity<Map<String, Object>> mailImport(@RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("rows");
        String sourceFile = str(body.get("sourceFile"));
        String groupName = str(body.get("groupName"));
        return ok(Map.of("result", emailDeliveryService.importRows(rows, sourceFile, groupName)));
    }

    /** 邮件投递任务列表 */
    @GetMapping("/maildelivery/tasks")
    public ResponseEntity<Map<String, Object>> mailTasks(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        return ok(Map.of("tasks", emailDeliveryService.list(status, limit)));
    }

    /** 单条邮件投递任务详情 */
    @GetMapping("/maildelivery/tasks/{id}")
    public ResponseEntity<Map<String, Object>> mailTask(@PathVariable long id) {
        Map<String, Object> task = emailDeliveryService.get(id);
        return task == null ? bad("任务不存在: " + id) : ok(Map.of("task", task));
    }

    /** AI 分析待处理岗位（提取公司/岗位、判匹配、生成符合命名要求的邮件主题） */
    @PostMapping("/maildelivery/analyze")
    public ResponseEntity<Map<String, Object>> mailAnalyze(
            @RequestParam(value = "max", defaultValue = "20") int max) {
        return ok(Map.of("result", emailDeliveryService.analyzePending(max)));
    }

    /** 重新分析单条任务 */
    @PostMapping("/maildelivery/tasks/{id}/analyze")
    public ResponseEntity<Map<String, Object>> mailAnalyzeOne(@PathVariable long id) {
        return ok(Map.of("task", emailDeliveryService.analyzeOne(id)));
    }

    /** 发送单条邮件（可覆盖 subject/body/resume） */
    @PostMapping("/maildelivery/tasks/{id}/send")
    public ResponseEntity<Map<String, Object>> mailSend(@PathVariable long id,
            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        var r = emailDeliveryService.send(id, str(b.get("subject")), str(b.get("body")), str(b.get("resume")));
        return Boolean.TRUE.equals(r.get("success")) ? ok(r) : bad(str(r.get("message")));
    }

    /** 批量发送已匹配岗位 */
    @PostMapping("/maildelivery/send-matched")
    public ResponseEntity<Map<String, Object>> mailSendMatched(
            @RequestParam(value = "max", defaultValue = "20") int max) {
        return ok(Map.of("result", emailDeliveryService.sendMatched(max)));
    }

    /** 邮件投递配置状态 */
    @GetMapping("/maildelivery/status")
    public ResponseEntity<Map<String, Object>> mailStatus() {
        return ok(Map.of("email", emailDeliveryService.status()));
    }

    /** 配置 163 SMTP 授权码（与 IMAP 监听共用） */
    @PostMapping("/maildelivery/config")
    public ResponseEntity<Map<String, Object>> mailConfig(@RequestBody Map<String, Object> body) {
        emailDeliveryService.saveConfig(str(body.get("address")), str(body.get("authCode")));
        return ok(Map.of("email", emailDeliveryService.status()));
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> data) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("data", data);
        return ResponseEntity.ok(resp);
    }

    private static ResponseEntity<Map<String, Object>> bad(String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", false);
        resp.put("message", message);
        return ResponseEntity.badRequest().body(resp);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
