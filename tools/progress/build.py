"""从权威 Markdown 生成离线开发总览；--check 用于检查生成物是否过期。"""

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re

try:
    from documents import bundle_documents
except ModuleNotFoundError as error:
    raise SystemExit("缺少文档渲染依赖，请先运行：python -m pip install -r tools/progress/requirements.txt") from error

ROOT = Path(__file__).resolve().parents[2]
DOC = ROOT / "doc"
PLAN = DOC / "04-执行计划"
OUTPUT = PLAN / "开发总览.html"
SOURCES = {
    "baseline": PLAN / "4.1.3-业务规则代码对照与整改清单.md",
    "gaps": PLAN / "功能缺口与业务差异复核.md",
    "confirm": DOC / "05-决策与问题/第四阶段业务确认单.md",
    "comparison": PLAN / "新旧源码对照.md",
    "qa": PLAN / "功能交付统一验收清单.md",
    "scope": DOC / "01-业务需求/业务范围与功能全集.md",
    "ledger": PLAN / "功能台账.md",
    "route": PLAN / "后续开发执行路线.md",
    "questions": DOC / "05-决策与问题/未决事项登记.md",
    "guide": DOC / "03-研发规范/文档管理规范.md",
    "archive": DOC / "99-归档/归档索引.md",
}
# 99-归档 是历史快照：旧版正文、批次流水按当时目录保存，验证记录/项目审阅等
# 也大量引用合并前的文档路径。合并后这些相对链接必然失效，因此整个归档区只跳过
# 链接存在性校验；现行 doc 与根目录文档仍严格校验，归档文档本身仍打包进总览。
LINK_EXCLUDED = ("doc/99-归档/",)
STATES = {"未开始", "进行中", "局部实现", "已实现", "暂缓"}
VERIFY = {"未验证", "局部有证据", "已验证"}
ACCEPTANCE = {"未提请", "待验收", "已验收"}
COVERAGE = {"已覆盖", "部分覆盖", "缺失", "待核实", "本系统新增", "新增待做", "已确认不纳入"}
PHASE = re.compile(r"P[0-3](?:/P[0-3])*")
MATERIAL_STATES = {"待定位", "部分具备", "已齐备"}
QUESTION_STATES = {"待确认", "部分已确认", "已确认"}
# 分类与优先度口径见 doc/05-决策与问题/未决事项登记.md；枚举不合法即拒绝生成。
# 顺序即总览矩阵与筛选下拉的展示顺序；新增领域同时更新问题登记的领域表。
CATEGORIES = ["金额与结算", "审批与期间", "教务与排课", "学员与招生", "旧库迁移", "报表与导出", "平台与租户", "交付与运维"]
QUESTION_TYPES = {"规则口径", "证据缺失", "实现缺陷"}
IMPORTANCE = {"高", "中", "低"}
URGENCY = {"立即", "本阶段", "可后置"}


def priority(importance: str, urgency: str) -> str:
    """重要度与紧急度推导处理档位；规则只在这里定义一次。"""
    if importance == "高" and urgency == "立即":
        return "S"
    if importance == "高" or urgency == "立即":
        return "A"
    if importance == "低" and urgency == "可后置":
        return "C"
    return "B"


def cells(line):
    return [v.strip() for v in line.strip().strip("|").split("|")]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def short_name(value: str) -> str:
    """细项没有独立名称列；用首句作为展示名，避免把整段现状塞进标题。"""
    for mark in ("：", "；", "（", "，"):
        value = value.split(mark, 1)[0]
    return value.strip() or "未命名细项"


