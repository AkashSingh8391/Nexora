@echo off
setlocal
cd /d "%~dp0"

REM ============================================================
REM Haawks Decloud — start both backend services, one command.
REM   core-app        :8080   (new console window)
REM   identity-service :8082  (new console window, started after
REM                            core so a FRESH database migrates
REM                            its V1 schema before identity's V4)
REM
REM Each service is first checked: if its port is already held, the
REM service is SKIPPED (a second bootRun just fails with
REM "Port already in use" / "BUILD FAILED" — the confusing failure).
REM
REM Config: reads .env at the repo root, then services/<svc>/.env
REM (Gradle dotenv loader in build.gradle.kts). Shell env vars set
REM below ALWAYS win over .env.
REM
REM Stop: Ctrl+C inside each window.
REM ============================================================

if not exist .env (
  echo [warn] .env not found at repo root.
  echo        Copy .env.example to .env and add the shared credentials,
  echo        or the services will fall back to local-postgres defaults.
  echo.
)

REM ── core-app on :8080 ─────────────────────────────────────
netstat -ano | findstr /C:":8080 " | findstr /C:"LISTENING" >nul 2>&1
if %errorlevel%==0 (
  echo [skip] core-app — port 8080 already in use (already running?).
) else (
  echo Starting core-app on :8080 ^(its own window, log stays there^)...
  start "Haawks core-app :8080" cmd /k "set SERVER_PORT=8080 && cd /d %~dp0 && gradlew.bat :services:core-app:bootRun"
)

REM ── identity-service on :8082 (5s later so core migrates first) ──
netstat -ano | findstr /C:":8082 " | findstr /C:"LISTENING" >nul 2>&1
if %errorlevel%==0 (
  echo [skip] identity-service — port 8082 already in use (already running?).
) else (
  echo Starting identity-service on :8082 in 5s ^(core migrates first^)...
  timeout /t 5 /nobreak >nul
  start "Haawks identity-service :8082" cmd /k "set SERVER_PORT=8082 && cd /d %~dp0 && gradlew.bat :services:identity-service:bootRun"
)

echo.
echo Health checks:
echo   core-app        http://localhost:8080/actuator/health
echo   identity-service http://localhost:8082/actuator/health
echo Swagger UI:
echo   http://localhost:8080/swagger-ui.html
echo   http://localhost:8082/swagger-ui.html
echo If a service shows "already running" it was already up and was left alone.
