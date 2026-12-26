@echo off
chcp 65001 >nul
title GameSub-TV PC 算力协同服务
echo ============================================
echo   GameSub-TV PC 算力协同服务 (满血 Veyra 四库)
echo   端口: TCP 37890 / UDP 自动发现 37891
echo   保持此窗口开启，红米显示器将自动发现并连接
echo ============================================
python "%~dp0gamesub_pc_server.py" %*
pause
