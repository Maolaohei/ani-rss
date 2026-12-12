<template>
  <section class="jvm-section">
    <div class="jvm-heading">
      <div>
        <h4>运行环境与 JVM</h4>
        <span>实时查看 JDK、内存占用、线程与 GC 状态</span>
      </div>
      <div class="jvm-header-actions">
        <el-button
            size="small"
            bg
            text
            :icon="DocumentCopy"
            :disabled="!jvmInfo"
            @click="copyDiagnosticInfo">
          复制诊断信息
        </el-button>
        <el-button
            size="small"
            bg
            text
            :icon="Refresh"
            :loading="jvmLoading"
            @click="loadJvmInfo">
          刷新
        </el-button>
      </div>
    </div>

    <div v-if="jvmLoading && !jvmInfo" class="jvm-skeleton">
      <div class="jvm-kpi-grid">
        <div v-for="idx in 4" :key="idx" class="jvm-kpi-card is-skeleton">
          <span class="sk sk-label"/>
          <span class="sk sk-val"/>
          <span class="sk sk-sub"/>
        </div>
      </div>
    </div>

    <div v-else-if="jvmInfo" class="jvm-body">
      <div class="jvm-kpi-grid">
        <div class="jvm-kpi-card">
          <div class="jvm-kpi-top">
            <span class="jvm-kpi-label">堆内存</span>
            <span class="jvm-pct-pill" :class="heapToneClass">{{ heapPercent }}%</span>
          </div>
          <div class="jvm-kpi-value">
            {{ formatBytes(jvmInfo.heapUsed) }}
            <span class="jvm-kpi-total">/ {{ formatBytes(jvmInfo.heapMax) }}</span>
          </div>
          <div class="jvm-progress-track">
            <div class="jvm-progress-fill" :class="heapToneClass" :style="{ width: `${Math.min(heapPercent, 100)}%` }"/>
          </div>
          <div class="jvm-kpi-sub">已提交 {{ formatBytes(jvmInfo.heapCommitted) }}</div>
        </div>

        <div class="jvm-kpi-card">
          <div class="jvm-kpi-top">
            <span class="jvm-kpi-label">非堆内存</span>
          </div>
          <div class="jvm-kpi-value">{{ formatBytes(jvmInfo.nonHeapUsed) }}</div>
          <div class="jvm-kpi-sub">
            已提交 {{ formatBytes(jvmInfo.nonHeapCommitted) }}
            <template v-if="jvmInfo.nonHeapMax > 0"> · 上限 {{ formatBytes(jvmInfo.nonHeapMax) }}</template>
          </div>
        </div>

        <div class="jvm-kpi-card">
          <div class="jvm-kpi-top">
            <span class="jvm-kpi-label">活动线程</span>
          </div>
          <div class="jvm-kpi-value">{{ jvmInfo.threadCount }}</div>
          <div class="jvm-kpi-sub">峰值 {{ jvmInfo.peakThreadCount }} · 守护 {{ jvmInfo.daemonThreadCount }}</div>
        </div>

        <div class="jvm-kpi-card">
          <div class="jvm-kpi-top">
            <span class="jvm-kpi-label">运行时长</span>
          </div>
          <div class="jvm-kpi-value is-compact">{{ formatUptime(jvmInfo.uptime) }}</div>
          <div class="jvm-kpi-sub">启动于 {{ formatStartTime(jvmInfo.startTime) }}</div>
        </div>
      </div>

      <div class="jvm-meta-grid">
        <div class="jvm-meta-item">
          <span class="jvm-meta-label">JDK 版本</span>
          <span class="jvm-meta-value">
            <strong class="mono-text">{{ jvmInfo.javaVersion }}</strong>
            <span v-if="jvmInfo.javaVendor" class="jvm-meta-muted">{{ jvmInfo.javaVendor }}</span>
          </span>
        </div>
        <div class="jvm-meta-item">
          <span class="jvm-meta-label">JVM 实现</span>
          <span class="jvm-meta-value">
            <span>{{ jvmInfo.vmName }}</span>
            <span v-if="jvmInfo.vmVersion" class="jvm-meta-muted mono-text">{{ jvmInfo.vmVersion }}</span>
          </span>
        </div>
        <div class="jvm-meta-item">
          <span class="jvm-meta-label">操作系统</span>
          <span class="jvm-meta-value">
            <span>{{ jvmInfo.osName }} {{ jvmInfo.osVersion }}</span>
            <span class="jvm-meta-muted mono-text">{{ jvmInfo.osArch }} · {{ jvmInfo.availableProcessors }} 核</span>
          </span>
        </div>
        <div class="jvm-meta-item">
          <span class="jvm-meta-label">时区与编码</span>
          <span class="jvm-meta-value mono-text">
            {{ jvmInfo.timezone }} · {{ jvmInfo.fileEncoding }}
          </span>
        </div>
      </div>

      <div v-if="jvmInfo.gcList?.length" class="jvm-gc-row">
        <span class="jvm-sub-label">GC 收集器</span>
        <div class="jvm-gc-pills">
          <span v-for="gc in jvmInfo.gcList" :key="gc.name" class="jvm-gc-pill">
            <span class="gc-name">{{ gc.name }}</span>
            <span class="gc-stat">{{ gc.collectionCount }} 次 · {{ gc.collectionTime }} ms</span>
          </span>
        </div>
      </div>

      <div v-if="jvmInfo.inputArguments?.length" class="jvm-args-box">
        <button type="button" class="jvm-args-toggle" @click="showJvmArgs = !showJvmArgs">
          <span>JVM 启动参数（{{ jvmInfo.inputArguments.length }} 项）</span>
          <el-icon class="jvm-args-arrow" :class="{ 'is-open': showJvmArgs }"><ArrowDown/></el-icon>
        </button>
        <div v-if="showJvmArgs" class="jvm-args-list">
          <code v-for="(arg, idx) in jvmInfo.inputArguments" :key="idx" class="jvm-arg-pill">{{ arg }}</code>
        </div>
      </div>
    </div>

    <div v-else class="jvm-empty">
      暂未获取到 JVM 运行信息，请点击右上角「刷新」重试
    </div>
  </section>
