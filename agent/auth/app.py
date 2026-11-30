"""Nion 登录服务 nion-auth（由原「音乐 Discord 门禁注册服务」扩展而来）。

两种用途，同一个进程：

- music：Discord OAuth2（identify + guilds）→ guild 白名单 → Navidrome 管理 API 创建/重置账号
  （一人一号 nion_<discord_id>）→ nion://musicauth 深链。路径保持不变：Caddy 把 /music/reg/* 剥前缀后转到
  本服务的 /start、/callback。
- agent：Super Agent 的 Team 登录。Discord OAuth2（identify）或 Resend 邮箱验证码 → 用本服务的 Ed25519
  私钥签发短期身份断言 → nion://agentauth?assertion=… 深链回 App；App 交给 relay 的 /v2/login/redeem。
  断言格式见 docs/super-agent/protocol.md §10。Caddy 把 /auth/* 原样（不剥前缀）转到本服务。

另外托管几张静态页：/pc（电脑端安装落地页）与安装脚本、/t/<token>（Team 邀请）、
/.well-known/assetlinks.json（Android App Links）。

Navidrome 兼容性依据 0.64.2 源码（model/user.go、persistence/user_repository.go、
server/nativeapi/native_api.go、server/auth.go）：
  - POST  {base}/auth/login {"username","password"} -> {"token": ...}
  - GET   {base}/api/user  -> [user]（管理员视角）
  - POST  {base}/api/user  {"userName","name","email","isAdmin","password"} -> {"id": ...}
  - PUT   {base}/api/user/{id}（整体回传 + "password" 字段即可重置密码，管理员改他人免 currentPassword）
  - GET/PUT {base}/api/user/{id}/library（管理员；新普通用户默认只拿到 default_new_users=true 的库）
"""
import base64
import hashlib
import html
import json
import logging
import os
import re
import secrets
import time
from dataclasses import dataclass, field
from pathlib import Path
from string import Template
from urllib.parse import quote, urlencode

import httpx
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from fastapi import FastAPI, Form, Request
from fastapi.responses import FileResponse, HTMLResponse, RedirectResponse, Response

log = logging.getLogger("nion-auth")
logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")

PUBLIC_BASE = os.environ.get("PUBLIC_BASE", "https://echonion.org").rstrip("/")

DISCORD_CLIENT_ID = os.environ.get("DISCORD_CLIENT_ID", "")
DISCORD_CLIENT_SECRET = os.environ.get("DISCORD_CLIENT_SECRET", "")
# 音乐注册的回调（Discord 后台早已登记，不能改）
OAUTH_REDIRECT_URI = os.environ.get("OAUTH_REDIRECT_URI", f"{PUBLIC_BASE}/music/reg/callback")
PUBLIC_START_URL = os.environ.get("PUBLIC_START_URL", f"{PUBLIC_BASE}/music/reg/start")
# 通用回调（agent 登录用，需在 Discord 后台登记）
AGENT_REDIRECT_URI = f"{PUBLIC_BASE}/auth/discord/callback"

NAVIDROME_BASE_URL = os.environ.get("NAVIDROME_BASE_URL", "http://navidrome:4533/music").rstrip("/")
NAVIDROME_ADMIN_USER = os.environ.get("NAVIDROME_ADMIN_USER", "")
NAVIDROME_ADMIN_PASS = os.environ.get("NAVIDROME_ADMIN_PASS", "")

RESEND_API_KEY = os.environ.get("RESEND_API_KEY", "")
MAIL_FROM = os.environ.get("NION_AUTH_MAIL_FROM", "Nion <noreply@send.echonion.org>")
# 断言签名私钥：32 字节种子的 base64url；对应公钥配给 relay 的 NION_RELAY_AUTH_PUBKEY
SIGNING_SEED = os.environ.get("NION_AUTH_SIGNING_SEED", "")

ALLOWED_GUILDS = {
    "1387061468561674430": "Nion",
    "1134557553011998840": "类脑 ΟΔΥΣΣΕΙΑ",
    "1380075940285124724": "类脑 ΙΛΙΑΣ",
}

