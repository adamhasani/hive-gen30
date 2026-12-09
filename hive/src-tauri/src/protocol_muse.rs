use crate::protocol_client::{
  build_protocol_http_client, fetch_media_as_data_url, DirectUploadAttachment, ProtocolOutcome,
  ProtocolReply,
};
use crate::storage::{
  DirectApprovalOption, DirectApprovalRequest, GroupMediaAttachment, QuotaDetail,
};
use base64::Engine as _;
use futures_util::{SinkExt, StreamExt};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::net::TcpStream;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};
use uuid::Uuid;

const MUSE_ORIGIN: &str = "https://muse.ai";
const DEFAULT_MUSE_NOISE_WS: &str = "wss://hatch.metaaivm.com/v1/noise";
const DEFAULT_MUSE_SUB_ACTION_ID: &str = "40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63";
const NOISE_PATTERN: &str = "Noise_XX_25519_AESGCM_SHA256";
const MAX_NOISE_CHUNK: usize = 65489;
const MUSE_FS_CHUNK_BYTES: usize = 524_288;
const CREDS_CACHE_TTL: Duration = Duration::from_secs(240);
const SERVICE_DAEMON: u64 = 0;
const SERVICE_SENTINEL: u64 = 1;

static MUSE_CREDS_CACHE: OnceLock<Mutex<HashMap<String, (MuseGatewayCreds, Instant)>>> = OnceLock::new();
static MUSE_SUB_ACTION_ID: OnceLock<Mutex<Option<String>>> = OnceLock::new();

#[derive(Debug, Clone)]
pub struct MuseAccountStatus {
  pub quota_text: Option<String>,
  pub quota_percent: Option<u8>,
  pub quota_detail: Option<QuotaDetail>,
}

#[derive(Debug, Clone)]
pub struct MuseGatewayCreds {
  pub vm_id: String,
  pub gateway_url: String,
  pub auth_token: String,
  pub notary_token: Option<String>,
}

fn muse_creds_cache_key(cookie_header: &str, proxy_url: Option<&url::Url>) -> String {
  let mut hasher = Sha256::new();
  hasher.update(cookie_header.as_bytes());
  hasher.update(b"|");
  hasher.update(proxy_url.map(|u| u.as_str()).unwrap_or("").as_bytes());
  let digest = hasher.finalize();
  digest.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn resolve_noise_ws_url(gateway_url: &str) -> url::Url {
  let trimmed = gateway_url.trim();
  if !trimmed.is_empty() {
    let normalized = if trimmed.starts_with("wss://") || trimmed.starts_with("ws://") {
      trimmed.to_string()
    } else if let Some(rest) = trimmed.strip_prefix("https://") {
      format!("wss://{rest}")
    } else if let Some(rest) = trimmed.strip_prefix("http://") {
      format!("ws://{rest}")
    } else if trimmed.contains('.') {
      format!("wss://{trimmed}")
    } else {
      String::new()
    };
    if let Ok(mut parsed) = url::Url::parse(&normalized) {
      if let Some(host) = parsed.host_str() {
        let low = host.to_ascii_lowercase();
        let is_public_gateway = low == "hatch.metaaivm.com"
          || low.ends_with(".metaaivm.com")
          || low.ends_with(".muse.ai")
          || low.ends_with(".meta.ai");
        if is_public_gateway {
          let cur_path = parsed.path().trim_end_matches('/');
          if cur_path.is_empty() || !cur_path.ends_with("/v1/noise") {
            parsed.set_path("/v1/noise");
          }
          parsed.set_query(None);
          return parsed;
        }
      }
    }
  }
  url::Url::parse(DEFAULT_MUSE_NOISE_WS).unwrap()
}

fn muse_headers(cookie_header: &str) -> reqwest::header::HeaderMap {
  let mut h = reqwest::header::HeaderMap::new();
  if let Ok(v) = reqwest::header::HeaderValue::from_str(cookie_header) {
    h.insert(reqwest::header::COOKIE, v);
  }
  h.insert(
    reqwest::header::ORIGIN,
    reqwest::header::HeaderValue::from_static(MUSE_ORIGIN),
  );
  h.insert(
    reqwest::header::REFERER,
    reqwest::header::HeaderValue::from_static("https://muse.ai/"),
  );
  h.insert(
    reqwest::header::ACCEPT,
    reqwest::header::HeaderValue::from_static("application/json"),
  );
  h.insert(
    reqwest::header::HeaderName::from_static("sec-ch-ua"),
    reqwest::header::HeaderValue::from_static("\"Chromium\";v=\"136\", \"Google Chrome\";v=\"136\", \"Not.A/Brand\";v=\"99\""),
  );
  h.insert(
    reqwest::header::HeaderName::from_static("sec-ch-ua-mobile"),
    reqwest::header::HeaderValue::from_static("?0"),
  );
  h.insert(
    reqwest::header::HeaderName::from_static("sec-ch-ua-platform"),
    reqwest::header::HeaderValue::from_static("\"macOS\""),
  );
  h.insert(
    reqwest::header::HeaderName::from_static("sec-fetch-site"),
    reqwest::header::HeaderValue::from_static("same-origin"),
  );
  h.insert(
    reqwest::header::HeaderName::from_static("sec-fetch-mode"),
    reqwest::header::HeaderValue::from_static("cors"),
  );
  h.insert(
    reqwest::header::HeaderName::from_static("sec-fetch-dest"),
    reqwest::header::HeaderValue::from_static("empty"),
  );
  h
}

pub async fn auth_check(
  proxy_url: Option<&url::Url>,
  cookie_header: &str,
) -> ProtocolOutcome<bool> {
  if cookie_header.trim().is_empty() {
    return ProtocolOutcome::NeedsAuth("Missing Muse sign-in cookie".to_string());
  }
  let Ok(client) = build_protocol_http_client(proxy_url, 15) else {
    return ProtocolOutcome::FallbackWebView("Failed to initialise the Muse protocol client".to_string());
  };
  let resp = match client
    .post(format!("{MUSE_ORIGIN}/api/auth/check"))
    .headers(muse_headers(cookie_header))
    .json(&serde_json::json!({}))
    .send()
    .await
  {
    Ok(r) => r,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Muse auth request failed: {e}")),
  };
  let status = resp.status().as_u16();
  let body_text = resp.text().await.unwrap_or_default();
  if status == 401 || status == 403 {
    return ProtocolOutcome::NeedsAuth("Muse sign-in expired".to_string());
  }
  if let Ok(v) = serde_json::from_str::<Value>(&body_text) {
    if v.get("ok").and_then(|b| b.as_bool()) == Some(true) {
      return ProtocolOutcome::Ok(true);
    }
    return ProtocolOutcome::NeedsAuth("Muse is not signed in".to_string());
  }
  ProtocolOutcome::FallbackWebView("Failed to parse the Muse auth response".to_string())
}

fn format_muse_reset_epoch(raw_ts: f64) -> Option<String> {
  if raw_ts <= 1_000_000_000.0 {
    return None;
  }
  let secs = if raw_ts > 100_000_000_000.0 {
    (raw_ts / 1000.0).round() as i64
  } else {
    raw_ts.round() as i64
  };
  let now_secs = SystemTime::now()
    .duration_since(UNIX_EPOCH)
    .map(|d| d.as_secs() as i64)
    .unwrap_or(0);
  let diff = secs - now_secs;
  if diff <= 60 {
    return Some("即将重置".to_string());
  }
  let mins = (diff + 59) / 60;
  if mins < 60 {
    return Some(format!("约 {mins} 分钟后重置"));
  }
  let hours = mins / 60;
  if hours < 24 {
    return Some(format!("约 {hours} 小时后重置"));
  }
  let days = (hours + 11) / 24;
  Some(format!("约 {days} 天后重置"))
}

fn map_muse_subscription_value(node: &Value) -> Option<(Option<String>, Option<u8>, QuotaDetail)> {
  let s = if node.get("subscription").and_then(|sub| sub.get("usage")).is_some() {
    node.get("subscription")?
  } else {
    node
  };
  let u = s.get("usage")?.as_object()?;
  let has_usage_keys = ["state", "percentUsed", "percent_used", "quotaStatus", "quota_status"]
    .iter()
    .any(|k| u.contains_key(*k));
  if !has_usage_keys {
    return None;
  }
  let sub_type = s
    .get("subscriptionType")
    .or_else(|| s.get("subscription_type"))
    .and_then(|v| v.as_str())
    .unwrap_or("");
  let tier_name = s
    .get("tier")
    .and_then(|t| t.get("name"))
    .and_then(|v| v.as_str())
    .map(str::trim)
    .filter(|t| !t.is_empty());
  let plan_label = s
    .get("usageRowLabel")
    .or_else(|| s.get("usage_row_label"))
    .and_then(|v| v.as_str())
    .map(str::trim)
    .filter(|t| !t.is_empty())
    .or(tier_name)
    .unwrap_or(match sub_type {
      "PAID" => "订阅版",
      "COMPLIMENTARY" => "赠送版",
      "FREE" => "免费版",
      _ => "基础额度",
    })
    .to_string();

  let state_str = u.get("state").and_then(|v| v.as_str()).unwrap_or("");
  let q_status = u
    .get("quotaStatus")
    .or_else(|| u.get("quota_status"))
    .and_then(|v| v.as_str())
    .unwrap_or("");
  let raw_pct = u
    .get("percentUsed")
    .or_else(|| u.get("percent_used"))
    .and_then(|v| v.as_f64());
  let plan_used_percent = if state_str != "UNLIMITED" {
    if let Some(p) = raw_pct.filter(|p| p.is_finite()) {
      Some(p.round().clamp(0.0, 100.0) as u8)
    } else if q_status == "DEPLETED" {
      Some(100)
    } else {
      None
    }
  } else {
    None
  };

  let raw_val = s
    .get("usageRowValueLabel")
    .or_else(|| s.get("usage_row_value_label"))
    .and_then(|v| v.as_str())
    .map(str::trim)
    .filter(|t| !t.is_empty())
    .map(ToString::to_string);
  let plan_value = raw_val.unwrap_or_else(|| {
    if state_str == "UNLIMITED" {
      "无限额度".to_string()
    } else if let Some(up) = plan_used_percent {
      format!("已使用 {up}%")
    } else if q_status == "DEPLETED" {
      "已用尽".to_string()
    } else if q_status == "LOW" {
      "额度偏低".to_string()
    } else {
      "额度充足".to_string()
    }
  });

  let mut plan_subtext = s
    .get("statusSubtitle")
    .or_else(|| s.get("status_subtitle"))
    .or_else(|| s.get("usageRowFooter"))
    .or_else(|| s.get("usage_row_footer"))
    .and_then(|v| v.as_str())
    .map(str::trim)
    .filter(|t| !t.is_empty())
    .map(ToString::to_string);
  if plan_subtext.is_none() {
    if let Some(ts) = u
      .get("resetsAt")
      .or_else(|| u.get("resets_at"))
      .and_then(|v| v.as_f64())
    {
      plan_subtext = format_muse_reset_epoch(ts);
    }
  }

  let topup_val = s
    .get("topupRowValueLabel")
    .or_else(|| s.get("topup_row_value_label"))
    .and_then(|v| v.as_str())
    .map(str::trim)
    .filter(|t| !t.is_empty())
    .map(ToString::to_string);
  let topup_bal = s
    .get("topupBalance")
    .or_else(|| s.get("topup_balance"))
    .and_then(|v| v.as_f64());
  let topup_tot = s
    .get("topupTotal")
    .or_else(|| s.get("topup_total"))
    .and_then(|v| v.as_f64());

  let (extra_label, extra_value, extra_subtext, extra_used_percent) =
    if topup_val.is_some() || topup_tot.is_some_and(|t| t > 0.0) {
      let label = s
        .get("topupRowLabel")
        .or_else(|| s.get("topup_row_label"))
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|t| !t.is_empty())
        .unwrap_or("额外的使用额度")
        .to_string();
      let used_pct = topup_tot
        .filter(|t| *t > 0.0)
        .zip(topup_bal)
        .map(|(t, b)| (((t - b) / t) * 100.0).round().clamp(0.0, 100.0) as u8);
      let val = topup_val.or_else(|| used_pct.map(|p| format!("已使用 {p}%")));
      (Some(label), val, Some("从不过期".to_string()), used_pct)
    } else {
      (None, None, None, None)
    };

  let rem_pct = plan_used_percent.map(|p| 100u8.saturating_sub(p));
  let detail = QuotaDetail {
    plan_label,
    plan_value: plan_value.clone(),
    plan_subtext,
    plan_used_percent,
    extra_label,
    extra_value,
    extra_subtext,
    extra_used_percent,
  };
  Some((Some(plan_value), rem_pct, detail))
}

