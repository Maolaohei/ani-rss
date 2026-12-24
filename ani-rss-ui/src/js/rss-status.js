import {computed, ref} from "vue";
import * as http from "@/js/http.js";

const DEFAULT_STATUS = {
    running: false,
    subscriptionTotal: 0,
    subscriptionCompleted: 0,
    subscriptionFailed: 0,
    title: ''
}

/** 全局 RSS 刷新状态快照（复用 fork 已有的 /api/rssJobStatus） */
export const rssStatus = ref({...DEFAULT_STATUS})

let pollTimer = null
let activeConsumers = 0
let inFlight = false
let wasRunning = false
let refreshQueued = false

const normalize = data => {
    const source = data || {}
    return {
        ...DEFAULT_STATUS,
        ...source,
        running: Boolean(source.running),
        subscriptionTotal: Number(source.subscriptionTotal) || 0,
        subscriptionCompleted: Number(source.subscriptionCompleted) || 0,
        subscriptionFailed: Number(source.subscriptionFailed) || 0
    }
}

const scheduleNextPoll = () => {
    clearTimeout(pollTimer)
    if (activeConsumers <= 0 || document.hidden) {
        return
    }
    // 刷新中 1 秒高频同步，空闲时 10 秒低频检测
    const interval = rssStatus.value.running ? 1000 : 10000
    pollTimer = setTimeout(fetchRssStatus, interval)
}

export const fetchRssStatus = async () => {
    if (inFlight) {
        refreshQueued = true
        return rssStatus.value
    }
    inFlight = true
    try {
        const res = await http.rssJobStatus({silent: true})
        const next = normalize(res?.data)
        const prevRunning = wasRunning
        wasRunning = next.running
        rssStatus.value = next

        // 刷新刚完成时自动同步订阅列表
        if (prevRunning && !wasRunning) {
            window.$reLoadList?.()
        }
    } catch {
        // 静默忽略轮询异常，等待下次调度重试
    } finally {
        inFlight = false
        if (refreshQueued && activeConsumers > 0 && !document.hidden) {
            // 上一次请求可能早于手动刷新发出，补拉一次以免停留在旧状态
            refreshQueued = false
            clearTimeout(pollTimer)
            pollTimer = setTimeout(fetchRssStatus, 250)
        } else {
            refreshQueued = false
            scheduleNextPoll()
        }
    }
    return rssStatus.value
}

const handleVisibilityChange = () => {
    if (document.hidden) {
        clearTimeout(pollTimer)
    } else if (activeConsumers > 0) {
        fetchRssStatus()
    }
}

/** 启动全局 RSS 状态轮询（按消费者计数） */
export const startRssStatusPolling = () => {
    activeConsumers++
    if (activeConsumers === 1) {
        document.addEventListener('visibilitychange', handleVisibilityChange)
        fetchRssStatus()
    }
}

/** 停止全局 RSS 状态轮询 */
export const stopRssStatusPolling = () => {
    activeConsumers = Math.max(0, activeConsumers - 1)
    if (activeConsumers === 0) {
        clearTimeout(pollTimer)
        pollTimer = null
        refreshQueued = false
        document.removeEventListener('visibilitychange', handleVisibilityChange)
    }
}

/** 手动触发刷新后立刻拉取一次状态 */
export const notifyRssRefreshStarted = () => {
    clearTimeout(pollTimer)
    setTimeout(fetchRssStatus, 250)
}

export const rssPercent = computed(() => {
    const total = rssStatus.value.subscriptionTotal
    const completed = rssStatus.value.subscriptionCompleted
    if (total <= 0) {
        return 0
    }
    return Math.min(100, Math.round((completed / total) * 100))
})