DISCORD_AUTHORIZE_URL = "https://discord.com/api/oauth2/authorize"
DISCORD_TOKEN_URL = "https://discord.com/api/oauth2/token"
DISCORD_ME_URL = "https://discord.com/api/users/@me"
DISCORD_GUILDS_URL = "https://discord.com/api/users/@me/guilds"
RESEND_URL = "https://api.resend.com/emails"

STATE_TTL = 600  # 秒
ASSERTION_TTL_MS = 10 * 60 * 1000
CODE_TTL = 600  # 邮箱验证码有效期（秒）
CODE_MAX_ATTEMPTS = 5
PASSWORD_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
PASSWORD_LEN = 16
HTTP_TIMEOUT = httpx.Timeout(15.0)
PRINCIPAL_RE = re.compile(r"^u_[a-z2-7]{20}$")
EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")

STATIC_DIR = Path(__file__).parent / "static"
DIST_DIR = Path(os.environ.get("NION_AUTH_DIST_DIR", str(Path(__file__).parent / "dist")))
# 电脑端安装包目录（生产由 compose 挂载 /root/nion-auth/files）
FILES_DIR = Path(os.environ.get("NION_AUTH_FILES_DIR", str(Path(__file__).parent / "files")))

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)


def _versioned(name: str) -> str:
    """静态文件带内容哈希的地址。Cloudflare 按地址缓存 4 小时，改了内容就换地址，部署后立刻生效。"""
    digest = hashlib.sha256((STATIC_DIR / name).read_bytes()).hexdigest()[:10]
    return f"/auth/static/{name}?v={digest}"


# 页面里引用的共用脚本 / 样式：启动时算一次（静态文件只随部署变）
ASSET_URLS = {name: _versioned(name) for name in ("mascot.js", "nion.css")}


def static_page(name: str) -> HTMLResponse:
    """读 static 里的整页 HTML，把共用脚本 / 样式的地址换成带哈希的版本。"""
    text = (STATIC_DIR / name).read_text(encoding="utf-8")
    for asset, url in ASSET_URLS.items():
        text = text.replace(f'"/auth/static/{asset}"', f'"{url}"')
    return HTMLResponse(text)


class FlowError(Exception):
    """业务失败，message 面向最终用户（简体中文）。"""

    def __init__(self, message: str, status_code: int = 502):
        """记下给用户看的文案和 HTTP 状态码。"""
        super().__init__(message)
        self.message = message
        self.status_code = status_code


# ---------------------------------------------------------------- OAuth state

@dataclass
class OAuthState:
    """一次 Discord 授权的上下文：用途（music / agent）与 agent 登录要绑定的 principal。"""

    purpose: str
    principal: str
    created: float


_states: dict[str, OAuthState] = {}


def _new_state(purpose: str, principal: str = "") -> str:
    """生成一次性 state 并记下用途；顺手清掉过期的。"""
    now = time.time()
    for k in [k for k, s in _states.items() if now - s.created > STATE_TTL]:
        del _states[k]
    state = secrets.token_urlsafe(24)
    _states[state] = OAuthState(purpose, principal, now)
    return state


def _pop_state(state: str) -> OAuthState | None:
    """取出并作废 state；过期或不存在返回 None。"""
    s = _states.pop(state, None)
    if s is None or time.time() - s.created > STATE_TTL:
        return None
    return s


def gen_password() -> str:
    """生成 Navidrome 账号的随机密码。"""
    return "".join(secrets.choice(PASSWORD_ALPHABET) for _ in range(PASSWORD_LEN))


# ---------------------------------------------------------------- 邮箱验证码

@dataclass
class EmailCode:
    """一封已发出的验证码。"""

    code: str
    principal: str
    expires: float
    attempts: int = 0


@dataclass
class RateLimiter:
    """滑动窗口限流：key → 最近的发送时间戳。"""

    hits: dict[str, list[float]] = field(default_factory=dict)

    def allow(self, key: str, limit: int, window: float, now: float) -> bool:
        """窗口内次数没到上限就记一次并放行。"""
        recent = [t for t in self.hits.get(key, []) if now - t < window]
        if len(recent) >= limit:
            self.hits[key] = recent
            return False
        recent.append(now)
        self.hits[key] = recent
        return True


