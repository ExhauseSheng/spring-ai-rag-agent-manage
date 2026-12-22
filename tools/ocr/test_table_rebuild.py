# -*- coding: utf-8 -*-
"""v1 表格重建单测（不加载 Paddle）：正例 + 反例 + 标题行不吞数据。

Run: python tools/ocr/test_table_rebuild.py
"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import serve_ocr as s


def box(x, y, w=120, h=40):
    return [x, y, x + w, y + h]


def make(rows):
    texts, boxes = [], []
    y = 50
    for row in rows:
        x = 60
        for cell in row:
            texts.append(cell)
            boxes.append(box(x, y))
            x += 240
        y += 70
    return texts, boxes


class TableRebuildTest(unittest.TestCase):

    def test_three_column_grid_is_table(self):
        texts, boxes = make([["项目", "负责人", "状态"],
                             ["升级", "张三", "进行中"],
                             ["迁移", "李四", "已完成"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertTrue(is_table)
        self.assertIn("| 项目 | 负责人 | 状态 |", md)
        self.assertNotIn("升级", md.splitlines()[0])

    def test_title_row_is_heading_and_header_not_swallowed(self):
        texts, boxes = make([["费用明细表"],
                             ["项目", "负责人", "金额"],
                             ["升级", "张三", "12000"],
                             ["迁移", "李四", "8000"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertTrue(is_table)
        self.assertIn("### 费用明细表", md)
        self.assertIn("| 项目 | 负责人 | 金额 |", md)  # 表头仍是表头
        self.assertIn("| 升级 | 张三 | 12000 |", md)

    def test_two_column_directory_is_not_table(self):
        texts, boxes = make([["第一章", "第二章"],
                             ["1.1 安装", "2.1 配置"],
                             ["1.2 依赖", "2.2 启动"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)

    def test_form_label_value_is_not_table(self):
        texts, boxes = make([["姓名：", "张三"],
                             ["部门：", "技术部"],
                             ["工号：", "A-1024"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)

    def test_inconsistent_column_counts_is_not_table(self):
        texts, boxes = make([["a", "b", "c"],
                             ["d", "e"],
                             ["f", "g", "h"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)

    def test_single_row_is_not_table(self):
        texts, boxes = make([["a", "b", "c"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)

    def test_unstable_column_positions_is_not_table(self):
        texts = ["a", "b", "c", "d", "e", "f"]
        boxes = [box(60, 50), box(300, 50), box(540, 50),
                 box(260, 120), box(500, 120), box(760, 120),
                 box(60, 190), box(300, 190), box(540, 190)]
        texts = ["a", "b", "c", "d", "e", "f", "g", "h", "i"]
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)


if __name__ == "__main__":
    unittest.main(verbosity=2)