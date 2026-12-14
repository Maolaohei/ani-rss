<template>
  <div class="plugin-page">
    <div v-if="needRestart" class="restart-banner">
      <div class="restart-banner-main">
        <el-icon class="restart-banner-icon">
          <WarningFilled/>
        </el-icon>
        <div>
          <div class="restart-banner-title">插件已变更，需要重启 ANI-RSS 后生效</div>
          <div class="restart-banner-desc">新安装、更新或卸载的插件将在服务重启后自动加载或移除。</div>
        </div>
      </div>
      <el-button
          :loading="restarting"
          icon="RefreshRight"
          size="small"
          type="warning"
          @click="confirmRestart">
        立即重启
      </el-button>
    </div>

    <div class="plugin-header">
      <div>
        <div class="plugin-title-row">
          <h3>插件市场</h3>
          <span v-if="currentAniVersion" class="ani-version-pill">ANI-RSS v{{ currentAniVersion }}</span>
          <span v-if="updateCount > 0" class="update-count-pill">{{ updateCount }} 个可更新</span>
        </div>
        <p class="plugin-subtitle">浏览官方与社区插件源，支持一键安装、版本检测与在线更新</p>
      </div>
      <div class="plugin-header-actions">
        <el-button
            :disabled="Boolean(operatingKey)"
            :loading="updatingAll"
            icon="Download"
            type="warning"
            @click="handleUpdateAll">
          一键更新全部<span v-if="updatableCount > 0">（{{ updatableCount }}）</span>
        </el-button>
        <el-upload
            :http-request="handleUpload"
            :show-file-list="false"
            accept=".jar">
          <el-button :loading="uploading" icon="Upload">上传插件</el-button>
        </el-upload>
        <el-button :loading="loading" icon="Refresh" @click="loadPlugins(true)">刷新</el-button>
      </div>
    </div>

    <div class="plugin-toolbar">
      <el-input
          v-model="keyword"
          clearable
          placeholder="搜索插件名称、作者或描述"
          prefix-icon="Search"
          class="plugin-search"/>
      <div class="plugin-chips">
        <el-check-tag
            v-for="chip in filterChips"
            :key="chip.value"
            :checked="activeFilter === chip.value"
            @change="activeFilter = chip.value">
          {{ chip.label }} {{ chip.count }}
        </el-check-tag>
      </div>
    </div>

    <div v-loading="loading" class="plugin-list">
      <el-empty v-if="!loading && filteredPlugins.length === 0" description="没有匹配的插件"/>
      <el-card
          v-for="item in filteredPlugins"
          :key="item.id || item.filename"
          class="plugin-card"
          shadow="never">
        <div class="plugin-card-main">
          <div class="plugin-card-head">
            <div class="plugin-name-row">
              <span class="plugin-name">{{ item.name || item.id }}</span>
              <el-tag v-if="item.type" size="small" effect="plain">{{ typeLabel(item.type) }}</el-tag>
              <el-tag v-if="item.installed" size="small" type="success">已安装</el-tag>
              <el-tag v-if="item.hasUpdate" size="small" type="warning">可更新</el-tag>
              <el-tag v-if="item.compatible === false" size="small" type="danger">版本不兼容</el-tag>
            </div>
            <span class="plugin-version">
              {{ item.installed ? `已安装 ${item.installedVersion || '未知'}` : '未安装' }}
              <template v-if="item.version"> · 最新 {{ item.version }}</template>
            </span>
          </div>
          <p class="plugin-desc">{{ item.description || '暂无简介' }}</p>
          <div class="plugin-meta">
            <span v-if="item.author">作者：{{ item.author }}</span>
            <span v-if="item.minVersion">要求 ANI-RSS ≥ {{ item.minVersion }}</span>
            <el-link
                v-if="resolveHomepage(item)"
                :href="resolveHomepage(item)"
                target="_blank"
                type="primary">
              项目主页
            </el-link>
          </div>
          <div v-if="item.tags?.length" class="plugin-tags">
            <el-tag v-for="tag in item.tags" :key="tag" size="small" effect="plain" type="info">{{ tag }}</el-tag>
          </div>
        </div>
        <div class="plugin-card-actions">
          <el-button
              v-if="!item.installed"
              :disabled="item.compatible === false || !canDownload(item) || Boolean(operatingKey)"
              :loading="operatingKey === `install:${item.filename}`"
              icon="Download"
              size="small"
              type="primary"
              @click="handleInstall(item)">
            安装
          </el-button>
          <el-button
              v-else-if="item.hasUpdate"
              :disabled="item.compatible === false || Boolean(operatingKey)"
              :loading="operatingKey === `install:${item.filename}`"
              icon="Refresh"
              size="small"
              type="warning"
              @click="handleInstall(item)">
            更新
          </el-button>
          <el-button
              v-if="item.installed"
              :disabled="Boolean(operatingKey)"
              :loading="operatingKey === `del:${item.filename}`"
              icon="Delete"
              size="small"
              type="danger"
              plain
              @click="handleDelete(item)">
            卸载
          </el-button>
        </div>
      </el-card>
    </div>
  </div>
