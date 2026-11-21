"""nion-auth 行为测试（不访问外网：Discord、Resend、Navidrome 全部替换掉）。

运行：cd agent/auth && uv run --with fastapi --with httpx --with cryptography --with python-multipart --with pytest pytest -q
"""
import base64
import json
import os
import re
import sys
from pathlib import Path
from urllib.parse import parse_qs, urlparse

HERE = Path(__file__).parent
VECTORS = json.loads((HERE / "../../docs/super-agent/test-vectors.json").read_text())

os.environ["DISCORD_CLIENT_ID"] = "1400045042349113394"
os.environ["DISCORD_CLIENT_SECRET"] = "test-secret"
os.environ["PUBLIC_BASE"] = "https://example.com"
os.environ["NAVIDROME_ADMIN_USER"] = "admin"
os.environ["NAVIDROME_ADMIN_PASS"] = "pw"
os.environ["RESEND_API_KEY"] = "re_test"
os.environ["NION_AUTH_SIGNING_SEED"] = base64.urlsafe_b64encode(bytes.fromhex(VECTORS["auth_issuer_seed"])).rstrip(b"=").decode()
os.environ["NION_AUTH_DIST_DIR"] = str(HERE / "../daemon/dist")
sys.path.insert(0, str(HERE))

import pytest  # noqa: E402
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

import app as srv  # noqa: E402

PRINCIPAL = VECTORS["user_id"]


def unb64(s: str) -> bytes:
    """base64url 无填充解码。"""
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def verify(assertion: str) -> dict:
    """按协议 §10 用向量里的 nion-auth 公钥验断言，返回载荷。"""
    payload, sig = assertion.split(".")
    Ed25519PublicKey.from_public_bytes(unb64(VECTORS["auth_issuer_pub"])).verify(
        unb64(sig), b"nion-auth-assertion-v1\n" + unb64(payload)
    )
    return json.loads(unb64(payload))


def assertion_from(html: str) -> str:
    """从成功页的深链里取出断言。"""
    deep = re.search(r'href="(nion://agentauth\?[^"]+)"', html).group(1).replace("&amp;", "&")
    return parse_qs(urlparse(deep).query)["assertion"][0]


@pytest.fixture
def client(monkeypatch):
    """每个测试一份干净的内存状态，外部调用全部替换。"""
    srv._states.clear()
    srv._codes.clear()
    srv._limiter.hits.clear()
    sent = []

    async def fake_mail(email, code):
        sent.append((email, code))

    monkeypatch.setattr(srv, "send_code_mail", fake_mail)
    c = TestClient(srv.app)
    c.sent = sent
    return c


def test_assertion_matches_cross_language_vector():
    """和 Rust 侧共用的测试向量逐字节一致：relay 才能验过 nion-auth 签的断言。"""
    p = verify(VECTORS["assertion"])
    got = srv.issue_assertion(
        bytes.fromhex(VECTORS["auth_issuer_seed"]), p["provider"], p["subject"], p["display"],
        p["principal"], p["exp"] - srv.ASSERTION_TTL_MS, p["jti"],
    )
    assert got == VECTORS["assertion"]


def test_email_login_issues_assertion_for_principal(client):
    """邮箱 → 验证码 → 断言，断言绑定 principal、subject 是小写邮箱。"""
    r = client.post("/auth/email/send", data={"principal": PRINCIPAL, "email": "A@Example.com"})
    assert "输入验证码" in r.text
    email, code = client.sent[0]
    assert email == "a@example.com"
    r = client.post("/auth/email/verify", data={"principal": PRINCIPAL, "email": "a@example.com", "code": code})
    p = verify(assertion_from(r.text))
    assert (p["provider"], p["subject"], p["principal"]) == ("email", "a@example.com", PRINCIPAL)


def test_email_code_dies_after_five_wrong_attempts(client):
    """错 5 次后验证码作废，正确的码也不能再用。"""
    client.post("/auth/email/send", data={"principal": PRINCIPAL, "email": "a@example.com"})
    _, code = client.sent[0]
    wrong = "000000" if code != "000000" else "111111"
    for _ in range(srv.CODE_MAX_ATTEMPTS):
        client.post("/auth/email/verify", data={"principal": PRINCIPAL, "email": "a@example.com", "code": wrong})
    r = client.post("/auth/email/verify", data={"principal": PRINCIPAL, "email": "a@example.com", "code": code})
    assert "nion://agentauth" not in r.text


