$ErrorActionPreference = "Stop"

$workspaceDir = "c:\Users\ADMIN\AndroidStudioProjects\bloodsync_android"
$srcDir = "$workspaceDir\report_src"
$outputHtml = "$workspaceDir\BloodSync_Project_Report.html"
$outputPdf = "$workspaceDir\BloodSync_Project_Report.pdf"

Write-Host "1. Reading and base64 encoding logos & screenshots..."
$srkBytes = [System.IO.File]::ReadAllBytes("$workspaceDir\srk_logo_square.png")
$srkB64 = "data:image/png;base64," + [Convert]::ToBase64String($srkBytes)

$kskvBytes = [System.IO.File]::ReadAllBytes("$workspaceDir\kskv_logo_perfect.png")
$kskvB64 = "data:image/png;base64," + [Convert]::ToBase64String($kskvBytes)

$s1Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_01_email_verification.jpg")
$s1B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s1Bytes)

$s2Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_02_blood_bank_portal_dashboard.jpg")
$s2B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s2Bytes)

$s3Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_03_blood_bank_signin.jpg")
$s3B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s3Bytes)

$s4Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_04_notifications_alerts.jpg")
$s4B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s4Bytes)

$s5Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_05_donor_registration.jpg")
$s5B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s5Bytes)

$s6Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_06_donation_details_modal.jpg")
$s6B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s6Bytes)

$s7Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_07_live_sos_tracking_radar.jpg")
$s7B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s7Bytes)

$s8Bytes = [System.IO.File]::ReadAllBytes("$srcDir\screenshots\screen_08_emergency_request_modal.jpg")
$s8B64 = "data:image/jpeg;base64," + [Convert]::ToBase64String($s8Bytes)

Write-Host "2. Reading stylesheet..."
$cssContent = [System.IO.File]::ReadAllText("$srcDir\style.css")

Write-Host "3. Reading modular content files..."
$parts = @(
    "part1_front_matter.html",
    "part2_chapter1_intro.html",
    "part3_chapter2_objectives.html",
    "part4_chapter3_analysis.html",
    "part5_chapter4_design.html",
    "part6_chapter5_requirements.html",
    "part7_chapter6_implementation.html",
    "part8_chapter7_testing.html",
    "part8b_chapter8_screenshots.html",
    "part9_chapter8_output.html",
    "part10_chapter9_conclusion.html",
    "part11_chapter10_references.html",
    "part12_annexure.html"
)

$bodyContent = ""
foreach ($part in $parts) {
    Write-Host "   Reading $part..."
    $fileText = [System.IO.File]::ReadAllText("$srcDir\$part")
    $bodyContent += "`n`n<!-- ==================== $part ==================== -->`n" + $fileText
}

Write-Host "4. Replacing logo and screenshot placeholders..."
$bodyContent = $bodyContent.Replace("##SRK_LOGO##", $srkB64)
$bodyContent = $bodyContent.Replace("##KSKV_LOGO##", $kskvB64)
$bodyContent = $bodyContent.Replace("##SCREEN_01##", $s1B64)
$bodyContent = $bodyContent.Replace("##SCREEN_02##", $s2B64)
$bodyContent = $bodyContent.Replace("##SCREEN_03##", $s3B64)
$bodyContent = $bodyContent.Replace("##SCREEN_04##", $s4B64)
$bodyContent = $bodyContent.Replace("##SCREEN_05##", $s5B64)
$bodyContent = $bodyContent.Replace("##SCREEN_06##", $s6B64)
$bodyContent = $bodyContent.Replace("##SCREEN_07##", $s7B64)
$bodyContent = $bodyContent.Replace("##SCREEN_08##", $s8B64)

Write-Host "5. Constructing full HTML document..."
$fullHtml = @"
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>BloodSync — Comprehensive Project Report</title>
  <style>
$cssContent
  </style>
</head>
<body>
$bodyContent
</body>
</html>
"@

[System.IO.File]::WriteAllText($outputHtml, $fullHtml, [System.Text.Encoding]::UTF8)
Write-Host "HTML successfully written to: $outputHtml (Size: $([Math]::Round((Get-Item $outputHtml).Length / 1KB, 1)) KB)"

Write-Host "6. Compiling PDF via Headless Chrome..."
$chromePath = "C:\Program Files\Google\Chrome\Application\chrome.exe"
if (!(Test-Path $chromePath)) {
    throw "Chrome not found at $chromePath"
}

$chromeArgs = @(
    "--headless=new",
    "--disable-gpu",
    "--no-pdf-header-footer",
    "--print-to-pdf=$outputPdf",
    "$outputHtml"
)
$process = Start-Process -FilePath $chromePath -ArgumentList $chromeArgs -Wait -PassThru -NoNewWindow
Start-Sleep -Seconds 2

if (Test-Path $outputPdf) {
    $pdfItem = Get-Item $outputPdf
    $bytes = [System.IO.File]::ReadAllBytes($outputPdf)
    $str = [System.Text.Encoding]::ASCII.GetString($bytes)
    $pageCount = ([regex]::Matches($str, "/Type\s*/Page[^s]")).Count
    
    Write-Host "=========================================================="
    Write-Host "🎉 SUCCESS! PDF Generated Successfully!"
    Write-Host "PDF Path:       $outputPdf"
    Write-Host "File Size:      $([Math]::Round($pdfItem.Length / 1MB, 2)) MB ($($pdfItem.Length) bytes)"
    Write-Host "Page Count:     $pageCount Pages"
    $desktopPdf = "C:\Users\ADMIN\Desktop\BloodSync_Project_Report.pdf"
    Copy-Item $outputPdf $desktopPdf -Force
    Write-Host "Desktop Copy:   $desktopPdf (Copied successfully!)"
    Write-Host "=========================================================="
} else {
    throw "PDF generation failed. Output file does not exist."
}
