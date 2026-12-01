@echo off
setlocal
set "RESULT=1"

pushd "C:\Users\leste\OneDrive\Documents\School-parking-management-system-main" || exit /b 1

rem Change only the database name to the test database.
set "PARKING_DB_URL=%PARKING_DB_URL:/parking_kaboss=/parking_kaboss_test%"

if not defined PARKING_DB_URL goto unsafe
if not defined PARKING_DB_USER goto unsafe
if not defined PARKING_DB_PASSWORD goto unsafe

powershell -NoProfile -Command "$u=$env:PARKING_DB_URL; if ($u -cmatch '^jdbc:mysql://[^/]+/parking_kaboss_test(?:\?.*)?$') { exit 0 } else { exit 1 }"
if errorlevel 1 goto unsafe

set "OUT=%TEMP%\ParkingSlotTest-%RANDOM%-%RANDOM%"
mkdir "%OUT%"
if errorlevel 1 goto cleanup

powershell -NoProfile -Command "$root=(Get-Location).Path; $files=Get-ChildItem -Path src,tests -Recurse -Filter *.java | ForEach-Object { $_.FullName.Substring($root.Length + 1).Replace('\','/') }; [IO.File]::WriteAllLines('%OUT%\sources.txt', $files, [Text.Encoding]::ASCII)"
if errorlevel 1 goto cleanup

javac --release 21 -encoding UTF-8 -cp "lib\mysql-connector-j.jar" -d "%OUT%" @"%OUT%\sources.txt"
if errorlevel 1 goto cleanup

java -cp "%OUT%;lib\mysql-connector-j.jar" database.ParkingSlotPersistenceIntegrationTest
set "RESULT=%ERRORLEVEL%"
goto cleanup

:unsafe
echo Refusing to run: database URL or credentials are invalid.
set "RESULT=2"

:cleanup
if defined OUT rmdir /s /q "%OUT%" 2>nul
popd
endlocal & exit /b %RESULT%