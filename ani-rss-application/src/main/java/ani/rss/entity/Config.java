package ani.rss.entity;

import ani.rss.entity.plugin.CustomPluginSource;
import ani.rss.enums.BgmTokenTypeEnum;
import ani.rss.enums.OffsetTypeEnum;
import ani.rss.enums.SortTypeEnum;
import com.google.gson.annotations.SerializedName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.net.Proxy;
import java.util.List;
import java.util.Map;

/**
 * 设置
 */
@Data
@Accessors(chain = true)
@Schema(description = "设置")
public class Config implements Serializable {
    /**
     * Mikan Host
     */
    @Schema(description = "Mikan Host")
    private String mikanHost;

    /**
     * tmdbApi
     */
    @Schema(description = "TMDB API")
    private String tmdbApi;

    /**
     * tmdbApiKey
     */
    @Schema(description = "TMDB API Key")
    private String tmdbApiKey;

    @Schema(description = "TMDB IMAGE")
    private String tmdbImage;

    /**
     * 仅获取动漫
     */
    @Schema(description = "仅获取动漫")
    private Boolean tmdbAnime;

    /**
     * 下载工具
     */
    @Schema(description = "下载工具类型")
    private String downloadToolType;

    /**
     * 下载重试次数
     */
    @Schema(description = "下载重试次数")
    private Integer downloadRetry;

    /**
     * RSS 获取重试次数
     */
    @Schema(description = "RSS 获取重试次数")
    private Integer rssRetry;

    /**
     * 下载工具 地址
     */
    @Schema(description = "下载工具地址")
    private String downloadToolHost;

    /**
     * 下载工具 用户名
     */
    @Schema(description = "下载工具用户名")
    private String downloadToolUsername;

    /**
     * 下载工具 密码
     */
    @Schema(description = "下载工具密码")
    private String downloadToolPassword;

    /**
     * 下载器插件自定义参数（动态表单字段值）
     */
    @Schema(description = "下载插件自定义参数")
    private Map<String, Object> downloadPluginParams;

    /**
     * qb下载时，使用qb自身的保存路径配置(未下载完成的使用临时目录，复制种子文件)
     */
    @Schema(description = "使用 qb 自身保存路径")
    private Boolean qbUseDownloadPath;

    /**
     * qb下载时的内容布局
     * <ul>
     *   <li>Original：原始布局</li>
     *   <li>Subfolder：创建子文件夹</li>
     *   <li>NoSubfolder：不创建子文件夹</li>
     * </ul>
     */
    @Schema(description = "qb 内容布局")
    private String qbContentLayout;

    /**
     * 分享率
     */
    @Schema(description = "分享率")
    private Integer ratioLimit;

    /**
     * 总做种时长
     */
    @Schema(description = "总做种时长")
    private Integer seedingTimeLimit;

    /**
     * 非活跃时长
     */
    @Schema(description = "非活跃时长")
    private Integer inactiveSeedingTimeLimit;

    /**
     * 下载路径
     */
    @Schema(description = "下载路径模版")
    private String downloadPathTemplate;

    /**
     * 剧场版下载路径
     */
    @Schema(description = "剧场版下载路径模版")
    private String ovaDownloadPathTemplate;

    /**
     * 自定义标签
     */
    @Schema(description = "自定义标签")
    private List<String> customTags;

    /*
     * 优先保留开关
     */
    @Schema(description = "优先保留开关")
    private Boolean priorityKeywordsEnable;

    /**
     * 优先保留关键词列表
     */
    @Schema(description = "优先保留关键词列表")
    private List<String> priorityKeywords;

    /**
     * 延迟下载
     */
    @Schema(description = "延迟下载(分钟)")
    private Integer delayedDownload;

    /**
     * 新种子下载等待(小时)：发布时间距今不足该值的种子暂缓下载。
     * 离线下载场景下刚发布的新种子云端无人做种，立即提交只会超时失败并反复重提。
     */
    @Schema(description = "新种子下载等待(小时)")
    private Integer newTorrentWaitHours;

    /**
     * RSS 间隔(分钟)
     */
    @Schema(description = "RSS 间隔(分钟)")
    private Integer rssSleepMinutes;

    /**
     * 重命名间隔(秒)
     */
    @Schema(description = "重命名间隔(秒)")
    private Integer renameSleepSeconds;

