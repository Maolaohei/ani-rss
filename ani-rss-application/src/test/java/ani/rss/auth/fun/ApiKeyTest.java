package ani.rss.auth.fun;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiKeyTest {

    @Test
    void secureEquals_accepts_same_key() {
        assertTrue(ApiKey.secureEquals("admin-key", "admin-key"));
        assertTrue(ApiKey.secureEquals("中文密钥", "中文密钥"));
    }

    @Test
    void secureEquals_rejects_different_or_blank_key() {
        assertFalse(ApiKey.secureEquals("admin-key", "admin-keY"));
        assertFalse(ApiKey.secureEquals("", ""));
        assertFalse(ApiKey.secureEquals(null, "x"));
        assertFalse(ApiKey.secureEquals("x", null));
    }
}
