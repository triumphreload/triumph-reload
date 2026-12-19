[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$temporary = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $temporary
try {
    $pom = Join-Path $temporary 'plugin.pom'
    Set-Content -LiteralPath $pom -Value '<project><version>9.8.7-RC1</version><dependencies><dependency><groupId>example</groupId><artifactId>pom-dependency</artifactId><version>2.0</version></dependency></dependencies></project>'
    $requested = [Collections.Generic.List[string]]::new()
    $missing = ''
    function Invoke-WebRequest {
        param($Uri, $Method, [switch] $SkipHttpErrorCheck, $MaximumRedirection, $TimeoutSec)
        $requested.Add($Uri)
        @{ StatusCode = $(if ($missing -and $Uri.Contains("/$missing/")) { 404 } else { 200 }) }
    }
    $check = Join-Path $PSScriptRoot 'check-central.ps1'
    $null = & $check -Version '9.8.7-RC1' -PluginPom $pom
    foreach ($adapter in @('triumph-reload-spring', 'triumph-reload-grails')) {
        $missing = $adapter
        $failure = $null
        try { $null = & $check -Version '9.8.7-RC1' -PluginPom $pom } catch { $failure = $_ }
        if (-not $failure -or -not $failure.ToString().Contains("${adapter}:9.8.7-RC1 returned HTTP 404")) {
            throw "Unavailable adapter did not fail publication: $adapter"
        }
    }
    foreach ($artifact in @('core', 'watch', 'agent', 'engine', 'spring', 'grails')) {
        $coordinate = "triumph-reload-$artifact"
        if (-not $requested.Exists([Predicate[string]] { param($url) $url.Contains("/$coordinate/9.8.7-RC1/") })) {
            throw "Missing effective-version availability check: $coordinate"
        }
    }
    if (-not $requested.Exists([Predicate[string]] { param($url) $url.Contains('/pom-dependency/2.0/') })) {
        throw 'Plugin POM dependencies were not checked.'
    }
    'PASS check-central: all coordinates checked; each unavailable adapter rejected while all others return 200'
} finally {
    Remove-Item -LiteralPath $temporary -Recurse -Force
}
