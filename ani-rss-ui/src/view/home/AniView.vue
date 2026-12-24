<template>
  <PreviewView ref="previewRef" :ani="props.ani"/>
  <AniBTView ref="aniBTRef" @callback="mikanCallback"/>
  <MikanView ref="mikanRef" @callback="mikanCallback"/>
  <AnimeGardenView ref="animeGardenRef" @callback="mikanCallback"/>
  <TmdbGroupView ref="tmdbGroupRef" :ani="props.ani"/>
  <div style="padding: 0 12px;">
    <el-tabs v-model="activeName" class="tabs-center">
      <el-tab-pane label="基本" name="base" :lazy="true">
        <el-scrollbar height="500" ref="scrollbarRef">
          <el-form @submit.prevent label-width="auto">
            <el-form-item label="标题">
              <div class="full-width">
                <div>
                  <el-input v-model.trim="props.ani.title" class="full-width"/>
                </div>
                <div class="change-title-button">
                  <el-button :loading="getBgmNameLoading"
                             bg
                             icon="DocumentAdd" text @click="getBgmName">
                    使用Bangumi
                  </el-button>
                  <el-button @click="props.ani.title = ani.themoviedbName"
                             icon="DocumentAdd"
                             :disabled="props.ani.title === ani.themoviedbName || !ani.themoviedbName.length" bg text>
                    使用TMDB
                  </el-button>
                </div>
              </div>
            </el-form-item>
            <el-form-item label="TMDB">
              <div class="flex full-width" style="justify-content: space-between;">
                <div class="el-input is-disabled" style="margin-right: 8px">
                  <div class="el-input__wrapper" tabindex="-1"
                       style="pointer-events: auto;cursor: auto;justify-content: left;padding: 0 11px;">
                    <el-link v-if="props.ani?.tmdb?.id"
                             type="primary"
                             :href="`https://www.themoviedb.org/${props.ani.ova ? 'movie' : 'tv'}/${props.ani.tmdb.id}`"
                             target="_blank">
                      {{ props.ani.themoviedbName }}
                    </el-link>
                    <span v-else>{{ props.ani.themoviedbName }}</span>
                  </div>
                </div>
                <el-button icon="Search" bg text @click="searchThemoviedb"/>
                <el-button icon="Refresh" bg text @click="getThemoviedbName" :loading="getThemoviedbNameLoading"/>
              </div>
            </el-form-item>
            <el-form-item v-if="!props.ani.ova && props.ani.tmdb" label="剧集组">
              <div class="tmdb-group">
                <el-input v-model="props.ani.tmdb['tmdbGroupId']" placeholder="留空不使用剧集组"/>
                <el-button bg icon="Menu" text @click="tmdbGroupRef?.show"/>
              </div>
            </el-form-item>
            <el-form-item label="BgmUrl">
              <el-input v-model.trim="props.ani.bgmUrl" placeholder="https://xxx.xxx"/>
            </el-form-item>
            <SwitchMasterView ref="switchMasterRef" :ani="props.ani"/>
            <el-form-item label="主 RSS">
              <div class="full-width">
                <div class="flex full-width">
                  <el-input v-model:model-value="props.ani.subgroup" style="width: 140px" placeholder="字幕组"/>
                  <div style="width: 6px;"></div>
                  <el-input v-model:model-value="props.ani.url" placeholder="https://xxx.xxx"/>
                </div>
                <div style="justify-content: end;" class="flex full-width margin-top-4">
                  <el-button bg text icon="Switch" @click="switchMasterRef?.show">切换</el-button>
                  <el-button bg text
                             @click="mikanRef?.show(props.ani)">
                    <template #icon>
                      <img src="@/icon/icon-Mikan.png" alt="mikan" class="icon"/>
                    </template>
                  </el-button>
                  <el-button bg text
                             @click="aniBTShow">
                    <template #icon>
                      <img src="@/icon/icon-AniBT.png" alt="ani-bt" class="icon"/>
                    </template>
                  </el-button>
                  <el-button bg text
                             @click="animeGardenShow">
                    <template #icon>
                      <img src="@/icon/icon-AnimeGarden.png" alt="anime-garden" class="icon"/>
                    </template>
                  </el-button>
                </div>
              </div>
            </el-form-item>
            <el-form-item label="日期">
              <div class="form-item-flex">
                <el-date-picker
                    style="max-width: 150px;"
                    v-model="props.ani.releaseDate"
                    format="YYYY-MM-DD"
                    value-format="YYYY-MM-DD"
                />
              </div>
            </el-form-item>
            <el-form-item label="季">
              <div class="form-item-flex">
                <el-input-number style="max-width: 200px"
                                 :min="0"
                                 v-model="props.ani.season"
                                 :disabled="props.ani.ova"/>
              </div>
            </el-form-item>
            <el-form-item label="集数偏移">
              <div class="form-item-flex">
                <el-input-number v-model:model-value="props.ani.offset" :disabled="props.ani.ova"/>
              </div>
            </el-form-item>
            <el-form-item label="总集数">
              <div class="form-item-flex">
                <el-input-number v-model:model-value="props.ani.totalEpisodeNumber"/>
              </div>
            </el-form-item>
            <el-form-item label="匹配">
              <ExcludeView v-model:exclude="props.ani.match" :import-exclude="false"/>
            </el-form-item>
            <el-form-item label="排除">
              <ExcludeView v-model:exclude="props.ani.exclude" :import-exclude="true"/>
            </el-form-item>
            <el-form-item label="全局排除">
              <el-switch v-model:model-value="props.ani['globalExclude']"/>
            </el-form-item>
            <el-form-item label="类型">
              <el-radio-group v-model:model-value="aniType">
                <el-radio :value="0">普通番剧</el-radio>
                <el-radio :value="1">剧场版(电影)</el-radio>
                <el-radio :value="2">OVA(特典)</el-radio>
              </el-radio-group>
            </el-form-item>
            <el-form-item label="新版命名">
              <el-switch v-model:model-value="props.ani['namingVersion']"
                         :active-value="2" :inactive-value="1"/>
              <el-text size="small" type="info" style="margin-left: 8px;">
                范围展开/OVA集数/宽松正则
              </el-text>
            </el-form-item>
            <el-form-item label="启用">
              <el-switch v-model:model-value="props.ani.enable"/>
            </el-form-item>
            <el-form-item label="优先级">
              <el-radio-group v-model:model-value="props.ani.priority">
                <el-radio-button :value="0">高</el-radio-button>
                <el-radio-button :value="1">普通</el-radio-button>
                <el-radio-button :value="2">低</el-radio-button>
              </el-radio-group>
              <el-text size="small" type="info" style="margin-left: 8px;">
                一轮扫描按优先级排序，本季在追的排前面
              </el-text>
            </el-form-item>
            <el-form-item label="分组">
              <el-input v-model:model-value="props.ani.group" clearable
                        placeholder="留空表示未分组，如：本季追更 / 补番中 / 已完结待迁移"/>
              <el-text size="small" type="info" style="margin-left: 8px;">
                订阅页可按分组筛选，管理页可批量设置
              </el-text>
            </el-form-item>
          </el-form>
        </el-scrollbar>
      </el-tab-pane>
      <el-tab-pane label="备用 RSS" name="standby-rss" :lazy="true">
        <StandbyRssView ref="standbyRssRef" :ani="props.ani"/>
      </el-tab-pane>
      <el-tab-pane label="自定义" name="custom" :lazy="true">
        <el-scrollbar height="500">
          <el-form @submit.prevent label-width="auto">
            <el-form-item label="自定义集数规则">
              <div class="full-width">
                <div>
                  <el-switch v-model:model-value="props.ani.customEpisode"/>
                </div>
                <div class="flex full-width">
                  <el-input class="full-width"
                            :disabled="!props.ani.customEpisode"
                            v-model:model-value="props.ani.customEpisodeStr"/>
                  <div style="width: 4px;"></div>
                  <el-input-number v-model:model-value="props.ani.customEpisodeGroupIndex"
                                   :disabled="!props.ani.customEpisode"/>
                </div>
              </div>
            </el-form-item>
            <el-form-item label="自定义路径">
              <div class="full-width">
                <div>
                  <el-switch v-model:model-value="props.ani.customDownloadPath"/>
                </div>
                <div>
                  <el-input type="textarea" class="full-width" :disabled="!props.ani.customDownloadPath"
                            :autosize="{ minRows: 2}"
                            v-model:model-value="props.ani.downloadPath"/>
                </div>
                <div style="display: flex;justify-content: space-between;margin-top: 6px;">
                  <el-button :disabled="!props.ani.customDownloadPath" :loading="downloadPathLoading" bg icon="Refresh"
                             text
                             @click="downloadPath"/>
                  <el-text class="mx-1" size="small">
                    最终下载位置以 <strong>预览</strong> 为准
                  </el-text>
                </div>
              </div>
            </el-form-item>
            <el-form-item label="自定义上传">
              <div class="full-width">
                <div>
                  <el-switch v-model="props.ani.customUploadEnable"/>
                </div>
                <div>
                  <el-input
                      v-model="props.ani.customUploadPathTarget"
                      :autosize="{ minRows: 2}"
                      :disabled="!props.ani.customUploadEnable"
                      class="full-width"
                      type="textarea"/>
                </div>
              </div>
            </el-form-item>
            <el-form-item label="自定义完结迁移">
              <div class="full-width">
                <div>
                  <el-switch v-model="props.ani.customCompleted"/>
                </div>
                <div>
                  <el-input type="textarea" class="full-width" :disabled="!props.ani.customCompleted"
                            :autosize="{ minRows: 2}"
                            v-model:model-value="props.ani.customCompletedPathTemplate"/>
                </div>
              </div>
            </el-form-item>
            <el-form-item label="重命名模版">
              <div class="full-width">
                <el-switch v-model="props.ani['customRenameTemplateEnable']"/>
                <br>
                <el-input v-model:model-value="props.ani['customRenameTemplate']"
                          :disabled="!props.ani['customRenameTemplateEnable']"
                          placeholder="${title} S${seasonFormat}E${episodeFormat}"/>
                <br>
                <el-link
                    style="font-size: var(--el-font-size-extra-small)"
                    type="primary"
                    href="https://docs.wushuo.top/config/basic/rename#rename-template"
                    target="_blank">
                  详细说明
                </el-link>
              </div>
            </el-form-item>
            <el-form-item label="自定义标签">
              <div>
                <el-switch v-model="props.ani.customTagsEnable"/>
                <DisableView v-model="props.ani.customTagsEnable">
                  <CustomTagsView :config="props.ani"/>
                </DisableView>
              </div>
            </el-form-item>
            <el-form-item label="优先保留">
              <div class="full-width">
                <el-switch v-model="props.ani.customPriorityKeywordsEnable"/>
                <br>
                <DisableView v-model="props.ani.customPriorityKeywordsEnable">
                  <PrioKeysView
                      v-model:keywords="props.ani.customPriorityKeywords"
                      :import-global="true"
                      :show-text="true"
                  />
                </DisableView>
              </div>
            </el-form-item>
            <el-form-item label="质量择优">
              <div class="full-width">
                <el-switch v-model="props.ani.customQualityProfileEnable"/>
                <div class="margin-top-4">
                  <el-text size="small" type="info">
                    开启后覆盖全局「基本设置 → 质量择优」规则；关闭则跟随全局。
                  </el-text>
                </div>
                <DisableView :url="props.ani.customQualityProfileEnable">
                  <QualityProfileView :profile="customQualityProfile" :show-enable="false"/>
                </DisableView>
              </div>
            </el-form-item>
            <el-form-item label="其它">
              <el-checkbox v-model="props.ani.omit" label="遗漏检测"/>
              <el-checkbox v-model="props.ani.upload" label="自动上传"/>
              <el-checkbox v-model="props.ani.downloadNew" label="只下载最新集"/>
              <el-checkbox v-model="props.ani['procrastinating']" label="摸鱼检测"/>
              <el-checkbox v-model="props.ani['message']" label="通知"/>
              <el-checkbox v-model="props.ani['completed']" label="完结迁移"/>
            </el-form-item>
          </el-form>
        </el-scrollbar>
      </el-tab-pane>
    </el-tabs>
  </div>
  <div class="flex full-width" style="justify-content: space-between;margin-top: 10px;">
    <div>
      <el-dropdown trigger="click">
        <el-button bg text icon="MoreFilled">
          其他
        </el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item @click="refreshAni">
              <el-text>
                <el-icon>
                  <RefreshRight/>
                </el-icon>
                刷新
              </el-text>
            </el-dropdown-item>
            <el-dropdown-item @click="scrape(false)">
              <el-text>
                <el-icon>
                  <RefreshRight/>
                </el-icon>
                刮削
              </el-text>
            </el-dropdown-item>
            <el-dropdown-item @click="scrape(true)">
              <el-text type="warning">
                <el-icon>
                  <Refresh/>
                </el-icon>
                刮削 [F]
              </el-text>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>
    <div>
      <el-button @click="previewRef.show()" bg text icon="Grid">预览</el-button>
      <el-button icon="Check" type="primary" :loading="okLoading" @click="async ()=>{
        standbyRssRef?.normalize()
        okLoading = true
        emit('callback',()=>okLoading = false)
      }" text bg>确定
      </el-button>
    </div>
  </div>
  <el-dialog v-model="searchThemoviedbVisible" title="选择 TMDB" width="720px" append-to-body>
    <div v-loading="searchThemoviedbLoading">
      <el-table :data="searchThemoviedbList" highlight-current-row
                max-height="420" style="cursor: pointer;">
        <el-table-column prop="name" label="名称" min-width="180"/>
        <el-table-column prop="originalName" label="原名" min-width="160"/>
        <el-table-column prop="date" label="日期" width="110"/>
        <el-table-column prop="voteAverage" label="评分" width="70"/>
        <el-table-column prop="id" label="ID" width="80"/>
        <el-table-column label="操作" width="80">
          <template #default="{row}">
            <el-button bg text size="small" @click.stop="selectThemoviedb(row)">选择</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-text type="info" size="small">点击行或「选择」按钮应用所选条目（当前类型：{{ props.ani.ova ? '电影' : '剧集' }}）</el-text>
    </div>
  </el-dialog>
