package com.peergrab.web.controller;

import com.peergrab.core.service.identity.UserQueryService;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.repository.identity.StudentVerificationRepository;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.StudentVerification;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户资料接口。
 *
 * <ul>
 *   <li>GET /api/users/me：本人资料 + 角色 + 学生认证状态（前端顶部/我的页面用）。</li>
 *   <li>GET /api/users/{id}：公开资料（评分、昵称），任何已登录用户可看。</li>
 * </ul>
 *
 * <p>评价列表 GET /api/users/{id}/reviews 由 ReviewController 负责（growth 工作流），
 * 这里不映射，避免 Spring duplicate mapping。</p>
 */
@RestController
@RequestMapping("/api/users")
public class UserController {

    private final UserQueryService queryUseCase;
    private final UserRepository userDirectory;
    private final StudentVerificationRepository studentVerifications;
    private final CreditRepository credits;

    public UserController(UserQueryService queryUseCase, UserRepository userDirectory,
                          StudentVerificationRepository studentVerifications, CreditRepository credits) {
        this.queryUseCase = queryUseCase;
        this.userDirectory = userDirectory;
        this.studentVerifications = studentVerifications;
        this.credits = credits;
    }

    @GetMapping("/me")
    public Result<Map<String, Object>> me() {
        UserQueryService.View view = queryUseCase.me(CurrentUser.get());
        UserProfile profile = view.profile();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", profile.id());
        data.put("username", profile.username());
        data.put("nickname", profile.nickname());
        data.put("displayName", profile.nickname());
        data.put("campusId", profile.campusId());
        data.put("status", profile.status().name());
        data.put("ratingAvg", profile.ratingAvg());
        data.put("ratingCount", profile.ratingCount());
        data.put("reviewCount", profile.ratingCount());
        data.put("verifiedStudent", view.verification() != null
                && view.verification().status() == StudentVerification.Status.APPROVED);
        List<String> roles = view.roles().stream().map(Role::name).sorted().toList();
        data.put("roles", roles);
        data.put("role", roles.isEmpty() ? Role.USER.name() : roles.get(0));
        StudentVerification verification = view.verification();
        data.put("verificationStatus", verification == null ? "NONE" : verification.status().name());
        if (verification != null) {
            data.put("verificationId", verification.id());
        }
        return Result.ok(data);
    }

    @GetMapping("/{id}")
    public Result<Map<String, Object>> profile(@PathVariable long id) {
        UserProfile profile = queryUseCase.publicProfile(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", profile.id());
        data.put("username", profile.username());
        data.put("nickname", profile.nickname());
        data.put("campusId", profile.campusId());
        data.put("ratingAvg", profile.ratingAvg());
        data.put("ratingCount", profile.ratingCount());
        data.put("displayName", profile.nickname());
        data.put("reviewCount", profile.ratingCount());
        data.put("roles", userDirectory.rolesOf(id).stream().map(Role::name).sorted().toList());
        data.put("verifiedStudent", studentVerifications.isApproved(id));
        data.put("creditScore", credits.scoreOf(id));
        data.put("completedCount", queryUseCase.completedCount(id));
        data.put("joinedAt", profile.createdAt() == null ? null : profile.createdAt().toString());
        return Result.ok(data);
    }
}