_codes: dict[str, EmailCode] = {}
_limiter = RateLimiter()


def email_rate_ok(email: str, ip: str, now: float) -> bool:
    """每邮箱每分钟 1 次、每小时 5 次；每 IP 每小时 20 次。"""
    return (
        _limiter.allow(f"m1:{email}", 1, 60, now)
        and _limiter.allow(f"m60:{email}", 5, 3600, now)
        and _limiter.allow(f"ip:{ip}", 20, 3600, now)
    )


def check_code(email: str, code: str, now: float) -> EmailCode | None:
    """核对验证码：对了就作废并返回记录；错了累加次数，满 5 次作废。"""
    rec = _codes.get(email)
    if rec is None or now > rec.expires:
        _codes.pop(email, None)
        return None
    if not secrets.compare_digest(rec.code, code.strip()):
        rec.attempts += 1
        if rec.attempts >= CODE_MAX_ATTEMPTS:
            del _codes[email]
        return None
    del _codes[email]
    return rec


async def send_code_mail(email: str, code: str) -> None:
    """通过 Resend 发出验证码邮件。"""
    text = f"你的 Nion 登录验证码是 {code}，10 分钟内有效。\n\n如果不是你本人操作，忽略这封邮件即可。"
    body = (
        '<div style="font-family:sans-serif;font-size:15px;line-height:1.7;color:#1c1b18">'
        "<p>你的 Nion 登录验证码是</p>"
        f'<p style="font-size:28px;font-weight:700;letter-spacing:6px;color:#e07a4f">{code}</p>'
        "<p>10 分钟内有效。如果不是你本人操作，忽略这封邮件即可。</p></div>"
    )
    async with httpx.AsyncClient(timeout=HTTP_TIMEOUT) as client:
        try:
            r = await client.post(
                RESEND_URL,
                headers={"Authorization": f"Bearer {RESEND_API_KEY}"},
                json={"from": MAIL_FROM, "to": [email], "subject": f"Nion 验证码 {code}", "text": text, "html": body},
            )
        except httpx.HTTPError as e:
            log.warning("cannot reach resend: %s", e)
            raise FlowError("邮件服务暂时连不上，请稍后重试。") from e
    if r.status_code >= 300:
        log.error("resend failed %s: %s", r.status_code, r.text[:300])
        raise FlowError("验证码邮件发送失败，请稍后重试。")


# ---------------------------------------------------------------- 身份断言

def b64url(data: bytes) -> str:
    """base64url 无填充。"""
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def issue_assertion(seed: bytes, provider: str, subject: str, display: str, principal: str, now_ms: int, jti: str) -> str:
    """签发断言：b64(payload) + "." + b64(Ed25519("nion-auth-assertion-v1\\n" || payload))。"""
    payload = json.dumps(
        {"v": 1, "jti": jti, "provider": provider, "subject": subject, "display": display,
         "principal": principal, "exp": now_ms + ASSERTION_TTL_MS},
        ensure_ascii=False, separators=(",", ":"),
    ).encode()
    sig = Ed25519PrivateKey.from_private_bytes(seed).sign(b"nion-auth-assertion-v1\n" + payload)
    return f"{b64url(payload)}.{b64url(sig)}"


def signing_seed() -> bytes:
    """读取签名私钥种子（未配置时 agent 登录不可用）。"""
    return base64.urlsafe_b64decode(SIGNING_SEED + "=" * (-len(SIGNING_SEED) % 4))


# ---------------------------------------------------------------- HTML 页面

_PAGE = Template("""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>$title</title>
<link rel="stylesheet" href="$css">
$head
</head>
<body><main class="card stack"><div class="brand"><div class="nion-mascot" data-mood="$mood"></div>Nion</div>$body</main>
<script src="$mascot"></script></body>
</html>""")


