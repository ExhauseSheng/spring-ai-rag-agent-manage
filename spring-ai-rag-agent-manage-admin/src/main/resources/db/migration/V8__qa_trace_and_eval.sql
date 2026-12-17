-- P1.1 G4 检索评测集 + G11a 检索 trace（V8，单文件）
-- 说明：计数字段 total/current/size 由 Java 侧 int 出参；此处只建表/索引，不改既有表。

-- 1) 检索 trace：每次召回/问答检索写 1 行（尽力而为，失败不影响接口）
CREATE TABLE qa_trace (
  id BIGINT NOT NULL PRIMARY KEY,                     -- 雪花 ID
  session_id VARCHAR(255),                            -- 问答路径有值；recall-test 为 NULL
  kb_id BIGINT NOT NULL,
  user_id BIGINT,
  question VARCHAR(1000) NOT NULL,                    -- 用户原始问题
  effective_query VARCHAR(1000) NOT NULL,             -- 实际用于检索的 query（改写后的值）
  retrieval_mode VARCHAR(16) NOT NULL,                -- vector / hybrid
  rerank_applied TINYINT NOT NULL DEFAULT 0,          -- 1 = rerank 实际生效
  hit_count INT NOT NULL DEFAULT 0,
  top1_score DOUBLE,
  hits_json TEXT,                                     -- chunk_id/doc_id/seq/score/fusion/rerank
  recall_ms INT,
  rerank_ms INT,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  usage_id BIGINT,                                    -- 关联 qa_usage.id（仅问答路径）
  KEY idx_qa_trace_kb_time (kb_id, created_at),
  KEY idx_qa_trace_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 2) 评测数据集
CREATE TABLE eval_dataset (
  id BIGINT NOT NULL PRIMARY KEY,
  name VARCHAR(128) NOT NULL,
  version VARCHAR(32) NOT NULL,
  description VARCHAR(500),
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_eval_dataset_name_version (name, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 3) 评测题（expected_json 保存 scoring 所需字段：spans/match_mode/kb_id 等）
CREATE TABLE eval_case (
  id BIGINT NOT NULL PRIMARY KEY,
  dataset_id BIGINT NOT NULL,
  qid VARCHAR(64) NOT NULL,                           -- golden-set 题号，如 D01/P02
  difficulty VARCHAR(16) NOT NULL,                    -- direct/paraphrase/table/multi_doc/no_answer
  question VARCHAR(1000) NOT NULL,
  expected_json TEXT NOT NULL,
  notes VARCHAR(1000),
  KEY idx_eval_case_dataset (dataset_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 4) 评测运行（一次 run 一行；metrics_json 含 recall/mrr/ndcg/refusal/p50/p95/by_difficulty）
CREATE TABLE eval_run (
  id BIGINT NOT NULL PRIMARY KEY,
  dataset_id BIGINT NOT NULL,
  label VARCHAR(64),
  config_json TEXT,
  status VARCHAR(16) NOT NULL,                        -- RUNNING/DONE/FAILED
  metrics_json TEXT,
  started_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  finished_at DATETIME,
  created_by BIGINT,
  KEY idx_eval_run_dataset_time (dataset_id, started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 5) 评测逐题结果
CREATE TABLE eval_run_case (
  id BIGINT NOT NULL PRIMARY KEY,
  run_id BIGINT NOT NULL,
  case_id BIGINT NOT NULL,
  passed TINYINT NOT NULL DEFAULT 0,
  `rank` INT NOT NULL DEFAULT 0,                        -- 首次命中名次；未命中为 0
  hits_json TEXT,
  latency_ms INT,
  KEY idx_eval_run_case_run (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;