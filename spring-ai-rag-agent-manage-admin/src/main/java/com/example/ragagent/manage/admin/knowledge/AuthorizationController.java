package com.example.ragagent.manage.admin.knowledge;

import java.util.List;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.knowledge.dto.AuthorizedUserView;
import com.example.ragagent.manage.admin.knowledge.dto.AuthorizationSaveRequest;

@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/authorizations")
@PreAuthorize("hasRole('ADMIN')")
public class AuthorizationController {

    private final AuthorizationService authorizationService;

    public AuthorizationController(AuthorizationService authorizationService) {
        this.authorizationService = authorizationService;
    }

    @GetMapping
    public Result<List<AuthorizedUserView>> list(@PathVariable Long kbId) {
        return Result.ok(authorizationService.list(kbId));
    }

    @PutMapping
    public Result<Void> replace(@PathVariable Long kbId, @RequestBody AuthorizationSaveRequest request) {
        authorizationService.replace(kbId, request);
        return Result.ok();
    }
}
