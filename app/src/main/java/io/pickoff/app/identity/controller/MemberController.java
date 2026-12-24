package io.pickoff.app.identity.controller;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.identity.dto.CurrentMemberView;
import io.pickoff.app.identity.dto.MemberProfile;
import io.pickoff.app.identity.dto.NicknamePatchRequest;
import io.pickoff.app.identity.service.MemberService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/me", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "memberSession")
@ApiResponse(responseCode = "200", description = "세션 회원의 프로필", useReturnTypeSchema = true,
        headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
@ApiResponse(responseCode = "401", description = "세션 부재 또는 만료",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "503", description = "인증 저장소 또는 DB 장애",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
public class MemberController {
    private final MemberService members;

    public MemberController(MemberService members) {
        this.members = members;
    }

    @GetMapping
    public ResponseEntity<CurrentMemberView> getProfile(@AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(members.getProfile(principal.memberId(), principal.csrfToken()));
    }

    @PatchMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "400", description = "nickname 생략, 예상 밖 필드 또는 잘못된 JSON 타입",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "Origin 또는 CSRF 불일치",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "닉네임 길이 또는 문자 오류",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<MemberProfile> updateNickname(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @Valid @RequestBody NicknamePatchRequest request) {
        String nickname = request.nickname().isNull() ? null : request.nickname().stringValue();
        var profile = members.updateNickname(principal.memberId(), nickname);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profile);
    }
}
