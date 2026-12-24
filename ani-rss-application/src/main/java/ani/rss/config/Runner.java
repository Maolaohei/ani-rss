package ani.rss.config;

import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.MavenUtils;
import ani.rss.service.PluginService;
import ani.rss.service.TaskService;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.PasskeyUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.net.NetUtil;
import cn.hutool.core.util.RuntimeUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;

@Slf4j
@Component
public class Runner implements ApplicationRunner {

    @Resource
    private TaskService taskService;

    @Value("${server.port}")
    private String port;

    @Override
    public void run(@NonNull ApplicationArguments args) {
        try {
            // 先加载外部插件（下载器 / 通知渠道），再让 ConfigUtil/AniUtil 恢复配置与订阅
            PluginService.loadPlugins();
            ConfigUtil.load();
            ConfigUtil.backup();

            AniUtil.load();
            PasskeyUtil.load();
            // 恢复上一轮 RSS 调度快照（"上一轮已处理"与订阅级失败明细），不恢复活动态
            ani.rss.task.RssTask.restorePersistedState();
            // 清理 OpenList 离线标记残留(正式记录已存在的 pending)
            TorrentUtil.cleanupOrphanPending();
            taskService.start();
            String version = MavenUtils.getVersion();
            log.info("version {}", version);


            Thread.ofVirtual()
                    .name("ani-rss-startup-ip-probe")
                    .start(() -> {
                        for (String ip : NetUtil.localIpv4s()) {
                            InetSocketAddress inetSocketAddress = new InetSocketAddress(ip, Integer.parseInt(port));
                            if (NetUtil.isOpen(inetSocketAddress, 100)) {
                                log.info("http://{}:{}", ip, port);
                            }
                        }
                    });
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.error(message, e);
            System.exit(1);
        }
        RuntimeUtil.addShutdownHook(() -> log.info("程序退出..."));
    }
}
