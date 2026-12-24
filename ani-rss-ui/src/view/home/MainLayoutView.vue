<template>
  <div class="app-shell" :class="{ 'is-play-detail': isPlayDetail }">
    <aside class="app-nav">
      <div class="app-brand">
        <img class="app-logo" src="/icon.svg" alt="ANI-RSS">
        <span>ANI-RSS</span>
      </div>
      <el-menu
          :default-active="activeMenu"
          :ellipsis="false"
          class="app-menu"
          router>
        <el-menu-item index="/home">
          <el-icon>
            <House/>
          </el-icon>
          <span>首页</span>
        </el-menu-item>
        <el-menu-item index="/subscriptions">
          <el-icon>
            <Collection/>
          </el-icon>
          <span>订阅</span>
        </el-menu-item>
        <el-menu-item index="/downloads">
          <el-icon>
            <Download/>
          </el-icon>
          <span>任务</span>
        </el-menu-item>
        <el-menu-item index="/library">
          <el-icon>
            <VideoCamera/>
          </el-icon>
          <span>媒体库</span>
        </el-menu-item>
        <el-menu-item index="/tools">
          <el-icon>
            <Tools/>
          </el-icon>
          <span>工具</span>
        </el-menu-item>
        <el-menu-item index="/logs">
          <el-icon>
            <Tickets/>
          </el-icon>
          <span>日志</span>
        </el-menu-item>
        <el-menu-item index="/settings">
          <el-icon>
            <Setting/>
          </el-icon>
          <span>设置</span>
        </el-menu-item>
      </el-menu>
    </aside>
    <main class="app-main" :class="{ 'is-scrollable': isPlayDetail }">
      <RouterView v-slot="{ Component }">
        <KeepAlive exclude="PlayDetailView">
          <component :is="Component"/>
        </KeepAlive>
      </RouterView>
    </main>
    <!-- 全局 RSS 刷新进度浮标（复用 /api/rssJobStatus，仅在刷新中展示） -->
    <div v-if="rssStatus.running" class="global-rss-pill" role="status" aria-live="polite">
      <span class="global-rss-dot"/>
      <span class="global-rss-label">RSS 刷新中</span>
      <span v-if="rssStatus.subscriptionTotal > 0" class="global-rss-count">
        {{ rssStatus.subscriptionCompleted }}/{{ rssStatus.subscriptionTotal }}
      </span>
      <span class="global-rss-bar">
        <span class="global-rss-bar-fill"
              :class="{'is-indeterminate': rssStatus.subscriptionTotal <= 0}"
              :style="rssStatus.subscriptionTotal > 0 ? {width: `${rssPercent}%`} : undefined"/>
      </span>
    </div>
    <!-- 登录后提示默认凭据，允许稍后处理，也可直接进入登录设置。 -->
    <el-dialog v-model="defaultLoginDialogVisible" title="请修改默认登录信息"
               width="min(440px, calc(100vw - 32px))" :close-on-click-modal="false">
      <p class="default-login-message">
        当前仍在使用默认用户名和密码，请及时前往「设置 → 登录设置」修改，并保存设置。
      </p>
      <el-checkbox v-model="hideDefaultLoginReminder" class="default-login-preference">
        不再提醒
      </el-checkbox>
      <template #footer>
        <el-button @click="defaultLoginDialogVisible = false">稍后再说</el-button>
        <el-button type="primary" @click="openLoginSettings">立即修改</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import {computed, onMounted, onUnmounted, ref} from "vue";
import {useLocalStorage} from "@vueuse/core";
import {RouterView, useRoute, useRouter} from "vue-router";
import {Collection, Download, House, Setting, Tickets, Tools, VideoCamera} from "@element-plus/icons-vue";
import {initLayout} from "@/js/global.js";
import * as http from "@/js/http.js";
import {rssPercent, rssStatus, startRssStatusPolling, stopRssStatusPolling} from "@/js/rss-status.js";

const route = useRoute()
const router = useRouter()
const isPlayDetail = computed(() => route.path.startsWith('/play/'))
const activeMenu = computed(() => isPlayDetail.value ? '/subscriptions' : route.path)
const defaultLoginDialogVisible = ref(false)
// 在当前浏览器持久化提醒偏好，刷新页面或重新登录后仍然生效。
const hideDefaultLoginReminder = useLocalStorage('hide-default-login-reminder', false)

/**
 * 未选择“不再提醒”时读取后端判断，页面内切换路由时不重复弹窗。
 */
const checkDefaultLogin = async () => {
  if (hideDefaultLoginReminder.value) {
    return
  }
  try {
    const res = await http.config()
    // 请求期间其他标签页也可能更新提醒偏好，展示前再次判断。
    defaultLoginDialogVisible.value = !hideDefaultLoginReminder.value && res.data?.login?.isDefault === true
  } catch {
    // 请求错误由接口层统一提示，避免影响主页面的正常展示。
  }
}

