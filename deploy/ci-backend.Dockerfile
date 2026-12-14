# CI 后端验证镜像（GitLab docker executor 用）。
# 基于 Playwright 官方 Java 镜像：自带 JDK 25、Maven 3.9、unzip 与 /ms-playwright 浏览器
# （必须与 backend/applications/server/pom.xml 的 playwright 版本一致），
# 只补 CI 脚本要用的 psql（建角色）与 python3（抽取自检）。
# 此前每个 job 都 apt-get（job 646 实测 642s），且 maven 镜像缺浏览器系统库，
# 导致 PDF 相关测试在 CI 上批量失败。
#
# 构建（Runner 与构建机同机，pull_policy=if-not-present，只在本机使用）：
#   docker build -f deploy/ci-backend.Dockerfile -t teraschool-ci-backend:1 .
# 升级 Playwright 时同步改 ARG 与 .gitlab-ci.yml 里 backend 的 image 标签。
ARG PLAYWRIGHT_IMAGE=mcr.microsoft.com/playwright/java:v1.64.0-noble
FROM ${PLAYWRIGHT_IMAGE}

RUN sed -i 's|http://archive.ubuntu.com|https://mirrors.aliyun.com|g; s|http://security.ubuntu.com|https://mirrors.aliyun.com|g' /etc/apt/sources.list.d/ubuntu.sources \
 && apt-get update \
 && apt-get install -y --no-install-recommends postgresql-client python3 \
 && rm -rf /var/lib/apt/lists/*

ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright
