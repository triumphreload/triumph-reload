[CmdletBinding(DefaultParameterSetName = 'Plugin')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Plugin')]
    [string] $Version,
    [Parameter(Mandatory, ParameterSetName = 'Plugin')]
    [string] $PluginPom,
    [Parameter(Mandatory, ParameterSetName = 'Coordinates')]
    [string[]] $Coordinates
)

$ErrorActionPreference = 'Stop'
if ($PSCmdlet.ParameterSetName -eq 'Plugin') {
    if ($Version.EndsWith('-SNAPSHOT')) {
        throw 'Plugin Portal publication requires a release version.'
    }
    # Every module that build.gradle publishes. test-check-central.ps1 fails when the two lists differ.
    $Coordinates = @('core', 'browser', 'watch', 'agent', 'engine', 'spring', 'grails', 'gradle').ForEach({
        "com.triumphinteractive.reload:triumph-reload-${_}:$Version"
    })
    [xml] $pom = Get-Content -LiteralPath $PluginPom -Raw
    if ($pom.project.version -ne $Version) {
        throw "Plugin POM version $($pom.project.version) differs from effective version $Version."
    }
    foreach ($dependency in $pom.SelectNodes('/*[local-name()="project"]/*[local-name()="dependencies"]/*[local-name()="dependency"]')) {
        $Coordinates += "$($dependency.groupId):$($dependency.artifactId):$($dependency.version)"
    }
}

foreach ($coordinate in @($Coordinates | Sort-Object -Unique)) {
    if ($coordinate -notmatch '^([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+):([A-Za-z0-9_.+-]+)$') {
        throw "Cannot resolve an invalid or unresolved Maven coordinate: $coordinate"
    }
    $groupPath = $Matches[1].Replace('.', '/')
    $artifact = $Matches[2]
    $artifactVersion = $Matches[3]
    $url = "https://repo1.maven.org/maven2/$groupPath/$artifact/$artifactVersion/${artifact}-${artifactVersion}.pom"
    $response = Invoke-WebRequest -Uri $url -Method Get -SkipHttpErrorCheck -MaximumRedirection 0 -TimeoutSec 30
    if ($response.StatusCode -ne 200) {
        throw "Maven Central dependency unavailable: $coordinate returned HTTP $($response.StatusCode). Release it to Central before publishing the plugin. URL: $url"
    }
    "PASS Maven Central: $coordinate (HTTP 200)"
}