def parse_scope(text: str):
    """读取 287 个功能点，并校验 §1 统计、§2 小节计数与行数据一致。"""
    lines = text.splitlines()
    declared = {}
    for line in lines:
        match = re.match(r"^### 2\.\d+ (.+)（(\d+) 条）$", line)
        if match:
            name = match.group(1)
            require(name not in declared, f"范围小节重复：{name}")
            declared[name] = int(match.group(2))
    require(declared, "未读取到范围 §2 小节")

    scopes = {}
    section = ""
    section_rows = Counter()
    for line in lines:
        heading = re.match(r"^### 2\.\d+ (.+)（(\d+) 条）$", line)
        if heading:
            section = heading.group(1)
            continue
        if line.startswith("## ") or line.startswith("### "):
            section = ""
            continue
        if not re.match(r"^\| [A-Z]{1,2}\d{2}-\d{2} \|", line):
            continue
        row = cells(line)
        require(len(row) == 7, f"功能点列数错误：{row[0]}")
        code, name, status, phase, note, req, module = row
        require(code not in scopes, f"重复功能点编号：{code}")
        require(section in declared, f"功能点不在 §2 业务模块表内：{code}")
        require(status in COVERAGE, f"覆盖状态不合法：{code}/{status}")
        require(PHASE.fullmatch(phase), f"功能点阶段不合法：{code}/{phase}")
        require(note, f"功能点处置为空：{code}")
        require(req == "—" or re.fullmatch(r"REQ-[A-P]\d{2}(?:\.\d+)?", req), f"功能点 REQ 列不合法：{code}/{req}")
        require(module == "—" or re.fullmatch(r"F\d{2}", module), f"功能点模块列不合法：{code}/{module}")
        scopes[code] = dict(id=code, name=name, status=status, phase=phase, disposal=note, section=section, req=req, module=module)
        section_rows[section] += 1
    require(scopes, "未读取到功能点")
    require(section_rows == declared, f"范围 §2 小节计数不一致：{dict(section_rows)} != {declared}")

    status_table, phase_table, section_table = {}, {}, {}
    total = None
    for line in lines:
        row = cells(line)
        if len(row) != 2 or not row[1].strip("* ").isdigit():
            continue
        label = row[0].strip("* ").strip()
        value = int(row[1].strip("* "))
        if label == "合计":
            total = value
        elif label in COVERAGE:
            status_table[label] = value
        elif PHASE.fullmatch(label):
            phase_table[label] = value
        elif label in declared:
            section_table[label] = value
    require(total == len(scopes), f"范围合计与功能点数不一致：{total} != {len(scopes)}")
    status_actual = Counter(scope["status"] for scope in scopes.values())
    phase_actual = Counter(scope["phase"] for scope in scopes.values())
    require(dict(status_actual) == status_table, f"范围覆盖状态统计不一致：{dict(status_actual)} != {status_table}")
    require(dict(phase_actual) == phase_table, f"范围阶段统计不一致：{dict(phase_actual)} != {phase_table}")
    require(section_rows == section_table, f"范围业务模块统计不一致：{dict(section_rows)} != {section_table}")
    return scopes


def parse_modules(text: str):
    """严格读取 §2 四列模块行与 §4 三列后续范围行，缺列或编号重复即失败。"""
    section = 0
    modules = []
    seen = set()
    for line in text.splitlines():
        if re.match(r"^## 2\.", line):
            section = 2
        elif re.match(r"^## 4\.", line):
            section = 4
        elif line.startswith("## "):
            section = 0
        if not re.match(r"^\| F\d{2} ", line):
            continue
        row = cells(line)
        require(section in (2, 4), f"模块行不在模块台账或后续范围表：{row[0]}")
        if section == 2:
            require(len(row) == 4, f"模块列数错误：{row[0]}")
            head, implemented, gap, tasks = row
            evidence = "模块台账"
        else:
            require(len(row) == 3, f"后续范围列数错误：{row[0]}")
            head, implemented, gap = row
            tasks = "按路线展开"
            evidence = "后续范围"
        match = re.fullmatch(r"(F\d{2}) (.+)", head)
        require(match, f"模块行缺少 F 编号或标题：{head}")
        code, title = match.group(1), match.group(2)
        require(code not in seen, f"模块编号重复：{code}")
        seen.add(code)
        modules.append(dict(id=code, title=title, implemented=implemented, evidence=evidence, gap=gap, tasks=tasks))
    require(modules, "未读取到模块台账")
    return modules


def function_points(value: str, code: str):
    """功能点列可为“—”；否则必须是 A##-## 或带后缀细分。"""
    if value == "—":
        return []
    tokens = [token.strip() for token in re.split(r"[、,，]", value) if token.strip()]
    require(tokens, f"功能点格式为空：{code}")
    for token in tokens:
        require(re.fullmatch(r"[A-Z]{1,2}\d{2}-\d{2}(?:-\d{2})*", token), f"功能点编号格式错误：{code}/{token}")
    return tokens


