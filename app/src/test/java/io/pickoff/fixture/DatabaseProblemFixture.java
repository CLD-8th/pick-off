package io.pickoff.fixture;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.prediction.service.PredictionService;
import java.math.BigInteger;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 업무 컨트롤러의 TODO와 독립적으로 실제 공개 서비스의 거래 진입점에 요청을 전달한다. */
@RestController
public class DatabaseProblemFixture {
    private final PredictionService predictions;

    public DatabaseProblemFixture(PredictionService predictions) { this.predictions = predictions; }

    @GetMapping("/api/v1/fixtures/runtime-db-test")
    public Object publicRead() {
        return predictions.listPublic(new FixtureId(BigInteger.ONE), null, null, 1);
    }
}
