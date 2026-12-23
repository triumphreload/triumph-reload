[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$check = Join-Path $PSScriptRoot 'check-dashes.ps1'
$temporary = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $temporary

function Invoke-Git {
    & git -C $temporary -c core.safecrlf=false @args
    if ($LASTEXITCODE -ne 0) {
        throw "git $args failed."
    }
}

function Get-CheckFailure {
    try { $null = & $check -Root $temporary } catch { return $_.ToString() }
    ''
}

try {
    Invoke-Git init --quiet
    $sample = Join-Path $temporary 'sample.md'
    $emDash = [string] [char] 0x2014
    $enDash = [string] [char] 0x2013

    Set-Content -LiteralPath (Join-Path $temporary '.gitignore') -Value 'ignored.md'
    Set-Content -LiteralPath (Join-Path $temporary 'ignored.md') -Value $emDash
    [IO.File]::WriteAllBytes((Join-Path $temporary 'image.bin'), [byte[]] (0, 0xE2, 0x80, 0x94))
    $accepted = @(
        'A regular hyphen - and --options, mdash without an ampersand, &amp;'
        '&#82110; and &#82120 are other characters'
        '&#x20130; and &#x2014f; are other characters'
        '/chart?a=1&mdashboard=1&ndashes=2'
        '/chart?a=1&mdash=1'
    )
    foreach ($text in $accepted) {
        Set-Content -LiteralPath $sample -Value $text
        $failure = Get-CheckFailure
        if ($failure) {
            throw "The check rejected '$text': $failure"
        }
    }

    # The entities are assembled so that this file passes the check too.
    $rejected = [ordered] @{
        $emDash            = 'em dash (U+2014)'
        $enDash            = 'en dash (U+2013)'
        ('&' + 'mdash;')   = 'HTML dash entity mdash'
        ('&' + 'ndash;')   = 'HTML dash entity ndash'
        ('&' + '#8211;')   = 'HTML dash entity #8211'
        ('&' + '#8212;')   = 'HTML dash entity #8212'
        ('&' + '#x2013;')  = 'HTML dash entity #x2013'
        ('&' + '#x2014;')  = 'HTML dash entity #x2014'
        ('&' + '#X02014;') = 'HTML dash entity #X02014'
        ('&' + '#8212 ')   = 'HTML dash entity #8212'
        ('&' + '#x2014 ')  = 'HTML dash entity #x2014'
    }
    foreach ($entry in $rejected.GetEnumerator()) {
        foreach ($tracked in $false, $true) {
            # No letter may follow directly, because a hexadecimal entity without a semicolon would go on with it.
            Set-Content -LiteralPath $sample -Value "clean`nab$($entry.Key)-"
            if ($tracked) {
                Invoke-Git add sample.md
            }
            $failure = Get-CheckFailure
            if (-not $failure.Contains("sample.md:2:3: $($entry.Value)")) {
                throw "The check did not reject $($entry.Value) (tracked: $tracked): $failure"
            }
        }
        Invoke-Git rm --quiet --cached --force sample.md
    }
    Remove-Item -LiteralPath $sample

    # Names that differ only by case. The index holds both even where the file system can store only one of them.
    foreach ($name in 'Case.md', 'case.md') {
        Set-Content -LiteralPath (Join-Path $temporary $name) -Value $emDash
        $blob = Invoke-Git hash-object -w -- $name
        Invoke-Git -c core.ignoreCase=false update-index --add --cacheinfo "100644,$blob,$name"
    }
    $failure = Get-CheckFailure
    foreach ($name in 'Case.md', 'case.md') {
        if (-not $failure.Contains("`n${name}:1:1: em dash", [StringComparison]::Ordinal)) {
            throw "The check skipped ${name}: $failure"
        }
        Invoke-Git -c core.ignoreCase=false rm --quiet --cached --force -- $name
        Remove-Item -LiteralPath (Join-Path $temporary $name) -ErrorAction Ignore
    }

    # Git quotes control characters, quotation marks, and backslashes, unless -z is used.
    $names = @("delete$([char] 0x7F).md", "caf$([char] 0xE9) [x] 'q' `$HOME.md")
    if (-not $IsWindows) {
        $names += "tab`t.md", "line`nbreak.md", 'quote".md', 'back\slash.md'
    }
    foreach ($name in $names) {
        $file = [IO.Path]::Combine($temporary, $name)
        foreach ($tracked in $false, $true) {
            [IO.File]::WriteAllText($file, $emDash)
            if ($tracked) {
                Invoke-Git add -- ":(literal)$name"
            }
            $failure = Get-CheckFailure
            if (-not $failure.Contains("`n${name}:1:1: em dash")) {
                throw "The check skipped '$name' (tracked: $tracked): $failure"
            }
        }
        [IO.File]::Delete($file)
        $failure = Get-CheckFailure
        if ($failure) {
            throw "The check failed for the deleted file '$name': $failure"
        }
        Invoke-Git rm --quiet --cached -- ":(literal)$name"
    }
    'PASS test-check-dashes: clean, ignored, binary, and deleted files pass; each prohibited dash is reported with its position, whatever the file name'
} finally {
    Remove-Item -LiteralPath $temporary -Recurse -Force
}
