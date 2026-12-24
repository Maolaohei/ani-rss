<template>
  <SettingsItem label="用户名">
    <el-input v-model:model-value="props.config.login.username" autocomplete="new-password">
      <template #prefix>
        <el-icon class="el-input__icon">
          <User/>
        </el-icon>
      </template>
    </el-input>
  </SettingsItem>
  <SettingsItem label="密码">
    <el-input v-model:model-value="props.config.login.password" autocomplete="new-password">
      <template #prefix>
        <el-icon class="el-input__icon">
          <Key/>
        </el-icon>
      </template>
    </el-input>
  </SettingsItem>
  <SettingsItem label="登录有效">
    <el-input-number v-model:model-value="props.config.loginEffectiveHours" :min="0">
      <template #suffix>
        <span>小时</span>
      </template>
    </el-input-number>
  </SettingsItem>
  <SettingsItem label="其他">
    <el-checkbox v-model="props.config['multiLoginForbidden']" label="禁止多端登录"/>
    <el-checkbox v-model="props.config.innerIP" label="禁止公网访问"/>
    <el-checkbox v-model="props.config.verifyLoginIp" label="如果IP发生改变登录将失效"/>
    <el-checkbox v-model="props.config.limitLoginAttempts" label="限制尝试次数"/>
    <el-checkbox v-model="props.config.allowCors" label="允许跨域"/>
    <el-input
        v-if="props.config.allowCors"
        v-model="props.config.corsOrigins"
        class="full-width margin-top-4"
        placeholder="跨域白名单 Origin（逗号分隔），如 https://a.example.com,https://b.example.com"/>
  </SettingsItem>
  <SettingsItem label="IP白名单">
    <div class="full-width">
      <div>
        <el-switch v-model:model-value="config['ipWhitelist']"/>
      </div>
      <div class="full-width">
        <el-input class="full-width" type="textarea"
                  :autosize="{ minRows: 2}"
                  :disabled="!config['ipWhitelist']"
                  :placeholder="'127.0.0.1\n192.168.1.0/24'" v-model:model-value="config['ipWhitelistStr']"/>
        <br>
        <el-text class="mx-1" size="small">
          对IP白名单跳过身份验证, 换行可填写多个
        </el-text>
      </div>
    </div>
  </SettingsItem>
  <SettingsItem label="信任的反代IP">
    <div class="full-width">
      <el-checkbox label="启用" v-model="config.reverseProxyTrustIpListEnabled"/>
      <br>
      <el-input-tag v-model="config.reverseProxyTrustIpList"/>
    </div>
  </SettingsItem>
  <SettingsItem label="Api Key">
    <div class="flex full-width">
      <el-input v-model:model-value="props.config.apiKey" readonly/>
      <div class="login-api-key-buttons flex">
        <el-button bg text @click="createApiKey">生成</el-button>
        <el-button bg text @click="copy(props.config.apiKey)">复制</el-button>
      </div>
    </div>
  </SettingsItem>
  <SettingsItem label="只读令牌">
    <div class="full-width">
      <div class="flex">
        <el-input v-model:model-value="props.config.viewerApiKey" placeholder="留空表示不启用" show-password/>
        <div class="login-api-key-buttons flex">
          <el-button bg text @click="createViewerKey">生成</el-button>
          <el-button bg text @click="copy(props.config.viewerApiKey)">复制</el-button>
        </div>
      </div>
      <div class="margin-top-4">
        <el-text class="mx-1" size="small">
          用这个令牌访问只能「看和播」——查看订阅 / 任务 / 日志 / 媒体库、播放视频；
          增删订阅、改配置、下任务等写操作一律被拒绝。适合把界面分享给家人。
        </el-text>
      </div>
    </div>
  </SettingsItem>
  <SettingsItem label="通行密钥">
    <div class="full-width passkey-panel">
      <div class="passkey-heading">
        <div class="passkey-heading-text">
          <div class="passkey-title">Passkey 免密登录</div>
          <div class="passkey-desc">使用本机生物识别或安全密钥登录，凭据保存在服务端 passkeys.json</div>
        </div>
        <el-button
            type="primary"
            plain
            size="small"
            icon="Plus"
            :loading="passkeyRegistering"
            :disabled="!!passkeyUnsupportedReason"
            @click="addPasskey">
          添加通行密钥
        </el-button>
      </div>
      <el-alert
          v-if="passkeyUnsupportedReason"
          :title="passkeyUnsupportedReason"
          type="warning"
          :closable="false"
          show-icon
          class="passkey-alert"/>
      <div v-loading="passkeyLoading" class="passkey-list-wrap">
        <div v-if="!passkeyList.length" class="passkey-empty">
          暂未绑定通行密钥，点击「添加通行密钥」为当前域名（{{ currentHostname }}）绑定。
        </div>
        <div v-else class="passkey-list">
          <div v-for="item in passkeyList" :key="item.id" class="passkey-item">
            <div class="passkey-item-main">
              <div class="passkey-item-title-row">
                <span class="passkey-item-name">{{ item.name }}</span>
                <el-tag size="small" :type="item.rpId === currentHostname ? 'success' : 'info'" effect="plain">
                  {{ item.rpId }}
                </el-tag>
                <el-tag v-if="item.backupState" size="small" type="primary" effect="plain">已同步</el-tag>
              </div>
              <div class="passkey-item-meta">
                <span>创建于 {{ formatPasskeyTime(item.createdAt) }}</span>
                <span>·</span>
                <span>{{ item.lastUsedAt ? `最近使用 ${formatPasskeyTime(item.lastUsedAt)}` : '尚未使用' }}</span>
              </div>
            </div>
            <div class="passkey-item-actions">
              <el-button size="small" text bg @click="renamePasskey(item)">重命名</el-button>
              <el-button size="small" text bg type="danger" @click="deletePasskey(item)">删除</el-button>
            </div>
          </div>
        </div>
      </div>
    </div>
  </SettingsItem>