</template>

<script setup>
import {computed, onMounted, ref} from "vue";
import {ElMessage, ElMessageBox} from "element-plus";
import {WarningFilled} from "@element-plus/icons-vue";
import {authorization} from "@/js/global.js";
import * as http from "@/js/http.js";

const loading = ref(true)
const uploading = ref(false)
const updatingAll = ref(false)
const restarting = ref(false)
const needRestart = ref(false)
const operatingKey = ref('')
const keyword = ref('')
const activeFilter = ref('all')
const currentAniVersion = ref('')
const sourceTags = ref([])
const pluginList = ref([])

const installedCount = computed(() => pluginList.value.filter(p => p.installed).length)
const updateCount = computed(() => pluginList.value.filter(p => p.hasUpdate).length)
const updatableCount = computed(() => pluginList.value.filter(p => p.installed && p.hasUpdate && p.compatible !== false).length)

const filterChips = computed(() => {
  const chips = [
    {label: '全部', value: 'all', count: pluginList.value.length},
    {label: '已安装', value: '__installed__', count: installedCount.value},
    {label: '可更新', value: '__update__', count: updateCount.value}
  ]
  for (const tag of sourceTags.value) {
    chips.push({
      label: tag,
      value: `tag:${tag}`,
      count: pluginList.value.filter(p => (p.tags || []).includes(tag)).length
    })
  }
  return chips
})

const filteredPlugins = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return pluginList.value.filter(item => {
    if (activeFilter.value === '__installed__' && !item.installed) {
      return false
    }
    if (activeFilter.value === '__update__' && !item.hasUpdate) {
      return false
    }
    if (activeFilter.value.startsWith('tag:')) {
      const tag = activeFilter.value.slice(4)
      if (!(item.tags || []).includes(tag)) {
        return false
      }
    }
    if (!q) {
      return true
    }
    return [item.name, item.description, item.author, item.id, item.filename]
        .filter(Boolean)
        .some(text => String(text).toLowerCase().includes(q))
  })
})

const canDownload = item => Boolean(item.owner && item.repo && item.filename)

const resolveHomepage = item => {
  if (item.homepage) {
    return item.homepage
  }
  if (item.owner && item.repo) {
    return `https://github.com/${item.owner}/${item.repo}`
  }
  return ''
}

const typeLabelMap = {
  download: '下载器',
  webui: 'WebUI',
  notification: '通知'
}

const typeLabel = type => typeLabelMap[String(type || '').toLowerCase()] || type

const loadPlugins = (refresh = false) => {
  loading.value = true
  http.plugins(refresh)
      .then(res => {
        const data = res.data || {}
        sourceTags.value = Array.isArray(data.tags) ? data.tags : []
        pluginList.value = Array.isArray(data.plugins) ? data.plugins : []
        currentAniVersion.value = data.currentAniVersion || ''
      })
      .finally(() => {
        loading.value = false
      })
}

const handleUpload = options => {
  const file = options?.file
  if (!file) {
    return
  }
  uploading.value = true
  const formData = new FormData()
  formData.append('file', file)
  http.uploadPlugin(formData)
      .then(res => {
        if (res.code === 200) {
          needRestart.value = true
          ElMessage.success(res.message || '插件上传成功，请重启 ANI-RSS 后生效')
          loadPlugins(false)
          return
        }
        ElMessage.error(res.message || '插件上传失败')
      })
      .finally(() => {
        uploading.value = false
      })
}

const doInstall = item => {
  operatingKey.value = `install:${item.filename}`
  http.installPlugin(item)
      .then(res => {
        needRestart.value = true
        ElMessage.success(res.message || '插件安装/更新成功，请重启 ANI-RSS 后生效')
        loadPlugins(false)
      })
      .finally(() => {
        operatingKey.value = ''
      })
}

