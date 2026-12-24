<template>
  <div
      class="flex-center content">
    <div id="login-page" class="flex-center">
      <div id="form">
        <div style="text-align: center;">
          <img src="/public/icon.svg" height="80" width="80" alt="icon.svg"/>
        </div>
        <h2 class="title-h2">ANI-RSS</h2>
        <el-form @submit.prevent
                 @keyup.enter="login">
          <el-form-item>
            <el-input v-model.trim="user.username"
                      placeholder="用户名" autocomplete="username">
              <template #prefix>
                <el-icon class="el-input__icon">
                  <User/>
                </el-icon>
              </template>
            </el-input>
          </el-form-item>
          <el-form-item>
            <el-input v-model.trim="user.password" show-password
                      placeholder="密码" autocomplete="current-password">
              <template #prefix>
                <el-icon class="el-input__icon">
                  <Key/>
                </el-icon>
              </template>
            </el-input>
          </el-form-item>
          <!-- 登录失败原因常驻展示：不依赖会消失的 toast，避免「表单闪一下」后无从得知原因 -->
          <el-alert
              v-if="errorMessage"
              class="login-error"
              :title="errorMessage"
              :type="errorType"
              :closable="false"
              show-icon/>
          <div class="flex-center action">
            <el-checkbox v-model:model-value="rememberThePassword.remember">记住密码</el-checkbox>
            <el-button @click="login" :loading="loading" icon="Right">登录</el-button>
          </div>
          <template v-if="passkeyAvailable">
            <div class="login-divider">
              <span>或</span>
            </div>
            <el-button
                class="login-passkey-btn"
                :loading="passkeyLoading"
                @click="loginWithPasskey">
              <el-icon class="el-icon--left">
                <Key/>
              </el-icon>
              使用通行密钥登录
            </el-button>
          </template>
        </el-form>
      </div>
    </div>
    <div class="footer">
      <el-link type="default"
               href="https://docs.wushuo.top"
               target="_blank">
        ani-rss
      </el-link>
      &nbsp;
      <el-link type="default"
               href="https://github.com/wushuo894/ani-rss"
               target="_blank">
        github
      </el-link>
    </div>
  </div>
</template>

<script setup>
import {onMounted, ref} from "vue";
import * as http from "@/js/http.js";
import {Key} from "@element-plus/icons-vue";
import {ElMessage} from "element-plus";
import {authorization, rememberThePassword} from "@/js/global.js";
import {LOGIN_RATE_LIMITED_CODE} from "@/js/api.js";
import {
  formatPasskeyError,
  getPasskeyUnsupportedReason,
  startPasskeyAuthentication
} from "@/js/passkey.js";

let loading = ref(false)
let passkeyLoading = ref(false)
let passkeyAvailable = ref(false)

let user = ref({
  username: '',
  password: ''
})

/** 常驻错误提示（密码错误 / 限流 / 网络异常） */
let errorMessage = ref('')
let errorType = ref('error')

/**
 * 登录
 */
let login = () => {
  let {username, password} = user.value;

  if (!password || !username) {
    ElMessage.error('请输入账号与密码')
    return
  }

  errorMessage.value = ''
  loading.value = true

  http.loginInteractive(user.value)
      .then(res => {
        // 记住密码
        if (rememberThePassword.value.remember) {
          rememberThePassword.value.username = username
          rememberThePassword.value.password = password
        } else {
          rememberThePassword.value.username = ''
          rememberThePassword.value.password = ''
        }

        authorization.value = res.data
      })
      .catch(err => {
        if (err?.code === LOGIN_RATE_LIMITED_CODE) {
          errorType.value = 'error'
          errorMessage.value = '登录失败次数过多，已限制登录 1 天。请稍后再试，或到服务器上直接修改配置中的账号密码'
          return
        }
        errorType.value = 'error'
        errorMessage.value = err?.message || '登录失败，请检查账号密码'
      })
      .finally(() => {
        loading.value = false
      })
}

/**
 * 测试是否处于白名单
 */
let test = () => {
  if (authorization.value) {
    return
  }
  http.testIpWhitelist()
      .then(res => {
        if (res.code === 200) {
          authorization.value = new Date().getTime() + '';
          return
        }
        authorization.value = ''
      })
}

/**
 * 查询当前域名是否已绑定 Passkey
 */
let checkPasskeyStatus = () => {
  if (getPasskeyUnsupportedReason()) {
    passkeyAvailable.value = false
    return
  }
  http.passkeyStatus()
      .then(res => {
        passkeyAvailable.value = Boolean(res?.data?.available && res?.data?.hasPasskey)
      })
      .catch(() => {
        passkeyAvailable.value = false
      })
}

/**
 * 使用 Passkey 登录
 */
let loginWithPasskey = async () => {
  if (passkeyLoading.value) {
    return
  }
  passkeyLoading.value = true
  try {
    const optRes = await http.passkeyLoginOptions()
    const {challengeId, publicKey} = optRes.data || {}
    const assertion = await startPasskeyAuthentication(publicKey)
    const verifyRes = await http.passkeyLoginVerify({
      challengeId,
      ...assertion
    })
    authorization.value = verifyRes.data
  } catch (err) {
    // 后端错误已由 api.js 统一提示，这里仅兜底浏览器 WebAuthn 异常
    if (err && err.name && err.name !== 'Error') {
      ElMessage.error(formatPasskeyError(err))
    }
  } finally {
    passkeyLoading.value = false
  }
}

onMounted(() => {
  test()
  checkPasskeyStatus()
  let {remember, username, password} = rememberThePassword.value;
  if (remember && username && password) {
    user.value.username = username
    user.value.password = password
  }
})

</script>

<style scoped>
.content {
  width: 100%;
  height: 100%;
  flex-flow: column;
  justify-content: space-between;
}

#form {
  max-width: 200px;
}

.title-h2 {
  text-align: center;
  margin-bottom: 32px;
}

el-input {
  width: 200px;
}

.action {
  width: 100%;
  justify-content: space-between;
}

.login-error {
  margin: 4px 0 8px;
  width: 240px;
}

.login-divider {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 10px 0 4px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.login-divider::before,
.login-divider::after {
  content: "";
  flex: 1;
  height: 1px;
  background: var(--app-border);
}

.login-passkey-btn {
  width: 100%;
  margin-left: 0;
  border-radius: 8px;
}

.footer {
  margin-bottom: 16px;
}

@media (max-width: 450px) {
  #form {
    width: 80%;
  }
}

#login-page {
  flex: 1;
  width: 100%;
}
</style>
