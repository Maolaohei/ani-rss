package ani.rss.util.basic;

import ani.rss.commons.CacheUtils;
import ani.rss.entity.Config;
import ani.rss.entity.web.Header;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.util.ReflectUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.URLUtil;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.http.HttpConnection;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.http.cookie.GlobalCookieManager;
import lombok.extern.slf4j.Slf4j;

import java.net.*;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

@Slf4j
public class HttpReq {

    /**
     * 上次全局 Authenticator 的状态摘要, 用于仅在代理参数变化时设置一次:
     * null=从未设置; "off"=已清除; 其他=当前生效的 host:port:user:pass
     */
    private static volatile String AUTHENTICATOR_STATE;

    public static final CookieManager COOKIE_MANAGER;

    static {
        COOKIE_MANAGER = new CookieManager();
        COOKIE_MANAGER.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
    }

    private static void config(HttpRequest req) {
        GlobalCookieManager.setCookieManager(COOKIE_MANAGER);

        req.timeout(1000 * 20)
                .setFollowRedirects(true);

        String ua = "wushuo894/ani-rss (https://github.com/wushuo894/ani-rss)";

        req.header(Header.USER_AGENT, ua);
    }

    public static HttpRequest post(String url) {
        HttpRequest req = HttpRequestPlus.post(url);
        config(req);
        setProxy(req);
        return req;
    }

    /**
     * POST 并覆盖默认超时（默认 20s），用于响应可能较慢的接口（如 OpenList fs/list）
     */
    public static HttpRequest post(String url, int timeoutMs) {
        HttpRequest req = HttpRequestPlus.post(url);
        config(req);
        req.timeout(timeoutMs);
        setProxy(req);
        return req;
    }

    public static HttpRequest get(String url) {
        HttpRequest req = HttpRequestPlus.get(url);
        config(req);
        setProxy(req);
        return req;
    }

    /**
     * GET 并覆盖默认超时（默认 20s），用于响应可能较慢的接口（如 OpenList fs/list）
     */
    public static HttpRequest get(String url, int timeoutMs) {
        HttpRequest req = HttpRequestPlus.get(url);
        config(req);
        req.timeout(timeoutMs);
        setProxy(req);
        return req;
    }

    /**
     * GET 并<b>分别</b>指定连接超时与读取超时（毫秒）。
     * <p>
     * {@link #get(String, int)} 的 {@code timeout} 会同时作用于连接与读取，无法区分
     * 「握手慢」与「响应慢」。第三方接口（如 ASSRT 字幕源）常见的情况是链路握手正常、
     * 但服务端出数据慢，此时连接超时可以短、读取超时必须长，避免误判为网络故障。
     *
     * @param connectTimeoutMs 连接（TCP 握手 + TLS）超时
     * @param readTimeoutMs    读取（等待响应体）超时
     */
    public static HttpRequest get(String url, int connectTimeoutMs, int readTimeoutMs) {
        HttpRequest req = HttpRequestPlus.get(url);
        config(req);
        req.setConnectionTimeout(connectTimeoutMs);
        req.setReadTimeout(readTimeoutMs);
        setProxy(req);
        return req;
    }

    public static HttpRequest put(String url) {
        HttpRequest req = HttpRequestPlus.put(url);
        config(req);
        setProxy(req);
        return req;
    }

    public static HttpRequest delete(String url) {
        HttpRequest req = HttpRequestPlus.delete(url);
        config(req);
        setProxy(req);
        return req;
    }

    /**
     * 设置代理
     *
     * @param req
     * @return
     */
    public static void setProxy(HttpRequest req) {
        setProxy(req, ConfigUtil.CONFIG);
    }