    /**
     * 自动重命名
     */
    @Schema(description = "自动重命名")
    private Boolean rename;

    /**
     * rss开关
     */
    @Schema(description = "RSS 开关")
    private Boolean rss;

    /**
     * rss 超时时间 秒
     */
    @Schema(description = "RSS 超时时间(秒)")
    private Integer rssTimeout;

    /**
     * 文件已下载自动跳过
     */
    @Schema(description = "文件已下载自动跳过")
    private Boolean fileExist;

    /**
     * 等待做种完毕
     */
    @Schema(description = "等待做种完毕")
    private Boolean awaitStalledUP;

    /**
     * 自动删除已完成任务
     */
    @Schema(description = "自动删除已完成任务")
    private Boolean delete;

    /**
     * 仅在主RSS更新后删除备用RSS
     */
    @Schema(description = "主RSS更新后删除备用RSS")
    private Boolean deleteStandbyRSSOnly;

    /**
     * 自动推断剧集偏移
     */
    @Schema(description = "自动推断剧集偏移")
    private Boolean offset;

    /**
     * 自动偏移方式
     * <p>
     * 跟随上游：AUTO_OFFSET 从第 1 集开始编号（原有行为），
     * BGM_OFFSET 以 Bangumi 正篇起始集数为准。
     */
    @Schema(description = "自动偏移方式")
    private OffsetTypeEnum offsetType;

    /**
     * 获取标题时带上年份
     */
    @Schema(description = "获取标题时带上年份")
    private Boolean titleYear;

    /**
     * 自动禁用已完结番剧的订阅
     */
    @Schema(description = "自动禁用已完结番剧订阅")
    private Boolean autoDisabled;

    /**
     * 自动跳过 x.5 集数
     */
    @Schema(description = "自动跳过 x.5 集数")
    private Boolean skip5;

    /**
     * 备用RSS
     */
    @Schema(description = "备用RSS")
    private Boolean standbyRss;

    /**
     * 多字幕组共存模式
     */
    @Schema(description = "多字幕组共存模式")
    private Boolean coexist;

    /**
     * 最大日志条数
     */
    @Schema(description = "最大日志条数")
    private Integer logsMax;

    /**
     * DEBUG
     */
    @Schema(description = "DEBUG")
    private Boolean debug;

    /**
     * 仅启用主rss摸鱼检测
     */
    @Schema(description = "仅启用主RSS摸鱼检测")
    private Boolean procrastinatingMasterOnly;

    /**
     * 代理是否开启
     */
    @Schema(description = "代理是否开启")
    private Boolean proxy;

    /**
     * 代理host
     */
    @Schema(description = "代理 host")
    private String proxyHost;

    /**
     * 代理类型 HTTP / SOCKS
     */
    @Schema(description = "代理类型")
    private Proxy.Type proxyType;

    /**
     * 代理端口
     */
    @Schema(description = "代理端口")
    private Integer proxyPort;

    /**
     * 代理用户名
     */
    @Schema(description = "代理用户名")
    private String proxyUsername;

    /**
     * 代理密码
     */
    @Schema(description = "代理密码")
    private String proxyPassword;

    /**
     * 同时下载数量限制
     */
    @Schema(description = "同时下载数量限制")
    private Integer downloadCount;

    /**
     * 登录信息
     */
    @Schema(description = "登录信息")
    private Login login;

    /**
     * 禁止多端登录
     */
    @Schema(description = "禁止多端登录")
    private Boolean multiLoginForbidden;

    /**
     * 登录有效时间/小时
     */
    @Schema(description = "登录有效时间(小时)")
    private Integer loginEffectiveHours;

    /**
     * 全局排除
     */
    @Schema(description = "全局排除")
    private List<String> exclude;

    /**
     * 默认导入全局排除
     */
    @Schema(description = "默认导入全局排除")
    private Boolean importExclude;

    /**
     * 默认启用全局排除
     */
    @Schema(description = "默认启用全局排除")
    private Boolean enabledExclude;

    /**
     * BGM日语标题
     */
    @Schema(description = "BGM日语标题")
    private Boolean bgmJpName;

    /**
     * tmdb
     */
    @Schema(description = "启用 TMDB")
    private Boolean tmdb;

    /**
     * 获取标题时带有tmdbId
     */
    @Schema(description = "标题带 TMDB ID")
    private Boolean tmdbId;

