#!/bin/bash

# 定义颜色代码
RED='\033[0;31m'
GREEN='\033[0;32m'
NC='\033[0m'

# 旧 macOS app 模板仓库已迁移为独立桌面端，不再提供 app bundle；
# Release 只上传 jar 与 Windows exe，因此这里仅启用 windows profile。
mvn -B package \
    -DskipTests \
    -P windows \
    --file pom.xml

if [ $? -eq 1 ]; then
  echo -e "${RED}jar编译失败${NC}"
  exit 1
fi

echo -e "${GREEN}jar编译完成${NC}"
