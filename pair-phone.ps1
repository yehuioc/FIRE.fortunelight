param([switch]$CheckOnly)
$ErrorActionPreference = 'Stop'

# Only offer physical interfaces. Virtual adapters can pass a local test without a route to a phone.
$physical = @(Get-NetAdapter -Physical | Where-Object Status -eq 'Up' | Select-Object -ExpandProperty ifIndex)
$choices = @(Get-NetIPAddress -AddressFamily IPv4 -AddressState Preferred | Where-Object {
    $_.InterfaceIndex -in $physical -and $_.IPAddress -match '^(10[.]|192[.]168[.]|172[.](1[6-9]|2[0-9]|3[01])[.])'
})
if (!$choices.Count) {
    Write-Host '没有适合手机配对的私网地址。请让电脑 WLAN 和手机加入同一个允许设备互访的私人 Wi-Fi，再运行本脚本。'
    Write-Host '当前配对和电脑账本均未更改。'
    return
}
for ($i=0; $i -lt $choices.Count; $i++) {
    Write-Host ('[{0}] {1}  {2}' -f ($i+1), $choices[$i].InterfaceAlias, $choices[$i].IPAddress)
}
if ($CheckOnly) { return }
Write-Host '请选择和手机同网的可信地址。生成新码会替换原配对，允许持码设备入账、读取精简收支历史和灯阵参数。'
$choice = Read-Host '输入上方编号生成配对码，直接回车取消'
if ($choice -notmatch '^[1-9][0-9]{0,2}$' -or [int]$choice -gt $choices.Count) { return }
$address = $choices[([int]$choice-1)].IPAddress
& (Join-Path $PSScriptRoot 'run.ps1') --pair-phone $address --phone-history
