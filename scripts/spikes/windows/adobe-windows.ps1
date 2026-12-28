<#
.SYNOPSIS
  Windows spike for DNG Converter and Photoshop. Writes SCRATCH\report.txt.
.DESCRIPTION
  Needs Windows x86_64, PowerShell 5.1 or 7, Adobe DNG Converter, and for -Photoshop a licensed
  Photoshop. Takes only parameter paths. RAW_FOLDER is only read; the raw is copied into
  SCRATCH, which must be outside the repository. Records versions, sizes, hashes, exit codes
  and TIFF bit depth. It never records photo metadata.
  Photoshop opens on screen: run that part yourself, not from CI.
.EXAMPLE
  .\adobe-windows.ps1 -RawFolder D:\raws -RawName A0001.ARW -Scratch D:\spike -Photoshop
#>
param(
  [Parameter(Mandatory)][string]$RawFolder,
  [Parameter(Mandatory)][string]$RawName,
  [Parameter(Mandatory)][string]$Scratch,
  [string]$DngConverter = "$env:ProgramFiles\Adobe\Adobe DNG Converter\Adobe DNG Converter.exe",
  [switch]$Photoshop
)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$xmpMaker = Join-Path $here '..\adobe\make_xmp.py'
$jsx = Join-Path $here '..\adobe\photoshop-render.jsx'
New-Item -ItemType Directory -Force -Path $Scratch | Out-Null
$rep = Join-Path $Scratch 'report.txt'
'' | Set-Content -Encoding UTF8 $rep
function Say($m) { Write-Host $m; Add-Content -Encoding UTF8 $rep $m }
function Sha($p) { (Get-FileHash -Algorithm SHA256 $p).Hash.Substring(0, 16) }

# Bits per sample of the first IFD of a TIFF, read from the header (no 8-bit image classes).
function TiffBits($p) {
  $b = [IO.File]::ReadAllBytes($p)
  $le = ($b[0] -eq 0x49)
  function U16($o) { if ($le) { $b[$o] + 256 * $b[$o + 1] } else { 256 * $b[$o] + $b[$o + 1] } }
  function U32($o) { if ($le) { [uint32]($b[$o] + 256 * $b[$o+1] + 65536 * $b[$o+2] + 16777216 * $b[$o+3]) } else { [uint32](16777216 * $b[$o] + 65536 * $b[$o+1] + 256 * $b[$o+2] + $b[$o+3]) } }
  $ifd = U32 4; $n = U16 $ifd
  for ($i = 0; $i -lt $n; $i++) {
    $e = $ifd + 2 + 12 * $i
    if ((U16 $e) -eq 258) {
      $cnt = U32 ($e + 4)
      if ($cnt -le 2) { return (U16 ($e + 8)) } else { return (U16 (U32 ($e + 8))) }
    }
  }
  return -1
}

Say "Windows: $([Environment]::OSVersion.VersionString)  arch: $env:PROCESSOR_ARCHITECTURE  PowerShell: $($PSVersionTable.PSVersion)"
if ($env:PROCESSOR_ARCHITECTURE -ne 'AMD64') { Say 'WARNING: not x86_64; results do not count for the Platforms table' }
if (-not (Test-Path $DngConverter)) { Say "DNG Converter missing at the given path"; exit 1 }
Say "DNG Converter file version: $((Get-Item $DngConverter).VersionInfo.FileVersion)"
Say "file: $RawName (name only)"
$base = [IO.Path]::GetFileNameWithoutExtension($RawName)

function New-Case($name, $exposure) {
  $d = Join-Path $Scratch $name
  if (Test-Path $d) { Remove-Item -Recurse -Force $d }
  New-Item -ItemType Directory -Force -Path (Join-Path $d 'out') | Out-Null
  Copy-Item (Join-Path $RawFolder $RawName) (Join-Path $d $RawName)
  & python -I $xmpMaker (Join-Path $d "$base.xmp") $exposure '11.0' 'no'
  $d
}

# Runs DNG Converter, records exit code, output text, and whether the output exists and has size.
function Convert($d, $extraArgs, $label) {
  $out = Join-Path $d 'out'
  $psi = @('-c', '-p2', '-d', $out) + $extraArgs + @((Join-Path $d $RawName))
  $o = & $DngConverter @psi 2>&1 | Out-String
  $code = $LASTEXITCODE
  $dng = Join-Path $out "$base.dng"
  $size = if (Test-Path $dng) { (Get-Item $dng).Length } else { 0 }
  Say "${label}: exit=$code dng_bytes=$size output_text_chars=$($o.Length)"
  Set-Content -Encoding UTF8 (Join-Path $d 'conv.log') $o
  return [pscustomobject]@{ Code = $code; Size = $size; Dng = $dng }
}