</template>

<script setup>

import ExcludeView from "@/view/config/ExcludeView.vue";
import PrioKeysView from "@/view/config/PrioKeysView.vue";
import PreviewView from "./PreviewView.vue";
import {computed, onMounted, ref} from "vue";
import {ElMessage, ElMessageBox, ElText} from "element-plus";
import StandbyRssView from "./StandbyRssView.vue";
import SwitchMasterView from "./SwitchMasterView.vue";
import MikanView from "./MikanView.vue";
import TmdbGroupView from "./TmdbGroupView.vue";
import CustomTagsView from "@/view/config/CustomTagsView.vue";
import {Refresh, RefreshRight} from "@element-plus/icons-vue";
import * as http from "@/js/http.js";
import {notifyRssRefreshStarted} from "@/js/rss-status.js";
import {getBgmTitle} from "@/js/http.js";
import AniBTView from "@/view/home/AniBTView.vue";
import AnimeGardenView from "@/view/home/AnimeGardenView.vue";
import DisableView from "@/view/custom/DisableView.vue";
import QualityProfileView from "@/view/config/basic/QualityProfileView.vue";

const activeName = ref('base')

const aniBTRef = ref()
const mikanRef = ref()
const animeGardenRef = ref()
const tmdbGroupRef = ref()
const switchMasterRef = ref()
const standbyRssRef = ref()