    /**
     * 剧集标题是否支持plex命名方式
     */
    @Schema(description = "Plex 命名方式")
    private Boolean tmdbIdPlexMode;

    /**
     * tmdb 语言
     */
    @Schema(description = "TMDB 语言")
    private String tmdbLanguage;

    /**
     * 获取罗马音
     */
    @Schema(description = "获取罗马音")
    private Boolean tmdbRomaji;

    /**
     * TMDB原标题
     */
    @Schema(defaultValue = "启用 TMDB 原标题")
    private Boolean tmdbOriginalName;

    /**
     * 开启ip白名单
     */
    @Schema(description = "开启 IP 白名单")
    private Boolean ipWhitelist;

    /**
     * ip白名单
     */
    @Schema(description = "IP 白名单")
    private String ipWhitelistStr;

    /**
     * 检测遗漏集数
     */
    @Schema(description = "检测遗漏集数")
    private Boolean omit;

    /**
     * bgmTokenType
     * <p>
     * INPUT or AUTO
     */
    @Schema(description = "BGM Token 类型")
    private BgmTokenTypeEnum bgmTokenType;

    /**
     * bgmToken
     */
    @Schema(description = "BGM Token")
    private String bgmToken;

    /**
     * bgmAppID
     */
    @Schema(description = "BGM App ID")
    private String bgmAppID;

    /**
     * bgmAppID
     */
    @Schema(description = "BGM App Secret")
    private String bgmAppSecret;

    /**
     * bgmRefreshToken
     */
    @Schema(description = "BGM Refresh Token")
    private String bgmRefreshToken;

    /**
     * bgmRedirectUri
     */
    @Schema(description = "BGM Redirect URI")
    private String bgmRedirectUri;

    /**
     * api key
     */
    @Schema(description = "API Key")
    private String apiKey;

    /**
     * 只下载最新集
     */
    @Schema(description = "只下载最新集")
    private Boolean downloadNew;

    /**
     * 仅允许内网ip访问
     */
    @Schema(description = "仅允许内网 IP 访问")
    private Boolean innerIP;

    /**
     * 重命名模版
     */
    @Schema(description = "重命名模版")
    private String renameTemplate;

    /**
     * 剧场版重命名模版
     */
    @Schema(description = "剧场版重命名模版, 留空时跟随普通重命名模版")
    private String ovaRenameTemplate;

    /**
     * 重命名时剔除 年份 如 (2024)
     */
    @Schema(description = "重命名剔除年份")
    private Boolean renameDelYear;

    /**
     * 重命名时剔除 tmdbId [tmdbid=242143]
     */
    @Schema(description = "重命名剔除 TMDB ID")
    private Boolean renameDelTmdbId;

    /**
     * 校验登录IP
     */
    @Schema(description = "校验登录 IP")
    private Boolean verifyLoginIp;

    /**
     * 自动更新 trackers
     */
    @Schema(description = "自动更新 trackers")
    private Boolean autoTrackersUpdate;

    /**
     * Trackers更新地址
     */
    @Schema(description = "Trackers 更新地址")
    private String trackersUpdateUrls;

    /**
     * 消息模版
     */
    @Schema(description = "消息模版")
    private String notificationTemplate;

    /**
     * 自动更新
     * 自动更新
     */
    @Schema(description = "自动更新")
    private Boolean autoUpdate;

    /**
     * 版本
     */
    @Schema(description = "版本")
    private String version;

    /**
     * 禁止检查更新（Fork版本使用）
     */
    @Schema(description = "禁止检查更新（Fork版本使用）")
    private Boolean disableUpdate;

    /**
     * 获取BGM封面图片质量
     */
    @Schema(description = "BGM 封面图片质量")
    private String bgmImageSize;

    /**
     * 自定义CSS
     */
    @Schema(description = "自定义 CSS")
    private String customCss;

    /**
     * 当前选中的界面主题
     */
    @Schema(description = "主题")
    private Theme theme;

    /**
     * 自定义JS
     */
    @Schema(description = "自定义 JS")
    private String customJs;

    /**
     * 自定义集数获取规则
     */
    @Schema(description = "自定义集数获取规则")
    private Boolean customEpisode;

    /**
     * 自定义集数获取规则
     */
    @Schema(description = "自定义集数获取规则表达式")
    private String customEpisodeStr;

    /**
     * 自定义集数获取规则 groupIndex
     */
    @Schema(description = "自定义集数获取规则 groupIndex")
    private Integer customEpisodeGroupIndex;