def page(title: str, body: str, status_code: int = 200, head: str = "", mood: str = "") -> HTMLResponse:
    """套上 Nion 卡片外壳输出一张页面。

    卡片左上角是小家伙（static/mascot.js）。mood 决定它的表情：
    不传时按状态码定，4xx / 5xx 是出错页（oops：歪头、眼睛往上瞟），其余平常；成功页传 happy。
    """
    if not mood and status_code >= 400:
        mood = "oops"
    return HTMLResponse(
        _PAGE.substitute(
            title=html.escape(title), body=body, head=head, mood=mood,
            css=ASSET_URLS["nion.css"], mascot=ASSET_URLS["mascot.js"],
        ), status_code=status_code
    )


def music_retry() -> str:
    """音乐注册失败页底部的「重新注册」链接。"""
    return f'<p><a href="{PUBLIC_START_URL}">重新注册</a></p>'


def agent_retry(principal: str) -> str:
    """agent 登录失败页底部的「重新登录」链接（回到选择登录方式）。"""
    return f'<p><a href="/auth/start?{urlencode({"purpose": "agent", "principal": principal})}">重新登录</a></p>'


def deep_link_page(title: str, heading: str, deep: str, extra: str = "") -> HTMLResponse:
    """成功页：0.8 秒后自动跳 App，并给一个手动按钮。"""
    body = (
        f"<h1>{heading}</h1>{extra}"
        "<p>正在回到 Nion App…</p>"
        f'<a class="btn" href="{html.escape(deep)}">回到 Nion</a>'
    )
    head = f"<script>setTimeout(function(){{location.href={json.dumps(deep)};}},800);</script>"
    return page(title, body, 200, head, mood="happy")


def music_success_page(username: str, password: str) -> HTMLResponse:
    """音乐账号创建成功页。"""
    deep = "nion://musicauth?" + urlencode({"u": username, "p": password}, quote_via=quote)
    extra = (
        "<p>你的 Nion 音乐账号已就绪：</p>"
        f'<div class="cmd"><code>用户名 {username}</code></div>'
        f'<div class="cmd"><code>密码 {password}</code></div>'
        '<p class="hint">如果没有自动跳转（例如手机上没装 App），先把账号和密码记下来，之后在 Nion 的音乐登录页填写。'
        "关掉本页后密码无法再次查看。</p>"
    )
    return deep_link_page("Nion 音乐账号", "注册成功", deep, extra)


def agent_success_page(assertion: str, display: str) -> HTMLResponse:
    """agent 登录成功页：带着断言跳回 App。"""
    deep = "nion://agentauth?" + urlencode({"assertion": assertion})
    return deep_link_page("登录成功", "登录成功", deep, f"<p>已验证：{html.escape(display)}</p>")


def email_form_page(principal: str, error: str = "") -> HTMLResponse:
    """填邮箱的页面。"""
    err = f'<p class="error">{html.escape(error)}</p>' if error else ""
    body = (
        "<h1>邮箱登录</h1><p>我们会给这个邮箱发一个 6 位验证码。</p>" + err +
        '<form method="post" action="/auth/email/send" class="stack">'
        f'<input type="hidden" name="principal" value="{html.escape(principal)}">'
        '<input class="field" type="email" name="email" placeholder="you@example.com" required autofocus>'
        '<button class="btn" type="submit">发送验证码</button></form>'
    )
    return page("邮箱登录", body)


def code_form_page(principal: str, email: str, error: str = "") -> HTMLResponse:
    """填验证码的页面。"""
    err = f'<p class="error">{html.escape(error)}</p>' if error else ""
    body = (
        f"<h1>输入验证码</h1><p>验证码已发到 {html.escape(email)}，10 分钟内有效。</p>" + err +
        '<form method="post" action="/auth/email/verify" class="stack">'
        f'<input type="hidden" name="principal" value="{html.escape(principal)}">'
        f'<input type="hidden" name="email" value="{html.escape(email)}">'
        '<input class="field" name="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" '
        'placeholder="6 位数字" required autofocus>'
        '<button class="btn" type="submit">登录</button></form>'
        f'<p class="hint"><a href="/auth/start?{urlencode({"purpose": "agent", "provider": "email", "principal": principal})}">换个邮箱</a></p>'
    )
    return page("输入验证码", body)


