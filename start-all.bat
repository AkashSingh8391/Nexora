@echo off
setlocal
cd /d "%~dp0"
REM ============================================================
REM Whole project, one command:
REM   start-backend  - core-app :8080 + identity-service :8082
REM   start-frontend - Vite dev server :5173
REM Each part checks its own ports and skips anything already running.
REM ============================================================
call start-backend.bat
echo.
call start-frontend.bat
echo.
echo Everything that wasn't already up is now launching:
echo   http://localhost:5173            (web)
echo   http://localhost:8080/swagger-ui.html
echo   http://localhost:8082/swagger-ui.html