fn find_muse_sub_in_value(val: &Value, depth: u8) -> Option<(Option<String>, Option<u8>, QuotaDetail)> {
  if depth > 4 {
    return None;
  }
  if let Some(found) = map_muse_subscription_value(val) {
    return Some(found);
  }
  match val {
    Value::Object(map) => {
      for child in map.values() {
        if let Some(found) = find_muse_sub_in_value(child, depth + 1) {
          return Some(found);
        }
      }
    }
    Value::Array(arr) => {
      for child in arr {
        if let Some(found) = find_muse_sub_in_value(child, depth + 1) {
          return Some(found);
        }
      }
    }
    _ => {}
  }
  None
}

fn parse_muse_subscription_response(body: &str) -> Option<(Option<String>, Option<u8>, QuotaDetail)> {
  for line in body.lines() {
    let trimmed = line.trim();
    let Some(start) = trimmed.find(['{', '[']) else {
      continue;
    };
    if let Ok(val) = serde_json::from_str::<Value>(&trimmed[start..]) {
      if let Some(found) = find_muse_sub_in_value(&val, 0) {
        return Some(found);
      }
    }
  }
  None
}

fn extract_muse_sub_action_id_from_script(js: &str) -> Option<String> {
  let needle = "fetchSubscriptionAction";
  let pos = js.find(needle)?;
  let window_start = pos.saturating_sub(220);
  let slice = &js[window_start..pos];
  let ref_idx = slice.rfind("createServerReference").unwrap_or(0);
  for part in slice[ref_idx..].split('"').rev() {
    if (32..=64).contains(&part.len()) && part.bytes().all(|b| b.is_ascii_hexdigit()) {
      return Some(part.to_string());
    }
  }
  None
}

async fn discover_muse_sub_action_id(
  client: &reqwest::Client,
  cookie_header: &str,
) -> Option<String> {
  let html = client
    .get(format!("{MUSE_ORIGIN}/"))
    .headers(muse_headers(cookie_header))
    .send()
    .await
    .ok()?
    .text()
    .await
    .ok()?;
  let mut script_paths = Vec::new();
  let mut rest = html.as_str();
  while let Some(idx) = rest.find("/_next/static/") {
    let sub = &rest[idx..];
    if let Some(end) = sub.find(['"', '\'']) {
      let path = &sub[..end];
      if path.ends_with(".js") && !script_paths.contains(&path.to_string()) {
        script_paths.push(path.to_string());
        if script_paths.len() >= 12 {
          break;
        }
      }
      rest = &sub[end..];
    } else {
      break;
    }
  }
  for path in script_paths {
    if let Ok(resp) = client
      .get(format!("{MUSE_ORIGIN}{path}"))
      .headers(muse_headers(cookie_header))
      .send()
      .await
    {
      if let Ok(js) = resp.text().await {
        if let Some(id) = extract_muse_sub_action_id_from_script(&js) {
          return Some(id);
        }
      }
    }
  }
  None
}

async fn post_muse_sub_action(
  client: &reqwest::Client,
  cookie_header: &str,
  action_id: &str,
) -> Option<(Option<String>, Option<u8>, QuotaDetail)> {
  let mut h = muse_headers(cookie_header);
  h.insert(
    reqwest::header::ACCEPT,
    reqwest::header::HeaderValue::from_static("text/x-component"),
  );
  h.insert(
    reqwest::header::CONTENT_TYPE,
    reqwest::header::HeaderValue::from_static("text/plain;charset=UTF-8"),
  );
  if let Ok(v) = reqwest::header::HeaderValue::from_str(action_id) {
    h.insert(reqwest::header::HeaderName::from_static("next-action"), v);
  }
  let resp = client
    .post(format!("{MUSE_ORIGIN}/"))
    .headers(h)
    .body("[{\"includeAgreement\":true}]")
    .send()
    .await
    .ok()?;
  if !resp.status().is_success() {
    return None;
  }
  let body = resp.text().await.ok()?;
  parse_muse_subscription_response(&body)
}

pub async fn fetch_account_status(
  proxy_url: Option<&url::Url>,
  cookie_header: &str,
) -> ProtocolOutcome<MuseAccountStatus> {
  match auth_check(proxy_url, cookie_header).await {
    ProtocolOutcome::NeedsAuth(msg) => return ProtocolOutcome::NeedsAuth(msg),
    ProtocolOutcome::FallbackWebView(msg) => return ProtocolOutcome::FallbackWebView(msg),
    ProtocolOutcome::Ok(_) | ProtocolOutcome::NeedsApproval { .. } => {}
  }
  let Ok(client) = build_protocol_http_client(proxy_url, 15) else {
    return ProtocolOutcome::Ok(MuseAccountStatus {
      quota_text: None,
      quota_percent: None,
      quota_detail: None,
    });
  };
  let action_id = MUSE_SUB_ACTION_ID
    .get_or_init(|| Mutex::new(None))
    .lock()
    .ok()
    .and_then(|g| g.clone())
    .unwrap_or_else(|| DEFAULT_MUSE_SUB_ACTION_ID.to_string());

  let mut parsed = post_muse_sub_action(&client, cookie_header, &action_id).await;
  if parsed.is_none() {
    if let Some(fresh_id) = discover_muse_sub_action_id(&client, cookie_header).await {
      if fresh_id != action_id {
        if let Ok(mut g) = MUSE_SUB_ACTION_ID.get_or_init(|| Mutex::new(None)).lock() {
          *g = Some(fresh_id.clone());
        }
        parsed = post_muse_sub_action(&client, cookie_header, &fresh_id).await;
      }
    }
  }

  let (quota_text, quota_percent, quota_detail) = match parsed {
    Some((qt, qp, qd)) => (qt, qp, Some(qd)),
    None => (None, None, None),
  };
  ProtocolOutcome::Ok(MuseAccountStatus {
    quota_text,
    quota_percent,
    quota_detail,
  })
}

// ---------------------------------------------------------------------------
// GEN-19: web history mirror ("Sinkron riwayat web").
//
// Adam chats with Muse on muse.ai in his laptop browser and expects those
// conversations to also exist in Hive's Direct chat. The Direct protocol
// cannot continue a web thread (proven: `send_and_stream_reply` posts
// `{items, node_id: <fresh UUID>, capabilities}` to the daemon's
// /chat/stream — there is no thread/conversation parameter anywhere in
// this file, and every ProtocolReply for Muse carries thread_url: None),
// so this module implements the read side only: fetch the account's web
// conversation list + each thread's messages over the same cookie-authenticated
// HTTPS surface the rest of this file already uses (auth_check,
// fetch_account_status), for the session manager to import as local topics.
//
// Endpoint evidence (in-repo): the injected net hook treats responses from
// `/api/chat*` and `/api/messages*` on muse.ai as the web app's own chat
// API (they mark the session authenticated and trigger the post-chat quota
// refresh — see session_manager.rs and the iOS hook), and thread pages
// live at https://muse.ai/c/<id>. The exact payload shapes are NOT
// recorded anywhere in this repo, so the fetch tries an ordered candidate
// set and the parsers are deliberately tolerant (multiple container keys,
// id/title/role/content key aliases, string-or-parts content, epoch or
// ISO-8601 timestamps). A candidate only "wins" when its payload parses
// into a recognised container; anything else falls through to the next
// candidate. Live shape verification is only possible on Adam's phone.
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MuseWebThread {
  pub id: String,
  pub title: String,
  pub updated_at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MuseWebMessage {
  /// "user" | "assistant"
  pub role: String,
  pub content: String,
  pub created_at_ms: u64,
  pub remote_id: Option<String>,
}

fn web_json_str(node: &Value, keys: &[&str]) -> Option<String> {
  for key in keys {
    if let Some(s) = node.get(*key).and_then(|v| v.as_str()) {
      let trimmed = s.trim();
      if !trimmed.is_empty() {
        return Some(trimmed.to_string());
      }
    }
  }
  None
}

/// Days-from-civil (Howard Hinnant's algorithm) for ISO-8601 parsing
/// without a date crate.
fn days_from_civil(y: i64, m: u32, d: u32) -> i64 {
  let y_adj = if m <= 2 { y - 1 } else { y };
  let era = if y_adj >= 0 { y_adj } else { y_adj - 399 } / 400;
  let yoe = y_adj - era * 400;
  let mp = ((m + 9) % 12) as i64;
  let doy = (153 * mp + 2) / 5 + d as i64 - 1;
  let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
  era * 146097 + doe - 719468
}

fn parse_iso8601_ms(raw: &str) -> Option<u64> {
  let s = raw.trim();
  // "2026-12-01T10:20:30.123Z" / "2026-12-01 10:20:30+07:00" / date only.
  let bytes = s.as_bytes();
  if bytes.len() < 10 {
    return None;
  }
  let num = |from: usize, len: usize| -> Option<i64> {
    s.get(from..from + len)?.parse::<i64>().ok()
  };
  let year = num(0, 4)?;
  if s.as_bytes().get(4) != Some(&b'-') {
    return None;
  }
  let month = num(5, 2)? as u32;
  let day = num(8, 2)? as u32;
  if !(1..=12).contains(&month) || !(1..=31).contains(&day) {
    return None;
  }
  let mut secs = days_from_civil(year, month, day) * 86_400;
  let mut frac_ms: i64 = 0;
  let rest = s.get(10..).unwrap_or("");
  if rest.len() >= 8 && (rest.starts_with('T') || rest.starts_with(' ')) {
    let t = &rest[1..];
    let hh = t.get(0..2)?.parse::<i64>().ok()?;
    let mm = t.get(3..5)?.parse::<i64>().ok()?;
    let ss = t.get(6..8)?.parse::<i64>().ok()?;
    secs += hh * 3600 + mm * 60 + ss;
    let tail = t.get(8..).unwrap_or("");
    if let Some(frac) = tail.strip_prefix('.') {
      let digits: String = frac.chars().take_while(|c| c.is_ascii_digit()).take(3).collect();
      if !digits.is_empty() {
        let mut v = digits.parse::<i64>().ok()?;
        for _ in digits.len()..3 {
          v *= 10;
        }
        frac_ms = v;
      }
    }
    // Timezone offset: find a trailing +hh:mm / -hh:mm (a bare 'Z' means 0).
    if let Some(pos) = tail.rfind(['+', '-']) {
      let off = &tail[pos..];
      if off.len() >= 5 {
        if let (Some(oh), Some(om)) = (
          off.get(1..3).and_then(|x| x.parse::<i64>().ok()),
          off.get(off.len() - 2..).and_then(|x| x.parse::<i64>().ok()),
        ) {
          let delta = oh * 3600 + om * 60;
          if off.starts_with('+') {
            secs -= delta;
          } else {
            secs += delta;
          }
        }
      }
    }
  }
  if secs < 0 {
    return None;
  }
  Some((secs * 1000 + frac_ms) as u64)
}

fn web_json_ts_ms(node: &Value, keys: &[&str]) -> u64 {
  for key in keys {
    let Some(v) = node.get(*key) else { continue };
    if let Some(f) = v.as_f64() {
      if f > 100_000_000_000.0 {
        return f as u64; // already milliseconds
      }
      if f > 1_000_000_000.0 {
        return (f * 1000.0) as u64; // seconds
      }
    }
    if let Some(s) = v.as_str() {
      let trimmed = s.trim();
      if let Ok(f) = trimmed.parse::<f64>() {
        if f > 100_000_000_000.0 {
          return f as u64;
        }
        if f > 1_000_000_000.0 {
          return (f * 1000.0) as u64;
        }
      }
      if let Some(ms) = parse_iso8601_ms(trimmed) {
        return ms;
      }
    }
  }
  0
}

/// Find the message/thread array inside a payload: the root itself, one of
/// the well-known container keys, or one level inside `data`.
fn web_find_array<'a>(root: &'a Value, keys: &[&str]) -> Option<&'a Vec<Value>> {
  if let Some(arr) = root.as_array() {
    return Some(arr);
  }
  for key in keys {
    if let Some(arr) = root.get(*key).and_then(|v| v.as_array()) {
      return Some(arr);
    }
  }
  if let Some(data) = root.get("data") {
    if let Some(arr) = data.as_array() {
      return Some(arr);
    }
    for key in keys {
      if let Some(arr) = data.get(*key).and_then(|v| v.as_array()) {
        return Some(arr);
      }
    }
  }
  None
}

const WEB_THREAD_ID_KEYS: &[&str] = &[
  "id", "chatId", "chat_id", "conversationId", "conversation_id", "threadId", "thread_id", "uuid",
  "cid",
];
const WEB_THREAD_TITLE_KEYS: &[&str] = &["title", "name", "topic", "summary", "label"];
const WEB_TS_KEYS: &[&str] = &[
  "updatedAt", "updated_at", "lastMessageAt", "last_message_at", "modifiedAt", "createdAt",
  "created_at", "timestamp", "ts", "time", "sentAt",
];

