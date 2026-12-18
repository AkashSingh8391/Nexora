# Build and automated test results

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

| Check | Result | Evidence |
|---|---|---|
| Backend build | Passed | `gradlew.bat --offline --no-build-cache --rerun-tasks build --console=plain` completed in 24 seconds. All 16 actionable tasks executed. |
| Backend tests | 30 passed | Five Gradle XML reports after the run recorded zero failures, errors or skips. |
| Web tests | 5 passed | `npm run test` ran the auth store suite with Vitest 4.1.12. |
| Web production build | Failed | `npm run build` completed the TypeScript step, then Vite 8.3.8 failed to resolve the stylesheet imported by LoginPage.tsx at line 9. |

### Backend test coverage

| Suite | Tests |
|---|---:|
| Core CompletionCriteriaTest | 6 |
| Core RBACServiceTest | 4 |
| Identity AuthControllerTest | 5 |
| Identity AuthServiceTest | 13 |
| Identity OtpServiceTest | 2 |

The six completion-criteria tests exercise permission evaluation, permission constants and annotation availability. Their name does not establish sprint acceptance. The service XML results are under `services/{core-app,identity-service}/build/test-results/test/`.

Core and identity produced executable jars. The admin, audit, billing, capture, connector and retention service directories contained no main Kotlin sources. Some audit functionality lives in core, identity and the shared library.

**Release impact.** No successful web production bundle came from this run. Restore or correct the login stylesheet reference and rerun the same build before promoting a frontend artifact.
