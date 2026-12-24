# 微信群岗位 Excel → InternBridge 自动投递桥接

## 原理
微信群里的岗位表（如「【⭐1224】实习信息整理（第二波）.xlsx」）有固定 4 列：
`地点 / 能否远程 / 实习详情（含 JD、投递邮箱、邮件命名要求）/ 投递邮箱`。
桥接程序负责：监听微信落地文件 → 动态定位表头 → 清洗邮箱（处理粘连、多邮箱）→ 解析每行 → 调 InternBridge 接口入队。
后续由 InternBridge 用 AI 判匹配、按命名要求生成邮件主题、附简历通过 163 SMTP 自动投递，并全程留痕。

## 安装
```bash
cd wechat-bridge
pip install -r requirements.txt
```

## 三种用法
```bash
# 1) 单次解析一个 Excel（测试 / 手动补投）
python bridge.py --file "C:/path/to/实习信息整理.xlsx"

# 2) 后台监控微信 FileStorage 目录（推荐，零侵入、零封号风险）
python bridge.py --watch-dir

# 3) 用 pywechat 监听某个微信群（可选，RPA，需保持微信打开）
pip install pywechat127
python bridge.py --listen --group "你的实习信息群名"
```

## 接通自动投递
```bash
# 配置 163 邮箱授权码（非登录密码，需在 163 设置里开启 SMTP/IMAP）
curl -X POST http://127.0.0.1:9527/api/applyform/maildelivery/config \
  -H "Content-Type: application/json" -d '{"address":"yourname@163.com","authCode":"你的授权码"}'

# 触发 AI 分析待投递岗位（提取公司/岗位、判匹配、生成符合命名要求的邮件主题）
python bridge.py --analyze 20

# 查看已匹配待发岗位
curl http://127.0.0.1:9527/api/applyform/maildelivery/tasks?status=matched

# 批量发送（或先单发一条核对主题：POST /api/applyform/maildelivery/tasks/{id}/send）
curl -X POST "http://127.0.0.1:9527/api/applyform/maildelivery/send-matched?max=20"
```

## 去重与安全
- 按「投递邮箱 + JD 指纹」去重，同一岗位重复转发不会重复投递；
- `--watch-dir` 用 `processed.json` 记录已处理文件哈希，重启不重复导入；
- 简历默认用 `profile-files/resume_zh.pdf`（简体版，内地岗位）；
- 授权码只存本地 `db/getjobs.db`，不进日志；
- 建议先用 `--analyze` 看匹配结果与邮件主题，确认无误再 `send-matched`。
