-- 업그레이드 경로 검증용 시드 데이터 (V1 스키마 기준).
--
-- CI의 migration-upgrade job이 쓴다(.github/workflows/test.yml). 흐름:
--   1. base 브랜치의 마이그레이션을 V1까지만 적용한다
--   2. 이 파일로 데이터를 넣는다            <- 여기
--   3. base의 나머지 마이그레이션을 적용한다
--   4. PR의 새 마이그레이션을 적용한다(migrationTest)
-- 행이 쌓인 DB에 새 DDL이 적용되는지를 보려는 것이다. 빈 DB에서는 통과하는 마이그레이션이
-- 데이터 때문에 깨지는 경우(NOT NULL 전환, UNIQUE 추가, 컬럼 축소 등)를 잡는다.
--
-- 왜 V1 시점에 넣는가
--   V1은 불변이라(migration-immutable job) 이 파일이 의존하는 스키마가 영원히 같다. base의
--   최신 스키마에 맞춰 넣으면 V2 이후 컬럼이 바뀔 때마다 이 파일이 깨진다. V1에 넣은 행은
--   이후 마이그레이션을 전부 통과하므로, 운영에 오래 남은 "예전 행"과 같은 모양이 된다.
--   V4가 추가한 컬럼 같은 것은 이 행들에서 NULL/기본값이다.
--
-- 값이 일부러 지저분하다
--   V1 스키마가 허용하는 NULL, 중복, 빈 문자열, 4바이트 문자(이모지), 컬럼 최대 길이를
--   섞었다. 새 마이그레이션이 이 값들에 깨지면 운영 데이터에서도 깨질 수 있다는 신호다.
--   그 변경이 의도라면 마이그레이션이 데이터를 먼저 정리해야 한다(예: UNIQUE 추가 전에
--   중복 제거). 이 파일을 고쳐서 통과시키지 않는다.
--
-- 규모는 재현하지 못한다. 천 행 남짓으로는 ALTER 소요나 락 시간을 알 수 없다.
-- 이 파일을 고칠 일이 있으면 V1 스키마(db/migration/V1__baseline.sql)에 있는 컬럼만 쓴다.

SET NAMES utf8mb4;
SET SESSION cte_max_recursion_depth = 2000;

INSERT INTO users
  (user_id, created_at, updated_at, deleted, deleted_at, email, hobby_card_count, last_activity_at,
   nickname, onboarding_completed, profile_image_url, role, social_id, social_type,
   total_collected_sticker_count, is_app_push_enabled, is_record_push_enabled, terms_consent_completed)
VALUES
  -- 정상 행. 닉네임에 4바이트 이모지
  ('00000000-0000-4000-8000-000000000001', '2026-08-01 09:00:00.000000', '2026-09-30 21:10:00.000000',
   b'0', NULL, 'dup@example.com', 2, '2026-09-30 21:10:00.000000',
   '포데이🌱', b'1', 'https://example.com/p/1.png', 'USER', 'seed-kakao-1', 'KAKAO',
   12, b'1', b'1', b'1'),
  -- 게스트: nullable 컬럼이 전부 NULL
  ('00000000-0000-4000-8000-000000000002', NULL, NULL,
   b'0', NULL, NULL, NULL, NULL,
   NULL, b'0', NULL, 'GUEST', 'seed-guest-2', 'GUEST',
   NULL, b'0', b'0', b'0'),
  -- 탈퇴(소프트 삭제) 사용자, 빈 문자열
  ('00000000-0000-4000-8000-000000000003', '2026-07-15 10:00:00.000000', '2026-09-01 10:00:00.000000',
   b'1', '2026-09-01 10:00:00.000000', NULL, 0, NULL,
   '탈퇴한사용자', b'1', '', 'USER', 'seed-apple-3', 'APPLE',
   0, b'1', b'0', b'1'),
  -- email이 1번과 같다(V1에는 email 유니크가 없다). 닉네임은 최대 길이(50자)
  ('00000000-0000-4000-8000-000000000004', '2026-08-20 12:00:00.000000', '2026-09-20 12:00:00.000000',
   b'0', NULL, 'dup@example.com', 1, '2026-09-20 12:00:00.000000',
   REPEAT('나', 50), b'1', NULL, 'USER', 'seed-kakao-4', 'KAKAO',
   3, b'1', b'1', b'1');

INSERT INTO user_hobbies
  (user_hobby_id, created_at, updated_at, cover_image_url, current_sticker_num, execution_count,
   goal_days, hobby_info_id, hobby_name, hobby_purpose, hobby_time_minutes, status, user_id,
   `sequence`, deleted)
VALUES
  (1, '2026-08-01 09:30:00.000000', '2026-09-30 21:10:00.000000', 'https://example.com/c/1.png', 12, 12,
   66, NULL, '러닝', '체력', 30, 'IN_PROGRESS', '00000000-0000-4000-8000-000000000001', 1, b'0'),
  -- 취미 이름 최대 길이(20자), 소프트 삭제, nullable 전부 NULL
  (2, '2026-08-05 09:30:00.000000', '2026-08-30 09:30:00.000000', NULL, NULL, NULL,
   NULL, NULL, REPEAT('가', 20), NULL, NULL, 'ARCHIVED', '00000000-0000-4000-8000-000000000001', NULL, b'1'),
  -- 취미 이름이 빈 문자열
  (3, NULL, NULL, NULL, 0, 0,
   66, NULL, '', NULL, NULL, 'ALL', '00000000-0000-4000-8000-000000000002', NULL, b'0'),
  (4, '2026-07-15 10:30:00.000000', '2026-08-31 10:00:00.000000', NULL, 3, 3,
   33, NULL, '독서📚', '교양', 60, 'IN_PROGRESS', '00000000-0000-4000-8000-000000000003', 1, b'0');