def parse_questions(text: str):
    """同一文件读取 Q/C 正文、问题状态索引、BQ/DATA/TECH 清单。"""
    questions, decisions = {}, {}
    materials, bq, tech = [], set(), set()
    material_ids = set()
    in_index = False
    seen_index = False
    for line in text.splitlines():
        if line.startswith("## 问题状态索引"):
            in_index = True
            seen_index = True
            continue
        if in_index and line.startswith("## "):
            in_index = False
        row = cells(line)
        if row and re.fullmatch(r"Q\d+|C[1-6]", row[0]):
            if not seen_index:
                require(len(row) in (4, 5), f"问题正文列数错误：{row[0]}")
                require(row[0] not in questions, f"重复问题正文：{row[0]}")
                questions[row[0]] = dict(id=row[0], title=row[1], current="；".join(row[2:-1]), impact=row[-1])
            elif in_index:
                require(len(row) == 9, f"问题状态列数错误：{row[0]}")
                require(row[0] not in decisions, f"重复问题状态：{row[0]}")
                require(row[1] in CATEGORIES, f"问题领域不合法：{row[0]}/{row[1]}")
                require(row[2] in QUESTION_TYPES, f"问题类型不合法：{row[0]}/{row[2]}")
                require(row[3] in IMPORTANCE, f"问题重要度不合法：{row[0]}/{row[3]}")
                require(row[4] in URGENCY, f"问题紧急度不合法：{row[0]}/{row[4]}")
                require(row[5] in QUESTION_STATES, f"问题状态不合法：{row[0]}")
                decisions[row[0]] = dict(category=row[1], kind=row[2], importance=row[3], urgency=row[4],
                                         priority=priority(row[3], row[4]),
                                         state=row[5], owner=row[6], next=row[7], conclusion=row[8])
        if row and re.fullmatch(r"BQ-\d+", row[0]):
            require(len(row) == 3, f"BQ 列数错误：{row[0]}")
            require(row[0] not in bq, f"重复 BQ：{row[0]}")
            bq.add(row[0])
        if row and re.fullmatch(r"DATA-\d+", row[0]):
            require(len(row) == 6, f"DATA 列数错误：{row[0]}")
            require(row[3] in MATERIAL_STATES, f"资料状态不合法：{row[0]}/{row[3]}")
            require(row[0] not in material_ids, f"重复 DATA：{row[0]}")
            material_ids.add(row[0])
            materials.append(dict(id=row[0], title=row[1], purpose=row[2], state=row[3], gap=row[4], owner=row[5]))
        if row and re.fullmatch(r"TECH-\d+", row[0]):
            require(len(row) == 3, f"TECH 列数错误：{row[0]}")
            require(row[0] not in tech, f"重复 TECH：{row[0]}")
            tech.add(row[0])
    require(questions, "未读取到问题正文")
    require(decisions, "未读取到问题状态索引")
    require(set(questions) == set(decisions), "问题状态索引与 Q/C 正文不一致")
    known = set(questions) | bq | tech | material_ids
    return questions, decisions, materials, known


