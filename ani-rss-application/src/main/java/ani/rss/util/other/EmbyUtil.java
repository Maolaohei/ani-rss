package ani.rss.util.other;

import ani.rss.commons.GsonStatic;
import ani.rss.commons.MavenUtils;
import ani.rss.entity.EmbyViews;
import ani.rss.entity.NotificationConfig;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
public class EmbyUtil {

    /**
     * 扫描媒体库
     * <p>
     * P1-8：去 static synchronized，Emby HTTP 调用无需持类锁串行。
     */
    public static void refresh(NotificationConfig notificationConfig) {
        List<String> viewIds = notificationConfig.getEmbyRefreshViewIds();
        List<EmbyViews> views = getViews(notificationConfig);
        Boolean isJellyfin = isJellyfin(notificationConfig);

        List<String> newViewIds = views
                .stream()
                .filter(view -> viewIds.contains(view.getId()))
                .peek(view -> refresh(view, notificationConfig, isJellyfin))
                .map(EmbyViews::getId)
                .toList();

        notificationConfig.setEmbyRefreshViewIds(newViewIds);
    }

    /**
     * 扫描媒体库
     * <p>
     * P1-8：去 static synchronized。
     *
     * @param embyViews 媒体库
     */
    public static void refresh(EmbyViews embyViews, NotificationConfig notificationConfig, Boolean isJellyfin) {
        String embyHost = notificationConfig.getEmbyHost();

        Assert.notBlank(embyHost, "embyHost 为空");

        String s = "Recursive=true&ImageRefreshMode=Default&MetadataRefreshMode=Default&ReplaceAllImages=false&ReplaceAllMetadata=false";

        String id = embyViews.getId();
        // Emby 的刷新接口带 /emby 前缀，Jellyfin 使用 /Items 路径。
        String url = embyHost + "/emby/Items/" + id + "/Refresh?" + s;
        if (Boolean.TRUE.equals(isJellyfin)) {
            url = embyHost + "/Items/" + id + "/Refresh?" + s;
        }

        HttpReq.post(url)
                .headerMap(toHeaderMap(notificationConfig), true)
                .then(res -> {
                    if (res.isOk()) {
                        log.info("正在扫描媒体库 id: {} name: {}", embyViews.getId(), embyViews.getName());
                    } else {
                        int status = res.getStatus();
                        log.error("扫描媒体库出错 id: {} name: {} status: {}", embyViews.getId(), embyViews.getName(), status);
                    }
                });
    }

    /**
     * 获取媒体库列表
     * <p>
     * P1-8：去 static synchronized；解析加空守卫，Items 缺失时返回空列表。
     *
     * @return 媒体库列表
     */
    public static List<EmbyViews> getViews(NotificationConfig notificationConfig) {
        String embyHost = notificationConfig.getEmbyHost();

        Assert.notBlank(embyHost, "embyHost 为空");

        List<EmbyViews> viewsList = new ArrayList<>();

        JsonArray items = HttpReq.get(embyHost + "/Library/MediaFolders")
                .headerMap(toHeaderMap(notificationConfig), true)
                .thenFunction(res -> {
                    HttpReq.assertStatus(res);
                    JsonObject body = GsonStatic.fromJson(res.body(), JsonObject.class);
                    // P1-8：空守卫，body/Items 缺失或形态异常时返回空数组
                    if (body == null) {
                        return new JsonArray();
                    }
                    JsonElement itemsEl = body.get("Items");
                    if (itemsEl == null || itemsEl.isJsonNull() || !itemsEl.isJsonArray()) {
                        return new JsonArray();
                    }
                    return itemsEl.getAsJsonArray();
                });

        // 遍历媒体库
        for (JsonElement item : items) {
            if (item == null || item.isJsonNull() || !item.isJsonObject()) {
                continue;
            }
            JsonObject itemAsJsonObject = item.getAsJsonObject();
            JsonElement idElement = itemAsJsonObject.get("Id");
            JsonElement nameElement = itemAsJsonObject.get("Name");
            if (idElement == null || idElement.isJsonNull() || nameElement == null || nameElement.isJsonNull()) {
                continue;
            }
            String id = idElement.getAsString();
            String name = nameElement.getAsString();
            EmbyViews views = new EmbyViews()
                    .setId(id)
                    .setName(name);
            viewsList.add(views);
        }

        return viewsList;
    }

    /**
     * 根据公开系统信息判断服务端是否为 Jellyfin。
     * <p>
     * 旧版 Emby 可能没有该接口，或接口响应异常。此时按 Emby 处理，
     * 避免因为探测失败导致整个媒体库刷新不可用。
     */
    private static Boolean isJellyfin(NotificationConfig notificationConfig) {
        String embyHost = notificationConfig.getEmbyHost();
        Assert.notBlank(embyHost, "embyHost 为空");

        try {
            JsonObject body = HttpReq.get(embyHost + "/System/Info/Public")
                    .headerMap(toHeaderMap(notificationConfig), true)
                    .thenFunction(res -> {
                        HttpReq.assertStatus(res);
                        return GsonStatic.fromJson(res.body(), JsonObject.class);
                    });

            if (body == null) {
                return false;
            }

            JsonElement productName = body.get("ProductName");
            if (Objects.isNull(productName) || productName.isJsonNull()) {
                return false;
            }

            return "Jellyfin Server".equals(productName.getAsString());
        } catch (Exception e) {
            log.warn("无法识别媒体服务器类型，按 Emby 处理: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 构造 Jellyfin/Emby 通用的 MediaBrowser 认证头。
     */
    private static Map<String, String> toHeaderMap(NotificationConfig notificationConfig) {
        String embyApiKey = notificationConfig.getEmbyApiKey();
        Assert.notBlank(embyApiKey, "embyApiKey 为空");

        String authorization = StrUtil.format(
                "MediaBrowser Token=\"{}\", Client=\"ani-rss\", Version=\"{}\"",
                embyApiKey,
                MavenUtils.getVersion()
        );

        return Map.of("Authorization", authorization);
    }

}
