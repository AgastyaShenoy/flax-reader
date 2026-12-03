param(
    [string]$OutPath = (Join-Path (Split-Path $PSScriptRoot -Parent) "installer\flax-reader.ico")
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Drawing

$outDir = Split-Path $OutPath -Parent
if (-not (Test-Path $outDir)) {
    New-Item -ItemType Directory -Path $outDir -Force | Out-Null
}

$sizes = @(16, 32, 48, 64, 256)
$pngFrames = @()
$brushColor = [System.Drawing.Color]::FromArgb(255, 0x5B, 0x7B, 0xD0)

foreach ($sz in $sizes) {
    $bmp = New-Object System.Drawing.Bitmap($sz, $sz, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.Clear([System.Drawing.Color]::Transparent)

    $scale = [float]$sz / 108.0
    $g.ScaleTransform($scale, $scale)
    $g.TranslateTransform(4.0, 4.0)

    $path = New-Object System.Drawing.Drawing2D.GraphicsPath([System.Drawing.Drawing2D.FillMode]::Winding)

    # Petal 1
    $path.StartFigure()
    $path.AddBezier(49.16, 42.04, 55.34, 40.58, 68.99, 29.78, 67.25, 13.27)
    $path.AddBezier(67.25, 13.27, 66.24, 3.60, 66.56, -0.51, 50.90, 1.14)
    $path.AddBezier(50.90, 1.14, 39.34, 2.35, 29.94, 7.41, 30.95, 17.08)
    $path.AddBezier(30.95, 17.08, 32.69, 33.59, 44.45, 41.72, 49.16, 42.04)
    $path.CloseFigure()

    # Petal 2
    $path.StartFigure()
    $path.AddBezier(57.31, 46.75, 60.61, 52.17, 75.10, 61.81, 90.27, 55.06)
    $path.AddBezier(90.27, 55.06, 99.15, 51.11, 103.15, 50.14, 96.75, 35.75)
    $path.AddBezier(96.75, 35.75, 92.02, 25.13, 84.30, 17.76, 75.42, 21.71)
    $path.AddBezier(75.42, 21.71, 60.25, 28.47, 56.16, 42.17, 57.31, 46.75)
    $path.CloseFigure()

    # Petal 3
    $path.StartFigure()
    $path.AddBezier(55.35, 55.95, 51.21, 60.76, 46.52, 77.52, 57.63, 89.86)
    $path.AddBezier(57.63, 89.86, 64.14, 97.08, 66.29, 100.60, 77.99, 90.06)
    $path.AddBezier(77.99, 90.06, 86.63, 82.28, 91.26, 72.66, 84.76, 65.44)
    $path.AddBezier(84.76, 65.44, 73.65, 53.10, 59.35, 53.44, 55.35, 55.95)
    $path.CloseFigure()

    # Petal 4
    $path.StartFigure()
    $path.AddBezier(46.00, 56.93, 40.14, 54.48, 22.75, 55.20, 14.45, 69.58)
    $path.AddBezier(14.45, 69.58, 9.59, 77.99, 6.91, 81.13, 20.55, 89.00)
    $path.AddBezier(20.55, 89.00, 30.62, 94.81, 41.20, 96.24, 46.06, 87.83)
    $path.AddBezier(46.06, 87.83, 54.36, 73.45, 49.62, 59.95, 46.00, 56.93)
    $path.CloseFigure()

    # Petal 5
    $path.StartFigure()
    $path.AddBezier(42.17, 48.34, 42.69, 42.01, 36.64, 25.69, 20.40, 22.24)
    $path.AddBezier(20.40, 22.24, 10.89, 20.22, 7.08, 18.64, 3.81, 34.05)
    $path.AddBezier(3.81, 34.05, 1.39, 45.42, 3.30, 55.92, 12.81, 57.94)
    $path.AddBezier(12.81, 57.94, 29.05, 61.39, 40.42, 52.72, 42.17, 48.34)
    $path.CloseFigure()

    # Center dot
    $path.AddEllipse(44.60, 44.60, 10.80, 10.80)

    $brush = New-Object System.Drawing.SolidBrush($brushColor)
    $g.FillPath($brush, $path)

    $ms = New-Object System.IO.MemoryStream
    $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
    $pngFrames += ,@($sz, $ms.ToArray())

    $ms.Dispose()
    $brush.Dispose()
    $path.Dispose()
    $g.Dispose()
    $bmp.Dispose()
}

$fs = [System.IO.File]::Open($OutPath, [System.IO.FileMode]::Create)
$bw = New-Object System.IO.BinaryWriter($fs)

# ICONDIR header: reserved (0), type (1 = ICO), count
$bw.Write([uint16]0)
$bw.Write([uint16]1)
$bw.Write([uint16]$pngFrames.Count)

$offset = 6 + (16 * $pngFrames.Count)
foreach ($frame in $pngFrames) {
    $sz = [int]$frame[0]
    $bytes = [byte[]]$frame[1]
    $dim = if ($sz -ge 256) { [byte]0 } else { [byte]$sz }
    $bw.Write($dim)              # bWidth
    $bw.Write($dim)              # bHeight
    $bw.Write([byte]0)           # bColorCount
    $bw.Write([byte]0)           # bReserved
    $bw.Write([uint16]1)         # wPlanes
    $bw.Write([uint16]32)        # wBitCount
    $bw.Write([uint32]$bytes.Length)
    $bw.Write([uint32]$offset)
    $offset += $bytes.Length
}

foreach ($frame in $pngFrames) {
    $bw.Write([byte[]]$frame[1])
}

$bw.Flush()
$bw.Dispose()
$fs.Dispose()
Write-Host "Generated $OutPath ($((Get-Item $OutPath).Length) bytes)"
