$ErrorActionPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$cpu = Get-CimInstance Win32_PerfFormattedData_PerfOS_Processor -Filter "Name='_Total'" -OperationTimeoutSec 4
$os = Get-CimInstance Win32_OperatingSystem -OperationTimeoutSec 4
$disks = @(Get-CimInstance Win32_LogicalDisk -Filter 'DriveType=3' -OperationTimeoutSec 4 | Select-Object DeviceID, Size, FreeSpace)
$io = @(Get-CimInstance Win32_PerfFormattedData_PerfDisk_PhysicalDisk -OperationTimeoutSec 4 | Where-Object Name -ne '_Total' | Select-Object Name, DiskReadBytesPersec, DiskWriteBytesPersec, PercentIdleTime)
$overlay = @(Get-NetAdapter -IncludeHidden | Where-Object { $_.Name -match 'EasyTier' -or $_.InterfaceDescription -match 'EasyTier' } | Select-Object -ExpandProperty InterfaceIndex)
$interfaces = @(Get-NetAdapter -IncludeHidden | Where-Object { $_.Status -eq 'Up' -and ($_.HardwareInterface -or $_.ifIndex -in $overlay) } | ForEach-Object {
    $stat = Get-NetAdapterStatistics -Name $_.Name
    if ($stat) {
        [ordered]@{ name=$_.Name; overlay=($_.ifIndex -in $overlay); rx=$stat.ReceivedBytes; tx=$stat.SentBytes; link=$_.LinkSpeed }
    }
})
$gpu = @()
if (Get-Command nvidia-smi.exe) {
    $gpu = @(nvidia-smi.exe --query-gpu=index,name,utilization.gpu,temperature.gpu --format=csv,noheader,nounits)
}
$uptime = $null
$memory = $null
if ($os.LastBootUpTime) { $uptime = ((Get-Date) - $os.LastBootUpTime).TotalSeconds }
if ($os.TotalVisibleMemorySize -gt 0) {
    $memory = ($os.TotalVisibleMemorySize - $os.FreePhysicalMemory) * 100.0 / $os.TotalVisibleMemorySize
}
[ordered]@{
    cpu=$cpu.PercentProcessorTime; uptime=$uptime; mem=$memory
    disks=$disks; io=$io; interfaces=$interfaces; gpu=$gpu
} | ConvertTo-Json -Compress -Depth 5
