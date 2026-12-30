import time
from unittest.mock import MagicMock

import pytest
from fastapi.testclient import TestClient

import main

TEST_API_KEY = "test-internal-api-key-123"
AUTH_HEADERS = {"X-Internal-API-Key": TEST_API_KEY}


@pytest.fixture(autouse=True)
def reset_state(monkeypatch):
    """Isolate in-memory stores and configure deterministic security defaults."""
    main.otp_store.clear()
    main.rate_limit_store.clear()
    main.ip_rate_limit_store.clear()
    monkeypatch.setattr(main, "OTP_SERVICE_API_KEY", TEST_API_KEY)
    monkeypatch.setattr(main, "IS_PRODUCTION", False)
    monkeypatch.setattr(main, "DEMO_MODE", False)
    monkeypatch.setattr(main, "BREVO_API_KEY", "")
    monkeypatch.setattr(main, "SMTP_USER", "")
    monkeypatch.setattr(main, "SMTP_PASSWORD", "")
    yield
    main.otp_store.clear()
    main.rate_limit_store.clear()
    main.ip_rate_limit_store.clear()


client = TestClient(main.app)


def test_internal_api_key_authentication_enforced(monkeypatch):
    # Missing or wrong API key rejected with 401
    res_missing = client.post("/api/otp/generate", json={"email": "user@example.com"})
    assert res_missing.status_code == 401

    res_wrong = client.post(
        "/api/otp/generate",
        json={"email": "user@example.com"},
        headers={"X-Internal-API-Key": "wrong-key"},
    )
    assert res_wrong.status_code == 401

    # Production mode fails closed (503) if OTP_SERVICE_API_KEY is unset
    monkeypatch.setattr(main, "IS_PRODUCTION", True)
    monkeypatch.setattr(main, "OTP_SERVICE_API_KEY", "")
    res_unconfigured = client.post("/api/otp/generate", json={"email": "user@example.com"})
    assert res_unconfigured.status_code == 503


def test_generate_otp_never_leaks_otp_when_live_email_enabled(monkeypatch):
    monkeypatch.setattr(main, "SMTP_USER", "genbanksecurity@gmail.com")
    monkeypatch.setattr(main, "SMTP_PASSWORD", "dummy-app-pass")
    mock_sender = MagicMock(return_value=True)
    monkeypatch.setattr(main, "send_email_otp", mock_sender)

    res = client.post("/api/otp/generate", json={"email": "LIVE@Example.com"}, headers=AUTH_HEADERS)
    assert res.status_code == 200
    data = res.json()
    assert data["email_sent"] is True
    assert "otp" not in data
    assert "check your inbox" in data["message"].lower()

    # Wait briefly for executor task invocation
    deadline = time.time() + 1.0
    while not mock_sender.called and time.time() < deadline:
        time.sleep(0.01)
    assert mock_sender.called

    # Email normalization: verify works with lowercase email
    stored_otp = main.otp_store["live@example.com"]["otp"]
    verify_res = client.post(
        "/api/otp/verify",
        json={"email": "live@example.com", "otp": stored_otp},
        headers=AUTH_HEADERS,
    )
    assert verify_res.status_code == 200

    # Single-use enforcement
    reuse_res = client.post(
        "/api/otp/verify",
        json={"email": "live@example.com", "otp": stored_otp},
        headers=AUTH_HEADERS,
    )
    assert reuse_res.status_code == 400


def test_generate_otp_fails_when_email_unconfigured_and_demo_disabled():
    res = client.post("/api/otp/generate", json={"email": "nodemo@example.com"}, headers=AUTH_HEADERS)
    assert res.status_code == 503


def test_generate_and_verify_otp_in_explicit_demo_mode(monkeypatch):
    monkeypatch.setattr(main, "DEMO_MODE", True)
    gen_res = client.post("/api/otp/generate", json={"email": "customer@example.com"}, headers=AUTH_HEADERS)
    assert gen_res.status_code == 200
    body = gen_res.json()
    assert body["email_sent"] is False
    otp = body["otp"]
    assert len(otp) == 6 and otp.isdigit()

    verify_res = client.post(
        "/api/otp/verify",
        json={"email": "CUSTOMER@example.com", "otp": otp},
        headers=AUTH_HEADERS,
    )
    assert verify_res.status_code == 200