# 1. Sidecar honoured: two exposures must give different DNGs. (Process-version output
#    is compared by hash; compare previews by eye or with ..\adobe\compare_pixels.py.)
$a = Convert (New-Case 'xmp-low' '-2.00') @() 'xmp-low'
$b = Convert (New-Case 'xmp-high' '+2.00') @() 'xmp-high'
if ($a.Size -gt 0 -and $b.Size -gt 0) {
  $same = (Sha $a.Dng) -eq (Sha $b.Dng)
  Say "sidecar honoured (DNG bytes differ with exposure): $(-not $same)"
}

# 2. Failure: missing input, and a corrupt input.
$fail = Join-Path $Scratch 'fail'
New-Item -ItemType Directory -Force -Path (Join-Path $fail 'out') | Out-Null
$o = & $DngConverter -c -d (Join-Path $fail 'out') (Join-Path $fail 'nothing.arw') 2>&1 | Out-String
Say "missing input: exit=$LASTEXITCODE output_chars=$($o.Length) mentions_failed=$($o -match 'Failed')  outputs=$((Get-ChildItem (Join-Path $fail 'out')).Count)"
Set-Content -Path (Join-Path $fail 'bad.arw') -Value 'not a raw'
$o = & $DngConverter -c -d (Join-Path $fail 'out') (Join-Path $fail 'bad.arw') 2>&1 | Out-String
Say "corrupt input: exit=$LASTEXITCODE output_chars=$($o.Length) mentions_failed=$($o -match 'Failed')  outputs=$((Get-ChildItem (Join-Path $fail 'out')).Count)"

# 3. Command-length limit: repeat the same copy N times on one command line. CreateProcess
#    allows 32767 characters; find where DNG Converter or the shell refuses.
$lim = Join-Path $Scratch 'limit'
New-Item -ItemType Directory -Force -Path (Join-Path $lim 'out') | Out-Null
$src = Join-Path $lim $RawName
Copy-Item (Join-Path $RawFolder $RawName) $src
foreach ($n in 2, 50, 150, 400) {
  $files = 1..$n | ForEach-Object { $src }
  $len = ($files | ForEach-Object { $_.Length + 3 } | Measure-Object -Sum).Sum
  try {
    $o = & $DngConverter -c -d (Join-Path $lim 'out') @files 2>&1 | Out-String
    Say "limit: files=$n approx_chars=$len exit=$LASTEXITCODE"
  } catch { Say "limit: files=$n approx_chars=$len refused: $($_.Exception.GetType().Name)" }
}

# 4. Photoshop through COM: 16-bit TIFFs from the two sidecar cases.
if ($Photoshop) {
  $ps = New-Object -ComObject Photoshop.Application
  Say "Photoshop version: $($ps.Version)"
  $work = Join-Path $Scratch 'ps'
  New-Item -ItemType Directory -Force -Path $work | Out-Null
  Copy-Item $jsx (Join-Path $work 'photoshop-render.jsx')
  $lines = foreach ($c in 'xmp-low', 'xmp-high') {
    "$(Join-Path $Scratch "$c\$RawName")`t$(Join-Path $work "$c.tif")"
  }
  Set-Content -Encoding ASCII (Join-Path $work 'jobs.txt') $lines
  $null = $ps.DoJavaScriptFile((Join-Path $work 'photoshop-render.jsx'))
  foreach ($c in 'xmp-low', 'xmp-high') {
    $t = Join-Path $work "$c.tif"
    if (Test-Path $t) { Say "photoshop ${c}: bytes=$((Get-Item $t).Length) bits=$(TiffBits $t) sha=$(Sha $t)" }
    else { Say "photoshop ${c}: NO OUTPUT" }
  }
  if ((Test-Path "$work\xmp-low.tif") -and (Test-Path "$work\xmp-high.tif")) {
    Say "photoshop follows XMP (TIFFs differ): $((Sha "$work\xmp-low.tif") -ne (Sha "$work\xmp-high.tif"))"
  }
} else { Say 'Photoshop part not run (no -Photoshop)' }
Say "Report: $rep"
