[CmdletBinding()]
param([ValidateSet('Initialize','Start','RestartAi','Stop')][string]$Action='Start',
      [string]$JavaPath="$env:JAVA_HOME/bin/java.exe",[switch]$ControlledModel,[switch]$PairedEvaluation,[string]$ProofPath)
$ErrorActionPreference='Stop'
$root=(Resolve-Path "$PSScriptRoot/../..").Path
$private=Join-Path $root '.local/case-runtime'
New-Item -ItemType Directory -Path $private -Force | Out-Null
# The original launcher's relative paths still resolve two directories up to this checkout.
foreach ($name in 'Runtime.ps1','compose.yml') {
    $content=Get-Content -Raw -Encoding UTF8 "$root/scripts/service-evals-runtime/$name"
    foreach ($port in @(18080..18084)+@(23306,26379,25673,25674,29000,29001,26333,26334)) {
        $content=$content.Replace([string]$port,[string]($port+1000))
    }
    [IO.File]::WriteAllText("$private/$name",$content)
}
$projectFile=Join-Path $private 'project-name.txt'
if (!(Test-Path $projectFile)) {
    $digest=[Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($root.ToLowerInvariant()))
    $name='omnidoc-case-memory-'+[Convert]::ToHexString($digest).Substring(0,12).ToLowerInvariant()
    [IO.File]::WriteAllText($projectFile,$name)
}
$env:COMPOSE_PROJECT_NAME=(Get-Content -Raw $projectFile).Trim()
if ($env:COMPOSE_PROJECT_NAME -notmatch '^omnidoc-case-memory-[a-z0-9-]+$') { throw 'Invalid isolated Compose project.' }
if ($ControlledModel) { $env:AI_CASE_MEMORY_LOCAL_MODEL_URL='http://127.0.0.1:19190/v1/chat/completions' }
if ($PairedEvaluation) {
    $env:AI_CASE_MEMORY_LOCAL_MODEL_URL='http://127.0.0.1:19190/v1/chat/completions'
    # Only the isolated model relay is configured; it sets identical upstream parameters for both arms.
    $env:SPRING_APPLICATION_JSON='{"ai":{"models":{"openai":{"[glm-5]":{"enabled":true,"api-key":"synthetic-loopback","base-url":"http://127.0.0.1:19190/v1"}}}}}'
}
& "$private/Runtime.ps1" -Action $Action -JavaPath $JavaPath -ProofPath $ProofPath
