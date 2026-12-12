#!/usr/bin/env python3
"""Provision Kurumi's AppRole SecretID on Windows or GNU/Linux using Python 3."""

import argparse
import csv
import getpass
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit
from urllib.request import url2pathname

ROOT = Path(__file__).resolve().parent.parent


def settings(list_roles=False):
    config = {}
    for line in (ROOT / ".env").read_text(encoding="utf-8-sig").splitlines():
        match = re.fullmatch(r"\s*(OPENBAO_[A-Z_]+)\s*=\s*(.*)", line)
        if not match:
            continue
        key, value = match.groups()
        if value.startswith(("'", '"')):
            quoted = re.fullmatch(r"""(["'])(.*?)\1\s*(?:#.*)?""", value)
            if not quoted:
                raise ValueError(f"Invalid quoting for {key}")
            value = quoted[2]
        else:
            value = re.split(r"\s+#", value, 1)[0].strip()
        config[key] = value
    if not list_roles:
        for key in ("OPENBAO_ROLE_ID", "OPENBAO_SECRET_ID_FILE"):
            if not config.get(key, "").strip():
                raise ValueError(f"Set {key} in .env")
    return config


def connect(config):
    host = config.get("OPENBAO_HOST", "localhost").strip("[]")
    port = int(config.get("OPENBAO_PORT", "8200"))
    scheme = config.get("OPENBAO_SCHEME", "https")
    if not re.fullmatch(r"[a-zA-Z0-9.:-]+", host) or not 1 <= port <= 65535:
        raise ValueError("Invalid OpenBao address")
    if scheme == "http" and host in ("127.0.0.1", "localhost", "::1"):
        return http.client.HTTPConnection(host, port, timeout=15)
    if scheme != "https":
        raise ValueError("Use HTTPS outside loopback")
    ca = config.get("OPENBAO_CA_RESOURCE")
    if ca and ca.startswith("file:"):
        ca = url2pathname(urlsplit(ca).path)
    context = ssl.create_default_context(cafile=str(ROOT / ca) if ca else None)
    return http.client.HTTPSConnection(host, port, timeout=15, context=context)


def restrict_windows_access(path):
    # Remove inherited grants before writing any secret bytes. Use the SID so
    # localized usernames and domain names do not affect ACL resolution.
    system = Path(os.environ["SystemRoot"]) / "System32"
    identity = subprocess.check_output([system / "whoami.exe", "/user", "/fo", "csv", "/nh"])
    sid = next(csv.reader([identity.decode("ascii", errors="replace").strip()]))[1]
    if not re.fullmatch(r"S-1-[0-9-]+", sid):
        raise ValueError("Cannot identify the current Windows account")
    subprocess.run([system / "icacls.exe", path, "/inheritance:r", "/grant:r", f"*{sid}:F"],
                   check=True, stdout=subprocess.DEVNULL)


def destination(config, args):
    target = ROOT / config["OPENBAO_SECRET_ID_FILE"]
    if target.resolve() == ROOT / ".env" or target.is_symlink() or target.is_dir():
        raise ValueError("Choose a regular file other than .env for OPENBAO_SECRET_ID_FILE")
    if target.exists() and not args.force:
        raise ValueError("SecretID file already exists. Use --force to replace it.")
    return target


