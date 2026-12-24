package ani.rss.service;

import ani.rss.commons.FileUtils;
import ani.rss.entity.Ani;
import ani.rss.entity.PlayDetail;
import ani.rss.entity.PlayItem;
import ani.rss.enums.StringEnum;
import ani.rss.util.other.AniUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.ArrayUtil;
import cn.hutool.core.util.NumberUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.XmlUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 番剧播放列表与本地刮削详情聚合服务（纯本地读取，不调用外部接口）
 */
@Slf4j
@Service
public class PlayService {

    private static final List<String> IMAGE_EXTS = List.of("jpg", "png", "webp", "jpeg");
    private static final int MAX_SCAN_DEPTH = 16;

    @Resource
    private DownloadService downloadService;

    /**
     * 获取订阅下已下载的视频列表
     */
    public List<PlayItem> getPlayList(Ani query) {
        Ani ani = findAni(query);
        if (Objects.isNull(ani)) {
            return new ArrayList<>();
        }
        return scanPlayItems(new File(downloadService.getDownloadPath(ani)));
    }

    /**
     * 获取番剧播放详情（优先读取本地刮削 NFO 与图片，缺失字段回退到订阅数据）
     */
    public PlayDetail getPlayDetail(Ani query) {
        Ani ani = findAni(query);
        if (Objects.isNull(ani)) {
            return null;
        }
        File downloadDir = new File(downloadService.getDownloadPath(ani));
        List<PlayItem> items = scanPlayItems(downloadDir);
        File showDir = resolveShowDir(downloadDir, Boolean.TRUE.equals(ani.getOva()));
        Element showRoot = readXmlRoot(findShowNfo(showDir, Boolean.TRUE.equals(ani.getOva()), items));
        Element seasonRoot = readXmlRoot(new File(downloadDir, "season.nfo"));

        String title = StrUtil.blankToDefault(textOf(showRoot, "title"), ani.getTitle());
        String plot = StrUtil.blankToDefault(textOf(showRoot, "plot"), textOf(seasonRoot, "plot"));
        Double rating = parseDouble(textOf(showRoot, "rating"), ani.getScore());
        Integer year = parseInteger(textOf(showRoot, "year"),
                Objects.nonNull(ani.getReleaseDate()) ? DateUtil.year(ani.getReleaseDate()) : null);
        String defaultPremiered = Objects.nonNull(ani.getReleaseDate()) ? DateUtil.formatDate(ani.getReleaseDate()) : "";
        String nfoPremiered = StrUtil.blankToDefault(textOf(showRoot, "premiered"), textOf(showRoot, "releasedate"));
        String premiered = StrUtil.blankToDefault(nfoPremiered, defaultPremiered);
        Integer runtime = parseInteger(textOf(showRoot, "runtime"), null);
        List<String> genres = textsOf(showRoot, "genre");

        int season = Objects.nonNull(ani.getSeason()) ? ani.getSeason() : 1;
        File posterFile = findImage(showDir, "poster");
        if (Objects.isNull(posterFile)) {
            posterFile = findImage(downloadDir, String.format("season%02d-poster", season));
        }
        String poster = Objects.nonNull(posterFile) ? FileUtils.getAbsolutePath(posterFile) : ani.getCover();
        File backdropFile = findImage(showDir, "fanart", "fanart1", "backdrop");
        String backdrop = Objects.nonNull(backdropFile) ? FileUtils.getAbsolutePath(backdropFile) : "";
        File logoFile = findImage(showDir, "clearlogo", "logo");
        String logo = Objects.nonNull(logoFile) ? FileUtils.getAbsolutePath(logoFile) : "";

        String defaultSeasonTitle = Boolean.TRUE.equals(ani.getOva()) ? "剧场版 / OVA" : "第 " + season + " 季";
        String seasonTitle = StrUtil.blankToDefault(textOf(seasonRoot, "title"), defaultSeasonTitle);

        return new PlayDetail()
                .setAni(ani)
                .setTitle(title)
                .setPlot(plot)
                .setRating(rating)
                .setYear(year)
                .setPremiered(premiered)
                .setRuntime(runtime)
                .setSeason(season)
                .setSeasonTitle(seasonTitle)
                .setGenres(genres)
                .setPoster(poster)
                .setBackdrop(backdrop)
                .setLogo(logo)
                .setItems(items)
                .setPlayerInstalled(PluginService.hasPlayerPlugin());
    }

    /**
     * 扫描目录下的已下载视频，并合并同目录的外挂字幕、本地刮削 NFO 与缩略图
     */
    public List<PlayItem> scanPlayItems(File dir) {
        List<PlayItem> playItems = collectPlayItems(dir, new HashSet<>(), 0);
        playItems = CollUtil.distinct(playItems, PlayItem::getTitle, false);
        CollUtil.sort(playItems, Comparator.comparingDouble(it -> Objects.requireNonNullElse(it.getEpisode(), 1.0)));
        return playItems;
    }

