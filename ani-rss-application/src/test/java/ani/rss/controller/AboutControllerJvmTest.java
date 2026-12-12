package ani.rss.controller;

import ani.rss.entity.JvmInfo;
import ani.rss.entity.web.Result;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AboutControllerJvmTest {

    @Test
    void jvm_returns_runtime_information() {
        Result<JvmInfo> result = new AboutController().jvm();
        JvmInfo info = result.getData();

        assertNotNull(info);
        assertFalse(info.getJavaVersion().isBlank());
        assertNotNull(info.getHeapUsed());
        assertNotNull(info.getHeapMax());
        assertNotNull(info.getThreadCount());
        assertNotNull(info.getGcList());
    }

    @Test
    void sanitizeJvmArg_masks_sensitive_values() {
        assertEquals("-Ddb.password=******", AboutController.sanitizeJvmArg("-Ddb.password=secret"));
        assertEquals("-Dapi.token=******", AboutController.sanitizeJvmArg("-Dapi.token=abc"));
        assertEquals("-Xmx1g", AboutController.sanitizeJvmArg("-Xmx1g"));
        assertEquals("", AboutController.sanitizeJvmArg(null));
        assertTrue(AboutController.sanitizeJvmArg("-Dfoo=bar").contains("bar"));
    }
}
