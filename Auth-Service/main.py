import json
import os
import secrets
import smtplib
import threading
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from email.message import EmailMessage
from typing import Dict, Any, List, Optional

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from pydantic import BaseModel, EmailStr

# Environment & Security Settings
APP_ENV = os.getenv("ENV", "development").strip().lower()
IS_PRODUCTION = APP_ENV == "production"
DEMO_MODE = os.getenv("DEMO_MODE", "false").strip().lower() == "true" and not IS_PRODUCTION
ENABLE_DOCS = os.getenv("ENABLE_DOCS", "false" if IS_PRODUCTION else "true").strip().lower() == "true"

app = FastAPI(
    title="GenBank OTP Microservice",
    docs_url="/docs" if ENABLE_DOCS else None,
    redoc_url="/redoc" if ENABLE_DOCS else None,
    openapi_url="/openapi.json" if ENABLE_DOCS else None,
)

OTP_TTL_SECONDS = 300
MAX_ATTEMPTS = 3
RATE_LIMIT_SECONDS = 600
MAX_GENERATE_REQUESTS = 3
MAX_IP_REQUESTS = 15
MAX_STORE_SIZE = 10_000


def _load_env_file() -> None:
    """Loads local .env file automatically if present (development convenience)."""
    candidates = [
        os.path.join(os.path.dirname(__file__), "..", ".env"),
        os.path.join(os.path.dirname(__file__), ".env"),
        ".env",
    ]
    for path in candidates:
        if os.path.isfile(path):
            with open(path, "r", encoding="utf-8") as f:
                for line in f:
                    line = line.strip()
                    if line and not line.startswith("#") and "=" in line:
                        k, v = line.split("=", 1)
                        k = k.strip()
                        v = v.strip().strip('"').strip("'")
                        if k and not os.getenv(k):
                            os.environ[k] = v
            break


_load_env_file()

# Shared secret for internal service-to-service authentication
OTP_SERVICE_API_KEY = os.getenv("OTP_SERVICE_API_KEY", "").strip()

# Email Delivery Configuration
BREVO_API_KEY = os.getenv("BREVO_API_KEY", "").strip()
SMTP_HOST = os.getenv("SMTP_HOST", "smtp.gmail.com")
SMTP_PORT = int(os.getenv("SMTP_PORT", "587"))
SMTP_USER = os.getenv("SMTP_USER", "")
SMTP_PASSWORD = os.getenv("SMTP_PASSWORD", "").replace(" ", "")
SMTP_FROM_NAME = os.getenv("SMTP_FROM_NAME", "GenBank Security")
SMTP_FROM_EMAIL = os.getenv("SMTP_FROM_EMAIL", SMTP_USER or "security@genbank.com")

# Thread-safe in-memory stores protected by _store_lock
_store_lock = threading.Lock()
otp_store: Dict[str, Dict[str, Any]] = {}
rate_limit_store: Dict[str, List[float]] = {}
ip_rate_limit_store: Dict[str, List[float]] = {}

# Bounded executor for asynchronous email dispatch (prevents thread exhaustion DoS)
_email_executor = ThreadPoolExecutor(max_workers=4)

_smtp_conn = None
_smtp_lock = threading.Lock()


def _normalize_email(email: str) -> str:
    return email.strip().lower()


def _prune_stores(current_time: float) -> None:
    """Removes expired OTPs and stale rate-limit windows to bound memory usage."""
    expired_otps = [
        k for k, v in otp_store.items()
        if current_time - v["created_at"] > OTP_TTL_SECONDS
    ]
    for k in expired_otps:
        del otp_store[k]

    for store in (rate_limit_store, ip_rate_limit_store):
        stale_keys = []
        for k, timestamps in store.items():
            fresh = [ts for ts in timestamps if current_time - ts < RATE_LIMIT_SECONDS]
            if fresh:
                store[k] = fresh
            else:
                stale_keys.append(k)
        for k in stale_keys:
            del store[k]


