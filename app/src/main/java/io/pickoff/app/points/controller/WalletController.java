package io.pickoff.app.points.controller;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.points.dto.LedgerEntryView;
import io.pickoff.app.points.dto.ReplenishmentView;
import io.pickoff.app.points.dto.WalletView;
import io.pickoff.app.points.service.WalletService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/me", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "memberSession")
@ApiResponse(responseCode = "200", description = "현재 세션 회원의 데이터", useReturnTypeSchema = true,
        headers = @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
@ApiResponse(responseCode = "401", description = "세션 부재 또는 만료",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "503", description = "세션 저장소 또는 DB 사용 불가",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
public class WalletController {
    private final WalletService wallets;

    public WalletController(WalletService wallets) {
        this.wallets = wallets;
    }

    @GetMapping("/wallet")
    public ResponseEntity<WalletView> getWallet(@AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(wallets.getWallet(principal.memberId()));
    }

    @GetMapping("/wallet/replenishment")
    public ResponseEntity<ReplenishmentView> getReplenishment(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(wallets.getReplenishment(principal.memberId()));
    }

    @PostMapping("/wallet/replenishment")
    @Parameter(name = "Origin", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @Parameter(name = "X-CSRF-Token", in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "403", description = "Origin 또는 CSRF 불일치",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<ReplenishmentView> claimReplenishment(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(wallets.claimReplenishment(principal.memberId()));
    }

    @GetMapping("/ledger")
    @ApiResponse(responseCode = "400", description = "잘못된 원장 커서 또는 페이지 크기",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<PageResponse<LedgerEntryView>> listLedger(
            @AuthenticationPrincipal @Parameter(hidden = true) SessionPrincipal principal,
            @RequestParam(name = "cursor", required = false) @Nullable String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(wallets.listLedger(principal.memberId(), cursor, limit));
    }
}