</template>

<script setup>
import {computed, onActivated, onMounted, ref, watch} from 'vue'
import {ElMessage} from 'element-plus'
import {ArrowDown, DocumentCopy, Refresh} from '@element-plus/icons-vue'
import * as http from '@/js/http.js'

const props = defineProps(['config', 'active'])

const jvmInfo = ref(null)
const jvmLoading = ref(false)
const showJvmArgs = ref(false)

const loadJvmInfo = () => {
  if (jvmLoading.value) {
    return
  }
  jvmLoading.value = true
  http.jvm()
      .then(res => {
        jvmInfo.value = res.data
      })
      .catch(() => {
        // 只读令牌无权访问等场景保持空态，不打断整个设置页
      })
      .finally(() => {
        jvmLoading.value = false
      })
}

const heapPercent = computed(() => {
  const used = jvmInfo.value?.heapUsed || 0
  const max = jvmInfo.value?.heapMax || 0
  if (max <= 0) {
    return 0
  }
  return Math.round((used / max) * 100)
})

const heapToneClass = computed(() => {
  if (heapPercent.value >= 85) {
    return 'is-danger'
  }
  if (heapPercent.value >= 70) {
    return 'is-warn'
  }
  return 'is-normal'
})

const formatBytes = (bytes) => {
  if (bytes === undefined || bytes === null || bytes < 0) {
    return '-'
  }
  if (bytes < 1024) {
    return `${bytes} B`
  }
  const units = ['KB', 'MB', 'GB', 'TB']
  let value = bytes / 1024
  let index = 0
  while (value >= 1024 && index < units.length - 1) {
    value /= 1024
    index++
  }
  return `${value.toFixed(value >= 100 ? 0 : value >= 10 ? 1 : 2)} ${units[index]}`
}

