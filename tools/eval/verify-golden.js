
/**
 * 检索评测集 v1 校验器（只读）
 * 用法: node tools/eval/verify-golden.js [--db spring_ai_rag_agent_manage] [--file docs/eval/golden-set-v1.json]
 *
 * 校验三件事：
 *   1) 每条 span 必须逐字出现在其对应/指定 chunk 的正文中；
 *   2) chunk 所属 document.kb_id 必须等于题目的 kb_id；
 *   3) 引用的 chunk 必须真实存在于 document_chunk 表。
 *
 * 注意：mysql2 必须开 supportBigNumbers + bigNumberStrings，
 * 否则雪花 id(19 位) 会被转成 JS number 丢精度，表现为"行查到了但逐题全 miss"。
 */
const fs = require("fs");
const path = require("path");
const ROOT = path.resolve(__dirname, "..", "..");
const mysql = require(path.join(ROOT, "spring-ai-rag-agent-manage-ui/node_modules/mysql2/promise"));

function arg(name, dflt) {
  const i = process.argv.indexOf("--" + name);
  return i > -1 && process.argv[i + 1] ? process.argv[i + 1] : dflt;
}

const DB = arg("db", "spring_ai_rag_agent_manage");
const FILE = path.resolve(ROOT, arg("file", "docs/eval/golden-set-v1.json"));

(async () => {
  const ds = JSON.parse(fs.readFileSync(FILE, "utf8"));
  const qs = ds.questions || ds;
  const conn = await mysql.createConnection({
    host: process.env.DB_HOST || "localhost",
    port: Number(process.env.DB_PORT || 3306),
    user: process.env.DB_USER || "root",
    password: process.env.DB_PASSWORD || "root",
    database: DB,
    charset: "utf8mb4",
    supportBigNumbers: true,
    bigNumberStrings: true,
  });

  // 收集所有断言：(qid, chunk_id, span)
  const assertions = [];
  for (const q of qs) {
    if (q.difficulty === "no_answer") continue;
    if (Array.isArray(q.expected_spans) && q.expected_spans.length) {
      for (const s of q.expected_spans) assertions.push({ qid: q.id, kb: String(q.kb_id), chunk: String(s.chunk_id), span: s.span });
    } else if (q.answer_span) {
      for (const cid of q.expected_chunk_ids) assertions.push({ qid: q.id, kb: String(q.kb_id), chunk: String(cid), span: q.answer_span });
    }
  }

  const chunkIds = [...new Set(assertions.map((a) => a.chunk))];
  const [rows] = await conn.query(
    "SELECT c.id, c.doc_id, c.seq, c.content, d.kb_id FROM document_chunk c JOIN document d ON d.id = c.doc_id WHERE c.id IN (?)",
    [chunkIds]
  );
  const byId = new Map(rows.map((r) => [String(r.id), r]));

  const missing = [];
  const kbMismatch = [];
  const spanMiss = [];
  let ok = 0;
  for (const a of assertions) {
    const r = byId.get(a.chunk);
    if (!r) { missing.push(`${a.qid}:${a.chunk}`); continue; }
    if (String(r.kb_id) !== a.kb) kbMismatch.push(`${a.qid}: chunk=${a.chunk} kb=${r.kb_id} expected=${a.kb}`);
    if (r.content.includes(a.span)) ok++;
    else {
      const hit = r.content.indexOf(a.span.slice(0, 20));
      spanMiss.push(`${a.qid}: chunk=${a.chunk} seq=${r.seq} span="${a.span.slice(0, 50)}" ... first20At=${hit}`);
    }
  }

  const noAnswer = qs.filter((q) => q.difficulty === "no_answer");

  // 逐题小结（便于人工抽查；M01/M02 会显示 spans=2）
  console.log("--- per-question ---");
  for (const q of qs) {
    const mine = assertions.filter((a) => a.qid === q.id);
    if (!mine.length) { console.log(q.id + " [" + q.difficulty + "] spans=0 (no_answer)"); continue; }
    const bad = mine.filter((a) => {
      const r = byId.get(a.chunk);
      return !r || !r.content.includes(a.span) || String(r.kb_id) !== a.kb;
    });
    console.log(q.id + " [" + q.difficulty + "] spans=" + mine.length + (bad.length ? " FAIL" : " ok"));
  }

  console.log("db=" + DB + " file=" + path.relative(ROOT, FILE));
  console.log("questions=" + qs.length);
  console.log("span_assertions=" + assertions.length + " distinct_chunks=" + chunkIds.length + " db_rows_found=" + rows.length);
  console.log("span_verified=" + ok + "/" + assertions.length);
  console.log("kb_mismatch=" + (kbMismatch.length ? "\n  " + kbMismatch.join("\n  ") : "NONE"));
  console.log("chunk_not_in_db=" + (missing.length ? "\n  " + missing.join("\n  ") : "NONE"));
  for (const m of spanMiss) console.log("SPAN_MISS " + m);
  console.log("no_answer=" + noAnswer.length + " ids=" + noAnswer.map((q) => q.id).join(","));

  // 分布统计
  const dist = {};
  for (const q of qs) dist[q.difficulty] = (dist[q.difficulty] || 0) + 1;
  console.log("difficulty=" + JSON.stringify(dist));

  await conn.end();
  process.exit(ok === assertions.length && !missing.length && !kbMismatch.length ? 0 : 1);
})().catch((e) => { console.error(e); process.exit(2); });