def verify_internal_api_key(
    x_internal_api_key: Optional[str] = Header(default=None, alias="X-Internal-API-Key"),
) -> None:
    """
    Enforces service-to-service authentication via X-Internal-API-Key header.
    Fails closed in production if OTP_SERVICE_API_KEY is not configured.
    """
    expected_key = OTP_SERVICE_API_KEY
    if not expected_key:
        if IS_PRODUCTION:
            raise HTTPException(
                status_code=503,
                detail="Service authentication is not configured.",
            )
        return
    if not x_internal_api_key or not secrets.compare_digest(x_internal_api_key, expected_key):
        raise HTTPException(status_code=401, detail="Unauthorized service request.")


class OTPRequest(BaseModel):
    """Request model for generating an OTP."""
    email: EmailStr


class OTPVerify(BaseModel):
    """Request model for verifying an OTP."""
    email: EmailStr
    otp: str


def _get_smtp_conn():
    """Maintains a persistent, pre-authenticated SMTP connection pool."""
    global _smtp_conn
    with _smtp_lock:
        if _smtp_conn is not None:
            try:
                status = _smtp_conn.noop()[0]
                if status == 250:
                    return _smtp_conn
            except Exception:
                try:
                    _smtp_conn.close()
                except Exception:
                    pass
                _smtp_conn = None

        if not (SMTP_USER and SMTP_PASSWORD):
            return None

        try:
            server = smtplib.SMTP(SMTP_HOST, SMTP_PORT, timeout=8)
            server.starttls()
            server.login(SMTP_USER, SMTP_PASSWORD)
            _smtp_conn = server
            print("[SMTP] Persistent connection pool authenticated.")
            return _smtp_conn
        except Exception as e:
            print(f"[SMTP CONNECT NOTICE] {type(e).__name__}")
            _smtp_conn = None
            return None


@app.on_event("startup")
def startup_event():
    """Pre-warms SMTP socket in the background when configured."""
    if SMTP_USER and SMTP_PASSWORD:
        _email_executor.submit(_get_smtp_conn)


@app.get("/")
@app.get("/health")
def health_check() -> Dict[str, str]:
    """Health check endpoint for container orchestrators."""
    return {"status": "ok", "service": "GenBank OTP Microservice"}


def _build_otp_html(otp: str) -> str:
    """Renders the branded GenBank OTP verification email body."""
    return f"""<!DOCTYPE html>
<html>
<head><meta charset="UTF-8"/></head>
<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #f8fafc; margin: 0; padding: 24px;">
  <div style="max-width: 520px; margin: 0 auto; background: #ffffff; border-radius: 12px; border: 1px solid #e2e8f0; overflow: hidden; box-shadow: 0 4px 6px -1px rgba(0,0,0,0.05);">
    <div style="background: linear-gradient(135deg, #1e1b4b 0%, #312e81 100%); padding: 28px; text-align: center;">
      <h1 style="color: #ffffff; margin: 0; font-size: 22px; font-weight: 800; letter-spacing: 0.5px;">GenBank (Apna Bank)</h1>
      <p style="color: #cbd5e1; margin: 6px 0 0 0; font-size: 13px;">Digital Banking Security Verification</p>
    </div>
    <div style="padding: 32px 28px;">
      <p style="color: #334155; font-size: 15px; line-height: 1.5; margin: 0 0 16px 0;">Hello,</p>
      <p style="color: #475569; font-size: 14px; line-height: 1.6; margin: 0 0 24px 0;">You have requested a secure verification code to register your GenBank retail netbanking account.</p>
      <div style="background: #f1f5f9; border: 2px dashed #cbd5e1; border-radius: 10px; padding: 20px; text-align: center; margin-bottom: 24px;">
        <span style="display: block; font-size: 12px; color: #64748b; font-weight: 600; text-transform: uppercase; letter-spacing: 1px; margin-bottom: 6px;">Your 6-Digit One-Time Password</span>
        <span style="font-family: 'Courier New', Courier, monospace; font-size: 32px; font-weight: 800; color: #4338ca; letter-spacing: 8px;">{otp}</span>
      </div>
      <p style="color: #ef4444; font-size: 13px; margin: 0 0 8px 0; font-weight: 600;">Valid for 5 minutes only.</p>
      <p style="color: #64748b; font-size: 12px; line-height: 1.5; margin: 0;">If you did not initiate this request, please disregard this email. Never disclose your banking passwords or OTP codes to anyone.</p>
    </div>
    <div style="background: #f8fafc; border-top: 1px solid #e2e8f0; padding: 16px 28px; text-align: center;">
      <p style="color: #94a3b8; font-size: 11px; margin: 0;">GenBank Core Banking Platform · RBI Uniform IFSC: GBIN0GENBNK</p>
    </div>
  </div>
</body>
</html>"""


