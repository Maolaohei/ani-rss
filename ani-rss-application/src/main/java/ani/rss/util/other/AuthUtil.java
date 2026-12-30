package ani.rss.util.other;

import ani.rss.annotation.Auth;
import ani.rss.auth.enums.AuthType;
import ani.rss.commons.CacheUtils;
import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.GsonStatic;
import ani.rss.entity.Config;
import ani.rss.entity.Global;
import ani.rss.entity.Login;
import ani.rss.entity.web.Result;
import ani.rss.entity.web.ResultCode;
import ani.rss.exception.ResultException;
import ani.rss.util.basic.CidrRangeChecker;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.lang.PatternPool;
import cn.hutool.core.net.NetUtil;
import cn.hutool.core.text.StrFormatter;
import cn.hutool.core.util.NumberUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.ReflectUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

import java.net.InetAddress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 鉴权工具
 */
@Slf4j
public class AuthUtil {
    private static final Map<String, Function<HttpServletRequest, Boolean>> MAP = new ConcurrentHashMap<>();

    static {
        resetKey();
    }

    /**
     * 刷新有效时间
     */
    public static void resetTime() {
        String key = CacheUtils.get("auth_key");
        if (StrUtil.isBlank(key)) {
            return;
        }
        Config config = ConfigUtil.CONFIG;
        Integer loginEffectiveHours = config.getLoginEffectiveHours();
        CacheUtils.put("auth_key", key, TimeUnit.HOURS.toMillis(loginEffectiveHours));
    }

    /**
     * 进程内随机密钥（不落盘、重启即失效），用于签发 token；
     * 旧实现把配置中的 uuid 直接作为 key，配置文件泄露即可离线伪造任意 token。
     */
    private static volatile String RANDOM_KEY = UUID.randomUUID().toString();

    /**
     * 刷新密钥
     */
    public static String resetKey() {
        Config config = ConfigUtil.CONFIG;

        // 登录有效时间/小时
        Integer loginEffectiveHours = config.getLoginEffectiveHours();
        Boolean multiLoginForbidden = config.getMultiLoginForbidden();

        String key;
        if (Boolean.TRUE.equals(multiLoginForbidden)) {
            // 禁止多端登录：每次登录签发新 key，旧 token 立即失效
            key = UUID.randomUUID().toString();
        } else {
            // 允许多端登录：共享进程内随机 key（重启后所有 token 失效，需重新登录）
            key = RANDOM_KEY;
        }
        CacheUtils.put("auth_key", key, TimeUnit.HOURS.toMillis(loginEffectiveHours));
        return key;
    }

    public static String getAuth(Login login) {
        String key = CacheUtils.get("auth_key");
        if (StrUtil.isBlank(key)) {
            key = resetKey();
        }
        login.setKey(key);
        return SecureUtil.sha256(GsonStatic.toJson(login));
    }

    public static Login getLogin() {
        Config config = ConfigUtil.CONFIG;
        Login login = ObjectUtil.clone(config.getLogin());
        if (config.getVerifyLoginIp()) {
            login.setIp(getIp());
        } else {
            login.setIp("");
        }
        return login;
    }

    /**
     * 保留原有日志、令牌签发和登录计数的 IP 格式，鉴权时使用 getClientIp()。
     */
    public static String getIp() {
        return StrUtil.blankToDefault(getClientIp(), "未知");
    }

    /**
     * 获取当前请求的客户端地址，无法确定来源时返回 null。
     */
    public static String getClientIp() {
        try {
            HttpServletRequest request = Global.REQUEST.get();
            if (Objects.isNull(request)) {
                return null;
            }
            Config config = ConfigUtil.CONFIG;
            return resolveClientIp(
                    request,
                    config.getReverseProxyTrustIpListEnabled(),
                    config.getReverseProxyTrustIpList()
            );
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.error(message, e);
        }
        return null;
    }

