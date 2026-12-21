#requires -Version 5.1
<#
.SYNOPSIS
  Sends a protected local event to Hajimi Desktop (POST /api/hook/event).

.DESCRIPTION
  The hook token is decrypted in memory from config.json (DPAPI, current user) or read from
  the HAJIMI_HOOK_TOKEN environment variable for tests. The token is never accepted as a
  command line parameter and is never written to disk or logs.
  Start a cooperative task with -TaskId build1 -AllowPause. At safe checkpoints,
  run this script again with -TaskId build1 -WaitWhilePaused and the same -Source.
  The check waits while paused and fails if the registration has expired.
#>
[CmdletBinding()]
param(
    [string]$Source = "local",
    [ValidateSet("running", "completed", "waiting_input", "failed")]
    [string]$State = "running",
    [string]$Title = "Hajimi Hook Event",
    [string]$Summary = "",
    [string[]]$TailLines = @(),
    [Alias("Pid")]
    [long]$TargetPid = 0,
    [int]$DurationSec = 0,
    [switch]$AllowStop,
    [switch]$AllowPause,
    [switch]$WaitWhilePaused,
    [int]$Port = 0,
    [string]$TaskId = "",
    [string]$SessionId = "",
    [string]$Model = "",
    [ValidateRange(0,1000000000000)][long]$InputTokens = 0,
    [ValidateRange(0,1000000000000)][long]$CacheReadTokens = 0,
    [ValidateRange(0,1000000000000)][long]$OutputTokens = 0,
    [ValidateRange(0,1000000)][double]$CostUsd = 0,
    [string]$DshReceiptPath = ""
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Security
try { Add-Type -AssemblyName System.Net.Http -ErrorAction SilentlyContinue } catch {}

if ($Port -lt 0 -or $Port -gt 65535) {
    throw "Invalid -Port value."
}

function Find-HajimiConfig {
    if ($env:HAJIMI_CONFIG_DIR) {
        return (Resolve-Path -LiteralPath (Join-Path $env:HAJIMI_CONFIG_DIR "config.json") -ErrorAction Stop).Path
    }
    $roots = @(
        (Join-Path $env:LOCALAPPDATA 'Hajimi\HajimiDesktop'),
        (Join-Path $env:USERPROFILE 'AppData\LocalLow\Hajimi\HajimiDesktop'),
        (Join-Path $env:LOCALAPPDATA 'HajimiDesktop')
    )
    $found = @()
    $running = @()
    foreach ($root in $roots) {
        $file = Join-Path $root 'config.json'
        if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { continue }
        $found += $file
        $marker = Join-Path $root 'runtime.json'
        if (!(Test-Path -LiteralPath $marker -PathType Leaf)) { continue }
        try {
            $live = Get-Content -LiteralPath $marker -Encoding UTF8 -Raw | ConvertFrom-Json
            $desktop = Get-Process -Id ([int]$live.pid) -ErrorAction Stop
            if ($desktop.ProcessName -eq 'HajimiDesktop' -and [int]$live.port -ge 1024 -and
                (!$Port -or $Port -eq [int]$live.port)) { $running += $file }
        } catch { continue }
    }
    if ($running.Count -eq 1) { return $running[0] }
    if ($found.Count -eq 1) { return $found[0] }
    throw 'Set HAJIMI_CONFIG_DIR to the active Hajimi Desktop profile directory.'
}

function Read-DpapiHookToken([string]$configPath) {
    $config = Get-Content -LiteralPath $configPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $stored = [string]$config.hook_token
    if ([string]::IsNullOrWhiteSpace($stored)) {
        throw "hook_token is missing from config.json."
    }
    if (-not $stored.StartsWith("dpapi:v1:")) {
        throw "hook_token is not DPAPI-protected. Refusing to use a plaintext token."
    }
    $cipher = [Convert]::FromBase64String($stored.Substring("dpapi:v1:".Length))
    $plain = [System.Security.Cryptography.ProtectedData]::Unprotect(
        $cipher, $null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser)
    return [System.Text.Encoding]::UTF8.GetString($plain)
}

function Get-CertificateFingerprint([string]$configPath) {
    $configDir = Split-Path -Parent $configPath
    $certPath = Join-Path $configDir "tls\hajimi_cert.pem"
    if (-not (Test-Path -LiteralPath $certPath -PathType Leaf)) {
        throw "Local TLS certificate not found: $certPath"
    }
    $pem = Get-Content -LiteralPath $certPath -Raw
    $match = [regex]::Match($pem, "-----BEGIN CERTIFICATE-----(?<b64>[\s\S]*?)-----END CERTIFICATE-----")
    if (-not $match.Success) {
        throw "Invalid local TLS certificate PEM."
    }
    $der = [Convert]::FromBase64String(($match.Groups["b64"].Value -replace "\s", ""))
    $cert = [System.Security.Cryptography.X509Certificates.X509Certificate2]::new($der)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $hash = $sha.ComputeHash($cert.RawData)
    } finally {
        $sha.Dispose()
        $cert.Dispose()
    }
    return (([System.BitConverter]::ToString($hash)) -replace "-", "").ToLowerInvariant()
}