let previewRef = ref()
let okLoading = ref(false)

let getThemoviedbNameLoading = ref(false)

let getThemoviedbName = () => {
  if (!props.ani.title.length) {
    return
  }

  getThemoviedbNameLoading.value = true
  http.getThemoviedbName({
    title: props.ani.title,
    ova: props.ani.ova
  })
      .then(res => {
        ElMessage.success(res.message)
        props.ani['themoviedbName'] = res.data['themoviedbName']
        props.ani['tmdb'] = res.data['tmdb']
      })
      .finally(() => {
        getThemoviedbNameLoading.value = false
      })
}

let searchThemoviedb = () => {
  ElMessageBox.prompt('输入标题搜索 TMDB', {
    confirmButtonText: '搜索',
    confirmButtonClass: 'is-text is-has-bg el-button--primary',
    cancelButtonText: 'Cancel',
    cancelButtonClass: 'is-text is-has-bg',
    inputValue: props.ani.title,
  })
      .then(value => {
        let title = value.value.trim()
        if (!title.length) {
          return
        }
        searchThemoviedbLoading.value = true
        http.searchThemoviedb({
          title: title,
          ova: props.ani.ova
        })
            .then(res => {
              searchThemoviedbList.value = res.data || []
              if (!searchThemoviedbList.value.length) {
                ElMessage.warning('未搜索到相关结果')
                return
              }
              searchThemoviedbVisible.value = true
            })
            .finally(() => {
              searchThemoviedbLoading.value = false
            })
      })
}

