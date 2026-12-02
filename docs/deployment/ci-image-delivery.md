# CI와 이미지 발행 (#47)

서버가 없는 현재 범위는 GitHub Actions 검증과 GHCR 이미지 발행까지다.
`.github/workflows/ci.yml`이 PR, main/dev push, 수동 실행을 처리한다.

- 백엔드: 전체 단위·API·Testcontainers 테스트, bootJar, 청킹 비교 실험
- AI: 전체 오프라인 테스트·Ruff·분류/RAG 평가 및 PostgreSQL 통합 테스트
- 인코더: CPU tiny BERT 학습/재로딩 테스트 (유료 API/사전학습 다운로드 없음)
- 프런트엔드: 단위 테스트·빌드·모의 API 기반 desktop/mobile 브라우저 테스트
- 구성: 브랜치 규칙·복구/배포 스크립트·Compose·CodeRabbit 공식 스키마
- Compose: 격리 환경의 실제 HTTP 인증·DB·AI 분류·중단/복구 실험

`runtime.spec.ts`의 특수 RAG 충돌 fixture 브라우저 테스트는 일반 CI에서 skip된다.
이 테스트는 별도 fixture 서버가 필요하며 이번 로컬 검증에서는 desktop/mobile 모두 실행했다.
실제 외부 LLM 생성 정확도와 서버 배포는 이 CI의 검증 범위에 포함되지 않는다.

모든 선행 job이 성공한 **main**에서만 backend/frontend/ai 이미지를 GHCR에 발행한다.
PR에는 packages 쓰기 권한을 부여하지 않는다. main 병합 후 또는 main 수동 실행으로
`ghcr.io/umhye1/finguardai/{backend|frontend|ai}:<전체 commit SHA>`가 발행된다.
linux/amd64와 linux/arm64를 생성하며 latest 태그는 갱신하지 않는다.
현재 PR 브랜치 검증만으로 이미지가 이미 발행됐다고 볼 수 없다.
기존 production Compose의 로컬 빌드 방식은 유지하며 서버 연결·자동 배포는 후속 작업이다.

## CodeRabbit

`.coderabbit.yaml`은 한국어 리뷰, main/dev 대상 자동 리뷰와 영역별 지침을 설정한다.
공식 V2 JSON Schema로 검증한다. 설정 파일 커밋과 GitHub App 설치는 별개다.
App 설치 시 `Only select repositories → umhye1/FinGuardAI`로 제한한다.
설치 후 PR에 CodeRabbit 체크/리뷰가 표시되는지 확인해야 활성화가 검증된다.
설정은 사용 가능한 요금제 기능 범위 내에서 적용되며 유료 플랜 가입을 수행하지 않는다.

## 로컬 검증 (2026-12-02)

- 백엔드 38개 통과, bootJar/청킹 실험 성공
- AI 222개 통과(실제 PostgreSQL 통합 포함), Ruff 성공
- 프런트 단위 5개, 모의 API 브라우저 6개, 별도 실제 서비스 브라우저 2개 통과, 빌드 성공
- 브랜치 규칙 3개, 운영 스크립트 8개, 배포 스크립트 3개 통과
- 라우팅 회귀 28/28, 신고 의도 회귀 24/24, 분류/RAG 오프라인 보고서 생성
- Compose 1회 기동·백엔드/DB 복구·데이터 보존 통과; 단일 로컬 실험이며 SLA가 아니다.
- CodeRabbit V2 스키마 검증 통과

초기 청킹 단위 테스트 1개는 문단 경계 fixture가 탐색 구간보다 짧아 실패했다.
경계가 뒤쪽 절반에 위치하도록 fixture를 수정한 후 전체 테스트가 통과했다.
초기 캐시 호환 테스트는 누락된 json import를 수정한 후 전체 재실행했다.
실제 유료 AI 공급자 호출은 하지 않았다.