    /**
     * 解析客户端真实 IP：仅当直连来源在受信任反向代理列表中时，
     * 从右向左遍历 X-Forwarded-For 并仅剥离受信任代理节点，取第一个非受信任 IP。
     *
     * @param request                        HTTP 请求
     * @param reverseProxyTrustIpListEnabled 是否启用受信任反向代理
     * @param reverseProxyTrustIpList        受信任反向代理 IP 列表
     * @return 规范化后的客户端 IP，无法确定时返回 null
     */
    static String resolveClientIp(HttpServletRequest request,
                                  Boolean reverseProxyTrustIpListEnabled,
                                  List<String> reverseProxyTrustIpList) {
        String normalizedRemote = normalizeIp(request.getRemoteAddr());
        // 仅受信任的直连代理可以提供转发链，非法直连地址不参与鉴权。
        if (StrUtil.isBlank(normalizedRemote) || !Boolean.TRUE.equals(reverseProxyTrustIpListEnabled)
                || !isTrustedProxy(normalizedRemote, reverseProxyTrustIpList)) {
            return normalizedRemote;
        }

        // 收集所有 X-Forwarded-For 请求头（HTTP 规范允许多条同名头按顺序拼接）
        // https://developer.mozilla.org/zh-CN/docs/Web/HTTP/Reference/Headers/X-Forwarded-For
        List<String> hops = new ArrayList<>();
        Enumeration<String> headers = request.getHeaders("X-Forwarded-For");
        while (Objects.nonNull(headers) && headers.hasMoreElements()) {
            // 保留空项，防止跳过缺失的来源地址后继续采信左侧内容。
            Collections.addAll(hops, headers.nextElement().split(",", -1));
        }

        // 从右向左解析，仅剥离受信任代理，绝不信任客户端可伪造的最左项
        for (int i = hops.size() - 1; i >= 0; i--) {
            String candidate = normalizeIp(hops.get(i));
            if (StrUtil.isBlank(candidate)) {
                // 遇到畸形 IP 或 unknown 时立即停止（fail-closed），绝不继续向左读取
                return null;
            }
            if (isTrustedProxy(candidate, reverseProxyTrustIpList)) {
                continue;
            }
            return candidate;
        }

        // 缺失转发头或链中只有代理时，不能把代理当作客户端。
        return null;
    }