def choose_page(principal: str) -> HTMLResponse:
    """选择登录方式的页面。"""
    q = lambda p: urlencode({"purpose": "agent", "provider": p, "principal": principal})  # noqa: E731
    body = (
        "<h1>登录 Nion</h1><p>登录后可以建立或加入 Team。不登录也能正常使用 Agent。</p>"
        f'<a class="btn" href="/auth/start?{q("email")}">用邮箱登录</a> '
        f'<a class="btn tonal" href="/auth/start?{q("discord")}">用 Discord 登录</a>'
    )
    return page("登录 Nion", body)


# ---------------------------------------------------------------- 外部调用

async def discord_exchange(code: str, redirect_uri: str, with_guilds: bool) -> dict:
    """授权码 -> {id, display, guild_ids}。"""
    async with httpx.AsyncClient(timeout=HTTP_TIMEOUT) as client:
        try:
            token_resp = await client.post(
                DISCORD_TOKEN_URL,
                data={
                    "client_id": DISCORD_CLIENT_ID,
                    "client_secret": DISCORD_CLIENT_SECRET,
                    "grant_type": "authorization_code",
                    "code": code,
                    "redirect_uri": redirect_uri,
                },
            )
        except httpx.HTTPError as e:
            log.warning("cannot reach discord token endpoint: %s", e)
            raise FlowError("无法连接 Discord，请稍后重试。") from e
        if token_resp.status_code != 200:
            log.warning("token exchange failed %s: %s", token_resp.status_code, token_resp.text[:200])
            raise FlowError("Discord 授权码无效或已过期，请重新发起。", 400)
        headers = {"Authorization": f"Bearer {token_resp.json()['access_token']}"}
        try:
            me_resp = await client.get(DISCORD_ME_URL, headers=headers)
            guilds_resp = await client.get(DISCORD_GUILDS_URL, headers=headers) if with_guilds else None
        except httpx.HTTPError as e:
            log.warning("cannot reach discord user endpoints: %s", e)
            raise FlowError("无法连接 Discord，请稍后重试。") from e
        if me_resp.status_code != 200 or (guilds_resp is not None and guilds_resp.status_code != 200):
            log.warning("discord profile/guilds failed: %s", me_resp.status_code)
            raise FlowError("读取 Discord 用户信息失败，请重试。")
        me = me_resp.json()
    return {
        "id": str(me["id"]),
        "display": (me.get("global_name") or me.get("username") or str(me["id"]))[:255],
        "guild_ids": {str(g.get("id", "")) for g in guilds_resp.json()} if guilds_resp is not None else set(),
    }


async def _navidrome_login(client: httpx.AsyncClient) -> dict:
    """用管理员账号登录 Navidrome，返回鉴权头。"""
    try:
        r = await client.post(
            f"{NAVIDROME_BASE_URL}/auth/login",
            json={"username": NAVIDROME_ADMIN_USER, "password": NAVIDROME_ADMIN_PASS},
        )
    except httpx.HTTPError as e:
        log.warning("cannot reach navidrome: %s", e)
        raise FlowError("无法连接音乐服务器，请稍后重试。") from e
    if r.status_code == 401:
        log.error("navidrome admin credentials rejected")
        raise FlowError("服务端的管理凭据配置有误，请联系管理员。", 500)
    if r.status_code != 200:
        log.error("navidrome login failed %s: %s", r.status_code, r.text[:200])
        raise FlowError("音乐服务器登录失败，请稍后重试。")
    return {"x-nd-authorization": f"Bearer {r.json()['token']}"}


async def _ensure_library_access(client: httpx.AsyncClient, headers: dict, user_id: str) -> None:
    """新普通用户只会被分配 default_new_users=true 的音乐库；若为空则补全为所有库。"""
    try:
        cur = await client.get(f"{NAVIDROME_BASE_URL}/api/user/{user_id}/library", headers=headers)
        if cur.status_code == 200 and cur.json():
            return
        libs = await client.get(f"{NAVIDROME_BASE_URL}/api/library", headers=headers)
        if libs.status_code != 200:
            log.warning("library list failed %s for user %s", libs.status_code, user_id)
            return
        ids = [lib["id"] for lib in (libs.json() or []) if "id" in lib]
        if not ids:
            log.warning("navidrome has no libraries; user %s has no music access", user_id)
            return
        r = await client.put(
            f"{NAVIDROME_BASE_URL}/api/user/{user_id}/library",
            json={"libraryIds": ids},
            headers=headers,
        )
        if r.status_code != 200:
            log.warning("library assign failed %s for user %s", r.status_code, user_id)
    except httpx.HTTPError as e:
        log.warning("library access check failed for user %s: %s", user_id, e)


