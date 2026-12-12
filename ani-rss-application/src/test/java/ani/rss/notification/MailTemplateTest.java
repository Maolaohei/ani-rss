package ani.rss.notification;

import ani.rss.util.other.TemplateUtil;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MailTemplateTest {

    @Test
    void mail_template_renders_content_and_cover() {
        String html = TemplateUtil.render("mail.html", Map.of(
                "render", "<p>测试通知</p>",
                "image", "https://example.com/cover.jpg",
                "mailImage", true
        ));

        assertTrue(html.contains("测试通知"));
        assertTrue(html.contains("https://example.com/cover.jpg"));
        assertFalse(html.contains("th:if"));
        assertFalse(html.contains("th:utext"));
    }
}
