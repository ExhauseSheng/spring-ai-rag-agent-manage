-- M3：知识库级问答配置表（技术报告 §2 #23"MySQL 挂知识库记录"；功能设计 4.5 五项配置）
-- 每库一行，无行时读接口返回内置默认值（懒创建，PUT 时落行）。
CREATE TABLE kb_qa_config (
  kb_id BIGINT NOT NULL PRIMARY KEY,
  system_prompt TEXT NOT NULL,                    -- 系统提示词（默认模板见功能设计 4.5）
  top_n INT NOT NULL DEFAULT 5,                   -- 召回条数 TopN：1~20
  similarity_threshold DECIMAL(3,2) NOT NULL DEFAULT 0.50,  -- 相似度阈值：0~1 两位小数（召回测试同源）
  citation_enabled TINYINT NOT NULL DEFAULT 1,    -- 引用溯源开关：默认开，管理员可关（已拍板决策 1）
  refusal_enabled TINYINT NOT NULL DEFAULT 1,     -- 无依据拒答开关：P0 强制开，接口层拒绝改（已拍板决策 2）
  updated_by BIGINT,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
