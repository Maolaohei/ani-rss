package ani.rss.util.other;

import ani.rss.auth.fun.IpWhitelist;
import ani.rss.entity.Config;
import ani.rss.entity.Global;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跟进上游 f5256f3ab：伪造 X-Forwarded-For 绕过 IP 白名单的回归测试。
 */
class AuthUtilClientIpTest {

    private Boolean originalIpWhitelist;
    private String originalIpWhitelistStr;
    private Boolean originalReverseProxyTrustIpListEnabled;
    private List<String> originalReverseProxyTrustIpList;

    @BeforeEach
    void setUp() {
        Config config = ConfigUtil.CONFIG;
        originalIpWhitelist = config.getIpWhitelist();
        originalIpWhitelistStr = config.getIpWhitelistStr();
        originalReverseProxyTrustIpListEnabled = config.getReverseProxyTrustIpListEnabled();
        originalReverseProxyTrustIpList = config.getReverseProxyTrustIpList();
    }

    @AfterEach
    void tearDown() {
        Config config = ConfigUtil.CONFIG;
        config.setIpWhitelist(originalIpWhitelist);
        config.setIpWhitelistStr(originalIpWhitelistStr);
        config.setReverseProxyTrustIpListEnabled(originalReverseProxyTrustIpListEnabled);
        config.setReverseProxyTrustIpList(originalReverseProxyTrustIpList);
        Global.REQUEST.remove();
    }

    @Test
    void spoofedLeftmostXffCannotBypassIpWhitelist() {
        Config config = ConfigUtil.CONFIG;
        config.setIpWhitelist(true);
        config.setIpWhitelistStr("192.168.1.0/24");
        config.setReverseProxyTrustIpListEnabled(true);
        config.setReverseProxyTrustIpList(List.of("172.17.0.10"));

        // 攻击者伪造最左端白名单 IP，受信任反代在右侧追加真实来源 10.0.83.90
        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.setRemoteAddr("172.17.0.10");
        spoofed.addHeader("X-Forwarded-For", "192.168.1.99, 10.0.83.90");
        Global.REQUEST.set(spoofed);

        assertEquals("10.0.83.90", AuthUtil.getIp());
        assertFalse(new IpWhitelist().apply(spoofed));

        // 真实内网客户端经受信任反代访问应正常放行
        MockHttpServletRequest legitimate = new MockHttpServletRequest();
        legitimate.setRemoteAddr("172.17.0.10");
        legitimate.addHeader("X-Forwarded-For", "192.168.1.99");
        Global.REQUEST.set(legitimate);

        assertEquals("192.168.1.99", AuthUtil.getIp());
        assertTrue(new IpWhitelist().apply(legitimate));
    }

    @Test
    void multiHopTrustedProxyStripsOnlyRightmostTrustedHops() {
        Config config = ConfigUtil.CONFIG;
        config.setReverseProxyTrustIpListEnabled(true);
        config.setReverseProxyTrustIpList(List.of("172.17.0.10", "172.17.0.11"));

        // 攻击者伪造白名单 IP 和信任代理 IP 在左侧，经两级受信任反代转发
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("172.17.0.10");
        req.addHeader("X-Forwarded-For", "192.168.1.99, 172.17.0.10, 203.0.113.5, 172.17.0.11");
        Global.REQUEST.set(req);

        assertEquals("203.0.113.5", AuthUtil.getIp());
    }

    @Test
    void multipleXffHeadersAreCombinedInOrder() {
        Config config = ConfigUtil.CONFIG;
        config.setReverseProxyTrustIpListEnabled(true);
        config.setReverseProxyTrustIpList(List.of("172.17.0.10"));

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("172.17.0.10");
        req.addHeader("X-Forwarded-For", "192.168.1.99");
        req.addHeader("X-Forwarded-For", "203.0.113.8");
        Global.REQUEST.set(req);

        assertEquals("203.0.113.8", AuthUtil.getIp());
    }

    @Test
    void untrustedRemoteOrDisabledProxyIgnoresXff() {
        Config config = ConfigUtil.CONFIG;
        config.setReverseProxyTrustIpListEnabled(true);
        config.setReverseProxyTrustIpList(List.of("172.17.0.10"));

        // 直连 IP 不在信任名单中，忽略 X-Forwarded-For
        MockHttpServletRequest untrusted = new MockHttpServletRequest();
        untrusted.setRemoteAddr("10.0.83.90");
        untrusted.addHeader("X-Forwarded-For", "192.168.1.99");
        Global.REQUEST.set(untrusted);
        assertEquals("10.0.83.90", AuthUtil.getIp());

        // 未启用信任反代，忽略 X-Forwarded-For
        config.setReverseProxyTrustIpListEnabled(false);
        MockHttpServletRequest disabled = new MockHttpServletRequest();
        disabled.setRemoteAddr("172.17.0.10");
        disabled.addHeader("X-Forwarded-For", "192.168.1.99");
        Global.REQUEST.set(disabled);
        assertEquals("172.17.0.10", AuthUtil.getIp());
    }

