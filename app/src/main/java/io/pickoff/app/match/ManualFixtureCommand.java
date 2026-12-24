package io.pickoff.app.match;

import io.pickoff.app.common.id.MemberId;
import java.util.UUID;

/** 운영자별 명령 키. 운영자 ID는 HTTP 본문이 아니라 세션에서 가져온다. */
public record ManualFixtureCommand(MemberId operator, UUID commandId) {}
