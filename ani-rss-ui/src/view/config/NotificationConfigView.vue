<template>
  <el-dialog v-model="dialogVisible" center title="修改通知">
    <el-scrollbar :always="true" class="notification-config-scrollbar">
      <SettingsItem label="通知类型">
        <el-select v-model="selectedChannel">
          <el-option v-for="it in channelOptions"
                     :key="it.value"
                     :label="it.label"
                     :value="it.value"
          />
        </el-select>
      </SettingsItem>
      <SettingsItem label="备注">
        <el-input v-model="notificationConfig['comment']" placeholder="无备注"/>
      </SettingsItem>
      <SettingsItem label="通知状态">
        <el-checkbox-group v-model:model-value="notificationConfig['statusList']">
          <el-checkbox label="开始下载" value="DOWNLOAD_START"/>
          <el-checkbox label="下载完成" value="DOWNLOAD_END"/>
          <el-checkbox label="缺集" value="OMIT"/>
          <el-checkbox label="错误" value="ERROR"/>
          <el-checkbox label="订阅完结" value="COMPLETED"/>
          <el-checkbox label="摸鱼检测" value="PROCRASTINATING"/>
          <el-checkbox label="系统通知" value="SYSTEM"/>
        </el-checkbox-group>
      </SettingsItem>
      <EmbyRefreshNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <MailNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <ServerChanNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <BarkNotificationView v-model:config="props.config" v-model:notification-config="notificationConfig"/>
      <TelegramNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <WebhookNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <AstrBotNotificationView v-model:notification-config="notificationConfig"/>
      <SystemNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <ShellNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <FileMoveNotificationView v-model:notification-config="notificationConfig" v-model:config="props.config"/>
      <OpenListUploadNotificationView v-model:config="props.config" v-model:notification-config="notificationConfig"/>
      <ExtraChannelsNotificationView v-model:config="props.config" v-model:notification-config="notificationConfig"/>
      <PluginNotificationView :notification-config="notificationConfig" :plugin="currentPlugin"/>
      <SettingsItem label="顺序">
        <div>
          <el-input-number
              v-model="notificationConfig['sort']"
              class="notification-input-width"
          />
        </div>
      </SettingsItem>
      <SettingsItem label="重试">
        <el-input-number
            :min="0"
            :max="100"
            v-model="notificationConfig['retry']"
            class="notification-input-width"
        />
      </SettingsItem>
      <SettingsItem label="开启">
        <el-switch v-model="notificationConfig['enable']"/>
      </SettingsItem>
    </el-scrollbar>
    <div class="flex notification-config-footer">
      <el-button bg text @click="messageTest" icon="Odometer" :loading="messageTestLoading">测试
      </el-button>
      <el-button @click="dialogVisible = false" text bg icon="Check" type="primary">确定
      </el-button>
    </div>
  </el-dialog>
</template>

<script setup>
import SettingsItem from "@/view/custom/SettingsItem.vue";
import {computed, onMounted, ref} from "vue";
import EmbyRefreshNotificationView from "./notification/EmbyRefreshNotificationView.vue";
import MailNotificationView from "./notification/MailNotificationView.vue";
import ServerChanNotificationView from "./notification/ServerChanNotificationView.vue";
import TelegramNotificationView from "./notification/TelegramNotificationView.vue";
import WebhookNotificationView from "./notification/WebhookNotificationView.vue";
import ShellNotificationView from "./notification/ShellNotificationView.vue";
import SystemNotificationView from "./notification/SystemNotificationView.vue";
import {notificationTypeList} from "@/js/notification-type.js";
import {ElMessage} from "element-plus";
import FileMoveNotificationView from "./notification/FileMoveNotificationView.vue";
import OpenListUploadNotificationView from "./notification/OpenListUploadNotificationView.vue";
import {testNotification} from "@/js/http.js";
import BarkNotificationView from "./notification/BarkNotificationView.vue";
import AstrBotNotificationView from "./notification/AstrBotNotificationView.vue";
import ExtraChannelsNotificationView from "./notification/ExtraChannelsNotificationView.vue";
import PluginNotificationView from "./notification/PluginNotificationView.vue";
import {notificationPlugins} from "@/js/http.js";


