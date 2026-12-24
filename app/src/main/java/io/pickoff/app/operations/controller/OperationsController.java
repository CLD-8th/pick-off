package io.pickoff.app.operations.controller;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.dto.ManualFixtureRequests;
import io.pickoff.app.match.dto.ManualFixtureViews;
import io.pickoff.app.operations.dto.BigMatchReservationReceipt;
import io.pickoff.app.operations.dto.BigMatchReservationRequest;
import io.pickoff.app.operations.dto.BigMatchReservationView;
import io.pickoff.app.operations.dto.HoldCommandRequest;
import io.pickoff.app.operations.dto.IdentityDecisionRequest;
import io.pickoff.app.operations.dto.ReviewViews;
import io.pickoff.app.operations.service.OperationsService;
import io.pickoff.app.operations.service.BigMatchPublicationWaiter;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.math.BigInteger;
import java.net.URI;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/ops", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "memberSession")
@ApiResponse(responseCode = "400", description = "잘못된 경로·커서·본문 형식",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "401", description = "세션 부재 또는 만료",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "403", description = "현재 운영 권한 없음 또는 Origin·CSRF 불일치",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "503", description = "세션 저장소 또는 DB writer 사용 불가",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
public class OperationsController {
    private final OperationsService operations;
    private final BigMatchPublicationWaiter publication;

    public OperationsController(OperationsService operations, BigMatchPublicationWaiter publication) {
        this.operations = operations;
        this.publication = publication;
    }

    @PostMapping(path = "/fixtures", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "201", description = "신규 수동 경기 등록 영수증", useReturnTypeSchema = true, headers = {
            @Header(name = HttpHeaders.LOCATION, required = true, description = "/api/v1/ops/fixtures/{fixtureId}",
                    schema = @Schema(type = "string", format = "uri-reference")),
            @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store"))})
    @ApiResponse(responseCode = "200", description = "동일 등록 명령의 최초 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "기존 대회 또는 팀 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "MANUAL_COMMAND_CONFLICT 또는 MANUAL_ENTITY_CONFLICT",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "수동 경기 등록 입력 오류 INVALID_MANUAL_FIXTURE",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ManualFixtureViews.Receipt> registerManualFixture(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @Valid @RequestBody ManualFixtureRequests.Registration request) {
        var result = operations.registerManualFixture(principal.memberId(), request);
        var response = result.created()
                ? ResponseEntity.created(URI.create("/api/v1/ops/fixtures/" + result.receipt().state().fixtureId()))
                : ResponseEntity.ok();
        return response.cacheControl(CacheControl.noStore()).body(result.receipt());
    }

    @GetMapping("/fixtures/{fixtureId}")
    @ApiResponse(responseCode = "200", description = "수동 경기의 현재 회차와 수정 버전", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "수동 경기 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ManualFixtureViews.State> getManualFixture(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "fixtureId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String fixtureId) {
        var state = operations.getManualFixture(principal.memberId(), new FixtureId(new BigInteger(fixtureId)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(state);
    }

    @PutMapping(path = "/fixtures/{fixtureId}/odds", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", description = "수동 배당 게시 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "수동 경기 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "MANUAL_COMMAND_CONFLICT, MANUAL_FIXTURE_CHANGED 또는 MARKET_CLOSED",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "수동 경기 명령 입력 오류 INVALID_MANUAL_FIXTURE",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ManualFixtureViews.Receipt> publishManualOdds(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "fixtureId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String fixtureId,
            @Valid @RequestBody ManualFixtureRequests.Odds request) {
        var receipt = operations.publishManualOdds(principal.memberId(), new FixtureId(new BigInteger(fixtureId)), request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }

    @PutMapping(path = "/fixtures/{fixtureId}/schedule", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", description = "수동 일정·상태 변경 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "수동 경기 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "MANUAL_COMMAND_CONFLICT, MANUAL_FIXTURE_CHANGED 또는 MANUAL_DECISION_CONFLICT",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "수동 경기 명령 입력 오류 INVALID_MANUAL_FIXTURE",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ManualFixtureViews.Receipt> changeManualSchedule(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "fixtureId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String fixtureId,
            @Valid @RequestBody ManualFixtureRequests.Schedule request) {
        var receipt = operations.changeManualSchedule(principal.memberId(), new FixtureId(new BigInteger(fixtureId)), request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }

    @PutMapping(path = "/fixtures/{fixtureId}/result", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", description = "수동 결과 보류 또는 확정 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "수동 경기 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "MANUAL_COMMAND_CONFLICT, MANUAL_FIXTURE_CHANGED 또는 MANUAL_DECISION_CONFLICT",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "수동 경기 명령 입력 오류 INVALID_MANUAL_FIXTURE",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ManualFixtureViews.Receipt> recordManualResult(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "fixtureId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String fixtureId,
            @Valid @RequestBody ManualFixtureRequests.Result request) {
        var receipt = operations.recordManualResult(principal.memberId(), new FixtureId(new BigInteger(fixtureId)), request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }

    @PutMapping(path = "/fixtures/{fixtureId}/big-match", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "202", description = "DynamoDB에 최신 개정 반영을 확인한 예약 영수증. Scheduler 등록은 별도 작업이다.",
            useReturnTypeSchema = true, headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true,
            schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "등록된 경기 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "구간이 이미 시작됐거나 앞선 개정 반영 대기 중",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422",
            description = "예약 시각 누락·null·UTC 저장 범위 초과 또는 5분 미만 구간 INVALID_BIG_MATCH_WINDOW",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "저장소 사용 불가, 기능 비활성화 또는 DynamoDB 반영 지연",
            headers = @Header(name = HttpHeaders.RETRY_AFTER, description = "재시도까지 기다릴 초", schema = @Schema(type = "integer")),
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<BigMatchReservationReceipt> reserveBigMatch(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "fixtureId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String fixtureId,
            @Valid @RequestBody BigMatchReservationRequest request) {
        var accepted = operations.reserveBigMatch(principal.memberId(), new FixtureId(new BigInteger(fixtureId)), request);
        var receipt = publication.await(accepted);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(receipt);
    }

    @GetMapping("/big-matches")
    @ApiResponse(responseCode = "200", description = "예약 중·진행 중인 빅매치 또는 종료된 예약 목록", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    public ResponseEntity<PageResponse<BigMatchReservationView>> listBigMatches(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @RequestParam(name = "ended", defaultValue = "false") boolean ended,
            @RequestParam(name = "cursor", required = false) @Nullable String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        var page = operations.listBigMatches(principal.memberId(), ended, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @GetMapping("/holds")
    @ApiResponse(responseCode = "200", description = "현재 보류 회차와 다음 커서", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    public ResponseEntity<PageResponse<ReviewViews.Hold>> listHolds(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @RequestParam(name = "cursor", required = false) @Nullable String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        var page = operations.listHolds(principal.memberId(), cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @GetMapping("/holds/{reviewId}")
    @ApiResponse(responseCode = "200", description = "보류와 종결 이력", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "리뷰 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ReviewViews.HoldDetail> getHold(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "reviewId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String reviewId) {
        var hold = operations.getHold(principal.memberId(), new BigInteger(reviewId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(hold);
    }

    @GetMapping("/identity-reviews/{reviewId}")
    @ApiResponse(responseCode = "200", description = "대진 리뷰 원 대진과 후보", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "IDENTITY 리뷰 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ReviewViews.IdentityReview> getIdentityReview(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "reviewId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String reviewId) {
        var review = operations.getIdentityReview(principal.memberId(), new BigInteger(reviewId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(review);
    }

    @PutMapping(path = "/identity-reviews/{reviewId}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", description = "대진 판정 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "대상 리뷰 부재 또는 종류 불일치",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "REVIEW_CHANGED 또는 REVIEW_DECIDED",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "잘못된 판정 입력 INVALID_DECISION",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ReviewViews.IdentityReceipt> decideIdentity(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "reviewId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String reviewId,
            @Valid @RequestBody IdentityDecisionRequest request) {
        var receipt = operations.decideIdentity(principal.memberId(), new BigInteger(reviewId), request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }

    @PutMapping(path = "/holds/{reviewId}/recheck", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "202", description = "공식 상세 예약 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "대상 리뷰 부재 또는 종류 불일치",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "REVIEW_CHANGED 또는 REVIEW_DECIDED",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "잘못된 판정 입력 INVALID_DECISION",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ReviewViews.RecheckReceipt> requestRecheck(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "reviewId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String reviewId,
            @Valid @RequestBody HoldCommandRequest request) {
        var receipt = operations.requestRecheck(principal.memberId(), new BigInteger(reviewId), request);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(receipt);
    }

    @PutMapping(path = "/holds/{reviewId}/refund", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", description = "회차 환불 판정 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", description = "대상 리뷰 부재 또는 종류 불일치",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "REFUND_NOT_DUE, REVIEW_CHANGED 또는 REVIEW_DECIDED",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "잘못된 판정 입력 INVALID_DECISION",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ReviewViews.RefundReceipt> refundHold(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "reviewId") @Pattern(regexp = "[1-9][0-9]{0,19}")
            @DecimalMax("18446744073709551615") String reviewId,
            @Valid @RequestBody HoldCommandRequest request) {
        var receipt = operations.refundHold(principal.memberId(), new BigInteger(reviewId), request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }
}
