package com.example.ragagent.manage.admin.common;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** DB unique 约束冲突 → 409（service 预检之外的兜底，如并发绕过预检）。 */
@RestControllerAdvice
public class DuplicateKeyHandler {

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<Result<Void>> handleDuplicate(DuplicateKeyException e) {
        return ResponseEntity.status(409).body(Result.error(409, "用户名已存在"));
    }
}
