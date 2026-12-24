<template>
  <ThemeDialogView ref="themeDialogRef" v-model="selectedTheme"/>

  <el-dialog v-model="jsDialogVisible" align-center center title="自定义JS" width="800">
    <el-input v-model:model-value="props.config['customJs']" :rows="6"
              type="textarea"/>
    <div class="flex justify-end full-width mt-8">
      <el-link type="primary" href="https://github.com/wushuo894/ani-rss-themes"
               target="_blank">更多CSS
      </el-link>
    </div>
    <div class="flex justify-end full-width mt-8">
      <el-button bg icon="Close" text @click="jsDialogVisible = false">关闭</el-button>
    </div>
  </el-dialog>
  <el-dialog v-model="cssDialogVisible" align-center center title="自定义CSS" width="800">
    <el-input v-model:model-value="props.config['customCss']" :rows="6"
              type="textarea"/>
    <div class="flex justify-end full-width mt-8">
      <el-button bg icon="Close" text @click="cssDialogVisible = false">关闭</el-button>
    </div>
  </el-dialog>
  <el-alert
      class="page-alert"
      type="warning"
      show-icon
      :closable="false"
      title="下面「外观 / 主题色 / 订阅布局 / 启动页 / 最大内容宽度 / 显示项」属于本机偏好，改动立即生效并只保存在当前浏览器，不受「保存」影响，也不会被导出设置带走；只有「排序」是服务端配置。"
  />
  <SettingsItem label="外观">
    <el-radio-group v-model="store">
      <el-radio-button label="自动" value="auto">
        <template #default>
          <el-icon>
            <Adjust/>
          </el-icon>
        </template>
      </el-radio-button>
      <el-radio-button label="浅色" value="light">
        <el-icon>
          <Sun/>
        </el-icon>
      </el-radio-button>
      <el-radio-button label="深色" value="dark">
        <el-icon>
          <Moon/>
        </el-icon>
      </el-radio-button>
    </el-radio-group>
  </SettingsItem>
  <SettingsItem label="主题色">
    <el-color-picker v-model="color" :predefine="predefineColors"
                     @blur="colorChange(color)"
                     @change="colorChange(color)"
                     @active-change="colorChange"/>
  </SettingsItem>
  <SettingsItem label="排序">
    <div>
      <el-select v-model="props.config['sortType']" class="width-150">
        <el-option value="SCORE" label="评分"/>
        <el-option value="PINYIN" label="拼音"/>
        <el-option value="DOWNLOAD_TIME" label="更新时间"/>
      </el-select>
      <br>
      <el-text class="mx-1" size="small" type="info">
        该项为服务端配置，需要点「保存」后生效
      </el-text>
    </div>
  </SettingsItem>
  <SettingsItem label="订阅布局">
    <el-select v-model="subscriptionViewMode" class="width-150">
      <el-option label="封面" value="cover"/>
      <el-option label="卡片" value="card"/>
    </el-select>
  </SettingsItem>
  <SettingsItem label="点击封面">
    <el-select v-model="coverClickAction" class="width-150">
      <el-option label="编辑订阅" value="edit"/>
      <el-option label="视频列表" value="playlist"/>
      <el-option label="编辑封面" value="cover"/>
    </el-select>
  </SettingsItem>
  <SettingsItem label="启动页">
    <el-select v-model="startupPage" class="width-150">
      <el-option label="首页" value="/home"/>
      <el-option label="订阅页" value="/subscriptions"/>
    </el-select>
  </SettingsItem>
  <SettingsItem label="最大内容宽度">
    <div>
      <el-input-number v-model="maxContentWidth"
                       :min="1200">
        <template #suffix>
          <span>px</span>
        </template>
      </el-input-number>
      <br>
      <el-text class="mx-1" size="small" type="info">
        最小 1200px；填更小的值也会被抬到 1200
      </el-text>
    </div>
  </SettingsItem>
  <SettingsItem label="其他">
    <el-checkbox v-model="showScore" label="显示评分"/>
    <el-checkbox v-model="showWeek" label="按星期展示"/>
    <el-checkbox v-model="showPlaylist" label="显示视频列表"/>
    <el-checkbox v-model="showLastDownloadTime" label="显示更新时间"/>
  </SettingsItem>
  <SettingsItem label="自定义">
    <el-button bg @click="jsDialogVisible = true">
      <template #icon>
        <Js/>
      </template>
      JavaScript
    </el-button>
    <el-button bg @click="cssDialogVisible = true">
      <template #icon>
        <Css3Alt/>
      </template>
      CSS
    </el-button>
  </SettingsItem>
  <SettingsItem label="在线主题">
    <div class="online-theme-bar">
      <div class="online-theme-info">
        <span class="online-theme-icon">
          <el-icon><Brush/></el-icon>
        </span>
        <div class="online-theme-copy">
          <div class="online-theme-head">
            <span class="online-theme-title">在线主题</span>
            <span class="online-theme-current" :class="{ 'is-custom': Boolean(selectedTheme.url) }">
              {{ selectedTheme.name || '默认' }}
            </span>
            <a
                v-if="selectedTheme.author"
                class="online-theme-author"
                :href="`https://github.com/${encodeURIComponent(selectedTheme.author)}`"
                target="_blank"
                rel="noopener noreferrer">
              @{{ selectedTheme.author }}
            </a>
            <span
                v-for="tag in (selectedTheme.tags || []).slice(0, 3)"
                :key="tag"
                class="online-theme-tag">
              {{ tag }}
            </span>
          </div>
          <div class="online-theme-desc">
            {{ selectedTheme.url ? (selectedTheme.description || selectedTheme.url) : '当前使用 ANI-RSS 默认外观，可选择在线社区主题一键切换' }}
          </div>
        </div>
      </div>
      <div class="online-theme-actions">
        <el-button v-if="selectedTheme.url" text size="small" @click="resetTheme">
          恢复默认
        </el-button>
        <el-button type="primary" plain size="small" @click="themeDialogRef?.show()">
          选择主题
        </el-button>
      </div>
    </div>
  </SettingsItem>
  <SettingsItem label="WebUI">
    <UploadView url="api/webui/upload" :callback="callback" :extensions="['zip']">
      <el-button bg icon="Upload">选择文件并上传</el-button>
    </UploadView>
  </SettingsItem>