def test_generate_otp_invalid_email_returns_422():
    res = client.post("/api/otp/generate", json={"email": "not-an-email"}, headers=AUTH_HEADERS)
    assert res.status_code == 422


def test_generate_otp_rate_limiting_normalized_and_recovers(monkeypatch):
    monkeypatch.setattr(main, "DEMO_MODE", True)
    for variant in ("RateLimit@example.com", "ratelimit@example.com", "RATELIMIT@EXAMPLE.COM"):
        res = client.post("/api/otp/generate", json={"email": variant}, headers=AUTH_HEADERS)
        assert res.status_code == 200

    blocked = client.post("/api/otp/generate", json={"email": "ratelimit@example.com"}, headers=AUTH_HEADERS)
    assert blocked.status_code == 429

    old_ts = time.time() - (main.RATE_LIMIT_SECONDS + 5)
    main.rate_limit_store["ratelimit@example.com"] = [old_ts] * main.MAX_GENERATE_REQUESTS
    recovered = client.post("/api/otp/generate", json={"email": "ratelimit@example.com"}, headers=AUTH_HEADERS)
    assert recovered.status_code == 200


def test_verify_otp_brute_force_attempt_lockout(monkeypatch):
    monkeypatch.setattr(main, "DEMO_MODE", True)
    email = "bruteforce@example.com"
    real_otp = client.post("/api/otp/generate", json={"email": email}, headers=AUTH_HEADERS).json()["otp"]
    wrong_otp = "000000" if real_otp != "000000" else "999999"

    for expected_remaining in (2, 1, 0):
        res = client.post("/api/otp/verify", json={"email": email, "otp": wrong_otp}, headers=AUTH_HEADERS)
        assert res.status_code == 400
        assert f"{expected_remaining} attempt(s) remaining" in res.json()["detail"]

    # OTP is immediately purged once attempts hit 0
    assert email not in main.otp_store
    locked = client.post("/api/otp/verify", json={"email": email, "otp": real_otp}, headers=AUTH_HEADERS)
    assert locked.status_code == 400


def test_verify_otp_expired_ttl_fails(monkeypatch):
    monkeypatch.setattr(main, "DEMO_MODE", True)
    email = "expired@example.com"
    otp = client.post("/api/otp/generate", json={"email": email}, headers=AUTH_HEADERS).json()["otp"]
    main.otp_store[email]["created_at"] = time.time() - (main.OTP_TTL_SECONDS + 10)

    res = client.post("/api/otp/verify", json={"email": email, "otp": otp}, headers=AUTH_HEADERS)
    assert res.status_code == 400
    assert "expired" in res.json()["detail"].lower()
    assert email not in main.otp_store


def test_health_check_and_brevo_https_without_otp_in_subject(monkeypatch):
    health = client.get("/health")
    assert health.status_code == 200
    assert health.json()["status"] == "ok"

    monkeypatch.setattr(main, "BREVO_API_KEY", "xkeysib-test-key")
    monkeypatch.setattr(main, "SMTP_FROM_EMAIL", "genbanksecurity@gmail.com")

    class FakeResp:
        status = 201
        def __enter__(self): return self
        def __exit__(self, *args): return False

    captured = {}
    def fake_urlopen(req, timeout=10):
        captured["url"] = req.full_url
        captured["api_key"] = req.get_header("Api-key")
        captured["body"] = req.data.decode("utf-8")
        return FakeResp()

    monkeypatch.setattr(main.urllib.request, "urlopen", fake_urlopen)
    assert main.send_email_otp("visitor@example.com", "654321") is True
    assert captured["url"] == "https://api.brevo.com/v3/smtp/email"
    assert captured["api_key"] == "xkeysib-test-key"
    assert '"subject": "GenBank Security Verification Code"' in captured["body"]
