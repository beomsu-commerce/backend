# ADR-100. 상품과 재고를 주문에서 꺼내 모듈 둘로 둔다

- 상태: 채택
- 날짜: 2027-01-01
- 변경: 2027-01-02 재고 행이 없는 상품을 상품 화면도 품절로 봄(#623). 5절의 해당 항목을 고침
- 이슈: #605
- 관련: [ADR-001](ADR-001-architecture-spring-modulith.md)(모듈형 모놀리스), [ADR-018](ADR-018-module-internal-packages.md)(모듈 공개 API), [ADR-029](ADR-029-deployment-unit-vs-service-boundary.md)(배포 단위와 저장소), [ADR-055](ADR-055-search-filters-in-engine-and-scale-limit.md)(검색 규모 한계), [ADR-080](ADR-080-media-gradle-submodule.md)(media 하위 모듈)

## 1. 맥락
- 상품, 상세, 재고, 검색이 `order/catalog`에 있음. `order` 모듈의 내부라 `ModularityTests`는 주문과 상품 사이의 호출을 보지 않음
- 클래스 파일 기준 의존(main 712fa976, `jdeps`)

| 방향 | 건수 | 내용 |
|---|---:|---|
| 상품 · 재고 → 주문 | 5 | 다섯 클래스가 `OrderException` 하나를 씀 |
| 주문 → 상품 · 재고 | 24 | 주문 흐름, 다른 모듈에 내주는 조회 클래스, 상품 화면 컨트롤러 |

- 홈, 찜, 쇼츠는 상품 조회만 쓰면서 `order`에 의존한다고 선언함
- 주문 흐름이 쓰는 것은 이미 둘로 갈림
  - 주문 생성(`CheckoutService`)은 상품의 이름, 가격, 판매자와 재고 확인 · 예약
  - 승인, 취소, 만료, 재고 확인(`CheckoutTx`, `CancelTx`, `OrderExpiryTx`, `StockCheckService`)은 재고만

## 2. 판정 기준
재기 전에 #605에 적은 그대로

1. 필수: 상품 · 재고 → 주문 의존 0건(클래스 파일 기준), 모듈 순환 0건, `ModularityTests` 통과
2. 필수: 결제 확정과 재고 차감이 한 DB 트랜잭션. 기존 통합 시험의 단언을 바꾸지 않고 통과
3. 필수: API 응답, DB 표, 설정 키, 지표 이름, 예외 코드가 그대로
4. 1~3을 지키는 안 가운데 새로 생기는 빌드 파일과 저장소가 가장 적은 안
5. Gradle 하위 모듈은 주문 파일 하나를 고친 뒤의 컴파일이 30% 이상 짧거나, 패키지 모듈의 시험이 막지 못하는 역방향 의존이 있을 때만
6. 재고를 따로 떼는 조건: 재고 → 상품 의존 0건, 상품이 재고에서 읽는 조회 메서드 세 개 이하, 요청마다 나가는 질의 수가 그대로

### 기준 2에 둔 예외
- 상품과 재고가 `OrderException`을 쓰지 못하면(기준 1) 재고 부족 예외의 자바 타입이 바뀜. 기준 1과 2의 뒤 문장을 글자 그대로 함께 지킬 수 없음
- 예외 타입을 적은 단언과 `catch`만 새 타입으로 바꿈. 예외 코드, HTTP 상태, DB 행과 수량의 단언은 그대로 둠
- 대상: `StockReservationAtPaymentIntegrationTest`, `StockReservationAtOrderIntegrationTest`, `StockReservationCheckIntegrationTest`, `OrderAfterForceCancelScenarios`, 단위 시험 `StockTest`, `CatalogQueryServiceTest`, `PaymentSagaSimulationTest`
- 주문이 재고 예외를 잡아 `OrderException`으로 바꿔 던지면 단언을 안 고쳐도 됨. 호출하는 곳마다 변환이 생기고 실제 원인이 가려져 고르지 않음

## 3. 상품과 검색의 자리

| 안 | 기준 1~3 | 새 빌드 파일 · 저장소 · 배포 | 판단 |
|---|---|---:|---|
| 지금 그대로 | 역방향 5건. 검사도 없음 | 0 | 기준 1에서 탈락 |
| 최상위 패키지 모듈 | 지킴 | 0 | 채택 |
| Gradle 하위 모듈 | 지킴 | 1 이상 | 기준 5에 걸리는 이득을 찾지 못함 |
| 저장소 분리, 라이브러리로 게시 | 지킴 | 저장소 1, 게시 절차 1 | 기준 4에서 탈락. 주문과 함께 바뀌는 변경이 PR 둘과 버전 올리기가 됨 |
| 저장소 분리, 상품과 검색만 서비스로 | 재고가 남으므로 기준 2는 지킬 수 있음. 내부 호출이 API가 됨 | 저장소 1, 배포 1 | 기준 4에서 탈락 |
| 저장소 분리, 재고까지 서비스로 | 기준 2가 깨짐 | 저장소 1, 배포 1 | 기준 2에서 탈락 |

### 잰 값
임시 작업 폴더에서 클래스를 옮겨 잼. Apple Silicon 32GB, Gradle 8.12, `--max-workers=2`

| 항목 | 값 | 잰 구조 |
|---|---|---|
| 상품 → 주문, 재고 → 주문, 재고 → 상품 | 0, 0, 0 | 5절의 구조 |
| 상품 → 재고, 주문 → 상품, 주문 → 재고 | 3, 2, 11 | 5절의 구조 |
| `ModularityTests` | 재고만 옮긴 단계와 상품까지 옮긴 단계 모두 통과 | 5절의 구조 |
| `CheckoutTx`에 메서드 하나를 더한 뒤 다시 컴파일한 클래스 | 24개. 옮기기 전에도 24개 | 패키지만 옮긴 구조와 main |
| 그때 `compileJava` 명령 전체 | 6.1초(3회) | 패키지만 옮긴 구조 |
| 깨끗한 `compileJava` 명령 전체 | 9.2~9.4초(3회) | 패키지만 옮긴 구조 |

- 의존 수는 두 모듈을 모두 옮긴 코드에서 2027-01-02에 다시 셈. `compileJava` 결과(`commerce/build/classes/java/main`)를 `jdeps -verbose:class`로 읽고, 두 모듈에 걸친 (쓰는 클래스, 쓰이는 클래스) 쌍을 셈. 중첩 클래스는 따로 셈(`ProductCatalogFacts`와 `ProductCatalogFacts$OrderableProduct`는 둘)
- 하위 모듈을 만들어 재지는 않음. 주문 파일을 고칠 때 상품 클래스가 다시 컴파일되지 않으므로 줄일 시간이 거의 없다고 추론함. 시험 코드의 컴파일 시간은 재지 않음
- 일부러 넣은 위반 셋(상품 → 주문 공개 클래스, 재고 → 상품, 허용 목록에 `order`를 적은 상품 → 주문)을 `ModularityTests`가 모두 막음. 셋째는 순환으로 걸림

## 4. 재고의 자리

| 안 | 판단 |
|---|---|
| 주문에 남김 | 상품(목록, 상세, 검색)이 재고를 읽으므로 상품 → 주문 의존이 남아 기준 1에서 탈락 |
| 상품과 한 모듈 | 기준 1~6을 모두 지킴. 공개 타입과 모듈이 하나씩 적음 |
| 따로 한 모듈(채택) | 기준 1~6을 모두 지킴 |

- 기준은 뒤의 두 안을 가르지 못함. 따로 두는 쪽은 판단으로 고름
  - 재고가 상품을 부르면 시험이 막음. 한 모듈이면 보이지 않음
  - 상품 코드가 재고를 바꾸는 메서드에 닿지 못함. 한 모듈이면 `StockRepository`가 그대로 열려 있음
- 대가는 모듈 하나와 조회 클래스 `StockLevels` 하나
- 주문은 주문 생성 때문에 어차피 상품에 의존함. 재고를 떼어도 주문의 허용 목록은 줄지 않음
- 다른 회사의 글에서도 재고를 상품과 주문 밖에 둔 곳이 많음. 대개 별도 시스템이라 정합을 맞추는 비용을 함께 짐
  - [vivo 2023](https://www.cnblogs.com/vivotech/p/17202501.html): 재고를 상품 시스템에서 떼고 상품 쪽에 남은 사본을 변경 이벤트로 맞춤
  - [Shopify 2026](https://shopify.engineering/scaling-inventory-reservations): 재고 예약을 Redis에서 재고 원장과 같은 MySQL로 옮겨 예약과 확정을 한 트랜잭션으로 묶음
- 이 저장소는 모듈만 나누고 DB와 프로세스는 하나로 둠. 재고 메서드는 지금처럼 호출한 쪽의 트랜잭션에 합류함

## 5. 결정
```
order ──→ catalog ──→ inventory ──→ queue
  └─────────────────────↑
```

| 모듈 | 허용 의존 | 밖에 내주는 것 | 안에 두는 것 |
|---|---|---|---|
| `inventory` | `shared`, `queue` | `StockReservationService`, `StockDeductionService`, `StockAvailabilityFacts`, `StockLevels`(상품이 읽는 조회 셋), `ExperimentStockChurn`, `InventoryException` | `Stock`, `StockReservation`, 리포지토리 둘, `QueueStockGate` |
| `catalog` | `shared`, `inventory` | `ProductCatalogFacts`, `CatalogException` | 상품, 카테고리, 리뷰, 패싯, `search`, `web`(`CatalogController`) |
| `order` | 지금 것 + `catalog`, `inventory` | 상품과 재고 클래스를 뺀 나머지 | |

- `home`, `wishlist`, `shorts`는 `order` 대신 `catalog`에 의존. `recommendation`과 `live`는 `catalog`를 더함. 추천은 `inventory`도 씀
- `StockLevels`는 재고 행이 없는 상품을 답에서 뺌. 여러 상품은 `Map`에 없고 한 상품은 빈 `Optional`
  - 행이 없는 상품은 상품 화면, 검색, 주문, 추천이 모두 품절로 봄. 구매 가능은 재고 행이 있고 수량이 0보다 큰 상품. 읽기에 실패하면 빈 답 대신 예외가 올라감
  - `StockAvailabilityFacts`는 팔 수 없는 id를 돌려주는 조회라 따로 둠
- 주문 생성이 읽는 상품 값은 `ProductCatalogFacts`에 한 상품 조회 하나(이름, 가격, 판매자)를 더해 내줌. 없으면 빈 `Optional`이고 `CheckoutService`가 지금처럼 `OrderException`을 던짐
  - 주문 줄마다 한 번씩 읽는 지금 방식을 그대로 둠. 묶어서 읽으면 잘못된 줄이 여럿일 때 먼저 나오는 오류가 달라질 수 있음
  - `ProductRepository`를 공개하면 밖에서 가격을 고칠 수 있게 됨(ADR-018과 같은 이유)
- 예외는 모듈마다 둠. 코드와 문구는 그대로
  - HTTP 상태는 코드로 정해지고(`GlobalExceptionHandler`) 취소 실패 기록도 `DomainException`의 코드를 적으므로 바뀌지 않음
  - `CancelService.pending`은 예외가 `OrderException`인지로 202 응답의 문구를 가름. 재고 예외도 같은 문구가 나가도록 `InventoryException`을 더함. `DomainException`으로 넓히면 결제와 포인트 예외의 문구까지 바뀜
- `CatalogDocs`의 색인 SQL은 `products`와 `stock`을 조인한 채로 둠. 둘로 나누면 재색인의 질의 수가 늘어남. 모듈 시험이 보지 못하는 결합이라 여기 적음
- 검색어 없는 목록과 패싯의 품절 제외(#612)도 `ProductRepository`의 네이티브 SQL이 `stock`을 읽음. `exists`로 `product_id`와 `quantity`만 읽고 쓰지 않음. 모듈 시험이 보지 못하므로 두 열을 바꿀 때 `CatalogDocs`와 함께 고침
  - 품절 id를 `StockLevels`로 받아 `not in`으로 빼는 안은 품절이 늘수록 요청마다의 전송량과 SQL이 커짐. 상한을 두면 상한을 넘는 품절이 섞임
  - `inStock`이 없거나 false인 요청의 질의는 그대로임

## 6. 저장소를 떼는 조건
지금은 떼지 않음. 저장소를 나눴다가 [다시 합친 곳](https://engineering.block.xyz/blog/from-polyrepo-fragmentation-to-monorepo-leverage)이 적은 비용은 조율과 의존성 버전 충돌이었음. 저장소를 나눈 글의 전제는 전담 팀과 독립 배포였고 여기에는 없음

| 대상 | 다시 정할 때 |
|---|---|
| 검색을 별도 프로세스로 | 판매 중인 상품이 80만 건을 넘을 때(ADR-055의 한계는 100만 건). 또는 ADR-056의 반영 지연 실측을 다시 돌려 p95가 3초를 넘을 때 |
| 검색 저장소 | 별도 프로세스가 된 뒤, 한 분기에 병합된 PR 가운데 `catalog/search`만 고친 것이 상품 · 재고도 함께 고친 것보다 많은 일이 두 분기 이어질 때. 변경 경로로 셈 |
| `data/` | `DataSchemaContractMySqlTest` 대신 다른 저장소에서도 돌 수 있는 계약 검사(스키마 레지스트리 등)가 생기고, 이 영역만 고치는 사람이 따로 생길 때 |
| 재고 서비스 | 결제와 재고를 한 DB에 둘 수 없게 될 때. 그때는 예약 · 보상 · 대사를 새로 설계하는 별도 결정 |

## 7. 대가
- 로거 이름과 스택의 패키지가 바뀜. 지난 로그를 패키지 이름으로 찾던 질의는 옛 이름도 함께 봐야 함
- 지난 실측 기록과 이미 낸 글의 클래스 경로는 옛 이름으로 남음(ADR-049와 같은 이유로 고치지 않음)
- 모듈이 둘 늘어 PR마다 도는 통합 시험의 범위가 달라짐(#278). 재고를 고치면 재고에 의존하는 모듈의 시험이 모두 돎
- 모듈 시험은 SQL 조인을 보지 못함. `CatalogDocs`와 대사의 불변식 질의가 그런 자리임
- 상품과 재고 예외의 HTTP 상태는 `order/web/GlobalExceptionHandler`가 정함. 클래스 의존은 없지만 실행 때는 주문 쪽에 기댐. 다른 모듈도 이미 같음
  - 상품, 찜, 쇼츠가 `order`에 의존하지 않게 되어, 상태표만 고친 PR에서는 그 모듈들의 통합 시험이 돌지 않음. 상품 없음(404)과 재고 부족(409)은 `CatalogInventoryErrorStatusTest`로 고정
- 색인 반영 지연을 늘 재는 경보는 없음. 6절의 조건은 실측을 다시 돌려 확인해야 함