const handleInstall = item => {
  if (String(item.type || '').toLowerCase() === 'webui') {
    const otherWebUI = pluginList.value.find(
        p => p.installed && String(p.type || '').toLowerCase() === 'webui' && p.filename !== item.filename
    )
    if (otherWebUI) {
      ElMessageBox.confirm(
          `当前已安装其他 WebUI 插件「${otherWebUI.name}」，安装「${item.name}」将自动替换旧的 WebUI 插件，重启后生效。是否继续？`,
          '替换 WebUI 插件',
          {confirmButtonText: '继续替换', cancelButtonText: '取消', type: 'warning'}
      ).then(() => doInstall(item)).catch(() => {})
      return
    }
  }
  doInstall(item)
}

const handleUpdateAll = () => {
  updatingAll.value = true
  http.updateAllPlugins()
      .then(res => {
        const updated = Array.isArray(res.data) ? res.data : []
        if (updated.length > 0) {
          needRestart.value = true
        }
        ElMessage.success(res.message || '插件更新完成，请重启 ANI-RSS 后生效')
        loadPlugins(false)
      })
      .finally(() => {
        updatingAll.value = false
      })
}

const handleDelete = item => {
  const isWebUI = String(item.type || '').toLowerCase() === 'webui'
  const confirmText = isWebUI
      ? `确定卸载 WebUI 插件「${item.name}」（${item.filename}）吗？卸载并重启 ANI-RSS 后将恢复默认内置界面。`
      : `确定卸载插件「${item.name}」（${item.filename}）吗？卸载后需重启 ANI-RSS 生效。`
  ElMessageBox.confirm(confirmText, '卸载插件', {
    confirmButtonText: '确认卸载',
    cancelButtonText: '取消',
    type: 'warning'
  }).then(() => {
    operatingKey.value = `del:${item.filename}`
    return http.deletePlugin(item.filename)
        .then(res => {
          needRestart.value = true
          ElMessage.success(res.message || '插件已卸载，请重启 ANI-RSS 后生效')
          loadPlugins(false)
        })
        .finally(() => {
          operatingKey.value = ''
        })
  }).catch(() => {})
}

const confirmRestart = () => {
  ElMessageBox.confirm(
      '立即重启 ANI-RSS 以加载最新插件变更？重启期间页面将短暂断开。',
      '重启服务',
      {confirmButtonText: '立即重启', cancelButtonText: '稍后手动重启', type: 'warning'}
  ).then(() => {
    restarting.value = true
    return http.stop(0)
        .then(res => {
          ElMessage.success(res.message || '正在重启服务...')
          setTimeout(() => {
            authorization.value = ''
            location.reload()
          }, 5000)
        })
        .finally(() => {
          restarting.value = false
        })
  }).catch(() => {})
}

onMounted(() => {
  loadPlugins(false)
})
</script>

<style scoped>
.plugin-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
  width: 100%;
}

.restart-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border: 1px solid var(--el-color-warning-light-5);
  border-radius: 8px;
  background: var(--el-color-warning-light-9);
}

.restart-banner-main {
  display: flex;
  align-items: center;
  gap: 10px;
}

.restart-banner-icon {
  color: var(--el-color-warning);
  font-size: 20px;
}

.restart-banner-title {
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.restart-banner-desc {
  margin-top: 2px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.plugin-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.plugin-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.plugin-title-row h3 {
  margin: 0;
  font-size: 20px;
}

.plugin-subtitle {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.ani-version-pill,
.update-count-pill {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 12px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-secondary);
}

.update-count-pill {
  color: var(--el-color-warning);
  background: var(--el-color-warning-light-9);
}

.plugin-header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.plugin-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.plugin-search {
  width: min(320px, 100%);
}

.plugin-chips {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.plugin-list {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 14px;
  min-height: 120px;
}

.plugin-card {
  border-radius: 10px;
}

.plugin-card :deep(.el-card__body) {
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 14px;
  height: 100%;
  box-sizing: border-box;
}

.plugin-card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.plugin-name-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.plugin-name {
  font-size: 16px;
  font-weight: 600;
}

.plugin-version {
  flex-shrink: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.plugin-desc {
  margin: 8px 0 0;
  min-height: 38px;
  font-size: 13px;
  line-height: 1.5;
  color: var(--el-text-color-regular);
}

.plugin-meta {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 8px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.plugin-tags {
  display: flex;
  gap: 6px;
  margin-top: 8px;
  flex-wrap: wrap;
}

.plugin-card-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

@media (max-width: 700px) {
  .plugin-list {
    grid-template-columns: 1fr;
  }
}
</style>
