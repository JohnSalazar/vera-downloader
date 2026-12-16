<#
.SYNOPSIS
    Pipeline completo de build, assinatura, verificação, Git/GitHub Release e upload
    para a Google Play Store rodando 100% na workstation (zero créditos de GitHub Actions).

.DESCRIPTION
    Pede APENAS a senha da keystore uma única vez (com máscara e validação imediata via keytool)
    e executa todo o restante automaticamente:
      1. (Opcional) Incrementa versionCode e versionName patch (-BumpPatch).
      2. Roda testes unitários JVM, Android Lint, testes Python e gera release AAB + APK.
      3. Assina e verifica o AAB (jarsigner) e o APK (zipalign + apksigner) em dist/.
      4. Faz commit (se houver alterações rastreadas), push para origin/main, cria tag vX.Y.Z
         e publica/atualiza a GitHub Release via `gh` com APK e AAB anexados.
      5. Sobe o AAB assinado diretamente para o Google Play Console via `scripts/play_upload.py`
         (se `play-service-account.json` estiver presente localmente).

.EXAMPLE
    .\scripts\release.ps1
    .\scripts\release.ps1 -SkipBuild
    .\scripts\release.ps1 -BumpPatch -Track production
    .\scripts\release.ps1 -Track alpha -ReleaseNotes "Correções de segurança e estabilidade."
#>

[CmdletBinding()]
param(
    [switch]$BumpPatch,
    [switch]$SkipBuild,
    [switch]$SkipGit,
    [switch]$SkipGitHubRelease,
    [switch]$SkipPlayUpload,
    [string]$Track = "internal",
    [ValidateSet("completed", "draft")]
    [string]$ReleaseStatus = "completed",
    [string]$ReleaseNotes = "Melhorias de segurança, estabilidade e desempenho.",
    [string]$KeystorePath = "",
    [string]$KeyAlias = "vera-upload",
    [string]$PlayKeyPath = ""
)

$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    $KeystorePath = Join-Path $RepoRoot "upload-keystore.jks"
}
if ([string]::IsNullOrWhiteSpace($PlayKeyPath)) {
    $PlayKeyPath = if ($env:PLAY_SERVICE_ACCOUNT_JSON) {
        $env:PLAY_SERVICE_ACCOUNT_JSON
    } else {
        Join-Path $RepoRoot "play-service-account.json"
    }
}

# Localizar JDK 21 (compatível com Gradle 8.11.1 + AGP 8.9.2 + targetSdk 36)
$JdkCandidates = @(
    "C:\Program Files\Android\openjdk\jdk-21.0.13.1",
    $env:JAVA_HOME
)
$JdkHome = $JdkCandidates | Where-Object { $_ -and (Test-Path (Join-Path $_ "bin\jarsigner.exe")) } | Select-Object -First 1
if (-not $JdkHome) {
    throw "JDK válido com jarsigner.exe não encontrado. Defina JAVA_HOME para o JDK 21."
}
$env:JAVA_HOME = $JdkHome
$KeytoolExe = Join-Path $JdkHome "bin\keytool.exe"
$JarsignerExe = Join-Path $JdkHome "bin\jarsigner.exe"

