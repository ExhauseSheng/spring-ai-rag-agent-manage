package com.example.ragagent.manage.admin.user;

import java.util.List;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.auth.dto.UserView;
import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.user.dto.ResetPasswordResponse;
import com.example.ragagent.manage.admin.user.dto.UserUpsertRequest;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/users")
@PreAuthorize("hasRole('ADMIN')")
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    @GetMapping
    public Result<List<UserView>> list() {
        return Result.ok(userService.list());
    }

    @PostMapping
    public Result<UserView> create(@Valid @RequestBody UserUpsertRequest request) {
        return Result.ok(userService.create(request));
    }

    @PutMapping("/{id}")
    public Result<UserView> update(@PathVariable Long id, @RequestBody UserUpsertRequest request) {
        return Result.ok(userService.update(id, request));
    }

    @PutMapping("/{id}/reset-password")
    public Result<ResetPasswordResponse> resetPassword(@PathVariable Long id) {
        return Result.ok(new ResetPasswordResponse(userService.resetPassword(id)));
    }

    @PutMapping("/{id}/status")
    public Result<Void> updateStatus(@PathVariable Long id, @RequestBody StatusRequest request) {
        userService.updateStatus(id, request.status());
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        userService.delete(id);
        return Result.ok();
    }

    public record StatusRequest(int status) {
    }
}
