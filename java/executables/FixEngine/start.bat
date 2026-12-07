@echo off
cd /d "%~dp0"
java -Duser.timezone=GMT -Xmx1g -jar FixEngine.jar %*