def test_email_code_is_bound_to_the_requesting_principal(client):
    """别的 principal 拿着同一个码也换不到断言。"""
    client.post("/auth/email/send", data={"principal": PRINCIPAL, "email": "a@example.com"})
    _, code = client.sent[0]
    r = client.post("/auth/email/verify", data={"principal": "u_" + "a" * 20, "email": "a@example.com", "code": code})
    assert "nion://agentauth" not in r.text


def test_email_send_is_rate_limited_per_minute(client):
    """同一邮箱一分钟内第二次发码被拒，不会真的发信。"""
    client.post("/auth/email/send", data={"principal": PRINCIPAL, "email": "a@example.com"})
    r = client.post("/auth/email/send", data={"principal": PRINCIPAL, "email": "a@example.com"})
    assert "太频繁" in r.text
    assert len(client.sent) == 1


def test_discord_agent_login_uses_generic_callback(client, monkeypatch):
    """agent 的 Discord 登录走通用回调、只要 identify，回调后签发 discord 断言。"""
    r = client.get("/auth/start", params={"purpose": "agent", "provider": "discord", "principal": PRINCIPAL}, follow_redirects=False)
    q = parse_qs(urlparse(r.headers["location"]).query)
    assert q["redirect_uri"] == ["https://example.com/auth/discord/callback"]
    assert q["scope"] == ["identify"]

    async def fake_exchange(code, redirect_uri, with_guilds):
        assert redirect_uri == "https://example.com/auth/discord/callback"
        return {"id": "42", "display": "echo", "guild_ids": set()}

    monkeypatch.setattr(srv, "discord_exchange", fake_exchange)
    r = client.get("/auth/discord/callback", params={"state": q["state"][0], "code": "c"})
    p = verify(assertion_from(r.text))
    assert (p["provider"], p["subject"], p["display"], p["principal"]) == ("discord", "42", "echo", PRINCIPAL)


def test_music_flow_keeps_old_callback_and_rejects_agent_state(client, monkeypatch):
    """音乐注册仍用 Discord 后台登记的老回调；agent 的 state 不能在老回调上兑现。"""
    r = client.get("/start", follow_redirects=False)
    q = parse_qs(urlparse(r.headers["location"]).query)
    assert q["redirect_uri"] == ["https://example.com/music/reg/callback"]
    assert q["scope"] == ["identify guilds"]

    agent = client.get("/auth/start", params={"purpose": "agent", "provider": "discord", "principal": PRINCIPAL}, follow_redirects=False)
    agent_state = parse_qs(urlparse(agent.headers["location"]).query)["state"][0]
    assert client.get("/callback", params={"state": agent_state, "code": "c"}).status_code == 400

    async def fake_exchange(code, redirect_uri, with_guilds):
        return {"id": "7", "display": "m", "guild_ids": {"1387061468561674430"}}

    async def fake_upsert(username, display):
        return "pw123"

    monkeypatch.setattr(srv, "discord_exchange", fake_exchange)
    monkeypatch.setattr(srv, "navidrome_upsert", fake_upsert)
    r = client.get("/callback", params={"state": q["state"][0], "code": "c"})
    assert "nion://musicauth?u=nion_7&amp;p=pw123" in r.text


def test_bad_principal_is_rejected(client):
    """principal 不是 u_ 加 20 位 base32 时不进入任何登录流程。"""
    r = client.get("/auth/start", params={"purpose": "agent", "provider": "email", "principal": "owner"})
    assert r.status_code == 400


def test_install_scripts_are_served_as_utf8(client):
    """安装脚本必须带 charset=utf-8：Windows PowerShell 5.1 的 irm 否则会把中文解成乱码。"""
    r = client.get("/pc/install.ps1")
    assert r.status_code == 200
    assert r.headers["content-type"] == "text/plain; charset=utf-8"
    assert "Install-Nion" in r.text