    /**
     * 设置代理
     *
     * @param req
     * @param config
     * @return
     */
    public static void setProxy(HttpRequest req, Config config) {
        String url = req.getUrl();
        Boolean proxy = config.getProxy();
        if (!proxy) {
            log.debug("代理未开启 {}", url);
            // 关闭代理时清除全局 Authenticator, 防止残留凭据发给任意要求认证的主机
            clearAuthenticator();
            return;
        }

        if (!isProxy(url)) {
            // 不进行代理
            return;
        }

        String proxyHost = config.getProxyHost();
        Integer proxyPort = config.getProxyPort();
        if (StrUtil.isBlank(proxyHost) || Objects.isNull(proxyPort)) {
            log.debug("代理参数不全 {}", url);
            return;
        }

        String proxyUsername = config.getProxyUsername();
        String proxyPassword = config.getProxyPassword();
        try {
            Proxy.Type proxyType = Objects.isNull(config.getProxyType())
                    ? Proxy.Type.HTTP
                    : config.getProxyType();
            req.setProxy(new Proxy(proxyType, new InetSocketAddress(proxyHost, proxyPort)));

            // 代理参数摘要, 变化时才重新设置 JVM 全局 Authenticator, 避免并发请求互覆盖
            String state = StrFormatter.format("{}:{}:{}:{}:{}", proxyType, proxyHost, proxyPort,
                    StrUtil.nullToEmpty(proxyUsername), StrUtil.nullToEmpty(proxyPassword));
            if (!state.equals(AUTHENTICATOR_STATE)) {
                Authenticator.setDefault(
                        new Authenticator() {
                            @Override
                            public PasswordAuthentication getPasswordAuthentication() {
                                // 凭据仅提供给配置的代理主机, 不匹配时不返回凭据
                                String requestingHost = getRequestingHost();
                                if (StrUtil.isNotBlank(requestingHost)
                                        && !requestingHost.equalsIgnoreCase(proxyHost)) {
                                    return null;
                                }
                                if (StrUtil.isAllNotBlank(proxyUsername, proxyPassword)) {
                                    return new PasswordAuthentication(proxyUsername, proxyPassword.toCharArray());
                                }
                                return null;
                            }
                        }
                );
                AUTHENTICATOR_STATE = state;
                log.debug("已设置全局代理 Authenticator {}:{}", proxyHost, proxyPort);
            }
            log.debug("使用代理 {} ({})", url, proxyType);
        } catch (Exception e) {
            log.error("设置代理出现问题 {}", url);
            log.error(e.getMessage(), e);
        }
    }

    /**
     * 清除全局 Authenticator, 仅在状态实际发生变化时执行一次
     */
    private static void clearAuthenticator() {
        if (!"off".equals(AUTHENTICATOR_STATE)) {
            Authenticator.setDefault(null);
            AUTHENTICATOR_STATE = "off";
            log.debug("已清除全局代理 Authenticator");
        }
    }

    public static String getUrl(HttpResponse response) {
        URL url = ((HttpConnection) ReflectUtil.getFieldValue(response, "httpConnection")).getUrl();
        return url.toString();
    }

    public static void assertStatus(HttpResponse response) {
        boolean ok = response.isOk();
        int status = response.getStatus();
        String url = getUrl(response);
        Assert.isTrue(ok, "url: {}, status: {}", url, status);
    }

    public static void assertXml(HttpResponse response) {
        String url = getUrl(response);
        String contentType = response.header(Header.CONTENT_TYPE);
        Assert.notBlank(contentType, "ContentType 为空, {}", url);

        boolean isXML = contentType.startsWith("application/xml") ||
                contentType.startsWith("application/rss+xml") ||
                contentType.startsWith("text/xml");

        Assert.isTrue(isXML, "非 XML 链接, {} {}", url, contentType);
    }

    /**
     * 是否代理
     *
     * @param url
     * @return
     */
    public static Boolean isProxy(String url) {
        String host = URLUtil.url(url).getHost();

        Config config = ConfigUtil.CONFIG;
        String proxyList = config.getProxyList();

        String key = StrFormatter.format("proxyList:{}", SecureUtil.md5(proxyList));

        List<String> split = CacheUtils.get(key);

        if (Objects.isNull(split)) {
            split = StrUtil.split(proxyList, "\n", true, true);
            CacheUtils.put(key, split, TimeUnit.MINUTES.toMillis(10));
        }

        if (split.isEmpty()) {
            return false;
        }

        if (split.contains(host)) {
            return true;
        }

        for (String s : split) {
            if (host.endsWith("." + s)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 执行请求并自动关闭响应，防止连接泄漏
     */
    public static <T> T thenClose(HttpRequest req, Function<HttpResponse, T> func) {
        try (HttpResponse res = req.execute()) {
            return func.apply(res);
        }
    }

    /**
     * 执行请求并自动关闭响应（无返回值）
     */
    public static void thenClose(HttpRequest req, Consumer<HttpResponse> consumer) {
        try (HttpResponse res = req.execute()) {
            consumer.accept(res);
        }
    }

}
