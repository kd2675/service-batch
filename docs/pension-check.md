# 연금복권720+ 당첨 확인

`LottoService.checkPension()`은 기존 `lotto.username` / `lotto.password`와 로그인 메서드를 사용한다. 설정값 변경은 없다.

## 호출과 결과

- 수동 API: `POST /lotto/api/pension/check` (service-batch 직접 호출 기준). 기존 `Auth-header` 인증이 필요하다.
- 배치 요청: `BatchServiceRequest.checkPension()`, `jobType: checkPension`.
- 자동 실행: **금요일 10:05, Asia/Seoul**, `prod` 환경만 실행한다. 목요일 추첨 결과를 다음 날 확인한다.
- 경로: `LottoScheduler → ServerCloudService → 기존 Gateway 동기 service 경로 → BatchApiServiceImpl → LottoServiceImpl → PensionLotteryCheck`.
- 완료 후 기존 복권 Mattermost 채널에 회차, 추첨일, 당첨번호, 보너스, 구매번호별 등수, 매수와 당첨금 요약을 보낸다. 일시금과 월 지급 연금은 분리하며 세전으로 표시한다.
- 조회/파싱/회차 검증에 실패하면 예외를 전달하여 API는 `500 / FAILED`를 반환한다. 정상 완료는 `200 / SUCCESS`다.

## 확인 범위와 방어 조건

1. 공식 `/pt720/result`의 **최신 발표 회차 한 개**를 확인한다. 활성 슬라이드, 회차 선택값, 회차 목록의 최댓값이 일치해야 한다. 추첨일이 미래거나 7일보다 오래됐으면 실패한다.
2. 로그인한 `/mypage/mylotteryledger`에서 상품 `LP72`, 당첨결과 전체, 오늘부터 89일 전까지(양 끝 포함 90일)를 조회한다. 기본 1주일 검색은 직전 금요일에 산 티켓을 놓칠 수 있다. 달 길이에 따라 90일을 넘는 `3개월` 버튼 대신 날짜를 직접 설정한다.
3. 모든 페이지를 순서대로 읽는다. 마지막까지 읽기 전에는 성공 결과를 보내지 않는다. 오래된 회차와 미래/미추첨 회차는 이번 당첨번호와 비교하지 않는다. 해당 회차 구매가 없으면 `구매가 없습니다`로 보고하며 낙첨과 구분한다.
4. 구매내역에서 조, 6자리 번호, 매수, 회차, 추첨일을 검증한다. 번호의 앞자리 0을 보존한다. 같은 번호를 따로 구매한 행도 합산한다. 사이트의 당첨/낙첨 표시와 계산이 모순되면 실패한다. 사이트가 `미확인`이면 공개 번호로 판정하고 그 사실을 메시지에 표시한다.
5. 1등은 조와 6자리 전부, 2등은 조를 제외한 6자리, 3~7등은 오른쪽부터 연속 5~1자리 일치다. 보너스는 조와 관계없이 6자리 일치다. 보너스와 하위 등수가 겹치면 최상위 당첨금만 적용한다.
6. 구매내역 티켓마다 번호가 표시되므로 운영 확인은 이 행을 읽는다. 한 거래의 여러 조를 함께 표시하는 팝업을 행마다 열어 중복 합산하지 않는다. 상세 메시지는 50행까지 표시하고 합계는 모든 행을 포함한다.

이 기능은 과거 모든 회차의 누적 당첨 확인이나 지급/수령 처리를 하지 않는다. 동일 API를 다시 실행하면 알림도 다시 전송한다. 신규 DB 테이블이나 마이그레이션은 없다.

