#!/usr/bin/env python3
"""Fill the retained competition Word form from the public text draft."""

import argparse
from copy import deepcopy
from pathlib import Path
import re

from docx import Document
from docx.text.paragraph import Paragraph


def section(markdown, heading):
    return re.search(rf"^#{{3,4}} {heading}[^\n]*\n(.*?)(?=^#{{2,4}} |\Z)",
                     markdown, re.MULTILINE | re.DOTALL).group(1).strip()


def plain(text):
    text = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", text)
    return text.replace("**", "").replace("`", "")


def paragraphs(text):
    return [plain(block) for block in re.split(r"\n\s*\n", text.strip()) if block]


def replace(paragraph, text):
    runs = paragraph.runs
    if runs:
        runs[0].text = text
        for run in runs[1:]:
            run.text = ""
    else:
        paragraph.add_run(text)


def clone_after(anchor, pattern, text):
    node = deepcopy(pattern._p)
    anchor._p.addnext(node)
    result = Paragraph(node, anchor._parent)
    replace(result, text)
    return result


def replace_lines(template_paragraphs, lines):
    if len(template_paragraphs) != len(lines):
        raise ValueError("模板与底稿的正文段落数不匹配")
    for paragraph, content in zip(template_paragraphs, lines):
        replace(paragraph, content)


def check_length(label, lines, limit=None):
    size = sum(len(re.sub(r"\s", "", line)) for line in lines)
    if limit is not None and size > limit:
        raise ValueError(f"{label}超出模板上限（{size}/{limit}）")
    print(f"{label} {size}" + (f"/{limit} 字" if limit else " 字（模板未标上限）"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--template", type=Path, required=True)
    parser.add_argument("--draft", type=Path,
                        default=Path(__file__).resolve().parents[1] / "docs/初赛材料_填写稿_20261207.md")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.output.resolve() == args.template.resolve() or args.output.exists():
        parser.error("输出必须是全新的文件")
    markdown = args.draft.read_text(encoding="utf-8")
    doc = Document(args.template)
    table = doc.tables[0]
    labels = tuple(table.rows[i].cells[0].text for i in range(7, 16))
    expected = ("团队合照", "参赛作品简介", "赛题", "作品名称", "应用领域", "应用技术",
                "作品介绍", "技术方案介绍", "作品展示")
    if labels != expected:
        parser.error("所选 Word 文件的栏目不符合初赛表")

    application = paragraphs(section(markdown, "应用技术"))
    background = paragraphs(section(markdown, "1、方案的背景和价值"))
    contribution = paragraphs(section(markdown, "2、华为云产品的使用价值"))
    overview = paragraphs(section(markdown, "1、整体技术方案介绍"))
    modules_raw, code, _ = re.split(r"```(?:javascript)?", section(markdown, "2、关键技术模块介绍"))
    modules = paragraphs(modules_raw)
    code_lines = code.strip("\n").splitlines()
    effect_raw = section(markdown, "3、方案最终达到的效果")
    score_rows = [
        [plain(item.strip()) for item in line.strip("|").split("|")]
        for line in effect_raw.splitlines()
        if line.startswith("|") and not line.startswith("| ---")
    ]
    effect = paragraphs("\n".join(line for line in effect_raw.splitlines() if not line.startswith("|")))
    showcase = paragraphs(section(markdown, "作品展示"))

    for label, lines, limit in (
        ("应用技术", application, None), ("背景和价值", background, 500),
        ("华为云产品的使用价值", contribution, 1000),
        ("整体技术方案", overview, None),
        ("关键技术模块", modules + code_lines, None),
        ("量化指标", effect + ["".join(row) for row in score_rows], None),
        ("作品展示", showcase, None),
    ):
        check_length(label, lines, limit)

    replace(table.cell(7, 1).paragraphs[0], "【待补：团队合照】")
    replace(table.cell(11, 1).paragraphs[0], plain(section(markdown, "应用领域")))
    replace_lines(table.cell(12, 1).paragraphs, application)

    intro = table.cell(13, 1).paragraphs
    replace_lines(intro[1:5], background)
    replace_lines(intro[6:12], contribution)

    tech_cell = table.cell(14, 1)
    tech = tech_cell.paragraphs
    replace_lines(tech[1:4], overview)
    replace(tech[5], modules[0])
    replace_lines(tech[28:31], modules[1:4])
    # Move the source's heading and code styles to the newly added fusion module.
    anchor = clone_after(tech[30], tech[30], modules[4])
    anchor = clone_after(anchor, tech[6], modules[5])
    anchor.paragraph_format.keep_with_next = True
    for line in code_lines:
        anchor = clone_after(anchor, tech[7], line)
    for old in tech[6:28]:
        old._p.getparent().remove(old._p)

    if len(score_rows) != 4 or any(len(row) != 3 for row in score_rows):
        raise ValueError("消融表应有表头和三行、每行三列")
    scores = tech_cell.add_table(rows=len(score_rows), cols=3)
    scores.style = "Table Grid"
    for ri, data in enumerate(score_rows):
        for ci, content in enumerate(data):
            cell_p = scores.cell(ri, ci).paragraphs[0]
            cell_p.style = tech[32].style
            cell_p.add_run(content).bold = ri == 0
    tech[31]._p.addnext(scores._tbl)
    tech_cell.paragraphs[-1]._p.getparent().remove(tech_cell.paragraphs[-1]._p)
    for paragraph, content in zip(tech[32:40], effect):
        replace(paragraph, content)
    for paragraph in tech[32 + len(effect):40]:
        paragraph._p.getparent().remove(paragraph._p)
    replace_lines(table.cell(15, 1).paragraphs, showcase)

    with args.output.open("xb") as output:
        doc.save(output)
    if not Document(args.output).tables:
        raise ValueError("输出未通过 Word 文档结构检查")


if __name__ == "__main__":
    main()