</template>

<script setup>
import SettingsItem from "@/view/custom/SettingsItem.vue";
import {ElMessage, ElMessageBox} from "element-plus";
import {Key, User} from "@element-plus/icons-vue";
import {onMounted, ref} from "vue";
import dayjs from "dayjs";
import * as http from "@/js/http.js";
import {
  formatPasskeyError,
  getPasskeyUnsupportedReason,
  startPasskeyRegistration
} from "@/js/passkey.js";

const passkeyList = ref([])
const passkeyLoading = ref(false)
const passkeyRegistering = ref(false)
const passkeyUnsupportedReason = getPasskeyUnsupportedReason()
const currentHostname = typeof window !== 'undefined' ? window.location.hostname : ''

const formatPasskeyTime = ts => ts ? dayjs(ts).format('YYYY-MM-DD HH:mm') : '-'

const loadPasskeys = () => {
  passkeyLoading.value = true
  http.passkeyList()
      .then(res => {
        passkeyList.value = Array.isArray(res.data) ? res.data : []
      })
      .catch(() => {})
      .finally(() => {
        passkeyLoading.value = false
      })
}

const addPasskey = async () => {
  if (passkeyUnsupportedReason) {
    ElMessage.warning(passkeyUnsupportedReason)
    return
  }
  let inputName = ''
  try {
    const {value} = await ElMessageBox.prompt(
        '可为这把通行密钥设置备注名（留空将自动按当前设备命名）',
        '添加通行密钥',
        {
          confirmButtonText: '继续验证',
          cancelButtonText: '取消',
          inputPlaceholder: '例如：MacBook Touch ID / iPhone'
        }
    )
    inputName = (value || '').trim()
  } catch {
    return
  }
  passkeyRegistering.value = true
  try {
    const optRes = await http.passkeyRegisterOptions()
    const {challengeId, publicKey} = optRes.data || {}
    const credential = await startPasskeyRegistration(publicKey)
    const verifyRes = await http.passkeyRegisterVerify({
      challengeId,
      name: inputName,
      attestationObject: credential.attestationObject,
      clientDataJSON: credential.clientDataJSON,
      transports: credential.transports
    })
    ElMessage.success(verifyRes.message || '通行密钥绑定成功')
    loadPasskeys()
  } catch (err) {
    if (err && err.name && err.name !== 'Error') {
      ElMessage.error(formatPasskeyError(err))
    }
  } finally {
    passkeyRegistering.value = false
  }
}

const renamePasskey = async item => {
  let newName = ''
  try {
    const {value} = await ElMessageBox.prompt('请输入新的通行密钥名称', '重命名通行密钥', {
      confirmButtonText: '确定',
      cancelButtonText: '取消',
      inputValue: item.name,
      inputValidator: v => (v && v.trim() ? true : '名称不能为空')
    })
    newName = value.trim()
  } catch {
    return
  }
  http.passkeyRename(item.id, newName).then(res => {
    ElMessage.success(res.message || '重命名成功')
    loadPasskeys()
  })
}

const deletePasskey = async item => {
  try {
    await ElMessageBox.confirm(
        `确定删除通行密钥「${item.name}」吗？删除后该设备将无法继续通过此通行密钥免密登录。`,
        '删除通行密钥',
        {confirmButtonText: '删除', cancelButtonText: '取消', type: 'warning'}
    )
  } catch {
    return
  }
  http.passkeyDelete(item.id).then(res => {
    ElMessage.success(res.message || '删除成功')
    loadPasskeys()
  })
}

onMounted(() => {
  loadPasskeys()
})

let generateRandomString = (length) => {
  const charset = 'abcdefghijklmnopqrstuvwxyz0123456789';
  let randomString = '';
  for (let i = 0; i < length; i++) {
    const randomIndex = Math.floor(Math.random() * charset.length);
    randomString += charset[randomIndex];
  }
  return randomString;
}

let createApiKey = () => {
  props.config.apiKey = generateRandomString(64);
}

let createViewerKey = () => {
  props.config.viewerApiKey = generateRandomString(48);
}

let copy = (v) => {
  const input = document.createElement('input');
  input.value = v
  document.body.appendChild(input);
  input.select();
  document.execCommand('copy');
  document.body.removeChild(input);
  ElMessage.success('已复制')
}

let props = defineProps(['config'])
</script>

<style scoped>
.login-api-key-buttons {
  margin-left: 12px;
}

.passkey-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.passkey-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.passkey-title {
  font-size: 13px;
  font-weight: 600;
}

.passkey-desc,
.passkey-item-meta {
  margin-top: 3px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.passkey-list-wrap {
  min-height: 44px;
}

.passkey-empty {
  padding: 14px 12px;
  border-radius: 10px;
  border: 1px dashed var(--app-border);
  font-size: 12.5px;
  color: var(--el-text-color-secondary);
  text-align: center;
}

.passkey-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.passkey-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
}

.passkey-item-main {
  min-width: 0;
}

.passkey-item-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.passkey-item-name {
  font-size: 13.5px;
  font-weight: 600;
  word-break: break-all;
}

.passkey-item-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.passkey-item-actions .el-button {
  margin-left: 0;
}

@media (max-width: 700px) {
  .passkey-heading,
  .passkey-item {
    flex-direction: column;
    align-items: stretch;
  }

  .passkey-item-actions {
    justify-content: flex-end;
  }
}
</style>