    @Test
    void malformedOrUnknownXffFailsClosed() {
        Config config = ConfigUtil.CONFIG;
        config.setIpWhitelist(true);
        config.setIpWhitelistStr("127.0.0.1\n192.168.1.0/24\n未知");
        config.setReverseProxyTrustIpListEnabled(true);
        config.setReverseProxyTrustIpList(List.of("127.0.0.1", "172.17.0.10"));

        // 遇到 unknown 时绝不向左继续读取客户端伪造项，也不回退到白名单代理 IP
        MockHttpServletRequest unknownTail = new MockHttpServletRequest();
        unknownTail.setRemoteAddr("127.0.0.1");
        unknownTail.addHeader("X-Forwarded-For", "192.168.1.99, unknown");
        Global.REQUEST.set(unknownTail);
        assertEquals("未知", AuthUtil.getIp());
        assertFalse(new IpWhitelist().apply(unknownTail));

        // 剥离右侧信任代理后遇到畸形项，同样 fail-closed
        MockHttpServletRequest malformedMid = new MockHttpServletRequest();
        malformedMid.setRemoteAddr("127.0.0.1");
        malformedMid.addHeader("X-Forwarded-For", "192.168.1.99, not-an-ip, 172.17.0.10");
        Global.REQUEST.set(malformedMid);
        assertEquals("未知", AuthUtil.getIp());
        assertFalse(new IpWhitelist().apply(malformedMid));
    }

    @Test
    void ipv4AndIpv6NormalizationAndCidrTrustProxyWork() {
        Config config = ConfigUtil.CONFIG;
        config.setIpWhitelist(true);
        config.setIpWhitelistStr("192.168.1.0/24\n0:0:0:0:0:0:0:1\n2001:0db8::1");
        config.setReverseProxyTrustIpListEnabled(true);
        config.setReverseProxyTrustIpList(List.of("::1", "172.17.0.0/16"));

        // 展开形式 IPv6 反代匹配压缩形式 ::1，IPv4-mapped IPv6 客户端规范化为 IPv4
        MockHttpServletRequest mappedIpv4 = new MockHttpServletRequest();
        mappedIpv4.setRemoteAddr("0:0:0:0:0:0:0:1");
        mappedIpv4.addHeader("X-Forwarded-For", "::ffff:192.168.1.50");
        Global.REQUEST.set(mappedIpv4);
        assertEquals("192.168.1.50", AuthUtil.getIp());
        assertTrue(new IpWhitelist().apply(mappedIpv4));

        // CIDR 反代 + 带方括号与端口的 IPv6
        MockHttpServletRequest bracketedIpv6 = new MockHttpServletRequest();
        bracketedIpv6.setRemoteAddr("172.17.0.25");
        bracketedIpv6.addHeader("X-Forwarded-For", "[2001:0DB8:0000::1]:54321");
        Global.REQUEST.set(bracketedIpv6);
        assertEquals("2001:db8:0:0:0:0:0:1", AuthUtil.getIp());
        assertTrue(new IpWhitelist().apply(bracketedIpv6));

        // 带端口的 IPv4
        assertEquals("192.168.1.50", AuthUtil.normalizeIp("192.168.1.50:8080"));
        // 拒绝简写 IPv4、域名和非法端口
        assertNull(AuthUtil.normalizeIp("127.1"));
        assertNull(AuthUtil.normalizeIp("localhost"));
        assertNull(AuthUtil.normalizeIp("192.168.1.1:99999"));
    }

    @Test
    void unresolvedProxyChainCannotMatchWhitelist() {
        Config config = ConfigUtil.CONFIG;
        config.setReverseProxyTrustIpListEnabled(true);
        config.setReverseProxyTrustIpList(List.of("172.17.0.10", "172.17.0.11"));
        config.setIpWhitelist(true);
        config.setIpWhitelistStr("172.17.0.0/16\n192.168.1.99\n未知");

        // 覆盖缺失、空白、空节点以及整条链只有代理的情况。
        for (String header : new String[]{null, "", "   ", ",", "192.168.1.99,",
                "192.168.1.99, , 172.17.0.11", "172.17.0.11"}) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setRemoteAddr("172.17.0.10");
            // 仅 null 表示缺失请求头，空字符串和空白值仍需参与测试。
            if (Objects.nonNull(header)) {
                request.addHeader("X-Forwarded-For", header);
            }
            Global.REQUEST.set(request);
            assertNull(AuthUtil.getClientIp());
            assertEquals("未知", AuthUtil.getIp());
            assertFalse(new IpWhitelist().apply(request));
        }
    }
}
