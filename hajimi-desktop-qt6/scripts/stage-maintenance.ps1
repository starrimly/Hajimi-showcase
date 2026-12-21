param(
    [Parameter(Mandatory)][string]$Destination,
    [Parameter(Mandatory)][string]$Cache
)
$ErrorActionPreference="Stop"
$Project=Split-Path $PSScriptRoot -Parent
$Module=Join-Path $Destination 'maintenance'
New-Item -ItemType Directory -Force -Path $Module,$Cache | Out-Null
function Get-MaintenanceArchive([string]$Name,[string]$Uri,[string]$Digest) {
    $target=Join-Path $Cache $Name
    if (!(Test-Path -LiteralPath $target -PathType Leaf)) {
        $download=Join-Path $Cache ($Name + '.part')
        Invoke-WebRequest -Uri $Uri -UseBasicParsing -OutFile $download
        if ((Get-FileHash -LiteralPath $download -Algorithm SHA256).Hash -ne $Digest) { throw "Invalid download $Name" }
        Move-Item -LiteralPath $download -Destination $target
    }
    if ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $Digest) { throw "Invalid cache $Name" }
    return $target
}
$python=Get-MaintenanceArchive 'python-3.12.10-embed-amd64.zip' 'https://www.python.org/ftp/python/3.12.10/python-3.12.10-embed-amd64.zip' '4acbed6dd1c744b0376e3b1cf57ce906f9dc9e95e68824584c8099a63025a3c3'
$scrcpy=Get-MaintenanceArchive 'scrcpy-win64-v5.1.zip' 'https://github.com/Genymobile/scrcpy/releases/download/v5.1/scrcpy-win64-v5.1.zip' 'c605b06a5875f54dcceecc499dcee0eca0e3102ecfacf738660c12dbcbdc78d4'
Expand-Archive -LiteralPath $python -DestinationPath "$Module\runtime" -Force
Set-Content -LiteralPath "$Module\runtime\python312._pth" -Value @('python312.zip','.','..') -Encoding Ascii
Expand-Archive -LiteralPath $scrcpy -DestinationPath $Cache -Force
New-Item -ItemType Directory -Path "$Module\scrcpy" -Force | Out-Null
foreach($file in (Get-ChildItem -LiteralPath "$Cache\scrcpy-win64-v5.1" -File)) {
    if ($file.Extension -in @('.dll','.exe','.txt','.png') -or $file.Name -eq 'scrcpy-server') {
        Copy-Item -LiteralPath $file.FullName -Destination "$Module\scrcpy" -Force
    }
}
foreach($file in @('worker.py','device.py','media_tools.py','diagnostics.py')) {
    Copy-Item -LiteralPath (Join-Path "$Project\maintenance" $file) -Destination $Module -Force
}
$result=& "$Module\runtime\python.exe" -B -u -E -s -X utf8 "$Module\worker.py" --self-check
if ($LASTEXITCODE -ne 0) { throw 'Cannot launch maintenance engine' }
$check=$result | ConvertFrom-Json
if (!$check.ok -or !$check.embedded -or !$check.adb -or !$check.scrcpy) { throw 'Incomplete maintenance bundle' }
Write-Host "Hajimi maintenance engine ready."
