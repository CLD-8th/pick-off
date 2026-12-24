-- 이관 동안 구버전 앱의 운영 명령과 운영자 명단 변경을 중지한다.
-- 실제 스키마를 변경하기 전에 원본 행과 모든 회원 번호를 검사한다.
CREATE TEMPORARY TABLE v15_operator_check (
    valid BOOLEAN NOT NULL,
    CHECK (valid = TRUE)
);
INSERT INTO v15_operator_check
SELECT COUNT(*) = 1 AND COUNT(CASE WHEN singleton_id = 1 AND JSON_TYPE(member_ids) = 'ARRAY' THEN 1 END) = 1
FROM app_operator_policy;

CREATE TEMPORARY TABLE v15_approved_members (
    member_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    CHECK (member_id > 0)
);
-- 정수와 십진 문자열을 허용하되, 숫자 변환으로 잘못된 ID가 실제 회원과 일치하지 않게 한다.
-- LEFT JOIN에서 회원이 없거나 형식이 다르면 NULL이 되어 원본 명단을 보존한 채 실패한다.
INSERT INTO v15_approved_members (member_id)
SELECT DISTINCT m.member_id
FROM app_operator_policy p
JOIN JSON_TABLE(p.member_ids, '$[*]' COLUMNS (raw_id JSON PATH '$')) AS entry ON TRUE
LEFT JOIN members m ON m.member_id = CAST(JSON_UNQUOTE(entry.raw_id) AS UNSIGNED)
    AND JSON_TYPE(entry.raw_id) IN ('INTEGER', 'UNSIGNED INTEGER', 'STRING')
    AND CAST(JSON_UNQUOTE(entry.raw_id) AS BINARY) = CAST(CAST(m.member_id AS CHAR) AS BINARY)
WHERE p.singleton_id = 1;

ALTER TABLE members
    ADD COLUMN is_operator BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_members_is_operator CHECK (is_operator IN (0, 1));

UPDATE members m JOIN v15_approved_members approved ON approved.member_id = m.member_id
SET m.is_operator = TRUE;

-- 원본의 고유 회원 수와 부여된 권한 수, 각 회원의 실제 부여 결과를 모두 대조한다.
INSERT INTO v15_operator_check
SELECT (SELECT COUNT(*) FROM v15_approved_members) = (SELECT COUNT(*) FROM members WHERE is_operator);
INSERT INTO v15_operator_check
SELECT NOT EXISTS (
    SELECT 1 FROM v15_approved_members approved
    LEFT JOIN members m ON m.member_id = approved.member_id
    WHERE m.member_id IS NULL OR m.is_operator = FALSE
);

DROP TABLE app_operator_policy;
DROP TEMPORARY TABLE v15_approved_members, v15_operator_check;
