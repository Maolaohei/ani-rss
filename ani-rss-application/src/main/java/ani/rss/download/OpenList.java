package ani.rss.download;

import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.FileUtils;
import ani.rss.commons.GsonStatic;
import ani.rss.download.openlist.files.EpisodeScanResult;
import ani.rss.download.openlist.files.OpenListFilePort;
import ani.rss.download.openlist.files.OpenListFileService;
import ani.rss.download.openlist.policy.OpenListPolicy;
import ani.rss.download.openlist.runtime.OpenListCancellationSignal;
import ani.rss.download.openlist.runtime.OpenListDownloadPathResolver;
import ani.rss.download.openlist.runtime.OpenListRuntimeState;
import ani.rss.download.openlist.runtime.OpenListRuntimeView;
import ani.rss.download.openlist.residual.CleanResult;
import ani.rss.download.openlist.residual.OpenListResidualPort;
import ani.rss.download.openlist.residual.OpenListResidualService;
import ani.rss.download.openlist.residual.ResidualSnapshot;
import ani.rss.download.openlist.residual.TempDirCleanupSweeper;
import ani.rss.download.openlist.residual.TempDirDeleteResult;
import ani.rss.download.openlist.residual.TempDirResidualSnapshot;
import ani.rss.entity.*;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.StringEnum;
import ani.rss.service.LocalStateCache;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.DownloadHistory;
import ani.rss.util.other.FailedDownloadQueue;
import ani.rss.util.other.NotificationUtil;
import ani.rss.util.other.OfflinePlanStore;
import ani.rss.util.other.RenameUtil;
import ani.rss.util.other.TaskFailureHumanizer;
import ani.rss.util.other.TempDirCleanupStore;
import ani.rss.util.other.TempDirResidualPolicy;
import ani.rss.util.other.MagnetTorrentUtil;
import ani.rss.util.other.TorrentPlanMatcher;
import ani.rss.util.other.TorrentPlanUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.date.DateTime;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.thread.ExecutorBuilder;
import cn.hutool.core.thread.NamedThreadFactory;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.Method;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import ani.rss.util.other.TorrentMetadata;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.*;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Slf4j
@Service
public class OpenList implements BaseDownload, OfflineDownloader, OpenListRuntimeView {
    private Config config;

    /**
     * 网盘 API 客户端（认证/限流/fs/task 接口），从本类拆出
     */
    private final OpenListApi api = new OpenListApi();

    /**
     * 外部取消信号的组成：调度器只在构造时注入，避免下载模块反向依赖 RssTask。
     */
    private final OpenListCancellationSignal cancellationSignal;
    private final OpenListDownloadPathResolver downloadPathResolver;
    private final OpenListResidualService residualService;
    private final OpenListRuntimeState runtimeState = OpenListRuntimeState.INSTANCE;
    private final OpenListFileService fileService;
    /**
     * 临时目录清理债务巡检：负责把「移动成功但删除失败」的残留补做完。
     */
    private final TempDirCleanupSweeper tempDirCleanupSweeper;

    @Autowired
    public OpenList(OpenListCancellationSignal cancellationSignal,
                    OpenListDownloadPathResolver downloadPathResolver) {
        this.cancellationSignal = cancellationSignal == null
                ? OpenListCancellationSignal.NONE
                : cancellationSignal;
        this.downloadPathResolver = downloadPathResolver == null
                ? OpenListDownloadPathResolver.NONE
                : downloadPathResolver;
        this.residualService = new OpenListResidualService(new ResidualHost());
        this.fileService = new OpenListFileService(new FileHost());
        this.tempDirCleanupSweeper = new TempDirCleanupSweeper(new ResidualHost());
    }

    /**
     * 纯单元测试、预览和工具类使用的无外部取消信号实例。
     */
    public OpenList() {
        this(OpenListCancellationSignal.NONE, OpenListDownloadPathResolver.NONE);
    }