공식 규칙: [연금복권720+ 소개](https://www.dhlottery.co.kr/pt720/intro), [추첨 결과](https://www.dhlottery.co.kr/pt720/result).

## 2026-09-21 검증

- 기존 계정으로 실제 Chrome 로그인, 구매내역 검색, 페이지 이동, 티켓 팝업을 확인했다.
- 새 Java 서비스의 `checkPension()`을 실제 Selenium Chrome으로 실행했다. 최근 90일 내역 4페이지를 끝까지 읽었다.
- 최신 333회(2026-09-17) 1등 `4조 008973`, 보너스 `050305`. 실제 구매한 1~5조 `800982` 5매는 모두 낙첨으로 계산되었고, 사이트 구매내역 및 티켓 팝업의 합계 0원과 일치했다. 334회 미추첨 내역은 제외됐다.
- 공식 사이트 ‘내 번호 당첨 확인’의 입력 칸과 결과 확인 버튼으로 아래 9개를 대조했다. 모두 Java 판정과 일치했다. 아래 당첨 번호는 **규칙 검증용 입력**이며 실제 구매 내역을 의미하지 않는다.

| 검증용 입력 | 사이트 판정 |
|---|---|
| 4조 008973 | 1등 |
| 1조 008973 | 2등 |
| 2조 108973 | 3등 |
| 3조 118973 | 4등 |
| 5조 111973 | 5등 |
| 1조 111173 | 6등 |
| 2조 111113 | 7등 |
| 1조 050305 | 보너스 |
| 1조 800982 | 낙첨(X) |

테스트는 인증 누락, API 실패 전파, 브라우저 정리, 배치 요청, prod 스케줄 분기, 전체 등수, 앞자리 0, 보너스 중복, 다른 회차 제외, 다음 페이지의 대상 티켓, 페이지 누락, 빈 내역과 화면 오류 구분을 검증한다. 기존 연금복권 구매 테스트도 함께 실행한다.

회귀 테스트 **56개**, 별도 활성화한 실계정 브라우저 테스트 **1개**가 모두 통과했다. `service-batch:bootJar`, `server-batch:bootJar` 빌드와 세 변경 저장소의 `git diff --check`도 통과했다. 전체 프로젝트의 DB 연동 테스트를 실행했다는 의미는 아니다.

실제 서비스 검증에서는 Mattermost만 mock으로 교체했다. 실제 구매, 실제 메시지 전송, DB 변경, 운영 배포는 실행하지 않았다. 따라서 운영 환경의 스케줄 실행 및 실제 알림 수신까지 검증한 것은 아니다.

## 재검증

루트(`/Users/harry/project/second`)에서 Java 21과 기존 Gradle wrapper를 사용한다.

```sh
bash ./gradlew :service-batch:test \
  --tests '*PensionLottery*Test' --tests '*LottoControllerTest' --tests '*BatchApiServiceImplTest' \
  :server-batch:test --tests '*LottoSchedulerTest' \
  :common-core:test --tests '*BatchServiceRequestTest' \
  :service-batch:bootJar :server-batch:bootJar
```

실계정 조회는 명시적으로 활성화한 경우에만 실행한다. 로그인은 `application.yml`의 기존 설정을 읽으며 환경변수 표현식도 해석한다. 일반 테스트에서는 아래 live test가 건너뛰어진다. `--rerun-tasks`로 Gradle이 이전의 생략 결과를 재사용하지 않게 한다.

```sh
RUN_PENSION_BROWSER_QA=true bash ./gradlew :service-batch:test \
  --tests '*PensionLotteryLiveTest' --rerun-tasks
```

실행 시 `service-batch/build/pension-browser-qa/report.txt`, `ledger.png`를 생성한다. 실패하면 `failure.png`를 저장한다. 계정 구매내역이 포함될 수 있으므로 build 산출물은 커밋하지 않는다. 테스트가 생성한 브라우저는 서비스의 `finally`에서 종료한다. 다른 Spring 컴포넌트나 운영 DB 연결 없이 실행되며 메시지 전송은 mock으로 검증한다.

배포할 때는 새 `common-core`를 포함해 빌드된 `service-batch`, `server-batch` 두 애플리케이션을 반영해야 API와 정기 실행이 함께 활성화된다.
