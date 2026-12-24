package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.commons.FileUtils;
import ani.rss.config.AniRssProperties;
import ani.rss.entity.Themes;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.Date;

@Slf4j
@Service
public class ConfigService {

    /**
     * 获取主题仓库的索引信息，非强制刷新时优先使用一天内的本地缓存。
     *
     * @param refresh 是否强制从远程仓库重新获取
     * @return 主题及分类标签列表
     */
    public Themes themes(Boolean refresh) {
        File configDir = ConfigUtil.getConfigDir();
        File themesJson = new File(configDir, "themes.json");
        boolean forceRefresh = Boolean.TRUE.equals(refresh);

        long expireAt = DateUtil.offsetDay(new Date(), -1).getTime();
        // 缓存有效时直接读取本地索引；空文件/损坏 JSON 按未命中处理并回源
        if (!forceRefresh && themesJson.isFile() && themesJson.lastModified() >= expireAt) {
            try {
                Themes cached = GsonStatic.fromJson(FileUtil.readUtf8String(themesJson), Themes.class);
                if (cached != null) {
                    return cached;
                }
            } catch (Exception e) {
                log.warn("主题缓存解析失败，重新拉取: {}", e.getMessage());
            }
        }

        String themesSource = StrUtil.blankToDefault(
                AniRssProperties.current().getThemesSource(),
                "https://ani-rss-themes.wushuo.top/themes.json"
        );
        // 请求远程主题索引，校验响应状态后解析主题列表
        Themes themes = HttpReq.get(themesSource)
                .thenFunction(res -> {
                    HttpReq.assertStatus(res);
                    return GsonStatic.fromJson(res.body(), Themes.class);
                });
        Assert.notNull(themes, "主题源数据为空");
        // 将最新的主题索引原子保存到本地，供后续请求复用；写入失败不会破坏旧缓存
        FileUtils.writeStringAtomically(themesJson, GsonStatic.toJson(themes));
        return themes;
    }
}
