<#
.SYNOPSIS
Fails when a repository file contains an em dash, an en dash, or an HTML entity for one.

.DESCRIPTION
Scans every file that git tracks, plus new files that git doesn't ignore, so the check also works before staging.
Files with a NUL byte in the first 8000 bytes are binary, as in git, and are skipped. A listed file that can't be found
is an error, unless git reports it as deleted. The characters are written as escapes here so that this script passes its
own check.
#>
[CmdletBinding()]
param(
    [string] $Root = (Join-Path $PSScriptRoot '../..')
)

$ErrorActionPreference = 'Stop'
# As in HTML, a named entity needs its semicolon. A numeric one doesn't, but it ends only where its digits end.
$prohibited = [regex]::new(
    '\u2013|\u2014|&(?:[mn]dash;|#0*821[12](?![0-9]);?|#x0*201[34](?![0-9a-f]);?)', 'IgnoreCase, CultureInvariant')
$Root = (Resolve-Path -LiteralPath $Root).ProviderPath

# Returns exact paths. Without -z, git quotes special characters, and PowerShell would split a name at a line break.
function Get-GitPath([string[]] $Selection) {
    $start = [Diagnostics.ProcessStartInfo]::new('git')
    foreach ($argument in @('-C', $Root, 'ls-files', '-z') + $Selection) {
        $start.ArgumentList.Add($argument)
    }
    $start.RedirectStandardOutput = $true
    $start.StandardOutputEncoding = [Text.UTF8Encoding]::new($false)
    $process = [Diagnostics.Process]::Start($start)
    try {
        $output = $process.StandardOutput.ReadToEnd()
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) {
            throw "git ls-files failed in $Root."
        }
    } finally {
        $process.Dispose()
    }
    $output.Split([char] 0, [StringSplitOptions]::RemoveEmptyEntries)
}

# Sort-Object -Unique and hashtables ignore case, but README.md and readme.md can be two files.
$paths = [Collections.Generic.HashSet[string]]::new(
    [string[]] @(Get-GitPath '--cached', '--others', '--exclude-standard'), [StringComparer]::Ordinal)
if ($paths.Count -eq 0) {
    throw "No files to check in $Root."
}
$deleted = [Collections.Generic.HashSet[string]]::new([string[]] @(Get-GitPath '--deleted'), [StringComparer]::Ordinal)

$scanned = 0
$found = foreach ($path in $paths) {
    $file = [IO.Path]::Combine($Root, $path)
    if ($deleted.Contains($path) -or [IO.Directory]::Exists($file)) {
        continue # Deleted in the working tree, but not staged; or a submodule or a link to a directory.
    }
    if (-not [IO.File]::Exists($file)) {
        throw "Cannot find a file that git lists: $path"
    }
    $bytes = [IO.File]::ReadAllBytes($file)
    if ([Array]::IndexOf($bytes, [byte] 0, 0, [Math]::Min($bytes.Length, 8000)) -ge 0) {
        continue
    }
    $scanned++
    $text = [Text.Encoding]::UTF8.GetString($bytes)
    if (-not $prohibited.IsMatch($text)) {
        continue
    }
    $number = 0
    foreach ($line in $text.Split("`n")) {
        $number++
        foreach ($match in $prohibited.Matches($line)) {
            $name = switch ($match.Value) {
                ([string] [char] 0x2013) { 'en dash (U+2013)' }
                ([string] [char] 0x2014) { 'em dash (U+2014)' }
                default { "HTML dash entity $($_.Trim('&', ';'))" }
            }
            "${path}:${number}:$($match.Index + 1): $name"
        }
    }
}

if ($found) {
    throw "Use a regular hyphen, colon, comma, or parentheses instead of:`n$($found -join "`n")"
}
"PASS check-dashes: $scanned text files contain no em dash, en dash, or HTML dash entity"
