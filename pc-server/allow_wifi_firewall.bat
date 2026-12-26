@echo off
chcp 65001 >nul
:: 一键放行 ViceHUD PC 算力协同局域网端口 (TCP 37890 + UDP 37891)，支持拔掉 USB 线纯 Wi-Fi 自动发现
net session >nul 2>&1
if %errorlevel% neq 0 (
    echo 正在请求管理员权限以添加 Windows 防火墙放行规则...
    powershell -Command "Start-Process '%~f0' -Verb RunAs"
    exit /b
)
powershell -NoProfile -Command ^
  "Remove-NetFirewallRule -DisplayName 'ViceHUD PC Offload TCP','ViceHUD PC Offload UDP' -ErrorAction SilentlyContinue; ^
   New-NetFirewallRule -DisplayName 'ViceHUD PC Offload TCP' -Direction Inbound -Protocol TCP -LocalPort 37890 -Action Allow -Profile Private,Public | Out-Null; ^
   New-NetFirewallRule -DisplayName 'ViceHUD PC Offload UDP' -Direction Inbound -Protocol UDP -LocalPort 37891 -Action Allow -Profile Private,Public | Out-Null; ^
   Write-Host '已成功放行 ViceHUD 局域网端口 (TCP 37890 + UDP 37891)，纯 Wi-Fi 自动连接已就绪！'"
pause
