@echo off
rem ALang launcher in the release archive for Windows (cmd.exe and PowerShell): runs lib\alang.jar
rem with Java 25 or newer (JAVA_HOME, else java on PATH). bin\alang is the same launcher for sh.
rem
rem Java reads command-line arguments in the Windows code page, and cmd.exe and PowerShell can drop
rem the double quotes inside a JSON argument on its way to a batch file. So give `alang call` its
rem arguments on stdin, as UTF-8: run `alang call prog.al tool -` with a JSON file redirected into it
rem in cmd.exe, or piped into it from Get-Content in PowerShell. (No redirection or pipe characters
rem in these comments: cmd.exe might act on them.)
setlocal
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java"
rem Memory: the serial collector, from a young generation of 8 MB, frees the interpreter's short-lived
rem values as it goes; the default lets a run fill hundreds of MB first, and is slower. Not where a
rem collector is already chosen in JAVA_TOOL_OPTIONS, _JAVA_OPTIONS or JDK_JAVA_OPTIONS: two would
rem not start. SET prints each variable as it is, which ECHO of its value with special characters
rem would not.
set "ALANG_MEMORY=-XX:+UseSerialGC -XX:NewSize=8m"
for %%v in (JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS) do (
  set %%v 2>nul | findstr /r /c:"-XX:+Use[A-Za-z]*GC" >nul && set "ALANG_MEMORY="
)
"%JAVA%" %ALANG_MEMORY% -jar "%~dp0..\lib\alang.jar" %*
exit /b %ERRORLEVEL%
