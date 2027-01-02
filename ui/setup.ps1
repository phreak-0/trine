param([string]$cli, [string]$out)
# Opened by Trine in a window: installs a company's own helper if it is missing, then signs in.
$env:ANTHROPIC_API_KEY = $null
$env:CODEX_NON_INTERACTIVE = '1'
# No reports about the tools themselves.
$env:DISABLE_TELEMETRY = '1'; $env:DISABLE_ERROR_REPORTING = '1'; $env:CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC = '1'; $env:DSH_TELEMETRY_DISABLED = '1'
$get = @{ claude = 'https://claude.ai/install.ps1'; codex = 'https://chatgpt.com/codex/install.ps1'; agy = 'https://antigravity.google/cli/install.ps1'; dsh = 'npm: @deepseek-ai/dsh' }[$cli]
$name = @{ claude = 'Claude'; codex = 'ChatGPT'; agy = 'Gemini'; dsh = 'DeepSeek' }[$cli]
if (-not $get) { exit 1 }
$Host.UI.RawUI.WindowTitle = "Trine: $name"
$own = Join-Path (Split-Path $out) 'deepseek'
function Find-Helper {
  $env:Path = "$own;$env:USERPROFILE\.local\bin;$env:LOCALAPPDATA\Antigravity;" + [Environment]::GetEnvironmentVariable('Path', 'User') + ';' + [Environment]::GetEnvironmentVariable('Path', 'Machine') + ';' + $env:Path
  (Get-Command $cli -CommandType Application -ErrorAction SilentlyContinue | Where-Object { $_.Source -match '\.(exe|cmd)$' } | Select-Object -First 1).Source
}
# DeepSeek Harness needs a recent Node.js. Without one, the official build goes into Trine's own folder.
function Get-DeepSeek {
  $ErrorActionPreference = 'Stop'; $ProgressPreference = 'SilentlyContinue'
  New-Item -ItemType Directory -Force $own | Out-Null
  $node = $null; $have = Get-Command node -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($have) { $v = [version]((& $have.Source --version).TrimStart('v')); if (($v.Major -eq 24 -and $v.Minor -ge 23) -or ($v.Major -eq 26 -and $v.Minor -ge 14) -or $v.Major -gt 26) { $node = Split-Path $have.Source } }
  if (-not $node) {
    $site = 'https://nodejs.org/dist/latest-v24.x'; $arch = if ($env:PROCESSOR_ARCHITECTURE -eq 'ARM64') { 'arm64' } else { 'x64' }
    $row = ((Invoke-WebRequest -UseBasicParsing "$site/SHASUMS256.txt").Content -split "`n") | Where-Object { $_ -match "^([0-9a-f]{64})\s+(node-v[\d.]+-win-$arch\.zip)\s*$" } | Select-Object -First 1
    if (-not $row) { throw 'The page of Node.js gave an unexpected answer.' }
    $sum, $file = $row.Trim() -split '\s+'; Write-Host "Getting Node.js: $site/$file"
    $zip = Join-Path $own 'node.zip'; Invoke-WebRequest -UseBasicParsing "$site/$file" -OutFile $zip
    if ((Get-FileHash $zip -Algorithm SHA256).Hash -ne $sum) { Remove-Item $zip; throw 'The download was damaged.' }
    Expand-Archive $zip $own -Force; Remove-Item $zip; $node = Join-Path $own ($file -replace '\.zip$', '')
  }
  $env:Path = "$node;$env:Path"; $ErrorActionPreference = 'Continue'
  & (Join-Path $node 'npm.cmd') install --no-fund --no-audit --prefix "$own\app" '@deepseek-ai/dsh@latest'
  if ($LASTEXITCODE -ne 0) { throw 'npm could not install it.' }
  $at = $node.Replace("$own\", '%~dp0')  # a user name can hold letters that cmd files cannot
  [IO.File]::WriteAllText((Join-Path $own 'dsh.cmd'), "@echo off`r`nset `"PATH=$at;%PATH%`"`r`n`"$at\node.exe`" `"%~dp0app\node_modules\@deepseek-ai\dsh\lib\bin.js`" %*`r`n")
}
function Test-DeepSeek {
  $h = if ($env:DSH_HOME) { $env:DSH_HOME } else { "$env:USERPROFILE\.dsh" }; $f = Join-Path $h '.credentials.yaml'
  (Test-Path $f) -and [bool](Select-String -Path $f -Pattern '^\s*["'']?(deepseek-account-platform/default|DEEPSEEK_API_KEY)' -Quiet)
}
$at = Find-Helper
if (-not $at) {
  Write-Host "Installing the official helper from $get`n"
  if ($cli -eq 'dsh') { try { Get-DeepSeek } catch { Write-Host $_ } } else { powershell -NoProfile -ExecutionPolicy Bypass -Command "irm $get | iex" }
  $at = Find-Helper
}
if (-not $at) { Read-Host "`nThe install did not finish. Press Enter to close"; exit 1 }
[IO.File]::WriteAllText($out, $at)
Write-Host "`nNow sign in. A page opens in your browser.`n"
switch ($cli) {
  'claude' { & $at auth login } 'codex' { & $at -c analytics.enabled=false login } 'agy' { & $at }
  'dsh' {
    if (-not (Test-DeepSeek)) {
      Write-Host "DeepSeek's own page opens. Press Sign in there, or add an API key.`nDeepSeek charges this to the balance of your account on platform.deepseek.com.`n"
      $page = Start-Process $at 'web' -NoNewWindow -PassThru
      while (-not $page.HasExited -and -not (Test-DeepSeek)) { Start-Sleep 1 }
      Start-Sleep 2; if (-not $page.HasExited) { taskkill /T /F /PID $page.Id | Out-Null }
    }
    if (Test-DeepSeek) { Write-Host "`nSigned in." } else { Write-Host "`nThe sign-in did not finish." }
  }
}
Read-Host "`nYou can close this window and go back to Trine"