    /**
     * OpenList driver
     */
    @Schema(description = "OpenList Driver")
    private String provider;

    /**
     * 添加行订阅是是否开启自动上传
     */
    @Schema(description = "新增订阅自动上传")
    private Boolean upload;

    /**
     * 上传速度限制
     */
    @Schema(description = "上传速度限制")
    private Long upLimit;

    /**
     * 下载速度限制
     */
    @Schema(description = "下载速度限制")
    private Long dlLimit;

    /**
     * 捐赠过期时间
     */
    @Schema(description = "捐赠过期时间")
    private Long expirationTime;

    /**
     * 爱发电订单号
     */
    @Schema(description = "爱发电订单号")
    private String outTradeNo;

    /**
     * 捐赠或试用是否过期
     */
    @Schema(description = "捐赠或试用是否过期")
    private Boolean verifyExpirationTime;

    /**
     * 试用
     */
    @Schema(description = "试用")
    private Boolean tryOut;

    /**
     * 摸鱼
     */
    @Schema(description = "摸鱼")
    private Boolean procrastinating;

    /**
     * 摸鱼天数
     */
    @Schema(description = "摸鱼天数")
    private Integer procrastinatingDay;

    /**
     * GithubToken
     */
    @Schema(description = "GitHubToken")
    private String githubToken;

    /**
     * 开启 OpenList 列表刷新
     */
    @Schema(description = "开启 OpenList 列表刷新")
    private Boolean alistRefresh;

    /**
     * OpenList 刷新延迟
     */
    @Schema(description = "OpenList 刷新延迟")
    private Long alistRefreshDelayed;

    /**
     * 自动更新总集数信息
     */
    @Schema(description = "自动更新总集数信息")
    private Boolean updateTotalEpisodeNumber;

    /**
     * 强制更新总集数信息
     */
    @Schema(description = "强制更新总集数信息")
    private Boolean forceUpdateTotalEpisodeNumber;

    /**
     * OpenList 离线超时 分钟
     */
    @Schema(description = "OpenList 离线超时(分钟)")
    private Integer alistDownloadTimeout;

    /**
     * OpenList 下载重试次数
     */
    @Schema(description = "OpenList 下载重试次数")
    private Long alistDownloadRetryNumber;

    /**
     * OpenList 兜底：115 云下载路径。离线任务文件可能落在 115 根目录"云下载"而非目标路径，
     * 填此路径兜底扫描并自动移动/重命名；留空则自动发现（fsList 根目录找含"云下载"的目录）。
     */
    @Schema(description = "OpenList 兜底:115 云下载路径(留空自动发现)")
    private String alistCloudDownloadDir;

    /**
     * 设置备份
     */
    @Schema(description = "设置备份")
    private Boolean configBackup;

    /**
     * 备份天数
     */
    @Schema(description = "备份天数")
    private Integer configBackupDay;

    /**
     * 番剧完结迁移
     */
    @Schema(description = "番剧完结迁移")
    private Boolean completed;

    /**
     * 番剧完结迁移位置
     */
    @Schema(description = "番剧完结迁移位置")
    private String completedPathTemplate;

    /**
     * 通知
     */
    @Schema(description = "通知配置列表")
    private List<NotificationConfig> notificationConfigList;

    /**
     * 迁移标记：SYSTEM（系统通知）是否已补入通知渠道的 statusList。
     * <p>
     * 老配置的 statusList 里没有 SYSTEM，需要补一次；但补全不能每次保存都做，
     * 否则用户取消勾选「系统通知」后会被静默加回。用该标记区分
     * 「尚未迁移」与「用户主动取消」，只在启动时按标记补一次。
     */
    @Schema(description = "系统通知迁移标记", hidden = true)
    private Boolean notificationSystemMigrated;

    /**
     * 排序方式
     */
    @Schema(description = "排序方式")
    private SortTypeEnum sortType;

    /**
     * 代理列表
     */
    @Schema(description = "代理列表")
    private String proxyList;

    /**
     * 刮削开关
     */
    @Schema(description = "刮削开关")
    private Boolean scrape;

    @Schema(description = "追更天数")
    private Integer followDay;

    @Schema(description = "bangumi.ini")
    private Boolean bangumiIniEnabled;

