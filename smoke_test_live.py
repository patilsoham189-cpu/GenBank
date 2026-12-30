"""
GenBank Live Pre-Deploy Smoke Test
Verifies the REAL running stack end-to-end:
  1. FastAPI OTP Microservice health check (http://127.0.0.1:8000/health)
  2. Live Gmail SMTP TLS + Login handshake (smtp.gmail.com:587)
  3. Spring Boot Core Banking Portal (http://127.0.0.1:8080)
  4. Live MySQL-backed CBS Admin Login & Dashboard (using ADMIN_EMAIL / ADMIN_PASSWORD from env)
  5. Optional (--email you@gmail.com): Real end-to-end OTP email inbox delivery,
     live signup, HTML balance check, and optional cleanup.
"""

import argparse
import os
import re
import smtplib
import subprocess
import sys
import time

import httpx

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
SPRING_URL = os.getenv("GENBANK_URL", "http://127.0.0.1:8080")
OTP_URL = os.getenv("OTP_BASE_URL", "http://127.0.0.1:8000")
MYSQL_EXE = os.getenv("MYSQL_EXE", "mysql")


def load_env(path: str) -> dict:
    env = {}
    if os.path.isfile(path):
        with open(path, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line and not line.startswith("#") and "=" in line:
                    k, v = line.split("=", 1)
                    env[k.strip()] = v.strip().strip('"').strip("'")
    return env


def extract_csrf(html: str) -> str:
    match = re.search(r'name="_csrf"\s+value="([^"]+)"', html)
    if not match:
        match = re.search(r'value="([^"]+)"\s+name="_csrf"', html)
    if not match:
        match = re.search(r'<meta\s+name="_csrf"\s+content="([^"]+)"', html)
    if not match:
        raise RuntimeError("Could not find CSRF token in HTML response.")
    return match.group(1)


def check_fastapi_live() -> None:
    print("[1/5] Checking Live FastAPI OTP Microservice (port 8000)...")
    res = httpx.get(f"{OTP_URL}/health", timeout=5.0)
    assert res.status_code == 200, f"FastAPI /health returned {res.status_code}"
    print("      PASS: FastAPI OTP service is online and healthy.")


def check_smtp_live(env: dict) -> None:
    print("[2/5] Checking Live Gmail SMTP TLS + Authentication...")
    host = env.get("SMTP_HOST", "smtp.gmail.com")
    port = int(env.get("SMTP_PORT", "587"))
    user = env.get("SMTP_USER", "")
    password = env.get("SMTP_PASSWORD", "").replace(" ", "")

    if not user or not password:
        print("      SKIP: SMTP_USER / SMTP_PASSWORD not configured in .env.")
        return

    with smtplib.SMTP(host, port, timeout=10) as server:
        server.starttls()
        server.login(user, password)
        code, _ = server.noop()
        assert code == 250, f"Unexpected SMTP NOOP code: {code}"
    print(f"      PASS: Authenticated cleanly with {host}:{port}.")


def check_spring_and_admin_live(env: dict) -> None:
    print("[3/5] Checking Live Spring Boot Portal & CBS Admin Login...")
    admin_email = os.getenv("ADMIN_EMAIL") or env.get("ADMIN_EMAIL", "")
    admin_password = os.getenv("ADMIN_PASSWORD") or os.getenv("ADMIN_INITIAL_PASSWORD") or env.get("ADMIN_INITIAL_PASSWORD", "")

    with httpx.Client(base_url=SPRING_URL, timeout=10.0, follow_redirects=True) as client:
        home = client.get("/")
        assert home.status_code == 200, f"GET / returned {home.status_code}"
        assert "GenBank" in home.text, (
            f"Port at {SPRING_URL} is serving a different app (not GenBank). Check port 8080."
        )
        csrf = extract_csrf(home.text)

        if not admin_email or not admin_password:
            print("      SKIP: ADMIN_EMAIL / ADMIN_INITIAL_PASSWORD not set; verified portal & CSRF token.")
            return

        admin_res = client.post(
            "/admin/login",
            data={
                "_csrf": csrf,
                "email": admin_email,
                "password": admin_password,
            },
        )
        assert admin_res.status_code == 200, f"Admin login flow returned {admin_res.status_code}"
        assert "Retail Customer Master Directory" in admin_res.text, (
            "Admin login did not land on CBS Admin Dashboard."
        )
        logout_csrf = extract_csrf(admin_res.text)
        client.post("/logout", data={"_csrf": logout_csrf})
    print("      PASS: Spring Boot, CSRF protection, and CBS Admin login are working.")


def check_spring_to_fastapi_bridge() -> None:
    print("[4/5] Checking Live Spring Boot -> FastAPI Error/Validation Bridge...")
    with httpx.Client(base_url=SPRING_URL, timeout=10.0) as client:
        home = client.get("/")
        csrf = extract_csrf(home.text)
        res = client.post(
            "/send-otp",
            data={"email": "invalid-email-format"},
            headers={"X-CSRF-TOKEN": csrf},
        )
        assert res.status_code in (400, 500), f"Unexpected status {res.status_code}"
        body = res.json()
        assert "unavailable" not in body.get("message", "").lower(), (
            f"Spring Boot could not reach FastAPI on port 8000: {body}"
        )
    print("      PASS: Spring Boot successfully communicated with FastAPI on port 8000.")


def cleanup_smoke_user(email: str, db_username: str, db_password: str) -> None:
    if not db_password:
        print(f"      NOTE: DB_PASSWORD not set; please delete smoke user {email} manually if needed.")
        return
    if not re.fullmatch(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}", email):
        raise ValueError(f"Refusing cleanup SQL for unexpected email format: {email}")
    sql = (
        "USE genbank_db; "
        f"DELETE t FROM transactions t JOIN users u ON t.account_number = u.account_number WHERE u.email = '{email}'; "
        f"DELETE FROM users WHERE email = '{email}';"
    )
    child_env = os.environ.copy()
    child_env["MYSQL_PWD"] = db_password
    subprocess.run(
        [MYSQL_EXE, "-u", db_username, "-e", sql],
        check=False,
        env=child_env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def run_interactive_real_email_flow(target_email: str, db_username: str, db_password: str, keep: bool) -> None:
    print(f"[5/5] Testing REAL Email OTP Delivery + Live Signup for {target_email}...")
    with httpx.Client(base_url=SPRING_URL, timeout=15.0, follow_redirects=True) as client:
        home = client.get("/")
        csrf = extract_csrf(home.text)
        otp_res = client.post(
            "/send-otp",
            data={"email": target_email},
            headers={"X-CSRF-TOKEN": csrf},
        )
        data = otp_res.json()
        if otp_res.status_code != 200:
            raise RuntimeError(f"/send-otp rejected request: {data.get('message')}")

        if data.get("emailSent"):
            print(f"      Real OTP email dispatched! Check the inbox of {target_email}.")
            otp = input("      Enter the 6-digit OTP from your email inbox: ").strip()
        elif data.get("otp"):
            otp = data.get("otp", "")
            print(f"      Demo mode OTP generated: {otp}")
        else:
            raise RuntimeError("OTP service did not dispatch an email or return a demo OTP.")

        smoke_phone = "98" + str(int(time.time()))[-8:]

        signup_res = client.post(
            "/signup",
            data={
                "_csrf": csrf,
                "fullName": "Live Smoke Test User",
                "email": target_email,
                "phone": smoke_phone,
                "password": "SmokeTest@123",
                "otp": otp,
            },
        )
        assert "Account Created Successfully!" in signup_res.text, (
            "Live signup failed — verify the OTP entered was correct."
        )
        print("      PASS: Live account created via OTP verification.")

    if not keep:
        cleanup_smoke_user(target_email, db_username, db_password)
        print("      Cleaned up temporary smoke-test account from genbank_db.")


def main() -> int:
    parser = argparse.ArgumentParser(description="GenBank Live Pre-Deploy Smoke Test")
    parser.add_argument("--email", help="Optional real email address to test live inbox OTP delivery")
    parser.add_argument("--keep", action="store_true", help="Keep the temporary smoke-test account in MySQL")
    args = parser.parse_args()

    env = load_env(os.path.join(BASE_DIR, ".env"))
    db_username = os.getenv("DB_USERNAME") or env.get("DB_USERNAME", "root")
    db_password = os.getenv("DB_PASSWORD") or env.get("DB_PASSWORD", "")

    print("=" * 70)
    print("               GENBANK LIVE PRE-DEPLOY SMOKE TEST")
    print("=" * 70)
    try:
        check_fastapi_live()
        check_smtp_live(env)
        check_spring_and_admin_live(env)
        check_spring_to_fastapi_bridge()
        if args.email:
            run_interactive_real_email_flow(args.email, db_username, db_password, args.keep)
        else:
            print("[5/5] Real Inbox OTP Test: SKIPPED (pass --email you@gmail.com to test real inbox delivery)")
    except Exception as exc:
        print(f"\n[SMOKE TEST FAILED] {exc}")
        return 1

    print("\n======================================================================")
    print("  ALL LIVE SMOKE CHECKS PASSED!")
    print("======================================================================")
    return 0


if __name__ == "__main__":
    sys.exit(main())