    private List<PlayItem> collectPlayItems(File file, Set<String> visited, int depth) {
        List<PlayItem> playItems = new ArrayList<>();
        if (!file.exists() || depth > MAX_SCAN_DEPTH) {
            return playItems;
        }
        if (file.isDirectory()) {
            try {
                if (!visited.add(file.getCanonicalPath())) {
                    return playItems;
                }
            } catch (IOException e) {
                return playItems;
            }
            File[] files = FileUtils.listFiles(file);
            if (ArrayUtil.isEmpty(files)) {
                return playItems;
            }
            List<File> subDirs = new ArrayList<>();
            List<File> videoFiles = new ArrayList<>();
            List<File> subtitleFiles = new ArrayList<>();
            for (File child : files) {
                if (child.isDirectory()) {
                    subDirs.add(child);
                } else if (isSubtitleCandidate(child)) {
                    subtitleFiles.add(child);
                } else if (isVideoCandidate(child)) {
                    videoFiles.add(child);
                }
            }
            for (File video : videoFiles) {
                playItems.add(enrichPlayItem(buildPlayItem(video, subtitlesFor(video, subtitleFiles))));
            }
            for (File subDir : subDirs) {
                playItems.addAll(collectPlayItems(subDir, visited, depth + 1));
            }
            return playItems;
        }
        if (isVideoCandidate(file)) {
            List<PlayItem.Subtitles> subtitles = new ArrayList<>();
            File[] siblings = FileUtils.listFiles(file.getParentFile());
            if (ArrayUtil.isNotEmpty(siblings)) {
                List<File> subtitleFiles = new ArrayList<>();
                for (File sibling : siblings) {
                    if (isSubtitleCandidate(sibling)) {
                        subtitleFiles.add(sibling);
                    }
                }
                subtitles = subtitlesFor(file, subtitleFiles);
            }
            playItems.add(enrichPlayItem(buildPlayItem(file, subtitles)));
        }
        return playItems;
    }

    private boolean isVideoCandidate(File file) {
        if (!file.isFile() || file.length() < 1024L * 1024 * 20) {
            return false;
        }
        String extName = FileUtil.extName(file);
        return StrUtil.isNotBlank(extName) && FileUtils.isVideoFormat(extName);
    }

    private boolean isSubtitleCandidate(File file) {
        if (!file.isFile()) {
            return false;
        }
        String ext = FileUtil.extName(file);
        return StrUtil.isNotBlank(ext) && List.of("ass", "srt").contains(ext.toLowerCase());
    }

    private List<PlayItem.Subtitles> subtitlesFor(File videoFile, List<File> subtitleFiles) {
        String videoMainName = FileUtil.mainName(videoFile);
        if (StrUtil.isBlank(videoMainName) || CollUtil.isEmpty(subtitleFiles)) {
            return new ArrayList<>();
        }
        List<PlayItem.Subtitles> subtitles = new ArrayList<>();
        for (File sub : subtitleFiles) {
            String subMainName = FileUtil.mainName(sub);
            if (StrUtil.isBlank(subMainName) || !subMainName.startsWith(videoMainName)) {
                continue;
            }
            String mainName = FileUtil.mainName(sub.getName());
            subtitles.add(new PlayItem.Subtitles()
                    .setName(mainName)
                    .setHtml(mainName.toUpperCase())
                    .setUrl(FileUtils.getAbsolutePath(sub))
                    .setType(FileUtil.extName(sub)));
        }
        return CollUtil.distinct(subtitles, PlayItem.Subtitles::getName, true);
    }

    private PlayItem buildPlayItem(File file, List<PlayItem.Subtitles> subtitles) {
        String videoFileName = file.getName();
        PlayItem playItem = new PlayItem()
                .setFilename(FileUtils.getAbsolutePath(file))
                .setName(videoFileName)
                .setTitle(videoFileName)
                .setLastModify(file.lastModified())
                .setEpisode(1.0)
                .setFormatSize(FileUtils.formatSize(file))
                .setExtName(FileUtil.extName(file))
                .setSubtitles(subtitles);
        if (ReUtil.contains(StringEnum.SEASON_REG, videoFileName)) {
            String title = ReUtil.get(StringEnum.SEASON_REG, videoFileName, 0);
            String episode = ReUtil.get(StringEnum.SEASON_REG, videoFileName, 2);
            playItem.setTitle(title).setEpisode(Double.parseDouble(episode));
        }
        return playItem;
    }

