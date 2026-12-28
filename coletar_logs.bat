@echo off
title Tello Studio PC - Coletor de Logs
powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; . '%~dp0scripts\env.ps1'; python '%~dp0tello-web\scripts\coletor_logs_cli.py' %*"
if errorlevel 1 pause
