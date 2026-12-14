package ani.rss.entity.torrent;

import ani.rss.commons.FileUtils;
import ani.rss.enums.TorrentsStateEnum;
import cn.hutool.core.util.NumberUtil;
import com.google.gson.annotations.SerializedName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 种子信息。
 * <p>
 * 字段命名与 4.0 插件 API（{@code ani.rss.entity.torrent.TorrentsInfo}）保持一致，
 * 同时保留 fork 使用的 {@code tags}/{@code downloadDir}/{@code files} 兼容别名。
 */
@Data
@Accessors(chain = true)
@Schema(description = "种子信息")
public class TorrentsInfo implements Serializable {
    @Schema(description = "id")
    private String id;

    /**
     * hash
     */
    @Schema(description = "hash")
    private String hash;

    /**
     * 名称
     */
    @Schema(description = "名称")
    private String name;

    /**
     * 状态
     */
    @Schema(description = "状态")
    private TorrentsStateEnum state;

    /**
     * 分类
     */
    @Schema(description = "分类")
    private String category;

    /**
     * 标签
     */
    @Schema(description = "标签")
    @SerializedName(value = "tagList", alternate = "tags")
    private List<String> tagList;

    /**
     * 磁链
     */
    @Schema(description = "磁链")
    private String magnet;

    /**
     * 已下载的大小
     */
    @Schema(description = "已下载的大小")
    private Long completed;

    /**
     * 大小
     */
    @Schema(description = "大小")
    private Long size;

    /**
     * 进度
     */
    @Schema(description = "进度")
    private Double progress;

    /**
     * 大小
     */
    @Schema(description = "大小(字符串)")
    private String formatSize;

    /**
     * 时间
     */
    @Schema(description = "时间")
    private String dateStr;

    /**
     * 下载位置
     */
    @Schema(description = "下载位置")
    @SerializedName(value = "savePath", alternate = {"downloadDir", "save_path"})
    private String savePath;

    /**
     * 种子地址
     */
    @Schema(description = "种子地址")
    private String torrent;

    /**
     * 下载速度（字节/秒）
     */
    @Schema(description = "下载速度（字节/秒）")
    private Long downloadSpeed;

    /**
     * 预计剩余时间（毫秒；未知为 null）
     */
    @Schema(description = "预计剩余时间（毫秒）")
    private Long eta;

    /**
     * 下载速度（字符串，如 1.2 MB/s）
     */
    @Schema(description = "下载速度（字符串）")
    private String formatDownloadSpeed;

    /**
     * 剩余时间（字符串，如 3分20秒；未知为 "-"）
     */
    @Schema(description = "剩余时间（字符串）")
    private String formatEta;

    /**
     * 已下载大小（字符串）
     */
    @Schema(description = "已下载大小（字符串）")
    private String formatCompleted;

    /**
     * 连接数/做种数等附加计数（下载器支持时填充）
     */
    @Schema(description = "做种数")
    private Integer numSeeds;

    /**
     * 文件列表
     */
    @Schema(description = "文件列表")
    private Supplier<List<String>> files;

    public List<String> getTags() {
        return tagList;
    }

    public TorrentsInfo setTags(List<String> tags) {
        this.tagList = tags;
        return this;
    }

    public String getDownloadDir() {
        return savePath;
    }

    public TorrentsInfo setDownloadDir(String downloadDir) {
        this.savePath = downloadDir;
        return this;
    }

    public Supplier<List<String>> getFilesSupplier() {
        return files;
    }

    public TorrentsInfo setFilesSupplier(Supplier<List<String>> filesSupplier) {
        this.files = filesSupplier;
        return this;
    }

    public TorrentsInfo progress(long completed, long size) {
        if (size < 1) {
            size = 1;
            this.setProgress(0.0);
        } else {
            this.setProgress(
                    NumberUtil.round((completed * 1.0 / size) * 100, 2).doubleValue()
            );
        }

        String formatSize = FileUtils.formatSize(size, true);

        this.setCompleted(completed);
        this.setSize(size);
        this.setFormatSize(formatSize);
        this.setFormatCompleted(FileUtils.formatSize(Math.max(0, completed), true));
        return this;
    }

    /**
     * 填充速度与剩余时间；下载器不支持/未知时保持"-"，前端据此隐藏该行。
     */
    public TorrentsInfo speed(long downloadSpeed, Long etaMs) {
        this.setDownloadSpeed(downloadSpeed);
        this.setFormatDownloadSpeed(downloadSpeed > 0 ? FileUtils.formatSize(downloadSpeed, true) + "/s" : "-");
        this.setEta(etaMs);
        this.setFormatEta(etaMs != null && etaMs > 0 ? formatEtaText(etaMs) : "-");
        return this;
    }

    private static String formatEtaText(long etaMs) {
        long totalSeconds = etaMs / 1000;
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return hours + "小时" + minutes + "分";
        }
        if (minutes > 0) {
            return minutes + "分" + seconds + "秒";
        }
        return seconds + "秒";
    }

    /**
     * 「已完成下载，进入做种/上传」的状态集合。
     */
    private static final Set<TorrentsStateEnum> SEEDING_STATES = Set.of(
            TorrentsStateEnum.queuedUP,
            TorrentsStateEnum.uploading,
            TorrentsStateEnum.stalledUP,
            TorrentsStateEnum.pausedUP,
            TorrentsStateEnum.stoppedUP);

    /**
     * 是否已完成下载。进度到 100 且状态属于做种/上传族才算完成。
     */
    public Boolean finished() {
        if (Objects.nonNull(progress) && progress < 100) {
            return false;
        }
        return Objects.nonNull(state) && SEEDING_STATES.contains(state);
    }
}
