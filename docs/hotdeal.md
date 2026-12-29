# 핫딜 수집과 알림

Java 21, Spring Boot 3.2.4, Spring Batch 5 기반이다. 기존 `insHotdealJob`과 `sendHotdealJob` 이름을 유지한다. 기본 설정에서는 스케줄, 워커의 수집, 채널 발송, DM, 게시물 삭제가 모두 꺼져 있다. 알구몬과 기존 `HOT_DEAL`의 미발송 행은 조회하지 않는다.

## Mattermost 명령어

`$도움말 핫딜`에서 검색 예시와 별칭을 볼 수 있다. 검색과 상태는 기존 봇 채널에 답한다. **알림 관리 결과는 요청자 DM으로만 보낸다.** 채널에 입력한 명령문과 키워드는 그 채널 참여자에게 보인다.

| 명령어 | 단축키 | 동작 |
|---|---|---|
| `$핫딜` | `$h`, `$hs`, `$ㅗㄴ` | 최근 7일간 수집한 글 중 종료 표시가 없는 최신 5건 |
| `$핫딜 핫딜시트,뽐뿌` | `$hs 핫딜시트,뽐뿌` | 핫딜시트에서 읽은 뽐뿌 글 |
| `$핫딜 루리웹,PS5 0 10` | `$핫딜검색`, `$hotdealSearch` | 쉼표로 나눈 조건을 모두 만족하는 첫 10건 |
| `$핫딜상태` | `$hst`, `$ㅗㄴㅅ` | 경로별 마지막 시도·성공 시각, 접근 제한과 미완료 구간, 워커의 자동 발송 설정 |
| `$핫딜알림 뽐뿌,SSD` | `$hi`, `$ㅗㅑ` | 내 계정에 조건 한 개 등록. 최대 10개 |
| `$핫딜목록` | `$hl`, `$ㅗㅣ`, `$ㅚ` | 내 키워드와 등록 번호 확인 |
| `$핫딜해제 12` | `$hd`, `$ㅗㅇ` | 본인의 등록 번호 12만 해제 |

- **원장 API**는 글을 가져온 공급처이며 **출처**는 원 게시판 또는 상품을 발견한 경로다. 핫딜시트에서 읽은 뽐뿌 글은 두 열에 각각 표시한다. 게시판을 바로 읽으면 원장을 직접 수집으로 표시한다. 우주딜은 같은 상품 번호의 공개 카드에 적힌 출처명과 원게시글 주소가 일치할 때만 출처를 표시한다. 쿠팡 골드박스는 판매처 쿠팡과 구분한다. 출처가 확인되지 않은 글은 미확인으로 남긴다. `$핫딜상태`의 최근 24시간 신규 저장은 최초 수집 시각을 기준으로 두 열의 조합별로 집계한다.
- 검색은 `HOTDEAL_ITEM`을 조회한다. `$hsa SSD 1`과 `$hotdealSearchApi SSD 1`도 외부 요청 없이 저장된 결과의 두 번째 페이지를 읽는다. 핫딜시트, 우주딜, 대체 경로에서 관측한 글을 포함한다. 같은 상품의 다른 출처 글이 함께 보일 수 있다.
- 페이지 번호는 0부터, 한 페이지는 1~10건, 조회 범위는 상위 100건이다. 공백이 있는 검색어는 `$핫딜 아이폰 17`처럼 입력한다. 끝의 숫자 두 개를 검색어에 포함하려면 `$핫딜 "아이폰 17 256"`처럼 따옴표로 감싼다.
- 검색·알림 조건은 총 255자, 최대 8개다. 대소문자를 구분하지 않고 제목의 일부 또는 판매처·분류·원장 API·출처 전체와 비교한다. `%`와 `_`도 글자로 처리한다. 원장과 출처 이름을 단독 조건으로 지정하면 해당 열에만 일치시킨다. 예를 들어 `$핫딜 우주딜,뽐뿌`와 `$핫딜 우주딜,쿠팡 골드박스`로 원장과 출처를 함께 좁힐 수 있다. `$핫딜 우주딜,미확인`은 출처를 확인하지 못한 글만 찾는다. 조건 순서만 다른 알림은 같은 등록으로 본다.
- 웹훅의 `user_id`를 `MemberEnum.userTokenId`와 대조한다. 로그인 이름이나 입력한 수신자 이름으로 권한을 부여하지 않는다. 이전 `$hi 키워드 내이름`과 `$hl 내이름` 형식에서는 본인의 기존 대상 코드만 허용한다. 기존 `HOT_DEAL_ALIM` 등록 번호를 유지하고 해제 시 `send_yn`을 `n`에서 `y`로 갱신한다.
- 명령에 대한 DM 응답과 새 글 자동 알림은 별도다. `HOTDEAL_DM_ENABLED=false`에서도 본인이 요청한 관리 결과를 DM으로 답한다. 키워드를 등록해도 자동 발송 설정은 바뀌지 않는다. 워커의 예약 가능 표시와 실제 발송 스케줄은 아래 적용 순서에 따라 각각 확인한다.

