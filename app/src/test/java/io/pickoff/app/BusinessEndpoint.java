package io.pickoff.app;

import io.pickoff.app.identity.controller.AuthController;
import io.pickoff.app.identity.controller.MemberController;
import io.pickoff.app.match.controller.LeagueController;
import io.pickoff.app.match.controller.MatchController;
import io.pickoff.app.match.controller.TeamEmblemController;
import io.pickoff.app.operations.controller.OperationsController;
import io.pickoff.app.points.controller.WalletController;
import io.pickoff.app.prediction.controller.PredictionController;
import io.pickoff.app.query.controller.LeaderboardController;
import java.util.List;
import java.util.Set;

/** 설계 명세의 업무 경로. 실제 MVC 등록과 생성된 OpenAPI를 같은 기준으로 각각 대조한다. */
record BusinessEndpoint(String route, Class<?> controller, Access access, Set<String> codes) {
    enum Access {
        PUBLIC, LOGIN, MEMBER, OPERATOR;

        boolean requiresSession() {
            return this == MEMBER || this == OPERATOR;
        }
    }

    private BusinessEndpoint(String route, Class<?> controller, Access access, String... codes) {
        this(route, controller, access, Set.of(codes));
    }

    static final List<BusinessEndpoint> ALL = List.of(
            new BusinessEndpoint("GET /leagues", LeagueController.class, Access.PUBLIC, "200", "503"),
            new BusinessEndpoint("GET /fixtures", MatchController.class, Access.PUBLIC, "200", "400", "404", "503"),
            new BusinessEndpoint("GET /fixtures/{fixtureId}", MatchController.class, Access.PUBLIC, "200", "400", "404", "503"),
            new BusinessEndpoint("GET /fixtures/{fixtureId}/predictions", PredictionController.class, Access.PUBLIC,
                    "200", "400", "404", "409", "503"),
            new BusinessEndpoint("GET /teams/{teamId}/emblem", TeamEmblemController.class, Access.PUBLIC, "200", "304", "400", "404", "503"),
            new BusinessEndpoint("GET /leaderboard", LeaderboardController.class, Access.PUBLIC, "200", "503"),
            new BusinessEndpoint("GET /auth/{provider}/authorize", AuthController.class, Access.LOGIN, "302", "303", "404", "503"),
            new BusinessEndpoint("GET /auth/{provider}/callback", AuthController.class, Access.LOGIN, "303", "400", "401", "403", "404", "503"),
            new BusinessEndpoint("POST /auth/logout", AuthController.class, Access.LOGIN, "204", "403", "503"),
            new BusinessEndpoint("GET /me", MemberController.class, Access.MEMBER, "200", "401", "503"),
            new BusinessEndpoint("PATCH /me", MemberController.class, Access.MEMBER, "200", "400", "401", "403", "422", "503"),
            new BusinessEndpoint("GET /me/wallet", WalletController.class, Access.MEMBER, "200", "401", "503"),
            new BusinessEndpoint("GET /me/wallet/replenishment", WalletController.class, Access.MEMBER,
                    "200", "401", "503"),
            new BusinessEndpoint("POST /me/wallet/replenishment", WalletController.class, Access.MEMBER,
                    "200", "401", "403", "503"),
            new BusinessEndpoint("GET /me/ledger", WalletController.class, Access.MEMBER, "200", "400", "401", "503"),
            new BusinessEndpoint("PUT /fixtures/{fixtureId}/prediction", PredictionController.class, Access.MEMBER,
                    "201", "200", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("GET /me/predictions", PredictionController.class, Access.MEMBER, "200", "400", "401", "503"),
            new BusinessEndpoint("GET /me/predictions/{predictionId}", PredictionController.class, Access.MEMBER,
                    "200", "400", "401", "404", "503"),
            new BusinessEndpoint("POST /ops/fixtures", OperationsController.class, Access.OPERATOR,
                    "201", "200", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("GET /ops/fixtures/{fixtureId}", OperationsController.class, Access.OPERATOR,
                    "200", "400", "401", "403", "404", "503"),
            new BusinessEndpoint("PUT /ops/fixtures/{fixtureId}/odds", OperationsController.class, Access.OPERATOR,
                    "200", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("PUT /ops/fixtures/{fixtureId}/schedule", OperationsController.class, Access.OPERATOR,
                    "200", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("PUT /ops/fixtures/{fixtureId}/result", OperationsController.class, Access.OPERATOR,
                    "200", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("PUT /ops/fixtures/{fixtureId}/big-match", OperationsController.class, Access.OPERATOR,
                    "202", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("GET /ops/big-matches", OperationsController.class, Access.OPERATOR, "200", "400", "401", "403", "503"),
            new BusinessEndpoint("GET /ops/holds", OperationsController.class, Access.OPERATOR, "200", "400", "401", "403", "503"),
            new BusinessEndpoint("GET /ops/holds/{reviewId}", OperationsController.class, Access.OPERATOR, "200", "400", "401", "403", "404", "503"),
            new BusinessEndpoint("GET /ops/identity-reviews/{reviewId}", OperationsController.class, Access.OPERATOR,
                    "200", "400", "401", "403", "404", "503"),
            new BusinessEndpoint("PUT /ops/identity-reviews/{reviewId}/decision", OperationsController.class, Access.OPERATOR,
                    "200", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("PUT /ops/holds/{reviewId}/recheck", OperationsController.class, Access.OPERATOR,
                    "202", "400", "401", "403", "404", "409", "422", "503"),
            new BusinessEndpoint("PUT /ops/holds/{reviewId}/refund", OperationsController.class, Access.OPERATOR,
                    "200", "400", "401", "403", "404", "409", "422", "503"));
}
