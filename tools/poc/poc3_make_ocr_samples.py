#!/usr/bin/env python
"""
POC-3 sample generator: 5 scan-like images + ground truth JSON.

Run:
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc3_make_ocr_samples.py

Outputs under %TEMP%/p1poc/ocr_samples (not in repo): page1..page5.png + ground_truth.json
Samples are synthetic (no real scanned PDFs were available); they include mild scan noise.
"""
import json
import os
import random

from PIL import Image, ImageDraw, ImageFilter, ImageFont

OUT = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\ocr_samples"
os.makedirs(OUT, exist_ok=True)
W, H = 1240, 1754
FONT_CN = r"C:\Windows\Fonts\msyh.ttc"
FONT_TITLE = r"C:\Windows\Fonts\simhei.ttf"


def canvas():
    img = Image.new("RGB", (W, H), (252, 251, 248))
    return img, ImageDraw.Draw(img)


def add_scan_noise(img):
    noise = Image.effect_noise((W, H), 8).convert("L")
    noise_rgb = Image.merge("RGB", (noise, noise, noise))
    img = Image.blend(img, noise_rgb, 0.05)
    return img.filter(ImageFilter.GaussianBlur(0.25))


def draw_lines(page, title, lines, font_size=30, top=110, leading=52):
    img, d = canvas()
    d.text((70, 55), title, font=ImageFont.truetype(FONT_TITLE, 40), fill=(20, 20, 20))
    font = ImageFont.truetype(FONT_CN, font_size)
    y = top
    for line in lines:
        d.text((80, y), line, font=font, fill=(20, 20, 20))
        y += leading
    img = add_scan_noise(img)
    img.save(os.path.join(OUT, page))


# Page 1: Chinese text
p1_title = "知识库系统安装说明"
p1_lines = [
    "1. 下载软件安装包并解压到指定目录。",
    "2. 配置 MySQL 数据库的连接地址与账号密码。",
    "3. 启动 Redis 服务并确认端口 6379 可用。",
    "4. 启动 Milvus 向量数据库并确认端口 19530 可用。",
    "5. 运行后端服务，默认监听端口 8088。",
    "6. 运行前端开发服务器，默认监听端口 5173。",
    "7. 打开浏览器访问系统并登录管理员账号。",
    "8. 在知识库管理中创建知识库并上传文档。",
    "9. 等待文档解析完成，检查分段与向量状态。",
    "10. 在召回测试页面输入问题并查看命中结果。",
    "11. 在问答页面验证引用来源与拒答策略。",
    "12. 在首页总览查看知识库、文档与问答统计。",
]
draw_lines("page1_cn.png", p1_title, p1_lines)

# Page 2: mixed Chinese / English
p2_title = "RAG Knowledge Base Guide"
p2_lines = [
    "Knowledge Base Retrieval Augmented Generation (RAG)",
    "第一步：在知识库管理页面创建新的知识库。",
    "Step 2: upload PDF, DOCX, TXT or Markdown documents.",
    "第三步：等待解析任务完成并检查解析状态。",
    "Step 4: open recall test and type a question.",
    "第五步：检查召回分数、文档名称与分段内容。",
    "Step 6: configure system prompt and top N in QA config.",
    "第七步：在问答页面确认引用编号与原文内容。",
    "Note: scanned PDF files require OCR before upload.",
    "提示：普通用户只能访问被授权的知识库。",
    "Admin can grant or revoke knowledge base access.",
    "管理员可以在用户管理中创建普通用户账号。",
]
draw_lines("page2_mixed.png", p2_title, p2_lines)

# Page 3: table
img, d = canvas()
d.text((70, 55), "项目费用明细表", font=ImageFont.truetype(FONT_TITLE, 40), fill=(20, 20, 20))
headers = ["项目", "负责人", "状态", "金额"]
rows = [
    ["知识库升级", "张三", "进行中", "12000"],
    ["数据迁移", "李四", "已完成", "8000"],
    ["接口联调", "王五", "待开始", "6000"],
    ["安全审计", "赵六", "进行中", "9000"],
]
x0, y0, col_w, row_h = 80, 160, 270, 90
font = ImageFont.truetype(FONT_CN, 30)
for r in range(len(rows) + 1):
    d.line([(x0, y0 + r * row_h), (x0 + 4 * col_w, y0 + r * row_h)], fill=(30, 30, 30), width=2)
for c in range(5):
    d.line([(x0 + c * col_w, y0), (x0 + c * col_w, y0 + (len(rows) + 1) * row_h)], fill=(30, 30, 30), width=2)
for r, row in enumerate([headers] + rows):
    for c, val in enumerate(row):
        bbox = d.textbbox((0, 0), val, font=font)
        tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
        d.text((x0 + c * col_w + (col_w - tw) / 2, y0 + r * row_h + (row_h - th) / 2), val, font=font, fill=(20, 20, 20))
img = add_scan_noise(img)
img.save(os.path.join(OUT, "page3_table.png"))

# Page 4: invoice-like
p4_title = "采购发票"
p4_lines = [
    "发票编号：INV-2026-001",
    "开票日期：2026-12-17",
    "供应商：某某科技有限公司",
    "项目：知识库平台年度服务",
    "数量：1",
    "单价：12000.00",
    "税额：1560.00",
    "价税合计：13560.00",
    "备注：本发票仅用于内部测试。",
]
draw_lines("page4_invoice.png", p4_title, p4_lines)

# Page 5: dense small text
p5_title = "运维检查清单"
p5_lines = [
    "检查 MySQL 服务状态与慢查询日志。",
    "检查 Redis 内存使用率与连接数。",
    "检查 Milvus 集合加载状态与索引健康。",
    "检查 Ollama 模型列表与显存占用。",
    "检查后端端口 8088 与前端端口 5173。",
    "检查 Flyway 迁移版本是否为最新的 V6。",
    "检查磁盘剩余空间是否大于百分之十。",
    "检查备份任务是否在最近二十四小时执行。",
    "检查审计日志是否记录批量删除操作。",
    "检查问答接口 P95 延迟是否低于五秒。",
    "检查向量补刷任务是否有待处理分段。",
    "检查解析任务失败率是否低于百分之一。",
    "检查登录限流与验证码接口是否正常。",
    "检查普通用户是否只能访问授权知识库。",
    "检查管理员是否可以创建与停用账号。",
    "Check RAG answer citations and refusal policy.",
    "Check document upload size limit is 50 MB.",
    "Check maximum files per upload is 10.",
    "Check vector dimension is 1024.",
    "Check collection name is kb_chunks.",
]
draw_lines("page5_dense.png", p5_title, p5_lines, font_size=24, top=100, leading=58)

gt = {
    "page1_cn.png": {"type": "text", "text": p1_title + "\n" + "\n".join(p1_lines)},
    "page2_mixed.png": {"type": "text", "text": p2_title + "\n" + "\n".join(p2_lines)},
    "page3_table.png": {"type": "table", "headers": headers, "rows": rows,
                        "text": "\n".join([" | ".join(headers)] + [" | ".join(r) for r in rows])},
    "page4_invoice.png": {"type": "text", "text": p4_title + "\n" + "\n".join(p4_lines)},
    "page5_dense.png": {"type": "text", "text": p5_title + "\n" + "\n".join(p5_lines)},
}
with open(os.path.join(OUT, "ground_truth.json"), "w", encoding="utf-8") as f:
    json.dump(gt, f, ensure_ascii=False, indent=2)
print("WROTE", OUT)