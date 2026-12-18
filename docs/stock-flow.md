# 코스피 수급 웹훅 운영 가이드

본인만 사용하는 Mattermost에서 KRX 거래분을 기준으로 코스피 종목별 수급을 저장한다. 채팅 요청은 확정된 DB 자료만 읽는다. 기준일과 순매수 단위를 출력하고 같은 질의는 각 워커에서 최대 45초간 재사용한다. 다른 워커에서 새 거래일이나 정정본을 적재하면 이후 조회부터 변경된 버전을 사용한다.

## 명령어

| 입력 | 동작 |
|---|---|
| `$개미` · `$외국인` · `$기관` · `$연기금` · `$사모펀드` | 마지막 확정일의 주체별 순매수대금 상위 10개와 일간 등락률 |
| `$수급 삼성전자` · `$수급 005930` | 현재 수집 대상에서 종목 검색, 최근 5거래일 일별 수급과 합계. 기금과 사모펀드는 기관 세부 표로 분리 |
| `$개미지표` · `$개미지표 120` | 개인 순매수대금 상위 10종목의 이후 성과. 기본 60개 선정일, 숫자는 1~500개 |
| `$개미지표 강도` | 당일 거래대금 대비 개인 순매수액 비율로 전체 대상에서 10종목 선정. 기본 60개 선정일 |
| `$매집` | 최근 확정일까지 동일 주체가 5거래일 이상 연속 순매수한 종목. 0, 순매도, 미편입일에 연속 기록이 끊긴다 |
| `$손절` | 주가 하락, 개인 순매도, 개인 수급 강도 표준점수 ≤ −2 조건이 모두 성립한 종목. 손실 실현 여부는 알 수 없다 |
| `$이상수급` | 다섯 주체 중 순매수이면서 수급 강도 표준점수가 +2 이상인 종목과 해당 주체 |

`$연기금`은 한투 원천 분류인 `fund_ntby_tr_pbmn`을 사용한다. 응답에는 **기금(한투)**으로 표시하며, 다른 공급자의 ‘연기금 등’과 같은 범위라고 가정하지 않는다. 사모펀드는 `pe_fund_ntby_tr_pbmn`이다.

표준점수는 당일을 뺀 직전 20거래일의 순매수액/거래대금 평균과 모집단 표준편차를 사용한다. 21개 연속 관측치, 양의 거래대금, 0보다 큰 기준 표준편차가 필요하다. 기관과 그 하위 주체는 개별 신호로 표시한다.

개미지표는 선정일 종가부터 1·5·20거래일 뒤까지의 배당 제외 주가 변화를 추적한다. 개인의 실제 계좌 수익률이나 장 마감 후 매수 전략 성과를 뜻하지 않는다. 순매수가 양수인 종목만 포함하며 동률은 종목코드 순이다. 각 날짜 안에서 종목을 동일 비중으로 평균한 뒤 날짜별로 동일 비중을 준다. 코스피 대비 차이는 %p이며 지수 상회일은 일별 평균이 지수를 초과한 날짜 수다.

가장 긴 평가 가능 기간으로 선정일을 통일한다. 수집 초기는 1일, 5일부터 보여주며 21거래일째부터 20일 평가까지 완료된 날짜로 전환한다. 60개 선정일 전체에는 최소 80거래일, 120개에는 140거래일이 필요하다. 보유 기간 중 한 종목이라도 가격 비율이 없으면 해당 선정일 전체를 미평가 처리한다. 순매수 종목이 없는 날도 제외한다. 요청한 수만큼 평가 가능한 선정일을 찾을 때까지 과거로 더 거슬러 올라간다. 실제 평가 수와 건너뛴 미평가 일수를 함께 표시한다. 정정 후에는 저장된 일별 순위와 가격 비율을 다시 읽어 반영한다.

## Java 배치 실행 경로

`server-batch`의 `StockFlowScheduler`가 `server-cloud`를 통해 `importStockFlow`를 비동기로 호출한다. `service-batch`의 [FlowCollector](../src/main/java/com/service/batch/service/market/flow/FlowCollector.java)가 한국투자증권(KIS) 실전 REST 인증, 수집, 검증, DB 적재를 수행한다. 별도 Python 프로세스, 호스트 cron, JSON 파일과 공유 마운트는 사용하지 않는다. 기존에 별도로 등록한 수집기가 있다면 중복 호출을 막기 위해 전환 시 중지한다.

## 최초 설정과 배포 순서

