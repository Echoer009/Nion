//! HTTP 接口（协议 §3）：自身、配对、设备、登录、Team。WebSocket 在 [`crate::ws`]。

use std::sync::Arc;

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::Json;
use nion_agent_protocol::crypto::{self, Role};
use nion_agent_protocol::{
    now_ms, Claimed, Devices, Health, JoinTeam, Me, Members, NewTeam, PairClaim, PairOffer, PutMe, Redeem,
    Redeemed, ServerFrame, Team, TeamInvite, TeamRole, Teams, CLOSE_DEVICE_REMOVED, PAIR_OFFER_TTL_MS,
    TEAM_INVITE_TTL_MS,
};

use crate::auth::Auth;
use crate::db::{ClaimOutcome, JoinOutcome, Principal};
use crate::error::ApiError;
use crate::AppState;

/// 解析请求体；格式不对回 400。
fn parse<T: serde::de::DeserializeOwned>(body: &[u8]) -> Result<T, ApiError> {
    serde_json::from_slice(body).map_err(|_| ApiError::bad_request("bad_request"))
}

/// 要求调用者是手机；电脑调 user 端点回 403。
fn require_user(principal: &Principal) -> Result<(), ApiError> {
    match principal.role {
        Role::User => Ok(()),
        Role::Device => Err(ApiError::forbidden("forbidden")),
    }
}

/// 要求调用者是电脑；手机调 device 端点回 403。
fn require_device(principal: &Principal) -> Result<(), ApiError> {
    match principal.role {
        Role::Device => Ok(()),
        Role::User => Err(ApiError::forbidden("forbidden")),
    }
}

/// Team 端点共用的前置检查：没配 nion-auth 公钥回 404，未登录回 401；返回账号 id。
fn require_login(state: &AppState, principal: &Principal) -> Result<String, ApiError> {
    if state.config.auth_pubkey.is_none() {
        return Err(ApiError::not_found("login_disabled"));
    }
    principal.account_id.clone().ok_or_else(|| ApiError::unauthorized("login_required"))
}

/// principal 转成 `Me`，带上已登录账号。
fn me_of(state: &AppState, principal: &Principal) -> Result<Me, ApiError> {
    let account = match &principal.account_id {
        Some(id) => state.db.account_by_id(id).map_err(ApiError::db)?,
        None => None,
    };
    Ok(Me { id: principal.id.clone(), role: principal.role, box_pub: principal.box_pub.clone(), account })
}

/// 给某 user 推一条设备上下线（presence 只发给 user）。
fn presence(state: &AppState, user_id: &str, device: &str, online: bool) {
    state.hub.push(user_id, ServerFrame::Presence { device: device.to_string(), online, at: now_ms() });
}

/// `GET /v2/health`：探活；`login` 表示是否配置了 nion-auth 公钥。
pub async fn health(State(state): State<Arc<AppState>>) -> Json<Health> {
    Json(Health {
        ok: true,
        version: env!("CARGO_PKG_VERSION").to_string(),
        login: state.config.auth_pubkey.is_some(),
    })
}

/// `PUT /v2/me`：登记 box 公钥（幂等，每次启动都可以重放）。背书不对回 400。
pub async fn put_me(auth: Auth) -> Result<Json<Me>, ApiError> {
    let body: PutMe = parse(&auth.body)?;
    if !crypto::verify_box_sig(&auth.principal.sign_pub, &body.box_pub, &body.box_sig) {
        return Err(ApiError::bad_request("bad_box_sig"));
    }
    let state = &auth.state;
    state.db.set_box(&auth.principal.id, &body.box_pub, &body.box_sig).map_err(ApiError::db)?;
    let principal = state
        .db
        .principal_by_id(&auth.principal.id)
        .map_err(ApiError::db)?
        .expect("刚更新过的 principal 必然还在");
    Ok(Json(me_of(state, &principal)?))
}

/// `GET /v2/me`：自己的 id、角色、box 公钥与已登录账号。
pub async fn get_me(auth: Auth) -> Result<Json<Me>, ApiError> {
    Ok(Json(me_of(&auth.state, &auth.principal)?))
}

/// `POST /v2/pair/offer`：设备拿到 10 分钟有效的扫码凭证。还没登记 box 公钥回 409。
pub async fn pair_offer(auth: Auth) -> Result<Json<PairOffer>, ApiError> {
    require_device(&auth.principal)?;
    if auth.principal.box_pub.is_none() {
        return Err(ApiError::conflict("no_box_key"));
    }
    let now = now_ms();
    let expires_at = now + PAIR_OFFER_TTL_MS;
    let pair_id = auth.state.db.create_offer(&auth.principal.id, now, expires_at).map_err(ApiError::db)?;
    tracing::info!(device = %auth.principal.id, pair_id = %pair_id, "设备出示配对 offer");
    Ok(Json(PairOffer { pair_id, expires_at }))
}

