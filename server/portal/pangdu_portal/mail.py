from __future__ import annotations

from email.header import Header
from email.mime.text import MIMEText
import logging
import os
import smtplib
import ssl
from typing import Optional

logger = logging.getLogger("pangdu_portal.mail")

class Mailer:
    def __init__(
        self,
        host: str = "",
        port: int = 465,
        use_ssl: bool = True,
        user: str = "",
        password: str = "",
        mail_from: str = "胖嘟 <noreply@example.com>",
        mock_mode: bool = False,
    ):
        self.host = host
        self.port = port
        self.use_ssl = use_ssl
        self.user = user
        self.password = password
        self.mail_from = mail_from
        self.mock_mode = mock_mode
        self.sent_messages: list[dict] = []

    @classmethod
    def from_env(cls) -> "Mailer":
        host = os.environ.get("PANGDU_SMTP_HOST", "")
        port = int(os.environ.get("PANGDU_SMTP_PORT", "465"))
        use_ssl = os.environ.get("PANGDU_SMTP_SSL", "1") == "1"
        user = os.environ.get("PANGDU_SMTP_USER", "")
        password = os.environ.get("PANGDU_SMTP_PASSWORD", "")
        mail_from = os.environ.get("PANGDU_MAIL_FROM", "").strip() or user
        mock = os.environ.get("PANGDU_MOCK_MAIL", "0") == "1" or not (host and user and password)
        return cls(host, port, use_ssl, user, password, mail_from, mock_mode=mock)

    def send(self, to_email: str, subject: str, text_body: str, html_body: Optional[str] = None) -> bool:
        domain = to_email.split("@")[-1] if "@" in to_email else "unknown"
        if self.mock_mode:
            logger.info("Mock mail sent to domain @%s: %s", domain, subject)
            self.sent_messages.append({
                "to": to_email,
                "subject": subject,
                "text": text_body,
                "html": html_body,
            })
            return True

        if not (self.host and self.user and self.password):
            return False
        msg = MIMEText(text_body, "plain", "utf-8")
        msg["Subject"] = Header(subject, "utf-8")
        msg["From"] = self.mail_from
        msg["To"] = to_email

        try:
            for attempt in range(2):
                try:
                    if self.use_ssl:
                        with smtplib.SMTP_SSL(self.host, self.port, timeout=15, context=ssl.create_default_context()) as server:
                            server.login(self.user, self.password)
                            server.sendmail(self.user, [to_email], msg.as_string())
                    else:
                        with smtplib.SMTP(self.host, self.port, timeout=15) as server:
                            server.starttls(context=ssl.create_default_context())
                            server.login(self.user, self.password)
                            server.sendmail(self.user, [to_email], msg.as_string())
                    logger.info("Mail successfully sent to @%s", domain)
                    return True
                except Exception as ex:
                    if attempt == 1:
                        logger.error("SMTP delivery failed (%s)", type(ex).__name__)
                        return False
        except Exception as e:
            logger.error("SMTP delivery failed (%s)", type(e).__name__)
            return False
        return False

    def send_register_code(self, email: str, code: str) -> bool:
        subject = "【胖嘟】注册验证码"
        body = f"你的胖嘟验证码是 {code}，15 分钟内有效。不是你本人操作请忽略。"
        return self.send(email, subject, body)

    def send_reset_link(self, email: str, reset_url: str) -> bool:
        subject = "【胖嘟】重置密码"
        body = f"你正在申请重置胖嘟账号密码，请点击以下链接进行重置（30 分钟内有效）：\n{reset_url}\n\n若非本人操作，请忽略此邮件。"
        return self.send(email, subject, body)
