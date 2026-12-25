-- notification_outbox에 푸시 묶음(coalescing) 컬럼과 인덱스를 추가한다.
--
-- 왜 필요한가
--   기록 하나에 반응이 연달아 달리면 반응 1건마다 outbox 행이 생겨 푸시가 건건이 나간다.
--   알림 피로를 줄이고 RabbitMQ로 들어가는 메시지 수를 줄이기 위해, 같은 (수신자, 기록)의
--   반응을 윈도우(60초) 안에서 한 행으로 합친다. 첫 반응은 지연 없이 바로 나가고, 윈도우 안의
--   이후 반응만 합쳐져 윈도우가 끝난 뒤 한 번 더 나간다.
--
--   묶음 상태를 Redis가 아니라 이 테이블에 두는 이유: Redis는 무영속이라(설계 문서 §6) 모으는
--   도중 재시작되면 보낼 푸시가 사라진다. outbox는 이미 MySQL이라 재시작에도 남는다.
--
-- 컬럼
--   group_key      "수신자id:기록id". NULL이면 묶음과 무관한 행(과거 행 포함).
--   batch_key      후행(묶음) 행의 중복 판별 키. 유니크라 INSERT ... ON DUPLICATE KEY UPDATE로
--                  "없으면 생성, 있으면 합산"이 원자적이다. 선행 행은 NULL(유니크는 NULL 다중 허용).
--   dispatch_after 이 시각 이후에만 릴레이가 발행. NULL이면 즉시 발행 대상.
--   merged_count   이 행이 대표하는 반응 수. 기존 행은 1.
--
-- 안전성
--   모두 NULL 허용 또는 DEFAULT가 있는 컬럼 추가라 기존 행과 기존 코드(롤링 배포 중 구버전
--   인스턴스)가 그대로 동작한다. 구버전 인스턴스가 만든 행은 dispatch_after NULL = 즉시 발행이다.
--   배포 순서 주의: 이 마이그레이션이 먼저 적용된 뒤 새 코드가 떠야 한다(앱 기동 시 Flyway가 적용).
--
-- 인덱스
--   uk_outbox_batch_key        묶음 행 upsert용 유니크
--   idx_outbox_group_created   "이 그룹의 윈도우 안 선행 행이 있는가" 조회용(요청 경로에서 실행됨)

ALTER TABLE notification_outbox
    ADD COLUMN group_key      VARCHAR(100) NULL,
    ADD COLUMN batch_key      VARCHAR(150) NULL,
    ADD COLUMN dispatch_after DATETIME(6)  NULL,
    ADD COLUMN merged_count   INT          NOT NULL DEFAULT 1;

CREATE UNIQUE INDEX uk_outbox_batch_key ON notification_outbox (batch_key);
CREATE INDEX idx_outbox_group_created ON notification_outbox (group_key, created_at);
