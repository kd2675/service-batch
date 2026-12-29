# 분산 배치 접수와 복구

`server-batch`는 작업 시각에 실행을 요청하고, `server-cloud`는 요청을 정상 워커로 전달한다. `service-batch`는 공유 MySQL에 접수 건을 저장하고, 워커별로 한 건씩 가져가 실행한다. 예약 호출과 구매 HTTP 호출은 서로 다른 실행기를 사용한다. 게이트웨이는 쓰기 요청을 다른 워커에 재전송하지 않는다.

## 스키마와 설정

- 기존 `BATCH` 스키마에 [`batch_dispatch.sql`](../src/main/resources/db/ddl/batch_dispatch.sql)을 적용한다. 작업 접수와 네이버 뉴스의 마지막 완료 지점을 저장한다.
- 네이버 수집 워커를 배포하기 전에 `BATCH`에 [`naver_news_slot.sql`](../src/main/resources/db/ddl/naver_news_slot.sql)을 적용한다. 분산 접수 설정과 관계없이 운영·백업 워커가 같은 테이블을 사용한다.
- 기존 `CRAWLING` 스키마에 [`mattermost_outbox.sql`](../src/main/resources/db/ddl/mattermost_outbox.sql)을 적용한다. 뉴스·핫딜·코인 발송 요청을 저장한다. 배치와 기존 `MATTERMOST_SENT` 작업에 사용하는 데이터소스 및 트랜잭션 매니저를 함께 사용한다.
- 핫딜 수집을 켤 경우 [핫딜 수집과 알림](hotdeal.md)의 별도 DDL, 수집처 설정과 발송 조건을 확인한다. 핫딜 채널 요약과 자동 DM은 전역 분산 접수와 독립적으로 사용할 수 있다. 전역 스위치가 꺼져 있으면 활성화된 핫딜 요약과 키워드 DM 분류만 대기열에서 처리한다.
- 두 워커에 호환 버전을 먼저 올린 뒤, 두 DDL 적용과 공유 데이터소스를 확인해 `BATCH_DURABLE_DISPATCH_ENABLED=true`를 두 워커 모두에 설정한다. 서로 다른 값으로 동작하는 전환 시간에는 스케줄러의 신규 요청을 잠시 멈춘다. 게이트웨이가 백업 워커를 사용한다면 그 워커도 같은 스키마와 설정을 사용해야 한다.
- 플래그를 내리기 전에 `BATCH_DISPATCH`와 `MATTERMOST_OUTBOX`의 대기 및 실행 중 작업을 확인한다. 테이블을 계속 보관하면 조회와 확인에 필요한 기록이 남는다.
- Mattermost 채널 전체 자동 정리는 기본값이 꺼져 있다. 기존 자동 정리 정책을 의도적으로 운영하는 경우에만 `MATTERMOST_AUTOMATIC_CHANNEL_RESET_ENABLED=true`를 설정한다.

## 접수와 상태

`POST /service/batch/api/gateway/executeAsync`와 `POST /service/batch/api/gateway/serviceAsync`는 DB에 접수를 기록한 뒤 `requestId`와 `status`를 반환한다. `GET /service/batch/api/gateway/status/{requestId}`에서 실행 상태를 조회할 수 있다. 같은 작업의 같은 `runKey`는 기존 접수를 가리키며, 다른 파라미터로 같은 키를 보내면 `409`다. `runKey`를 전달하는 스케줄러를 두 대 운영할 경우 같은 시간대 설정을 사용한다.

`QUEUED`는 워커 재기동 후에도 실행된다. `RUNNING` 상태에서 연결이 끊겨 실행 여부가 불명확해지면 `REVIEW`로 이동한다. 구매와 Mattermost 발송 결과가 불명확한 경우에는 사이트 구매 이력이나 실제 채널 게시물을 확인한 뒤 상태를 정리한다. `REVIEW`는 자동 재실행 대상에서 제외한다. 구매 중복 방지는 복권 종류별로 서울 시간 ISO 주차에 한 건을 허용한다.

게이트웨이에서 배치 요청을 받을 수 있는지는 내부 `GET /server/cloud/health/batch`에서 확인한다. 이 엔드포인트는 사용 가능한 운영 워커와 백업 워커가 모두 없으면 `503`을 반환한다. 게이트웨이 공통 헬스는 프로세스 상태와 배치 상세 상태를 함께 보여준다.

## 네이버 뉴스와 해외 RSS

`insNewsJob`은 매일 서울 시간 06~07시대와 18~22시대에 5분마다, 08~17시대에 2분마다 해당 분의 10초에 시작한다. 첫 실행은 06시 정각 10초, 마지막은 22시 55분 10초다. 수집어는 `속보`, `이`, `가`, `다`, `고`이며 기존 기사와 사용자 검색에는 제한을 두지 않는다.

