@echo off
setlocal
cd /d "%~dp0"
where gradle >nul 2>nul
if errorlevel 1 (
  echo Gradle was not found.
  echo Open this folder in Android Studio, wait for Gradle sync, then choose Build ^> Build Bundle(s) / APK(s) ^> Build APK(s).
  pause
  exit /b 1
)
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
if errorlevel 1 exit /b %errorlevel%
echo.
echo APK output: app\build\outputs\apk\debug\app-debug.apk
pause
