@echo off
setlocal
set "WEBDIR=%~dp0clients\web"
set "PORT=5173"
cd /d "%WEBDIR%"

REM ============================================================
REM Haawks Decloud — start the web client, one command.
REM   Vite dev server on :5173 (its own console window)
REM   dev proxy -> identity :8082 / core-app :8080
REM
REM Config: clients/web/.env (via Vite loadEnv in vite.config.ts):
REM   HAAKWS_IDENTITY_PORT, HAAKWS_CORE_PORT, VITE_API_BASE_URL
REM
REM Node: the build baseline is Node 26 (see .nvmrc). With nvm:
REM   nvm use     <- runs this for you if nvm is on PATH.
REM
REM Stop: Ctrl+C inside the Vite window.
REM ============================================================

REM 1) If Vite is already up on :5173, don't start a second one
REM    (Vite would otherwise quietly move to :5174 and look "stuck").
netstat -ano | findstr /C:":%PORT% " | findstr /C:"LISTENING" >nul 2>&1
if %errorlevel%==0 (
  echo [skip] Port %PORT% is already in use — the frontend is likely already running.
  echo        Open http://localhost:%PORT% . To restart it, stop the existing Vite
  echo        window first (Ctrl+C), then run this again.
  pause
  exit /b 0
)

REM 2) Use the Node version pinned in .nvmrc (Node 26) if nvm is available.
where nvm >nul 2>nul
if %errorlevel%==0 (
  echo Using Node version from .nvmrc...
  nvm use
)

REM 3) Install dependencies on first run (node_modules is checked in clients\web).
if not exist "%WEBDIR%\node_modules" (
  echo First run - installing dependencies in clients\web...
  call npm install
)

REM 4) Launch Vite in its own window, cd'd into the web project dir.
echo Starting Vite dev server on :%PORT% (its own window)...
start "Haawks web :%PORT%" cmd /k "cd /d %WEBDIR% && npm run dev"

echo Open http://localhost:%PORT% in your browser.
echo (if a login/api call fails, the backend must be up — run start-all.bat)
