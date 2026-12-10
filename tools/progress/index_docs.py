"""从 doc 目录现状生成《文档导航》目录区与《归档索引》文件清单。

只重写标记区内的内容：导航第 1、2 节的人工判断与归档索引的人工判定表保持原样。
--check 只校验是否过期，不写文件，供 CI 使用。
"""

from __future__ import annotations

import argparse
import datetime
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DOC = ROOT / "doc"
NAV = DOC / "文档导航.md"
ARCHIVE = DOC / "99-归档"
ARCHIVE_INDEX = ARCHIVE / "归档索引.md"
NAV_BEGIN = "<!-- 目录自动生成：开始 -->"
NAV_END = "<!-- 目录自动生成：结束 -->"
ARCHIVE_BEGIN = "<!-- 归档清单自动生成：开始 -->"
ARCHIVE_END = "<!-- 归档清单自动生成：结束 -->"
SKIP = {"文档导航.md", "归档索引.md"}


def title_of(path: Path) -> str:
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.startswith("# "):
            return line[2:].strip()
    return path.stem


def row(path: Path, base: Path) -> str:
    return "| [" + title_of(path) + "](" + path.relative_to(base).as_posix() + ") |"


def nav_body() -> str:
    groups: dict[str, list[Path]] = {}
    for path in sorted(DOC.rglob("*")):
        if not path.is_file() or path.suffix not in {".md", ".html"}:
            continue
        rel = path.relative_to(DOC)
        if rel.parts[0] == "99-归档" or path.name in SKIP:
            continue
        groups.setdefault(rel.parent.as_posix(), []).append(path)
    blocks = []
    for key in sorted(groups, key=lambda k: (k != ".", k)):
        head = "### doc 根目录" if key == "." else "### " + key
        rows = [head, "", "| 文档 |", "| --- |"]
        rows += [row(p, DOC) for p in sorted(groups[key], key=title_of)]
        blocks.append("\n".join(rows))
    return "\n\n".join(blocks)


def archive_body() -> str:
    groups: dict[str, list[Path]] = {}
    for path in sorted(ARCHIVE.rglob("*")):
        if not path.is_file() or path.suffix not in {".md", ".html"}:
            continue
        rel = path.relative_to(ARCHIVE)
        if len(rel.parts) == 1 and path.name in SKIP:
            continue
        groups.setdefault(rel.parts[0] if len(rel.parts) > 1 else ".", []).append(path)
    blocks = []
    for key in sorted(groups, key=lambda k: (k != ".", k)):
        head = "### 归档根目录" if key == "." else "### " + key
        rows = [head, "", "| 文件 |", "| --- |"]
        rows += [row(p, ARCHIVE) for p in sorted(groups[key], key=title_of)]
        blocks.append("\n".join(rows))
    return "\n\n".join(blocks)


def replace_block(text: str, begin: str, end: str, body: str, where: Path) -> str:
    if begin not in text or end not in text:
        raise ValueError("缺少自动生成标记：" + str(where))
    pattern = re.compile("(?m)^" + re.escape(begin) + "$.*?^" + re.escape(end) + "$", re.S)
    return pattern.sub(lambda _: begin + "\n\n" + body + "\n\n" + end, text)


def stamp_date(text: str) -> str:
    today = datetime.date.today().isoformat()
    return re.sub(r"(?m)^\| 更新日期 \| \d{4}-\d{2}-\d{2} \|$", "| 更新日期 | " + today + " |", text, count=1)


def build() -> list[str]:
    changed = []
    nav = NAV.read_text(encoding="utf-8")
    new_nav = stamp_date(replace_block(nav, NAV_BEGIN, NAV_END, nav_body(), NAV))
    if new_nav != nav:
        NAV.write_text(new_nav, encoding="utf-8", newline="\n")
        changed.append(str(NAV.relative_to(ROOT)))
    index = ARCHIVE_INDEX.read_text(encoding="utf-8")
    new_index = stamp_date(replace_block(index, ARCHIVE_BEGIN, ARCHIVE_END, archive_body(), ARCHIVE_INDEX))
    if new_index != index:
        ARCHIVE_INDEX.write_text(new_index, encoding="utf-8", newline="\n")
        changed.append(str(ARCHIVE_INDEX.relative_to(ROOT)))
    return changed


def main() -> int:
    parser = argparse.ArgumentParser(description="生成文档导航目录与归档文件清单")
    parser.add_argument("--check", action="store_true", help="只检查是否过期")
    args = parser.parse_args()
    if args.check:
        before_nav = NAV.read_text(encoding="utf-8")
        before_index = ARCHIVE_INDEX.read_text(encoding="utf-8")
        build()
        stale = []
        if NAV.read_text(encoding="utf-8") != before_nav:
            stale.append(str(NAV.relative_to(ROOT)))
            NAV.write_text(before_nav, encoding="utf-8", newline="\n")
        if ARCHIVE_INDEX.read_text(encoding="utf-8") != before_index:
            stale.append(str(ARCHIVE_INDEX.relative_to(ROOT)))
            ARCHIVE_INDEX.write_text(before_index, encoding="utf-8", newline="\n")
        if stale:
            print("文档导航或归档索引已过期，请运行 python -X utf8 tools/progress/index_docs.py：" + "、".join(stale), file=sys.stderr)
            return 1
        print("文档导航与归档索引均为最新。")
        return 0
    changed = build()
    print("已更新：" + ("、".join(changed) if changed else "无需改动"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())