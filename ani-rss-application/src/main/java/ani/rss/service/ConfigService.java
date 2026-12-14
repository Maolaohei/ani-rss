package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.config.AniRssProperties;
import ani.rss.entity.Themes;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.Date;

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

        // 缓存不存在或超过一天时，自动刷新主题列表
        if (themesJson.exists()) {
            if (themesJson.lastModified() <
                    DateUtil.offsetDay(new Date(), -1).getTime()) {
                forceRefresh = true;
            }
        } else {
            forceRefresh = true;
        }

        if (forceRefresh) {
            String themesSource = StrUtil.blankToDefault(
                    AniRssProperties.current().getThemesSource(),
                    "https://ani-rss-css.wushuo.top/themes.json"
            );
            // 请求远程主题索引，校验响应状态后解析主题列表
            Themes themes = HttpReq.get(themesSource)
                    .thenFunction(res -> {
                        HttpReq.assertStatus(res);
                        return GsonStatic.fromJson(res.body(), Themes.class);
                    });

            // 将最新的主题索引保存到本地，供后续请求复用
            FileUtil.writeUtf8String(GsonStatic.toJson(themes), themesJson);
            return themes;
        }

        // 缓存有效时直接读取本地索引，减少远程请求
        return GsonStatic.fromJson(FileUtil.readUtf8String(themesJson), Themes.class);
    }
}
