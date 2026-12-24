package ani.rss.config;

import cn.hutool.core.util.StrUtil;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * ani-rss 应用级配置属性（对应 application.yaml 中的 ani-rss.*）
 */
@Data
@Component
@ConfigurationProperties(prefix = "ani-rss")
public class AniRssProperties {

    private static volatile AniRssProperties instance = new AniRssProperties();

    /**
     * 主题列表远程 JSON 地址
     */
    private String themesSource = "https://ani-rss-themes.wushuo.top/themes.json";

    /**
     * 插件源远程 JSON 地址
     */
    private String pluginsSource = "https://ani-rss-plugins-sources.wushuo.top/plugins.json";

    @PostConstruct
    public void init() {
        instance = this;
    }

    /**
     * 获取当前生效的配置实例（无 Spring 容器的单测场景自动回退默认值）
     */
    public static AniRssProperties current() {
        return instance;
    }

    /**
     * 去除尾部多余斜杠，避免拼接路径出现双斜杠
     */
    public static String trimTrailingSlash(String url, String defaultUrl) {
        String target = StrUtil.blankToDefault(url, defaultUrl).trim();
        return StrUtil.removeSuffix(target, "/");
    }
}