def parse_alignment(text, scopes, by_id, module_ids, extra):
    """校验 §4 编号对照：REQ/模块列指向真实能力行，§4.3 清单与台账额外 REQ 一致，§4.4 更正目标存在。"""
    lines = text.splitlines()
    bullets = []
    for line in lines:
        match = re.match(r'^- ([A-Z]{1,2}\d{2}-\d{2}(?:-\d{2})*) → ([A-Z]{1,2}\d{2}-\d{2})：', line)
        if match:
            bullets.append(match.groups())
    require(len(bullets) == 5, f'§4.4 更正文数量不符：{len(bullets)}')
    for old, new in bullets:
        require(old not in scopes, f'§4.4 已定义编号被当作自造编号：{old}')
        require(new in scopes, f'§4.4 更正目标不存在：{new}')
    listed = next((line for line in lines if line.startswith('- 清单（')), None)
    require(listed, '缺少 §4.3 无同名范围 REQ 清单')
    codes = set(re.findall(r'[A-P]\d{2}', listed))
    require(codes == extra, f'§4.3 清单与台账额外 REQ 不一致：{sorted(codes ^ extra)}')
    for code, scope in scopes.items():
        req = scope["req"]
        module = scope["module"]
        if code.startswith("EX"):
            expected = "REQ-B14" if code == "EX16-01" else "—"
            require(req == expected, f"EX 功能点 REQ 归属错误：{code}/{req}")
        elif req != "—":
            require(req == "REQ-" + code.split("-")[0], f"功能点 REQ 与范围同号规则不符：{code}/{req}")
        if req != "—":
            require(req in by_id, f"功能点 REQ 不存在于台账：{code}/{req}")
            require(module == by_id[req]["parent"], f"功能点模块与 REQ 父模块不一致：{code}/{module}")
        else:
            require(module == "—", f"无 REQ 的功能点模块列应为「—」：{code}")


def parse_qa(text, scopes, details):
    ledger = {item["id"] for item in details}
    extra = ledger - {point["req"] for point in scopes.values()}
    rows, records = {}, {}
    for line in text.splitlines():
        if line.startswith("| QA-"):
            record = cells(line)
            key = record[0]
            require(re.fullmatch(r"QA-\d{4,}", key) and key not in records and len(record) == 7
                    and all(v and v != "—" for v in record[1:6]), f"验收流水重复或不完整：{key}")
            records[key] = re.findall(r"[A-Z0-9.-]+", record[1])
    for line in text.splitlines():
        if not re.match(r"^\| (?:[A-Z]{1,2}\d|REQ-|SUP-|AI-)", line):
            continue
        values = cells(line)
        require(len(values) == 5, f"验收列数错误：{values[0]}")
        code, name, batch, result, ref = values
        require(code not in rows and (code in scopes or code in extra), f"验收编号重复或未知：{code}")
        point = scopes.get(code, dict(id=code, name=name, req=code, status="补充核对", phase="—"))
        require(name == point["name"], f"验收名称与全集不一致：{code}")
        require(re.fullmatch(r"4\.(?:[1-9]|1[012])", batch), f"验收批次错误：{code}")
        if point["status"] == "已确认不纳入":
            require(result == "不纳入", f"排除项状态不一致：{code}")
        elif result != "未测试":
            require(result in {"通过", "不通过", "待业务确认", "前置条件不足", "明确后置"}
                    and code in records.get(ref, []), f"验收结果或流水依据错误：{code}")
        rows[code] = dict(**point, batch=batch, result=result, ref=ref)
    missing = (set(scopes) | extra) - rows.keys()
    require(not missing, f"验收清单缺少编号：{sorted(missing)}")
    return list(rows.values())


def parse_gaps(text, scopes):
    result = {}
    for line in text.splitlines():
        if not re.match(r"^\| [A-Z]{1,2}\d{2}-", line):
            continue
        row = cells(line)
        require(len(row) == 5 and all(row), f"差异复核列不完整：{row[0]}")
        code, name, status, basis, action = row
        require(code in scopes and code not in result, f"差异编号错误：{code}")
        require(name == scopes[code]["name"], f"差异名称不一致：{code}")
        result[code] = dict(status=status, basis=basis, action=action)
    require(result.keys() == scopes.keys(), "差异复核未覆盖全部功能")
    return result


def parse_comparison(text, scopes):
    result = {}
    for line in text.splitlines():
        if not re.match(r"^\| [A-Z]{1,2}\d{2}-", line):
            continue
        row = cells(line)
        require(len(row) == 5 and all(row), f"源码对照列不完整：{row[0]}")
        code, level, old, new, note = row
        require(code in scopes and code not in result, f"源码对照编号错误：{code}")
        require(level in {"已读关键片段", "双侧静态比对", "旧侧待补证", "新侧未证实",
                          "平台或规划", "样本已对照", "单侧已确认"}, f"核对深度错误：{code}")
        if level in {"已读关键片段", "样本已对照", "双侧静态比对"}:
            require("—" not in (old, new), f"缺少双侧证据：{code}")
        if level in {"样本已对照", "单侧已确认"}:
            require(re.search(r"(QA|DEC)-\d+", note), f"缺少样本或决策依据：{code}")
        result[code] = dict(level=level, old=old, new=new, note=note)
    require(result.keys() == scopes.keys(), f"源码对照缺项：{sorted(scopes.keys() - result.keys())}")
    return result


