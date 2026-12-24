package io.pickoff.app.identity.security;

import io.pickoff.app.common.web.ApiProblem;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** MVC 전에 발생한 오류도 {@link ApiProblem} 형식으로 기록한다. */
@Component
@SecurityScheme(name = "memberSession", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.COOKIE, paramName = "__Host-session")
public class SessionSecurityErrors implements AuthenticationEntryPoint, AccessDeniedHandler {
    private final JsonMapper json;

    public SessionSecurityErrors(JsonMapper json) {
        this.json = json;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException error) throws IOException {
        write(request, response, 401, "AUTH_REQUIRED", "로그인이 필요합니다");
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException error) throws IOException {
        write(request, response, 403, "OPERATOR_REQUIRED", "운영자 권한이 필요합니다");
    }

    void invalidCsrf(HttpServletRequest request, HttpServletResponse response) throws IOException {
        write(request, response, 403, "CSRF_INVALID", "요청 출처 또는 CSRF 토큰을 확인할 수 없습니다");
    }

    public void sessionUnavailable(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        write(request, response, 503, "AUTH_STORE_UNAVAILABLE", "세션 저장소를 사용할 수 없습니다");
    }

    private void write(HttpServletRequest request, HttpServletResponse response, int status, String code,
                       String title) throws IOException {
        String requestId = request.getRequestId();
        if (requestId == null || requestId.isBlank()) requestId = UUID.randomUUID().toString();
        response.setStatus(status);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Request-Id", requestId);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        var problem = new ApiProblem(URI.create("about:blank"), title, status, code, requestId);
        response.getOutputStream().write(json.writeValueAsBytes(problem));
    }
}
