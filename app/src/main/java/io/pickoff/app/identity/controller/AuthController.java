package io.pickoff.app.identity.controller;

import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.identity.OidcProvider;
import io.pickoff.app.identity.service.AuthService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.net.URI;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/auth")
@ApiResponse(responseCode = "503", description = "인증 저장소·공급자 또는 DB 장애",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
public class AuthController {
    private static final String BINDING_COOKIE = "__Host-oauth";
    private static final String SESSION_COOKIE = "__Host-session";

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @GetMapping("/{provider}/authorize")
    @ApiResponse(responseCode = "302", description = "등록된 공급자의 인가 화면으로 이동", headers = {
            @Header(name = HttpHeaders.LOCATION, required = true, description = "공급자 인가 주소",
                    schema = @Schema(type = "string", format = "uri")),
            @Header(name = HttpHeaders.SET_COOKIE, required = true, description = "__Host-oauth 브라우저 바인딩", schema = @Schema(type = "string")),
            @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store"))})
    @ApiResponse(responseCode = "303", description = "브라우저 인가 실패 후 홈의 로그인 선택창으로 이동", headers = {
            @Header(name = HttpHeaders.LOCATION, required = true, schema = @Schema(type = "string", format = "uri-reference")),
            @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store"))})
    @ApiResponse(responseCode = "404", description = "미지원 또는 비활성 공급자",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Void> authorize(
            @PathVariable(name = "provider") @Parameter(schema = @Schema(allowableValues = {"google", "kakao"})) String provider,
            @CookieValue(name = "__Host-oauth", required = false) @Nullable String browserBinding,
            @RequestHeader(name = HttpHeaders.ACCEPT, required = false) @Parameter(hidden = true) @Nullable String accept) {
        try {
            var login = auth.authorize(provider(provider), browserBinding);
            return ResponseEntity.status(HttpStatus.FOUND).location(login.location()).cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, cookie(BINDING_COOKIE, login.browserBinding()).build().toString()).build();
        } catch (ResponseStatusException failure) {
            return recoverBrowserNavigation(accept, failure);
        }
    }

    @GetMapping("/{provider}/callback")
    @ApiResponse(responseCode = "303", description = "로그인 성공 또는 브라우저 실패 후 서비스 첫 화면으로 이동", headers = {
            @Header(name = HttpHeaders.LOCATION, required = true, schema = @Schema(type = "string", format = "uri-reference")),
            @Header(name = HttpHeaders.SET_COOKIE, description = "성공 시 새 __Host-session", schema = @Schema(type = "string")),
            @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store"))})
    @ApiResponse(responseCode = "400", description = "잘못된 콜백 또는 만료·불일치 state",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "401", description = "검증할 수 없는 ID 토큰",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "사용자의 로그인 거절",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "미지원 또는 비활성 공급자",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Void> callback(
            @PathVariable(name = "provider") @Parameter(schema = @Schema(allowableValues = {"google", "kakao"})) String provider,
            @RequestParam(name = "state", required = false) @Parameter(required = true) @Nullable String state,
            @RequestParam(name = "code", required = false) @Nullable String code,
            @RequestParam(name = "error", required = false) @Nullable String error,
            @CookieValue(name = "__Host-oauth", required = false) @Nullable String browserBinding,
            @CookieValue(name = "__Host-session", required = false) @Nullable String previousSid,
            @RequestHeader(name = HttpHeaders.ACCEPT, required = false) @Parameter(hidden = true) @Nullable String accept) {
        try {
            String sid = auth.callback(provider(provider), state, code, error, browserBinding, previousSid);
            return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create("/")).cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, cookie(SESSION_COOKIE, sid).build().toString()).build();
        } catch (ResponseStatusException failure) {
            return recoverBrowserNavigation(accept, failure);
        }
    }

    @PostMapping("/logout")
    @Parameter(name = "Origin", in = ParameterIn.HEADER, description = "유효 세션에서는 서비스 출처 필수", schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, description = "유효 세션에서는 현재 세션 토큰 필수", schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "204", description = "현재 기기에서 로그아웃", headers = {
            @Header(name = HttpHeaders.SET_COOKIE, required = true, description = "__Host-session 만료", schema = @Schema(type = "string")),
            @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store"))})
    @ApiResponse(responseCode = "403", description = "유효 세션의 Origin 또는 CSRF 불일치",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Void> logout(@CookieValue(name = "__Host-session", required = false) @Nullable String sid) {
        auth.logout(sid);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie(SESSION_COOKIE, "").maxAge(0).build().toString()).build();
    }

    private static ResponseEntity<Void> recoverBrowserNavigation(@Nullable String accept, ResponseStatusException failure) {
        if (!prefersHtml(accept)) throw failure;
        String outcome = switch (failure.getReason()) {
            case "LOGIN_DENIED" -> "cancelled";
            case "OAUTH_STATE_INVALID" -> "expired";
            case "PROVIDER_DISABLED" -> "unavailable";
            case null, default -> failure.getStatusCode().is5xxServerError() ? "retry" : "failed";
        };
        return browserFailureRedirect(outcome);
    }

    private static ResponseEntity<Void> browserFailureRedirect(String outcome) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create("/?login=" + outcome))
                .cacheControl(CacheControl.noStore()).varyBy(HttpHeaders.ACCEPT).build();
    }

    private static boolean prefersHtml(@Nullable String accept) {
        if (accept == null) return false;
        try {
            var mediaTypes = MediaType.parseMediaTypes(accept);
            double html = 0;
            double json = 0;
            for (var mediaType : mediaTypes) {
                if (MediaType.TEXT_HTML.equalsTypeAndSubtype(mediaType)) html = Math.max(html, mediaType.getQualityValue());
                if (MediaType.APPLICATION_JSON.equalsTypeAndSubtype(mediaType)
                        || MediaType.APPLICATION_PROBLEM_JSON.equalsTypeAndSubtype(mediaType)) {
                    json = Math.max(json, mediaType.getQualityValue());
                }
            }
            return html > 0 && html >= json;
        } catch (InvalidMediaTypeException malformed) {
            return false;
        }
    }

    private static OidcProvider provider(String registrationId) {
        return switch (registrationId) {
            case "google" -> OidcProvider.GOOGLE;
            case "kakao" -> OidcProvider.KAKAO;
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PROVIDER_NOT_FOUND");
        };
    }

    private static ResponseCookie.ResponseCookieBuilder cookie(String name, String value) {
        return ResponseCookie.from(name, value).secure(true).httpOnly(true).sameSite("Lax").path("/");
    }
}
