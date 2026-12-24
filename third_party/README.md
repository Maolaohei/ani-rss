# 随仓库分发的第三方 Maven 制品

`mvn-repo/` 是按标准 Maven 仓库目录布局保存的不可变依赖，供构建时以 `file://` 仓库解析，不依赖会下线或 force-push 的远端 `mvn-repo` 分支。根目录 `.gitattributes` 对 `third_party/mvn-repo/**` 设置 `-text`，避免 Windows 换行转换破坏原始字节与 SHA-1。

## ebml-reader 1.0.1

- 坐标：`ebml.reader:ebml-reader:1.0.1`
- 原始项目：`https://github.com/wushuo894/EBMLReader`（原 `mvn-repo` 分支当前返回 404）
- 来源：fork 开发机 `~/.m2/repository` 中此前从该项目原始 `ebml-reader` 仓库下载并缓存的 POM 与 JAR，未重新编译或修改字节
- JAR SHA-1：`da3a03f31b8f43effa0024473f8d78ea9e82ea04`
- POM SHA-1：`e0e655cb26dd8dfecaeac3d88dc5dc14a5221db8`
- 完整性：JAR 通过 ZIP 完整性检查，SHA-1 与原缓存 `.sha1` 文件一致

用途：`PlayController.getSubtitlesByVideo` 通过 `com.matthewn4444.ebml.EBMLReader` 读取内嵌字幕。升级依赖前请先用新版本替换本目录中的制品、校验和与上述记录。
