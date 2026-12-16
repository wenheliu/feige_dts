# ------------------------------------------------------------
# 飞鸽数据迁移平台（Feige DTS）Windows 停止脚本
# 用法: ./stop-server.ps1
# ------------------------------------------------------------
$conn = Get-NetTCPConnection -LocalPort 9005 -State Listen -ErrorAction SilentlyContinue
if ($conn) {
    $pids = $conn | Select-Object -ExpandProperty OwningProcess -Unique
    foreach ($p in $pids) { Write-Output "Stopping PID $p"; Stop-Process -Id $p -Force -Confirm:$false }
    Start-Sleep -Seconds 3
    Write-Output "AFTER: $((Get-NetTCPConnection -LocalPort 9005 -State Listen -ErrorAction SilentlyContinue) -ne $null)"
} else { Write-Output "No process on 9005" }
