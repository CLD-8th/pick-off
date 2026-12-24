package io.pickoff.app.identity.service;

import io.pickoff.app.common.db.RetryOnWriterLock;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.identity.VerifiedSubject;
import io.pickoff.app.identity.dto.CurrentMemberView;
import io.pickoff.app.identity.dto.MemberProfile;
import io.pickoff.app.identity.repository.MemberRepository;
import io.pickoff.app.points.service.WalletService;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class MemberService {
    private final MemberRepository members;
    private final WalletService wallets;

    public MemberService(MemberRepository members, WalletService wallets) {
        this.members = members;
        this.wallets = wallets;
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Optional<MemberId> findBySubject(VerifiedSubject subject) {
        return members.findBySubject(subject);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MemberId register(VerifiedSubject subject) {
        MemberId memberId = members.insert(subject);
        wallets.openWallet(memberId);
        return memberId;
    }

    public CurrentMemberView getProfile(MemberId memberId, String csrfToken) {
        var member = members.findProfile(memberId).orElseThrow(() -> new IllegalStateException("세션 회원의 프로필이 없습니다"));
        String id = member.memberId().value().toString();
        return new CurrentMemberView(id, displayNickname(id, member.nickname()), csrfToken, member.isOperator());
    }

    @RetryOnWriterLock
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MemberProfile updateNickname(MemberId memberId, @Nullable String nickname) {
        String normalized = nickname == null ? null : nickname.strip();
        if (normalized != null && (normalized.isEmpty() || normalized.codePointCount(0, normalized.length()) > 40
                || normalized.codePoints().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(normalized))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_NICKNAME");
        }
        members.updateNickname(memberId, normalized);
        String id = memberId.value().toString();
        return new MemberProfile(id, displayNickname(id, normalized));
    }

    private static String displayNickname(String id, @Nullable String nickname) {
        return nickname == null ? "팬-" + id : nickname;
    }
}