def provision(args):
    valid_role = re.compile(r"[a-zA-Z0-9_-][a-zA-Z0-9_.-]*")
    if args.role is not None and not valid_role.fullmatch(args.role):
        raise ValueError("Invalid AppRole name")
    config = settings(args.list_roles)
    target = None if args.list_roles else destination(config, args)
    conn = connect(config)
    if args.dry_run:
        if args.list_roles:
            print(f"Would list AppRoles at {conn.host}:{conn.port}/v1/auth/approle/role")
        else:
            selection = args.role or "the AppRole matching OPENBAO_ROLE_ID"
            print(f"Would generate a SecretID for {selection} at {conn.host}:{conn.port} and save to {target}")
        return
    if args.token_stdin:
        token = sys.stdin.readline().strip()
    else:
        if not sys.stdin.isatty():
            raise ValueError("Use --token-stdin for non-interactive provisioning")
        token = getpass.getpass(f"OpenBao operator token for {conn.host}:{conn.port}: ")
    if not token or not token.isascii() or not token.isprintable():
        raise ValueError("Invalid operator token")

    def request(suffix, method="GET", *, lookup=False, update=None):
        path = "/v1/auth/approle/role" + suffix
        headers = {"X-Vault-Token": token, "Content-Type": "application/json"}
        conn.request(method, path, json.dumps(update or {}) if method == "POST" else None, headers)
        response = conn.getresponse()
        if lookup and response.status in (403, 404):
            # A listed role can be inaccessible or deleted between requests.
            response.read()
            return {}
        if method == "LIST" and response.status == 403:
            raise ValueError("Operator needs list access on auth/approle/role, or use --role NAME.")
        if method == "LIST" and response.status == 404:
            raise ValueError("No roles found. Check that AppRole is enabled at approle/ and a role exists.")
        if response.status == 404 and suffix.endswith("/role-id"):
            raise ValueError(
                f"OpenBao returned HTTP 404 for {path}. Check the AppRole name and auth/approle mount. "
                "Run this script with --list-roles and retry with --role NAME. "
                "OPENBAO_ROLE_ID is the login ID, not the role name."
            )
        if not 200 <= response.status < 300:
            raise ValueError(f"OpenBao returned HTTP {response.status} for {path}")
        if update is not None:
            response.read()
            return
        try:
            data = json.loads(response.read())["data"]
            if not isinstance(data, dict):
                raise TypeError
            return data
        except (ValueError, KeyError, TypeError):
            raise ValueError("Expected an unwrapped OpenBao data response") from None

    try:
        role = args.role
        if role is None or args.list_roles:
            names = request("", "LIST").get("keys", [])
            if not isinstance(names, list) or not all(isinstance(name, str) for name in names):
                raise ValueError("Invalid AppRole listing")
            if not names:
                raise ValueError("No AppRoles configured at approle/")
            if args.list_roles:
                for name in names:
                    print(name)
                return
            matches = []
            for name in names:
                if not valid_role.fullmatch(name):
                    continue
                data = request(f"/{name}/role-id", lookup=True)
                if data.get("role_id") == config["OPENBAO_ROLE_ID"]:
                    matches.append(name)
            if not matches:
                raise ValueError("No readable AppRole matches OPENBAO_ROLE_ID. Check the ID and role-id read access.")
            if len(matches) != 1:
                raise ValueError("Multiple AppRoles match OPENBAO_ROLE_ID. Specify --role NAME.")
            role = matches[0]
        elif request(f"/{role}/role-id").get("role_id") != config["OPENBAO_ROLE_ID"]:
            raise ValueError("AppRole does not match OPENBAO_ROLE_ID")
        uses = request(f"/{role}").get("secret_id_num_uses")
        if type(uses) is not int or uses < 0:
            raise ValueError(f"OpenBao did not return a valid secret_id_num_uses for {role}. No changes made.")
        if uses in (1, 2) and args.set_secret_id_uses is None:
            raise ValueError(
                f"AppRole {role} has secret_id_num_uses={uses}. Kurumi needs two logins at startup, one per migration run and more for rotation. "
                "An operator can rerun with --set-secret-id-uses N to change the role's limit for new SecretIDs."
            )
        if args.set_secret_id_uses is not None and uses not in (1, 2, args.set_secret_id_uses):
            raise ValueError(f"AppRole {role} already allows reuse (secret_id_num_uses={uses}). Omit --set-secret-id-uses.")
        target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        # mkstemp uses mode 0600 on Linux. Set an explicit ACL on Windows.
        fd, temp = tempfile.mkstemp(dir=target.parent)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as output:
                if os.name == "nt":
                    restrict_windows_access(temp)
                if uses in (1, 2):
                    request(f"/{role}/secret-id-num-uses", "POST",
                            update={"secret_id_num_uses": args.set_secret_id_uses})
                    print(f"Updated AppRole {role} to {args.set_secret_id_uses} uses per new SecretID.")
                    if request(f"/{role}").get("secret_id_num_uses") != args.set_secret_id_uses:
                        raise ValueError("Could not verify the new use limit. No SecretID requested.")
                result = request(f"/{role}/secret-id", "POST")
                secret = result.get("secret_id")
                if not isinstance(secret, str) or not secret.strip() or result.get("secret_id_num_uses") in (1, 2):
                    raise ValueError("OpenBao did not issue a reusable raw SecretID")
                output.write(secret)
            if args.force:
                os.replace(temp, target)
            else:
                os.link(temp, target)
        finally:
            Path(temp).unlink(missing_ok=True)
    finally:
        conn.close()
    print(f"SecretID saved to {target}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--list-roles", action="store_true", help="List AppRole names without generating a SecretID")
    parser.add_argument("--role", help="Skip discovery and verify this AppRole against OPENBAO_ROLE_ID")
    parser.add_argument("--set-secret-id-uses", type=int, metavar="N",
                        help="Raise a one- or two-use limit to N uses per new SecretID before issuance (N >= 3)")
    parser.add_argument("--force", action="store_true", help="Replace an existing SecretID file")
    parser.add_argument("--dry-run", action="store_true", help="Check settings without contacting OpenBao")
    parser.add_argument("--token-stdin", action="store_true", help="Read the operator token from standard input")
    args = parser.parse_args()
    if args.set_secret_id_uses is not None and (args.set_secret_id_uses < 3 or args.list_roles):
        parser.error("--set-secret-id-uses requires N >= 3 and cannot be used with --list-roles")
    try:
        provision(args)
    except (OSError, ValueError, http.client.HTTPException, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