/// Parse a conversation-list payload. Returns None when the payload has no
/// recognised list container at all (caller tries the next candidate);
/// Some(vec![]) means the container was recognised and genuinely empty.
pub fn parse_muse_web_thread_list(root: &Value) -> Option<Vec<MuseWebThread>> {
  let arr = web_find_array(
    root,
    &["chats", "conversations", "threads", "items", "results", "list"],
  )?;
  let mut out = Vec::new();
  for item in arr {
    let Some(id) = web_json_str(item, WEB_THREAD_ID_KEYS) else {
      continue;
    };
    let mut title = web_json_str(item, WEB_THREAD_TITLE_KEYS).unwrap_or_default();
    if title.is_empty() {
      // Some list payloads embed a preview / the last message instead of
      // a title; use a snippet of it so the topic is recognisable.
      if let Some(preview) = web_json_str(
        item,
        &["preview", "lastMessage", "last_message", "firstMessage", "snippet"],
      ) {
        title = preview.chars().take(64).collect();
      }
    }
    out.push(MuseWebThread {
      id,
      title,
      updated_at_ms: web_json_ts_ms(item, WEB_TS_KEYS),
    });
  }
  Some(out)
}

fn web_message_text(node: &Value) -> Option<String> {
  for key in ["content", "text", "body", "message"] {
    let Some(v) = node.get(key) else { continue };
    if let Some(s) = v.as_str() {
      if !s.trim().is_empty() {
        return Some(s.to_string());
      }
      continue;
    }
    if let Some(parts) = v.as_array() {
      let mut buf = String::new();
      for part in parts {
        if let Some(s) = part.as_str() {
          buf.push_str(s);
          continue;
        }
        if let Some(s) = part
          .get("text")
          .and_then(|t| t.as_str())
          .or_else(|| part.get("content").and_then(|t| t.as_str()))
        {
          buf.push_str(s);
        }
      }
      if !buf.trim().is_empty() {
        return Some(buf);
      }
      continue;
    }
    if v.is_object() {
      if let Some(s) = v
        .get("text")
        .and_then(|t| t.as_str())
        .or_else(|| v.get("content").and_then(|t| t.as_str()))
      {
        if !s.trim().is_empty() {
          return Some(s.to_string());
        }
      }
    }
  }
  None
}

fn web_message_role(node: &Value) -> Option<&'static str> {
  for key in ["isUser", "fromMe", "mine"] {
    if node.get(key).and_then(|v| v.as_bool()) == Some(true) {
      return Some("user");
    }
  }
  let raw = web_json_str(node, &["role", "sender", "author", "from", "type"])?;
  match raw.to_ascii_lowercase().as_str() {
    "user" | "human" | "customer" | "me" => Some("user"),
    "assistant" | "ai" | "muse" | "bot" | "model" | "agent" => Some("assistant"),
    _ => None,
  }
}

/// Parse one thread's message payload. Same contract as the list parser:
/// None = unrecognised shape, Some = recognised container.
pub fn parse_muse_web_messages(root: &Value) -> Option<Vec<MuseWebMessage>> {
  let arr = web_find_array(root, &["messages", "items", "history", "results"])
    .or_else(|| {
      root
        .get("transcript")
        .and_then(|t| t.get("messages"))
        .and_then(|m| m.as_array())
    })
    .or_else(|| {
      root
        .get("chat")
        .or_else(|| root.get("conversation"))
        .and_then(|c| c.get("messages"))
        .and_then(|m| m.as_array())
    })?;
  let mut out = Vec::new();
  for item in arr {
    let Some(role) = web_message_role(item) else {
      continue; // system/tool rows are not chat turns
    };
    let Some(content) = web_message_text(item) else {
      continue;
    };
    out.push(MuseWebMessage {
      role: role.to_string(),
      content,
      created_at_ms: web_json_ts_ms(item, WEB_TS_KEYS),
      remote_id: web_json_str(item, &["id", "messageId", "message_id", "uuid"]),
    });
  }
  Some(out)
}

async fn muse_get_json(
  client: &reqwest::Client,
  cookie_header: &str,
  path: &str,
) -> Result<(u16, Option<Value>), String> {
  let resp = client
    .get(format!("{MUSE_ORIGIN}{path}"))
    .headers(muse_headers(cookie_header))
    .send()
    .await
    .map_err(|e| format!("Muse web history request failed: {e}"))?;
  let status = resp.status().as_u16();
  let text = resp.text().await.unwrap_or_default();
  let value = serde_json::from_str::<Value>(&text).ok();
  Ok((status, value))
}

const WEB_LIST_PATHS: &[&str] = &[
  "/api/chat",
  "/api/chats",
  "/api/conversations",
  "/api/chat/list",
];

fn web_message_paths(thread_id: &str) -> Vec<String> {
  let enc: String = url::form_urlencoded::byte_serialize(thread_id.as_bytes()).collect();
  vec![
    format!("/api/messages?chatId={enc}"),
    format!("/api/messages?conversationId={enc}"),
    format!("/api/messages/{enc}"),
    format!("/api/chat/{enc}"),
    format!("/api/chat/{enc}/messages"),
    format!("/api/conversations/{enc}/messages"),
  ]
}

pub const MUSE_WEB_HISTORY_MAX_THREADS: usize = 30;
pub const MUSE_WEB_HISTORY_MAX_MESSAGES: usize = 80;

/// Fetch the account's web conversation list and each thread's messages.
/// Threads come back most-recent-first; threads whose messages cannot be
/// read (or that contain no readable chat turns) are skipped, and the
/// fetch only fails outright when the list itself cannot be read or every
/// thread fails.
pub async fn fetch_web_history(
  proxy_url: Option<&url::Url>,
  cookie_header: &str,
) -> ProtocolOutcome<Vec<(MuseWebThread, Vec<MuseWebMessage>)>> {
  if cookie_header.trim().is_empty() {
    return ProtocolOutcome::NeedsAuth("Missing Muse sign-in cookie".to_string());
  }
  match auth_check(proxy_url, cookie_header).await {
    ProtocolOutcome::Ok(_) => {}
    ProtocolOutcome::NeedsAuth(m) => return ProtocolOutcome::NeedsAuth(m),
    ProtocolOutcome::FallbackWebView(m) => return ProtocolOutcome::FallbackWebView(m),
    ProtocolOutcome::NeedsApproval { .. } => {}
  }
  let Ok(client) = build_protocol_http_client(proxy_url, 30) else {
    return ProtocolOutcome::FallbackWebView(
      "Failed to initialise the Muse protocol client".to_string(),
    );
  };

  let mut threads: Option<Vec<MuseWebThread>> = None;
  for path in WEB_LIST_PATHS {
    match muse_get_json(&client, cookie_header, path).await {
      Ok((status, value)) => {
        if status == 401 || status == 403 {
          return ProtocolOutcome::NeedsAuth("Muse sign-in expired".to_string());
        }
        if (200..300).contains(&status) {
          if let Some(v) = value {
            if let Some(parsed) = parse_muse_web_thread_list(&v) {
              threads = Some(parsed);
              break;
            }
          }
        }
      }
      Err(e) => return ProtocolOutcome::FallbackWebView(e),
    }
  }
  let Some(mut threads) = threads else {
    return ProtocolOutcome::FallbackWebView(
      "Could not read the Muse web conversation list (unrecognised response shape)".to_string(),
    );
  };
  threads.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
  threads.truncate(MUSE_WEB_HISTORY_MAX_THREADS);

  let mut out = Vec::new();
  let mut failed = 0usize;
  for thread in threads {
    let mut messages: Option<Vec<MuseWebMessage>> = None;
    for path in web_message_paths(&thread.id) {
      match muse_get_json(&client, cookie_header, &path).await {
        Ok((status, value)) => {
          if status == 401 || status == 403 {
            return ProtocolOutcome::NeedsAuth("Muse sign-in expired".to_string());
          }
          if (200..300).contains(&status) {
            if let Some(v) = value {
              if let Some(parsed) = parse_muse_web_messages(&v) {
                messages = Some(parsed);
                break;
              }
            }
          }
        }
        Err(e) => return ProtocolOutcome::FallbackWebView(e),
      }
    }
    match messages {
      Some(mut msgs) if !msgs.is_empty() => {
        if msgs.len() > MUSE_WEB_HISTORY_MAX_MESSAGES {
          let excess = msgs.len() - MUSE_WEB_HISTORY_MAX_MESSAGES;
          msgs.drain(..excess);
        }
        out.push((thread, msgs));
      }
      _ => {
        failed += 1;
      }
    }
  }
  if out.is_empty() && failed > 0 {
    return ProtocolOutcome::FallbackWebView(
      "Could not read any Muse web conversation (unrecognised response shape)".to_string(),
    );
  }
  ProtocolOutcome::Ok(out)
}

pub async fn fetch_gateway_creds(
  client: &reqwest::Client,
  cookie_header: &str,
) -> ProtocolOutcome<MuseGatewayCreds> {
  let _ = client
    .post(format!("{MUSE_ORIGIN}/api/hatch/vm/wake"))
    .headers(muse_headers(cookie_header))
    .json(&serde_json::json!({ "retry_count": 0 }))
    .send()
    .await;

  let mut leased: Option<(String, String, String)> = None;
  for vm_type in ["standard", "hatch_vm"] {
    let resp = match client
      .post(format!("{MUSE_ORIGIN}/api/hatch/lease-vm"))
      .headers(muse_headers(cookie_header))
      .json(&serde_json::json!({ "vmType": vm_type }))
      .send()
      .await
    {
      Ok(r) => r,
      Err(e) => return ProtocolOutcome::FallbackWebView(format!("Muse lease-vm failed: {e}")),
    };
    if resp.status().as_u16() == 401 || resp.status().as_u16() == 403 {
      return ProtocolOutcome::NeedsAuth("Muse sign-in expired".to_string());
    }
    if !resp.status().is_success() {
      continue;
    }
    if let Ok(v) = resp.json::<Value>().await {
      let status = v.get("status").and_then(|s| s.as_str()).unwrap_or("");
      let gw = v.get("gatewayUrl").and_then(|s| s.as_str()).unwrap_or("");
      let vm_name = v.get("vmName").and_then(|s| s.as_str()).unwrap_or("");
      let vm_id = v
        .get("vmId")
        .and_then(|s| s.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or(vm_name);
      if status == "assigned" && !gw.is_empty() && !vm_id.is_empty() {
        leased = Some((
          vm_id.to_string(),
          if vm_name.is_empty() { vm_id.to_string() } else { vm_name.to_string() },
          gw.to_string(),
        ));
        break;
      }
    }
  }

  let Some((vm_id, vm_name, gateway_url)) = leased else {
    return ProtocolOutcome::FallbackWebView("Muse VM not ready; fell back to WebView".to_string());
  };

  let tok_resp = match client
    .post(format!("{MUSE_ORIGIN}/api/hatch/token"))
    .headers(muse_headers(cookie_header))
    .json(&serde_json::json!({ "vmAddress": gateway_url, "vmName": vm_name }))
    .send()
    .await
  {
    Ok(r) => r,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Failed to fetch Muse token: {e}")),
  };
  let Ok(tok_json) = tok_resp.json::<Value>().await else {
    return ProtocolOutcome::FallbackWebView("Invalid Muse token JSON".to_string());
  };
  let Some(auth_token) = tok_json.get("token").and_then(|s| s.as_str()).filter(|s| !s.is_empty()) else {
    return ProtocolOutcome::FallbackWebView("Muse gateway auth_token missing".to_string());
  };

  let mut notary_token = tok_json
    .get("notary_token")
    .and_then(|s| s.as_str())
    .map(ToString::to_string);
  if notary_token.is_none() {
    if let Ok(nr) = client
      .post(format!("{MUSE_ORIGIN}/api/hatch/noise-notary-token"))
      .headers(muse_headers(cookie_header))
      .json(&serde_json::json!({ "vmName": vm_name }))
      .send()
      .await
    {
      if let Ok(nv) = nr.json::<Value>().await {
        notary_token = nv
          .get("notaryToken")
          .or_else(|| nv.get("notary_token"))
          .and_then(|s| s.as_str())
          .map(ToString::to_string);
      }
    }
  }
  if notary_token
    .as_deref()
    .is_some_and(|t| t.starts_with("delegation."))
  {
    return ProtocolOutcome::FallbackWebView("Confidential VM (CVM) needs web attestation; fell back to WebView".to_string());
  }

  ProtocolOutcome::Ok(MuseGatewayCreds {
    vm_id,
    gateway_url,
    auth_token: auth_token.to_string(),
    notary_token,
  })
}

pub struct PbWriter(Vec<u8>);

impl PbWriter {
  pub fn new() -> Self {
    Self(Vec::new())
  }
  fn varint(&mut self, mut v: u64) {
    while v > 0x7f {
      self.0.push(((v & 0x7f) as u8) | 0x80);
      v >>= 7;
    }
    self.0.push(v as u8);
  }
  fn tag(&mut self, field: u32, wire: u32) {
    self.varint(((field << 3) | wire) as u64);
  }
  pub fn uint(mut self, field: u32, v: u64) -> Self {
    self.tag(field, 0);
    self.varint(v);
    self
  }
  pub fn bool(self, field: u32, v: bool) -> Self {
    self.uint(field, if v { 1 } else { 0 })
  }
  pub fn bytes(mut self, field: u32, v: &[u8]) -> Self {
    self.tag(field, 2);
    self.varint(v.len() as u64);
    self.0.extend_from_slice(v);
    self
  }
  pub fn string(self, field: u32, v: &str) -> Self {
    self.bytes(field, v.as_bytes())
  }
  pub fn finish(self) -> Vec<u8> {
    self.0
  }
}

pub struct PbField<'a> {
  pub field: u32,
  pub int: Option<u64>,
  pub bytes: Option<&'a [u8]>,
}

