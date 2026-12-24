package io.pickoff.app.common.web;

import java.net.URI;

/** application/problem+json의 공통 응답. code는 클라이언트가 분기하는 서비스 오류 코드다. */
public record ApiProblem(URI type, String title, int status, String code, String requestId) {}