def _send_via_brevo(email: str, html_content: str) -> bool:
    """Dispatches OTP over HTTPS (port 443) via Brevo Transactional Email API."""
    payload = json.dumps({
        "sender": {"name": SMTP_FROM_NAME, "email": SMTP_FROM_EMAIL},
        "to": [{"email": email}],
        "replyTo": {"email": "no-reply@genbank.com", "name": SMTP_FROM_NAME},
        # Do not place OTP inside Subject line (prevents lock-screen preview exposure)
        "subject": "GenBank Security Verification Code",
        "htmlContent": html_content,
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://api.brevo.com/v3/smtp/email",
        data=payload,
        headers={
            "api-key": BREVO_API_KEY,
            "Content-Type": "application/json",
            "Accept": "application/json",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        return 200 <= resp.status < 300


def send_email_otp(email: str, otp: str) -> bool:
    """
    Sends an OTP via Brevo HTTPS API or SMTP.
    Never logs plaintext OTP values unless explicit local DEMO_MODE=true is enabled.
    """
    global _smtp_conn

    if DEMO_MODE:
        print("\n" + "=" * 58)
        print(" [GENBANK DEMO OTP DISPATCH]")
        print(f" Recipient Email : {email}")
        print(f" >>> DEMO OTP    : {otp} <<<")
        print(" (Valid for 5 minutes. Never enable DEMO_MODE in production)")
        print("=" * 58 + "\n")

    html_content = _build_otp_html(otp)

    if BREVO_API_KEY:
        try:
            if _send_via_brevo(email, html_content):
                print("[BREVO HTTPS] OTP email dispatched successfully.")
                return True
        except Exception as e:
            print(f"[BREVO NOTICE] HTTPS dispatch failed ({type(e).__name__}).")

    dispatched = False

    if SMTP_USER and SMTP_PASSWORD:
        try:
            msg = EmailMessage()
            # Keep OTP out of email Subject line
            msg["Subject"] = "GenBank Security Verification Code"
            msg["From"] = f"{SMTP_FROM_NAME} <{SMTP_FROM_EMAIL}>"
            msg["Reply-To"] = "no-reply@genbank.com"
            msg["To"] = email

            msg.set_content(f"""GenBank Online Banking - Verification Code

Hello,

Your One-Time Password (OTP) for account verification is: {otp}

This code is valid for 5 minutes. Please do not share this code with anyone.

GenBank Security Operations
""")
            msg.add_alternative(html_content, subtype="html")

            conn = _get_smtp_conn()
            if conn:
                try:
                    conn.send_message(msg)
                    dispatched = True
                except Exception:
                    with _smtp_lock:
                        _smtp_conn = None
                    fresh_conn = _get_smtp_conn()
                    if fresh_conn:
                        fresh_conn.send_message(msg)
                        dispatched = True
            if dispatched:
                print("[SMTP] OTP email dispatched successfully.")
        except Exception as e:
            print(f"[SMTP NOTICE] Live email dispatch failed ({type(e).__name__}).")

    return dispatched


@app.post("/api/otp/generate", dependencies=[Depends(verify_internal_api_key)])
def generate_otp(request: OTPRequest, http_request: Request) -> Dict[str, Any]:
    """
    Generates and dispatches a CSPRNG 6-digit OTP with thread-safe rate limiting and TTL.
    Never returns the OTP value in HTTP responses unless DEMO_MODE=true in non-production.
    """
    current_time = time.time()
    normalized_email = _normalize_email(request.email)
    client_ip = (
        http_request.headers.get("X-Forwarded-For", "").split(",")[0].strip()
        or (http_request.client.host if http_request.client else "unknown")
    )

    # Generate a cryptographically secure 6-digit OTP
    otp = "".join(str(secrets.randbelow(10)) for _ in range(6))

    with _store_lock:
        if len(otp_store) > MAX_STORE_SIZE or len(rate_limit_store) > MAX_STORE_SIZE:
            _prune_stores(current_time)

        # Clean up expired entries for this email & IP
        email_hits = [
            ts for ts in rate_limit_store.get(normalized_email, [])
            if current_time - ts < RATE_LIMIT_SECONDS
        ]
        if len(email_hits) >= MAX_GENERATE_REQUESTS:
            raise HTTPException(
                status_code=429,
                detail="Too many OTP requests. Please try again later.",
            )

        ip_hits = [
            ts for ts in ip_rate_limit_store.get(client_ip, [])
            if current_time - ts < RATE_LIMIT_SECONDS
        ]
        if len(ip_hits) >= MAX_IP_REQUESTS:
            raise HTTPException(
                status_code=429,
                detail="Too many OTP requests from this network. Please try again later.",
            )

        email_hits.append(current_time)
        ip_hits.append(current_time)
        rate_limit_store[normalized_email] = email_hits
        ip_rate_limit_store[client_ip] = ip_hits

        otp_store[normalized_email] = {
            "otp": otp,
            "created_at": current_time,
            "attempts": 0,
        }

    email_configured = bool(BREVO_API_KEY or (SMTP_USER and SMTP_PASSWORD))
    if email_configured:
        _email_executor.submit(send_email_otp, normalized_email, otp)
        message = "Verification code dispatched! Please check your inbox."
    elif DEMO_MODE:
        send_email_otp(normalized_email, otp)
        message = "Verification code generated in local demo mode."
    else:
        raise HTTPException(
            status_code=503,
            detail="Email delivery is not configured on this authentication service.",
        )

    response: Dict[str, Any] = {
        "status": "success",
        "message": message,
        "email_sent": email_configured,
    }
    if DEMO_MODE and not email_configured:
        response["otp"] = otp
    return response


@app.post("/api/otp/verify", dependencies=[Depends(verify_internal_api_key)])
def verify_otp(request: OTPVerify) -> Dict[str, str]:
    """
    Verifies the provided OTP securely under a lock.
    Enforces normalization, TTL expiration, constant-time comparison, and max attempt lockout.
    """
    current_time = time.time()
    normalized_email = _normalize_email(request.email)
    candidate_otp = request.otp.strip()

    with _store_lock:
        record = otp_store.get(normalized_email)

        if not record:
            raise HTTPException(
                status_code=400,
                detail="No OTP requested for this email or OTP has already expired.",
            )

        if current_time - record["created_at"] > OTP_TTL_SECONDS:
            del otp_store[normalized_email]
            raise HTTPException(
                status_code=400,
                detail="OTP has expired. Please request a new one.",
            )

        if record["attempts"] >= MAX_ATTEMPTS:
            del otp_store[normalized_email]
            raise HTTPException(
                status_code=400,
                detail="Maximum verification attempts exceeded. Please request a new OTP.",
            )

        if not secrets.compare_digest(record["otp"], candidate_otp):
            record["attempts"] += 1
            remaining = MAX_ATTEMPTS - record["attempts"]
            if remaining <= 0:
                del otp_store[normalized_email]
            raise HTTPException(
                status_code=400,
                detail=f"Invalid OTP. {remaining} attempt(s) remaining.",
            )

        # Single-use: invalidate immediately on success
        del otp_store[normalized_email]

    return {
        "status": "success",
        "message": "OTP verified successfully.",
    }


if __name__ == "__main__":
    import uvicorn
    port = int(os.getenv("PORT", "8000"))
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="info")