def attach_work(text, baseline, qa, gaps):
    """只关联现有功能，保留规则和开发细项作为证据。"""
    points = {p["id"]: p for p in qa if p["id"] in gaps}
    rules = set(re.findall(r"^\| (R\d+) \|", baseline, re.M))
    seen = set()
    groups = []
    for line in text.splitlines():
        row = cells(line)
        if len(row) != 6 or row[1] not in {"4.2", "业务联测"}:
            continue
        title, stage, state, action, codes, refs = row
        require(state in {"已改待验", "部分已改", "需整改", "先验证", "待通道", "待样本", "已验证"}
                and title and action and codes and refs, f"整改行不完整：{title}")
        ids = [] if refs == "—" else refs.split()
        for key in ids:
            require(key in rules and key not in seen, f"整改规则重复或未知：{key}")
            seen.add(key)
        item = dict(title=title, stage=stage, state=state, action=action, refs=ids)
        groups.append(item)
        for code in codes.split():
            require(code in points and points[code]["result"] not in {"不纳入", "明确后置"},
                    f"整改引用无效或已排除：{code}")
            linked = points[code].setdefault("work", [])
            require(item not in linked, f"功能重复关联：{title}/{code}")
            linked.append(item)
    require(rules and rules == seen, f"整改规则未覆盖：{sorted(rules - seen)}")
    for code, point in points.items():
        state = point["result"]
        if state in {"不纳入", "明确后置", "通过", "不通过"}:
            point["focus"] = state
            continue
        work = point.get("work", [])
        point["focus"] = work_focus(work, gaps[code]["status"])
        point["stageFocus"] = {
            stage: work_focus([item for item in work if item["stage"] == stage], gaps[code]["status"])
            for stage in sorted({item["stage"] for item in work})
        }
    return groups


def work_focus(work, disposition):
    states = {item["state"] for item in work}
    if states & {"需整改", "部分已改"}:
        focus = "需补改"
    elif states & {"待样本", "待通道"}:
        focus = "待外部条件"
    elif "已改待验" in states:
        focus = "已改待验"
    else:
        focus = {"迁移阻塞": "待外部条件", "外部依赖": "待外部条件",
                 "规划待做": "规划待评估", "需校样": "需校样",
                 "待补旧证": "待补旧证"}.get(disposition, "按项复验") if not work else "先验证"
    return focus