INSERT INTO user_activities
  (user_activity_id, created_at, updated_at, ai_recommended, collected_sticker_num, content,
   last_recorded_at, user_hobby_id, user_id)
VALUES
  (1, '2026-08-01 10:00:00.000000', '2026-09-30 21:10:00.000000', b'1', 3, '30분 달리기',
   '2026-09-30 21:10:00.000000', 1, '00000000-0000-4000-8000-000000000001'),
  -- 내용 최대 길이(50자), 기록 없음
  (2, NULL, NULL, b'0', NULL, REPEAT('a', 50),
   NULL, 1, '00000000-0000-4000-8000-000000000001'),
  (3, '2026-08-02 10:00:00.000000', '2026-08-02 10:00:00.000000', b'0', 0, '메모 😀',
   NULL, 3, '00000000-0000-4000-8000-000000000002'),
  (4, '2026-07-16 10:00:00.000000', '2026-08-31 10:00:00.000000', b'1', 3, '한 챕터 읽기',
   '2026-08-31 10:00:00.000000', 4, '00000000-0000-4000-8000-000000000003');

INSERT INTO activity_records
  (activity_record_id, created_at, updated_at, deleted, image_url, memo, sticker, visibility,
   user_activity_id, user_hobby_id, user_id)
VALUES
  -- 메모 최대 길이(200자)
  (1, '2026-09-30 21:10:00.000000', '2026-09-30 21:10:00.000000', b'0', 'https://example.com/r/1.png',
   REPEAT('기', 200), 'STAR', 'PUBLIC', 1, 1, '00000000-0000-4000-8000-000000000001'),
  (2, '2026-09-29 20:00:00.000000', '2026-09-29 20:00:00.000000', b'0', NULL,
   NULL, NULL, 'FRIEND', 1, 1, '00000000-0000-4000-8000-000000000001'),
  -- 소프트 삭제된 기록
  (3, '2026-09-01 08:00:00.000000', '2026-09-02 08:00:00.000000', b'1', NULL,
   '삭제된 기록', NULL, 'PRIVATE', 2, 1, '00000000-0000-4000-8000-000000000001'),
  (4, '2026-08-02 11:00:00.000000', '2026-08-02 11:00:00.000000', b'0', '',
   '', 'HEART', 'PUBLIC', 3, 3, '00000000-0000-4000-8000-000000000002');

INSERT INTO activity_record_reactions
  (activity_record_reaction_id, created_at, updated_at, reaction_type, read_writer,
   activity_record_id, reacted_user_id)
VALUES
  (1, '2026-09-30 21:11:00.000000', '2026-09-30 21:11:00.000000', 'AMAZING', b'0', 1,
   '00000000-0000-4000-8000-000000000002'),
  (2, '2026-09-30 21:12:00.000000', '2026-09-30 21:12:00.000000', 'GREAT', b'1', 1,
   '00000000-0000-4000-8000-000000000003'),
  -- 같은 기록에 같은 사용자의 다른 타입(유니크는 기록+사용자+타입)
  (3, NULL, NULL, 'FIGHTING', b'0', 1, '00000000-0000-4000-8000-000000000002'),
  (4, '2026-08-02 11:05:00.000000', '2026-08-02 11:05:00.000000', 'AWESOME', b'0', 4,
   '00000000-0000-4000-8000-000000000001');

INSERT INTO fcm_tokens
  (fcm_token_id, created_at, updated_at, device_id, device_type, fcm_token, user_id)
VALUES
  (1, '2026-08-01 09:00:00.000000', '2026-09-30 21:10:00.000000', 'device-1', 'ANDROID',
   'seed-fcm-token-1', '00000000-0000-4000-8000-000000000001'),
  -- device_type NULL. 같은 사용자의 두 번째 기기
  (2, NULL, NULL, 'device-2', NULL,
   'seed-fcm-token-2', '00000000-0000-4000-8000-000000000001'),
  -- device_id가 빈 문자열
  (3, '2026-08-02 09:00:00.000000', '2026-08-02 09:00:00.000000', '', 'IOS',
   'seed-fcm-token-3', '00000000-0000-4000-8000-000000000002');

-- notification_outbox는 가장 자주 바뀌는 테이블이라(V2, V4) 행을 넉넉히 넣는다.
-- V1에서 payload는 tinytext(255바이트)다. V2가 longtext로 넓힌다.
INSERT INTO notification_outbox
  (created_at, updated_at, failed_at, notification_id, payload, published_at, status)
WITH RECURSIVE seq (n) AS (
  SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 1000
)
SELECT
  TIMESTAMP('2026-09-01 00:00:00') + INTERVAL n MINUTE,
  TIMESTAMP('2026-09-01 00:00:00') + INTERVAL n MINUTE,
  IF(n % 25 = 0, TIMESTAMP('2026-09-01 00:00:00') + INTERVAL n MINUTE, NULL),
  n,
  CONCAT('{"token":"seed-fcm-token-', n, '","landingUrl":"forday://records/', n, '","title":"반응이 도착했어요"}'),
  IF(n % 10 = 0, NULL, TIMESTAMP('2026-09-01 00:00:00') + INTERVAL n MINUTE),
  IF(n % 10 = 0, 'PENDING', 'PUBLISHED')
FROM seq;

-- tinytext 상한(255바이트)을 꽉 채운 행
INSERT INTO notification_outbox
  (created_at, updated_at, failed_at, notification_id, payload, published_at, status)
VALUES
  (NULL, NULL, NULL, 1001, REPEAT('x', 255), NULL, 'PENDING');
