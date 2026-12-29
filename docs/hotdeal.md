# 핫딜 수집과 알림

Java 21, Spring Boot 3.2.4, Spring Batch 5 기반이다. 기존 `insHotdealJob`과 `sendHotdealJob` 이름을 유지한다. 기본 설정에서는 스케줄, 워커의 수집, 채널 발송, DM, 게시물 삭제가 모두 꺼져 있다. 알구몬과 기존 `HOT_DEAL`의 미발송 행은 조회하지 않는다.

## Mattermost 명령어

`$도움말 핫딜`에서 검색 예시와 별칭을 볼 수 있다. 검색과 상태는 기존 봇 채널에 답한다. **알림 관리 결과는 요청자 DM으로만 보낸다.** 채널에 입력한 명령문과 키워드는 그 채널 참여자에게 보인다.

| 명령어 | 단축키 | 동작 |
|---|---|---|
| `$핫딜` | `$h`, `$hs`, `$ㅗㄴ` | 최근 7일간 수집한 글 중 종료 표시가 없는 최신 5건 |
| `$핫딜 루리웹,PS5 0 10` | `$핫딜검색`, `$hotdealSearch` | 쉼표로 나눈 조건을 모두 만족하는 첫 10건 |
| `$핫딜상태` | `$hst`, `$ㅗㄴㅅ` | 경로별 마지막 시도·성공 시각, 접근 제한과 미완료 구간, 워커의 자동 발송 설정 |
| `$핫딜알림 뽐뿌,SSD` | `$hi`, `$ㅗㅑ` | 내 계정에 조건 한 개 등록. 최대 10개 |
| `$핫딜목록` | `$hl`, `$ㅗㅣ`, `$ㅚ` | 내 키워드와 등록 번호 확인 |
| `$핫딜해제 12` | `$hd`, `$ㅗㅇ` | 본인의 등록 번호 12만 해제 |

- 검색은 `HOTDEAL_ITEM`을 조회한다. `$hsa SSD 1`과 `$hotdealSearchApi SSD 1`도 외부 요청 없이 저장된 결과의 두 번째 페이지를 읽는다. 핫딜시트, 우주딜, 대체 경로에서 관측한 글을 포함한다. 같은 상품의 다른 출처 글이 함께 보일 수 있다.
- 페이지 번호는 0부터, 한 페이지는 1~10건, 조회 범위는 상위 100건이다. 공백이 있는 검색어는 `$핫딜 아이폰 17`처럼 입력한다. 끝의 숫자 두 개를 검색어에 포함하려면 `$핫딜 "아이폰 17 256"`처럼 따옴표로 감싼다.
- 검색·알림 조건은 총 255자, 최대 8개다. 대소문자를 구분하지 않고 제목의 일부 또는 판매처·분류·출처 전체와 비교한다. `%`와 `_`도 글자로 처리한다. 조건 순서만 다른 알림은 같은 등록으로 본다.
- 웹훅의 `user_id`를 `MemberEnum.userTokenId`와 대조한다. 로그인 이름이나 입력한 수신자 이름으로 권한을 부여하지 않는다. 이전 `$hi 키워드 내이름`과 `$hl 내이름` 형식에서는 본인의 기존 대상 코드만 허용한다. 기존 `HOT_DEAL_ALIM` 등록 번호를 유지하고 해제 시 `send_yn`을 `n`에서 `y`로 갱신한다.
- 명령에 대한 DM 응답과 새 글 자동 알림은 별도다. `HOTDEAL_DM_ENABLED=false`에서도 본인이 요청한 관리 결과를 DM으로 답한다. 키워드를 등록해도 자동 발송 설정은 바뀌지 않는다. 워커의 예약 가능 표시와 실제 발송 스케줄은 아래 적용 순서에 따라 각각 확인한다.

## 수집 경로

