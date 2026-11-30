[CmdletBinding()]
param([switch]$Offline)
$ErrorActionPreference='Stop'
$root=(Resolve-Path "$PSScriptRoot/../..").Path
Push-Location $root
try {
    $envFile=Join-Path $root '.local/service-runtime/runtime.env'
    if (!(Test-Path $envFile)) { throw 'Initialize CaseMemoryRuntime first.' }
    foreach ($line in Get-Content $envFile) {
        if ($line -match '^([A-Z_0-9]+)=(.*)$') {
            [Environment]::SetEnvironmentVariable($Matches[1],$Matches[2],'Process')
        }
    }
    $env:MYSQL_HOST=$env:MYSQL_LOCAL_HOST
    $env:MYSQL_PORT=$env:MYSQL_LOCAL_PORT
    $env:MYSQL_USERNAME=$env:MYSQL_LOCAL_USERNAME
    $env:MYSQL_PASSWORD=$env:MYSQL_LOCAL_PASSWORD
    $env:MINIO_ENDPOINT=$env:MINIO_LOCAL_ENDPOINT
    $env:REDIS_HOST=$env:REDIS_LOCAL_HOST
    $env:SPRING_CONFIG_ADDITIONAL_LOCATION=(Resolve-Path scripts/baseline/no-external-models.yml).Path
    $argsMaven=@('-s','.mvn/settings-local.xml')
    if ($Offline) { $argsMaven+='-o' }
    & mvn @argsMaven -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw 'Reactor build failed.' }
    # M0 parser gate loads the document runtime libraries in an isolated classloader.
    $documentJar=(Resolve-Path document-service/target/document-service-1.0.0.jar).Path
    $dir=Join-Path $root ('.local/doc-deps-'+(Get-FileHash $documentJar).Hash.Substring(0,12))
    New-Item -ItemType Directory -Force $dir | Out-Null
    Push-Location $dir
    try {
        & "$env:JAVA_HOME/bin/jar" xf $documentJar BOOT-INF/lib
        if ($LASTEXITCODE -ne 0) { throw 'Cannot unpack document runtime dependencies.' }
    } finally { Pop-Location }
    $classpath=(Get-ChildItem "$dir/BOOT-INF/lib" -Filter '*.jar').FullName -join [IO.Path]::PathSeparator
    [IO.File]::WriteAllText("$root/document-service/target/m0-pb-runtime-classpath.txt",$classpath)
    & mvn @argsMaven -pl ai-service -am package
    if ($LASTEXITCODE -ne 0) { throw 'Full AI regression failed.' }
} finally { Pop-Location }
