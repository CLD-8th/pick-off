package io.pickoff.app.prediction.controller;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.prediction.dto.PlaceCommand;
import io.pickoff.app.prediction.dto.PlacePredictionRequest;
import io.pickoff.app.prediction.dto.PlaceResult;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail;
import io.pickoff.app.prediction.dto.PublicPredictionView;
import io.pickoff.app.prediction.service.PredictionService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.math.BigInteger;
import java.time.Duration;
import java.net.URI;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
@ApiResponse(responseCode = "400", description = "잘못된 ID·본문 형식·회차·커서·페이지 크기",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "503", description = "요청 처리에 필요한 저장소 사용 불가",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
public class PredictionController {
    private final PredictionService predictions;
    private final MeterRegistry meters;
    private final Timer created;
    private final Timer replayed;
    private final Timer rejected;
    private final Timer failed;

    public PredictionController(PredictionService predictions, MeterRegistry meters) {
        this.predictions = predictions;
        this.meters = meters;
        created = placementTimer(meters, "created");
        replayed = placementTimer(meters, "replayed");
        rejected = placementTimer(meters, "rejected");
        failed = placementTimer(meters, "failed");
    }

    private static Timer placementTimer(MeterRegistry meters, String outcome) {
        return Timer.builder("pickoff.prediction.place.duration")
                .description("Time to resolve an authenticated prediction placement")
                .tag("outcome", outcome)
                .publishPercentileHistogram()
                .serviceLevelObjectives(Duration.ofSeconds(1))
                .register(meters);
    }

    @PutMapping(path = "/fixtures/{fixtureId}/prediction", consumes = MediaType.APPLICATION_JSON_VALUE)
    @SecurityRequirement(name = "memberSession")
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "201", description = "신규 예측 영수증", useReturnTypeSchema = true, headers = {
            @Header(name = HttpHeaders.LOCATION, required = true, description = "/api/v1/me/predictions/{predictionId}",
                    schema = @Schema(type = "string", format = "uri-reference")),
            @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store"))})
    @ApiResponse(responseCode = "200", description = "동일 접수 재전송의 현재 영수증", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "401", description = "세션 부재 또는 만료",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "Origin 또는 CSRF 불일치",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "경기 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "기존 예측과 충돌, 회차 변경, 접수 불가 또는 잔액 부족",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "선택지 또는 투입액 오류",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<PredictionReceipt> place(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "fixtureId") @Pattern(regexp = "[0-9]+") String fixtureId,
            @Valid @RequestBody PlacePredictionRequest request) {
        var fixture = new FixtureId(parseId(fixtureId));
        Side side;
        try {
            side = Side.valueOf(request.side().asString());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_SIDE");
        }
        var stake = request.stakePoints().bigIntegerValue();
        if (stake.signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_STAKE");
        }
        long round = request.roundNo().isMissingNode() ? 1 : request.roundNo().longValue();
        var sample = Timer.start(meters);
        PlaceResult result;
        try {
            result = predictions.place(principal.memberId(), fixture, new PlaceCommand(round, side, stake));
        } catch (ResponseStatusException error) {
            sample.stop(error.getStatusCode().is4xxClientError() ? rejected : failed);
            throw error;
        } catch (RuntimeException error) {
            sample.stop(failed);
            throw error;
        }
        // place returns through the transactional proxy after the writer commit.
        sample.stop(result.kind() == PlaceResult.Kind.CREATED ? created : replayed);
        var response = result.kind() == PlaceResult.Kind.CREATED
                ? ResponseEntity.created(URI.create("/api/v1/me/predictions/" + result.receipt().predictionId()))
                : ResponseEntity.ok();
        return response.cacheControl(CacheControl.noStore()).body(result.receipt());
    }

    @GetMapping("/fixtures/{fixtureId}/predictions")
    @ResponseStatus(HttpStatus.OK)
    @ApiResponse(responseCode = "404", description = "지정한 경기 또는 회차 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "실제 시작 또는 경기 자체 종결 확인 전 PREDICTIONS_PRIVATE",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public PageResponse<PublicPredictionView> listPublic(
            @PathVariable(name = "fixtureId") @Pattern(regexp = "[0-9]+") String fixtureId,
            @RequestParam(name = "roundNo", required = false) @Min(1) @Max(4_294_967_295L) @Nullable Long roundNo,
            @RequestParam(name = "cursor", required = false) @Nullable String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        return predictions.listPublic(new FixtureId(parseId(fixtureId)), roundNo, cursor, limit);
    }

    @GetMapping("/me/predictions")
    @SecurityRequirement(name = "memberSession")
    @ApiResponse(responseCode = "200", description = "세션 소유자의 예측 목록", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "401", description = "세션 부재 또는 만료",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<PageResponse<PredictionReceipt>> listMine(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @RequestParam(name = "cursor", required = false) @Nullable String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        var page = predictions.listMine(principal.memberId(), cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @GetMapping("/me/predictions/{predictionId}")
    @SecurityRequirement(name = "memberSession")
    @ApiResponse(responseCode = "200", description = "세션 소유자의 영수증과 해당 회차 마감 프리뷰", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "401", description = "세션 부재 또는 만료",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "영수증 부재 또는 타인 소유",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<PredictionReceiptDetail> getReceipt(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @PathVariable(name = "predictionId") @Pattern(regexp = "[0-9]+") String predictionId) {
        var receipt = predictions.getReceipt(principal.memberId(), new PredictionId(parseId(predictionId)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }

    private static BigInteger parseId(String value) {
        var id = new BigInteger(value);
        if (id.signum() <= 0 || id.bitLength() > 64) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        return id;
    }
}