pub fn pb_decode(buf: &[u8]) -> Result<Vec<PbField<'_>>, String> {
  let mut out = Vec::new();
  let mut pos = 0usize;
  let read_varint = |p: &mut usize| -> Result<u64, String> {
    let mut res = 0u64;
    let mut shift = 0u32;
    loop {
      if *p >= buf.len() {
        return Err("pb: truncated varint".to_string());
      }
      let b = buf[*p];
      *p += 1;
      res |= ((b & 0x7f) as u64) << shift;
      if (b & 0x80) == 0 {
        return Ok(res);
      }
      shift += 7;
      if shift > 63 {
        return Err("pb: varint overflow".to_string());
      }
    }
  };
  while pos < buf.len() {
    let key = read_varint(&mut pos)? as u32;
    let field = key >> 3;
    let wire = key & 7;
    if field == 0 {
      return Err("pb: field 0".to_string());
    }
    match wire {
      0 => {
        let v = read_varint(&mut pos)?;
        out.push(PbField { field, int: Some(v), bytes: None });
      }
      2 => {
        let len = read_varint(&mut pos)? as usize;
        if pos + len > buf.len() {
          return Err("pb: truncated bytes".to_string());
        }
        out.push(PbField {
          field,
          int: None,
          bytes: Some(&buf[pos..pos + len]),
        });
        pos += len;
      }
      1 => pos = (pos + 8).min(buf.len()),
      5 => pos = (pos + 4).min(buf.len()),
      _ => return Err(format!("pb: unsupported wire {wire}")),
    }
  }
  Ok(out)
}

fn pb_get<'a>(fields: &'a [PbField<'a>], n: u32) -> Option<&'a PbField<'a>> {
  fields.iter().find(|f| f.field == n)
}

fn encrypt_noise_request(
  transport: &mut snow::StatelessTransportState,
  send_nonce: &mut u64,
  stream_id: u64,
  service: u64,
  verb: &str,
  path: &str,
  body: &[u8],
) -> Result<Vec<Vec<u8>>, String> {
  let mut app = PbWriter::new()
    .string(1, verb)
    .string(2, path)
    .bytes(
      3,
      &PbWriter::new()
        .string(1, "Accept-Encoding")
        .string(2, "identity")
        .finish(),
    );
  if verb != "GET" || !body.is_empty() {
    app = app.bytes(
      3,
      &PbWriter::new()
        .string(1, "content-type")
        .string(2, "application/json")
        .finish(),
    );
  }
  if !body.is_empty() {
    app = app.bytes(4, body);
  }
  let app_bytes = app.bool(5, true).finish();
  let service_frame = PbWriter::new().uint(1, stream_id).bytes(2, &app_bytes).finish();
  let mut sr_writer = PbWriter::new();
  if service != 0 {
    sr_writer = sr_writer.uint(1, service);
  }
  let service_req = sr_writer.bytes(2, &service_frame).finish();

  let total = ((service_req.len() + MAX_NOISE_CHUNK - 1) / MAX_NOISE_CHUNK).max(1);
  let chunk_id: u64 = rand::random();
  let mut frames = Vec::with_capacity(total);
  for i in 0..total {
    let start = i * MAX_NOISE_CHUNK;
    let end = ((i + 1) * MAX_NOISE_CHUNK).min(service_req.len());
    let plain = PbWriter::new()
      .uint(1, chunk_id)
      .uint(2, i as u64)
      .uint(3, total as u64)
      .bytes(4, &service_req[start..end])
      .finish();
    let mut out = vec![0u8; plain.len() + 16];
    let n = transport
      .write_message(*send_nonce, &plain, &mut out)
      .map_err(|e| format!("Noise frame encryption failed: {e}"))?;
    *send_nonce += 1;
    out.truncate(n);
    frames.push(out);
  }
  Ok(frames)
}

async fn get_cached_or_fetch_creds(
  client: &reqwest::Client,
  cookie_header: &str,
  proxy_url: Option<&url::Url>,
  force_refresh: bool,
) -> ProtocolOutcome<MuseGatewayCreds> {
  let key = muse_creds_cache_key(cookie_header, proxy_url);
  let cache = MUSE_CREDS_CACHE.get_or_init(|| Mutex::new(HashMap::new()));
  if force_refresh {
    if let Ok(mut guard) = cache.lock() {
      guard.remove(&key);
    }
  } else if let Ok(mut guard) = cache.lock() {
    if let Some((creds, exp)) = guard.get(&key) {
      if Instant::now() < *exp {
        return ProtocolOutcome::Ok(creds.clone());
      }
      guard.remove(&key);
    }
  }

  match fetch_gateway_creds(client, cookie_header).await {
    ProtocolOutcome::Ok(creds) => {
      if let Ok(mut guard) = cache.lock() {
        if guard.len() > 64 {
          guard.clear();
        }
        guard.insert(key, (creds.clone(), Instant::now() + CREDS_CACHE_TTL));
      }
      ProtocolOutcome::Ok(creds)
    }
    other => other,
  }
}

enum MuseReadErr {
  Timeout,
  Fatal(String),
}

enum MuseStreamEvent {
  Response {
    stream_id: u64,
    status: u64,
    body: Vec<u8>,
    end_body: bool,
  },
  BodyChunk {
    stream_id: u64,
    data: Vec<u8>,
    end_body: bool,
  },
  Reset {
    stream_id: u64,
    code: u64,
    reason: String,
  },
}

struct MuseNoiseConn {
  ws: WebSocketStream<MaybeTlsStream<TcpStream>>,
  transport: snow::StatelessTransportState,
  send_nonce: u64,
  recv_nonce: u64,
  assemblies: HashMap<u64, HashMap<usize, Vec<u8>>>,
  next_stream_id: u64,
  sub_line_buf: String,
  queued_sub_lines: VecDeque<String>,
}

impl MuseNoiseConn {
  fn alloc_stream_id(&mut self) -> u64 {
    let id = self.next_stream_id;
    self.next_stream_id = self.next_stream_id.saturating_add(1);
    id
  }

  async fn send_request_with_id(
    &mut self,
    stream_id: u64,
    service: u64,
    verb: &str,
    path: &str,
    body: &[u8],
  ) -> Result<(), String> {
    let frames = encrypt_noise_request(
      &mut self.transport,
      &mut self.send_nonce,
      stream_id,
      service,
      verb,
      path,
      body,
    )?;
    for f in frames {
      self
        .ws
        .send(Message::Binary(f.into()))
        .await
        .map_err(|e| format!("Failed to send Muse Noise frame: {e}"))?;
    }
    Ok(())
  }

  async fn read_next_event(&mut self, timeout: Duration) -> Result<MuseStreamEvent, MuseReadErr> {
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
      let now = tokio::time::Instant::now();
      if now >= deadline {
        return Err(MuseReadErr::Timeout);
      }
      let next_msg = tokio::time::timeout(deadline - now, self.ws.next()).await;
      let raw_ws = match next_msg {
        Ok(Some(Ok(Message::Binary(b)))) => b,
        Ok(Some(Ok(_))) => continue,
        Ok(_) => return Err(MuseReadErr::Fatal("Muse Noise connection closed".to_string())),
        Err(_) => return Err(MuseReadErr::Timeout),
      };
      let mut plain = vec![0u8; raw_ws.len() + 32];
      let pn = self
        .transport
        .read_message(self.recv_nonce, &raw_ws, &mut plain)
        .map_err(|e| MuseReadErr::Fatal(format!("Muse Noise decryption failed: {e}")))?;
      self.recv_nonce += 1;
      let Ok(nf) = pb_decode(&plain[..pn]) else {
        continue;
      };
      let chunk_id = pb_get(&nf, 1).and_then(|f| f.int).unwrap_or(0);
      let idx = pb_get(&nf, 2).and_then(|f| f.int).unwrap_or(0) as usize;
      let total = pb_get(&nf, 3).and_then(|f| f.int).unwrap_or(1) as usize;
      let part = pb_get(&nf, 4).and_then(|f| f.bytes).unwrap_or(&[]);

      let whole = if total <= 1 {
        part.to_vec()
      } else {
        let entry = self.assemblies.entry(chunk_id).or_default();
        entry.insert(idx, part.to_vec());
        if entry.len() < total {
          continue;
        }
        let mut joined = Vec::new();
        for i in 0..total {
          if let Some(p) = entry.get(&i) {
            joined.extend_from_slice(p);
          }
        }
        self.assemblies.remove(&chunk_id);
        joined
      };

      let Ok(sr) = pb_decode(&whole) else {
        continue;
      };
      let Some(sf_bytes) = pb_get(&sr, 1).and_then(|f| f.bytes) else {
        continue;
      };
      let Ok(sf) = pb_decode(sf_bytes) else {
        continue;
      };
      let stream_id = pb_get(&sf, 1).and_then(|f| f.int).unwrap_or(0);

      if let Some(r_bytes) = pb_get(&sf, 3).and_then(|f| f.bytes) {
        if let Ok(rf) = pb_decode(r_bytes) {
          let status = pb_get(&rf, 1).and_then(|f| f.int).unwrap_or(200);
          let body = pb_get(&rf, 3)
            .and_then(|b| b.bytes)
            .map(|b| b.to_vec())
            .unwrap_or_default();
          let end_body = pb_get(&rf, 4).and_then(|b| b.int).unwrap_or(0) != 0;
          return Ok(MuseStreamEvent::Response {
            stream_id,
            status,
            body,
            end_body,
          });
        }
      } else if let Some(bc_bytes) = pb_get(&sf, 4).and_then(|f| f.bytes) {
        if let Ok(bf) = pb_decode(bc_bytes) {
          let data = pb_get(&bf, 1)
            .and_then(|b| b.bytes)
            .map(|b| b.to_vec())
            .unwrap_or_default();
          let end_body = pb_get(&bf, 2).and_then(|b| b.int).unwrap_or(0) != 0;
          return Ok(MuseStreamEvent::BodyChunk {
            stream_id,
            data,
            end_body,
          });
        }
      } else if let Some(rst_bytes) = pb_get(&sf, 5).and_then(|f| f.bytes) {
        if let Ok(rst) = pb_decode(rst_bytes) {
          let code = pb_get(&rst, 1).and_then(|f| f.int).unwrap_or(0);
          let reason = pb_get(&rst, 2)
            .and_then(|b| b.bytes)
            .map(|b| String::from_utf8_lossy(b).to_string())
            .unwrap_or_default();
          return Ok(MuseStreamEvent::Reset {
            stream_id,
            code,
            reason,
          });
        }
      }
    }
  }

  fn push_sub_bytes(&mut self, bytes: &[u8]) {
    if bytes.is_empty() {
      return;
    }
    self.sub_line_buf.push_str(&String::from_utf8_lossy(bytes));
    while let Some(pos) = self.sub_line_buf.find('\n') {
      let line: String = self.sub_line_buf.drain(..=pos).collect();
      let trimmed = line.trim();
      if !trimmed.is_empty() {
        self.queued_sub_lines.push_back(trimmed.to_string());
      }
    }
    let trimmed = self.sub_line_buf.trim();
    if !trimmed.is_empty() && trimmed.ends_with('}') && serde_json::from_str::<Value>(trimmed).is_ok() {
      let whole = std::mem::take(&mut self.sub_line_buf);
      self.queued_sub_lines.push_back(whole.trim().to_string());
    }
  }

  async fn await_subscribe_ack(&mut self, timeout: Duration) {
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
      let now = tokio::time::Instant::now();
      if now >= deadline {
        break;
      }
      match self.read_next_event(deadline - now).await {
        Ok(MuseStreamEvent::Response { stream_id: 1, body, .. }) => {
          self.push_sub_bytes(&body);
          break;
        }
        Ok(MuseStreamEvent::Response { body, .. }) => {
          self.push_sub_bytes(&body);
        }
        Ok(MuseStreamEvent::BodyChunk { data, .. }) => {
          self.push_sub_bytes(&data);
        }
        Ok(MuseStreamEvent::Reset { stream_id: 1, .. }) | Err(_) => break,
        Ok(MuseStreamEvent::Reset { .. }) => {}
      }
    }
  }

  async fn unary_json(
    &mut self,
    service: u64,
    verb: &str,
    path: &str,
    body: &[u8],
    timeout: Duration,
  ) -> Result<(u64, Value), String> {
    let target_sid = self.alloc_stream_id();
    self
      .send_request_with_id(target_sid, service, verb, path, body)
      .await?;

    let mut resp_status = 200u64;
    let mut resp_bytes = Vec::new();
    let deadline = tokio::time::Instant::now() + timeout;

    loop {
      let now = tokio::time::Instant::now();
      if now >= deadline {
        return Err(format!("Muse Noise request {path} timed out"));
      }
      let ev = self.read_next_event(deadline - now).await.map_err(|e| match e {
        MuseReadErr::Timeout => format!("Muse Noise request {path} timed out"),
        MuseReadErr::Fatal(msg) => msg,
      })?;
      match ev {
        MuseStreamEvent::Response {
          stream_id,
          status,
          body,
          end_body,
        } => {
          if stream_id == target_sid {
            resp_status = status;
            resp_bytes.extend_from_slice(&body);
            if end_body {
              break;
            }
          } else {
            self.push_sub_bytes(&body);
          }
        }
        MuseStreamEvent::BodyChunk {
          stream_id,
          data,
          end_body,
        } => {
          if stream_id == target_sid {
            resp_bytes.extend_from_slice(&data);
            if end_body {
              break;
            }
          } else {
            self.push_sub_bytes(&data);
          }
        }
        MuseStreamEvent::Reset {
          stream_id,
          code,
          reason,
        } => {
          if stream_id == target_sid {
            return Err(format!("Muse Noise {path} reset ({code}): {reason}"));
          }
        }
      }
    }

    let json_val = if resp_bytes.is_empty() {
      Value::Null
    } else {
      serde_json::from_slice::<Value>(&resp_bytes).unwrap_or_else(|_| {
        Value::String(String::from_utf8_lossy(&resp_bytes).to_string())
      })
    };
    Ok((resp_status, json_val))
  }

  async fn fetch_pending_approval(
    &mut self,
    ignored_ids: &HashSet<String>,
  ) -> Option<DirectApprovalRequest> {
    let val = match self
      .unary_json(SERVICE_SENTINEL, "GET", "/approvals", &[], Duration::from_secs(8))
      .await
    {
      Ok((status, val)) if (200..300).contains(&status) => val,
      Ok((status, val)) => {
        eprintln!("[muse-approval] GET /approvals HTTP {}: {}", status, val);
        return None;
      }
      Err(err) => {
        eprintln!("[muse-approval] GET /approvals err: {}", err);
        return None;
      }
    };
    let arr = val
      .get("pending_approvals")
      .or_else(|| val.get("pending"))
      .or_else(|| val.get("approvals"))
      .or_else(|| val.get("items"))
      .or_else(|| {
        val.get("data").and_then(|d| {
          d.get("pending_approvals")
            .or_else(|| d.get("pending"))
            .or_else(|| d.get("approvals"))
        })
      })
      .and_then(|v| v.as_array())
      .or_else(|| val.as_array())?;
    for item in arr {
      let st = item
        .get("status")
        .and_then(|v| v.as_str())
        .unwrap_or("pending")
        .to_ascii_lowercase();
      if st != "pending" {
        continue;
      }
      let aid = item
        .get("approval_id")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .unwrap_or("")
        .to_string();
      if aid.is_empty() || ignored_ids.contains(&aid) {
        continue;
      }
      return Some(build_muse_approval_request(item, aid));
    }
    None
  }
}

