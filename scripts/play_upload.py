#!/usr/bin/env python3
"""
Upload automatizado de Android App Bundle (.aab) para o Google Play Console
usando exclusivamente a biblioteca padrão do Python 3 + OpenSSL (Git for Windows).

Zero dependências pip externas.
Requer uma conta de serviço do Google Play Developer API (`play-service-account.json`,
fora do Git / já listado no .gitignore) com permissão de release no Google Play Console.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

OAUTH_SCOPE = "https://www.googleapis.com/auth/androidpublisher"
API_BASE = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications"
UPLOAD_BASE = "https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications"


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def find_openssl(explicit: str | None = None) -> str:
    candidates = [
        explicit,
        os.environ.get("OPENSSL_EXE"),
        shutil.which("openssl"),
        r"C:\Program Files\Git\usr\bin\openssl.exe",
        r"C:\Program Files\Git\mingw64\bin\openssl.exe",
    ]
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            return candidate
    raise FileNotFoundError(
        "openssl.exe não encontrado. Instale o Git for Windows ou defina OPENSSL_EXE."
    )


def build_jwt_signing_input(client_email: str, token_uri: str, now: int | None = None) -> str:
    iat = int(time.time()) if now is None else int(now)
    header = {"alg": "RS256", "typ": "JWT"}
    claims = {
        "iss": client_email,
        "scope": OAUTH_SCOPE,
        "aud": token_uri,
        "iat": iat,
        "exp": iat + 3600,
    }
    return (
        b64url(json.dumps(header, separators=(",", ":")).encode("utf-8"))
        + "."
        + b64url(json.dumps(claims, separators=(",", ":")).encode("utf-8"))
    )


def sign_rs256_with_openssl(signing_input: str, private_key_pem: str, openssl_exe: str) -> str:
    tmp_path: str | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", suffix=".pem", delete=False, encoding="utf-8"
        ) as key_file:
            key_file.write(private_key_pem)
            tmp_path = key_file.name
        proc = subprocess.run(
            [openssl_exe, "dgst", "-sha256", "-sign", tmp_path],
            input=signing_input.encode("ascii"),
            capture_output=True,
            check=False,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise RuntimeError(f"OpenSSL falhou ao assinar JWT: {err}")
        return f"{signing_input}.{b64url(proc.stdout)}"
    finally:
        if tmp_path:
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def http_json(
    method: str,
    url: str,
    *,
    headers: dict[str, str] | None = None,
    body: bytes | None = None,
    timeout: int = 120,
) -> dict:
    req = urllib.request.Request(url, data=body, headers=headers or {}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return json.loads(raw) if raw.strip() else {}
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {exc.code} em {method} {url}: {detail}") from exc


def fetch_access_token(service_account: dict, openssl_exe: str) -> str:
    client_email = service_account.get("client_email", "").strip()
    private_key = service_account.get("private_key", "").strip()
    token_uri = service_account.get("token_uri", "https://oauth2.googleapis.com/token").strip()
    if not client_email or not private_key:
        raise ValueError("JSON da conta de serviço inválido: faltam client_email ou private_key.")

    signing_input = build_jwt_signing_input(client_email, token_uri)
    assertion = sign_rs256_with_openssl(signing_input, private_key, openssl_exe)
    form = urllib.parse.urlencode(
        {
            "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "assertion": assertion,
        }
    ).encode("utf-8")
    resp = http_json(
        "POST",
        token_uri,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        body=form,
    )
    token = resp.get("access_token")
    if not token:
        raise RuntimeError(f"Resposta OAuth sem access_token: {resp}")
    return token


def upload_aab(
    package_name: str,
    aab_path: Path,
    service_account_path: Path,
    track: str = "internal",
    status: str = "completed",
    release_name: str | None = None,
    release_notes_pt: str | None = None,
    openssl_exe: str | None = None,
) -> dict:
    if not aab_path.is_file():
        raise FileNotFoundError(f"Arquivo AAB não encontrado: {aab_path}")
    if not service_account_path.is_file():
        raise FileNotFoundError(f"Chave da conta de serviço não encontrada: {service_account_path}")

    openssl = find_openssl(openssl_exe)
    service_account = json.loads(service_account_path.read_text(encoding="utf-8"))
    access_token = fetch_access_token(service_account, openssl)
    auth_headers = {"Authorization": f"Bearer {access_token}"}

    # 1. Criar Edit
    edit = http_json(
        "POST",
        f"{API_BASE}/{package_name}/edits",
        headers={**auth_headers, "Content-Type": "application/json"},
        body=b"{}",
    )
    edit_id = edit["id"]
    print(f"[Play API] Edit criado: {edit_id}")

    # 2. Enviar AAB
    aab_bytes = aab_path.read_bytes()
    print(f"[Play API] Enviando {aab_path.name} ({len(aab_bytes):,} bytes)...")
    bundle = http_json(
        "POST",
        f"{UPLOAD_BASE}/{package_name}/edits/{edit_id}/bundles?uploadType=media",
        headers={**auth_headers, "Content-Type": "application/octet-stream"},
        body=aab_bytes,
        timeout=600,
    )
    version_code = bundle.get("versionCode")
    if not version_code:
        raise RuntimeError(f"Upload não retornou versionCode: {bundle}")
    print(f"[Play API] Bundle aceito com versionCode={version_code}")

    # 3. Associar à faixa (track)
    release_obj: dict = {
        "status": status,
        "versionCodes": [str(version_code)],
    }
    if release_name:
        release_obj["name"] = release_name
    if release_notes_pt:
        release_obj["releaseNotes"] = [{"language": "pt-BR", "text": release_notes_pt}]

    def put_track(rel_status: str) -> dict:
        release_obj["status"] = rel_status
        payload = json.dumps({"track": track, "releases": [release_obj]}).encode("utf-8")
        return http_json(
            "PUT",
            f"{API_BASE}/{package_name}/edits/{edit_id}/tracks/{track}",
            headers={**auth_headers, "Content-Type": "application/json"},
            body=payload,
        )

    applied_status = status
    try:
        put_track(status)
    except RuntimeError as exc:
        # Apps ainda em rascunho no Play Console exigem status "draft" até a 1ª publicação
        if status == "completed" and "draft" in str(exc).lower():
            print("[Play API] App ainda em modo rascunho; repetindo track com status='draft'...")
            applied_status = "draft"
            put_track("draft")
        else:
            raise

    # 4. Commitar Edit
    committed = http_json(
        "POST",
        f"{API_BASE}/{package_name}/edits/{edit_id}:commit",
        headers={**auth_headers, "Content-Type": "application/json"},
        body=b"",
    )
    print(
        f"[Play API] Publicado com sucesso na faixa '{track}' "
        f"(versionCode={version_code}, status={applied_status}, edit={committed.get('id', edit_id)})"
    )
    return {
        "edit_id": committed.get("id", edit_id),
        "version_code": version_code,
        "track": track,
        "status": applied_status,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Envia um AAB assinado para o Google Play Console via Publishing API v3."
    )
    parser.add_argument("--package", default="com.vera.downloader", help="Package name do app")
    parser.add_argument("--aab", required=True, help="Caminho do arquivo .aab assinado")
    parser.add_argument(
        "--key",
        default=os.environ.get("PLAY_SERVICE_ACCOUNT_JSON", "play-service-account.json"),
        help="Caminho do JSON da conta de serviço do Google Play",
    )
    parser.add_argument(
        "--track",
        default="internal",
        help="Faixa do Play Console (ex.: internal, alpha, beta, production)",
    )
    parser.add_argument(
        "--status",
        default="completed",
        choices=("completed", "draft"),
        help="Status da release (padrão: completed; faz fallback automático para draft se exigido)",
    )
    parser.add_argument("--release-name", default=None, help="Nome da release (ex.: 1.0.4)")
    parser.add_argument("--notes-pt", default=None, help="Notas da versão em pt-BR")
    parser.add_argument("--openssl", default=None, help="Caminho explícito do openssl.exe")
    args = parser.parse_args(argv)

    try:
        upload_aab(
            package_name=args.package,
            aab_path=Path(args.aab),
            service_account_path=Path(args.key),
            track=args.track,
            status=args.status,
            release_name=args.release_name,
            release_notes_pt=args.notes_pt,
            openssl_exe=args.openssl,
        )
        return 0
    except Exception as exc:
        print(f"[Play API] ERRO: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
