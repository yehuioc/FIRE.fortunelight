[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet('enable', 'disable', 'status')]
    [string]$Action = 'status'
)

$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path -LiteralPath $PSScriptRoot).Path
$launcher = Join-Path $projectRoot 'run.py'
$python = Join-Path $projectRoot '.venv\Scripts\pythonw.exe'
$account = [Security.Principal.WindowsIdentity]::GetCurrent()
$bytes = [Text.Encoding]::UTF8.GetBytes($projectRoot.ToLowerInvariant() + '|' + $account.User.Value)
$sha256 = [Security.Cryptography.SHA256]::Create()
try { $hash = [BitConverter]::ToString($sha256.ComputeHash($bytes)).Replace('-', '').Substring(0, 12) }
finally { $sha256.Dispose() }
$name = "FortuneLight-PhoneSync-$hash"
$task = Get-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue
$arguments = '"{0}" --no-browser --background' -f $launcher

switch ($Action) {
    'enable' {
        if (-not (Test-Path -LiteralPath $python -PathType Leaf)) {
            throw '请先运行一次 run.ps1，创建本项目的 Python 环境。'
        }
        $command = New-ScheduledTaskAction -Execute $python -Argument $arguments -WorkingDirectory $projectRoot
        $trigger = New-ScheduledTaskTrigger -AtLogOn -User $account.Name
        $settings = New-ScheduledTaskSettingsSet -MultipleInstances IgnoreNew -AllowStartIfOnBatteries `
            -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
        Register-ScheduledTask -TaskName $name -Action $command -Trigger $trigger -Settings $settings `
            -User $account.Name -RunLevel Limited -Force | Out-Null
        '指南灯已设置为当前用户登录 Windows 后自动启动。'
    }
    'disable' {
        if ($task) {
            Unregister-ScheduledTask -TaskName $name -Confirm:$false
        }
        '已关闭登录时自动启动。'
    }
    'status' {
        if ($task) {
            $info = Get-ScheduledTaskInfo -TaskName $name
            [pscustomobject]@{ 已登记 = $true; 状态 = $task.State; 最近启动 = $info.LastRunTime; 最近退出代码 = $info.LastTaskResult }
        } else {
            [pscustomobject]@{ 已登记 = $false }
        }
    }
}
