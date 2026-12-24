package io.pickoff.app.operations.repository;

import io.pickoff.app.common.id.MemberId;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class OperatorAccessRepository {
    private static final String ROLE = "SELECT is_operator = TRUE FROM members WHERE member_id=?";
    private final JdbcClient jdbc;

    public OperatorAccessRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void requireOperatorForShare(MemberId member) {
        requireOperator(member, ROLE + " FOR SHARE");
    }

    // 같은 운영자의 수동 명령은 영수증이 없는 경우에도 이 회원 행에서 직렬화한다.
    public void requireOperatorForUpdate(MemberId member) {
        requireOperator(member, ROLE + " FOR UPDATE");
    }

    private void requireOperator(MemberId member, String query) {
        if (!jdbc.sql(query).param(member.value()).query(Boolean.class).optional().orElse(false)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "OPERATOR_REQUIRED");
        }
    }
}