/// `POST /v2/pair/claim`：手机用 pair_id 绑定设备；转移时踢掉旧连接。
pub async fn pair_claim(auth: Auth) -> Result<Json<Claimed>, ApiError> {
    require_user(&auth.principal)?;
    let body: PairClaim = parse(&auth.body)?;
    let state = &auth.state;
    match state.db.claim_offer(&body.pair_id, &auth.principal.id, now_ms()).map_err(ApiError::db)? {
        ClaimOutcome::Ok { device, previous_owner } => {
            if let Some(old) = &previous_owner {
                // 转移：设备换主人，旧连接按 4403 关闭（daemon 清信任后等配对）。
                tracing::info!(device = %device.id, from = %old, to = %auth.principal.id, "设备被转移");
                state.hub.close(&device.id, CLOSE_DEVICE_REMOVED);
            } else {
                tracing::info!(device = %device.id, to = %auth.principal.id, "配对完成");
            }
            Ok(Json(Claimed { device: device.summary(state.hub.is_online(&device.id)) }))
        }
        ClaimOutcome::NotFound => Err(ApiError::not_found("not_found")),
        ClaimOutcome::Expired => Err(ApiError::gone("expired")),
        ClaimOutcome::Claimed => Err(ApiError::conflict("claimed")),
        ClaimOutcome::DeviceLimit => Err(ApiError::conflict("device_limit")),
    }
}

/// `GET /v2/devices`：手机看自己绑定的设备。
pub async fn devices(auth: Auth) -> Result<Json<Devices>, ApiError> {
    require_user(&auth.principal)?;
    let state = &auth.state;
    let devices = state.db.devices_of(&auth.principal.id).map_err(ApiError::db)?;
    Ok(Json(Devices {
        devices: devices.iter().map(|p| p.summary(state.hub.is_online(&p.id))).collect(),
    }))
}

/// `DELETE /v2/devices/{id}`：手机解除绑定，设备的在线连接以 4403 关闭。
pub async fn device_delete(Path(id): Path<String>, auth: Auth) -> Result<StatusCode, ApiError> {
    require_user(&auth.principal)?;
    let state = &auth.state;
    if !state.db.unbind_owned(&id, &auth.principal.id).map_err(ApiError::db)? {
        return Err(ApiError::not_found("not_found"));
    }
    state.hub.close(&id, CLOSE_DEVICE_REMOVED);
    presence(state, &auth.principal.id, &id, false);
    tracing::info!(device = %id, user = %auth.principal.id, "设备已解绑");
    Ok(StatusCode::NO_CONTENT)
}

/// `DELETE /v2/me/owner`：设备自己解绑（`nion-daemon unpair`）。
pub async fn device_unpair(auth: Auth) -> Result<StatusCode, ApiError> {
    require_device(&auth.principal)?;
    let state = &auth.state;
    let previous = state.db.unbind(&auth.principal.id).map_err(ApiError::db)?;
    if let Some(old) = previous {
        presence(state, &old, &auth.principal.id, false);
    }
    state.hub.close(&auth.principal.id, CLOSE_DEVICE_REMOVED);
    tracing::info!(device = %auth.principal.id, "设备主动解绑");
    Ok(StatusCode::NO_CONTENT)
}

/// `POST /v2/login/redeem`：兑换 nion-auth 断言，把 principal 挂到 `(provider, subject)` 账号上。
pub async fn redeem(auth: Auth) -> Result<Json<Redeemed>, ApiError> {
    require_user(&auth.principal)?;
    let state = &auth.state;
    let Some(issuer) = &state.config.auth_pubkey else {
        return Err(ApiError::not_found("login_disabled"));
    };
    let body: Redeem = parse(&auth.body)?;
    let payload = match crypto::verify_assertion(issuer, &body.assertion, now_ms()) {
        Ok(payload) => payload,
        Err(crypto::AssertionError::Bad) => return Err(ApiError::bad_request("bad_assertion")),
        Err(crypto::AssertionError::Expired) => return Err(ApiError::unauthorized("assertion_expired")),
    };
    if payload.principal != auth.principal.id {
        return Err(ApiError::forbidden("principal_mismatch"));
    }
    if !state.db.record_jti(&payload.jti, payload.exp).map_err(ApiError::db)? {
        return Err(ApiError::conflict("assertion_used"));
    }
    let account = state
        .db
        .upsert_account(&payload.provider, &payload.subject, &payload.display, now_ms())
        .map_err(ApiError::db)?;
    state.db.link_account(&auth.principal.id, Some(&account.id)).map_err(ApiError::db)?;
    tracing::info!(you = %auth.principal.id, account = %account.id, "登录成功");
    Ok(Json(Redeemed { account }))
}

/// `POST /v2/logout`：principal 与账号脱钩（Team 立即不可见）。
pub async fn logout(auth: Auth) -> Result<StatusCode, ApiError> {
    require_user(&auth.principal)?;
    auth.state.db.link_account(&auth.principal.id, None).map_err(ApiError::db)?;
    Ok(StatusCode::NO_CONTENT)
}

