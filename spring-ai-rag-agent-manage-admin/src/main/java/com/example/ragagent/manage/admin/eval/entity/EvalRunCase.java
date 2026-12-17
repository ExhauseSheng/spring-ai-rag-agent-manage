package com.example.ragagent.manage.admin.eval.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** 评测逐题结果（V8 eval_run_case）。 */
@TableName("eval_run_case")
public class EvalRunCase {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long runId;
    private Long caseId;
    private Integer passed;
    /** MySQL 8 保留字：列名必须带反引号（V8 建表亦为 `rank`）。 */
    @TableField("`rank`")
    private Integer rank;
    private String hitsJson;
    private Integer latencyMs;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getRunId() { return runId; }
    public void setRunId(Long runId) { this.runId = runId; }
    public Long getCaseId() { return caseId; }
    public void setCaseId(Long caseId) { this.caseId = caseId; }
    public Integer getPassed() { return passed; }
    public void setPassed(Integer passed) { this.passed = passed; }
    public Integer getRank() { return rank; }
    public void setRank(Integer rank) { this.rank = rank; }
    public String getHitsJson() { return hitsJson; }
    public void setHitsJson(String hitsJson) { this.hitsJson = hitsJson; }
    public Integer getLatencyMs() { return latencyMs; }
    public void setLatencyMs(Integer latencyMs) { this.latencyMs = latencyMs; }
}