async def navidrome_upsert(username: str, display_name: str) -> str:
    """账号不存在则创建，已存在则重置密码；返回明文密码。"""
    password = gen_password()
    async with httpx.AsyncClient(timeout=HTTP_TIMEOUT) as client:
        headers = await _navidrome_login(client)

        lst = await client.get(f"{NAVIDROME_BASE_URL}/api/user", headers=headers)
        if lst.status_code != 200:
            log.error("navidrome user list failed %s: %s", lst.status_code, lst.text[:200])
            raise FlowError("音乐服务器返回错误，请稍后重试。")
        users = lst.json() or []
        existing = next(
            (u for u in users if str(u.get("userName", "")).lower() == username.lower()), None
        )

        if existing is None:
            resp = await client.post(
                f"{NAVIDROME_BASE_URL}/api/user",
                json={
                    "userName": username,
                    "name": display_name,
                    "email": "",
                    "isAdmin": False,
                    "password": password,
                },
                headers=headers,
            )
            if resp.status_code != 200:
                log.error("navidrome create user failed %s: %s", resp.status_code, resp.text[:300])
                raise FlowError("音乐服务器创建账号失败，请稍后重试。")
            user_id = resp.json().get("id")
            log.info("navidrome user created: %s (id=%s)", username, user_id)
        else:
            user_id = existing.get("id")
            payload = dict(existing)
            payload["isAdmin"] = False
            payload["password"] = password
            resp = await client.put(
                f"{NAVIDROME_BASE_URL}/api/user/{user_id}", json=payload, headers=headers
            )
            if resp.status_code != 200:
                log.error("navidrome update user failed %s: %s", resp.status_code, resp.text[:300])
                raise FlowError("音乐服务器重置密码失败，请稍后重试。")
            log.info("navidrome user password reset: %s (id=%s)", username, user_id)

        if user_id:
            await _ensure_library_access(client, headers, user_id)

    return password


# ---------------------------------------------------------------- 音乐注册（/music/reg/* 剥前缀后到这里）

@app.get("/")
async def root():
    """/music/reg/ 根路径：直接开始注册。"""
    return RedirectResponse(PUBLIC_START_URL, status_code=302)


@app.get("/healthz")
async def healthz():
    """健康检查。"""
    return {"ok": True, "agent_login": bool(SIGNING_SEED)}


@app.get("/start")
async def music_start():
    """音乐注册入口：跳 Discord 授权（identify + guilds）。"""
    if not DISCORD_CLIENT_ID or not DISCORD_CLIENT_SECRET:
        return page("服务未完成配置", "<h1>服务未完成配置</h1><p>管理员还没有配置 Discord 凭据，暂时无法注册。</p>", 503)
    params = {
        "client_id": DISCORD_CLIENT_ID,
        "redirect_uri": OAUTH_REDIRECT_URI,
        "response_type": "code",
        "scope": "identify guilds",
        "state": _new_state("music"),
    }
    return RedirectResponse(DISCORD_AUTHORIZE_URL + "?" + urlencode(params, quote_via=quote), status_code=302)


@app.get("/callback")
async def music_callback(request: Request):
    """音乐注册的 Discord 回调（Discord 后台登记的老地址）。"""
    q = request.query_params
    if q.get("error"):
        return page("注册未完成", "<h1>注册未完成</h1><p>你取消了 Discord 授权，或 Discord 返回了错误。</p>" + music_retry(), 400)
    state = _pop_state(q.get("state", ""))
    if state is None or state.purpose != "music" or not q.get("code"):
        log.info("music callback rejected: missing/expired state")
        return page("注册会话无效", "<h1>注册会话已过期或无效</h1><p>请重新发起注册。</p>" + music_retry(), 400)
    return await finish_music(q["code"], OAUTH_REDIRECT_URI)


