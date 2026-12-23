#Requires -Version 7.0
using namespace System.IO.Compression
using namespace System.Reflection.PortableExecutable

$ErrorActionPreference = 'Stop'
$desktop = Split-Path -Parent $PSScriptRoot
$version = (Get-Content -LiteralPath "$desktop/package.json" -Raw | ConvertFrom-Json).version
$config = Get-Content -LiteralPath "$desktop/src-tauri/tauri.conf.json" -Raw | ConvertFrom-Json
if (!$version -or $version -cne $config.version) {
    throw 'The package.json and Tauri versions must match.'
}

$build = "$desktop/src-tauri/target/release"
$product = $config.productName
$installer = Get-Item -LiteralPath "$build/bundle/nsis/${product}_${version}_x64-setup.exe"
# webview2-com-sys links WebView2LoaderStatic on MSVC. The runtime is installed separately.
$files = Get-Item -LiteralPath "$build/easy-naive-proxy.exe", "$build/naive.exe", "$build/LICENSE"
foreach ($file in $files + $installer) {
    if (!$file.Length) { throw "Empty file $file" }
    if ($file.Extension -ne '.exe') { continue }
    $reader = [PEReader]::new($file.OpenRead())
    try {
        # NSIS can use a 32-bit installer stub even for an x64 application.
        if (!$reader.PEHeaders.IsExe -or
            ($file -ne $installer -and $reader.PEHeaders.CoffHeader.Machine -ne [Machine]::Amd64)) {
            throw "Unexpected executable format in $file"
        }
    } finally {
        $reader.Dispose()
    }
}

$base = "$desktop/release/Easy-Naive-Proxy-$version-windows-x64"
[void][System.IO.Directory]::CreateDirectory("$desktop/release")
$zip = [ZipArchive]::new([System.IO.File]::Create("$base.zip"), [ZipArchiveMode]::Create)
try {
    foreach ($file in $files) {
        [void][ZipFileExtensions]::CreateEntryFromFile($zip, $file.FullName, "$product/$($file.Name)")
    }
} finally {
    $zip.Dispose()
}
Copy-Item -LiteralPath $installer.FullName -Destination "$base-setup.exe" -Force
