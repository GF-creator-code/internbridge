'use client'

import { useEffect, useState } from 'react'
import { BiBriefcase, BiLogIn, BiPlay, BiSave, BiStop } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import PageHeader from '@/app/components/PageHeader'
import FeedbackBar from '@/app/components/FeedbackBar'
import { API_BASE } from '@/lib/api'
import { useTaskControl } from '@/lib/useTaskControl'
import { useTaskProgress } from '@/lib/useTaskProgress'
import TaskProgressPanel from '@/app/components/TaskProgressPanel'

interface BoardConfigShape {
  id?: number | null
  keywords?: string
  city?: string
  account?: string
  password?: string
  includeKeywords?: string
  excludeKeywords?: string
  enableAi?: boolean
  waitTime?: number
}

interface JobItem {
  id: number
  jobTitle?: string
  jobLink?: string
  salary?: string
  location?: string
  companyName?: string
  deliveryStatus?: string
}

export default function BoardPage({ platform, label, tip }: { platform: string; label: string; tip: string }) {
  const task = useTaskControl(API_BASE)
  const progress = useTaskProgress(platform)
  const [config, setConfig] = useState<BoardConfigShape>({
    keywords: '', city: '', includeKeywords: '', excludeKeywords: '', enableAi: true, waitTime: 2,
  })
  const [loading, setLoading] = useState(true)
  const [stats, setStats] = useState<{ total: number; delivered: number; pending: number; failed: number } | null>(null)
  const [items, setItems] = useState<JobItem[]>([])
  const [message, setMessage] = useState<string | null>(null)
  const [hasCookie, setHasCookie] = useState(false)

  useEffect(() => {
    void loadAll()
    const timer = setInterval(() => { void loadStatusAndStats() }, 15000)
    return () => clearInterval(timer)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [platform])

  async function loadAll() {
    setLoading(true)
    try {
      const res = await fetch(`${API_BASE}/api/${platform}/config`)
      const data = await res.json()
      if (data && data.config) setConfig(data.config)
    } catch {
      setMessage('读取配置失败，请确认后端服务已启动')
    } finally {
      setLoading(false)
    }
    await loadStatusAndStats()
  }

  async function loadStatusAndStats() {
    try {
      const s = await fetch(`${API_BASE}/api/${platform}/stats`).then(r => r.json())
      if (s && s.kpi) setStats(s.kpi)
      const l = await fetch(`${API_BASE}/api/${platform}/list?page=1&size=20`).then(r => r.json())
      if (l && Array.isArray(l.items)) setItems(l.items)
      const st = await fetch(`${API_BASE}/api/${platform}/status`).then(r => r.json())
      if (typeof st.isLoggedIn === 'boolean') setHasCookie(st.isLoggedIn)
    } catch {
      // 网络瞬时不影响页面
    }
  }

  async function saveConfig() {
    const res = await fetch(`${API_BASE}/api/${platform}/config`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(config),
    })
    const data = await res.json()
    if (data && data.id) {
      setConfig(data)
      setMessage('配置已保存')
    } else {
      setMessage('配置保存失败')
    }
    setTimeout(() => setMessage(null), 4000)
  }

  async function openLogin() {
    const res = await fetch(`${API_BASE}/api/${platform}/login`, { method: 'POST' })
    const data = await res.json()
    setMessage(data.message || '已触发登录')
    setTimeout(() => setMessage(null), 6000)
  }

  return (
    <div className="space-y-4">
      <PageHeader
        icon={<BiBriefcase />}
        title={label}
        subtitle={tip}
        actions={
          <div className="flex flex-wrap gap-2">
            <Button variant="outline" onClick={openLogin}>
              <BiLogIn className="mr-1" /> 登录 / 打开登录页
            </Button>
            <Button variant="outline" onClick={saveConfig} disabled={loading}>
              <BiSave className="mr-1" /> 保存配置
            </Button>
            {!task.isRunning ? (
              <Button onClick={async () => { await saveConfig(); await task.start(platform) }}>
                <BiPlay className="mr-1" /> 开始投递
              </Button>
            ) : (
              <Button variant="destructive" onClick={() => task.stop(platform)}>
                <BiStop className="mr-1" /> 停止投递
              </Button>
            )}
          </div>
        }
      />

      {task.feedback && (
        <FeedbackBar feedback={task.feedback} onDismiss={task.clearFeedback} />
      )}
      {message && (
        <div className="rounded-lg border border-stroke bg-white/70 px-4 py-2 text-sm dark:bg-blacksection/70">{message}</div>
      )}
      <TaskProgressPanel latest={progress.latest} history={progress.history} connected={progress.connected} isRunning={task.isRunning} onClear={progress.clear} />

      <Card>
        <CardHeader><CardTitle>搜索与筛选配置</CardTitle></CardHeader>
        <CardContent className="space-y-3">
          <div className="text-xs text-muted-foreground">
            Cookie 登录态：{hasCookie ? '已保存 Cookie' : '未登录（外部网申仍可通过 applyform 自动填充）'}
          </div>
          <label className="block text-sm">搜索关键词（逗号分隔）
            <input
              className="mt-1 w-full rounded-md border border-stroke bg-white px-3 py-2 dark:bg-blacksection"
              value={config.keywords || ''}
              onChange={e => setConfig({ ...config, keywords: e.target.value })}
            />
          </label>
          <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
            <label className="block text-sm">必含关键词（逗号分隔，可留空）
              <input
                className="mt-1 w-full rounded-md border border-stroke bg-white px-3 py-2 dark:bg-blacksection"
                value={config.includeKeywords || ''}
                onChange={e => setConfig({ ...config, includeKeywords: e.target.value })}
              />
            </label>
            <label className="block text-sm">排除关键词（逗号分隔）
              <input
                className="mt-1 w-full rounded-md border border-stroke bg-white px-3 py-2 dark:bg-blacksection"
                value={config.excludeKeywords || ''}
                onChange={e => setConfig({ ...config, excludeKeywords: e.target.value })}
              />
            </label>
          </div>
          <label className="flex items-center gap-2 text-sm">
            <input
              type="checkbox"
              checked={config.enableAi !== false}
              onChange={e => setConfig({ ...config, enableAi: e.target.checked })}
            />
            启用 AI 简历匹配（不匹配的岗位自动跳过）
          </label>
        </CardContent>
      </Card>

      <Card>
        <CardHeader><CardTitle>投递概览</CardTitle></CardHeader>
        <CardContent>
          {stats && (
            <div className="mb-4 flex flex-wrap gap-6 text-sm">
              <span>累计采集：<b>{stats.total}</b></span>
              <span>已投递：<b>{stats.delivered}</b></span>
              <span>未投递：<b>{stats.pending}</b></span>
              <span>失败：<b>{stats.failed}</b></span>
            </div>
          )}
          <div className="overflow-x-auto">
            <table className="w-full text-left text-sm">
              <thead className="text-muted-foreground">
                <tr><th className="py-2 pr-4">岗位</th><th className="py-2 pr-4">公司</th><th className="py-2 pr-4">地点</th><th className="py-2 pr-4">状态</th></tr>
              </thead>
              <tbody>
                {items.map(it => (
                  <tr key={it.id} className="border-t border-stroke">
                    <td className="py-2 pr-4">
                      {it.jobLink ? <a className="text-primary hover:underline" href={it.jobLink} target="_blank" rel="noreferrer">{it.jobTitle}</a> : it.jobTitle}
                    </td>
                    <td className="py-2 pr-4">{it.companyName}</td>
                    <td className="py-2 pr-4">{it.location}</td>
                    <td className="py-2 pr-4">{it.deliveryStatus}</td>
                  </tr>
                ))}
                {items.length === 0 && <tr><td colSpan={4} className="py-4 text-muted-foreground">暂无采集记录</td></tr>}
              </tbody>
            </table>
          </div>
        </CardContent>
      </Card>
    </div>
  )
}