async def finish_music(code: str, redirect_uri: str) -> HTMLResponse:
    """音乐注册后半段：核对 guild → 建/重置 Navidrome 账号 → 成功页。"""
    try:
        me = await discord_exchange(code, redirect_uri, with_guilds=True)
    except FlowError as e:
        return page("Discord 授权失败", f"<h1>Discord 授权失败</h1><p>{html.escape(e.message)}</p>" + music_retry(), e.status_code)

    if not (me["guild_ids"] & set(ALLOWED_GUILDS)):
        log.info("user %s (%s) is not in any allowed guild", me["id"], me["display"])
        names = "".join(f"<li>{name}</li>" for name in ALLOWED_GUILDS.values())
        return page(
            "验证未通过",
            "<h1>验证未通过</h1><p>你还没有加入类脑 / Nion 的任何 Discord 服务器，暂时无法注册音乐账号。</p>"
            "<p>请先加入以下任意一个服务器，然后再回来注册：</p><ul>" + names + "</ul>" + music_retry(),
            403,
        )

    if not NAVIDROME_ADMIN_USER or not NAVIDROME_ADMIN_PASS:
        log.warning("navidrome admin credentials not configured yet")
        return page("服务未完成配置", "<h1>服务未完成配置</h1><p>音乐账号服务还没配置好，请稍后再试。</p>" + music_retry(), 503)

    username = f"nion_{me['id']}"
    try:
        password = await navidrome_upsert(username, me["display"])
    except FlowError as e:
        return page("创建账号失败", f"<h1>创建账号失败</h1><p>{html.escape(e.message)}</p>" + music_retry(), e.status_code)

    log.info("registration completed for %s", username)
    return music_success_page(username, password)


# ---------------------------------------------------------------- agent 登录（/auth/* 不剥前缀）

@app.get("/auth/start")
async def auth_start(purpose: str = "agent", principal: str = "", provider: str = ""):
    """App 打开的登录入口：选择方式 → 邮箱表单或 Discord 授权。purpose=music 等同音乐注册入口。"""
    if purpose == "music":
        return await music_start()
    if not PRINCIPAL_RE.match(principal):
        return page("链接无效", "<h1>登录链接无效</h1><p>请回到 Nion App 重新点「登录」。</p>", 400)
    if not SIGNING_SEED:
        return page("暂不可用", "<h1>登录暂不可用</h1><p>服务器还没开放 Team 登录。</p>", 503)
    if provider == "email":
        return email_form_page(principal)
    if provider == "discord":
        params = {
            "client_id": DISCORD_CLIENT_ID,
            "redirect_uri": AGENT_REDIRECT_URI,
            "response_type": "code",
            "scope": "identify",
            "state": _new_state("agent", principal),
        }
        return RedirectResponse(DISCORD_AUTHORIZE_URL + "?" + urlencode(params, quote_via=quote), status_code=302)
    return choose_page(principal)


@app.get("/auth/discord/callback")
async def auth_discord_callback(request: Request):
    """通用 Discord 回调：按 state 里的用途分流（agent 签断言；music 走音乐注册）。"""
    q = request.query_params
    if q.get("error"):
        return page("登录未完成", "<h1>登录未完成</h1><p>你取消了 Discord 授权，或 Discord 返回了错误。</p>", 400)
    state = _pop_state(q.get("state", ""))
    if state is None or not q.get("code"):
        return page("会话无效", "<h1>会话已过期或无效</h1><p>请回到 Nion App 重新发起。</p>", 400)
    if state.purpose == "music":
        return await finish_music(q["code"], AGENT_REDIRECT_URI)
    try:
        me = await discord_exchange(q["code"], AGENT_REDIRECT_URI, with_guilds=False)
    except FlowError as e:
        return page("Discord 授权失败", f"<h1>Discord 授权失败</h1><p>{html.escape(e.message)}</p>" + agent_retry(state.principal), e.status_code)
    assertion = issue_assertion(signing_seed(), "discord", me["id"], me["display"], state.principal,
                                int(time.time() * 1000), "j_" + secrets.token_urlsafe(16))
    log.info("agent login via discord for %s", state.principal)
    return agent_success_page(assertion, me["display"])