fn map_muse_decision_option(raw: &str) -> DirectApprovalOption {
  let clean = raw.trim().to_ascii_lowercase();
  let (label, wire_decision, destructive) = match clean.as_str() {
    "allow" => ("Allow", "allow".to_string(), false),
    "allow_once" => ("Allow once", "allow_once".to_string(), false),
    "allow_session" => ("Allow for this task", "allow_session".to_string(), false),
    "allow_always" | "allow_always_scoped" => ("Always allow", "allow_always".to_string(), false),
    "deny" => ("Deny", "deny".to_string(), true),
    "deny_always" => ("Always deny", "deny_always".to_string(), true),
    _ => (raw.trim(), clean.clone(), clean.contains("deny")),
  };
  DirectApprovalOption {
    label: label.to_string(),
    decision: wire_decision,
    destructive,
  }
}

fn build_muse_approval_request(item: &Value, approval_id: String) -> DirectApprovalRequest {
  let display = item.get("display");
  let title = display
    .and_then(|d| d.get("title").or_else(|| d.get("heading")).or_else(|| d.get("label")))
    .or_else(|| item.get("title"))
    .and_then(|v| v.as_str())
    .map(str::trim)
    .filter(|s| !s.is_empty());
  let desc = display
    .and_then(|d| d.get("summary").or_else(|| d.get("description")).or_else(|| d.get("subtitle")))
    .or_else(|| item.get("summary"))
    .or_else(|| item.get("description"))
    .or_else(|| item.get("command"))
    .or_else(|| item.get("destination"))
    .or_else(|| item.get("connector_slug"))
    .and_then(|v| v.as_str())
    .map(str::trim)
    .filter(|s| !s.is_empty());

  let summary = match (title, desc) {
    (Some(t), Some(d)) if t != d => format!("{t}：{d}"),
    (Some(t), _) => t.to_string(),
    (_, Some(d)) => d.to_string(),
    _ => "Muse is asking for approval".to_string(),
  };

  let mut options = Vec::new();
  let mut resolved_scope: Option<String> = None;
  let raw_opts = item
    .get("decision_options")
    .and_then(|v| v.as_array())
    .or_else(|| {
      item
        .get("server_presentation")
        .and_then(|sp| sp.get("decision_options"))
        .and_then(|v| v.as_array())
    });
  if let Some(arr) = raw_opts {
    for opt in arr {
      if resolved_scope.is_none() {
        resolved_scope = opt
          .get("label")
          .and_then(|l| l.get("scope"))
          .and_then(|s| s.as_str())
          .map(str::trim)
          .filter(|s| !s.is_empty())
          .map(ToString::to_string);
      }
      if let Some(kind) = opt
        .as_str()
        .or_else(|| opt.get("kind").and_then(|k| k.as_str()))
        .map(str::trim)
        .filter(|s| !s.is_empty())
      {
        options.push(map_muse_decision_option(kind));
      }
    }
  }
  if options.is_empty() {
    options.push(map_muse_decision_option("allow_once"));
    options.push(map_muse_decision_option("deny"));
  }

  let allow_always_scope = resolved_scope
    .or_else(|| {
      item
        .get("always_scope")
        .or_else(|| item.get("allow_always_scope"))
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
    })
    .or_else(|| {
      let space_grant = item
        .get("space_reader_grant_eligible")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
      let has_connector = item
        .get("connector_slug")
        .and_then(|v| v.as_str())
        .is_some_and(|s| !s.trim().is_empty());
      if space_grant || has_connector {
        Some("entity".to_string())
      } else {
        Some("destination_domain".to_string())
      }
    });

  let message_revision = item
    .get("message_revision")
    .or_else(|| item.get("expected_message_revision"))
    .and_then(|v| v.as_i64());

  DirectApprovalRequest {
    provider: "muse".to_string(),
    approval_id,
    conversation_id: None,
    dispatch_id: None,
    display_hint: item
      .get("approval_type")
      .and_then(|v| v.as_str())
      .map(ToString::to_string),
    message_revision,
    allow_always_scope,
    summary,
    options,
  }
}

fn build_muse_upload_rel_path(filename: &str, idx: usize) -> String {
  let clean = filename.trim();
  let (stem, ext) = match clean.rfind('.') {
    Some(pos) if pos > 0 => (&clean[..pos], &clean[pos..]),
    _ => (clean, ""),
  };
  let safe_stem: String = stem
    .chars()
    .map(|c| {
      if c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-') {
        c
      } else {
        '_'
      }
    })
    .take(48)
    .collect();
  let safe_stem = if safe_stem.is_empty() { "file" } else { &safe_stem };
  let safe_ext: String = ext
    .chars()
    .filter(|c| c.is_ascii_alphanumeric() || *c == '.')
    .take(16)
    .collect();
  let tag = &Uuid::new_v4().simple().to_string()[..6];
  format!("workspace/user/files/{safe_stem}_{idx}_{tag}{safe_ext}")
}

async fn upload_muse_attachments(
  conn: &mut MuseNoiseConn,
  attachments: &[DirectUploadAttachment],
) -> Result<Vec<Value>, String> {
  let mut items = Vec::with_capacity(attachments.len());
  for (idx, att) in attachments.iter().enumerate() {
    let raw_bytes = base64::engine::general_purpose::STANDARD
      .decode(att.data_base64.trim())
      .map_err(|e| format!("Failed to decode attachment 「{}」: {e}", att.name))?;
    let mime = if att.mime_type.trim().is_empty() {
      "application/octet-stream"
    } else {
      att.mime_type.trim()
    };
    if mime.starts_with("image/") && raw_bytes.len() <= 4 * 1024 * 1024 {
      items.push(serde_json::json!({
        "type": "image",
        "mime_type": mime,
        "data_base64": att.data_base64.trim(),
        "filename": att.name,
      }));
      continue;
    }

    let rel_path = build_muse_upload_rel_path(&att.name, idx);
    let fs_path = format!("/{rel_path}");
    if raw_bytes.is_empty() {
      let write_body = serde_json::json!({
        "path": fs_path,
        "data_base64": "",
        "overwrite": true,
        "append": false,
        "create_parent": true,
      })
      .to_string();
      let (st, _) = conn
        .unary_json(
          SERVICE_DAEMON,
          "POST",
          "/fs/write",
          write_body.as_bytes(),
          Duration::from_secs(20),
        )
        .await?;
      if !(200..300).contains(&st) {
        return Err(format!("Muse empty-file write returned HTTP {st}"));
      }
    } else {
      for (c_idx, chunk) in raw_bytes.chunks(MUSE_FS_CHUNK_BYTES).enumerate() {
        let chunk_b64 = base64::engine::general_purpose::STANDARD.encode(chunk);
        let write_body = serde_json::json!({
          "path": fs_path,
          "data_base64": chunk_b64,
          "overwrite": c_idx == 0,
          "append": c_idx > 0,
          "create_parent": c_idx == 0,
        })
        .to_string();
        let (st, _) = conn
          .unary_json(
            SERVICE_DAEMON,
            "POST",
            "/fs/write",
            write_body.as_bytes(),
            Duration::from_secs(30),
          )
          .await?;
        if !(200..300).contains(&st) {
          return Err(format!("Muse chunk upload 「{}」 returned HTTP {st}", att.name));
        }
      }
    }

    items.push(serde_json::json!({
      "type": "file_ref",
      "mime_type": mime,
      "path": rel_path,
      "filename": att.name,
    }));
  }
  Ok(items)
}