let notificationConfig = ref({
  "comment": "无备注",
  "notificationTemplate": "${notification}",
  "notificationType": "TELEGRAM",
  "mailSMTPHost": "smtp.qq.com",
  "mailSMTPPort": 465,
  "mailFrom": "",
  "mailPassword": "",
  "mailSSLEnable": true,
  "mailTLSEnable": false,
  "mailAddressee": "",
  "mailImage": true,
  "serverChanType": "SERVER_CHAN",
  "serverChanSendKey": "",
  "serverChan3ApiUrl": "",
  "serverChanTitleAction": true,
  "telegramBotToken": "",
  "telegramChatId": "",
  "telegramTopicId": -1,
  "telegramApiHost": "https://api.telegram.org",
  "telegramImage": true,
  "telegramFormat": "",
  "webHookMethod": "POST",
  "webHookUrl": "",
  "webHookBody": "",
  // 与后端默认配置保持一致，切换通知类型时可直接填写 AstrBot 配置。
  "astrBotHost": "http://127.0.0.1:6185",
  "astrBotApiKey": "",
  "astrBotUmo": "",
  "astrBotImage": true,
  "embyRefresh": false,
  "embyApiKey": "",
  "embyRefreshViewIds": [],
  "embyDelayed": 0,
  "statusList": [
    "DOWNLOAD_START",
    "OMIT",
    "ERROR"
  ],
  "pluginName": "",
  "pluginParams": {}
})

const pluginList = ref([])

const channelOptions = computed(() => {
  const builtIn = notificationTypeList
      .filter(it => it.name !== 'PLUGIN')
      .map(it => ({label: it.label, value: it.name}))
  const plugins = pluginList.value.map(p => ({
    label: `${p.name || p.id}（插件）`,
    value: `PLUGIN:${p.id}`
  }))
  return [...builtIn, ...plugins]
})

const currentPlugin = computed(() => {
  if (notificationConfig.value['notificationType'] !== 'PLUGIN') {
    return null
  }
  return pluginList.value.find(p => p.id === notificationConfig.value['pluginName']) || null
})

const selectedChannel = computed({
  get: () => {
    if (notificationConfig.value['notificationType'] === 'PLUGIN') {
      return `PLUGIN:${notificationConfig.value['pluginName'] || ''}`
    }
    return notificationConfig.value['notificationType']
  },
  set: value => {
    if (typeof value === 'string' && value.startsWith('PLUGIN:')) {
      notificationConfig.value['notificationType'] = 'PLUGIN'
      notificationConfig.value['pluginName'] = value.slice(7)
      if (!notificationConfig.value['pluginParams'] || typeof notificationConfig.value['pluginParams'] !== 'object') {
        notificationConfig.value['pluginParams'] = {}
      }
      return
    }
    notificationConfig.value['notificationType'] = value
    notificationConfig.value['pluginName'] = ''
  }
})

const messageTestLoading = ref(false)

const messageTest = () => {
  messageTestLoading.value = true

  let config = JSON.parse(JSON.stringify(notificationConfig.value))
  config.embyDelayed = 0

  testNotification(config)
      .then(res => {
        ElMessage.success(res.message)
      })
      .finally(() => {
        messageTestLoading.value = false
      })
}

let dialogVisible = ref(false)

let props = defineProps(['config'])

onMounted(() => {
  notificationPlugins()
      .then(res => {
        if (Array.isArray(res.data)) {
          pluginList.value = res.data
        }
      })
      .catch(() => {})
})

let show = (newNotificationConfig) => {
  notificationConfig.value = newNotificationConfig
  dialogVisible.value = true
}

defineExpose({
  show
})

</script>

<style scoped>
.notification-config-scrollbar {
  height: 530px;
  padding: 15px;
}

.notification-config-footer {
  justify-content: space-between;
  width: 100%;
  margin-top: 8px;
}
</style>
