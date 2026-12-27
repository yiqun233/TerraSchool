# 本机独立验收环境

此入口在 Windows 上用 Docker PostgreSQL 18、JDK 25、Node 24 和项目现有前端依赖运行。数据来自合成种子。只用于本机验收，不使用真实收款、外发通知或个人资料。未接入开发环境的对象存储、邮件凭据或生产集成。

| 用途 | 地址或位置 |
| --- | --- |
| 租户端、学员和家长 | http://localhost:15174/ |
| 平台运营 | http://localhost:15174/platform.html |
| 后端 | http://127.0.0.1:18082 |
| PostgreSQL | Docker 随机本机端口，专库 teraschool_acceptance |
| 本机账号与随机密码 | .local/acceptance/accounts.txt，依次为岗位、登录名、密码 |
| 日志 | .local/acceptance 下的 build.log、web-build.log、server.log 和 web.log |

使用上述入口并核对“预览环境”和“独立验收机构”。开发端继续使用 127.0.0.1，验收端使用 localhost，避免同一主机名下的浏览器 Cookie 互相影响。不同岗位并排测试时使用不同浏览器配置文件。不要上传 .local 下的凭据、浏览器记录或运行配置。

## 在仓库根目录运行

首次使用或后端变更后，先构建再启动。启动在前台运行，关闭窗口前可在另一终端执行停止命令。已在运行时无需重复操作。

```powershell
python -B -X utf8 tools/dev/acceptance.py build
python -B -X utf8 tools/dev/acceptance.py start
```

停止服务并保留数据库容器和账号数据，等待原进程退出后可再次执行 start。

```powershell
python -B -X utf8 tools/dev/acceptance.py stop
```

仅前端改动时，停止后用 web 替代 build 再启动。启动会自动给全新空库装载合成数据，seed 命令也可单独执行。标记存在时不重置数据或恢复已经撤销的授权。不要用开发工具的 reset-demo 操作验收环境。数据库容器和 .local/acceptance/state.json 成对保留，丢失身份时先核对备份，工具不会接管外部数据库。

## 岗位与验收路径

| 登录名 | 初始范围及用途 |
| --- | --- |
| qa-org-admin | 总部和分校，机构管理模板另加授权管理，仅总部增加导出下载和客户回收策略权限。可上传人事附件，无下载权 |
| qa-principal | 自定义校长演示角色，跨校报表与审批 |
| qa-marketing、qa-consultant、qa-consultant-lead | 总部，市场与招生，课程顾问关联主管 |
| qa-front-desk、qa-academic | 总部，报名办理与教务 |
| qa-learning-advisor | 总部，学员档案读写限定本人名下两名合成学员 |
| qa-teacher | 总部，关联张老师及现有任教班级 |
| qa-finance | 总部和分校，财务模板 |
| qa-hr | 总部，人事与组织，另授人事附件下载权限 |
| qa-student、qa-guardian | 同一学员的本人及家长视角，核对课表 |
| local-admin、local-reader | 保留基础种子的跨校维护、总部只读账号，随机密码仅适用于本验收环境 |
| qa-ops | 独立平台账号，平台运营入口 |

10 种员工模板来自 StartingRoleTemplates.java。自定义校长范围与演示管理员额外授权仅用于验收，不能作为生产默认授权。角色模板更新后已有验收账号不会自动扩权。

## 工程回归

执行 python -B -X utf8 tools/engineering/verify.py --backend-only 将在独立源码快照和一次性数据库中执行后端验证。每轮的结果和报告位于 .local/engineering 下对应运行目录。验证成功后原子更新开发工具读取的 OpenAPI 生成物。完整前后端门禁可省略 --backend-only。常驻验收库不参与自动化测试。

执行 python -B -m unittest discover -s tools/dev -p "test_*.py" 和 python -B tools/verification/core-stack/process_tree_test.py 验证工具。WSL 开发入口可用 bash start-local.sh status；在 WSL 独立检出下使用，不混用 Windows 已启动服务的工作区记录。