</template>

<script setup>
import {computed, ref} from "vue";
import {Adjust, Css3Alt, Js, Moon, Sun} from "@vicons/fa";
import {Brush} from "@element-plus/icons-vue";
import {
  applyThemeUrl,
  color,
  colorChange,
  coverClickAction,
  maxContentWidth,
  showLastDownloadTime,
  showPlaylist,
  showScore,
  showWeek,
  startupPage,
  store,
  subscriptionViewMode
} from "@/js/global.js";
import {ElMessage} from "element-plus";
import UploadView from "@/view/custom/UploadView.vue";
import ThemeDialogView from "@/view/config/basic/ThemeDialogView.vue";
import SettingsItem from "@/view/custom/SettingsItem.vue";

let predefineColors = ref([
  '#409eff', '#109D58', '#BF3545', '#CB7574',
  '#9AAEC7', '#2EC5B6', '#1C1C1C', '#F7B1A9',
  '#B18874', '#E9BA86', '#F68F6C', '#F0458B',
  '#C35653', '#40494E', '#6F0000', '#8D3647',
  '#E6C5D0', '#2377B3', '#49312D', '#7C9AB6',
  '#A5B18D', '#E8662A', '#AB5D50'
])

let jsDialogVisible = ref(false)
let cssDialogVisible = ref(false)
let themeDialogRef = ref()

const defaultTheme = () => ({
  name: '默认',
  author: '',
  description: '',
  url: '',
  tags: [],
  t: 0
})

const selectedTheme = computed({
  get: () => props.config?.theme || defaultTheme(),
  set: value => {
    const nextTheme = value || defaultTheme()
    if (props.config) {
      props.config.theme = nextTheme
    }
    applyThemeUrl(nextTheme.url, nextTheme.t)
  }
})

const resetTheme = () => {
  selectedTheme.value = defaultTheme()
}

let callback = res => {
  let {code, message} = res
  if (code === 200) {
    ElMessage.success(message)
    return
  }
  ElMessage.error(message)
}

let props = defineProps(['config'])
</script>

<style scoped>
.justify-end {
  justify-content: end;
}

.mt-8 {
  margin-top: 8px;
}

.online-theme-bar {
  margin-top: 14px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--app-border);
  background: var(--el-fill-color-lighter);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.online-theme-info {
  min-width: 0;
  flex: 1;
  display: flex;
  align-items: center;
  gap: 12px;
}

.online-theme-icon {
  width: 34px;
  height: 34px;
  flex-shrink: 0;
  border-radius: 9px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 16px;
  color: var(--el-color-primary);
  background: color-mix(in srgb, var(--el-color-primary) 14%, transparent);
}

.online-theme-copy {
  min-width: 0;
  flex: 1;
}

.online-theme-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.online-theme-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.online-theme-current {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  color: var(--el-text-color-regular);
  background: var(--el-fill-color);
}

.online-theme-current.is-custom {
  color: var(--el-color-primary);
  background: color-mix(in srgb, var(--el-color-primary) 15%, transparent);
}

.online-theme-author {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  text-decoration: none;
  transition: color 0.16s ease;
}

.online-theme-author:hover {
  color: var(--el-color-primary);
  text-decoration: underline;
  text-underline-offset: 2px;
}

.online-theme-tag {
  display: inline-flex;
  align-items: center;
  height: 19px;
  padding: 0 6px;
  border-radius: 6px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color-light);
}

.online-theme-desc {
  margin-top: 3px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.online-theme-actions {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

@media (max-width: 640px) {
  .online-theme-bar {
    flex-direction: column;
    align-items: stretch;
  }

  .online-theme-actions {
    justify-content: flex-end;
  }
}
</style>