let searchThemoviedbLoading = ref(false)
let searchThemoviedbVisible = ref(false)
let searchThemoviedbList = ref([])

let selectThemoviedb = (tmdb) => {
  searchThemoviedbVisible.value = false
  http.getThemoviedbName({
    tmdbId: tmdb.id,
    ova: props.ani.ova
  })
      .then(res => {
        ElMessage.success(res.message)
        props.ani['themoviedbName'] = res.data['themoviedbName']
        props.ani['tmdb'] = res.data['tmdb']
      })
}

onMounted(() => {
  init()
})

let scrollbarRef = ref()

let init = () => {
  scrollbarRef.value.setScrollTop(0)
  activeName.value = 'base'
}

let refreshAni = () => {
  http.refreshAni(props.ani)
      .then(res => {
        notifyRssRefreshStarted()
        ElMessage.success(res.message)
      })
}

let downloadPathLoading = ref(false)
let downloadPath = () => {
  downloadPathLoading.value = true
  let newAni = JSON.parse(JSON.stringify(props.ani))
  newAni.customDownloadPath = false
  http.downloadPath(newAni)
      .then(res => {
        props.ani.downloadPath = res.data.downloadPath
      })
      .finally(() => {
        downloadPathLoading.value = false
      })
}

let getBgmNameLoading = ref(false)

