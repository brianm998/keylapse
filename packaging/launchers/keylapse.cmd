@echo off
rem The `keylapse` command inside the installed Windows package. It uses the package's own Java runtime and the
rem tools in the package's resources folder. It lives in <resources>\cli.
setlocal
set "HERE=%~dp0"
set "RESOURCES=%HERE%.."
"%HERE%..\..\..\runtime\bin\java.exe" "-Dcompose.application.resources.dir=%RESOURCES%" -cp "%HERE%lib\*" io.github.brianm998.keylapse.cli.MainKt %*
exit /b %ERRORLEVEL%