    /**
     * 旧版按字符数限制文件名长度，仅用于读取/迁移旧配置。
     */
    @Deprecated
    @Schema(description = "已废弃：旧版最大文件名字符数（迁移后清空）", hidden = true)
    private Integer maxFileNameLength;

    /**
     * 主文件名的 UTF-8 字节上限，不包含扩展名，0 表示不限。
     */
    @Schema(description = "最大文件名长度（UTF-8 字节数，不含扩展名，0 不限）")
    private Integer maxFileNameBytes;

    /**
     * 限制尝试次数
     */
    @Schema(description = "限制尝试次数")
    private Boolean limitLoginAttempts;

    /**
     * 构建信息
     */
    @Schema(description = "构建信息")
    private String buildInfo;

    @Schema(description = "启用 受信任的反向代理IP")
    private Boolean reverseProxyTrustIpListEnabled;

    @Schema(description = "受信任的反向代理IP")
    private List<String> reverseProxyTrustIpList;

    @Schema(description = "启用 字幕独立文件夹")
    private Boolean subtitleIndependentFolderEnabled;

    @Schema(description = "字幕独立文件夹")
    private String subtitleIndependentFolderName;

    @Schema(description = "ASSRT(伪射手网) 字幕 Token，用于下载完成后自动匹配并补全字幕")
    private String assrtToken;

    @Schema(description = "ASSRT 字幕语言偏好：chs(简体) / cht(繁体)")
    private String subtitleLang;

    @Schema(description = "ASSRT 调用频率限制（次/分钟，token+IP）。与 assrt.net 用户后台配额保持一致；默认 5")
    private Integer assrtRateLimitPerMinute;

    @Schema(description = "ASSRT 接口连接超时（毫秒）。链路较差时可调大；默认 15000")
    private Integer assrtConnectTimeoutMs;

    @Schema(description = "ASSRT 接口读取超时（毫秒）。服务端响应慢时可调大；默认 30000")
    private Integer assrtReadTimeoutMs;

    @Schema(description = "ASSRT 接口瞬时故障重试次数（不含首次）。默认 2，即最多请求 3 次")
    private Integer assrtRetryCount;

    @Schema(description = "启用字幕季数元数据解析（TMDB/Bangumi）。开启后，当字幕番剧名未带 S1/S2 等季数标记时，自动查元数据推断季数，避免跨季误匹配；默认 true")
    private Boolean subtitleMetaEnabled;

    @Schema(description = "bgmApi")
    private String bgmApi;

    @Schema(description = "开机自启动")
    private Boolean autoStart;

    @Schema(description = "允许跨域")
    private Boolean allowCors;

    /**
     * 跨域白名单（逗号分隔的 Origin，如 https://a.example.com,https://b.example.com）。
     * 非空时才允许对应来源跨域访问；避免使用通配符 *。
     */
    @Schema(description = "跨域白名单(逗号分隔 Origin)")
    private String corsOrigins;

    @Schema(description = "唯一ID")
    private String uuid;

    /**
     * 网络协议优先级
     * "" 或 null - 系统默认
     * "ipv4" - IPv4 优先
     * "ipv6" - IPv6 优先
     */
    @Schema(description = "网络协议优先级")
    private String networkPrefer;

    /**
     * 磁盘空间监控：开启后周期探测下载根/完结迁移目标/配置目录的可用空间，
     * 超过阈值时通过通知渠道预警，避免"写满才发现"导致全线下载失败。
     */
    @Schema(description = "磁盘空间监控")
    private Boolean diskMonitor;

    /**
     * 磁盘使用率预警阈值（百分比，默认 85）
     */
    @Schema(description = "磁盘预警阈值(%)")
    private Integer diskWarnPercent;

    /**
     * 磁盘探测间隔（分钟，默认 60）
     */
    @Schema(description = "磁盘探测间隔(分钟)")
    private Integer diskCheckIntervalMinutes;

    /**
     * 追番周报：周期汇总本周新增/失败/漏集，并可自动触发一次补种
     */
    @Schema(description = "追番周报")
    private Boolean weeklyReport;

    /**
     * 周报间隔（小时，默认 168 即每周一次）
     */
    @Schema(description = "周报间隔(小时)")
    private Integer weeklyReportIntervalHours;

    /**
     * 周报是否自动补种
     */
    @Schema(description = "周报自动补种")
    private Boolean weeklyReportAutoRetry;

