# TeraSchool

基于旧培训学校系统的业务升级与重新实现。Java/Spring Boot 模块化单体、PostgreSQL、React/TypeScript；以公有云 SaaS 为主，支持客户 Linux 独立部署，AI 当前只保留业务底座。

## 从这里查看项目

| 目的 | 入口 |
| --- | --- |
| 查当前进展、剩余工作与证据 | [开发总览（离线 HTML）](doc/04-执行计划/开发总览.html)、[功能细项追踪](doc/04-执行计划/功能细项追踪.md) |
| 查开发顺序与待确认事项 | [当前执行路线](doc/04-执行计划/后续开发执行路线.md)、[问题登记](doc/05-决策与问题/待确认问题登记.md) |
| 查项目边界和生效规则 | [项目基线](doc/00-项目基线/项目基线.md)、[业务规则与验收基线](doc/01-业务需求/业务规则与验收基线.md)、[技术决策](doc/05-决策与问题/技术决策记录.md) |
| 查开发规范、主题资料和项目历史 | [根协作规范](AGENT.md)、[文档导航](doc/文档导航.md)、[归档索引](doc/99-归档/归档索引.md) |

直接用浏览器打开 `doc/04-执行计划/开发总览.html`，可离线展开模块、筛选细项、查看路线、问题及资料缺口。文档链接默认进入排版阅读器，支持章节目录、正文内链和浏览器前进/后退。每批更新源文档后运行 `python -X utf8 tools/progress/build.py`，用 `python -X utf8 tools/progress/build.py --check` 检查同步；生成环境依赖见维护说明。

## 本地查看与验证

在 Windows 项目目录的 PowerShell 运行 `.\start-local.ps1`。前后端自动选择空闲端口，实际地址显示在启动窗口。退出使用 `.\stop-local.ps1` 或在启动窗口按 Ctrl+C。后端与前端日志实时打印在启动窗口，同一份写入 `.local\dev\`。当前默认 WSL PostgreSQL，本地查看的详细地址、工具、秘密位置与重启操作见[本地启动与演示验收](doc/03-研发规范/开发环境/本地启动与演示验收.md)。默认不停止共享 PostgreSQL，不重置手工数据。

### WSL 本地启动

在 WSL 的仓库目录运行 `bash ./start-local.sh`（默认 `start`）；也可显式执行 `start`、`prepare`、`status`、`stop`、`check`。随机端口、日志、Ctrl+C 和只停止本项目前后端的行为与 Windows 入口一致，不停止共享 PostgreSQL。

```bash
bash ./start-local.sh
bash ./start-local.sh status
bash ./start-local.sh stop
bash ./start-local.sh check
```

WSL 侧使用 Linux JDK 25（依次优先显式 `JAVA_HOME`、项目内 `.local/tools/jdk-25`、PATH 中的 `java`）和 Linux Node 24/Corepack（读取 `frontend/package.json` 固定的 `packageManager`）。不会使用 Windows AppData 中的 pnpm 代理。首次下载 Maven Wrapper 的 ZIP 发行包时，WSL 需有 `unzip`。

若 5432 的 `teraschool_dev` 已由原 Windows 工作区运行过，而当前 WSL 检出没有 `.local/dev` 状态，首次启动需显式导入原受限状态以复用同一数据库；导入只复制环境标识、登录/角色秘密和已知本地文件，不复制日志、缓存或构建产物，也不会修改源目录：

```bash
bash ./start-local.sh --import-state /mnt/d/TeraSchool/.local/dev
# 等价写法
bash ./start-local.sh start --import-state /mnt/d/TeraSchool/.local/dev
```

该导入仅用于已有数据库；全新数据库可直接使用默认新状态流程。`.local/dev` 仍为忽略目录，不应提交。

完整工程验证入口：

```powershell
python -X utf8 tools/engineering/verify.py
```

该脚本使用独立可销毁 PostgreSQL 容器，执行迁移、生成、后端测试与前端生成/检查/构建，需要已配置 JDK 25、pnpm、可用 Docker，以及按 `tools/progress/requirements.txt` 安装的 Python 文档生成依赖。验证入口也会检查开发总览同步状态。若当前服务占用原构建文件，应在隔离源码副本验证，具体操作见[工程工具与质量门禁](doc/03-研发规范/工程质量/工程工具与质量门禁.md)；不要为清理构建输出停止无关服务。

## 仓库职责

| 目录 | 内容 |
| --- | --- |
| backend | 模块化业务核心与 HTTP 组合入口 |
| frontend | 按业务 feature 组织的管理端 |
| contracts | 契约生成与表示约定 |
| tools | 开发、验证、迁移与运维工具；运行前阅读对应功能和交付限制 |
| doc | 范围、规则、设计、规范、计划、决策和验证证据 |
| 参考资料 | 旧系统只读证据，整体忽略，不进入 Git/构建 |
| .local | 本机配置、缓存及隔离验证产物，忽略目录，不提交秘密 |

GitLab 为主线，GitHub 为备用。已验证的 GitLab 环节和生产准备范围见[远程 CI 与生产首次初始化](doc/03-研发规范/交付/远程CI与生产初始化.md)。

文档使用稳定路径，版本仅在正文维护；日常升版无需改名或批量更新引用，具体见[文档管理规范](doc/03-研发规范/文档管理规范.md)。