/// `GET /v2/teams`：调用者账号所在的 Team。
pub async fn teams(auth: Auth) -> Result<Json<Teams>, ApiError> {
    let account = require_login(&auth.state, &auth.principal)?;
    let teams = auth.state.db.teams_of(&account).map_err(ApiError::db)?;
    Ok(Json(Teams { teams }))
}

/// `POST /v2/teams`：建 Team，调用者为 owner。
pub async fn team_create(auth: Auth) -> Result<Json<Team>, ApiError> {
    let account = require_login(&auth.state, &auth.principal)?;
    let body: NewTeam = parse(&auth.body)?;
    let team = auth.state.db.create_team(&body.name, &account, now_ms()).map_err(ApiError::db)?;
    tracing::info!(team = %team.id, account = %account, "Team 已创建");
    Ok(Json(team))
}

/// 取调用者在 Team 里的角色：Team 不存在或不是成员都回 404。
fn team_role(auth: &Auth, team_id: &str, account: &str) -> Result<TeamRole, ApiError> {
    auth.state
        .db
        .member_role(team_id, account)
        .map_err(ApiError::db)?
        .ok_or_else(|| ApiError::not_found("not_found"))
}

/// 要求调用者是 Team 的 owner；非成员回 404，成员但不是 owner 回 403。
fn require_team_owner(auth: &Auth, team_id: &str, account: &str) -> Result<(), ApiError> {
    match team_role(auth, team_id, account)? {
        TeamRole::Owner => Ok(()),
        TeamRole::Member => Err(ApiError::forbidden("forbidden")),
    }
}

/// `DELETE /v2/teams/{id}`：仅 owner；非成员回 404，成员但非 owner 回 403。
pub async fn team_delete(Path(id): Path<String>, auth: Auth) -> Result<StatusCode, ApiError> {
    let account = require_login(&auth.state, &auth.principal)?;
    require_team_owner(&auth, &id, &account)?;
    auth.state.db.delete_team(&id).map_err(ApiError::db)?;
    tracing::info!(team = %id, account = %account, "Team 已删除");
    Ok(StatusCode::NO_CONTENT)
}

/// `POST /v2/teams/{id}/invites`：owner 生成 7 天内可多次使用的邀请链接。
pub async fn team_invite(Path(id): Path<String>, auth: Auth) -> Result<Json<TeamInvite>, ApiError> {
    let account = require_login(&auth.state, &auth.principal)?;
    require_team_owner(&auth, &id, &account)?;
    let now = now_ms();
    let expires_at = now + TEAM_INVITE_TTL_MS;
    let token = auth.state.db.create_invite(&id, now, expires_at).map_err(ApiError::db)?;
    let url = format!("{}{}", auth.state.config.invite_base, token);
    Ok(Json(TeamInvite { token, url, expires_at }))
}

/// `POST /v2/teams/join`：用邀请 token 加入，角色为 member。
pub async fn team_join(auth: Auth) -> Result<Json<Team>, ApiError> {
    let account = require_login(&auth.state, &auth.principal)?;
    let body: JoinTeam = parse(&auth.body)?;
    match auth.state.db.join_team(&body.token, &account, now_ms()).map_err(ApiError::db)? {
        JoinOutcome::Ok(team) => {
            tracing::info!(team = %team.id, account = %account, "加入 Team");
            Ok(Json(team))
        }
        JoinOutcome::NotFound => Err(ApiError::not_found("not_found")),
        JoinOutcome::Expired => Err(ApiError::gone("expired")),
        JoinOutcome::AlreadyMember => Err(ApiError::conflict("already_member")),
    }
}

/// `GET /v2/teams/{id}/members`：成员都能看。
pub async fn team_members(Path(id): Path<String>, auth: Auth) -> Result<Json<Members>, ApiError> {
    let account = require_login(&auth.state, &auth.principal)?;
    team_role(&auth, &id, &account)?;
    let members = auth.state.db.members_of(&id).map_err(ApiError::db)?;
    Ok(Json(Members { members }))
}

/// `DELETE /v2/teams/{id}/members/{account_id}`：owner 删别人、成员删自己；owner 删自己回 409。
pub async fn team_remove_member(
    Path((id, account_id)): Path<(String, String)>,
    auth: Auth,
) -> Result<StatusCode, ApiError> {
    let account = require_login(&auth.state, &auth.principal)?;
    match team_role(&auth, &id, &account)? {
        TeamRole::Owner => {
            if account_id == account {
                return Err(ApiError::conflict("owner_cannot_leave"));
            }
            if !auth.state.db.remove_member(&id, &account_id).map_err(ApiError::db)? {
                return Err(ApiError::not_found("not_found"));
            }
        }
        TeamRole::Member => {
            if account_id != account {
                return Err(ApiError::forbidden("forbidden"));
            }
            auth.state.db.remove_member(&id, &account_id).map_err(ApiError::db)?;
        }
    }
    Ok(StatusCode::NO_CONTENT)
}
