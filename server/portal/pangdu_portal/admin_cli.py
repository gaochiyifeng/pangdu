from __future__ import annotations

import argparse
import getpass
import os
from pathlib import Path
import secrets

from argon2 import PasswordHasher

from .auth import EMAIL_RE, PASSWORD_RE, write_audit
from .db import db_conn, init_db, now

def make_totp_secret() -> str:
    import base64
    return base64.b32encode(secrets.token_bytes(20)).decode("ascii").rstrip("=")

def print_ascii_qr(data: str) -> None:
    try:
        import qrcode
        qr = qrcode.QRCode(border=1)
        qr.add_data(data)
        qr.make(fit=True)
        qr.print_ascii(invert=True)
    except Exception:
        print(f"\n[TOTP 链接]: {data}\n")

def main() -> None:
    parser = argparse.ArgumentParser(description="Pangdu Portal Admin CLI")
    subparsers = parser.add_subparsers(dest="command", required=True)

    for command, help_text in (
        ("create-admin", "Create a full administrator account"),
        ("create-support", "Create a read-only feedback support account"),
    ):
        create_parser = subparsers.add_parser(command, help=help_text)
        create_parser.add_argument("--email", required=True, help="Account email address")
        create_parser.add_argument("--data-dir", default=os.environ.get("PANGDU_DATA_DIR", "/var/lib/pangdu-portal"))
        create_parser.add_argument("--no-totp", action="store_true", help="Disable TOTP 2FA (password-only login)")

    args = parser.parse_args()

    if args.command in {"create-admin", "create-support"}:
        role = "admin" if args.command == "create-admin" else "support"
        label = "管理员" if role == "admin" else "只读客服"
        email = args.email.strip().lower()
        password = getpass.getpass(f"请输入{label}账号密码（至少8位字母和数字） ")
        if not EMAIL_RE.fullmatch(email) or not PASSWORD_RE.fullmatch(password):
            raise SystemExit("请检查管理员邮箱与密码格式。")

        data_dir = Path(args.data_dir)
        init_db(data_dir)

        ph = PasswordHasher()
        pwd_hash = ph.hash(password)
        totp_secret = None if args.no_totp else make_totp_secret()
        user_id = ("adm_" if role == "admin" else "sup_") + secrets.token_hex(12)

        with db_conn(data_dir) as db:
            cur = db.execute("SELECT id FROM users WHERE email = ?", (email,))
            if cur.fetchone():
                raise SystemExit("该账号已存在，未修改原有权限或登录资料。")
            nickname = "Admin" if role == "admin" else "客服只读"
            track = "beta" if role == "admin" else "stable"
            db.execute(
                "INSERT INTO users (id, email, password_hash, nickname, role, status, release_track, token_version, totp_secret, created_at, last_login_at) VALUES (?, ?, ?, ?, ?, 'active', ?, 0, ?, ?, ?)",
                (user_id, email, pwd_hash, nickname, role, track, totp_secret, now(), now()),
            )
            write_audit(db, actor="local_admin_cli", action="create_admin" if role == "admin" else "create_support", target=user_id)
            print(f"{label}账号创建成功。")

        if totp_secret:
            totp_uri = f"otpauth://totp/Pangdu:{email}?secret={totp_secret}&issuer=Pangdu"
            print(f"\n================ {label}账号 TOTP 配置 ================")
            print("请在 Authenticator App（谷歌验证器 / 微软验证器等）中添加密钥或扫描下方二维码：")
            print(f"手动输入密钥（Base32）：{totp_secret}")
            print_ascii_qr(totp_uri)
            print("====================================================\n")

if __name__ == "__main__":
    main()
