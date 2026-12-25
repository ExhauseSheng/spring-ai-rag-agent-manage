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

    # --- v1.1 两列表格：正例（断言到具体单元格，不只 table=true） ---------------
    def test_two_column_amount_table_is_table(self):
        texts, boxes = make([["项目", "金额"],
                             ["知识库升级", "12000"],
                             ["数据迁移", "8000"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertTrue(is_table)
        self.assertIn("| 项目 | 金额 |", md)
        self.assertIn("| 知识库升级 | 12000 |", md)
        self.assertIn("| 数据迁移 | 8000 |", md)

    def test_two_column_parameter_units_is_table(self):
        texts, boxes = make([["参数", "值"],
                             ["电压", "3.3V"],
                             ["电流", "1.2A"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertTrue(is_table)
        self.assertIn("| 参数 | 值 |", md)
        self.assertIn("| 电压 | 3.3V |", md)
        self.assertIn("| 电流 | 1.2A |", md)

    def test_two_column_name_quantity_is_table(self):
        texts, boxes = make([["名称", "数量"],
                             ["螺丝", "120"],
                             ["垫片", "80"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertTrue(is_table)
        self.assertIn("| 名称 | 数量 |", md)
        self.assertIn("| 螺丝 | 120 |", md)
        self.assertIn("| 垫片 | 80 |", md)

    def test_two_column_two_rows_is_table(self):
        """行数=2（表头+1 数据行）是卡里的下界，必须判表格。"""
        texts, boxes = make([["项目", "单价"],
                             ["升级", "12000"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertTrue(is_table)
        self.assertIn("| 项目 | 单价 |", md)
        self.assertIn("| 升级 | 12000 |", md)

    def test_two_column_table_with_title_row(self):
        texts, boxes = make([["费用明细表"],
                             ["项目", "金额"],
                             ["升级", "8000"],
                             ["迁移", "6000"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertTrue(is_table)
        self.assertIn("### 费用明细表", md)
        self.assertIn("| 升级 | 8000 |", md)
        self.assertIn("| 迁移 | 6000 |", md)

    def test_two_column_text_values_is_not_table(self):
        """右列纯文本（项目|负责人）：表头词表不参与放行，宁缺勿错降级。"""
        texts, boxes = make([["项目", "负责人"],
                             ["升级", "张三"],
                             ["迁移", "李四"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)
        self.assertIn("升级", text)

    # --- v1.1 两列表格：反例（必须仍判 table=false，内容是普通文本） -----------
    def test_single_column_list_is_not_table(self):
        texts, boxes = make([["第一项"], ["第二项"], ["第三项"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)
        self.assertIn("第二项", text)

    def test_paragraph_lines_are_not_table(self):
        texts, boxes = make([["下载软件安装包并解压到指定目录。", "完成"],
                             ["配置数据库连接地址与账号密码。", "完成"],
                             ["启动缓存服务并确认端口可用。", "完成"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)
        self.assertIn("下载软件安装包并解压到指定目录。", text)

    def test_two_column_single_row_is_not_table(self):
        texts, boxes = make([["项目", "金额"]])
        _, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)

    def test_two_column_jitter_is_not_table(self):
        """两列但列中心跨行抖 340px（>12% 页宽），按“列边界抖动”降级。"""
        texts = ["项目", "金额", "升级", "12000", "迁移", "8000"]
        boxes = [box(60, 50), box(300, 50),
                 box(400, 120), box(640, 120),
                 box(400, 190), box(640, 190)]
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)

    def test_two_column_toc_with_page_numbers_is_not_table(self):
        """目录带页码：右列是值，但首行也带页码 → 不是表头，保守降级。"""
        texts, boxes = make([["第一章 概述", "12"],
                             ["第二章 安装", "34"],
                             ["第三章 配置", "56"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)
        self.assertIn("第二章 安装", text)

    def test_two_column_key_value_without_header_is_not_table(self):
        """无表头的 key-value 清单（右列文本）仍降级。"""
        texts, boxes = make([["服务器", "阿里云"],
                             ["数据库", "MySQL"],
                             ["缓存", "Redis"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)

    def test_two_column_colonless_form_is_not_table(self):
        """组长裁定反例：不带冒号的表单页（姓名|张三 这种）必须 table=false。

        首行命中表头词也不行——表头词表不得作为跳过值比例判定的通行证。
        """
        texts, boxes = make([["姓名", "张三"],
                             ["部门", "技术部"],
                             ["电话", "12345"],
                             ["地址", "杭州"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)
        self.assertIn("技术部", text)

    def test_two_column_right_cell_sentence_is_not_table(self):
        """任一右格含句末标点（。；！？）直接降级（句子不是单元格值）。"""
        texts, boxes = make([["项目", "结果"],
                             ["升级", "已完成。"],
                             ["迁移", "待处理；"]])
        text, md, is_table = s.build_output(texts, boxes, 1200, 700)
        self.assertFalse(is_table)
        self.assertEqual(md, text)


if __name__ == "__main__":
    unittest.main(verbosity=2)