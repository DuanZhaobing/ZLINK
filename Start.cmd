@echo off
setlocal
cd /d "%~dp0"
chcp 65001 >nul
python -X utf8 -B transfer.py --wizard --open
if errorlevel 1 pause