| 순서 | 공급처 | 처리 |
|---|---|---|
| 기본 | [핫딜시트 목록](https://hotdealsheet.com/api/deals) | 최신 30건을 먼저 읽고, 미완료 구간과 신규 구간을 합해 한 실행에 최대 3페이지를 읽는다. 기준점은 JSON으로 확인한 글이다. |
| 상태 | [핫딜시트 상태](https://hotdealsheet.com/status.json) | 정상 목록 수집 시 30분 간격으로 확인한다. 유효한 503 문서도 반영한다. 일부 지연은 해당 원 게시판만, 7곳 전체 지연은 우주딜도 대체 발송 후보로 둔다. 상태를 갱신하지 못하면 마지막 확인 후 1시간까지만 지연 판정을 유지한다. |
| 선택 | [핫딜시트 상세](https://hotdealsheet.com/llms.txt) | 최초 적재 이후 1시간 이내의 신규 글만 한 번에 0~3건 확인한다. 응답의 출처와 슬러그가 일치하고 원문 경로가 확인될 때만 원문 링크를 사용한다. 기본값 0에서는 상세 페이지 링크를 사용하며 종료 여부는 미확인이다. |
| 보조 | [우주딜 가격 JSON](https://ujudeal.com/api/ai/prices.json) | 목록의 가격·배송비·총액을 검증하고 관측 시각을 사용한다. 핫딜시트 목록이 정상이고 전체 지연이 없을 때는 비교용으로만 저장한다. |
| 피드 | [핫딜시트 RSS](https://hotdealsheet.com/rss.xml)와 [우주딜 RSS](https://ujudeal.com/deals/rss.xml) | 해당 JSON의 일시 오류나 형식 오류 때만 읽는다. 최소 간격은 각각 60분, 10분이다. 한 공급처의 JSON과 RSS는 동일한 글 키를 공유한다. |
| 원 게시판 | 아래 목록에서 켠 출처 | 핫딜시트 목록 장애 또는 해당 원 출처의 지연 때만 조회한다. 사이트별로 실패를 분리한다. |

동일 호스트의 추가 조회는 간격을 두고 실행한다. 401·403·451은 `DENIED`로 보관하고 해당 호스트의 다른 경로도 중단한다. 429 또는 Retry-After가 있으면 최소 한 시간과 서버 지정 시각 중 늦은 시각까지 기다린다. 나머지 오류는 10분부터 최대 6시간까지 대기 시간을 늘린다. 비정상 HTML, 형식 변경, 유효한 행이 없는 응답을 정상적인 빈 결과로 간주하지 않는다. 모든 데이터 공급처가 실패하면 수집 작업도 실패한다. 한 곳이 성공한 경우에도 공급처별 상태를 별도로 확인한다.

### 부분 수집과 복구

- 첫 JSON 실행은 첫 페이지로 기준점을 잡는다. 이후 3페이지 한도에 도달하거나 후속 페이지가 실패하면 받은 글과 남은 커서를 같은 트랜잭션으로 저장한다. `SHEET.result=PARTIAL`인 동안 `last_success_at`은 마지막으로 연결이 확인된 실행 시각을 유지한다. 다음 실행은 최신 페이지를 읽은 뒤 남은 커서를 순서대로 재개한다. 과거 커서가 만료되거나 반복되면 복구가 지연될 수 있다. `PARTIAL` 지속 여부와 `SHEET_PAGE` 상태를 확인한다.
- `SHEET_PAGE`와 `DETAIL`은 후속 페이지와 선택 상세 요청의 상태다. 해당 요청이 실패해도 먼저 받은 정상 목록은 저장한다. 일반 오류의 재시도 대기는 경로마다 적용하고, 접근 거부와 호출 제한은 호스트 전체에 적용한다. 초 단위 Retry-After는 응답 수신 시각을 기준으로 계산한다.
- 핫딜시트 RSS에서 먼저 발견한 글은 JSON 탐색을 끝내는 근거로 쓰지 않는다. 폴백 발송이 꺼져 있고 정상 발송 대상이 켜져 있었다면 대상별로 JSON 확인을 기다린다. JSON에서 유효 기간 안에 확인될 때 한 번만 대기열에 넣는다. 관찰 전용 기간에 발견한 글과 이미 처리한 글은 다시 예약하지 않는다.

## 직접 수집 범위

2026년 12월 29일 개발 환경에서 확인한 결과다. 403은 해당 검사 환경과 경로에 대한 결과이며 영구 IP 차단의 증거로 쓰지 않는다. 직접 수집은 `HOTDEAL_DIRECT_SOURCES`에 명시한 사이트에서만 동작한다. 빈 값으로 모두 끌 수 있다.

| 설정값 | 대상 | 확인 범위 |
|---|---|---|
| RULIWEB | [유저 핫딜 RSS](https://bbs.ruliweb.com/market/board/1020/rss) | 새 Java 클라이언트로 28건 파싱. 기본 대체 경로 |
| PPOMPPU | [뽐뿌 국내 RSS](https://www.ppomppu.co.kr/rss.php?id=ppomppu) | 앞선 curl 조회 성공, 기존 Java 환경에서 403. 기본 제외 |
| EOMISAE | [기타정보](https://eomisae.co.kr/rt)에서 안내한 RSS | RSS 403. 기본 제외 |
| CLIEN | [알뜰구매](https://www.clien.net/service/board/jirum) | 정책 문서 요청 403. 기본 제외 |
| DAMOANG | [알뜰구매](https://damoang.net/economy) | 게시판 403. 기본 제외 |
| ARCALIVE | [핫딜 채널](https://arca.live/b/hotdeal) | 사이트 접근 제한 관측. 기본 제외 |
| QUASARZONE | [지름·할인정보](https://quasarzone.com/bbs/qb_saleinfo) | 게시판 403. 기본 제외 |

루리웹 외 직접 경로는 테스트용 응답을 이용해 검증했다. 사용 범위와 운영 네트워크에서의 정상 접근을 확인한 뒤 개별적으로 활성화한다. [핫딜시트 수집 원칙](https://hotdealsheet.com/about)에 따라 RSS를 우선하고 게시판은 명시적인 게시 시각과 원글 번호가 있는 항목만 읽는다. 직접 수집 시 robots.txt를 먼저 확인하며 정책 확인에 실패하면 게시물을 읽지 않는다. 게시판이 RSS 주소를 제시하면 같은 HTTPS 호스트와 게시판 경로로 한정해 정책을 다시 검사한다. 명시된 RSS가 거부되면 HTML로 전환하지 않는다. 리다이렉트·쿠키·HTTP 자동 재시도를 사용하지 않는다.

[핫딜시트 약관](https://hotdealsheet.com/legal/terms), [우주딜 약관](https://ujudeal.com/terms), [루리웹 약관](https://bbs.ruliweb.com/etcs/board/10/read/164)과 각 출처의 수집·보관·내부 공유 범위를 확인한다. 특히 정기 조회와 사내 채널·DM 배포 허용 범위는 별도로 확인한다. 원문 본문·이미지·댓글·원 응답은 저장하지 않는다. 수집 대상은 검토한 7개 커뮤니티와 우주딜이며 토스 제휴 항목은 제외한다.

## 적용 순서

1. 신규 설치는 CRAWLING DB에 [hotdeal_collection.sql](../src/main/resources/db/ddl/hotdeal_collection.sql)을 적용해 테이블 4개를 만든다. 기존 JPA 검증용 레거시 테이블은 유지한다. **이전 3개 테이블 버전을 이미 적용했다면** 수집·발송을 정지한 상태에서 `SHOW COLUMNS FROM HOTDEAL_ITEM`으로 `channel_on_confirmation`, `dm_on_confirmation` 두 열이 모두 없는지 확인한다. 둘 다 없을 때만 [hotdeal_upgrade_confirmation.sql](../src/main/resources/db/ddl/hotdeal_upgrade_confirmation.sql)을 한 번 실행한다. 이어서 `hotdeal_collection.sql`을 적용해 `HOTDEAL_SHEET_GAP`을 만든다. 기존 행의 확인 대기 값은 모두 false다.
2. 모든 `service-batch` 워커와 백업에 같은 버전과 설정을 적용한다. [분산 접수와 발송 대기열](distributed-dispatch.md)을 사용하는 경우 BATCH와 CRAWLING 각각의 DDL, Compose의 최종 `BATCH_DURABLE_DISPATCH_ENABLED` 값을 확인한다. 채널·DM 발송에는 이 값이 true여야 한다. 설정이 없으면 직접 전송하지 않는다.
3. 워커의 `.env`에 아래 설정을 적용한다. 운영 방침에 따라 우주딜과 직접 수집을 개별적으로 끌 수 있다.

```dotenv
HOTDEAL_ENABLED=true
HOTDEAL_UJU_ENABLED=true
HOTDEAL_DETAIL_LIMIT=0
HOTDEAL_DIRECT_SOURCES=RULIWEB
HOTDEAL_CHANNEL_ENABLED=false
HOTDEAL_DM_ENABLED=false
HOTDEAL_PUBLISH_FALLBACK=false
```

4. 워커 준비 후 `server-batch`에서 `HOTDEAL_SCHEDULE_ENABLED=true`만 켠다. 서울 시간 07:00~22:50에 10분마다 수집하고 04:15에 새 테이블의 보관 기한을 정리한다. 기존 운영 시간대를 기준으로 잡았다. `HOTDEAL_SEND_CRON=-`와 `HOTDEAL_REMOVE_POSTS_CRON=-`는 유지한다.
5. 발송 없이 신규 유입, 출처별 장애, 가격 누락, 중복을 먼저 확인한다. 48~72시간 관찰을 권장한다. 채널 또는 기존 `HOT_DEAL_ALIM` 키워드 DM이 필요할 때만 해당 워커의 발송 플래그를 켜고 스케줄러에 `HOTDEAL_SEND_CRON=0 2/5 8-23 * * *`을 지정한다. 보조 데이터 발송은 별도 `HOTDEAL_PUBLISH_FALLBACK=true`가 있어야 한다. 이전에 관찰만 한 행의 발송 플래그는 다시 켜지지 않는다.
6. 채널의 하루 지난 게시글 삭제가 필요한 경우에만 기존 `delSentHotdealJob`의 `HOTDEAL_REMOVE_POSTS_CRON`을 설정한다. 이 작업은 레거시 hotdeal 게시물도 포함할 수 있다. DM은 대상에 넣지 않는다.

## 중복 방지와 복구

- 금액은 환산 없이 통화 코드와 소수 금액으로 저장한다. 가격 또는 배송비가 없으면 미상으로 두고 배송비 0만 무료로 표시한다. 핫딜시트 USD 정수 금액이 제목에 한 번만 나온 달러 금액의 반올림 값과 일치하면 센트까지 보존한다. 여러 가격이 섞여 있으면 API 금액을 유지한다.
- 제목으로 추정할 때 날짜, 무료 체험, 할인액을 상품 가격이나 배송비로 쓰지 않는다. 조건부 무료배송은 배송비 미상으로 표시한다. `(29,900/2,500)` 형식을 지원하며 두 번째 숫자가 1만 원 이상이면 명시적인 배송비 표기가 없는 한 두 숫자의 용도를 추정하지 않는다.
- 수집 HTTP 요청 중에는 DB 트랜잭션을 열지 않는다. 출처별로 정규화한 항목과 상태를 함께 반영한다. 중복 기준은 공급처와 글 키다. 최초 수집은 기준점만 만든다. 게시 시간이 1시간을 넘은 글과 종료로 확인된 글은 발송하지 않는다.
- 같은 채널에서 최근 2시간의 원문 주소 또는 동일 공급처·글 키를 비교한다. 같은 게시판에서 확인된 원문 주소가 서로 다르면 분리한다. 보조 비교는 정규화한 제목이 같고 가격·배송·판매처가 충돌하지 않을 때만 적용한다. 배송비가 0 또는 미상이면 제목 끝의 무배·무료배송 표기를 통일한다. 원화 상품의 괄호 안 금액이 저장한 가격과 일치하면 쉼표와 원 단위 표기 차이도 무시한다. 출처까지 다르면 가격과 판매처가 모두 일치해야 한다. 제목을 다르게 쓴 같은 상품은 따로 남을 수 있다. 수량과 결제 조건이 다른 글을 일괄 병합하지 않는다.
- 행 잠금과 대상별 고유 키로 한 채널에서 여러 키워드가 일치해도 같은 글을 한 번만 예약한다. 글당 예약 기록과 최대 5개 글을 묶은 Outbox 행을 같은 트랜잭션에 쓴다. Outbox의 `SENT`가 발송 확인 기준이다. `COMPLETED`는 배치 실행 결과다.
- 예약 전에는 채널과 DM을 개별로 처리한다. 잠시 꺼진 대상의 기존 대기는 글의 1시간 유효 기간 안에 재개할 수 있다. 종료가 확인되면 해당 글의 모든 대기를 취소한다.
- Outbox 예약 후에는 발송 직전에 다시 검사한다. 생성 후 15분 경과, 발송 설정 해제, 레거시 `hotdeal` 분류, 예약 누락, 종료·게시 후 1시간 경과 등 하나라도 해당하면 메시지 묶음 전체를 `REVIEW`로 보낸다. 이미 만든 메시지의 일부를 자동 편집하거나 결과가 모호한 건을 자동 재시도하지 않는다. 중단 시 스케줄과 워커 발송 설정을 끄고 대기·진행 중인 건을 확인한다. 시작된 외부 전송을 취소할 수는 없다.
- 매일 `delHotdealJob`이 15일이 지난 예약 이력과 마지막 관측 후 15일이 지난 미참조 항목을 정리한다. 공유 Outbox와 이전 `HOT_DEAL` 데이터는 정리하지 않는다.
- HTTP 거부는 `DENIED`, 정책 문서나 RSS 경로 검증에 따른 중지는 `POLICY_DENIED`로 표시한다. 해당 공급처의 사용 승인과 정상 접근이 확인된 뒤에만 해당 행의 `result`를 `RECHECK`로, `next_attempt_at`을 NULL로 변경한다. 같은 호스트의 상태·RSS·상세·후속 페이지 행도 확인한다.

```sql
SELECT feed, result, failure_count, last_success_at, next_attempt_at, stale_sources
FROM HOTDEAL_SOURCE_STATE ORDER BY feed;

SELECT COUNT(*) AS pending_pages FROM HOTDEAL_SHEET_GAP;

SELECT SUM(channel_on_confirmation) AS waiting_channel, SUM(dm_on_confirmation) AS waiting_dm,
       SUM(channel_pending) AS pending_channel, SUM(dm_pending) AS pending_dm
FROM HOTDEAL_ITEM WHERE is_expired=FALSE AND posted_at >= TIMESTAMPADD(HOUR,-1,TIMESTAMPADD(HOUR,9,UTC_TIMESTAMP()));

SELECT provider, source_site, currency, COUNT(*) AS posts, MAX(posted_at) AS newest,
       SUM(price_amount IS NULL) AS price_unknown, SUM(is_expired) AS expired
FROM HOTDEAL_ITEM GROUP BY provider, source_site, currency;

SELECT category, state, COUNT(*) AS messages, MIN(created_at) AS oldest
FROM MATTERMOST_OUTBOX WHERE category LIKE 'hotdeal%' GROUP BY category, state;
```

## 운영 지표

Grafana의 **배치 실행 → 핫딜 수집·발송**에서 요청, 워커 종료, 공급처 결과, 새로 저장한 행과 메시지 상태를 따로 확인한다. `hotdeal_feed`의 `observed`는 재관측을 포함하고 `added`는 이번 트랜잭션에서 처음 저장한 공급처·글 키 수다. `hotdeal_site`는 원 출처별 관측량과 지연을 보여 준다. 서로 다른 공급처에서 수집한 같은 상품이 별도 행에 들어갈 수 있다.

`hotdeal_delivery`는 메시지 묶음의 예약·전송 확인·발송 보류를 기록한다. 중단된 전송의 일괄 임대 만료 등 최종 상태는 `MATTERMOST_OUTBOX`로 대조한다. 대시보드 이벤트에는 제품명, URL, 키워드, 수신자 정보, 커서 값을 남기지 않는다.

## 검증

루트에서 `bash ./gradlew :service-batch:test :server-batch:test`로 격리 DB와 모의 응답 검사를 실행한다. 공개 응답 검사는 `HOTDEAL_PUBLIC_SMOKE=true bash ./gradlew :service-batch:test --tests '*HotdealPublicSmokeTest'`로 별도 실행한다. 공개 GET과 임시 메모리 H2만 사용한다. 원 게시판 전환 검사에서는 핫딜시트 403을 모의로 만들고 실제 루리웹 RSS를 읽는다. 운영 DB와 실제 메시지 전송은 사용하지 않는다.