const formatUptime = (ms) => {
  if (ms === undefined || ms === null || ms < 0) {
    return '-'
  }
  const seconds = Math.floor(ms / 1000)
  const days = Math.floor(seconds / 86400)
  const hours = Math.floor((seconds % 86400) / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  if (days > 0) {
    return `${days} 天 ${hours} 小时`
  }
  if (hours > 0) {
    return `${hours} 小时 ${minutes} 分`
  }
  return `${minutes} 分 ${seconds % 60} 秒`
}

const formatStartTime = (ts) => {
  if (!ts) {
    return '-'
  }
  const d = new Date(ts)
  const pad = n => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

const copyDiagnosticInfo = async () => {
  if (!jvmInfo.value) {
    return
  }
  const info = jvmInfo.value
  const gcSummary = (info.gcList || [])
      .map(gc => `${gc.name}(${gc.collectionCount}次/${gc.collectionTime}ms)`)
      .join(', ')
  const lines = [
    `- **ANI-RSS**: v${props.config?.version || ''}${props.config?.buildInfo ? ` (${props.config.buildInfo})` : ''}`,
    `- **JDK**: ${info.javaVersion} (${info.javaVendor})`,
    `- **JVM**: ${info.vmName} (${info.vmVersion})`,
    `- **OS**: ${info.osName} ${info.osVersion} (${info.osArch}, ${info.availableProcessors} cores)`,
    `- **Heap**: ${formatBytes(info.heapUsed)} / ${formatBytes(info.heapMax)} (${heapPercent.value}%, committed ${formatBytes(info.heapCommitted)})`,
    `- **Non-Heap**: ${formatBytes(info.nonHeapUsed)} (committed ${formatBytes(info.nonHeapCommitted)})`,
    `- **Threads**: ${info.threadCount} (peak ${info.peakThreadCount}, daemon ${info.daemonThreadCount})`,
    `- **Uptime**: ${formatUptime(info.uptime)}`,
    gcSummary ? `- **GC**: ${gcSummary}` : ''
  ].filter(Boolean).join('\n')

  try {
    await navigator.clipboard.writeText(lines)
    ElMessage.success('已复制诊断信息')
  } catch {
    const textarea = document.createElement('textarea')
    textarea.value = lines
    document.body.appendChild(textarea)
    textarea.select()
    document.execCommand('copy')
    document.body.removeChild(textarea)
    ElMessage.success('已复制诊断信息')
  }
}

onMounted(loadJvmInfo)

watch(() => props.active, active => {
  if (active) {
    loadJvmInfo()
  }
})

onActivated(() => {
  if (props.active) {
    loadJvmInfo()
  }
})
</script>

<style scoped>
.jvm-section {
  width: 100%;
  margin-top: 4px;
  padding: 16px;
  border-radius: 14px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
  box-shadow: var(--el-box-shadow-light);
  box-sizing: border-box;
}

.jvm-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.jvm-heading h4 {
  margin: 0 0 3px;
  font-size: 14px;
  font-weight: 650;
  color: var(--el-text-color-primary);
}

.jvm-heading > div > span {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.jvm-header-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.jvm-header-actions .el-button {
  margin-left: 0;
}

.jvm-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.jvm-kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
}

.jvm-kpi-card {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 12px 13px;
  border-radius: 10px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
}

.jvm-kpi-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.jvm-kpi-label {
  font-size: 11.5px;
  font-weight: 550;
  color: var(--el-text-color-secondary);
}

.jvm-pct-pill {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 6px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 650;
  font-variant-numeric: tabular-nums;
}

.jvm-pct-pill.is-normal {
  color: var(--el-color-primary);
  background: color-mix(in srgb, var(--el-color-primary) 14%, transparent);
}

.jvm-pct-pill.is-warn {
  color: #f59e0b;
  background: rgba(245, 158, 11, 0.14);
}

.jvm-pct-pill.is-danger {
  color: #f87171;
  background: rgba(248, 113, 113, 0.15);
}

.jvm-kpi-value {
  font-size: 16px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--el-text-color-primary);
  line-height: 1.25;
}

.jvm-kpi-value.is-compact {
  font-size: 14.5px;
}

.jvm-kpi-total {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--el-text-color-secondary);
}