    private PlayItem enrichPlayItem(PlayItem playItem) {
        File video = new File(playItem.getFilename());
        File parentDir = video.getParentFile();
        String mainName = FileUtil.mainName(video);
        Element epRoot = readXmlRoot(new File(parentDir, mainName + ".nfo"));
        if (Objects.nonNull(epRoot)) {
            playItem.setEpisodeTitle(textOf(epRoot, "title"))
                    .setOverview(textOf(epRoot, "plot"))
                    .setAired(textOf(epRoot, "aired"))
                    .setRuntime(textOf(epRoot, "runtime"));
            Double nfoEpisode = parseDouble(textOf(epRoot, "episode"), null);
            if (Objects.nonNull(nfoEpisode) && playItem.getEpisode() == 1.0 && !ReUtil.contains(StringEnum.SEASON_REG, video.getName())) {
                playItem.setEpisode(nfoEpisode);
            }
        }
        File thumbFile = findImage(parentDir, mainName + "-thumb");
        if (Objects.nonNull(thumbFile)) {
            playItem.setThumb(FileUtils.getAbsolutePath(thumbFile));
        }
        return playItem;
    }

    private Ani findAni(Ani query) {
        if (Objects.isNull(query)) {
            return null;
        }
        if (StrUtil.isNotBlank(query.getId())) {
            for (Ani ani : AniUtil.getAniList()) {
                if (query.getId().equals(ani.getId())) {
                    return ani;
                }
            }
        }
        if (StrUtil.isNotBlank(query.getUrl())) {
            for (Ani ani : AniUtil.getAniList()) {
                if (query.getUrl().equals(ani.getUrl())) {
                    return ani;
                }
            }
        }
        return null;
    }

    private File resolveShowDir(File downloadDir, boolean ova) {
        if (ova) {
            return downloadDir;
        }
        if (Objects.nonNull(findFirstExisting(downloadDir, "tvshow.nfo", "movie.nfo"))) {
            return downloadDir;
        }
        File parent = downloadDir.getParentFile();
        return Objects.nonNull(parent) && parent.exists() ? parent : downloadDir;
    }

    private File findShowNfo(File showDir, boolean ova, List<PlayItem> items) {
        File nfo = findFirstExisting(showDir, "tvshow.nfo", "movie.nfo");
        if (Objects.nonNull(nfo) || !ova || CollUtil.isEmpty(items)) {
            return nfo;
        }
        return items.stream()
                .map(it -> new File(it.getFilename()))
                .filter(File::isFile)
                .sorted(Comparator.comparingLong(File::length).reversed())
                .map(video -> new File(video.getParentFile(), FileUtil.mainName(video) + ".nfo"))
                .filter(File::isFile)
                .findFirst().orElse(null);
    }

    private File findFirstExisting(File dir, String... names) {
        if (!dir.isDirectory()) {
            return null;
        }
        for (String name : names) {
            File file = new File(dir, name);
            if (file.isFile()) {
                return file;
            }
        }
        return null;
    }

    private File findImage(File dir, String... baseNames) {
        if (!dir.isDirectory()) {
            return null;
        }
        for (String baseName : baseNames) {
            for (String ext : IMAGE_EXTS) {
                File file = new File(dir, baseName + "." + ext);
                if (file.isFile()) {
                    return file;
                }
            }
        }
        return null;
    }

    private Element readXmlRoot(File nfoFile) {
        if (Objects.isNull(nfoFile) || !nfoFile.isFile()) {
            return null;
        }
        try {
            Document doc = XmlUtil.readXML(nfoFile);
            return XmlUtil.getRootElement(doc);
        } catch (Exception e) {
            log.debug("解析本地 NFO 失败 {}: {}", nfoFile, e.getMessage());
            return null;
        }
    }

    private String textOf(Element root, String tagName) {
        if (Objects.isNull(root)) {
            return "";
        }
        return StrUtil.trimToEmpty(XmlUtil.elementText(root, tagName));
    }

    private List<String> textsOf(Element root, String tagName) {
        if (Objects.isNull(root)) {
            return new ArrayList<>();
        }
        return XmlUtil.getElements(root, tagName).stream()
                .map(Element::getTextContent)
                .map(StrUtil::trimToEmpty)
                .filter(StrUtil::isNotBlank)
                .distinct()
                .toList();
    }

    private Double parseDouble(String raw, Double fallback) {
        if (StrUtil.isBlank(raw) || !NumberUtil.isNumber(raw)) {
            return fallback;
        }
        double value = Double.parseDouble(raw);
        if (value > 0) {
            return value;
        }
        return fallback;
    }

    private Integer parseInteger(String raw, Integer fallback) {
        if (StrUtil.isBlank(raw) || !NumberUtil.isInteger(raw)) {
            return fallback;
        }
        int value = Integer.parseInt(raw);
        if (value > 0) {
            return value;
        }
        return fallback;
    }
}