async fn connect_muse_noise(
  client: &reqwest::Client,
  proxy_url: Option<&url::Url>,
  cookie_header: &str,
) -> ProtocolOutcome<MuseNoiseConn> {
  let mut connected_ws = None;
  let mut last_ws_err = None;
  for attempt in 0..2 {
    let creds = match get_cached_or_fetch_creds(client, cookie_header, proxy_url, attempt > 0).await {
      ProtocolOutcome::Ok(c) => c,
      ProtocolOutcome::NeedsAuth(m) => return ProtocolOutcome::NeedsAuth(m),
      ProtocolOutcome::FallbackWebView(m) => return ProtocolOutcome::FallbackWebView(m),
      ProtocolOutcome::NeedsApproval { .. } => unreachable!(),
    };

    let request_id = Uuid::new_v4().hyphenated().to_string();
    let mut ws_url = if attempt == 0 {
      resolve_noise_ws_url(&creds.gateway_url)
    } else {
      url::Url::parse(DEFAULT_MUSE_NOISE_WS).unwrap()
    };
    let Some(ws_host) = ws_url.host_str().map(ToString::to_string) else {
      last_ws_err = Some("Muse gateway URL has no host".to_string());
      continue;
    };
    let ws_port = ws_url.port_or_known_default().unwrap_or(443);
    {
      let mut q = ws_url.query_pairs_mut();
      q.append_pair("vm_id", &creds.vm_id);
      q.append_pair("auth_token", &creds.auth_token);
      if let Some(ref nt) = creds.notary_token {
        q.append_pair("notary_token", nt);
      }
      q.append_pair("app_id", "hatch-web");
      q.append_pair("request_id", &request_id);
    }

    let tcp_stream = match crate::proxy_bridge::connect_proxied_tcp(proxy_url, &ws_host, ws_port).await {
      Ok(s) => s,
      Err(e) => {
        last_ws_err = Some(format!("Muse Noise proxy tunnel failed: {e}"));
        continue;
      }
    };

    match tokio::time::timeout(
      Duration::from_secs(12),
      tokio_tungstenite::client_async_tls(ws_url.as_str(), tcp_stream),
    )
    .await
    {
      Ok(Ok((ws, _))) => {
        connected_ws = Some(ws);
        break;
      }
      Ok(Err(e)) => {
        last_ws_err = Some(format!("Muse Noise WS connection failed: {e}"));
      }
      Err(_) => {
        last_ws_err = Some("Muse Noise WS connection timed out".to_string());
      }
    }
  }

  let Some(mut ws) = connected_ws else {
    return ProtocolOutcome::FallbackWebView(
      last_ws_err.unwrap_or_else(|| "Muse Noise WS connection failed".to_string()),
    );
  };

  let builder = snow::Builder::new(NOISE_PATTERN.parse().unwrap());
  let keypair = match builder.generate_keypair() {
    Ok(kp) => kp,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Noise key generation failed: {e}")),
  };
  let mut hs = match builder.local_private_key(&keypair.private).build_initiator() {
    Ok(h) => h,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Noise initialisation failed: {e}")),
  };

  let mut buf = vec![0u8; 65535];
  let len1 = match hs.write_message(&[], &mut buf) {
    Ok(n) => n,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Noise Msg1 failed: {e}")),
  };
  if ws.send(Message::Binary(buf[..len1].to_vec().into())).await.is_err() {
    return ProtocolOutcome::FallbackWebView("Failed to send Muse Noise Msg1".to_string());
  }

  let msg2 = match tokio::time::timeout(Duration::from_secs(10), ws.next()).await {
    Ok(Some(Ok(Message::Binary(b)))) => b,
    _ => return ProtocolOutcome::FallbackWebView("Failed to read Muse Noise Msg2".to_string()),
  };
  let len2 = match hs.read_message(&msg2, &mut buf) {
    Ok(n) => n,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Noise Msg2 decryption failed: {e}")),
  };
  let payload2 = &buf[..len2];
  if payload2.windows(12).any(|w| w == b"confidential") {
    return ProtocolOutcome::FallbackWebView("Muse CVM instance requires the web view".to_string());
  }

  let len3 = match hs.write_message(&[], &mut buf) {
    Ok(n) => n,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Noise Msg3 failed: {e}")),
  };
  if ws.send(Message::Binary(buf[..len3].to_vec().into())).await.is_err() {
    return ProtocolOutcome::FallbackWebView("Failed to send Muse Noise Msg3".to_string());
  }

  let transport = match hs.into_stateless_transport_mode() {
    Ok(t) => t,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Noise transport switch failed: {e}")),
  };

  ProtocolOutcome::Ok(MuseNoiseConn {
    ws,
    transport,
    send_nonce: 0,
    recv_nonce: 0,
    assemblies: HashMap::new(),
    next_stream_id: 2,
    sub_line_buf: String::new(),
    queued_sub_lines: VecDeque::new(),
  })
}

fn is_muse_idle_activity(code: &str) -> bool {
  matches!(
    code,
    "" | "idle" | "ready" | "done" | "completed" | "finished" | "stopped" | "error" | "failed"
  )
}

fn is_muse_approval_activity(code: &str) -> bool {
  let low = code.to_ascii_lowercase();
  low.contains("approv")
    || low.contains("permission")
    || low.contains("consent")
    || low.contains("confirm")
}

fn muse_message_done_has_pending_work(payload: &Value) -> bool {
  let stop_reason = payload
    .get("stop_reason")
    .or_else(|| payload.get("finish_reason"))
    .and_then(|v| v.as_str())
    .map(|s| s.trim().to_ascii_lowercase())
    .unwrap_or_default();
  if matches!(
    stop_reason.as_str(),
    "tool_use" | "tool_calls" | "requires_action" | "approval"
  ) {
    return true;
  }
  let status = payload
    .get("status")
    .and_then(|v| v.as_str())
    .map(|s| s.trim().to_ascii_lowercase())
    .unwrap_or_default();
  if matches!(
    status.as_str(),
    "waiting_approval" | "pending_approval" | "in_progress" | "running"
  ) {
    return true;
  }
  if payload
    .get("actions")
    .and_then(|v| v.as_array())
    .is_some_and(|a| !a.is_empty())
  {
    return true;
  }
  if let Some(msgs) = payload
    .get("transcript")
    .and_then(|t| t.get("messages"))
    .and_then(|m| m.as_array())
  {
    for m in msgs.iter().rev() {
      if m.get("role").and_then(|r| r.as_str()) == Some("assistant") {
        if let Some(parts) = m.get("content").and_then(|c| c.as_array()) {
          if parts.iter().any(|p| {
            matches!(
              p.get("type")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_ascii_lowercase()
                .as_str(),
              "tool_use" | "tool_call" | "approval" | "permission" | "egress_approval"
            )
          }) {
            return true;
          }
        }
        break;
      }
    }
  }
  false
}

struct MuseStreamState {
  reply_text: String,
  media: Vec<GroupMediaAttachment>,
  last_emit_at: Instant,
  last_emit_len: usize,
  last_text_at: Instant,
  cur_msg_has_text: bool,
  need_paragraph_sep: bool,
  saw_message_done: bool,
  last_activity_code: String,
  settle_deadline: Option<tokio::time::Instant>,
}

/// GEN-13: one URL found on a transcript content part. Historically the
/// message_done handler only read the flat `url` / `image_url` / `href`
/// fields of the single last assistant message. Muse also delivers
/// links as structured parts — nested inside tool_use `input`, card /
/// link / action payloads, or under alias keys — while the streamed
/// prose merely refers to them ("ini linknya …"). Those URLs never
/// reached the reply text at all, so a direct reply could talk about a
/// link that simply was not there (Adam: "pas direct minta link malah
/// gada linknya").
struct MusePartUrl {
  url: String,
  label: Option<String>,
  via_image_url: bool,
  part_type: String,
}

/// First non-empty URL-ish string field on a JSON object. `extended`
/// also accepts alias keys (`destination`, `target`) that are only
/// meaningful inside a nested payload object, not on a part itself.
fn muse_url_field(obj: &Value, extended: bool) -> Option<(String, bool)> {
  const KEYS: [&str; 7] = [
    "url",
    "image_url",
    "href",
    "link_url",
    "web_url",
    "source_url",
    "uri",
  ];
  const EXTENDED_KEYS: [&str; 2] = ["destination", "target"];
  let extra: &[&str] = if extended { &EXTENDED_KEYS } else { &[] };
  for key in KEYS.iter().chain(extra.iter()) {
    if let Some(u) = obj
      .get(key)
      .and_then(|v| v.as_str())
      .map(str::trim)
      .filter(|s| !s.is_empty())
    {
      return Some((u.to_string(), *key == "image_url"));
    }
  }
  None
}

fn muse_label_field(obj: &Value) -> Option<String> {
  for key in ["title", "label", "name", "text"] {
    if let Some(s) = obj.get(key).and_then(|v| v.as_str()) {
      let cleaned = s.replace(['[', ']'], "").trim().to_string();
      if !cleaned.is_empty() {
        return Some(cleaned);
      }
    }
  }
  None
}

/// Find the URL a content part carries: flat on the part first, then
/// one level into the nested objects muse uses for structured parts.
fn muse_part_url(part: &Value) -> Option<MusePartUrl> {
  let part_type = part
    .get("type")
    .and_then(|v| v.as_str())
    .unwrap_or("")
    .to_ascii_lowercase();
  if let Some((url, via_image_url)) = muse_url_field(part, false) {
    return Some(MusePartUrl {
      url,
      label: muse_label_field(part),
      via_image_url,
      part_type,
    });
  }
  for key in [
    "link", "action", "data", "input", "metadata", "card", "source", "citation",
  ] {
    if let Some(nested) = part.get(key).filter(|n| n.is_object()) {
      if let Some((url, via_image_url)) = muse_url_field(nested, true) {
        let nested_type = nested
          .get("type")
          .and_then(|v| v.as_str())
          .unwrap_or("")
          .to_ascii_lowercase();
        return Some(MusePartUrl {
          url,
          label: muse_label_field(part).or_else(|| muse_label_field(nested)),
          via_image_url,
          part_type: if part_type.is_empty() {
            nested_type
          } else {
            part_type
          },
        });
      }
    }
  }
  None
}

