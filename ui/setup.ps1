param([string]$cli, [string]$out)
# Opened by Trine in a window: installs a company's own helper if it is missing, then signs in.
$env:ANTHROPIC_API_KEY = $null
$env:CODEX_NON_INTERACTIVE = '1'
$get = @{ claude = 'https://claude.ai/install.ps1'; codex = 'https://chatgpt.com/codex/install.ps1'; agy = 'https://antigravity.google/cli/install.ps1' }[$cli]
$name = @{ claude = 'Claude'; codex = 'ChatGPT'; agy = 'Gemini' }[$cli]
if (-not $get) { exit 1 }
$Host.UI.RawUI.WindowTitle = "Trine: $name"
function Find-Helper {
  $env:Path = "$env:USERPROFILE\.local\bin;$env:LOCALAPPDATA\Antigravity;" + [Environment]::GetEnvironmentVariable('Path', 'User') + ';' + [Environment]::GetEnvironmentVariable('Path', 'Machine') + ';' + $env:Path
  (Get-Command $cli -CommandType Application -ErrorAction SilentlyContinue | Where-Object { $_.Source -match '\.(exe|cmd)$' } | Select-Object -First 1).Source
}
$at = Find-Helper
if (-not $at) {
  Write-Host "Installing the official helper from $get`n"
  powershell -NoProfile -ExecutionPolicy Bypass -Command "irm $get | iex"
  $at = Find-Helper
}
if (-not $at) { Read-Host "`nThe install did not finish. Press Enter to close"; exit 1 }
[IO.File]::WriteAllText($out, $at)
Write-Host "`nNow sign in. A page opens in your browser.`n"
switch ($cli) { 'claude' { & $at auth login } 'codex' { & $at login } 'agy' { & $at } }
Read-Host "`nYou can close this window and go back to Trine"
