package ani.rss.handle;

import ani.rss.commons.FileUtils;
import ani.rss.commons.GsonStatic;

import java.io.File;

/**
 * JSON 文件写入器，复用公共原子落盘（按路径加锁、唯一临时文件、fsync、原子替换）。
 */
public class JsonWriter {

    private final File jsonFile;

    private JsonWriter(File jsonFile) {
        this.jsonFile = jsonFile;
    }

    public static JsonWriter getInstance(File jsonFile) {
        return new JsonWriter(jsonFile);
    }

    public void writer(Object object) {
        FileUtils.writeStringAtomically(jsonFile, GsonStatic.toJson(object));
    }
}