def build_data():
    texts = {key: path.read_text(encoding="utf-8") for key, path in SOURCES.items()}
    scopes = parse_scope(texts["scope"])
    modules = parse_modules(texts["ledger"])
    module_ids = {module["id"] for module in modules}
    require(len(module_ids) == len(modules), "模块编号重复")

    details = []
    for line in texts["ledger"].splitlines():
        if not re.match(r"^\| (REQ-|SUP-|AI-)", line):
            continue
        row = cells(line)
        require(len(row) == 11, f"细项列数错误：{row[0]}")
        code, point, parent, state, verification, acceptance, current, gap, questions, materials, evidence = row
        require(re.fullmatch(r"(?:REQ-[A-P]\d+(?:\.\d+)*|SUP-\d+|AI-\d+)", code), f"细项编号格式错误：{code}")
        require(parent in module_ids, f"未知父模块：{code}/{parent}")
        require(state in STATES and verification in VERIFY and acceptance in ACCEPTANCE, f"状态不合法：{code}")
        require(verification != "已验证" or evidence != "—", f"已验证缺证据：{code}")
        require(acceptance != "已验收" or "验收" in evidence, f"已验收缺结论：{code}")
        tokens = function_points(point, code)
        for token in tokens:
            require(token in scopes, f"功能点编号未在功能点表定义：{code}/{token}")

        # 《业务范围与功能全集》第 2 节每行末两列给出对应 REQ 与模块；
        # 细项功能点列必须精确引用表内已定义编号（不接受自造子编号）。
        if code.startswith("REQ-"):
            exact = next((scopes[token] for token in tokens if token in scopes), None)
            if exact:
                name = exact["name"]
                phase = exact["phase"]
                section = exact["section"]
                note = exact["disposal"]
                coverage = exact["status"]
            else:
                name = short_name(current)
                phase = "未标注"
                section = "范围未收录具体功能点"
                note = "细项台账"
                coverage = ""
            if "." in code:
                name += " / " + short_name(current)
        else:
            name = short_name(current)
            phase = "支撑" if code.startswith("SUP-") else "未来"
            section = "工程与交付" if code.startswith("SUP-") else "未来 AI"
            note = ""
            coverage = ""
        details.append(dict(id=code, name=name, phase=phase, section=section, note=note, coverage=coverage,
                            function_point=point, parent=parent, state=state, verification=verification,
                            acceptance=acceptance, current=current, gap=gap, questions=questions,
                            materials=materials, evidence=evidence))
    ids = [detail["id"] for detail in details]
    require(len(ids) == len(set(ids)), "细项编号重复")
    by_id = {detail["id"]: detail for detail in details}
    for detail in details:
        if "." in detail["id"]:
            parent_id = detail["id"].rsplit(".", 1)[0]
            require(parent_id in by_id and by_id[parent_id]["parent"] == detail["parent"], f"子细项缺父项或跨模块：{detail['id']}")
    parents = {detail["parent"] for detail in details}
    require(module_ids == parents, f"模块与细项父模块不一致：模块多 {sorted(module_ids - parents)}，细项多 {sorted(parents - module_ids)}")

    extra = {detail["id"][4:].split(".")[0] for detail in details if detail["id"].startswith("REQ-")} - {code.split("-")[0] for code in scopes}
    parse_alignment(texts["scope"], scopes, by_id, module_ids, extra)

    questions, decisions, materials, known = parse_questions(texts["questions"])
    for detail in details:
        for ref in re.findall(r"(?:Q\d+|C[1-6]|BQ-\d+|DATA-\d+|TECH-\d+)", detail["questions"] + " " + detail["materials"]):
            require(ref in known, f"未知问题/材料：{detail['id']}/{ref}")

    tasks, gates = [], []
    for line in texts["route"].splitlines():
        row = cells(line)
        if row and re.match(r"REV-\d+ /", row[0]):
            require(len(row) == 4, f"路线任务列数错误：{row[0]}")
            head, scope, state, exit_condition = row
            parts = head.split(" / ")
            require(len(parts) == 2, f"路线任务缺少关口：{head}")
            tasks.append(dict(id=parts[0], gate=parts[1], scope=scope, state=state, exit=exit_condition))
        elif row and re.match(r"G\d+ ", row[0]) and len(row) >= 2:
            require(len(row) == 3, f"路线关口列数错误：{row[0]}")
            gates.append(dict(title=row[0], state=row[1], exit=row[2]))

    # 文件链接必须真实存在且留在仓库内；99-归档 是历史快照，只跳过存在性校验。
    for key, value in texts.items():
        relative_source = SOURCES[key].relative_to(ROOT).as_posix()
        if relative_source.startswith(LINK_EXCLUDED):
            continue
        clean = re.sub(r"\x60\x60\x60.*?\x60\x60\x60", "", value, flags=re.S)
        for target in re.findall(r"\[[^\]]*\]\(([^)]+)\)", clean):
            if target.startswith(("http:", "https:", "#", "mailto:")):
                continue
            path = (SOURCES[key].parent / target.split("#")[0]).resolve()
            require(path.is_relative_to(ROOT) and (path.exists() or path == OUTPUT), f"失效链接：{SOURCES[key].name} → {target}")

    fingerprint = hashlib.sha256("".join(texts.values()).encode()).hexdigest()[:16]
    task_ids = [task["id"] for task in tasks]
    require(tasks and gates and len(task_ids) == len(set(task_ids)), "路线任务为空或编号重复")
    require(len({gate["title"].split()[0] for gate in gates}) == len(gates), "路线关口编号重复")
    for module in modules:
        for task_id in re.findall(r"REV-\d+", module["tasks"]):
            require(task_id in task_ids, f"模块引用不存在的任务：{module['id']}/{task_id}")
    dates = re.findall(r"\| 更新日期 \| (\d{4}-\d{2}-\d{2}) \|", "\n".join(texts.values()))
    require(dates, "未找到更新日期")
    updated = max(dates)
    gaps = parse_gaps(texts["gaps"], scopes)
    qa = parse_qa(texts["qa"], scopes, details)
    work = attach_work(texts["route"], texts["baseline"], qa, gaps)
    return dict(gaps=gaps, work=work,
                comparison=parse_comparison(texts["comparison"], scopes),
                qa=qa, updated=updated, fingerprint=fingerprint, modules=modules, details=details,
                questions=[dict(**question, **decisions[code]) for code, question in questions.items()],
                categories=CATEGORIES, materials=materials, tasks=tasks, gates=gates,
                sources={key: Path(os.path.relpath(path, PLAN)).as_posix() for key, path in SOURCES.items()})