# Localizar Android Build-Tools 36.0.0
$SdkDir = "D:\Android\Sdk"
$LocalProps = Join-Path $RepoRoot "local.properties"
if (Test-Path $LocalProps) {
    $sdkLine = Get-Content $LocalProps | Where-Object { $_ -match "^sdk\.dir=" } | Select-Object -First 1
    if ($sdkLine) {
        $parsedSdk = ($sdkLine -replace "^sdk\.dir=", "").Replace("\\", "\").Replace("\:", ":")
        if (Test-Path $parsedSdk) { $SdkDir = $parsedSdk }
    }
}
$BuildToolsDir = Join-Path $SdkDir "build-tools\36.0.0"
$ZipalignExe = Join-Path $BuildToolsDir "zipalign.exe"
$ApksignerBat = Join-Path $BuildToolsDir "apksigner.bat"

foreach ($req in @($KeystorePath, $KeytoolExe, $JarsignerExe, $ZipalignExe, $ApksignerBat)) {
    if (-not (Test-Path $req)) {
        throw "Dependência obrigatória não encontrada: $req"
    }
}

function Read-AppVersion {
    param([string]$GradleFile)
    $content = Get-Content $GradleFile -Raw -Encoding UTF8
    $codeMatch = [regex]::Match($content, 'versionCode\s*=\s*(\d+)')
    $nameMatch = [regex]::Match($content, 'versionName\s*=\s*"([^"]+)"')
    if (-not $codeMatch.Success -or -not $nameMatch.Success) {
        throw "Não foi possível ler versionCode/versionName de $GradleFile"
    }
    return [PSCustomObject]@{
        VersionCode = [int]$codeMatch.Groups[1].Value
        VersionName = $nameMatch.Groups[1].Value
    }
}

function Bump-AppVersionPatch {
    param([string]$GradleFile)
    $ver = Read-AppVersion $GradleFile
    $parts = $ver.VersionName.Split('.')
    if ($parts.Count -ne 3) {
        throw "versionName '$($ver.VersionName)' não segue semver X.Y.Z para -BumpPatch."
    }
    $newCode = $ver.VersionCode + 1
    $newName = "$($parts[0]).$($parts[1]).$([int]$parts[2] + 1)"
    $content = Get-Content $GradleFile -Raw -Encoding UTF8
    $content = [regex]::Replace($content, 'versionCode\s*=\s*\d+', "versionCode = $newCode", 1)
    $content = [regex]::Replace($content, 'versionName\s*=\s*"[^"]+"', "versionName = `"$newName`"", 1)
    Set-Content -Path $GradleFile -Value $content -NoNewline -Encoding UTF8
    Write-Host "[1/6] Versão incrementada: $($ver.VersionName) ($($ver.VersionCode)) -> $newName ($newCode)" -ForegroundColor Cyan
    return [PSCustomObject]@{ VersionCode = $newCode; VersionName = $newName }
}

function ConvertFrom-SecureToPlain {
    param([System.Security.SecureString]$Secure)
    $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($Secure)
    try {
        return [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    } finally {
        [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }
}

function Test-NativeExitZero {
    param([scriptblock]$Command)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & $Command 2>&1 | Out-Null
        return ($LASTEXITCODE -eq 0)
    } finally {
        $ErrorActionPreference = $prev
    }
}

# 0) Pedir e validar a senha da keystore ANTES de gastar tempo no build
$verified = $false
$plainPass = $null
try {
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        $sec = Read-Host -Prompt "Senha da keystore ($KeyAlias em $(Split-Path $KeystorePath -Leaf))" -AsSecureString
        $plainPass = ConvertFrom-SecureToPlain $sec
        $env:VERA_KS_PASS = $plainPass
        if (Test-NativeExitZero { & $KeytoolExe -list -keystore $KeystorePath -alias $KeyAlias -storepass:env VERA_KS_PASS }) {
            $verified = $true
            Write-Host "[OK] Senha da keystore validada." -ForegroundColor Green
            break
        }
        Write-Host "[ERRO] Senha incorreta (tentativa $attempt/3). Tente novamente." -ForegroundColor Yellow
    }
    if (-not $verified) {
        throw "Falha na validação da senha da keystore após 3 tentativas."
    }

    $GradleFile = Join-Path $RepoRoot "app\build.gradle.kts"
    if ($BumpPatch) {
        $Ver = Bump-AppVersionPatch $GradleFile
    } else {
        $Ver = Read-AppVersion $GradleFile
        Write-Host "[1/6] Usando versão atual: v$($Ver.VersionName) (versionCode $($Ver.VersionCode))" -ForegroundColor Cyan
    }
    $Tag = "v$($Ver.VersionName)"

    # 2) Testes + Lint + Build Release local (zero GitHub Actions)
    $UnsignedAab = Join-Path $RepoRoot "app\build\outputs\bundle\release\app-release.aab"
    $UnsignedApk = Join-Path $RepoRoot "app\build\outputs\apk\release\app-release-unsigned.apk"

    if (-not $SkipBuild) {
        Write-Host "[2/6] Rodando testes unitários, Android Lint, Python tests e build Release local..." -ForegroundColor Cyan
        Push-Location $RepoRoot
        try {
            & .\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:bundleRelease :app:assembleRelease --offline --no-daemon --console=plain "-Pkotlin.compiler.execution.strategy=in-process" --max-workers=2 "-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8"
            if ($LASTEXITCODE -ne 0) {
                throw "Build/testes/lint Gradle falharam (exit $LASTEXITCODE)."
            }
            & python -B -m unittest discover -s tests -v
            if ($LASTEXITCODE -ne 0) {
                throw "Testes Python (tests/) falharam (exit $LASTEXITCODE)."
            }
        } finally {
            Pop-Location
        }
    } else {
        Write-Host "[2/6] -SkipBuild ativo: usando artefatos release já compilados." -ForegroundColor Cyan
        if (-not (Test-Path $UnsignedAab) -or -not (Test-Path $UnsignedApk)) {
            throw "Artefatos release não encontrados. Rode sem -SkipBuild primeiro."
        }
    }

    # 3) Assinar e verificar AAB + APK em dist/ (fora do Git)
    Write-Host "[3/6] Assinando e verificando AAB e APK em dist/..." -ForegroundColor Cyan
    $DistDir = Join-Path $RepoRoot "dist"
    New-Item -ItemType Directory -Path $DistDir -Force | Out-Null

    $SignedAab = Join-Path $DistDir "vera-downloader-$Tag.aab"
    $AlignedApk = Join-Path $DistDir "vera-downloader-$Tag-aligned.apk"
    $SignedApk = Join-Path $DistDir "vera-downloader-$Tag.apk"

    Copy-Item -Path $UnsignedAab -Destination $SignedAab -Force
    & $JarsignerExe -sigalg SHA256withRSA -digestalg SHA-256 -keystore $KeystorePath -storepass:env VERA_KS_PASS -keypass:env VERA_KS_PASS $SignedAab $KeyAlias
    if ($LASTEXITCODE -ne 0) { throw "jarsigner falhou ao assinar $SignedAab" }
    & $JarsignerExe -verify $SignedAab
    if ($LASTEXITCODE -ne 0) { throw "Verificação da assinatura do AAB falhou" }

    & $ZipalignExe -f -p 4 $UnsignedApk $AlignedApk
    if ($LASTEXITCODE -ne 0) { throw "zipalign falhou" }
    & $ApksignerBat sign --ks $KeystorePath --ks-key-alias $KeyAlias --ks-pass env:VERA_KS_PASS --key-pass env:VERA_KS_PASS --out $SignedApk $AlignedApk
    if ($LASTEXITCODE -ne 0) { throw "apksigner falhou ao assinar $SignedApk" }
    & $ApksignerBat verify --print-certs $SignedApk
    if ($LASTEXITCODE -ne 0) { throw "Verificação da assinatura do APK falhou" }
    Remove-Item $AlignedApk -Force -ErrorAction SilentlyContinue

    # Limpar senha do ambiente assim que a assinatura terminar
    Remove-Item Env:VERA_KS_PASS -ErrorAction SilentlyContinue
    $plainPass = $null

    Write-Host "[OK] Artefatos assinados e verificados:" -ForegroundColor Green
    Write-Host "     AAB: $SignedAab"
    Write-Host "     APK: $SignedApk"

    # 4) Commit + Push + Tag no repositório Git (ignorando store-assets/ e dist/)
    if (-not $SkipGit) {
        Write-Host "[4/6] Sincronizando repositório Git (commit, push main e tag $Tag)..." -ForegroundColor Cyan
        $trackedChanges = (& git -C $RepoRoot status --porcelain --untracked-files=no)
        if ($trackedChanges) {
            & git -C $RepoRoot add -u
            & git -C $RepoRoot commit -m "release: bump $Tag (versionCode $($Ver.VersionCode))"
            if ($LASTEXITCODE -ne 0) { throw "git commit falhou" }
        }
        & git -C $RepoRoot push origin main
        if ($LASTEXITCODE -ne 0) { throw "git push origin main falhou" }

        $existingTag = (& git -C $RepoRoot tag -l $Tag)
        if (-not $existingTag) {
            & git -C $RepoRoot tag -a $Tag -m "Vera Downloader $Tag (versionCode $($Ver.VersionCode))"
        }
        & git -C $RepoRoot push origin $Tag
        if ($LASTEXITCODE -ne 0) { throw "git push origin $Tag falhou" }
    } else {
        Write-Host "[4/6] -SkipGit ativo: pulando commit/push/tag." -ForegroundColor Yellow
    }

    # 5) Publicar/atualizar GitHub Release via gh CLI (local, zero Actions)
    if (-not $SkipGitHubRelease) {
        $ghCmd = Get-Command gh -ErrorAction SilentlyContinue
        if ($ghCmd) {
            Write-Host "[5/6] Publicando GitHub Release $Tag com APK e AAB assinados..." -ForegroundColor Cyan
            Push-Location $RepoRoot
            try {
                if (Test-NativeExitZero { & gh release view $Tag }) {
                    & gh release upload $Tag $SignedApk $SignedAab --clobber
                } else {
                    & gh release create $Tag $SignedApk $SignedAab --title "Vera Downloader $Tag" --notes $ReleaseNotes
                }
                if ($LASTEXITCODE -ne 0) { throw "Falha ao publicar GitHub Release $Tag" }
            } finally {
                Pop-Location
            }
        } else {
            Write-Host "[5/6] gh CLI não encontrado; pulando GitHub Release." -ForegroundColor Yellow
        }
    }

    # 6) Upload automático do AAB assinado para o Google Play Console
    if (-not $SkipPlayUpload) {
        Write-Host "[6/6] Enviando AAB assinado para a Google Play Store (faixa: $Track)..." -ForegroundColor Cyan
        if (Test-Path $PlayKeyPath) {
            $PlayScript = Join-Path $RepoRoot "scripts\play_upload.py"
            & python -B $PlayScript --package com.vera.downloader --aab $SignedAab --key $PlayKeyPath --track $Track --status $ReleaseStatus --release-name $Ver.VersionName --notes-pt $ReleaseNotes
            if ($LASTEXITCODE -ne 0) {
                throw "Upload para o Google Play Console falhou (exit $LASTEXITCODE)."
            }
        } else {
            Write-Host "[AVISO] Chave de conta de serviço do Google Play não encontrada em: $PlayKeyPath" -ForegroundColor Yellow
            Write-Host "        Para ativar o upload 100% automático para a Play Store (configuração única):" -ForegroundColor Yellow
            Write-Host "        1. Google Cloud Console -> IAM & Admin -> Service Accounts -> Criar conta -> baixar JSON" -ForegroundColor Yellow
            Write-Host "        2. Ativar 'Google Play Android Developer API' no projeto Google Cloud" -ForegroundColor Yellow
            Write-Host "        3. Google Play Console -> Usuários e permissões -> Convidar o e-mail da conta de serviço com permissão de Releases" -ForegroundColor Yellow
            Write-Host "        4. Salvar o arquivo JSON como: $PlayKeyPath (já protegido no .gitignore)" -ForegroundColor Yellow
            Write-Host "        Depois disso, basta rodar .\scripts\release.ps1 -SkipBuild para enviar automaticamente!" -ForegroundColor Yellow
        }
    }

    Write-Host "`n[CONCLUÍDO] Pipeline local de release $Tag finalizado com sucesso." -ForegroundColor Green
} finally {
    Remove-Item Env:VERA_KS_PASS -ErrorAction SilentlyContinue
    $plainPass = $null
}
