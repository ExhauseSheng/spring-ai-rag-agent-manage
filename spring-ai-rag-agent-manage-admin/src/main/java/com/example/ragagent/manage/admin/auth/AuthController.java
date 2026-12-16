package com.example.ragagent.manage.admin.auth;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.auth.dto.LoginRequest;
import com.example.ragagent.manage.admin.auth.dto.LoginResponse;
import com.example.ragagent.manage.admin.auth.dto.UserView;
import com.example.ragagent.manage.admin.common.Result;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        return Result.ok(authService.login(request.username(), request.password(),
                request.captchaId(), request.captchaCode()));
    }

    @PostMapping("/logout")
    public Result<Void> logout() {
        authService.logout();
        return Result.ok();
    }

    @GetMapping("/me")
    public Result<UserView> me() {
        return Result.ok(authService.me());
    }
}
