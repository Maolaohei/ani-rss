package ani.rss.download;

import ani.rss.enums.TorrentsStateEnum;
import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.FileUtils;
import ani.rss.commons.GsonStatic;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.enums.StringEnum;
import ani.rss.enums.TorrentsTags;
import ani.rss.service.DownloadService;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.basic.RenameCacheUtil;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.EnumUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import ani.rss.util.other.TorrentMetadata;
import cn.hutool.http.Header;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * qBittorrent
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class qBittorrent implements BaseDownload {

    private final DownloadService downloadService;

    private Config config;

    /**
     * 旧版 qBittorrent（≤5.1）用户名密码登录会话（host → SID cookie 映射，
     * 多 host/测试登录互不干扰；ApiKey 模式清空）
     */
    private static final Map<String, String> SESSION_COOKIES = new ConcurrentHashMap<>();

    /**
     * 获取对应任务的文件列表
     *
     * @param torrentsInfo
     * @param filter       过滤出视频与字幕
     * @param config
     * @return
     */
    public static List<FileEntity> files(TorrentsInfo torrentsInfo, Boolean filter, Config config) {
        return filesByHash(torrentsInfo.getHash(), filter, config);
    }

    private static List<FileEntity> filesByHash(String hash, Boolean filter, Config config) {
        return apiGet("/api/v2/torrents/files", req -> req.form("hash", hash), res -> {
            HttpReq.assertStatus(res);
            return GsonStatic.fromJsonList(res.body(), FileEntity.class).stream()
                            .filter(fileEntity -> {
                                if (!filter) {
                                    return true;
                                }
                                String name = fileEntity.getName();
                                String extName = FileUtil.extName(name);
                                if (StrUtil.isBlank(extName)) {
                                    return false;
                                }
                                extName = extName.toLowerCase();
                                Long size = fileEntity.getSize();
                                if (size < 1) {
                                    return false;
                                }
                                return FileUtils.isVideoFormat(extName) || FileUtils.isSubtitleFormat(extName);
                            })
                            .sorted((fileEntity1, fileEntity2) -> Long.compare(fileEntity2.getSize(), fileEntity1.getSize()))
                            .toList();
        });
    }

    @Override
    public Boolean login(Boolean test, Config config) {
        this.config = config;
        String host = config.getDownloadToolHost();
        String password = config.getDownloadToolPassword();

        if (StrUtil.isBlank(host) || StrUtil.isBlank(password)) {
            log.warn("qBittorrent 未配置完成");
            return false;
        }

        // 优先 ApiKey 授权（qBittorrent 5.2.0+）
        // 注意：探测端点必须需要认证（/app/version 历史版本可匿名访问，会误判）
        try {
            boolean bearerOk = HttpReq.get(host + "/api/v2/app/preferences")
                    .header(Header.AUTHORIZATION, "Bearer " + password)
                    .thenFunction(HttpResponse::isOk);
            if (bearerOk) {
                // ApiKey 模式：仅清除当前 host 的 cookie 会话，不影响其它 host
                SESSION_COOKIES.remove(host);
                log.info("qBittorrent ApiKey 授权成功");
                return true;
            }
            log.debug("qBittorrent ApiKey 授权失败(HTTP 非 2xx)，回退用户名密码登录");
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.debug("qBittorrent ApiKey 授权异常，回退用户名密码登录: {}", message);
        }

        // 回退：传统用户名密码登录（qBittorrent ≤5.1 / 未启用 ApiKey）
        return loginWithUsernamePassword(config);
    }

    /**
     * 传统用户名密码登录（qBittorrent ≤5.1 兼容），成功后保存 SID cookie
     */
    private static boolean loginWithUsernamePassword(Config config) {
        String host = config.getDownloadToolHost();
        String username = config.getDownloadToolUsername();
        String password = config.getDownloadToolPassword();

        if (StrUtil.isBlank(username)) {
            log.error("qBittorrent 登录失败：ApiKey 无效且未配置用户名");
            return false;
        }

        try {
            HttpResponse loginRes = HttpReq.post(host + "/api/v2/auth/login")
                    .form("username", username)
                    .form("password", password)
                    .thenFunction(res -> {
                        HttpReq.assertStatus(res);
                        return res;
                    });
            String body = loginRes.body();
            if (!body.contains("Ok.")) {
                log.error("qBittorrent 用户名密码登录失败: {}", body);
                return false;
            }
            String cookieHeader = loginRes.header("Set-Cookie");
            String sid = ReUtil.get("(?i)SID=([^;]+)", StrUtil.nullToEmpty(cookieHeader), 1);
            if (StrUtil.isBlank(sid)) {
                log.error("qBittorrent 用户名密码登录成功但未获取到 SID cookie");
                return false;
            }
            SESSION_COOKIES.put(host, sid);
            log.info("qBittorrent 用户名密码登录成功");
            return true;
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.error(message, e);
            return false;
        }
    }

    /**
     * 为 API 请求附加认证：优先 SID cookie 会话（旧版 qB），否则 Bearer ApiKey
     */
    private static void applyAuth(HttpRequest req, Config cfg) {
        String host = cfg.getDownloadToolHost();
        String sid = SESSION_COOKIES.get(host);
        if (StrUtil.isNotBlank(sid)) {
            req.header(Header.COOKIE, "SID=" + sid);
        } else {
            req.header(Header.AUTHORIZATION, "Bearer " + cfg.getDownloadToolPassword());
        }
    }

    /**
     * (E1) GET API 请求统一封装: 执行请求并在 401/403+SID 时自动重登重放一次
     */
    private static <T> T apiGet(String path, Function<HttpRequest, HttpRequest> customizer,
                                Function<HttpResponse, T> sender) {
        return authedApi(() -> buildApiRequest(path, false, customizer), sender, path);
    }

    /**
     * (E1) POST API 请求统一封装: 执行请求并在 401/403+SID 时自动重登重放一次
     */
    private static <T> T apiPost(String path, Function<HttpRequest, HttpRequest> customizer,
                                 Function<HttpResponse, T> sender) {
        return authedApi(() -> buildApiRequest(path, true, customizer), sender, path);
    }

    /**
     * (E1) 按方法构建带认证的 API 请求(customizer 附加 form/query 参数)
     */
    private static HttpRequest buildApiRequest(String path, boolean post, Function<HttpRequest, HttpRequest> customizer) {
        Config cfg = ConfigUtil.CONFIG;
        HttpRequest req = post
                ? HttpReq.post(cfg.getDownloadToolHost() + path)
                : HttpReq.get(cfg.getDownloadToolHost() + path);
        req = customizer.apply(req);
        applyAuth(req, cfg);
        return req;
    }

    /**
     * (E1) API 请求统一封装: 响应 401/403 且当前 host 存在 SID 会话时视为 SID 失效(qB 重启等),
     * 自动重登一次后重建请求原样重放(同一线程内最多重试一次, 防循环);
     * ApiKey 模式(无 SID)不重试, 保持原行为。
     */
    private static <T> T authedApi(Supplier<HttpRequest> reqFactory, Function<HttpResponse, T> sender, String path) {
        HttpResponse res = null;
        try {
            res = reqFactory.get().execute();
            int status = res.getStatus();
            String host = ConfigUtil.CONFIG.getDownloadToolHost();
            if ((status == 401 || status == 403)
                    && StrUtil.isNotBlank(SESSION_COOKIES.get(host))) {
                log.warn("qBittorrent 请求 {} 返回 {}，SID 可能失效，尝试重新登录", path, status);
                SESSION_COOKIES.remove(host);
                if (loginWithUsernamePassword(ConfigUtil.CONFIG)) {
                    // 重放仅此一次: 重登后的请求不会再进入本封装, 天然防循环
                    res.close();
                    try (HttpResponse retry = reqFactory.get().execute()) {
                        return sender.apply(retry);
                    }
                }
                log.error("qBittorrent 重新登录失败，保留 {} 响应", status);
            }
            return sender.apply(res);
        } finally {
            if (res != null) {
                res.close();
            }
        }
    }

    @Override
    public Boolean download(Ani ani, Item item, String savePath, File torrentFile) {
        String name = item.getReName();
        Boolean qbUseDownloadPath = config.getQbUseDownloadPath();

        List<String> tags = newTags(ani, item);

        Integer ratioLimit = config.getRatioLimit();
        Integer seedingTimeLimit = config.getSeedingTimeLimit();
        Integer inactiveSeedingTimeLimit = config.getInactiveSeedingTimeLimit();
        Boolean rename = config.getRename();

        Long upLimit = config.getUpLimit() * 1024;
        Long dlLimit = config.getDlLimit() * 1024;

        String qbContentLayout = config.getQbContentLayout();

        // (E1) 走统一封装: 请求构建放在 customizer 中, 重登重放时可原样重建请求
        boolean ok = apiPost("/api/v2/torrents/add", req -> {
            req.form("addToTopOfQueue", false)
                    .form("autoTMM", false)
                    .form("category", TorrentsTags.ANI_RSS.getValue())
                    .form("contentLayout", qbContentLayout)
                    .form("dlLimit", dlLimit)
                    .form("firstLastPiecePrio", false)
                    .form("rename", name)
                    .form("savepath", savePath)
                    .form("sequentialDownload", false)
                    .form("skip_checking", false)
                    .form("stopCondition", "None")
                    .form("upLimit", upLimit)
                    .form("useDownloadPath", qbUseDownloadPath)
                    .form("tags", CollUtil.join(tags, ","))
                    .form("ratioLimit", ratioLimit)
                    .form("seedingTimeLimit", seedingTimeLimit)
                    .form("inactiveSeedingTimeLimit", inactiveSeedingTimeLimit);

            String extName = FileUtil.extName(torrentFile);
            if ("txt".equals(extName)) {
                req
                        .form("paused", false)
                        .form("stopped", false)
                        .form("urls", FileUtil.readUtf8String(torrentFile));
            } else {
                if (torrentFile.length() > 0) {
                    // 开启了重命名则在重命名后再开始下载
                    req.form("paused", rename)
                            .form("stopped", rename)
                            .form("torrents", torrentFile);
                } else {
                    req
                            .form("paused", false)
                            .form("stopped", false)
                            .form("urls", "magnet:?xt=urn:btih:" + FileUtil.mainName(torrentFile));
                }
            }
            return req;
        }, res -> {
            // 提交响应校验：qB 成功返回 "Ok."，失败返回 "Fails."（重复/坏种），空 body 视为成功
            if (!res.isOk()) {
                return false;
            }
            String body = res.body();
            return StrUtil.isBlank(body) || body.contains("Ok.");
        });
        if (!ok) {
            log.error("qBittorrent 添加任务失败 {}", name);
            return false;
        }
        // 多文件合集 rename 时要把源命名集数平移成目标口径，按 infoHash 缓存来源偏移。
        // 偏移为 0（绝大多数订阅）时条目缺省即回退 0，不写缓存避免表无谓膨胀
        int rssOffset = BaseDownload.rssOffsetOf(item);
        if (rssOffset != 0) {
            // 磁力提交（空种子文件）没有 item.infoHash 时用磁力 hash（文件名即 btih）兜底；
            // 都拿不到则不缓存，rename 侧回退 0 = 改造前行为
            String offsetHash = StrUtil.blankToDefault(item.getInfoHash(),
                    torrentFile.length() == 0 ? FileUtil.mainName(torrentFile) : null);
            if (torrentFile.length() > 0 && !"txt".equalsIgnoreCase(FileUtil.extName(torrentFile))) {
                try {
                    // .torrent 直链且源 XML 不带 infohash 时 item.infoHash 是下载 URL 的 sha256，
                    // 与 qB 上报的真实 btih 对不上 ⇒ 缓存键必须用种子文件解析出的真实 hash
                    offsetHash = TorrentMetadata.from(torrentFile).getHash();
                } catch (Exception e) {
                    log.debug("解析种子真实 infoHash 失败(回退 item.infoHash) {}: {}",
                            name, ExceptionUtils.getMessage(e));
                }
            }
            if (StrUtil.isNotBlank(offsetHash)) {
                RenameCacheUtil.put(RSS_OFFSET_CACHE_PREFIX + offsetHash.toLowerCase(),
                        String.valueOf(rssOffset));
            }
        }
        // 不再持锁 3×10s 轮询确认：提交成功即视为已入队，重命名/状态由 RenameTask 周期性兜底
        log.info("qBittorrent 添加任务成功 {}", name);
        return true;
    }

    /**
     * 开始下载
     *
     * @param torrentsInfo
     * @return
     */
    public static Boolean start(TorrentsInfo torrentsInfo, Config config) {
        // (E1) 走统一封装(401/403+SID 自动重登一次)
        boolean b = apiPost("/api/v2/torrents/start", req -> req.form("hashes", torrentsInfo.getHash()),
                HttpResponse::isOk);
        if (b) {
            return true;
        }

        return apiPost("/api/v2/torrents/resume", req -> req.form("hashes", torrentsInfo.getHash()),
                HttpResponse::isOk);
    }

    @Override
    public List<TorrentsInfo> getTorrentsInfos() {
        // (E1) 解析成功但为空 → 返回空列表; 请求/解析异常 → 向上抛 RuntimeException,
        // 由上层区分"无任务"与"查询失败"(查询失败不得当作无任务放行并发上限/误判坏种)
        // (E1) 走统一封装(401/403+SID 自动重登一次)
        return apiGet("/api/v2/torrents/info", req -> req, res -> {
            HttpReq.assertStatus(res);
            List<TorrentsInfo> torrentsInfoList = new ArrayList<>();
            JsonArray jsonElements = GsonStatic.fromJson(res.body(), JsonArray.class);
            for (JsonElement jsonElement : jsonElements) {
                JsonObject jsonObject = jsonElement.getAsJsonObject();
                // (E1) 逐字段守护: get 可能返回 null 或 JsonNull, 跳过脏条目
                JsonElement tagsEl = jsonObject.get("tags");
                if (Objects.isNull(tagsEl) || tagsEl.isJsonNull()) {
                    continue;
                }
                String tags = tagsEl.getAsString();

                if (StrUtil.isBlank(tags)) {
                    continue;
                }

                String hash = getJsonString(jsonObject, "hash");
                String name = getJsonString(jsonObject, "name");
                String savePath = getJsonString(jsonObject, "save_path");
                if (hash == null || name == null) {
                    continue;
                }
                Long completed = getJsonLong(jsonObject, "completed");
                Long size = getJsonLong(jsonObject, "size");
                if (completed == null || size == null) {
                    continue;
                }
                JsonElement state = jsonObject.get("state");

                List<String> tagList = StrUtil.split(tags, ",", true, true);

                TorrentsInfo torrentsInfo = new TorrentsInfo();

                torrentsInfo.setState(Objects.isNull(state) || state.isJsonNull() ?
                        TorrentsStateEnum.downloading : EnumUtil.fromString(TorrentsStateEnum.class, state.getAsString(), TorrentsStateEnum.downloading)
                );

                torrentsInfo
                        .progress(completed, size)
                        .speed(
                                defaultLong(getJsonLong(jsonObject, "dlspeed")),
                                normalizeEta(getJsonLong(jsonObject, "eta"))
                        )
                        .setNumSeeds(toIntOrNull(getJsonLong(jsonObject, "num_seeds")))
                        .setName(name)
                        .setHash(hash)
                        .setDownloadDir(FileUtils.getAbsolutePath(savePath))
                        .setTags(tagList)
                        .setFiles(() ->
                                files(torrentsInfo, true, config)
                                        .stream()
                                        .filter(fileEntity -> fileEntity.getPriority() > 0)
                                        .map(FileEntity::getName)
                                        .toList());
                // 包含标签
                if (tagList.contains(TorrentsTags.ANI_RSS.getValue())) {
                    torrentsInfoList.add(torrentsInfo);
                    continue;
                }

                JsonElement category = jsonObject.get("category");
                if (Objects.isNull(category) || category.isJsonNull()) {
                    continue;
                }
                if (category.getAsString().equals(TorrentsTags.ANI_RSS.getValue())) {
                    torrentsInfoList.add(torrentsInfo);
                }
            }
            return torrentsInfoList;
        });
    }

    /**
     * (E1) 取字符串字段: 字段缺失/null/JsonNull 返回 null, 由调用方决定跳过
     */
    private static String getJsonString(JsonObject jsonObject, String key) {
        JsonElement el = jsonObject.get(key);
        if (Objects.isNull(el) || el.isJsonNull()) {
            return null;
        }
        return el.getAsString();
    }

    /**
     * (E1) 取数值字段: 字段缺失/null/JsonNull 或格式非法返回 null, 由调用方决定跳过
     */
    private static Long getJsonLong(JsonObject jsonObject, String key) {
        JsonElement el = jsonObject.get(key);
        if (Objects.isNull(el) || el.isJsonNull()) {
            return null;
        }
        try {
            return el.getAsLong();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long defaultLong(Long value) {
        return value == null ? 0L : value;
    }

    /** qB 的 eta 单位为秒，8640000 表示“未知”；负数同样视为未知 */
    private static Long normalizeEta(Long etaSeconds) {
        if (etaSeconds == null || etaSeconds < 0 || etaSeconds >= 8640000L) {
            return null;
        }
        return etaSeconds * 1000L;
    }

    private static Integer toIntOrNull(Long value) {
        return value == null ? null : value.intValue();
    }

    @Override
    public Boolean delete(TorrentsInfo torrentsInfo, Boolean deleteFiles) {
        String name = torrentsInfo.getName();
        String hash = torrentsInfo.getHash();
        try {
            List<FileEntity> files = files(torrentsInfo, false, config);
            boolean b = apiPost("/api/v2/torrents/delete",
                    req -> req.form("hashes", hash).form("deleteFiles", deleteFiles),
                    HttpResponse::isOk);
            if (!b) {
                return false;
            }

            // 剧场版不用进行残留的文件夹清理
            if (!ReUtil.contains(StringEnum.SEASON_REG, name)) {
                return true;
            }

            String downloadDir = torrentsInfo.getDownloadDir();

            List<File> dirList = files.stream()
                    .map(FileEntity::getName)
                    .map(File::new)
                    .map(File::getParent)
                    .filter(StrUtil::isNotBlank)
                    .map(s -> downloadDir + "/" + s)
                    .distinct()
                    .map(File::new)
                    .filter(File::exists)
                    .filter(File::isDirectory)
                    .toList();

            Boolean subtitleIndependentFolderEnabled = config.getSubtitleIndependentFolderEnabled();
            String subtitleIndependentFolderName = config.getSubtitleIndependentFolderName();

            // 清空剩余文件夹
            for (File file : dirList) {
                if (subtitleIndependentFolderEnabled) {
                    if (subtitleIndependentFolderName.equals(file.getName())) {
                        // 字幕独立文件夹 不进行删除
                        continue;
                    }
                }

                log.info("删除剩余文件夹: {}", file);
                try {
                    FileUtil.del(file);
                } catch (Exception e) {
                    log.info("删除失败: {}", file);
                    log.error(e.getMessage(), e);
                }
            }

            return true;
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            return false;
        }
    }

    @Override
    public Boolean rename(TorrentsInfo torrentsInfo) {
        String reName = torrentsInfo.getName();

        if (StrUtil.isBlank(reName) || !ReUtil.contains(StringEnum.SEASON_REG, reName)) {
            // 磁力种子元数据未到达时种子名仍是 40 位 hash（不含 SxxExx）：
            // 此时不能直接 start+return true——TorrentUtil 会据此打上 RENAME 标签，
            // 元数据到达后本轮已结束、下轮被标签跳过，文件永远不被重命名（目录名=规则名、文件=原名）。
            // 必须先确认文件列表已就绪，空列表表示元数据仍在获取，交由下轮重试。
            List<FileEntity> metaFiles = files(torrentsInfo, true, config);
            if (metaFiles.isEmpty()) {
                log.debug("{} 磁力链接还在获取元数据中，暂不开始/打标签", torrentsInfo.getHash());
                return false;
            }
            // 真正的剧场版 OR OVA（文件列表已就绪）直接开始任务
            Boolean start = start(torrentsInfo, config);
            Assert.isTrue(start, "开始任务失败 {}", reName);
            if (start) {
                log.info("开始任务 {}", reName);
            }
            return true;
        }

        String hash = torrentsInfo.getHash();


        Optional<Ani> aniOpt = downloadService.findAniByDownloadPath(torrentsInfo);

        if (aniOpt.isEmpty()) {
            log.error("未能获取番剧对象: {}", torrentsInfo.getName());
            return false;
        }

        Ani ani = aniOpt.get();

        // 检查是否为新版命名
        Integer namingVersion = ani.getNamingVersion();
        boolean isNamingV2 = namingVersion != null && namingVersion == 2;

        List<String> priorityKeywords = getPriorityKeywords(config, ani);

        List<FileEntity> files = files(torrentsInfo, true, config);

        if (!priorityKeywords.isEmpty()) {
            files = files.stream()
                    .sorted(Comparator.comparingInt(file -> {
                        String fileName = file.getName();
                        String mainName = FileUtil.mainName(fileName);
                        int minIndex = Integer.MAX_VALUE;
                        for (int i = 0; i < priorityKeywords.size(); i++) {
                            String priorityKeyword = priorityKeywords.get(i);
                            if (!mainName.contains(priorityKeyword)) {
                                continue;
                            }
                            minIndex = Math.min(minIndex, i);
                        }
                        return minIndex;
                    }))
                    .toList();
        }

        List<String> names = files.stream()
                .map(FileEntity::getName)
                .toList();

        if (files.isEmpty()) {
            log.debug("{} 磁力链接还在获取原数据中", hash);
            return false;
        }

        Boolean subtitleIndependentFolderEnabled = config.getSubtitleIndependentFolderEnabled();
        String subtitleIndependentFolderName = config.getSubtitleIndependentFolderName();

        List<String> newNames = new ArrayList<>();

        // 多集判定以「可识别的不同集数」为准（BaseDownload#isMultiEpisode），而非视频文件数量：
        // 单集种子常附带 NCOP/PV/菜单等视频文件，按文件数判断会把只有 1 集的条目误当合集
        List<String> videoNames = files.stream()
                .map(FileEntity::getName)
                .filter(name -> FileUtils.isVideoFormat(FileUtil.extName(name)))
                .toList();
        boolean isMultiFile = isMultiEpisode(videoNames);

        // 提交时缓存的来源集数偏移：多文件合集的源命名集数要平移成目标口径
        int episodeOffset = BaseDownload.cachedRssOffset(
                RenameCacheUtil.get(RSS_OFFSET_CACHE_PREFIX + StrUtil.nullToEmpty(hash).toLowerCase()));

        for (FileEntity fileEntity : files) {
            String name = fileEntity.getName();
            String ext = FileUtil.extName(name);
            boolean isSub = FileUtils.isSubtitleFormat(ext);

            String newPath;
            if (isMultiFile && isNamingV2) {
                // 多文件合集：从原始文件名提取集数（按来源偏移平移成目标口径）
                newPath = getFileReNameMulti(name, reName, isSub, episodeOffset);
            } else {
                // 单文件：使用原逻辑
                newPath = getFileReName(name, reName);
            }

            if (
                    FileUtils.isSubtitleFormat(newPath) &&
                            subtitleIndependentFolderEnabled &&
                            StrUtil.isNotBlank(subtitleIndependentFolderName)
            ) {
                // 字幕独立文件夹
                newPath = subtitleIndependentFolderName + "/" + newPath;
            }

            if (names.contains(newPath)) {
                continue;
            }
            if (newNames.contains(newPath)) {
                // 停止不必要的文件下载
                apiPost("/api/v2/torrents/filePrio",
                        req -> req.form("hash", hash)
                                .form("id", fileEntity.getIndex())
                                .form("priority", 0),
                        HttpResponse::isOk);
                continue;
            }
            newNames.add(newPath);

            // 文件名未发生改变
            if (name.equals(newPath)) {
                continue;
            }

            log.info("重命名 {} ==> {}", name, newPath);

            // newPath 在循环内被重赋值, 非 effectively-final, lambda 需要终态副本
            final String finalNewPath = newPath;
            Boolean b = apiPost("/api/v2/torrents/renameFile",
                    req -> req.form("hash", hash)
                            .form("oldPath", name)
                            .form("newPath", finalNewPath),
                    HttpResponse::isOk);
            Assert.isTrue(b, "重命名失败 {} ==> {}", name, newPath);
        }

        Boolean start = start(torrentsInfo, config);
        Assert.isTrue(start, "开始任务失败 {}", reName);
        log.info("开始任务 {}", reName);

        if (newNames.isEmpty()) {
            // 偏移条目与名称条目同一生命周期：rename 成功后一并清理（失败保留供下轮重试）
            RenameCacheUtil.remove(RSS_OFFSET_CACHE_PREFIX + StrUtil.nullToEmpty(hash).toLowerCase());
            return true;
        }

        // qb重命名具有延迟，等待重命名完成
        for (int i = 0; i < 10; i++) {
            ThreadUtil.sleep(1000);
            names = torrentsInfo.getFiles().get();
            if (new HashSet<>(names).containsAll(newNames)) {
                RenameCacheUtil.remove(RSS_OFFSET_CACHE_PREFIX + StrUtil.nullToEmpty(hash).toLowerCase());
                return true;
            }
        }

        log.warn("重命名貌似出现了问题？{}", reName);
        return false;
    }

    @Override
    public Boolean addTags(TorrentsInfo torrentsInfo, String tags) {
        String hash = torrentsInfo.getHash();
        // (E1) 走统一封装(401/403+SID 自动重登一次)
        return apiPost("/api/v2/torrents/addTags",
                req -> req.form("hashes", hash).form("tags", tags),
                res -> {
                    boolean ok = res.isOk();
                    if (!ok) {
                        log.error(res.body());
                    }
                    return ok;
                });
    }

    @Override
    public void updateTrackers(Set<String> trackers) {
        // (E1) 走统一封装(401/403+SID 自动重登一次)
        JsonObject preferences = apiGet("/api/v2/app/preferences", req -> req, res -> {
            int status = res.getStatus();
            boolean ok = res.isOk();
            Assert.isTrue(ok, "更新trackers失败 {}", status);
            String body = res.body();
            return GsonStatic.fromJson(body, JsonObject.class);
        });

        preferences.addProperty("add_trackers", CollUtil.join(trackers, "\n"));
        preferences.addProperty("add_trackers_enabled", true);

        apiPost("/api/v2/app/setPreferences",
                req -> req.form("json", GsonStatic.toJson(preferences)),
                res -> {
                    if (res.isOk()) {
                        log.info("qBittorrent 更新Trackers完成 共{}条", trackers.size());
                    } else {
                        log.error("qBittorrent 更新Trackers失败 {}", res.getStatus());
                    }
                    return null;
                });

    }

    @Override
    public void setSavePath(TorrentsInfo torrentsInfo, String path) {
        // (E1) 走统一封装(401/403+SID 自动重登一次)
        setSavePathByHash(torrentsInfo.getHash(), path);
    }

    private static void setSavePathByHash(String hash, String path) {
        apiPost("/api/v2/torrents/setAutoManagement",
                req -> req.form("hashes", hash).form("enable", false),
                res -> {
                    HttpReq.assertStatus(res);
                    return null;
                });
        apiPost("/api/v2/torrents/setSavePath",
                req -> req.form("hashes", hash).form("path", path),
                res -> {
                    HttpReq.assertStatus(res);
                    return null;
                });
    }

    /**
     * 跟进上游 #769：先让 qBittorrent 搬运种子文件，确认下载器状态与磁盘文件一致后才允许处理源目录。
     */
    public void moveCompletedTorrents(String oldPath, String newPath) {
        Path source = Path.of(oldPath).toAbsolutePath().normalize();
        Path target = Path.of(newPath).toAbsolutePath().normalize();
        List<CompletedTorrent> torrents = new ArrayList<>();
        Set<Path> torrentFiles = new HashSet<>();
        Set<Path> filesToVerifyAtTarget = new HashSet<>();

        for (CompletedTorrent torrent : fetchCompletedTorrents()) {
            Path savePath = torrentPath(torrent.savePath);
            Path contentPath = torrentPath(torrent.contentPath);
            boolean inSource = source.equals(savePath) || (contentPath != null && contentPath.startsWith(source));
            // 重试时，目标目录中已有的任务也可能在源目录留下同名文件。
            boolean inTarget = target.equals(savePath) && isAniRssTorrent(torrent);
            if (!inSource && !inTarget) {
                continue;
            }
            // 同目录中存在其他任务时，保留目录，避免把其文件当成附属文件搬走。
            Assert.isTrue(isAniRssTorrent(torrent) && (source.equals(savePath) || target.equals(savePath)),
                    "源目录仍有其他 qBittorrent 任务: {}", torrent.name);
            torrents.add(torrent);

            List<FileEntity> files = filesByHash(torrent.hash, false, ConfigUtil.CONFIG);
            Assert.notEmpty(files, "无法确认 qBittorrent 任务文件: {}", torrent.name);
            for (FileEntity file : files) {
                String name = file.getName();
                Assert.notBlank(name, "qBittorrent 任务包含空文件路径: {}", torrent.name);
                Path sourceFile = source.resolve(name).normalize();
                Assert.isTrue(sourceFile.startsWith(source) && !sourceFile.equals(source),
                        "qBittorrent 任务文件不在源目录下: {}", name);
                Path relative = source.relativize(sourceFile);
                torrentFiles.add(relative);
                torrentFiles.add(partialFile(relative));
                if (!Files.notExists(sourceFile, LinkOption.NOFOLLOW_LINKS)
                        || !Files.notExists(source.resolve(partialFile(relative)), LinkOption.NOFOLLOW_LINKS)) {
                    filesToVerifyAtTarget.add(relative);
                }
            }
        }

        if (torrents.isEmpty()) {
            return;
        }

        for (CompletedTorrent torrent : torrents) {
            // 重试时，已经排队或正在移动的任务继续由 qBittorrent 处理。
            if (torrent.state != TorrentsStateEnum.moving && !target.equals(torrentPath(torrent.savePath))) {
                log.info("修改保存位置 {} ==> {}", torrent.name, newPath);
                setSavePathByHash(torrent.hash, newPath);
            }
        }

        // 设置保存位置的响应只确认请求已受理。跨卷复制期间源文件可能仍然存在。
        Set<String> hashes = torrents.stream().map(t -> t.hash).collect(Collectors.toSet());
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        do {
            long moved = fetchCompletedTorrents().stream()
                    .filter(torrent -> hashes.contains(torrent.hash))
                    .filter(torrent -> hasMovedTo(torrent, target))
                    .count();
            if (moved == hashes.size()
                    && torrentFiles.stream().allMatch(relative -> Files.notExists(source.resolve(relative), LinkOption.NOFOLLOW_LINKS))
                    && filesToVerifyAtTarget.stream().allMatch(relative ->
                    Files.exists(target.resolve(relative)) || Files.exists(target.resolve(partialFile(relative))))) {
                return;
            }
            ThreadUtil.sleep(2000);
        } while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline);
        throw new IllegalStateException("未能确认 qBittorrent 已完成迁移，保留源目录: " + oldPath);
    }

    /** 获取任务快照。完结迁移依赖它区分空列表和查询失败，并读取 content_path。 */
    private static List<CompletedTorrent> fetchCompletedTorrents() {
        return apiGet("/api/v2/torrents/info", req -> req, res -> {
            HttpReq.assertStatus(res);
            List<CompletedTorrent> result = new ArrayList<>();
            JsonArray jsonElements = GsonStatic.fromJson(res.body(), JsonArray.class);
            for (JsonElement jsonElement : jsonElements) {
                JsonObject jsonObject = jsonElement.getAsJsonObject();
                String hash = getJsonString(jsonObject, "hash");
                String name = getJsonString(jsonObject, "name");
                if (hash == null || name == null) {
                    continue;
                }
                JsonElement stateEl = jsonObject.get("state");
                TorrentsStateEnum state = Objects.isNull(stateEl) || stateEl.isJsonNull()
                        ? TorrentsStateEnum.downloading
                        : EnumUtil.fromString(TorrentsStateEnum.class, stateEl.getAsString(), TorrentsStateEnum.downloading);
                result.add(new CompletedTorrent(
                        hash,
                        name,
                        getJsonString(jsonObject, "save_path"),
                        getJsonString(jsonObject, "content_path"),
                        getJsonString(jsonObject, "tags"),
                        getJsonString(jsonObject, "category"),
                        state
                ));
            }
            return result;
        });
    }

    private static boolean isAniRssTorrent(CompletedTorrent torrent) {
        String label = TorrentsTags.ANI_RSS.getValue();
        return label.equals(torrent.category) || StrUtil.split(torrent.tags, ",", true, true).contains(label);
    }

    /** 获取启用未完成文件后缀时的文件路径。 */
    private static Path partialFile(Path path) {
        return path.resolveSibling(path.getFileName() + ".!qB");
    }

    /** 同时检查配置的保存路径和下载器报告的实际内容位置。 */
    private static boolean hasMovedTo(CompletedTorrent torrent, Path target) {
        Path content = torrentPath(torrent.contentPath);
        return torrent.state != TorrentsStateEnum.moving && target.equals(torrentPath(torrent.savePath))
                && content != null && content.startsWith(target);
    }

    /** 将下载器返回的路径转换成可比较的本地路径。没有元数据时内容路径可能为空。 */
    private static Path torrentPath(String path) {
        return StrUtil.isBlank(path) ? null : Path.of(FileUtils.getAbsolutePath(path)).normalize();
    }

    private record CompletedTorrent(String hash, String name, String savePath, String contentPath,
                                    String tags, String category, TorrentsStateEnum state) {
    }


    @Data
    @Accessors(chain = true)
    public static class FileEntity {
        private Integer index;
        private String name;
        private Long size;
        /**
         * 1 允许下载。2 禁止下载
         */
        private Integer priority;
    }

    private static List<String> getPriorityKeywords(Config config, Ani ani) {
        Boolean priorityKeywordsEnable = config.getPriorityKeywordsEnable();
        Boolean customPriorityKeywordsEnable = ani.getCustomPriorityKeywordsEnable();

        if (customPriorityKeywordsEnable) {
            return ani.getCustomPriorityKeywords();
        }

        if (priorityKeywordsEnable) {
            return config.getPriorityKeywords();
        }

        return new ArrayList<>();
    }


}