    /**
     * 独立长任务池：OpenList 离线等待（最长 60 分钟）在此执行，不再占用 RSS 主线程池。
     * daemon 线程：JVM 退出不阻塞；并发离线任务数 2~4。
     * (E12) 显式 ThreadPoolExecutor + 有界队列(32) + AbortPolicy: 队列满时提交立即失败,
     * 由 submit 处的 catch 释放占位并返回失败, 不再让任务无限排队后"预判超时"误杀。
     */
    private static final ExecutorService OFFLINE_WAIT_POOL = new java.util.concurrent.ThreadPoolExecutor(
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)),
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)),
            0L, TimeUnit.MILLISECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(32),
            runnable -> {
                Thread thread = new Thread(runnable, "openlist-offline-wait");
                thread.setDaemon(true);
                return thread;
            },
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /**
     * 期望文件计划的后台解析线程。
     * <p>
     * 磁力链要先把元数据抓下来才能得到文件清单（最长等 60s，见
     * {@link MagnetTorrentUtil#resolve}），绝不能放在"提交即受理"的提交路径上，
     * 也不能占住等诗线程——否则一次冷门种子会把整个离线流水线拖慢。
     * 单线程 + 有界队列：解析本身已 `synchronized` 串行，多线程无意义；
     * 队列满时直接丢弃本次计划（功能退化为旧启发式，不影响下载）。
     */
    private static final ExecutorService PLAN_RESOLVE_POOL = ExecutorBuilder.create()
            .setCorePoolSize(1)
            .setMaxPoolSize(1)
            .setWorkQueue(new LinkedBlockingQueue<>(64))
            .setThreadFactory(new NamedThreadFactory("openlist-plan-resolve", true))
            .setHandler(new ThreadPoolExecutor.DiscardPolicy())
            .build();

    // 按 infoHash 串行，不同 hash 可并行（ReentrantLock 以便安全回收，见 releaseDownloadLock）
    private static final ConcurrentHashMap<String, ReentrantLock> DOWNLOAD_LOCKS = new ConcurrentHashMap<>();
    /** 当前离线等待进度（任务管理器，仅展示用——多任务并行时只显示最后更新的一个） */
    private static final AtomicReference<OfflineWaitSnapshot> offlineWaitSnapshot = new AtomicReference<>();
    /**
     * 每个「进行中」离线任务占用的临时目录名（hash → 目录名集合）。
     * 残留清理的保护判定必须用这个多槽集合：单槽快照在并行离线时只保护最后一个任务，
     * 一键清理会整树删掉其它在途下载目录（含未完成媒体）。
     */
    private static final ConcurrentHashMap<String, Set<String>> ACTIVE_TEMP_DIRS_BY_HASH = new ConcurrentHashMap<>();
    /** 用户取消时按 hash 记录取销请求(E6): shouldAbortWait 只查当前任务自身 hash, 新提交不得清除其它 hash 的标记 */
    private static final Set<String> CANCEL_REQUESTED_HASHES = ConcurrentHashMap.newKeySet();

    /**
     * 残留治理（离线任务残留 + 临时目录残留）已拆到 {@link OpenListResidualService}：
     * 这里只保留兼容入口，控制器、调度器与既有测试的调用点不变。
     */
    public ResidualSnapshot scanOfflineResiduals(boolean allowRemote) {
        return residualService.scanOfflineResiduals(allowRemote);
    }

    public ResidualSnapshot getResidualSnapshot() {
        return residualService.getResidualSnapshot();
    }

    public TempDirResidualSnapshot getTempDirResidualSnapshot() {
        return residualService.getTempDirResidualSnapshot();
    }

    public TempDirResidualSnapshot scanTempDirResiduals(boolean allowRemote) {
        return residualService.scanTempDirResiduals(allowRemote);
    }

    public CleanResult cleanOfflineResiduals(boolean includeActive) {
        return residualService.cleanOfflineResiduals(includeActive);
    }

    public CleanResult cleanTempDirResiduals() {
        return residualService.cleanTempDirResiduals();
    }

    /**
     * 残留模块的宿主适配：把网盘列举/删除、离线任务操作与运行态暴露给 {@link OpenListResidualService}，
     * 让残留模块只依赖 {@link OpenListResidualPort}，不再反向引用本类。
     */
    private final class ResidualHost implements OpenListResidualPort {
        @Override
        public List<OpenListFileInfo> list(String path, boolean refresh) {
            return fsList(path, refresh);
        }

        @Override
        public List<OpenListFileInfo> listForCleanup(String path) {
            return fsListForCleanup(path);
        }

        @Override
        public List<OpenListTaskInfo> undoneTasks() {
            return taskUnDoneList();
        }

        @Override
        public List<OpenListTaskInfo> doneTasks() {
            return taskDoneList();
        }

        @Override
        public void cancelTask(String tid) {
            taskCancel(tid);
        }

        @Override
        public void deleteTask(String tid) {
            taskDelete(tid);
        }

        @Override
        public TempDirDeleteResult deleteTempDir(String savePath, String tempDirName) {
            return cleanupTempDownloadDir(savePath, tempDirName, true);
        }

        @Override
        public long listingCooldownRemainingMs() {
            return OpenListApi.listingCooldownRemainingMs();
        }

        @Override
        public boolean loggedIn() {
            return config != null;
        }

        @Override
        public Set<String> currentInfoHashes() {
            return Set.copyOf(runtimeState.currentInfoHashes());
        }

        @Override
        public Set<String> activeTempDirNames() {
            // 多槽保护：并行离线时每个任务占用的临时目录都要登记
            Set<String> names = new HashSet<>();
            for (Set<String> dirs : ACTIVE_TEMP_DIRS_BY_HASH.values()) {
                names.addAll(dirs);
            }
            return names;
        }

        @Override
        public List<String> offlineWaitNames() {
            OfflineWaitSnapshot wait = offlineWaitSnapshot.get();
            if (wait == null) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            if (StrUtil.isNotBlank(wait.getTempDirName())) {
                names.add(wait.getTempDirName());
            }
            if (StrUtil.isNotBlank(wait.getTitle())) {
                names.add(wait.getTitle());
            }
            return names;
        }

        @Override
        public OpenListDownloadPathResolver pathResolver() {
            return downloadPathResolver;
        }

        @Override
        public void recoverOfflinePlans() {
            OpenList.this.recoverOfflinePlans();
        }
    }

    /**
     * files 模块的宿主适配：把扫描/命名/移动/删除/历史与运行态读取收成窄接口，
     * 登录态 config、缓存与 API 客户端仍留在本类。
     */
    private final class FileHost implements OpenListFilePort {
        @Override
        public List<OpenListFileInfo> findFiles(String path) {
            return OpenList.this.findFiles(path);
        }

        @Override
        public List<OpenListFileInfo> findEpisodeFiles(String dir, String reName) {
            return OpenList.this.findEpisodeFiles(dir, reName);
        }

        @Override
        public List<OpenListFileInfo> expectedEpisodeVideos(List<OpenListFileInfo> files,
                                                            List<Double> expectedEpisodes,
                                                            Integer expectedSeason,
                                                            int episodeOffset) {
            return OpenList.this.expectedEpisodeVideos(files, expectedEpisodes, expectedSeason, episodeOffset);
        }

        @Override
        public List<OpenListFileInfo> findCloudDownloadFiles() {
            return OpenList.this.findCloudDownloadFiles();
        }

        @Override
        public String resolveCloudDownloadDir() {
            return OpenList.this.resolveCloudDownloadDir();
        }

        @Override
        public List<OpenListFileInfo> findCloudDownloadEpisodeVideos(List<OpenListFileInfo> cloudFiles,
                                                                     String cloudDir,
                                                                     List<Double> expectedEpisodes,
                                                                     Integer expectedSeason,
                                                                     List<String> titleTokens,
                                                                     int episodeOffset) {
            return OpenList.this.findCloudDownloadEpisodeVideos(
                    cloudFiles, cloudDir, expectedEpisodes, expectedSeason, titleTokens, episodeOffset);
        }

        @Override
        public String describeVideos(List<OpenListFileInfo> videos) {
            return OpenList.this.describeVideos(videos);
        }

        @Override
        public String extractEpisodeFromFileName(String name) {
            return OpenList.this.extractEpisodeFromFileName(name);
        }

        @Override
        public String extractSubtitleLangSuffix(String name) {
            return OpenList.this.extractSubtitleLangSuffix(name);
        }

        @Override
        public String collectionEpisodeReName(String originalName, String reName, Integer season, int episodeOffset) {
            return OpenList.this.collectionEpisodeReName(originalName, reName, season, episodeOffset);
        }

        @Override
        public boolean loggedIn() {
            return config != null;
        }

        @Override
        public Boolean renameEnabled() {
            return config == null ? null : config.getRename();
        }

        @Override
        public Optional<List<OpenListFileInfo>> listDirectChildrenCached(String path) {
            try {
                return Optional.of(api.listDirectChildrenCached(path));
            } catch (OpenListApi.OpenListDirNotFoundException e) {
                return Optional.empty();
            }
        }

        @Override
        public List<OpenListFileInfo> listDirectChildrenStrict(String path) {
            return OpenListApi.inJudgementPath(() -> api.listDirectChildrenStrict(path, true));
        }

        @Override
        public List<OpenListFileInfo> listStrict(String path) {
            return api.fsListStrict(path, true);
        }

        @Override
        public void invalidateListCache(String... paths) {
            api.invalidateFindFilesCache(paths);
        }

        @Override
        public void fsBatchRename(List<Map<String, String>> renameObjects, String dir) {
            OpenList.this.fsBatchRename(renameObjects, dir);
        }

        @Override
        public void fsMove(String srcDir, String dstDir, List<String> names) {
            OpenList.this.fsMove(srcDir, dstDir, names);
        }

        @Override
        public void mkdir(String path) {
            OpenList.this.mkdir(path);
        }

        @Override
        public TempDirDeleteResult cleanupTempDownloadDir(String savePath, String tempDirName) {
            return OpenList.this.cleanupTempDownloadDir(savePath, tempDirName, true);
        }

        @Override
        public void cleanupCloudDownloadEmptyDirs(Set<String> sourceDirs) {
            OpenList.this.cleanupCloudDownloadEmptyDirs(sourceDirs);
        }

        @Override
        public List<OpenListFileInfo> findCloudDownloadFilesStrict() {
            return OpenList.this.findCloudDownloadFilesStrict();
        }

        @Override
        public boolean listingCoolingDown() {
            return OpenListApi.isListingCoolingDown();
        }

        @Override
        public void logListingCooldownSkip() {
            OpenListApi.logCooldownSkipOnce("归位对账");
        }

        @Override
        public long listingCooldownRemainingMs() {
            return OpenListApi.listingCooldownRemainingMs();
        }

        @Override
        public void recordHistory(Ani ani, Item item, String note) {
            OpenList.this.recordHistory(ani, item, note);
        }

        @Override
        public void appendEpisodes(String aniId, String savePath, Set<String> keys) {
            LocalStateCache.appendEpisode(aniId, savePath, keys);
        }

        @Override
        public void recordPlanGap(Ani ani, Item item, String raw) {
            try {
                FailedDownloadQueue.record(
                        ani == null ? null : ani.getId(),
                        ani == null ? null : ani.getTitle(),
                        item == null ? null : item.getReName(),
                        item == null ? null : item.getInfoHash(),
                        raw);
            } catch (Exception e) {
                log.debug("记录缺文件失败队列失败: {}", e.getMessage());
            }
        }

        @Override
        public void notifyDownloadCompleted(Ani ani, String message) {
            NotificationUtil.send(config, ani, message, NotificationStatusEnum.DOWNLOAD_END);
        }

        @Override
        public void recordRelocateUncertain() {
            uncertainRelocate.incrementAndGet();
        }

        @Override
        public void recordSuccess() {
            outcomeSuccess.incrementAndGet();
        }

        @Override
        public EpisodeValidation validateCollectionEpisodes(List<Double> expected,
                                                            List<OpenListFileInfo> actualVideos) {
            OpenList.EpisodeValidation validation = OpenList.this.validateCollectionEpisodes(expected, actualVideos);
            return new EpisodeValidation(validation.expected(), validation.matched(), validation.missing());
        }
    }

    /**
     * 提交成功后的分级轮询间隔：20s -> 1min -> 5min -> 10min
     * 避免 2s 打爆 OpenList API。
     */
    private static final long POLL_INTERVAL_20S_MS = TimeUnit.SECONDS.toMillis(20);
    private static final long POLL_INTERVAL_1M_MS = TimeUnit.MINUTES.toMillis(1);
    private static final long POLL_INTERVAL_5M_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long POLL_INTERVAL_10M_MS = TimeUnit.MINUTES.toMillis(10);

    /**
     * 列出网盘目录下文件路径(递归, 60s 缓存), 供"本地已下载"判断使用。
     * 下载目录是网盘虚拟路径(本地文件系统不可见), 需通过 API 检查文件真实存在。
     */
    public List<String> listFileNames(String dirPath) {
        return api.listFileNames(dirPath);
    }

    /**
     * 严格版列举：查询失败时抛出，供预览区分"目录确实为空"与"查询失败"
     */
    @Override
    public List<String> listFileNamesStrict(String dirPath) {
        return api.listFileNamesStrict(dirPath);
    }

    /**
     * 只读探测直接子项（自检用）。
     * <p>
     * 用<b>单层</b> {@code fs/list}（{@code fsListStrict}）而非递归的 findFilesStrict：
     * 自检只需要知道"这个目录在不在"。目录不存在会抛
     * {@link OpenListApi.OpenListDirNotFoundException}（业务结果，不参与熔断、不重试），
     * 其余异常（超时/5xx/冷却中）原样上抛。
     * <p>
     * 不计入"单轮列举预算"（预算只在递归列举的 buildFileList 里累加），
     * 但会走令牌桶限流。
     */
    @Override
    public List<String> probeDirectChildren(String dirPath) {
        String path = normalizeOpenListPath(dirPath);
        return api.fsListStrict(path, false).stream()
                .map(OpenListFileInfo::getName)
                .filter(StrUtil::isNotBlank)
                .toList();
    }

    /**
     * 严格版文件列举（含大小/修改时间），供媒体库展示网盘内容
     */
    @Override
    public List<OpenListFileInfo> listFilesStrict(String dirPath) {
        return api.listFilesStrict(dirPath);
    }

    private static final long TIMEOUT_FILE_STABILITY_WAIT_MS = 2000L;

    /**
     * 任务 SUCCESS/文件就绪后，115 落盘可能滞后于任务状态：扫描为空时不立即判失败，
     * 在该宽限窗口内绕缓存重扫，避免「先记失败→文件后到→下一轮被递归已存在判定认领→文件滞留子目录」。
     */
    private static final long POST_SUCCESS_FILE_GRACE_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long POST_SUCCESS_FILE_GRACE_POLL_MS = TimeUnit.SECONDS.toMillis(15);

    /**
     * P1「完成前复核」的触发点：占离线等待窗口的比例，整轮最多按这几个点各跑一次。
     * <p>
     * <b>为什么不是"每次轮询都跑"</b>（原实现）：{@code planScan} 内部是递归列举
     * （请求数 = 1 + 子目录数，未命中还会继续扫最终目录与云下载目录），
     * 每轮都跑等于把请求量乘以轮询次数；一次网盘抖动就能把整条等待链拖垮。
     * <p>
     * <b>为什么也不能"只跑一次、且必须等很久"</b>：115 的"假 Running / 报部分成功"
     * 通常在提交后很早就文件齐了，复核必须<b>早做</b>才有价值，晚了就只剩白等离线超时。
     * <p>
     * 比例点同时满足两者：<b>早</b>（第一个点取 0，提交后立刻可命中"文件早就在盘上"的形态，
     * 例如复用已有任务/残留文件）、<b>少</b>（次数恒为 3，与等待时长、轮询次数无关）、
     * <b>可伸缩</b>（跟随 {@code alistDownloadTimeout}：1 分钟窗口 → 0s/15s/36s，
     * 30 分钟窗口 → 0s/7.5min/18min）。
     */
    private static final double[] PLAN_EARLY_CHECK_RATIOS = {0.0, 0.25, 0.6};

    /**
     * P1 复核的第 {@code index} 个触发点是否已到期。
     * <p>
     * 抽成纯函数是为了让"短窗口也必须有机会复核"这条不变量可被单测直接固化——
     * 曾经用"轮询下标 &ge; 3"当门槛，在 {@code alistDownloadTimeout=1}（1 分钟）下
     * 轮询根本走不到第 3 次，早退路径被静默关闭，只表现为"文件明明齐了却等到超时"。
     *
     * @param index     第几个触发点（0 起；超出预算返回 false）
     * @param elapsedMs 已等待毫秒
     * @param waitMs    整个离线等待窗口毫秒
     */
    static boolean planEarlyCheckDue(int index, long elapsedMs, long waitMs) {
        if (index < 0 || index >= PLAN_EARLY_CHECK_RATIOS.length || waitMs <= 0) {
            return false;
        }
        return elapsedMs >= (long) (waitMs * PLAN_EARLY_CHECK_RATIOS[index]);
    }

    /** P1 复核的整轮次数上界（与等待时长、轮询次数无关）。 */
    static int planEarlyCheckBudget() {
        return PLAN_EARLY_CHECK_RATIOS.length;
    }

    // ---- v3 三态判定可观测计数（自检页读这些，见 DoctorController）----
    /** 判定为成功（最终文件已确认 + 临时目录已删 + 记录已落盘）的次数 */
    private static final java.util.concurrent.atomic.AtomicLong outcomeSuccess =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /**
     * 判定为「存疑」的次数（保留现场，下轮重做归位，绝不重下）。
     * <p>
     * 这是 v3 之后<b>最需要被看见</b>的一个数：它长期只增不减说明网盘一直在抖，
     * 而不是"下载都失败了"——两者在旧口径下都会显示成失败。
     */
    private static final java.util.concurrent.atomic.AtomicLong outcomeUncertain =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /** 真正判为失败（本地可确定不可恢复）的次数 */
    private static final java.util.concurrent.atomic.AtomicLong outcomeFailed =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /** P1「完成前复核」实际执行次数（v3 起整轮最多 1 次） */
    private static final java.util.concurrent.atomic.AtomicLong planEarlyChecks =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /** 存疑成因：归位校验未通过（rename/move 没搬成 / 确认缺名） */
    private static final java.util.concurrent.atomic.AtomicLong uncertainRelocate =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /** 存疑成因：等待期结束仍无完成信号（含超时终检未通过） */
    private static final java.util.concurrent.atomic.AtomicLong uncertainWaitExpired =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /** 存疑成因：读失败 / 冷却 / 限流 / 未预期异常 */
    private static final java.util.concurrent.atomic.AtomicLong uncertainReadFailure =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /** 存疑成因：任务状态 Failed/Error/Canceled 或 10008 去重死锁或重试耗尽 */
    private static final java.util.concurrent.atomic.AtomicLong uncertainTaskState =
            new java.util.concurrent.atomic.AtomicLong(0L);

    /**
     * fsMove 后顶层校验失败时的重试次数与间隔（990009 异步移动/并发冲突下 move 可能假成功）
     */
    private static final int MOVE_VERIFY_MAX_ATTEMPTS = 3;
    private static final long MOVE_VERIFY_RETRY_DELAY_MS = TimeUnit.SECONDS.toMillis(5);
    /**
     * 异步删除（115 的 990009=已受理）落地所需的最短观察窗：回读确认失败后短等这么久再读一次。
     * <p>
     * 取 500ms 的理由：正常异步删除通常瞬间落地，等一次就能把绝大多数收尾判成"已确认"；
     * 而收尾线程不宜长睡（离线槽位紧张正是限流主因），更长的重试属于清理巡检。
     */
    private static final long ASYNC_REMOVE_VERIFY_DELAY_MS = 500L;

    /**
     * 115/OpenList 返回「任务已存在(10008)」后，短时间内禁止对同一 magnet 再 add。
     * 避免 DownloadService 外层 10 次重试把 115 打爆并误报坏种。
     */
    private static final long DUPLICATE_MAGNET_COOLDOWN_MS = TimeUnit.MINUTES.toMillis(30);

    /**
     * 10008 重提达上限后进入长冷却：115 云端对该 hash 存在去重记录，
     * 且 AList 侧无任务可删（task/info 404 / 任务列表无记录），删除重提无效。
     * 冷却期间跳过提交与等待，提示用户手动清理。
     */
    private static final long DUPLICATE_MAGNET_LONG_COOLDOWN_MS = TimeUnit.HOURS.toMillis(24);

    /**
     * 卡住任务（115 中存在但不下载）单轮流程内最多删除并重新提交的次数。
     * 超过上限后按原有失败逻辑收尾，避免无限循环。
     */
    private static final int MAX_STUCK_RESUBMIT = 2;

    /**
     * 「提交即 Failed + 10008」的<b>跨轮</b>连续计数（key = infoHash）。
     * <p>
     * 为什么必须跨轮：{@code ctx.instantDuplicateFails} 是单轮上下文，
     * 而 10008 死锁每轮只发生一次——计数永远停在 1，{@code >= 2} 的死锁分支永远进不去。
     * 线上表现就是：每 35 分钟提交一次 → 10008 Failed → 等 240 分钟 → 存疑 → 再来一轮，
     * 24h 里 24 次「添加下载」、18 次「任务已存在(10008)」、12 次 task/info 404，
     * 既不通知也不进失败队列（UNCERTAIN 的语义是"保留现场"，可这里根本没有可保留的东西）。
     * <p>
     * 只有「提交即 Failed 且找不到可复用进行中任务」才算一击；正常复用进行中任务不计数，
     * 否则会把"云端正在跑"误判成死锁。
     */
    private static final Map<String, Integer> DUPLICATE_LOCK_STRIKES = new ConcurrentHashMap<>();

    /** 跨轮达到该击数即认定 115 云端 hash 去重死锁 */
    private static final int MAX_DUPLICATE_LOCK_STRIKES = 2;

    /**
     * 本次新提交任务无任何进度变化达到该时长，判定为卡住，触发删除+重新提交。
     */
    private static final long STALL_DETECT_MS = TimeUnit.MINUTES.toMillis(10);

    /**
     * 视频文件按大小降序（多版本取最大者为本体）
     */
    private static final Comparator<OpenListFileInfo> FILE_SIZE_DESC =
            Comparator.comparingLong(OpenListFileInfo::getSize).reversed();

    /**
     * v3 三态判定：取代原来的 {@code Boolean}。
     * <p>
     * <b>为什么必须三态</b>：在 {@code Boolean} 下，"网盘抖动（TLS 超时 / 500 / 冷却中）"
     * 与"网盘上确实没有"都收敛成 {@code false}，于是"查不清"被当成"没有"——
     * 清 pending、写失败队列、下轮重下，而文件其实已经躺在网盘上
     * （2026-09-18 删记录重下事故的形状）。
     * <p>
     * <b>语义边界（严格照此判定，不得放宽）</b>：
     * <ul>
     *   <li>{@link #SUCCESS}：最终文件已在 savePath 顶层被<b>确认</b>（单层列举命中），
     *       且临时目录已强制删除、种子记录已 promote。三者由同一次归位动作产生，不跨轮拼接。</li>
     *   <li>{@link #UNCERTAIN}：<b>默认态，覆盖其余一切</b>——rename/move 抛异常（含冷却、限流、超时）、
     *       计划为空、等待期结束仍无完成信号、确认那一次读失败、确认部分缺失、
     *       任务状态 Failed/Error/Canceled、10008 去重死锁、自动重试次数耗尽。
     *       统一处置：<b>保留</b> pending、计划快照、临时目录、网盘文件、种子记录；
     *       不重下、不删、不写失败队列、不发失败通知；只记日志 + 计数 + 成因。
     *       下一轮用计划快照<b>重做归位</b>（不是重新提交离线任务）。</li>
     *   <li>{@link #FAILED}：<b>收紧到只剩"本地可确定"</b>——infoHash 解析失败、
     *       种子记录写入失败、提交返回明确业务失败（非 10008、非瞬时）、用户显式取消（独立态）。</li>
     * </ul>
     * 用户显式取消不在此枚举内单独表达：它优先级最高，由
     * {@link #finalizeOfflineDownload} 的取消分支拦截（清 pending、不记失败、不发通知）。
     */
    enum Outcome {
        /** 最终文件已确认 + 临时目录已删 + 种子记录已落盘 */
        SUCCESS,
        /** 查不清 / 没搬成 / 没等到：一律保留现场，下轮重做归位，绝不重下 */
        UNCERTAIN,
        /** 本地即可确定不可恢复 */
        FAILED
    }

    @Override
    public boolean isOffline() {
        return true;
    }

    @Override
    public Boolean login(Boolean test, Config config) {
        this.config = config;
        api.setConfig(config);
        String host = config.getDownloadToolHost();
        String password = config.getDownloadToolPassword();
        if (StrUtil.isBlank(host) || StrUtil.isBlank(password)) {
            log.warn("OpenList 未配置完成");
            return false;
        }
        String downloadPath = config.getDownloadPathTemplate();
        Assert.notBlank(downloadPath, "未设置下载位置");
        String provider = config.getProvider();
        Assert.notBlank(provider, "请选择 Driver");
        try {
            return postApi("me")
                    .setMethod(Method.GET)
                    .thenFunction(res -> {
                        if (!res.isOk()) {
                            log.error("登录 OpenList 失败");
                            return false;
                        }
                        JsonObject jsonObject = GsonStatic.fromJson(res.body(), JsonObject.class);
                        if (jsonObject.get("code").getAsInt() != 200) {
                            log.error("登录 OpenList 失败");
                            return false;
                        }
                        // 非测试登录：异步启动回扫。失败不影响登录成功。
                        if (!Boolean.TRUE.equals(test)) {
                            residualService.scheduleStartupResidualScan();
                            // 重启接管：把上一进程遗留的"删除临时目录"债务补做完。
                            // 冷却期/未登录由巡检自己判断，这里只负责尽快跑一次。
                            ThreadUtil.execAsync(OpenList.this::sweepTempDirCleanup);
                        }
                        return true;
                    });
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.error(e.getMessage(), e);
            log.error("登录 OpenList 失败 {}", message);
        }
        return false;
    }

    @Override
    public List<TorrentsInfo> getTorrentsInfos() {
        return List.of();
    }

    @Override
    public Boolean download(Ani ani, Item item, String savePath, File torrentFile) {
        return downloadInternal(ani, item, savePath, torrentFile, null);
    }

    /**
     * 添加合集（手动上传种子文件）的离线下载入口：
     * 复用订阅离线全链路（提交/等待/10008/卡住重提/超时/任务管理器进度），
     * 收尾按「预览计划」归位 —— 仅预览匹配的文件重命名后移动到下载目录顶层,
     * 未匹配文件(特典/排除项)随临时目录强制清理, 效果与 qBittorrent 的 filePrio=0 一致。
     *
     * @param ani         合集弹窗的订阅信息
     * @param plan        预览结果(title=种子内路径, reName=最终命名, length=文件大小, episode=解析集数)
     * @param savePath    下载位置
     * @param torrentFile 种子文件
     * @param torrentName 种子根目录名(TorrentMetadata.getName(), 作为网盘临时目录名)
     * @return 提交即受理, true=已提交(等待在后台进行)
     */
    public Boolean downloadCollection(Ani ani, List<Item> plan, String savePath, File torrentFile, String torrentName) {
        Assert.notEmpty(plan, "合集预览结果为空");
        Assert.notNull(ani, "合集信息为空");
        // message 为 null 时 NotificationUtil.send 会 unboxing NPE: 未显式关闭则默认开启
        ani.setMessage(!Boolean.FALSE.equals(ani.getMessage()));
        Item item = buildCollectionItem(plan, torrentName);
        return downloadInternal(ani, item, savePath, torrentFile, plan);
    }

    /**
     * 由预览计划构造离线下载用合成 Item:
     * title=种子根目录名(isCollection 分支用它做临时目录名),
     * reName=模板基名(预览首个文件的 reName 主名, 含 SxxExx, 供季数解析/日志/通知),
     * episodeRange=预览集数集(驱动等待期就绪判定与缺集校验)。
     * <p>
     * 总集数为 1 时不写 episodeRange：下游一律以「episodeRange 非空」判定合集
     * （临时目录用原标题、缺集校验、合集完成通知、合集优先去重），
     * 只有 1 集的条目应作为单集处理，否则会被误判为合集。
     */
    Item buildCollectionItem(List<Item> plan, String torrentName) {
        List<Double> episodes = plan.stream()
                .map(Item::getEpisode)
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        // 基名取第一个「正片」文件的 reName 主名(含 SxxExx):
        // 计划首项可能是字幕/其他文件(如 xxx.S01E01.JPSC.ass), 用它会把字幕语言段带进基名
        String firstReName = plan.stream()
                .filter(p -> FileUtils.isVideoFormat(FileUtil.extName(p.getTitle())))
                .map(Item::getReName)
                .filter(StrUtil::isNotBlank)
                .findFirst()
                .orElseGet(() -> plan.get(0).getReName());
        String base = StrUtil.isNotBlank(firstReName) ? FileUtil.mainName(firstReName) : "";
        List<Double> episodeRange = episodes.size() > 1 ? episodes : null;
        return new Item()
                .setTitle(StrUtil.blankToDefault(torrentName, base))
                .setReName(base)
                .setEpisodeRange(episodeRange)
                .setEpisode(episodes.isEmpty() ? null : episodes.get(0));
    }

    /**
     * 计划构建用的订阅视图：把集数偏移换成「产生本条目的那条 RSS」的偏移。
     * <p>
     * 备用 RSS 各自带偏移时，订阅对象上的 {@code ani.offset} 与条目实际用的偏移不同。
     * 计划里的目标名是按 {@code ani.offset} 算的，而 {@code item.getReName()} 是按来源源的
     * 偏移算的，两者会差出偏移量——归位时就会把 {@code S04E24} 重命名成 {@code S04E96}，
     * 并且 {@code filterEpisodes} 的期望集数也对不上，整份计划被清空后回退到启发式。
     * <p>
     * 偏移一致、条目没带来源偏移（老数据 / 非 RSS 入口）或克隆失败时原样返回订阅。
     */
    static Ani planAni(Ani ani, Item item) {
        if (ani == null) {
            return null;
        }
        Integer sourceOffset = item == null ? null : item.getRssOffset();
        if (sourceOffset == null || Objects.equals(sourceOffset, ani.getOffset())) {
            return ani;
        }
        Ani copy = ObjectUtil.clone(ani);
        if (copy == null) {
            return ani;
        }
        copy.setOffset(sourceOffset);
        log.debug("期望计划按来源 RSS 偏移构建: 订阅偏移 {} -> 来源偏移 {} {}",
                ani.getOffset(), sourceOffset, item == null ? null : item.getReName());
        return copy;
    }

    /**
     * 条目「来源 RSS 的集数偏移」：条目自带则用它；没带（老数据 / 非 RSS 入口）按 0 处理，
     * 即保持改造前的行为——文件名里的集数直接当最终集数，不做平移。
     * 实现在 {@link BaseDownload#rssOffsetOf}（qB/Aria2 重命名链路共用同一份）。
     */
    static int sourceOffsetOf(Item item) {
        return BaseDownload.rssOffsetOf(item);
    }

    /**
     * 本地能解析时直接构建期望文件计划（纯本地、无网络）。
     * <p>
     * 合集入口已经有预览计划，直接沿用，不重复解析。
     * 磁力链记录（{@code .txt}，内容是 magnet/直链文本）不是种子二进制，
     * 交给 {@link #schedulePlanResolve} 在后台拓元数据——提交路径上不能等网络。
     *
     * @return 计划条目；不可用时返回空列表（调用方回退旧启发式）
     */
    static List<Item> buildPlanFromTorrentFile(File torrentFile, Ani ani, Item item, List<Item> collectionPlan) {
        try {
            if (collectionPlan != null && !collectionPlan.isEmpty()) {
                return collectionPlan;
            }
            if (torrentFile == null || !torrentFile.isFile() || torrentFile.length() <= 0) {
                return List.of();
            }
            if ("txt".equalsIgnoreCase(FileUtil.extName(torrentFile))) {
                return List.of();
            }
            TorrentMetadata parsed = TorrentMetadata.from(torrentFile);
            List<Item> full = TorrentPlanUtil.build(parsed, planAni(ani, item));
            return TorrentPlanUtil.filterEpisodes(full, TorrentPlanUtil.expectedEpisodesOf(item));
        } catch (Exception e) {
            log.debug("构建期望文件计划失败(回退扫目录推断) {}: {}",
                    item == null ? null : item.getReName(), ExceptionUtils.getMessage(e));
            return List.of();
        }
    }

    /**
     * 后台把磁力链换成种子文件并算出计划，成功后回写 {@code ctx.plan}。
     * <p>
     * 只在独立线程池执行：{@link MagnetTorrentUtil#resolve} 最长等 60s，
     * 不能阻塞提交路径、也不能阻塞离线等待。拿不到就保持为空，
     * 全链路自动回退到旧的"扫目录 + 文件名猜集数"。
     */
    private static void schedulePlanResolve(OfflineDownloadContext ctx, Ani ani, Item item, String savePath) {
        String magnet = ctx.magnet;
        if (!MagnetTorrentUtil.isMagnet(magnet)) {
            return;
        }
        // 后台线程里也要按「来源 RSS」的偏移构建计划，与本地解析路径同一口径
        Ani sourceAni = planAni(ani, item);
        try {
            PLAN_RESOLVE_POOL.submit(() -> {
                try {
                    // 先查缓存（不触网），未命中才真抓元数据
                    File resolved = MagnetTorrentUtil.resolveCached(magnet);
                    if (resolved == null) {
                        resolved = MagnetTorrentUtil.resolve(magnet);
                    }
                    TorrentMetadata parsed = TorrentMetadata.from(resolved);
                    List<Item> full = TorrentPlanUtil.build(parsed, sourceAni);
                    List<Item> plan = TorrentPlanUtil.filterEpisodes(full, TorrentPlanUtil.expectedEpisodesOf(item));
                    if (!plan.isEmpty()) {
                        ctx.plan = plan;
                        OfflinePlanStore.save(ctx.infoHash, ani == null ? null : ani.getId(), savePath,
                                ctx.tempDirName, ctx.finalRenameBase, plan);
                        log.info("磁力元数据解析完成, 已启用计划归位 {} 项: {}", plan.size(), ctx.reName);
                    }
                } catch (Throwable e) {
                    log.debug("后台解析磁力元数据失败(回退扫目录推断) {}: {}",
                            ctx.reName, e.toString());
                }
            });
        } catch (RejectedExecutionException e) {
            log.debug("计划解析队列已满, 本次不启用计划归位: {}", ctx.reName);
        }
    }

    private Boolean downloadInternal(Ani ani, Item item, String savePath, File torrentFile, List<Item> collectionPlan) {
        savePath = ReUtil.replaceAll(savePath, "^[A-z]:", "");

        String magnet = TorrentUtil.getMagnet(torrentFile);
        String infoHash = ReUtil.get(StringEnum.MAGNET_REG, magnet, 1);
        if (StrUtil.isBlank(infoHash) && ReUtil.contains(StringEnum.ED2K_REG, magnet)) {
            infoHash = ReUtil.get(StringEnum.ED2K_REG, magnet, 3);
        }
        // P0: hash 为空直接失败，避免 null 撞 inFlight 假成功
        if (StrUtil.isBlank(infoHash)) {
            log.error("无法解析 infoHash，拒绝提交: {}", item.getReName());
            return false;
        }
        infoHash = infoHash.toLowerCase();
        final String hashKey = infoHash;

        ReentrantLock lock = DOWNLOAD_LOCKS.computeIfAbsent(hashKey, k -> new ReentrantLock());
        lock.lock();
        try {
            OfflineDownloadContext ctx = submitOffline(ani, item, savePath, magnet, hashKey);
            ctx.collectionPlan = collectionPlan;
            // 期望文件计划：本地能解析就直接算（纯本地、无网络）；磁力链记录交给后台线程抓元数据
            ctx.plan = buildPlanFromTorrentFile(torrentFile, ani, item, collectionPlan);
            if (ctx.plan.isEmpty()) {
                schedulePlanResolve(ctx, ani, item, savePath);
            } else {
                // P4: 快照落盘，重启后可直接补救（不必等下一轮 RSS 扫目录反推）
                OfflinePlanStore.save(ctx.infoHash, ani == null ? null : ani.getId(), savePath,
                        ctx.tempDirName, ctx.finalRenameBase, ctx.plan);
            }
            if (ctx.shortCircuit) {
                return ctx.shortCircuitResult;
            }
            // 提交即受理：等待+提升+失败处理移交独立长任务池，不再占用 RSS 主线程池；
            // pending 标记保持到离线真正完成，预览不会误判"已下载"；
            // 取消经 CANCEL_REQUESTED_HASHES/外部取消信号由后台任务自行响应
            final String finalSavePath = savePath;
            try {
                OFFLINE_WAIT_POOL.submit(() -> finalizeOfflineDownload(ctx, ani, item, finalSavePath));
            } catch (RejectedExecutionException | IllegalStateException e) {
                // (E12) 池关闭/队列满(AbortPolicy)/拒绝: 释放占位, 避免同 hash 死等
                log.error("提交离线等待任务失败 {}: {}", item.getReName(), ExceptionUtils.getMessage(e));
                releaseOfflinePlaceholder(hashKey, ctx.tid, ctx.claimedInFlight,
                        config.getDelete(), ctx.newlySubmittedTid);
                return false;
            } catch (Exception e) {
                // (E12) 其他异常同样释放占位, 避免同 hash 死等
                log.error("提交离线等待任务失败 {}: {}", item.getReName(), ExceptionUtils.getMessage(e));
                releaseOfflinePlaceholder(hashKey, ctx.tid, ctx.claimedInFlight,
                        config.getDelete(), ctx.newlySubmittedTid);
                return false;
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 后台完成离线下载：等待结束后按三态分流（提升 pending / 保留现场 / 记录失败）。
     * 在独立长任务池执行，最长等待至离线超时。
     * <p>
     * <b>v3：这里是唯一的 Outcome 分流点（N5）。</b>
     * 分流顺序固定为「取消 → 成功 → 存疑 → 失败」：
     * <ol>
     *   <li><b>取消优先</b>（N6）：清 pending、不记失败、不发通知；</li>
     *   <li><b>成功</b>：确认已成立 → 才做不可逆动作（提升种子记录）；</li>
     *   <li><b>存疑</b>（默认态）：保留 pending / 计划快照 / 临时目录 / 网盘文件 / 种子记录，
     *       不重下、不删、不写失败队列、不发失败通知，只记日志与计数；</li>
     *   <li><b>失败</b>：仅剩"本地可确定不可恢复"（§3.3）。</li>
     * </ol>
     */
    private void finalizeOfflineDownload(OfflineDownloadContext ctx, Ani ani, Item item, String savePath) {
        // 提前取值，别在 finally 里现取：finally 中抛异常会掩盖真正的异常
        // （未登录时 config 为空是既有分支，见 cancelCurrentOffline 的同类处理）
        Boolean delete = config == null ? null : config.getDelete();
        try {
            Outcome outcome = awaitAndFinalize(ctx, ani, item, savePath);
            // N6：取消优先于三态分流，但先要分清取消的性质——
            //   1) 产物已确认就位：任何取消都不能把已到手的文件判成"未完成"，
            //      否则会清掉 pending 又不记历史，事后看只剩"用户取消"一行误导日志；
            //   2) 只是让路（手动刷新插队）：保留 pending 与远端任务，下一轮继续；
            //   3) 真正的用户取消：清 pending、不记失败、不发通知。
            boolean explicitlyCancelled = CANCEL_REQUESTED_HASHES.contains(ctx.infoHash);
            boolean cancelled = explicitlyCancelled || cancellationSignal.isCancellationRequested();
            switch (resolveCancelAction(explicitlyCancelled, cancelled, cancellationSignal.isYieldRequested(), outcome)) {
                case HOLD -> {
                    log.info("让路给手动刷新：保留 pending 与离线任务，下一轮继续 {}", ctx.reName);
                    return;
                }
                case ABORT -> {
                    log.info("离线下载被用户取消，清理 pending {}", ctx.reName);
                    try {
                        TorrentUtil.deletePendingTorrent(ani, item);
                    } catch (Exception ignored) {
                    }
                    return;
                }
                default -> {
                    if (cancelled) {
                        log.info("产物已就位，忽略取消请求按完成处理 {}", ctx.reName);
                    }
                }
            }
            if (outcome == Outcome.SUCCESS) {
                outcomeSuccess.incrementAndGet();
                promoteAfterConfirmed(ctx, ani, item, savePath);
                return;
            }
            if (outcome == Outcome.UNCERTAIN) {
                // §3.2 统一处置：保留 pending、计划快照、临时目录、网盘文件、种子记录。
                // 下一轮由 pending 在途有效期（TorrentUtil.isPendingExpired）决定是"继续等"
                // 还是"打开允许重新提交的闸门"——过期 ≠ 重下。
                outcomeUncertain.incrementAndGet();
                log.warn("离线下载存疑（保留现场，下一轮重做归位；不重下、不记失败、不发通知） {}",
                        ctx.reName);
                TorrentUtil.refreshTorrentsCache();
                return;
            }
            // FAILED：只剩"本地可确定不可恢复"（§3.3）
            outcomeFailed.incrementAndGet();
            handleOfflineFailure(ani, item, ctx.reName, "离线下载失败（本地可确定）");
        } catch (Exception e) {
            // 走到这里说明连分流都没跑成（纯本地异常）：仍按存疑处理，绝不删记录。
            // 旧实现会一路走到 handleOfflineFailure → 清 pending + 记失败 + 下轮重下，
            // 而"收尾代码自己出错"恰恰最不该被解读成"网盘上没有文件"。
            outcomeUncertain.incrementAndGet();
            log.error("离线收尾异常（存疑：保留 pending / 计划快照 / 临时目录 / 网盘文件）: {}",
                    ExceptionUtils.getMessage(e), e);
        } finally {
            // 释放点在这里（而不是 awaitAndFinalize 的 finally）：RssTask 的 openListBusy
            // 由 currentInfoHashes 派生，必须覆盖 promoteAfterConfirmed（写正式种子记录）这一步，
            // 否则"离线不忙"会在记录落盘之前就成立 —— 那时残留清理的 protectHashes
            // 也已经把这条 hash 的保护撤掉，而它的临时目录可能还在用。
            // 顺带把 OfflinePlanStore.delete 一起后移：崩溃在 promote 之前时计划快照仍在，
            // 启动恢复流程仍能接管（原来快照先删、记录后写，中间崩溃就两头落空）。
            releaseOfflinePlaceholder(ctx.infoHash, ctx.tid, ctx.claimedInFlight,
                    delete, ctx.newlySubmittedTid);
        }
    }

    /**
     * 确认成功之后的收尾：提升 pending → 正式种子记录（N3：不可逆动作只在确认成功后执行）。
     * <p>
     * 提升失败时<b>保留 pending</b>：文件已在网盘落盘，下轮 itemDownloaded 会重新认领；
     * 删 pending 反而会让它被当成"没下过"而重下（旧实现正是这么做的）。
     */
    private void promoteAfterConfirmed(OfflineDownloadContext ctx, Ani ani, Item item, String savePath) {
        try {
            // 精确标记：计划可用时只标记"真正归位的文件"对应的集，
            // 而不是 item 的整个 episodeRange（否则部分成功会被整段标成已下载）
            Collection<String> resolvedKeys = ctx.finalizedItems == null || ctx.finalizedItems.isEmpty()
                    ? null
                    : TorrentPlanUtil.episodeIndexKeys(ani, ctx.finalizedItems);
            TorrentUtil.promoteTorrent(ani, item, savePath, resolvedKeys);
        } catch (Exception e) {
            log.error("提升种子记录失败（文件已确认落盘，保留 pending 下轮重试） {}: {}",
                    ctx.reName, ExceptionUtils.getMessage(e));
        }
        TorrentUtil.refreshTorrentsCache();
    }

    /**
     * 离线失败收尾：失败队列 + 错误通知 + 清除 pending（与 DownloadService 同步流程一致）
     */
    private void handleOfflineFailure(Ani ani, Item item, String name, String reason) {
        // OfflineTimeoutException 的 message 已包含 reName，避免重复拼接（历史日志曾出现番剧名 ×2）
        String raw = StrUtil.isNotBlank(reason) && reason.startsWith(name + " ")
                ? reason
                : name + " " + StrUtil.blankToDefault(reason, "离线下载失败");
        log.error(raw);
        try {
            FailedDownloadQueue.record(
                    ani == null ? null : ani.getId(),
                    ani == null ? null : ani.getTitle(),
                    item == null ? null : item.getReName(),
                    item == null ? null : item.getInfoHash(),
                    raw);
        } catch (Exception e) {
            log.debug("记录失败队列失败: {}", e.getMessage());
        }
        try {
            NotificationUtil.send(ConfigUtil.CONFIG, ani,
                    TaskFailureHumanizer.formatNotify(name, raw),
                    NotificationStatusEnum.ERROR);
        } catch (Exception e) {
            log.debug("发送失败通知异常: {}", e.getMessage());
        }
        try {
            TorrentUtil.deletePendingTorrent(ani, item);
        } catch (Exception ignored) {
        }
    }

    // ---- v3 三态判定计数（自检页读这些，见 DoctorController）----

    /** 判定为成功的次数（最终文件已确认 + 临时目录已删 + 记录已落盘） */
    public static long getOutcomeSuccess() {
        return outcomeSuccess.get();
    }

    /**
     * 判定为「存疑」的次数。
     * <p>
     * 这是 v3 之后最需要被看见的一个数：它长期只增不减说明网盘一直在抖，
     * 而<b>不是</b>"下载都失败了"——两者在旧口径下都会显示成失败。
     */
    public static long getOutcomeUncertain() {
        return outcomeUncertain.get();
    }

    /** 判为失败的次数（仅"本地可确定不可恢复"） */
    public static long getOutcomeFailed() {
        return outcomeFailed.get();
    }

    /** P1「完成前复核」实际执行次数（v3 起整轮最多 {@code PLAN_EARLY_CHECK_RATIOS.length} 次） */
    public static long getPlanEarlyChecks() {
        return planEarlyChecks.get();
    }

    /** 存疑成因：归位校验未通过（rename/move 没搬成 / 确认缺名） */
    public static long getUncertainRelocate() {
        return uncertainRelocate.get();
    }

    /** 存疑成因：等待期结束仍无完成信号（含超时终检未通过） */
    public static long getUncertainWaitExpired() {
        return uncertainWaitExpired.get();
    }

    /** 存疑成因：读失败 / 冷却 / 限流 / 未预期异常 */
    public static long getUncertainReadFailure() {
        return uncertainReadFailure.get();
    }

    /** 存疑成因：任务状态 Failed/Error/Canceled、10008 去重死锁、重试耗尽 */
    public static long getUncertainTaskState() {
        return uncertainTaskState.get();
    }

    /**
     * 仅供测试/诊断：复位三态与成因计数。
     * <p>
     * 与"存疑"相关的一切都是累计诊断量，不随轮次复位——排查"网盘是不是一直在抖"看的就是长期趋势。
     */
    public static void resetOutcomeStats() {
        outcomeSuccess.set(0L);
        outcomeUncertain.set(0L);
        outcomeFailed.set(0L);
        planEarlyChecks.set(0L);
        uncertainRelocate.set(0L);
        uncertainWaitExpired.set(0L);
        uncertainReadFailure.set(0L);
        uncertainTaskState.set(0L);
    }

    /**
     * 离线下载上下文：submitOffline 与 awaitAndFinalize 之间的共享状态。
     * 拆分的目的是为「提交即返回 + 独立长任务池等待」提供接缝（离线等待不应占满 RSS 主线程池）。
     */
    private static final class OfflineDownloadContext {
        final String infoHash;
        final String reName;
        final String finalRenameBase;
        final String tempDirName;
        final String path;
        final String tempDownloadDir;
        final boolean isCollection;
        final boolean skipNewSubmit;
        final int waitMinutes;
        /** (E5) 离线等待截止时间: 由 awaitAndFinalize 开工时刻计算后写回 */
        long deadlineMs;
        /** 原始磁力链接：卡住任务删除后重新提交使用 */
        final String magnet;
        /** 合集预览计划(添加合集入口非空): 收尾按计划归位而非按单集/合集模板重命名 */
        List<Item> collectionPlan;
        /**
         * 期望文件计划（种子元数据 + 订阅规则，见 {@link TorrentPlanUtil}）。
         * <p>
         * 空/null = 不可用（磁力元数据没拿到、ed2k、种子解析失败），一律回退旧的
         * "扫目录 + 文件名猜集数" 启发式。非空时充当两件事：
         * <ul>
         *   <li><b>完成判定</b>：计划内视频按字节数全部到位即可收尾，不等下载器自报状态
         *       （115 经常出现"报部分成功/一直 Running，其实文件全在"）；</li>
         *   <li><b>归位依据</b>：重命名/移动按计划条目来，字幕配对不再靠猜。</li>
         * </ul>
         * 后台解析线程会回写（磁力链需要先抓元数据，不能在等待线程上阻塞）。
         */
        volatile List<Item> plan;
        /** 计划内未到位的视频（P3："部分成功"可见化，写入失败队列） */
        volatile List<Item> planMissingVideos;
        /** 本次真正归位的计划条目（供精确标记完成；null/空=走旧口径标记 item 的 episodeRange） */
        volatile List<Item> finalizedItems;
        /**
         * 本次任务「来源 RSS 的集数偏移」（见 {@link Item#getRssOffset()}）。
         * <p>
         * 归位时从文件名提集数必须加这个偏移，而不是订阅的 {@code ani.offset}——
         * 备用 RSS 各自带偏移时两者不同，用错会让目标名与 {@code reName} 差出偏移量。
         */
        int sourceOffset;

        String tid;            // 可变：10008 时切换/清空
        long retry;
        boolean claimedInFlight;
        /** 本次是否新提交的离线任务：delete=true 收尾时仅删除新提交任务，复用任务不远程删除（避免中断他人/历史任务） */
        boolean newlySubmittedTid;
        boolean shortCircuit;          // 提交阶段已决定结果（无需进入等待）
        Boolean shortCircuitResult;
        /** 本流程内卡住重提次数（上限 MAX_STUCK_RESUBMIT） */
        int resubmitCount;
        /** 连续「提交即 Failed+10008」次数（服务端 hash 去重死锁信号，≥2 快速失败） */
        int instantDuplicateFails;
        /** 无进度卡住检测：首次观测时间（0=未开始）与上次进度 */
        long stallStartMs;
        int lastProgress;

        OfflineDownloadContext(String infoHash, String reName, String finalRenameBase, String tempDirName,
                               String path, String tempDownloadDir, boolean isCollection, boolean skipNewSubmit,
                               int waitMinutes, long deadlineMs, String magnet) {
            this.infoHash = infoHash;
            this.reName = reName;
            this.finalRenameBase = finalRenameBase;
            this.tempDirName = tempDirName;
            this.path = path;
            this.tempDownloadDir = tempDownloadDir;
            this.isCollection = isCollection;
            this.skipNewSubmit = skipNewSubmit;
            this.waitMinutes = waitMinutes;
            this.deadlineMs = deadlineMs;
            this.magnet = magnet;
        }
    }

    /**
     * 提交阶段：目录准备、残留复用、离线任务提交（不等待）。
     * 返回上下文；若提交阶段已能确定结果（同 hash 等待/失败），置 shortCircuit。
     */
    private OfflineDownloadContext submitOffline(Ani ani, Item item, String savePath,
                                                 String magnet, String infoHash) {
        // 最终重命名始终使用订阅模板结果；合集临时目录可单独使用源标题
        String finalRenameBase = item.getReName();
        String reName = finalRenameBase;
        // 临时目录名与归位对账共用同一实现（resolveTempDirName），避免两处算出来的名字漂移
        String tempDirName = resolveTempDirName(item);

        boolean isCollection = item.getEpisodeRange() != null && !item.getEpisodeRange().isEmpty();
        if (isCollection) {
            log.info("合集下载，使用原始标题作为临时目录: {}，最终命名仍使用模板: {}", tempDirName, finalRenameBase);
        }

        // 下载位置：与 savePath 不同则为临时目录，移动后需清理
        String path = savePath + "/" + tempDirName;
        String tempDownloadDir = path.equals(savePath) ? null : path;
        Boolean standbyRss = config.getStandbyRss();
        Boolean delete = config.getDelete();
        Boolean coexist = config.getCoexist();

        String tid = null;
        boolean claimedInFlight = false;
        boolean newlySubmittedTid = false;
        try {
            // 提交中去重：防止同一 infoHash 被重复提交
            if (!runtimeState.inFlightTasks().add(infoHash)) {
                // 等待持有方结束，返回 true 避免 DownloadService 删种子
                log.info("infoHash 正在处理中，等待其完成 {}", reName);
                // (E4) 同 hash 等待上限 60s(1s 间隔有限轮询), 不再按完整离线超时死等:
                // 持 ANI 锁+hash 锁的 RSS worker 不能被长时间阻塞
                long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(60);
                while (runtimeState.inFlightTasks().contains(infoHash)
                        && System.currentTimeMillis() < deadline) {
                    if (shouldAbortWait(infoHash)) {
                        log.warn("等待同 hash 任务被用户取消 {}", reName);
                        return shortCircuitResult(false);
                    }
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) {
                        break;
                    }
                    long sleepMs = Math.min(1000L, remain);
                    long end = System.currentTimeMillis() + sleepMs;
                    while (System.currentTimeMillis() < end) {
                        if (shouldAbortWait(infoHash)) {
                            log.warn("等待同 hash 任务被用户取消 {}", reName);
                            return shortCircuitResult(false);
                        }
                        long slice = Math.min(1000L, end - System.currentTimeMillis());
                        if (slice <= 0) break;
                        ThreadUtil.sleep(slice);
                    }
                }
                if (runtimeState.inFlightTasks().contains(infoHash)) {
                    // (E4) 60s 有限轮询超时: 不再抛超时/不再死等, 按现有"提交即受理"语义
                    // 返回 true 并保留 pending, 下轮 RSS 由 adopt/10008 逻辑接管远端任务
                    log.warn("等待同 hash 任务超过 60s，按提交即受理返回(保留 pending) {} hash={}", reName, infoHash);
                    return shortCircuitResult(true);
                }
                log.info("同 hash 任务已结束 {}", reName);
                // 等待方未实际提交下载: 清除本订阅的 pending 标记,
                // 避免 DownloadService 收到 true 后将其提升为正式记录(假完成, 导致永久漏下)
                TorrentUtil.deletePendingTorrent(ani, item);
                return shortCircuitResult(true);
            }
            claimedInFlight = true;
            runtimeState.currentInfoHashes().add(infoHash);
            // (E6) 新提交只清除本 hash 的取消标记, 不得影响其它在途任务
            CANCEL_REQUESTED_HASHES.remove(infoHash);
            int waitMinutesInit = Math.max(ObjectUtil.defaultIfNull(config.getAlistDownloadTimeout(), 30), 1);
            updateOfflineWait(infoHash, reName, tempDirName, null, "Pending",
                    System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(waitMinutesInit));

            mkdir(path);
            // 写前落账：临时目录一创建就登记"我欠一次删除"。
            // 旧实现只在收尾时顺手删一次，删失败只留一条 warn —— 之后既没有落盘线索，
            // 也没有任何后台重试，于是 S1/S1E01/ 这类残留会一直留在盘上，被媒体管理器扫成重复集。
            TempDirCleanupStore.lease(savePath, tempDirName, reName, infoHash,
                    ani == null ? null : ani.getId(), finalRenameBase);

            // P0: 只清理失败/取消/成功残留；Running/Pending 复用 tid，不重提
            String existingTid = adoptOrCleanResidualTasks(infoHash);
            if (StrUtil.isNotBlank(existingTid)) {
                tid = existingTid;
                log.info("复用进行中的离线任务 tid={} {}", tid, reName);
            }

            boolean skipNewSubmit = isDuplicateMagnetCooling(infoHash);
            if (skipNewSubmit && StrUtil.isBlank(tid)) {
                if (isDuplicateMagnetLongCooling(infoHash)) {
                    // 115 云端 hash 去重残留（10008 重提仍失败）：24h 长冷却，快速失败不再等待
                    String activeTid = findExistingTaskIdPreferActive(infoHash);
                    if (StrUtil.isNotBlank(activeTid)
                            && taskInfo(activeTid).map(t -> isActiveState(t.getState())).orElse(false)) {
                        // 用户已手动处理（出现进行中任务）：解除长冷却，正常等待
                        clearDuplicateMagnetLong(infoHash);
                        tid = activeTid;
                        log.info("检测到进行中任务，解除 10008 长冷却，等待完成 {}", reName);
                    } else {
                        log.warn("磁力处于 10008 长冷却（24h），跳过提交与等待；"
                                + "请到 115/AList 手动清理该 hash 的历史离线任务后重试 {} hash={}",
                                reName, infoHash);
                        return shortCircuitResult(false);
                    }
                } else {
                    log.warn("磁力近期已报 10008/任务已存在，跳过重复提交，仅等待文件 {}", reName);
                    tid = findExistingTaskIdPreferActive(infoHash);
                }
            }

            // 洗版：仅在即将新提交离线时做一次；复用/10008 等待路径禁止洗，避免重试风暴删掉目标
            if (!skipNewSubmit && StrUtil.isBlank(tid) && standbyRss && delete && !coexist) {
                String seasonKey = ReUtil.get(StringEnum.SEASON_REG, finalRenameBase, 0);
                if (StrUtil.isNotBlank(seasonKey)) {
                    // 本次任务目录（刚 mkdir 创建）：必须排除，否则洗版会把刚创建的任务目录当旧文件删掉，
                    // 导致 115 离线任务落点目录被删 → 任务 Failed → 下轮提交被 10008 挡住 → 死循环
                    String taskDirPath = trimTrailingSlash(path);
                    String currentDirName = taskDirPath.substring(taskDirPath.lastIndexOf('/') + 1);
                    try {
                        if (washStandbyFiles(savePath, seasonKey, currentDirName) == 0) {
                            log.debug("洗版无需清理 {}/{}", savePath, seasonKey);
                        }
                    } catch (Exception e) {
                        // 洗版是辅助操作：列举/删除失败（115 异步 990009/超时等）仅告警，不得中断本次下载。
                        // 文案必须说清"本次跳过"：否则用户会以为已经替换完成。
                        log.warn("本次洗版跳过（列举或删除失败，旧文件保留，下轮可再试） {}/{}: {}",
                                savePath, seasonKey, ExceptionUtils.getMessage(e));
                    }
                }
            }

            // 无进行中任务时才提交离线
            if (StrUtil.isBlank(tid) && !skipNewSubmit) {
                tid = fsAddOfflineDownload(magnet, path);
                if (StrUtil.isNotBlank(tid)) {
                    newlySubmittedTid = true;
                }
            }

            // API 级 10008：tid==null；任务级 10008 在轮询中识别
            if (tid == null) {
                markDuplicateMagnet(infoHash);
                Optional<OpenListFileInfo> existing = findFiles(path).stream()
                        .filter(f -> FileUtils.isVideoFormat(f.getName()))
                        .findFirst();
                if (existing.isPresent()) {
                    log.info("离线任务已存在且文件已下载，跳过 {}", reName);
                    clearDuplicateMagnet(infoHash);
                } else {
                    log.warn("离线任务已存在但文件未就绪，等待完成 {}", reName);
                    tid = findExistingTaskIdPreferActive(infoHash);
                }
            } else {
                log.info("添加/复用离线下载成功 tid={} {}", tid, reName);
            }

            Integer alistDownloadTimeout = config.getAlistDownloadTimeout();
            // (E5) waitMinutes 仅透传给等待阶段; deadline 改由 awaitAndFinalize 开工时刻计算:
            // OFFLINE_WAIT_POOL 有界队列排队期间不再计入离线超时, 防止排队任务被"预判超时"误杀
            int waitMinutes = ObjectUtil.defaultIfNull(alistDownloadTimeout, 30);
            waitMinutes = Math.max(waitMinutes, 1);
            if (skipNewSubmit) {
                log.info("10008 冷却期内不重复提交，按离线超时 {} 分钟等待文件/任务 {}", waitMinutes, reName);
            }

            OfflineDownloadContext ctx = new OfflineDownloadContext(
                    infoHash, reName, finalRenameBase, tempDirName,
                    path, tempDownloadDir, isCollection, skipNewSubmit,
                    waitMinutes, 0L, magnet);
            ctx.tid = tid;
            ctx.claimedInFlight = claimedInFlight;
            ctx.newlySubmittedTid = newlySubmittedTid;
            ctx.retry = 0;
            ctx.sourceOffset = sourceOffsetOf(item);
            return ctx;
        } catch (OfflineTimeoutException e) {
            // 超时必须向上抛给 finalizeOfflineDownload（后台任务），避免被当成普通 false/坏种
            throw e;
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            releaseOfflinePlaceholder(infoHash, tid, claimedInFlight, delete, newlySubmittedTid);
            return shortCircuitResult(false);
        }
    }

    /**
     * 收尾时是否远程删除离线任务（纯函数，便于单测）：
     * 仅当 delete=true 且 tid 是本次新提交时才删除；复用/10008 切换的任务保留（可能属他人/历史轮次）。
     */
    static boolean shouldDeleteTidOnRelease(String tid, boolean newlySubmittedTid, Boolean delete) {
        return tid != null && newlySubmittedTid && Boolean.TRUE.equals(delete);
    }

    /**
     * 释放 inFlight 占位与离线等待快照（提交阶段异常 / 等待阶段收尾共用）
     */
    private void releaseOfflinePlaceholder(String infoHash, String tid, boolean claimedInFlight,
                                           Boolean delete, boolean newlySubmittedTid) {
        // 等待阶段结束（成功/失败/取消）→ 计划快照使命结束。
        // 若进程在这之前崩溃，快照会留着，由启动恢复流程处理。
        OfflinePlanStore.delete(infoHash);
        // 仅清理本线程占用的 inFlight，避免误删其它线程标记
        if (claimedInFlight) {
            runtimeState.inFlightTasks().remove(infoHash);
            runtimeState.currentInfoHashes().remove(infoHash);
            clearOfflineWait(infoHash);
        }
        // 配置要求删除时清理离线任务记录（超时 purge 已处理同 hash）；
        // 仅删除本次新提交的任务；复用的既有任务保留（可能属其它会话/历史轮次，避免中断对方下载）
        if (shouldDeleteTidOnRelease(tid, newlySubmittedTid, delete)) {
            try {
                taskDelete(tid);
            } catch (Exception e) {
                log.warn("删除离线任务失败 {}: {}", tid, e.getMessage());
            }
        }
        // 提交锁一并尽力回收：DOWNLOAD_LOCKS 原先只增不删，会随订阅数长期累积
        releaseDownloadLock(infoHash);
    }

    /**
     * 尽力回收某个 infoHash 的提交锁（{@code DOWNLOAD_LOCKS} 曾只增不删，长期运行会缓慢泄漏）。
     * <p>
     * 与 {@link ani.rss.service.AniLocks#release(String)} 同一套安全前提：
     * <ol>
     *   <li>能立刻拿到锁（{@code tryLock}）——拿不到说明还有线程在提交/等待该 hash，放弃回收；</li>
     *   <li>没有线程在排队等这把锁——否则移除后等待方持旧锁、新请求拿新锁，互斥被绕开。</li>
     * </ol>
     * 是尽力而为：漏掉几个锁对象不影响正确性，最坏情况是下次提交同一 hash 时再回收。
     */
    private static void releaseDownloadLock(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return;
        }
        ReentrantLock lock = DOWNLOAD_LOCKS.get(infoHash);
        if (lock == null) {
            return;
        }
        if (!lock.tryLock()) {
            return;
        }
        try {
            if (lock.hasQueuedThreads()) {
                return;
            }
            DOWNLOAD_LOCKS.remove(infoHash, lock);
        } finally {
            lock.unlock();
        }
    }

    private OfflineDownloadContext shortCircuitResult(Boolean result) {
        OfflineDownloadContext ctx = new OfflineDownloadContext("", "", "", "", "", "", false, false, 1, 0, null);
        ctx.shortCircuit = true;
        ctx.shortCircuitResult = result;
        return ctx;
    }

    /**
     * 任务状态是否进行中（Pending/Running/Waiting_for_Retry/Preparing_to_Retry）
     */
    static boolean isActiveState(OpenListTaskInfo.State state) {
        return state == OpenListTaskInfo.State.Pending
                || state == OpenListTaskInfo.State.Running
                || state == OpenListTaskInfo.State.Waiting_for_Retry
                || state == OpenListTaskInfo.State.Preparing_to_Retry;
    }

    /**
     * 无进度卡住检测：本次新提交任务进度长时间无变化 → 删除并重新提交。
     * 记录首次观测时间与进度，进度变化则重置观测窗口。
     *
     * @return true 表示已删除并重新提交（调用方应 continue 重新轮询）
     */
    private boolean detectStallAndResubmit(OfflineDownloadContext ctx, OpenListTaskInfo taskInfo) {
        Integer progress = taskInfo.getProgress();
        StallProbe probe = probeStall(ctx.lastProgress, progress, ctx.stallStartMs,
                System.currentTimeMillis(), STALL_DETECT_MS);
        ctx.stallStartMs = probe.stallStartMs();
        ctx.lastProgress = probe.lastProgress();
        if (!probe.shouldResubmit()) {
            return false;
        }
        log.warn("离线任务无进度疑似卡住 state={} progress={}，删除并重新提交 {}",
                taskInfo.getState(), progress, ctx.reName);
        return resubmitStuckTask(ctx, "无进度卡住");
    }

    /**
     * 卡住任务处理：删除当前任务并重新提交同一磁力，重置卡住观测窗口。
     * 受 MAX_STUCK_RESUBMIT 上限约束，超限返回 false。
     *
     * @return true 表示已成功重新提交（ctx.tid 已更新为新任务）
     */
    /**
     * 无进度卡住观测结果（probeStall 纯函数输出）
     */
    record StallProbe(long stallStartMs, int lastProgress, boolean shouldResubmit) {
    }

    /**
     * 无进度卡住判定（纯函数，便于单测）：根据观测窗口与进度变化决定是否触发重提。
     * 规则与 detectStallAndResubmit 原实现完全一致：
     * - progress 为 null：115 未返回进度（排队中/API 未支持），重置窗口不重提
     * - 窗口未开始（stallStartMs==0）：开始观测不重提
     * - 进度有变化：有进展，重置窗口不重提
     * - 无变化且未超过窗口：保持观测不重提
     * - 无变化且已超过窗口：触发重提
     */
    static StallProbe probeStall(int lastProgress, Integer progress, long stallStartMs,
                                 long now, long stallDetectMs) {
        if (progress == null) {
            return new StallProbe(now, -1, false);
        }
        if (stallStartMs == 0L) {
            return new StallProbe(now, progress, false);
        }
        if (progress != lastProgress) {
            return new StallProbe(now, progress, false);
        }
        if (now - stallStartMs < stallDetectMs) {
            return new StallProbe(stallStartMs, lastProgress, false);
        }
        return new StallProbe(stallStartMs, lastProgress, true);
    }

    /**
     * 卡住任务是否允许重新提交：未达重提上限且有可用磁力（纯函数，便于单测）
     */
    static boolean canResubmitStuckTask(int resubmitCount, String magnet) {
        return resubmitCount < MAX_STUCK_RESUBMIT && StrUtil.isNotBlank(magnet);
    }

    /**
     * 卡住重提已达上限且为 10008 语义：判定是否进入长冷却（纯函数，便于单测）。
     * 仅 10008（115 云端 hash 去重残留、AList 侧无任务可删）需要长冷却；
     * 终态失败/无进度卡住等场景重提失败是种子/网络问题，不应长冷却。
     */
    static boolean isStuckResubmitExhaustedAndDuplicate(int resubmitCount, String reason) {
        return resubmitCount >= MAX_STUCK_RESUBMIT && reason != null && reason.contains("10008");
    }

    private boolean resubmitStuckTask(OfflineDownloadContext ctx, String reason) {
        if (!canResubmitStuckTask(ctx.resubmitCount, ctx.magnet)) {
            if (ctx.resubmitCount >= MAX_STUCK_RESUBMIT) {
                log.warn("卡住重提次数已达上限 {}，放弃重提 {}", ctx.resubmitCount, ctx.reName);
                if (isStuckResubmitExhaustedAndDuplicate(ctx.resubmitCount, reason)) {
                    // 10008 重提仍失败：115 云端对该 hash 有去重记录且 AList 侧无任务可删，
                    // 进入 24h 长冷却，避免每轮 RSS 反复提交消耗 115 配额
                    markDuplicateMagnetLong(ctx.infoHash);
                    log.warn("115 云端存在该 hash 重复记录且重提仍 10008，进入 24h 长冷却；"
                            + "请到 115/AList 手动清理该 hash 的历史离线任务后重试 hash={}", ctx.infoHash);
                }
            } else {
                log.warn("无法重提（无磁力） {}", ctx.reName);
            }
            return false;
        }
        ctx.resubmitCount++;
        // 删除卡住的旧任务（终态直接删；进行中先 cancel 再 delete）
        String oldTid = ctx.tid;
        if (StrUtil.isNotBlank(oldTid)) {
            OpenListTaskInfo.State oldState = taskInfo(oldTid)
                    .map(OpenListTaskInfo::getState).orElse(null);
            if (isActiveState(oldState)) {
                try {
                    taskCancel(oldTid);
                } catch (Exception cancelEx) {
                    log.debug("取消卡住任务失败 {}: {}", oldTid, cancelEx.getMessage());
                }
            }
            try {
                taskDelete(oldTid);
            } catch (Exception deleteEx) {
                // 删除失败可能导致同 hash 双任务：告警，靠重提后再次轮询兜底
                log.warn("删除卡住任务失败 {}: {}", oldTid, deleteEx.getMessage());
            }
        }
        // 重提前清除 10008 冷却，允许立即重新提交
        clearDuplicateMagnet(ctx.infoHash);
        try {
            String newTid = fsAddOfflineDownload(ctx.magnet, ctx.path);
            if (StrUtil.isNotBlank(newTid)) {
                ctx.tid = newTid;
                ctx.newlySubmittedTid = true;
                // 重置卡住观测，给新任务完整窗口
                ctx.stallStartMs = 0L;
                ctx.lastProgress = -1;
                log.info("卡住任务已删除并重新提交 tid={} (第{}/{}) {} reason={}",
                        newTid, ctx.resubmitCount, MAX_STUCK_RESUBMIT, ctx.reName, reason);
                return true;
            }
            // 重新提交仍 10008/空 tid：恢复冷却防打爆，进入无 tid 文件轮询等待
            markDuplicateMagnet(ctx.infoHash);
            ctx.tid = null;
            ctx.newlySubmittedTid = false;
            ctx.stallStartMs = 0L;
            ctx.lastProgress = -1;
            log.warn("卡住任务重新提交未返回 tid，转为等待文件 {} reason={}", ctx.reName, reason);
            return false;
        } catch (Exception e) {
            markDuplicateMagnet(ctx.infoHash);
            ctx.tid = null;
            ctx.newlySubmittedTid = false;
            ctx.stallStartMs = 0L;
            ctx.lastProgress = -1;
            log.warn("卡住任务重新提交异常 {}: {}", ctx.reName, ExceptionUtils.getMessage(e));
            return false;
        }
    }

    /**
     * 等待阶段 + 后处理：等待离线完成（可取消/超时/重试），完成后重命名/移动/校验。
     * 与 submitOffline 分离，为「提交即返回 + 独立长任务池等待」提供接缝。
     * <p>
     * v3：返回值由 {@code Boolean} 改为 {@link Outcome}。本方法<b>永不返回 {@link Outcome#FAILED}</b>——
     * 它的每一种结束方式（超时、读失败、终态失败、10008、重试耗尽）在 §3.2 里都属于「存疑」，
     * 处置是"保留现场、下轮重做归位"，而不是"删 pending 重下"。
     * <p>
     * <b>本方法不释放 inFlight 占位 / {@code currentInfoHashes}</b>：释放点后移到
     * {@link #finalizeOfflineDownload} 的 finally。原因：{@code currentInfoHashes} 是
     * {@code RssTask.openListBusy} 的唯一来源，而"成功"之后的 {@code promoteAfterConfirmed}
     * （写正式种子记录）也是这条 hash 的离线处理的一部分。若在这里释放，
     * {@code openListBusy} 会在种子记录落盘<b>之前</b>就变 false，
     * 于是"离线不忙"不再等价于"这条 hash 的离线处理已结束"，
     * 残留清理的 {@code protectHashes} 也会提前撤掉保护。
     */
    private Outcome awaitAndFinalize(OfflineDownloadContext ctx, Ani ani, Item item, String savePath) {
        String reName = ctx.reName;
        String finalRenameBase = ctx.finalRenameBase;
        String tempDirName = ctx.tempDirName;
        String path = ctx.path;
        String tempDownloadDir = ctx.tempDownloadDir;
        boolean isCollection = ctx.isCollection;
        String infoHash = ctx.infoHash;
        int waitMinutes = ctx.waitMinutes;
        // (E5) deadline 在开工时刻计算(而非提交时刻): OFFLINE_WAIT_POOL 有界队列可能排队,
        // 排队时间若计入离线超时会误杀正常任务(提交后迟迟不进入等待即被超时 purge)
        long startedMs = System.currentTimeMillis();
        long waitMs = TimeUnit.MINUTES.toMillis(waitMinutes);
        long deadlineMs = startedMs + waitMs;
        ctx.deadlineMs = deadlineMs;
        int pollIndex = 0;
        // tid 会随 10008 切换，需写回 ctx 供 finally 清理使用
        String tid = ctx.tid;
        long retry = ctx.retry;
        // (E7) 旧配置可能缺 alistDownloadRetryNumber(拆箱 NPE), 默认 5
        long retryLimit = ObjectUtil.defaultIfNull(config.getAlistDownloadRetryNumber(), 5L);
        // 本集判定参数一次解析，等待循环与各兜底分支复用
        // （expectedEpisodesOf/expectedSeasonOf/titleTokensOf 均含清洗开销，勿在循环内重复计算）
        List<Double> expectedEpisodes = expectedEpisodesOf(item);
        Integer expectedSeason = expectedSeasonOf(finalRenameBase);
        List<String> titleTokens = titleTokensOf(ani, item);
        // v3：整轮最多做 PLAN_EARLY_CHECK_RATIOS.length 次"完成前复核"（见下方 P1 注释），
        // 用它替代原先"每次轮询都扫一遍"
        int planEarlyCheckIndex = 0;
        try {
            while (DateTime.now().getTime() < deadlineMs) {
                if (shouldAbortWait(infoHash)) {
                    log.warn("离线等待被用户取消 {}", reName);
                    try {
                        purgeHashTasks(infoHash);
                    } catch (Exception purgeEx) {
                        log.warn("取消清理 OpenList 失败 {}: {}", infoHash, purgeEx.getMessage());
                    }
                    clearDuplicateMagnet(infoHash);
                    // 取消不是失败：由 finalizeOfflineDownload 的取消分支拦截（清 pending、不记失败、不发通知）
                    return Outcome.UNCERTAIN;
                }
                // P1: 计划内文件（视频）按字节数全部到位即可收尾，不等下载器自报状态。
                // 115 常见"任务一直 Running / 报部分成功，其实文件全在"，没有这一格要白等到离线超时。
                // v3 收紧了执行频率：planScan 内部是<b>递归</b>列举（请求数 = 1 + 子目录数，
                // 未命中还会继续扫最终目录与云下载目录），原先每次轮询都跑，一次网盘抖动就能把
                // 整条等待链拖垮（实测单集合计数百次请求）。
                // 现在整轮最多跑 PLAN_EARLY_CHECK_RATIOS.length 次，触发点按"等待窗口比例"排布：
                // 第一个点取 0 保证"文件早就在盘上"（复用任务/残留文件）能立刻收尾，
                // 后两个点随 alistDownloadTimeout 缩放。把"早退"这个能力留下，把请求放大去掉。
                // 计划不可用（磁力元数据未抓到 / ed2k / 解析失败）时本块直接跳过，行为与旧版一致。
                if (ctx.plan != null && !ctx.plan.isEmpty()
                        && planEarlyCheckDue(planEarlyCheckIndex,
                        System.currentTimeMillis() - startedMs, waitMs)) {
                    planEarlyCheckIndex++;
                    planEarlyChecks.incrementAndGet();
                    EpisodeScanResult planScan = planScan(ctx, path, savePath, tempDownloadDir, expectedEpisodes, titleTokens);
                    if (planScan != null) {
                        log.info("计划内视频已全部就位（按字节数比对），不再等待下载器状态 {}", reName);
                        clearDuplicateMagnet(infoHash);
                        return finalizeFromScan(ctx, ani, item, savePath, planScan);
                    }
                }
                // 卡住重提会更新 ctx.tid，循环顶部同步局部 tid
                tid = ctx.tid;
                if (tid != null) {
                    Optional<OpenListTaskInfo> taskInfoOpt = taskInfo(tid);
                    if (taskInfoOpt.isEmpty()) {
                        // 避免 taskInfo 空响应时 tight loop
                        sleepUntilNextPoll(infoHash, deadlineMs, pollIndex++);
                        continue;
                    }

                    OpenListTaskInfo taskInfo = taskInfoOpt.get();
                    OpenListTaskInfo.State state = taskInfo.getState();
                    OpenListTaskInfo.RetryPolicy policy = state.getRetryPolicy();
                    updateOfflineWait(infoHash, reName, tempDirName, taskInfo.getProgress(),
                            state == null ? null : state.name(), deadlineMs);

                    if (policy == OpenListTaskInfo.RetryPolicy.SUCCESS) {
                        clearDuplicateMagnet(infoHash);
                        break;
                    }
                    if (policy == OpenListTaskInfo.RetryPolicy.NO_RETRY) {
                        // §3.2：任务状态类结束一律「存疑」——下载器说"不可重试"只说明这一次没下成，
                        // 不等于"网盘上没有文件"，更不该据此清 pending 重下
                        log.warn("离线任务不可重试（存疑，保留现场下轮重做归位） {} state={} error={}",
                                reName, state, taskInfo.getError());
                        uncertainTaskState.incrementAndGet();
                        return Outcome.UNCERTAIN;
                    }

                    // Pending/Running：等待；本次新提交任务做无进度卡住检测
                    if (state == OpenListTaskInfo.State.Pending
                            || state == OpenListTaskInfo.State.Running
                            || state == OpenListTaskInfo.State.Waiting_for_Retry
                            || state == OpenListTaskInfo.State.Preparing_to_Retry) {
                        if (ctx.newlySubmittedTid
                                && ctx.resubmitCount < MAX_STUCK_RESUBMIT
                                && detectStallAndResubmit(ctx, taskInfo)) {
                            continue; // 已删除并重新提交，重新轮询新 tid
                        }
                        sleepUntilNextPoll(infoHash, deadlineMs, pollIndex++);
                        continue;
                    }

                    // 10008 优先于文件兜底：否则会误把同季其它集视频当成成功，又因临时目录无文件 return false
                    if (isDuplicateOfflineError(taskInfo.getError())) {
                        DuplicateTaskOutcome duplicate =
                                handleDuplicateOfflineTask(ctx, ani, item, savePath, tid, state,
                                        finalRenameBase, expectedEpisodes, titleTokens);
                        if (duplicate.outcome() != null) {
                            return duplicate.outcome();
                        }
                        // 卡住重提/复用切换都会改写 ctx.tid，循环顶部统一同步
                        tid = ctx.tid;
                        if (duplicate.resubmitImmediately()) {
                            continue;
                        }
                        sleepUntilNextPoll(infoHash, deadlineMs, pollIndex++);
                        continue;
                    }
                    // Error/Failed：仅当本集临时目录或最终目录命中本集文件时才当完成
                    if (hasEpisodeVideos(path, tempDirName, expectedEpisodes, ctx.sourceOffset)
                        || hasEpisodeVideos(savePath, finalRenameBase, expectedEpisodes)
                        || !findCloudDownloadEpisodeVideos(
                                expectedEpisodes, expectedSeason, titleTokens, ctx.sourceOffset).isEmpty()
                        || planScan(ctx, path, savePath, tempDownloadDir, expectedEpisodes,
                                titleTokens, false) != null) {
                        log.info("本集资源已就绪，OpenList 任务状态异常但文件可用，继续后处理 {}", reName);
                        clearDuplicateMagnet(infoHash);
                        break;
                    }
                    // 终态任务（Failed/Error/Canceled）：无文件才算失败。Failed 不等于坏种。
                    if (state == OpenListTaskInfo.State.Failed
                            || state == OpenListTaskInfo.State.Error
                            || state == OpenListTaskInfo.State.Canceled) {
                        // 卡住任务（Failed/Error 且本次新提交）：删除并重新提交，上限内。
                        // 复用/历史任务不在此重提：交由下一轮 RSS 的 adoptOrCleanResidualTasks 清理，
                        // 避免状态查询竞态下误删他人仍可能进行的下载。
                        if (state != OpenListTaskInfo.State.Canceled
                                && ctx.newlySubmittedTid
                                && ctx.resubmitCount < MAX_STUCK_RESUBMIT) {
                            log.warn("离线任务终态失败疑似卡住 state={} error={}，删除并重新提交 {}",
                                    state, taskInfo.getError(), reName);
                            if (resubmitStuckTask(ctx, "终态失败卡住")) {
                                continue;
                            }
                        }
                        // §3.2：任务状态 Failed/Error/Canceled 属于「存疑」。Failed 不等于坏种，
                        // 更不等于"网盘上没有文件"——保留现场，下轮用计划快照重做归位。
                        log.warn("离线任务已终结 state={} error={}（存疑：保留现场，下轮重做归位）",
                                state, taskInfo.getError());
                        uncertainTaskState.incrementAndGet();
                        return Outcome.UNCERTAIN;
                    }
                    // 非终态异常（Failing 等）：按次数重试
                    if (retryLimit > -1 && retry >= retryLimit) {
                        // §3.2 / N7：自动重试次数耗尽 = 「存疑的停推」，不是失败。
                        // 停推只是不再自动重提，pending 与快照都保留，用户可手动重试。
                        log.warn("离线下载重试已耗尽 {} (已重试{}次)（存疑停推，可手动重试）",
                                taskInfo.getError(), retry);
                        uncertainTaskState.incrementAndGet();
                        return Outcome.UNCERTAIN;
                    }
                    retry++;
                    log.info("离线任务重试 {}/{} state={}", retry, retryLimit, state);
                    taskRetry(tid);
                    sleepUntilNextPoll(infoHash, deadlineMs, pollIndex++);
                    continue;
                }

                // 无 tid（10008）：低频轮询本集文件是否出现（勿扫整季其它集）
                if (hasEpisodeVideos(path, tempDirName, expectedEpisodes, ctx.sourceOffset)
                        || hasEpisodeVideos(savePath, finalRenameBase, expectedEpisodes)
                        || !findCloudDownloadEpisodeVideos(
                                expectedEpisodes, expectedSeason, titleTokens, ctx.sourceOffset).isEmpty()) {
                    log.info("10008 本集任务文件已就绪 {}", reName);
                    clearDuplicateMagnet(infoHash);
                    break;
                }
                // 与有 tid 一致：20s -> 1min -> 5min -> 10min
                sleepUntilNextPoll(infoHash, deadlineMs, pollIndex++);
            }

            if (DateTime.now().getTime() >= deadlineMs) {
                Optional<Outcome> timeoutOutcome =
                        confirmDeadlineInspection(ctx, savePath, tid, expectedEpisodes, titleTokens);
                if (timeoutOutcome.isPresent()) {
                    return timeoutOutcome.get();
                }
            }
            // ① finally 前先扫描文件并归位：临时目录优先；否则最终目录中本集相关文件
            // （云下载兜底命中的源目录空壳，在 finalizeFromScan 内按本次扫描结果清理）
            return awaitFilesAfterSuccess(ctx, ani, item, savePath, expectedEpisodes, titleTokens);
        } catch (Exception e) {
            // §3.2：任何未预期异常都是「查不清」，一律存疑。
            // 旧实现 return false 会一路走到清 pending + 记失败 + 下轮重下——
            // 而异常恰恰最可能发生在"文件其实已经在网盘上"的时候（读超时 / 冷却 / 限流 / 预算耗尽）。
            log.error("离线等待异常（存疑：保留 pending / 计划快照 / 临时目录 / 网盘文件）: {}",
                    ExceptionUtils.getMessage(e), e);
            uncertainReadFailure.incrementAndGet();
            return Outcome.UNCERTAIN;
        }
    }

    /**
     * 10008 分支：离线任务回执「任务已存在」。
     * <p>
     * 这是 115 云端去重的常见回执，含义是「这一跳没提交成功」，而不是「网盘上没有文件」：
     * 先删掉本次 add 产生的失败壳任务，再尝试复用同 hash 的既有任务；确实没有可复用的才重新提交。
     * 连续两次「提交即 Failed+10008」说明云端存在不可见、删不掉的同 hash 历史任务（去重死锁），
     * 此时先做一次文件兜底（幽灵旧任务可能已经把这集下完），兜底也没有则进入 24h 长冷却并返回存疑。
     *
     * @return outcome 非空表示本轮等待就此结束；outcome 为空时按 resubmitImmediately 决定是否立即重轮询
     */
    private DuplicateTaskOutcome handleDuplicateOfflineTask(OfflineDownloadContext ctx, Ani ani, Item item,
                                                            String savePath, String tid,
                                                            OpenListTaskInfo.State state, String finalRenameBase,
                                                            List<Double> expectedEpisodes, List<String> titleTokens) {
        String reName = ctx.reName;
        String path = ctx.path;
        String tempDownloadDir = ctx.tempDownloadDir;
        String infoHash = ctx.infoHash;
        log.warn("离线任务报告任务已存在(10008) tid={} state={} {}", tid, state, reName);
        markDuplicateMagnet(infoHash);
        String failedTid = tid;
        // 清理本次 add 产生的失败壳任务，避免列表堆积
        try {
            if (StrUtil.isNotBlank(failedTid)) {
                taskDelete(failedTid);
            }
        } catch (Exception ex) {
            log.debug("删除 10008 失败壳任务 {}: {}", failedTid, ex.getMessage());
        }
        String otherTid = findExistingTaskIdPreferActive(infoHash);
        if (StrUtil.isNotBlank(otherTid) && !otherTid.equals(failedTid)) {
            OpenListTaskInfo.State otherState = taskInfo(otherTid)
                    .map(OpenListTaskInfo::getState).orElse(null);
            if (isActiveState(otherState) || otherState == null) {
                // 进行中或状态未知（查询失败）：保守复用，不误删可能仍在进行的任务
                // 双写：循环内读取本地 tid，finally 清理读取 ctx.tid
                tid = ctx.tid = otherTid;
                // 切换为复用任务：不再是本次新提交，delete=true 收尾不得远程删除它
                ctx.newlySubmittedTid = false;
                log.info("切换到已存在离线任务 tid={} state={} {}", tid, otherState, reName);
            } else {
                // 已有任务是终态失败/未知（卡住）：删除并重新提交，而非死等
                log.warn("已有任务卡住 state={} tid={}，删除并重新提交 {}",
                        otherState, otherTid, reName);
                tid = ctx.tid = otherTid;
                if (resubmitStuckTask(ctx, "10008 已有任务卡住")) {
                    return DuplicateTaskOutcome.resubmitted();
                }
                tid = ctx.tid = null; // 进入无 tid 文件轮询
                ctx.newlySubmittedTid = false;
            }
        } else {
            // 无其他任务：尝试删除本次壳任务并重新提交一次（可能残留已清理）
            if (ctx.resubmitCount < MAX_STUCK_RESUBMIT
                    && resubmitStuckTask(ctx, "10008 无已有任务，重新提交")) {
                return DuplicateTaskOutcome.resubmitted();
            }
            tid = ctx.tid = null; // 进入无 tid 文件轮询
            ctx.newlySubmittedTid = false;
        }
        // 「提交即 Failed+10008」计数：连续 ≥2 次说明 115 云端有同 hash 历史任务
        // 去重死锁（AList 列表不可见、删不掉），重提/等待都不会好转。
        // ctx 计数只在"本轮"有效，而 10008 每轮只发生一次 —— 单靠它永远到不了 2，
        // 所以再叠一层按 infoHash 的跨轮计数（只有"找不到可复用进行中任务"才算一击）。
        boolean adoptedActive = StrUtil.isNotBlank(otherTid) && !otherTid.equals(failedTid)
                && tid != null;
        int strikes = 0;
        if (state == OpenListTaskInfo.State.Failed && !adoptedActive) {
            ctx.instantDuplicateFails++;
            strikes = bumpDuplicateLockStrike(infoHash);
        }
        if (ctx.instantDuplicateFails >= 2 || strikes >= MAX_DUPLICATE_LOCK_STRIKES) {
            // 先兜底检查：幽灵旧任务可能已把文件下完落在临时/最终/云下载目录，
            // 有文件直接进后处理归位，不要浪费这次成果
            EpisodeScanResult dupScan = scanEpisodeFilesOnce(path, savePath, tempDownloadDir,
                    finalRenameBase, expectedEpisodes, titleTokens, ctx.sourceOffset);
            if (dupScan.alreadyFinal()) {
                log.info("10008 死锁但本集文件已在最终目录，视为下载完成 {}", reName);
                clearDuplicateMagnet(infoHash);
                NotificationUtil.send(config, ani,
                        StrFormatter.format("{} 下载完成", item.getReName()),
                        NotificationStatusEnum.DOWNLOAD_END);
                recordHistory(ani, item, "离线下载完成(10008 兜底)");
                return DuplicateTaskOutcome.done(Outcome.SUCCESS);
            }
            if (!dupScan.videoList().isEmpty()) {
                log.info("10008 死锁但兜底发现本集文件 videos={}，继续后处理归位 {}",
                        dupScan.videoList().size(), reName);
                clearDuplicateMagnet(infoHash);
                return DuplicateTaskOutcome.done(finalizeFromScan(ctx, ani, item, savePath, dupScan));
            }
            // 兜底也没找到 → 先试着自己把死锁解开（看门狗关闭时返回 null，行为与之前一致）
            DuplicateTaskOutcome janitorOutcome = clearStuckByJanitor(ctx, config, infoHash, reName);
            if (janitorOutcome != null) {
                return janitorOutcome;
            }
            // 兜底也没找到 → 快速失败 + 长冷却 + 失败队列/通知（人话化提示手动清理）
            markDuplicateMagnetLong(infoHash);
            try {
                purgeHashTasks(infoHash);
            } catch (Exception purgeEx) {
                log.debug("清理 OpenList 任务失败 {}: {}", infoHash, purgeEx.getMessage());
            }
            // 这里曾经归入 UNCERTAIN（"保留现场，下轮重做归位"），但 10008 死锁根本没有
            // 可保留的现场：云端那条任务状态是 Failed、task/info 还 404，文件也不会再出现。
            // 按 UNCERTAIN 处理 = 不记失败、不发通知、pending 不清，于是每 35 分钟重复一次，
            // 用户在 24h 日志里只能看到 18 条「任务已存在(10008)」却收不到任何告警。
            // 判 FAILED：清 pending、写失败队列（attempts+1，可被 3 次上限收敛）、发错误通知；
            // 24h 长冷却仍然保留，避免重推把 115 打爆。
            log.error("{} 115 云端存在该磁力历史任务导致去重死锁(10008)，已进入 24h 长冷却并记为失败；"
                            + "请到 115 离线列表删除该 hash 的旧任务后手动重试，"
                            + "或在设置中开启「115 离线任务看门狗」让 ANI-RSS 自动按 hash 清理后重提", reName);
            uncertainTaskState.incrementAndGet();
            DUPLICATE_LOCK_STRIKES.remove(hashKey(infoHash));
            return DuplicateTaskOutcome.done(Outcome.FAILED);
        }
        // 既没有可复用任务、也没触发长冷却：按低频轮询继续等文件出现
        return DuplicateTaskOutcome.keepPolling();
    }

    /**
     * 10008 死锁时的自愈尝试：让「115 离线任务看门狗」按 hash 删掉 115 侧卡死任务后立刻重提。
     * <p>
     * 为什么需要它：115 侧那条任务卡在 99% 时永远占着 hash，而它在 AList 侧完全不可见
     * （{@code task/offline_download} 返回空），{@code purgeHashTasks} 删不到它，于是每次重提都在
     * 10008 上撞死。看门狗开启时直连 115 的 {@code web/lixian} 按 hash 删除，这是唯一能自愈的路径；
     * 关闭时（默认）返回 {@code null}，调用方行为与之前完全一致（告警 + 24h 长冷却 + 记失败）。
     * <p>
     * 抽成独立方法有两个原因：一是让 10008 分支保持一眼能看懂的编排（结构测试卡了行数上限），
     * 二是把"网络异常绝不能影响死锁判定"这条容错收在一个地方。
     *
     * @return 已清理并成功重提 → {@code resubmitted()}；已清理但本轮重提次数耗尽 → {@code keepPolling()}；
     *         未清理（未开启 / 未卡死 / 异常）→ {@code null}
     */
    private DuplicateTaskOutcome clearStuckByJanitor(OfflineDownloadContext ctx, Config config,
                                                    String infoHash, String reName) {
        boolean cleared;
        try {
            cleared = Offline115Janitor.deleteIfStuck(config, infoHash);
        } catch (Exception e) {
            log.debug("115 离线任务看门狗异常 {}: {}", infoHash, e.getMessage());
            return null;
        }
        if (!cleared) {
            return null;
        }
        log.info("115 侧卡死离线任务已按 hash 删除，跳过长冷却直接重提 {}", reName);
        if (resubmitStuckTask(ctx, "115 侧卡死任务已清理")) {
            DUPLICATE_LOCK_STRIKES.remove(hashKey(infoHash));
            return DuplicateTaskOutcome.resubmitted();
        }
        // 本轮重提次数已耗尽：不清 pending、不记失败、不发通知，
        // 让 pending 到期后由下一轮自然重试（此时 hash 已经可用了）
        DUPLICATE_LOCK_STRIKES.remove(hashKey(infoHash));
        return DuplicateTaskOutcome.keepPolling();
    }

    /**
     * 10008 分支的处理结果。
     *
     * @param outcome             非空表示本轮等待以该结论结束
     * @param resubmitImmediately true 表示已经重新提交，应立即开始下一轮轮询（不睡）
     */
    private record DuplicateTaskOutcome(Outcome outcome, boolean resubmitImmediately) {
        static DuplicateTaskOutcome done(Outcome outcome) {
            return new DuplicateTaskOutcome(outcome, false);
        }

        static DuplicateTaskOutcome resubmitted() {
            return new DuplicateTaskOutcome(null, true);
        }

        static DuplicateTaskOutcome keepPolling() {
            return new DuplicateTaskOutcome(null, false);
        }
    }

    /**
     * 等待窗口到期后的最终兜底检查。
     *
     * @return {@link Outcome#UNCERTAIN} 表示终检未发现稳定的本集视频（存疑：保留现场，下轮重做归位）；
     * 空表示终检通过，可以继续后处理
     */
    private Optional<Outcome> confirmDeadlineInspection(OfflineDownloadContext ctx, String savePath, String tid,
                                                        List<Double> expectedEpisodes, List<String> titleTokens) {
        String reName = ctx.reName;
        String path = ctx.path;
        String tempDirName = ctx.tempDirName;
        String infoHash = ctx.infoHash;
        int waitMinutes = ctx.waitMinutes;
        // 最终兜底：绕过缓存并确认文件大小稳定，避免状态更新滞后导致误判失败。
        TimeoutFileInspection inspection = inspectTimeoutFiles(
                path, savePath, tempDirName, expectedEpisodes, titleTokens, ctx.sourceOffset);
        String finalState = tid == null
                ? "no-tid"
                : taskInfo(tid).map(info -> String.valueOf(info.getState())).orElse("unknown");
        if (inspection.ready()) {
            log.info("离线超时终检通过，继续后处理 {} tid={} state={} videos={} totalBytes={} stable={}",
                    reName, tid, finalState, inspection.videoCount(), inspection.totalBytes(), inspection.stable());
            clearDuplicateMagnet(infoHash);
            return Optional.empty();
        } else {
            // §3.2：等待期结束仍无完成信号 = 「存疑」。绝不能清 pending / 写失败队列：
            // 超时只说明"这一轮没等到"，下一轮用计划快照重做归位即可（N2：读失败 ≠ 文件不在）。
            // 这里也不再 purgeHashTasks：存疑期间不动网盘任何东西（D6），
            // 进行中的远端任务留给下一轮 adoptOrCleanResidualTasks 复用。
            log.warn("{} 超过离线超时 {} 分钟，终检未发现稳定的本集视频"
                            + "（存疑：保留 pending / 计划快照 / 临时目录 / 网盘文件）"
                            + " tid={} state={} videos={} totalBytes={} stable={}",
                    reName, waitMinutes, tid, finalState, inspection.videoCount(),
                    inspection.totalBytes(), inspection.stable());
            clearDuplicateMagnet(infoHash);
            uncertainWaitExpired.incrementAndGet();
            return Optional.of(Outcome.UNCERTAIN);
        }
    }

    /**
     * 成功信号之后的收尾：扫描本集文件 → 归位，或在宽限期内重扫。
     * <p>
     * 只产出两种结果：{@link Outcome#SUCCESS}（文件已确认落盘，归位/通知/历史记录都已完成）
     * 与 {@link Outcome#UNCERTAIN}（宽限期内文件始终不可见，保留现场，下轮重做归位）。
     * 宽限期专门对付 115 的落盘滞后：任务报成功时，目录列举里往往还看不到文件。
     */
    private Outcome awaitFilesAfterSuccess(OfflineDownloadContext ctx, Ani ani, Item item, String savePath,
                                           List<Double> expectedEpisodes, List<String> titleTokens) {
        // ① finally 前先扫描文件：临时目录优先；否则最终目录中本集相关文件
        // 云下载兜底命中时记录文件源目录：移动成功后清理这些源目录残留的空壳（115 任务目录）
        long fileGraceDeadlineMs = Math.min(ctx.deadlineMs,
                System.currentTimeMillis() + POST_SUCCESS_FILE_GRACE_MS);
        while (true) {
            EpisodeScanResult scan = scanEpisodeFilesOnce(ctx.path, savePath, ctx.tempDownloadDir,
                    ctx.finalRenameBase, expectedEpisodes, titleTokens, ctx.sourceOffset);
            if (scan.alreadyFinal()) {
                // 已在最终目录顶层：不要再 rename/move 到自己，直接成功；
                // 视频/字幕已确认落盘，强制清掉临时目录（含嵌套残留）
                log.info("本集文件已在最终目录，视为下载完成 {}", ctx.reName);
                if (ctx.tempDownloadDir != null) {
                    settleTempDirCleanup(savePath, ctx.tempDirName, List.of());
                }
                clearDuplicateMagnet(ctx.infoHash);
                NotificationUtil.send(config, ani,
                        StrFormatter.format("{} 下载完成", item.getReName()),
                        NotificationStatusEnum.DOWNLOAD_END);
                recordHistory(ani, item, "离线下载完成");
                return Outcome.SUCCESS;
            }
            if (!scan.videoList().isEmpty()) {
                return finalizeFromScan(ctx, ani, item, savePath, scan);
            }
            // P2: 旧启发式按集数认不出文件（115 改名/无集数）时，计划能认领就直接归位：
            // 这是"任务报成功/失败但文件其实在"的另一半——没有计划只能等到宽限期结束判失败
            EpisodeScanResult byPlan = planScan(ctx, ctx.path, savePath, ctx.tempDownloadDir,
                    expectedEpisodes, titleTokens, false);
            if (byPlan != null) {
                log.info("任务已结束，旧口径未识别出本集文件，按计划认领并归位 {}", ctx.reName);
                clearDuplicateMagnet(ctx.infoHash);
                return finalizeFromScan(ctx, ani, item, savePath, byPlan);
            }
            if (System.currentTimeMillis() >= fileGraceDeadlineMs) {
                // §3.2：任务报完成但文件一直不可见 = 「存疑」。
                // 旧实现这里 return false → 清 pending + 记失败 + 下轮重下，
                // 而 115 的落盘滞后常常就在下一分钟到位，于是重复下单在网盘堆出第二份产物。
                log.warn("任务已完成但本集文件在 {}s 宽限期内始终不可见（存疑：保留现场，下轮重做归位） {}",
                        POST_SUCCESS_FILE_GRACE_MS / 1000, ctx.reName);
                uncertainWaitExpired.incrementAndGet();
                return Outcome.UNCERTAIN;
            }
            log.info("任务已完成但本集文件尚未可见，{}s 后重扫 {}",
                    POST_SUCCESS_FILE_GRACE_POLL_MS / 1000, ctx.reName);
            // 只失效本次扫描涉及的目录（最终目录 + 临时目录），
            // 不要把其它订阅已构建的列举缓存一起打掉
            api.invalidateFindFilesCache(savePath, ctx.tempDownloadDir);
            ThreadUtil.sleep(POST_SUCCESS_FILE_GRACE_POLL_MS);
        }
    }

    /**
     * 后处理：对一次扫描命中的本集文件执行重命名 → 移动 → 顶层校验（失败重试）→ 清理临时/云下载
     * 空壳 → 合集缺集校验 → 完成通知。等待循环与 10008 死锁快速路径共用。
     * <p>
     * v3：返回 {@link Outcome}。本方法只产出两种结果——
     * {@link Outcome#SUCCESS}（归位 + 确认 + 清临时目录 + 通知全部完成）或
     * {@link Outcome#UNCERTAIN}（归位/确认没成，<b>保留临时目录与 pending</b>，下轮重做归位）。
     * 它<b>不会</b>返回 FAILED：这里没有任何"本地可确定不可恢复"的信息。
     */
    private Outcome finalizeFromScan(OfflineDownloadContext ctx, Ani ani, Item item, String savePath,
                                     EpisodeScanResult scan) {
        OpenListFileService.FinalizeResult result = fileService.finalizeFromScan(
                new OpenListFileService.FinalizeContext(
                        ctx.reName, ctx.finalRenameBase, ctx.tempDirName, ctx.isCollection,
                        ctx.collectionPlan != null, ctx.sourceOffset, ctx.plan),
                ani, item, savePath, scan);
        ctx.planMissingVideos = result.planMissingVideos();
        if (result.finalizedItems() != null) {
            ctx.finalizedItems = result.finalizedItems();
        }
        return result.success() ? Outcome.SUCCESS : Outcome.UNCERTAIN;
    }

    /**
     * 计划扫描：只看"我们要的那些文件到了没"，与集数解析/模板命名无关。
     * <p>
     * 候选目录按代价递增逐个并入（与 {@link #scanEpisodeFilesOnce} 同一优先级）：
     * 本次任务的临时目录 → 最终目录递归（历史/其它路径搬过去的）→ 115 云下载兜底（带标题守卫）。
     * 每并入一批就比一次，命中即止，尽量少发列举请求。
     *
     * @return 计划内视频全部到位时的扫描结果（可直接交给 finalizeFromScan）；否则 null
     */
    private EpisodeScanResult planScan(OfflineDownloadContext ctx, String path, String savePath,
                                       String tempDownloadDir, List<Double> expectedEpisodes,
                                       List<String> titleTokens) {
        return planScan(ctx, path, savePath, tempDownloadDir, expectedEpisodes, titleTokens, true);
    }

    /**
     * @param requireAllVideos true=只有"计划内视频全到位"才算命中（P1 提前收尾）；
     *                         false=只要<b>有任何</b>计划条目被认领就算命中（任务已终态时交给
     *                         {@link #finalizeFromScan} 按计划归位，缺的部分记进失败队列）
     */
    private EpisodeScanResult planScan(OfflineDownloadContext ctx, String path, String savePath,
                                       String tempDownloadDir, List<Double> expectedEpisodes,
                                       List<String> titleTokens, boolean requireAllVideos) {
        return fileService.planScan(ctx.plan, path, savePath, tempDownloadDir, expectedEpisodes,
                titleTokens, requireAllVideos, ctx.reName);
    }

    /**
     * P4 启动恢复：把"重启前/重启期间其实已经下完"的离线任务补归位。
     * <p>
     * 背景：启动时 {@code TorrentUtil.cleanupOrphanPending()} 会清掉待完成标记，
     * 让下一轮 RSS 重新提交（远端任务由 10008/adopt 接管）。但若文件其实早就下完了，
     * "重新提交 + 扫目录反推"是绕远路，还可能因为下载器状态不更新而白等一轮甚至超时。
     * 计划快照里有确切的文件清单与字节数，因此启动后做一次<b>只读比对</b>：
     * 齐了就立刻重命名/移动/标记完成；没齐就把快照丢掉，交回 RSS 正常轮次。
     * <p>
     * 全部包在 try/catch 里：恢复只是补救手段，任何失败都不该影响启动与后续轮次。
     */
    void recoverOfflinePlans() {
        recoverOfflinePlans(AniUtil.getAniList());
    }

    /**
     * 恢复入口（订阅列表作为入参，便于单测直接驱动；生产走 {@link #recoverOfflinePlans()}）
     */
    void recoverOfflinePlans(List<Ani> aniList) {
        List<TorrentPlanRecord> records = OfflinePlanStore.list();
        if (records.isEmpty()) {
            return;
        }
        if (aniList == null || aniList.isEmpty()) {
            // 订阅列表还没加载出来：本轮不做任何判断（尤其不能因为"查不到订阅"就删快照）
            log.info("离线计划恢复跳过：订阅列表尚未就绪，{} 份快照保留待下次启动", records.size());
            return;
        }
        Map<String, Ani> aniById = aniList.stream()
                .filter(a -> a != null && StrUtil.isNotBlank(a.getId()))
                .collect(Collectors.toMap(Ani::getId, a -> a, (a, b) -> a));
        for (TorrentPlanRecord record : records) {
            try {
                recoverOnePlan(record, aniById.get(record.getAniId()));
            } catch (Exception e) {
                // 保留快照：可能是网盘暂时不可用，下次启动再试
                log.warn("启动恢复离线计划失败（保留快照） {}: {}",
                        record.getInfoHash(), ExceptionUtils.getMessage(e));
            }
        }
    }

    /**
     * 恢复单个计划：候选目录只读比对 → 齐了才归位 → 标记完成 → 删除快照。
     */
    private void recoverOnePlan(TorrentPlanRecord record, Ani ani) {
        fileService.recoverOnePlan(record, ani);
    }

    /**
     * 记录离线下载历史（成功侧）。
     * <p>
     * qB / Transmission / Aria2 的历史由 {@code DownloadService.notification} 统一记录，
     * 但 OpenList 走的是自己的完成判定链路，不经过该方法，需在此单独埋点。
     * <p>
     * 合集必须按实际落地的集数逐条记账：一次 01-12 的合集只记一条 E01 时，
     * 记录页看起来"只下了第 1 集"，日/月统计也会少算其余集数。
     */
    private void recordHistory(Ani ani, Item item, String note) {
        try {
            if (ani == null || item == null) {
                return;
            }
            String source = ConfigUtil.CONFIG.getDownloadToolType();
            List<Double> episodes = sortedEpisodeRange(item.getEpisodeRange());
            List<String> batchReNames = batchEpisodeReNames(item.getReName(), episodes);
            if (episodes.size() > 1 && batchReNames.size() == episodes.size()) {
                String scope = episodeSpanLabel(episodes);
                String batchNote = StrUtil.isBlank(note)
                        ? StrFormatter.format("合集下载 {}（共 {} 集）", scope, episodes.size())
                        : StrFormatter.format("{}（合集 {}，共 {} 集）", note, scope, episodes.size());
                for (int i = 0; i < episodes.size(); i++) {
                    DownloadHistory.record(ani.getId(), ani.getTitle(), batchReNames.get(i), item.getInfoHash(),
                            episodes.get(i), item.getLength(), source, ani.getSubgroup(),
                            DownloadHistory.Result.SUCCESS, batchNote);
                }
                return;
            }
            DownloadHistory.record(ani.getId(), ani.getTitle(), item.getReName(), item.getInfoHash(),
                    item.getEpisode(), item.getLength(), source, ani.getSubgroup(),
                    DownloadHistory.Result.SUCCESS, note);
        } catch (Exception e) {
            log.debug("记录离线下载历史失败: {}", e.getMessage());
        }
    }

    /** 合集单轮记账上限：超出则退回单条摘要，避免异常范围把历史刷爆 */
    private static final int BATCH_HISTORY_MAX_EPISODES = 200;

    /**
     * 合集范围归一：去空、去重、升序。
     */
    static List<Double> sortedEpisodeRange(List<Double> range) {
        if (range == null || range.isEmpty()) {
            return List.of();
        }
        return range.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    /**
     * 由合集条目的 reName 推导每一集的最终名字，只认「…E01」这种以集数收尾的命名。
     * 自定义模板（结尾不是 E+数字）返回空列表，调用方退回单条记账。
     */
    static List<String> batchEpisodeReNames(String reName, List<Double> episodes) {
        if (StrUtil.isBlank(reName) || episodes == null || episodes.size() < 2
                || episodes.size() > BATCH_HISTORY_MAX_EPISODES) {
            return List.of();
        }
        int end = reName.length();
        int digitsStart = end;
        while (digitsStart > 0 && Character.isDigit(reName.charAt(digitsStart - 1))) {
            digitsStart--;
        }
        if (digitsStart == end || digitsStart == 0) {
            return List.of();
        }
        char marker = reName.charAt(digitsStart - 1);
        if (marker != 'E' && marker != 'e') {
            return List.of();
        }
        String prefix = reName.substring(0, digitsStart);
        int width = Math.max(end - digitsStart, 2);
        List<String> names = new ArrayList<>(episodes.size());
        for (Double episode : episodes) {
            names.add(prefix + episodeToken(episode, width));
        }
        return names;
    }

    private static String episodeToken(double episode, int width) {
        if (episode == Math.rint(episode)) {
            return String.format("%0" + width + "d", (long) episode);
        }
        return java.math.BigDecimal.valueOf(episode).stripTrailingZeros().toPlainString();
    }

    /**
     * 片段标签：连续整数记成 {@code 01-12}，否则逗号列出前几个。
     */
    static String episodeSpanLabel(List<Double> episodes) {
        if (episodes == null || episodes.isEmpty()) {
            return "";
        }
        if (episodes.size() == 1) {
            return episodeToken(episodes.get(0), 2);
        }
        boolean contiguous = true;
        for (int i = 1; i < episodes.size(); i++) {
            if (episodes.get(i) - episodes.get(i - 1) != 1D) {
                contiguous = false;
                break;
            }
        }
        if (contiguous) {
            return episodeToken(episodes.get(0), 2) + "-"
                    + episodeToken(episodes.get(episodes.size() - 1), 2);
        }
        String joined = episodes.stream()
                .limit(6)
                .map(episode -> episodeToken(episode, 2))
                .collect(Collectors.joining(","));
        return episodes.size() > 6 ? joined + ",…" : joined;
    }

    /**
     * 取消 / 让路的分流结果：照常完成、保留现场、清理 pending。
     */
    enum CancelAction {
        PROCEED, HOLD, ABORT
    }

    /**
     * 取消和让路必须分开处置。
     * <p>
     * 线上事故：手动刷新插队被当成"用户取消"，清理逻辑按全部在途 hash 去删远端离线任务，
     * 把别的订阅正在下载、甚至已经下完的任务连任务记录一起删了，日志还写成"离线下载被用户取消"。
     *
     * @param explicitlyCancelled 该 hash 是否被显式点名取消（用户取消 / 清理远端任务）
     * @param cancelled           本轮是否收到取消信号（含让路）
     * @param yieldRequested      取消信号是否只是"让路给手动刷新"
     * @param outcome             本轮离线终态
     */
    static CancelAction resolveCancelAction(boolean explicitlyCancelled, boolean cancelled,
                                            boolean yieldRequested, Outcome outcome) {
        if (!cancelled && !explicitlyCancelled) {
            return CancelAction.PROCEED;
        }
        if (outcome == Outcome.SUCCESS) {
            return CancelAction.PROCEED;
        }
        if (!explicitlyCancelled && yieldRequested) {
            return CancelAction.HOLD;
        }
        return CancelAction.ABORT;
    }

    /**
     * 扫描一次本集文件：临时目录 → savePath（模板名）→ savePath 递归（按集数）→ 云下载目录（按集数+标题守卫）。
     * 只读不移动；alreadyFinal 判定要求视频全部位于 savePath 顶层（递归子目录命中不算，继续走重命名/移动）。
     */
    private EpisodeScanResult scanEpisodeFilesOnce(String path, String savePath, String tempDownloadDir,
                                                   String finalRenameBase, List<Double> episodeRange,
                                                   List<String> titleTokens, int sourceOffset) {
        return fileService.scanEpisodeFilesOnce(path, savePath, tempDownloadDir, finalRenameBase,
                episodeRange, titleTokens, sourceOffset);
    }

    /**
     * 目标名去重：保证 renameMap 的 value 互不相同，撞名时让后来者避让。
     * <p>
     * 为什么不能再像以前那样直接抛 {@code IllegalStateException}：目标名撞车最常见的成因是
     * 「同一集在网盘上有两份文件」（上一轮重复下单的产物、同集多语言版本），
     * 而这恰恰发生在<b>文件其实已经落盘</b>的时候。抛异常会让整集被判"离线失败"，
     * 清掉 pending 后下一轮再重下、再撞名，形成无限循环且每轮往网盘多堆一份文件。
     * <p>
     * 避让优先级：
     * <ol>
     *   <li>当前名已等于目标名的条目（恒等映射）优先——它本来就在正确位置，不该被改写；</li>
     *   <li>其余撞名者退回自己的原名；</li>
     *   <li>原名也被占用时加序号后缀。</li>
     * </ol>
     * 恒等映射是 no-op（重命名阶段会跳过），但仍留在 map 里，供移动阶段判定"无需移动"。
     */
    static void dedupeRenameTargets(Map<String, String> renameMap) {
        OpenListFileService.dedupeRenameTargets(renameMap);
    }

    /**
     * 构建视频/字幕 → 目标名 的重命名映射（离线完成后归位用）。
     * 单视频：以模板基名（合集按文件集数替换）命名；字幕继承视频名+语言后缀。
     * 多视频：按文件名提取集数替换模板集数；字幕优先按主名配对，其次按集数配对；
     * 仍未匹配的字幕以「首个视频的重命名后主名」为基名（而非原始文件名），
     * 避免视频已改模板名、字幕仍是原始名导致播放器配对失败。
     */
    private Map<String, String> buildEpisodeRenameMap(List<OpenListFileInfo> videoList,
                                                      List<OpenListFileInfo> subtitleList,
                                                      String finalRenameBase,
                                                      boolean isCollection,
                                                      Integer season,
                                                      int episodeOffset) {
        return fileService.buildEpisodeRenameMap(videoList, subtitleList, finalRenameBase,
                isCollection, season, episodeOffset);
    }

    /**
     * 合集最终命名：以订阅模板命名结果为基名，仅替换/补全集数。
     * 临时目录名使用源标题，不应传入本方法。
     */
    String collectionEpisodeReName(String originalName, String reName, Integer season) {
        return collectionEpisodeReName(originalName, reName, season, 0);
    }

    /**
     * @param episodeOffset 文件名集数 → 最终集数的平移量（来源 RSS 的集数偏移，见 {@link #sourceOffsetOf}）。
     *                      文件名用的是源的编号方式（Baha 累计集数 96），模板基名用的是季内集数（24），
     *                      差的就是这个偏移；传 0 即「文件名集数就是最终集数」。
     */
    String collectionEpisodeReName(String originalName, String reName, Integer season, int episodeOffset) {
        if (StrUtil.isBlank(originalName) || StrUtil.isBlank(reName)) {
            return reName;
        }

        String episode = shiftEpisode(extractEpisodeFromFileName(originalName), episodeOffset);
        if (StrUtil.isBlank(episode)) {
            // 特典/无集数文件([Character PV 01]、[CM]、[Menu]、SPs 等): 保留原名, 避免与正片重命名冲突
            return FileUtil.mainName(originalName);
        }
        if (reName.contains(".E")) {
            return reName.replaceAll("\\.E\\d+(\\.5)?", ".E" + episode);
        }
        if (reName.matches(".*[Ss]\\d+.*E\\d+.*")) {
            return reName.replaceAll("E\\d+(\\.5)?", "E" + episode);
        }

        int seasonNumber = season == null || season < 0 ? 1 : season;
        return reName + " S" + String.format("%02d", seasonNumber) + "E" + formatEpisode(episode);
    }

    /**
     * 文件名里的集数 → 最终集数：加上「来源 RSS 的集数偏移」。
     * <p>
     * 平移量必须来自<b>产生该条目的那条 RSS</b>，而不是订阅的 {@code ani.offset}：
     * 备用 RSS 各自带偏移时两者不同（实测 96 应归到 24，用订阅偏移则仍是 96）。
     * 偏移为 0 或集数不是数字时原样返回，行为与改造前一致。
     * 实现在 {@link BaseDownload#shiftEpisode}（qB/Aria2 重命名链路共用同一份）。
     */
    private static String shiftEpisode(String episode, int episodeOffset) {
        return BaseDownload.shiftEpisode(episode, episodeOffset);
    }

    private static String formatEpisode(String episode) {
        try {
            if (episode.endsWith(".5")) {
                return String.format("%02d.5", Integer.parseInt(episode.substring(0, episode.length() - 2)));
            }
            return String.format("%02d", Integer.parseInt(episode));
        } catch (NumberFormatException ignored) {
            return episode;
        }
    }

    EpisodeValidation validateCollectionEpisodes(List<Double> expected, List<OpenListFileInfo> actualVideos) {
        return validateCollectionEpisodes(expected, actualVideos, 0);
    }

    /**
     * @param episodeOffset actualVideos 文件名集数的口径平移量（源命名文件传来源 RSS 偏移，
     *                      模板名/顶层已归位文件传 0）
     */
    EpisodeValidation validateCollectionEpisodes(List<Double> expected, List<OpenListFileInfo> actualVideos,
                                                 int episodeOffset) {
        LinkedHashSet<Double> expectedEpisodes = expected == null
                ? new LinkedHashSet<>()
                : expected.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<Double> downloadedEpisodes = actualVideos == null
                ? Set.of()
                : actualVideos.stream()
                .filter(f -> FileUtils.isVideoFormat(f.getName()))
                .map(OpenListFileInfo::getName)
                .map(this::extractEpisodeFromFileName)
                .filter(StrUtil::isNotBlank)
                .map(episode -> shiftEpisode(episode, episodeOffset))
                .map(OpenList::parseEpisodeNumber)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<Double> matched = expectedEpisodes.stream().filter(downloadedEpisodes::contains).toList();
        List<Double> missing = expectedEpisodes.stream().filter(ep -> !downloadedEpisodes.contains(ep)).toList();
        return new EpisodeValidation(List.copyOf(expectedEpisodes), matched, missing);
    }

    private static Double parseEpisodeNumber(String episode) {
        // 提不出集数的文件名会传入 null：Double.parseDouble(null) 在 JDK 内部
        // (FloatingDecimal.parseDouble) 执行 in.trim() 抛 NPE 且不被 NumberFormatException 捕获
        if (StrUtil.isBlank(episode)) {
            return null;
        }
        try {
            return Double.parseDouble(episode);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    record EpisodeValidation(List<Double> expected, List<Double> matched, List<Double> missing) {
    }

    @Override
    public Boolean delete(TorrentsInfo torrentsInfo, Boolean deleteFiles) {
        return false;
    }

    @Override
    public Boolean rename(TorrentsInfo torrentsInfo) {
        return false;
    }

    @Override
    public Boolean addTags(TorrentsInfo torrentsInfo, String tags) {
        return false;
    }

    @Override
    public void updateTrackers(Set<String> trackers) {

    }

    @Override
    public void setSavePath(TorrentsInfo torrentsInfo, String path) {

    }

    /**
     * 创建文件夹
     *
     * @param path 路径
     */
    public void mkdir(String path) {
        api.mkdir(path);
    }

    /**
     * 移动文件
     *
     * @param srcDir 原目录
     * @param dstDir 目标目录
     * @param names  文件名
     */
    public void fsMove(String srcDir, String dstDir, List<String> names) {
        api.fsMove(srcDir, dstDir, names);
    }

    /**
     * 删除文件
     *
     * @param dir   目录
     * @param names 文件名
     */
    public void fsRemove(String dir, List<String> names) {
        api.fsRemove(dir, names);
    }

    /**
     * 强制下载用: 删除网盘目录下与 reName 匹配的已有文件。
     * 递归列举（子目录/临时目录中的原始命名文件也要删，否则强下重提交被 115 去重挡住，
     * 只能等满离线超时才被终检救回）；仅删文件不删目录（目录交给临时目录残留清理），
     * 避免把与 reName 同名的目录（115 按文件名建目录）误当文件整树删除。
     */
    public void forceDeleteFiles(String dirPath, String reName) {
        if (StrUtil.isBlank(dirPath) || StrUtil.isBlank(reName)) {
            return;
        }
        String target = reName.trim().toUpperCase();
        String episodeKey = ReUtil.contains(StringEnum.SEASON_REG, reName)
                ? ReUtil.get(StringEnum.SEASON_REG, reName, 0).toLowerCase(Locale.ROOT)
                : null;
        Map<String, List<String>> toRemoveByDir = new LinkedHashMap<>();
        try {
            for (OpenListFileInfo entry : findFiles(dirPath)) {
                if (Boolean.TRUE.equals(entry.getIsDir())) {
                    continue;
                }
                String name = entry.getName();
                if (StrUtil.isBlank(name)) {
                    continue;
                }
                String main = FileUtil.mainName(new File(name)).trim().toUpperCase();
                boolean matched = main.equals(target) || main.contains(target);
                // 原始命名文件（如 "[字幕组] 标题 - 01 [1080p].mkv"）按 SxxExx 集数匹配
                if (!matched && episodeKey != null && FileUtils.isVideoFormat(name)
                        && ReUtil.contains(StringEnum.SEASON_REG, name)
                        && episodeKey.equalsIgnoreCase(ReUtil.get(StringEnum.SEASON_REG, name, 0))) {
                    matched = true;
                }
                if (matched) {
                    String dir = StrUtil.blankToDefault(entry.getPath(), dirPath);
                    toRemoveByDir.computeIfAbsent(dir, k -> new ArrayList<>()).add(name);
                }
            }
        } catch (Exception e) {
            log.warn("强制下载: 列出网盘目录失败 {}: {}", dirPath, ExceptionUtils.getMessage(e));
            return;
        }
        for (Map.Entry<String, List<String>> entry : toRemoveByDir.entrySet()) {
            try {
                fsRemove(entry.getKey(), entry.getValue());
                log.info("强制下载: 删除网盘已有文件 {}/{}", entry.getKey(), entry.getValue());
            } catch (Exception e) {
                log.warn("强制下载: 删除网盘文件失败 {}/{}: {}",
                        entry.getKey(), entry.getValue(), ExceptionUtils.getMessage(e));
            }
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * 安全约束：仅从「临时目录样」的一级子目录（looksLikeTempEpisodeDir）或云下载残留目录归位，
     * 不碰用户自组织的普通目录；顶层已有本集视频时直接返回 ALREADY_AT_TOP 不重复动作。
     */
    @Override
    public RelocateResult relocateEpisodeFiles(Ani ani, Item item, String downloadPath) {
        return fileService.relocateEpisodeFiles(ani, item, downloadPath);
    }

    /**
     * 本次离线下载使用的临时目录名。
     * <p>
     * 非合集 = 最终命名（{@code item.getReName()}）；合集 = 源标题的首段
     * （整季包用原始标题建目录，最终命名仍走模板）。
     * <p>
     * <b>必须与 {@link #submitOffline} 共用同一实现</b>：归位对账靠这个名字定点找到文件，
     * 两边算出来的名字一旦漂移，就会"下载完了却永远找不到"，进而被判成需要重新下载。
     */
    static String resolveTempDirName(Item item) {
        return OpenListPolicy.resolveTempDirName(item);
    }

    /**
     * 文件相对 base 的一级子目录名（文件直接在 base 下时返回 null/空）
     */
    private static String firstPathSegmentUnder(OpenListFileInfo file, String base) {
        return OpenListPolicy.firstPathSegmentUnder(file, base);
    }

    /**
     * 文件是否位于 prefix 目录下（含其自身路径）。
     */
    static boolean isUnderPath(OpenListFileInfo file, String prefix) {
        return OpenListPolicy.isUnderPath(file, prefix);
    }

    /**
     * 去掉路径尾部斜杠，用于路径相等比较（兼容 115/OpenList 返回的目录路径格式差异）
     */
    static String trimTrailingSlash(String path) {
        return OpenListPolicy.trimTrailingSlash(path);
    }

    /**
     * 洗版删除目标判定：名称含 seasonKey 的旧文件/目录，但排除本次任务目录
     * （刚 mkdir 创建的目录，否则洗版会删掉它导致离线任务落点丢失）
     */
    /**
     * 备用RSS洗版：删除目标目录下与本次同集、且不是本任务目录的旧条目。
     * <p>
     * 用<b>严格版</b>列举：宽容版会把"列举失败"吞成空列表 —— 洗版就会静默地什么都不删，
     * 而用户以为已经替换完成（同一文件里"P0-3：必须用 fsListStrict"就是这个道理）。
     *
     * @param savePath       目标目录（网盘虚拟路径）
     * @param seasonKey      本次目标集的 SxxExx
     * @param currentDirName 刚 mkdir 的本任务目录名：必须排除（删掉任务落点 = 任务 Failed → 10008 死循环）
     * @return 实际删除的条目数
     * @throws RuntimeException 列举或删除失败（调用方仅 WARN，不中断本次下载）
     */
    int washStandbyFiles(String savePath, String seasonKey, String currentDirName) {
        List<String> targets = api.fsListStrict(savePath, true).stream()
                .map(OpenListFileInfo::getName)
                .filter(name -> isWashTarget(name, seasonKey, currentDirName))
                .toList();
        for (String name : targets) {
            fsRemove(savePath, List.of(name));
            log.info("已开启备用RSS, 自动删除 {}/{}", savePath, name);
        }
        return targets.size();
    }

    /**
     * 洗版目标判定（纯函数，便于单测固化）。
     * <p>
     * 必须用"提取出 SxxExx 后<b>整体相等</b>"，不能用 {@code name.contains(seasonKey)}：
     * 后者会把 {@code S01E010} / {@code S01E01.5} 都当成 {@code S01E01} 删掉 ——
     * 而本仓库明确区分 {@code .5} 集（集数索引键口径就是 {@code 2:1.5}）。
     * 大小写也要忽略：网盘/下载器回的名字大小写不保证（与本地路径的 equalsIgnoreCase 同口径）。
     *
     * @param name           网盘上的条目名
     * @param seasonKey      本次目标集的 SxxExx（来自 reName）
     * @param currentDirName 刚创建的本任务目录名，绞不能删
     */
    static boolean isWashTarget(String name, String seasonKey, String currentDirName) {
        return OpenListPolicy.isWashTarget(name, seasonKey, currentDirName);
    }

    /**
     * 解析 115 云下载兜底目录（纯函数，便于单测）：
     * - 配置非空：直接使用配置路径（归一化斜杠）
     * - 配置为空：在根目录列表里找名字含"云下载"的目录（自动发现）
     * - 找不到：返回 null（不启用兜底）
     */
    static String pickCloudDir(String configured, List<String> rootNames) {
        return OpenListPolicy.pickCloudDir(configured, rootNames);
    }

    /**
     * 115 云下载兜底目录（进程内缓存一次自动发现结果；配置优先）
     */
    private String resolvedCloudDir;

    private String resolveCloudDownloadDir() {
        String configured = config == null ? null : config.getAlistCloudDownloadDir();
        if (StrUtil.isNotBlank(configured)) {
            return configured.replace('\\', '/');
        }
        if (resolvedCloudDir != null) {
            return resolvedCloudDir;
        }
        try {
            resolvedCloudDir = findCloudDownloadDirRecursive("/", 0);
        } catch (Exception e) {
            log.debug("自动发现 115 云下载目录失败: {}", ExceptionUtils.getMessage(e));
            resolvedCloudDir = null;
        }
        return resolvedCloudDir;
    }

    /**
     * 递归自动发现"云下载"目录（深度上限 2）。
     * 云下载可能位于根目录直接子项（/云下载），也可能位于挂载点下（如 /115/云下载、
     * /115/MyCloud/云下载 等），只扫根目录会漏掉后者。
     */
    private String findCloudDownloadDirRecursive(String dir, int depth) {
        if (depth > 2) {
            return null;
        }
        List<OpenListFileInfo> entries = fsList(dir, true);
        String direct = pickCloudDir(null, entries.stream()
                .map(OpenListFileInfo::getName)
                .toList());
        if (direct != null) {
            return "/".equals(dir) ? direct : dir + direct;
        }
        for (OpenListFileInfo entry : entries) {
            if (!Boolean.TRUE.equals(entry.getIsDir())) {
                continue;
            }
            String child = "/".equals(dir) ? "/" + entry.getName() : dir + "/" + entry.getName();
            String found = findCloudDownloadDirRecursive(child, depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * 扫描 115 云下载目录全部文件（原始标题命名，供按集数匹配与后处理移动）。
     * 未配置且自动发现失败时返回空列表。
     */
    private List<OpenListFileInfo> findCloudDownloadFiles() {
        String cloudDir = resolveCloudDownloadDir();
        if (StrUtil.isBlank(cloudDir)) {
            return List.of();
        }
        try {
            // 每轮只强制刷新一次（与严格版 {@link #findCloudDownloadFilesStrict} 同一口径）：
            // 本方法会被 planScan 以「每集 × 每轮 × 每个早退检查点」的频次调用，
            // 原先每次调用都 invalidate + 递归重走，请求数于是随「集数 × 检查点 × 云目录子目录数」
            // 放大 —— 一个 12 集的订阅就是几十次 fs/list，网盘一抖就是几十次失败。
            // "刷新一次"的语义不变（刚提交的离线任务可能刚落盘），其余调用复用共享列举缓存。
            if (OpenListApi.markCloudListingRefreshedThisRound(cloudDir)) {
                api.invalidateFindFilesCache(cloudDir);
            }
            return findFiles(cloudDir);
        } catch (Exception e) {
            log.debug("扫描 115 云下载目录失败 {}: {}", cloudDir, ExceptionUtils.getMessage(e));
            return List.of();
        }
    }

    /**
     * 严格版云下载目录扫描：查询失败抛出，而不是静默返回空列表。
     * <p>
     * 归位对账必须用严格版——把"查不到"当成"没有"，会让一次网盘抖动直接变成
     * "确认本集不存在"，进而删记录重下（见 {@link RelocateResult#UNVERIFIABLE}）。
     * <p>
     * 例外：目录本就不存在（未配置 / 115 尚未生成）是"确实没有云下载目录"这一事实，
     * 不是查询失败，按空列表处理，避免把正常场景也拖进"存疑"。
     */
    private List<OpenListFileInfo> findCloudDownloadFilesStrict() {
        String cloudDir = resolveCloudDownloadDir();
        if (StrUtil.isBlank(cloudDir)) {
            return List.of();
        }
        try {
            // 归位对账用：本轮第一次读云下载目录时才强制刷新（刚提交的离线任务可能刚落盘），
            // 之后复用共享列举缓存。原先是每条 item 都失效重列——一个订阅 12 集就是 12 次请求，
            // 网盘一抖就变成 12 次失败（每次都等上游超时，还会把熔断计数顶到阈值）。
            if (OpenListApi.markCloudListingRefreshedThisRound(cloudDir)) {
                api.invalidateFindFilesCache(cloudDir);
            }
            // 严格版：宽容版会把"查询失败"吞成空列表，于是"云下载目录里没有本集"
            // 就成了一个基于失败的结论（本方法名里的 Strict 原先并没有真的严格）。
            return api.findFilesStrict(cloudDir);
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            if (OpenListApi.isDirNotFoundMessage(message)) {
                log.debug("云下载目录不存在 {}: {}", cloudDir, message);
                return List.of();
            }
            throw new IllegalStateException("云下载目录列举失败 " + cloudDir + ": " + message, e);
        }
    }

    /**
     * 期望集数归一化：合集用 episodeRange；单集条目 episodeRange 为空（集数在 episode 字段），
     * 必须回退到 List.of(episode)。否则 expectedEpisodeVideos 的 expected.isEmpty() 分支会放行
     * 同目录下任意其它集的视频冒充本集，导致「误判完成→清临时目录→本集永久漏下」
     * （实测：骸骨骑士 S02E06 被同目录 E01~E05/E07 冒充）。
     */
    private static List<Double> expectedEpisodesOf(Item item) {
        return TorrentPlanUtil.expectedEpisodesOf(item);
    }

    /**
     * 标题候选词：订阅标题/TMDB 名/日文原名/字幕组原始命名（item.title），清洗后大写，
     * 供云下载共享目录的标题校验。云下载是所有离线任务的公共落点，仅凭季数+集数无法
     * 区分 A 番 S01E06 与 B 番 S01E06；要求文件名含任一标题别名可封死跨番认领。
     * 文件名完全不带标题（纯 S01E06.mkv）会漏认领，走正常失败路径——宁可漏不可错拿。
     */
    private static List<String> titleTokensOf(Ani ani, Item item) {
        return OpenListPolicy.titleTokensOf(ani, item);
    }

    /**
     * 云下载共享目录守卫：文件名不含本订阅任一标题别名 → 视为其它任务的文件。
     * tokens 为空（订阅无可用标题）时不收紧，保持原行为。
     */
    static boolean lacksTitleToken(String fileName, List<String> titleTokens) {
        return OpenListPolicy.lacksTitleToken(fileName, titleTokens);
    }

    /**
     * 云下载守卫的扩展判定：原样下载（保留种子文件夹结构）时标题可能只出现在
     * 任务子目录名上（如 云下载/[XXXX] A/A XX.XX 13.mp4 的 [XXXX] A），
     * 文件名本身可能是纯 S01E03.mkv。守卫需同时看「文件名 + 任务目录名」，
     * 否则这类文件永远不被认领，兜底形同虚设。
     * cloudEntryPath 形如 /云下载/[XXXX] A（OpenListFileInfo.path，即文件所在目录）。
     */
    static boolean cloudEntryLacksTitleToken(String fileName, String cloudEntryPath,
                                             String cloudRoot, List<String> titleTokens) {
        return OpenListPolicy.cloudEntryLacksTitleToken(fileName, cloudEntryPath, cloudRoot, titleTokens);
    }

    /**
     * path 相对 cloudRoot 的目录链（不含 cloudRoot 前缀）；无法判定/不在根下时返回 null。
     */
    static String relativeUnderCloudRoot(String path, String cloudRoot) {
        return OpenListPolicy.relativeUnderCloudRoot(path, cloudRoot);
    }

    private List<OpenListFileInfo> findCloudDownloadEpisodeVideos(List<Double> expectedEpisodes) {
        return findCloudDownloadEpisodeVideos(expectedEpisodes, null, List.of());
    }

    private List<OpenListFileInfo> findCloudDownloadEpisodeVideos(List<Double> expectedEpisodes, Integer expectedSeason) {
        return findCloudDownloadEpisodeVideos(expectedEpisodes, expectedSeason, List.of());
    }

    private List<OpenListFileInfo> findCloudDownloadEpisodeVideos(List<Double> expectedEpisodes, Integer expectedSeason,
                                                                  List<String> titleTokens) {
        return findCloudDownloadEpisodeVideos(expectedEpisodes, expectedSeason, titleTokens, 0);
    }

    private List<OpenListFileInfo> findCloudDownloadEpisodeVideos(List<Double> expectedEpisodes, Integer expectedSeason,
                                                                  List<String> titleTokens, int episodeOffset) {
        String cloudDir = resolveCloudDownloadDir();
        return findCloudDownloadEpisodeVideos(findCloudDownloadFiles(), cloudDir,
                expectedEpisodes, expectedSeason, titleTokens, episodeOffset);
    }

    /**
     * 云下载认领唯一口径：集数匹配 + 目录链标题守卫（兼容原样下载结构）。
     * 已持有 cloudFiles 列表的调用方（如主扫描）走本重载，避免重复递归列目录。
     */
    private List<OpenListFileInfo> findCloudDownloadEpisodeVideos(List<OpenListFileInfo> cloudFiles, String cloudDir,
                                                                   List<Double> expectedEpisodes, Integer expectedSeason,
                                                                   List<String> titleTokens) {
        return findCloudDownloadEpisodeVideos(cloudFiles, cloudDir, expectedEpisodes, expectedSeason, titleTokens, 0);
    }

    private List<OpenListFileInfo> findCloudDownloadEpisodeVideos(List<OpenListFileInfo> cloudFiles, String cloudDir,
                                                                   List<Double> expectedEpisodes, Integer expectedSeason,
                                                                   List<String> titleTokens, int episodeOffset) {
        // 云下载目录里的文件是源命名，集数比较必须用来源偏移平移
        return expectedEpisodeVideos(cloudFiles, expectedEpisodes, expectedSeason, episodeOffset).stream()
                .filter(f -> !cloudEntryLacksTitleToken(f.getName(), f.getPath(), cloudDir, titleTokens))
                .toList();
    }

    /**
     * 遗留问题修复结果
     */
    public record RepairResult(int repaired, List<String> details, String message) {
    }

    /**
     * 遗留问题修复（任务管理器入口）：扫描订阅 savePath 下的嵌套遗留
     * （模板目录/文件名.mkv/文件，本集文件未归位到顶层），移动到顶层并清理空壳。
     * 仅做「移动 + 删空目录」，不改任务状态、不动进行中的下载。
     */
    public RepairResult repairLegacyNestedDirs() {
        List<String> details = new ArrayList<>();
        int repaired = 0;
        for (String savePath : collectSubscriptionSavePaths()) {
            repaired += repairNestedUnder(savePath, details);
        }
        return new RepairResult(repaired, details,
                repaired == 0 ? "未发现需修复的遗留嵌套" : "遗留修复完成: 归位 " + repaired + " 个文件，清理 " + details.size() + " 处");
    }

    private List<String> collectSubscriptionSavePaths() {
        List<String> paths = new ArrayList<>();
        List<Ani> aniList;
        try {
            aniList = ani.rss.util.other.AniUtil.getAniList();
        } catch (Exception e) {
            aniList = List.of();
        }
        for (Ani ani : aniList) {
            if (ani == null || Boolean.FALSE.equals(ani.getEnable())) {
                continue;
            }
            try {
                if (StrUtil.isNotBlank(ani.getDownloadPath()) && Boolean.TRUE.equals(ani.getCustomDownloadPath())) {
                    paths.add(ani.getDownloadPath());
                } else {
                    paths.add(downloadPathResolver.resolve(ani));
                }
            } catch (Exception ignored) {
            }
        }
        return paths.stream().filter(StrUtil::isNotBlank).distinct().toList();
    }

    /**
     * 修复单个目录下的嵌套遗留：视频文件不在 dir 顶层（套在嵌套子目录里，
     * 如 模板目录/文件名.mkv/文件）→ 移动到顶层（保留原文件名），并从深到浅
     * 清理移动后遗留的空壳目录。包级便于测试。
     *
     * @return 归位文件数
     */
    int repairNestedUnder(String dir, List<String> details) {
        if (StrUtil.isBlank(dir)) {
            return 0;
        }
        int repaired = 0;
        List<OpenListFileInfo> files;
        try {
            files = findFiles(dir);
        } catch (Exception e) {
            log.debug("遗留修复扫描失败 {}: {}", dir, ExceptionUtils.getMessage(e));
            return 0;
        }
        String top = trimTrailingSlash(dir);
        // 顶层同名守卫必须建立在"查得清"之上：列举失败时若被当作"顶层没有同名"，
        // 下面的 fsMove 会直接覆盖顶层已有成片（网盘上不可恢复）。查不清就整体放弃本次修复。
        Set<String> topNames;
        try {
            topNames = fsListForCleanup(dir).stream()
                    .map(OpenListFileInfo::getName)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
        } catch (Exception e) {
            log.warn("遗留修复：顶层列举失败，放弃本次修复 {}: {}", dir, ExceptionUtils.getMessage(e));
            return 0;
        }
        for (OpenListFileInfo file : files) {
            if (!FileUtils.isVideoFormat(file.getName())) {
                continue;
            }
            if (Objects.equals(trimTrailingSlash(file.getPath()), top)) {
                continue; // 已在顶层：非遗留
            }
            String srcDir = trimTrailingSlash(file.getPath());
            if (topNames.contains(file.getName())) {
                continue; // 顶层已有同名：跳过，避免覆盖
            }
            try {
                fsMove(srcDir, dir, List.of(file.getName()));
                details.add("归位: " + srcDir + "/" + file.getName() + " -> " + dir);
                repaired++;
                cleanupEmptyChain(srcDir, dir, details);
            } catch (Exception e) {
                log.warn("遗留修复移动失败 {}/{}: {}", srcDir, file.getName(), ExceptionUtils.getMessage(e));
            }
        }
        return repaired;
    }

    /**
     * 从 dir 开始向上（不超过 topDir）清理空壳目录：空则删除，遇到非空即停。
     */
    private void cleanupEmptyChain(String dir, String topDir, List<String> details) {
        String current = trimTrailingSlash(dir);
        String top = trimTrailingSlash(topDir);
        while (!current.isEmpty() && !current.equals(top) && !"/".equals(current)) {
            try {
                // 查不清一律停止上溯：宽容版会把"查询失败"读成"空目录"，把仍有内容的目录整树删掉
                List<OpenListFileInfo> children = fsListForCleanup(current);
                if (!children.isEmpty()) {
                    break;
                }
                int idx = current.lastIndexOf('/');
                if (idx <= 0) {
                    break;
                }
                String parent = current.substring(0, idx);
                String name = current.substring(idx + 1);
                fsRemove(parent, List.of(name));
                details.add("清理空壳目录: " + current);
                current = parent;
            } catch (Exception e) {
                log.debug("清理空壳目录失败 {}: {}", current, ExceptionUtils.getMessage(e));
                break;
            }
        }
    }

    /**
     * 清理云下载兜底移动后的源目录残留（115 任务目录）。
     * 原样下载（保留种子文件夹结构）的源目录内常有空子目录（Subs/）、垃圾（thumbs.db/.aria2），
     * 或多层嵌套（云下载/种子名/子目录/文件）；只删「完全为空」的直接源目录会留下永久残留。
     * 处理顺序：
     * 1) 自底向上清理源目录子树内的垃圾文件与空子目录（普通文件与非空目录一律保留）；
     * 2) 源目录清空后删除，并沿空目录链向上清理到云下载根目录为止
     *    （根目录自身与云下载之外的路径一律不动；未解析到根目录时仅删源目录自身，保持旧行为）。
     *
     * @param sourceDirs 本次兜底移动涉及的源目录集合（OpenListFileInfo.getPath）
     */
    private void cleanupCloudDownloadEmptyDirs(Set<String> sourceDirs) {
        String cloudRoot = null;
        try {
            cloudRoot = resolveCloudDownloadDir();
        } catch (Exception ignored) {
        }
        for (String srcDir : sourceDirs) {
            try {
                String dir = trimTrailingSlash(srcDir);
                if (StrUtil.isBlank(dir) || "/".equals(dir)) {
                    continue;
                }
                purgeJunkAndEmptyDirsBottomUp(dir);
                deleteEmptyChainUnderCloudRoot(dir, cloudRoot);
            } catch (Exception e) {
                log.debug("清理云下载空壳目录失败 {}: {}", srcDir, ExceptionUtils.getMessage(e));
            }
        }
    }

    /**
     * 自底向上清理 dir 子树内的垃圾文件与空子目录；视频/字幕等普通内容一律保留。
     * 返回子树是否已全部清空（供上层直接删除，避免重复列目录）。
     * <p>
     * 列举一律走 {@link #fsListForCleanup}：<b>查不清的子目录跳过不删</b>。原先用宽容版
     * {@link #fsList}，"网盘抖动"会被读成"这个子目录是空的"，紧接着 {@code fs/remove}
     * 就把仍含未归位视频的目录整树删掉（115 对非空目录是整树删除，不可恢复）。
     * 包级便于测试。
     */
    boolean purgeJunkAndEmptyDirsBottomUp(String dir) {
        String current = trimTrailingSlash(dir);
        if (StrUtil.isBlank(current) || "/".equals(current)) {
            return false;
        }
        List<OpenListFileInfo> children;
        try {
            children = fsListForCleanup(current);
        } catch (Exception e) {
            log.debug("清理云下载残留列目录失败 {}: {}", current, e.getMessage());
            return false;
        }
        // 先递归子目录（自底向上），让更深的层级先被清理
        for (OpenListFileInfo entry : children) {
            if (Boolean.TRUE.equals(entry.getIsDir())) {
                purgeJunkAndEmptyDirsBottomUp(current + "/" + entry.getName());
            }
        }
        try {
            // 删本层垃圾文件（复用递归时的列表，垃圾文件不受递归影响）
            List<String> junkNames = children.stream()
                    .filter(child -> !Boolean.TRUE.equals(child.getIsDir()) && TempDirResidualPolicy.isJunkTempFile(child))
                    .map(OpenListFileInfo::getName)
                    .toList();
            if (!junkNames.isEmpty()) {
                log.info("清理 115 云下载残留垃圾 {}/{}", current, junkNames);
                fsRemove(current, junkNames);
            }
            // 删已空的子目录：必须逐个「查得清且确实为空」才删，查不清的跳过
            List<String> emptyDirNames = new ArrayList<>();
            for (OpenListFileInfo child : children) {
                if (!Boolean.TRUE.equals(child.getIsDir())) {
                    continue;
                }
                String childPath = current + "/" + child.getName();
                List<OpenListFileInfo> grandChildren;
                try {
                    grandChildren = fsListForCleanup(childPath);
                } catch (Exception e) {
                    // 查不清 ≠ 空：只跳过这个子目录，保留其内容（其余子目录仍可清理）
                    log.debug("清理云下载残留：子目录列举失败，跳过删除 {}: {}", childPath, e.getMessage());
                    continue;
                }
                if (!grandChildren.isEmpty()) {
                    continue;
                }
                emptyDirNames.add(child.getName());
            }
            if (!emptyDirNames.isEmpty()) {
                log.info("清理 115 云下载空子目录 {}/{}", current, emptyDirNames);
                fsRemove(current, emptyDirNames);
            }
        } catch (Exception e) {
            log.debug("清理云下载残留失败 {}: {}", current, e.getMessage());
            return false;
        }
        // 仅剩本层自身（无文件残留）时视为已空
        try {
            return fsListForCleanup(current).isEmpty();
        } catch (Exception e) {
            log.debug("清理云下载残留复查失败 {}: {}", current, e.getMessage());
            return false;
        }
    }

    /**
     * 目录已空时删除并沿空目录链向上清理；
     * 只清理云下载根目录内部（前缀校验），根目录自身与外部路径不动；
     * 未解析到根目录（cloudRoot 为空）时以源目录自身为上溯边界，保持旧行为。
     * <p>
     * 列举走 {@link #fsListForCleanup}：<b>查不清一律停止上溯</b>。原先用宽容版 {@link #fsList}，
     * 查询失败被读成"这个目录是空的"，于是沿链把仍有内容的目录整树删掉。包级便于测试。
     */
    void deleteEmptyChainUnderCloudRoot(String dir, String cloudRoot) {
        String origin = trimTrailingSlash(dir);
        // 单一不变量：cursor 必须严格位于 effectiveRoot 之下（根自身与外部一律不动）
        String effectiveRoot = StrUtil.isBlank(cloudRoot)
                ? origin : trimTrailingSlash(cloudRoot);
        String cursor = origin;
        int maxDepth = 1;
        for (int i = 0; i < effectiveRoot.length() && i < origin.length(); i++) {
            if (effectiveRoot.charAt(i) != origin.charAt(i)) {
                break;
            }
            if (effectiveRoot.charAt(i) == '/') {
                maxDepth++;
            }
        }
        int guard = 0;
        while (StrUtil.isNotBlank(cursor) && !"/".equals(cursor) && guard++ < maxDepth) {
            if (!cursor.toLowerCase(Locale.ROOT)
                    .startsWith(effectiveRoot.toLowerCase(Locale.ROOT) + "/")) {
                return;
            }
            List<OpenListFileInfo> children;
            try {
                children = fsListForCleanup(cursor);
            } catch (Exception e) {
                log.debug("清理云下载空壳列目录失败 {}: {}", cursor, e.getMessage());
                return;
            }
            if (!children.isEmpty()) {
                // 目录仍有内容（可能含其它剧集/任务文件）：停止上溯
                return;
            }
            int idx = cursor.lastIndexOf('/');
            if (idx <= 0) {
                return;
            }
            String parent = cursor.substring(0, idx);
            String name = cursor.substring(idx + 1);
            log.info("清理 115 云下载空壳目录 {}/{}", parent, name);
            try {
                fsRemove(parent, List.of(name));
            } catch (Exception e) {
                log.debug("清理云下载空壳目录失败 {}: {}", cursor, e.getMessage());
                return;
            }
            cursor = parent;
        }
    }

    /**
     * 清理临时下载目录。
     * <p>
     * 前置条件由调用方保证：需要的视频/字幕已在最终目录顶层确认完成。
     * 此时临时目录内无论还有嵌套媒体、垃圾还是空壳，一律删除（115 对非空目录
     * 的 fs/remove 可整树删除）。force=false 仅用于谨慎场景，仍要求无受保护媒体。
     */
    TempDirDeleteResult cleanupTempDownloadDir(String savePath, String tempDirName, boolean force) {
        if (StrUtil.isBlank(savePath) || StrUtil.isBlank(tempDirName)) {
            return TempDirDeleteResult.MISMATCH_HUMAN;
        }
        String tempPath = savePath + "/" + tempDirName;
        if (sameNameIsFile(savePath, tempDirName)) {
            // 删除前安全门：同名项是文件说明现场不对（可能是用户自己的同名文件），
            // 整树删除会连它一起删掉 —— 这种只能转人工，不做任何自动动作。
            log.warn("临时目录位置被同名文件占用（拒绝整树删除，转人工） {}/{}", savePath, tempDirName);
            return TempDirDeleteResult.MISMATCH_HUMAN;
        }
        try {
            if (!force) {
                // 谨慎模式：必须先列举确认没有受保护媒体，否则宁可不清。
                // 这次列举必须是严格版：宽容版会把"查询失败"读成"空目录"，于是"确认没有受保护媒体"
                // 成立，紧接着就整树删除 —— 谨慎模式反而成了最危险的模式。
                List<OpenListFileInfo> remaining;
                try {
                    remaining = listFilesWithRetry(tempPath, 2);
                } catch (Exception e) {
                    log.warn("未强制清理：临时目录列举失败，跳过清理 {}: {}",
                            tempPath, ExceptionUtils.getMessage(e));
                    return TempDirDeleteResult.FAILED_RETRYABLE;
                }
                List<OpenListFileInfo> mediaLeft = remaining.stream()
                        .filter(TempDirResidualPolicy::isProtectedTempFile)
                        .toList();
                if (!mediaLeft.isEmpty()) {
                    log.warn("未强制清理且临时目录仍有媒体，跳过 {}: {}",
                            tempPath, mediaLeft.stream().map(OpenListFileInfo::getName).toList());
                    return TempDirDeleteResult.MISMATCH_HUMAN;
                }
                // 非强制：先清垃圾/空壳，再删顶层
                remaining.stream()
                        .filter(f -> !Boolean.TRUE.equals(f.getIsDir()))
                        .filter(TempDirResidualPolicy::isJunkTempFile)
                        .sorted(Comparator.comparingInt((OpenListFileInfo f) ->
                                StrUtil.count(StrUtil.blankToDefault(f.getPath(), ""), "/")).reversed())
                        .forEach(f -> {
                            try {
                                String dir = StrUtil.blankToDefault(f.getPath(), tempPath);
                                log.info("删除临时残留文件 {}/{}", dir, f.getName());
                                fsRemove(dir, List.of(f.getName()));
                            } catch (Exception e) {
                                log.warn("删除临时残留失败 {}/{}: {}", f.getPath(), f.getName(), e.getMessage());
                            }
                        });
                removeEmptyDirsBottomUp(tempPath);
            } else {
                // v3：强制模式（= 最终文件已被单层确认）不再列举。
                // 原先这次 fsList 只用来打一行 entries 日志，却让"已经确定的收尾"又依赖一次网盘读：
                // 读超时/冷却会把一次成功收尾拖成存疑，而删除本身是幂等的。
                // 直接 fsRemove；只有它失败时才走逐层兜底（那条路径才需要列举，且只在异常时触发）。
                log.info("最终文件已确认，强制删除临时目录 {}", tempPath);
            }

            try {
                // 115/OpenList：对非空目录直接 remove 顶层即可整树删除
                fsRemove(savePath, List.of(tempDirName));
                // 注意：这里<b>不</b>打"已删除"。990009 只代表"已受理"，是否真的删掉由
                // verifyTempDirRemoved 回读确认，否则日志会替网盘撒谎（R2）。
            } catch (Exception e) {
                if (isCleanupRetryable(e)) {
                    // 限流/冷却期：逐层兜底只会再发一批请求，把限流喂得更久 → 直接交给巡检
                    log.warn("删除临时目录被限流/冷却拒绝，保留清理债务等巡检补做 {}: {}",
                            tempPath, ExceptionUtils.getMessage(e));
                    return TempDirDeleteResult.FAILED_RETRYABLE;
                }
                // 若顶层 remove 失败（部分实现拒绝非空），自底向上再试一次
                log.warn("直接删除临时目录失败，尝试逐层清理 {}: {}", tempPath, e.getMessage());
                try {
                    forceRemoveTree(tempPath);
                    fsRemove(savePath, List.of(tempDirName));
                } catch (Exception e2) {
                    log.warn("删除临时目录失败，保留清理债务等巡检补做 {}: {}", tempPath, e2.getMessage());
                    return TempDirDeleteResult.FAILED_RETRYABLE;
                }
            }
        } catch (Exception e) {
            log.warn("清理临时目录失败，保留清理债务等巡检补做 {}: {}", tempPath, e.getMessage());
            return TempDirDeleteResult.FAILED_RETRYABLE;
        }
        return verifyTempDirRemoved(savePath, tempDirName);
    }

    /**
     * 清理动作是否属于"可重试"（限流/冷却/网络抖动）：这类失败连兜底请求都不该再发。
     */
    private boolean isCleanupRetryable(Exception e) {
        if (e == null) {
            return false;
        }
        String message = ExceptionUtils.getMessage(e);
        if (StrUtil.isBlank(message)) {
            return false;
        }
        return message.contains("冷却中") || OpenListApi.isTransientMessage(message);
    }

    /**
     * 删除前只做一件事：确认同名项不是文件。
     * <p>
     * 这里刻意<b>不</b>复用 {@link #probeTempDirState}：列举失败必须当作"没有冲突"继续删，
     * 否则一次读超时又会把"最终文件已单层确认"的收尾拖成存疑（v3 当初去掉这次列举就是这个原因）；
     * 但"确实是同名文件"要拦住，那是现场异常，删下去会误伤用户数据。
     */
    private boolean sameNameIsFile(String savePath, String tempDirName) {
        try {
            for (OpenListFileInfo info : fsListForCleanup(savePath)) {
                if (info != null && tempDirName.equals(info.getName())
                        && !Boolean.TRUE.equals(info.getIsDir())) {
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("删除前安全门列举失败（按无冲突处理） {}: {}", savePath, ExceptionUtils.getMessage(e));
        }
        return false;
    }

    /**
     * 回读确认临时目录是否真的没了。
     * <p>
     * 115 的 {@code fs/remove} 对非空目录是异步的（990009=已受理），所以立刻回读常见"还在"。
     * 这里短等一次再读：把绝大多数正常收尾判成确认，又不必在收尾线程里长睡——
     * 更长的重试属于巡检（{@code TempDirCleanupSweeper}）。
     */
    private TempDirDeleteResult verifyTempDirRemoved(String savePath, String tempDirName) {
        TempDirDeleteResult first = probeTempDirState(savePath, tempDirName);
        if (first != TempDirDeleteResult.FAILED_RETRYABLE) {
            return first;
        }
        ThreadUtil.sleep(ASYNC_REMOVE_VERIFY_DELAY_MS);
        return probeTempDirState(savePath, tempDirName);
    }

    /**
     * 单次回读：目录还在=未确认；同名项是文件=现场异常；目录不存在=确认没有。
     */
    private TempDirDeleteResult probeTempDirState(String savePath, String tempDirName) {
        List<OpenListFileInfo> top;
        try {
            // 清理路径必须用严格列举：查不清 ≠ 删掉了
            top = fsListForCleanup(savePath);
        } catch (Exception e) {
            log.debug("回读临时目录状态失败（按未确认处理） {}: {}", savePath, ExceptionUtils.getMessage(e));
            return TempDirDeleteResult.FAILED_RETRYABLE;
        }
        boolean sameNameFile = false;
        boolean sameNameDir = false;
        for (OpenListFileInfo info : top) {
            if (info == null || !tempDirName.equals(info.getName())) {
                continue;
            }
            if (Boolean.TRUE.equals(info.getIsDir())) {
                sameNameDir = true;
            } else {
                sameNameFile = true;
            }
        }
        if (sameNameFile) {
            log.warn("临时目录位置被同名文件占用（拒绝整树删除，转人工） {}/{}", savePath, tempDirName);
            return TempDirDeleteResult.MISMATCH_HUMAN;
        }
        if (sameNameDir) {
            log.info("临时目录仍存在（视为未确认，交由清理巡检重试） {}/{}", savePath, tempDirName);
            return TempDirDeleteResult.FAILED_RETRYABLE;
        }
        log.info("已确认删除临时目录 {}/{}", savePath, tempDirName);
        return TempDirDeleteResult.DELETED;
    }

    /**
     * 收尾时的"记账 + 删除 + 销账"：清理债务的唯一入口。
     * <p>
     * 顺序刻意是<b>先记账再删</b>：即使进程在删除过程中被强杀，盘上也留着一条
     * DELETE_PENDING，重启后巡检会接着删；反过来（先删再记账）一旦中途崩溃，
     * 残留就再无线索，只能靠人工全量扫盘。
     *
     * @return 本次是否已回读确认删除
     */
    private boolean settleTempDirCleanup(String savePath, String tempDirName, Collection<String> finalizedNames) {
        if (StrUtil.isBlank(savePath) || StrUtil.isBlank(tempDirName)) {
            return true;
        }
        String id = TempDirCleanupStore.idOf(savePath, tempDirName);
        TempDirCleanupStore.markDeletePending(savePath, tempDirName, finalizedNames);
        TempDirDeleteResult result = cleanupTempDownloadDir(savePath, tempDirName, true);
        if (result == null) {
            result = TempDirDeleteResult.FAILED_RETRYABLE;
        }
        if (result.confirmed()) {
            TempDirCleanupStore.confirm(id);
            return true;
        }
        if (result == TempDirDeleteResult.MISMATCH_HUMAN) {
            TempDirCleanupStore.needsHuman(id, "删除临时目录时现场与预期不符");
        } else {
            TempDirCleanupStore.defer(id, "删除未被确认（限流/冷却/异步未落地）");
            log.warn("临时目录删除未被确认，已登记清理债务等待巡检补做 {}/{}", savePath, tempDirName);
        }
        return false;
    }

    /**
     * 供调度器/按钮调用：补做尚未确认的临时目录删除。
     * <p>
     * 单独抽成 public 是因为"每轮 RSS 之后补一次"和"用户点清理"都需要它，
     * 而它必须是<b>非阻塞、可重复调用</b>的（内部单飞 + 冷却期直接返回）。
     */
    public void sweepTempDirCleanup() {
        try {
            TempDirCleanupSweeper.SweepResult result = tempDirCleanupSweeper.sweep();
            if (result.ran() && result.deleted() == 0 && (result.deferred() > 0 || result.needsHuman() > 0)) {
                log.info("临时目录清理巡检：{}", result.message());
            }
        } catch (Exception e) {
            log.debug("临时目录清理巡检异常: {}", e.getMessage());
        }
    }

    /**
     * 自底向上强制删除 path 下所有文件与子目录（不含 path 自身）。
     */
    private void forceRemoveTree(String path) {
        if (StrUtil.isBlank(path)) {
            return;
        }
        List<OpenListFileInfo> entries = fsList(path, true);
        // 先递归子目录
        for (OpenListFileInfo entry : entries) {
            if (Boolean.TRUE.equals(entry.getIsDir())) {
                String childPath = path + "/" + entry.getName();
                forceRemoveTree(childPath);
            }
        }
        // 再删当前层全部条目
        List<String> names = entries.stream()
                .map(OpenListFileInfo::getName)
                .filter(StrUtil::isNotBlank)
                .toList();
        if (!names.isEmpty()) {
            try {
                fsRemove(path, names);
            } catch (Exception e) {
                // 逐个再试
                for (String name : names) {
                    try {
                        fsRemove(path, List.of(name));
                    } catch (Exception e2) {
                        log.debug("强制删除失败 {}/{}: {}", path, name, e2.getMessage());
                    }
                }
            }
        }
    }



    /**
     * 递归列举 + 重试；<b>每次都用严格版</b>，失败向上抛。
     * <p>
     * 原先用宽容版 {@link #findFiles}，失败被读成"空目录"，调用方据此认为"没有受保护媒体"，
     * 随后整树删除临时目录 —— 那是"谨慎模式"里最危险的一步。空目录与查询失败必须由调用方
     * 区分对待，故这里只负责重试，不负责把失败吞成空。
     */
    private List<OpenListFileInfo> listFilesWithRetry(String path, int attempts) {
        RuntimeException last = null;
        int n = Math.max(1, attempts);
        for (int i = 0; i < n; i++) {
            api.invalidateFindFilesCache(path);
            try {
                List<OpenListFileInfo> files = api.findFilesStrict(path);
                if (!files.isEmpty() || i == n - 1) {
                    return files;
                }
            } catch (RuntimeException e) {
                last = e;
                if (i == n - 1) {
                    break;
                }
            }
            ThreadUtil.sleep(500L * (i + 1));
        }
        if (last != null) {
            throw last;
        }
        return List.of();
    }

    /**
     * 自底向上删除 path 下的空子目录，并清理其中的垃圾残留。
     * 不删除 path 自身（顶层临时目录由调用方 fsRemove）。
     */
    private void removeEmptyDirsBottomUp(String path) {
        if (StrUtil.isBlank(path)) {
            return;
        }
        List<OpenListFileInfo> entries;
        try {
            entries = fsListForCleanup(path);
        } catch (Exception e) {
            log.debug("删除空子目录：列举失败，跳过 {}: {}", path, ExceptionUtils.getMessage(e));
            return;
        }
        for (OpenListFileInfo entry : entries) {
            if (!Boolean.TRUE.equals(entry.getIsDir())) {
                continue;
            }
            String childPath = path + "/" + entry.getName();
            removeEmptyDirsBottomUp(childPath);
            // 列举一律走严格版：查不清就跳过这个子目录，绝不能把"查询失败"当成"它是空的"再删掉
            try {
                for (OpenListFileInfo child : fsListForCleanup(childPath)) {
                    if (Boolean.TRUE.equals(child.getIsDir())) {
                        continue;
                    }
                    if (!TempDirResidualPolicy.isJunkTempFile(child)) {
                        continue;
                    }
                    try {
                        fsRemove(childPath, List.of(child.getName()));
                    } catch (Exception e) {
                        log.debug("删除空子目录残留失败 {}/{}: {}", childPath, child.getName(), e.getMessage());
                    }
                }

                List<OpenListFileInfo> after = fsListForCleanup(childPath);
                boolean hasProtected = after.stream().anyMatch(f ->
                        Boolean.TRUE.equals(f.getIsDir()) || TempDirResidualPolicy.isProtectedTempFile(f));
                if (!hasProtected && after.stream().allMatch(f -> Boolean.TRUE.equals(f.getIsDir()) || TempDirResidualPolicy.isJunkTempFile(f))) {
                    for (OpenListFileInfo junk : after) {
                        if (Boolean.TRUE.equals(junk.getIsDir())) {
                            continue;
                        }
                        try {
                            fsRemove(childPath, List.of(junk.getName()));
                        } catch (Exception e) {
                            log.debug("删除垃圾失败 {}/{}: {}", childPath, junk.getName(), e.getMessage());
                        }
                    }
                    after = fsListForCleanup(childPath);
                }
                if (after.isEmpty()) {
                    fsRemove(path, List.of(entry.getName()));
                    log.info("删除空子目录 {}/{}", path, entry.getName());
                }
            } catch (Exception e) {
                log.debug("删除空子目录：列举失败，跳过 {}: {}", childPath, ExceptionUtils.getMessage(e));
            }
        }
    }

    /**
     * 批量重命名
     *
     * @param mapList 重命名列表
     * @param srcDir  目录
     */
    public void fsBatchRename(List<Map<String, String>> mapList, String srcDir) {
        api.fsBatchRename(mapList, srcDir);
    }

    /**
     * 添加离线下载
     *
     * @param magnet 磁力链接
     * @param path   离线位置
     * @return tid
     */
    public String fsAddOfflineDownload(String magnet, String path) {
        return api.fsAddOfflineDownload(magnet, path);
    }

    /**
     * 文件列表
     *
     * @param path 目录
     * @return 文件列表
     */
    public List<OpenListFileInfo> fsList(String path, Boolean refresh) {
        return api.fsList(path, refresh);
    }

    /**
     * <b>清理路径</b>专用的单层列举：与 {@link #fsList} 同样是「单层、一次」，但<b>查询失败时抛出</b>。
     * <p>
     * 为什么清理路径不能用宽容版：{@link OpenListApi#fsList} 内部 {@code catch (Exception) { return List.of(); }}，
     * 于是"网盘抖动"被读成"这个目录是空的"，而清理路径的下一步动作恰恰是
     * {@code fs/remove}——115 对非空目录是<b>整树删除</b>。一次抖动就能删掉仍含未归位视频的目录，
     * 且网盘文件不可恢复。这与判定路径的"查询失败绝不能降级成确认没有"是同一条不变量，
     * 只是方向从"误判没下完"变成了"误删已下完"。
     * <p>
     * 「目录不存在」按既定口径是业务事实（= 确认没有），返回空列表；其余失败一律抛出，
     * 由调用方<b>放弃本次清理</b>。清理是幂等的、可以下次再做，而删除不可逆。
     */
    List<OpenListFileInfo> fsListForCleanup(String path) {
        try {
            return api.fsListStrict(path, true);
        } catch (OpenListApi.OpenListDirNotFoundException e) {
            return List.of();
        }
    }

    /**
     * 查看任务
     *
     * @param tid 任务id
     * @return 任务信息
     */
    public Optional<OpenListTaskInfo> taskInfo(String tid) {
        return api.taskInfo(tid);
    }

    /**
     * 根据 infoHash 查找已存在的离线任务 ID（任意状态）
     */
    private String findExistingTaskId(String infoHash) {
        return findExistingTaskIdPreferActive(infoHash);
    }

    /**
     * 优先返回进行中任务；否则返回任意匹配 tid。
     * P0-3：用 Strict 列表——查询失败抛而非"无任务"，否则一次抖动就会认不出
     * Running 任务而重复提交撞 10008。调用方（提交路径）应将异常视为"未知"，本轮跳过。
     */
    private String findExistingTaskIdPreferActive(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return null;
        }
        String key = infoHash.toLowerCase(Locale.ROOT);
        List<OpenListTaskInfo> tasks = new ArrayList<>();
        tasks.addAll(api.taskUnDoneListStrict());
        tasks.addAll(api.taskDoneListStrict());

        String anyTid = null;
        for (OpenListTaskInfo task : tasks) {
            String name = task.getName();
            if (name == null || !name.toLowerCase(Locale.ROOT).contains(key)) {
                continue;
            }
            OpenListTaskInfo.State state = task.getState();
            if (state == OpenListTaskInfo.State.Pending
                    || state == OpenListTaskInfo.State.Running
                    || state == OpenListTaskInfo.State.Waiting_for_Retry
                    || state == OpenListTaskInfo.State.Preparing_to_Retry) {
                return task.getId();
            }
            if (anyTid == null) {
                anyTid = task.getId();
            }
        }
        return anyTid;
    }

    /**
     * 识别 115/OpenList「任务已存在」类错误（API code 或 task.error 内嵌 JSON/文案）
     */
    static boolean isDuplicateOfflineError(String error) {
        if (StrUtil.isBlank(error)) {
            return false;
        }
        String raw = error.trim();
        if (raw.contains("10008")) {
            return true;
        }
        if (raw.contains("任务已存在") || raw.contains("请勿输入重复")) {
            return true;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        return lower.contains("duplicate") && (lower.contains("task") || lower.contains("link") || lower.contains("url"));
    }

    static boolean isDuplicateMagnetCooling(String infoHash, long nowMs, ConcurrentHashMap<String, Long> table) {
        if (StrUtil.isBlank(infoHash) || table == null) {
            return false;
        }
        Long until = table.get(infoHash.toLowerCase(Locale.ROOT));
        return until != null && until > nowMs;
    }

    private boolean isDuplicateMagnetCooling(String infoHash) {
        long now = System.currentTimeMillis();
        runtimeState.duplicateMagnetUntil().entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= now);
        if (isDuplicateMagnetCooling(infoHash, now, runtimeState.duplicateMagnetUntil())) {
            return true;
        }
        runtimeState.duplicateMagnetLongUntil().entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= now);
        return isDuplicateMagnetCooling(infoHash, now, runtimeState.duplicateMagnetLongUntil());
    }

    private void markDuplicateMagnet(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return;
        }
        runtimeState.duplicateMagnetUntil().put(infoHash.toLowerCase(Locale.ROOT),
                System.currentTimeMillis() + DUPLICATE_MAGNET_COOLDOWN_MS);
    }

    /** 跨轮 10008 死锁计数用的归一化 key（大小写不敏感、空 hash 不计数） */
    static String hashKey(String infoHash) {
        return StrUtil.isBlank(infoHash) ? "" : infoHash.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 「提交即 Failed + 10008」跨轮计数 +1，返回累计击数。
     * <p>
     * 为什么需要它：单轮上下文里的 {@code instantDuplicateFails} 每轮只 +1，
     * {@code >= 2} 的死锁判定永远不成立，10008 就会被当成"还在等"无限拖下去。
     * 计数在成功（{@link #clearDuplicateMagnet}）时清零，所以它是"连续"而非"累计"。
     * <p>
     * package-private：判定语义要能被单测直接固化。
     */
    static int bumpDuplicateLockStrike(String infoHash) {
        String key = hashKey(infoHash);
        if (StrUtil.isBlank(key)) {
            return 0;
        }
        if (DUPLICATE_LOCK_STRIKES.size() > 2048) {
            // 兜底：长期运行不无限增长；清空只会让死锁重新计数（方向安全）
            DUPLICATE_LOCK_STRIKES.clear();
        }
        return DUPLICATE_LOCK_STRIKES.merge(key, 1, Integer::sum);
    }

    /**
     * 10008 重提达上限：标记 24h 长冷却（115 云端 hash 去重残留，AList 侧无任务可删）
     */
    private void markDuplicateMagnetLong(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return;
        }
        runtimeState.duplicateMagnetLongUntil().put(infoHash.toLowerCase(Locale.ROOT),
                System.currentTimeMillis() + DUPLICATE_MAGNET_LONG_COOLDOWN_MS);
    }

    private boolean isDuplicateMagnetLongCooling(String infoHash) {
        long now = System.currentTimeMillis();
        runtimeState.duplicateMagnetLongUntil().entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= now);
        return isDuplicateMagnetCooling(infoHash, now, runtimeState.duplicateMagnetLongUntil());
    }

    private void clearDuplicateMagnetLong(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return;
        }
        runtimeState.duplicateMagnetLongUntil().remove(infoHash.toLowerCase(Locale.ROOT));
    }

    private void clearDuplicateMagnet(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return;
        }
        String key = infoHash.toLowerCase(Locale.ROOT);
        runtimeState.duplicateMagnetUntil().remove(key);
        runtimeState.duplicateMagnetLongUntil().remove(key);
        // 成功/接管后清掉跨轮死锁计数：它表达的是"连续"失败次数，不是历史累计
        DUPLICATE_LOCK_STRIKES.remove(key);
    }

    /**
     * 根据 infoHash 处理残留离线任务。
     * - Pending/Running 等进行中：复用 tid，不删除不重提
     * - Failed/Error/Canceled/Succeeded：删除后允许重提
     *
     * @return 可复用的进行中 tid；无则 null
     */
    private String adoptOrCleanResidualTasks(String infoHash) {
        // P0-3：Strict 语义——列表查不到就抛，不拿空列表当"无残留"。
        // 空列表会让调用方误以为无 Running 任务而重复提交。
        List<OpenListTaskInfo> tasks = new ArrayList<>();
        tasks.addAll(api.taskDoneListStrict());
        tasks.addAll(api.taskUnDoneListStrict());

        String runningTid = null;
        for (OpenListTaskInfo task : tasks) {
            String name = task.getName();
            if (name == null || !name.toLowerCase().contains(infoHash.toLowerCase())) {
                continue;
            }
            String id = task.getId();
            ResidualAction action = decideResidualAction(task.getState(), runningTid != null);
            switch (action) {
                case ADOPT -> {
                    runningTid = id;
                    log.info("发现进行中离线任务，复用: {} {} state={}", id, name, task.getState());
                }
                case DELETE_DUPLICATE_RUNNING -> {
                    log.warn("同 hash 存在多个进行中任务，删除多余: {} {}", id, name);
                    try {
                        taskCancel(id);
                    } catch (Exception ignore) {
                    }
                    try {
                        taskDelete(id);
                    } catch (Exception e) {
                        log.debug("删除多余任务失败 {}: {}", id, e.getMessage());
                    }
                }
                case DELETE -> {
                    log.info("删除可清理残留任务: {} {} state={}", id, name, task.getState());
                    if (task.getState() == OpenListTaskInfo.State.Pending
                            || task.getState() == OpenListTaskInfo.State.Running
                            || task.getState() == OpenListTaskInfo.State.Waiting_for_Retry
                            || task.getState() == OpenListTaskInfo.State.Preparing_to_Retry
                            || task.getState() == OpenListTaskInfo.State.Canceling
                            || task.getState() == OpenListTaskInfo.State.Failing) {
                        try {
                            taskCancel(id);
                        } catch (Exception ignore) {
                        }
                    }
                    try {
                        taskDelete(id);
                    } catch (Exception e) {
                        log.debug("删除残留任务失败 {}: {}", id, e.getMessage());
                    }
                }
            }
        }
        return runningTid;
    }

    /**
     * 兼容旧调用名
     */
    public void deleteResidualTasks(String magnetOrHash) {
        String key = magnetOrHash;
        if (StrUtil.isNotBlank(magnetOrHash)) {
            String hash = ReUtil.get(StringEnum.MAGNET_REG, magnetOrHash, 1);
            if (StrUtil.isNotBlank(hash)) {
                key = hash.toLowerCase();
            } else {
                key = magnetOrHash.toLowerCase();
            }
        }
        adoptOrCleanResidualTasks(key);
    }

    /**
     * 残留任务处理策略（纯函数，便于单测）
     */
    static ResidualAction decideResidualAction(OpenListTaskInfo.State state, boolean hasAdoptedRunning) {
        if (state == null) {
            return ResidualAction.DELETE;
        }
        return switch (state) {
            case Pending, Running, Waiting_for_Retry, Preparing_to_Retry ->
                    hasAdoptedRunning ? ResidualAction.DELETE_DUPLICATE_RUNNING : ResidualAction.ADOPT;
            case Succeeded, Error, Failing, Failed, Canceling, Canceled -> ResidualAction.DELETE;
        };
    }

    enum ResidualAction {
        ADOPT,
        DELETE,
        DELETE_DUPLICATE_RUNNING
    }

    /**
     * 未完成的离线任务
     *
     * @return 任务列表
     */
    public List<OpenListTaskInfo> taskUnDoneList() {
        return api.taskUnDoneList();
    }

    /**
     * 已完成的离线任务
     *
     * @return 任务列表
     */
    public List<OpenListTaskInfo> taskDoneList() {
        return api.taskDoneList();
    }

    /**
     * 重试任务
     *
     * @param tid 任务id
     */
    public void taskRetry(String tid) {
        api.taskRetry(tid);
    }

    /**
     * 取消任务（运行中任务应先 cancel 再 delete）
     *
     * @param tid 任务id
     */
    public void taskCancel(String tid) {
        api.taskCancel(tid);
    }

    /**
     * 删除任务
     *
     * @param tid 任务id
     */
    public void taskDelete(String tid) {
        api.taskDelete(tid);
    }

    /**
     * 超时/强制失败时：按 hash 清理 OpenList 上所有匹配离线任务。
     * 运行中：cancel -> delete；终态：delete。
     * 与 config.delete 无关，避免坏任务卡住后续流程。
     */
    public void purgeHashTasks(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return;
        }
        String key = infoHash.toLowerCase(Locale.ROOT);
        // 清理后 re-list 确认；form 假成功时靠二次确认兜住
        for (int attempt = 1; attempt <= 3; attempt++) {
            List<OpenListTaskInfo> tasks = listTasksMatchingHash(key);
            if (tasks.isEmpty()) {
                if (attempt > 1) {
                    log.info("清理完成 hash={}（第 {} 次确认已清空）", key, attempt);
                }
                return;
            }
            Set<String> seen = new HashSet<>();
            for (OpenListTaskInfo task : tasks) {
                if (task == null || StrUtil.isBlank(task.getId()) || !seen.add(task.getId())) {
                    continue;
                }
                OpenListTaskInfo.State state = task.getState();
                log.info("清理离线任务 attempt={} tid={} state={} name={}",
                        attempt, task.getId(), state, task.getName());
                if (state == null
                        || state == OpenListTaskInfo.State.Pending
                        || state == OpenListTaskInfo.State.Running
                        || state == OpenListTaskInfo.State.Waiting_for_Retry
                        || state == OpenListTaskInfo.State.Preparing_to_Retry
                        || state == OpenListTaskInfo.State.Canceling
                        || state == OpenListTaskInfo.State.Failing) {
                    try {
                        taskCancel(task.getId());
                    } catch (Exception e) {
                        log.debug("cancel {} 失败: {}", task.getId(), e.getMessage());
                    }
                }
                try {
                    taskDelete(task.getId());
                } catch (Exception e) {
                    log.debug("delete {} 失败: {}", task.getId(), e.getMessage());
                }
            }
            // 给 OpenList/115 一点收敛时间再确认
            ThreadUtil.sleep(attempt == 1 ? 500L : 1000L);
        }
        List<OpenListTaskInfo> remain = listTasksMatchingHash(key);
        if (!remain.isEmpty()) {
            log.warn("清理后仍有残留 hash={} count={} tids={}",
                    key,
                    remain.size(),
                    remain.stream().map(OpenListTaskInfo::getId).filter(Objects::nonNull).toList());
        }
    }

    /**
     * 汇总 undone+done 中 name 含 infoHash 的任务。
     */
    private List<OpenListTaskInfo> listTasksMatchingHash(String infoHash) {
        if (StrUtil.isBlank(infoHash)) {
            return List.of();
        }
        String key = infoHash.toLowerCase(Locale.ROOT);
        List<OpenListTaskInfo> all = new ArrayList<>();
        try {
            all.addAll(taskUnDoneList());
        } catch (Exception e) {
            log.debug("读取 undone 失败: {}", e.getMessage());
        }
        try {
            all.addAll(taskDoneList());
        } catch (Exception e) {
            log.debug("读取 done 失败: {}", e.getMessage());
        }
        List<OpenListTaskInfo> matched = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (OpenListTaskInfo task : all) {
            if (task == null || StrUtil.isBlank(task.getId()) || !seen.add(task.getId())) {
                continue;
            }
            String name = task.getName();
            if (name != null && name.toLowerCase(Locale.ROOT).contains(key)) {
                matched.add(task);
            }
        }
        return matched;
    }

    /**
     * 分级轮询间隔：20s -> 1min -> 5min -> 10min
     */
    static long nextPollIntervalMs(int pollIndex) {
        if (pollIndex <= 0) {
            return POLL_INTERVAL_20S_MS;
        }
        if (pollIndex == 1) {
            return POLL_INTERVAL_1M_MS;
        }
        if (pollIndex == 2) {
            return POLL_INTERVAL_5M_MS;
        }
        return POLL_INTERVAL_10M_MS;
    }

    /**
     * 睡眠到下次轮询，但不超过 deadline。
     * (E6) 取消判定只看本任务自身 hash, 不受其它并行任务取消标记影响。
     */
    private void sleepUntilNextPoll(String infoHash, long deadlineMs, int pollIndex) {
        long remain = deadlineMs - System.currentTimeMillis();
        if (remain <= 0) {
            return;
        }
        long sleepMs = Math.min(nextPollIntervalMs(pollIndex), remain);
        // 分段睡眠，便于任务管理器取消尽快生效
        long end = System.currentTimeMillis() + sleepMs;
        while (System.currentTimeMillis() < end) {
            if (shouldAbortWait(infoHash)) {
                return;
            }
            long slice = Math.min(1000L, end - System.currentTimeMillis());
            if (slice <= 0) {
                break;
            }
            ThreadUtil.sleep(slice);
        }
    }

    /**
     * 任务管理器：当前正在等待的 OpenList infoHash
     */

















    private static String normalizeOpenListPath(String savePath) {
        return OpenListPolicy.normalizePath(savePath);
    }










    public String getCurrentInfoHash() {
        // 兼容单值 getter：多 hash 并行时返回任一在等 hash（任务管理器展示用）
        return runtimeState.currentInfoHashes().stream().findFirst().orElse(null);
    }

    public OfflineWaitSnapshot getOfflineWaitSnapshot() {
        return offlineWaitSnapshot.get();
    }

    private static void updateOfflineWait(String hash, String title, String tempDirName,
                                          Integer progress, String state, long deadlineMs) {
        offlineWaitSnapshot.set(new OfflineWaitSnapshot()
                .setHash(hash)
                .setTitle(title)
                .setTempDirName(StrUtil.blankToDefault(tempDirName, title))
                .setProgress(progress)
                .setState(state)
                .setDeadlineMs(deadlineMs)
                .setUpdatedAt(System.currentTimeMillis()));
        // 多槽保护：并行离线时每个任务占用的临时目录都要登记，清理判定据此放行
        Set<String> dirs = ACTIVE_TEMP_DIRS_BY_HASH.computeIfAbsent(hash, k -> ConcurrentHashMap.newKeySet());
        if (StrUtil.isNotBlank(title)) {
            dirs.add(title);
        }
        String dir = StrUtil.blankToDefault(tempDirName, title);
        if (StrUtil.isNotBlank(dir)) {
            dirs.add(dir);
        }
    }

    private static void clearOfflineWait(String hash) {
        OfflineWaitSnapshot snap = offlineWaitSnapshot.get();
        if (snap != null && (hash == null || hash.equalsIgnoreCase(snap.getHash()))) {
            offlineWaitSnapshot.compareAndSet(snap, null);
        }
        if (StrUtil.isNotBlank(hash)) {
            ACTIVE_TEMP_DIRS_BY_HASH.remove(hash);
        }
    }

    @lombok.Data
    @lombok.experimental.Accessors(chain = true)
    public static class OfflineWaitSnapshot implements java.io.Serializable {
        private String hash;
        private String title;
        /** 实际临时目录名（合集可能与 reName/title 不同） */
        private String tempDirName;
        private Integer progress;
        private String state;
        private Long deadlineMs;
        private Long updatedAt;
    }



    /**
     * 用户取消 RSS 任务时：打断等待并清理当前 hash 的 OpenList 离线任务。
     * 边界：
     * - Pending/Running 等：先 cancel 再 delete 记录
     * - Failed/Error/Canceled/Succeeded：无法“取消下载”，仅 delete 记录（文件已成功落盘不会回滚）
     * - 未登录：只释放本地占用，不打远程 API
     */
    public void cancelCurrentOffline() {
        // (E6) per-hash 取消: 对当前全部在等 hash 逐一置位, 不再有全局开关
        Set<String> hashes = Set.copyOf(runtimeState.currentInfoHashes());
        CANCEL_REQUESTED_HASHES.addAll(hashes);
        if (hashes.isEmpty()) {
            return;
        }
        // 未 login 时 config 为空：只打断本地等待，不打远程 API
        if (config == null) {
            log.warn("任务管理器取消，OpenList 未登录，仅释放本地占用 hashes={}", hashes);
            for (String hash : hashes) {
                clearDuplicateMagnet(hash);
                runtimeState.inFlightTasks().remove(hash);
                runtimeState.currentInfoHashes().remove(hash);
            }
            return;
        }
        log.warn("任务管理器取消，清理 OpenList 离线任务 hashes={}（进行中 cancel+delete；终态仅 delete 记录）", hashes);
        for (String hash : hashes) {
            try {
                // purgeHashTasks：进行中先 cancel 再 delete；Succeeded/Failed 等终态只 delete 记录
                purgeHashTasks(hash);
            } catch (Exception e) {
                log.warn("取消清理 OpenList 失败 {}: {}", hash, e.getMessage());
            }
            clearDuplicateMagnet(hash);
            runtimeState.inFlightTasks().remove(hash);
            runtimeState.currentInfoHashes().remove(hash);
        }
    }

    @Override
    public String currentInfoHash() {
        return getCurrentInfoHash();
    }

    @Override
    public Object offlineWaitSnapshot() {
        return getOfflineWaitSnapshot();
    }

    @Override
    public Object residualSnapshot() {
        return getResidualSnapshot();
    }

    @Override
    public Object tempDirResidualSnapshot() {
        return getTempDirResidualSnapshot();
    }

    /**
     * 轮询/等待是否应中止（超时仍由 deadline 负责）
     * (E6) 只查本任务自身 hash 的取消标记, 互不干扰并行任务的取消语义
     */
    private boolean shouldAbortWait(String infoHash) {
        return CANCEL_REQUESTED_HASHES.contains(infoHash) || cancellationSignal.isCancellationRequested();
    }

    private TimeoutFileInspection inspectTimeoutFiles(String tempPath, String savePath, String reName,
                                                       List<Double> expectedEpisodes, List<String> titleTokens,
                                                       int sourceOffset) {
        Integer expectedSeason = expectedSeasonOf(reName);
        EpisodeSnapshot first = freshEpisodeVideoSnapshot(tempPath, savePath, reName,
                expectedEpisodes, expectedSeason, titleTokens, sourceOffset);
        if (!snapshotCoversExpectedEpisodes(first.snapshot(), expectedEpisodes, first.usedOffset())
                || first.snapshot().totalBytes() <= 0) {
            return new TimeoutFileInspection(false, first.snapshot().videoCount(), first.snapshot().totalBytes(), false);
        }
        ThreadUtil.sleep(TIMEOUT_FILE_STABILITY_WAIT_MS);
        EpisodeSnapshot second = freshEpisodeVideoSnapshot(tempPath, savePath, reName,
                expectedEpisodes, expectedSeason, titleTokens, sourceOffset);
        boolean stable = first.snapshot().files().equals(second.snapshot().files())
                && second.snapshot().totalBytes() > 0;
        boolean ready = stable && snapshotCoversExpectedEpisodes(second.snapshot(), expectedEpisodes, second.usedOffset());
        return new TimeoutFileInspection(ready, second.snapshot().videoCount(), second.snapshot().totalBytes(), stable);
    }

    /** 快照 + 采集该批文件时实际用的集数口径平移量（覆盖判定要按同一口径反平移 expected） */
    record EpisodeSnapshot(TimeoutFileSnapshot snapshot, int usedOffset) {
    }

    private EpisodeSnapshot freshEpisodeVideoSnapshot(String tempPath, String savePath, String reName,
                                                      List<Double> expectedEpisodes, Integer expectedSeason,
                                                      List<String> titleTokens, int sourceOffset) {
        api.invalidateFindFilesCache(tempPath);
        // 临时目录本身（dir 以 reName 结尾）内的文件是源命名；按模板名（reName）过滤命中的是目标口径
        int tempOffset = isTempDirLike(tempPath, reName) ? sourceOffset : 0;
        List<OpenListFileInfo> videos = expectedEpisodeVideos(
                findEpisodeFiles(tempPath, reName), expectedEpisodes, expectedSeason, tempOffset);
        int usedOffset = tempOffset;
        if (videos.isEmpty() && !Objects.equals(tempPath, savePath)) {
            api.invalidateFindFilesCache(savePath);
            // 最终目录通常是模板命名；reName 可能是合集临时目录名，回退扫最终目录视频
            videos = expectedEpisodeVideos(findEpisodeFiles(savePath, reName), expectedEpisodes, expectedSeason, 0);
            usedOffset = 0;
            if (videos.isEmpty()) {
                videos = expectedEpisodeVideos(findFiles(savePath), expectedEpisodes, expectedSeason, sourceOffset);
                usedOffset = sourceOffset;
            }
            if (videos.isEmpty()) {
                // 115 离线完成后的文件可能落在根目录「云下载」而非目标路径：兜底扫描
                videos = findCloudDownloadEpisodeVideos(expectedEpisodes, expectedSeason, titleTokens, sourceOffset);
                usedOffset = sourceOffset;
            }
        }
        LinkedHashMap<String, Long> files = new LinkedHashMap<>();
        for (OpenListFileInfo video : videos) {
            String key = StrUtil.blankToDefault(video.getPath(), "") + "/" + video.getName();
            files.put(key, ObjectUtil.defaultIfNull(video.getSize(), 0L));
        }
        return new EpisodeSnapshot(snapshotTimeoutFiles(files), usedOffset);
    }

    private List<OpenListFileInfo> expectedEpisodeVideos(List<OpenListFileInfo> files, List<Double> expectedEpisodes) {
        return expectedEpisodeVideos(files, expectedEpisodes, null);
    }

    /**
     * 从 reName/标题提取期望季数（SxxExx 的 xx）；无季信息返回 null。
     */
    static Integer expectedSeasonOf(String reName) {
        return OpenListPolicy.expectedSeasonOf(reName);
    }

    /**
     * 文件名自带 SxxExx 且季数与期望不符 → 视为其它媒体的文件。
     * 防止共享目录（savePath 递归子目录 / 115 云下载根目录）里别的订阅同集数文件被本订阅认领。
     * 文件名不含季信息时不排除（保持原行为，避免误杀原始命名/剧场版）。
     */
    static boolean mismatchedSeason(String fileName, Integer expectedSeason) {
        return OpenListPolicy.mismatchedSeason(fileName, expectedSeason);
    }

    private List<OpenListFileInfo> expectedEpisodeVideos(List<OpenListFileInfo> files, List<Double> expectedEpisodes,
                                                         Integer expectedSeason) {
        return expectedEpisodeVideos(files, expectedEpisodes, expectedSeason, 0);
    }

    /**
     * @param episodeOffset 文件名集数 → 最终集数的平移量（来源 RSS 的集数偏移）。
     *                      传入<b>源命名</b>文件列表（临时目录 / 云下载 / savePath 递归兜底）时必须传
     *                      来源偏移——否则偏移订阅的源编号（96）永远对不上期望集数（24），
     *                      本集文件被当成不存在；传入<b>模板名</b>文件列表（已按 reName 过滤）时传 0。
     */
    private List<OpenListFileInfo> expectedEpisodeVideos(List<OpenListFileInfo> files, List<Double> expectedEpisodes,
                                                         Integer expectedSeason, int episodeOffset) {
        Set<Double> expected = normalizedEpisodes(expectedEpisodes);
        return files.stream()
                // 目录可能以 .mkv/.mp4 命名（如 115 云下载按文件名建目录）：必须排除，避免把目录当视频
                // 重命名/移动后产生「文件夹.扩展名/同名文件」嵌套
                .filter(f -> !Boolean.TRUE.equals(f.getIsDir()))
                .filter(f -> FileUtils.isVideoFormat(f.getName()))
                // 季数守卫：SxxExx 季数对不上的文件属于其它媒体，即使集数撞上也不能认领
                .filter(f -> !mismatchedSeason(f.getName(), expectedSeason))
                .filter(f -> expected.isEmpty()
                        || expected.contains(parseEpisodeNumber(
                        shiftEpisode(extractEpisodeFromFileName(f.getName()), episodeOffset))))
                .toList();
    }

    /**
     * 兜底扫描命中文件的诊断描述：路径/名称/大小/isDir，用于排查「幻影文件」（列表接口
     * 返回了条目但实际不存在/实为空目录壳）。
     */
    private static String describeVideos(List<OpenListFileInfo> videos) {
        return videos.stream()
                .map(f -> StrUtil.blankToDefault(f.getPath(), "?") + "/" + f.getName()
                        + " size=" + ObjectUtil.defaultIfNull(f.getSize(), -1L)
                        + " isDir=" + f.getIsDir())
                .collect(Collectors.joining("; "));
    }

    boolean snapshotCoversExpectedEpisodes(TimeoutFileSnapshot snapshot, List<Double> expectedEpisodes) {
        return snapshotCoversExpectedEpisodes(snapshot, expectedEpisodes, 0);
    }

    /**
     * @param episodeOffset 快照里文件的集数口径平移量（与采集该批文件时用的偏移一致，见
     *                      {@link #expectedEpisodeVideos}）。expected 反向平移成源编号口径后再比。
     */
    boolean snapshotCoversExpectedEpisodes(TimeoutFileSnapshot snapshot, List<Double> expectedEpisodes,
                                           int episodeOffset) {
        if (snapshot == null || snapshot.videoCount() == 0) {
            return false;
        }
        Set<Double> expected = normalizedEpisodes(expectedEpisodes);
        if (expected.isEmpty()) {
            return true;
        }
        Set<Double> expectedSource = episodeOffset == 0
                ? expected
                : expected.stream().map(e -> e - episodeOffset).collect(Collectors.toSet());
        Set<Double> actual = snapshot.files().keySet().stream()
                .map(this::extractEpisodeFromFileName)
                .map(OpenList::parseEpisodeNumber)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return actual.containsAll(expectedSource);
    }

    private static Set<Double> normalizedEpisodes(List<Double> episodes) {
        return episodes == null
                ? Set.of()
                : episodes.stream().filter(Objects::nonNull).collect(Collectors.toSet());
    }

    static TimeoutFileSnapshot snapshotTimeoutFiles(Map<String, Long> files) {
        LinkedHashMap<String, Long> normalized = new LinkedHashMap<>();
        if (files != null) {
            files.forEach((name, size) -> normalized.put(name, ObjectUtil.defaultIfNull(size, 0L)));
        }
        long totalBytes = normalized.values().stream().mapToLong(Long::longValue).sum();
        return new TimeoutFileSnapshot(Map.copyOf(normalized), normalized.size(), totalBytes);
    }

    record TimeoutFileSnapshot(Map<String, Long> files, int videoCount, long totalBytes) {
    }

    record TimeoutFileInspection(boolean ready, int videoCount, long totalBytes, boolean stable) {
    }

    /**
     * 快速判断目录下是否已有视频（走 findFiles 缓存）
     */
    private boolean hasVideoFile(String path) {
        return findFiles(path).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsDir()))
                .anyMatch(f -> FileUtils.isVideoFormat(f.getName()));
    }

    /**
     * 是否存在“本集”视频。禁止用整季 savePath 任意视频冒充当前集完成。
     */
    private boolean hasEpisodeVideos(String dir, String reName, List<Double> expectedEpisodes) {
        return hasEpisodeVideos(dir, reName, expectedEpisodes, 0);
    }

    /**
     * @param sourceOffset 本任务「来源 RSS 的集数偏移」。dir 以 reName 结尾（= 临时目录本身，
     *                     文件是源命名）或走嵌套目录兜底时，文件名集数用它平移；
     *                     按模板名（reName）过滤命中的文件已是目标口径，用 0。
     */
    private boolean hasEpisodeVideos(String dir, String reName, List<Double> expectedEpisodes, int sourceOffset) {
        Integer expectedSeason = expectedSeasonOf(reName);
        boolean tempDirLike = isTempDirLike(dir, reName);
        int usedOffset = tempDirLike ? sourceOffset : 0;
        List<OpenListFileInfo> videos = expectedEpisodeVideos(
                findEpisodeFiles(dir, reName), expectedEpisodes, expectedSeason, usedOffset);
        if (videos.isEmpty() && StrUtil.isNotBlank(dir) && StrUtil.isNotBlank(reName)) {
            // 本地已存在检查：dir 下可能有同模板名的遗留目录（115 任务目录嵌套/历史残留，
            // 如「Season 1/爱书的下克上…S04E15/原始文件名.mkv/文件」），
            // 进入该目录按集数匹配内部文件，识别为已下载后由后处理重命名/移动归位
            try {
                videos = fsList(dir, true).stream()
                        .filter(f -> Boolean.TRUE.equals(f.getIsDir()))
                        .filter(f -> f.getName().equalsIgnoreCase(reName)
                                || isEpisodeFileName(f.getName(), reName))
                        .map(d -> expectedEpisodeVideos(
                                findEpisodeFiles(dir + "/" + d.getName(), reName),
                                expectedEpisodes, expectedSeason, sourceOffset))
                        .flatMap(List::stream)
                        .toList();
                if (!videos.isEmpty()) {
                    usedOffset = sourceOffset;
                }
            } catch (Exception e) {
                log.debug("本地已存在目录检查失败 {}: {}", dir, ExceptionUtils.getMessage(e));
            }
        }
        if (normalizedEpisodes(expectedEpisodes).isEmpty()) {
            return !videos.isEmpty();
        }
        return validateCollectionEpisodes(expectedEpisodes, videos, usedOffset).missing().isEmpty();
    }

    /**
     * 在 dir 下找本集相关文件：
     * 1) 直接子路径名包含 reName 的目录递归（临时目录 path 通常以 reName 结尾）
     * 2) 文件名包含 SEASON 片段（S01E03）或完整 reName
     */
    static boolean isEpisodeFileName(String fileName, String reName) {
        return OpenListPolicy.isEpisodeFileName(fileName, reName);
    }

    private List<OpenListFileInfo> findEpisodeFiles(String dir, String reName) {
        if (StrUtil.isBlank(dir) || StrUtil.isBlank(reName)) {
            return List.of();
        }
        // 临时目录本身就是 .../reName
        if (isTempDirLike(dir, reName)) {
            return findFiles(dir);
        }
        return findFiles(dir).stream()
                .filter(f -> isEpisodeFileName(f.getName(), reName))
                .toList();
    }

    /**
     * dir 是否就是「以 reName 命名的目录本身」（离线任务的临时目录、或临时目录路径）。
     * 此时 {@link #findEpisodeFiles} 返回目录内<b>全部源命名</b>文件。
     */
    private static boolean isTempDirLike(String dir, String reName) {
        if (StrUtil.isBlank(dir) || StrUtil.isBlank(reName)) {
            return false;
        }
        String normalizedDir = dir.replace('\\', '/');
        String normalizedRe = reName.replace('\\', '/');
        return normalizedDir.toLowerCase(Locale.ROOT).endsWith("/" + normalizedRe.toLowerCase(Locale.ROOT))
                || normalizedDir.equalsIgnoreCase(normalizedRe);
    }

    /**
     * 获取目录下及子目录的文件
     * <p>
     * 不再 synchronized（P1-5）：这是单例 OpenList 的实例锁，递归列举会跨多次 HTTP
     * 持有它，一次慢目录就会阻塞其它订阅与前端轮询。限流顺序由 OpenListApi 内部保证。
     *
     * @param path 目录
     * @return 文件列表
     */
    public List<OpenListFileInfo> findFiles(String path) {
        return api.findFiles(path);
    }

    private <T> T retryIdempotent(String action, Supplier<T> supplier) {
        return api.retryIdempotent(action, supplier);
    }

    static <T> T retryIdempotent(String action, Supplier<T> supplier, long[] retryDelaysMs) {
        return OpenListApi.retryIdempotent(action, supplier, retryDelaysMs);
    }

    static boolean isTransientOpenListFailure(Throwable throwable) {
        return OpenListApi.isTransientOpenListFailure(throwable);
    }

    /**
     * HTTP 层 ok 且 JSON code==200 才算 OpenList 业务成功（委托 OpenListApi，供测试/兼容）
     */
    static boolean isOpenListBusinessOk(boolean httpOk, String body) {
        return OpenListApi.isOpenListBusinessOk(httpOk, body);
    }

    /**
     * get api
     * <p>
     * 不再 synchronized（P1-5）：本方法会进入 {@code api.getApi()} → {@code throttleApi()}，
     * 那里可能为限流睡满 5 秒。锁住单例实例监视器会让这 5 秒变成整个 OpenList 的停顿，
     * 而限流所需的互斥由 {@code throttleApi()} 自己的静态锁负责，与实例锁无关。
     *
     * @param action
     * @return
     */
    public HttpRequest getApi(String action) {
        return api.getApi(action);
    }

    /**
     * post api
     * <p>
     * 不再 synchronized（P1-5），理由同 {@link #getApi(String)}。
     *
     * @param action
     * @return
     */
    public HttpRequest postApi(String action) {
        return api.postApi(action);
    }

}