.jvm-progress-track {
  width: 100%;
  height: 4px;
  border-radius: 999px;
  background: var(--el-fill-color-light);
  overflow: hidden;
  margin-top: 2px;
}

.jvm-progress-fill {
  height: 100%;
  border-radius: 999px;
  transition: width 0.25s ease;
}

.jvm-progress-fill.is-normal {
  background: var(--el-color-primary);
}

.jvm-progress-fill.is-warn {
  background: #f59e0b;
}

.jvm-progress-fill.is-danger {
  background: #f87171;
}

.jvm-kpi-sub {
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  color: var(--el-text-color-secondary);
  line-height: 1.35;
}

.jvm-meta-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px 12px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
}

.jvm-meta-item {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.jvm-meta-label,
.jvm-sub-label {
  font-size: 11px;
  font-weight: 550;
  color: var(--el-text-color-secondary);
}

.jvm-meta-value {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12.5px;
  color: var(--el-text-color-primary);
  line-height: 1.4;
}

.jvm-meta-muted {
  font-size: 11.5px;
  color: var(--el-text-color-secondary);
}

.mono-text {
  font-family: "SFMono-Regular", "JetBrains Mono", Consolas, monospace;
}

.jvm-gc-row {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding: 11px 14px;
  border-radius: 10px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
}

.jvm-gc-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.jvm-gc-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 10px;
  border-radius: 8px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-lighter);
  font-size: 11.5px;
}

.gc-name {
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.gc-stat {
  font-variant-numeric: tabular-nums;
  color: var(--el-text-color-secondary);
}

.jvm-args-box {
  border-radius: 10px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
  overflow: hidden;
}

.jvm-args-toggle {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  border: none;
  background: transparent;
  color: var(--el-text-color-regular);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.jvm-args-toggle:hover {
  background: var(--el-fill-color-lighter);
  color: var(--el-text-color-primary);
}

.jvm-args-arrow {
  transition: transform 0.2s ease;
}

.jvm-args-arrow.is-open {
  transform: rotate(180deg);
}

.jvm-args-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 10px 14px 12px;
  border-top: 1px solid var(--el-border-color-lighter);
}

.jvm-arg-pill {
  padding: 3px 8px;
  border-radius: 6px;
  font-family: "SFMono-Regular", "JetBrains Mono", Consolas, monospace;
  font-size: 11px;
  color: var(--el-text-color-regular);
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-lighter);
  word-break: break-all;
}

.jvm-empty {
  padding: 18px 12px;
  text-align: center;
  font-size: 12.5px;
  color: var(--el-text-color-secondary);
}

.jvm-kpi-card.is-skeleton {
  gap: 8px;
}

.sk {
  border-radius: 6px;
  background: linear-gradient(
      90deg,
      var(--el-fill-color) 25%,
      var(--el-fill-color-light) 50%,
      var(--el-fill-color) 75%
  );
  background-size: 220% 100%;
  animation: jvm-shimmer 1.35s ease-in-out infinite;
}

.sk-label {
  width: 48px;
  height: 12px;
}

.sk-val {
  width: 92px;
  height: 18px;
}

.sk-sub {
  width: 72px;
  height: 11px;
}

@keyframes jvm-shimmer {
  0% {
    background-position: 100% 0;
  }
  100% {
    background-position: -100% 0;
  }
}

@media (max-width: 820px) {
  .jvm-kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 760px) {
  .jvm-meta-grid {
    grid-template-columns: 1fr;
  }
}
</style>