/**
 * 关闭提醒并定位到登录设置页签，复用现有账号密码修改及保存流程。
 */
const openLoginSettings = () => {
  defaultLoginDialogVisible.value = false
  router.push({path: '/settings', query: {tab: 'login'}})
}

onMounted(() => {
  initLayout()
  checkDefaultLogin()
  startRssStatusPolling()
})

onUnmounted(() => {
  stopRssStatusPolling()
})
</script>

<style scoped>
.default-login-message {
  margin: 0;
  line-height: 1.8;
  color: var(--el-text-color-regular);
}

.default-login-preference {
  margin-top: 12px;
}

.app-shell {
  width: 100%;
  height: 100%;
  display: flex;
}

.app-nav {
  /* 侧边栏需要容纳「字幕匹配」等四字菜单项：过窄时四字项会被挤压/换行，
     与两字项混排显得参差。这里给足宽度并收紧左右外边距，让四字与两字项左对齐、整齐美观。 */
  width: 168px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: var(--el-bg-color);
}

.app-brand {
  height: 80px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  color: var(--el-text-color-primary);
  font-size: 13px;
  font-weight: 600;
}

.app-logo {
  width: 34px;
  height: 34px;
}

.app-menu {
  flex: 1;
  border: 0;
  background: none;
}

.app-menu :deep(.el-menu-item) {
  height: 46px;
  margin: 8px 10px;
  border-radius: 8px;
  border: none !important;
  white-space: nowrap;
}

.app-menu :deep(.el-menu-item.is-active) {
  background-color: var(--el-menu-hover-bg-color);
}

.app-main {
  flex: 1;
  min-width: 0;
  height: 100%;
  overflow: hidden;
}

.app-main.is-scrollable {
  overflow-y: auto;
  overflow-x: hidden;
}

.app-shell.is-play-detail .app-nav {
  background: color-mix(in srgb, var(--el-bg-color) 62%, transparent);
}

.global-rss-pill {
  position: fixed;
  top: 14px;
  right: 18px;
  z-index: 30;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 7px 12px;
  border-radius: 999px;
  border: 1px solid var(--el-color-primary-light-7);
  background: var(--el-bg-color-overlay);
  color: var(--el-text-color-primary);
  font-size: 12px;
  box-shadow: var(--el-box-shadow-light);
  pointer-events: none;
}

.global-rss-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--el-color-primary);
  animation: rss-pulse 1.2s ease-in-out infinite;
}

.global-rss-label {
  font-weight: 600;
}

.global-rss-count {
  color: var(--el-text-color-secondary);
  font-variant-numeric: tabular-nums;
}

.global-rss-bar {
  width: 56px;
  height: 4px;
  border-radius: 999px;
  overflow: hidden;
  background: var(--el-fill-color);
}

.global-rss-bar-fill {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--el-color-primary);
  transition: width 0.3s ease;
}

.global-rss-bar-fill.is-indeterminate {
  width: 40%;
  animation: rss-slide 1.2s ease-in-out infinite alternate;
}

@keyframes rss-pulse {
  0%, 100% { opacity: 0.45; }
  50% { opacity: 1; }
}

@keyframes rss-slide {
  from { transform: translateX(-30%); }
  to { transform: translateX(180%); }
}

@media (max-width: 800px) {
  .app-shell {
    display: block;
    padding-bottom: calc(58px + env(safe-area-inset-bottom, 0px));
  }

  .app-nav {
    position: fixed;
    left: 0;
    bottom: 0;
    z-index: 10;
    width: 100%;
    padding-bottom: env(safe-area-inset-bottom, 0px);
    border-top: 1px solid var(--el-border-color-light);
  }

  .app-brand {
    display: none;
  }

  .app-menu {
    flex: none;
    height: 58px;
    display: flex;
    justify-content: flex-start;
    gap: 2px;
    padding: 4px 8px;
    box-sizing: border-box;
    /* 导航项已增至 9 个，窄屏改为横向滚动而不是强行均分（均分会把文字挤没） */
    overflow-x: auto;
    overflow-y: hidden;
    -webkit-overflow-scrolling: touch;
    scrollbar-width: none;
  }

  .app-menu::-webkit-scrollbar {
    display: none;
  }

  .app-menu :deep(.el-menu-item) {
    flex: 0 0 auto;
    min-width: 56px;
    height: 50px;
    line-height: 1;
    display: flex;
    flex-direction: column;
    justify-content: center;
    gap: 4px;
    margin: 0;
    padding: 0 4px !important;
    transition: color var(--el-transition-duration), background-color var(--el-transition-duration);
  }

  .app-menu :deep(.el-menu-item .el-icon) {
    margin: 0;
  }

  .app-menu :deep(.el-menu-item span) {
    font-size: 12px;
  }

  .app-main {
    height: 100%;
  }
}
</style>
