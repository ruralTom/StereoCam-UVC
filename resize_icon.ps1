Add-Type -AssemblyName System.Drawing
$src = "C:\Users\niclo\Pictures\logousbcamera.png"
if (-Not (Test-Path $src)) { Write-Error "Imagem nao encontrada"; exit 1 }

# Create a master 1024x1024 icon for Play Store if not exists
$basePath = "c:\Users\niclo\.gemini\antigravity\scratch\MeuApp3D\app\src\main\res"
$playStoreIconFolder = "c:\Users\niclo\.gemini\antigravity\scratch\MeuApp3D\app\src\main"
$bpm = [System.Drawing.Image]::FromFile($src)
$outBmp = New-Object System.Drawing.Bitmap 512, 512
$g = [System.Drawing.Graphics]::FromImage($outBmp)
$g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
$g.DrawImage($bpm, 0, 0, 512, 512)
$g.Dispose()
$outBmp.Save((Join-Path $playStoreIconFolder "ic_launcher-playstore.png"), [System.Drawing.Imaging.ImageFormat]::Png)
$outBmp.Dispose()

# Create standard resolution icons
$res = [ordered]@{ "mipmap-mdpi" = 48; "mipmap-hdpi" = 72; "mipmap-xhdpi" = 96; "mipmap-xxhdpi" = 144; "mipmap-xxxhdpi" = 192 }

foreach ($k in $res.Keys) {
  $dir = Join-Path $basePath $k
  if (-Not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  $size = $res[$k]
  $outBmp2 = New-Object System.Drawing.Bitmap $size, $size
  $g2 = [System.Drawing.Graphics]::FromImage($outBmp2)
  $g2.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
  $g2.DrawImage($bpm, 0, 0, $size, $size)
  $g2.Dispose()
  $outBmp2.Save((Join-Path $dir "ic_launcher.png"), [System.Drawing.Imaging.ImageFormat]::Png)
  $outBmp2.Save((Join-Path $dir "ic_launcher_round.png"), [System.Drawing.Imaging.ImageFormat]::Png)
  $outBmp2.Dispose()
}

$bpm.Dispose()
Write-Host "Icons generated successfully"