- [NAVER API HUB 변경 공지](https://support.ncloud.com/notice/2366)에 맞춰 최대 20건씩 시작 위치 1~181을 조회한다. 모든 검색어의 첫 페이지를 먼저 확인한다. 다음 페이지가 있으면 시작 검색어를 매 회차 순환한다. `total`로 수집 완료를 판단하지 않는다.
- 하루 384회에 첫 페이지 1,920회와 추가 2,580회를 배정한다. 회차당 추가 6~7회이며 미사용분은 이월하지 않는다. 5,000회 중 500회는 남겨 둔다. 이 예산은 이 수집기만 관리하므로 같은 애플리케이션의 다른 호출은 별도로 확인한다.
- 워커는 `BATCH_NAVER_NEWS_SLOT`의 서울 시간 기본키로 회차를 선점한다. 호출 직전에 카운터를 별도 트랜잭션으로 올리며 저장 실패 시에도 차감한 횟수를 복구하지 않는다. 기록에 실패하면 호출을 중단한다. 요청 간 100ms 이상 대기하고 자동 재시도와 리다이렉트는 사용하지 않는다.
- 2027년 1월 24일까지 날짜순으로 실행 시점 직전 15분을 확인한다. 체크포인트가 있으면 마지막 완료 지점 앞 2분부터 최대 1시간까지 확인한다. 한도에 도달하면 체크포인트를 전진시키지 않는다.
- 2027년 1월 25일 0시부터 관련도순으로 자동 전환한다. 첫 페이지 외에는 9회에 걸쳐 나머지 페이지를 순환한다. 모든 결과의 발행 시각을 개별 확인해 최근 1시간 기사만 반영한다. 오래된 기사에서 조회를 중단하거나 시간순 수집 완료로 기록하지 않는다. 관련도순 결과에는 최신 기사가 누락될 수 있다.

운영 중 아래 쿼리로 회차와 호출 예약량을 확인한다. 요청 전 장애가 발생하면 실제 전송 횟수보다 예약량이 많을 수 있다.

```sql
SELECT DATE(slot_kst) AS day_kst, sort_mode, COUNT(*) AS slots,
       SUM(base_calls) AS first_pages, SUM(extra_calls) AS additional_pages,
       SUM(base_calls + extra_calls) AS reserved_calls
FROM BATCH.BATCH_NAVER_NEWS_SLOT
WHERE slot_kst >= UTC_TIMESTAMP() + INTERVAL 9 HOUR - INTERVAL 7 DAY
GROUP BY DATE(slot_kst), sort_mode ORDER BY day_kst DESC;
```

해외 피드는 `insRssNewsJob`으로 매시 00분과 30분의 45초에 최근 6시간 기사를 수집한다. 두 작업은 각각 실행 상태를 기록하고, `NEWS`에 기사를 쓰는 트랜잭션에서 링크 중복을 다시 확인한다. 해외 RSS 일부가 실패해도 다른 피드를 계속 처리하며, 읽은 피드가 하나도 없으면 해외 RSS 작업이 실패한다. 운영·백업 `service-batch` 워커를 먼저 갱신하고, 이어서 `server-batch`의 새 스케줄을 배포한다.

RSS 연결 대기시간은 2.5초이고 응답 읽기 대기시간은 기본 4초다. Washington Post National 피드는 15초까지 기다린다. 피드가 HTTP 429를 반환하면 해당 워커는 `Retry-After`에 맞춰 그 피드의 다음 조회를 미룬다. 유효한 헤더 값이 없으면 1시간 후 다시 조회할 수 있다.

## 뉴스 이관과 메시지 정리

두 작업은 서울 시간 기준으로 실행하며 작업 이름별로 별도 MySQL 잠금을 사용한다.

| 작업 | 매시 실행 시각 | 대상 |
| --- | --- | --- |
| `archiveNewsJob` | 03분 35초부터 10분마다 | 발행 후 3일이 지난 기사를 `NEWS`에서 `OLD_NEWS`로 이관 |
| `delNewsJob` | 07분 35초, 37분 35초 | 24시간 지난 뉴스 메시지와 해당 발송 기록 정리 |

- `CRAWLING.NEWS`에 기존 [발행일 인덱스](../src/main/resources/db/ddl/news_add_pub_date_index.sql) `idx_news_pub_date_id(pubDate, id)`가 있으면 추가 DDL이 필요 없다.
- 이관 단계 시작 시각을 기준으로 3일 전보다 발행 시각이 이른 행만 처리한다. 오래된 순서로 최대 250건의 ID를 잠그고 같은 트랜잭션에서 복사와 삭제를 실행한다. 건수가 다르면 해당 묶음을 롤백한다. 다음 실행은 남은 가장 오래된 행부터 시작한다.
- 실행당 3,000건을 처리한 뒤 이관 대상이 남아 있으면 Spring Batch의 `STATUS`는 `COMPLETED`, `EXIT_CODE`와 워커 이벤트의 `result`는 `BACKLOG`가 된다. 남은 기사는 다음 주기에 처리한다. `BACKLOG`가 반복되면 가장 오래된 발행 시각과 단계별 처리 건수, 소요 시간을 확인한다.
- 배포 시 Alloy의 작업·결과 허용 목록과 Grafana 기사 보관 대시보드를 먼저 갱신한다. 기존 `delNewsJob` 실행이 끝난 뒤 백업을 포함한 모든 `service-batch` 워커를 갱신하고 마지막으로 `server-batch`를 갱신한다. 전환 중 예전 스케줄러가 새 워커에 요청하면 메시지만 정리한다. 첫 `archiveNewsJob`에서 미처리 기사 이관을 확인한다.
- 롤백 시 스케줄러부터 복구하고 `archiveNewsJob` 대기·실행 건이 없을 때 워커를 복구한다. 구버전의 `delNewsJob`은 기사 이관도 수행하므로 새 이관 작업과 겹치지 않게 한다.
- 배포 전후 같은 시간대의 I/O 대기율과 단계별 처리 건수, 소요 시간, 실패 건수를 비교한다. Loki에서 `{kind="batch",batch_job=~"archiveNewsJob|delNewsJob"}`으로 확인한다. 배포 전 `delNewsJob`은 이관과 정리가 합쳐진 작업이다.