    /**
     * 判断规范化后的 IP 是否属于受信任反向代理列表（支持单个 IPv4/IPv6 及 IPv4 CIDR）
     */
    static boolean isTrustedProxy(String normalizedIp, List<String> reverseProxyTrustIpList) {
        if (StrUtil.isBlank(normalizedIp) || CollUtil.isEmpty(reverseProxyTrustIpList)) {
            return false;
        }
        for (String entry : reverseProxyTrustIpList) {
            String trimmed = StrUtil.trim(entry);
            if (StrUtil.isBlank(trimmed)) {
                continue;
            }
            if (CidrRangeChecker.CIDR_PATTERN.matcher(trimmed).matches()) {
                if (CidrRangeChecker.isIpInRange(normalizedIp, trimmed)) {
                    return true;
                }
                continue;
            }
            if (normalizedIp.equals(normalizeIp(trimmed))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 规范化 IP 字面量（基于 JDK InetAddress.ofLiteral，不触发 DNS 解析）
     *
     * @param raw 原始 IP 字符串
     * @return 规范化后的 IP，格式非法时返回 null
     */
    public static String normalizeIp(String raw) {
        String value = StrUtil.trim(raw);
        if (NetUtil.isUnknown(value)) {
            return null;
        }

        // 去除 [ipv6]:port、[ipv6] 或 ipv4:port 中的方括号与端口
        if (value.startsWith("[")) {
            int endIdx = value.indexOf(']');
            if (endIdx <= 1) {
                return null;
            }
            String remainder = value.substring(endIdx + 1);
            if (StrUtil.isNotEmpty(remainder) && (!remainder.startsWith(":") || !isValidPort(remainder.substring(1)))) {
                return null;
            }
            value = value.substring(1, endIdx);
        } else if (StrUtil.count(value, ':') == 1) {
            String portStr = StrUtil.subAfter(value, ':', false);
            if (!isValidPort(portStr)) {
                return null;
            }
            value = StrUtil.subBefore(value, ':', false);
        }

        // 非 IPv6 时使用标准 IPv4 正则校验，拒绝 127.1 等简写形式
        if (!value.contains(":") && !PatternPool.IPV4.matcher(value).matches()) {
            return null;
        }

        // 剥离可选的 IPv6 Zone ID（如 fe80::1%eth0）
        if (value.contains("%")) {
            value = StrUtil.subBefore(value, '%', false);
        }

        try {
            // IPv4-mapped IPv6（如 ::ffff:192.168.1.1）会自动转为标准 IPv4
            return InetAddress.ofLiteral(value).getHostAddress();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * 校验 IP 字面量附带的端口。
     */
    private static boolean isValidPort(String portStr) {
        return NumberUtil.isInteger(portStr) && NetUtil.isValidPort(Integer.parseInt(portStr));
    }

    /**
     * 鉴权检测
     *
     * @param request
     * @param auth
     * @return
     */
    public static Boolean test(HttpServletRequest request, Auth auth) {
        if (!auth.value()) {
            // 不进行校验
            return true;
        }
        for (AuthType type : auth.type()) {
            Boolean test = test(request, type);
            if (test) {
                return true;
            }
        }
        return false;
    }

    /**
     * 鉴权检测
     *
     * @param request
     * @param authType
     * @return
     */
    public static Boolean test(HttpServletRequest request, AuthType authType) {
        Class<? extends Function<HttpServletRequest, Boolean>> clazz = authType.getClazz();
        String name = clazz.getName();
        // computeIfAbsent 原子懒加载，避免并发下重复实例化
        return MAP.computeIfAbsent(name, k -> {
            Function<HttpServletRequest, Boolean> instance = ReflectUtil.newInstance(clazz);
            return instance;
        }).apply(request);
    }

    /**
     * 登录限流记录：失败计数 + 首次失败时间戳（固定窗口，1 天过期）
     */
    private static final class AttemptRecord {
        final AtomicInteger count = new AtomicInteger(0);
        final long firstFailAt = System.currentTimeMillis();
    }

    /**
     * 登录限流独立存储：不再与业务缓存共用 CacheUtils 实例，避免驱逐干扰与计数丢失
     */
    private static final ConcurrentHashMap<String, AttemptRecord> LOGIN_ATTEMPTS = new ConcurrentHashMap<>();

    /** 登录限流阈值：失败 30 次后限制登录 */
    private static final int LOGIN_ATTEMPT_LIMIT = 30;

    /** 登录限流窗口：从首次失败起 1 天，失败不刷新计时 */
    private static final long LOGIN_ATTEMPT_WINDOW_MS = TimeUnit.DAYS.toMillis(1);

    /** 登录限流 Map 容量上限：超过后清理过期项 */
    private static final int LOGIN_ATTEMPT_MAX_ENTRIES = 10000;

    /**
     * P1: 限流 Map 定时清扫（每 1h 清过期项）。此前仅靠"超容量才清 + 读时惰性删"，
     * 低频攻击 IP 的记录会常驻到容量上限；守护线程兜底回收，简单实现。
     */
    private static final ScheduledExecutorService LOGIN_ATTEMPT_CLEANER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "login-attempt-cleaner");
                t.setDaemon(true);
                return t;
            });

    static {
        LOGIN_ATTEMPT_CLEANER.scheduleAtFixedRate(() -> {
            try {
                long now = System.currentTimeMillis();
                LOGIN_ATTEMPTS.entrySet().removeIf(e -> now - e.getValue().firstFailAt >= LOGIN_ATTEMPT_WINDOW_MS);
            } catch (Exception e) {
                log.debug("清理登录限流记录失败: {}", ExceptionUtils.getMessage(e));
            }
        }, 1, 1, TimeUnit.HOURS);
    }

    /**
     * 限制尝试次数（仅服务 /login 流程）
     *
     * @param isAdd false=检查锁定状态（达到阈值抛 403）；true=记录一次失败
     */
    public static void limitLoginAttempts(Boolean isAdd) {
        Config config = ConfigUtil.CONFIG;
        boolean limitLoginAttempts = config.getLimitLoginAttempts();
        if (!limitLoginAttempts) {
            return;
        }
        // "未知" 也允许计数，避免无 IP 来源绕过限流
        String ip = AuthUtil.getIp();
        String key = "LimitLoginAttempts#" + ip;

        if (!Boolean.TRUE.equals(isAdd)) {
            // 检查锁定：达到阈值或仍在 1 天窗口内且计数已满则拒绝
            AttemptRecord record = LOGIN_ATTEMPTS.get(key);
            if (record == null) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - record.firstFailAt >= LOGIN_ATTEMPT_WINDOW_MS) {
                // 固定窗口已过，惰性清除
                LOGIN_ATTEMPTS.remove(key, record);
                return;
            }
            if (record.count.get() < LOGIN_ATTEMPT_LIMIT) {
                return;
            }
            log.debug("失败次数过多, 已限制登录 {}", ip);
            Result<Void> result = new Result<Void>()
                    .setMessage(StrFormatter.format("失败次数过多, 已限制登录 {}", ip))
                    .setCode(ResultCode.HTTP_FORBIDDEN);
            throw new ResultException(result);
        }

        // 记录一次失败：原子累加，首败写入时间戳
        Runnable cleanup = LOGIN_ATTEMPTS.size() > LOGIN_ATTEMPT_MAX_ENTRIES
                ? () -> LOGIN_ATTEMPTS.values().removeIf(r -> System.currentTimeMillis() - r.firstFailAt >= LOGIN_ATTEMPT_WINDOW_MS)
                : null;
        boolean[] thresholdReached = {false};
        LOGIN_ATTEMPTS.compute(key, (k, record) -> {
            if (record == null) {
                record = new AttemptRecord();
            }
            int count = record.count.incrementAndGet();
            if (count >= LOGIN_ATTEMPT_LIMIT) {
                thresholdReached[0] = true;
            }
            return record;
        });
        if (cleanup != null) {
            cleanup.run();
        }
        if (thresholdReached[0]) {
            log.warn("登录失败次数达到 {} 次, 已限制登录 1 天: {}", LOGIN_ATTEMPT_LIMIT, ip);
        }
    }

    /**
     * 清除指定 ip 的登录失败计数（登录成功后调用）
     *
     * @param ip 客户端 ip
     */
    public static void clearLoginAttempts(String ip) {
        LOGIN_ATTEMPTS.remove("LimitLoginAttempts#" + ip);
    }

}