@app.post("/auth/email/send")
async def auth_email_send(request: Request, principal: str = Form(), email: str = Form()):
    """发验证码：限流 → 生成 6 位数字 → Resend 发信 → 显示填码页。"""
    email = email.strip().lower()
    if not PRINCIPAL_RE.match(principal):
        return page("链接无效", "<h1>登录链接无效</h1><p>请回到 Nion App 重新点「登录」。</p>", 400)
    if not EMAIL_RE.match(email):
        return email_form_page(principal, "邮箱格式不对")
    now = time.time()
    if not email_rate_ok(email, request.client.host, now):
        return email_form_page(principal, "发送太频繁了，请稍后再试")
    code = f"{secrets.randbelow(1_000_000):06d}"
    try:
        await send_code_mail(email, code)
    except FlowError as e:
        return email_form_page(principal, e.message)
    _codes[email] = EmailCode(code, principal, now + CODE_TTL)
    return code_form_page(principal, email)


@app.post("/auth/email/verify")
async def auth_email_verify(principal: str = Form(), email: str = Form(), code: str = Form()):
    """核对验证码，对了就签发断言并跳回 App。"""
    email = email.strip().lower()
    rec = check_code(email, code, time.time())
    if rec is None or rec.principal != principal:
        return code_form_page(principal, email, "验证码不对或已过期")
    assertion = issue_assertion(signing_seed(), "email", email, email, principal,
                                int(time.time() * 1000), "j_" + secrets.token_urlsafe(16))
    log.info("agent login via email for %s", principal)
    return agent_success_page(assertion, email)


# ---------------------------------------------------------------- 静态页

@app.get("/auth/static/{name}")
async def static_file(name: str):
    """页面共用的样式等静态文件。"""
    path = STATIC_DIR / name
    if path.parent != STATIC_DIR or not path.is_file():
        return Response(status_code=404)
    return FileResponse(path)


@app.get("/pc")
async def pc_page():
    """电脑端安装落地页。"""
    return static_page("pc.html")


@app.get("/pc/download/{os_name}")
async def pc_download(os_name: str):
    """双击安装包：跳到 echonion 上放的那份（国内访问 GitHub 太慢）。"""
    asset = {"windows": "Nion-Windows.exe", "macos": "Nion-macOS.zip"}.get(os_name)
    if asset is None or not (FILES_DIR / asset).is_file():
        return page("还没有发布", "<h1>还没有发布</h1><p>电脑端还没有发布版本，请稍后再来。</p>", 404)
    return RedirectResponse(f"/pc/files/{asset}", status_code=302)


@app.get("/pc/files/{name}")
async def pc_file(name: str):
    """电脑端安装包与 SHA256SUMS（publish-daemon.sh 上传到挂载目录）。"""
    path = FILES_DIR / name
    if path.parent != FILES_DIR or not path.is_file():
        return Response(status_code=404)
    # 带文件名下载；不缓存，重新发布后立刻拿到新版
    return FileResponse(path, filename=name, headers={"Cache-Control": "no-cache"})


@app.get("/pc/{name}")
async def pc_script(name: str):
    """安装脚本；必须带 charset=utf-8，否则 Windows PowerShell 5.1 的 irm 会把中文解成乱码。"""
    if name not in ("install.sh", "install.ps1"):
        return Response(status_code=404)
    return FileResponse(DIST_DIR / name, media_type="text/plain; charset=utf-8")


@app.get("/t/{token}")
async def invite_page(token: str):
    """Team 邀请落地页（装了 App 的 Android 会被 App Links 直接拦走）。"""
    return static_page("invite.html")


@app.get("/.well-known/assetlinks.json")
async def assetlinks():
    """Android App Links 校验文件。"""
    return FileResponse(STATIC_DIR / "assetlinks.json", media_type="application/json")


@app.exception_handler(Exception)
async def unhandled_exception(request: Request, exc: Exception):
    """兜底：记日志，给用户一张中文错误页。"""
    log.exception("unhandled error: %s", exc)
    return page("服务器错误", "<h1>出错了</h1><p>服务器内部错误，请稍后重试。</p>", 500)
