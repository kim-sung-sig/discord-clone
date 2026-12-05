# SEC01 의존성 보안 수정 검토 기록

- 작업 브랜치 `task_SEC01-ci-dependency-updates`
- base origin/main SHA `57c8b4e18174d2c40de69d68d6d68aa65a68f446`
- reviewed content SHA `2026bc6eac0ef8c720f5dd1efc1db99f50740308`
- 검토한 Git 트리 `51204be9bbeff71ad3793256354ab99e4ea07b3d`

## 작업 범위

PR #31과 기준 main에서 공통으로 차단된 `cross-spawn`, `tar`, `ws`를 패치한다. 변경 파일은 루트 매니페스트·락파일, `vendor/ci-dependency-patches/node-pre-gyp-tar/`의 두 파일, 해당 호환성 회귀 테스트다. `@mapbox/node-pre-gyp`의 스트림·콜백 호출만 어댑터로 연결하고, 보안 게이트와 허용 목록은 그대로 유지한다.

## 독립 리뷰

| 리뷰 | 기준 | 대상 SHA | 점수 | P0/P1/P2 | 판정 |
| --- | --- | --- | ---: | --- | --- |
| 명세 | Implementation Review | `2026bc6eac0ef8c720f5dd1efc1db99f50740308` | 98/100 | 0/0/0 | 승인 |
| 품질·보안 | Implementation Review | `2026bc6eac0ef8c720f5dd1efc1db99f50740308` | 95/100 | 0/0/0 | 승인 |

1차 리뷰에서 추출 오류 후에도 성공으로 해석되는 `close`가 발생하는 P1을 재현했다. 실패 테스트에서 `error, close` 순서를 확인한 뒤 성공 완료에만 `close`를 전달하도록 수정했다. 수정본에서 정상 스트림·파일 추출과 실패 시 오류 전파를 확인했고, 두 리뷰어가 새 트리를 다시 확인했다.

## 검증

검증 대상 SHA는 `2026bc6eac0ef8c720f5dd1efc1db99f50740308`다. 검토·검증한 스테이징 트리가 내용 커밋의 트리와 일치한다.

| 검증 | 결과 |
| --- | --- |
| Node 22.23.5 / npm 10.9.11 `npm ci` | 설치 성공 |
| `pwsh qa/security-gate.contract.ps1` | 통과 |
| `pwsh qa/security-gate.ps1` | 차단 항목 45건에서 0건으로 감소. SBOM에 정식 `cross-spawn@7.1.2`, `tar@8.1.2`, `ws@8.23.1` 포함 |
| `npm run openapi:check`, `CI=true npm test --workspaces`, 웹 작업공간 빌드 | 모두 통과 |
| `git diff --check` | 통과 |

기존 정책에서 차단하지 않는 중간·낮음 등급 항목은 남아 있다. `node-pre-gyp`의 공식 릴리스가 tar 8 호출 형태를 지원하면 호환 어댑터를 제거할 수 있다.