## 수집 경로

| 순서 | 공급처 | 처리 |
|---|---|---|
| 기본 | [핫딜시트 목록](https://hotdealsheet.com/api/deals) | 최신 30건을 먼저 읽고, 미완료 구간과 신규 구간을 합해 한 실행에 최대 3페이지를 읽는다. 기준점은 JSON으로 확인한 글이다. |
| 상태 | [핫딜시트 상태](https://hotdealsheet.com/status.json) | 정상 목록 수집 시 30분 간격으로 확인한다. 유효한 503 문서도 반영한다. 일부 지연은 해당 원 게시판의 대체 경로만 열고, 7곳 전체 지연은 원장 전체의 지연으로 처리한다. 상태를 갱신하지 못하면 마지막 확인 후 1시간까지만 지연 판정을 유지한다. |
| 선택 | [핫딜시트 상세](https://hotdealsheet.com/llms.txt) | 최초 적재 이후 1시간 이내의 신규 글만 한 번에 0~3건 확인한다. 응답의 출처와 슬러그가 일치하고 원문 경로가 확인될 때만 원문 링크를 사용한다. 기본값 0에서는 상세 페이지 링크를 사용하며 종료 여부는 미확인이다. |
| 보조 | [우주딜 가격 JSON](https://ujudeal.com/api/ai/prices.json) | 목록의 가격·배송비·총액을 검증하고 관측 시각을 사용한다. 보조 경로 발송을 켜면 핫딜시트 상태와 관계없이 신규 글을 비교해 보낸다. |
| 출처·이미지 | [우주딜 공개 목록](https://ujudeal.com/site) | 출처 또는 썸네일 옵션이 켜져 있으면 가격 JSON 성공 후 한 번 조회한다. 카드 번호와 상세 경로를 대조하고, 출처명과 원게시글의 HTTPS 호스트·게시판 경로·글 번호를 확인한다. 썸네일은 별도 허용 목록을 사용한다. 카드 조회에 실패해도 검증한 가격과 우주딜 링크는 사용한다. |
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

[핫딜시트 약관](https://hotdealsheet.com/legal/terms), [우주딜 약관](https://ujudeal.com/terms), [루리웹 약관](https://bbs.ruliweb.com/etcs/board/10/read/164)과 각 출처의 수집·보관·내부 공유 범위를 확인한다. 특히 정기 조회와 사내 채널·DM 배포 허용 범위는 별도로 확인한다. 원문 본문·이미지 파일·댓글·원 응답은 저장하지 않는다. 이미지는 썸네일 링크만 보관한다. 원게시글 주소는 출처 확인과 중복 판정에 쓰며 게시글 본문을 자동으로 요청하지 않는다. 수집 대상은 검토한 7개 커뮤니티와 우주딜이며 토스 제휴 항목은 제외한다.

## 적용 순서

1. 신규 설치는 CRAWLING DB에 [hotdeal_collection.sql](../src/main/resources/db/ddl/hotdeal_collection.sql)을 적용해 테이블 5개를 만든다. 기존 JPA 검증용 레거시 테이블은 유지한다. **이전 3개 테이블 버전을 이미 적용했다면** 수집·발송을 정지한 상태에서 `SHOW COLUMNS FROM HOTDEAL_ITEM`으로 `channel_on_confirmation`, `dm_on_confirmation` 두 열이 모두 없는지 확인한다. 둘 다 없을 때만 [hotdeal_upgrade_confirmation.sql](../src/main/resources/db/ddl/hotdeal_upgrade_confirmation.sql)을 한 번 실행한다. 이어서 `hotdeal_collection.sql`을 적용해 `HOTDEAL_SHEET_GAP`을 만든다. 기존 행의 확인 대기 값은 모두 false다. **기존 설치에서 `thumbnail_url`이 없다면** 새 워커 배포 전에 [hotdeal_upgrade_thumbnail.sql](../src/main/resources/db/ddl/hotdeal_upgrade_thumbnail.sql)을 한 번 적용한다. **`origin_url`이 없는 기존 테이블에는** [hotdeal_upgrade_origin.sql](../src/main/resources/db/ddl/hotdeal_upgrade_origin.sql)도 한 번 적용한다. 기존 운영 DB는 [중복 판정 업그레이드](../src/main/resources/db/ddl/hotdeal_upgrade_dedupe.sql)로 수집 글 식별자와 예약 시점 가격·제목 등의 열, 제외 이력 테이블을 한 번 추가한다. 현재 원글 번호가 검증된 기존 자료는 `post_key`를 `출처코드:번호` 형식으로 채울 수 있다. 대기 상태는 변경하지 않는다.
2. 채널 및 DM 발송 전 CRAWLING에 [발송 대기열 DDL](../src/main/resources/db/ddl/mattermost_outbox.sql)을 적용한다. 테이블과 인덱스가 이미 있으면 추가 작업은 없다. `BATCH_DURABLE_DISPATCH_ENABLED=false`에서도 켜진 핫딜 채널과 DM의 각 두 분류만 15초마다 확인한다. 뉴스·코인의 전역 분산 접수 설정은 유지한다.
3. 워커의 `.env`에 아래 설정을 적용한다. 운영 방침에 따라 우주딜과 직접 수집을 개별적으로 끌 수 있다.

```dotenv
HOTDEAL_ENABLED=true
HOTDEAL_UJU_ENABLED=true
HOTDEAL_UJU_ORIGINS_ENABLED=true
HOTDEAL_THUMBNAILS_ENABLED=true
HOTDEAL_DETAIL_LIMIT=0
HOTDEAL_DIRECT_SOURCES=RULIWEB
HOTDEAL_CHANNEL_ENABLED=true
HOTDEAL_REMOVE_POSTS_ENABLED=true
HOTDEAL_RETENTION_HOURS=24
HOTDEAL_DM_ENABLED=true
HOTDEAL_PUBLISH_FALLBACK=true
```

4. 최초 관찰 시 워커에서 채널 발송, 자동 DM과 삭제를 모두 끄고 스케줄러에 `HOTDEAL_SCHEDULE_ENABLED=true`만 설정한다. 발송과 정리 cron은 각각 `-`로 둔다. 수집원별 오류, 미완료 페이지, 중복, 가격 누락을 확인한다. 이전에 관찰한 글과 기존 `HOT_DEAL` 행은 소급 발송하지 않는다.
5. 발송을 시작할 때 주 워커 두 대와 백업에 위 설정을 먼저 적용한다. 채널과 봇 ID를 확인하고 모든 워커의 버전·헬스·라우팅을 확인한 뒤 `server-batch`에 다음 값을 설정한다. 보조 경로 발송은 별도 선택 사항이다.

```dotenv
HOTDEAL_SCHEDULE_ENABLED=true
HOTDEAL_SEND_CRON=0 2/5 7-22 * * *
HOTDEAL_REMOVE_POSTS_CRON=0 4/15 * * * *
```

서울 시간 07:00~22:55에 5분마다 수집한다. 수집 예정 시각 2분 뒤인 07:02~22:57에 5분 간격으로 발송 대상을 확인한다. 매시 04·19·34·49분에 채널 요약을 점검하고 04:15에 DB 보관 기한을 정리한다. 중단·롤백은 발송 및 정리 cron을 먼저 `-`로 내리고 진행 중인 작업이 끝난 뒤 워커를 변경한다. 구버전의 정리 작업은 이전 채널 글까지 지울 수 있다.

## 채널 요약과 삭제 범위

- 새 글이 없으면 발송하지 않는다. 스케줄러 실행 키와 채널 대기열 ID는 같은 5분 구간을 사용한다. 하루 192회 확인하며 중복을 뺀 신규 상품을 최신순으로 모두 예약한다. 요약당 15건 또는 15,000자를 넘기기 전에 나누고 각 묶음에 회차별 순번을 붙인다. 모든 묶음과 예약 기록을 한 트랜잭션에 저장한다.
- 채널 요약과 검색 결과의 상품명은 말줄임표를 포함해 최대 36자로 표시한다. 검색과 중복 판정은 원래 제목을 쓴다. 썸네일이 있는 글이 한 건이라도 있으면 이미지 열을 표시한다. 두 원장에서 같은 상품이 들어오면 출처가 확인되는 핫딜시트 쪽을 우선하고 우주딜 이미지도 함께 활용한다.
- 발송 전 시스템 봇을 확인한다. 생성 응답 201 및 ID 확인 후 해당 게시물을 다시 읽어 작성자, 채널, 본문, 루트 글 여부가 일치할 때만 `SENT`로 기록한다. 응답이 불명확하면 자동 재전송하지 않는다.
- 정리 cron만 설정한 경우 삭제 대상 수만 남긴다. `HOTDEAL_REMOVE_POSTS_ENABLED=true`이면 이번 기능의 `hotdeal-digest`, `hotdeal-fallback-digest` 중 핫딜 전용 채널에서 예약과 발송 확인 기록이 모두 있는 글을 한 번에 최대 6개 점검한다. 보관 시간은 24~168시간이다. 실제 게시 시각과 예약 시각이 모두 기한을 넘긴 경우에만 처리한다.
- [Mattermost 게시물 API](https://raw.githubusercontent.com/mattermost/mattermost/master/api/v4/source/posts.yaml)로 삭제 직전 스레드를 읽는다. 작성자·채널·글 ID·본문이 다르거나 고정, 수정, 답글, 첨부, 반응이 확인되면 `PROTECTED`로 남긴다. 내용 확인과 삭제는 별도 요청이다. 삭제 응답이 확인되면 `REMOVED`, 이미 사라진 글이면 `MISSING`으로 기록한다. 서버의 소프트 삭제를 사용한다. 통신 실패 시 다음 실행에서 5분 임대가 지난 글의 스레드를 다시 확인한다.
- DM, 기존 발송 내역, 사용자 글과 명령 응답은 정리하지 않는다. 기존 채널 전체 초기화에서도 핫딜을 제외했다.

## 중복 방지와 복구

- 금액은 환산 없이 통화 코드와 소수 금액으로 저장한다. 가격 또는 배송비가 없으면 미상으로 두고 배송비 0만 무료로 표시한다. 핫딜시트 USD 정수 금액이 제목에 한 번만 나온 달러 금액의 반올림 값과 일치하면 센트까지 보존한다. 여러 가격이 섞여 있으면 API 금액을 유지한다.
- 제목으로 추정할 때 날짜, 무료 체험, 할인액을 상품 가격이나 배송비로 쓰지 않는다. 조건부 무료배송은 배송비 미상으로 표시한다. `(29,900/2,500)` 형식을 지원하며 두 번째 숫자가 1만 원 이상이면 명시적인 배송비 표기가 없는 한 두 숫자의 용도를 추정하지 않는다.
- 수집 HTTP 요청 중에는 DB 트랜잭션을 열지 않는다. 출처별로 정규화한 항목과 상태를 함께 반영한다. 중복 기준은 공급처와 글 키다. 최초 수집은 기준점만 만든다. 채널은 최초 수집 후 24시간 안의 새 글을 대상으로 한다. 자동 DM과 보조 발송을 끈 상태에서의 RSS 확인 대기는 원 게시 후 1시간 이내로 제한한다. 종료가 확인된 글은 모두 제외한다.
- 발송 기록을 보관하는 15일 동안 원 게시판과 글 번호가 같은 글은 다른 원장에 늦게 들어오거나 가격이 내려가도 재발송하지 않는다. 원글 번호는 검증된 원문 링크나 출처가 일치하는 핫딜시트 슬러그에서 얻는다. 원글 번호가 서로 다른 같은 게시판의 글은 별개로 유지한다. 수정 가격은 검색 결과에 반영한다.
- 추가 비교는 채널 24시간, 수신자별 DM 2시간 동안만 수행한다. 같은 판매 상품이라도 가격·통화, 수량·조건이 다르면 별개다. 유료 배송비와 미상은 구분한다. 가격이 일치하고 배송비가 충돌하지 않으며 모델명·수량을 포함한 상품명이 같을 때, 확인된 상품 번호가 같거나 양쪽 판매처가 명시되어 일치하면 중복 처리한다. 서로 다른 판매 상품 번호는 합치지 않는다. 비교할 때 단어 사이 공백을 보존한다. 이미 발송한 글의 제목·가격 등은 예약 당시 값을 사용한다.
- 우주딜의 공개 카드에서 검증 가능한 판매 링크의 상품 번호만 읽는다. 구매 링크나 단축 URL에는 접속하지 않는다. 원글 번호가 같은 두 원장은 확인된 판매 상품 번호가 하나일 때만 그 번호를 함께 사용한다. 판매 상품 번호까지 같을 때만 상품명 끝의 `x 12개`와 `12개` 같은 표기를 통일하며 수량과 단위, 옵션은 유지한다. `HOTDEAL_DUPLICATE`는 제외 항목, 비교 항목, 발송 대상 종류, 사유와 시각을 15일간 보관한다. `POST`는 동일 원글, `PRODUCT`는 판매 상품 번호와 조건 일치, `OFFER`는 제목·가격·판매처 등 판매 조건 일치를 뜻한다.
- 우주딜의 상품 링크와 원장 키는 유지한다. 같은 원문 글 번호를 확인한 다른 원장의 글은 제목이 바뀌어도 중복으로 취급한다. 쿠팡 골드박스의 상품 번호는 원 게시글 번호로 사용하지 않는다. 이미지·판매처·제목만으로 출처를 추정하지 않는다.
- 최초 미확인 글에 검증된 원문 주소(`origin_url`)가 생기면 다음 우주딜 저장 트랜잭션에서 한 번만 `source_site`를 보완한다. 목록 누락이나 RSS 재관측이 기존 근거를 덮어쓰지 않는다. 과거 글 보완은 발송 대기 상태와 이미 게시된 메시지를 변경하지 않는다.
- 행 잠금과 대상별 고유 키로 한 채널에서 여러 키워드가 일치해도 같은 글을 한 번만 예약한다. 글당 예약 기록과 Outbox 행을 같은 트랜잭션에 쓴다. 자동 DM은 수집 시점에 활성화된 새 글 중 게시 1시간 이내인 글만 수신자별 최대 5건씩 묶는다. 전송 직전 봇과 등록된 사용자의 1대1 채널인지 확인하고 HTTP 201 응답 후 게시물을 재조회해 작성자·채널·본문을 검증한다. Outbox의 `SENT`가 발송 확인 기준이다. `COMPLETED`는 배치 실행 결과다.
- 예약 전에는 채널과 DM을 개별로 처리한다. 잠시 꺼진 대상의 기존 대기는 대상별 유효 기간 안에 재개할 수 있다. 종료가 확인되면 해당 글의 모든 대기를 취소한다.
- Outbox 예약 후에는 발송 직전에 다시 검사한다. 예약 후 채널 10분 또는 DM 15분 경과, 발송 설정 해제, 레거시 `hotdeal` 분류, 예약 누락, 종료·대상별 유효 기간 경과 등 하나라도 해당하면 메시지 묶음 전체를 `REVIEW`로 보낸다. 이미 만든 메시지의 일부를 자동 편집하거나 결과가 모호한 건을 자동 재시도하지 않는다. 중단 시 스케줄과 워커 발송 설정을 끄고 대기·진행 중인 건을 확인한다. 시작된 외부 전송을 취소할 수는 없다.
- 매일 `delHotdealJob`이 15일이 지난 예약 이력과 마지막 관측 후 15일이 지난 미참조 항목을 정리한다. 15일이 지난 새 채널 요약 중 예약 근거가 있고 처리가 끝난 Outbox 행만 이때 함께 정리한다. 미확인 건과 다른 종류의 Outbox, 이전 `HOT_DEAL` 데이터는 유지한다.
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

Grafana의 **배치 실행 → 핫딜시트 수집·발송**에서 요청, 워커 종료, 공급처 결과, 새로 저장한 행과 메시지 상태를 따로 확인한다. `hotdeal_feed`의 `observed`는 재관측을 포함하고 `added`는 이번 트랜잭션에서 처음 저장한 공급처·글 키 수다. `hotdeal_site`는 출처별 관측량과 지연을 보여 준다. `RESOLVED` 이벤트는 미확인에서 검증한 출처로 옮긴 수를 쌍으로 기록한다. 선택 기간에 최초 저장 시각(`first_ms`)과 보완 시점이 모두 포함될 때만 상단 집계에 반영된다. 5분 그래프는 최초 저장 당시의 출처를 유지한다. 서로 다른 공급처에서 수집한 같은 상품이 별도 행에 들어갈 수 있다.

`hotdeal_dm`은 발송 회차의 설정, 수신자별 조건 일치 및 예약 상품 수를, `hotdeal_duplicate`는 채널 중복 제외 사유와 비교한 두 DB 항목 번호를 기록한다. `hotdeal_digest`는 요약 상품 수(`selected`), 중복으로 제외한 수(`duplicates`), 썸네일 포함 수(`images`)를, `hotdeal_retention`은 정리 대상과 삭제·보호·실패를 기록한다. `hotdeal_delivery`는 메시지 묶음의 예약·전송 확인·발송 보류를 기록한다. 중단된 전송의 일괄 임대 만료 등 최종 상태는 `MATTERMOST_OUTBOX`로 대조한다. 대시보드 이벤트에는 제품명, URL, 키워드, 수신자 정보, 커서 값을 남기지 않는다.

## 검증

루트에서 `bash ./gradlew :service-batch:test :server-batch:test`로 격리 DB와 모의 응답 검사를 실행한다. 공개 응답 검사는 `HOTDEAL_PUBLIC_SMOKE=true bash ./gradlew :service-batch:test --tests '*HotdealPublicSmokeTest'`로 별도 실행한다. 공개 GET과 임시 메모리 H2만 사용한다. 원 게시판 전환 검사에서는 핫딜시트 403을 모의로 만들고 실제 루리웹 RSS를 읽는다. 운영 DB와 실제 메시지 전송은 사용하지 않는다.
