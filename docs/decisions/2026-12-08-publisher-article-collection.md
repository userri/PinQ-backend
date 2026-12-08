# 기사 원문 수집: 네이버 위장 스크래핑 → 언론사 직접 수집(robots·AI 거부 준수)

결정 2026-12-08. 코드: `news/client/PublisherAccessPolicy.java`, `news/client/PublisherArticleScraper.java`.

## 무엇이 문제였나

`NaverArticleScraper` 는 검색 API 의 `link`(n.news.naver.com)를 Chrome User-Agent 로 위장해 긁었다.

- n.news.naver.com 의 robots.txt 는 모든 봇에게 전체 경로를 금지한다.
- 같은 robots.txt 가 AI·RAG 용도를 따로 적어 금지한다. PinQ 는 본문을 LLM 에 넣어 문제를 만들므로 바로 이 용도다.
- User-Agent 위장은 금지 규칙을 알면서 피해 가는 구조다.

## 대안 비교

| 안 | 원문 후보 | 비고 |
|---|---|---|
| 스크래퍼 제거 | 0 (공공 보도자료만) | 같은 기사로 비교했을 때 요약은 원문의 3분의 1만 발행됐다(12 대 4) |
| **언론사 직접 수집, 규칙 준수 (채택)** | 아래 추정치 참고 | 수집기 이름을 밝히고, 사이트별 robots.txt 와 AI 거부 의사를 지킨다 |
| 라이선스(언론진흥재단 등) | 전부 | 비용 견적이 먼저 필요하다 |

## 규칙

1. **이름을 밝힌다.** User-Agent `PinQBot/1.0 (+https://finq.duckdns.org)`. robots.txt 판정에도 같은 이름(`pinqbot`)을 쓴다.
2. **robots.txt 를 따른다** (RFC 9309, crawler-commons 로 해석).
   - 4xx 는 제한 없음, 5xx·연결 실패는 전부 금지로 본다.
   - 판정 결과는 호스트별로 24시간 캐시한다. 연결 실패는 1시간 캐시한다.
3. **AI 거부를 따른다.** 다음 중 하나면 본문을 쓰지 않고 description 으로 생성한다.
   - robots.txt 가 AI 수집기(GPTBot, ClaudeBot, CCBot, Google-Extended, Bytespider, img2dataset 등 `PublisherAccessPolicy.AI_AGENTS`) 중 하나라도 그 기사 경로에서 막았다.
   - 받은 페이지에 "AI 학습·활용·이용 금지" 고지가 있다.
4. **"무단 전재·재배포 금지"는 막지 않는다.** 이 문구는 기사를 옮겨 싣지 말라는 뜻이다. PinQ 는 본문을 내보내지 않고, 개념 문제와 출처 링크만 낸다. 이는 법률 자문이 아니라 해석이며, 서비스로 공개하거나 수익화하기 전에 전문가 확인을 받는다.
5. **원문을 쓸 수 있는 후보를 먼저 처리한다.** 키워드별 검색 결과 안에서 robots 판정이 허용인 후보를 앞으로 보낸다. 이 판정은 캐시만 보고, 기사 페이지는 받지 않는다. 그래서 규칙 확인에는 LLM 비용이 들지 않는다.

## 영향 추정 (2026-12-08 실측)

최근 36일 생성 시도의 상위 40개 도메인에서 2건씩, 실제 기사 80건을 새 수집기로 받아 봤다.

| 결과 | 기사 | 이 도메인들의 과거 시도 비중 (1,988건) |
|---|---|---|
| 원문 확보 (SCRAPED) | 32 | 42% |
| AI 거부 (robots 또는 고지) | 40 (+ 인증서 문제로 robots 를 못 받은 이데일리·국민 4건, 둘 다 robots 로 AI 거부) | 56% |
| 본문 추출 실패 (SBS Biz: 본문을 자바스크립트로 그림) | 2 | 2% |

- 종전 원문 비율은 시도의 45%(1,362/3,044)였다.
  - 연합·매경·머니투데이·뉴스1·동아·서울신문 같은 큰 언론사는 대부분 AI 이용 금지를 고지한다.
  - 대신 네이버 링크가 없던 언론사(글로벌이코노믹, 지이코노미, 데일리안 등)의 원문을 새로 쓸 수 있게 됐다.
  - 그래서 비율은 비슷한 수준으로 추정된다.
- 상위 40개 도메인만 본 추정치다(시도의 65%). 배포 후에는 `content_source` 의 `DESC_ROBOTS`·`DESC_AI_OPTOUT` 값으로 실제 비율을 센다.

## 계측

`quiz_generation_attempt.content_source` 에 값을 2개 추가했다. 컬럼이 VARCHAR(16) 이라 마이그레이션은 필요 없다.

- `SCRAPED`: 언론사 페이지 원문. 2026-12-08 까지는 네이버 원문이었다.
- `DESCRIPTION`: 페이지를 받지 못했거나 본문 위치를 찾지 못했다.
- `DESC_ROBOTS`: robots.txt 가 금지했거나, robots.txt 를 받지 못했다.
- `DESC_AI_OPTOUT`: AI 수집기 차단 또는 AI 이용 금지 고지.

## 남은 일

- 이데일리·국민처럼 서버가 중간 인증서를 보내지 않는 사이트는 Java 가 TLS 검증에 실패한다. 그래서 robots 를 못 받아 수집하지 않는다(보수적으로 처리). JVM 에 `-Dcom.sun.security.enableAIAcaIssuers=true` 를 주면 받을 수 있다. 지금 확인된 두 곳은 어차피 AI 거부라 급하지 않다.
- crawl-delay 는 따르지 않는다. 하루 수십 건, 호스트당 몇 건 수준이라서다. 수집량이 늘면 다시 본다.