$token = $env:HAJIMI_HOOK_TOKEN
if ([string]::IsNullOrWhiteSpace($token)) {
    $configPath = Find-HajimiConfig
    $token = Read-DpapiHookToken $configPath
} else {
    $configPath = Find-HajimiConfig
}
$token = $token.Trim()
if ($token.Length -lt 32) {
    throw "hook token is too short."
}
$expectedFingerprint = Get-CertificateFingerprint $configPath

if (!$Port) {
    $profileDir = Split-Path -Parent $configPath
    $marker = Join-Path $profileDir 'runtime.json'
    $Port = [int](Get-Content -LiteralPath $configPath -Raw -Encoding UTF8 | ConvertFrom-Json).port
    if (Test-Path -LiteralPath $marker -PathType Leaf) {
        $live = Get-Content -LiteralPath $marker -Raw -Encoding UTF8 | ConvertFrom-Json
        $desktop = Get-Process -Id ([int]$live.pid) -ErrorAction SilentlyContinue
        if ($desktop.ProcessName -eq 'HajimiDesktop') { $Port = [int]$live.port }
    }
    if ($Port -lt 1024 -or $Port -gt 65535) { throw "No valid desktop port." }
}

# Import only the worker's numeric summary and identifiers, never raw logs or prompts.
if ($DshReceiptPath) {
    $file = Get-Item -LiteralPath $DshReceiptPath
    if ($file.Length -gt 5MB) { throw "DSH receipt too large." }
    $receipt = Get-Content -LiteralPath $file.FullName -Raw -Encoding UTF8
    $usage = [regex]::Matches($receipt, '(?m)Tokens:\s*in=(\d+),\s*cache=(\d+),\s*out=(\d+),\s*total=\d+[^\r\n]*?\$([\d.]+)')
    if (!$usage.Count) { throw "No valid DSH token summary." }
    $last = $usage[$usage.Count - 1]
    $InputTokens = [long]$last.Groups[1].Value
    $CacheReadTokens = [long]$last.Groups[2].Value
    $OutputTokens = [long]$last.Groups[3].Value
    $CostUsd = [double]::Parse($last.Groups[4].Value, [Globalization.CultureInfo]::InvariantCulture)
    if (!$SessionId -and $receipt -match '(?m)(session-[0-9a-f-]{36})') { $SessionId = $Matches[1] }
    if (!$Model -and $receipt -match '(?m)model=([A-Za-z0-9./_-]+)') { $Model = $Matches[1] }
    if (!$TaskId) { $TaskId = 'dsh-' + (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash }
    if (!$PSBoundParameters.ContainsKey('State')) { $State = 'completed' }
    if (!$PSBoundParameters.ContainsKey('Source')) { $Source = 'DSH' }
}

if (($AllowPause -or $WaitWhilePaused) -and
        ($State -ne 'running' -or !$TaskId.Trim() -or $TaskId.Length -gt 100 -or $Source.Length -gt 64)) {
    throw "Cooperative pause requires a running task with a short TaskId and Source."
}

$event = [ordered]@{
    task_id = $TaskId
    session_id = $SessionId
    model = $Model
    input_tokens = $InputTokens
    output_tokens = $OutputTokens
    cache_read_tokens = $CacheReadTokens
    cost_usd = $CostUsd
    source       = $Source
    state        = $State
    title        = $Title
    summary      = $Summary
    tail_lines   = @($TailLines)
    pid          = [long]$TargetPid
    duration_sec = [int]$DurationSec
    allow_stop   = [bool]$AllowStop.IsPresent
    allow_pause  = [bool]$AllowPause.IsPresent
    ts           = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
}
$json = $event | ConvertTo-Json -Depth 6 -Compress

$url = "https://127.0.0.1:$Port/api/hook/event"
if (-not ("HajimiHookTransportV2" -as [type])) {
    Add-Type -IgnoreWarnings -WarningAction SilentlyContinue -TypeDefinition @"
using System;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;

public static class HajimiHookTransportV2 {
    private static bool MatchFingerprint(X509Certificate cert, string expectedHex) {
        if (cert == null || string.IsNullOrEmpty(expectedHex)) return false;
        using (var sha = SHA256.Create()) {
            byte[] hash = sha.ComputeHash(cert.GetRawCertData());
            string actual = BitConverter.ToString(hash).Replace("-", "").ToLowerInvariant();
            return string.Equals(actual, expectedHex, StringComparison.OrdinalIgnoreCase);
        }
    }

    public static int SendJson(string url, string token, string json, string expectedFingerprint, out string responseBody) {
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
        var req = (HttpWebRequest)WebRequest.Create(url);
        req.Method = String.IsNullOrEmpty(json) ? "GET" : "POST";
        req.Timeout = 15000;
        req.Proxy = null;
        req.AllowAutoRedirect = false;
        req.ContentType = "application/json; charset=utf-8";
        req.Headers.Add("X-Auth-Token", token);
        req.ServerCertificateValidationCallback = (sender, cert, chain, errors) => MatchFingerprint(cert, expectedFingerprint);
        if (req.Method == "POST") {
            byte[] bytes = Encoding.UTF8.GetBytes(json);
            req.ContentLength = bytes.Length;
            using (var stream = req.GetRequestStream()) {
                stream.Write(bytes, 0, bytes.Length);
            }
        }
        try {
            using (var resp = (HttpWebResponse)req.GetResponse())
            using (var reader = new StreamReader(resp.GetResponseStream(), Encoding.UTF8)) {
                responseBody = reader.ReadToEnd();
                return (int)resp.StatusCode;
            }
        } catch (WebException ex) {
            var errResp = ex.Response as HttpWebResponse;
            if (errResp != null) {
                using (errResp)
                using (var reader = new StreamReader(errResp.GetResponseStream(), Encoding.UTF8)) {
                    responseBody = reader.ReadToEnd();
                    return (int)errResp.StatusCode;
                }
            }
            throw;
        }
    }
}
"@
}

$respBody = ""
if ($WaitWhilePaused) {
    do {
        $code = [HajimiHookTransportV2]::SendJson(($url + 's'), $token, '', $expectedFingerprint, [ref]$respBody)
        if ($code -ne 200) { throw "Hajimi checkpoint unavailable." }
        $match = ($respBody | ConvertFrom-Json).events |
            Where-Object { $_.task_id -ceq $TaskId -and $_.source -ceq $Source } |
            Select-Object -First 1
        if (!$match -or !$match.allow_pause -or $match.acknowledged -or $match.state -ne 'running') {
            throw "Task is no longer active or did not opt in to pause."
        }
        if ($match.paused) { Start-Sleep -Seconds 2 }
    } while ($match.paused)
    return
}
$statusCode = [HajimiHookTransportV2]::SendJson($url, $token, $json, $expectedFingerprint, [ref]$respBody)
Write-Output $respBody
if ($statusCode -lt 200 -or $statusCode -ge 300) {
    exit 1
}