async fn process_muse_event_line(
  conn: &mut MuseNoiseConn,
  client: &reqwest::Client,
  cookie_header: &str,
  line: &str,
  state: &mut MuseStreamState,
  progress_tx: &Option<tokio::sync::mpsc::UnboundedSender<String>>,
  ignored_approval_ids: &HashSet<String>,
) -> Option<ProtocolOutcome<ProtocolReply>> {
  let Ok(ev) = serde_json::from_str::<Value>(line) else {
    return None;
  };
  let ev_name = ev.get("event").and_then(|v| v.as_str()).unwrap_or("");
  let payload = ev.get("payload").unwrap_or(&Value::Null);
  match ev_name {
    "delta.message_start" => {
      state.cur_msg_has_text = false;
      state.settle_deadline = None;
      None
    }
    "delta.text_append" => {
      if let Some(t) = payload.get("text").and_then(|v| v.as_str()) {
        if state.need_paragraph_sep && !state.reply_text.trim().is_empty() && !t.is_empty() {
          state.reply_text.push_str("\n\n");
          state.need_paragraph_sep = false;
        }
        state.reply_text.push_str(t);
        if !t.is_empty() {
          state.cur_msg_has_text = true;
        }
        state.settle_deadline = None;
        state.last_text_at = Instant::now();
        if let Some(ref tx) = progress_tx {
          if !state.reply_text.trim().is_empty()
            && (state.reply_text.len().saturating_sub(state.last_emit_len) >= 8
              || state.last_emit_at.elapsed() >= Duration::from_millis(40))
          {
            let _ = tx.send(state.reply_text.clone());
            state.last_emit_at = Instant::now();
            state.last_emit_len = state.reply_text.len();
          }
        }
      }
      None
    }
    "agent.status" => {
      let code = payload
        .get("activity_code")
        .or_else(|| payload.get("status"))
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_default();
      state.last_activity_code = code.clone();
      if is_muse_approval_activity(&code) {
        if let Some(approval) = conn.fetch_pending_approval(ignored_approval_ids).await {
          return Some(ProtocolOutcome::NeedsApproval {
            partial_text: state.reply_text.clone(),
            thread_url: None,
            approval,
          });
        }
      }
      if is_muse_idle_activity(&code)
        && state.saw_message_done
        && (!state.reply_text.trim().is_empty() || !state.media.is_empty())
      {
        if let Some(approval) = conn.fetch_pending_approval(ignored_approval_ids).await {
          return Some(ProtocolOutcome::NeedsApproval {
            partial_text: state.reply_text.clone(),
            thread_url: None,
            approval,
          });
        }
        return Some(ProtocolOutcome::Ok(ProtocolReply {
          text: state.reply_text.clone(),
          media: std::mem::take(&mut state.media),
          thread_url: None,
        }));
      }
      if !code.is_empty() && code != "waiting_for_subagents" {
        state.settle_deadline = None;
      }
      None
    }
    "delta.message_done" => {
      let mut msg_text = String::new();
      let mut extra_links: Vec<String> = Vec::new();
      if let Some(msgs) = payload
        .get("transcript")
        .and_then(|t| t.get("messages"))
        .and_then(|m| m.as_array())
      {
        let is_assistant = |m: &Value| {
          m.get("role").and_then(|r| r.as_str()) == Some("assistant")
        };
        // Fallback text (used only when nothing streamed): the last
        // assistant message, exactly as before.
        if !state.cur_msg_has_text {
          if let Some(last) = msgs.iter().rev().find(|m| is_assistant(m)) {
            if let Some(parts) = last.get("content").and_then(|c| c.as_array()) {
              for p in parts {
                if let Some(t) = p.get("text").and_then(|v| v.as_str()) {
                  msg_text.push_str(t);
                }
              }
            } else if let Some(t) = last.get("content").and_then(|c| c.as_str()) {
              msg_text.push_str(t);
            }
          }
        }
        // GEN-13: link/media recovery scans the whole current turn —
        // every assistant message after the last user message — not
        // just the single last one, and muse_part_url also finds URLs
        // nested inside structured parts. Messages from earlier turns
        // stay out of scope, so their links are not re-appended.
        let turn_start = msgs
          .iter()
          .rposition(|m| m.get("role").and_then(|r| r.as_str()) == Some("user"))
          .map(|i| i + 1)
          .unwrap_or_else(|| msgs.iter().rposition(|m| is_assistant(m)).unwrap_or(0));
        for m in msgs.iter().skip(turn_start) {
          if !is_assistant(m) {
            continue;
          }
          let Some(parts) = m.get("content").and_then(|c| c.as_array()) else {
            continue;
          };
          for p in parts {
            let Some(found) = muse_part_url(p) else {
              continue;
            };
            let url = found.url.as_str();
            let ptype = found.part_type.as_str();
            let url_low = url.to_ascii_lowercase();
            let is_media_ext = [".png", ".jpg", ".jpeg", ".webp", ".gif", ".mp4", ".mov", ".webm"]
              .iter()
              .any(|ext| url_low.split(['?', '#']).next().unwrap_or("").ends_with(ext));
            let is_media = ptype == "image"
              || ptype == "video"
              || found.via_image_url
              || url.contains("/fs/raw/")
              || is_media_ext;
            if is_media {
              let kind = if ptype == "video" { "video" } else { "image" };
              let final_url = if kind == "image" {
                fetch_media_as_data_url(client, cookie_header, url, "image/png", 4 * 1024 * 1024)
                  .await
                  .unwrap_or_else(|| url.to_string())
              } else {
                url.to_string()
              };
              if !state.media.iter().any(|existing| existing.url == final_url) {
                state.media.push(GroupMediaAttachment {
                  kind: kind.to_string(),
                  url: final_url,
                  mime_type: None,
                  name: None,
                });
              }
            } else if (url.starts_with("http://") || url.starts_with("https://"))
              && !state.reply_text.contains(url)
              && !msg_text.contains(url)
            {
              let label = found.label.filter(|s| !s.is_empty() && s != url);
              let md = match label {
                Some(l) => format!("[{l}]({url})"),
                None => url.to_string(),
              };
              if !extra_links.contains(&md) {
                extra_links.push(md);
              }
            }
          }
        }
      }
      let mut appended = false;
      if !state.cur_msg_has_text && !msg_text.trim().is_empty() && msg_text.trim() != state.reply_text.trim() {
        if !state.reply_text.trim().is_empty() {
          state.reply_text.push_str("\n\n");
        }
        state.reply_text.push_str(&msg_text);
        appended = true;
      }
      if !extra_links.is_empty() {
        if !state.reply_text.trim().is_empty() {
          state.reply_text.push_str("\n\n");
        }
        state.reply_text.push_str(&extra_links.join("\n"));
        appended = true;
      }
      if appended {
        state.last_text_at = Instant::now();
        if let Some(ref tx) = progress_tx {
          let _ = tx.send(state.reply_text.clone());
          state.last_emit_at = Instant::now();
          state.last_emit_len = state.reply_text.len();
        }
      }
      state.saw_message_done = true;
      state.cur_msg_has_text = false;
      state.need_paragraph_sep = !state.reply_text.trim().is_empty();

      if let Some(approval) = conn.fetch_pending_approval(ignored_approval_ids).await {
        return Some(ProtocolOutcome::NeedsApproval {
          partial_text: state.reply_text.clone(),
          thread_url: None,
          approval,
        });
      }

      if !state.reply_text.trim().is_empty() || !state.media.is_empty() {
        let still_working = muse_message_done_has_pending_work(payload)
          || (!state.last_activity_code.is_empty()
            && !is_muse_idle_activity(&state.last_activity_code)
            && state.last_activity_code != "waiting_for_subagents");
        if still_working {
          state.settle_deadline = None;
        } else {
          state.settle_deadline = Some(tokio::time::Instant::now() + Duration::from_secs(2));
        }
      }
      None
    }
    _ => {
      let ev_low = ev_name.to_ascii_lowercase();
      if ev_low.starts_with("tool.")
        || ev_low.contains("tool_call")
        || ev_low.contains("tool_use")
      {
        state.settle_deadline = None;
      }
      let payload_hint = payload
        .get("approval_id")
        .or_else(|| payload.get("approvalId"))
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty());
      let is_terminal_approval_ev = [
        "resolved",
        "approved",
        "denied",
        "auto_allow",
        "dismissed",
        "expired",
        "cancelled",
        "completed",
      ]
      .iter()
      .any(|kw| ev_low.contains(kw));
      let payload_status = payload
        .get("status")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_default();
      let payload_is_terminal = matches!(
        payload_status.as_str(),
        "approved"
          | "auto_allowed"
          | "auto_allow"
          | "denied"
          | "resolved"
          | "timed_out"
          | "cancelled"
          | "completed"
          | "expired"
      );
      if !is_terminal_approval_ev
        && !payload_is_terminal
        && (ev_low.contains("permission")
          || ev_low.contains("approval")
          || ev_low.contains("confirm")
          || ev_low.contains("consent")
          || ev_low.contains("authorize")
          || ev_low.contains("egress")
          || payload_hint.is_some())
      {
        if let Some(approval) = conn.fetch_pending_approval(ignored_approval_ids).await {
          return Some(ProtocolOutcome::NeedsApproval {
            partial_text: state.reply_text.clone(),
            thread_url: None,
            approval,
          });
        }
        if let Some(aid) = payload_hint {
          if !ignored_approval_ids.contains(aid)
            && (payload_status.is_empty() || payload_status == "pending")
          {
            let approval = build_muse_approval_request(payload, aid.to_string());
            return Some(ProtocolOutcome::NeedsApproval {
              partial_text: state.reply_text.clone(),
              thread_url: None,
              approval,
            });
          }
        }
        eprintln!("[muse-event] ignored non-pending event: {}", ev_name);
      }
      None
    }
  }
}

async fn stream_muse_reply(
  conn: &mut MuseNoiseConn,
  client: &reqwest::Client,
  cookie_header: &str,
  progress_tx: Option<tokio::sync::mpsc::UnboundedSender<String>>,
  ignored_approval_ids: HashSet<String>,
) -> ProtocolOutcome<ProtocolReply> {
  let started_at = tokio::time::Instant::now();
  let hard_deadline = started_at + Duration::from_secs(240);
  let mut idle_deadline = started_at + Duration::from_secs(90);
  let mut last_probe_at = Instant::now();
  let mut state = MuseStreamState {
    reply_text: String::new(),
    media: Vec::new(),
    last_emit_at: Instant::now(),
    last_emit_len: 0,
    last_text_at: Instant::now(),
    cur_msg_has_text: false,
    need_paragraph_sep: false,
    saw_message_done: false,
    last_activity_code: String::new(),
    settle_deadline: None,
  };

  while let Some(line) = conn.queued_sub_lines.pop_front() {
    if let Some(res) = process_muse_event_line(
      conn,
      client,
      cookie_header,
      &line,
      &mut state,
      &progress_tx,
      &ignored_approval_ids,
    )
    .await
    {
      return res;
    }
  }

  while tokio::time::Instant::now() < idle_deadline && tokio::time::Instant::now() < hard_deadline {
    let now = tokio::time::Instant::now();
    if let Some(sd) = state.settle_deadline {
      if now >= sd {
        if let Some(approval) = conn.fetch_pending_approval(&ignored_approval_ids).await {
          return ProtocolOutcome::NeedsApproval {
            partial_text: state.reply_text,
            thread_url: None,
            approval,
          };
        }
        if !state.reply_text.trim().is_empty() || !state.media.is_empty() {
          return ProtocolOutcome::Ok(ProtocolReply {
            text: state.reply_text,
            media: state.media,
            thread_url: None,
          });
        }
        state.settle_deadline = None;
      }
    }

    // gen8-A3: the Noise daemon can keep emitting activity/keepalive
    // events long after the assistant's message has finished, and every
    // event used to push the idle deadline out by another 75s — the app
    // kept showing "working" for minutes after the answer was complete
    // in the web session. If a message_done was seen and the reply text
    // has been stable for 6s, settle now (the settle branch above still
    // probes for a pending approval before returning Ok).
    if state.settle_deadline.is_none()
      && state.saw_message_done
      && (!state.reply_text.trim().is_empty() || !state.media.is_empty())
      && state.last_text_at.elapsed() >= Duration::from_secs(6)
    {
      state.settle_deadline = Some(now);
    }

    if state.last_text_at.elapsed() >= Duration::from_secs(2)
      && last_probe_at.elapsed() >= Duration::from_millis(2500)
    {
      last_probe_at = Instant::now();
      if let Some(approval) = conn.fetch_pending_approval(&ignored_approval_ids).await {
        return ProtocolOutcome::NeedsApproval {
          partial_text: state.reply_text,
          thread_url: None,
          approval,
        };
      }
    }

    let read_timeout = match state.settle_deadline {
      Some(sd) => Duration::from_millis(2500)
        .min(sd.saturating_duration_since(tokio::time::Instant::now()))
        .max(Duration::from_millis(10)),
      None => Duration::from_millis(2500),
    };

    let ev = match conn.read_next_event(read_timeout).await {
      Ok(ev) => ev,
      Err(MuseReadErr::Timeout) => {
        if let Some(sd) = state.settle_deadline {
          if tokio::time::Instant::now() >= sd {
            if let Some(approval) = conn.fetch_pending_approval(&ignored_approval_ids).await {
              return ProtocolOutcome::NeedsApproval {
                partial_text: state.reply_text,
                thread_url: None,
                approval,
              };
            }
            if !state.reply_text.trim().is_empty() || !state.media.is_empty() {
              return ProtocolOutcome::Ok(ProtocolReply {
                text: state.reply_text,
                media: state.media,
                thread_url: None,
              });
            }
            state.settle_deadline = None;
          }
        }
        if state.last_text_at.elapsed() >= Duration::from_secs(2)
          && last_probe_at.elapsed() >= Duration::from_millis(2500)
        {
          last_probe_at = Instant::now();
          if let Some(approval) = conn.fetch_pending_approval(&ignored_approval_ids).await {
            return ProtocolOutcome::NeedsApproval {
              partial_text: state.reply_text,
              thread_url: None,
              approval,
            };
          }
        }
        continue;
      }
      Err(MuseReadErr::Fatal(_)) => break,
    };
    idle_deadline = (tokio::time::Instant::now() + Duration::from_secs(75)).min(hard_deadline);

    match ev {
      MuseStreamEvent::Response { body, .. } => conn.push_sub_bytes(&body),
      MuseStreamEvent::BodyChunk { data, .. } => conn.push_sub_bytes(&data),
      MuseStreamEvent::Reset { .. } => {}
    }

    while let Some(line) = conn.queued_sub_lines.pop_front() {
      if let Some(res) = process_muse_event_line(
        conn,
        client,
        cookie_header,
        &line,
        &mut state,
        &progress_tx,
        &ignored_approval_ids,
      )
      .await
      {
        return res;
      }
    }
  }

  if let Some(approval) = conn.fetch_pending_approval(&ignored_approval_ids).await {
    return ProtocolOutcome::NeedsApproval {
      partial_text: state.reply_text,
      thread_url: None,
      approval,
    };
  }

  if !state.reply_text.trim().is_empty() || !state.media.is_empty() {
    ProtocolOutcome::Ok(ProtocolReply {
      text: state.reply_text,
      media: state.media,
      thread_url: None,
    })
  } else {
    ProtocolOutcome::FallbackWebView("Muse did not return a complete reply. Open the web view to continue there.".to_string())
  }
}