let getBgmName = () => {
  getBgmNameLoading.value = true
  getBgmTitle(props.ani)
      .then(res => {
        props.ani.title = res.data
      })
      .finally(() => {
        getBgmNameLoading.value = false
      })
}

let mikanCallback = v => {
  let {subgroup, match, url} = v
  props.ani.url = url
  props.ani.subgroup = subgroup

  let newMatch = JSON.parse(match).map(s => `{{${subgroup}}}:${s}`)

  // 剔除旧的同字幕组规则
  props.ani.match = props.ani.match.filter(it => it.indexOf(`{{${subgroup}}}:`) !== 0)

  props.ani.match.push(...newMatch)
}

let scrape = (force) => {
  http.scrape(force, props.ani)
      .then(res => {
        ElMessage.success(res.message)
      })
}

let animeGardenShow = () => {
  let bgmUrl = props.ani.bgmUrl;
  animeGardenRef.value?.show(bgmUrl)
}

let aniBTShow = () => {
  let bgmUrl = props.ani.bgmUrl;
  aniBTRef.value?.show(bgmUrl)
}

let props = defineProps(['ani'])

const customQualityProfile = computed(() => {
  if (!props.ani.customQualityProfile) {
    props.ani.customQualityProfile = {
      enable: true,
      resolutionOrder: [],
      preferCodecs: [],
      excludeCodecs: [],
      minResolution: '',
      maxResolution: '',
      minSizeMb: 0,
      maxSizeMb: 0,
      minSeeders: 0,
      preferSubgroups: [],
      excludeSubgroups: [],
      preferCollection: true
    }
  }
  return props.ani.customQualityProfile
})

// 媒体类型: 普通番剧(0) / 剧场版电影(1) / OVA特典(2)
let aniType = computed({
  get: () => props.ani.ova
      ? (props.ani.mediaType === 'ova' ? 2 : 1)
      : 0,
  set: v => {
    props.ani.ova = v > 0
    props.ani.mediaType = v === 1 ? 'movie' : (v === 2 ? 'ova' : '')
  }
})
const emit = defineEmits(['callback'])
</script>

<style scoped>
.change-title-button {
  width: 100%;
  justify-content: end;
  display: flex;
  margin-top: 12px;
}

.tmdb-group {
  display: flex;
  width: 100%;
  justify-content: space-between;
  gap: 8px;
}

.form-item-flex {
  width: 100%;
  display: flex;
  justify-content: end;
}

.icon {
  width: 24px;
  height: 24px;
  border-radius: 8px;
}
</style>