def check_source_locations(comparison):
    """仅在具备本机旧源码包时执行，常规文档生成不依赖旧库。"""
    legacy = ROOT / "参考资料/analysis-v2/src-utf8"
    require(legacy.is_dir(), "缺少旧系统源码包：参考资料/analysis-v2/src-utf8")
    cache = {}
    references = 0
    for code, item in comparison.items():
        for side in ("old", "new"):
            root = legacy if side == "old" else ROOT
            paths = re.findall(
                r"((?:TSchool_|backend/|frontend/)[\w./-]+\.(?:java|tsx|ts|sql))(?::([\d,]+))?",
                item[side],
            )
            if item["level"] in {"双侧静态比对", "已读关键片段"}:
                require(paths, f"{code} 缺少 {side} 源码路径")
            for name, numbers in paths:
                base = ROOT / "参考资料" if name == "TSchool_SQLServer.sql" else root
                path = (base / name).resolve()
                require(path.is_relative_to(base) and path.is_file(), f"{code} 文件不存在：{name}")
                if path not in cache:
                    cache[path] = path.read_bytes().splitlines()
                references += 1
                for number in numbers.split(",") if numbers else []:
                    require(number and 0 < int(number) <= len(cache[path]),
                            f"{code} 行号超出范围：{name}:{number}")
            if paths and side == "new":
                main = (ROOT / paths[0][0]).resolve()
                for number, statement in re.findall(r"(?:相关语句 |、)(\d+) ([^、；]+)", item[side]):
                    line = int(number)
                    require(0 < line <= len(cache[main]) and statement.encode() in cache[main][line - 1],
                            f"{code} 语句已变化：{main.name}:{line}")
    print(f"核对 {len(comparison)} 个功能点，{references} 处路径，{len(cache)} 个文件")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--check-sources", action="store_true", help="检查本机新旧源码路径、行号和标注语句")
    args = parser.parse_args()
    data = build_data()
    if args.check_sources:
        check_source_locations(data["comparison"])
        if not args.check:
            return
    documents, document_fingerprint = bundle_documents(ROOT, OUTPUT)
    data["documents"] = documents
    data["fingerprint"] = hashlib.sha256((data["fingerprint"] + document_fingerprint).encode()).hexdigest()[:16]
    template = Path(__file__).with_name("template.html").read_text(encoding="utf-8")
    payload = json.dumps(data, ensure_ascii=False).replace("<", "\\u003c").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    output = template.replace("__PROGRESS_DATA__", payload)
    if args.check:
        require(OUTPUT.exists() and OUTPUT.read_text(encoding="utf-8") == output, "开发总览已过期，请运行 python -X utf8 tools/progress/build.py")
    else:
        OUTPUT.write_text(output, encoding="utf-8", newline="\n")
    print(f"{'检查通过' if args.check else '已生成'}：{len(data['modules'])} 模块 / {len(data['details'])} 细项 / {len(data['questions'])} 问题 / {len(data['tasks'])} 任务 / {len(documents)} 份可阅读文档；指纹 {data['fingerprint']}")


if __name__ == "__main__":
    main()