    /**
     * 订阅级 RSS 扫描并发度（默认 1，保持既有全局单 RSS 调度语义）
     */
    @Schema(description = "RSS 扫描并发度")
    private Integer rssConcurrency;

    /**
     * 错峰更新总开关。
     * <p>
     * 关闭时行为与引入错峰之前<b>完全一致</b>（一次性全量提交、批间不等待），用于出问题时的回滚。
     */
    @Schema(description = "错峰更新")
    private Boolean staggeredUpdateEnable;

    /**
     * 错峰批次之间的间隔毫秒数。
     * <p>
     * 订阅多时若一次性把全部订阅提交进线程池，会在极短时间内产生 N 次 RSS 拉取 + N 次网盘列举，
     * 既容易被源站/网盘限流，也会让下载器瞬间承压。按并发度分片、批间留间隔可显著削峰。
     * <p>
     * 注意：错峰总时长会被封顶（不超过轮询周期的 1/4），不会因为分片把整轮拖长。
     */
    @Schema(description = "错峰批次间隔(毫秒)")
    private Integer staggerBatchIntervalMs;

    /**
     * 网盘 API 令牌桶速率（次/秒）。
     * <p>
     * 网盘按账号限流，请求过密会直接触发服务端限流导致大面积失败。
     */
    @Schema(description = "网盘API每秒请求数")
    private Integer openListApiPerSecond;

    /**
     * 网盘 API 令牌桶突发容量
     */
    @Schema(description = "网盘API突发容量")
    private Integer openListApiBurst;

    /**
     * 网盘 API 连续失败多少次后熔断（进入冷却期，期间不再发请求）
     */
    @Schema(description = "网盘API熔断阈值")
    private Integer openListFailThreshold;

    /**
     * 网盘 API 熔断初始冷却秒数（连续失败时指数增长，有上限）
     */
    @Schema(description = "网盘API熔断冷却(秒)")
    private Integer openListCooldownSeconds;

    /**
     * 静默窗口的连续确认次数。
     * <p>
     * 开启新一轮 RSS 前，必须连续 N 次判定"后处理已收尾"才放行。
     * 单次判定可能撞上瞬时空窗（例如改名任务恰好刚把文件移走、标签还没写回），
     * 连续确认可避免把这种瞬时状态当成"已收尾"从而开出重复下载。
     */
    @Schema(description = "静默窗口连续确认次数")
    private Integer quiescentConfirmTimes;

    /**
     * 等待静默的最长分钟数，超时后<b>强制开轮</b>（该轮一律按 Phase A 处理，不得判定为"不存在"）。
     * <p>
     * 没有这个兜底，一次卡住的改名/上传会让 RSS 永久停摆——比偶尔重复下载更糟。
     */
    @Schema(description = "静默等待超时(分钟)")
    private Integer quiescentTimeoutMinutes;

    /**
     * 「本地状态快照」统一缓存时长（天）。默认 10 天，范围 1–90。
     * <p>
     * 本地磁盘与网盘<b>共用同一个值</b>（原先是两个字段：本地秒级、网盘 24 小时），
     * 设置页只暴露一个以「天」为单位的输入框。
     * <p>
     * 之所以敢用天级 TTL，前提是快照<b>不靠过期自愈</b>：
     * 离线归位/下载完成会增量追加本集（{@code LocalStateCache.appendEpisode}），
     * 改名完成、删除、洗版、模板变更、订阅增删都会主动失效。
     * TTL 只作<b>兜底对账间隔</b>，回收带外变更（用户在网盘手动增删、
     * 手动往本地下载目录放文件、应用重启后离线任务自行完成）留下的偏差。
     * <p>
     * 附带好处：绝大多数 RSS 轮次直接命中缓存、不发请求，也就没有
     * "列举失败被当成目录为空 → 删记录重下"的风险窗口。
     */
    @Schema(description = "结果缓存时长(天)")
    private Integer stateCacheTtlDays;

    /**
     * 单轮网盘 API 调用预算上限。
     * <p>
     * 默认 = 本轮启用订阅数 × 1（每个订阅至少需要一次列举来确认本地文件），硬上限 200。
     * 预算耗尽后<b>停止 Phase B 真实文件校验</b>，剩余条目保持「存疑」并 WARN——
     * 宁可显示"无法确认"，也不能为了跑完而把网盘打到限流。
     */
    @Schema(description = "单轮网盘API预算")
    private Integer openListApiBudgetPerRound;

