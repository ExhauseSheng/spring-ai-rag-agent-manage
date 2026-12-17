package com.example.ragagent.manage.admin.eval.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** 评测题（V8 eval_case；expected_json 保存 scoring 所需字段）。 */
@TableName("eval_case")
public class EvalCase {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long datasetId;
    private String qid;
    private String difficulty;
    private String question;
    private String expectedJson;
    private String notes;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getDatasetId() { return datasetId; }
    public void setDatasetId(Long datasetId) { this.datasetId = datasetId; }
    public String getQid() { return qid; }
    public void setQid(String qid) { this.qid = qid; }
    public String getDifficulty() { return difficulty; }
    public void setDifficulty(String difficulty) { this.difficulty = difficulty; }
    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }
    public String getExpectedJson() { return expectedJson; }
    public void setExpectedJson(String expectedJson) { this.expectedJson = expectedJson; }
    public String getNotes() { return notes; }
    public void setNotes(String notes) { this.notes = notes; }
}