# One-time setup for the personal Android Auto debug builds. Requires GitHub CLI and keytool.
$ErrorActionPreference = 'Stop'
$repo = 'tcater/RadioDroid'
$name = 'RADIODROID_DEBUG_KEYSTORE_BASE64'
$gh = (Get-Command gh.exe -CommandType Application).Source
$keytool = Join-Path $env:ProgramFiles 'Android\Android Studio\jbr\bin\keytool.exe'
if (!(Test-Path -LiteralPath $keytool)) {
    $keytool = (Get-Command keytool.exe -CommandType Application).Source
}
$existing = & $gh secret list --repo $repo --json name --jq '.[].name'
if ($LASTEXITCODE -ne 0) { throw 'Check gh auth login and repository access.' }
if ($existing -contains $name) { throw 'A signing secret exists. Leaving it unchanged.' }
$folder = Join-Path $env:LOCALAPPDATA 'RadioDroidAutoSigning'
$key = Join-Path $folder 'debug.keystore'
New-Item -ItemType Directory -Path $folder -Force | Out-Null
if (!(Test-Path -LiteralPath $key)) {
    & $keytool -genkeypair -keystore $key -storetype JKS -alias androiddebugkey -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Android Debug,O=Android,C=CA' -storepass android -keypass android
    if ($LASTEXITCODE -ne 0) { throw 'Key generation failed.' }
}
& $keytool -list -keystore $key -storepass android -alias androiddebugkey
if ($LASTEXITCODE -ne 0) { throw 'Key validation failed.' }
[Convert]::ToBase64String([IO.File]::ReadAllBytes($key)) | & $gh secret set $name --repo $repo
if ($LASTEXITCODE -ne 0) { throw 'Secret upload failed. The local key is preserved for a retry.' }
Write-Output "Signing enabled for future APK builds. Back up this private file securely and keep it out of Git: $key"