pub async fn send_and_stream_reply(
  proxy_url: Option<&url::Url>,
  cookie_header: &str,
  prompt: &str,
  attachments: &[DirectUploadAttachment],
  progress_tx: Option<tokio::sync::mpsc::UnboundedSender<String>>,
) -> ProtocolOutcome<ProtocolReply> {
  if cookie_header.trim().is_empty() {
    return ProtocolOutcome::NeedsAuth("Missing Muse sign-in cookie".to_string());
  }
  let client = match build_protocol_http_client(proxy_url, 30) {
    Ok(c) => c,
    Err(e) => return ProtocolOutcome::FallbackWebView(e),
  };

  let mut conn = match connect_muse_noise(&client, proxy_url, cookie_header).await {
    ProtocolOutcome::Ok(c) => c,
    ProtocolOutcome::NeedsAuth(m) => return ProtocolOutcome::NeedsAuth(m),
    ProtocolOutcome::FallbackWebView(m) => return ProtocolOutcome::FallbackWebView(m),
    ProtocolOutcome::NeedsApproval { .. } => unreachable!(),
  };

  let sub_body = serde_json::json!({ "delta_stream": true }).to_string();
  if let Err(e) = conn
    .send_request_with_id(1, SERVICE_DAEMON, "POST", "/chat/subscribe", sub_body.as_bytes())
    .await
  {
    return ProtocolOutcome::FallbackWebView(format!("Failed to send Muse chat.subscribe: {e}"));
  }

  let mut items = if attachments.is_empty() {
    Vec::new()
  } else {
    match upload_muse_attachments(&mut conn, attachments).await {
      Ok(v) => v,
      Err(e) => return ProtocolOutcome::FallbackWebView(e),
    }
  };
  if !prompt.trim().is_empty() || items.is_empty() {
    items.push(serde_json::json!({ "type": "text", "text": prompt }));
  }

  let node_id = Uuid::new_v4().hyphenated().to_string();
  let chat_body = serde_json::json!({
    "items": items,
    "node_id": node_id,
    "capabilities": ["delta_stream"]
  })
  .to_string();
  let stream_sid = conn.alloc_stream_id();
  if let Err(e) = conn
    .send_request_with_id(stream_sid, SERVICE_DAEMON, "POST", "/chat/stream", chat_body.as_bytes())
    .await
  {
    return ProtocolOutcome::FallbackWebView(format!("Failed to send Muse chat.stream: {e}"));
  }

  stream_muse_reply(&mut conn, &client, cookie_header, progress_tx, HashSet::new()).await
}

pub async fn resolve_approval_and_resume(
  proxy_url: Option<&url::Url>,
  cookie_header: &str,
  approval_id: &str,
  decision: &str,
  expected_message_revision: Option<i64>,
  allow_always_scope: Option<&str>,
  progress_tx: Option<tokio::sync::mpsc::UnboundedSender<String>>,
) -> ProtocolOutcome<ProtocolReply> {
  if cookie_header.trim().is_empty() {
    return ProtocolOutcome::NeedsAuth("Missing Muse sign-in cookie".to_string());
  }
  let clean_aid = approval_id.trim();
  if clean_aid.is_empty() {
    return ProtocolOutcome::FallbackWebView("Muse approval is missing approval_id".to_string());
  }
  if clean_aid.contains('/')
    || clean_aid.contains('?')
    || clean_aid.contains('#')
    || clean_aid.contains('\\')
    || clean_aid.contains("..")
  {
    return ProtocolOutcome::FallbackWebView("Invalid Muse approval ID".to_string());
  }
  let client = match build_protocol_http_client(proxy_url, 25) {
    Ok(c) => c,
    Err(e) => return ProtocolOutcome::FallbackWebView(e),
  };

  let mut conn = match connect_muse_noise(&client, proxy_url, cookie_header).await {
    ProtocolOutcome::Ok(c) => c,
    ProtocolOutcome::NeedsAuth(m) => return ProtocolOutcome::NeedsAuth(m),
    ProtocolOutcome::FallbackWebView(m) => return ProtocolOutcome::FallbackWebView(m),
    ProtocolOutcome::NeedsApproval { .. } => unreachable!(),
  };

  let sub_body = serde_json::json!({ "delta_stream": true }).to_string();
  if let Err(e) = conn
    .send_request_with_id(1, SERVICE_DAEMON, "POST", "/chat/subscribe", sub_body.as_bytes())
    .await
  {
    return ProtocolOutcome::FallbackWebView(format!("Failed to send Muse chat.subscribe: {e}"));
  }
  conn.await_subscribe_ack(Duration::from_secs(2)).await;

  let clean_decision = match decision.trim().to_ascii_lowercase().as_str() {
    "allow" => "allow_once".to_string(),
    "allow_always_scoped" => "allow_always".to_string(),
    other => other.to_string(),
  };
  let mut decide_body = serde_json::json!({
    "approval_id": clean_aid,
    "decision": clean_decision,
    "notification_channel": "ui",
  });
  if clean_decision == "allow_always" || clean_decision == "deny_always" {
    let scope = allow_always_scope
      .map(str::trim)
      .filter(|s| !s.is_empty())
      .unwrap_or("destination_domain");
    decide_body["always_scope"] = Value::from(scope);
    if clean_decision == "allow_always" {
      decide_body["allow_always_scope"] = Value::from(scope);
    }
  }
  if let Some(rev) = expected_message_revision {
    decide_body["expected_message_revision"] = Value::from(rev);
  }
  let decide_path = format!("/approvals/{clean_aid}/decide");
  let (status, resp_val) = match conn
    .unary_json(
      SERVICE_SENTINEL,
      "POST",
      &decide_path,
      decide_body.to_string().as_bytes(),
      Duration::from_secs(15),
    )
    .await
  {
    Ok(r) => r,
    Err(e) => return ProtocolOutcome::FallbackWebView(format!("Failed to submit Muse approval: {e}")),
  };
  if status == 401 || status == 403 {
    return ProtocolOutcome::NeedsAuth("Muse sign-in expired".to_string());
  }
  if !(200..300).contains(&status) {
    return ProtocolOutcome::FallbackWebView(format!("Muse approval submit returned HTTP {status}: {resp_val}"));
  }

  let mut ignored_ids = HashSet::new();
  ignored_ids.insert(clean_aid.to_string());
  stream_muse_reply(&mut conn, &client, cookie_header, progress_tx, ignored_ids).await
}

#[cfg(test)]
mod tests {
  use super::*;

  #[test]
  fn pb_codec_roundtrip_and_noise_pattern_valid() {
    let encoded = PbWriter::new()
      .uint(1, 42)
      .string(2, "/chat/stream")
      .bool(5, true)
      .finish();
    let decoded = pb_decode(&encoded).unwrap();
    assert_eq!(pb_get(&decoded, 1).unwrap().int, Some(42));
    assert_eq!(pb_get(&decoded, 2).unwrap().bytes, Some(b"/chat/stream".as_slice()));
    assert_eq!(pb_get(&decoded, 5).unwrap().int, Some(1));
    assert!(snow::Builder::new(NOISE_PATTERN.parse().unwrap()).generate_keypair().is_ok());

    assert_eq!(
      resolve_noise_ws_url("https://us-east.metaaivm.com").as_str(),
      "wss://us-east.metaaivm.com/v1/noise"
    );
    assert_eq!(
      resolve_noise_ws_url("gw2.metaaivm.com:8443").as_str(),
      "wss://gw2.metaaivm.com:8443/v1/noise"
    );
    assert_eq!(resolve_noise_ws_url("vm-123.internal").as_str(), DEFAULT_MUSE_NOISE_WS);
    assert_eq!(resolve_noise_ws_url("10.0.0.5:8080").as_str(), DEFAULT_MUSE_NOISE_WS);
    assert_eq!(resolve_noise_ws_url("").as_str(), DEFAULT_MUSE_NOISE_WS);
  }

  #[test]
  fn gen19_parse_web_thread_list_shapes() {
    // Bare array, camelCase keys, epoch-seconds timestamps.
    let v: Value = serde_json::json!([
      {"id": "abc123", "title": "Rencana liburan", "updatedAt": 1796000000},
      {"chatId": "def456", "name": "Kode Python", "updatedAt": 1796100000000i64},
      {"title": "tanpa id dilewati"}
    ]);
    let list = parse_muse_web_thread_list(&v).expect("bare array recognised");
    assert_eq!(list.len(), 2);
    assert_eq!(list[0].id, "abc123");
    assert_eq!(list[0].title, "Rencana liburan");
    assert_eq!(list[0].updated_at_ms, 1_796_000_000_000);
    assert_eq!(list[1].id, "def456");
    assert_eq!(list[1].updated_at_ms, 1_796_100_000_000);

    // Wrapped container + ISO-8601 timestamps + preview-as-title.
    let v: Value = serde_json::json!({
      "chats": [
        {"id": "x1", "preview": "halo apa kabar", "updated_at": "2026-12-01T10:00:00Z"}
      ]
    });
    let list = parse_muse_web_thread_list(&v).expect("wrapped recognised");
    assert_eq!(list.len(), 1);
    assert_eq!(list[0].title, "halo apa kabar");
    assert_eq!(list[0].updated_at_ms, 1_796_119_200_000);

    // data-wrapped container, recognised-but-empty.
    let v: Value = serde_json::json!({"data": {"conversations": []}});
    assert_eq!(parse_muse_web_thread_list(&v), Some(vec![]));

    // Unrecognised shape -> None so the caller tries the next candidate.
    let v: Value = serde_json::json!({"ok": true, "user": {"id": "u1"}});
    assert_eq!(parse_muse_web_thread_list(&v), None);
  }

  #[test]
  fn gen19_parse_web_messages_shapes() {
    // {messages:[...]} with string content + content-parts array +
    // a system row that must be skipped.
    let v: Value = serde_json::json!({
      "messages": [
        {"id": "m1", "role": "user", "content": "Hai", "createdAt": "2026-12-01T10:00:00.500Z"},
        {"id": "m2", "role": "assistant", "content": [{"type": "text", "text": "Hai juga! "}, {"type": "text", "text": "Ada apa?"}], "createdAt": 1796947260},
        {"id": "m3", "role": "system", "content": "abaikan"}
      ]
    });
    let msgs = parse_muse_web_messages(&v).expect("messages recognised");
    assert_eq!(msgs.len(), 2);
    assert_eq!(msgs[0].role, "user");
    assert_eq!(msgs[0].content, "Hai");
    assert_eq!(msgs[0].created_at_ms, 1_796_119_200_500);
    assert_eq!(msgs[0].remote_id.as_deref(), Some("m1"));
    assert_eq!(msgs[1].role, "assistant");
    assert_eq!(msgs[1].content, "Hai juga! Ada apa?");

    // Bare array with sender aliases and object content.
    let v: Value = serde_json::json!([
      {"sender": "human", "text": "tanya"},
      {"author": "muse", "content": {"text": "jawab"}}
    ]);
    let msgs = parse_muse_web_messages(&v).expect("bare array recognised");
    assert_eq!(msgs.len(), 2);
    assert_eq!(msgs[0].role, "user");
    assert_eq!(msgs[1].role, "assistant");
    assert_eq!(msgs[1].content, "jawab");

    // transcript.messages container (the daemon payload shape).
    let v: Value = serde_json::json!({
      "transcript": {"messages": [{"role": "user", "content": "isi"}]}
    });
    let msgs = parse_muse_web_messages(&v).expect("transcript recognised");
    assert_eq!(msgs.len(), 1);

    // Unrecognised -> None.
    let v: Value = serde_json::json!({"profile": {"name": "x"}});
    assert_eq!(parse_muse_web_messages(&v), None);
  }

  #[test]
  fn gen19_iso8601_parser() {
    assert_eq!(parse_iso8601_ms("2026-12-01T10:00:00Z"), Some(1_796_119_200_000));
    assert_eq!(parse_iso8601_ms("2026-12-01T17:00:00+07:00"), Some(1_796_119_200_000));
    assert_eq!(parse_iso8601_ms("2026-12-01"), Some(1_796_083_200_000));
    assert_eq!(parse_iso8601_ms("bukan tanggal"), None);
    assert_eq!(parse_iso8601_ms("2026-13-01T00:00:00Z"), None);
  }

  #[test]
  fn parse_muse_subscription_rsc_extracts_usage_and_topup() {
    let rsc = "0:[\"$\",\"$L1\",null,{}]\n1:{\"subscription\":{\"subscriptionType\":\"PAID\",\"tier\":{\"name\":\"Plus\"},\"usage\":{\"state\":\"ACTIVE\",\"percentUsed\":42.4,\"quotaStatus\":\"NORMAL\"},\"topupBalance\":30,\"topupTotal\":100}}\n";
    let (qt, rem, detail) = parse_muse_subscription_response(rsc).expect("should parse rsc");
    assert_eq!(qt.as_deref(), Some("已使用 42%"));
    assert_eq!(rem, Some(58));
    assert_eq!(detail.plan_label, "Plus");
    assert_eq!(detail.plan_used_percent, Some(42));
    assert_eq!(detail.extra_label.as_deref(), Some("额外的使用额度"));
    assert_eq!(detail.extra_value.as_deref(), Some("已使用 70%"));
    assert_eq!(detail.extra_used_percent, Some(70));
    assert_eq!(
      extract_muse_sub_action_id_from_script("createServerReference)(\"40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63\",\"x\",\"fetchSubscriptionAction\")").as_deref(),
      Some("40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63")
    );
  }
}
