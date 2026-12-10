import time
from unittest.mock import MagicMock

import pytest
from fastapi.testclient import TestClient

import main


@pytest.fixture(autouse=True)
def reset_state(monkeypatch):
    """Isolate in-memory stores and disable live SMTP sockets for deterministic offline tests."""
    main.otp_store.clear()
    main.rate_limit_store.clear()
    monkeypatch.setattr(main, "BREVO_API_KEY", "")
    monkeypatch.setattr(main, "SMTP_USER", "")
    monkeypatch.setattr(main, "SMTP_PASSWORD", "")
    yield
    main.otp_store.clear()
    main.rate_limit_store.clear()


client = TestClient(main.app)


def test_generate_and_verify_otp_success_and_single_use():
    gen_res = client.post("/api/otp/generate", json={"email": "customer@example.com"})
    assert gen_res.status_code == 200
    body = gen_res.json()
    assert body["status"] == "success"
    assert body["email_sent"] is False
    otp = body["otp"]
    assert len(otp) == 6
    assert otp.isdigit()

    verify_res = client.post("/api/otp/verify", json={"email": "customer@example.com", "otp": otp})
    assert verify_res.status_code == 200
    assert verify_res.json()["status"] == "success"

    # Reusing the same OTP must fail because it was invalidated
    reuse_res = client.post("/api/otp/verify", json={"email": "customer@example.com", "otp": otp})
    assert reuse_res.status_code == 400


def test_generate_otp_live_smtp_mode_dispatches_async(monkeypatch):
    monkeypatch.setattr(main, "SMTP_USER", "genbanksecurity@gmail.com")
    monkeypatch.setattr(main, "SMTP_PASSWORD", "dummy-app-pass")
    mock_sender = MagicMock(return_value=True)
    monkeypatch.setattr(main, "send_email_otp", mock_sender)

    res = client.post("/api/otp/generate", json={"email": "live@example.com"})
    assert res.status_code == 200
    data = res.json()
    assert data["email_sent"] is True
    assert "check your inbox" in data["message"].lower()

    # Wait briefly for background daemon thread invocation
    deadline = time.time() + 1.0
    while not mock_sender.called and time.time() < deadline:
        time.sleep(0.01)
    assert mock_sender.called


def test_generate_otp_invalid_email_returns_422():
    res = client.post("/api/otp/generate", json={"email": "not-an-email"})
    assert res.status_code == 422


def test_generate_otp_rate_limiting_enforced_and_recovers(monkeypatch):
    email = "ratelimit@example.com"
    for _ in range(main.MAX_GENERATE_REQUESTS):
        res = client.post("/api/otp/generate", json={"email": email})
        assert res.status_code == 200

    blocked = client.post("/api/otp/generate", json={"email": email})
    assert blocked.status_code == 429
    assert "too many" in blocked.json()["detail"].lower()

    # Simulate timestamps aging past RATE_LIMIT_SECONDS
    old_ts = time.time() - (main.RATE_LIMIT_SECONDS + 5)
    main.rate_limit_store[email] = [old_ts] * main.MAX_GENERATE_REQUESTS

    recovered = client.post("/api/otp/generate", json={"email": email})
    assert recovered.status_code == 200


def test_verify_otp_without_prior_request_fails():
    res = client.post("/api/otp/verify", json={"email": "unknown@example.com", "otp": "123456"})
    assert res.status_code == 400


def test_verify_otp_brute_force_attempt_lockout():
    email = "bruteforce@example.com"
    gen_res = client.post("/api/otp/generate", json={"email": email})
    real_otp = gen_res.json()["otp"]
    wrong_otp = "000000" if real_otp != "000000" else "999999"

    for expected_remaining in (2, 1, 0):
        res = client.post("/api/otp/verify", json={"email": email, "otp": wrong_otp})
        assert res.status_code == 400
        assert f"{expected_remaining} attempt(s) remaining" in res.json()["detail"]

    # 4th try after MAX_ATTEMPTS triggers lockout and purges OTP even if real OTP is supplied
    locked = client.post("/api/otp/verify", json={"email": email, "otp": real_otp})
    assert locked.status_code == 400
    assert "maximum verification attempts" in locked.json()["detail"].lower()
    assert email not in main.otp_store


def test_verify_otp_expired_ttl_fails():
    email = "expired@example.com"
    gen_res = client.post("/api/otp/generate", json={"email": email})
    otp = gen_res.json()["otp"]

    # Age OTP past OTP_TTL_SECONDS
    main.otp_store[email]["created_at"] = time.time() - (main.OTP_TTL_SECONDS + 10)

    res = client.post("/api/otp/verify", json={"email": email, "otp": otp})
    assert res.status_code == 400
    assert "expired" in res.json()["detail"].lower()
    assert email not in main.otp_store


def test_health_check_and_brevo_https_dispatch(monkeypatch):
    health = client.get("/health")
    assert health.status_code == 200
    assert health.json()["status"] == "ok"

    monkeypatch.setattr(main, "BREVO_API_KEY", "xkeysib-test-key")
    monkeypatch.setattr(main, "SMTP_FROM_EMAIL", "genbanksecurity@gmail.com")

    class FakeResp:
        status = 201
        def __enter__(self):
            return self
        def __exit__(self, *args):
            return False

    captured = {}
    def fake_urlopen(req, timeout=10):
        captured["url"] = req.full_url
        captured["api_key"] = req.get_header("Api-key")
        return FakeResp()

    monkeypatch.setattr(main.urllib.request, "urlopen", fake_urlopen)
    assert main.send_email_otp("visitor@example.com", "123456") is True
    assert captured["url"] == "https://api.brevo.com/v3/smtp/email"
    assert captured["api_key"] == "xkeysib-test-key"