    /**
     * 网盘目录列举的文件数上限，超出即截断。
     * <p>
     * 截断后索引不再完整：仍然可以确认"文件存在"（找到即存在），
     * 但<b>不能</b>据此断言"文件不存在"，故该快照会被标记为不完整，相关条目一律判「存疑」。
     */
    @Schema(description = "网盘列举文件数上限")
    private Integer cloudListMaxFiles;

    /**
     * 结构化事件 Webhook 地址（留空不发送）。发送 JSON 事件体而非渲染文本。
     */
    @Schema(description = "事件 Webhook 地址")
    private String eventWebhookUrl;

    /**
     * 事件 Webhook 订阅的事件类型（逗号分隔，留空表示全部）
     */
    @Schema(description = "事件 Webhook 事件类型")
    private String eventWebhookTypes;

    /**
     * 事件 Webhook 鉴权头（形如 Authorization: Bearer xxx，可空）
     */
    @Schema(description = "事件 Webhook 鉴权头")
    private String eventWebhookHeader;

    /**
     * 字幕手动获取（默认关闭）。
     * <p>
     * 字幕统一由「字幕匹配」工具管理：用户在该页面自行选择「手动上传本地字幕」或
     * 「获取射手网(ASSRT)字幕」，并在写入前二次确认。下载完成后<b>不再</b>自动抓取，
     * 避免自动匹配到错误字幕。本开关用于启用 ASSRT 获取能力。
     * <p>
     * 兼容旧配置：历史字段名为 {@code subtitleAutoFetch}。
     */
    @SerializedName(value = "subtitleManualFetch", alternate = {"subtitleAutoFetch"})
    @Schema(description = "字幕手动获取")
    private Boolean subtitleManualFetch;

    /**
     * 只读访问令牌：配置后可用它做"家人共享"——只能查看订阅/任务/日志与播放，
     * 任何写操作（增删订阅、改配置、下任务）都会被拒绝。
     * 留空表示未启用，行为与之前完全一致。
     */
    @Schema(description = "只读访问令牌")
    private String viewerApiKey;

    /**
     * 质量择优规则（全局默认）。未启用时同集候选沿用既有硬编码的画质+体积排序。
     */
    @Schema(description = "质量择优规则")
    private QualityProfile qualityProfile;

    /**
     * 115 离线任务看门狗（默认关闭）。
     * <p>
     * 打开后，判定「10008 去重死锁」时会先去 115 侧按 {@code info_hash} 查这条任务：
     * 若它卡在 99% 且已超 {@code offline115StuckMinutes} 分钟，就删掉它再重新提交。
     * 这是该类死锁的<b>唯一</b>解法——这种任务在 AList 的离线任务列表里根本看不到
     * （{@code /api/task/offline_download/*} 返回空），不删掉 115 侧任务，hash 会一直被去重挡住。
     * <p>
     * 关闭时行为与之前完全一致：只告警 + 24h 长冷却，等人工去 115 手动删。
     */
    @Schema(description = "115 离线任务看门狗")
    private Boolean offline115Janitor;

    /**
     * 115 cookie（留空则从 AList 反查）。
     * <p>
     * 常规部署（下载器是 OpenList/AList）不需要填：会用 {@code downloadToolHost} +
     * {@code downloadToolPassword} 调 AList 的 {@code /api/admin/storage/list}，
     * 从 115 存储的 {@code addition.cookie} 取。只有 AList 拿不到 cookie（或直连 115）时才手填。
     */
    @Schema(description = "115 cookie(留空从AList反查)")
    private String offline115Cookie;

    /**
     * AList 里 115 存储的挂载路径，用于反查 cookie
     */
    @Schema(description = "115 存储挂载路径")
    private String offline115Mount;

    /**
     * 卡死判定阈值（分钟）：进行中 + 99% + 超过该时长未完成 → 视为卡死
     */
    @Schema(description = "115 离线卡死判定(分钟)")
    private Integer offline115StuckMinutes;

    /**
     * 115 离线配额告警阈值（百分比）
     */
    @Schema(description = "115 离线配额告警(%)")
    private Integer offline115QuotaWarnPercent;

    /**
     * 第三方插件源列表（由插件源专用接口保存）
     */
    @Schema(description = "第三方插件源列表")
    private List<CustomPluginSource> customPluginSources;
}