1. [한국투자증권 Open API](https://apiportal.koreainvestment.com/about-howto)에서 개인 실전용 App Key와 App Secret을 발급한다. 핵심 종목별 수급 조회는 모의계좌를 지원하지 않는다. 워커에서 `openapi.koreainvestment.com:9443` 및 `new.real.download.dws.co.kr:443`로 HTTPS 통신할 수 있어야 한다. 주문 권한을 사용하는 API나 별도 수신 포트는 쓰지 않는다.
2. CRAWLING 마스터에 [stock_flow.sql](../src/main/resources/db/ddl/stock_flow.sql)을 한 번 적용한다. 기존 두 테이블이 있더라도 세 작업 테이블이 추가되므로 다시 적용한다. 앱 기동 시 자동 적용되지 않는다. 수집용 DB 계정의 조회·삽입·갱신·삭제 권한을 확인한다.
3. 운영·백업 워커 10180, 10181, 10182에 동일한 `service-batch/.env` 설정을 적용한다. 배포 환경에서 `SERVICE_BATCH_ENV_FILE`을 지정했으면 해당 파일을 사용한다. 키는 따옴표 없이 입력하고 파일 권한은 0600으로 유지한다. Gradle·IDE 실행은 같은 이름의 환경변수를 직접 주입한다. 아래 값은 자리 표시자다.

```dotenv
KIS_APPKEY=발급받은값
KIS_APPSECRET=발급받은값
STOCK_FLOW_DAILY_BUDGET=2500
STOCK_FLOW_REQUESTS_PER_SECOND=2
STOCK_FLOW_CHANNELS=bot,bob
```

4. `service-batch`에서 `bash deploy/check-credentials.sh --stock-flow`로 설정 형식을 검사하고 모든 워커를 새 버전으로 배포한다. 두 키가 있으면 개인 웹훅 조회가 활성화된다. 적재 중 조회를 막으려면 `STOCK_FLOW_PUBLISH=false`를 설정한다. 키가 없는 읽기 전용 환경에서 기존 DB 조회만 열려면 `true`를 지정한다. `bot`은 `/service/batch/webhook/cmd`, `bob`은 `/service/batch/webhook/`의 응답 경로다.
5. 마지막으로 `server-batch/.env` 또는 `SERVER_BATCH_ENV_FILE`에 `STOCK_FLOW_SCHEDULE=true`를 지정해 배포한다. 운영 프로필에서 평일 20시 30분과 22시, 매일 06시 KST에 실행한다. 오전에는 전날까지의 미완료 작업만 재개한다. 이미 확정된 날은 새 정정 계획이 없으면 다시 수집하지 않는다. 스케줄을 끄려면 이 값을 false로 변경하고 컨테이너를 재생성한다. 이미 실행 중인 작업에는 적용되지 않는다.

### 기존 자료가 있는 경우

한투 단독으로 동작한다. `SELECT source_id, COUNT(*) FROM STOCK_FLOW_DAY GROUP BY source_id`와 미완료 계획을 확인한다. 다른 출처의 이력이 있으면 수집과 웹훅 표시를 중단한다. 다른 출처의 진행 상태도 명단 해시가 일치하지 않으므로 이어받지 않는다. 전환 전 모든 워커에서 기존 작업을 멈추고 기존 자료를 별도로 보존한 뒤 한투 전용의 비어 있는 수급 테이블에서 시작한다. 기존 자료를 한투로 재분류하지 않는다.

## 수집과 복구

- [코스피 지수 일봉](https://apiportal.koreainvestment.com/apiservice-apiservice?/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice)에서 `U`, `0001`의 지수 종가와 직전 거래일을 조회한다. 20시 이후 당일 거래일이 확인되면 [공개 종목 마스터](https://github.com/koreainvestment/open-trading-api/blob/main/stocks_info/kis_kospi_code_mst.py)를 다운로드한다. ZIP 내부 파일의 일자가 당일인지 확인한다. CP949 고정폭 필드 중 주식 그룹 ST, 시가총액 규모 1~3, 거래정지 N, 우선주 구분 0인 종목을 사용한다.
- [종목별 투자자매매동향](https://apiportal.koreainvestment.com/apiservice-apiservice?/uapi/domestic-stock/v1/quotations/investor-trade-by-stock-daily)은 KRX 시장 J의 `output2`에서 날짜별 순매수대금을 읽어 백만원에서 원으로 환산한다. 당일 자료는 가집계일 수 있다. DB에 저장한 날짜는 내부 검증 완료를 의미하며 이후 원천 정정이 있을 수 있다.
- [종목 일봉](https://apiportal.koreainvestment.com/apiservice-apiservice?/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice)은 수정주가 옵션 0으로 조회한다. 일봉의 거래대금(원)을 분모로 쓰며 수급 응답의 거래대금은 원 또는 백만원 표기와 대조한다. 거래량과 원주가 고가·저가로 검산해 단위가 맞지 않으면 중단한다. 전일 가격이 없거나 0인 경우와 무거래일은 가격 비율을 null로 둔다.
- 같은 BATCH DB의 MySQL 명명 잠금으로 중복을 막는다. 기본 초당 2회다. [호출 제한 공지](https://apiportal.koreainvestment.com/community/10000000-0000-0011-0000-000000000001/post/d0d1a83f-6f8d-4437-9700-6d26702fd989)에 따라 신규 제한 종료를 확인한 뒤 같은 계좌의 다른 프로그램 사용량을 고려해 조정한다. 허용 설정 범위는 1~18이다.
- KST 하루 2,500회는 같은 CRAWLING DB를 쓰는 모든 워커의 자체 기본 예산이다. 인증 및 재시도는 전송 전에 차감하고, 공개 ZIP 요청은 제외한다. 워커 메모리에 만료 전까지 토큰을 재사용한다. HTTP 429, 일시적인 통신·서버 오류와 EGW00201에는 최대 3회 재시도한다. 777종목이 한 페이지씩이면 인증·지수 포함 1,556회로 초당 2회에서 약 13분 이상 걸린다.
- `STOCK_FLOW_PLAN`에 거래일·버전·예상 건수·직전 거래일·지수·명단 해시, `STOCK_FLOW_STAGE`에 종목별 명단과 수집 결과를 저장한다. `turnover IS NULL`인 종목만 재개한다. 모든 종목이 검증되면 같은 트랜잭션에서 `STOCK_FLOW_DAY`와 `STOCK_FLOW_DAILY`를 갱신하고 그날의 작업 행을 정리한다. 중단 시 기존 확정본과 진행 상태를 유지한다.
- 거래일이 누락되면 이후 날짜를 연결하지 않는다. 과거 자료는 당일의 실제 명단이 필요하다. 최초 적재 시 과거 이력이 자동 생성되지 않는다. 한투 키와 종목 데이터는 채팅·Git·배치 요청 본문에 넣지 않는다.

## 과거 자료와 정정

검증한 거래일별 명단이 있을 때만 아래 두 INSERT를 한 트랜잭션으로 실행한다. 아래는 바인딩 변수의 형태를 보여주는 예시다. 각 날짜마다 명단 행 수와 expected_count가 같아야 한다. 최초 버전은 1, 정정은 기존보다 큰 정수를 사용한다. 거래일 사이에 빠진 모든 날짜의 계획을 준비한다.

```sql
START TRANSACTION;
INSERT INTO STOCK_FLOW_PLAN (trade_day, revision, stock_count)
VALUES (:trade_day, :revision, :expected_count);
-- 검증한 명단의 각 종목마다 한 행을 추가한다.
INSERT INTO STOCK_FLOW_STAGE (trade_day, code, stock_name)
VALUES (:trade_day, :code, :stock_name);
COMMIT;
```

다음 실행에 같은 종목의 여러 날짜가 수급·가격 페이지를 공유한다. 수정주가가 바뀌었다면 영향을 받는 일별 비율도 정정한다. 진행 중 명단·지수·직전일이 달라지면 수집을 중단한다. 원인을 확인한 뒤 해당 날짜의 미완료 계획만 정리하고 올바른 명단으로 다시 준비한다. 계획 삭제 시 해당 날짜의 작업 행도 삭제된다.

## 운영 검증

```sql
SELECT kst_day, used_calls FROM STOCK_FLOW_QUOTA ORDER BY kst_day DESC LIMIT 5;

SELECT p.trade_day, p.revision, p.stock_count, COUNT(s.turnover) AS collected
FROM STOCK_FLOW_PLAN p LEFT JOIN STOCK_FLOW_STAGE s ON s.trade_day = p.trade_day
GROUP BY p.trade_day, p.revision, p.stock_count ORDER BY p.trade_day DESC;

SELECT d.trade_day, d.revision, d.stock_count, COUNT(s.code) AS actual_count
FROM STOCK_FLOW_DAY d LEFT JOIN STOCK_FLOW_DAILY s ON s.session_no = d.session_no
GROUP BY d.trade_day, d.revision, d.stock_count ORDER BY d.trade_day DESC LIMIT 5;
```

작업의 반환 상태와 실제 적재 건수를 함께 확인한다. `$개미`와 `$수급 종목코드`의 금액, 기준일, 부호를 원천 자료와 대조한다.

저장소 루트에서 `bash ./gradlew :service-batch:test :server-batch:test`로 검증한다. 테스트에는 모의 한투·Mattermost 응답과 MySQL 호환 모드의 H2를 쓴다. 실제 운영 MySQL 잠금, 한투 인증·마감 시점, 대상 명단과 수정주가, 실채널 표시는 운영 환경에서 별도로 확인한다.
