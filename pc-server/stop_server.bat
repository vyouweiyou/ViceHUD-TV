@echo off
chcp 65001 >nul
echo 正在停止后台 ViceHUD PC 算力服务...
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*gamesub_pc_server.py*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; Write-Host '已停止 PID:' $_.ProcessId }"
echo 完成。
pause
