package io.pickoff.app.common.db;

import org.springframework.dao.TransientDataAccessException;

public class DatabaseBusyException extends TransientDataAccessException {
    public DatabaseBusyException() {
        super("DB 작업 예산이 소진됐습니다.");
    }
}
